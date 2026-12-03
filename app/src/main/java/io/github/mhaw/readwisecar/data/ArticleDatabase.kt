package io.github.mhaw.readwisecar.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "articles")
data class ArticleEntity(
    @PrimaryKey val id: String,
    val title: String,
    val author: String,
    val siteName: String = "",
    val category: String,
    val location: String,
    val wordCount: Int,
    val readingProgress: Float,
    val imageUrl: String?,
    val htmlContent: String?,
    val updatedAt: String,
    val lastPlayedChunk: Int = 0,
    val lastPlayedPositionMs: Long = 0L,
    val totalChunks: Int = 0
)

@Dao
interface ArticleDao {
    @Query("SELECT * FROM articles WHERE location = :location ORDER BY updatedAt DESC")
    suspend fun getByLocation(location: String): List<ArticleEntity>

    @Query("SELECT * FROM articles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ArticleEntity?

    @Query("SELECT * FROM articles WHERE location != 'archive' ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getMostRecentArticle(): ArticleEntity?

    @Query(
        "SELECT * FROM articles WHERE location != 'archive' AND (" +
            "title LIKE '%' || :query || '%' OR " +
            "author LIKE '%' || :query || '%' OR " +
            "siteName LIKE '%' || :query || '%') " +
            "ORDER BY CASE location WHEN 'shortlist' THEN 0 WHEN 'later' THEN 1 WHEN 'new' THEN 2 ELSE 3 END, " +
            "updatedAt DESC LIMIT 30"
    )
    suspend fun searchArticles(query: String): List<ArticleEntity>

    @Query(
        "SELECT * FROM articles WHERE htmlContent IS NOT NULL AND htmlContent != '' AND location != 'archive' " +
            "ORDER BY CASE location WHEN 'shortlist' THEN 0 WHEN 'later' THEN 1 WHEN 'new' THEN 2 ELSE 3 END, " +
            "updatedAt DESC"
    )
    suspend fun getReadyQueue(): List<ArticleEntity>

    @Query(
        "SELECT * FROM articles WHERE htmlContent IS NOT NULL AND htmlContent != '' AND location != 'archive' " +
            "ORDER BY CASE location WHEN 'shortlist' THEN 0 WHEN 'later' THEN 1 WHEN 'new' THEN 2 ELSE 3 END, " +
            "updatedAt DESC"
    )
    fun observeReadyQueue(): Flow<List<ArticleEntity>>

    @Query(
        "SELECT * FROM articles WHERE location != 'archive' " +
            "ORDER BY CASE location WHEN 'shortlist' THEN 0 WHEN 'later' THEN 1 WHEN 'new' THEN 2 ELSE 3 END, " +
            "updatedAt DESC LIMIT 20"
    )
    suspend fun getPriorityQueue(): List<ArticleEntity>

    @Query(
        "SELECT * FROM articles WHERE htmlContent IS NULL AND location != 'archive' " +
            "ORDER BY CASE location WHEN 'shortlist' THEN 0 WHEN 'later' THEN 1 WHEN 'new' THEN 2 ELSE 3 END, " +
            "updatedAt DESC LIMIT :limit"
    )
    suspend fun getMissingHtml(limit: Int): List<ArticleEntity>

    @Query("SELECT COUNT(*) FROM articles WHERE location != 'archive'")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM articles WHERE htmlContent IS NOT NULL AND location != 'archive'")
    fun observeCachedHtmlCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<ArticleEntity>)

    @Query("UPDATE articles SET htmlContent = :html WHERE id = :id")
    suspend fun updateHtml(id: String, html: String)

    @Query("UPDATE articles SET lastPlayedChunk = :chunk, lastPlayedPositionMs = :positionMs, totalChunks = :total, readingProgress = :progress WHERE id = :id")
    suspend fun updateLocalProgress(
        id: String,
        chunk: Int,
        positionMs: Long,
        total: Int,
        progress: Float
    )

    @Query("UPDATE articles SET location = :location WHERE id = :id")
    suspend fun updateLocation(id: String, location: String)

    @Query("DELETE FROM articles WHERE location != 'archive' AND id NOT IN (:activeIds)")
    suspend fun deleteNonArchivedNotIn(activeIds: List<String>): Int

    @Query("DELETE FROM articles WHERE location != 'archive'")
    suspend fun deleteAllNonArchived(): Int

    @Query("DELETE FROM articles WHERE location = 'archive'")
    suspend fun deleteArchived()
}

@Database(entities = [ArticleEntity::class], version = 3, exportSchema = false)
abstract class ArticleDatabase : RoomDatabase() {
    abstract fun articleDao(): ArticleDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE articles ADD COLUMN lastPlayedPositionMs INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE articles ADD COLUMN siteName TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        fun create(context: Context): ArticleDatabase = Room.databaseBuilder(
            context.applicationContext,
            ArticleDatabase::class.java,
            "readwise_car.db"
        )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
    }
}
