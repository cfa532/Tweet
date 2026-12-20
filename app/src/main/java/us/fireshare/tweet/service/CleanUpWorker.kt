package us.fireshare.tweet.service

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.Worker
import androidx.work.WorkerParameters
import timber.log.Timber
import us.fireshare.tweet.datamodel.TweetCacheDatabase
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.widget.ImageCacheManager
import us.fireshare.tweet.widget.VideoManager

class CleanUpWorker(context: Context, workerParams: WorkerParameters) : Worker(context, workerParams) {
    companion object {
        @OptIn(UnstableApi::class)
        internal fun cleanupMediaCaches(context: Context) {
            val permanent = TweetCacheManager.permanentMediaIds(context)
            val avatars = TweetCacheDatabase.getInstance(context).tweetDao()
                .getAllCachedUsers().mapNotNull { it.user.avatar }
            ImageCacheManager.cleanupDiskCache(context, permanent + avatars)
            VideoManager.cleanupDiskCache(context, permanent)
        }
    }
    @OptIn(UnstableApi::class)
    override fun doWork(): Result {
        try {
            cleanupMediaCaches(applicationContext)
            Timber.tag("CleanUpWorker").d("Clean up finished!!!!")

            return Result.success()
        } catch (e: Exception) {
            e.printStackTrace()
            Timber.tag("CleanUpWorker").e(e.toString())
            return Result.failure()
        }
    }
}
