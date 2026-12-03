package us.fireshare.tweet.viewmodel

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.core.graphics.scale
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.BuildConfig
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.BlackList
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiFileType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.service.UploadCommentWorker
import us.fireshare.tweet.widget.ImageCacheManager
import us.fireshare.tweet.widget.VideoManager
import us.fireshare.tweet.widget.createExoPlayer
import java.io.File
import java.io.FileOutputStream
import java.lang.Integer.max
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

// Fixed deep-link domain: iOS/Android open the app for these links; the
// Cloudflare Worker sends browsers to the web app. See DEEPLINKING.md.
// Internal so chat attachment links fall back to the same domain.
// HTTPS: WeChat warns about http:// links before opening them, but opens
// https://dtweet.com without a warning.
internal const val SHARE_DEEPLINK_DOMAIN = "https://dtweet.com"

private val IPV4_HOST = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

private fun isStrictPublicIpv4(host: String): Boolean {
    val match = IPV4_HOST.matchEntire(host) ?: return false
    val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    val (a, b, c) = octets
    return when {
        a == 0 || a == 10 || a == 127 -> false
        a == 100 && b in 64..127 -> false                    // RFC 6598 / Tailscale
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 168 -> false
        a == 192 && b == 0 && (c == 0 || c == 2) -> false     // special/test ranges
        a == 192 && b == 88 && c == 99 -> false
        a == 198 && b in 18..19 -> false
        a == 198 && b == 51 && c == 100 -> false
        a == 203 && b == 0 && c == 113 -> false
        a >= 224 -> false                                    // multicast/reserved
        else -> true
    }
}

/** Normalize [value] only when it points at a strictly public IPv4 host. */
private fun publicIpv4BaseUrl(value: String?): String? {
    if (value.isNullOrBlank()) return null
    val normalized = if (value.startsWith("http://") || value.startsWith("https://")) {
        value
    } else {
        "http://$value"
    }
    val uri = Uri.parse(normalized)
    val host = uri.host ?: return null
    if (!isStrictPublicIpv4(host)) return null
    val portSuffix = uri.port.takeIf { it >= 0 }?.let { ":$it" }.orEmpty()
    return "${uri.scheme}://$host$portSuffix"
}

/**
 * Resolve the author's provider-IP base URL for detail-view dropdown sharing.
 * Domains are ignored — only a cached public IPv4 or a fresh getProviderIP result
 * is used (mirrors iOS buildDetailShareItems / getPublicIPv4BaseUrl).
 */
private suspend fun resolveProviderIpBaseUrlForShare(authorId: String, cachedBaseUrl: String?): String? {
    publicIpv4BaseUrl(cachedBaseUrl)?.let { return it }

    try {
        HproseInstance.getProviderIP(authorId, requireIPv4 = true)?.let { providerIP ->
            publicIpv4BaseUrl(providerIP)?.let { return it }
            Timber.tag("SHARE").w("Rejected non-public provider IP for share: $providerIP")
        }
    } catch (e: Exception) {
        Timber.tag("SHARE").w(e, "Failed to resolve provider IP for share: $authorId")
    }

    // Never fall back to appUser/base URLs: they may be Tailscale or private.
    return null
}

/** Which URL a share action embeds — see DEEPLINKING.md for the policy. */
enum class ShareLinkStyle {
    /** `https://dtweet.com/#tweet/{mid}/{authorId}` — all tweet action-bar share buttons */
    DEEPLINK,
    /** Domain delivered by `check_upgrade` using TweetWeb's external fragment-form URL — feed dropdown menu */
    WEB_DOMAIN,
    /**
     * The tweet author's provider-IP entry URL. No share action selects this today
     * (both dropdowns use WEB_DOMAIN); kept for a link that works without DNS.
     *
     * Composition:
     * ```
     * http://{public IPv4[:port]}/entry?aid={APP_ID_HASH}&ver=last#/tweet/{mid}/{authorId}
     * ```
     * - host — `resolveProviderIpBaseUrlForShare()`: the author's cached baseUrl when
     *   it is already a public IPv4, otherwise `getProviderIP(authorId, requireIPv4 =
     *   true)`. `publicIpv4BaseUrl()` rejects anything that is not a public IPv4 —
     *   private ranges, Tailscale CGNAT, IPv6, domains, reserved addresses — so the
     *   whole style is unavailable (toast `no_provider_ip_found`) when none is found.
     * - `/entry` — Leither's SPA entry point; it needs `aid` + `ver` as *query* params
     *   to load the app bundle, which is why they sit before the `#`.
     * - the route lives in the hash so the node serves `/entry` and the SPA router
     *   reads `#/tweet/...` client-side. Comment params append inside the hash.
     */
    PROVIDER_IP
}

