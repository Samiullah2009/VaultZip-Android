package com.vaultzip.app.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@OptIn(UnstableApi::class)
class HiddenAudioService : MediaSessionService() {

    companion object {
        const val CMD_SET_EQ = "vaultzip.SET_EQ"
        const val CMD_SET_BOOST = "vaultzip.SET_BOOST"
        const val CMD_SET_SLEEP = "vaultzip.SET_SLEEP"
        const val CMD_SET_AB_LOOP = "vaultzip.SET_AB_LOOP"
        const val CMD_SET_SPEED_PITCH = "vaultzip.SET_SPEED_PITCH"
    }

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private var equalizer: Equalizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var sleepRunnable: Runnable? = null
    private var sleepOnTrackEnd = false

    private var loopAMs: Long = -1L
    private var loopBMs: Long = -1L
    private var abLoopRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()

        val zipDataSourceFactory = DataSource.Factory {
            ZipEntryDataSource(applicationContext, contentResolver)
        }

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(zipDataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && sleepOnTrackEnd) {
                    sleepOnTrackEnd = false
                    player.pause()
                }
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                if (sleepOnTrackEnd && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    sleepOnTrackEnd = false
                    player.pause()
                }
            }
        })

        mediaSession = MediaSession.Builder(this, player)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(CMD_SET_EQ, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_BOOST, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_SLEEP, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_AB_LOOP, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_SPEED_PITCH, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        CMD_SET_EQ -> {
                            val enabled = args.getBoolean("enabled", false)
                            val levels = args.getShortArray("levels")
                            applyEqualizer(enabled, levels)
                        }
                        CMD_SET_BOOST -> {
                            val gainMb = args.getInt("gainMb", 0)
                            applyLoudnessBoost(gainMb)
                        }
                        CMD_SET_SLEEP -> {
                            val minutes = args.getInt("minutes", 0)
                            val onEnd = args.getBoolean("onEnd", false)
                            scheduleSleep(minutes, onEnd)
                        }
                        CMD_SET_AB_LOOP -> {
                            loopAMs = args.getLong("aMs", -1L)
                            loopBMs = args.getLong("bMs", -1L)
                            updateAbLoopWatcher()
                        }
                        CMD_SET_SPEED_PITCH -> {
                            val speed = args.getFloat("speed", 1.0f)
                            val lockPitch = args.getBoolean("lockPitch", true)
                            val pitch = if (lockPitch) 1.0f else speed
                            player.playbackParameters = PlaybackParameters(speed, pitch)
                        }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            })
            .build()
    }

    private fun applyEqualizer(enabled: Boolean, levelsMb: ShortArray?) {
        try {
            if (!enabled) {
                equalizer?.enabled = false
                return
            }
            if (equalizer == null && player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                equalizer = Equalizer(0, player.audioSessionId)
            }
            equalizer?.let { eq ->
                eq.enabled = true
                if (levelsMb != null) {
                    val bands = eq.numberOfBands.toInt()
                    for (i in 0 until minOf(bands, levelsMb.size)) {
                        eq.setBandLevel(i.toShort(), levelsMb[i])
                    }
                }
            }
        } catch (_: Throwable) {
            // Hardware EQ unavailable on some emulators/devices
        }
    }

    private fun applyLoudnessBoost(gainMb: Int) {
        try {
            if (gainMb <= 0) {
                loudnessEnhancer?.enabled = false
                return
            }
            if (loudnessEnhancer == null && player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                loudnessEnhancer = LoudnessEnhancer(player.audioSessionId)
            }
            loudnessEnhancer?.apply {
                setTargetGain(gainMb)
                enabled = true
            }
        } catch (_: Throwable) {
        }
    }

    private fun scheduleSleep(minutes: Int, onEnd: Boolean) {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepRunnable = null
        sleepOnTrackEnd = onEnd
        if (minutes > 0) {
            val r = Runnable {
                player.pause()
                sleepOnTrackEnd = false
            }
            sleepRunnable = r
            mainHandler.postDelayed(r, minutes * 60_000L)
        }
    }

    private fun updateAbLoopWatcher() {
        abLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        abLoopRunnable = null
        if (loopAMs >= 0L && loopBMs > loopAMs) {
            val watcher = object : Runnable {
                override fun run() {
                    if (player.isPlaying && player.currentPosition >= loopBMs) {
                        player.seekTo(loopAMs)
                    }
                    if (loopAMs >= 0L && loopBMs > loopAMs) {
                        mainHandler.postDelayed(this, 250L)
                    }
                }
            }
            abLoopRunnable = watcher
            mainHandler.postDelayed(watcher, 250L)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        abLoopRunnable?.let { mainHandler.removeCallbacks(it) }
        equalizer?.release()
        loudnessEnhancer?.release()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
