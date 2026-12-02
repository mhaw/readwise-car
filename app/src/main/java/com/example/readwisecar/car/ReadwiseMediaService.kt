package com.example.readwisecar.car

import android.net.Uri
import android.os.Bundle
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
import com.example.readwisecar.R
import com.example.readwisecar.ReadwiseCarApp
import com.example.readwisecar.data.ArticleEntity
import com.example.readwisecar.tts.AdaptiveTtsSynthesizer
import com.example.readwisecar.tts.ArticleParser
import com.example.readwisecar.tts.TtsSynthesizer
import com.example.readwisecar.tts.VoiceConfig
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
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
import kotlin.math.abs

@OptIn(UnstableApi::class)
class ReadwiseMediaService : MediaLibraryService() {

    companion object {
        private const val ACTION_SEEK_BACK_15 = "com.example.readwisecar.SEEK_BACK_15"
        private const val ACTION_SEEK_FORWARD_30 = "com.example.readwisecar.SEEK_FORWARD_30"
        private const val ACTION_CYCLE_SPEED = "com.example.readwisecar.CYCLE_SPEED"
        private const val ACTION_ARCHIVE = "com.example.readwisecar.ARCHIVE"
        private const val ACTION_NEXT_ARTICLE = "com.example.readwisecar.NEXT_ARTICLE"
        private const val REWIND_MS = 15_000L
        private const val FORWARD_MS = 30_000L
        private const val LOOKAHEAD_SECTIONS = 2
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

    private val app by lazy { application as ReadwiseCarApp }
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var carPlayer: ForwardingPlayer
    private lateinit var mediaSession: MediaLibrarySession
    private lateinit var tts: TtsSynthesizer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var synthJob: Job? = null
    private var lookaheadJob: Job? = null
    private var progressJob: Job? = null
    private var positionTickerJob: Job? = null

    private var activePlaybackId: Long = 0L
    private var activeArticle: ArticleEntity? = null
    private var activeChunks: List<String> = emptyList()
    private var activeChunkCount: Int = 0
    private var activeStartChunk: Int = 0
    private var nextChunkToQueue: Int = 0
    private var activeCacheDir: File? = null
    private var activeVoiceConfig: VoiceConfig = VoiceConfig()
    private var isLoadingPreviousChunk: Boolean = false
    private var isPlayingNotice: Boolean = false
    private val activeSectionFiles = mutableListOf<File>()

    // Exact speed steps that map 1:1 to Media3's built-in numeric speed icons on Android Auto
    private val speeds = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)
    private var speedIndex = 1 // 1.0x default

