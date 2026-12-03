package io.github.mhaw.readwisecar.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import kotlin.coroutines.coroutineContext

data class VoiceConfig(
    val engine: String = "android",
    val kokoroSpeakerId: Int = 1,
    val voiceName: String = "",
    val speechRate: Float = 0.95f,
    val pitch: Float = 0.95f
)

interface TtsSynthesizer {
    suspend fun warmUp(config: VoiceConfig = VoiceConfig()) {}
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
            coroutineContext.ensureActive()
            if (outFile.exists() && outFile.length() > 128) return@withLock outFile

            pickVoice(tts, config.voiceName)?.let { selected ->
                tts.voice = selected
            }
            tts.setSpeechRate(config.speechRate.coerceIn(0.6f, 1.5f))
            tts.setPitch(config.pitch.coerceIn(0.75f, 1.25f))

            outFile.parentFile?.mkdirs()
            val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp.wav")
            tmpFile.delete()

            val id = tmpFile.absolutePath
            val deferred = CompletableDeferred<File>()
            pending[id] = deferred
            val res = tts.synthesizeToFile(text, null, tmpFile, id)
            if (res != TextToSpeech.SUCCESS) {
                pending.remove(id)
                tmpFile.delete()
                error("synthesizeToFile returned $res")
            }
            try {
                withTimeout(30_000L) {
                    deferred.await()
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                outFile
            } catch (te: TimeoutCancellationException) {
                Log.w("ReadwiseTts", "Android TTS timed out after 30000ms for ${outFile.name}; stopping TTS and deleting temp file")
                pending.remove(id)
                runCatching { tts.stop() }
                tmpFile.delete()
                throw TimeoutException("Android TTS timed out after 30s for ${outFile.name}")
            } catch (ce: CancellationException) {
                pending.remove(id)
                runCatching { tts.stop() }
                tmpFile.delete()
                throw ce
            } catch (t: Throwable) {
                pending.remove(id)
                tmpFile.delete()
                throw t
            }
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

    private fun splitForCancellableSynth(text: String): List<String> {
        val result = mutableListOf<String>()
        val paragraphs = text.split(Regex("\\n+"))
        for (para in paragraphs) {
            val cleaned = para.trim()
            if (cleaned.isEmpty()) continue
            val sentences = cleaned.split(Regex("(?<=[.!?])\\s+"))
            for (sen in sentences) {
                val trimmed = sen.trim()
                if (trimmed.isNotEmpty()) result.add(trimmed)
            }
        }
        return if (result.isNotEmpty()) result else listOf(text.trim())
    }

    private fun writePcm16Wav(
        outFile: File,
        sampleRate: Int,
        segments: List<FloatArray>,
        pauseSamples: Int
    ) {
        val totalSamples = segments.sumOf { it.size } +
            if (segments.size > 1) (segments.size - 1) * pauseSamples else 0
        val dataSize = totalSamples * 2
        val byteRate = sampleRate * 2

        BufferedOutputStream(FileOutputStream(outFile), 32 * 1024).use { out ->
            fun writeLeInt(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            }
            fun writeLeShort(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }

            // Standard 44-byte RIFF/WAVE mono 16-bit PCM header
            out.write(byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte()))
            writeLeInt(36 + dataSize)
            out.write(byteArrayOf('W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte()))
            out.write(byteArrayOf('f'.code.toByte(), 'm'.code.toByte(), 't'.code.toByte(), ' '.code.toByte()))
            writeLeInt(16)
            writeLeShort(1)
            writeLeShort(1)
            writeLeInt(sampleRate)
            writeLeInt(byteRate)
            writeLeShort(2)
            writeLeShort(16)
            out.write(byteArrayOf('d'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte()))
            writeLeInt(dataSize)

            var peak = 0f
            for (samples in segments) {
                for (s in samples) {
                    val a = kotlin.math.abs(s)
                    if (a > peak) peak = a
                }
            }
            val gain = if (peak > 0.05f) (0.88f / peak).coerceIn(0.65f, 1.18f) else 1.0f

            val silenceBuf = if (pauseSamples > 0) ByteArray(pauseSamples * 2) else null
            var lp = 0f
            segments.forEachIndexed { idx, samples ->
                for (s in samples) {
                    // Gentle car-cabin high-shelf warmth (~-3 dB above 5 kHz) to tame ONNX vocoder tinniness
                    lp += 0.35f * (s - lp)
                    val warmed = (0.72f * s + 0.28f * lp) * gain
                    val clamped = warmed.coerceIn(-0.98f, 0.98f)
                    val pcm = (clamped * 32767.0f).toInt()
                    out.write(pcm and 0xFF)
                    out.write((pcm ushr 8) and 0xFF)
                }
                if (idx < segments.lastIndex && silenceBuf != null) {
                    lp = 0f
                    out.write(silenceBuf)
                }
            }
        }
    }

    override suspend fun warmUp(config: VoiceConfig) {
        if (!KokoroModelManager.isModelInstalled(context)) return
        synthMutex.withLock {
            withContext(Dispatchers.Default) {
                runCatching { ensureEngineLocked() }
            }
        }
    }

    override suspend fun synthesize(text: String, outFile: File, config: VoiceConfig): File {
        if (outFile.exists() && outFile.length() > 128) return outFile
        return synthMutex.withLock {
            coroutineContext.ensureActive()
            if (outFile.exists() && outFile.length() > 128) return@withLock outFile
            withContext(Dispatchers.Default) {
                val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp.wav")
                try {
                    val tts = ensureEngineLocked()
                    outFile.parentFile?.mkdirs()
                    tmpFile.delete()

                    val sid = config.kokoroSpeakerId.coerceIn(0, 10)
                    val speed = config.speechRate.coerceIn(0.70f, 1.35f)
                    val sentences = splitForCancellableSynth(text)
                    val segments = ArrayList<FloatArray>(sentences.size)
                    var sampleRate = 24000

                    // Synthesize one sentence at a time so switching articles cancels within ~1s
                    for (sentence in sentences) {
                        coroutineContext.ensureActive()
                        val audio = tts.generate(text = sentence, sid = sid, speed = speed)
                        coroutineContext.ensureActive()
                        if (audio.samples.isNotEmpty()) {
                            sampleRate = audio.sampleRate
                            segments.add(audio.samples)
                        }
                    }

                    if (segments.isEmpty()) {
                        error("Kokoro produced empty audio")
                    }

                    val pauseSamples = (sampleRate * 0.22f).toInt()
                    writePcm16Wav(tmpFile, sampleRate, segments, pauseSamples)

                    if (!tmpFile.exists() || tmpFile.length() <= 128) {
                        tmpFile.delete()
                        error("Kokoro failed to write WAV output")
                    }
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    outFile
                } catch (ce: CancellationException) {
                    tmpFile.delete()
                    throw ce
                } catch (t: Throwable) {
                    tmpFile.delete()
                    throw t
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

    override suspend fun warmUp(config: VoiceConfig) {
        if (config.engine == "kokoro" && KokoroModelManager.isModelInstalled(context)) {
            getKokoroTts().warmUp(config)
        }
    }

    override suspend fun synthesize(text: String, outFile: File, config: VoiceConfig): File {
        val useKokoro = config.engine == "kokoro" && KokoroModelManager.isModelInstalled(context)
        if (useKokoro) {
            try {
                return getKokoroTts().synthesize(text, outFile, config)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // Fall back to Android TTS without writing a fallback WAV into the Kokoro-keyed cache
                Log.w("ReadwiseTts", "Kokoro synth failed for ${outFile.name}; falling back to Android TTS: ${t.message}", t)
                outFile.delete()
                val fallbackDir = File(
                    context.cacheDir,
                    "tts/_fallback/${outFile.parentFile?.name ?: "misc"}"
                ).apply { mkdirs() }
                val fallbackFile = File(fallbackDir, outFile.name)
                return getAndroidTts().synthesize(text, fallbackFile, config)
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
