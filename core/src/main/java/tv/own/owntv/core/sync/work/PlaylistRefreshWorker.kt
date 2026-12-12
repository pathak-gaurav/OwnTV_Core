package tv.own.owntv.core.sync.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.sync.AutoRefresh

/** Only check due times here. Each actual import uses the same unique work as manual sync. */
class PlaylistRefreshWorker(
    context: Context,
    params: WorkerParameters,
    private val refresh: AutoRefresh,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        refresh.check(includeStartup = false)
        return Result.success()
    }

    companion object {
        private const val NAME = "owntv-periodic-catalog-check"

        fun schedule(context: Context, enabled: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (!enabled) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<PlaylistRefreshWorker>(30, TimeUnit.MINUTES)
                .setConstraints(ConnectivityObserver.anyNetwork())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
