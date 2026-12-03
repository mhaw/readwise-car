package com.example.readwisecar.data

import kotlinx.coroutines.delay

class ReadwiseRepository(
    private val api: ReadwiseApi,
    private val dao: ArticleDao,
    private val tokenStore: TokenStore
) {
    private val allowedCategories = setOf("article", "email", "rss")
    private val allowedLocations = setOf("new", "later", "shortlist", "feed")

    private fun authHeader(): String? {
        val token = tokenStore.apiToken
        return if (token.isBlank()) null else "Token $token"
    }

    fun observeCounts() = dao.observeTotalCount()
    fun observeCachedHtmlCount() = dao.observeCachedHtmlCount()

    suspend fun getArticlesForLocation(location: String): List<ArticleEntity> =
        dao.getByLocation(location)

    suspend fun getNextArticleInLocation(location: String, currentId: String): ArticleEntity? {
        val list = dao.getByLocation(location)
        val idx = list.indexOfFirst { it.id == currentId }
        return if (idx in 0 until list.lastIndex) list[idx + 1] else null
    }

    suspend fun searchArticles(rawQuery: String): List<ArticleEntity> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return dao.getPriorityQueue()
        val lower = q.lowercase()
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

    suspend fun syncFromReadwise(onStatus: (String) -> Unit = {}): Result<Int> = runCatching {
        val auth = authHeader() ?: error("Please save your Readwise token first.")
        val folders = listOf(
            "shortlist" to "Shortlist",
            "later" to "Later",
            "new" to "Inbox",
            "feed" to "Feed"
        )

        var totalSynced = 0
        for ((loc, label) in folders) {
            onStatus("Syncing $label...")
            val folderItems = mutableListOf<ArticleEntity>()
            var cursor: String? = null
            var pages = 0
            var completedFolder = true

            do {
                val resp = api.listDocuments(auth = auth, location = loc, pageCursor = cursor)
                if (resp.code() == 429) {
                    val waitSec = resp.headers()["Retry-After"]?.toLongOrNull() ?: 10L
                    onStatus("Rate limited, waiting ${waitSec}s...")
                    delay(waitSec * 1000)
                    continue
                }
                if (!resp.isSuccessful) error("API error ${resp.code()} on $label")

                val body = resp.body() ?: break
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
                if (cursor != null && pages >= 2) {
                    completedFolder = false
                }
            } while (cursor != null && pages < 2)

            if (folderItems.isNotEmpty()) {
                dao.upsertAll(folderItems)
            }
            // Reconcile remotely archived/moved items whenever the folder finished cleanly
            if (completedFolder) {
                val activeIds = folderItems.map { it.id }
                if (activeIds.isEmpty()) {
                    dao.deleteAllInLocation(loc)
                } else {
                    dao.deleteRemovedInLocation(loc, activeIds)
                }
            }
            totalSynced += folderItems.size
        }

        dao.deleteArchived()
        tokenStore.lastSyncedAtMs = System.currentTimeMillis()

        // Pre-cache full HTML prioritizing Shortlist -> Later -> Inbox -> Feed
        val toCache = dao.getMissingHtml(limit = 12)
        toCache.forEachIndexed { i, item ->
            onStatus("Caching offline text (${i + 1}/${toCache.size})...")
            val r = api.listDocuments(auth = auth, id = item.id, withHtmlContent = true)
            if (r.code() == 429) {
                onStatus("Cached $i articles (rate limit reached; remaining load on demand).")
                return@runCatching totalSynced
            }
            val html = r.body()?.results?.firstOrNull()?.html_content
            if (!html.isNullOrBlank()) {
                dao.updateHtml(item.id, html)
            }
            delay(3200)
        }

        tokenStore.lastSyncedAtMs = System.currentTimeMillis()
        onStatus("Sync complete: $totalSynced articles ready.")
        totalSynced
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
        syncRemote: Boolean = true
    ) {
        if (totalChunks <= 0) return
        val fraction = ((chunkIndex + 1).toFloat() / totalChunks).coerceIn(0f, 1f)
        dao.updateLocalProgress(docId, chunkIndex, positionMs.coerceAtLeast(0L), totalChunks, fraction)
        if (!syncRemote) return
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
