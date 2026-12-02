package com.example.readwisecar.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class VoiceConfig(
    val engine: String = "android",
    val kokoroSpeakerId: Int = 1,
    val voiceName: String = "",
    val speechRate: Float = 0.95f,
    val pitch: Float = 0.95f
)

interface TtsSynthesizer {
    suspend fun synthesize(text: String, outFile: File, config: VoiceConfig = VoiceConfig()): File
    fun release()
}

class AndroidTtsSynthesizer(context: Context) : TtsSynthesizer {
    private val ready = CompletableDeferred<TextToSpeech>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<File>>()
    private val synthMutex = Mutex()
    private var engine: TextToSpeech? = null

    init {
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                engine?.language = Locale.US
                ready.complete(engine!!)
            } else {
                ready.completeExceptionally(IllegalStateException("TTS init failed: $status"))
            }
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    utteranceId?.let { pending.remove(it)?.complete(File(it)) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    utteranceId?.let {
                        pending.remove(it)?.completeExceptionally(RuntimeException("TTS error on $it"))
                    }
                }
            })
        }
    }

    private fun pickVoice(tts: TextToSpeech, preferredName: String): Voice? {
        val allVoices = runCatching { tts.voices }.getOrNull().orEmpty()
        if (preferredName.isNotBlank()) {
            allVoices.firstOrNull { it.name == preferredName }?.let { return it }
        }
        return allVoices
            .filter { it.locale.language.equals("en", ignoreCase = true) && !it.isNetworkConnectionRequired }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { if (it.locale.country.equals("US", ignoreCase = true)) 0 else 1 }
                    .thenBy { it.latency }
            )
            .firstOrNull()
    }

    override suspend fun synthesize(text: String, outFile: File, config: VoiceConfig): File {
        if (outFile.exists() && outFile.length() > 128) return outFile
        val tts = ready.await()
        return synthMutex.withLock {
            if (outFile.exists() && outFile.length() > 128) return@withLock outFile

            pickVoice(tts, config.voiceName)?.let { selected ->
                tts.voice = selected
            }
            tts.setSpeechRate(config.speechRate.coerceIn(0.6f, 1.5f))
            tts.setPitch(config.pitch.coerceIn(0.75f, 1.25f))

            val id = outFile.absolutePath
            val deferred = CompletableDeferred<File>()
            pending[id] = deferred
            val res = tts.synthesizeToFile(text, null, outFile, id)
            if (res != TextToSpeech.SUCCESS) {
                pending.remove(id)
                error("synthesizeToFile returned $res")
            }
            deferred.await()
        }
    }

    override fun release() {
        engine?.stop()
        engine?.shutdown()
    }
}

class SherpaKokoroSynthesizer(private val context: Context) : TtsSynthesizer {
    private val synthMutex = Mutex()
    private var offlineTts: OfflineTts? = null
    private var loadedGeneration: Long = -1L

    @Volatile
    private var resetRequested: Boolean = false

    private val resetListener: () -> Unit = {
        resetRequested = true
        if (synthMutex.tryLock()) {
            try {
                releaseNativeLocked()
            } finally {
                synthMutex.unlock()
            }
        }
    }

    init {
        KokoroModelManager.registerResetListener(resetListener)
    }

    private fun releaseNativeLocked() {
        runCatching { offlineTts?.release() }
        offlineTts = null
        loadedGeneration = -1L
        resetRequested = false
    }

    private fun ensureEngineLocked(): OfflineTts {
        val currentGen = KokoroModelManager.modelGeneration.get()
        if (resetRequested || loadedGeneration != currentGen) {
            releaseNativeLocked()
        }
        offlineTts?.let { return it }
        require(KokoroModelManager.isModelInstalled(context)) {
            "Kokoro-82M model is not installed."
        }
        val dir = KokoroModelManager.modelDir(context)
        val kokoro = OfflineTtsKokoroModelConfig(
            model = File(dir, "model.int8.onnx").absolutePath,
            voices = File(dir, "voices.bin").absolutePath,
            tokens = File(dir, "tokens.txt").absolutePath,
            dataDir = File(dir, "espeak-ng-data").absolutePath,
            lengthScale = 1.0f
        )
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val modelConfig = OfflineTtsModelConfig(
            kokoro = kokoro,
            numThreads = threads,
            debug = false,
            provider = "cpu"
        )
        val ttsConfig = OfflineTtsConfig(
            model = modelConfig,
            maxNumSentences = 1,
            silenceScale = 0.25f
        )
        return OfflineTts(assetManager = null, config = ttsConfig).also {
            offlineTts = it
            loadedGeneration = currentGen
        }
    }

    override suspend fun synthesize(text: String, outFile: File, config: VoiceConfig): File {
        if (outFile.exists() && outFile.length() > 128) return outFile
        return synthMutex.withLock {
            if (outFile.exists() && outFile.length() > 128) return@withLock outFile
            withContext(Dispatchers.Default) {
                try {
                    val tts = ensureEngineLocked()
                    outFile.parentFile?.mkdirs()
                    val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp.wav")
                    tmpFile.delete()

                    val audio = tts.generate(
                        text = text,
                        sid = config.kokoroSpeakerId.coerceIn(0, 10),
                        speed = config.speechRate.coerceIn(0.70f, 1.35f)
                    )
                    val saved = audio.save(tmpFile.absolutePath)
                    if (!saved || !tmpFile.exists() || tmpFile.length() <= 128) {
                        tmpFile.delete()
                        error("Kokoro failed to write WAV output")
                    }
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    outFile
                } finally {
                    if (resetRequested) {
                        releaseNativeLocked()
                    }
                }
            }
        }
    }

    override fun release() {
        KokoroModelManager.unregisterResetListener(resetListener)
        resetRequested = true
        if (synthMutex.tryLock()) {
            try {
                releaseNativeLocked()
            } finally {
                synthMutex.unlock()
            }
        }
    }
}

class AdaptiveTtsSynthesizer(private val context: Context) : TtsSynthesizer {
    private var androidTts: AndroidTtsSynthesizer? = null
    private var kokoroTts: SherpaKokoroSynthesizer? = null

    private fun getAndroidTts(): AndroidTtsSynthesizer =
        androidTts ?: AndroidTtsSynthesizer(context).also { androidTts = it }

    private fun getKokoroTts(): SherpaKokoroSynthesizer =
        kokoroTts ?: SherpaKokoroSynthesizer(context).also { kokoroTts = it }

    override suspend fun synthesize(text: String, outFile: File, config: VoiceConfig): File {
        val useKokoro = config.engine == "kokoro" && KokoroModelManager.isModelInstalled(context)
        if (useKokoro) {
            try {
                return getKokoroTts().synthesize(text, outFile, config)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Fall back cleanly to on-device Android TTS if Kokoro encounters a runtime error
                outFile.delete()
            }
        } else if (kokoroTts != null) {
            // Release native ONNX memory immediately if user switched away from or deleted Kokoro
            kokoroTts?.release()
            kokoroTts = null
        }
        return getAndroidTts().synthesize(text, outFile, config)
    }

    override fun release() {
        kokoroTts?.release()
        androidTts?.release()
        kokoroTts = null
        androidTts = null
    }
}
