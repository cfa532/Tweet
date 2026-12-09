package us.fireshare.tweet.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.datamodel.UserContentType
import us.fireshare.tweet.widget.VideoManager
import us.fireshare.tweet.widget.ImageCacheManager

/**
 * Warms a tweet list's cache while the user is on it: the main feed, a profile's tweets,
 * and the app user's bookmark and favorite lists. Matches iOS's BackgroundTweetPrefetcher.
 *
 * The visible list only fetches the page the user has scrolled to. This walks ahead of
 * them - one page at a time, and only while the network is otherwise quiet - so the
 * pages they have not reached yet are already cached when they get there.
 *
 * Tweet bodies go through HproseInstance's cache-only page reads without registering
 * anything in Tweet's shared instance registry or publishing rows into a visible list.
 * Each page's distinct authors are then warmed through the normal user cache, one at a
 * time, so their names and avatar ids are available before their rows come on screen.
 *
 * One list is warmed at a time: the one the user most recently opened. Each list keeps its
 * own cursor for the session, so returning to a list resumes where its read-ahead stopped.
 * A profile or saved list stops warming when it leaves the screen. The main feed pauses
 * while it is hidden and resumes when it is shown again. Read-ahead runs until a short
 * page; the main feed's also stops at 5,000 entries (older pages remain available through
 * normal scroll pagination).
 */
object BackgroundTweetPrefetcher {

    private const val TAG = "TweetPrefetch"
    private const val PAGE_SIZE = 20
    private const val MAX_MAIN_FEED_PREFETCH_TWEETS = 5_000
    /** How often to re-check the network while something else is downloading. */
    private const val BUSY_POLL_INTERVAL_MS = 3_000L
    /**
     * Breathing room between two prefetched pages, so a burst of RPCs can never line up
     * with the user starting to scroll.
     */
    private const val PAGE_INTERVAL_MS = 1_000L
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val MAIN_FEED = "main feed"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One list's read-ahead. */
    private class ReadAhead(
        /** Names the list in logs; [stop] and a repeated start match on it. */
        val name: String,
        /** The list's cursor. The main feed's follows whichever account is signed in. */
        val cursorKey: () -> String,
        /** List-specific readiness, re-checked on every poll rather than once at start. */
        val isReady: () -> Boolean,
        val maxEntries: Int,
        val fetchPage: suspend (page: Int, pageSize: Int) -> HproseInstance.CachedTweetPage
    )

    private data class Cursor(val nextPage: Int = 0, val isExhausted: Boolean = false)

    /**
     * How far each list's read-ahead has reached, by [ReadAhead.cursorKey]. Session-scoped:
     * a list resumes across visits and starts over only on [reset].
     */
    private val cursors = mutableMapOf<String, Cursor>()
    /** Bumped by [reset]: a run still in flight from an ended session must not write a cursor. */
    private var session = 0
    /** The list being warmed, if any. */
    private var activeName: String? = null
    private var job: Job? = null
    /**
     * The feed's startup load has finished ([prefetchMainFeed] was called), so showing the
     * main feed again may resume its read-ahead.
     */
    private var isMainFeedArmed = false
    /**
     * Navigation visibility is separate from the process lifecycle: a profile can be
     * foregrounded while the main feed is no longer visible. Main-feed read-ahead must yield
     * to those interactive requests instead of filling the RPC queue behind the scenes.
     */
    @Volatile
    private var isMainFeedVisible = false

    fun setMainFeedVisible(visible: Boolean) {
        isMainFeedVisible = visible
        // Back on the main feed after a profile or saved list took the read-ahead over.
        if (visible && synchronized(this) { isMainFeedArmed }) prefetchMainFeed()
    }

    /**
     * Warm the app user's following feed. TweetFeedViewModel calls this once its startup
     * load is done (and after a feed reset); showing the feed again resumes it.
     *
     * The app user is deliberately NOT inspected here. This can run before the app user's
     * asynchronous initialization finishes, while appUser is still the guest placeholder,
     * and bailing on that would kill the read-ahead with nothing to re-arm it. Readiness is
     * a gate condition instead, re-checked on every poll.
     */
    @Synchronized
    fun prefetchMainFeed() {
        isMainFeedArmed = true
        start(
            ReadAhead(
                name = MAIN_FEED,
                cursorKey = { "main:${appUser.mid}" },
                isReady = {
                    // A guest's main feed is served from the alpha account, not
                    // get_tweet_feed, so there is nothing to prefetch until a real user is
                    // signed in. getTweetFeedService needs appUser.baseUrl; calling ahead of
                    // it would fail fast and burn the failure budget.
                    isMainFeedVisible && !appUser.isGuest() && appUser.baseUrl != null
                },
                maxEntries = MAX_MAIN_FEED_PREFETCH_TWEETS,
                fetchPage = { page, pageSize -> HproseInstance.cacheMainFeedPage(page, pageSize) }
            )
        )
    }

    /**
     * Warm a user's tweets. Called when their profile list appears, once the profile's
     * route has been checked.
     *
     * @param user the profile's current User, read for every page: its read route can
     *   change while the read-ahead runs.
     */
    fun prefetchProfile(userId: MimeiId, user: () -> User) {
        start(
            ReadAhead(
                name = profileName(userId),
                cursorKey = { "profile:$userId" },
                // The profile's User can still be the placeholder while it is restored.
                isReady = { user().mid == userId },
                maxEntries = Int.MAX_VALUE,
                fetchPage = { page, pageSize -> HproseInstance.cacheUserTweetsPage(user(), page, pageSize) }
            )
        )
    }

