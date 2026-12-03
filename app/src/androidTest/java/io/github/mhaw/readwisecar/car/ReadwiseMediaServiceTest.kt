package io.github.mhaw.readwisecar.car

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mhaw.readwisecar.ReadwiseCarApp
import io.github.mhaw.readwisecar.data.ArticleEntity
import io.github.mhaw.readwisecar.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Talks to ReadwiseMediaService the same way Android Auto does (a Media3 MediaBrowser),
 * against a fixed set of articles seeded into Room. Runs headless on a Gradle managed device:
 *   ./gradlew pixel6Api35DebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class ReadwiseMediaServiceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<ReadwiseCarApp>()
    private lateinit var browser: MediaBrowser
    private var activity: ActivityScenario<MainActivity>? = null

    private val html = "<p>" + (1..12).joinToString(" ") { "This is test sentence number $it." } + "</p>"

    private fun article(
        id: String,
        location: String,
        title: String,
        author: String = "",
        siteName: String = "",
        wordCount: Int = 1000,
        progress: Float = 0f,
        imageUrl: String? = null,
        htmlContent: String? = html,
        updatedAt: String
    ) = ArticleEntity(
        id = id, title = title, author = author, siteName = siteName, category = "article",
        location = location, wordCount = wordCount, readingProgress = progress, imageUrl = imageUrl,
        htmlContent = htmlContent, updatedAt = updatedAt
    )

    private val fixtures = listOf(
        article("s1", "shortlist", "Shortlist Story", "Ed Yong", "The Atlantic", 1800, 0.5f,
            "https://example.com/s1.jpg", updatedAt = "2026-12-01T10:00:00Z"),
        article("l1", "later", "Later Cached", "Paul Graham", wordCount = 100,
            updatedAt = "2026-12-02T10:00:00Z"),
        article("l2", "later", "Later Uncached", "Ben Thompson", "Stratechery",
            htmlContent = null, updatedAt = "2026-11-01T10:00:00Z"),
        article("n1", "new", "Inbox Item", "Example", "Example", 400,
            imageUrl = "ftp://not-allowed/img.png", updatedAt = "2026-12-01T09:00:00Z"),
        article("f1", "feed", "Feed Item", "Feed Author", "Some Blog", updatedAt = "2026-12-01T08:00:00Z"),
        article("a1", "archive", "Archived Item", "Gone", updatedAt = "2026-12-03T10:00:00Z")
    )

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun children(parentId: String): List<MediaItem> {
        val result = onMain { browser.getChildren(parentId, 0, 100, null) }.get(10, TimeUnit.SECONDS)
        assertEquals("getChildren($parentId)", LibraryResult.RESULT_SUCCESS, result.resultCode)
        return result.value!!.toList()
    }

    private fun waitFor(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (onMain(condition)) return
            Thread.sleep(200)
        }
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for $what")
    }

    private fun hasTtsEngine(): Boolean =
        app.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()

    @Before
    fun setUp() {
        // Never wipe a real library: only run where no Readwise token has been saved
        assumeTrue("Device has a Readwise token; refusing to replace its library", app.tokenStore.apiToken.isBlank())
        runBlocking {
            val dao = app.database.articleDao()
            dao.deleteAllNonArchived()
            dao.deleteArchived()
            dao.upsertAll(fixtures)
        }
        val token = SessionToken(app, ComponentName(app, ReadwiseMediaService::class.java))
        browser = onMain { MediaBrowser.Builder(app, token).buildAsync() }.get(15, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        if (::browser.isInitialized) onMain { browser.release() }
        activity?.close()
    }

    @Test
    fun rootShowsReadyShortlistLaterMore() {
        val root = onMain { browser.getLibraryRoot(null) }.get(10, TimeUnit.SECONDS).value!!
        assertEquals("root", root.mediaId)
        val items = children("root")
        assertEquals(listOf("queue:ready", "loc:shortlist", "loc:later", "folder:more"), items.map { it.mediaId })
        assertEquals(listOf("Ready", "Shortlist", "Later", "More"), items.map { it.mediaMetadata.title.toString() })
        items.forEach {
            assertTrue(it.mediaId, it.mediaMetadata.isBrowsable == true)
            assertFalse(it.mediaId, it.mediaMetadata.isPlayable == true)
        }
    }

    @Test
    fun moreFolderHoldsInboxAndFeed() {
        assertEquals(listOf("loc:new", "loc:feed"), children("folder:more").map { it.mediaId })
    }

    @Test
    fun readyQueueHasOnlyCachedNonArchivedArticlesInFolderOrder() {
        val items = children("queue:ready")
        assertEquals(listOf("ready:s1", "ready:l1", "ready:n1", "ready:f1"), items.map { it.mediaId })
        items.forEach { assertTrue(it.mediaId, it.mediaMetadata.isPlayable == true) }
    }

    @Test
    fun readyQueueSubtitlesShowFolderSourceLengthAndProgress() {
        val byId = children("queue:ready").associateBy { it.mediaId }
        assertEquals("Shortlist · The Atlantic · Ed Yong · 9m · 50%", byId["ready:s1"]!!.mediaMetadata.subtitle.toString())
        assertEquals("Later · Paul Graham · 1m", byId["ready:l1"]!!.mediaMetadata.subtitle.toString())
        // Same site and author collapse to one name
        assertEquals("Inbox · Example · 2m", byId["ready:n1"]!!.mediaMetadata.subtitle.toString())
    }

    @Test
    fun folderListsUncachedArticlesMarkedOnline() {
        val items = children("loc:later")
        assertEquals(listOf("doc:l1", "doc:l2"), items.map { it.mediaId })
        assertEquals("Stratechery · Ben Thompson · 5m · Online", items[1].mediaMetadata.subtitle.toString())
    }

    @Test
    fun metadataTheClusterReadsIsPopulated() {
        val s1 = children("loc:shortlist").single().mediaMetadata
        assertEquals("Shortlist Story", s1.title.toString())
        assertEquals(s1.subtitle.toString(), s1.artist.toString())
        assertEquals("The Atlantic", s1.albumTitle.toString())
        assertEquals("https://example.com/s1.jpg", s1.artworkUri.toString())
        assertEquals(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE, s1.mediaType)

        // Album falls back to folder name; non-http artwork is dropped
        val l1 = children("loc:later").first().mediaMetadata
        assertEquals("Later", l1.albumTitle.toString())
        assertNull(l1.artworkUri)
        assertNull(children("loc:new").single().mediaMetadata.artworkUri)
    }

    @Test
    fun archivedArticlesNeverAppear() {
        val all = listOf("queue:ready", "loc:shortlist", "loc:later", "loc:new", "loc:feed").flatMap { children(it) }
        assertFalse(all.any { it.mediaId.endsWith("a1") })
    }

    @Test
    fun getItemResolvesArticlesAndRejectsUnknownIds() {
        val item = onMain { browser.getItem("doc:s1") }.get(10, TimeUnit.SECONDS)
        assertEquals("Shortlist Story", item.value!!.mediaMetadata.title.toString())
        val missing = onMain { browser.getItem("doc:nope") }.get(10, TimeUnit.SECONDS)
        assertEquals(LibraryResult.RESULT_ERROR_BAD_VALUE, missing.resultCode)
    }

    @Test
    fun searchFindsArticleByTitle() {
        onMain { browser.search("Feed Item", null) }.get(10, TimeUnit.SECONDS)
        val results = onMain { browser.getSearchResult("Feed Item", 0, 20, null) }.get(10, TimeUnit.SECONDS)
        assertTrue(results.value!!.any { it.mediaId == "doc:f1" })
    }

    @Test
    fun customCarActionsAreGranted() {
        listOf("SEEK_BACK_15", "SEEK_FORWARD_30", "CYCLE_SPEED", "ARCHIVE", "NEXT_ARTICLE").forEach { action ->
            val cmd = SessionCommand("io.github.mhaw.readwisecar.$action", Bundle.EMPTY)
            assertTrue(action, onMain { browser.isSessionCommandAvailable(cmd) })
        }
    }

    // Android 15 blocks audio focus for apps with nothing on screen ("blocked by hardening").
    // In the car, Android Auto is the foreground controller; here the activity stands in for it.
    private fun playInForeground(mediaId: String) {
        assumeTrue("No system TTS engine on this image", hasTtsEngine())
        activity = ActivityScenario.launch(MainActivity::class.java)
        onMain {
            browser.setMediaItem(MediaItem.Builder().setMediaId(mediaId).build())
            browser.prepare()
            browser.play()
        }
    }

    @Test
    fun playingCachedArticleShowsSectionMetadata() {
        playInForeground("doc:l1")
        waitFor(60_000, "first section of l1") {
            browser.currentMediaItem?.mediaId?.startsWith("doc:l1:chunk:") == true
        }
        val meta = onMain { browser.mediaMetadata }
        assertEquals("Later Cached", meta.title.toString())
        assertTrue(meta.artist.toString(), meta.artist.toString().startsWith("Paul Graham · Section 1/"))
        waitFor(30_000, "playback to start") { browser.isPlaying }
    }

    @Test
    fun playingUncachedArticleSpeaksNoticeInsteadOfStalling() {
        playInForeground("doc:l2")
        waitFor(60_000, "offline notice") { browser.currentMediaItem?.mediaId?.startsWith("notice:") == true }
        assertEquals("Later Uncached", onMain { browser.mediaMetadata.title.toString() })
        waitFor(30_000, "notice to play") { browser.isPlaying }
    }
}
