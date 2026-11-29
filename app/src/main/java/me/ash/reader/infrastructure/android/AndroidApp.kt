package me.ash.reader.infrastructure.android

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ash.reader.BuildConfig
import me.ash.reader.domain.data.DiffMapHolder
import me.ash.reader.domain.model.insights.EmbeddingModelCatalog
import me.ash.reader.domain.service.AccountService
import me.ash.reader.domain.service.EmbeddingsDownloadWorker
import me.ash.reader.domain.service.LocalRssService
import me.ash.reader.domain.service.OpmlService
import me.ash.reader.domain.service.RssService
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.di.ApplicationScope
import me.ash.reader.infrastructure.di.IODispatcher
import me.ash.reader.infrastructure.preference.SettingsProvider
import me.ash.reader.infrastructure.rss.OPMLDataSource
import me.ash.reader.infrastructure.rss.ReaderCacheHelper
import me.ash.reader.infrastructure.rss.RssHelper
import me.ash.reader.ui.ext.PreferencesKey
import me.ash.reader.ui.ext.dataStore
import okhttp3.OkHttpClient
import timber.log.Timber

/** The Application class, where the Dagger components is generated. */
@HiltAndroidApp
class AndroidApp : Application(), Configuration.Provider {

    /**
     * From: [Feeder](https://gitlab.com/spacecowboy/Feeder).
     *
     * Install Conscrypt to handle TLSv1.3 pre Android10.
     */
    init {
        // Cancel TLSv1.3 support pre Android10
        // Security.insertProviderAt(Conscrypt.newProvider(), 1)
    }

    @Inject lateinit var androidDatabase: AndroidDatabase

    @Inject lateinit var workerFactory: HiltWorkerFactory

    @Inject lateinit var workManager: WorkManager

    @Inject lateinit var OPMLDataSource: OPMLDataSource

    @Inject lateinit var rssHelper: RssHelper

    @Inject lateinit var notificationHelper: NotificationHelper

    @Inject lateinit var androidStringsHelper: AndroidStringsHelper

    @Inject lateinit var accountService: AccountService

    @Inject lateinit var localRssService: LocalRssService

    @Inject lateinit var opmlService: OpmlService

    @Inject lateinit var rssService: RssService

    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    @Inject @IODispatcher lateinit var ioDispatcher: CoroutineDispatcher

    @Inject lateinit var okHttpClient: OkHttpClient

    @Inject lateinit var imageLoader: ImageLoader

    @Inject lateinit var imageDownloader: AndroidImageDownloader

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var diffMapHolder: DiffMapHolder

    @Inject lateinit var readerCacheHelper: ReaderCacheHelper

    /**
     * When the application startup.
     * 1. Set the uncaught exception handler
     * 2. Initialize the default account if there is none
     * 3. Synchronize once
     */
    override fun onCreate() {
        super.onCreate()
        CrashHandler(this)
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        applicationScope.launch {
            accountInit()
            repairCurrentAccountData()
            workerInit()
            // Embeddings (M3): the download worker fires when the user enables
            // the tier (or switches models) — WiFi-only, hash-checked, and a
            // no-op while the selected model file is already verified on disk.
            dataStore.data
                .map { prefs ->
                    (prefs[PreferencesKey.booleanKey(PreferencesKey.embeddingsEnabled)] ?: false) to
                        prefs[PreferencesKey.stringKey(PreferencesKey.embeddingsModelId)]
                }
                .distinctUntilChanged()
                .collect { (enabled, modelId) ->
                    val id = modelId ?: EmbeddingModelCatalog.preset().id
                    if (enabled) {
                        // Already verified on disk: the worker only re-checks the
                        // files and kicks off local embedding, so it needs no
                        // network at all (not even mobile data).
                        val downloaded =
                            dataStore.data.first()[
                                PreferencesKey.stringKey(PreferencesKey.embeddingsDownloadedModelId)
                            ] == id
                        EmbeddingsDownloadWorker.enqueue(
                            workManager,
                            id,
                            if (downloaded) EmbeddingsDownloadWorker.Network.NONE
                            else EmbeddingsDownloadWorker.Network.WIFI_ONLY,
                        )
                    } else {
                        EmbeddingsDownloadWorker.cancel(workManager, id)
                    }
                }
        }
        Coil.setImageLoader(imageLoader)
    }

    /** Override the [Configuration.Builder] to provide the [HiltWorkerFactory]. */
    override val workManagerConfiguration: Configuration
        get() =
            Configuration.Builder()
                .setWorkerFactory(workerFactory)
                .setWorkerCoroutineContext(Dispatchers.IO)
                .setMinimumLoggingLevel(android.util.Log.DEBUG)
                .build()

    private suspend fun accountInit() {
        withContext(ioDispatcher) {
            if (accountService.isNoAccount()) {
                launch { accountService.initWithDefaultAccount() }
                    .invokeOnCompletion {
                        rssService.get().doSyncOneTime(accountService.getCurrentAccountId())
                    }
            }
        }
    }

    private suspend fun workerInit() {
        rssService.get().initSync()
        applicationScope.launch(ioDispatcher) {
            runCatching {
                rssService.get().clearKeepArchivedArticles().forEach {
                    readerCacheHelper.deleteCacheFor(articleId = it.id)
                }
            }.onFailure {
                Timber.w(it, "Startup archive cleanup failed")
            }
        }
    }

    private suspend fun repairCurrentAccountData() {
        withContext(ioDispatcher) {
            val account = accountService.getCurrentAccount()
            rssService.get(account.type.id).repairAccountData(account.id!!)
        }
    }
}
