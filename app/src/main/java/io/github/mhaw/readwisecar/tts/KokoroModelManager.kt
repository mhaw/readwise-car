package io.github.mhaw.readwisecar.tts

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class KokoroVoiceOption(val sid: Int, val label: String)

data class KokoroDownloadState(
    val isDownloading: Boolean = false,
    val progress: Float = 0f,
    val status: String = "",
    val error: String? = null,
    val completedAtMs: Long = 0L
)

object KokoroModelManager {
    const val MODEL_DIR_NAME = "kokoro-int8-en-v0_19"
    const val MODEL_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2"

    val ENGLISH_VOICES: List<KokoroVoiceOption> = listOf(
        KokoroVoiceOption(0, "Default (US Female)"),
        KokoroVoiceOption(1, "Bella (US Female)"),
        KokoroVoiceOption(2, "Nicole (US Female)"),
        KokoroVoiceOption(3, "Sarah (US Female)"),
        KokoroVoiceOption(4, "Sky (US Female)"),
        KokoroVoiceOption(5, "Adam (US Male)"),
        KokoroVoiceOption(6, "Michael (US Male)"),
        KokoroVoiceOption(7, "Emma (UK Female)"),
        KokoroVoiceOption(8, "Isabella (UK Female)"),
        KokoroVoiceOption(9, "George (UK Male)"),
        KokoroVoiceOption(10, "Lewis (UK Male)")
    )

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeDownloadJob: Job? = null
    private val _downloadState = MutableStateFlow(KokoroDownloadState())
    val downloadState: StateFlow<KokoroDownloadState> = _downloadState.asStateFlow()

    val modelGeneration = AtomicLong(0L)
    private val resetListeners = CopyOnWriteArraySet<() -> Unit>()

    fun registerResetListener(listener: () -> Unit) {
        resetListeners.add(listener)
    }

    fun unregisterResetListener(listener: () -> Unit) {
        resetListeners.remove(listener)
    }

    private fun notifyModelChanged() {
        modelGeneration.incrementAndGet()
        resetListeners.forEach { listener ->
            runCatching { listener() }
        }
    }

    fun labelForSpeaker(sid: Int): String =
        ENGLISH_VOICES.firstOrNull { it.sid == sid }?.label ?: ENGLISH_VOICES[1].label

    fun modelRootDir(context: Context): File = File(context.filesDir, "tts_models")

    fun modelDir(context: Context): File = File(modelRootDir(context), MODEL_DIR_NAME)

