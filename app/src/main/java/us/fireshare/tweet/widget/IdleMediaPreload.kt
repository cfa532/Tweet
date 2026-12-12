package us.fireshare.tweet.widget

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.datamodel.TweetCacheManager

/**
 * Preloads media of off-screen rows while a tweet list is at rest, so rows the user scrolls
 * to next draw from disk. Matches iOS's idle media preload.
 *
 * Order: [DIRECTIONAL_ROWS] rows in the last scroll direction, then [OPPOSITE_ROWS] rows
 * opposite it, nearest first. At most [CONCURRENCY] files download at a time, and each one starts only
 * while the window is open (see [waitForWindow]): the list is at rest and on screen, the
 * media on screen has finished loading, the playing video is actually playing, and video has
 * spare bandwidth. A pass ends on scroll, when the list leaves the screen, or when the app is
 * backgrounded; the next scroll stop starts a new one from the new viewport.
 *
 * - Authors: profiles and avatar thumbnails first, including rows without attachments.
 * - Images: the feed-size preview, into the normal image cache. Already on disk: skipped.
 * - Videos: the uploaded poster (when the video has one) into the image cache, then the
 *   first seconds on disk via [VideoHeadPrefetch]. No player is created.
 */
object IdleMediaPreload {

    private const val TAG = "IdlePreload"
    private const val DIRECTIONAL_ROWS = 10
    private const val OPPOSITE_ROWS = 2
    private const val CONCURRENCY = 2
    private const val WINDOW_POLL_MS = 500L

    private sealed interface Item {
        val mid: MimeiId

        data class Author(override val mid: MimeiId) : Item

        data class Image(
            override val mid: MimeiId,
            val url: String?,
            val ownerId: MimeiId,
            val previewMid: MimeiId?
        ) : Item

        data class Video(
            override val mid: MimeiId,
            val url: String,
            val type: MediaType,
            val posterMid: MimeiId?,
            val ownerId: MimeiId
        ) : Item
    }

    /**
     * Starts a pass from the current viewport. The caller cancels the returned job on scroll
     * and replaces it at the next scroll stop.
     *
     * @param visibleTweetIndexes indexes in [tweets] of the rows on screen.
     * @param isListIdle whether the list is at rest right now.
     */
    fun start(
        scope: CoroutineScope,
        context: Context,
        label: String,
        tweets: List<Tweet>,
        visibleTweetIndexes: Set<Int>,
        direction: PreloadDirection,
        coordinator: VideoPlaybackCoordinator,
        isListIdle: () -> Boolean
    ): Job? {
        val first = visibleTweetIndexes.minOrNull() ?: return null
        val last = visibleTweetIndexes.maxOrNull() ?: return null
        val scrollingUp = direction == PreloadDirection.UP
        val belowCount = if (scrollingUp) OPPOSITE_ROWS else DIRECTIONAL_ROWS
        val aboveCount = if (scrollingUp) DIRECTIONAL_ROWS else OPPOSITE_ROWS
        val belowRows = (last + 1 until minOf(tweets.size, last + 1 + belowCount)).toList()
        val aboveRows = (first - 1 downTo maxOf(0, first - aboveCount)).toList()
        val rows = if (scrollingUp) aboveRows + belowRows else belowRows + aboveRows
        // On-screen media is the cells' own job.
        val visibleMids = visibleTweetIndexes
            .flatMap { index -> tweets.getOrNull(index)?.let(::mediaSources).orEmpty() }
            .flatMap { it.attachments.orEmpty() }
            .mapTo(mutableSetOf()) { it.mid }
        val items = collectItems(tweets, rows, visibleMids)
        if (items.isEmpty()) return null

        return scope.launch(Dispatchers.Main) {
            Timber.tag(TAG).d(
                "$label pass: ${items.size} media in ${belowRows.size} rows below, ${aboveRows.size} above"
            )
            var started = 0
            coroutineScope {
                val lanes = Semaphore(CONCURRENCY)
                for (item in items) {
                    lanes.acquire()
                    if (!waitForWindow(context, coordinator, isListIdle)) {
                        lanes.release()
                        break
                    }
                    started++
                    launch(Dispatchers.IO) {
                        try {
                            preload(context, item)
                        } finally {
                            lanes.release()
                        }
                    }
                }
            }
            Timber.tag(TAG).d(
                "$label pass finished: started $started/${items.size} media preloads" +
                    if (started == items.size) "" else " (stopped early)"
            )
        }
    }

