package us.fireshare.tweet.datamodel

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * TweetCacheManager handles tweet and user caching with expiration management.
 * Provides methods to save, retrieve, and manage cached tweets and users with automatic cleanup.
 * 
 * Caching Strategy:
 * - Main feed tweets: Cached by `main_feed_<appUser.mid>`
 * - Profile tweets: Cached by the profile user's `mid`
 * - Bookmarks: Cached by `bookmark_list_<appUser.mid>` (NEVER EXPIRES)
 * - Favorites: Cached by `favorite_list_<appUser.mid>` (NEVER EXPIRES)
 * - Private tweets across cached accounts: NEVER EXPIRE (preserved during cleanup)
 * 
 * Expiration Policy:
 * - Public tweets in main feed: Expire after 30 days
 * - Public profile tweets: Expire after 30 days
 * - Bookmarks: NEVER expire
 * - Favorites: NEVER expire
 * - Private tweets across cached accounts: NEVER expire
 * - User cache: Expires after 30 minutes
 * 
 * This ensures bookmarks and favorites don't pollute the main feed cache,
 * and important personal content is preserved indefinitely.
 *
 * In-memory caches use LRU eviction so long sessions don't grow unbounded:
 * - Tweet memory cache: max [MAX_MEMORY_TWEETS] entries; DB remains source of truth.
 * - User memory cache + StateFlows: max [MAX_MEMORY_USERS] entries; eviction clears memory only.
 */
object TweetCacheManager {

    internal const val MEDIA_CACHE_RETENTION_TIME = 7 * 24 * 60 * 60 * 1000L

    /**
     * Read protection from disk, including accounts that are currently signed out.
     * Feed/list copies share media, so expiring a feed row must not release saved media.
     * Call from an IO thread; this deliberately does not use the session's memory cache.
     */
    internal fun permanentMediaIds(context: Context): Set<MimeiId> {
        val dao = TweetCacheDatabase.getInstance(context).tweetDao()
        return buildSet {
            dao.getPermanentCachedTweets().forEach { row ->
                if (row.originalTweet.isPrivate || row.uid.startsWith(BOOKMARKS_PREFIX) ||
                    row.uid.startsWith(FAVORITES_PREFIX)) {
                    row.originalTweet.attachments.orEmpty().forEach { attachment ->
                        add(attachment.mid)
                        attachment.previewMid?.let { add(it) }
                    }
                }
            }
        }
    }

    // Cache expiration time (30 days in milliseconds). Enforced by CleanUpWorker,
    // which runs daily; internal so the worker reads this value instead of keeping
    // its own cutoff.
    // Note: Does not apply to bookmarks, favorites, or private tweets
    internal const val CACHE_EXPIRATION_TIME = 30 * 24 * 60 * 60 * 1000L

    // User cache expiration time (30 minutes in milliseconds)
    internal const val USER_CACHE_EXPIRATION_TIME = 30 * 60 * 1000L
    
    private const val MAIN_FEED_PREFIX = "main_feed_"
    private const val BOOKMARKS_PREFIX = "bookmark_list_"
    private const val FAVORITES_PREFIX = "favorite_list_"
    /** 2000-01-01: the time of rank 0 in a saved list. See [savedListCacheTime]. */
    private const val SAVED_LIST_ORDER_BASE_MS = 946_684_800_000L

    // LRU limits for in-memory caches (evict least recently used when over capacity)
    private const val MAX_MEMORY_TWEETS = 500

    /**
     * Ceiling on cached tweet rows in the database, enforced by CleanUpWorker.
     *
     * The cache was expiry-only before this: nothing bounded it between the 30-day
     * sweeps. Background read-ahead (BackgroundTweetPrefetcher) writes pages nobody
     * asked for, so a ceiling is what keeps that from growing unattended. Matches the
     * iOS cap of the same name.
     */
    const val MAX_CACHED_TWEETS = 5000
    private const val MAX_MEMORY_USERS = 200

    // In-memory cache for frequently accessed tweets (LRU by access order)
    private val memoryCache = LinkedHashMap<String, CachedTweet>(32, 0.75f, true)
    private val cacheLock = Any()
    // Rank shifts must reach disk in the same order as confirmed UI mutations.
    private val savedListMutationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val deletedTweetIds = mutableSetOf<MimeiId>()

    // In-memory cache for users (LRU by access order)
    private val userMemoryCache = LinkedHashMap<String, User>(32, 0.75f, true)
    private val userCacheTimestamps = mutableMapOf<String, Long>()
    private val userCacheLock = Any()
    