    override fun onCreate() {
        super.onCreate()
        tts = AdaptiveTtsSynthesizer(this)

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

    private fun resolveStartChunk(doc: ArticleEntity, totalChunks: Int): Int = when {
        doc.lastPlayedChunk in 0 until totalChunks &&
            (doc.lastPlayedChunk > 0 || doc.lastPlayedPositionMs > 0L) -> doc.lastPlayedChunk
        doc.readingProgress in 0.05f..0.95f ->
            (doc.readingProgress * totalChunks).toInt().coerceIn(0, totalChunks - 1)
        else -> 0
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

    private fun ensureLookaheadSynthesized(initialDelayMs: Long = 0L) {
        if (isPlayingNotice) return
        if (lookaheadJob?.isActive == true) return
        val playbackId = activePlaybackId
        lookaheadJob = scope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            while (isActive) {
                val task = withContext(Dispatchers.Main) {
                    if (activePlaybackId != playbackId || isPlayingNotice) return@withContext null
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

                val wav = try {
                    tts.synthesize(
                        task.text,
                        File(task.dir, "%04d.wav".format(task.chunkIndex)),
                        task.voiceConfig
                    )
                } catch (_: Throwable) {
                    break
                }
                touchFile(wav)

                val queued = withContext(Dispatchers.Main) {
                    if (
                        activePlaybackId == playbackId &&
                        activeArticle?.id == task.doc.id &&
                        nextChunkToQueue == task.chunkIndex
                    ) {
                        activeSectionFiles.add(wav)
                        exoPlayer.addMediaItem(
                            chunkMediaItem(wav, task.doc, task.chunkIndex, task.totalChunks)
                        )
                        nextChunkToQueue++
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
        val playbackId = activePlaybackId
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
                touchFile(prevWav)
                val prevDuration = wavDurationMs(prevWav)
                val seekPos = if (prevDuration > 0L) {
                    (prevDuration + negativeOffsetMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                withContext(Dispatchers.Main) {
                    if (
                        activePlaybackId == playbackId &&
                        activeArticle?.id == doc.id &&
                        activeStartChunk == prevChunk + 1
                    ) {
                        activeSectionFiles.add(0, prevWav)
                        activeStartChunk = prevChunk
                        exoPlayer.addMediaItem(0, chunkMediaItem(prevWav, doc, prevChunk, total))
                        exoPlayer.seekTo(0, seekPos)
                        if (wasPlaying) exoPlayer.play()
                        persistCurrentProgress(syncRemote = false)
                    }
                }
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    if (activePlaybackId == playbackId) {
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

        when {
            targetPos < 0L -> {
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
                ensureLookaheadSynthesized()
            }
            else -> exoPlayer.seekTo(targetPos.coerceAtLeast(0L))
        }

        persistCurrentProgress(syncRemote = false)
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
            ensureLookaheadSynthesized()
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
                scope.launch {
                    app.repository.saveProgress(
                        docId = finished.id,
                        chunkIndex = (activeChunkCount - 1).coerceAtLeast(0),
                        positionMs = 0L,
                        totalChunks = activeChunkCount,
                        syncRemote = true
                    )
                    if (app.tokenStore.autoAdvance) {
                        val next = app.repository.getNextArticleInLocation(finished.location, finished.id)
                        if (next != null) {
                            playArticle(next.id)
                        }
                    }
                }
            }
        }
    }

    private fun persistCurrentProgress(syncRemote: Boolean) {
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
                syncRemote = syncRemote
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
                        scope.launch {
                            val next = app.repository.getNextArticleInLocation(current.location, current.id)
                            app.repository.archiveArticle(current.id)
                            if (next != null) {
                                playArticle(next.id)
                            } else {
                                withContext(Dispatchers.Main) {
                                    lookaheadJob?.cancel()
                                    activePlaybackId++
                                    activeArticle = null
                                    activeChunks = emptyList()
                                    activeChunkCount = 0
                                    exoPlayer.stop()
                                }
                            }
                        }
                    }
                }
                ACTION_NEXT_ARTICLE -> {
                    val current = activeArticle
                    if (current != null) {
                        persistCurrentProgress(syncRemote = true)
                        scope.launch {
                            val next = app.repository.getNextArticleInLocation(current.location, current.id)
                            if (next != null) {
                                playArticle(next.id)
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
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .build()
                ).build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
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
                val items = if (parentId == "root") {
                    listOf(
                        folderItem("loc:shortlist", "Shortlist"),
                        folderItem("loc:later", "Later"),
                        folderItem("loc:new", "Inbox"),
                        folderItem("loc:feed", "Feed")
                    )
                } else {
                    val loc = parentId.removePrefix("loc:")
                    app.repository.getArticlesForLocation(loc).map { doc ->
                        val mins = (doc.wordCount / 200).coerceAtLeast(1)
                        val pct = (doc.readingProgress * 100).toInt()
                        val subtitle = if (pct in 1..99) {
                            "${doc.author} · ${mins}m · $pct%"
                        } else {
                            "${doc.author} · ${mins}m"
                        }
                        MediaItem.Builder()
                            .setMediaId("doc:${doc.id}")
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(doc.title)
                                    .setArtist(subtitle)
                                    .setArtworkUri(doc.imageUrl?.let(Uri::parse))
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                                    .build()
                            ).build()
                    }
                }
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
            if (selected?.mediaId?.startsWith("doc:") == true) {
                playArticle(selected.mediaId.removePrefix("doc:"))
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
                )
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                try {
                    val doc = app.repository.getLastPlayedOrFirstArticle(app.tokenStore.lastPlayedArticleId)
                    if (doc == null) {
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                        return@launch
                    }

                    if (!isForPlayback) {
                        val previewItem = MediaItem.Builder()
                            .setMediaId("doc:${doc.id}")
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(doc.title)
                                    .setArtist(doc.author)
                                    .setArtworkUri(doc.imageUrl?.let(Uri::parse))
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                                    .build()
                            ).build()
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                listOf(previewItem),
                                0,
                                doc.lastPlayedPositionMs.coerceAtLeast(0L)
                            )
                        )
                        return@launch
                    }

                    val loaded = runCatching { app.repository.getArticleWithHtml(doc.id) }.getOrNull()
                    val html = loaded?.htmlContent
                    if (loaded == null || html.isNullOrBlank()) {
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                        return@launch
                    }

                    val chunks = ArticleParser.toSpeechChunks(html, loaded.title, loaded.author)
                    if (chunks.isEmpty()) {
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                        return@launch
                    }

                    val startChunk = resolveStartChunk(loaded, chunks.size)
                    val resumePosMs = if (startChunk == loaded.lastPlayedChunk) {
                        loaded.lastPlayedPositionMs.coerceAtLeast(0L)
                    } else {
                        0L
                    }

                    val voiceConfig = currentVoiceConfig()
                    val dir = ttsCacheDir(loaded.id)
                    val firstWav = tts.synthesize(
                        chunks[startChunk],
                        File(dir, "%04d.wav".format(startChunk)),
                        voiceConfig
                    )
                    touchFile(firstWav)
                    val firstItem = chunkMediaItem(firstWav, loaded, startChunk, chunks.size)

                    withContext(Dispatchers.Main) {
                        lookaheadJob?.cancel()
                        activePlaybackId++
                        isPlayingNotice = false
                        isLoadingPreviousChunk = false
                        app.tokenStore.lastPlayedArticleId = loaded.id
                        activeArticle = loaded
                        activeChunks = chunks
                        activeChunkCount = chunks.size
                        activeStartChunk = startChunk
                        nextChunkToQueue = startChunk + 1
                        activeCacheDir = dir
                        activeVoiceConfig = voiceConfig
                        activeSectionFiles.clear()
                        activeSectionFiles.add(firstWav)
                        speedIndex = nearestSpeedIndex(app.tokenStore.playbackSpeed)
                        exoPlayer.setPlaybackSpeed(speeds[speedIndex])
                        mediaSession.setMediaButtonPreferences(buildCustomButtons())
                    }

                    future.set(
                        MediaSession.MediaItemsWithStartPosition(
                            listOf(firstItem),
                            0,
                            resumePosMs
                        )
                    )

                    pruneTtsCacheIfNeeded(dir)
                    withContext(Dispatchers.Main) {
                        ensureLookaheadSynthesized(initialDelayMs = 500L)
                    }
                } catch (t: Throwable) {
                    future.setException(t)
                }
            }
            return future
        }
    }

    private suspend fun playSpokenNotice(title: String, spokenText: String) {
        val voiceConfig = currentVoiceConfig()
        val noticeDir = File(cacheDir, "tts/_notices").apply { mkdirs() }
        val noticeFile = File(noticeDir, "notice_${app.tokenStore.voiceCacheKey()}_${spokenText.hashCode()}.wav")
        val wav = runCatching { tts.synthesize(spokenText, noticeFile, voiceConfig) }.getOrNull() ?: return
        touchFile(wav)

        withContext(Dispatchers.Main) {
            lookaheadJob?.cancel()
            activePlaybackId++
            isPlayingNotice = true
            isLoadingPreviousChunk = false
            activeArticle = null
            activeChunks = emptyList()
            activeChunkCount = 0
            activeStartChunk = 0
            nextChunkToQueue = 0
            activeSectionFiles.clear()
            activeSectionFiles.add(wav)

            val item = MediaItem.Builder()
                .setUri(Uri.fromFile(wav))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtist("Readwise Car")
                        .build()
                ).build()
            exoPlayer.setPlaybackSpeed(1.0f)
            exoPlayer.setMediaItem(item)
            exoPlayer.prepare()
            exoPlayer.play()
        }
    }

    private fun playArticle(docId: String) {
        synthJob?.cancel()
        lookaheadJob?.cancel()
        synthJob = scope.launch {
            val doc = runCatching { app.repository.getArticleWithHtml(docId) }.getOrNull()
            val html = doc?.htmlContent
            if (doc == null || html.isNullOrBlank()) {
                playSpokenNotice(
                    title = doc?.title ?: "Article not cached offline",
                    spokenText = "This article is not cached offline yet. Open Readwise Car on your phone while online to sync it."
                )
                return@launch
            }

            val chunks = ArticleParser.toSpeechChunks(html, doc.title, doc.author)
            if (chunks.isEmpty()) {
                playSpokenNotice(
                    title = doc.title,
                    spokenText = "This article has no readable text available."
                )
                return@launch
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
            } catch (_: Throwable) {
                return@launch
            }
            touchFile(firstWav)

            withContext(Dispatchers.Main) {
                lookaheadJob?.cancel()
                activePlaybackId++
                isPlayingNotice = false
                isLoadingPreviousChunk = false
                app.tokenStore.lastPlayedArticleId = doc.id
                activeArticle = doc
                activeChunks = chunks
                activeChunkCount = chunks.size
                activeStartChunk = startChunk
                nextChunkToQueue = startChunk + 1
                activeCacheDir = dir
                activeVoiceConfig = voiceConfig
                activeSectionFiles.clear()
                activeSectionFiles.add(firstWav)
                speedIndex = freshSpeedIdx
                exoPlayer.setPlaybackSpeed(speeds[speedIndex])
                mediaSession.setMediaButtonPreferences(buildCustomButtons())
                exoPlayer.setMediaItem(
                    chunkMediaItem(firstWav, doc, startChunk, chunks.size),
                    resumePosMs
                )
                exoPlayer.prepare()
                exoPlayer.play()
                ensureLookaheadSynthesized()
            }

            pruneTtsCacheIfNeeded(dir)
        }
    }

    private fun chunkMediaItem(file: File, doc: ArticleEntity, index: Int, total: Int) =
        MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(doc.title)
                    .setArtist("${doc.author} · Section ${index + 1}/$total")
                    .setArtworkUri(doc.imageUrl?.let(Uri::parse))
                    .build()
            ).build()

    private fun folderItem(id: String, title: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                .build()
        ).build()

    override fun onDestroy() {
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