    private suspend fun preload(context: Context, item: Item) {
        when (item) {
            is Item.Author -> {
                val user = HproseInstance.preloadTweetAuthor(item.mid) ?: return
                val avatar = user.avatar?.takeIf { it.isNotBlank() } ?: return
                if (ImageCacheManager.hasDiskCachedImage(context, avatar)) return
                ImageCacheManager.downloadAndCacheImage(
                    context = context,
                    imageUrl = HproseInstance.getMediaUrl(avatar, user.baseUrl),
                    mid = avatar,
                    isVisible = false,
                    isAvatar = true,
                    ownerId = user.mid,
                    allowRouteLookup = true
                )
            }
            is Item.Image -> {
                // Disk-cached images need no download: the cell reads them on appear.
                if (ImageCacheManager.hasDiskCachedImage(context, item.mid)) return
                ImageCacheManager.downloadAndCacheImage(
                    context,
                    item.url,
                    item.mid,
                    isVisible = false,
                    ownerId = item.ownerId,
                    previewMid = item.previewMid,
                    allowRouteLookup = true
                )
            }
            is Item.Video -> {
                // The poster goes to disk only: the cell shows it from there on appear.
                if (item.posterMid != null && !ImageCacheManager.hasDiskCachedImage(context, item.mid)) {
                    ImageCacheManager.downloadAndCacheImage(
                        context,
                        item.url,
                        item.mid,
                        isVisible = false,
                        ownerId = item.ownerId,
                        previewMid = item.posterMid,
                        allowRouteLookup = true
                    )
                }
                VideoHeadPrefetch.run(context, item.url, item.mid, item.type)
            }
        }
    }

    /**
     * Waits until the next item may start. Returns false when the pass should end instead:
     * the list moved (the next scroll stop starts a new pass), left the screen, or the app
     * went to the background. Main thread: the checks read player state.
     */
    private suspend fun waitForWindow(
        context: Context,
        coordinator: VideoPlaybackCoordinator,
        isListIdle: () -> Boolean
    ): Boolean {
        while (currentCoroutineContext().isActive) {
            val foreground = ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
            if (!foreground || !isListIdle() || !coordinator.isFeedVisible || !HproseInstance.isOnline.value) {
                return false
            }
            if (VideoManager.canRunIdleMediaPreload() && !ImageCacheManager.isOnScreenImageLoading()) {
                return true
            }
            delay(WINDOW_POLL_MS)
        }
        return false
    }

    private fun collectItems(tweets: List<Tweet>, rows: List<Int>, visibleMids: Set<MimeiId>): List<Item> {
        val seen = visibleMids.toMutableSet()
        val authors = linkedSetOf<MimeiId>()
        val items = mutableListOf<Item>()
        for (row in rows) {
            val tweet = tweets.getOrNull(row) ?: continue
            for (source in mediaSources(tweet)) {
                authors.addAll(listOfNotNull(source.authorId, source.quotedCommentAuthorId, source.originalAuthorId))
                val baseUrl = source.author?.baseUrl?.takeIf { it.isNotBlank() }
                for (attachment in source.attachments.orEmpty()) {
                    if (!seen.add(attachment.mid)) continue
                    when (attachment.type) {
                        MediaType.Image -> items.add(
                            Item.Image(
                                mid = attachment.mid,
                                url = HproseInstance.getMediaUrl(attachment.mid, baseUrl),
                                ownerId = source.authorId,
                                previewMid = attachment.previewMid
                            )
                        )
                        MediaType.Video, MediaType.HLS_VIDEO -> {
                            val url = attachment.url?.takeIf { it.isNotBlank() }
                                ?: HproseInstance.getMediaUrl(attachment.mid, baseUrl)
                                ?: continue
                            items.add(
                                Item.Video(attachment.mid, url, attachment.type, attachment.previewMid, source.authorId)
                            )
                        }
                        else -> Unit
                    }
                }
            }
        }
        // Names and avatars are useful for every row, so warm the window's unique
        // authors before spending its lanes on larger attachment downloads.
        return authors.filter { it.isNotBlank() && it != TW_CONST.GUEST_ID }.map { Item.Author(it) } + items
    }

    /**
     * The tweets whose media a row shows: its own, and the retweeted or quoted original if it
     * is in memory. Memory only, like the coordinator's video list: no database read here.
     */
    private fun mediaSources(tweet: Tweet): List<Tweet> {
        val original = tweet.originalTweetId?.let { TweetCacheManager.getCachedTweetMemoryOnly(it) }
        return listOfNotNull(tweet, original)
    }
}