    // StateFlows for reactive user updates - allows UI to observe user changes (evicted with user cache)
    private val userStateFlows = mutableMapOf<String, MutableStateFlow<CachedUserState>>()
    private val userStateFlowsLock = Any()

    fun getMainFeedCacheId(userId: MimeiId): MimeiId {
        return MAIN_FEED_PREFIX + userId
    }

    /**
     * Generate special cache ID for bookmarks
     */
    fun getBookmarksCacheId(userId: MimeiId): MimeiId {
        return BOOKMARKS_PREFIX + userId
    }
    
    /**
     * Generate special cache ID for favorites
     */
    fun getFavoritesCacheId(userId: MimeiId): MimeiId {
        return FAVORITES_PREFIX + userId
    }

    private fun tweetMemoryKey(tweetId: MimeiId, cacheKey: MimeiId): String {
        return "$cacheKey|$tweetId"
    }

    private fun isBlockedByDeletionLocked(tweet: Tweet): Boolean = tweet.mid in deletedTweetIds

    fun isTweetDeleted(tweetId: MimeiId): Boolean = synchronized(cacheLock) {
        tweetId in deletedTweetIds
    }

    fun unmarkDeletedTweets(tweetIds: Collection<MimeiId>) {
        synchronized(cacheLock) {
            deletedTweetIds.removeAll(tweetIds.toSet())
        }
    }

    /**
     * Load cached comments keyed by parent tweet ID.
     * The parent tweet ID is used directly as the cache index bucket.
     */
    suspend fun getCachedCommentsByParent(parentTweetId: MimeiId, limit: Int = 200): List<Tweet> {
        return withContext(Dispatchers.IO) {
            runCatching {
                HproseInstance.dao
                    .getCachedTweetsByUser(parentTweetId, 0, limit)
                    .map { it.originalTweet }
                    .filterNot { tweet -> synchronized(cacheLock) { isBlockedByDeletionLocked(tweet) } }
                    .sortedByDescending { it.timestamp }
            }.getOrElse {
                Timber.tag("TweetCacheManager")
                    .e(it, "Failed to load cached comments for parent $parentTweetId")
                emptyList()
            }
        }
    }

    /**
     * Save comments into a bucket indexed by parent tweet ID.
     */
    fun saveCommentsByParent(parentTweetId: MimeiId, comments: List<Tweet>) {
        comments.forEach { comment ->
            saveTweet(comment, parentTweetId)
        }
    }
    
    /**
     * Cache time that files a saved-list row at its absolute server rank. Saved lists are
     * read one ranked page at a time ([loadSavedListCachePage]), oldest first, so rank 0
     * gets the earliest time. The base is fixed and far in the past; saved-list rows are
     * exempt from expiry and trimming, so the age never matters. A rank the server reports
     * as an unavailable saved tweet has no row, which is why pages are read by rank range. Both writers of saved lists use it: the
     * visible list (HproseInstance.getUserTweetsByType) and the read-ahead
     * (HproseInstance.cacheSavedListPage), so their pages interleave in server order.
     */
    fun savedListCacheTime(page: Int, index: Int, pageSize: Int): Date =
        Date(SAVED_LIST_ORDER_BASE_MS + page.toLong() * pageSize + index)

    /** The stored rows of one ranked saved-list page, in server order. */
    suspend fun loadSavedListCachePage(cacheKey: MimeiId, page: Int, pageSize: Int): List<CachedTweet> =
        withContext(Dispatchers.IO) {
            HproseInstance.dao.getCachedTweetsInRange(
                cacheKey,
                savedListCacheTime(page, 0, pageSize),
                savedListCacheTime(page + 1, 0, pageSize)
            )
        }

    /**
     * Drop one ranked page of a saved list before a server response refills it, so rows the
     * server no longer returns at those ranks cannot survive in cache.
     */
    suspend fun clearSavedListCachePage(cacheKey: MimeiId, page: Int, pageSize: Int) =
        withContext(Dispatchers.IO) {
            val from = savedListCacheTime(page, 0, pageSize)
            val to = savedListCacheTime(page + 1, 0, pageSize)
            synchronized(cacheLock) {
                memoryCache.entries.removeAll { (_, cached) ->
                    cached.uid == cacheKey && cached.timestamp >= from && cached.timestamp < to
                }
            }
            HproseInstance.dao.deleteCachedTweetsInRange(cacheKey, from, to)
        }

