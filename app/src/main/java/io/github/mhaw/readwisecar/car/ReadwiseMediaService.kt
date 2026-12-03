package io.github.mhaw.readwisecar.car

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import io.github.mhaw.readwisecar.R
import io.github.mhaw.readwisecar.ReadwiseCarApp
import io.github.mhaw.readwisecar.data.ArticleEntity
import io.github.mhaw.readwisecar.tts.AdaptiveTtsSynthesizer
import io.github.mhaw.readwisecar.tts.ArticleParser
import io.github.mhaw.readwisecar.tts.TtsSynthesizer
import io.github.mhaw.readwisecar.tts.VoiceConfig
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@OptIn(UnstableApi::class)
class ReadwiseMediaService : MediaLibraryService() {

    companion object {
        private const val TAG = "ReadwisePlayback"
        private const val ACTION_SEEK_BACK_15 = "io.github.mhaw.readwisecar.SEEK_BACK_15"
        private const val ACTION_SEEK_FORWARD_30 = "io.github.mhaw.readwisecar.SEEK_FORWARD_30"
        private const val ACTION_CYCLE_SPEED = "io.github.mhaw.readwisecar.CYCLE_SPEED"
        private const val ACTION_ARCHIVE = "io.github.mhaw.readwisecar.ARCHIVE"
        private const val ACTION_NEXT_ARTICLE = "io.github.mhaw.readwisecar.NEXT_ARTICLE"
        private const val REWIND_MS = 15_000L
        private const val FORWARD_MS = 30_000L
        private const val LOOKAHEAD_SECTIONS = 2
        private const val MAX_LOOKAHEAD_RETRIES = 2
        private const val MAX_TTS_CACHE_BYTES = 200L * 1024L * 1024L
        private const val TARGET_TTS_CACHE_BYTES = 150L * 1024L * 1024L
    }

    private data class LookaheadTask(
        val doc: ArticleEntity,
        val chunkIndex: Int,
        val text: String,
        val totalChunks: Int,
        val dir: File,
        val voiceConfig: VoiceConfig
    )

    private sealed class PreparedPlayback {
        data class ArticleReady(
            val doc: ArticleEntity,
            val chunks: List<String>,
            val startChunk: Int,
            val resumePosMs: Long,
            val firstWav: File,
            val firstItem: MediaItem,
            val dir: File,
            val voiceConfig: VoiceConfig,
            val speedIdx: Int
        ) : PreparedPlayback()

        data class NoticeReady(
            val noticeItem: MediaItem,
            val noticeWav: File
        ) : PreparedPlayback()
    }

    private val app by lazy { application as ReadwiseCarApp }
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var carPlayer: ForwardingPlayer
    private lateinit var mediaSession: MediaLibrarySession
    private lateinit var tts: TtsSynthesizer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackSeq = AtomicLong(0L)
    private var pendingSetItemsFuture: SettableFuture<MediaSession.MediaItemsWithStartPosition>? = null
    private var synthJob: Job? = null
    private var lookaheadJob: Job? = null
    private var progressJob: Job? = null
    private var positionTickerJob: Job? = null

    private var activeArticle: ArticleEntity? = null
    private var activeFromReadyQueue: Boolean = false
    private var activeChunks: List<String> = emptyList()
    private var activeChunkCount: Int = 0
    private var activeStartChunk: Int = 0
    private var nextChunkToQueue: Int = 0
    private var activeCacheDir: File? = null
    private var activeVoiceConfig: VoiceConfig = VoiceConfig()
    private var isLoadingPreviousChunk: Boolean = false
    private var waitingForLookaheadChunk: Boolean = false
    private var isPlayingNotice: Boolean = false
    private val activeSectionFiles = mutableListOf<File>()

