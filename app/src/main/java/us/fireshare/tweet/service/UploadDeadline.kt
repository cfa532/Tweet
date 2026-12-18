package us.fireshare.tweet.service

import android.os.SystemClock
import hprose.common.InvokeSettings
import java.net.SocketTimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.fireshare.tweet.datamodel.HproseService

/** One monotonic deadline inherited by all attempts and requests in this stage. */
internal class UploadDeadline(private val end: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UploadDeadline> {
        const val JSON_MS = 60_000
    }

    fun remainingMillis(): Long {
        val remaining = end - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw SocketTimeoutException("Tweet upload timed out")
        return remaining
    }

    suspend fun <T> stage(budgetMs: Int, operation: suspend () -> T): T {
        val stage = UploadDeadline(minOf(end, SystemClock.elapsedRealtime() + budgetMs))
        // A null RPC result is distinct from expiry. WorkManager cancellation
        // propagates normally instead of being mistaken for an upload failure.
        val result = withTimeoutOrNull(stage.remainingMillis()) {
            withContext(Dispatchers.IO + stage) { Result.success(operation()) }
        } ?: throw SocketTimeoutException("Tweet upload timed out")
        return result.getOrThrow()
    }
}

// InvokeSettings applies to this call only. Never change a shared pooled client.
internal suspend fun <T> HproseService.runUploadAware(
    entry: String, params: Map<*, *>, args: List<ByteArray?> = emptyList(), capMs: Int = Int.MAX_VALUE
): T? {
    val deadline = currentCoroutineContext()[UploadDeadline] ?: return runMApp(entry, params, args)
    currentCoroutineContext().ensureActive()
    return runInterruptible(Dispatchers.IO) {
        val settings = InvokeSettings().apply { timeout = minOf(capMs, deadline.remainingMillis().toInt()) }
        runMApp<T>(entry, params, args, settings)
    }
}