    /** Warm the app user's bookmark or favorite list. Called when that list appears. */
    fun prefetchSavedList(type: UserContentType) {
        val userId = appUser.mid
        start(
            ReadAhead(
                name = savedListName(userId, type),
                cursorKey = { "$type:$userId" },
                isReady = { !appUser.isGuest() && appUser.mid == userId },
                maxEntries = Int.MAX_VALUE,
                fetchPage = { page, pageSize ->
                    HproseInstance.cacheSavedListPage(appUser, type, page, pageSize)
                }
            )
        )
    }

    /**
     * Stop warming a profile when it leaves the screen: its pages are only worth reading
     * while the user is on it. Its cursor is kept, so the read-ahead resumes on return.
     */
    fun stopProfile(userId: MimeiId) = stop(profileName(userId))

    /** Stop warming a saved list when it leaves the screen. Its cursor is kept. */
    fun stopSavedList(type: UserContentType) = stop(savedListName(appUser.mid, type))

    /**
     * Stop and forget every cursor. Called when the session they belong to ends (logout or
     * a user change), so the next account does not inherit them.
     */
    @Synchronized
    fun reset() {
        job?.cancel()
        job = null
        activeName = null
        isMainFeedArmed = false
        session++
        cursors.clear()
    }

    private fun profileName(userId: MimeiId) = "profile ${userId.take(8)}"

    private fun savedListName(userId: MimeiId, type: UserContentType) =
        "${if (type == UserContentType.BOOKMARKS) "bookmarks" else "favorites"} ${userId.take(8)}"

    /** Switch the read-ahead to [readAhead]. Whatever was being warmed stops; its cursor is kept. */
    @Synchronized
    private fun start(readAhead: ReadAhead) {
        if (activeName == readAhead.name && job?.isActive == true) return
        job?.cancel()
        activeName = readAhead.name
        val runSession = session
        job = scope.launch { run(readAhead, runSession) }
    }

    @Synchronized
    private fun stop(name: String) {
        if (activeName != name) return
        job?.cancel()
        job = null
        activeName = null
    }

    /**
     * Claim the next page of [cursorKey]. Returns null once the backend has run out or the
     * list's read-ahead limit is reached.
     */
    @Synchronized
    private fun claimNextPage(cursorKey: String, maxEntries: Int): Int? {
        val cursor = cursors[cursorKey] ?: Cursor()
        if (cursor.isExhausted || cursor.nextPage.toLong() * PAGE_SIZE >= maxEntries) return null
        return cursor.nextPage
    }

    /**
     * Publish a run's progress. Returns false once the session has ended, which is how a
     * coroutine still in flight when [reset] ran is stopped from writing a cursor the next
     * session would inherit.
     */
    @Synchronized
    private fun commitProgress(runSession: Int, cursorKey: String, nextPage: Int, exhausted: Boolean): Boolean {
        if (session != runSession) return false
        cursors[cursorKey] = Cursor(nextPage, exhausted)
        return true
    }

    private suspend fun run(readAhead: ReadAhead, runSession: Int) {
        var consecutiveFailures = 0
        val name = readAhead.name

        while (currentCoroutineContext().isActive) {
            if (!waitForQuietNetwork(readAhead)) return
            val cursorKey = readAhead.cursorKey()
            val page = claimNextPage(cursorKey, readAhead.maxEntries) ?: return

            try {
                val cachedPage = readAhead.fetchPage(page, PAGE_SIZE)
                // No detached fan-out: author reads share this run's cancellation and
                // foreground/bandwidth gate. The user cache deduplicates repeated authors.
                for (authorId in cachedPage.authorIds) {
                    if (authorId.isBlank() || authorId == TW_CONST.GUEST_ID) continue
                    if (!waitForQuietNetwork(readAhead)) return
                    HproseInstance.preloadTweetAuthor(authorId)
                }
                val rowCount = cachedPage.rowCount
                consecutiveFailures = 0
                // A short page is the backend's end-of-list signal - the same rule the
                // visible lists' pagination uses.
                val exhausted = rowCount < PAGE_SIZE
                if (!commitProgress(runSession, cursorKey, page + 1, exhausted)) return
                if (exhausted) {
                    Timber.tag(TAG).d("$name page $page -> $rowCount row(s), list exhausted")
                    return
                }
                Timber.tag(TAG).d("$name page $page -> $rowCount row(s) cached")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                consecutiveFailures++
                Timber.tag(TAG).w(
                    "$name page $page failed ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): $e"
                )
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return
            }

            delay(PAGE_INTERVAL_MS)
        }
    }

    /** Suspends until nothing else is using the network. */
    private suspend fun waitForQuietNetwork(readAhead: ReadAhead): Boolean {
        while (currentCoroutineContext().isActive) {
            if (isTrafficLow(readAhead)) return true
            delay(BUSY_POLL_INTERVAL_MS)
        }
        return false
    }

    private suspend fun isTrafficLow(readAhead: ReadAhead): Boolean {
        if (!HproseInstance.isOnline.value) return false
        if (!readAhead.isReady()) return false

        // Both reads below are main-thread only: ProcessLifecycleOwner's lifecycle, and
        // ExoPlayer state inside hasSpareBandwidth.
        return withContext(Dispatchers.Main) {
            // Backgrounded: the app should not open connections the user did not ask for.
            val foreground = ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
            // Video is the app's real bandwidth consumer.
            foreground && VideoManager.canRunIdleMediaPreload() &&
                !ImageCacheManager.isOnScreenImageLoading()
        }
    }
}
