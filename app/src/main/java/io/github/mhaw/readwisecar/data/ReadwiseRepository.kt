package io.github.mhaw.readwisecar.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReadwiseRepository(
    private val api: ReadwiseApi,
    private val dao: ArticleDao,
    private val tokenStore: TokenStore
) {
    companion object {
        private const val TAG = "ReadwiseSync"
        private const val MAX_PAGES_PER_FOLDER = 2
        private const val MAX_429_RETRIES = 3
    }

    private val syncMutex = Mutex()
    private val allowedCategories = setOf("article", "email", "rss")
    private val allowedLocations = setOf("new", "later", "shortlist", "feed")

    private fun authHeader(): String? {
        val token = tokenStore.apiToken
        return if (token.isBlank()) null else "Token $token"
    }

    fun observeCounts() = dao.observeTotalCount()
    fun observeCachedHtmlCount() = dao.observeCachedHtmlCount()
    fun observeReadyQueue() = dao.observeReadyQueue()

    suspend fun getReadyQueue(): List<ArticleEntity> = dao.getReadyQueue()

    suspend fun getArticlesForLocation(location: String): List<ArticleEntity> =
        dao.getByLocation(location)

    suspend fun getArticleById(docId: String): ArticleEntity? = dao.getById(docId)

    suspend fun getNextArticleInReadyQueue(currentId: String): ArticleEntity? {
        val list = dao.getReadyQueue()
        val idx = list.indexOfFirst { it.id == currentId }
        return when {
            idx in 0 until list.lastIndex -> list[idx + 1]
            idx == -1 -> list.firstOrNull { it.id != currentId }
            else -> null
        }
    }

    suspend fun getNextArticleInLocation(location: String, currentId: String): ArticleEntity? {
        val list = dao.getByLocation(location)
        val idx = list.indexOfFirst { it.id == currentId }
        return if (idx in 0 until list.lastIndex) list[idx + 1] else null
    }

    suspend fun searchArticles(rawQuery: String): List<ArticleEntity> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return dao.getReadyQueue().ifEmpty { dao.getPriorityQueue() }
        val lower = q.lowercase()
        if (
            lower.contains("ready") ||
            lower.contains("queue") ||
            lower.contains("up next") ||
            lower.contains("offline")
        ) {
            val ready = dao.getReadyQueue()
            if (ready.isNotEmpty()) return ready
        }
        val folderMatch = when {
            lower.contains("shortlist") || lower.contains("short list") -> "shortlist"
            lower == "later" || lower.contains("read later") || lower.contains("later list") -> "later"
            lower == "inbox" || lower.contains("my inbox") || lower == "new" -> "new"
            lower == "feed" || lower.contains("my feed") || lower.contains("rss") -> "feed"
            else -> null
        }
        if (folderMatch != null) {
            val items = dao.getByLocation(folderMatch)
            if (items.isNotEmpty()) return items
        }
        return dao.searchArticles(q)
    }

    suspend fun getLastPlayedOrFirstArticle(preferredId: String): ArticleEntity? {
        if (preferredId.isNotBlank()) {
            dao.getById(preferredId)?.let { existing ->
                if (existing.location != "archive") return existing
            }
        }
        return dao.getMostRecentArticle()
    }

    suspend fun syncFromReadwise(onStatus: suspend (String) -> Unit = {}): Result<Int> =
        syncMutex.withLock {
            try {
                val auth = authHeader() ?: error("Please save your Readwise token first.")
                val folders = listOf(
                    "shortlist" to "Shortlist",
                    "later" to "Later",
                    "new" to "Inbox",
                    "feed" to "Feed"
                )

                var totalSynced = 0
                val allActiveIds = LinkedHashSet<String>()
                var allFoldersCompleted = true

                for ((loc, label) in folders) {
                    onStatus("Syncing $label...")
                    val folderItems = mutableListOf<ArticleEntity>()
                    var cursor: String? = null
                    var pages = 0
                    var retries429 = 0
                    var completedFolder = true

                    while (true) {
                        val resp = api.listDocuments(auth = auth, location = loc, pageCursor = cursor)
                        if (resp.code() == 429) {
                            retries429++
                            if (retries429 > MAX_429_RETRIES) {
                                Log.w(
                                    TAG,
                                    "429 retry limit ($MAX_429_RETRIES) exceeded on $label (page $pages); exiting folder early"
                                )
                                onStatus("Rate limited on $label; skipping remaining pages.")
                                completedFolder = false
                                break
                            }
                            val waitSec = (resp.headers()["Retry-After"]?.toLongOrNull() ?: 10L)
                                .coerceAtLeast(1L)
                            Log.w(
                                TAG,
                                "429 on $label (page $pages), retry $retries429/$MAX_429_RETRIES after ${waitSec}s"
                            )
                            onStatus("Rate limited on $label, waiting ${waitSec}s (retry $retries429/$MAX_429_RETRIES)...")
                            delay(waitSec * 1000L)
                            continue
                        }
                        if (!resp.isSuccessful) {
                            Log.w(TAG, "HTTP ${resp.code()} on $label (page $pages); aborting sync")
                            error("API error ${resp.code()} on $label")
                        }

                        val body = resp.body()
                        if (body == null) {
                            Log.w(TAG, "Null response body on $label (page $pages); exiting folder early")
                            completedFolder = false
                            break
                        }
                        retries429 = 0

                        for (dto in body.results) {
                            if (dto.parent_id != null) continue
                            if (dto.category !in allowedCategories) continue

                            val existing = dao.getById(dto.id)
                            folderItems += ArticleEntity(
                                id = dto.id,
                                title = dto.title?.ifBlank { "Untitled" } ?: "Untitled",
                                author = dto.author?.ifBlank { "Readwise" } ?: "Readwise",
                                siteName = dto.site_name?.trim().orEmpty(),
                                category = dto.category ?: "article",
                                location = dto.location ?: loc,
                                wordCount = dto.word_count ?: 0,
                                readingProgress = dto.reading_progress ?: existing?.readingProgress ?: 0f,
                                imageUrl = dto.image_url,
                                htmlContent = existing?.htmlContent,
                                updatedAt = dto.updated_at ?: "",
                                lastPlayedChunk = existing?.lastPlayedChunk ?: 0,
                                lastPlayedPositionMs = existing?.lastPlayedPositionMs ?: 0L,
                                totalChunks = existing?.totalChunks ?: 0
                            )
                        }
                        cursor = body.nextPageCursor
                        pages++
                        if (cursor == null) {
                            break
                        }
                        if (pages >= MAX_PAGES_PER_FOLDER) {
                            Log.i(
                                TAG,
                                "Reached page cap ($MAX_PAGES_PER_FOLDER) on $label with more pages remaining; skipping full reconcile"
                            )
                            completedFolder = false
                            break
                        }
                    }

                    if (folderItems.isNotEmpty()) {
                        dao.upsertAll(folderItems)
                        folderItems.forEach { allActiveIds.add(it.id) }
                    }
                    if (!completedFolder) {
                        allFoldersCompleted = false
                    }
                    totalSynced += folderItems.size
                }

                if (allFoldersCompleted) {
                    val removed = if (allActiveIds.isEmpty()) {
                        dao.deleteAllNonArchived()
                    } else {
                        dao.deleteNonArchivedNotIn(allActiveIds.toList())
                    }
                    Log.i(
                        TAG,
                        "Reconciled library: kept ${allActiveIds.size} active IDs, removed $removed stale rows"
                    )
                } else {
                    Log.w(
                        TAG,
                        "Skipped reconcile due to incomplete folder sync (upserted ${allActiveIds.size} active IDs)"
                    )
                }

                dao.deleteArchived()
                tokenStore.lastSyncedAtMs = System.currentTimeMillis()

                // Pre-cache full HTML prioritizing Shortlist -> Later -> Inbox -> Feed
                val toCache = dao.getMissingHtml(limit = 12)
                toCache.forEachIndexed { i, item ->
                    onStatus("Caching offline text (${i + 1}/${toCache.size})...")
                    val r = api.listDocuments(auth = auth, id = item.id, withHtmlContent = true)
                    if (r.code() == 429) {
                        Log.w(TAG, "429 during HTML pre-cache after $i/${toCache.size} articles; stopping early")
                        onStatus("Cached $i articles (rate limit reached; remaining load on demand).")
                        return@withLock Result.success(totalSynced)
                    }
                    val html = r.body()?.results?.firstOrNull()?.html_content
                    if (!html.isNullOrBlank()) {
                        dao.updateHtml(item.id, html)
                    }
                    delay(3200)
                }

                tokenStore.lastSyncedAtMs = System.currentTimeMillis()
                onStatus("Sync complete: $totalSynced articles ready.")
                Result.success(totalSynced)
            } catch (ce: CancellationException) {
                Log.w(TAG, "Sync cancelled", ce)
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Sync failed: ${t.message}", t)
                Result.failure(t)
            }
        }

    suspend fun getArticleWithHtml(docId: String): ArticleEntity? {
        val local = dao.getById(docId) ?: return null
        if (!local.htmlContent.isNullOrBlank()) return local

        val auth = authHeader() ?: return local
        val resp = api.listDocuments(auth = auth, id = docId, withHtmlContent = true)
        val html = resp.body()?.results?.firstOrNull()?.html_content
        return if (!html.isNullOrBlank()) {
            dao.updateHtml(docId, html)
            local.copy(htmlContent = html)
        } else local
    }

    suspend fun saveProgress(
        docId: String,
        chunkIndex: Int,
        positionMs: Long,
        totalChunks: Int,
        syncRemote: Boolean = true,
        allowRemoteRegression: Boolean = false
    ) {
        if (totalChunks <= 0) return
        val previousProgress = dao.getById(docId)?.readingProgress ?: 0f
        val fraction = ((chunkIndex + 1).toFloat() / totalChunks).coerceIn(0f, 1f)
        val storedProgress = if (allowRemoteRegression) {
            fraction
        } else {
            maxOf(previousProgress, fraction)
        }
        dao.updateLocalProgress(docId, chunkIndex, positionMs.coerceAtLeast(0L), totalChunks, storedProgress)
        if (!syncRemote) return
        if (!allowRemoteRegression && fraction <= previousProgress) return
        val auth = authHeader() ?: return
        runCatching {
            api.updateDocument(auth, docId, mapOf("reading_progress" to fraction))
        }
    }

    suspend fun archiveArticle(docId: String) {
        dao.updateLocation(docId, "archive")
        val auth = authHeader() ?: return
        runCatching {
            api.updateDocument(
                auth,
                docId,
                mapOf("location" to "archive", "reading_progress" to 1.0f)
            )
        }
    }
}