    /** Persist a confirmed bookmark/favorite addition using the same ranks as server pages. */
    fun prependSavedTweet(tweet: Tweet, cacheKey: MimeiId) {
        if (isTweetDeleted(tweet.mid)) return
        val cached = CachedTweet(
            mid = tweet.mid,
            uid = cacheKey,
            originalTweet = tweet,
            timestamp = savedListCacheTime(0, 0, TW_CONST.PAGE_SIZE),
            tweetTimestamp = tweet.timestamp
        )
        synchronized(cacheLock) {
            if (isBlockedByDeletionLocked(tweet)) return
            // Invalidate the old membership positions before queuing the rank shift.
            // Publish memory changes in caller order, just like removals below.
            memoryCache.entries.removeAll { it.value.uid == cacheKey }
            memoryCache.entries.forEach { entry ->
                if (entry.value.mid == tweet.mid) {
                    entry.setValue(entry.value.copy(originalTweet = tweet, tweetTimestamp = tweet.timestamp))
                }
            }
            memoryCache[tweetMemoryKey(tweet.mid, cacheKey)] = cached
            evictTweetLruIfNeeded()
        }
        savedListMutationScope.launch {
            try {
                if (isTweetDeleted(tweet.mid)) return@launch
                HproseInstance.dao.prependSavedTweet(cached)
            } catch (e: Exception) {
                Timber.tag("TweetCacheManager").e(e, "Failed to prepend ${tweet.mid} to $cacheKey")
            }
        }
    }

    /**
     * Save or update a tweet in cache.
     * @param saveAuthor False for batches whose author was already cached once.
     */
    fun saveTweet(
        tweet: Tweet?,
        userId: MimeiId,
        saveAuthor: Boolean = true,
        timeCached: Date = Date()
    ) {
        if (tweet == null) {
            Timber.w("Should not cache: $tweet")
            return
        }
        if (synchronized(cacheLock) { isBlockedByDeletionLocked(tweet) }) {
            return
        }

        try {
            val cachedTweet = synchronized(cacheLock) {
                if (isBlockedByDeletionLocked(tweet)) {
                    return
                }
                val cached = CachedTweet(
                    mid = tweet.mid,
                    uid = userId,
                    originalTweet = tweet,
                    timestamp = timeCached,
                    tweetTimestamp = tweet.timestamp  // Store tweet's actual creation timestamp for ordering
                )

                val sameTweetEntries = memoryCache
                    .filterValues { it.mid == tweet.mid }
                    .mapValues { (_, existing) ->
                        existing.copy(
                            originalTweet = tweet,
                            tweetTimestamp = tweet.timestamp
                        )
                    }
                sameTweetEntries.forEach { (key, refreshed) ->
                    memoryCache[key] = refreshed
                }

                // Always update target list membership (LRU: put moves entry to most recent)
                memoryCache[tweetMemoryKey(tweet.mid, userId)] = cached
                evictTweetLruIfNeeded()
                cached
            }
            
            // Always update database cache on IO thread
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (synchronized(cacheLock) { isBlockedByDeletionLocked(tweet) }) {
                        return@launch
                    }
                    HproseInstance.dao.insertOrUpdateCachedTweet(cachedTweet)
                    HproseInstance.dao.updateCachedTweetPayload(
                        tweetId = tweet.mid,
                        tweet = tweet,
                        tweetTimestamp = tweet.timestamp
                    )
                } catch (e: Exception) {
                    Timber.e("Error saving tweet to database: $e")
                }
            }

