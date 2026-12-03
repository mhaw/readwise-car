package io.github.mhaw.readwisecar.ui

import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import io.github.mhaw.readwisecar.ReadwiseCarApp
import io.github.mhaw.readwisecar.data.ArticleEntity
import io.github.mhaw.readwisecar.data.ReadwiseSyncWorker
import io.github.mhaw.readwisecar.tts.KokoroModelManager
import io.github.mhaw.readwisecar.tts.SherpaKokoroSynthesizer
import io.github.mhaw.readwisecar.tts.VoiceConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as ReadwiseCarApp

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    CompanionScreen(
                        app = app,
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

private fun formatVoiceLabel(voice: Voice): String {
    val region = voice.locale.displayCountry.ifBlank { voice.locale.displayLanguage }
    val quality = when {
        voice.quality >= Voice.QUALITY_VERY_HIGH -> "Very High"
        voice.quality >= Voice.QUALITY_HIGH -> "High"
        else -> "Standard"
    }
    val shortId = voice.name.substringAfter("-x-", voice.name).removeSuffix("-local")
    return "$region · $quality ($shortId)"
}

private fun formatLastSynced(epochMs: Long): String {
    if (epochMs <= 0L) return "Never"
    val diffMin = ((System.currentTimeMillis() - epochMs) / 60_000L).coerceAtLeast(0L)
    return when {
        diffMin < 1L -> "Just now"
        diffMin < 60L -> "${diffMin}m ago"
        diffMin < 24L * 60L -> "${diffMin / 60L}h ago"
        else -> "${diffMin / (24L * 60L)}d ago"
    }
}

private fun formatReadyMeta(doc: ArticleEntity): String {
    val folder = when (doc.location) {
        "shortlist" -> "Shortlist"
        "later" -> "Later"
        "new" -> "Inbox"
        "feed" -> "Feed"
        else -> "Readwise"
    }
    val source = doc.siteName.trim()
    val author = doc.author.trim()
    val byline = when {
        source.isNotBlank() && author.isNotBlank() && !source.equals(author, ignoreCase = true) ->
            "$source · $author"
        source.isNotBlank() -> source
        author.isNotBlank() -> author
        else -> ""
    }
    val mins = (doc.wordCount / 200).coerceAtLeast(1)
    val pct = (doc.readingProgress * 100).toInt()
    val parts = mutableListOf(folder)
    if (byline.isNotBlank()) parts += byline
    parts += "${mins}m"
    if (pct in 1..99) parts += "$pct%"
    return parts.joinToString(" · ")
}

@Composable
private fun CompanionScreen(app: ReadwiseCarApp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var token by remember { mutableStateOf(app.tokenStore.apiToken) }
    var autoSyncEnabled by remember { mutableStateOf(app.tokenStore.autoSyncEnabled) }
    var lastSyncedAtMs by remember { mutableLongStateOf(app.tokenStore.lastSyncedAtMs) }
    var autoAdvance by remember { mutableStateOf(app.tokenStore.autoAdvance) }
    var carSpeed by remember { mutableFloatStateOf(app.tokenStore.playbackSpeed) }
    var baseRate by remember { mutableFloatStateOf(app.tokenStore.ttsBaseRate) }
    var pitch by remember { mutableFloatStateOf(app.tokenStore.voicePitch) }

    var ttsEngine by remember { mutableStateOf(app.tokenStore.ttsEngine) }
    var kokoroInstalled by remember { mutableStateOf(KokoroModelManager.isModelInstalled(context)) }
    var kokoroSpeakerId by remember { mutableIntStateOf(app.tokenStore.kokoroSpeakerId) }
    var kokoroMenuExpanded by remember { mutableStateOf(false) }
    val dlState by KokoroModelManager.downloadState.collectAsState()
    var isTestingKokoro by remember { mutableStateOf(false) }

    var selectedVoiceName by remember { mutableStateOf(app.tokenStore.voiceName) }
    var voiceMenuExpanded by remember { mutableStateOf(false) }
    var availableVoices by remember { mutableStateOf<List<Voice>>(emptyList()) }
    var previewTts by remember { mutableStateOf<TextToSpeech?>(null) }

    val kokoroPreviewSynth = remember { SherpaKokoroSynthesizer(context.applicationContext) }
    var previewPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    var status by remember { mutableStateOf("Ready to sync") }
    val manualWorkInfos by remember(context) {
        ReadwiseSyncWorker.observeManualSync(context)
    }.collectAsState(initial = emptyList())
    val manualWork = manualWorkInfos.firstOrNull()
    val isSyncing = manualWork != null && !manualWork.state.isFinished
    var trackedSyncId by remember { mutableStateOf<UUID?>(null) }

    val totalCount by app.repository.observeCounts().collectAsState(initial = 0)
    val cachedCount by app.repository.observeCachedHtmlCount().collectAsState(initial = 0)
    val readyArticles by app.repository.observeReadyQueue().collectAsState(initial = emptyList())
    var showAllReady by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        var ttsInstance: TextToSpeech? = null
        ttsInstance = TextToSpeech(context.applicationContext) { initStatus ->
            if (initStatus == TextToSpeech.SUCCESS) {
                val voices = runCatching { ttsInstance?.voices }.getOrNull().orEmpty()
                    .filter {
                        it.locale.language.equals("en", ignoreCase = true) &&
                            !it.isNetworkConnectionRequired
                    }
                    .sortedWith(
                        compareByDescending<Voice> { it.quality }
                            .thenBy { if (it.locale.country.equals("US", ignoreCase = true)) 0 else 1 }
                            .thenBy { it.name }
                    )
                availableVoices = voices
                previewTts = ttsInstance
            }
        }
        onDispose {
            runCatching { previewPlayer?.release() }
            previewPlayer = null
            kokoroPreviewSynth.release()
            ttsInstance?.stop()
            ttsInstance?.shutdown()
        }
    }

    fun clearTtsAudioCache() {
        scope.launch(Dispatchers.IO) {
            File(app.cacheDir, "tts").deleteRecursively()
        }
    }

    LaunchedEffect(dlState.completedAtMs) {
        if (dlState.completedAtMs > 0L && !kokoroInstalled) {
            val installedNow = KokoroModelManager.isModelInstalled(context)
            kokoroInstalled = installedNow
            if (installedNow) {
                app.tokenStore.ttsEngine = "kokoro"
                ttsEngine = "kokoro"
                clearTtsAudioCache()
                status = "Kokoro-82M installed and active."
            }
        }
    }

    LaunchedEffect(dlState.error) {
        dlState.error?.let { errMsg ->
            status = "Model download failed: $errMsg"
        }
    }

    LaunchedEffect(manualWork?.id, manualWork?.state, manualWork?.progress) {
        val info = manualWork ?: return@LaunchedEffect
        if (!info.state.isFinished) {
            trackedSyncId = info.id
        }
        if (trackedSyncId != info.id) return@LaunchedEffect

        when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                status = "Sync queued..."
            }
            WorkInfo.State.RUNNING -> {
                status = info.progress.getString(ReadwiseSyncWorker.KEY_STATUS) ?: "Syncing..."
            }
            WorkInfo.State.SUCCEEDED -> {
                lastSyncedAtMs = app.tokenStore.lastSyncedAtMs
                status = info.outputData.getString(ReadwiseSyncWorker.KEY_STATUS)
                    ?: "Sync complete."
            }
            WorkInfo.State.FAILED -> {
                val err = info.outputData.getString(ReadwiseSyncWorker.KEY_ERROR)
                    ?: "Sync failed."
                status = "Error: $err"
            }
            WorkInfo.State.CANCELLED -> {
                status = "Sync cancelled."
            }
        }
    }

    fun speakAndroidPreview() {
        val tts = previewTts ?: return
        val chosen = availableVoices.firstOrNull { it.name == selectedVoiceName }
            ?: availableVoices.firstOrNull()
        chosen?.let { tts.voice = it }
        tts.setSpeechRate((baseRate * carSpeed).coerceIn(0.6f, 2.2f))
        tts.setPitch(pitch.coerceIn(0.75f, 1.25f))
        tts.speak(
            "Your Readwise articles are ready for the drive. You can rewind fifteen seconds, skip forward thirty seconds, or tap speed right on your car display.",
            TextToSpeech.QUEUE_FLUSH,
            null,
            "preview_voice"
        )
    }

    fun speakKokoroPreview() {
        if (!kokoroInstalled || isTestingKokoro) return
        isTestingKokoro = true
        status = "Generating Kokoro neural voice preview..."
        scope.launch {
            val previewFile = File(app.cacheDir, "kokoro_preview.wav")
            previewFile.delete()
            val result = runCatching {
                kokoroPreviewSynth.synthesize(
                    text = "Good news: your Readwise articles are ready for the drive with local Kokoro neural narration.",
                    outFile = previewFile,
                    config = VoiceConfig(
                        engine = "kokoro",
                        kokoroSpeakerId = kokoroSpeakerId,
                        speechRate = baseRate
                    )
                )
            }
            result.onSuccess { wav ->
                withContext(Dispatchers.Main) {
                    runCatching { previewPlayer?.release() }
                    val mp = MediaPlayer().apply {
                        setDataSource(wav.absolutePath)
                        prepare()
                        playbackParams = playbackParams.setSpeed(carSpeed.coerceIn(0.5f, 2.0f))
                        setOnCompletionListener {
                            it.release()
                            if (previewPlayer === it) previewPlayer = null
                        }
                        start()
                    }
                    previewPlayer = mp
                    status = "Playing Kokoro preview (${KokoroModelManager.labelForSpeaker(kokoroSpeakerId)})."
                }
            }.onFailure { err ->
                status = "Kokoro preview error: ${err.message}"
            }
            isTestingKokoro = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Readwise Car", style = MaterialTheme.typography.headlineSmall)

        // Readwise Sync Section
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("Readwise Token (readwise.io/access_token)") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    app.tokenStore.apiToken = token
                    ReadwiseSyncWorker.syncSchedule(context, autoSyncEnabled)
                    status = "Token saved locally."
                }
            ) {
                Text("Save Token")
            }

            Button(
                enabled = !isSyncing,
                onClick = {
                    app.tokenStore.apiToken = token
                    ReadwiseSyncWorker.syncSchedule(context, autoSyncEnabled)
                    trackedSyncId = ReadwiseSyncWorker.enqueueNow(context)
                    status = "Sync queued..."
                }
            ) {
                Text(if (isSyncing) "Syncing..." else "Sync Now")
            }
        }

        Text("Library: $totalCount articles ($cachedCount cached offline)")
        Text(
            "Last synced: ${formatLastSynced(lastSyncedAtMs)}",
            style = MaterialTheme.typography.bodySmall
        )
        Text("Status: $status", style = MaterialTheme.typography.bodyMedium)

        HorizontalDivider()

        // Ready for Listening Queue (mirrors Android Auto's Ready tab)
        Text(
            "Ready for Listening (${readyArticles.size})",
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            "Offline-cached articles queued for instant car playback (Shortlist -> Later -> Inbox -> Feed).",
            style = MaterialTheme.typography.bodySmall
        )
        if (readyArticles.isEmpty()) {
            Text(
                "No articles cached offline yet. Tap Sync Now on Wi-Fi to load your drive queue.",
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            val visibleQueue = if (showAllReady) readyArticles else readyArticles.take(5)
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    visibleQueue.forEachIndexed { idx, doc ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${idx + 1}. ${doc.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = formatReadyMeta(doc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (idx < visibleQueue.lastIndex) {
                            HorizontalDivider()
                        }
                    }
                }
            }
            if (readyArticles.size > 5) {
                OutlinedButton(
                    onClick = { showAllReady = !showAllReady }
                ) {
                    Text(
                        if (showAllReady) {
                            "Show fewer"
                        } else {
                            "Show all ${readyArticles.size} ready articles"
                        }
                    )
                }
            }
        }

        HorizontalDivider()

        // Voice Engine Switcher
        Text("Voice Engine", style = MaterialTheme.typography.titleMedium)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val isKokoro = ttsEngine == "kokoro"
            if (isKokoro) {
                Button(
                    onClick = {},
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Kokoro Neural")
                }
            } else {
                OutlinedButton(
                    onClick = {
                        ttsEngine = "kokoro"
                        app.tokenStore.ttsEngine = "kokoro"
                        status = if (kokoroInstalled) {
                            "Switched to local Kokoro-82M neural voice."
                        } else {
                            "Download the Kokoro-82M model below to activate neural voices."
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Kokoro Neural")
                }
            }

            if (!isKokoro) {
                Button(
                    onClick = {},
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Android TTS")
                }
            } else {
                OutlinedButton(
                    onClick = {
                        ttsEngine = "android"
                        app.tokenStore.ttsEngine = "android"
                        status = "Switched to Android System TTS."
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Android TTS")
                }
            }
        }

        if (ttsEngine == "kokoro") {
            if (!kokoroInstalled) {
                Text(
                    "Kokoro-82M runs 100% offline on your Pixel (~98 MB one-time Wi-Fi download, 11 US & UK neural voices).",
                    style = MaterialTheme.typography.bodySmall
                )

                if (dlState.isDownloading) {
                    LinearProgressIndicator(
                        progress = { dlState.progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(dlState.status, style = MaterialTheme.typography.bodySmall)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        enabled = !dlState.isDownloading,
                        onClick = {
                            status = "Downloading Kokoro-82M in background..."
                            KokoroModelManager.startDownload(context)
                        }
                    ) {
                        Text(if (dlState.isDownloading) "Downloading..." else "Download Kokoro Model (~98 MB)")
                    }

                    if (dlState.isDownloading) {
                        OutlinedButton(
                            onClick = {
                                KokoroModelManager.cancelDownload()
                                status = "Kokoro download canceled."
                            }
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            } else {
                Text(
                    "Kokoro-82M Ready (100% offline, car-warmed EQ). Try Bella, Sarah, Michael, or George for warmer tones.",
                    style = MaterialTheme.typography.bodySmall
                )

                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { kokoroMenuExpanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Speaker: ${KokoroModelManager.labelForSpeaker(kokoroSpeakerId)}")
                    }
                    DropdownMenu(
                        expanded = kokoroMenuExpanded,
                        onDismissRequest = { kokoroMenuExpanded = false }
                    ) {
                        KokoroModelManager.ENGLISH_VOICES.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    kokoroSpeakerId = option.sid
                                    app.tokenStore.kokoroSpeakerId = option.sid
                                    kokoroMenuExpanded = false
                                    clearTtsAudioCache()
                                    status = "Kokoro voice set to ${option.label}."
                                }
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        enabled = !isTestingKokoro,
                        onClick = { speakKokoroPreview() }
                    ) {
                        Text(if (isTestingKokoro) "Synthesizing..." else "Test Kokoro Voice")
                    }

                    OutlinedButton(
                        enabled = !isTestingKokoro,
                        onClick = {
                            kokoroPreviewSynth.release()
                            KokoroModelManager.deleteModel(context)
                            kokoroInstalled = false
                            ttsEngine = "android"
                            app.tokenStore.ttsEngine = "android"
                            clearTtsAudioCache()
                            status = "Deleted Kokoro model (~98 MB freed)."
                        }
                    ) {
                        Text("Delete Model")
                    }
                }
            }
        } else {
            val activeVoiceLabel = availableVoices
                .firstOrNull { it.name == selectedVoiceName }
                ?.let(::formatVoiceLabel)
                ?: "Auto (Best local English voice)"

            Box(modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { voiceMenuExpanded = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Voice: $activeVoiceLabel")
                }
                DropdownMenu(
                    expanded = voiceMenuExpanded,
                    onDismissRequest = { voiceMenuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Auto (Best local English voice)") },
                        onClick = {
                            selectedVoiceName = ""
                            app.tokenStore.voiceName = ""
                            voiceMenuExpanded = false
                            clearTtsAudioCache()
                            status = "Voice set to Auto."
                        }
                    )
                    availableVoices.forEach { voice ->
                        DropdownMenuItem(
                            text = { Text(formatVoiceLabel(voice)) },
                            onClick = {
                                selectedVoiceName = voice.name
                                app.tokenStore.voiceName = voice.name
                                voiceMenuExpanded = false
                                clearTtsAudioCache()
                                status = "Voice set to ${formatVoiceLabel(voice)}."
                            }
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    enabled = previewTts != null,
                    onClick = { speakAndroidPreview() }
                ) {
                    Text("Test Voice")
                }

                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                        }.onFailure {
                            status = "Open Android Settings -> System -> Languages -> Text-to-speech."
                        }
                    }
                ) {
                    Text("More Pixel Voices")
                }
            }
        }

        HorizontalDivider()

        // Default Car Speed Presets (matches Android Auto player button)
        Text("Car Speed: ${carSpeed}x", style = MaterialTheme.typography.bodyMedium)
        val speedRows = listOf(listOf(0.8f, 1.0f, 1.2f), listOf(1.5f, 1.8f, 2.0f))
        speedRows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEach { preset ->
                    val isSelected = kotlin.math.abs(carSpeed - preset) < 0.05f
                    if (isSelected) {
                        Button(
                            onClick = {
                                carSpeed = preset
                                app.tokenStore.playbackSpeed = preset
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("${preset}x")
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                carSpeed = preset
                                app.tokenStore.playbackSpeed = preset
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("${preset}x")
                        }
                    }
                }
            }
        }

        // Base Narration Pace Slider (applies to both Kokoro and Android TTS)
        Column {
            Text(
                text = String.format(Locale.US, "Narration Pace (natural cadence): %.2fx", baseRate),
                style = MaterialTheme.typography.bodyMedium
            )
            Slider(
                value = baseRate,
                onValueChange = { raw ->
                    baseRate = (raw * 20f).roundToInt() / 20f
                },
                onValueChangeFinished = {
                    app.tokenStore.ttsBaseRate = baseRate
                    clearTtsAudioCache()
                    status = String.format(Locale.US, "Narration pace set to %.2fx.", baseRate)
                },
                valueRange = 0.75f..1.20f
            )
        }

        if (ttsEngine != "kokoro") {
            Column {
                Text(
                    text = String.format(Locale.US, "Voice Pitch (lower = warmer): %.2f", pitch),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = pitch,
                    onValueChange = { raw ->
                        pitch = (raw * 20f).roundToInt() / 20f
                    },
                    onValueChangeFinished = {
                        app.tokenStore.voicePitch = pitch
                        clearTtsAudioCache()
                        status = String.format(Locale.US, "Voice pitch set to %.2f.", pitch)
                    },
                    valueRange = 0.80f..1.15f
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Auto-sync before drive (Wi-Fi + on car connect)",
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = autoSyncEnabled,
                onCheckedChange = { enabled ->
                    autoSyncEnabled = enabled
                    app.tokenStore.autoSyncEnabled = enabled
                    ReadwiseSyncWorker.syncSchedule(context, enabled)
                    status = if (enabled) {
                        "Auto-sync enabled (every 6h on Wi-Fi + on Android Auto connect)."
                    } else {
                        "Auto-sync disabled."
                    }
                }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Auto-advance to next article")
            Switch(
                checked = autoAdvance,
                onCheckedChange = { enabled ->
                    autoAdvance = enabled
                    app.tokenStore.autoAdvance = enabled
                }
            )
        }

        OutlinedButton(
            onClick = {
                scope.launch(Dispatchers.IO) {
                    File(app.cacheDir, "tts").deleteRecursively()
                    withContext(Dispatchers.Main) {
                        status = "Cleared cached TTS audio files."
                    }
                }
            }
        ) {
            Text("Clear Audio Cache")
        }

        HorizontalDivider()

        Text(
            "Voice & car controls: Open the Ready tab on Android Auto for your offline queue, or say \"Hey Google, play my queue on Readwise Car\" / \"play Shortlist on Readwise Car\". Rewind 15s and Forward 30s cross sections seamlessly.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}
