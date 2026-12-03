package io.github.mhaw.readwisecar

import android.app.Application
import io.github.mhaw.readwisecar.data.ArticleDatabase
import io.github.mhaw.readwisecar.data.ReadwiseApi
import io.github.mhaw.readwisecar.data.ReadwiseRepository
import io.github.mhaw.readwisecar.data.ReadwiseSyncWorker
import io.github.mhaw.readwisecar.data.TokenStore

class ReadwiseCarApp : Application() {
    lateinit var tokenStore: TokenStore
    lateinit var database: ArticleDatabase
    lateinit var repository: ReadwiseRepository

    override fun onCreate() {
        super.onCreate()
        tokenStore = TokenStore(this)
        database = ArticleDatabase.create(this)
        repository = ReadwiseRepository(
            api = ReadwiseApi.create(),
            dao = database.articleDao(),
            tokenStore = tokenStore
        )
        ReadwiseSyncWorker.syncSchedule(this, tokenStore.autoSyncEnabled)
    }
}
