package com.vaultzip.app

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vaultzip.app.databinding.ActivityMainBinding
import com.vaultzip.app.player.HiddenAudioService
import com.vaultzip.app.zip.ZipCentralDirParser
import com.vaultzip.app.zip.ZipEditor
import com.vaultzip.app.zip.ZipMetaEntry
import com.vaultzip.app.zip.checkIsAudio
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private var archiveUri: Uri? = null
    private var archiveName: String = "new_archive.zip"
    private val allEntries = mutableListOf<ZipMetaEntry>()
    private val renameMap = mutableMapOf<String, String>()
    private val pendingAdditions = mutableListOf<ZipEditor.PendingFile>()
    private var currentFolder: String = ""
    private var addStoreMode: Boolean = true

    private var playerUnlocked = false
    private var tapCount = 0
    private var lastTapMs = 0L
    private var mediaController: MediaController? = null

    private var speedIndex = 2
    private val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var pitchLocked = true
    private var eqPresetIdx = 0
    private var eqCustomLevels = shortArrayOf(0, 0, 0, 0, 0)
    private var boostMb = 0
    private var loopAMs = -1L
    private var loopBMs = -1L
    private val bookmarks = mutableListOf<Pair<String, Long>>() // trackKey -> posMs
    private var sleepIndex = 0
    private val sleepOptions = listOf("Off" to 0, "5m" to 5, "15m" to 15, "30m" to 30, "60m" to 60, "End" to -1)

    private var extractTargetEntry: ZipMetaEntry? = null
    private var isSeeking = false

    private val entryAdapter = ZipEntryAdapter(
        onClick = { entry -> handleEntryClick(entry) },
        onMenu = { entry, anchor -> showEntryMenu(entry, anchor) }
    )

    private val openZipPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            loadArchiveFromUri(uri, queryFileName(uri))
        }
    }

    private val addFilesPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            for (u in uris) {
                val fileName = queryFileName(u)
                val targetPath = currentFolder + fileName
                pendingAdditions.add(
                    ZipEditor.PendingFile(
                        archivePath = targetPath,
                        uri = u,
                        localTempFile = null,
                        isDirectory = false,
                        storeUncompressed = addStoreMode || checkIsAudio(fileName)
                    )
                )
                allEntries.add(
                    ZipMetaEntry(
                        name = targetPath,
                        isDirectory = false,
                        compressionMethod = if (addStoreMode || checkIsAudio(fileName)) 0 else 8,
                        crc32 = 0L,
                        compressedSize = 0L,
                        uncompressedSize = 0L,
                        localHeaderOffset = -1L,
                        dataOffset = 0L
                    )
                )
            }
            refreshDirectoryView()
            Toast.makeText(this, "Added ${uris.size} file(s) to buffer", Toast.LENGTH_SHORT).show()
        }
    }

    private val saveZipPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { outUri ->
        if (outUri != null) {
            Toast.makeText(this, "Building archive...", Toast.LENGTH_SHORT).show()
            val src = archiveUri
            val entriesCopy = allEntries.filter { it.localHeaderOffset >= 0L || it.tempFilePath != null }
            val renamesCopy = HashMap(renameMap)
            val pendingCopy = ArrayList(pendingAdditions)
            ioExecutor.execute {
                try {
                    ZipEditor.saveArchive(contentResolver, src, outUri, entriesCopy, renamesCopy, pendingCopy)
                    runOnUiThread {
                        Toast.makeText(this, "Archive saved", Toast.LENGTH_SHORT).show()
                        loadArchiveFromUri(outUri, queryFileName(outUri))
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        Toast.makeText(this, "Save failed: ${t.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private val extractEntryPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { outUri ->
        val entry = extractTargetEntry ?: return@registerForActivityResult
        if (outUri != null) {
            val src = archiveUri
            ioExecutor.execute {
                try {
                    contentResolver.openOutputStream(outUri)?.use { os ->
                        ZipEditor.extractEntryToStream(contentResolver, src, entry, os)
                    }
                    runOnUiThread { Toast.makeText(this, "Extracted ${entry.name}", Toast.LENGTH_SHORT).show() }
                } catch (t: Throwable) {
                    runOnUiThread { Toast.makeText(this, "Extract failed: ${t.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val mc = mediaController
            if (mc != null && playerUnlocked && mc.isPlaying) {
                updatePlayerUi(mc)
                uiHandler.postDelayed(this, 500L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        binding.rvEntries.layoutManager = LinearLayoutManager(this)
        binding.rvEntries.adapter = entryAdapter

        setupArchiverControls()
        setupStealthTrigger()
        setupPlayerControls()
        connectMediaSession()

        intent?.data?.let { incomingUri ->
            loadArchiveFromUri(incomingUri, queryFileName(incomingUri))
        }
    }

    private fun setupArchiverControls() {
        binding.btnOpenZip.setOnClickListener {
            openZipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
        }
        binding.btnNewZip.setOnClickListener {
            archiveUri = null
            archiveName = "new_archive.zip"
            allEntries.clear()
            renameMap.clear()
            pendingAdditions.clear()
            currentFolder = ""
            refreshDirectoryView()
        }
        binding.btnSampleZip.setOnClickListener {
            ioExecutor.execute {
                val sampleFile = File(cacheDir, "sample_bundle.zip")
                ZipEditor.buildSampleArchive(sampleFile)
                val uri = Uri.fromFile(sampleFile)
                runOnUiThread { loadArchiveFromUri(uri, "system_backup_sample.zip") }
            }
        }
        binding.btnAddFiles.setOnClickListener {
            addFilesPicker.launch(arrayOf("*/*"))
        }
        binding.btnNewFolder.setOnClickListener { promptNewFolder() }
        binding.btnSaveZip.setOnClickListener { saveZipPicker.launch(archiveName) }
        binding.btnUpFolder.setOnClickListener {
            if (currentFolder.isNotEmpty()) {
                val trimmed = currentFolder.trimEnd('/')
                val lastSlash = trimmed.lastIndexOf('/')
                currentFolder = if (lastSlash >= 0) trimmed.substring(0, lastSlash + 1) else ""
                refreshDirectoryView()
            }
        }
        binding.tvAddMode.setOnClickListener {
            addStoreMode = !addStoreMode
            binding.tvAddMode.text = if (addStoreMode) "Add: STORE" else "Add: DEFLATE"
        }
    }

    private fun setupStealthTrigger() {
        binding.tvBrandTitle.setOnClickListener {
            val now = System.currentTimeMillis()
            tapCount = if (now - lastTapMs < 600L) tapCount + 1 else 1
            lastTapMs = now
            if (tapCount >= 3) {
                tapCount = 0
                setPlayerVisible(!playerUnlocked)
            }
        }
        binding.tvBrandTitle.setOnLongClickListener {
            setPlayerVisible(!playerUnlocked)
            true
        }
        binding.playerPanel.btnHidePlayer.setOnClickListener {
            setPlayerVisible(false)
        }
    }

    private fun setPlayerVisible(visible: Boolean) {
        playerUnlocked = visible
        binding.playerPanel.root.visibility = if (visible) View.VISIBLE else View.GONE
        entryAdapter.setShowAudioIcons(visible)
        if (visible) {
            mediaController?.let { updatePlayerUi(it) }
            uiHandler.removeCallbacks(progressTicker)
            uiHandler.post(progressTicker)
        } else {
            uiHandler.removeCallbacks(progressTicker)
        }
    }

    private fun setupPlayerControls() {
        val p = binding.playerPanel
        p.btnPlayPause.setOnClickListener {
            val mc = mediaController ?: return@setOnClickListener
            if (mc.isPlaying) {
                mc.pause()
            } else {
                if (mc.mediaItemCount == 0) {
                    val firstAudio = allEntries.firstOrNull { !it.isDirectory && it.isAudio }
                    if (firstAudio != null) streamAudioEntry(firstAudio)
                } else {
                    mc.play()
                }
            }
        }
        p.btnPrev.setOnClickListener { mediaController?.seekToPreviousMediaItem() }
        p.btnNext.setOnClickListener { mediaController?.seekToNextMediaItem() }
        p.btnRew10.setOnClickListener {
            val mc = mediaController ?: return@setOnClickListener
            mc.seekTo(maxOf(0L, mc.currentPosition - 10_000L))
        }
        p.btnFwd10.setOnClickListener {
            val mc = mediaController ?: return@setOnClickListener
            mc.seekTo(minOf(mc.duration.coerceAtLeast(0L), mc.currentPosition + 10_000L))
        }
        p.btnShuffle.setOnClickListener {
            val mc = mediaController ?: return@setOnClickListener
            mc.shuffleModeEnabled = !mc.shuffleModeEnabled
            p.btnShuffle.setTextColor(
                ContextCompat.getColor(this, if (mc.shuffleModeEnabled) R.color.amber_accent else R.color.text_muted)
            )
        }
        p.btnLoop.setOnClickListener {
            val mc = mediaController ?: return@setOnClickListener
            mc.repeatMode = when (mc.repeatMode) {
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
                else -> Player.REPEAT_MODE_ALL
            }
            p.btnLoop.text = when (mc.repeatMode) {
                Player.REPEAT_MODE_ONE -> "1"
                Player.REPEAT_MODE_ALL -> "All"
                else -> "Off"
            }
        }
        p.seekProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) p.tvTimeElapsed.text = formatTimeMs(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { isSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                mediaController?.seekTo((sb?.progress ?: 0).toLong())
            }
        })
        p.btnSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val s = speeds[speedIndex]
            p.btnSpeed.text = String.format(Locale.US, "%.2gx", s)
            sendSpeedPitchCommand()
        }
        p.btnPitch.setOnClickListener {
            pitchLocked = !pitchLocked
            p.btnPitch.text = if (pitchLocked) "Pitch Lock" else "Vinyl Pitch"
            sendSpeedPitchCommand()
        }
        p.btnEqualizer.setOnClickListener { showEqualizerDialog() }
        p.btnAbLoop.setOnClickListener { showAbLoopDialog() }
        p.btnBookmark.setOnClickListener { showBookmarksDialog() }
        p.btnSleep.setOnClickListener {
            sleepIndex = (sleepIndex + 1) % sleepOptions.size
            val (label, mins) = sleepOptions[sleepIndex]
            p.btnSleep.text = "Sleep: $label"
            val args = Bundle().apply {
                putInt("minutes", if (mins > 0) mins else 0)
                putBoolean("onEnd", mins == -1)
            }
            mediaController?.sendCustomCommand(SessionCommand(HiddenAudioService.CMD_SET_SLEEP, Bundle.EMPTY), args)
        }
    }

    private fun sendSpeedPitchCommand() {
        val args = Bundle().apply {
            putFloat("speed", speeds[speedIndex])
            putBoolean("lockPitch", pitchLocked)
        }
        mediaController?.sendCustomCommand(SessionCommand(HiddenAudioService.CMD_SET_SPEED_PITCH, Bundle.EMPTY), args)
    }

    private fun showEqualizerDialog() {
        val presets = arrayOf("Zero-CPU Bypass", "Deep Bass", "Vocal Clarity", "Warm Analog", "Crisp Treble")
        val presetLevels = arrayOf(
            shortArrayOf(0, 0, 0, 0, 0),
            shortArrayOf(600, 400, 0, -100, 100),
            shortArrayOf(-200, 100, 450, 500, 200),
            shortArrayOf(350, 200, 100, -200, -300),
            shortArrayOf(-100, 0, 150, 400, 600)
        )

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val boostLabel = TextView(this).apply {
            text = "Loudness Gain Boost: +${boostMb / 100} dB"
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        }
        val boostSeek = SeekBar(this).apply {
            max = 1500
            progress = boostMb
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                    boostMb = p
                    boostLabel.text = "Loudness Gain Boost: +${p / 100} dB"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    val b = Bundle().apply { putInt("gainMb", boostMb) }
                    mediaController?.sendCustomCommand(SessionCommand(HiddenAudioService.CMD_SET_BOOST, Bundle.EMPTY), b)
                }
            })
        }
        container.addView(boostLabel)
        container.addView(boostSeek)

        AlertDialog.Builder(this)
            .setTitle("Hardware Equalizer & Gain")
            .setSingleChoiceItems(presets, eqPresetIdx) { _, which ->
                eqPresetIdx = which
                eqCustomLevels = presetLevels[which]
                val b = Bundle().apply {
                    putBoolean("enabled", which != 0)
                    putShortArray("levels", eqCustomLevels)
                }
                mediaController?.sendCustomCommand(SessionCommand(HiddenAudioService.CMD_SET_EQ, Bundle.EMPTY), b)
            }
            .setView(container)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showAbLoopDialog() {
        val mc = mediaController ?: return
        val actions = arrayOf(
            "Set Point A (${formatTimeMs(mc.currentPosition)})",
            "Set Point B (${formatTimeMs(mc.currentPosition)})",
            "Clear A-B Loop"
        )
        AlertDialog.Builder(this)
            .setTitle("A-B Loop (${if (loopAMs >= 0) formatTimeMs(loopAMs) else "--"} -> ${if (loopBMs >= 0) formatTimeMs(loopBMs) else "--"})")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> loopAMs = mc.currentPosition
                    1 -> {
                        if (loopAMs < 0L) loopAMs = 0L
                        loopBMs = mc.currentPosition
                    }
                    2 -> { loopAMs = -1L; loopBMs = -1L }
                }
                val b = Bundle().apply { putLong("aMs", loopAMs); putLong("bMs", loopBMs) }
                mc.sendCustomCommand(SessionCommand(HiddenAudioService.CMD_SET_AB_LOOP, Bundle.EMPTY), b)
            }
            .show()
    }

    private fun showBookmarksDialog() {
        val mc = mediaController ?: return
        val curId = mc.currentMediaItem?.mediaId ?: "track"
        val trackMarks = bookmarks.filter { it.first == curId }
        val labels = (listOf("+ Save Bookmark at ${formatTimeMs(mc.currentPosition)}") +
            trackMarks.map { "Jump to ${formatTimeMs(it.second)}" }).toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Track Bookmarks")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    bookmarks.add(0, curId to mc.currentPosition)
                    Toast.makeText(this, "Saved bookmark", Toast.LENGTH_SHORT).show()
                } else {
                    mc.seekTo(trackMarks[which - 1].second)
                }
            }
            .show()
    }

    private fun connectMediaSession() {
        val token = SessionToken(this, ComponentName(this, HiddenAudioService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            val mc = future.get()
            mediaController = mc
            mc.repeatMode = Player.REPEAT_MODE_ALL
            mc.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayerUi(mc)
                    if (isPlaying && playerUnlocked) {
                        uiHandler.removeCallbacks(progressTicker)
                        uiHandler.post(progressTicker)
                    } else {
                        uiHandler.removeCallbacks(progressTicker)
                    }
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    updatePlayerUi(mc)
                }
            })
            updatePlayerUi(mc)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updatePlayerUi(mc: MediaController) {
        val p = binding.playerPanel
        val title = mc.currentMediaItem?.mediaMetadata?.title?.toString()
        if (!title.isNullOrBlank()) p.tvTrackTitle.text = title
        p.btnPlayPause.text = if (mc.isPlaying) "Pause" else "Play"
        val dur = mc.duration.coerceAtLeast(0L)
        val pos = mc.currentPosition.coerceAtLeast(0L)
        p.seekProgress.max = dur.toInt().coerceAtLeast(100)
        if (!isSeeking) p.seekProgress.progress = pos.toInt()
        p.tvTimeElapsed.text = formatTimeMs(pos)
        p.tvTimeTotal.text = formatTimeMs(dur)
    }

    private fun loadArchiveFromUri(uri: Uri, displayName: String) {
        archiveUri = uri
        archiveName = displayName
        renameMap.clear()
        pendingAdditions.clear()
        currentFolder = ""
        ioExecutor.execute {
            try {
                val parsed = ZipCentralDirParser.parse(contentResolver, uri)
                runOnUiThread {
                    allEntries.clear()
                    allEntries.addAll(parsed)
                    refreshDirectoryView()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Cannot open ZIP: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun refreshDirectoryView() {
        binding.tvArchiveName.text = archiveName
        binding.tvArchiveStats.text = "${allEntries.size} entries"
        binding.tvBreadcrumb.text = if (currentFolder.isEmpty()) "root/" else "root/$currentFolder"
        binding.btnUpFolder.visibility = if (currentFolder.isEmpty()) View.GONE else View.VISIBLE

        val visible = allEntries.filter { e ->
            val effective = renameMap[e.name] ?: e.name
            if (!effective.startsWith(currentFolder)) return@filter false
            val rest = effective.removePrefix(currentFolder)
            if (rest.isEmpty()) return@filter false
            val slash = rest.indexOf('/')
            slash == -1 || slash == rest.length - 1
        }.sortedWith(compareBy<ZipMetaEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })

        entryAdapter.submitList(visible, currentFolder, renameMap)
        binding.emptyState.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun handleEntryClick(entry: ZipMetaEntry) {
        val effectiveName = renameMap[entry.name] ?: entry.name
        if (entry.isDirectory) {
            currentFolder = if (effectiveName.endsWith("/")) effectiveName else "$effectiveName/"
            refreshDirectoryView()
            return
        }
        if (playerUnlocked && entry.isAudio) {
            streamAudioEntry(entry)
        } else {
            extractTargetEntry = entry
            extractEntryPicker.launch(effectiveName.substringAfterLast('/'))
        }
    }

    private fun streamAudioEntry(entry: ZipMetaEntry) {
        val mc = mediaController ?: return
        val audioEntries = allEntries.filter { !it.isDirectory && it.isAudio && it.localHeaderOffset >= 0L }
        val targetList = if (audioEntries.isNotEmpty()) audioEntries else listOf(entry)
        val startIndex = targetList.indexOfFirst { it.name == entry.name }.coerceAtLeast(0)

        val items = targetList.map { buildMediaItemForEntry(it) }
        binding.playerPanel.tvTrackMode.text = if (entry.compressionMethod == 0) {
            "STORE · Zero-Extraction ByteRange"
        } else {
            "DEFLATE · Single-Track Stream"
        }
        mc.setMediaItems(items, startIndex, 0L)
        mc.prepare()
        mc.play()
    }

    private fun buildMediaItemForEntry(entry: ZipMetaEntry): MediaItem {
        val srcUri = archiveUri
        val streamUri = if (entry.tempFilePath != null) {
            Uri.fromFile(File(entry.tempFilePath))
        } else {
            Uri.Builder()
                .scheme("vaultzip")
                .authority("entry")
                .appendQueryParameter("archive", srcUri.toString())
                .appendQueryParameter("method", entry.compressionMethod.toString())
                .appendQueryParameter("offset", entry.dataOffset.toString())
                .appendQueryParameter("length", entry.compressedSize.toString())
                .build()
        }
        return MediaItem.Builder()
            .setUri(streamUri)
            .setMediaId(entry.name)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle((renameMap[entry.name] ?: entry.name).substringAfterLast('/'))
                    .setAlbumTitle(archiveName)
                    .build()
            )
            .build()
    }

    private fun showEntryMenu(entry: ZipMetaEntry, anchor: View) {
        val popup = PopupMenu(this, anchor)
        if (playerUnlocked && entry.isAudio && !entry.isDirectory) {
            popup.menu.add(0, 1, 0, "Stream Audio")
        }
        if (!entry.isDirectory) {
            popup.menu.add(0, 2, 1, "Extract File")
        }
        popup.menu.add(0, 3, 2, "Rename")
        popup.menu.add(0, 4, 3, "Delete")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> streamAudioEntry(entry)
                2 -> {
                    extractTargetEntry = entry
                    extractEntryPicker.launch((renameMap[entry.name] ?: entry.name).substringAfterLast('/'))
                }
                3 -> promptRename(entry)
                4 -> {
                    allEntries.removeAll { it.name == entry.name || (entry.isDirectory && it.name.startsWith(entry.name)) }
                    pendingAdditions.removeAll { it.archivePath == entry.name }
                    refreshDirectoryView()
                }
            }
            true
        }
        popup.show()
    }

    private fun promptNewFolder() {
        val input = EditText(this).apply { hint = "Folder name" }
        AlertDialog.Builder(this)
            .setTitle("Create Folder")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val clean = input.text.toString().trim().trim('/')
                if (clean.isNotEmpty()) {
                    val path = "$currentFolder$clean/"
                    pendingAdditions.add(ZipEditor.PendingFile(path, null, null, true, true))
                    allEntries.add(ZipMetaEntry(path, true, 0, 0L, 0L, 0L, -1L, 0L))
                    refreshDirectoryView()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRename(entry: ZipMetaEntry) {
        val currentName = renameMap[entry.name] ?: entry.name
        val input = EditText(this).apply { setText(currentName) }
        AlertDialog.Builder(this)
            .setTitle("Rename Entry")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val next = input.text.toString().trim().trimStart('/')
                if (next.isNotEmpty()) {
                    renameMap[entry.name] = if (entry.isDirectory && !next.endsWith("/")) "$next/" else next
                    refreshDirectoryView()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun queryFileName(uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path ?: "").name
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "archive.zip"
    }

    private fun formatTimeMs(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val m = sec / 60L
        val s = sec % 60L
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(progressTicker)
        mediaController?.release()
        super.onDestroy()
    }
}

class ZipEntryAdapter(
    private val onClick: (ZipMetaEntry) -> Unit,
    private val onMenu: (ZipMetaEntry, View) -> Unit
) : RecyclerView.Adapter<ZipEntryAdapter.VH>() {

    private var items: List<ZipMetaEntry> = emptyList()
    private var folderPrefix: String = ""
    private var renames: Map<String, String> = emptyMap()
    private var showAudioIcons = false

    fun setShowAudioIcons(show: Boolean) {
        showAudioIcons = show
        notifyDataSetChanged()
    }

    fun submitList(list: List<ZipMetaEntry>, prefix: String, renameMap: Map<String, String>) {
        items = list
        folderPrefix = prefix
        renames = renameMap
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_zip_entry, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val fullName = renames[item.name] ?: item.name
        val display = fullName.removePrefix(folderPrefix).trimEnd('/')
        holder.tvName.text = display
        if (item.isDirectory) {
            holder.tvTag.text = "DIR"
            holder.tvMeta.text = "Directory"
        } else {
            val ext = display.substringAfterLast('.', "FILE").uppercase(Locale.US).take(4)
            holder.tvTag.text = if (showAudioIcons && item.isAudio) "AUD" else ext
            val methodLabel = if (item.compressionMethod == 0) "STORE" else "DEFLATE"
            holder.tvMeta.text = "${formatBytes(item.uncompressedSize)} · $methodLabel"
        }
        holder.itemView.setOnClickListener { onClick(item) }
        holder.btnMenu.setOnClickListener { onMenu(item, holder.btnMenu) }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tvTag: TextView = v.findViewById(R.id.tvTypeTag)
        val tvName: TextView = v.findViewById(R.id.tvEntryName)
        val tvMeta: TextView = v.findViewById(R.id.tvEntryMeta)
        val btnMenu: Button = v.findViewById(R.id.btnEntryMenu)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
