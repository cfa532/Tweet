package us.fireshare.tweet.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.service.BackgroundTweetPrefetcher
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.HproseInstance.dao
import us.fireshare.tweet.HproseInstance.fetchUser
import us.fireshare.tweet.HproseInstance.getAlphaIds
import us.fireshare.tweet.HproseInstance.loadCachedTweets
import us.fireshare.tweet.R
import us.fireshare.tweet.TweetApplication.Companion.applicationScope
import us.fireshare.tweet.TweetApplication.Companion.foregroundEntryCheck
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import us.fireshare.tweet.service.UploadTweetWorker
import java.lang.ref.WeakReference
import javax.inject.Inject
import kotlin.math.max

@HiltViewModel
class TweetFeedViewModel @Inject constructor() : ViewModel() {
    private val _tweets = MutableStateFlow<List<Tweet>>(emptyList())
    val tweets: StateFlow<List<Tweet>> get() = _tweets.asStateFlow()
    private val _pendingNewTweets = MutableStateFlow<List<Tweet>>(emptyList())
    val pendingNewTweets: StateFlow<List<Tweet>> get() = _pendingNewTweets.asStateFlow()
    private val _showNewTweetsBanner = MutableStateFlow(false)
    val showNewTweetsBanner: StateFlow<Boolean> get() = _showNewTweetsBanner.asStateFlow()

    // Indicate the first time TweeFeed screen is loading.
    var initState = MutableStateFlow(true)      // initial load state
    
    // Retry status message (null when not retrying)
    private val _retryMessage = MutableStateFlow<String?>(null)
    val retryMessage: StateFlow<String?> get() = _retryMessage.asStateFlow()
    
    // Context reference for accessing string resources
    private var contextRef = WeakReference<Context>(null)
    
    // Track if ViewModel has been initialized to prevent race conditions
    private var isInitialized = false
    @Volatile
    private var isMainFeedAtTop = true
    private val tweetRowTimestamps = mutableMapOf<MimeiId, Long>()

    // Cache-first paging for a signed-in user's main feed, as on iOS. While the user
    // scrolls, a page the cache can fill is shown from the cache and the server is not
    // asked, so a fling never waits at the bottom spinner. When the scroll stops, the
    // pages on screen are re-read in full for fresh counts, and the other cache-shown
    // pages are re-read with the ids already held, which get_tweet_feed answers with
    // stubs instead of full tweets. Cached pages drift from server pages by the null
    // slots the cache does not keep, so a page's known ids include its neighbours'.
    private val pageReadLock = Any()
    private val pageTweetIds = mutableMapOf<Int, List<MimeiId>>()
    private val cacheOnlyPages = mutableSetOf<Int>()
    private val pageFullReadAt = mutableMapOf<Int, Long>()
    private val minimumFullReadIntervalMs = 60_000L
    @Volatile
    private var isFeedScrolling = false
    private var stopReadJob: Job? = null

    private data class DeferredPageRead(val page: Int, val isFullRead: Boolean, val wasOwed: Boolean)

    private fun rememberTweetRowTimestamps(tweets: List<Tweet>) {
        tweets.forEach { tweet ->
            tweet.rowTimestamp?.let { rowTimestamp ->
                tweetRowTimestamps[tweet.mid] = rowTimestamp
            }
        }
    }

    private fun Tweet.feedOrderingTimestamp(): Long {
        return tweetRowTimestamps[mid] ?: timestamp
    }

    private fun mergeAndSortTweets(currentTweets: List<Tweet>, incomingTweets: List<Tweet>): List<Tweet> {
        return (currentTweets + incomingTweets)
            .distinctBy { tweet: Tweet -> tweet.mid }
            .sortedByDescending { tweet: Tweet -> tweet.feedOrderingTimestamp() }
    }

    private fun mergeTweetsIntoFeed(incomingTweets: List<Tweet>) {
        _tweets.update { currentTweets ->
            val currentTweetIds = currentTweets.map { it.mid }.toSet()
            val trulyNewTweets = incomingTweets.filter { it.mid !in currentTweetIds }

            if (trulyNewTweets.isNotEmpty()) {
                mergeAndSortTweets(currentTweets, trulyNewTweets)
            } else {
                currentTweets
            }
        }
    }

    private fun mergeTopPageTweetsIntoFeed(incomingTweets: List<Tweet>) {
        _tweets.update { currentTweets ->
            val visibleIncomingTweets = incomingTweets.filter { tweet -> !tweet.isPrivate }

            if (visibleIncomingTweets.isNotEmpty()) {
                mergeAndSortTweets(currentTweets, visibleIncomingTweets)
            } else {
                currentTweets
            }
        }
    }

    private fun isNewerThanCurrentFeedTop(tweet: Tweet): Boolean {
        val topTweet = _tweets.value.firstOrNull() ?: return true
        val tweetTimestamp = tweet.feedOrderingTimestamp()
        val topTimestamp = topTweet.feedOrderingTimestamp()
        return tweetTimestamp > topTimestamp ||
            (tweetTimestamp == topTimestamp && tweet.mid > topTweet.mid)
    }

    private fun isPendingNewFeedTweet(tweet: Tweet, visibleTweetIds: Set<MimeiId>): Boolean {
        return !tweet.isPrivate &&
            tweet.mid !in visibleTweetIds &&
            isNewerThanCurrentFeedTop(tweet)
    }

    private fun updateNewTweetsSnapshot(incomingTweets: List<Tweet>) {
        val visibleTweetIds = _tweets.value.map { it.mid }.toSet()
        val snapshot = (_pendingNewTweets.value + incomingTweets)
            .distinctBy { tweet -> tweet.mid }
            .filter { tweet -> isPendingNewFeedTweet(tweet, visibleTweetIds) }
            .sortedByDescending { tweet -> tweet.feedOrderingTimestamp() }

        _pendingNewTweets.value = snapshot
        _showNewTweetsBanner.value = snapshot.isNotEmpty()

        val cacheKey = TweetCacheManager.getMainFeedCacheId(appUser.mid)
        snapshot.forEach { tweet ->
            TweetCacheManager.saveTweet(tweet, cacheKey)
        }
        Timber.tag("TweetFeedViewModel").d("New tweet banner snapshot: ${snapshot.size} unrendered candidate(s)")
    }

    private fun processMainFeedRefreshTweets(incomingTweets: List<Tweet>, reason: String) {
        rememberTweetRowTimestamps(incomingTweets)
        if (isMainFeedAtTop) {
            clearPendingNewTweets()
            mergeTopPageTweetsIntoFeed(incomingTweets)
            Timber.tag("TweetFeedViewModel")
                .d("$reason: feed at top, merged ${incomingTweets.size} get_tweet_feed tweet(s) immediately")
        } else {
            updateNewTweetsSnapshot(incomingTweets)
            Timber.tag("TweetFeedViewModel")
                .d("$reason: feed not at top, staged ${incomingTweets.size} get_tweet_feed tweet(s) behind banner")
        }
    }

