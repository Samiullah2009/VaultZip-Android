package com.vaultzip.app

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.materialkolor.DynamicMaterialTheme
import com.vaultzip.app.player.HiddenAudioService
import com.vaultzip.app.zip.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private val ObsidianBg = Color(0xFF07080A)
private val ObsidianSurface = Color(0xFF101218)
private val ObsidianElevated = Color(0xFF171A22)
private val GoldPrimary = Color(0xFFE5B95C)
private val InkPrimary = Color(0xFFF7F6F2)
private val InkMuted = Color(0xFF9FA4B0)
private val Hairline = Color(0x18FFFFFF)

private val AccentPalette = listOf(
    "Champagne" to Color(0xFFE5B95C),
    "Emerald" to Color(0xFF34D399),
    "Sapphire" to Color(0xFF60A5FA),
    "Rose" to Color(0xFFFB7185),
    "Pearl" to Color(0xFFE4E4E7)
)

private enum class LoopMode(val label: String) {
    ALL("Loop All"), SELECTION("Selected Only"), ONE("Loop One"), OFF("No Loop")
}

private enum class PlayOrder(val label: String) {
    SEQUENTIAL("Sequential"), REVERSE("Reverse"), SHUFFLE("Shuffle")
}

private enum class DeckTab(val label: String) {
    DECK("Deck"), QUEUE("Queue"), DSP("DSP"), MARKS("Marks"), FINISH("Finish")
}

private enum class SortKey(val label: String) {
    NAME("Name"), SIZE("Size"), METHOD("Method")
}

private val EQ_PRESETS = mapOf(
    "Bypass" to shortArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
    "Bass" to shortArrayOf(500, 400, 200, 0, -100, 0, 100, 200, 200, 100),
    "Vocal" to shortArrayOf(-200, -100, 100, 300, 400, 300, 100, 0, -100, -100),
    "Warm" to shortArrayOf(300, 200, 100, 100, 0, -100, -100, -200, -200, -300),
    "Bright" to shortArrayOf(-100, 0, 0, 100, 200, 300, 400, 500, 400, 300)
)