    // Exact speed steps that map 1:1 to Media3's built-in numeric speed icons on Android Auto
    private val speeds = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)
    private var speedIndex = 1 // 1.0x default

    override fun onCreate() {
        super.onCreate()
        tts = AdaptiveTtsSynthesizer(this)

        // Pre-warm local Kokoro ONNX runtime while driver browses the article list
        scope.launch {
            tts.warmUp(currentVoiceConfig())
        }

        speedIndex = nearestSpeedIndex(app.tokenStore.playbackSpeed)

        val speechAttrs = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build()

        exoPlayer = ExoPlayer.Builder(this)
            .setAudioAttributes(speechAttrs, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(REWIND_MS)
            .setSeekForwardIncrementMs(FORWARD_MS)
            .build().apply {
                setPlaybackSpeed(speeds[speedIndex])
                addListener(playerListener)
            }

        // Route steering-wheel Prev/Next and head-unit SeekBack/SeekForward consistently to -15s / +30s
        carPlayer = object : ForwardingPlayer(exoPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                val base = super.getAvailableCommands()
                if (exoPlayer.mediaItemCount == 0 || isPlayingNotice) return base
                return base.buildUpon()
                    .addAll(
                        Player.COMMAND_SEEK_BACK,
                        Player.COMMAND_SEEK_FORWARD,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                    )
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                if (exoPlayer.mediaItemCount > 0 && !isPlayingNotice) {
                    when (command) {
                        Player.COMMAND_SEEK_BACK,
                        Player.COMMAND_SEEK_FORWARD,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> return true
                    }
                }
                return super.isCommandAvailable(command)
            }

            override fun seekBack() {
                seekRelativeAcrossSections(-REWIND_MS)
            }

            override fun seekForward() {
                seekRelativeAcrossSections(FORWARD_MS)
            }

            override fun seekToPrevious() {
                seekRelativeAcrossSections(-REWIND_MS)
            }

            override fun seekToPreviousMediaItem() {
                seekRelativeAcrossSections(-REWIND_MS)
            }

            override fun seekToNext() {
                seekRelativeAcrossSections(FORWARD_MS)
            }

            override fun seekToNextMediaItem() {
                seekRelativeAcrossSections(FORWARD_MS)
            }
        }

        mediaSession = MediaLibrarySession.Builder(this, carPlayer, LibraryCallback())
            .setMediaButtonPreferences(buildCustomButtons())
            .build()

        // Quietly refresh Readwise library on Android Auto connect if stale (> 15 min)
        scope.launch {
            val staleMs = 15L * 60_000L
            val lastSync = app.tokenStore.lastSyncedAtMs
            if (
                app.tokenStore.autoSyncEnabled &&
                app.tokenStore.apiToken.isNotBlank() &&
                System.currentTimeMillis() - lastSync > staleMs
            ) {
                val res = runCatching { app.repository.syncFromReadwise() }.getOrNull()
                if (res?.isSuccess == true && isActive) {
                    val readyCount = app.repository.getReadyQueue().size
                    val folders = listOf("shortlist", "later", "new", "feed")
                    val counts = folders.associateWith { loc ->
                        app.repository.getArticlesForLocation(loc).size
                    }
                    withContext(Dispatchers.Main) {
                        runCatching {
                            mediaSession.notifyChildrenChanged("queue:ready", readyCount, null)
                        }
                        counts.forEach { (loc, count) ->
                            runCatching {
                                mediaSession.notifyChildrenChanged("loc:$loc", count, null)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun nearestSpeedIndex(target: Float): Int =
        speeds.indices.minByOrNull { abs(speeds[it] - target) } ?: 1

    private fun speedIconFor(speed: Float): Int = when (speed) {
        0.8f -> CommandButton.ICON_PLAYBACK_SPEED_0_8
        1.0f -> CommandButton.ICON_PLAYBACK_SPEED_1_0
        1.2f -> CommandButton.ICON_PLAYBACK_SPEED_1_2
        1.5f -> CommandButton.ICON_PLAYBACK_SPEED_1_5
        1.8f -> CommandButton.ICON_PLAYBACK_SPEED_1_8
        2.0f -> CommandButton.ICON_PLAYBACK_SPEED_2_0
        else -> CommandButton.ICON_PLAYBACK_SPEED
    }

    private fun buildCustomButtons(): List<CommandButton> {
        val currentSpeed = speeds[speedIndex]

        val rewindBtn = CommandButton.Builder(CommandButton.ICON_SKIP_BACK_15)
            .setDisplayName("Rewind 15s")
            .setSessionCommand(SessionCommand(ACTION_SEEK_BACK_15, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_BACK, CommandButton.SLOT_OVERFLOW)
            .build()

        val forwardBtn = CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30)
            .setDisplayName("Forward 30s")
            .setSessionCommand(SessionCommand(ACTION_SEEK_FORWARD_30, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD, CommandButton.SLOT_OVERFLOW)
            .build()

        val speedBtn = CommandButton.Builder(speedIconFor(currentSpeed))
            .setDisplayName("${currentSpeed}x Speed")
            .setSessionCommand(SessionCommand(ACTION_CYCLE_SPEED, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()

        val archiveBtn = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_archive)
            .setDisplayName("Archive")
            .setSessionCommand(SessionCommand(ACTION_ARCHIVE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()

        val nextArticleBtn = CommandButton.Builder(CommandButton.ICON_NEXT)
            .setDisplayName("Next Article")
            .setSessionCommand(SessionCommand(ACTION_NEXT_ARTICLE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()

        return listOf(rewindBtn, forwardBtn, speedBtn, archiveBtn, nextArticleBtn)
    }

    private fun currentVoiceConfig(): VoiceConfig = VoiceConfig(
        engine = app.tokenStore.ttsEngine,
        kokoroSpeakerId = app.tokenStore.kokoroSpeakerId,
        voiceName = app.tokenStore.voiceName,
        speechRate = app.tokenStore.ttsBaseRate,
        pitch = app.tokenStore.voicePitch
    )

    private fun ttsCacheDir(docId: String): File =
        File(cacheDir, "tts/${app.tokenStore.voiceCacheKey()}/$docId").apply { mkdirs() }

    private fun touchFile(file: File?) {
        if (file != null && file.exists()) {
            runCatching { file.setLastModified(System.currentTimeMillis()) }
        }
    }

    private fun pruneTtsCacheIfNeeded(activeDocDir: File) {
        val ttsRoot = File(cacheDir, "tts")
        if (!ttsRoot.exists()) return
        val protectedPath = runCatching { activeDocDir.canonicalPath }.getOrDefault(activeDocDir.absolutePath)

        val wavFiles = ttsRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".wav") }
            .toList()

        var totalBytes = wavFiles.sumOf { it.length() }
        if (totalBytes <= MAX_TTS_CACHE_BYTES) return

        val evictable = wavFiles
            .filter { file ->
                val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                !canon.startsWith(protectedPath + File.separator)
            }
            .sortedBy { it.lastModified() }

        for (file in evictable) {
            if (totalBytes <= TARGET_TTS_CACHE_BYTES) break
            val len = file.length()
            if (file.delete()) {
                totalBytes -= len
            }
        }

        // Remove empty directories left behind after pruning
        ttsRoot.walkBottomUp()
            .filter { it.isDirectory && it != ttsRoot }
            .forEach { dir ->
                val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
                if (canon != protectedPath && dir.listFiles().isNullOrEmpty()) {
                    dir.delete()
                }
            }
    }

    private fun resolveStartChunk(doc: ArticleEntity, totalChunks: Int): Int {
        if (totalChunks <= 0) return 0
        val hasLocal = doc.lastPlayedChunk in 0 until totalChunks &&
            (doc.lastPlayedChunk > 0 || doc.lastPlayedPositionMs > 0L)
        val readerChunk = if (doc.readingProgress in 0.05f..0.95f) {
            (doc.readingProgress * totalChunks).toInt().coerceIn(0, totalChunks - 1)
        } else {
            null
        }
        return when {
            hasLocal && readerChunk != null && readerChunk > doc.lastPlayedChunk + 1 -> readerChunk
            hasLocal -> doc.lastPlayedChunk
            readerChunk != null -> readerChunk
            else -> 0
        }
    }

    private fun wavDurationMs(file: File?): Long {
        if (file == null || !file.exists() || file.length() <= 44L) return 0L
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(36)
                raf.readFully(header)
                val byteRate = (header[28].toInt() and 0xFF) or
                    ((header[29].toInt() and 0xFF) shl 8) or
                    ((header[30].toInt() and 0xFF) shl 16) or
                    ((header[31].toInt() and 0xFF) shl 24)
                if (byteRate <= 0) 0L else ((file.length() - 44L) * 1000L) / byteRate
            }
        }.getOrDefault(0L)
    }

    private fun sectionDurationMs(playlistIndex: Int): Long {
        val timeline = exoPlayer.currentTimeline
        if (!timeline.isEmpty && playlistIndex in 0 until timeline.windowCount) {
            val win = Timeline.Window()
            timeline.getWindow(playlistIndex, win)
            if (win.durationMs > 0L && win.durationMs != C.TIME_UNSET) {
                return win.durationMs
            }
        }
        return wavDurationMs(activeSectionFiles.getOrNull(playlistIndex))
    }

    /**
     * Atomically cancels any prior article synthesis/queueing and clears ExoPlayer so
     * rapid article taps in Android Auto can never stack or intermingle sections.
     */
    private fun beginNewPlaybackRequestOnMain(): Long {
        val requestId = playbackSeq.incrementAndGet()
        pendingSetItemsFuture?.let { prev ->
            if (!prev.isDone) prev.cancel(false)
        }
        pendingSetItemsFuture = null
        synthJob?.cancel()
        lookaheadJob?.cancel()
        progressJob?.cancel()
        positionTickerJob?.cancel()
        waitingForLookaheadChunk = false
        isLoadingPreviousChunk = false
        isPlayingNotice = false
        activeArticle = null
        activeChunks = emptyList()
        activeChunkCount = 0
        activeStartChunk = 0
        nextChunkToQueue = 0
        activeCacheDir = null
        activeSectionFiles.clear()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        return requestId
    }

    private suspend fun prepareSpokenNotice(
        title: String,
        spokenText: String,
        requestId: Long
    ): PreparedPlayback.NoticeReady? {
        if (playbackSeq.get() != requestId) return null
        val voiceConfig = currentVoiceConfig()
        val noticeDir = File(cacheDir, "tts/_notices").apply { mkdirs() }
        val noticeFile = File(
            noticeDir,
            "notice_${app.tokenStore.voiceCacheKey()}_${spokenText.hashCode()}.wav"
        )
        val wav = try {
            tts.synthesize(spokenText, noticeFile, voiceConfig)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        if (playbackSeq.get() != requestId) return null
        touchFile(wav)
        val item = MediaItem.Builder()
            .setMediaId("notice:${spokenText.hashCode()}")
            .setUri(Uri.fromFile(wav))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setSubtitle("Readwise Car")
                    .setArtist("Readwise Car")
                    .setAlbumTitle("Readwise Car")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                    .build()
            ).build()
        return PreparedPlayback.NoticeReady(noticeItem = item, noticeWav = wav)
    }

    private suspend fun prepareArticleFirstChunk(
        docId: String,
        requestId: Long
    ): PreparedPlayback? {
        if (playbackSeq.get() != requestId) return null

        val doc = runCatching { app.repository.getArticleWithHtml(docId) }.getOrNull()
        if (playbackSeq.get() != requestId) return null

        val html = doc?.htmlContent
        if (doc == null || html.isNullOrBlank()) {
            return prepareSpokenNotice(
                title = doc?.title ?: "Article not cached offline",
                spokenText = "This article is not cached offline yet. Open Readwise Car on your phone while online to sync it.",
                requestId = requestId
            )
        }

        val chunks = ArticleParser.toSpeechChunks(html, doc.title, doc.author)
        if (chunks.isEmpty()) {
            return prepareSpokenNotice(
                title = doc.title,
                spokenText = "This article has no readable text available.",
                requestId = requestId
            )
        }

        val startChunk = resolveStartChunk(doc, chunks.size)
        val resumePosMs = if (startChunk == doc.lastPlayedChunk) {
            doc.lastPlayedPositionMs.coerceAtLeast(0L)
        } else {
            0L
        }

        val voiceConfig = currentVoiceConfig()
        val dir = ttsCacheDir(doc.id)
        val freshSpeedIdx = nearestSpeedIndex(app.tokenStore.playbackSpeed)

        val firstWav = try {
            tts.synthesize(
                chunks[startChunk],
                File(dir, "%04d.wav".format(startChunk)),
                voiceConfig
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }

        if (playbackSeq.get() != requestId) return null
        touchFile(firstWav)

        return PreparedPlayback.ArticleReady(
            doc = doc,
            chunks = chunks,
            startChunk = startChunk,
            resumePosMs = resumePosMs,
            firstWav = firstWav,
            firstItem = chunkMediaItem(firstWav, doc, startChunk, chunks.size),
            dir = dir,
            voiceConfig = voiceConfig,
            speedIdx = freshSpeedIdx
        )
    }

    private fun commitPreparedStateOnMain(
        prepared: PreparedPlayback,
        requestId: Long,
        applyToPlayerDirectly: Boolean
    ): MediaSession.MediaItemsWithStartPosition? {
        if (playbackSeq.get() != requestId) return null

        return when (prepared) {
            is PreparedPlayback.NoticeReady -> {
                isPlayingNotice = true
                waitingForLookaheadChunk = false
                isLoadingPreviousChunk = false
                activeArticle = null
                activeChunks = emptyList()
                activeChunkCount = 0
                activeStartChunk = 0
                nextChunkToQueue = 0
                activeCacheDir = null
                activeSectionFiles.clear()
                activeSectionFiles.add(prepared.noticeWav)
                exoPlayer.setPlaybackSpeed(1.0f)
                if (applyToPlayerDirectly) {
                    exoPlayer.setMediaItem(prepared.noticeItem)
                    exoPlayer.prepare()
                    exoPlayer.play()
                }
                MediaSession.MediaItemsWithStartPosition(listOf(prepared.noticeItem), 0, 0L)
            }
            is PreparedPlayback.ArticleReady -> {
                isPlayingNotice = false
                waitingForLookaheadChunk = false
                isLoadingPreviousChunk = false
                app.tokenStore.lastPlayedArticleId = prepared.doc.id
                activeArticle = prepared.doc
                activeChunks = prepared.chunks
                activeChunkCount = prepared.chunks.size
                activeStartChunk = prepared.startChunk
                nextChunkToQueue = prepared.startChunk + 1
                activeCacheDir = prepared.dir
                activeVoiceConfig = prepared.voiceConfig
                activeSectionFiles.clear()
                activeSectionFiles.add(prepared.firstWav)
                speedIndex = prepared.speedIdx
                exoPlayer.setPlaybackSpeed(speeds[speedIndex])
                mediaSession.setMediaButtonPreferences(buildCustomButtons())
                if (applyToPlayerDirectly) {
                    exoPlayer.setMediaItem(prepared.firstItem, prepared.resumePosMs)
                    exoPlayer.prepare()
                    exoPlayer.play()
                    ensureLookaheadSynthesized(requestId)
                }
                MediaSession.MediaItemsWithStartPosition(
                    listOf(prepared.firstItem),
                    0,
                    prepared.resumePosMs
                )
            }
        }
    }

    private suspend fun nextArticleAfter(current: ArticleEntity, fromReadyQueue: Boolean): ArticleEntity? =
        if (fromReadyQueue) {
            app.repository.getNextArticleInReadyQueue(current.id)
        } else {
            app.repository.getNextArticleInLocation(current.location, current.id)
        }

    private fun playArticleDirectly(docId: String, fromReadyQueue: Boolean = activeFromReadyQueue) {
        val requestId = beginNewPlaybackRequestOnMain()
        activeFromReadyQueue = fromReadyQueue
        synthJob = scope.launch {
            val prepared = prepareArticleFirstChunk(docId, requestId) ?: return@launch
            withContext(Dispatchers.Main) {
                commitPreparedStateOnMain(prepared, requestId, applyToPlayerDirectly = true)
            }
            if (prepared is PreparedPlayback.ArticleReady && playbackSeq.get() == requestId) {
                pruneTtsCacheIfNeeded(prepared.dir)
            }
        }
    }

    private fun ensureLookaheadSynthesized(requestId: Long, initialDelayMs: Long = 0L) {
        if (isPlayingNotice) return
        if (playbackSeq.get() != requestId) return
        if (lookaheadJob?.isActive == true) return
        lookaheadJob = scope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            while (isActive && playbackSeq.get() == requestId) {
                val task = withContext(Dispatchers.Main) {
                    if (playbackSeq.get() != requestId || isPlayingNotice) return@withContext null
                    val doc = activeArticle ?: return@withContext null
                    val dir = activeCacheDir ?: return@withContext null
                    if (activeChunks.isEmpty()) return@withContext null

                    val currentChunk = activeStartChunk + exoPlayer.currentMediaItemIndex.coerceAtLeast(0)
                    val targetLastChunk = (currentChunk + LOOKAHEAD_SECTIONS)
                        .coerceAtMost(activeChunks.lastIndex)
                    if (nextChunkToQueue <= targetLastChunk && nextChunkToQueue in activeChunks.indices) {
                        LookaheadTask(
                            doc = doc,
                            chunkIndex = nextChunkToQueue,
                            text = activeChunks[nextChunkToQueue],
                            totalChunks = activeChunks.size,
                            dir = dir,
                            voiceConfig = activeVoiceConfig
                        )
                    } else {
                        null
                    }
                } ?: break

                var wav: File? = null
                var attempt = 0
                while (attempt <= MAX_LOOKAHEAD_RETRIES && isActive && playbackSeq.get() == requestId) {
                    try {
                        wav = tts.synthesize(
                            task.text,
                            File(task.dir, "%04d.wav".format(task.chunkIndex)),
                            task.voiceConfig
                        )
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(
                            TAG,
                            "Lookahead synth failed for ${task.doc.id} section ${task.chunkIndex + 1}/${task.totalChunks} (attempt ${attempt + 1}/${MAX_LOOKAHEAD_RETRIES + 1}): ${t.message}",
                            t
                        )
                        attempt++
                        if (attempt <= MAX_LOOKAHEAD_RETRIES) {
                            delay(400L)
                        }
                    }
                }
                if (playbackSeq.get() != requestId) break

                if (wav == null) {
                    Log.w(
                        TAG,
                        "Skipping section ${task.chunkIndex + 1}/${task.totalChunks} of ${task.doc.id} after $MAX_LOOKAHEAD_RETRIES retries"
                    )
                    val noticeDir = File(cacheDir, "tts/_notices").apply { mkdirs() }
                    val skipFile = File(noticeDir, "skip_${app.tokenStore.voiceCacheKey()}.wav")
                    val skipWav = try {
                        tts.synthesize(
                            "Skipping a section that could not be synthesized.",
                            skipFile,
                            task.voiceConfig
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Skip notice synth also failed for ${task.doc.id}: ${t.message}", t)
                        null
                    }
                    if (playbackSeq.get() != requestId) break
                    if (skipWav != null) touchFile(skipWav)

                    val advanced = withContext(Dispatchers.Main) {
                        if (
                            playbackSeq.get() == requestId &&
                            activeArticle?.id == task.doc.id &&
                            nextChunkToQueue == task.chunkIndex
                        ) {
                            if (skipWav != null) {
                                val addedIndex = exoPlayer.mediaItemCount
                                activeSectionFiles.add(skipWav)
                                exoPlayer.addMediaItem(
                                    chunkMediaItem(skipWav, task.doc, task.chunkIndex, task.totalChunks)
                                )
                                nextChunkToQueue++
                                if (waitingForLookaheadChunk || exoPlayer.playbackState == Player.STATE_ENDED) {
                                    waitingForLookaheadChunk = false
                                    exoPlayer.seekTo(addedIndex, 0L)
                                    exoPlayer.prepare()
                                    exoPlayer.play()
                                }
                            } else {
                                nextChunkToQueue++
                                if (
                                    (waitingForLookaheadChunk || exoPlayer.playbackState == Player.STATE_ENDED) &&
                                    nextChunkToQueue >= activeChunks.size
                                ) {
                                    waitingForLookaheadChunk = false
                                    onArticleFinishedOnMain(task.doc, requestId, activeFromReadyQueue)
                                }
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (!advanced) break
                    continue
                }

                touchFile(wav)

                val queued = withContext(Dispatchers.Main) {
                    if (
                        playbackSeq.get() == requestId &&
                        activeArticle?.id == task.doc.id &&
                        nextChunkToQueue == task.chunkIndex
                    ) {
                        val addedIndex = exoPlayer.mediaItemCount
                        activeSectionFiles.add(wav)
                        exoPlayer.addMediaItem(
                            chunkMediaItem(wav, task.doc, task.chunkIndex, task.totalChunks)
                        )
                        nextChunkToQueue++

                        // Seamlessly resume if ExoPlayer reached the end of the previous section while synthesizing
                        if (waitingForLookaheadChunk || exoPlayer.playbackState == Player.STATE_ENDED) {
                            waitingForLookaheadChunk = false
                            exoPlayer.seekTo(addedIndex, 0L)
                            exoPlayer.prepare()
                            exoPlayer.play()
                        }
                        true
                    } else {
                        false
                    }
                }
                if (!queued) break
            }
        }
    }

    private fun rewindIntoPreviousResumedSection(negativeOffsetMs: Long) {
        if (isLoadingPreviousChunk) return
        val requestId = playbackSeq.get()
        val doc = activeArticle ?: return
        val dir = activeCacheDir ?: return
        val prevChunk = activeStartChunk - 1
        val prevText = activeChunks.getOrNull(prevChunk) ?: return
        val total = activeChunks.size
        val voiceConfig = activeVoiceConfig
        val wasPlaying = exoPlayer.playWhenReady

        isLoadingPreviousChunk = true
        scope.launch {
            try {
                val prevWav = tts.synthesize(
                    prevText,
                    File(dir, "%04d.wav".format(prevChunk)),
                    voiceConfig
                )
                if (playbackSeq.get() != requestId) return@launch
                touchFile(prevWav)
                val prevDuration = wavDurationMs(prevWav)
                val seekPos = if (prevDuration > 0L) {
                    (prevDuration + negativeOffsetMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                withContext(Dispatchers.Main) {
                    if (
                        playbackSeq.get() == requestId &&
                        activeArticle?.id == doc.id &&
                        activeStartChunk == prevChunk + 1
                    ) {
                        activeSectionFiles.add(0, prevWav)
                        activeStartChunk = prevChunk
                        exoPlayer.addMediaItem(0, chunkMediaItem(prevWav, doc, prevChunk, total))
                        exoPlayer.seekTo(0, seekPos)
                        if (wasPlaying) exoPlayer.play()
                        persistCurrentProgress(syncRemote = true, allowRemoteRegression = true)
                    }
                }
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    if (playbackSeq.get() == requestId) {
                        exoPlayer.seekTo(0L)
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isLoadingPreviousChunk = false
                }
            }
        }
    }

    private fun seekRelativeAcrossSections(deltaMs: Long) {
        if (isPlayingNotice) return
        val itemCount = exoPlayer.mediaItemCount
        if (itemCount <= 0) return

        val currentIdx = exoPlayer.currentMediaItemIndex.coerceIn(0, itemCount - 1)
        val currentPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val targetPos = currentPos + deltaMs
        var explicitRewindOrRestart = false

        when {
            targetPos < 0L -> {
                explicitRewindOrRestart = true
                if (currentIdx > 0) {
                    val prevIdx = currentIdx - 1
                    val prevDuration = sectionDurationMs(prevIdx)
                    val newPos = if (prevDuration > 0L) {
                        (prevDuration + targetPos).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    exoPlayer.seekTo(prevIdx, newPos)
                } else if (activeStartChunk > 0) {
                    rewindIntoPreviousResumedSection(targetPos)
                    return
                } else {
                    exoPlayer.seekTo(0L)
                }
            }
            deltaMs > 0L -> {
                val curDuration = exoPlayer.duration
                    .takeIf { it > 0L && it != C.TIME_UNSET }
                    ?: sectionDurationMs(currentIdx)
                if (curDuration > 0L && targetPos >= curDuration) {
                    val overflow = (targetPos - curDuration).coerceAtLeast(0L)
                    if (currentIdx + 1 < itemCount) {
                        exoPlayer.seekTo(currentIdx + 1, overflow)
                    } else {
                        exoPlayer.seekTo((curDuration - 1_000L).coerceAtLeast(0L))
                    }
                } else {
                    exoPlayer.seekTo(targetPos)
                }
                ensureLookaheadSynthesized(playbackSeq.get())
            }
            else -> exoPlayer.seekTo(targetPos.coerceAtLeast(0L))
        }

        persistCurrentProgress(
            syncRemote = explicitRewindOrRestart,
            allowRemoteRegression = explicitRewindOrRestart
        )
    }

    private fun startPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = scope.launch {
            while (isActive) {
                delay(5_000L)
                val snapshot = withContext(Dispatchers.Main) {
                    if (!exoPlayer.isPlaying || isPlayingNotice) null
                    else Triple(
                        activeArticle,
                        (activeStartChunk + exoPlayer.currentMediaItemIndex)
                            .coerceIn(0, (activeChunkCount - 1).coerceAtLeast(0)),
                        exoPlayer.currentPosition.coerceAtLeast(0L)
                    )
                } ?: continue
                val (doc, chunk, posMs) = snapshot
                if (doc != null && activeChunkCount > 0) {
                    app.repository.saveProgress(
                        docId = doc.id,
                        chunkIndex = chunk,
                        positionMs = posMs,
                        totalChunks = activeChunkCount,
                        syncRemote = false
                    )
                }
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (isPlayingNotice) return
            touchFile(activeSectionFiles.getOrNull(exoPlayer.currentMediaItemIndex))
            ensureLookaheadSynthesized(playbackSeq.get())
            persistCurrentProgress(syncRemote = true)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlayingNotice) return
            if (isPlaying) {
                startPositionTicker()
            } else {
                positionTickerJob?.cancel()
                persistCurrentProgress(syncRemote = true)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                if (isPlayingNotice) {
                    isPlayingNotice = false
                    return
                }
                val finished = activeArticle ?: return
                if (activeChunkCount <= 0) return
                val currentReqId = playbackSeq.get()
                val fromQueue = activeFromReadyQueue

                // If lookahead synthesis hasn't queued the remaining sections yet, wait instead of skipping articles
                if (nextChunkToQueue < activeChunks.size) {
                    waitingForLookaheadChunk = true
                    ensureLookaheadSynthesized(currentReqId)
                    return
                }

                onArticleFinishedOnMain(finished, currentReqId, fromQueue)
            }
        }
    }

    private fun onArticleFinishedOnMain(finished: ArticleEntity, currentReqId: Long, fromQueue: Boolean) {
        val total = activeChunkCount
        if (total <= 0) return
        scope.launch {
            app.repository.saveProgress(
                docId = finished.id,
                chunkIndex = (total - 1).coerceAtLeast(0),
                positionMs = 0L,
                totalChunks = total,
                syncRemote = true
            )
            if (app.tokenStore.autoAdvance && playbackSeq.get() == currentReqId) {
                val next = nextArticleAfter(finished, fromQueue)
                if (next != null && playbackSeq.get() == currentReqId) {
                    withContext(Dispatchers.Main) {
                        if (playbackSeq.get() == currentReqId) {
                            playArticleDirectly(next.id, fromReadyQueue = fromQueue)
                        }
                    }
                }
            }
        }
    }

    private fun persistCurrentProgress(syncRemote: Boolean, allowRemoteRegression: Boolean = false) {
        if (isPlayingNotice) return
        val doc = activeArticle ?: return
        if (activeChunkCount <= 0) return
        val currentChunk = (activeStartChunk + exoPlayer.currentMediaItemIndex)
            .coerceIn(0, activeChunkCount - 1)
        val currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)

        progressJob?.cancel()
        progressJob = scope.launch {
            delay(500)
            app.repository.saveProgress(
                docId = doc.id,
                chunkIndex = currentChunk,
                positionMs = currentPosMs,
                totalChunks = activeChunkCount,
                syncRemote = syncRemote,
                allowRemoteRegression = allowRemoteRegression
            )
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = mediaSession

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(SessionCommand(ACTION_SEEK_BACK_15, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SEEK_FORWARD_30, Bundle.EMPTY))
                .add(SessionCommand(ACTION_CYCLE_SPEED, Bundle.EMPTY))
                .add(SessionCommand(ACTION_ARCHIVE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_NEXT_ARTICLE, Bundle.EMPTY))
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
                ACTION_SEEK_BACK_15 -> seekRelativeAcrossSections(-REWIND_MS)
                ACTION_SEEK_FORWARD_30 -> seekRelativeAcrossSections(FORWARD_MS)
                ACTION_CYCLE_SPEED -> {
                    speedIndex = (speedIndex + 1) % speeds.size
                    val newSpeed = speeds[speedIndex]
                    app.tokenStore.playbackSpeed = newSpeed
                    exoPlayer.setPlaybackSpeed(newSpeed)
                    mediaSession.setMediaButtonPreferences(buildCustomButtons())
                }
                ACTION_ARCHIVE -> {
                    val current = activeArticle
                    if (current != null) {
                        val fromQueue = activeFromReadyQueue
                        val reqId = beginNewPlaybackRequestOnMain()
                        scope.launch {
                            val next = nextArticleAfter(current, fromQueue)
                            app.repository.archiveArticle(current.id)
                            val readyCount = app.repository.getReadyQueue().size
                            val locCount = app.repository.getArticlesForLocation(current.location).size
                            withContext(Dispatchers.Main) {
                                runCatching {
                                    mediaSession.notifyChildrenChanged("queue:ready", readyCount, null)
                                    mediaSession.notifyChildrenChanged("loc:${current.location}", locCount, null)
                                }
                                if (next != null && playbackSeq.get() == reqId) {
                                    playArticleDirectly(next.id, fromReadyQueue = fromQueue)
                                }
                            }
                        }
                    }
                }
                ACTION_NEXT_ARTICLE -> {
                    val current = activeArticle
                    if (current != null) {
                        val fromQueue = activeFromReadyQueue
                        persistCurrentProgress(syncRemote = true)
                        val reqId = playbackSeq.get()
                        scope.launch {
                            val next = nextArticleAfter(current, fromQueue)
                            if (next != null && playbackSeq.get() == reqId) {
                                withContext(Dispatchers.Main) {
                                    if (playbackSeq.get() == reqId) {
                                        playArticleDirectly(next.id, fromReadyQueue = fromQueue)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder()
                .setMediaId("root")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Readwise Car")
                        .setDisplayTitle("Readwise Car")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .build()
                ).build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            scope.launch {
                val item: MediaItem? = when {
                    mediaId == "root" -> MediaItem.Builder()
                        .setMediaId("root")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("Readwise Car")
                                .setDisplayTitle("Readwise Car")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                .build()
                        ).build()
                    mediaId == "queue:ready" -> folderItem("queue:ready", "Ready")
                    mediaId == "folder:more" -> folderItem("folder:more", "More")
                    mediaId == "loc:shortlist" -> folderItem("loc:shortlist", "Shortlist")
                    mediaId == "loc:later" -> folderItem("loc:later", "Later")
                    mediaId == "loc:new" -> folderItem("loc:new", "Inbox")
                    mediaId == "loc:feed" -> folderItem("loc:feed", "Feed")
                    mediaId.startsWith("ready:") -> {
                        val doc = app.repository.getArticleById(mediaId.removePrefix("ready:"))
                        doc?.let { browseArticleItem(it, fromReadyQueue = true) }
                    }
                    mediaId.startsWith("doc:") -> {
                        val doc = app.repository.getArticleById(mediaId.removePrefix("doc:"))
                        doc?.let { browseArticleItem(it, fromReadyQueue = false) }
                    }
                    else -> null
                }
                if (item != null) {
                    future.set(LibraryResult.ofItem(item, null))
                } else {
                    future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                }
            }
            return future
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val items = when (parentId) {
                    "root" -> listOf(
                        folderItem("queue:ready", "Ready"),
                        folderItem("loc:shortlist", "Shortlist"),
                        folderItem("loc:later", "Later"),
                        folderItem("folder:more", "More")
                    )
                    "queue:ready" -> app.repository.getReadyQueue().map {
                        browseArticleItem(it, fromReadyQueue = true)
                    }
                    "folder:more" -> listOf(
                        folderItem("loc:new", "Inbox"),
                        folderItem("loc:feed", "Feed")
                    )
                    else -> {
                        val loc = parentId.removePrefix("loc:")
                        app.repository.getArticlesForLocation(loc).map {
                            browseArticleItem(it, fromReadyQueue = false)
                        }
                    }
                }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val future = SettableFuture.create<LibraryResult<Void>>()
            scope.launch {
                val results = runCatching { app.repository.searchArticles(query) }.getOrDefault(emptyList())
                withContext(Dispatchers.Main) {
                    runCatching {
                        session.notifySearchResultChanged(browser, query, results.size, params)
                    }
                }
                future.set(LibraryResult.ofVoid(params))
            }
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val matches = runCatching { app.repository.searchArticles(query) }.getOrDefault(emptyList())
                val safeSize = pageSize.coerceAtLeast(1)
                val fromIdx = (page.coerceAtLeast(0) * safeSize).coerceAtMost(matches.size)
                val toIdx = (fromIdx + safeSize).coerceAtMost(matches.size)
                val items = matches.subList(fromIdx, toIdx).map(::browseArticleItem)
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val selected = mediaItems.firstOrNull()
            val selectedMediaId = selected?.mediaId.orEmpty()
            val isReadySelection = selectedMediaId.startsWith("ready:")
            val explicitDocId = when {
                isReadySelection -> selectedMediaId.removePrefix("ready:")
                selectedMediaId.startsWith("doc:") -> selectedMediaId.removePrefix("doc:")
                else -> null
            }
            val voiceSearchQuery = selected?.requestMetadata?.searchQuery

            if (explicitDocId != null || voiceSearchQuery != null) {
                val requestId = beginNewPlaybackRequestOnMain()
                activeFromReadyQueue = isReadySelection || (
                    explicitDocId == null && (
                        voiceSearchQuery.isNullOrBlank() ||
                            voiceSearchQuery.lowercase().let {
                                it.contains("ready") || it.contains("queue") || it.contains("up next")
                            }
                        )
                    )
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                pendingSetItemsFuture = future

                synthJob = scope.launch {
                    try {
                        val prepared = if (explicitDocId != null) {
                            prepareArticleFirstChunk(explicitDocId, requestId)
                        } else {
                            val q = voiceSearchQuery.orEmpty().trim()
                            val match = app.repository.searchArticles(q).firstOrNull()
                            if (match != null) {
                                prepareArticleFirstChunk(match.id, requestId)
                            } else {
                                val spoken = if (q.isNotEmpty()) {
                                    "No matching Readwise article found for $q."
                                } else {
                                    "Your Readwise Car library is empty. Open the app on your phone to sync."
                                }
                                prepareSpokenNotice(
                                    title = if (q.isNotEmpty()) "No match for \"$q\"" else "No articles synced",
                                    spokenText = spoken,
                                    requestId = requestId
                                )
                            }
                        }

                        if (prepared == null || playbackSeq.get() != requestId) {
                            future.cancel(false)
                            return@launch
                        }
                        val result = withContext(Dispatchers.Main) {
                            commitPreparedStateOnMain(
                                prepared = prepared,
                                requestId = requestId,
                                applyToPlayerDirectly = false
                            )
                        }
                        if (result == null || playbackSeq.get() != requestId) {
                            future.cancel(false)
                            return@launch
                        }
                        future.set(result)

                        if (prepared is PreparedPlayback.ArticleReady) {
                            withContext(Dispatchers.Main) {
                                if (playbackSeq.get() == requestId) {
                                    ensureLookaheadSynthesized(requestId, initialDelayMs = 350L)
                                }
                            }
                            pruneTtsCacheIfNeeded(prepared.dir)
                        }
                    } catch (_: CancellationException) {
                        future.cancel(false)
                    } catch (t: Throwable) {
                        if (playbackSeq.get() == requestId) {
                            future.setException(t)
                        } else {
                            future.cancel(false)
                        }
                    }
                }
                return future
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            if (!isForPlayback) {
                scope.launch {
                    try {
                        val doc = app.repository.getLastPlayedOrFirstArticle(app.tokenStore.lastPlayedArticleId)
                        if (doc == null) {
                            future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                            return@launch
                        }
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                listOf(browseArticleItem(doc)),
                                0,
                                doc.lastPlayedPositionMs.coerceAtLeast(0L)
                            )
                        )
                    } catch (t: Throwable) {
                        future.setException(t)
                    }
                }
                return future
            }

            val requestId = beginNewPlaybackRequestOnMain()
            pendingSetItemsFuture = future
            synthJob = scope.launch {
                try {
                    val doc = app.repository.getLastPlayedOrFirstArticle(app.tokenStore.lastPlayedArticleId)
                    if (doc == null || playbackSeq.get() != requestId) {
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                        return@launch
                    }
                    val prepared = prepareArticleFirstChunk(doc.id, requestId)
                    if (prepared == null || playbackSeq.get() != requestId) {
                        future.cancel(false)
                        return@launch
                    }
                    val result = withContext(Dispatchers.Main) {
                        commitPreparedStateOnMain(
                            prepared = prepared,
                            requestId = requestId,
                            applyToPlayerDirectly = false
                        )
                    }
                    if (result == null || playbackSeq.get() != requestId) {
                        future.cancel(false)
                        return@launch
                    }
                    future.set(result)

                    if (prepared is PreparedPlayback.ArticleReady) {
                        withContext(Dispatchers.Main) {
                            if (playbackSeq.get() == requestId) {
                                ensureLookaheadSynthesized(requestId, initialDelayMs = 450L)
                            }
                        }
                        pruneTtsCacheIfNeeded(prepared.dir)
                    }
                } catch (_: CancellationException) {
                    future.cancel(false)
                } catch (t: Throwable) {
                    if (playbackSeq.get() == requestId) {
                        future.setException(t)
                    } else {
                        future.cancel(false)
                    }
                }
            }
            return future
        }
    }

    private fun safeArtworkUri(url: String?): Uri? {
        val trimmed = url?.trim() ?: return null
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return null
        return runCatching { Uri.parse(trimmed) }.getOrNull()
    }

    private fun formatSourceLine(doc: ArticleEntity): String {
        val source = doc.siteName.trim()
        val author = doc.author.trim()
        return when {
            source.isNotBlank() && author.isNotBlank() && !source.equals(author, ignoreCase = true) ->
                "$source · $author"
            source.isNotBlank() -> source
            author.isNotBlank() -> author
            else -> "Readwise Reader"
        }
    }

    private fun folderDisplayName(location: String): String = when (location) {
        "shortlist" -> "Shortlist"
        "later" -> "Later"
        "new" -> "Inbox"
        "feed" -> "Feed"
        else -> "Readwise"
    }

    private fun browseArticleItem(doc: ArticleEntity, fromReadyQueue: Boolean = false): MediaItem {
        val mins = (doc.wordCount / 200).coerceAtLeast(1)
        val pct = (doc.readingProgress * 100).toInt()
        val onlineTag = if (doc.htmlContent.isNullOrBlank()) " · Online" else ""
        val sourceLine = formatSourceLine(doc)
        val prefix = if (fromReadyQueue) "${folderDisplayName(doc.location)} · " else ""
        val subtitle = if (pct in 1..99) {
            "$prefix$sourceLine · ${mins}m · $pct%$onlineTag"
        } else {
            "$prefix$sourceLine · ${mins}m$onlineTag"
        }
        val album = doc.siteName.trim().ifBlank { folderDisplayName(doc.location) }
        val meta = MediaMetadata.Builder()
            .setTitle(doc.title)
            .setDisplayTitle(doc.title)
            .setSubtitle(subtitle)
            .setArtist(subtitle)
            .setAlbumTitle(album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
        safeArtworkUri(doc.imageUrl)?.let { meta.setArtworkUri(it) }
        val mediaId = if (fromReadyQueue) "ready:${doc.id}" else "doc:${doc.id}"
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun chunkMediaItem(file: File, doc: ArticleEntity, index: Int, total: Int): MediaItem {
        val sourceLine = formatSourceLine(doc)
        val subtitle = "$sourceLine · Section ${index + 1}/$total"
        val album = doc.siteName.trim().ifBlank { folderDisplayName(doc.location) }
        val meta = MediaMetadata.Builder()
            .setTitle(doc.title)
            .setDisplayTitle(doc.title)
            .setSubtitle(subtitle)
            .setArtist(subtitle)
            .setAlbumTitle(album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
        safeArtworkUri(doc.imageUrl)?.let { meta.setArtworkUri(it) }
        return MediaItem.Builder()
            .setMediaId("doc:${doc.id}:chunk:$index")
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun folderItem(id: String, title: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setDisplayTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                .build()
        ).build()

    override fun onDestroy() {
        playbackSeq.incrementAndGet()
        pendingSetItemsFuture?.cancel(false)
        positionTickerJob?.cancel()
        lookaheadJob?.cancel()
        synthJob?.cancel()
        progressJob?.cancel()
        scope.cancel()
        tts.release()
        exoPlayer.release()
        mediaSession.release()
        super.onDestroy()
    }
}
