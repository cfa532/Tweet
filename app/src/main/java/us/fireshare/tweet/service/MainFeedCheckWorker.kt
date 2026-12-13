package us.fireshare.tweet.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import java.util.concurrent.TimeUnit

/**
 * Checks the main feed in background and lets the UI decide where to show the banner.
 *
 * Runs every 15 minutes, the interval iOS asks for, because each run calls
 * update_following_tweets, a heavy write on the user's home node. It is a
 * one-time request that reschedules itself so that coming to the foreground
 * can replace the pending run (see [reschedule]).
 */
@HiltWorker
class MainFeedCheckWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            Timber.tag(TAG).d("Checking main feed for new tweets")

            if (!HproseInstance.isOnline.value) {
                Timber.tag(TAG).d("Offline: skipping main feed check")
                return@withContext Result.success()
            }

            if (!waitForAppUser()) {
                Timber.tag(TAG).w("AppUser not initialized, skipping main feed check")
                return@withContext Result.success()
            }

            if (HproseInstance.appUser.isGuest()) {
                Timber.tag(TAG).d("User is guest, skipping main feed check")
                return@withContext Result.success()
            }

            val feedTweets = HproseInstance.getTweetFeed(
                pageNumber = 0,
                pageSize = TW_CONST.PAGE_SIZE,
                maxRetries = 1
            )
                .filterNotNull()
                .distinctBy { it.mid }
                .filterNot { it.isPrivate }

            if (feedTweets.isNotEmpty()) {
                Timber.tag(TAG).d("Found ${feedTweets.size} main feed tweets from get_tweet_feed")
                TweetNotificationCenter.post(
                    TweetEvent.MainFeedRefreshed(feedTweets)
                )
            } else {
                Timber.tag(TAG).d("No main feed tweets found from get_tweet_feed")
            }

            val followingTweets = HproseInstance.getTweetFeed(
                pageNumber = 0,
                pageSize = TW_CONST.PAGE_SIZE,
                entry = "update_following_tweets",
                maxRetries = 1
            )
                .filterNotNull()

            val followingNewTweets = followingTweets
                .distinctBy { it.mid }
                .filterNot { it.isPrivate }

            if (followingNewTweets.isNotEmpty()) {
                Timber.tag(TAG).d(
                    "Found ${followingNewTweets.size} new main feed tweets (update_following_tweets=${followingTweets.size})"
                )
                TweetNotificationCenter.post(
                    TweetEvent.MainFeedNewTweetsFound(followingNewTweets)
                )
            } else {
                Timber.tag(TAG).d("No update_following_tweets banner candidates found")
            }

            Result.success()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error checking main feed for new tweets")
            Result.success()
        } finally {
            scheduleNext(applicationContext)
        }
    }

    private suspend fun waitForAppUser(timeoutMillis: Long = 10000L): Boolean {
        val startTime = System.currentTimeMillis()
        Timber.tag(TAG).d("Waiting for appUser initialization (timeout: ${timeoutMillis}ms)")
        while (!HproseInstance.isAppUserInitialized.value && System.currentTimeMillis() - startTime < timeoutMillis) {
            delay(200)
        }
        val elapsed = System.currentTimeMillis() - startTime
        return if (HproseInstance.isAppUserInitialized.value) {
            Timber.tag(TAG).d("appUser initialized after ${elapsed}ms")
            true
        } else {
            Timber.tag(TAG).w("Timeout waiting for appUser initialization after ${elapsed}ms")
            false
        }
    }

    companion object {
        private const val TAG = "MainFeedCheckWorker"
        private const val UNIQUE_WORK_NAME = "MainFeedCheck"
        private const val CHECK_INTERVAL_MINUTES = 15L
        @Volatile private var latestRescheduleOperation: Operation? = null

        fun reschedule(context: Context): Operation {
            return enqueue(context, ExistingWorkPolicy.REPLACE).also {
                latestRescheduleOperation = it
            }
        }

        /**
         * Called from the main-feed session job on its IO dispatcher. Waiting for
         * WorkManager's operation guarantees the old repeat request was replaced
         * before update_following_tweets can start.
         */
        fun waitForLatestReschedule(): Boolean {
            val operation = latestRescheduleOperation ?: return false
            return try {
                operation.result.get()
                true
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed waiting for main feed reschedule")
                false
            }
        }

        private fun scheduleNext(context: Context) {
            enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }

        private fun enqueue(context: Context, policy: ExistingWorkPolicy): Operation {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<MainFeedCheckWorker>()
                .setInitialDelay(CHECK_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            return WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                policy,
                request
            )
        }
    }
}