            // Keep the shared user/avatar flow in sync for embedded tweets loaded
            // outside the normal feed path. saveUser validates identity before writing.
            if (saveAuthor) {
                tweet.author?.let { saveUser(it) }
            }
        } catch (e: Exception) {
            Timber.e("Error saving tweet to cache: $e")
        }
    }

    /**
     * Get a cached tweet by ID
     * 
     * IMPORTANT: Searches across ALL user caches, not just a specific user's cache.
     * This is necessary because:
     * - All tweets are cached under their authorId
     * - When we only have a tweet mid, we don't know which author's cache it's in
     * 
     * The search is performed by tweet mid (primary key) only, not filtered by uid.
     * 
     * Note: Expiration checks are not performed when fetching tweets.
     * Timestamps are only used by the system for cleanup purposes.
     * Cached tweets are expired by timestamp (30 days) or manually by user via settings.
     * This expiration applies to all caches regardless of which uid they're stored under.
     */
    fun getCachedTweet(tweetId: MimeiId): Tweet? {
        if (isTweetDeleted(tweetId)) return null

        return try {
            synchronized(cacheLock) {
                // Check memory cache first (searches across all list memberships by mid)
                memoryCache.values
                    .filter { cachedTweet -> cachedTweet.mid == tweetId }
                    .maxByOrNull { cachedTweet -> cachedTweet.timestamp.time }
                    ?.let { cachedTweet ->
                    if (!isBlockedByDeletionLocked(cachedTweet.originalTweet)) {
                        return cachedTweet.originalTweet
                    }
                }

                // Check database cache (searches across all list memberships by mid, not filtered by uid)
                val dbCachedTweet = HproseInstance.dao.getCachedTweet(tweetId)
                dbCachedTweet?.let { cachedTweet ->
                    if (isBlockedByDeletionLocked(cachedTweet.originalTweet)) {
                        return null
                    }
                    // Add to memory cache for faster access (LRU)
                    memoryCache[tweetMemoryKey(cachedTweet.mid, cachedTweet.uid)] = cachedTweet
                    evictTweetLruIfNeeded()
                    return cachedTweet.originalTweet
                }

                null
            }
        } catch (e: Exception) {
            Timber.e("Error retrieving cached tweet: $e")
            null
        }
    }

    /**
     * Memory-only cache lookup. Safe to call from the main thread.
     * Does NOT fall through to the database, so it never blocks.
     * Returns null if the tweet is not already in memory.
     */
    fun getCachedTweetMemoryOnly(tweetId: MimeiId): Tweet? {
        return synchronized(cacheLock) {
            if (tweetId in deletedTweetIds) return@synchronized null
            memoryCache.values
                .filter { cachedTweet -> cachedTweet.mid == tweetId }
                .maxByOrNull { cachedTweet -> cachedTweet.timestamp.time }
                ?.originalTweet
                ?.takeUnless { isBlockedByDeletionLocked(it) }
        }
    }

    /** Establish a deletion barrier for the affected tweet ID. */
    suspend fun evictDeletedTweet(tweetId: MimeiId): Set<MimeiId> = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            deletedTweetIds.add(tweetId)
            val iterator = memoryCache.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.mid == tweetId) iterator.remove()
            }
        }

        runCatching {
            HproseInstance.dao.deleteCachedTweets(listOf(tweetId))
        }.onFailure { error ->
            Timber.tag("TweetCacheManager").e(error, "Failed to delete cached tweet $tweetId")
        }
        Tweet.clearInstance(tweetId)
        setOf(tweetId)
    }

    /**
     * Update an existing cached tweet
     */
    fun updateCachedTweet(tweet: Tweet?, userId: MimeiId, saveAuthor: Boolean = true) {
        saveTweet(tweet, userId, saveAuthor)
    }

    /**
     * Remove one tweet from one list cache without deleting copies used by
     * profiles, the main feed, or the other saved list.
     */
    fun removeTweetFromCache(tweetId: MimeiId, cacheKey: MimeiId) {
        synchronized(cacheLock) {
            memoryCache.remove(tweetMemoryKey(tweetId, cacheKey))
        }
        val scope = if (cacheKey.startsWith(BOOKMARKS_PREFIX) || cacheKey.startsWith(FAVORITES_PREFIX)) {
            savedListMutationScope
        } else {
            CoroutineScope(Dispatchers.IO)
        }
        scope.launch {
            try {
                HproseInstance.dao.deleteCachedTweetFromCache(tweetId, cacheKey)
            } catch (e: Exception) {
                Timber.tag("TweetCacheManager")
                    .e(e, "Failed to remove $tweetId from cache $cacheKey")
            }
        }
    }

    /**
     * Clear one list bucket without deleting copies used by profiles, the main
     * feed, or another saved list. The caller can then repopulate the bucket
     * from an authoritative page-0 response.
     */
    suspend fun clearTweetCache(cacheKey: MimeiId) = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            val iterator = memoryCache.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.uid == cacheKey) {
                    iterator.remove()
                }
            }
        }
        HproseInstance.dao.deleteCachedTweetsFromCache(cacheKey)
    }

    private const val COMMENT_LISTS_WIPED_KEY = "commentListsWipedAfterDeletionFix"

    /**
     * One-time removal of every cached comment list, for comments deleted before the
     * deletion fix of Dec 2026. Those rows stayed in their lists and the comment merge
     * never drops a row, so a deleted comment kept showing until the cache expired.
     * A list is keyed by its parent's mid and every comment carries that parent in
     * [Tweet.parentTweetId], so one row filed under its own parent identifies the whole
     * list. Lists refill from the server the next time their detail screen opens.
     * Uses the context's DAO because it runs from Application.onCreate, before
     * [HproseInstance.dao] is assigned.
     */
    suspend fun wipeCachedCommentListsOnce(context: Context) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("tweet_cache_maintenance", Context.MODE_PRIVATE)
        if (prefs.getBoolean(COMMENT_LISTS_WIPED_KEY, false)) return@withContext

        val dao = TweetCacheDatabase.getInstance(context).tweetDao()
        val listKeys = mutableSetOf<MimeiId>()
        val pageSize = 500
        var offset = 0
        while (true) {
            val page = dao.getCachedTweets(offset, pageSize)
            page.forEach { row ->
                if (row.originalTweet.parentTweetId == row.uid) listKeys.add(row.uid)
            }
            if (page.size < pageSize) break
            offset += pageSize
        }

        synchronized(cacheLock) {
            memoryCache.entries.removeAll { it.value.uid in listKeys }
        }
        listKeys.forEach { dao.deleteCachedTweetsFromCache(it) }
        prefs.edit().putBoolean(COMMENT_LISTS_WIPED_KEY, true).apply()
        Timber.tag("TweetCacheManager").d("Wiped ${listKeys.size} cached comment lists")
    }

    /**
     * Evict least recently used tweet entries from memory cache until at or below capacity.
     * Caller must hold [cacheLock]. Database is unchanged; only in-memory cache is trimmed.
     */
    private fun evictTweetLruIfNeeded() {
        while (memoryCache.size > MAX_MEMORY_TWEETS) {
            val eldestKey = memoryCache.keys.iterator().next()
            memoryCache.remove(eldestKey)
        }
    }

    /**
     * Evict least recently used user entries from memory cache and StateFlows until at or below capacity.
     * Caller must hold [userCacheLock]. Database is unchanged; observers of evicted users get null.
     */
    private fun evictUserLruIfNeeded() {
        while (userMemoryCache.size > MAX_MEMORY_USERS) {
            val eldestKey = userMemoryCache.keys.iterator().next()
            userMemoryCache.remove(eldestKey)
            userCacheTimestamps.remove(eldestKey)
            synchronized(userStateFlowsLock) {
                userStateFlows[eldestKey]?.value = CachedUserState(null)
                userStateFlows.remove(eldestKey)
            }
        }
    }

    /**
     * Clear all cached tweets
     */
    fun clearAllCachedTweets() {
        try {
            synchronized(cacheLock) {
                // Clear memory cache
                memoryCache.clear()

                // Clear database cache
                HproseInstance.dao.clearAllCachedTweets()
            }
        } catch (e: Exception) {
            Timber.e("Error clearing cached tweets: $e")
        }
    }

    /**
     * Get or create a StateFlow for observing a specific user.
     * This allows UI components to reactively update when user data changes.
     */
    fun getUserStateFlow(userId: MimeiId): StateFlow<CachedUserState> {
        synchronized(userStateFlowsLock) {
            val existingFlow = userStateFlows[userId]
            if (existingFlow != null) {
                return existingFlow.asStateFlow()
            }
            
            // Create new StateFlow with current cached user (or null)
            val currentUser = synchronized(userCacheLock) {
                userMemoryCache[userId]?.copy()
            }
            val newFlow = MutableStateFlow(CachedUserState(currentUser))
            userStateFlows[userId] = newFlow
            return newFlow.asStateFlow()
        }
    }

    /**
     * Save a user to cache (runs database operations on background thread)
     * Also updates the StateFlow so all observers are notified of the change.
     */
    fun saveUser(user: User) {
        Timber.tag("TweetCacheManager").d("=== SAVING USER TO CACHE === userId: ${user.mid}, username: ${user.username}")
        try {
            val cachedUser = synchronized(userCacheLock) {
                val currentTime = System.currentTimeMillis()
                if (!hasValidUserIdentity(user)) {
                    Timber.tag("TweetCacheManager").w(
                        "Skipping user cache overwrite with invalid data: userId=${user.mid}, username=${user.username}"
                    )
                    return
                }
                
                // Update memory cache (LRU: put moves entry to most recent)
                userMemoryCache[user.mid] = user
                userCacheTimestamps[user.mid] = currentTime
                evictUserLruIfNeeded()
                Timber.tag("TweetCacheManager").d("💾 USER SAVED TO MEMORY CACHE: userId: ${user.mid}, timestamp: $currentTime")

                CachedUser(user.mid, user, Date(currentTime))
            }
            
            // Update database cache with timestamp on IO thread
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    HproseInstance.dao.insertOrUpdateCachedUser(cachedUser)
                    Timber.tag("TweetCacheManager").d("💾 USER SAVED TO DATABASE CACHE: userId: ${user.mid}")
                } catch (e: Exception) {
                    Timber.tag("TweetCacheManager").e("❌ ERROR SAVING USER TO DATABASE: userId: ${user.mid}, error: $e")
                }
            }
            
            // Update StateFlow to notify observers
            synchronized(userStateFlowsLock) {
                // Keep the flow value detached from the mutable singleton/cache object, which
                // get_user mutates in place. Each save is a new CachedUserState: User.equals is
                // keyed by mid, so assigning a bare User copy would be dropped by the StateFlow
                // as "unchanged" and observers would never see a new avatar or route.
                userStateFlows[cachedUser.userId]?.value = CachedUserState(cachedUser.user.copy())
                Timber.tag("TweetCacheManager").d("📡 USER STATEFLOW UPDATED: userId: ${cachedUser.userId}")
            }
        } catch (e: Exception) {
            Timber.tag("TweetCacheManager").e("❌ ERROR SAVING USER TO CACHE: userId: ${user.mid}, error: $e")
        }
    }

    private fun hasValidUserIdentity(user: User): Boolean {
        return user.mid.isNotBlank() && !user.username.isNullOrBlank()
    }

    /**
     * Get a cached user by ID
     * Returns a valid user or null, ensuring expired users are cleared from cache
     * 
     * Optimization: If memory copy is expired, database copy must also be expired
     * since they share the same timestamp, so we clear both immediately.
     */
    suspend fun getCachedUser(userId: MimeiId): User? {
        return try {
            // Check memory cache first
            val memoryUser = synchronized(userCacheLock) {
                userMemoryCache[userId]
            }

            memoryUser?.let { user ->
                if (!isUserExpired(user)) {
                    return user
                } else {
                    // User is expired but still return it (stale data is better than no data)
                    // The caller (fetchUser) will handle background refresh
                    Timber.tag("TweetCacheManager").d("⏰ MEMORY CACHE EXPIRED (but returning): userId: $userId, username: ${user.username}")
                    return user
                }
            }

            // Check database cache (only if not found in memory)
            Timber.tag("TweetCacheManager").d("🔍 CHECKING DATABASE CACHE: userId: $userId")
            val dbCachedUser = withContext(Dispatchers.IO) {
                HproseInstance.dao.getCachedUser(userId)
            }
            dbCachedUser?.let { cachedUser ->
                val user = cachedUser.user
                val cacheAge = System.currentTimeMillis() - cachedUser.timestamp.time
                
                if (cacheAge < USER_CACHE_EXPIRATION_TIME) {
                    // Cache is still valid, add to memory cache for faster access
                    Timber.tag("TweetCacheManager").d("✅ DATABASE CACHE HIT: userId: $userId, username: ${user.username}, cacheAge: ${cacheAge}ms")
                    synchronized(userCacheLock) {
                        userMemoryCache[userId] = user
                        userCacheTimestamps[userId] = cachedUser.timestamp.time
                        evictUserLruIfNeeded()
                    }
                    return user
                } else {
                    // Cache is expired but still return it (stale data is better than no data)
                    // Add back to memory cache so hasExpired check works correctly
                    Timber.tag("TweetCacheManager").d("⏰ DATABASE CACHE EXPIRED (but returning): userId: $userId, username: ${user.username}, cacheAge: ${cacheAge}ms")
                    synchronized(userCacheLock) {
                        userMemoryCache[userId] = user
                        userCacheTimestamps[userId] = cachedUser.timestamp.time
                        evictUserLruIfNeeded()
                    }
                    return user
                }
            }

            // User not found in cache or was expired and removed
            Timber.tag("TweetCacheManager").d("❌ CACHE MISS: userId: $userId not found in any cache")
            null
        } catch (e: Exception) {
            e.printStackTrace()
            Timber.tag("TweetCacheManager").e("❌ ERROR RETRIEVING CACHED USER: userId: $userId, error: $e")
            null
        }
    }

    /**
     * Remove a user from cache
     */
    fun removeCachedUser(userId: MimeiId) {
        removeCachedUserInternal(userId)
    }

    /**
     * Internal method to remove a user from cache (non-suspend)
     * Ensures complete removal from both memory and database cache
     */
    private fun removeCachedUserInternal(userId: MimeiId) {
        try {
            // Remove from memory cache
            synchronized(userCacheLock) {
                userMemoryCache.remove(userId)
                userCacheTimestamps.remove(userId)
            }

            // Remove from database cache
            HproseInstance.dao.deleteCachedUser(userId)
            
            // Update StateFlow to notify observers that user is no longer available
            synchronized(userStateFlowsLock) {
                userStateFlows[userId]?.value = CachedUserState(null)
            }

            Timber.d("User completely removed from cache (memory + database): $userId")
        } catch (e: Exception) {
            Timber.e("Error removing cached user $userId: $e")
        }
    }

    /**
     * Clear all cached users (memory + database)
     */
    fun clearAllCachedUsers() {
        try {
            synchronized(userCacheLock) {
                // Clear memory cache
                userMemoryCache.clear()
                userCacheTimestamps.clear()
            }

            // Clear database cache using bulk delete
            HproseInstance.dao.clearAllCachedUsers()
            
            // Clear all StateFlows
            synchronized(userStateFlowsLock) {
                userStateFlows.values.forEach { it.value = CachedUserState(null) }
                userStateFlows.clear()
            }
        } catch (e: Exception) {
            Timber.e("Error clearing cached users: $e")
        }
    }

    /**
     * Get user cache timestamp
     */
    fun getUserCacheTimestamp(userId: MimeiId): Long {
        return synchronized(userCacheLock) {
            userCacheTimestamps[userId] ?: 0L
        }
    }

    /**
     * Get user cache statistics
     */
    fun getUserCacheStats(): UserCacheStats {
        return try {
            synchronized(userCacheLock) {
                val totalUsers = userMemoryCache.size
                val expiredUsers = userMemoryCache.count { (_, user) -> isUserExpired(user) }
                val validUsers = totalUsers - expiredUsers

                UserCacheStats(
                    totalUsers = totalUsers,
                    validUsers = validUsers,
                    expiredUsers = expiredUsers,
                    expirationTimeMs = USER_CACHE_EXPIRATION_TIME
                )
            }
        } catch (e: Exception) {
            Timber.e("Error getting user cache stats: $e")
            UserCacheStats(0, 0, 0, USER_CACHE_EXPIRATION_TIME)
        }
    }

    /**
     * Check if a cached user is expired
     */
    private fun isUserExpired(user: User): Boolean {
        val currentTime = System.currentTimeMillis()
        val cacheTime = userCacheTimestamps[user.mid] ?: 0L
        return (currentTime - cacheTime) > USER_CACHE_EXPIRATION_TIME
    }

    /**
     * Get cache statistics
     */
    suspend fun getCacheStats(): CacheStats = withContext(Dispatchers.IO) {
        return@withContext try {
            synchronized(cacheLock) {
                val dbTweets = HproseInstance.dao.getCachedTweets(0, Int.MAX_VALUE)
                
                CacheStats(
                    memoryCacheSize = memoryCache.size,
                    databaseCacheSize = dbTweets.size,
                    expirationTimeMs = CACHE_EXPIRATION_TIME
                )
            }
        } catch (e: Exception) {
            Timber.e("Error getting cache stats: $e")
            CacheStats(0, 0, 0)
        }
    }

    /**
     * Perform a partial search across locally cached users (memory + database).
     * Matches both username and display name, case-insensitively.
     * Publish matches after each cache source and each fetched tweet author.
     */
    fun searchUsersIncremental(query: String, limit: Int = 20): Flow<List<User>> = flow {
        if (query.isBlank() || limit <= 0) {
            emit(emptyList())
            return@flow
        }

        val normalizedQuery = query.normalizedLowercase()
        val results = LinkedHashMap<String, Pair<Int, User>>(limit)

        fun consider(user: User?) {
            if (user == null) return
            val score = user.matchScore(normalizedQuery) ?: return
            val existing = results[user.mid]
            if (existing == null || score < existing.first) {
                results[user.mid] = score to user
            }
        }

        fun getSortedResults(): List<User> = results.values
            .sortedWith(
                compareBy(
                    { it.first },
                    {
                        it.second.username?.normalizedLowercase()
                            ?: it.second.name?.normalizedLowercase()
                            ?: it.second.mid
                    }
                )
            )
            .map { it.second }
            .take(limit)

        val memoryUsers = synchronized(userCacheLock) { userMemoryCache.values.toList() }
        memoryUsers.forEach(::consider)
        if (results.isNotEmpty()) emit(getSortedResults())

        if (results.size < limit) {
            try {
                HproseInstance.dao.getAllCachedUsers().forEach { cachedUser ->
                    consider(cachedUser.user)
                    if (results.size >= limit) return@forEach
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "searchUsers: Unable to read cached users from database")
            }
            emit(getSortedResults())
        }

        if (results.size < limit) {
            val candidateIds = try {
                val candidateIds = mutableSetOf<String>()

                synchronized(userCacheLock) {
                    candidateIds.addAll(userMemoryCache.keys)
                }

                synchronized(cacheLock) {
                    memoryCache.values.forEach { cachedTweet ->
                        candidateIds.add(cachedTweet.originalTweet.authorId)
                    }
                }

                HproseInstance.dao.getRecentCachedTweets(200).forEach { cachedTweet ->
                    candidateIds.add(cachedTweet.originalTweet.authorId)
                }
                candidateIds
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "searchUsers: Failed to enrich results with tweet authors")
                emptySet<String>()
            }

            for (userId in candidateIds) {
                currentCoroutineContext().ensureActive()
                if (results.size >= limit || results.containsKey(userId)) continue
                val user = try {
                    HproseInstance.fetchUser(userId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("TweetCacheManager").v(e, "searchUsers: Failed to fetch user $userId")
                    null
                }
                consider(user)
                emit(getSortedResults())
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Perform a partial search across locally cached tweets (memory + database).
     * Matches tweet content and title case-insensitively.
     * Publish memory matches before reading the persistent cache.
     */
    fun searchTweetsIncremental(query: String, limit: Int = 40): Flow<List<Tweet>> = flow {
        if (query.isBlank() || limit <= 0) {
            emit(emptyList())
            return@flow
        }

        val normalizedQuery = query.normalizedLowercase()
        val results = LinkedHashMap<String, Pair<Int, Tweet>>(limit)

        fun consider(tweet: Tweet?) {
            if (tweet == null || tweet.isPrivate) return
            val score = tweet.matchScore(normalizedQuery) ?: return
            val existing = results[tweet.mid]
            if (existing == null || score < existing.first) {
                results[tweet.mid] = score to tweet
            }
        }

        suspend fun getSortedResults(): List<Tweet> {
            val sortedTweets = results.values
                .sortedWith(compareBy({ it.first }, { -it.second.timestamp }))
                .map { it.second }
                .take(limit)

            for (tweet in sortedTweets) {
                if (tweet.author == null) {
                    // Prepare local author data for every batch without waiting for profile RPCs.
                    tweet.author = getCachedUser(tweet.authorId)
                }
            }
            return sortedTweets
        }

        synchronized(cacheLock) {
            memoryCache.values.forEach { cachedTweet ->
                consider(cachedTweet.originalTweet)
            }
        }
        if (results.isNotEmpty()) emit(getSortedResults())

        // The result limit applies after matching and ranking the entire cache.
        // Read-ahead can evict an opened tweet from memory while it remains on disk.
        try {
            HproseInstance.dao.getAllCachedTweets().forEach { cachedTweet ->
                consider(cachedTweet.originalTweet)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "searchTweets: Unable to read cached tweets from database")
        }
        emit(getSortedResults())
    }.flowOn(Dispatchers.IO)

    private fun String.normalizedLowercase(): String =
        lowercase(Locale.getDefault()).trim()

    private fun User.matchScore(query: String): Int? {
        // Validate username exists (like iOS) - skip users without valid username
        val usernameValue = username?.takeIf { it.isNotBlank() }?.normalizedLowercase() ?: return null
        val nameValue = name?.normalizedLowercase() ?: ""

        return when {
            usernameValue.contains(query) -> if (usernameValue.startsWith(query)) 0 else 1
            nameValue.contains(query) -> if (nameValue.startsWith(query)) 2 else 3
            else -> null
        }
    }

    private fun Tweet.matchScore(query: String): Int? {
        // Search only in content and title, not in author username/name
        val contentValue = content?.normalizedLowercase() ?: ""
        val titleValue = title?.normalizedLowercase() ?: ""

        return when {
            contentValue.contains(query) -> if (contentValue.startsWith(query)) 0 else 1
            titleValue.contains(query) -> if (titleValue.startsWith(query)) 2 else 3
            else -> null
        }
    }

    /**
     * Cache statistics data class
     */
    data class CacheStats(
        val memoryCacheSize: Int,
        val databaseCacheSize: Int,
        val expirationTimeMs: Long
    )

    /**
     * User cache statistics data class
     */
    data class UserCacheStats(
        val totalUsers: Int,
        val validUsers: Int,
        val expiredUsers: Int,
        val expirationTimeMs: Long
    )
}

/**
 * Holder for a cached user that is compared by identity.
 *
 * `User.equals` is keyed by `mid` only, so a `StateFlow<User?>` drops every update to the
 * same account. Wrapping each update in a fresh holder makes it a distinct emission.
 * Deliberately no equals/hashCode.
 */
class CachedUserState(val user: User?)

/**
 * The cached user for [userId] as Compose state, recomposing the reader when the user is
 * saved again with changed fields (avatar, name, route). Null while the user is not in the
 * in-memory cache.
 */
@Composable
fun collectCachedUserAsState(userId: MimeiId): State<User?> {
    val holder = remember(userId) { TweetCacheManager.getUserStateFlow(userId) }.collectAsState()
    return remember(holder) {
        object : State<User?> {
            override val value: User? get() = holder.value.user
        }
    }
}
