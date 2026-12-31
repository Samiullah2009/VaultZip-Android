package com.vaultzip.app.player

import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
        const val CMD_SET_DSP = "vaultzip.SET_DSP"
        const val CMD_SET_SLEEP = "vaultzip.SET_SLEEP"
        const val CMD_SET_AB_LOOP = "vaultzip.SET_AB_LOOP"
        const val CMD_SET_SPEED_PITCH = "vaultzip.SET_SPEED_PITCH"
        const val CMD_SET_ECO = "vaultzip.SET_ECO"
    }

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var sleepOnTrackEnd = false
    private var loopAMs: Long = -1L
    private var loopBMs: Long = -1L
    private var abLoopRunnable: Runnable? = null
    private var ecoMode = false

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

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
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
                    val cmds = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(CMD_SET_EQ, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_DSP, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_SLEEP, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_AB_LOOP, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_SPEED_PITCH, Bundle.EMPTY))
                        .add(SessionCommand(CMD_SET_ECO, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(cmds)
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
                            val enabled = args.getBoolean("enabled", false) && !ecoMode
                            val levels = args.getShortArray("levels")
                            applyEqualizer(enabled, levels)
                        }
                        CMD_SET_DSP -> {
                            if (ecoMode) {
                                disableEffects()
                            } else {
                                applyBassBoost(args.getInt("bass", 0))
                                applyVirtualizer(args.getInt("virt", 0))
                                applyLoudnessBoost(args.getInt("gainMb", 0))
                                applyLimiter(args.getBoolean("limiter", false))
                            }
                        }
                        CMD_SET_ECO -> {
                            ecoMode = args.getBoolean("eco", false)
                            if (ecoMode) disableEffects()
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
                            val speed = args.getFloat("speed", 1.0f).coerceIn(0.5f, 2.5f)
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

    private fun disableEffects() {
        try { equalizer?.enabled = false } catch (_: Throwable) {}
        try { bassBoost?.enabled = false } catch (_: Throwable) {}
        try { virtualizer?.enabled = false } catch (_: Throwable) {}
        try { loudnessEnhancer?.enabled = false } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { dynamicsProcessing?.enabled = false } catch (_: Throwable) {}
        }
    }

    private fun applyEqualizer(enabled: Boolean, levelsMb: ShortArray?) {
        try {
            if (!enabled) {
                equalizer?.enabled = false
                return
            }
            val sessionId = player.audioSessionId
            if (equalizer == null && sessionId != C.AUDIO_SESSION_ID_UNSET) {
                equalizer = Equalizer(0, sessionId)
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
        } catch (_: Throwable) {}
    }

    private fun applyBassBoost(strength: Int) {
        try {
            if (strength <= 0) {
                bassBoost?.enabled = false
                return
            }
            val sessionId = player.audioSessionId
            if (bassBoost == null && sessionId != C.AUDIO_SESSION_ID_UNSET) {
                bassBoost = BassBoost(0, sessionId)
            }
            bassBoost?.apply {
                setStrength(strength.coerceIn(0, 1000).toShort())
                enabled = true
            }
        } catch (_: Throwable) {}
    }

    private fun applyVirtualizer(strength: Int) {
        try {
            if (strength <= 0) {
                virtualizer?.enabled = false
                return
            }
            val sessionId = player.audioSessionId
            if (virtualizer == null && sessionId != C.AUDIO_SESSION_ID_UNSET) {
                virtualizer = Virtualizer(0, sessionId)
            }
            virtualizer?.apply {
                setStrength(strength.coerceIn(0, 1000).toShort())
                enabled = true
            }
        } catch (_: Throwable) {}
    }

    private fun applyLoudnessBoost(gainMb: Int) {
        try {
            if (gainMb <= 0) {
                loudnessEnhancer?.enabled = false
                return
            }
            val sessionId = player.audioSessionId
            if (loudnessEnhancer == null && sessionId != C.AUDIO_SESSION_ID_UNSET) {
                loudnessEnhancer = LoudnessEnhancer(sessionId)
            }
            loudnessEnhancer?.apply {
                setTargetGain(gainMb.coerceIn(0, 1200))
                enabled = true
            }
        } catch (_: Throwable) {}
    }

    private fun applyLimiter(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            if (!enabled) {
                dynamicsProcessing?.enabled = false
                return
            }
            val sessionId = player.audioSessionId
            if (dynamicsProcessing == null && sessionId != C.AUDIO_SESSION_ID_UNSET) {
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2, false, 0, false, 0, false, 0, true
                ).build()
                dynamicsProcessing = DynamicsProcessing(0, sessionId, cfg)
            }
            dynamicsProcessing?.enabled = true
        } catch (_: Throwable) {}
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
        try { equalizer?.release() } catch (_: Throwable) {}
        try { bassBoost?.release() } catch (_: Throwable) {}
        try { virtualizer?.release() } catch (_: Throwable) {}
        try { loudnessEnhancer?.release() } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { dynamicsProcessing?.release() } catch (_: Throwable) {}
        }
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