data class Bookmark(val id: Long, val entryName: String, val posMs: Long)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VaultZipApp(initialZipUri = intent?.data)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VaultZipApp(initialZipUri: Uri?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var accentSeed by remember { mutableStateOf(GoldPrimary) }
    var archiveUri by remember { mutableStateOf<Uri?>(null) }
    var archiveName by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<ZipMetaEntry>>(emptyList()) }
    var parseMs by remember { mutableStateOf(0L) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    var searchQuery by remember { mutableStateOf("") }
    var sortKey by remember { mutableStateOf(SortKey.NAME) }
    var showDuplicates by remember { mutableStateOf(false) }
    var showFolderDialog by remember { mutableStateOf(false) }
    var newFolderText by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<ZipMetaEntry?>(null) }
    var renameText by remember { mutableStateOf("") }
    var extractTarget by remember { mutableStateOf<ZipMetaEntry?>(null) }

    // Concealed overlay state (never mentioned in public archiver UI)
    var isDeckOpen by remember { mutableStateOf(false) }
    var tapCount by remember { mutableIntStateOf(0) }
    var lastTapMs by remember { mutableLongStateOf(0L) }

    // Media3 controller
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentMediaName by remember { mutableStateOf<String?>(null) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    // Deck advanced controls
    var queueOrderNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedTrackNames by remember { mutableStateOf<Set<String>>(emptySet()) }
    var trackRepeatCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var currentTrackPlayCount by remember { mutableIntStateOf(1) }
    var loopMode by remember { mutableStateOf(LoopMode.ALL) }
    var playOrder by remember { mutableStateOf(PlayOrder.SEQUENTIAL) }
    var speed by remember { mutableFloatStateOf(1.0f) }
    var lockPitch by remember { mutableStateOf(true) }
    var eqPreset by remember { mutableStateOf("Bypass") }
    var bassStrength by remember { mutableIntStateOf(0) }
    var virtStrength by remember { mutableIntStateOf(0) }
    var preampMb by remember { mutableIntStateOf(0) }
    var limiterOn by remember { mutableStateOf(false) }
    var ecoMode by remember { mutableStateOf(false) }
    var abA by remember { mutableStateOf<Long?>(null) }
    var abB by remember { mutableStateOf<Long?>(null) }
    var sleepLabel by remember { mutableStateOf("Off") }
    var bookmarks by remember { mutableStateOf<List<Bookmark>>(emptyList()) }
    var showImporter by remember { mutableStateOf(false) }
    var importUrl by remember { mutableStateOf("") }
    var importName by remember { mutableStateOf("") }
    var importStatus by remember { mutableStateOf<String?>(null) }
    var isImporting by remember { mutableStateOf(false) }
    var deckTab by remember { mutableStateOf(DeckTab.DECK) }
    var queueFilter by remember { mutableStateOf("") }

    val mediaItems = remember(entries) { entries.filter { !it.isDirectory && it.isAudio } }
    val orderedQueue = remember(mediaItems, queueOrderNames) {
        val map = mediaItems.associateBy { it.name }
        val kept = queueOrderNames.mapNotNull { map[it] }
        val keptSet = kept.map { it.name }.toSet()
        kept + mediaItems.filter { it.name !in keptSet }
    }

    LaunchedEffect(mediaItems) {
        val valid = mediaItems.map { it.name }.toSet()
        queueOrderNames = (queueOrderNames.filter { it in valid } + mediaItems.map { it.name }).distinct()
        selectedTrackNames = selectedTrackNames.filter { it in valid }.toSet()
    }

    fun sendCmd(action: String, args: Bundle = Bundle.EMPTY) {
        controller?.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    fun buildMediaItem(entry: ZipMetaEntry): MediaItem {
        val uri = if (entry.tempFilePath != null) {
            Uri.fromFile(File(entry.tempFilePath))
        } else {
            val arch = Uri.encode(archiveUri?.toString() ?: "")
            Uri.parse("vaultzip://entry?archive=$arch&method=${entry.sourceCompressionMethod}&offset=${entry.dataOffset}&length=${entry.compressedSize}")
        }
        val title = entry.name.substringAfterLast('/').substringBeforeLast('.')
        return MediaItem.Builder()
            .setMediaId(entry.name)
            .setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(archiveName ?: "VaultZip").build())
            .build()
    }

    fun playEntry(entry: ZipMetaEntry, resetCounter: Boolean = true) {
        val c = controller ?: return
        if (resetCounter || currentMediaName != entry.name) currentTrackPlayCount = 1
        currentMediaName = entry.name
        abA = null; abB = null
        sendCmd(HiddenAudioService.CMD_SET_AB_LOOP, Bundle().apply { putLong("aMs", -1L); putLong("bMs", -1L) })
        c.setMediaItem(buildMediaItem(entry))
        c.prepare()
        c.play()
    }

    fun pickNext(step: Int): ZipMetaEntry? {
        val pool = if (loopMode == LoopMode.SELECTION && selectedTrackNames.isNotEmpty()) {
            orderedQueue.filter { it.name in selectedTrackNames }
        } else orderedQueue
        if (pool.isEmpty()) return null
        if (playOrder == PlayOrder.SHUFFLE && pool.size > 1) {
            val candidates = pool.filter { it.name != currentMediaName }
            return candidates.randomOrNull() ?: pool.first()
        }
        val dir = if (playOrder == PlayOrder.REVERSE) -step else step
        val curIdx = pool.indexOfFirst { it.name == currentMediaName }
        val nextIdx = if (curIdx < 0) 0 else curIdx + dir
        return when {
            nextIdx in pool.indices -> pool[nextIdx]
            loopMode == LoopMode.OFF -> null
            nextIdx >= pool.size -> pool.first()
            else -> pool.last()
        }
    }

    // Bind MediaController lazily when deck is opened
    LaunchedEffect(isDeckOpen) {
        if (!isDeckOpen || controller != null) return@LaunchedEffect
        val token = SessionToken(context, ComponentName(context, HiddenAudioService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            try {
                val c = future.get()
                controller = c
                c.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) {
                            val curName = currentMediaName
                            if (loopMode == LoopMode.ONE) {
                                c.seekTo(0); c.play(); return
                            }
                            if (curName != null) {
                                val target = trackRepeatCounts[curName] ?: 1
                                if (target == 0 || currentTrackPlayCount < target) {
                                    currentTrackPlayCount++
                                    c.seekTo(0); c.play(); return
                                }
                            }
                            val next = pickNext(1)
                            if (next != null) playEntry(next, true)
                        }
                    }
                })
            } catch (_: Throwable) {}
        }, context.mainExecutor)
    }

    // Lightweight position poll only while deck is visible & playing
    LaunchedEffect(isDeckOpen, isPlaying, controller) {
        while (isDeckOpen && controller != null) {
            positionMs = controller?.currentPosition ?: 0L
            durationMs = (controller?.duration ?: 0L).coerceAtLeast(0L)
            delay(if (ecoMode) 900L else 350L)
        }
    }

    fun queryDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx) ?: "archive.zip"
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "archive.zip"
    }

    fun openZip(uri: Uri) {
        scope.launch {
            isBusy = true
            statusText = "Indexing Central Directory..."
            try {
                val t0 = System.currentTimeMillis()
                val parsed = withContext(Dispatchers.IO) {
                    ZipCentralDirParser.parse(context.contentResolver, uri)
                }
                archiveUri = uri
                archiveName = queryDisplayName(uri)
                entries = parsed
                parseMs = System.currentTimeMillis() - t0
                statusText = "Indexed ${parsed.size} entries in ${parseMs} ms."
            } catch (e: Throwable) {
                statusText = "Failed to open archive: ${e.message}"
            } finally {
                isBusy = false
            }
        }
    }

    LaunchedEffect(initialZipUri) {
        if (initialZipUri != null) openZip(initialZipUri)
    }

    val openZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openZip(uri)
    }

    val addFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            try {
                val added = withContext(Dispatchers.IO) {
                    uris.mapNotNull { u ->
                        val fname = queryDisplayName(u)
                        val tmp = File(context.cacheDir, "add_${System.currentTimeMillis()}_${fname.hashCode()}.bin")
                        context.contentResolver.openInputStream(u)?.use { ins ->
                            FileOutputStream(tmp).use { fos -> ins.copyTo(fos) }
                        } ?: return@mapNotNull null
                        val crc = ZipTools.computeFileCrc32(tmp)
                        val method = if (ZipTools.isIncompressible(fname)) 0 else 8
                        ZipMetaEntry(
                            name = fname, isDirectory = false, compressionMethod = method,
                            crc32 = crc, compressedSize = tmp.length(), uncompressedSize = tmp.length(),
                            localHeaderOffset = -1L, dataOffset = 0L, isAudio = checkIsAudio(fname),
                            tempFilePath = tmp.absolutePath
                        )
                    }
                }
                if (archiveName == null) archiveName = "new_archive.zip"
                val addedNames = added.map { it.name }.toSet()
                entries = entries.filter { it.name !in addedNames } + added
                statusText = "Staged ${added.size} file(s)."
            } finally {
                isBusy = false
            }
        }
    }

    val saveZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { outUri ->
        if (outUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            statusText = "Building archive..."
            try {
                withContext(Dispatchers.IO) {
                    ZipEditor.saveArchive(
                        resolver = context.contentResolver,
                        sourceUri = archiveUri,
                        outputUri = outUri,
                        entries = entries,
                        renameMap = emptyMap(),
                        pendingAdditions = emptyList()
                    )
                }
                statusText = "Saved ${archiveName ?: "archive.zip"}."
            } catch (e: Throwable) {
                statusText = "Save error: ${e.message}"
            } finally {
                isBusy = false
            }
        }
    }

    val saveManifestLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { outUri ->
        if (outUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val json = ZipTools.buildManifestJson(archiveName ?: "archive.zip", entries)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(outUri)?.use { it.write(json.toByteArray()) }
                }
                statusText = "Exported manifest JSON."
            } catch (e: Throwable) {
                statusText = "Manifest error: ${e.message}"
            }
        }
    }

    val extractLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { outUri ->
        val target = extractTarget ?: return@rememberLauncherForActivityResult
        extractTarget = null
        if (outUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            try {
                withContext(Dispatchers.IO) {
                    ZipTools.extractSingleEntry(context.contentResolver, archiveUri, target, outUri)
                }
                statusText = "Extracted ${target.name.substringAfterLast('/')}."
            } catch (e: Throwable) {
                statusText = "Extract error: ${e.message}"
            } finally {
                isBusy = false
            }
        }
    }

    val duplicates = remember(entries) { ZipTools.findDuplicates(entries) }
    val visibleEntries = remember(entries, searchQuery, sortKey) {
        val q = searchQuery.trim().lowercase()
        entries.filter { q.isEmpty() || it.name.lowercase().contains(q) }
            .sortedWith(
                compareBy<ZipMetaEntry> { !it.isDirectory }.thenBy {
                    when (sortKey) {
                        SortKey.NAME -> it.name.lowercase()
                        SortKey.SIZE -> String.format("%016d", Long.MAX_VALUE - it.uncompressedSize)
                        SortKey.METHOD -> it.compressionMethod.toString()
                    }
                }
            )
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = accentSeed,
            onPrimary = Color(0xFF0B0B0D),
            secondary = accentSeed,
            background = ObsidianBg,
            onBackground = InkPrimary,
            surface = ObsidianSurface,
            onSurface = InkPrimary,
            surfaceVariant = ObsidianElevated,
            onSurfaceVariant = InkMuted,
            outline = Hairline
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(listOf(Color(0xFF0E1016), ObsidianBg, Color(0xFF050608)))
                )
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Bar (strict 3-zone header; silent gesture on VaultZip wordmark)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "VaultZip",
                        color = InkPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.5).sp,
                        modifier = Modifier
                            .combinedClickable(
                                onClick = {
                                    val now = System.currentTimeMillis()
                                    tapCount = if (now - lastTapMs < 650L) tapCount + 1 else 1
                                    lastTapMs = now
                                    if (tapCount >= 3) {
                                        tapCount = 0
                                        isDeckOpen = !isDeckOpen
                                    }
                                },
                                onLongClick = {
                                    tapCount = 0
                                    isDeckOpen = !isDeckOpen
                                }
                            )
                            .padding(vertical = 8.dp, horizontal = 4.dp)
                    )
                    Button(
                        onClick = { openZipLauncher.launch(arrayOf("application/zip", "*/*")) },
                        colors = ButtonDefaults.buttonColors(containerColor = accentSeed, contentColor = Color(0xFF0B0B0D)),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text("Open Archive", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }

                HorizontalDivider(color = Hairline)

                // Concealed Overlay Panel
                AnimatedVisibility(
                    visible = isDeckOpen,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Surface(
                        color = ObsidianElevated,
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, accentSeed.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            // Deck header
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = currentMediaName?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Awaiting Selection",
                                        color = InkPrimary,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = buildString {
                                            append(if (ecoMode) "Eco · " else "Media3 · ")
                                            append(loopMode.label)
                                            if (sleepLabel != "Off") append(" · Sleep $sleepLabel")
                                        },
                                        color = InkMuted,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    FilledTonalIconButton(
                                        onClick = { showImporter = !showImporter; importStatus = null }
                                    ) {
                                        Icon(Icons.Rounded.Download, contentDescription = "Import", tint = accentSeed)
                                    }
                                    FilledTonalIconButton(onClick = { isDeckOpen = false }) {
                                        Icon(Icons.Rounded.VisibilityOff, contentDescription = "Conceal", tint = InkPrimary)
                                    }
                                }
                            }

                            // Direct URL Importer Drawer
                            AnimatedVisibility(visible = showImporter) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color(0x66000000))
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "Import Direct Media URL into Archive (STORE 0)",
                                        color = InkPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    OutlinedTextField(
                                        value = importUrl,
                                        onValueChange = { importUrl = it },
                                        placeholder = { Text("https://example.com/file.mp3", fontSize = 12.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = importName,
                                            onValueChange = { importName = it },
                                            placeholder = { Text("Optional filename", fontSize = 12.sp) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Button(
                                            enabled = !isImporting && importUrl.isNotBlank(),
                                            onClick = {
                                                scope.launch {
                                                    isImporting = true
                                                    importStatus = null
                                                    try {
                                                        val (fname, tmp) = withContext(Dispatchers.IO) {
                                                            ZipTools.downloadDirectMediaToTemp(importUrl, importName, context.cacheDir)
                                                        }
                                                        val crc = withContext(Dispatchers.IO) { ZipTools.computeFileCrc32(tmp) }
                                                        val newEntry = ZipMetaEntry(
                                                            name = fname, isDirectory = false, compressionMethod = 0,
                                                            crc32 = crc, compressedSize = tmp.length(), uncompressedSize = tmp.length(),
                                                            localHeaderOffset = -1L, dataOffset = 0L, isAudio = true,
                                                            tempFilePath = tmp.absolutePath
                                                        )
                                                        if (archiveName == null) archiveName = "imported_archive.zip"
                                                        entries = entries.filter { it.name != fname } + newEntry
                                                        importUrl = ""; importName = ""
                                                        importStatus = "Added $fname (${ZipTools.formatBytes(tmp.length())}) as STORE."
                                                    } catch (e: Throwable) {
                                                        importStatus = e.message ?: "Import failed."
                                                    } finally {
                                                        isImporting = false
                                                    }
                                                }
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = accentSeed, contentColor = Color(0xFF0B0B0D))
                                        ) {
                                            Text(if (isImporting) "..." else "Add", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        }
                                    }
                                    if (importStatus != null) {
                                        Text(importStatus!!, color = accentSeed, fontSize = 11.sp)
                                    }
                                }
                            }

                            // Tabs
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                DeckTab.entries.forEach { t ->
                                    val active = deckTab == t
                                    Surface(
                                        color = if (active) accentSeed else Color(0x14FFFFFF),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.clickable { deckTab = t }
                                    ) {
                                        Text(
                                            text = if (t == DeckTab.QUEUE) "Queue (${orderedQueue.size})" else t.label,
                                            color = if (active) Color(0xFF0B0B0D) else InkMuted,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(10.dp))

                            when (deckTab) {
                                DeckTab.DECK -> {
                                    Slider(
                                        value = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
                                        onValueChange = { frac ->
                                            if (durationMs > 0) controller?.seekTo((frac * durationMs).toLong())
                                        },
                                        colors = SliderDefaults.colors(thumbColor = accentSeed, activeTrackColor = accentSeed)
                                    )
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(ZipTools.formatTimeMs(positionMs), color = InkPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                        Text(ZipTools.formatTimeMs(durationMs), color = InkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconButton(onClick = {
                                            playOrder = PlayOrder.entries[(playOrder.ordinal + 1) % PlayOrder.entries.size]
                                        }) {
                                            Icon(Icons.Rounded.Shuffle, contentDescription = "Order", tint = if (playOrder == PlayOrder.SHUFFLE) accentSeed else InkMuted)
                                        }
                                        IconButton(onClick = { pickNext(-1)?.let { playEntry(it) } }) {
                                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "Prev", tint = InkPrimary)
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(CircleShape)
                                                .background(accentSeed)
                                                .clickable {
                                                    val c = controller ?: return@clickable
                                                    if (currentMediaName == null) {
                                                        orderedQueue.firstOrNull()?.let { playEntry(it) }
                                                    } else if (c.isPlaying) c.pause() else c.play()
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                                contentDescription = "Play/Pause",
                                                tint = Color(0xFF0B0B0D),
                                                modifier = Modifier.size(30.dp)
                                            )
                                        }
                                        IconButton(onClick = { pickNext(1)?.let { playEntry(it) } }) {
                                            Icon(Icons.Rounded.SkipNext, contentDescription = "Next", tint = InkPrimary)
                                        }
                                        IconButton(onClick = {
                                            loopMode = LoopMode.entries[(loopMode.ordinal + 1) % LoopMode.entries.size]
                                        }) {
                                            Icon(
                                                if (loopMode == LoopMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                                                contentDescription = "Loop",
                                                tint = if (loopMode != LoopMode.OFF) accentSeed else InkMuted
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { sp ->
                                            FilterChip(
                                                selected = speed == sp,
                                                onClick = {
                                                    speed = sp
                                                    sendCmd(HiddenAudioService.CMD_SET_SPEED_PITCH, Bundle().apply {
                                                        putFloat("speed", sp); putBoolean("lockPitch", lockPitch)
                                                    })
                                                },
                                                label = { Text("${sp}×", fontSize = 11.sp) }
                                            )
                                        }
                                        FilterChip(
                                            selected = lockPitch,
                                            onClick = {
                                                lockPitch = !lockPitch
                                                sendCmd(HiddenAudioService.CMD_SET_SPEED_PITCH, Bundle().apply {
                                                    putFloat("speed", speed); putBoolean("lockPitch", lockPitch)
                                                })
                                            },
                                            label = { Text(if (lockPitch) "Pitch Lock" else "Vinyl", fontSize = 11.sp) }
                                        )
                                    }
                                }

                                DeckTab.QUEUE -> {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("${selectedTrackNames.size} selected", color = InkMuted, fontSize = 11.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            TextButton(onClick = {
                                                selectedTrackNames = if (selectedTrackNames.size == orderedQueue.size) emptySet()
                                                else orderedQueue.map { it.name }.toSet()
                                            }) { Text("Toggle All", fontSize = 11.sp) }
                                            TextButton(onClick = {
                                                loopMode = if (loopMode == LoopMode.SELECTION) LoopMode.ALL else LoopMode.SELECTION
                                            }) {
                                                Text(
                                                    if (loopMode == LoopMode.SELECTION) "Loop All" else "Loop Selected",
                                                    color = accentSeed, fontSize = 11.sp, fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                    OutlinedTextField(
                                        value = queueFilter,
                                        onValueChange = { queueFilter = it },
                                        placeholder = { Text("Filter queue...", fontSize = 12.sp) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                                    )
                                    Column(modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                                        orderedQueue.filter {
                                            queueFilter.isBlank() || it.name.lowercase().contains(queueFilter.trim().lowercase())
                                        }.forEach { item ->
                                            val idx = orderedQueue.indexOf(item)
                                            val active = currentMediaName == item.name
                                            val selected = item.name in selectedTrackNames
                                            val rep = trackRepeatCounts[item.name] ?: 1
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 3.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(if (active) accentSeed.copy(alpha = 0.14f) else Color(0x33000000))
                                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Checkbox(
                                                    checked = selected,
                                                    onCheckedChange = {
                                                        selectedTrackNames = if (selected) selectedTrackNames - item.name else selectedTrackNames + item.name
                                                    }
                                                )
                                                Column(modifier = Modifier.weight(1f).clickable { playEntry(item) }) {
                                                    Text(
                                                        item.name.substringAfterLast('/'),
                                                        color = if (active) accentSeed else InkPrimary,
                                                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        "${if (item.compressionMethod == 0) "STORE" else "DEFLATE"} · ${ZipTools.formatBytes(item.uncompressedSize)}",
                                                        color = InkMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                                                    )
                                                }
                                                TextButton(onClick = {
                                                    val cycle = listOf(1, 2, 3, 5, 0)
                                                    val nextRep = cycle[(cycle.indexOf(rep) + 1) % cycle.size]
                                                    trackRepeatCounts = trackRepeatCounts + (item.name to nextRep)
                                                }) {
                                                    Text(if (rep == 0) "∞" else "${rep}×", color = if (rep != 1) accentSeed else InkMuted, fontSize = 11.sp)
                                                }
                                                IconButton(enabled = idx > 0, onClick = {
                                                    val mut = queueOrderNames.toMutableList()
                                                    val tmp = mut[idx - 1]; mut[idx - 1] = mut[idx]; mut[idx] = tmp
                                                    queueOrderNames = mut
                                                }) { Icon(Icons.Rounded.ArrowUpward, contentDescription = "Up", modifier = Modifier.size(16.dp)) }
                                                IconButton(enabled = idx < orderedQueue.lastIndex, onClick = {
                                                    val mut = queueOrderNames.toMutableList()
                                                    val tmp = mut[idx + 1]; mut[idx + 1] = mut[idx]; mut[idx] = tmp
                                                    queueOrderNames = mut
                                                }) { Icon(Icons.Rounded.ArrowDownward, contentDescription = "Down", modifier = Modifier.size(16.dp)) }
                                            }
                                        }
                                    }
                                }

                                DeckTab.DSP -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        EQ_PRESETS.keys.forEach { preset ->
                                            FilterChip(
                                                selected = eqPreset == preset,
                                                onClick = {
                                                    eqPreset = preset
                                                    val levels = EQ_PRESETS[preset] ?: shortArrayOf()
                                                    sendCmd(HiddenAudioService.CMD_SET_EQ, Bundle().apply {
                                                        putBoolean("enabled", preset != "Bypass")
                                                        putShortArray("levels", levels)
                                                    })
                                                },
                                                label = { Text(preset, fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                    fun pushDsp() {
                                        sendCmd(HiddenAudioService.CMD_SET_DSP, Bundle().apply {
                                            putInt("bass", bassStrength)
                                            putInt("virt", virtStrength)
                                            putInt("gainMb", preampMb)
                                            putBoolean("limiter", limiterOn)
                                        })
                                    }
                                    Text("Bass Boost (${bassStrength / 10}%)", color = InkMuted, fontSize = 11.sp)
                                    Slider(value = bassStrength.toFloat(), valueRange = 0f..1000f, onValueChange = { bassStrength = it.toInt(); pushDsp() })
                                    Text("Virtualizer (${virtStrength / 10}%)", color = InkMuted, fontSize = 11.sp)
                                    Slider(value = virtStrength.toFloat(), valueRange = 0f..1000f, onValueChange = { virtStrength = it.toInt(); pushDsp() })
                                    Text("Preamp Loudness (+${preampMb / 100} dB)", color = InkMuted, fontSize = 11.sp)
                                    Slider(value = preampMb.toFloat(), valueRange = 0f..1000f, onValueChange = { preampMb = it.toInt(); pushDsp() })
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                        Text("Dynamics Limiter (API 28+)", color = InkPrimary, fontSize = 12.sp)
                                        Switch(checked = limiterOn, onCheckedChange = { limiterOn = it; pushDsp() })
                                    }
                                }

                                DeckTab.MARKS -> {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = {
                                            abA = positionMs
                                            sendCmd(HiddenAudioService.CMD_SET_AB_LOOP, Bundle().apply { putLong("aMs", abA ?: -1L); putLong("bMs", abB ?: -1L) })
                                        }) { Text(if (abA != null) "A ${ZipTools.formatTimeMs(abA!!)}" else "Set A", fontSize = 11.sp) }
                                        OutlinedButton(onClick = {
                                            abB = positionMs
                                            sendCmd(HiddenAudioService.CMD_SET_AB_LOOP, Bundle().apply { putLong("aMs", abA ?: 0L); putLong("bMs", abB ?: -1L) })
                                        }) { Text(if (abB != null) "B ${ZipTools.formatTimeMs(abB!!)}" else "Set B", fontSize = 11.sp) }
                                        TextButton(onClick = {
                                            abA = null; abB = null
                                            sendCmd(HiddenAudioService.CMD_SET_AB_LOOP, Bundle().apply { putLong("aMs", -1L); putLong("bMs", -1L) })
                                        }) { Text("Clear", fontSize = 11.sp) }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text("Sleep Timer", color = InkMuted, fontSize = 11.sp)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("Off" to (0 to false), "5m" to (5 to false), "15m" to (15 to false), "30m" to (30 to false), "60m" to (60 to false), "End" to (0 to true)).forEach { (lbl, pair) ->
                                            FilterChip(
                                                selected = sleepLabel == lbl,
                                                onClick = {
                                                    sleepLabel = lbl
                                                    sendCmd(HiddenAudioService.CMD_SET_SLEEP, Bundle().apply { putInt("minutes", pair.first); putBoolean("onEnd", pair.second) })
                                                },
                                                label = { Text(lbl, fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Bookmarks (${bookmarks.size})", color = InkPrimary, fontSize = 12.sp)
                                        TextButton(enabled = currentMediaName != null, onClick = {
                                            val name = currentMediaName ?: return@TextButton
                                            bookmarks = listOf(Bookmark(System.currentTimeMillis(), name, positionMs)) + bookmarks
                                        }) { Text("+ Mark", color = accentSeed, fontSize = 11.sp) }
                                    }
                                    bookmarks.take(4).forEach { bm ->
                                        Row(Modifier.fillMaxWidth().clickable { controller?.seekTo(bm.posMs) }.padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("${ZipTools.formatTimeMs(bm.posMs)}  ${bm.entryName.substringAfterLast('/')}", color = InkPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                            Text("×", color = InkMuted, modifier = Modifier.clickable { bookmarks = bookmarks.filter { it.id != bm.id } }.padding(horizontal = 8.dp))
                                        }
                                    }
                                }

                                DeckTab.FINISH -> {
                                    Text("Dynamic Accent Theme", color = InkPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        AccentPalette.forEach { (label, col) ->
                                            Surface(
                                                color = if (accentSeed == col) col.copy(alpha = 0.2f) else Color(0x14FFFFFF),
                                                shape = RoundedCornerShape(12.dp),
                                                border = BorderStroke(1.dp, if (accentSeed == col) col else Color.Transparent),
                                                modifier = Modifier.clickable { accentSeed = col }
                                            ) {
                                                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Box(Modifier.size(12.dp).clip(CircleShape).background(col))
                                                    Text(label, color = InkPrimary, fontSize = 11.sp)
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("Ultra-Low Battery Eco Mode", color = InkPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                            Text("Bypasses hardware DSP wake-ups and slows UI polling.", color = InkMuted, fontSize = 11.sp)
                                        }
                                        Switch(checked = ecoMode, onCheckedChange = {
                                            ecoMode = it
                                            sendCmd(HiddenAudioService.CMD_SET_ECO, Bundle().apply { putBoolean("eco", it) })
                                        })
                                    }
                                }
                            }
                        }
                    }
                }

                // Public Archiver Workspace (strictly zero mention of concealed features)
                if (archiveName == null && entries.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(28.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(accentSeed.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.FolderZip, contentDescription = null, tint = accentSeed, modifier = Modifier.size(34.dp))
                        }
                        Spacer(Modifier.height(20.dp))
                        Text("Precision Archive\nEngineering.", color = InkPrimary, fontSize = 30.sp, lineHeight = 34.sp, fontWeight = FontWeight.ExtraBold)
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Zero-extraction Central Directory indexing, CRC-32 verification, duplicate detection, and smart STORE/DEFLATE packing.",
                            color = InkMuted, fontSize = 13.sp, lineHeight = 20.sp
                        )
                        Spacer(Modifier.height(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { openZipLauncher.launch(arrayOf("application/zip", "*/*")) },
                                colors = ButtonDefaults.buttonColors(containerColor = accentSeed, contentColor = Color(0xFF0B0B0D)),
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("Open .zip", fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = { archiveName = "new_archive.zip"; statusText = "Created empty container." },
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("New Container", color = InkPrimary) }
                        }
                    }
                } else {
                    // Pro Toolbar
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Text(archiveName ?: "new_archive.zip", color = InkPrimary, fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${entries.size} entries · ${parseMs} ms index", color = InkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilledTonalButton(onClick = { addFilesLauncher.launch(arrayOf("*/*")) }) { Text("Add Files", fontSize = 11.sp) }
                            FilledTonalButton(onClick = { showFolderDialog = true }) { Text("Folder", fontSize = 11.sp) }
                            FilledTonalButton(onClick = {
                                scope.launch {
                                    isBusy = true
                                    val report = withContext(Dispatchers.IO) { ZipTools.verifyIntegrity(context.contentResolver, archiveUri, entries) }
                                    statusText = if (report.failedNames.isEmpty()) "CRC-32 OK: ${report.passed}/${report.totalChecked} (${report.elapsedMs} ms)"
                                    else "CRC Alert: ${report.failedNames.size} failed"
                                    isBusy = false
                                }
                            }) { Text("Verify", fontSize = 11.sp) }
                            FilledTonalButton(onClick = {
                                var changed = 0
                                entries = entries.map { e ->
                                    if (e.isDirectory) e else {
                                        val target = if (ZipTools.isIncompressible(e.name)) 0 else 8
                                        if (e.compressionMethod != target) { changed++; e.copy(compressionMethod = target) } else e
                                    }
                                }
                                statusText = if (changed == 0) "Already optimally packed." else "Optimized $changed entry(s). Tap Save to write."
                            }) { Text("Optimize", fontSize = 11.sp) }
                            FilledTonalButton(onClick = { showDuplicates = !showDuplicates }) { Text("Dupes (${duplicates.size})", fontSize = 11.sp) }
                            FilledTonalButton(onClick = { saveManifestLauncher.launch("${(archiveName ?: "archive").removeSuffix(".zip")}_manifest.json") }) { Text("JSON", fontSize = 11.sp) }
                            Button(
                                onClick = { saveZipLauncher.launch(archiveName ?: "archive.zip") },
                                colors = ButtonDefaults.buttonColors(containerColor = accentSeed, contentColor = Color(0xFF0B0B0D))
                            ) { Text("Save .zip", fontWeight = FontWeight.Bold, fontSize = 11.sp) }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Search archive...", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { sortKey = SortKey.entries[(sortKey.ordinal + 1) % SortKey.entries.size] }) {
                                Text(sortKey.label, color = accentSeed, fontSize = 12.sp)
                            }
                        }
                    }

                    if (statusText != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(accentSeed.copy(alpha = 0.12f))
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(statusText!!, color = accentSeed, fontSize = 11.sp, maxLines = 2)
                        }
                    }

                    if (showDuplicates) {
                        Surface(color = ObsidianSurface, modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), shape = RoundedCornerShape(12.dp)) {
                            Column(Modifier.padding(10.dp)) {
                                if (duplicates.isEmpty()) Text("No duplicate CRC-32 payloads detected.", color = InkMuted, fontSize = 11.sp)
                                else duplicates.forEach { g ->
                                    Text("CRC ${ZipTools.formatCrc32(g.crc32)} · ${ZipTools.formatBytes(g.size)}: ${g.names.joinToString(", ")}", color = InkPrimary, fontSize = 11.sp)
                                }
                            }
                        }
                    }

                    if (isBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = accentSeed)

                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(visibleEntries, key = { it.name }) { entry ->
                            Surface(
                                color = ObsidianSurface,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, Hairline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (!entry.isDirectory) {
                                            if (isDeckOpen && entry.isAudio) {
                                                playEntry(entry)
                                            } else {
                                                extractTarget = entry
                                                extractLauncher.launch(entry.name.substringAfterLast('/'))
                                            }
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        if (entry.isDirectory) Icons.Rounded.Folder else Icons.Rounded.InsertDriveFile,
                                        contentDescription = null,
                                        tint = if (entry.isDirectory) accentSeed else InkMuted,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(entry.name, color = InkPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            if (entry.isDirectory) "Directory"
                                            else "${ZipTools.formatBytes(entry.uncompressedSize)} · ${if (entry.compressionMethod == 0) "STORE" else "DEFLATE"} · ${ZipTools.formatCrc32(entry.crc32)}",
                                            color = InkMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    IconButton(onClick = { renameTarget = entry; renameText = entry.name }) {
                                        Icon(Icons.Rounded.Edit, contentDescription = "Rename", tint = InkMuted, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = { entries = entries.filter { it.name != entry.name } }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (showFolderDialog) {
                AlertDialog(
                    onDismissRequest = { showFolderDialog = false },
                    title = { Text("New Folder") },
                    text = { OutlinedTextField(value = newFolderText, onValueChange = { newFolderText = it }, placeholder = { Text("Folder name") }, singleLine = true) },
                    confirmButton = {
                        TextButton(onClick = {
                            val clean = newFolderText.trim().trim('/')
                            if (clean.isNotEmpty()) {
                                val dirPath = "$clean/"
                                if (entries.none { it.name == dirPath }) {
                                    entries = listOf(ZipMetaEntry(dirPath, true, 0, 0L, 0L, 0L, -1L, 0L, false)) + entries
                                }
                            }
                            newFolderText = ""; showFolderDialog = false
                        }) { Text("Create") }
                    },
                    dismissButton = { TextButton(onClick = { showFolderDialog = false }) { Text("Cancel") } }
                )
            }

            if (renameTarget != null) {
                val target = renameTarget!!
                AlertDialog(
                    onDismissRequest = { renameTarget = null },
                    title = { Text("Rename Entry") },
                    text = { OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true) },
                    confirmButton = {
                        TextButton(onClick = {
                            val clean = renameText.trim().trimStart('/')
                            if (clean.isNotEmpty()) {
                                val finalName = if (target.isDirectory && !clean.endsWith('/')) "$clean/" else clean
                                entries = entries.map { if (it.name == target.name) it.copy(name = finalName, isAudio = checkIsAudio(finalName)) else it }
                            }
                            renameTarget = null
                        }) { Text("Rename") }
                    },
                    dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
                )
            }
        }
    }
}
