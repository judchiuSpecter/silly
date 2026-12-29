package dev.photohub.shared.platform

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.photohub.shared.data.PhotoActionsController
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * Background sync entry point on Android. Source refresh + thumbnail prefetch
 * are still TODO(M3); the daily Trash purge sweep runs here already, since it
 * is already scheduled for once a day and needs no network or camera access.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params), KoinComponent {
    override suspend fun doWork(): Result {
        // TODO(M3): refresh enabled sources, update index, prefetch thumbnails.
        runCatching { get<PhotoActionsController>().purgeExpired() }
        return Result.success()
    }
}