    fun visiblePendingNewTweetsSnapshot(): List<Tweet> {
        val visibleTweetIds = _tweets.value.map { tweet -> tweet.mid }.toSet()
        return _pendingNewTweets.value
            .filter { tweet -> isPendingNewFeedTweet(tweet, visibleTweetIds) }
            .sortedByDescending { tweet -> tweet.feedOrderingTimestamp() }
    }

    private fun clearPendingNewTweets() {
        _pendingNewTweets.value = emptyList()
        _showNewTweetsBanner.value = false
    }

    fun applyPendingNewTweets() {
        val pendingTweets = _pendingNewTweets.value
        val visibleTweetIds = _tweets.value.map { tweet -> tweet.mid }.toSet()
        val tweetsToApply = pendingTweets.filter { tweet ->
            isPendingNewFeedTweet(tweet, visibleTweetIds)
        }
        val staleCount = pendingTweets.size - tweetsToApply.size

        if (tweetsToApply.isNotEmpty()) {
            mergeTopPageTweetsIntoFeed(tweetsToApply)
        }

        clearPendingNewTweets()
        Timber.tag("TweetFeedViewModel")
            .d("Applied ${tweetsToApply.size} pending main feed tweet(s), dropped $staleCount stale")
    }

    fun dismissNewTweetsBanner() {
        _showNewTweetsBanner.value = false
    }

    fun setMainFeedAtTop(isAtTop: Boolean) {
        isMainFeedAtTop = isAtTop
    }