@HiltViewModel(assistedFactory = TweetViewModel.TweetViewModelFactory::class)
class TweetViewModel @AssistedInject constructor(
    @Assisted private val tweet: Tweet,
    @Assisted private val storageAuthorId: MimeiId?,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {
    @AssistedFactory
    interface TweetViewModelFactory {
        fun create(tweet: Tweet, storageAuthorId: MimeiId? = null): TweetViewModel
    }

    private val _tweetState = MutableStateFlow(tweet)
    val tweetState: StateFlow<Tweet> get() = _tweetState.asStateFlow()

    private val _attachments = MutableStateFlow(tweet.attachments)
    val attachments: StateFlow<List<MimeiFileType>?> get() = _attachments.asStateFlow()

    private val _comments = MutableStateFlow<List<Tweet>>(emptyList())
    val comments: StateFlow<List<Tweet>> get() = _comments.asStateFlow()
    private var commentsCacheParentTweetId: MimeiId = tweet.mid

    private val _mediaGridVideoIndex = MutableStateFlow(-1)
    val mediaGridVideoIndex: StateFlow<Int> get() = _mediaGridVideoIndex.asStateFlow()

    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> get() = _isSharing.asStateFlow()

    private val _tweetDeleted = MutableStateFlow(false)
    val tweetDeleted: StateFlow<Boolean> get() = _tweetDeleted.asStateFlow()

    private val exoPlayers = mutableMapOf<String, ExoPlayer>()

    // remember current video playback position after configuration changes.
    private val playbackPositions = mutableMapOf<String, Long>()

    private fun Tweet.hasDisplayPayload(): Boolean {
        return !content.isNullOrBlank() ||
            !title.isNullOrBlank() ||
            !attachments.isNullOrEmpty() ||
            originalTweetId != null
    }

    private fun applyFetchedTweet(fetched: Tweet) {
        val currentTweet = _tweetState.value
        val resolvedTweet = fetched.copy(
            author = fetched.author ?: currentTweet.author,
            favorites = fetched.favorites?.toMutableList(),
            attachments = fetched.attachments?.map { it.copy() }
        ).also { snapshot ->
            // Keep presentation-only context while detaching mutable payload
            // from the list-owned Tweet instance.
            snapshot.rowTimestamp = fetched.rowTimestamp
            snapshot.savedParentTweet = fetched.savedParentTweet
            snapshot.interactionHostAuthor = fetched.interactionHostAuthor
            snapshot.favoriteOverride = fetched.favoriteOverride
            snapshot.bookmarkOverride = fetched.bookmarkOverride
        }

        // Seed the shared user cache only when it has no entry for this author (deep link
        // opened with nothing cached). A tweet's embedded author is a snapshot taken when
        // the tweet was loaded and can be older than the cache; saving it unconditionally
        // reverted a freshly fetched avatar on every row refresh.
        resolvedTweet.author?.let { author ->
            if (TweetCacheManager.getUserStateFlow(author.mid).value.user == null) {
                TweetCacheManager.saveUser(author)
            }
        }
        _tweetState.value = resolvedTweet
        _attachments.value = resolvedTweet.attachments
    }

    /**
     * Refresh an existing row ViewModel when its owning list receives a newer
     * snapshot of the same tweet.
     */
    fun updateFromList(updatedTweet: Tweet) {
        if (updatedTweet.mid != tweetState.value.mid) return
        applyFetchedTweet(updatedTweet)
    }

    fun getAudioPlayer(url: String, context: Context): ExoPlayer {
        // Extract media ID (CID) from URL to use as key
        val mediaId = extractMediaIdFromUrl(url)
        return exoPlayers.getOrPut(mediaId) {
            createExoPlayer(context, url).also { player ->
                val position = savedStateHandle.get<Long>("playbackPosition_$mediaId") ?: 0L
                player.seekTo(position)
                playbackPositions[mediaId] = position
            }
        }
    }
    
    /**
     * Extract media ID (IPFS CID) from URL
     * Returns the CID (e.g., "QmZeP6Cc1r8yG4u1iEksvEBM3ohajhobUfHdGyoBVAs6Qg")
     */
    private fun extractMediaIdFromUrl(url: String): String {
        // Look for IPFS CID pattern (Qm followed by 44 characters)
        val cidPattern = Regex("(Qm[A-Za-z0-9]{44})")
        val match = cidPattern.find(url)
        return match?.value ?: url // Fallback to full URL if no CID found
    }

    /**
     * Adopt the server's authoritative retweet count for this tweet.
     *
     * The count is whatever the server reports — it must not be adjusted here. The caller has
     * already applied the +1/-1 through retweet_added/retweet_removed, and the response is
     * computed from the original's retweet list.
     */
    fun updateRetweetCount(tweet: Tweet) {
        _tweetState.value = tweetState.value.copy(retweetCount = tweet.retweetCount)
    }

    fun savePlaybackPosition(url: String, position: Long) {
        val mediaId = extractMediaIdFromUrl(url)
        playbackPositions[mediaId] = position
        savedStateHandle["playbackPosition_$mediaId"] = position
    }

    fun releaseAllPlayers() {
        exoPlayers.values.forEach { it.release() }
        exoPlayers.clear()
        playbackPositions.clear()
    }

    override fun onCleared() {
        super.onCleared()
        releaseAllPlayers()
    }

    fun stopPlayer(url: String) {
        val mediaId = extractMediaIdFromUrl(url)
        exoPlayers[mediaId]?.playWhenReady = false  // have to set it here, otherwise won't work.
    }

    // Share the first server read with the detail screen. Other consumers (media
    // browser and embedded rows) still need this initialization without a detail screen.
    private var initialTweetLoad: Deferred<Boolean>?

    init {
        /**
         * Usually a tweet object has been well initialized in the tweet feed list.
         * However if invoked by Deeplink, the tweet object has to be initiated separately.
         * */
        initialTweetLoad = if (tweetState.value.author == null && tweet.authorId.isNotEmpty()) {
            viewModelScope.async(Dispatchers.IO) {
                // Render cached content before resolving the author or probing its node.
                @Suppress("SENSELESS_COMPARISON")
                if (tweet.mid != null) {
                    val cachedTweet = TweetCacheManager.getCachedTweet(tweet.mid)
                    if (cachedTweet != null) {
                        applyFetchedTweet(cachedTweet)
                    }
                }
                
                // Step 2: Try to get user from cache and populate author
                var cachedUser: User? = null
                @Suppress("SENSELESS_COMPARISON")
                if (tweet.authorId != null) {
                    cachedUser = TweetCacheManager.getCachedUser(tweet.authorId)
                    if (cachedUser != null) {
                        TweetCacheManager.saveUser(cachedUser)
                        // Enrich the loaded payload, not the constructor's ID-only stub.
                        _tweetState.update { it.copy(author = cachedUser) }
                    }
                }
                
                // Step 3: Cached author data is already visible. For a deeplink stub (no
                // content even after the cache step above) the author's saved route is
                // health-checked first; only without a healthy one is a real get_user
                // response raced across candidate providers (three at a time). A tweet
                // that already has content keeps plain discovery. Mirrors iOS
                // `isDeeplinkStub` in `doReadTweet`.
                var author: User? = cachedUser
                var resolvedAuthor: User? = null
                val isDeeplinkStub = !tweetState.value.hasDisplayPayload()
                @Suppress("SENSELESS_COMPARISON")
                val isCommentDetail = storageAuthorId != null ||
                    (tweetState.value.parentTweetId != null && tweetState.value.originalTweetId == null)
                if (tweet.authorId != null && !isCommentDetail) {
                    try {
                        val serverAuthor = if (isDeeplinkStub) {
                            HproseInstance.authorForDetail(tweet.authorId)
                        } else {
                            HproseInstance.fetchUserForDetail(tweet.authorId)
                        }
                        if (serverAuthor != null) {
                            author = serverAuthor
                            resolvedAuthor = serverAuthor
                            TweetCacheManager.saveUser(serverAuthor)
                            _tweetState.update { it.copy(author = serverAuthor) }
                        } else {
                            Timber.w("TweetViewModel - Failed to fetch author: ${tweet.authorId}")
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "TweetViewModel - Exception fetching author: ${tweet.authorId}")
                    }
                }
                
                // Step 4: Read tweet from server (now that we have author with baseUrl).
                // Deeplinks land here without a populated wrapper — READ via get_tweet
                // is enough; cross-node sync is handled by the detail screen on appear.
                val provenAuthor = resolvedAuthor
                @Suppress("SENSELESS_COMPARISON")
                if (tweet.mid != null && tweet.authorId != null && (provenAuthor != null || isCommentDetail)) {
                    val fetched = HproseInstance.getTweet(
                        tweet.mid,
                        tweet.authorId,
                        bypassCache = true,
                        resolvedAuthor = provenAuthor,
                        storageAuthorId = storageAuthorId
                    )
                    if (fetched != null) {
                        applyFetchedTweet(fetched)
                    } else {
                        val currentAuthor = author ?: cachedUser
                        if (currentAuthor != null && tweetState.value.author == null) {
                            _tweetState.update { it.copy(author = currentAuthor) }
                        }
                    }
                    fetched != null
                } else {
                    val currentAuthor = author ?: cachedUser
                    if (currentAuthor != null && tweetState.value.author == null) {
                        _tweetState.update { it.copy(author = currentAuthor) }
                    }
                    false
                }
            }
        } else null
    }

    /**
     * when composing a comment, also post it as a tweet or not.
     * */
    val isCheckedToTweet = mutableStateOf(false)
    fun onCheckedChange(value: Boolean) {
        isCheckedToTweet.value = value
    }

    /**
     * Configure the parent tweet ID used as the cache index for comments.
     */
    fun setCommentsCacheParentTweetId(parentTweetId: MimeiId?) {
        commentsCacheParentTweetId = parentTweetId ?: tweetState.value.mid
    }

    /**
     * Hydrate comments from cache before network refresh.
     */
    suspend fun loadCachedCommentsForDetailOpen() {
        val cacheKey = commentsCacheParentTweetId
        val cachedComments = TweetCacheManager.getCachedCommentsByParent(cacheKey)
        if (cachedComments.isNotEmpty()) {
            _comments.value = cachedComments
            Timber.tag("TweetViewModel")
                .d("Loaded ${cachedComments.size} cached comments for parent $cacheKey")
        }
    }

    /**
     * Fetch one page of comments and merge successful ones into `_comments`.
     * Mirrors iOS `CommentListView` page-load semantics.
     *
     * Return the raw page size, including unresolved rows, for pagination.
     * Failed requests throw so callers retain their current page.
     */
    suspend fun loadComments(tweet: Tweet, pageNumber: Number = 0, pageSize: Int = 20): Int {
        val fetched = HproseInstance.fetchComments(
            tweet,
            pageNumber.toInt(),
            pageSize
        )
        val fetchedComments = fetched.filterNotNull()

        _comments.update { currentComments ->
            // A page fetched before a delete reached the server (or served by a node
            // that has not synced it yet) still lists the deleted comment, and this merge
            // takes every page row. Checked inside update so a delete that lands while
            // the merge retries is still honored.
            val newComments = fetchedComments.filterNot { TweetCacheManager.isTweetDeleted(it.mid) }
            val newCommentIds = newComments.map { it.mid }.toSet()
            val mergedComments = newComments + currentComments.filterNot { it.mid in newCommentIds }
            val finalComments = mergedComments.sortedByDescending { it.timestamp }
            TweetCacheManager.saveCommentsByParent(commentsCacheParentTweetId, finalComments)
            if (newComments.isNotEmpty() || finalComments.size != currentComments.size) {
                Timber.tag("TweetViewModel").d(
                    "Merged to ${finalComments.size} total comments (${newComments.size} new)"
                )
            }
            finalComments
        }

        return fetched.size
    }

    /**
     * READ path for the detail view (mirrors iOS `doReadTweet`).
     *
     * Uses `get_tweet` with `bypassCache=true` on the author's read node.
     * Never triggers cross-node `refresh_tweet`. Safe to call on screen-open
     * and from the periodic detail-view reload.
     *
     * For a pure retweet (no content + no attachments) refreshes the original
     * tweet's cache so the embedded original sub-view picks it up. For a quoted
     * retweet refreshes both the wrapper and the original in parallel.
     */
    suspend fun doReadTweet(allowRecoveryOnMissingPayload: Boolean = false) {
        // The first detail read joins initialization instead of sending a second RPC.
        // Snapshot afterwards so a newly loaded retweet also resolves its original.
        val alreadyRead = if (allowRecoveryOnMissingPayload) {
            val fetched = initialTweetLoad?.await() == true
            initialTweetLoad = null // Later screen openings perform their own fresh read.
            fetched
        } else false
        val currentTweet = tweetState.value
        val originalId = currentTweet.originalTweetId.takeIf { storageAuthorId == null }
        val originalAuthor = currentTweet.originalAuthorId

        try {
            if (originalId != null && originalAuthor != null) {
                val isPureRetweet =
                    currentTweet.content.isNullOrEmpty() && currentTweet.attachments.isNullOrEmpty()
                if (isPureRetweet) {
                    HproseInstance.getTweet(originalId, originalAuthor, bypassCache = true)
                    // Bump timestamp so observers re-resolve the original via cache.
                    _tweetState.value = currentTweet.copy(timestamp = currentTweet.timestamp)
                } else {
                    coroutineScope {
                        val wrapperJob = async {
                            if (alreadyRead) null else HproseInstance.getTweet(
                                currentTweet.mid,
                                currentTweet.authorId,
                                bypassCache = true,
                                storageAuthorId = storageAuthorId
                            )
                        }
                        val originalJob = async {
                            HproseInstance.getTweet(originalId, originalAuthor, bypassCache = true)
                        }
                        wrapperJob.await()?.let { applyFetchedTweet(it) }
                        originalJob.await()
                    }
                }
            } else {
                if (alreadyRead) return
                // Reaching here with no content means the init read above failed (or the
                // Retry button re-entered). Use the same saved-route author check as the
                // init read so this second attempt does not depend on the entry node again.
                val stubAuthor = if (storageAuthorId == null && currentTweet.parentTweetId == null &&
                    allowRecoveryOnMissingPayload && !currentTweet.hasDisplayPayload()
                ) {
                    try {
                        HproseInstance.authorForDetail(currentTweet.authorId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag("TweetViewModel").w(e, "authorForDetail failed for ${currentTweet.mid}")
                        null
                    }
                } else null
                val fetched = HproseInstance.getTweet(
                    currentTweet.mid,
                    currentTweet.authorId,
                    bypassCache = true,
                    resolvedAuthor = stubAuthor,
                    storageAuthorId = storageAuthorId
                )
                if (fetched != null) {
                    applyFetchedTweet(fetched)
                } else if (allowRecoveryOnMissingPayload && !currentTweet.hasDisplayPayload()) {
                    HproseInstance.refreshTweet(currentTweet.mid, currentTweet.authorId, storageAuthorId)?.let { refreshed ->
                        applyFetchedTweet(refreshed)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag("TweetViewModel").e(e, "doReadTweet failed for ${currentTweet.mid}")
        }
    }

    /**
     * SYNC path for the detail view (mirrors iOS `doResyncTweet`).
     *
     * Calls `refresh_tweet` which the server uses to pull the latest version
     * across nodes with a direct MiMeiSync. Heavier than `doReadTweet`,
     * so the detail screen calls it only from explicit pull-to-refresh.
     */
    suspend fun doResyncTweet() {
        val currentTweet = tweetState.value
        val originalId = currentTweet.originalTweetId.takeIf { storageAuthorId == null }
        val originalAuthor = currentTweet.originalAuthorId

        try {
            if (originalId != null && originalAuthor != null) {
                val isPureRetweet =
                    currentTweet.content.isNullOrEmpty() && currentTweet.attachments.isNullOrEmpty()
                if (isPureRetweet) {
                    HproseInstance.refreshTweet(originalId, originalAuthor)
                    _tweetState.value = currentTweet.copy(timestamp = currentTweet.timestamp)
                } else {
                    coroutineScope {
                        val wrapperJob = async {
                            HproseInstance.refreshTweet(currentTweet.mid, currentTweet.authorId, storageAuthorId)
                        }
                        val originalJob = async {
                            HproseInstance.refreshTweet(originalId, originalAuthor)
                        }
                        wrapperJob.await()?.let { refreshed ->
                            if (refreshed.content != null || !refreshed.attachments.isNullOrEmpty()) {
                                applyFetchedTweet(refreshed)
                            }
                        }
                        originalJob.await()
                    }
                }
            } else {
                HproseInstance.refreshTweet(currentTweet.mid, currentTweet.authorId, storageAuthorId)?.let { refreshed ->
                    if (refreshed.content != null || !refreshed.attachments.isNullOrEmpty()) {
                        applyFetchedTweet(refreshed)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("TweetViewModel").e(e, "doResyncTweet failed for ${currentTweet.mid}")
        }
    }

    /**
     * Pull-to-refresh comment read (mirrors iOS `refreshComments`).
     *
     * Walk every raw page until a short page, including pages of unresolved or
     * already-visible comments. Publish each page so a later failure cannot hide it.
     * Returns the number of new comments inserted.
     */
    suspend fun refreshCommentsPaginated(pageSize: Int = 20): Int {
        val parent = tweetState.value
        var page = 0
        val initialIds = _comments.value.map { it.mid }.toSet()
        try {
            do {
                val count = loadComments(parent, page, pageSize)
                page++
            } while (count >= pageSize)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("TweetViewModel").d("refreshCommentsPaginated failed: ${e.message}")
        }
        return _comments.value.count { it.mid !in initialIds }
    }

    suspend fun delComment(commentId: MimeiId) {
        // Remove manual UI updates - let notification system handle them
        HproseInstance.delComment(tweetState.value, commentId) {
            // Callback is kept for backward compatibility but UI updates are handled by notifications
        }
    }

    /**
     * Delete a comment with optimistic updates for better UX
     */
    suspend fun deleteComment(commentId: MimeiId, comment: Tweet) {
        // Record the deletion before the optimistic removal, as tweet deletion does:
        // it blocks the comment in pages still in flight (see loadComments) and drops
        // its cached rows, which would otherwise paint it back on the next open.
        TweetCacheManager.evictDeletedTweet(commentId)
        try {
            // Optimistically remove the comment from the UI immediately
            optimisticallyRemoveComment(commentId)

            // Make the backend call
            delComment(commentId)
        } catch (e: Exception) {
            // If backend call fails, revert the optimistic update
            Timber.tag("TweetViewModel").e(e, "Error deleting comment: ${e.message}")
            TweetCacheManager.unmarkDeletedTweets(setOf(commentId))
            TweetCacheManager.saveCommentsByParent(commentsCacheParentTweetId, listOf(comment))
            revertCommentRemoval(comment)
            throw e // Re-throw to let UI handle the error if needed
        }
    }

    /**
     * Optimistically remove a comment from the UI immediately
     */
    fun optimisticallyRemoveComment(commentId: MimeiId) {
        _comments.update { currentComments ->
            currentComments.filterNot { it.mid == commentId }
        }

        // Update comment count
        _tweetState.value = tweetState.value.copy(
            commentCount = max(0, tweetState.value.commentCount - 1)
        )
    }

    /**
     * Revert optimistic comment removal (add comment back to UI)
     */
    fun revertCommentRemoval(comment: Tweet) {
        _comments.update { currentComments ->
            (currentComments + comment)
                .distinctBy { it.mid }
                .sortedByDescending { it.timestamp }
        }

        // Restore comment count
        _tweetState.value = tweetState.value.copy(
            commentCount = tweetState.value.commentCount + 1
        )
    }

    fun updateMediaGridVideoIndex(index: Int) {
        _mediaGridVideoIndex.value = index
    }

    // add new Comment object to its parent Tweet. The code runs on Main thread.
    fun uploadComment(
        context: Context,
        content: String,
        attachments: List<Uri>? = null,
    ) {
        val data = workDataOf(
            "tweetId" to tweetState.value.mid,
            "authorId" to tweetState.value.authorId,
            "isCheckedToTweet" to isCheckedToTweet.value,
            "content" to content,   // content for new comment
            "attachmentUris" to attachments?.map { it.toString() }?.toTypedArray()
        )
        // Take persistent URI permissions to survive app restarts and process changes
        attachments?.forEach { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) {
                Timber.tag("TweetViewModel").w("Failed to take persistable permission for comment URI: $uri")
            }
        }

        val uploadRequest = OneTimeWorkRequest.Builder(UploadCommentWorker::class.java)
            .setInputData(data)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                2_000L, // 2 seconds
                TimeUnit.MILLISECONDS
            )
            .build()
        val workManager = WorkManager.getInstance(context)
        workManager.enqueue(uploadRequest)

        // No need to observe work status - UI will update via notification system
    }

    suspend fun shareTweet(
        context: Context,
        parentTweetId: String? = null,
        parentAuthorId: String? = null,
        linkStyle: ShareLinkStyle = ShareLinkStyle.DEEPLINK
    ) {
        _isSharing.value = true
        try {
            // Use current tweet state (which has loaded content) instead of constructor parameter
            val currentTweet = tweetState.value

            val commentParams = if (parentTweetId != null && parentAuthorId != null) {
                "?fromComment=true&parentTweetId=$parentTweetId&parentAuthorId=$parentAuthorId"
            } else ""

            // Share-URL policy (see DEEPLINKING.md)
            val deepLink = when (linkStyle) {
                ShareLinkStyle.DEEPLINK -> {
                    // Standard deep-link format: the OS opens the app when installed,
                    // browsers land on the web app via the dtweet.com worker
                    "$SHARE_DEEPLINK_DOMAIN/#tweet/${currentTweet.mid}/${currentTweet.authorId}$commentParams"
                }
                ShareLinkStyle.WEB_DOMAIN -> {
                    /**
                     * Domain delivered by the backend: checkUpgrade() returns a map of
                     * environment variables of the App, including "domain".
                     * */
                    var domain = HproseInstance.checkUpgrade()
                        ?.get("domain")
                        ?.takeIf { it.isNotBlank() }
                        ?: SHARE_DEEPLINK_DOMAIN
                    // The backend domain is an HTTPS app-link host (dtweet Worker)
                    // that sends browsers on to the HTTP web app.
                    if (!domain.startsWith("http://") && !domain.startsWith("https://")) {
                        domain = "https://$domain"
                    }
                    "$domain/#tweet/${currentTweet.mid}/${currentTweet.authorId}$commentParams"
                }
                ShareLinkStyle.PROVIDER_IP -> {
                    // Author's provider-IP entry URL (hash-router format).
                    val baseUrlString = resolveProviderIpBaseUrlForShare(
                        currentTweet.authorId,
                        currentTweet.author?.baseUrl
                    ) ?: run {
                        withContext(Main) {
                            Toast.makeText(context, R.string.no_provider_ip_found, Toast.LENGTH_LONG).show()
                        }
                        return
                    }
                    "$baseUrlString/entry?aid=${BuildConfig.APP_ID_HASH}&ver=last#/tweet/${currentTweet.mid}/${currentTweet.authorId}$commentParams"
                }
            }

        // Generate share content based on tweet title, content, or attachment types
        val shareContent = when {
            !currentTweet.title.isNullOrBlank() -> {
                val title = currentTweet.title!!.trim()
                if (title.length <= 40) title else "${title.take(40)}..."
            }
            !currentTweet.content.isNullOrBlank() -> {
                val content = currentTweet.content!!.replace("\n", " ").trim()
                if (content.length <= 40) content else "${content.take(40)}..."
            }
            else -> {
                // No title or content, compose from first 3 attachment types
                composeAttachmentTypeText(currentTweet)
            }
        }
        
        Timber.tag("SHARE").d("Share content for tweet ${currentTweet.mid}: title='${currentTweet.title}', content='${currentTweet.content?.take(50)}', shareContent='$shareContent'")

        val textToShare = if (shareContent.isNotEmpty()) {
            "$shareContent\n\n$deepLink"
        } else {
            deepLink
        }

        // Skip preview image generation - Android doesn't support sharing text and image together
        // This makes sharing instant instead of waiting for image processing
        Timber.tag("SHARE").d("Sharing text only (preview images not supported with text)")
        
        // Create share intent - share text only
        val sendIntent: Intent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, textToShare)
            type = "text/plain"
        }
        
        // Create chooser
        val chooserIntent = Intent.createChooser(sendIntent, "Share Tweet")
        context.startActivity(chooserIntent, null)
        } finally {
            // Clear loading state after share sheet is shown
            _isSharing.value = false
        }
    }
    
    
    /**
     * Load attachment preview image for sharing
     * Returns a 270x270 center-cropped preview of the first image or video attachment
     */
    private suspend fun loadAttachmentPreviewImage(context: Context): Bitmap? = withContext(Dispatchers.IO) {
        try {
            Timber.tag("SHARE").d("Loading attachment preview for tweet: ${tweet.mid}")
            
            // Find the source tweet with attachments (could be original for retweets/quotes)
            val sourceTweet = resolveSourceTweetWithAttachments() ?: run {
                Timber.tag("SHARE").d("No source tweet with attachments found")
                return@withContext null
            }
            
            Timber.tag("SHARE").d("Source tweet found: ${sourceTweet.mid}, attachments: ${sourceTweet.attachments?.size ?: 0}")
            
            val attachment = sourceTweet.attachments?.firstOrNull() ?: run {
                Timber.tag("SHARE").d("No first attachment found")
                return@withContext null
            }
            
            Timber.tag("SHARE").d("First attachment type: ${attachment.type}, mid: ${attachment.mid}")
            
            // Get base URL for attachments
            val baseURL = resolveAttachmentBaseURL(sourceTweet)
            Timber.tag("SHARE").d("Resolved baseURL: $baseURL")
            
            when (attachment.type) {
                MediaType.Image -> {
                    Timber.tag("SHARE").d("Processing image attachment")
                    var fullImage: Bitmap?

                    // Try to get cached image first
                    fullImage = ImageCacheManager.getCachedImage(context, attachment.mid)
                    
                    if (fullImage == null) {
                        // Download image if not cached
                        val imageUrl = HproseInstance.getMediaUrl(attachment.mid, baseURL)
                        Timber.tag("SHARE").d("Loading image from URL: $imageUrl")
                        fullImage = ImageCacheManager.downloadAndCacheImage(
                            context, imageUrl, attachment.mid, ownerId = sourceTweet.authorId
                        )
                        Timber.tag("SHARE").d("Image loaded: ${fullImage != null}")
                    } else {
                        Timber.tag("SHARE").d("Found cached image")
                    }
                    
                    // Crop to center square and resize to 270x270
                    if (fullImage != null) {
                        val croppedImage = cropToCenter(fullImage, 270)
                        Timber.tag("SHARE").d("Image cropped to center 270x270")
                        return@withContext croppedImage
                    }
                    return@withContext null
                }
                MediaType.Video, MediaType.HLS_VIDEO -> {
                    Timber.tag("SHARE").d("Processing video attachment, type: ${attachment.type}")
                    val videoUrl = HproseInstance.getMediaUrl(attachment.mid, baseURL).toString()
                    Timber.tag("SHARE").d("Generating video preview from URL: $videoUrl")
                    val preview = generateVideoPreviewImage(videoUrl, attachment.mid, attachment.type)
                    Timber.tag("SHARE").d("Video preview generated: ${preview != null}")
                    return@withContext preview
                }
                else -> {
                    Timber.tag("SHARE").d("Attachment type not supported: ${attachment.type}")
                    return@withContext null
                }
            }
        } catch (e: Exception) {
            Timber.tag("SHARE").e(e, "Error loading attachment preview")
            return@withContext null
        }
    }
    
    /**
     * Resolve the source tweet that contains attachments
     * For retweets/quotes, returns the original tweet if it has attachments
     */
    private suspend fun resolveSourceTweetWithAttachments(): Tweet? {
        // Check if current tweet has attachments
        if (!tweet.attachments.isNullOrEmpty()) {
            return tweet
        }
        
        // Check if it's a retweet/quote and get original tweet
        if (tweet.originalTweetId != null && tweet.originalAuthorId != null) {
            try {
                val originalTweet = HproseInstance.fetchTweet(
                    tweet.originalTweetId!!,
                    tweet.originalAuthorId!!
                )
                if (originalTweet != null && !originalTweet.attachments.isNullOrEmpty()) {
                    return originalTweet
                }
            } catch (e: Exception) {
                Timber.tag("SHARE").e(e, "Error fetching original tweet")
            }
        }
        
        return null
    }
    
    /**
     * Resolve the base URL for attachments
     * Tries author's base URL first, then falls back to app user's base URL
     */
    private suspend fun resolveAttachmentBaseURL(sourceTweet: Tweet): String {
        // Try to get author's base URL
        try {
            val author = HproseInstance.fetchUser(sourceTweet.authorId)
            if (author?.baseUrl != null) {
                return author.baseUrl.toString()
            }
        } catch (e: Exception) {
            Timber.tag("SHARE").w("Error fetching author base URL: ${e.message}")
        }
        
        // Fall back to app user's base URL
        return appUser.baseUrl ?: "http://${BuildConfig.BASE_URL}"
    }
    
    /**
     * Generate a video preview image from the existing player or video URL
     * For HLS: Uses a direct segment URL from the cached video
     * For Progressive: Uses MediaMetadataRetriever with the video URL
     * Returns a 270x270 center-cropped preview
     */
    private suspend fun generateVideoPreviewImage(videoUrl: String, mediaId: String, mediaType: MediaType): Bitmap? = withContext(Dispatchers.IO) {
        if (mediaType == MediaType.HLS_VIDEO) {
            // For HLS, get current playback position from player
            val playerInfo = withContext(Main) {
                val player = VideoManager.getCachedVideoPlayer(mediaId)
                player?.currentPosition
            }
            
            if (playerInfo == null) {
                Timber.tag("SHARE").d("No cached player for HLS, skipping preview generation")
                return@withContext null
            }

            // MediaMetadataRetriever needs a direct .ts segment file, not a .m3u8 playlist
            // Calculate which segment to use based on current position
            // Assuming standard HLS segment duration of 5 seconds
            val segmentDurationMs = 5000L
            val segmentNumber = (playerInfo / segmentDurationMs).toInt()
            val offsetWithinSegmentMs = playerInfo % segmentDurationMs
            val segmentName = "segment%03d.ts".format(segmentNumber)
            
            Timber.tag("SHARE").d("Current position: ${playerInfo}ms, using segment: $segmentName, offset: ${offsetWithinSegmentMs}ms")
            
            // Try different quality levels in order (smallest first for speed)
            val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
            val qualityLevels = listOf("480p", "720p")
            
            for (quality in qualityLevels) {
                val segmentUrl = "${baseUrl}${quality}/$segmentName"
                
                Timber.tag("SHARE").d("Trying HLS segment: $segmentUrl")
                
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(segmentUrl, mapOf("timeout" to "3000"))
                    
                    // Get frame at the offset within the segment
                    val captureTimeUs = offsetWithinSegmentMs * 1000
                    val frame = retriever.getFrameAtTime(captureTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    
                    if (frame != null) {
                        Timber.tag("SHARE").d("Successfully captured frame from $quality segment at offset ${offsetWithinSegmentMs}ms")
                        return@withContext cropToCenter(frame, 270)
                    }
                } catch (e: Exception) {
                    Timber.tag("SHARE").d("Failed with $quality: ${e.message}")
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Exception) {
                        // Ignore
                    }
                }
            }
            
            Timber.tag("SHARE").w("Failed to capture frame from any quality level")
            return@withContext null
        } else {
            // For progressive videos, use the direct URL
            // Get current playback position if player exists
            val currentPositionMs = withContext(Main) {
                val player = VideoManager.getCachedVideoPlayer(mediaId)
                player?.currentPosition ?: 1000L // Default to 1 second if no player
            }
            
            val retriever = MediaMetadataRetriever()
            try {
                Timber.tag("SHARE").d("Using progressive video URL: $videoUrl at position ${currentPositionMs}ms")
                retriever.setDataSource(videoUrl, mapOf("timeout" to "3000"))
                
                val captureTimeUs = currentPositionMs * 1000 // Convert ms to microseconds
                val frame = retriever.getFrameAtTime(captureTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                
                if (frame != null) {
                    Timber.tag("SHARE").d("Successfully captured frame")
                    return@withContext cropToCenter(frame, 270)
                } else {
                    Timber.tag("SHARE").w("Failed to capture frame from retriever")
                    return@withContext null
                }
            } catch (e: Exception) {
                Timber.tag("SHARE").e(e, "Failed to generate preview with MediaMetadataRetriever")
                return@withContext null
            } finally {
                try {
                    retriever.release()
                } catch (e: Exception) {
                    Timber.tag("SHARE").w("Error releasing MediaMetadataRetriever: ${e.message}")
                }
            }
        }
    }

    /**
     * Crop image to center square and resize to target size
     */
    private fun cropToCenter(image: Bitmap, targetSize: Int = 360): Bitmap {
        val width = image.width
        val height = image.height
        
        // Determine the crop size (square based on the shorter dimension)
        val cropSize = minOf(width, height)
        
        // Calculate the crop rect (centered)
        val left = (width - cropSize) / 2
        val top = (height - cropSize) / 2
        
        // Create cropped bitmap
        val croppedBitmap = Bitmap.createBitmap(image, left, top, cropSize, cropSize)
        
        // Resize to target size
        val resizedBitmap = croppedBitmap.scale(targetSize, targetSize)
        
        // Clean up intermediate bitmap if different from input
        if (croppedBitmap != image && croppedBitmap != resizedBitmap) {
            croppedBitmap.recycle()
        }
        
        return resizedBitmap
    }
    
    /**
     * Save bitmap to cache directory and return the file
     * Also cleans up old preview files to avoid cache bloat
     */
    private fun saveBitmapToCache(context: Context, bitmap: Bitmap, filename: String): File? {
        return try {
            val cacheDir = File(context.cacheDir, "share_previews")
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            
            // Clean up old preview files (keep only last 5)
            cacheDir.listFiles()?.let { files ->
                if (files.size > 5) {
                    files.sortedBy { it.lastModified() }
                        .dropLast(5)
                        .forEach { it.delete() }
                }
            }
            
            val file = File(cacheDir, filename)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            
            Timber.tag("SHARE").d("Saved preview image to: ${file.absolutePath}")
            file
        } catch (e: Exception) {
            Timber.tag("SHARE").e(e, "Error saving bitmap to cache")
            null
        }
    }
    
    /**
     * Compose a descriptive string from the first three attachment types
     */
    private fun composeAttachmentTypeText(tweet: Tweet): String {
        // Get attachments from the tweet or its original tweet
        var attachments: List<MimeiFileType>? = null
        
        if (!tweet.attachments.isNullOrEmpty()) {
            attachments = tweet.attachments
        } else if (tweet.originalTweetId != null) {
            // Try to get original tweet from cache
            val originalTweet = Tweet.getInstance(tweet.originalTweetId!!, tweet.originalAuthorId ?: "")
            if (!originalTweet.attachments.isNullOrEmpty()) {
                attachments = originalTweet.attachments
            }
        }
        
        if (attachments.isNullOrEmpty()) {
            return ""
        }
        
        // Get first 3 attachment types
        val firstThree = attachments.take(3)
        val typeTexts = firstThree.map { attachment ->
            when (attachment.type) {
                MediaType.Image -> "📷 Image"
                MediaType.Video, MediaType.HLS_VIDEO -> "🎬 Video"
                MediaType.Audio -> "🎵 Audio"
                MediaType.PDF -> "📄 PDF"
                MediaType.Word -> "📝 Word"
                MediaType.Excel -> "📊 Excel"
                MediaType.PPT -> "📊 PPT"
                MediaType.Zip -> "🗜️ Zip"
                MediaType.Txt -> "📄 Text"
                MediaType.Html -> "🌐 HTML"
                else -> "📎 File"
            }
        }
        
        // Add count if there are more attachments
        return if (attachments.size > 3) {
            val remaining = attachments.size - 3
            typeTexts.joinToString(", ") + " +$remaining more"
        } else {
            typeTexts.joinToString(", ")
        }
    }

    /**
     * Update favorite count and icon right away for better user experience.
     * */
    suspend fun toggleFavorite(
        updateAppUser: (Tweet, Boolean, SavedMutationUpdatePhase) -> Unit
    ) {
        val originalTweet = tweetState.value.copy(
            favorites = tweetState.value.favorites?.toMutableList()
        )
        val isFavorite = tweetState.value.isFavorite
        originalTweet.isFavorite = isFavorite
        originalTweet.isBookmarked = tweetState.value.isBookmarked
        val desiredFavorite = !isFavorite
        // The server's reply carries no tweet (the tweet-side like list is written
        // after it answers), so the count moves here; a failure restores originalTweet.
        val optimisticTweet = originalTweet.copy(
            favorites = originalTweet.favorites?.toMutableList(),
            favoriteCount = maxOf(0, originalTweet.favoriteCount + if (desiredFavorite) 1 else -1),
        )
        optimisticTweet.isFavorite = desiredFavorite
        optimisticTweet.favoriteOverride = desiredFavorite
        _tweetState.value = optimisticTweet
        updateAppUser(
            optimisticTweet,
            desiredFavorite,
            SavedMutationUpdatePhase.OPTIMISTIC
        )

        try {
            val updatedTweet = HproseInstance.toggleFavorite(optimisticTweet, desiredFavorite)
                ?: throw Exception("Favorite mutation failed")
            _tweetState.value = updatedTweet
            updateAppUser(
                updatedTweet,
                desiredFavorite,
                SavedMutationUpdatePhase.CONFIRMED
            )
        } catch (e: Exception) {
            _tweetState.value = originalTweet
            updateAppUser(
                originalTweet,
                isFavorite,
                SavedMutationUpdatePhase.ROLLBACK
            )
            val context = notificationContextRef?.get()
            if (context != null) {
                Toast.makeText(
                    context,
                    "Failed to update favorite",
                    Toast.LENGTH_SHORT
                ).show()
            }
            Timber.tag("toggleFavorite").e(e, "Failed to update favorite ${originalTweet.mid}")
        }
    }

    /**
     * Update bookmark count and icon right away for better user experience.
     * */
    suspend fun toggleBookmark(
        updateAppUser: (Tweet, Boolean, SavedMutationUpdatePhase) -> Unit
    ) {
        val originalTweet = tweetState.value.copy(
            favorites = tweetState.value.favorites?.toMutableList()
        )
        val hasBookmarked = tweetState.value.isBookmarked
        originalTweet.isBookmarked = hasBookmarked
        originalTweet.isFavorite = tweetState.value.isFavorite
        val desiredBookmark = !hasBookmarked
        // The server's reply carries no tweet, so the count moves here.
        val optimisticTweet = originalTweet.copy(
            favorites = originalTweet.favorites?.toMutableList(),
            bookmarkCount = maxOf(0, originalTweet.bookmarkCount + if (desiredBookmark) 1 else -1),
        )
        optimisticTweet.isBookmarked = desiredBookmark
        optimisticTweet.bookmarkOverride = desiredBookmark
        _tweetState.value = optimisticTweet
        updateAppUser(
            optimisticTweet,
            desiredBookmark,
            SavedMutationUpdatePhase.OPTIMISTIC
        )

        try {
            val updatedTweet = HproseInstance.toggleBookmark(optimisticTweet, desiredBookmark)
                ?: throw Exception("Bookmark mutation failed")
            _tweetState.value = updatedTweet
            updateAppUser(
                updatedTweet,
                desiredBookmark,
                SavedMutationUpdatePhase.CONFIRMED
            )
        } catch (e: Exception) {
            _tweetState.value = originalTweet
            updateAppUser(
                originalTweet,
                hasBookmarked,
                SavedMutationUpdatePhase.ROLLBACK
            )
            val context = notificationContextRef?.get()
            if (context != null) {
                Toast.makeText(
                    context,
                    "Failed to update bookmark",
                    Toast.LENGTH_SHORT
                ).show()
            }
            Timber.tag("toggleBookmark").e(e, "Failed to update bookmark ${originalTweet.mid}")
        }
    }

    suspend fun retweetTweet(commentParent: Tweet? = null) {
        HproseInstance.retweet(
            tweetState.value,
            commentParent = commentParent,
            knownParentId = tweet.parentTweetId.takeIf { storageAuthorId != null },
            knownParentAuthorId = storageAuthorId
        )
    }

    private var notificationContextRef: WeakReference<Context>? = null

    /**
     * Set the context for showing toast messages in notifications
     */
    fun setNotificationContext(context: Context) {
        notificationContextRef = WeakReference(context)
    }

    /**
     * Listen to tweet notifications and update the tweet detail accordingly
     */
    fun startListeningToNotifications(context: Context? = null) {
        if (context != null) {
            notificationContextRef = WeakReference(context)
        }
        viewModelScope.launch {
            try {
                Timber.tag("TweetViewModel")
                    .d("Starting notification listener for tweet ${tweetState.value.mid}")
                TweetNotificationCenter.events.collect { event ->
                    when (event) {
                        is TweetEvent.CommentUploaded -> {
                            // Only handle if this is the parent tweet for the comment
                            if (event.parentTweet.mid == tweetState.value.mid) {
                                Timber.tag("TweetViewModel")
                                    .d("CommentUploaded event received for tweet ${tweetState.value.mid}, comment ${event.comment.mid}, author ${event.comment.authorId}, current user ${appUser.mid}")

                                // Update the tweet state with new comment count
                                applyFetchedTweet(event.parentTweet)

                                // Add the new comment to the comments list
                                _comments.update { currentComments ->
                                    (listOf(event.comment) + currentComments)
                                        .distinctBy { it.mid }
                                        .sortedByDescending { it.timestamp }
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
                            Timber.tag("TweetViewModel").e("Comment upload failed: ${event.error}")
                        }

                        is TweetEvent.CommentSynced -> {
                            if (event.parentTweetId == tweetState.value.mid) {
                                _comments.update { currentComments ->
                                    (listOf(event.comment) + currentComments)
                                        .distinctBy { it.mid }
                                        .sortedByDescending { it.timestamp }
                                }
                            }
                        }

                        is TweetEvent.CommentDeleted -> {
                            // Only handle if this is the parent tweet for the comment
                            if (event.parentTweetId == tweetState.value.mid) {
                                // Remove the comment from the comments list
                                var removedHere = false
                                _comments.update { currentComments ->
                                    currentComments.filterNot { it.mid == event.commentId }
                                        .also { removedHere = it.size != currentComments.size }
                                }

                                // The screen that deleted the comment already removed it and
                                // lowered the count in deleteComment; lowering it again here
                                // would count the deletion twice.
                                if (removedHere) {
                                    _tweetState.value = tweetState.value.copy(
                                        commentCount = max(0, tweetState.value.commentCount - 1)
                                    )
                                }
                            }
                        }

                        is TweetEvent.TweetUpdated -> {
                            // Update tweet if this is the same tweet
                            if (event.tweet.mid == tweetState.value.mid) {
                                applyFetchedTweet(event.tweet)
                            }
                        }

                        is TweetEvent.TweetDeleted -> {
                            // Check if this ViewModel's tweet was deleted
                            if (event.tweetId == tweetState.value.mid) {
                                Timber.tag("TweetViewModel")
                                    .d("This tweet (${tweetState.value.mid}) was deleted, marking as unavailable")
                                // Mark tweet as deleted/unavailable by setting a flag
                                // TweetDetailScreen should observe this and navigate away
                                _tweetDeleted.value = true
                            }
                        }

                        is TweetEvent.TweetRestored -> {
                            // Check if this ViewModel's tweet was restored after failed deletion
                            if (event.tweet.mid == tweetState.value.mid) {
                                Timber.tag("TweetViewModel")
                                    .d("This tweet (${tweetState.value.mid}) was restored, clearing deleted flag")
                                // Clear deleted flag and update tweet state
                                _tweetDeleted.value = false
                                applyFetchedTweet(event.tweet)
                            }
                        }

                        else -> {
                            // Handle other events if needed
                        }
                    }
                }
            } catch (e: CancellationException) {
                // This is expected when the ViewModel is destroyed
                Timber.tag("TweetViewModel").d("Notification listener cancelled: ${e.message}")
            } catch (e: Exception) {
                Timber.tag("TweetViewModel").e(e, "Error in notification listener: ${e.message}")
            }
        }
    }
}