    fun isModelInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        return File(dir, "model.int8.onnx").let { it.exists() && it.length() > 10_000_000L } &&
            File(dir, "voices.bin").let { it.exists() && it.length() > 1_000L } &&
            File(dir, "tokens.txt").exists() &&
            File(dir, "espeak-ng-data").isDirectory
    }

    @Synchronized
    fun startDownload(context: Context) {
        if (activeDownloadJob?.isActive == true) return
        val appCtx = context.applicationContext
        _downloadState.value = KokoroDownloadState(
            isDownloading = true,
            progress = 0.02f,
            status = "Starting download..."
        )
        activeDownloadJob = managerScope.launch {
            try {
                val res = downloadAndExtract(appCtx) { msg, prog ->
                    _downloadState.value = _downloadState.value.copy(
                        isDownloading = true,
                        progress = prog,
                        status = msg,
                        error = null
                    )
                }
                res.onSuccess {
                    notifyModelChanged()
                    _downloadState.value = KokoroDownloadState(
                        isDownloading = false,
                        progress = 1f,
                        status = "Kokoro-82M ready (100% offline).",
                        error = null,
                        completedAtMs = System.currentTimeMillis()
                    )
                }.onFailure { err ->
                    _downloadState.value = KokoroDownloadState(
                        isDownloading = false,
                        progress = 0f,
                        status = "",
                        error = err.message ?: "Model download failed."
                    )
                }
            } catch (_: CancellationException) {
                _downloadState.value = KokoroDownloadState(
                    isDownloading = false,
                    progress = 0f,
                    status = "Download canceled."
                )
            } finally {
                synchronized(this@KokoroModelManager) {
                    activeDownloadJob = null
                }
            }
        }
    }

    @Synchronized
    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        _downloadState.value = KokoroDownloadState(
            isDownloading = false,
            progress = 0f,
            status = "Download canceled."
        )
    }

    fun deleteModel(context: Context) {
        cancelDownload()
        val appCtx = context.applicationContext
        modelDir(appCtx).deleteRecursively()
        File(appCtx.cacheDir, "kokoro_download.tar.bz2").delete()
        File(appCtx.filesDir, "tts_models_staging").deleteRecursively()
        notifyModelChanged()
        _downloadState.value = KokoroDownloadState()
    }

    private fun openHttpsFollowingRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        repeat(6) {
            val parsed = URL(currentUrl)
            require(parsed.protocol.equals("https", ignoreCase = true)) {
                "Only HTTPS model downloads are permitted."
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                setRequestProperty("User-Agent", "ReadwiseCar-AndroidAuto/1.2")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val nextLocation = conn.getHeaderField("Location")
                    ?: error("Redirect without Location header")
                conn.disconnect()
                currentUrl = URL(parsed, nextLocation).toString()
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    error("Download failed (HTTP $code)")
                }
                return conn
            }
        }
        error("Too many redirects while downloading Kokoro model")
    }

    suspend fun downloadAndExtract(
        context: Context,
        onProgress: (status: String, progress: Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val archiveFile = File(context.cacheDir, "kokoro_download.tar.bz2")
        val stagingDir = File(context.filesDir, "tts_models_staging")
        try {
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            onProgress("Connecting to GitHub Releases...", 0.02f)
            val conn = openHttpsFollowingRedirects(MODEL_URL)
            try {
                val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: 103_248_205L
                conn.inputStream.use { input ->
                    FileOutputStream(archiveFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        var lastReport = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReport >= 512 * 1024 || downloaded >= totalBytes) {
                                lastReport = downloaded
                                val mbDone = downloaded / (1024f * 1024f)
                                val mbTotal = totalBytes / (1024f * 1024f)
                                val frac = (downloaded.toFloat() / totalBytes.toFloat())
                                    .coerceIn(0f, 1f) * 0.72f
                                onProgress(
                                    String.format(Locale.US, "Downloading Kokoro-82M: %.1f / %.1f MB", mbDone, mbTotal),
                                    frac
                                )
                            }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            onProgress("Extracting neural model & phonemizer...", 0.78f)
            val stagingCanonical = stagingDir.canonicalPath
            var extractedEntries = 0
            FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    BZip2CompressorInputStream(bis).use { bzIn ->
                        TarArchiveInputStream(bzIn).use { tarIn ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val entry = tarIn.nextEntry ?: break
                                if (entry.isSymbolicLink || entry.isLink) continue

                                val outFile = File(stagingDir, entry.name)
                                val outCanonical = outFile.canonicalPath
                                if (
                                    !outCanonical.startsWith(stagingCanonical + File.separator) &&
                                    outCanonical != stagingCanonical
                                ) {
                                    throw SecurityException("Blocked unsafe archive path: ${entry.name}")
                                }

                                if (entry.isDirectory) {
                                    outFile.mkdirs()
                                } else if (entry.isFile) {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos ->
                                        while (true) {
                                            coroutineContext.ensureActive()
                                            val n = tarIn.read(buf)
                                            if (n < 0) break
                                            fos.write(buf, 0, n)
                                        }
                                    }
                                }
                                extractedEntries++
                                if (extractedEntries % 40 == 0) {
                                    val extractFrac = (0.78f + (extractedEntries / 800f).coerceAtMost(0.18f))
                                    onProgress("Extracting voice files ($extractedEntries)...", extractFrac)
                                }
                            }
                        }
                    }
                }
            }

            val stagedModel = File(stagingDir, MODEL_DIR_NAME)
            require(File(stagedModel, "model.int8.onnx").exists()) {
                "Extracted archive is missing model.int8.onnx"
            }

            val finalRoot = modelRootDir(context).apply { mkdirs() }
            val finalDir = File(finalRoot, MODEL_DIR_NAME)
            finalDir.deleteRecursively()
            if (!stagedModel.renameTo(finalDir)) {
                stagedModel.copyRecursively(finalDir, overwrite = true)
            }

            stagingDir.deleteRecursively()
            archiveFile.delete()
            onProgress("Kokoro-82M ready (100% offline).", 1f)
            Result.success(finalDir)
        } catch (ce: CancellationException) {
            stagingDir.deleteRecursively()
            archiveFile.delete()
            throw ce
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            archiveFile.delete()
            Result.failure(t)
        }
    }
}