    private var behindBannerRefreshJob: Job? = null
    private val appForegroundObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            foregroundEntryCheck?.let(::refreshFeedAfterForeground)
        }
    }

    init {
        // Start listening to notifications immediately when ViewModel is created
        startListeningToNotifications() // Will be updated with context later
        ProcessLifecycleOwner.get().lifecycle.addObserver(appForegroundObserver)
        
        // Don't load tweets immediately - wait for explicit initialization
        // This prevents race conditions with HproseInstance initialization
    }
    
    /**
     * Set context reference for accessing string resources
     */
    fun setContext(context: Context) {
        contextRef = WeakReference(context)
    }
    
    /**
     * Initialize the ViewModel after HproseInstance is ready.
     * This should be called from the UI layer after app initialization completes.
     */
    fun initialize() {
        if (isInitialized) {
            return
        }
        isInitialized = true
        viewModelScope.launch(IO) {
            try {
                // Load cached tweets immediately to show something to the user
                Timber.tag("TweetFeedViewModel").d("Loading cached tweets immediately...")
                loadCachedTweetsOnly()
                
                val hasCachedTweets = _tweets.value.isNotEmpty()
                
                if (hasCachedTweets) {
                    // We have cached tweets - clear loading state early so UI shows them
                    initState.value = false
                    Timber.tag("TweetFeedViewModel").d("Found ${_tweets.value.size} cached tweets, clearing spinner")
                } else {
                    // No cached tweets (first time user or after login) - keep spinner until network loads
                    Timber.tag("TweetFeedViewModel").d("No cached tweets found, keeping spinner until network fetch completes")
                }
                
                // Try to fetch from network only when online
                if (!HproseInstance.isOnline.value) {
                    Timber.tag("TweetFeedViewModel").d("Offline: skipping network fetch, using cached tweets only")
                } else {
                    waitForAppUser()
                    if (appUser.baseUrl == null) {
                        Timber.tag("TweetFeedViewModel").w("AppUser baseUrl still null after wait timeout, attempting refresh anyway to avoid startup deadlock")
                    } else {
                        Timber.tag("TweetFeedViewModel").d("Fetching fresh tweets from server...")
                    }
                    // App open shows fresh tweets directly. Foreground return and timer
                    // checks use the banner path.
                    refresh(0)
                    // Collect followings on startup, not on every page-zero read.
                    fetchAndStageFollowingTweets(TW_CONST.PAGE_SIZE)
                }
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel").e(e, "Error during ViewModel initialization: ${e.message}")
                // Ensure cached tweets are loaded even on error
                try {
                    if (_tweets.value.isEmpty()) {
                        loadCachedTweetsOnly()
                    }
                } catch (cacheError: Exception) {
                    Timber.tag("TweetFeedViewModel").e(cacheError, "Failed to load cached tweets")
                    _tweets.value = emptyList()
                }
            } finally {
                // Always clear init spinner after initialization attempt.
                // Empty state should be rendered instead of indefinite loading.
                initState.value = false
                // Match iOS's initialization gate: read-ahead starts only after the
                // user's interactive startup load has had the network to itself.
                BackgroundTweetPrefetcher.prefetchMainFeed()
                Timber.tag("TweetFeedViewModel").d("Initialization flow finished, initState=false, tweetCount=${_tweets.value.size}")
            }
        }
    }

    /**
     * Load cached tweets when server is not available
     */
    private suspend fun loadCachedTweetsOnly() {
        try {
            val cachedTweets = loadCachedTweets(0, TW_CONST.PAGE_SIZE)
            _tweets.value = cachedTweets
                .distinctBy { it.mid }
                .sortedByDescending { it.feedOrderingTimestamp() }
            
            // Log timestamps to verify sort order
            Timber.tag("TweetFeedViewModel").d("Loaded ${cachedTweets.size} cached tweets, sorted by timestamp DESC:")
            _tweets.value.take(5).forEachIndexed { index, tweet ->
                Timber.tag("TweetFeedViewModel").d("  [$index] ${tweet.mid} - timestamp: ${tweet.timestamp} (${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(tweet.timestamp))})")
            }
        } catch (e: Exception) {
            Timber.tag("TweetFeedViewModel").e(e, "Failed to load cached tweets")
            _tweets.value = emptyList()
        }
    }
    
    /**
     * Reset the ViewModel state for logout or user changes.
     * This clears all data and allows re-initialization.
     * Don't clear tweet cache on logout - cache persists per user and is cleared periodically or manually (matches iOS behavior)
     */
    fun reset() {
        isInitialized = false

        // The read-ahead cursor and the pages behind it belong to the session that just
        // ended; the next account must not inherit them.
        BackgroundTweetPrefetcher.reset()
        
        // Don't clear cached tweets - cache persists per user and is cleared periodically or manually
        // This matches iOS behavior where cache is not cleared on logout
        
        _tweets.value = emptyList()
        tweetRowTimestamps.clear()
        // Page bookkeeping describes the previous account's feed.
        stopReadJob?.cancel()
        stopReadJob = null
        synchronized(pageReadLock) {
            pageTweetIds.clear()
            cacheOnlyPages.clear()
            pageFullReadAt.clear()
        }
        initState.value = true

        // Re-initialize after a short delay to ensure appUser state is updated
        viewModelScope.launch(IO) {
            kotlinx.coroutines.delay(100) // Small delay to ensure state consistency
            initialize()
        }
    }

    /**
     * Called after login or logout(). Update current user's following list and tweets.
     * When new following is added or removed, _followings will be updated also.
     * */
    suspend fun refresh(pageNumber: Int = 0, deferNewTweets: Boolean = false) {
        // Don't save appUser here - it gets saved after network initialization with full data
        if (pageNumber != 0) {
            fetchTweets(pageNumber, deferNewTweets = deferNewTweets)
            return
        }

        if (deferNewTweets) {
            fetchTweets(0, deferNewTweets = true)
            return
        }

        fetchInitialPagesUsingIosPaginationRule(deferNewTweets = deferNewTweets)
    }

    private suspend fun fetchInitialPagesUsingIosPaginationRule(deferNewTweets: Boolean = false) {
        var pageToLoad = 0
        var autoLoadedExtraPages = 0

        while (true) {
            val tweetsFromServer = fetchTweets(pageToLoad, deferNewTweets = deferNewTweets)
            val validTweetCount = tweetsFromServer.count { it != null }
            val responseWasFull = tweetsFromServer.size >= TW_CONST.PAGE_SIZE
            val needsMinimumTweets = _tweets.value.size < minimumTweetsBeforeStoppingInitialLoad
            val shouldLoadNextPage = responseWasFull && (validTweetCount == 0 || needsMinimumTweets)

            Timber.tag("TweetFeedViewModel").d(
                "Initial pagination page=$pageToLoad raw=${tweetsFromServer.size}, valid=$validTweetCount, total=${_tweets.value.size}, shouldLoadNext=$shouldLoadNextPage"
            )

            if (!shouldLoadNextPage) {
                break
            }

            autoLoadedExtraPages++
            if (autoLoadedExtraPages >= maxAutoLoadedInitialPages) {
                Timber.tag("TweetFeedViewModel").w(
                    "Stopped initial auto-loading after $autoLoadedExtraPages extra pages from page 0"
                )
                break
            }

            pageToLoad++
        }
    }

    private suspend fun waitForAppUser(
        timeoutMillis: Long = 10000L,
        timeoutAction: String = "using entry IP"
    ): Boolean {
        val startTime = System.currentTimeMillis()
        Timber.tag("TweetFeedViewModel").d("Waiting for appUser to be fully initialized (timeout: ${timeoutMillis}ms)")
        while (!HproseInstance.isAppUserInitialized.value && System.currentTimeMillis() - startTime < timeoutMillis) {
            kotlinx.coroutines.delay(200)
        }
        val elapsed = System.currentTimeMillis() - startTime
        return if (!HproseInstance.isAppUserInitialized.value) {
            Timber.tag("TweetFeedViewModel").w("Timeout waiting for appUser initialization after ${elapsed}ms, $timeoutAction")
            false
        } else {
            Timber.tag("TweetFeedViewModel").d("appUser initialized after ${elapsed}ms: ${appUser.baseUrl}")
            true
        }
    }

    private var followingTweetsJob: Job? = null
    private val pageZeroFetchMutex = Mutex()
    private val minimumTweetsBeforeStoppingInitialLoad = 4
    private val maxAutoLoadedInitialPages = 200

    private fun refreshFeedAfterForeground(entryCheck: Job) {
        if (!isInitialized) {
            return
        }

        if (behindBannerRefreshJob?.isActive == true) {
            return
        }

        behindBannerRefreshJob = applicationScope.launch(IO) {
            try {
                entryCheck.join()
                if (entryCheck.isCancelled || !HproseInstance.isOnline.value) return@launch
                val reason = "Foreground return"
                Timber.tag("TweetFeedViewModel").d("$reason: checking latest main feed tweets with get_tweet_feed")
                val freshTweets = fetchTopMainFeedTweetsForForeground(TW_CONST.PAGE_SIZE)
                withContext(Main) {
                    processMainFeedRefreshTweets(freshTweets, reason)
                }
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel").e(e, "Error refreshing feed after foreground")
            } finally {
                behindBannerRefreshJob = null
            }
        }
    }

    private suspend fun fetchTopMainFeedTweetsForForeground(pageSize: Int): List<Tweet> {
        if (!waitForAppUser(timeoutAction = "skipping foreground feed refresh")) {
            return emptyList()
        }

        if (appUser.isGuest()) {
            return emptyList()
        }

        val feedTweets = HproseInstance.getTweetFeed(
            pageNumber = 0,
            pageSize = pageSize,
        ).filterNotNull()

        fetchAndStageFollowingTweets(pageSize)

        val visibleTweets = feedTweets
            .distinctBy { tweet -> tweet.mid }
            .filterNot { tweet -> tweet.isPrivate }

        rememberTweetRowTimestamps(visibleTweets)
        Timber.tag("TweetFeedViewModel").d(
            "Foreground get_tweet_feed candidates: raw=${feedTweets.size}, unique=${visibleTweets.size}, feedAtTop=$isMainFeedAtTop"
        )
        return visibleTweets
    }

    fun refreshFollowingTweets(
        pageSize: Int = TW_CONST.PAGE_SIZE,
        deferNewTweets: Boolean = false
    ) {
        if (followingTweetsJob?.isActive == true || !HproseInstance.isOnline.value || appUser.isGuest()) {
            return
        }

        followingTweetsJob = applicationScope.launch(IO) {
            try {
                fetchAndStageFollowingTweets(pageSize)
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel").e(e, "Error loading following tweets: ${e.message}")
            } finally {
                followingTweetsJob = null
            }
        }
    }

    suspend fun syncAppUserForUserPull() {
        if (!waitForAppUser(timeoutAction = "skipping main feed synchronization")) return
        try {
            HproseInstance.syncAppUserForFeedRefresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("TweetFeedViewModel").e(e, "Main feed appUser sync failed")
        }
    }

    private suspend fun fetchAndStageFollowingTweets(pageSize: Int) {
        if (!HproseInstance.isOnline.value || appUser.isGuest()) return

        try {
            val followingTweetsWithNulls = HproseInstance.getTweetFeed(
                pageNumber = 0,
                pageSize = pageSize,
                entry = "update_following_tweets"
            )
            stageFollowingTweets(followingTweetsWithNulls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("TweetFeedViewModel").e(e, "Error loading following tweets: ${e.message}")
        }
    }

    private suspend fun stageFollowingTweets(followingTweetsWithNulls: List<Tweet?>) {
        val followingTweets = followingTweetsWithNulls.filterNotNull()
        rememberTweetRowTimestamps(followingTweets)
        withContext(Main) {
            updateNewTweetsSnapshot(followingTweets)
        }
    }

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(appForegroundObserver)
        super.onCleared()
    }

    /**
     * Simple function to fetch tweets for a specific page number.
     * TweetListView manages pagination logic internally.
     * Returns List<Tweet?> including null elements from the backend.
     */
    suspend fun fetchTweets(
        pageNumber: Int,   // page number for pagination (0, 1, 2, etc.)
        pageSize: Int = TW_CONST.PAGE_SIZE,   // page size to be loaded.
        deferNewTweets: Boolean = false,
    ): List<Tweet?> {
        val guardPageZero = pageNumber == 0
        val lockedPageZero = if (guardPageZero) {
            if (deferNewTweets) {
                if (!pageZeroFetchMutex.tryLock()) {
                    Timber.tag("TweetFeedViewModel").d("Page 0 feed refresh already running; skipping duplicate")
                    return emptyList()
                }
            } else {
                pageZeroFetchMutex.lock()
            }
            true
        } else {
            false
        }

        try {
        if (pageNumber == 0 && !deferNewTweets) {
            clearPendingNewTweets()
        }

        val cachedTweets = loadCachedTweets(pageNumber * pageSize, pageSize)
        
        if (pageNumber == 0) {
            Timber.tag("MainFeed").d("📦 Loaded ${cachedTweets.size} cached tweets")
        }

        if (appUser.isGuest()) {
            // For guest users: call getTweetsByUser() to fetch tweets
            Timber.tag("TweetFeedViewModel").d("🔍 Guest user detected, loading tweets from alphaId")
            val alphaIds = getAlphaIds()
            Timber.tag("TweetFeedViewModel").d("🔍 AlphaIds: $alphaIds")
            if (alphaIds.isEmpty()) {
                Timber.tag("TweetFeedViewModel").w("⚠️ No alpha IDs configured, returning empty list for guest user")
                return emptyList()
            }
            val defaultUserId = alphaIds.first()
            Timber.tag("TweetFeedViewModel").d("🔍 Using defaultUserId (first alphaId): $defaultUserId")
            if (!deferNewTweets) {
                _tweets.update { currentTweets ->
                    val allTweets = (cachedTweets + currentTweets)
                        // only show default tweets to guest
                        .filter { tweet: Tweet -> tweet.authorId == defaultUserId }
                        .distinctBy { tweet: Tweet -> tweet.mid }
                        .sortedByDescending { tweet: Tweet -> tweet.feedOrderingTimestamp() }
                    Timber.tag("TweetFeedViewModel").d("🔍 Cached tweets for alphaId: ${allTweets.size}")
                    allTweets
                }
            }
            Timber.tag("TweetFeedViewModel").d("🔍 Calling getTweets for userId: $defaultUserId, pageNumber: $pageNumber")
            val result = getTweets(defaultUserId, pageNumber, deferNewTweets = deferNewTweets)
            Timber.tag("TweetFeedViewModel").d("🔍 getTweets returned ${result.size} tweets")
            return result
        } else {
            // For regular users: call getTweetFeed() to get tweets from backend
            // Immediately merge cached tweets if they're not already in the list
            if (!deferNewTweets) {
                _tweets.update { currentTweets ->
                    val currentTweetIds = currentTweets.map { it.mid }.toSet()
                    val newCachedTweets = cachedTweets.filter { it.mid !in currentTweetIds }

                    if (newCachedTweets.isNotEmpty()) {
                        mergeAndSortTweets(currentTweets, newCachedTweets)
                    } else {
                        currentTweets
                    }
                }
            }

            // When offline, skip network entirely and return cached tweets
            if (!HproseInstance.isOnline.value) {
                Timber.tag("TweetFeedViewModel").d("Offline: serving ${cachedTweets.size} cached tweets for page $pageNumber")
                if (pageNumber == 0) {
                    initState.value = false
                }
                return cachedTweets
            }

            // A full cached page is this page's answer while scrolling; the server read
            // waits for the scroll to stop. A short cached page is the cache running
            // out, and only the server can say whether the feed ends there.
            if (pageNumber > 0 && cachedTweets.size >= pageSize) {
                synchronized(pageReadLock) {
                    pageTweetIds[pageNumber] = cachedTweets.map { it.mid }
                    cacheOnlyPages.add(pageNumber)
                }
                if (!isFeedScrolling) {
                    readCacheShownPagesFromServer(emptyList())
                }
                return cachedTweets
            }

            /**
             * Load tweet feed from network with error handling
             * */
            val tweetsWithNulls = try {
                HproseInstance.getTweetFeed(
                    pageNumber = pageNumber,
                    pageSize = pageSize,
                    knownTweets = if (pageNumber > 0) knownTweetsAround(pageNumber) else emptyMap(),
                    onRetry = { attempt, maxRetries ->
                        // Show retry message when no tweets are loaded yet
                        if (_tweets.value.isEmpty() && pageNumber == 0) {
                            viewModelScope.launch(Main) {
                                val context = contextRef.get()
                                if (context != null) {
                                    val message = context.getString(R.string.retrying, attempt, maxRetries)
                                    _retryMessage.value = message
                                }
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel").e(e, "Error fetching tweet feed (page $pageNumber): ${e.message}")
                // Clear retry message and loading state on final failure
                _retryMessage.value = null
                if (pageNumber == 0) {
                    initState.value = false  // Stop showing spinner after all retries exhausted
                    Timber.tag("MainFeed").w("⚠️ Network fetch failed after retries, showing ${_tweets.value.size} cached tweets")
                }
                // Rethrow instead of returning the cached page as if it were the server's
                // answer: a short or empty cached page read as "server depleted" and showed
                // "No more tweets". The cached rows were already merged into the feed above.
                throw e
            }
            
            // Clear retry message and loading state on success
            _retryMessage.value = null
            if (pageNumber == 0 && tweetsWithNulls.isNotEmpty()) {
                initState.value = false  // Stop showing spinner when tweets loaded
            }

            // Filter out null elements and get valid tweets
            val validTweets = tweetsWithNulls.filterNotNull()
            rememberTweetRowTimestamps(validTweets)
            
            if (pageNumber == 0) {
                Timber.tag("MainFeed").d("🌐 Network returned raw=${tweetsWithNulls.size}, valid=${validTweets.size} tweets")
            }

            val responseTweets = if (deferNewTweets) {
                updateNewTweetsSnapshot(validTweets)
                tweetsWithNulls
            } else if (pageNumber == 0) {
                mergeTopPageTweetsIntoFeed(validTweets)
                tweetsWithNulls
            } else {
                mergeTweetsIntoFeed(validTweets)
                synchronized(pageReadLock) {
                    pageTweetIds[pageNumber] = validTweets.map { it.mid }
                    cacheOnlyPages.remove(pageNumber)
                }
                tweetsWithNulls
            }

            return responseTweets
        }
        } finally {
            if (lockedPageZero) {
                pageZeroFetchMutex.unlock()
            }
        }
    }

    /** The feed's tweets on [page] and its neighbours, sent as get_tweet_feed's known ids. */
    private fun knownTweetsAround(page: Int): Map<MimeiId, Tweet> {
        val ids = synchronized(pageReadLock) {
            (page - 1..page + 1).flatMap { pageTweetIds[it].orEmpty() }.toSet()
        }
        if (ids.isEmpty()) return emptyMap()
        return _tweets.value.filter { it.mid in ids }.associateBy { it.mid }
    }

    /** Main feed scroll activity, reported by its TweetListView. */
    fun onFeedScrollActivity(isScrolling: Boolean, visibleTweetIds: List<MimeiId>) {
        isFeedScrolling = isScrolling
        if (!isScrolling) {
            readCacheShownPagesFromServer(visibleTweetIds)
        }
    }

    /**
     * Read the server for pages shown from the cache. Pages holding a visible tweet are
     * read in full, at most once a minute each; the other cache-shown pages are read
     * with their known ids. Reads run one at a time and stop when scrolling resumes,
     * handing unread pages back for the next stop.
     */
    private fun readCacheShownPagesFromServer(visibleTweetIds: List<MimeiId>) {
        if (appUser.isGuest()) return
        val visible = visibleTweetIds.toSet()
        val now = System.currentTimeMillis()
        val reads = synchronized(pageReadLock) {
            val fullPages = pageTweetIds.filter { (page, ids) ->
                ids.any { it in visible } &&
                    now - (pageFullReadAt[page] ?: 0L) >= minimumFullReadIntervalMs
            }.keys.sorted()
            val knownPages = (cacheOnlyPages - fullPages.toSet()).sorted()
            val claimed = fullPages.map { DeferredPageRead(it, true, it in cacheOnlyPages) } +
                knownPages.map { DeferredPageRead(it, false, true) }
            fullPages.forEach { pageFullReadAt[it] = now }
            cacheOnlyPages.removeAll(claimed.map { it.page }.toSet())
            claimed
        }
        if (reads.isEmpty()) return

        val previous = stopReadJob
        stopReadJob = viewModelScope.launch(IO) {
            previous?.join()
            for ((index, read) in reads.withIndex()) {
                if (isFeedScrolling || !HproseInstance.isOnline.value) {
                    releaseUnreadPages(reads.drop(index))
                    return@launch
                }
                try {
                    val rows = HproseInstance.getTweetFeed(
                        pageNumber = read.page,
                        pageSize = TW_CONST.PAGE_SIZE,
                        knownTweets = if (read.isFullRead) emptyMap() else knownTweetsAround(read.page)
                    )
                    val valid = rows.filterNotNull()
                    rememberTweetRowTimestamps(valid)
                    mergeTweetsIntoFeed(valid)
                    synchronized(pageReadLock) {
                        pageTweetIds[read.page] = valid.map { it.mid }
                    }
                    Timber.tag("TweetFeedViewModel").d(
                        "Stop read page=${read.page} full=${read.isFullRead} raw=${rows.size} valid=${valid.size}"
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("TweetFeedViewModel").w(e, "Stop read of page ${read.page} failed")
                    releaseUnreadPages(listOf(read))
                }
            }
        }
    }

    private fun releaseUnreadPages(reads: List<DeferredPageRead>) {
        synchronized(pageReadLock) {
            reads.forEach { read ->
                if (read.isFullRead) pageFullReadAt.remove(read.page)
                if (read.wasOwed) cacheOnlyPages.add(read.page)
            }
        }
    }

    /**
     * Given an user Id, load its tweets on a page.
     * */
    private suspend fun getTweets(
        userId: MimeiId,
        pageNumber: Int = 0,
        deferNewTweets: Boolean = false,
    ): List<Tweet?> {
        try {
            Timber.tag("GetTweets").d("🔍 Fetching user data for userId: $userId")
            
            // For guest users loading alphaId, resolve provider IP first
            if (appUser.isGuest()) {
                Timber.tag("GetTweets").d("🔍 Guest user - resolving provider IP for alphaId: $userId")
                val providerIp = HproseInstance.getProviderIP(userId)
                if (providerIp == null) {
                    Timber.tag("GetTweets").w("⚠️ Could not resolve provider IP for userId: $userId")
                    return emptyList()
                }
                Timber.tag("GetTweets").d("🔍 Resolved provider IP: $providerIp for userId: $userId")
                
                // Fetch user with the correct provider IP
                val user = fetchUser(userId, baseUrl = "http://$providerIp")
                if (user == null) {
                    Timber.tag("GetTweets").w("⚠️ fetchUser returned null for userId: $userId even with provider IP")
                    return emptyList()
                }
                
                Timber.tag("GetTweets").d("🔍 User fetched: ${user.username}, baseUrl: ${user.baseUrl}")
                Timber.tag("GetTweets").d("🔍 Calling getTweetsByUser for userId: $userId, pageNumber: $pageNumber")
                
                val tweetsWithNulls = HproseInstance.getTweetsByUser(
                    user,
                    pageNumber,
                )
                
                Timber.tag("GetTweets").d("🔍 getTweetsByUser returned ${tweetsWithNulls.size} tweets (with nulls)")
                
                // Filter out null elements and get valid tweets
                val validTweets = tweetsWithNulls.filterNotNull()
                rememberTweetRowTimestamps(validTweets)
                Timber.tag("GetTweets").d("🔍 Valid tweets (non-null): ${validTweets.size}")

                if (deferNewTweets) {
                    updateNewTweetsSnapshot(validTweets)
                } else if (pageNumber == 0) {
                    mergeTopPageTweetsIntoFeed(validTweets)
                } else {
                    _tweets.update { list ->
                        val beforeFilter = validTweets + list
                        val afterPrivateFilter =
                            beforeFilter.filterNot { tweet: Tweet -> tweet.isPrivate }
                        val mergedTweets = afterPrivateFilter
                            .distinctBy { tweet: Tweet -> tweet.mid }
                            .sortedByDescending { tweet: Tweet -> tweet.feedOrderingTimestamp() }

                        Timber.tag("GetTweets").d("🔍 After merging and filtering: ${mergedTweets.size} tweets")
                        mergedTweets
                    }
                }
                return tweetsWithNulls
            }
            
            // For logged-in users, use normal fetchUser
            val user = fetchUser(userId)
            if (user == null) {
                Timber.tag("GetTweets").w("⚠️ fetchUser returned null for userId: $userId")
                return emptyList()
            }
            
            Timber.tag("GetTweets").d("🔍 User fetched: ${user.username}, baseUrl: ${user.baseUrl}")
            Timber.tag("GetTweets").d("🔍 Calling getTweetsByUser for userId: $userId, pageNumber: $pageNumber")
            
            val tweetsWithNulls = HproseInstance.getTweetsByUser(
                user,
                pageNumber,
            )
            
            Timber.tag("GetTweets").d("🔍 getTweetsByUser returned ${tweetsWithNulls.size} tweets (with nulls)")
            
            // Filter out null elements and get valid tweets
            val validTweets = tweetsWithNulls.filterNotNull()
            rememberTweetRowTimestamps(validTweets)
            Timber.tag("GetTweets").d("🔍 Valid tweets (non-null): ${validTweets.size}")

            if (deferNewTweets) {
                updateNewTweetsSnapshot(validTweets)
            } else if (pageNumber == 0) {
                mergeTopPageTweetsIntoFeed(validTweets)
            } else {
                _tweets.update { list ->
                    val beforeFilter = validTweets + list
                    val afterPrivateFilter =
                        beforeFilter.filterNot { tweet: Tweet -> tweet.isPrivate }
                    val mergedTweets = afterPrivateFilter
                        .distinctBy { tweet: Tweet -> tweet.mid }
                        .sortedByDescending { tweet: Tweet -> tweet.feedOrderingTimestamp() }

                    Timber.tag("GetTweets").d("🔍 After merging and filtering: ${mergedTweets.size} tweets")
                    mergedTweets
                }
            }
            return tweetsWithNulls
        } catch (e: Exception) {
            // Rethrow: callers (the guest feed's list view, updateFollowingsTweets) decide what a
            // failure means; an empty list is indistinguishable from "no more tweets".
            Timber.tag("GetTweets").e("❌ Error fetching tweets for user: $userId: ${e.message}")
            throw e
        }
    }

    /**
     * When appUser toggles following status on a User, update tweet feed correspondingly.
     * Remove it if unfollowing, add it if following.
     * 
     * When following: Fetch tweets directly from the user's node immediately.
     * The server will eventually add tweetIds to appuser's tweetlist, but that takes time.
     * When unfollowing: Remove all tweets of this user from the local feed.
     * */
    suspend fun updateFollowingsTweets(userId: MimeiId, isFollowing: Boolean) {
        if (isFollowing) {
            // add the tweets of a user after following it.
            // Fetch directly from user's node since server update takes time
            try {
                getTweets(userId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag("updateFollowingsTweets").w(e, "Could not load tweets of newly followed user $userId")
            }
        } else {
            // remove all tweets of this user from list after unfollowing it.
            _tweets.update { currentTweets ->
                currentTweets.filterNot { it.authorId == userId }
            }
        }
    }

    /**
     * Rollback tweet feed changes when follow operation fails.
     * If following failed: Remove tweets that were added.
     * If unfollowing failed: We can't restore removed tweets, so this is a no-op.
     * */
    fun rollbackFollowingsTweets(userId: MimeiId, attemptedIsFollowing: Boolean) {
        if (attemptedIsFollowing) {
            // Following failed - remove tweets that were optimistically added
            _tweets.update { currentTweets ->
                currentTweets.filterNot { it.authorId == userId }
            }
            Timber.tag("rollbackFollowingsTweets").d("Rolled back tweets for user: $userId (following failed)")
        } else {
            // Unfollowing failed - we can't restore removed tweets without fetching from server
            // This is a limitation, but the user can refresh their feed manually
            Timber.tag("rollbackFollowingsTweets").d("Unfollowing failed for user: $userId, but cannot restore removed tweets")
        }
    }


    /**
     * Remove a tweet from the list when it becomes unavailable (e.g., original tweet deleted)
     * This is used for optimistic updates and immediate UI feedback.
     */
    fun removeTweet(tweetId: MimeiId) {
        _tweets.update { currentTweets ->
            val filteredTweets = currentTweets.filterNot { it.mid == tweetId }
            val removedCount = currentTweets.size - filteredTweets.size
            if (removedCount > 0) {
                Timber.tag("TweetFeedViewModel")
                    .d("Removed tweet $tweetId from UI, updated from ${currentTweets.size} to ${filteredTweets.size} tweets")
            } else {
                Timber.tag("TweetFeedViewModel")
                    .d("Tweet $tweetId not found in current list (${currentTweets.size} tweets)")
            }
            filteredTweets
        }
    }

    // Optimistic deletion: Remove from UI immediately, then delete from backend
    // If deletion fails, restore the tweet and throw exception
    suspend fun delTweet(
        tweet: Tweet,
        userViewModel: UserViewModel? = null,
        callback: () -> Unit,
    ) {
        val tweetId = tweet.mid
        val wasInTweetFeed = _tweets.value.any { it.mid == tweetId }
        val wasInUserTweets = userViewModel?.tweets?.value?.any { it.mid == tweetId } == true
        val wasInPinnedTweets = userViewModel?.pinnedTweets?.value?.any { it.mid == tweetId } == true
        val wasInFavorites = userViewModel?.favorites?.value?.any { it.mid == tweetId } == true
        val wasInBookmarks = userViewModel?.bookmarks?.value?.any { it.mid == tweetId } == true

        Timber.tag("TweetFeedViewModel").d("Starting optimistic deletion of tweet $tweetId")

        // STEP 1: OPTIMISTIC UPDATE - Remove tweet from UI immediately
        withContext(Main) {
            removeTweet(tweetId)
            userViewModel?.removeTweetFromAllLists(tweetId)
            Timber.tag("TweetFeedViewModel").d("Tweet $tweetId removed from UI (optimistic)")
        }

        // STEP 2: POST DELETION NOTIFICATION IMMEDIATELY (Optimistic)
        // This ensures ALL ViewModels listening will remove the tweet instantly
        // TweetViewModel will set tweetDeleted=true, causing TweetDetailScreen to navigate away
        val authorId = tweet.authorId
        Timber.tag("TweetFeedViewModel").d("Posting optimistic TweetDeleted notification for $tweetId")
        TweetNotificationCenter.post(
            TweetEvent.TweetDeleted(
                tweetId,
                authorId
            )
        )

        // NOTE: No need to navigate here - TweetDetailScreen observes tweetDeleted state
        // and will navigate away automatically when TweetViewModel receives the notification

        // STEP 3: Establish a cache barrier before the backend call so in-flight
        // reads and queued writes cannot restore the optimistically deleted tweet.
        val evictedTweetIds = try {
            TweetCacheManager.evictDeletedTweet(tweetId)
        } catch (e: Exception) {
            Timber.tag("TweetFeedViewModel").w(e, "Failed to evict tweet from cache")
            setOf(tweetId)
        }

        Timber.tag("TweetFeedViewModel").d("Tweet $tweetId deleted from local cache")

        // STEP 4: Delete from backend
        var deletionFailed = false
        var errorMessage: String? = null
        try {
            Timber.tag("TweetFeedViewModel").d("Attempting backend deletion of tweet $tweetId")
            // Pass the retweet link explicitly: the tweet was evicted from cache above, so
            // deleteTweet can no longer look up which original to decrement.
            val deletedTweetId = HproseInstance.deleteTweet(
                tweetId,
                authorId,
                originalTweetId = tweet.originalTweetId,
                originalAuthorId = tweet.originalAuthorId
            )
            Timber.tag("TweetFeedViewModel").d("Backend deletion successful for $deletedTweetId")
        } catch (e: Exception) {
            deletionFailed = true
            errorMessage = e.message ?: "Unknown error"
            Timber.tag("TweetFeedViewModel").e(e, "Backend deletion failed: ${e.message}")
        }
        
        // STEP 5: If deletion failed, remove the barrier before any restoration.
        if (deletionFailed) {
            TweetCacheManager.unmarkDeletedTweets(evictedTweetIds)
        }

        if (deletionFailed) {
            Timber.tag("TweetFeedViewModel").w("Deletion failed, restoring tweet $tweetId")
            
            // Try to fetch fresh version from server
            var restoredTweet: Tweet? = null
            try {
                restoredTweet = HproseInstance.fetchTweet(tweet.mid, tweet.authorId)
                Timber.tag("TweetFeedViewModel").d("Fetched fresh tweet from server for restoration")
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel").w(e, "Failed to fetch tweet from server, using cached version")
            }
            
            val tweetToRestore = restoredTweet ?: tweet
            TweetCacheManager.saveTweet(tweetToRestore, tweetToRestore.authorId)
            
            // Restore on Main thread to ensure immediate UI update
            withContext(Main) {
                // Restore in TweetFeedViewModel if it was there
                if (wasInTweetFeed) {
                    _tweets.update { current ->
                        if (current.any { it.mid == tweetToRestore.mid }) {
                            Timber.tag("TweetFeedViewModel").d("Tweet already in list, skipping restoration")
                            current
                        } else {
                            val restored = (current + tweetToRestore).distinctBy { it.mid }.sortedByDescending { it.feedOrderingTimestamp() }
                            Timber.tag("TweetFeedViewModel").d("Restored tweet to TweetFeedViewModel, now ${restored.size} tweets")
                            restored
                        }
                    }
                }
                
                // Restore in UserViewModel if it was in any lists
                if (userViewModel != null && (wasInUserTweets || wasInPinnedTweets || wasInFavorites || wasInBookmarks)) {
                    userViewModel.restoreTweetToLists(tweetToRestore, wasInUserTweets, wasInPinnedTweets, wasInFavorites, wasInBookmarks)
                    Timber.tag("TweetFeedViewModel").d("Restored tweet to UserViewModel lists")
                }
            }
            
            // POST RESTORATION NOTIFICATION so all listeners can restore the tweet
            Timber.tag("TweetFeedViewModel").d("Posting TweetRestored notification for $tweetId")
            TweetNotificationCenter.post(TweetEvent.TweetRestored(tweetToRestore))
            
            throw Exception("Failed to delete tweet: $errorMessage")
        }

        Timber.tag("TweetFeedViewModel").d("Tweet deletion completed successfully")
        callback()
    }

    suspend fun uploadTweet(
        context: Context,
        content: String,
        attachments: List<Uri>,
        isPrivate: Boolean,
        previousDraft: HproseInstance.IncompleteUpload?
    ) {
        val requestId = previousDraft?.let { it.requestId ?: it.workId }
            ?: java.util.UUID.randomUUID().toString()
        val authorId = appUser.mid
        val attachmentUris = attachments.map(Uri::toString)
        val request = OneTimeWorkRequest.Builder(UploadTweetWorker::class.java)
            .setInputData(workDataOf(
                "tweetContent" to content,
                "attachmentUris" to attachmentUris.toTypedArray(),
                "isPrivate" to isPrivate,
                "requestId" to requestId,
                "authorId" to authorId
            ))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()

        attachments.forEach { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Camera URIs are app-owned and do not need a document grant.
            }
        }
        val draft = HproseInstance.IncompleteUpload(
            workId = request.id.toString(),
            tweetContent = content,
            attachmentUris = attachmentUris,
            isPrivate = isPrivate,
            timestamp = System.currentTimeMillis(),
            authorId = authorId,
            requestId = requestId
        )
        HproseInstance.saveIncompleteUpload(context, draft, replacesWorkId = previousDraft?.workId)
        try {
            WorkManager.getInstance(context).enqueue(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            previousDraft?.let {
                HproseInstance.saveIncompleteUpload(context, it, replacesWorkId = draft.workId)
            }
            throw e
        }
    }

    private var notificationContextRef: WeakReference<Context>? = null
    private var isListeningToNotifications = false

    /**
     * Set the context for showing toast messages in notifications
     */
    fun setNotificationContext(context: Context) {
        notificationContextRef = WeakReference(context)
    }

    /**
     * Listen to tweet notifications and update the feed accordingly
     */
    fun startListeningToNotifications(context: Context? = null) {
        if (context != null) {
            notificationContextRef = WeakReference(context)
        }

        // Prevent multiple listeners
        if (isListeningToNotifications) {
            Timber.tag("TweetFeedViewModel").d("Already listening to notifications, skipping")
            return
        }

        isListeningToNotifications = true
        applicationScope.launch {
            try {
                TweetNotificationCenter.events.collect { event ->
                    when (event) {
                        is TweetEvent.MainFeedRefreshed -> {
                            Timber.tag("TweetFeedViewModel").d("Received ${event.tweets.size} get_tweet_feed tweets from background check")
                            withContext(Main) {
                                processMainFeedRefreshTweets(event.tweets, "Background get_tweet_feed")
                            }
                        }

                        is TweetEvent.MainFeedNewTweetsFound -> {
                            Timber.tag("TweetFeedViewModel").d("Received ${event.tweets.size} main feed tweets from background check")
                            rememberTweetRowTimestamps(event.tweets)
                            withContext(Main) {
                                updateNewTweetsSnapshot(event.tweets)
                            }
                        }

                        is TweetEvent.TweetUploaded -> {
                            Timber.tag("TweetFeedViewModel").d("Received TweetUploaded notification for tweet: ${event.tweet.mid}, author: ${event.tweet.authorId}, current user: ${appUser.mid}")

                            // Add new tweet to the beginning of the feed
                            val tweetWithAuthor = event.tweet

                            if (tweetWithAuthor.authorId == appUser.mid) {
                                TweetCacheManager.saveTweet(
                                    tweetWithAuthor,
                                    TweetCacheManager.getMainFeedCacheId(appUser.mid)
                                )
                            }

                            // Update on main thread to ensure UI updates
                            withContext(Main) {
                                // Check if tweet already exists to avoid duplicates
                                val existingTweetIds = _tweets.value.map { it.mid }.toSet()
                                if (tweetWithAuthor.mid !in existingTweetIds) {
                                    _tweets.value = listOf(tweetWithAuthor) + _tweets.value
                                    Timber.tag("TweetFeedViewModel")
                                        .d("Tweet added: ${tweetWithAuthor.mid} by ${tweetWithAuthor.author?.username}")
                                }
                            }
                        }



                        is TweetEvent.TweetDeleted -> {
                            // Remove tweet from feed if it still exists (in case optimistic removal failed)
                            withContext(Main) {
                                _tweets.update { currentTweets ->
                                    val beforeCount = currentTweets.size
                                    val filteredTweets = currentTweets.filterNot { it.mid == event.tweetId }
                                    val afterCount = filteredTweets.size
                                    
                                    if (beforeCount > afterCount) {
                                        Timber.tag("TweetFeedViewModel")
                                            .d("Removed tweet ${event.tweetId} from feed via notification (${beforeCount} -> ${afterCount})")
                                    } else {
                                        Timber.tag("TweetFeedViewModel")
                                            .d("Tweet ${event.tweetId} not found in feed (already removed optimistically)")
                                    }
                                    filteredTweets
                                }
                            }
                        }

                        is TweetEvent.TweetRestored -> {
                            // Restore tweet to feed after failed deletion
                            withContext(Main) {
                                _tweets.update { currentTweets ->
                                    if (!currentTweets.any { it.mid == event.tweet.mid }) {
                                        val restored = (listOf(event.tweet) + currentTweets).distinctBy { it.mid }.sortedByDescending { it.feedOrderingTimestamp() }
                                        Timber.tag("TweetFeedViewModel")
                                            .d("Restored tweet ${event.tweet.mid} to feed after failed deletion")
                                        restored
                                    } else {
                                        Timber.tag("TweetFeedViewModel")
                                            .d("Tweet ${event.tweet.mid} already in feed, skipping restoration")
                                        currentTweets
                                    }
                                }
                            }
                        }

                        is TweetEvent.CommentUploaded -> {
                            // Show success toast if it's the current user's comment
                            val context = notificationContextRef?.get()
                            if (event.comment.authorId == appUser.mid && context != null) {
                                withContext(Main) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.comment_uploaded),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }

                            // Update comment count for parent tweet
                            withContext(Main) {
                                _tweets.value = _tweets.value.map { tweet ->
                                    if (tweet.mid == event.parentTweet.mid) {
                                        tweet.copy(commentCount = event.parentTweet.commentCount)
                                    } else {
                                        tweet
                                    }
                                }
                            }
                        }

                        is TweetEvent.CommentUploadFailed -> {
                            // Show failure toast
                            val context = notificationContextRef?.get()
                            if (context != null) {
                                withContext(Main) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.comment_failed),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                            Timber.tag("TweetFeedViewModel")
                                .e("Comment upload failed: ${event.error}")
                        }

                        is TweetEvent.CommentDeleted -> {
                            // Decrease comment count for parent tweet
                            withContext(Main) {
                                _tweets.value = _tweets.value.map { tweet ->
                                    if (tweet.mid == event.parentTweetId) {
                                        tweet.copy(commentCount = max(0, tweet.commentCount - 1))
                                    } else {
                                        tweet
                                    }
                                }
                            }
                        }

                        // Feed list doesn't surface recovered comments — TweetViewModel
                        // (detail screen) handles them. No-op here for exhaustiveness.
                        is TweetEvent.CommentSynced -> Unit

                        is TweetEvent.TweetLiked -> {
                            // Update like status and count (for other users' actions)
                            withContext(Main) {
                                _tweets.value = _tweets.value.map { tweet ->
                                    if (tweet.mid == event.tweet.mid) {
                                        event.tweet
                                    } else {
                                        tweet
                                    }
                                }
                            }
                        }

                        is TweetEvent.TweetBookmarked -> {
                            // Update bookmark status and count (for other users' actions)
                            withContext(Main) {
                                _tweets.value = _tweets.value.map { tweet ->
                                    if (tweet.mid == event.tweet.mid) {
                                        event.tweet
                                    } else {
                                        tweet
                                    }
                                }
                            }
                        }

                        is TweetEvent.TweetRetweeted -> {
                            // Add retweet to feed
                            // Ensure the author is set correctly
                            val retweetWithAuthor = if (event.retweet.author != null) {
                                event.retweet
                            } else {
                                // Check cache first before using appUser as fallback
                                val cachedAuthor = TweetCacheManager.getCachedUser(event.retweet.authorId)
                                event.retweet.copy(author = cachedAuthor ?: appUser)
                            }
                            withContext(Main) {
                                // Check if retweet already exists to avoid duplicates
                                val existingTweetIds = _tweets.value.map { it.mid }.toSet()
                                if (retweetWithAuthor.mid !in existingTweetIds) {
                                    _tweets.value = listOf(retweetWithAuthor) + _tweets.value
                                    Timber.tag("TweetFeedViewModel")
                                        .d("Retweet added to feed: ${retweetWithAuthor.mid}")
                                } else {
                                    Timber.tag("TweetFeedViewModel")
                                        .d("Retweet already exists in feed: ${retweetWithAuthor.mid}")
                                }
                            }
                        }

                        is TweetEvent.TweetUpdated -> {
                            // Update existing tweet
                            withContext(Main) {
                                _tweets.value = _tweets.value.map { tweet ->
                                    if (tweet.mid == event.tweet.mid) {
                                        event.tweet
                                    } else {
                                        tweet
                                    }
                                }
                            }
                        }

                        // Chat events - ignore in TweetFeedViewModel
                        is TweetEvent.ChatMessageSent -> {
                            // Chat events are handled in ChatViewModel
                            Timber.tag("TweetFeedViewModel").d("Ignoring ChatMessageSent event")
                        }

                        is TweetEvent.ChatMessageSendFailed -> {
                            // Chat events are handled in ChatViewModel
                            Timber.tag("TweetFeedViewModel")
                                .d("Ignoring ChatMessageSendFailed event")
                        }

                        is TweetEvent.ChatMessageReceived -> {
                            // Chat events are handled in ChatViewModel
                            Timber.tag("TweetFeedViewModel").d("Ignoring ChatMessageReceived event")
                        }

                        is TweetEvent.ChatSessionUpdated -> {
                            // Chat events are handled in ChatViewModel
                            Timber.tag("TweetFeedViewModel").d("Ignoring ChatSessionUpdated event")
                        }

                        is TweetEvent.UserDataUpdated -> {
                            // User data updates are handled in UserViewModel
                            Timber.tag("TweetFeedViewModel").d("Ignoring UserDataUpdated event")
                        }

                        is TweetEvent.FeedResetRequested -> {
                            Timber.tag("TweetFeedViewModel")
                                .d("Feed reset requested due to ${event.reason}, resetting feed")
                            reset()
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // This is expected when the ViewModel is destroyed
                Timber.tag("TweetFeedViewModel").d("Notification listener cancelled: ${e.message}")
            } catch (e: Exception) {
                Timber.tag("TweetFeedViewModel")
                    .e(e, "Error in notification listener: ${e.message}")
            }
        }
    }
}
