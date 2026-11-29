package me.ash.reader.ui.page.settings.troubleshooting

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.ash.reader.domain.data.Log
import me.ash.reader.domain.data.SyncLogger
import me.ash.reader.domain.model.insights.EmbeddingModelCatalog
import me.ash.reader.domain.service.EmbeddingsDownloadWorker
import me.ash.reader.domain.service.AccountService
import me.ash.reader.domain.service.InsightsExportService
import me.ash.reader.domain.service.OpmlService
import me.ash.reader.domain.service.RssService
import me.ash.reader.infrastructure.di.ApplicationScope
import me.ash.reader.infrastructure.di.DefaultDispatcher
import me.ash.reader.infrastructure.di.IODispatcher
import me.ash.reader.infrastructure.di.MainDispatcher
import me.ash.reader.ui.ext.PreferencesKey
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.fromDataStoreToJSONString
import me.ash.reader.ui.ext.put
import me.ash.reader.ui.ext.fromJSONStringToDataStore

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TroubleshootingViewModel
@Inject
constructor(
    @param:ApplicationContext private val context: Context,
    private val accountService: AccountService,
    private val rssService: RssService,
    private val opmlService: OpmlService,
    private val insightsExportService: InsightsExportService,
    @param:IODispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    val workManager: WorkManager,
    private val syncLogger: SyncLogger,
) : ViewModel() {

    private val _troubleshootingUiState = MutableStateFlow(TroubleshootingUiState())
    val troubleshootingUiState: StateFlow<TroubleshootingUiState> =
        _troubleshootingUiState.asStateFlow()

    /**
     * Topic matching (embeddings) state: the toggle and model come from preferences;
     * the status line reads the selected model's download work, so progress shows
     * while it runs and "ready" once the verified file is on disk.
     */
    val embeddingsUiState: StateFlow<EmbeddingsUiState> =
        context.dataStore.data
            .map { prefs ->
                Triple(
                    prefs[PreferencesKey.booleanKey(PreferencesKey.embeddingsEnabled)] ?: false,
                    prefs[PreferencesKey.stringKey(PreferencesKey.embeddingsModelId)]
                        ?: EmbeddingModelCatalog.preset().id,
                    prefs[PreferencesKey.stringKey(PreferencesKey.embeddingsDownloadedModelId)],
                )
            }
            .distinctUntilChanged()
            .flatMapLatest { (enabled, modelId, downloadedModelId) ->
                workManager
                    .getWorkInfosForUniqueWorkFlow(EmbeddingsDownloadWorker.uniqueWorkName(modelId))
                    .map { infos ->
                        EmbeddingsUiState(
                            enabled = enabled,
                            modelId = modelId,
                            downloaded = downloadedModelId == modelId,
                            status =
                                embeddingsStatus(
                                    enabled = enabled,
                                    downloaded = downloadedModelId == modelId,
                                    work = infos.firstOrNull(),
                                ),
                        )
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EmbeddingsUiState())

    private fun setEmbeddingsEnabled(enabled: Boolean) {
        viewModelScope.launch(ioDispatcher) {
            context.dataStore.put(PreferencesKey.embeddingsEnabled, enabled)
        }
    }

    /**
     * Turning Topic matching on needs a one-time model download. Off Wi-Fi, ask
     * first instead of silently waiting: the caller shows the mobile-data dialog.
     *
     * @return true when the dialog should be shown (nothing changed yet).
     */
    fun toggleEmbeddings(): Boolean {
        val state = embeddingsUiState.value
        if (!state.enabled && !state.downloaded && !isOnUnmeteredNetwork()) return true
        setEmbeddingsEnabled(!state.enabled)
        return false
    }

    /** Dialog choice: enable, and download now over mobile data or wait for Wi-Fi. */
    fun enableEmbeddings(downloadOnMobileData: Boolean) {
        if (downloadOnMobileData) {
            EmbeddingsDownloadWorker.enqueue(
                workManager,
                embeddingsUiState.value.modelId,
                EmbeddingsDownloadWorker.Network.ANY,
            )
        }
        setEmbeddingsEnabled(true)
    }

    private fun isOnUnmeteredNetwork(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }

    /** Only catalog entries marked available may be written (see [EmbeddingModelCatalog]). */
    fun selectEmbeddingModel(modelId: String) {
        if (EmbeddingModelCatalog.byId(modelId)?.available != true) return
        viewModelScope.launch(ioDispatcher) {
            context.dataStore.put(PreferencesKey.embeddingsModelId, modelId)
        }
    }

    fun showWarningDialog() {
        _troubleshootingUiState.update { it.copy(warningDialogVisible = true) }
    }

    fun hideWarningDialog() {
        _troubleshootingUiState.update { it.copy(warningDialogVisible = false) }
    }

    fun tryImport(context: Context, byteArray: ByteArray) {
        //        if (!byteArray.isProbableProtobuf()) {
        //            showWarningDialog()
        //        } else {
        importPreferencesFromJSON(context, byteArray)
        //        }
    }

    fun importPreferencesFromJSON(context: Context, byteArray: ByteArray) {
        viewModelScope.launch(ioDispatcher) { String(byteArray).fromJSONStringToDataStore(context) }
    }

    fun exportPreferencesAsJSON(context: Context, callback: (ByteArray) -> Unit = {}) {
        viewModelScope.launch(ioDispatcher) {
            callback(context.fromDataStoreToJSONString().toByteArray())
        }
    }

    /** Full insights export (events, sessions, ranks, related articles) for offline evaluation. */
    fun exportInsightsAsJSON(callback: (String) -> Unit = {}) {
        viewModelScope.launch(ioDispatcher) { callback(insightsExportService.buildExportJson()) }
    }

    suspend fun getSyncLogs(): List<Log> = syncLogger.list()

    fun clearSyncLogs() = viewModelScope.launch { syncLogger.clear() }
}

sealed interface EmbeddingsStatus {
    data object Off : EmbeddingsStatus
    data object WaitingForWifi : EmbeddingsStatus
    data class Downloading(val percent: Int) : EmbeddingsStatus
    data object Retrying : EmbeddingsStatus
    data object Ready : EmbeddingsStatus
}

data class EmbeddingsUiState(
    val enabled: Boolean = false,
    val modelId: String = EmbeddingModelCatalog.preset().id,
    /** The selected model's verified files are on disk. */
    val downloaded: Boolean = false,
    val status: EmbeddingsStatus = EmbeddingsStatus.Off,
)

internal fun embeddingsStatus(
    enabled: Boolean,
    downloaded: Boolean,
    work: WorkInfo?,
): EmbeddingsStatus =
    when {
        !enabled -> EmbeddingsStatus.Off
        work?.state == WorkInfo.State.RUNNING ->
            EmbeddingsStatus.Downloading(
                work.progress.getInt(EmbeddingsDownloadWorker.KEY_PROGRESS, 0)
            )
        downloaded -> EmbeddingsStatus.Ready
        // Enqueued again after a failed attempt (Result.retry()).
        work?.state == WorkInfo.State.ENQUEUED && work.runAttemptCount > 0 ->
            EmbeddingsStatus.Retrying
        // Enqueued with the unmetered-network constraint unmet, or not picked up yet.
        else -> EmbeddingsStatus.WaitingForWifi
    }

data class TroubleshootingUiState(
    val isLoading: Boolean = false,
    val warningDialogVisible: Boolean = false,
)
