package us.fireshare.tweet.service

import android.os.SystemClock
import hprose.common.InvokeSettings
import java.net.SocketTimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import us.fireshare.tweet.datamodel.HproseService

/**
 * The time one upload stage may go without progress, inherited by all its attempts
 * and requests. It does not limit the total: a slow link can need far longer than
 * any fixed time for a large video.
 */
internal class UploadDeadline(
    private val budgetMs: Int,
    private val now: () -> Long = SystemClock::elapsedRealtime
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UploadDeadline> {
        const val JSON_MS = 60_000
    }

    private var end = now() + budgetMs
    private val mostBytes = mutableMapOf<String, Long>()

    /** Restarts the budget after confirmed progress. An expired stage stays expired. */
    @Synchronized
    fun progressed() {
        val time = now()
        if (time < end) end = time + budgetMs
    }

    /**
     * [bytes] is how much has been sent by [route]. A retry on the same route sends
     * the same bytes again, so only a new maximum is progress.
     */
    @Synchronized
    fun progressed(route: String, bytes: Long) {
        if (bytes <= (mostBytes[route] ?: 0L)) return
        mostBytes[route] = bytes
        progressed()
    }

    @Synchronized
    fun remainingMillis(): Long {
        val remaining = end - now()
        if (remaining <= 0) throw SocketTimeoutException("Tweet upload timed out")
        return remaining
    }

    suspend fun <T> run(operation: suspend () -> T): T = coroutineScope {
        val work = async(Dispatchers.IO + this@UploadDeadline) { operation() }
        // Progress moves the end, so check it again after each wait. On expiry
        // remainingMillis() throws, and this scope cancels the work and waits for it.
        // WorkManager cancellation propagates normally instead of being mistaken
        // for an upload failure; a null result is distinct from an elapsed wait.
        var result: Result<T>? = null
        while (result == null) {
            result = withTimeoutOrNull(remainingMillis()) { Result.success(work.await()) }
        }
        result.getOrThrow()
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
