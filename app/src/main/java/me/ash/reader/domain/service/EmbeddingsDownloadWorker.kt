package me.ash.reader.domain.service

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.ash.reader.domain.model.insights.EmbeddingModelCatalog
import me.ash.reader.ui.ext.PreferencesKey
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.put
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Acquires the selected embedding model + its WordPiece vocab (M3):
 * WiFi-only, sha256-verified against [EmbeddingModelCatalog], stored
 * app-privately under filesDir/models/<modelId>/. NOT bundled in the APK.
 *
 * Triggered by the embeddingsEnabled preference flipping on (AndroidApp
 * observer) or the model picker changing. On success: marks the downloaded
 * model, then chains the embedding + rank pass so vectors land immediately.
 *
 * Failure handling: any verification failure deletes partial files and the
 * work result retries (WorkManager backoff while the WiFi constraint holds);
 * the embeddingsEnabled preference is untouched so the UI keeps reflecting
 * user intent and retry stays possible.
 */
@HiltWorker
class EmbeddingsDownloadWorker
@AssistedInject
constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val workManager: WorkManager,
    private val accountService: AccountService,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val modelId =
            inputData.getString(KEY_MODEL_ID)
                ?: applicationContext.dataStore.data.first()[PreferencesKey.stringKey(
                    PreferencesKey.embeddingsModelId
                )]
                ?: EmbeddingModelCatalog.preset().id
        return tryDownload(modelId)
    }

    private suspend fun tryDownload(modelId: String): Result {
        val entry = EmbeddingModelCatalog.byId(modelId)
        if (entry == null || !entry.available) {
            Timber.tag(TAG).w("Model %s unavailable — skipping download", modelId)
            return Result.failure()
        }

        val modelDir = File(applicationContext.filesDir, "models/$modelId").apply { mkdirs() }
        val modelFile = File(modelDir, MODEL_FILE)
        val vocabFile = File(modelDir, VOCAB_FILE)

        val network =
            inputData.getString(KEY_NETWORK)?.let { runCatching { Network.valueOf(it) }.getOrNull() }
                ?: Network.WIFI_ONLY
        if (network == Network.NONE &&
            !(verify(modelFile, entry.modelSha256) && verify(vocabFile, entry.vocabSha256))
        ) {
            // Queued as a local re-check, but the files are missing or corrupt.
            // A repair is a real ~25 MB download, so it must not ride on this
            // unconstrained request: forget the stale "downloaded" mark and
            // queue the normal Wi-Fi-only download after this one finishes.
            Timber.tag(TAG).w("Model %s failed verification — repairing over Wi-Fi", modelId)
            applicationContext.dataStore.edit {
                it.remove(PreferencesKey.stringKey(PreferencesKey.embeddingsDownloadedModelId))
            }
            enqueue(workManager, modelId, Network.WIFI_ONLY, ExistingWorkPolicy.APPEND_OR_REPLACE)
            return Result.success()
        }

        return try {
            if (!verify(modelFile, entry.modelSha256)) {
                // The model is ~25 MB; the vocab is small enough not to report.
                downloadTo(entry.modelUrl, modelFile, reportProgress = true)
                check(verify(modelFile, entry.modelSha256)) { "sha256 mismatch for ${modelFile.name}" }
            }
            if (!verify(vocabFile, entry.vocabSha256)) {
                downloadTo(entry.vocabUrl, vocabFile)
                check(verify(vocabFile, entry.vocabSha256)) { "sha256 mismatch for ${vocabFile.name}" }
            }

            applicationContext.dataStore.put(
                PreferencesKey.embeddingsDownloadedModelId,
                modelId,
            )
            Timber.tag(TAG).i("Embedding model %s downloaded and verified", modelId)

            // Vectors + rank pass immediately: the user sees the tier working
            // without waiting for a sync. EmbedWorker enqueues the rank pass.
            val accountId = accountService.currentAccountIdFlow.value
            if (accountId != null) {
                workManager.enqueue(
                    OneTimeWorkRequestBuilder<EmbedWorker>()
                        .addTag(RankWorker.INSIGHTS_WORK_TAG)
                        .setInputData(workDataOf("accountId" to accountId))
                        .build()
                )
            } else {
                RankWorker.enqueueNow(workManager, accountId = null)
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Embedding model download failed for %s", modelId)
            modelFile.delete()
            vocabFile.delete()
            Result.retry()
        }
    }

    private fun verify(file: File, expectedSha256: String): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return digest.joinToString("") { "%02x".format(it) } == expectedSha256
    }

    private fun downloadTo(url: String, target: File, reportProgress: Boolean = false) {
        val tmp = File(target.parentFile, target.name + ".part")
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        try {
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (reportProgress && total > 0) {
                            val percent = (copied * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                setProgressAsync(workDataOf(KEY_PROGRESS to percent))
                            }
                        }
                    }
                }
            }
            check(tmp.length() > 0) { "Empty download: $url" }
            check(tmp.renameTo(target)) { "Could not move ${tmp.name} into place" }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    /** Which network a download request may run on. */
    enum class Network(val type: NetworkType) {
        /** Default: the model download waits for an unmetered network. */
        WIFI_ONLY(NetworkType.UNMETERED),
        /** The user chose "Download now" over mobile data. */
        ANY(NetworkType.CONNECTED),
        /**
         * The model is marked downloaded: only a local re-check + embed. If the
         * files fail verification the worker hands off to [WIFI_ONLY] instead of
         * downloading on this unconstrained request.
         */
        NONE(NetworkType.NOT_REQUIRED),
    }

    companion object {
        private const val TAG = "EmbeddingsDownload"
        const val MODEL_FILE = "model.onnx"
        const val VOCAB_FILE = "tokenizer.json"
        const val KEY_MODEL_ID = "modelId"
        private const val KEY_NETWORK = "network"
        /** Model download progress, 0..100, published while running. */
        const val KEY_PROGRESS = "progress"

        fun uniqueWorkName(modelId: String) = "EMBEDDINGS_DOWNLOAD_$modelId"

        /**
         * Called by the embeddingsEnabled preference observer (and the model
         * picker after switching). Unique name keyed by model. A Wi-Fi-only
         * request keeps a pending or running one, so an app restart doesn't put
         * a mobile-data download back behind Wi-Fi; the other modes replace a
         * request still waiting for Wi-Fi.
         */
        fun enqueue(
            workManager: WorkManager,
            modelId: String,
            network: Network = Network.WIFI_ONLY,
            policy: ExistingWorkPolicy =
                if (network == Network.WIFI_ONLY) ExistingWorkPolicy.KEEP
                else ExistingWorkPolicy.REPLACE,
        ) {
            workManager.enqueueUniqueWork(
                uniqueWorkName(modelId),
                policy,
                OneTimeWorkRequestBuilder<EmbeddingsDownloadWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(network.type).build())
                    .setInputData(workDataOf(KEY_MODEL_ID to modelId, KEY_NETWORK to network.name))
                    .addTag(RankWorker.INSIGHTS_WORK_TAG)
                    .build(),
            )
        }

        /** Turning Topic matching off drops a download still waiting for Wi-Fi. */
        fun cancel(workManager: WorkManager, modelId: String) {
            workManager.cancelUniqueWork(uniqueWorkName(modelId))
        }
    }
}
