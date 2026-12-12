package us.fireshare.tweet.widget

import us.fireshare.tweet.R
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.datamodel.TweetCacheManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap

enum class PreloadDirection {
    UP, DOWN, NONE
}

/**
 * Unified VideoManager handles all video-related functionality:
 * - ExoPlayer instance management and lifecycle
 * - Visibility-based loading control (stop videos scrolled past)
 * - Smart preloading based on scroll position
 * - Memory leak prevention (not aggressive cleanup)
 * - Full-screen video support
 * - Disk caching for video segments
 * 
 * Memory Management Philosophy:
 * - Focus on preventing leaks rather than limiting player count
 * - Allow many concurrent players (20+) as long as no leaks exist
 * - Only cleanup truly inactive players (not referenced by any Composable)
 * - Proper resource cleanup in releasePlayer() to prevent surface/buffer leaks
 */
@OptIn(UnstableApi::class)
object VideoManager {

    // ===== COROUTINE SCOPE =====
    // Coroutine scope for video loading that can be cancelled when needed
    private val videoLoadingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ===== PLAYER MANAGEMENT =====
    // Thread-safe map to store ExoPlayer instances by video mid
    private val videoPlayers = ConcurrentHashMap<MimeiId, ExoPlayer>()

    // Compose-observable generation counter: incremented whenever a player is force-recreated.
    // VideoPreview uses this as a remember() key so it picks up the new player instance.
    val playerGenerations = mutableStateMapOf<MimeiId, Int>()
    val preloadGenerations = mutableStateMapOf<MimeiId, Int>()

    // Track which videos are currently being used
    private val activeVideos = ConcurrentHashMap<MimeiId, Int>()
    private val coordinatorPrimaryVideos = mutableSetOf<MimeiId>()
    private val coordinatorRetainedVideosByOwner = mutableMapOf<Int, Set<MimeiId>>()
    
    // ===== MEMORY MANAGEMENT =====
    // Cache access synchronization to prevent concurrent access issues
    private val cacheLock = Any()

    // ===== VISIBILITY TRACKING =====
    // Track which videos are currently visible (user is viewing them)
    private val visibleVideos = mutableSetOf<MimeiId>()
    private val visibleVideoCounts = ConcurrentHashMap<MimeiId, Int>()

    // Track which videos are being preloaded
    private val preloadingVideos = mutableSetOf<MimeiId>()

    // ===== FULL-SCREEN MANAGEMENT =====
    private var fullScreenPlayer: ExoPlayer? = null
    private var currentVideoUrl: String? = null
    private var autoReplayListener: Player.Listener? = null
    private var hlsFallbackListener: HLSFallbackListener? = null
    private var currentFullScreenVideoMid: MimeiId? = null
    private val fullScreenProtectedVideos = mutableSetOf<MimeiId>()
    private val imageFullScreenLock = Any()
    private var imageFullScreenDepth = 0
    
    // ===== HLS FALLBACK LISTENER TRACKING =====
    // Track HLS fallback listeners per player to allow proper cleanup
    private val hlsFallbackListeners = ConcurrentHashMap<ExoPlayer, HLSFallbackListener>()

    // ===== CACHE MANAGEMENT =====
    private var videoCache: SimpleCache? = null
    private const val CACHE_SIZE_BYTES = 10L * 1024 * 1024 * 1024 // 10 GB, matching iOS
    private const val VIDEO_CACHE_DIR = "video_cache"

    // ===== SEQUENTIAL PLAYBACK =====
    private val videoPlaylist = mutableListOf<MimeiId>()
    private var currentPlaylistIndex = -1
    private var isSequentialPlaybackEnabled = false

    // ===== PRELOAD MANAGEMENT =====
    private val preloadedVideos = mutableSetOf<MimeiId>()
    private val preloadQueue = mutableListOf<MimeiId>()
    private val currentDirectionalPreloadVideos = mutableSetOf<MimeiId>()
    private val playerAccessTimestamps = ConcurrentHashMap<MimeiId, Long>()
    private val inactiveSinceTimestamps = ConcurrentHashMap<MimeiId, Long>()

    // ===== CONFIGURATION =====
    private const val DIRECTIONAL_VIDEO_PRELOAD_COUNT = 2
    private const val DIRECTIONAL_VIDEO_PRELOAD_SCAN_TWEETS = 25
    private const val MAX_CONCURRENT_PRELOADS = 2
    private const val PRELOAD_MIN_BUFFER_MS = 3_000
    private const val PRELOAD_MAX_BUFFER_MS = 12_000
    private const val PRELOAD_BUFFER_FOR_PLAYBACK_MS = 500
    private const val PRELOAD_BUFFER_FOR_REBUFFER_MS = 1_000
    private const val MAX_WARM_PRELOADED_PLAYERS = 1
    private const val MAX_FEED_PLAYER_CACHE_SIZE = 6
    private const val MEMORY_PRESSURE_PLAYER_CACHE_SIZE = 2
    private const val MAX_POSTER_BITMAPS = 24
    private const val MIN_FREE_HEAP_FOR_WARM_PRELOAD_BYTES = 64L * 1024L * 1024L
    private const val INACTIVE_PLAYER_RELEASE_GRACE_MS = 1_500L
    private const val DEBUG_SNAPSHOT_MIN_INTERVAL_MS = 2_000L

    // ===== MEMORY MONITORING =====
    // Removed custom memory monitoring - now relies on system warnings only

    // Concurrency control for preloading to avoid main-thread contention
    private val preloadSemaphore: Semaphore = Semaphore(MAX_CONCURRENT_PRELOADS)

    // Track active preload jobs by video mid for cancellation
    private val preloadJobs = ConcurrentHashMap<MimeiId, Job>()
    private val posterJobs = ConcurrentHashMap<MimeiId, Job>()
    private var inactiveCleanupJob: Job? = null
    private var playerCacheLimitJob: Job? = null
    private var lastDebugSnapshotAtMs: Long = 0L
    val posterBitmaps = mutableStateMapOf<MimeiId, Bitmap>()
    private val posterAccessTimestamps = ConcurrentHashMap<MimeiId, Long>()

    // Saved playback positions so videos resume from where they were left
    // (populated in releasePlayer before the ExoPlayer is destroyed)
    private val savedPositions = ConcurrentHashMap<MimeiId, Long>()

    // ===== CACHE MANAGEMENT =====

    /**
     * Get the shared video cache for both progressive and HLS videos
     */
    fun getCache(context: Context): Cache {
        synchronized(cacheLock) {
            if (videoCache == null) {
                val cacheDir = File(context.cacheDir, VIDEO_CACHE_DIR)
                val appContext = context.applicationContext
                val evictor = SavedMediaCacheEvictor(CACHE_SIZE_BYTES) {
                    TweetCacheManager.permanentMediaIds(appContext)
                }
                val databaseProvider = StandaloneDatabaseProvider(context)
                videoCache = SimpleCache(cacheDir, evictor, databaseProvider)
            }
            return videoCache ?: throw IllegalStateException("Video cache was not initialized")
        }
    }

    /** Expire whole videos by their most recently read span, preserving every HLS key. */
    internal fun cleanupDiskCache(context: Context, permanent: Set<MimeiId>) {
        val cache = getCache(context)
        val cutoff = System.currentTimeMillis() - TweetCacheManager.MEDIA_CACHE_RETENTION_TIME
        synchronized(cache) {
            val videos = cache.keys.groupBy { it.substringBefore('/') }
                .mapNotNull { (mid, keys) ->
                    val lastUsed = keys.flatMap { cache.getCachedSpans(it) }
                        .maxOfOrNull { it.lastTouchTimestamp } ?: return@mapNotNull null
                    Triple(mid, keys, lastUsed)
                }.sortedBy { it.third }
            var totalBytes = cache.cacheSpace
            for ((mid, keys, lastUsed) in videos) {
                if (mid !in permanent && (lastUsed < cutoff || totalBytes > CACHE_SIZE_BYTES)) {
                    keys.forEach { cache.removeResource(it) }
                    totalBytes = cache.cacheSpace
                }
            }
        }
    }

    /**
     * Clear video cache
     */
    fun clearVideoCache(context: Context) {
        synchronized(cacheLock) {
            try {
                val cache = getCache(context)
                cache.release()
                videoCache = null

                val videoCacheDir = File(context.cacheDir, VIDEO_CACHE_DIR)
                if (videoCacheDir.exists()) {
                    videoCacheDir.deleteRecursively()
                }

                MediaLog.d { "VideoManager - Video cache cleared" }
            } catch (e: Exception) {
                Timber.e("VideoManager - Error clearing video cache. ${e.message}")
            }
        }
    }

    /**
     * Get cache statistics
     */
    fun getCacheStats(context: Context): String {
        val cache = getCache(context)
        val cacheSize = cache.cacheSpace
        val maxCacheSize = CACHE_SIZE_BYTES
        val usedPercentage = (cacheSize * 100 / maxCacheSize).toInt()

        return "${cacheSize / (1024 * 1024)}MB / ${maxCacheSize / (1024 * 1024)}MB ($usedPercentage%)"
    }

    /**
     * Cache a local video file from Uri directly by mid
     * This is used when sending a video - cache it immediately without downloading
     * 
     * @param context Android context
     * @param mid The media ID to cache under
     * @param uri The local file Uri
     */
    suspend fun cacheLocalVideoFile(context: Context, mid: MimeiId, uri: Uri) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                // Create a cache directory specific to this video
                val videoCacheDir = File(context.cacheDir, "$VIDEO_CACHE_DIR/$mid")
                if (!videoCacheDir.exists()) {
                    videoCacheDir.mkdirs()
                }
                
                // Copy the local video file to our cache directory
                val cachedFile = File(videoCacheDir, "local_video.mp4")
                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    cachedFile.outputStream().use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
                
                MediaLog.d { "VideoManager - Cached local video file for mid: $mid" }
            } catch (e: Exception) {
                Timber.e("VideoManager - Error caching local video file: ${e.message}")
            }
        }
    }

    /**
     * Check if a local video file is cached
     * 
     * @param context Android context
     * @param mid The media ID
     * @return The cached file if it exists, null otherwise
     */
    fun getCachedLocalVideoFile(context: Context, mid: MimeiId): File? {
        val videoCacheDir = File(context.cacheDir, "$VIDEO_CACHE_DIR/$mid")
        val cachedFile = File(videoCacheDir, "local_video.mp4")
        return if (cachedFile.exists()) cachedFile else null
    }

    fun logDebugSnapshot(reason: String) {
        logVideoDebugSnapshot(reason, force = true)
    }

    private fun logVideoDebugSnapshot(reason: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDebugSnapshotAtMs < DEBUG_SNAPSHOT_MIN_INTERVAL_MS) return
        lastDebugSnapshotAtMs = now

        val runtime = Runtime.getRuntime()
        val usedHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val maxHeapMb = runtime.maxMemory() / (1024L * 1024L)
        val directionalCount = synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.size
        }
        val protectedFullscreenCount = synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.size
        }
        val hiddenWarmPreloads = preloadedVideos.count { isHiddenWarmPreload(it) }
        val foregroundPlayers = videoPlayers.keys.count { videoMid ->
            activeVideos.containsKey(videoMid) || visibleVideos.contains(videoMid)
        }

        MediaLog.d("VideoMemory") {
            "reason=$reason players=${videoPlayers.size} foregroundPlayers=$foregroundPlayers " +
                "active=${activeVideos.size} visible=${visibleVideos.size} " +
                "preloaded=${preloadedVideos.size} hiddenWarmPreloads=$hiddenWarmPreloads " +
                "preloadJobs=${preloadJobs.size} preloading=${preloadingVideos.size} queue=${preloadQueue.size} " +
                "directional=$directionalCount fullscreen=${currentFullScreenVideoMid != null} " +
                "fullscreenProtected=$protectedFullscreenCount dedicatedFullscreen=${fullScreenPlayer != null} " +
                "posters=${posterBitmaps.size} heap=${usedHeapMb}/${maxHeapMb}MB"
        }
    }

    // ===== VISIBILITY-BASED LOADING CONTROL =====

    /**
     * Mark a video as visible (user is currently viewing it)
     * This allows the video to continue loading and playing
     */
    fun markVideoVisible(videoMid: MimeiId) {
        visibleVideoCounts[videoMid] = visibleVideoCounts.getOrDefault(videoMid, 0) + 1
        visibleVideos.add(videoMid)
        preloadedVideos.remove(videoMid)
        inactiveSinceTimestamps.remove(videoMid)
        touchPlayer(videoMid)
        MediaLog.d("VideoLoading") {
            "Manager visible key=$videoMid visibleCount=${visibleVideoCounts[videoMid]} " +
                "activeCount=${activeVideos.getOrDefault(videoMid, 0)} players=${videoPlayers.size}"
        }
        logVideoDebugSnapshot("visible")
    }

    /**
     * Mark a video as not visible (user has scrolled past it)
     * This stops loading the video to save resources, but only if no other
     * composable is actively using the same player (e.g., DetailView sharing
     * the same ExoPlayer while the feed item is being disposed).
     */
    fun markVideoNotVisible(videoMid: MimeiId) {
        val currentVisibleCount = visibleVideoCounts.getOrDefault(videoMid, 0)
        val newVisibleCount = (currentVisibleCount - 1).coerceAtLeast(0)
        if (newVisibleCount == 0) {
            visibleVideoCounts.remove(videoMid)
            visibleVideos.remove(videoMid)
        } else {
            visibleVideoCounts[videoMid] = newVisibleCount
        }

        // Don't stop the video if it's currently in full-screen mode
        // or if another composable is still actively using this player
        val stillVisible = visibleVideoCounts.getOrDefault(videoMid, 0) > 0
        val stillActive = activeVideos.getOrDefault(videoMid, 0) > 0
        val retainedByPlaybackOwner = isPlaybackOwnerProtected(videoMid)
        MediaLog.d("VideoLoading") {
            "Manager not-visible key=$videoMid visibleCount=${visibleVideoCounts.getOrDefault(videoMid, 0)} " +
                "activeCount=${activeVideos.getOrDefault(videoMid, 0)} retained=$retainedByPlaybackOwner " +
                "fullscreen=${isVideoInFullScreen(videoMid)}"
        }
        if (!isVideoInFullScreen(videoMid) && !stillVisible && !stillActive && !retainedByPlaybackOwner) {
            cancelPreload(videoMid)
            stopHiddenInactivePlayer(videoMid, reason = "not visible")
            enforcePlayerCacheLimitDeferred()
        } else if (!stillVisible && !stillActive && retainedByPlaybackOwner) {
            MediaLog.d("VideoManager") { "Preserving coordinator-owned player while view is detached: $videoMid" }
        }
        logVideoDebugSnapshot("not-visible")
    }

    /**
     * Check if a video is currently visible
     */
    fun isVideoVisible(videoMid: MimeiId): Boolean = visibleVideos.contains(videoMid)

    // ===== SMART PRELOADING =====

    /**
     * Preload videos from upcoming tweets based on current scroll position
     * Only preloads videos that are not already cached and not currently visible
     */
    fun preloadUpcomingVideos(
        context: Context,
        currentTweetIndex: Int,
        tweets: List<us.fireshare.tweet.datamodel.Tweet>,
        baseUrl: String
    ) {
        updateDirectionalVideoPreloads(
            context = context,
            visibleTweetIndexes = setOf(currentTweetIndex),
            direction = PreloadDirection.DOWN,
            tweets = tweets,
            startPreloading = true,
            fallbackBaseUrl = baseUrl
        )
    }

    fun updateDirectionalVideoPreloads(
        context: Context,
        visibleTweetIndexes: Set<Int>,
        direction: PreloadDirection,
        tweets: List<Tweet>,
        startPreloading: Boolean,
        fallbackBaseUrl: String = "",
        feedContext: String = ""
    ) {
        val preloadCount = directionalPreloadCountForFeed(feedContext)
        val loadVisibleVideos = collectVideosAtIndexes(
            tweetIndexes = visibleTweetIndexes,
            tweets = tweets,
            fallbackBaseUrl = fallbackBaseUrl
        )
        val visibleMediaIds = loadVisibleVideos.map { it.mid }.toSet()

        if (!startPreloading || direction == PreloadDirection.NONE) {
            synchronized(currentDirectionalPreloadVideos) {
                currentDirectionalPreloadVideos.clear()
                currentDirectionalPreloadVideos.addAll(visibleMediaIds)
            }
            cancelStaleVideoPreloads()
            return
        }

        val directionalVideos = collectDirectionalVideos(
            visibleTweetIndexes = visibleTweetIndexes,
            direction = direction,
            tweets = tweets,
            maxVideos = preloadCount
        )
        val preloadTargets = directionalVideos
            .distinctBy { it.mid }
            .take(preloadCount)
        val protectedIds = (preloadTargets.map { it.mid } + visibleMediaIds).toSet()

        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.clear()
            currentDirectionalPreloadVideos.addAll(protectedIds)
        }

        cancelStaleVideoPreloads()

        cleanupInactivePlayersDeferred()
        enforcePlayerCacheLimitDeferred()

        loadVisibleVideos.forEach { video ->
            if (videoPlayers.containsKey(video.mid)) {
                ensureVideoPoster(context, video.mid, video.url, video.type, null)
            }
        }

        preloadTargets.forEach { video ->
            if (!isVideoPreloaded(video.mid) &&
                !isVideoVisible(video.mid) &&
                !preloadingVideos.contains(video.mid)
            ) {
                val mediaUrl = if (video.url.isNotBlank()) {
                    video.url
                } else {
                    us.fireshare.tweet.HproseInstance.getMediaUrl(
                        video.mid,
                        video.baseUrl.ifBlank { fallbackBaseUrl }
                    ) ?: return@forEach
                }
                preloadVideo(context, video.mid, mediaUrl, video.type, warmPlayer = true)
            } else if (videoPlayers.containsKey(video.mid)) {
                ensureVideoPoster(context, video.mid, video.url, video.type, null)
            }
        }
    }

    private fun directionalPreloadCountForFeed(@Suppress("UNUSED_PARAMETER") feedContext: String): Int {
        return DIRECTIONAL_VIDEO_PRELOAD_COUNT
    }

    private data class DirectionalVideo(
        val mid: MimeiId,
        val type: MediaType,
        val baseUrl: String,
        val url: String
    )

    private fun collectVideosAtIndexes(
        tweetIndexes: Set<Int>,
        tweets: List<Tweet>,
        fallbackBaseUrl: String
    ): List<DirectionalVideo> {
        if (tweets.isEmpty() || tweetIndexes.isEmpty()) return emptyList()

        val seen = mutableSetOf<MimeiId>()
        val result = mutableListOf<DirectionalVideo>()
        tweetIndexes.sorted().forEach { index ->
            val tweet = tweets.getOrNull(index) ?: return@forEach
            val baseUrl = tweet.author?.baseUrl.orEmpty()
            tweet.attachments.orEmpty().forEach { attachment ->
                if (attachment.type != MediaType.Video && attachment.type != MediaType.HLS_VIDEO) return@forEach
                if (!seen.add(attachment.mid)) return@forEach
                val url = if (!attachment.url.isNullOrBlank()) {
                    attachment.url!!
                } else {
                    us.fireshare.tweet.HproseInstance.getMediaUrl(
                        attachment.mid,
                        baseUrl.ifBlank { fallbackBaseUrl }
                    ) ?: return@forEach
                }
                result.add(DirectionalVideo(attachment.mid, attachment.type, baseUrl, url))
            }
        }
        return result
    }

    private fun collectDirectionalVideos(
        visibleTweetIndexes: Set<Int>,
        direction: PreloadDirection,
        tweets: List<Tweet>,
        maxVideos: Int
    ): List<DirectionalVideo> {
        if (tweets.isEmpty() || visibleTweetIndexes.isEmpty() || direction == PreloadDirection.NONE) {
            return emptyList()
        }

        val anchor = when (direction) {
            PreloadDirection.UP -> visibleTweetIndexes.minOrNull() ?: return emptyList()
            PreloadDirection.DOWN -> visibleTweetIndexes.maxOrNull() ?: return emptyList()
            PreloadDirection.NONE -> return emptyList()
        }.coerceIn(0, tweets.lastIndex)

        val indices: Iterable<Int> = when (direction) {
            PreloadDirection.UP -> (anchor - 1 downTo 0).asIterable()
            PreloadDirection.DOWN -> (anchor + 1 until tweets.size).asIterable()
            PreloadDirection.NONE -> emptyList()
        }

        val seen = mutableSetOf<MimeiId>()
        val result = mutableListOf<DirectionalVideo>()
        var tweetsVisited = 0
        for (index in indices) {
            val tweet = tweets.getOrNull(index) ?: continue
            tweetsVisited++
            val baseUrl = tweet.author?.baseUrl.orEmpty()
            val attachments = tweet.attachments.orEmpty()
            for (attachment in attachments) {
                if (attachment.type != MediaType.Video && attachment.type != MediaType.HLS_VIDEO) continue
                if (!seen.add(attachment.mid)) continue
                val url = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, baseUrl) ?: continue
                result.add(DirectionalVideo(attachment.mid, attachment.type, baseUrl, url))
                if (result.size >= maxVideos) return result
            }
            if (tweetsVisited >= DIRECTIONAL_VIDEO_PRELOAD_SCAN_TWEETS) break
        }
        return result
    }

    private fun cancelStaleVideoPreloads() {
        val protectedPreloads = synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.toSet()
        }

        preloadJobs.keys
            .filterNot { isVideoCancellationProtected(it, protectedPreloads) }
            .forEach { cancelPreload(it) }

        val stalePreloadedPlayers = videoPlayers.keys.filter { videoMid ->
            preloadedVideos.contains(videoMid) &&
                !isVideoCancellationProtected(videoMid, protectedPreloads)
        }

        stalePreloadedPlayers.forEach { videoMid ->
            releasePlayer(videoMid)
        }
    }

    private fun isVideoCancellationProtected(
        videoMid: MimeiId,
        directionalPreloads: Set<MimeiId>
    ): Boolean {
        if (hasActiveAppearanceForMedia(videoMid)) return true
        if (hasVisibleAppearanceForMedia(videoMid)) return true
        if (isCoordinatorRetainedVideo(videoMid)) return true
        if (directionalPreloads.contains(videoMid)) return true
        if (isVideoProtectedForFullScreen(videoMid)) return true
        if (currentFullScreenVideoMid == videoMid) return true
        val player = videoPlayers[videoMid]
        return player?.isPlaying == true || player?.playWhenReady == true
    }

    private fun isCurrentDirectionalPreload(videoMid: MimeiId): Boolean {
        return synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.contains(videoMid)
        }
    }

    private fun touchPlayer(videoMid: MimeiId) {
        playerAccessTimestamps[videoMid] = System.currentTimeMillis()
    }

    private fun keyMatchesMedia(playerKey: MimeiId, mediaMid: MimeiId): Boolean {
        return playerKey == mediaMid || playerKey.endsWith("_$mediaMid")
    }

    private fun keysReferToSameMedia(firstKey: MimeiId, secondKey: MimeiId): Boolean {
        return keyMatchesMedia(firstKey, secondKey) || keyMatchesMedia(secondKey, firstKey)
    }

    private fun hasActiveAppearanceForMedia(mediaMid: MimeiId): Boolean {
        return activeVideos.keys.any { keysReferToSameMedia(it, mediaMid) }
    }

    private fun hasVisibleAppearanceForMedia(mediaMid: MimeiId): Boolean {
        return visibleVideos.any { keysReferToSameMedia(it, mediaMid) }
    }

    private fun hasPlayerForMedia(mediaMid: MimeiId): Boolean {
        return videoPlayers.keys.any { keyMatchesMedia(it, mediaMid) }
    }

    private fun hasPreloadForMedia(mediaMid: MimeiId): Boolean {
        return preloadedVideos.any { keyMatchesMedia(it, mediaMid) }
    }

    private fun isRecentlyInactive(videoMid: MimeiId): Boolean {
        val inactiveSince = inactiveSinceTimestamps[videoMid] ?: return false
        return System.currentTimeMillis() - inactiveSince < INACTIVE_PLAYER_RELEASE_GRACE_MS
    }

    private fun isPlayerReleaseProtected(
        videoMid: MimeiId,
        protectDirectionalPreloads: Boolean = true,
        protectRecentlyInactive: Boolean = true
    ): Boolean {
        if (activeVideos.containsKey(videoMid)) return true
        if (visibleVideos.contains(videoMid)) return true
        if (coordinatorPrimaryVideos.contains(videoMid)) return true
        if (isCoordinatorRetainedVideo(videoMid)) return true
        if (protectDirectionalPreloads && isCurrentDirectionalPreload(videoMid)) return true
        if (protectRecentlyInactive && isRecentlyInactive(videoMid)) return true
        if (isVideoInFullScreen(videoMid)) return true
        if (isVideoProtectedForFullScreen(videoMid)) return true
        val player = videoPlayers[videoMid]
        return player?.isPlaying == true || player?.playWhenReady == true
    }

    fun markCoordinatorPrimaryVideo(videoMid: MimeiId) {
        coordinatorPrimaryVideos.add(videoMid)
        inactiveSinceTimestamps.remove(videoMid)
        touchPlayer(videoMid)
    }

    fun clearCoordinatorPrimaryVideo(videoMid: MimeiId) {
        coordinatorPrimaryVideos.remove(videoMid)
    }

    fun clearCoordinatorPrimaryVideos() {
        coordinatorPrimaryVideos.clear()
    }

    fun setCoordinatorRetainedVideos(ownerKey: Int, videoMids: Set<MimeiId>) {
        if (videoMids.isEmpty()) {
            coordinatorRetainedVideosByOwner.remove(ownerKey)
        } else {
            coordinatorRetainedVideosByOwner[ownerKey] = videoMids
            videoMids.forEach { videoMid ->
                inactiveSinceTimestamps.remove(videoMid)
                touchPlayer(videoMid)
            }
        }
    }

    fun clearCoordinatorRetainedVideos(ownerKey: Int) {
        coordinatorRetainedVideosByOwner.remove(ownerKey)
    }

    private fun isCoordinatorRetainedVideo(videoMid: MimeiId): Boolean {
        return coordinatorRetainedVideosByOwner.values.any { videoMid in it }
    }

    private fun isPlaybackOwnerProtected(videoMid: MimeiId): Boolean {
        return coordinatorPrimaryVideos.contains(videoMid) ||
            isCoordinatorRetainedVideo(videoMid) ||
            isVideoProtectedForFullScreen(videoMid)
    }

    private fun stopHiddenInactivePlayer(videoMid: MimeiId, reason: String) {
        if (isPlayerReleaseProtected(videoMid, protectRecentlyInactive = false)) return
        val player = videoPlayers[videoMid] ?: return
        try {
            val pos = player.currentPosition
            val dur = player.duration
            if (pos > 0) {
                savedPositions[videoMid] = if (dur > 0 && pos.toFloat() / dur > 0.9f) 0L else pos
            }
            player.clearVideoSurface()
            player.stop()
        } catch (e: Exception) {
            Timber.e("VideoManager - Error stopping hidden inactive player: $e")
        }
        MediaLog.d("VideoLoading") {
            "Manager stopped hidden inactive player key=$videoMid reason=$reason"
        }
    }

    private fun clearCoordinatorTrackingForVideo(videoMid: MimeiId) {
        coordinatorPrimaryVideos.remove(videoMid)
        coordinatorRetainedVideosByOwner.keys.toList().forEach { ownerKey ->
            coordinatorRetainedVideosByOwner[ownerKey] =
                coordinatorRetainedVideosByOwner[ownerKey].orEmpty() - videoMid
            if (coordinatorRetainedVideosByOwner[ownerKey].isNullOrEmpty()) {
                coordinatorRetainedVideosByOwner.remove(ownerKey)
            }
        }
    }

    private fun enforcePlayerCacheLimit(reserveSlots: Int = 0) {
        val targetSize = if (isHeapTightForWarmPreload()) {
            MEMORY_PRESSURE_PLAYER_CACHE_SIZE
        } else {
            MAX_FEED_PLAYER_CACHE_SIZE
        }
        val allowedSize = (targetSize - reserveSlots).coerceAtLeast(0)
        if (videoPlayers.size <= allowedSize) return

        val releaseCount = videoPlayers.size - allowedSize
        val releaseCandidates = videoPlayers.keys
            .filterNot { isPlayerReleaseProtected(it) }
            .sortedBy { playerAccessTimestamps[it] ?: 0L }
            .take(releaseCount)

        if (releaseCandidates.isNotEmpty()) {
            MediaLog.d("VideoManager") {
                "🧹 CACHE LIMIT: Releasing ${releaseCandidates.size} players, size=${videoPlayers.size}, target=$allowedSize"
            }
            releaseCandidates.forEach { releasePlayer(it) }
        }
    }

    private fun enforcePlayerCacheLimitDeferred(reserveSlots: Int = 0) {
        playerCacheLimitJob?.cancel()
        playerCacheLimitJob = videoLoadingScope.launch {
            delay(1_500L)
            enforcePlayerCacheLimit(reserveSlots)
            playerCacheLimitJob = null
        }
    }

    private fun releasePlayersForMemoryPressure(releaseVisibleFeedPlayers: Boolean = false) {
        val releaseCandidates = videoPlayers.keys.toList()
            .filterNot { videoMid ->
                if (releaseVisibleFeedPlayers) {
                    isVideoInFullScreen(videoMid) || isVideoProtectedForFullScreen(videoMid)
                } else {
                    isPlayerReleaseProtected(
                        videoMid,
                        protectDirectionalPreloads = false,
                        protectRecentlyInactive = false
                    )
                }
            }
            .sortedBy { playerAccessTimestamps[it] ?: 0L }

        if (releaseCandidates.isNotEmpty()) {
            Timber.tag("VideoManager").w(
                "🧹 MEMORY PRESSURE: Releasing ${releaseCandidates.size} feed players"
            )
            releaseCandidates.forEach { releasePlayer(it) }
        }
    }

    /**
     * Stop preloading all videos
     */
    fun stopAllPreloading(releasePreloadedPlayers: Boolean = false) {
        // Cancel all active preload jobs
        preloadJobs.values.forEach { job ->
            try {
                job.cancel()
            } catch (_: Exception) { }
        }
        preloadJobs.clear()
        preloadingVideos.clear()
        preloadQueue.clear()
        if (releasePreloadedPlayers) {
            preloadedVideos
                .filter { isHiddenWarmPreload(it) }
                .toList()
                .forEach { releasePlayer(it) }
        }
        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.clear()
        }
        MediaLog.d("VideoLoading") {
            "Stopped all preloading releasePreloadedPlayers=$releasePreloadedPlayers players=${videoPlayers.size}"
        }
        logVideoDebugSnapshot("stop-preloading", force = true)
    }

    /**
     * Fullscreen is the user's active playback target. Drop background preload work and
     * release stale preloaded players so weak IPFS links are not shared with off-screen videos.
     */
    fun suspendFeedActivityForFullScreen(protecting: MimeiId) {
        markVideoInFullScreen(protecting)
        stopAllPreloading()

        val protectedForFullScreen = synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.toSet()
        } + protecting

        val stalePreloadedPlayers = videoPlayers.keys.filter { videoMid ->
            preloadedVideos.contains(videoMid) &&
                videoMid !in protectedForFullScreen &&
                activeVideos.getOrDefault(videoMid, 0) == 0
        }

        stalePreloadedPlayers.forEach { videoMid ->
            releasePlayer(videoMid)
        }

        videoPlayers.forEach { (videoMid, player) ->
            if (videoMid != protecting && videoMid !in protectedForFullScreen) {
                try {
                    player.playWhenReady = false
                    player.pause()
                } catch (e: Exception) {
                    Timber.tag("VideoManager").w("Error pausing feed player for fullscreen: ${e.message}")
                }
            }
        }

        MediaLog.d("VideoManager") {
            "Suspended feed activity for fullscreen $protecting; released ${stalePreloadedPlayers.size} preloaded players"
        }
    }

    fun suspendFeedActivityForImageFullScreen(imageMid: MimeiId) {
        synchronized(imageFullScreenLock) {
            imageFullScreenDepth++
        }
        stopAllPreloading()

        val stalePreloadedPlayers = videoPlayers.keys.filter { videoMid ->
            preloadedVideos.contains(videoMid) && activeVideos.getOrDefault(videoMid, 0) == 0
        }
        stalePreloadedPlayers.forEach { videoMid ->
            releasePlayer(videoMid)
        }

        videoPlayers.values.forEach { player ->
            try {
                player.playWhenReady = false
                player.pause()
            } catch (e: Exception) {
                Timber.tag("VideoManager").w("Error pausing feed player for image fullscreen: ${e.message}")
            }
        }

        MediaLog.d("VideoManager") {
            "Suspended feed video activity for image fullscreen $imageMid; released ${stalePreloadedPlayers.size} preloaded players"
        }
    }

    fun clearImageFullScreen(imageMid: MimeiId) {
        synchronized(imageFullScreenLock) {
            imageFullScreenDepth = (imageFullScreenDepth - 1).coerceAtLeast(0)
        }
        MediaLog.d("VideoManager") { "Cleared image fullscreen video suspension for $imageMid" }
    }

    fun isImageFullScreenActive(): Boolean {
        return synchronized(imageFullScreenLock) { imageFullScreenDepth > 0 }
    }

    // ===== PLAYER MANAGEMENT =====

    /**
     * Get or create an ExoPlayer instance for a video.
     *
     * @param resolvedHlsUrl Pre-resolved HLS URL from [HlsUrlResolver]; when non-null it is
     *   passed directly to [createExoPlayer], skipping the master/playlist guessing entirely.
     */
    fun getVideoPlayer(
        context: Context,
        videoMid: MimeiId,
        videoUrl: String,
        videoType: MediaType? = null,
        resolvedHlsUrl: String? = null,
        mediaMid: MimeiId = videoMid
    ): ExoPlayer {
        // The offline branch below caches a player with no media under this key. A feed that
        // is rebuilt while the network is down (e.g. resuming a long-stale app before the
        // connectivity callback fires, or after a trim released the real players) would
        // otherwise keep reusing that empty player once the network is back, and it can
        // never play. Replace it with a real one.
        if (us.fireshare.tweet.HproseInstance.isOnline.value &&
            videoPlayers[videoMid]?.mediaItemCount == 0
        ) {
            releasePlayer(videoMid)
        }

        adoptWarmPreloadForKey(videoMid, mediaMid)

        if (preloadQueue.remove(videoMid) || synchronized(currentDirectionalPreloadVideos) {
                currentDirectionalPreloadVideos.contains(videoMid)
            }
        ) {
            preloadedVideos.add(videoMid)
        }

        val isReusing = videoPlayers.containsKey(videoMid)
        MediaLog.d("VideoLoading") {
            "Manager getPlayer key=$videoMid mediaMid=$mediaMid type=$videoType reuse=$isReusing " +
                "resolvedHls=${resolvedHlsUrl?.substringAfterLast('/')} players=${videoPlayers.size}"
        }

        // When offline, only reuse existing players — don't create new ones that trigger network
        if (!us.fireshare.tweet.HproseInstance.isOnline.value && !isReusing) {
            MediaLog.d("VideoManager") { "Offline: creating placeholder player for $videoMid (no network fetch)" }
            val player = ExoPlayer.Builder(context).build()
            videoPlayers[videoMid] = player
            return player
        }

        return videoPlayers.getOrPut(videoMid) {
            try {
                if (isHeapTightForWarmPreload()) {
                    releasePlayersForMemoryPressure()
                }
                enforcePlayerCacheLimit(reserveSlots = 1)
                val player = createExoPlayer(
                    context,
                    videoUrl,
                    videoType ?: MediaType.Video,
                    resolvedHlsUrl = resolvedHlsUrl
                )
                MediaLog.d("VideoLoading") {
                    "Manager created player key=$videoMid state=${playerStateName(player.playbackState)} items=${player.mediaItemCount}"
                }
                player
            } catch (oom: OutOfMemoryError) {
                Timber.tag("VideoManager").e("Player creation OOM for $videoMid; releasing unprotected feed players and retrying once")
                releasePlayersForMemoryPressure()
                val player = createExoPlayer(
                    context,
                    videoUrl,
                    videoType ?: MediaType.Video,
                    resolvedHlsUrl = resolvedHlsUrl
                )
                MediaLog.d("VideoLoading") {
                    "Manager created player after OOM key=$videoMid state=${playerStateName(player.playbackState)}"
                }
                player
            } catch (e: Exception) {
                Timber.tag("VideoManager").e("Player creation failed: ${e.message}")
                videoPlayers.remove(videoMid)
                throw e
            }
        }.also { player ->
            touchPlayer(videoMid)
            if (!isReusing) {
                logVideoDebugSnapshot("player-created")
            }
            MediaLog.d("VideoLoading") {
                "Manager return player key=$videoMid reuse=$isReusing state=${playerStateName(player.playbackState)} " +
                    "playWhenReady=${player.playWhenReady} active=${activeVideos.getOrDefault(videoMid, 0)} " +
                    "visible=${visibleVideoCounts.getOrDefault(videoMid, 0)}"
            }
            // Pop saved position before resetPlayerState can overwrite with seekTo(0)
            val savedPos = savedPositions.remove(videoMid)
            if (isReusing) {
                resetPlayerState(videoMid, player)
            }
            if (savedPos != null && savedPos > 0 && player.playbackState == Player.STATE_READY) {
                try {
                    player.seekTo(savedPos)
                    MediaLog.d("VideoManager") { "Restored position ${savedPos}ms for $videoMid" }
                } catch (e: RuntimeException) {
                    Timber.tag("VideoManager").w(
                        "Skipped saved position restore for $videoMid at ${savedPos}ms: ${e.message}"
                    )
                }
            }
        }
    }

    private fun adoptWarmPreloadForKey(playerKey: MimeiId, mediaMid: MimeiId) {
        if (videoPlayers.containsKey(playerKey)) return
        val preloadKey = videoPlayers.keys.firstOrNull { existingKey ->
            existingKey != playerKey &&
                preloadedVideos.contains(existingKey) &&
                keyMatchesMedia(existingKey, mediaMid) &&
                !activeVideos.containsKey(existingKey) &&
                !visibleVideos.contains(existingKey) &&
                !isPlaybackOwnerProtected(existingKey)
        } ?: return

        val player = videoPlayers.remove(preloadKey) ?: return
        videoPlayers[playerKey] = player
        preloadedVideos.remove(preloadKey)
        playerAccessTimestamps.remove(preloadKey)
        preloadGenerations.remove(preloadKey)
        touchPlayer(playerKey)
        preloadGenerations[playerKey] = (preloadGenerations[playerKey] ?: 0) + 1

        MediaLog.d("VideoManager") {
            "Adopted warm player $preloadKey for appearance $playerKey"
        }
    }

    /**
     * Reset player state to ensure proper playback when reused
     */
    private fun resetPlayerState(videoMid: MimeiId, player: ExoPlayer) {
        try {
            when (player.playbackState) {
                Player.STATE_READY, Player.STATE_BUFFERING -> {
                    // Don't stop — just pause to preserve already-buffered data
                    player.playWhenReady = false
                }
                Player.STATE_IDLE -> {
                    player.playWhenReady = false
                    if (player.mediaItemCount > 0) {
                        player.prepare()
                    }
                }
                Player.STATE_ENDED -> {
                    player.playWhenReady = false
                    player.seekTo(0)
                }
            }
        } catch (e: Exception) {
            Timber.e("VideoManager - Error resetting player state: $e")
        }
    }

    /**
     * Mark a video as active (being used by a composable)
     */
    fun markVideoActive(videoMid: MimeiId) {
        val currentCount = activeVideos.getOrDefault(videoMid, 0)
        activeVideos[videoMid] = currentCount + 1
        preloadedVideos.remove(videoMid)
        inactiveSinceTimestamps.remove(videoMid)
        MediaLog.d("VideoLoading") {
            "Manager active key=$videoMid activeCount=${activeVideos[videoMid]} " +
                "visibleCount=${visibleVideoCounts.getOrDefault(videoMid, 0)} players=${videoPlayers.size}"
        }
    }

    /**
     * Mark a video as inactive (no longer being used by a composable)
     */
    fun markVideoInactive(videoMid: MimeiId) {
        val currentCount = activeVideos.getOrDefault(videoMid, 0)
        if (currentCount > 0) {
            val newCount = currentCount - 1
            if (newCount == 0) {
                activeVideos.remove(videoMid)
                inactiveSinceTimestamps[videoMid] = System.currentTimeMillis()
                stopHiddenInactivePlayer(videoMid, reason = "inactive")
            } else {
                activeVideos[videoMid] = newCount
            }
        }
        MediaLog.d("VideoLoading") {
            "Manager inactive key=$videoMid activeCount=${activeVideos.getOrDefault(videoMid, 0)} " +
                "visibleCount=${visibleVideoCounts.getOrDefault(videoMid, 0)} players=${videoPlayers.size}"
        }
        
        // Clean up inactive players periodically to prevent leaks
        // Only do this occasionally to avoid performance impact
        if (videoPlayers.size > 10 && videoPlayers.size % 5 == 0) {
            cleanupInactivePlayersDeferred()
        }
        enforcePlayerCacheLimitDeferred()
    }

    /**
     * Pause a specific video
     */
    fun pauseVideo(videoMid: MimeiId) {
        videoPlayers[videoMid]?.let { player ->
            player.playWhenReady = false
            player.pause()
        }
    }

    /**
     * Resume a specific video
     */
    fun resumeVideo(videoMid: MimeiId, shouldPlay: Boolean = true) {
        videoPlayers[videoMid]?.let { player ->
            player.playWhenReady = shouldPlay
        }
    }

    /**
     * Stop all video players to prevent network requests when offline.
     * Players are kept alive so they can resume when back online.
     */
    fun stopAllVideos() {
        MediaLog.d("VideoManager") { "Stopping all ${videoPlayers.size} video players (offline)" }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            videoPlayers.values.forEach { player ->
                try {
                    player.stop()
                } catch (e: Exception) {
                    Timber.tag("VideoManager").w("Error stopping player: ${e.message}")
                }
            }
            fullScreenPlayer?.stop()
        }
    }

    /**
     * Release all video players
     * Note: This method must be called on the main thread
     */
    fun releaseAllVideos() {
        MediaLog.d("VideoManager") { "🧹 RELEASING ALL VIDEOS: playerCount: ${videoPlayers.size}, activeCount: ${activeVideos.size}" }
        
        // Ensure we're on the main thread
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            Timber.tag("VideoManager").e("❌ WRONG THREAD: releaseAllVideos() called on wrong thread. Current: ${Thread.currentThread().name}, Expected: main")
            throw IllegalStateException("VideoManager.releaseAllVideos() must be called on the main thread")
        }

        videoPlayers.values.forEach { player ->
            try {
                removeHlsFallbackListener(player)
                player.clearVideoSurface()
                player.stop()
                player.clearMediaItems()
                player.release()
                MediaLog.d("VideoManager") { "✅ PLAYER RELEASED: Successfully released player" }
            } catch (e: Exception) {
                Timber.tag("VideoManager").e("❌ PLAYER RELEASE ERROR: $e")
            }
        }
        videoPlayers.clear()
        activeVideos.clear()
        visibleVideos.clear()
        visibleVideoCounts.clear()
        preloadedVideos.clear()
        playerAccessTimestamps.clear()
        inactiveSinceTimestamps.clear()
        preloadGenerations.clear()
        preloadJobs.values.forEach { it.cancel() }
        preloadJobs.clear()
        preloadingVideos.clear()
        preloadQueue.clear()
        posterJobs.values.forEach { it.cancel() }
        posterJobs.clear()
        clearHlsFallbackListeners()
        clearPosterBitmaps()
        savedPositions.clear()
        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.clear()
        }
        synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.clear()
        }
        MediaLog.d("VideoManager") { "✅ ALL VIDEOS RELEASED: Cleared all video collections" }
    }

    // ===== PRELOADING =====

    /**
     * Warm video metadata or a bounded hidden player in the background.
     *
     * By default this intentionally avoids creating an ExoPlayer because broad hidden-player
     * preloads can allocate MediaCodec instances. Tweet-list directional preloading opts into
     * [warmPlayer] for only the next small scroll-direction window, using reduced buffers.
     */
    fun preloadVideo(
        context: Context,
        videoMid: MimeiId,
        videoUrl: String,
        videoType: MediaType? = null,
        warmPlayer: Boolean = false
    ) {
        if (!us.fireshare.tweet.HproseInstance.isOnline.value) return
        // Don't preload if video is already visible
        if (isVideoVisible(videoMid) && !warmPlayer) {
            return
        }

        if (hasPlayerForMedia(videoMid) || hasPreloadForMedia(videoMid)) {
            return // Already cached or preloaded
        }

        if (!preloadQueue.contains(videoMid)) {
            preloadQueue.add(videoMid)

            val job = videoLoadingScope.launch {
                var semaphoreAcquired = false
                try {
                    if (us.fireshare.tweet.HproseInstance.isReliabilityBlacklistedMedia(videoMid)) {
                        MediaLog.d("preloadVideo") { "Skip blacklisted media preload: $videoMid" }
                        preloadQueue.remove(videoMid)
                        return@launch
                    }

                    preloadingVideos.add(videoMid)
                    preloadSemaphore.acquire()
                    semaphoreAcquired = true
                    if (!isActive) return@launch

                    val resolvedHlsUrl = if (videoType == MediaType.HLS_VIDEO) {
                        HlsUrlResolver.resolve(context, videoUrl)
                    } else null

                    if (warmPlayer && canCreateWarmPreload(videoMid)) {
                        val player = createExoPlayer(
                            context = context,
                            url = videoUrl,
                            mediaType = videoType ?: MediaType.Video,
                            resolvedHlsUrl = resolvedHlsUrl,
                            minBufferMs = PRELOAD_MIN_BUFFER_MS,
                            maxBufferMs = PRELOAD_MAX_BUFFER_MS,
                            bufferForPlaybackMs = PRELOAD_BUFFER_FOR_PLAYBACK_MS,
                            bufferForPlaybackAfterRebufferMs = PRELOAD_BUFFER_FOR_REBUFFER_MS
                        )
                        if (!isActive) {
                            try {
                                player.clearVideoSurface()
                                player.release()
                            } catch (_: Exception) { }
                            return@launch
                        }
                        player.playWhenReady = false
                        videoPlayers[videoMid] = player
                        touchPlayer(videoMid)
                        preloadedVideos.add(videoMid)
                        preloadGenerations[videoMid] = (preloadGenerations[videoMid] ?: 0) + 1
                        ensureVideoPoster(context, videoMid, videoUrl, videoType, resolvedHlsUrl)
                    }

                    preloadQueue.remove(videoMid)
                } catch (oom: OutOfMemoryError) {
                    preloadQueue.remove(videoMid)
                    Timber.tag("VideoManager").e("Warm video preload ran out of memory for $videoMid; releasing unprotected feed players")
                    releasePlayersForMemoryPressure()
                } catch (e: Exception) {
                    preloadQueue.remove(videoMid)
                    Timber.e("VideoManager - Failed to warm video preload: $videoMid, error: ${e.message}")
                } finally {
                    if (semaphoreAcquired) preloadSemaphore.release()
                    preloadingVideos.remove(videoMid)
                    preloadJobs.remove(videoMid)
                }
            }
            preloadJobs[videoMid] = job
        }
    }

    private fun canCreateWarmPreload(videoMid: MimeiId): Boolean {
        if (hasPlayerForMedia(videoMid)) return false
        if (hasForegroundPlaybackDemand()) return false
        if (isHeapTightForWarmPreload()) {
            releasePlayersForMemoryPressure()
            return false
        }
        enforcePlayerCacheLimit(reserveSlots = 1)
        if (hiddenWarmPreloadCount() < MAX_WARM_PRELOADED_PLAYERS) return true

        releaseOldestHiddenWarmPreload()
        return hiddenWarmPreloadCount() < MAX_WARM_PRELOADED_PLAYERS
    }

    /**
     * True when video has bandwidth to spare for work nobody is waiting on.
     *
     * False while an on-screen player is still filling its buffer, or while a preload
     * is running - the two cases where video is actively spending bandwidth.
     * Deliberately NOT "is a player present": a comfortably buffered player is playing
     * out of its buffer and downloading nothing, so presence would gate background work
     * off forever on a feed with autoplay.
     *
     * Reads ExoPlayer state, so call it on the main thread.
     */
    fun hasSpareBandwidth(): Boolean {
        if (preloadJobs.isNotEmpty() || preloadingVideos.isNotEmpty()) return false
        return videoPlayers.none { (videoMid, player) ->
            (hasActiveAppearanceForMedia(videoMid) ||
                hasVisibleAppearanceForMedia(videoMid) ||
                isCoordinatorRetainedVideo(videoMid)) &&
                player.playbackState == Player.STATE_BUFFERING
        }
    }

    /**
     * The idle media preload's video gate ([IdleMediaPreload]): no full-screen media, video
     * has spare bandwidth, and foreground players have the feed's minimum buffer ahead.
     * READY/playing alone only promises the startup buffer, not spare bandwidth. Fully
     * buffered short clips and tails need no additional headroom.
     *
     * Reads ExoPlayer state, so call it on the main thread.
     */
    fun canRunIdleMediaPreload(): Boolean {
        if (currentFullScreenVideoMid != null || isImageFullScreenActive()) return false
        if (!hasSpareBandwidth()) return false
        if (coordinatorPrimaryVideos.any { playerKey ->
                val player = videoPlayers[playerKey] ?: return@any false
                player.playWhenReady && !player.isPlaying &&
                    player.playerError == null && player.playbackState != Player.STATE_ENDED
            }) return false
        return videoPlayers.none { (videoMid, player) ->
            val foreground = hasActiveAppearanceForMedia(videoMid) ||
                hasVisibleAppearanceForMedia(videoMid) || isCoordinatorRetainedVideo(videoMid)
            val fullyBuffered = player.duration > 0 && player.bufferedPosition >= player.duration
            foreground && player.playerError == null && player.playbackState == Player.STATE_READY &&
                (player.playWhenReady || player.isLoading) && !fullyBuffered &&
                player.totalBufferedDuration < FEED_MIN_BUFFER_MS
        }
    }

    private fun hasForegroundPlaybackDemand(): Boolean {
        return videoPlayers.any { (videoMid, player) ->
            (hasActiveAppearanceForMedia(videoMid) ||
                hasVisibleAppearanceForMedia(videoMid) ||
                isCoordinatorRetainedVideo(videoMid)) &&
                (player.playWhenReady || player.isPlaying || player.playbackState == Player.STATE_BUFFERING)
        }
    }

    private fun hiddenWarmPreloadCount(): Int {
        return preloadedVideos.count { isHiddenWarmPreload(it) }
    }

    private fun isHiddenWarmPreload(videoMid: MimeiId): Boolean {
        val player = videoPlayers[videoMid] ?: return false
        if (!preloadedVideos.contains(videoMid)) return false
        if (activeVideos.containsKey(videoMid)) return false
        if (visibleVideos.contains(videoMid)) return false
        if (isPlaybackOwnerProtected(videoMid)) return false
        if (isVideoInFullScreen(videoMid)) return false
        if (isVideoProtectedForFullScreen(videoMid)) return false
        return !player.isPlaying && !player.playWhenReady
    }

    private fun releaseOldestHiddenWarmPreload() {
        val releaseCandidate = preloadedVideos
            .filter { isHiddenWarmPreload(it) }
            .minByOrNull { playerAccessTimestamps[it] ?: 0L }
            ?: return

        MediaLog.d("VideoManager") {
            "🧹 WARM PRELOAD SLOT: Releasing oldest hidden warm player $releaseCandidate"
        }
        releasePlayer(releaseCandidate)
    }

    private fun isHeapTightForWarmPreload(): Boolean {
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        val remainingBytes = runtime.maxMemory() - usedBytes
        return remainingBytes < MIN_FREE_HEAP_FOR_WARM_PRELOAD_BYTES
    }

    /**
     * Cancel an active preload for a given video mid
     */
    private fun cancelPreload(videoMid: MimeiId) {
        preloadJobs.remove(videoMid)?.let { job ->
            try {
                job.cancel()
            } catch (_: Exception) { }
        }
        preloadingVideos.remove(videoMid)
        preloadQueue.remove(videoMid)
    }

    private fun removeHlsFallbackListener(player: ExoPlayer?) {
        if (player == null) return
        hlsFallbackListeners.remove(player)?.let { listener ->
            try {
                player.removeListener(listener)
            } catch (_: Exception) { }
        }
    }

    private fun clearHlsFallbackListeners() {
        hlsFallbackListeners.forEach { (player, listener) ->
            try {
                player.removeListener(listener)
            } catch (_: Exception) { }
        }
        hlsFallbackListeners.clear()
    }

    /**
     * Shows a video's uploaded poster (its `previewMid`, per the data contract's video
     * posters) as its cover until the player draws a frame. A poster is a JPEG of at most
     * ~200 KB, so unlike a frame it needs none of the video: it is the only cover a video
     * can have before its opening has downloaded. Cached under the video's mid, the way an
     * image's feed preview is cached under the image's mid.
     *
     * Returns whether a cover is now shown for [videoMid].
     */
    suspend fun showUploadedPoster(
        context: Context,
        videoMid: MimeiId,
        videoUrl: String,
        posterMid: MimeiId,
        ownerId: MimeiId?,
        isVisible: Boolean
    ): Boolean {
        if (posterBitmaps.containsKey(videoMid)) return true
        val image = ImageCacheManager.downloadAndCacheImage(
            context, videoUrl, videoMid,
            isVisible = isVisible,
            ownerId = ownerId,
            previewMid = posterMid,
            allowRouteLookup = true
        ) ?: return false
        // The image cache keeps this bitmap, and posterBitmaps recycles what it drops.
        val cover = withContext(Dispatchers.Default) {
            image.copy(Bitmap.Config.ARGB_8888, false)
        } ?: return false
        return withContext(Dispatchers.Main) {
            if (posterBitmaps.containsKey(videoMid)) {
                cover.recycle()
            } else {
                saveVideoPoster(videoMid, cover)
            }
            true
        }
    }

    fun ensureVideoPoster(
        context: Context,
        videoMid: MimeiId,
        videoUrl: String?,
        videoType: MediaType?,
        resolvedHlsUrl: String?,
        allowRemoteExtraction: Boolean = false
    ) {
        if (videoUrl.isNullOrBlank()) return
        if (posterBitmaps.containsKey(videoMid)) {
            posterAccessTimestamps[videoMid] = System.currentTimeMillis()
            return
        }
        if (posterJobs[videoMid]?.isActive == true) return
        if (!allowRemoteExtraction && isRemotePosterGenerationUnsupported(videoUrl, videoType, resolvedHlsUrl)) {
            return
        }

        posterJobs[videoMid] = videoLoadingScope.launch {
            val poster = withContext(Dispatchers.IO) {
                createPosterBitmap(context, videoUrl, videoType, resolvedHlsUrl, allowRemoteExtraction)
            }
            if (poster != null && !poster.isRecycled) {
                if (posterBitmaps.containsKey(videoMid)) {
                    poster.recycle()
                } else {
                    posterBitmaps[videoMid] = poster
                    posterAccessTimestamps[videoMid] = System.currentTimeMillis()
                    trimPosterBitmaps()
                }
            }
            posterJobs.remove(videoMid)
        }
    }

    fun saveVideoPoster(videoMid: MimeiId, poster: Bitmap) {
        if (poster.isRecycled) return
        val previousPoster = posterBitmaps.put(videoMid, poster)
        posterAccessTimestamps[videoMid] = System.currentTimeMillis()
        trimPosterBitmaps()
        if (previousPoster != null && previousPoster !== poster && !previousPoster.isRecycled) {
            videoLoadingScope.launch {
                delay(1_000L)
                if (posterBitmaps[videoMid] !== previousPoster && !previousPoster.isRecycled) {
                    previousPoster.recycle()
                }
            }
        }
    }

    private fun trimPosterBitmaps() {
        if (posterBitmaps.size <= MAX_POSTER_BITMAPS) return

        val releaseCount = posterBitmaps.size - MAX_POSTER_BITMAPS
        posterAccessTimestamps.keys
            .filter { posterBitmaps.containsKey(it) }
            .sortedBy { posterAccessTimestamps[it] ?: 0L }
            .take(releaseCount)
            .forEach { videoMid ->
                posterBitmaps.remove(videoMid)?.let { bitmap ->
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
                posterAccessTimestamps.remove(videoMid)
            }
    }

    private fun clearPosterBitmaps() {
        posterBitmaps.values.forEach { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        posterBitmaps.clear()
        posterAccessTimestamps.clear()
    }

    private fun createPosterBitmap(
        context: Context,
        videoUrl: String,
        videoType: MediaType?,
        resolvedHlsUrl: String?,
        allowRemoteExtraction: Boolean
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            val sourceUrl = when {
                !resolvedHlsUrl.isNullOrBlank() -> resolvedHlsUrl
                videoType == MediaType.HLS_VIDEO -> {
                    val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
                    "${baseUrl}master.m3u8"
                }
                else -> videoUrl
            }

            if (isRemotePosterGenerationUnsupported(sourceUrl, videoType, resolvedHlsUrl)) {
                if (!allowRemoteExtraction) return null
                return extractRemotePoster(retriever, videoUrl, videoType, resolvedHlsUrl)
            }

            if (sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")) {
                retriever.setDataSource(sourceUrl, emptyMap())
            } else {
                retriever.setDataSource(context, Uri.parse(sourceUrl))
            }

            val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            scalePosterBitmap(frame)
        } catch (e: Exception) {
            MediaLog.d("VideoManager") { "Poster generation failed for $videoUrl: ${e.message}" }
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) { }
        }
    }

    /**
     * Extract a poster from a remote video for static previews (quote cards) whose
     * video is never played in the feed, so no rendered player can snapshot a frame.
     * Progressive URLs are read directly; remote HLS playlists cannot be read by
     * MediaMetadataRetriever, so fall back to the first .ts segment — the same
     * layout the upload pipeline produces and the share preview in
     * TweetViewModel.generateVideoPreviewImage consumes.
     */
    private fun extractRemotePoster(
        retriever: MediaMetadataRetriever,
        videoUrl: String,
        videoType: MediaType?,
        resolvedHlsUrl: String?
    ): Bitmap? {
        val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
        val candidates = if (videoType == MediaType.HLS_VIDEO || !resolvedHlsUrl.isNullOrBlank()) {
            listOf("${baseUrl}480p/segment000.ts", "${baseUrl}720p/segment000.ts")
        } else {
            listOf(videoUrl)
        }
        for (sourceUrl in candidates) {
            try {
                retriever.setDataSource(sourceUrl, mapOf("timeout" to "3000"))
                val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: continue
                return scalePosterBitmap(frame)
            } catch (e: Exception) {
                MediaLog.d("VideoManager") { "Remote poster extraction failed for $sourceUrl: ${e.message}" }
            }
        }
        return null
    }

    private fun scalePosterBitmap(frame: Bitmap): Bitmap {
        val maxDimension = 640
        val largerDimension = maxOf(frame.width, frame.height)
        if (largerDimension <= maxDimension) {
            return frame
        }
        val scale = maxDimension.toFloat() / largerDimension.toFloat()
        return Bitmap.createScaledBitmap(
            frame,
            (frame.width * scale).toInt().coerceAtLeast(1),
            (frame.height * scale).toInt().coerceAtLeast(1),
            true
        ).also {
            if (it !== frame) frame.recycle()
        }
    }

    /**
     * Check if a video is preloaded
     */
    fun isVideoPreloaded(videoMid: MimeiId): Boolean {
        return hasPreloadForMedia(videoMid) || hasPlayerForMedia(videoMid)
    }

    /**
     * True only when a reusable warm preload exists for this media or appearance.
     * Normal visible players should not keep offscreen previews acquired just because
     * their ExoPlayer still exists in the cache.
     */
    fun hasWarmVideoPlayer(videoMid: MimeiId): Boolean {
        return hasPreloadForMedia(videoMid)
    }

    // ===== FULL-SCREEN MANAGEMENT =====

    /**
     * Get the dedicated full screen video player
     */
    @OptIn(UnstableApi::class)
    fun getFullScreenPlayer(context: Context): ExoPlayer {
        if (fullScreenPlayer == null) {
            MediaLog.d { "VideoManager - Creating dedicated full screen player" }
            // Use cache-aware data source and aggressive buffering for smooth fullscreen playback
            val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(30000)
                .setReadTimeoutMs(30000)
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent("TweetApp/1.0")
            val upstreamFactory = androidx.media3.datasource.DefaultDataSource.Factory(context, httpDataSourceFactory)
            val cache = getCache(context)
            val cacheDataSourceFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setCacheKeyFactory(MediaIdCacheKeyFactory())
                .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheDataSourceFactory)

            val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    15_000,   // min buffer (15s) - reduced from 50s to save RAM
                    50_000,   // max buffer (50s) - reduced from 120s to save ~100MB RAM
                    1_000,    // buffer for playback (1s) - faster start
                    2_000     // buffer after rebuffer (2s)
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            fullScreenPlayer = ExoPlayer.Builder(context)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .build()
        }
        return fullScreenPlayer!!
    }

    /**
     * Load a video into the full screen player
     * Uses the same cache-aware data source factory as createExoPlayer for optimal performance
     * For HLS videos: tries master.m3u8 first, then playlist.m3u8 if that fails
     */
    fun loadVideo(context: Context, videoUrl: String, videoType: MediaType? = null) {
        if (!us.fireshare.tweet.HproseInstance.isOnline.value) return
        if (currentVideoUrl == videoUrl) {
            return
        }

        currentVideoUrl = videoUrl

        val player = getFullScreenPlayer(context)

        try {
            player.stop()
            
            // Remove any existing HLS fallback listener
            removeHlsFallbackListener(player)
            val resolvedHlsUrl = if (videoType == MediaType.HLS_VIDEO) {
                HlsUrlResolver.getCached(context, videoUrl)
            } else null
            
            // Use the same cache-aware data source factory as createExoPlayer
            val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(30000) // 30 seconds connection timeout
                .setReadTimeoutMs(30000)    // 30 seconds read timeout
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent("TweetApp/1.0")

            val upstreamFactory = androidx.media3.datasource.DefaultDataSource.Factory(context, httpDataSourceFactory)
            val cache = getCache(context)
            val cacheDataSourceFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setCacheKeyFactory(MediaIdCacheKeyFactory()) // Use media ID as cache key
                .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

            // Use DefaultMediaSourceFactory backed by CacheDataSource which handles HLS and progressive
            val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheDataSourceFactory)
            
            // Add HLS fallback listener only when the race result is not cached yet.
            if (videoType == MediaType.HLS_VIDEO && resolvedHlsUrl == null) {
                val fallbackListener = HLSFallbackListener(videoUrl, player, mediaSourceFactory)
                player.addListener(fallbackListener)
                hlsFallbackListeners[player] = fallbackListener
            }
            
            // Create media source based on video type (same logic as createExoPlayer)
            val mediaSource = when (videoType) {
                MediaType.HLS_VIDEO -> {
                    val hlsUrl = resolvedHlsUrl ?: run {
                        val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
                        "${baseUrl}master.m3u8"
                    }
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(hlsUrl))
                }
                MediaType.Video -> {
                    // For progressive videos: play URL directly
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(videoUrl))
                }
                else -> {
                    // Default to progressive video for unknown types
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(videoUrl))
                }
            }
            
            player.setMediaSource(mediaSource)
            player.prepare()
        } catch (e: Exception) {
            Timber.e("VideoManager - Error loading video: $e")
        }
    }

    /**
     * Start playback with auto-replay
     */
    fun startPlayback(autoReplay: Boolean = true) {
        val player = fullScreenPlayer ?: return

        // Remove existing auto-replay listener if any
        autoReplayListener?.let { listener ->
            player.removeListener(listener)
        }

        // Set up auto-replay listener
        autoReplayListener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        if (autoReplay) {
                            MediaLog.d { "VideoManager - Video ended, auto-replaying" }
                            player.seekTo(0)
                            player.playWhenReady = true
                        }
                    }

                    Player.STATE_BUFFERING -> {
                        // Buffering is normal, no action needed
                    }

                    Player.STATE_IDLE -> {
                        // Player idle, no action needed
                    }

                    Player.STATE_READY -> {
                        // Player ready, no action needed
                    }
                }
            }
        }

        player.addListener(autoReplayListener!!)
        player.playWhenReady = true
    }

    /**
     * Release full screen player
     */
    fun releaseFullScreenPlayer() {
        fullScreenPlayer?.let { player ->
            autoReplayListener?.let { listener ->
                try {
                    player.removeListener(listener)
                } catch (_: Exception) { }
            }
            removeHlsFallbackListener(player)
            player.release()
        }
        fullScreenPlayer = null
        currentVideoUrl = null
        autoReplayListener = null
    }

    /**
     * Drop loaded fullscreen media buffers while keeping the reusable fullscreen player object.
     */
    fun trimFullScreenPlayerMedia() {
        val player = fullScreenPlayer ?: return
        try {
            autoReplayListener?.let { listener ->
                try {
                    player.removeListener(listener)
                } catch (_: Exception) { }
            }
            autoReplayListener = null
            removeHlsFallbackListener(player)
            player.playWhenReady = false
            player.pause()
            player.clearVideoSurface()
            player.stop()
            player.clearMediaItems()
            currentVideoUrl = null
            MediaLog.d("VideoManager") { "Trimmed fullscreen media while keeping fullscreen player" }
        } catch (e: Exception) {
            Timber.tag("VideoManager").w("Error trimming fullscreen media: ${e.message}")
        }
    }

    // ===== MEMORY MANAGEMENT =====

    /**
     * Release video players that are safe to drop under memory pressure.
     *
     * Normal background/UI-hidden trims should keep visible feed players so their surfaces
     * can resume on foreground. Set [releaseVisibleFeedPlayers] only for truly aggressive
     * low-memory cleanup, where dropping visible feed players is preferable to process death.
     */
    fun handleMemoryPressure(level: Int, releaseVisibleFeedPlayers: Boolean = false) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                handleMemoryPressure(level, releaseVisibleFeedPlayers)
            }
            return
        }

        val beforeCount = videoPlayers.size
        stopAllPreloading()
        releasePlayersForMemoryPressure(releaseVisibleFeedPlayers)
        cleanupInactivePlayers()
        Timber.tag("VideoManager").w(
            "Handled memory pressure level=$level releaseVisibleFeedPlayers=$releaseVisibleFeedPlayers " +
                "playersBefore=$beforeCount playersAfter=${videoPlayers.size}"
        )
        logVideoDebugSnapshot("memory-pressure", force = true)
    }

    /**
     * Get the number of cached video players
     */
    fun getCachedVideoCount(): Int = videoPlayers.size

    /**
     * Get a cached video player if it exists (without creating a new one)
     * Used for frame capture during sharing
     */
    fun getCachedVideoPlayer(videoMid: MimeiId): ExoPlayer? = videoPlayers[videoMid]

    /**
     * Get the number of active videos
     */
    fun getActiveVideoCount(): Int = activeVideos.size

    /**
     * Get the active count for a specific video
     */
    fun getVideoActiveCount(videoMid: MimeiId): Int = activeVideos.getOrDefault(videoMid, 0)

    // Note: forceCleanupInactiveVideos() removed as it's no longer needed
    // Modern memory management relies on system memory warnings only

    // Note: clearSignificantInactiveVideos() removed as modern Android (API 34+) 
    // only sends UI_HIDDEN and BACKGROUND memory levels

    /**
     * Attempt to recover a video that has stopped loading with thorough reset
     * Properly recreates the media source using the same logic as createExoPlayer
     * For HLS videos: tries master.m3u8, then playlist.m3u8
     * For regular videos: plays the URL directly
     * @param forceSoftwareDecoder If true, forces software decoder usage to avoid MediaCodec failures
     */
    fun attemptVideoRecovery(context: Context, videoMid: MimeiId, videoUrl: String, videoType: MediaType? = null, forceSoftwareDecoder: Boolean = false): Boolean {
        val player = videoPlayers[videoMid] ?: return false

        val resumePosition = player.currentPosition.coerceAtLeast(0L)
        val wasPlayWhenReady = player.playWhenReady
        MediaLog.d("VideoPlaybackDebug") {
            "Attempting recovery videoMid=$videoMid type=$videoType software=$forceSoftwareDecoder " +
                "state=${playerStateName(player.playbackState)} pos=${resumePosition}ms buffered=${player.bufferedPosition}ms " +
                "duration=${player.duration}ms playWhenReady=${player.playWhenReady} isPlaying=${player.isPlaying} " +
                "mediaItems=${player.mediaItemCount}"
        }

        try {
            // Keep the last known position for progressive streams. Restarting from zero
            // during a transient retry makes playback look like it is looping backward.
            player.playWhenReady = false
            player.pause()

            // If we need to force software decoder, we need to recreate the entire player
            // because we can't change the renderer factory of an existing player
            if (forceSoftwareDecoder) {
                MediaLog.d { "VideoManager - Force software decoder requested, recreating player for video: $videoMid" }
                return forceRecreatePlayer(context, videoMid, videoUrl, videoType)
            }

            // Recreate the media source using the same logic as createExoPlayer
            val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(45000) // 45 seconds connection timeout for thorough retry
                .setReadTimeoutMs(45000)    // 45 seconds read timeout for thorough retry
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent("TweetApp/1.0")

            val upstreamFactory = androidx.media3.datasource.DefaultDataSource.Factory(context, httpDataSourceFactory)
            val cache = getCache(context)
            val cacheDataSourceFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setCacheKeyFactory(MediaIdCacheKeyFactory()) // Use media ID as cache key
                .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

            // Use DefaultMediaSourceFactory backed by CacheDataSource which handles both HLS and progressive
            val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheDataSourceFactory)
            
            // Remove any existing HLS fallback listener for this player
            removeHlsFallbackListener(player)
            val resolvedHlsUrl = if (videoType == MediaType.HLS_VIDEO) {
                HlsUrlResolver.getCached(context, videoUrl)
            } else null
            
            // Add HLS fallback listener only when the race result is not cached yet.
            if (videoType == MediaType.HLS_VIDEO && resolvedHlsUrl == null) {
                val fallbackListener = HLSFallbackListener(videoUrl, player, mediaSourceFactory)
                player.addListener(fallbackListener)
                hlsFallbackListeners[player] = fallbackListener
            }
            
            val mediaSource = when (videoType) {
                MediaType.HLS_VIDEO -> {
                    val hlsUrl = resolvedHlsUrl ?: run {
                        val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
                        "${baseUrl}master.m3u8"
                    }
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(hlsUrl))
                }
                MediaType.Video -> {
                    // For progressive videos: play the URL directly
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(videoUrl))
                }
                else -> {
                    // Default to progressive video for unknown types
                    mediaSourceFactory.createMediaSource(androidx.media3.common.MediaItem.fromUri(videoUrl))
                }
            }

            // Set the new media source and prepare
            if (resumePosition > 0) {
                player.setMediaSource(mediaSource, resumePosition)
            } else {
                player.setMediaSource(mediaSource)
            }
            player.prepare()
            player.playWhenReady = wasPlayWhenReady

            MediaLog.d("VideoPlaybackDebug") {
                "Recovery prepared videoMid=$videoMid resume=${resumePosition}ms state=${playerStateName(player.playbackState)} " +
                    "playWhenReady=${player.playWhenReady}"
            }

            return true
        } catch (e: Exception) {
            // Only log recovery failures at debug level to avoid noise during trials
            Timber.tag("VideoPlaybackDebug").e(e, "Recovery failed videoMid=$videoMid pos=${resumePosition}ms")
            return false
        }
    }
    
    /**
     * Keep inactive players stopped and cached unless the player cache is over limit.
     * Over-limit cleanup is handled by [enforcePlayerCacheLimit], which releases LRU
     * players while preserving active, visible, retained, fullscreen, and recent players.
     */
    fun cleanupInactivePlayers() {
        enforcePlayerCacheLimit()
    }

    /**
     * Deferred version of [cleanupInactivePlayers]. Waits briefly before enforcing limits
     * so that incoming screens have time to mark their players as active/visible.
     * This prevents a race condition during navigation where the outgoing screen's
     * onDispose releases players that the incoming screen just created.
     */
    fun cleanupInactivePlayersDeferred() {
        inactiveCleanupJob?.cancel()
        inactiveCleanupJob = videoLoadingScope.launch {
            delay(2_000L)
            cleanupInactivePlayers()
            inactiveCleanupJob = null
        }
    }
    
    /**
     * Properly release a video player and clean up all associated resources
     * This includes stopping playback, clearing media sources, and releasing buffers
     * Focus on preventing memory leaks rather than aggressive cleanup
     */
    private fun releasePlayer(videoMid: MimeiId) {
        val player = videoPlayers.remove(videoMid)
        if (player != null) {
            try {
                MediaLog.d("VideoLoading") {
                    "Manager release key=$videoMid state=${playerStateName(player.playbackState)} " +
                        "pos=${player.currentPosition} duration=${player.duration} playWhenReady=${player.playWhenReady}"
                }
                removeHlsFallbackListener(player)
                // Save position before release (only if not already saved by markVideoNotVisible).
                if (!savedPositions.containsKey(videoMid)) {
                    val pos = player.currentPosition
                    val dur = player.duration
                    if (pos > 0) {
                        savedPositions[videoMid] = if (dur > 0 && pos.toFloat() / dur > 0.9f) 0L else pos
                    }
                }

                // Detach surface FIRST to prevent MediaCodec IllegalStateException
                // during flush/stop when the surface is already destroyed.
                player.clearVideoSurface()

                // Stop playback and clear media sources to prevent leaks
                player.stop()
                player.clearMediaItems()

                // Release the player completely
                player.release()
                MediaLog.d("VideoLoading") { "Manager released key=$videoMid" }

            } catch (e: Exception) {
                Timber.tag("VideoManager").w("⚠️ Error releasing player for $videoMid: ${e.message}")
            }
        }

        // Notify any live VideoPreview composable that the player was released so it
        // re-runs its remember(videoMid, playerGeneration) block and gets a fresh player.
        // Without this, VideoPreview holds the stale released player indefinitely — the
        // same mechanism forceRecreatePlayer() uses for MediaCodec failures.
        playerGenerations[videoMid] = (playerGenerations[videoMid] ?: 0) + 1

        // Clean up tracking data
        activeVideos.remove(videoMid)
        visibleVideos.remove(videoMid)
        visibleVideoCounts.remove(videoMid)
        preloadedVideos.remove(videoMid)
        clearCoordinatorTrackingForVideo(videoMid)
        playerAccessTimestamps.remove(videoMid)
        inactiveSinceTimestamps.remove(videoMid)
        preloadGenerations.remove(videoMid)
        preloadQueue.remove(videoMid)
        preloadingVideos.remove(videoMid)
        preloadJobs.remove(videoMid)?.cancel()
        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.remove(videoMid)
        }
        synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.remove(videoMid)
        }
        logVideoDebugSnapshot("player-released", force = true)
    }
    
    /**
     * Force recreate an ExoPlayer instance for a video (used for MediaCodec failures)
     * This completely destroys the old player and creates a new one with software decoder
     */
    fun forceRecreatePlayer(context: Context, videoMid: MimeiId, videoUrl: String, videoType: MediaType? = null): Boolean {
        Timber.tag("VideoManager").w("🔄 FORCE RECREATING PLAYER: videoMid: $videoMid due to MediaCodec failure")
        
        try {
            // Get the old player and release it completely
            val oldPlayer = videoPlayers[videoMid]
            // The new player resumes where the old one stopped. Restarting from zero made a
            // retry or decoder recovery look like the video jumping back to the start. Near
            // the end it restarts, the same rule releasePlayer() saves positions with; a
            // player released earlier left its position in savedPositions.
            val resumePositionMs = oldPlayer?.let { player ->
                val pos = player.currentPosition
                val dur = player.duration
                if (pos > 0 && !(dur > 0 && pos.toFloat() / dur > 0.9f)) pos else 0L
            } ?: savedPositions[videoMid] ?: 0L
            oldPlayer?.let { player ->
                try {
                    removeHlsFallbackListener(player)
                    player.clearVideoSurface()
                    player.stop()
                    player.clearMediaItems()
                    player.release()
                } catch (e: Exception) {
                    Timber.tag("VideoManager").w("Error releasing old player: ${e.message}")
                }
            }
            
            // Remove from all tracking maps
            videoPlayers.remove(videoMid)
            visibleVideos.remove(videoMid)
            visibleVideoCounts.remove(videoMid)
            preloadedVideos.remove(videoMid)
            clearCoordinatorTrackingForVideo(videoMid)
            playerAccessTimestamps.remove(videoMid)
            preloadGenerations.remove(videoMid)
            preloadQueue.remove(videoMid)
            preloadingVideos.remove(videoMid)
            preloadJobs.remove(videoMid)?.cancel()
            savedPositions.remove(videoMid)
            synchronized(currentDirectionalPreloadVideos) {
                currentDirectionalPreloadVideos.remove(videoMid)
            }

            // Create a completely new player with software decoder to avoid MediaCodec failures
            val resolvedHlsUrl = if (videoType == MediaType.HLS_VIDEO) {
                HlsUrlResolver.getCached(context, videoUrl)
            } else null
            val newPlayer = createExoPlayer(
                context,
                videoUrl,
                videoType ?: MediaType.Video,
                forceSoftwareDecoder = true,
                resolvedHlsUrl = resolvedHlsUrl
            )
            if (resumePositionMs > 0) newPlayer.seekTo(resumePositionMs)
            videoPlayers[videoMid] = newPlayer
            touchPlayer(videoMid)
            // Notify Compose that VideoPreview should re-read the player for this video.
            playerGenerations[videoMid] = (playerGenerations[videoMid] ?: 0) + 1

            MediaLog.d("VideoManager") { "✅ PLAYER FORCE RECREATED WITH SOFTWARE DECODER: videoMid: $videoMid" }
            return true
            
        } catch (e: Exception) {
            Timber.tag("VideoManager").e("❌ FORCE RECREATION FAILED: videoMid: $videoMid, error: ${e.message}")
            // Clean up any partial state
            videoPlayers.remove(videoMid)
            visibleVideos.remove(videoMid)
            visibleVideoCounts.remove(videoMid)
            preloadedVideos.remove(videoMid)
            playerAccessTimestamps.remove(videoMid)
            preloadGenerations.remove(videoMid)
            preloadQueue.remove(videoMid)
            preloadingVideos.remove(videoMid)
            preloadJobs.remove(videoMid)?.cancel()
            synchronized(currentDirectionalPreloadVideos) {
                currentDirectionalPreloadVideos.remove(videoMid)
            }
            return false
        }
    }

    /**
     * Get localized player statistics for the settings screen.
     */
    fun getPlayerStats(context: Context): String {
        return context.getString(
            R.string.video_player_counts,
            getCachedVideoCount(),
            getActiveVideoCount(),
            visibleVideos.size,
            preloadedVideos.size
        )
    }

    // Player count checking removed - now relies entirely on system memory warnings

    /**
     * Get detailed memory statistics
     */
    fun getMemoryStats(context: Context): String {
        val runtime = Runtime.getRuntime()
        val totalMemory = runtime.totalMemory()
        val freeMemory = runtime.freeMemory()
        val usedMemory = totalMemory - freeMemory
        val maxMemory = runtime.maxMemory()

        return context.getString(
            R.string.video_memory_usage,
            usedMemory / (1024 * 1024),
            freeMemory / (1024 * 1024),
            totalMemory / (1024 * 1024),
            maxMemory / (1024 * 1024)
        )
    }

    // ===== SEQUENTIAL PLAYBACK =====

    /**
     * Set up sequential playback for a list of videos
     */
    fun setupSequentialPlayback(videoMids: List<MimeiId>) {
        videoPlaylist.clear()
        videoPlaylist.addAll(videoMids)
        currentPlaylistIndex = if (videoMids.isNotEmpty()) 0 else -1
        isSequentialPlaybackEnabled = videoMids.isNotEmpty()

        MediaLog.d { "VideoManager - Sequential playback setup: ${videoMids.size} videos" }
        MediaLog.d { "VideoManager - Playlist: $videoMids" }

        // Start playing the first video if available
        if (currentPlaylistIndex >= 0) {
            val firstVideo = videoPlaylist[currentPlaylistIndex]
            videoPlayers[firstVideo]?.let { player ->
                player.playWhenReady = true
            }
        }
    }

    /**
     * Stop sequential playback
     */
    fun stopSequentialPlayback() {
        isSequentialPlaybackEnabled = false
        currentPlaylistIndex = -1
        videoPlaylist.clear()
    }

    /**
     * Handle video completion for sequential playback
     */
    fun onVideoCompleted(completedVideoMid: MimeiId) {
        if (!isSequentialPlaybackEnabled || videoPlaylist.isEmpty()) {
            return
        }

        // Find the completed video in the playlist
        val completedIndex = videoPlaylist.indexOf(completedVideoMid)
        if (completedIndex == -1 || completedIndex != currentPlaylistIndex) {
            return
        }

        // Move to next video
        currentPlaylistIndex++
        if (currentPlaylistIndex < videoPlaylist.size) {
            val nextVideo = videoPlaylist[currentPlaylistIndex]
            videoPlayers[nextVideo]?.let { player ->
                player.playWhenReady = true
            }
        } else {
            // Playlist completed
            stopSequentialPlayback()
        }
    }

    /**
     * Transfer video player to full-screen mode
     * This allows seamless transition from preview to full-screen without losing position
     */
    fun transferToFullScreen(videoMid: MimeiId): ExoPlayer? {
        return videoPlayers[videoMid]?.also {
            MediaLog.d("transferToFullScreen") { "Transferring player for $videoMid to full-screen" }
            currentFullScreenVideoMid = videoMid
        }
    }

    /**
     * Move a prepared feed/preload player into the independent full-screen manager.
     *
     * The player is removed from feed ownership without releasing it, preserving its
     * prepared HLS playlist, buffered media, and decoder state for fullscreen playback.
     */
    fun takePlayerForFullScreen(videoMid: MimeiId): ExoPlayer? {
        val player = videoPlayers.remove(videoMid) ?: return null
        cancelPreload(videoMid)
        activeVideos.remove(videoMid)
        visibleVideos.remove(videoMid)
        visibleVideoCounts.remove(videoMid)
        preloadedVideos.remove(videoMid)
        clearCoordinatorTrackingForVideo(videoMid)
        playerAccessTimestamps.remove(videoMid)
        preloadGenerations.remove(videoMid)
        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.remove(videoMid)
        }
        playerGenerations[videoMid] = (playerGenerations[videoMid] ?: 0) + 1
        currentFullScreenVideoMid = videoMid
        try {
            player.clearVideoSurface()
            player.playWhenReady = false
        } catch (e: Exception) {
            Timber.tag("takePlayerForFullScreen").w("Error detaching player for $videoMid: ${e.message}")
        }
        MediaLog.d("takePlayerForFullScreen") { "Handed off prepared player for $videoMid to full-screen" }
        return player
    }

    /**
     * Mark a video as owned by an independent full-screen player.
     */
    fun markVideoInFullScreen(videoMid: MimeiId) {
        if (currentFullScreenVideoMid != videoMid) {
            playerGenerations[videoMid] = (playerGenerations[videoMid] ?: 0) + 1
        }
        currentFullScreenVideoMid = videoMid
    }

    fun protectVideosForFullScreen(videoMids: Collection<MimeiId>) {
        synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.clear()
            fullScreenProtectedVideos.addAll(videoMids)
        }
    }

    fun clearFullScreenProtectedVideos() {
        synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.clear()
        }
    }

    private fun isVideoProtectedForFullScreen(videoMid: MimeiId): Boolean {
        return synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.contains(videoMid)
        }
    }

    /**
     * Return video player from full-screen mode back to preview
     */
    fun returnFromFullScreen(videoMid: MimeiId) {
        videoPlayers[videoMid]?.let {
            MediaLog.d("returnFromFullScreen") { "Returning player for $videoMid from full-screen" }
            clearVideoInFullScreen(videoMid)
        }
    }

    /**
     * Clear full-screen ownership without disturbing a newer full-screen video.
     */
    fun clearVideoInFullScreen(videoMid: MimeiId) {
        if (currentFullScreenVideoMid == videoMid) {
            currentFullScreenVideoMid = null
            playerGenerations[videoMid] = (playerGenerations[videoMid] ?: 0) + 1
        }
    }

    /**
     * Check if a video is currently in full-screen mode
     */
    fun isVideoInFullScreen(videoMid: MimeiId): Boolean {
        return currentFullScreenVideoMid == videoMid
    }

    /**
     * Clear all tracking data (useful for testing or reset)
     */
    fun clear() {
        visibleVideos.clear()
        visibleVideoCounts.clear()
        preloadingVideos.clear()
        preloadedVideos.clear()
        coordinatorPrimaryVideos.clear()
        coordinatorRetainedVideosByOwner.clear()
        playerAccessTimestamps.clear()
        preloadGenerations.clear()
        preloadQueue.clear()
        synchronized(currentDirectionalPreloadVideos) {
            currentDirectionalPreloadVideos.clear()
        }
        synchronized(fullScreenProtectedVideos) {
            fullScreenProtectedVideos.clear()
        }
        preloadJobs.values.forEach { it.cancel() }
        preloadJobs.clear()
        posterJobs.values.forEach { it.cancel() }
        posterJobs.clear()
        MediaLog.d { "VideoManager - Cleared all tracking data" }
    }

    // ===== VIDEO METADATA UTILITIES =====

    /**
     * Get video aspect ratio using MediaMetadataRetriever
     * This method was moved from SimplifiedVideoCacheManager
     */
    fun getVideoAspectRatio(context: Context, uri: Uri): Float {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0

            // Check for rotation metadata (some videos have rotation info)
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0

            retriever.release()

            if (width > 0 && height > 0) {
                // Calculate aspect ratio considering video rotation
                val aspectRatio = when (rotation) {
                    90, 270 -> {
                        // For 90/270 degree rotations, swap width and height for correct aspect ratio
                        height.toFloat() / width.toFloat()
                    }
                    else -> {
                        // For normal orientation, use width/height
                        width.toFloat() / height.toFloat()
                    }
                }
                
                MediaLog.d("VideoManager") { "Video aspect ratio calculated: $aspectRatio (${width}x${height}, rotation: ${rotation}°) for URI: $uri" }
                aspectRatio
            } else {
                Timber.tag("VideoManager").w("Could not determine video dimensions for URI: $uri, using default 16:9")
                16f / 9f // Default aspect ratio
            }
        } catch (e: Exception) {
            Timber.tag("VideoManager").e(e, "Error getting video aspect ratio for URI: $uri, using default 16:9")
            16f / 9f // Default aspect ratio on error
        }
    }

    /**
     * Get video resolution (width x height) using MediaMetadataRetriever
     * Returns a Pair<Int, Int> representing (width, height)
     * Considers video rotation for proper orientation
     */
    fun getVideoResolution(context: Context, uri: Uri): Pair<Int, Int>? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0

            // Check for rotation metadata (some videos have rotation info)
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0

            retriever.release()

            if (width > 0 && height > 0) {
                // Return dimensions considering video rotation
                val (finalWidth, finalHeight) = when (rotation) {
                    90, 270 -> {
                        // For 90/270 degree rotations, swap width and height
                        Pair(height, width)
                    }
                    else -> {
                        // For normal orientation, use original dimensions
                        Pair(width, height)
                    }
                }
                
                MediaLog.d("VideoManager") { "Video resolution: ${finalWidth}x${finalHeight} (original: ${width}x${height}, rotation: ${rotation}°) for URI: $uri" }
                Pair(finalWidth, finalHeight)
            } else {
                Timber.tag("VideoManager").w("Could not determine video resolution for URI: $uri")
                null
            }
        } catch (e: Exception) {
            Timber.tag("VideoManager").e(e, "Error getting video resolution for URI: $uri")
            null
        }
    }

    /**
     * Get video duration in milliseconds
     * @param context Android context
     * @param uri Video URI
     * @return Duration in milliseconds, or null if extraction fails
     */
    fun getVideoDuration(context: Context, uri: Uri): Long? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()

            retriever.release()

            durationMs?.let {
                MediaLog.d("VideoManager") { "Video duration: ${it}ms (${it / 1000}s) for URI: $uri" }
                it
            } ?: run {
                Timber.tag("VideoManager").w("Could not extract video duration from URI: $uri")
                null
            }
        } catch (e: Exception) {
            Timber.tag("VideoManager").e(e, "Error getting video duration for URI: $uri")
            null
        }
    }

    /**
     * Get video bitrate (in bits per second) using MediaMetadataRetriever
     * Returns null if bitrate cannot be extracted
     */
    fun getVideoBitrate(context: Context, uri: Uri): Int? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toIntOrNull()

            retriever.release()

            bitrate?.let {
                MediaLog.d("VideoManager") { "Video bitrate: ${it}bps (${it / 1000}k) for URI: $uri" }
                it
            } ?: run {
                Timber.tag("VideoManager").w("Could not extract video bitrate from URI: $uri")
                null
            }
        } catch (e: Exception) {
            Timber.tag("VideoManager").e(e, "Error getting video bitrate for URI: $uri")
            null
        }
    }

    /**
     * Calculate video resolution value for normalization/routing purposes
     * Resolution is defined as:
     * - Landscape (width >= height): Resolution = HEIGHT (e.g., 1280×720 = 720p)
     * - Portrait (height > width): Resolution = WIDTH (e.g., 720×1280 = 720p)
     * 
     * @param videoResolution Pair of (width, height) from getVideoResolution
     * @return Resolution value in pixels, or null if resolution is invalid
     */
    fun getVideoResolutionValue(videoResolution: Pair<Int, Int>?): Int? {
        if (videoResolution == null) return null
        
        val (width, height) = videoResolution
        if (width <= 0 || height <= 0) return null
        
        // Landscape: resolution = HEIGHT
        // Portrait: resolution = WIDTH
        return if (width >= height) {
            height // Landscape
        } else {
            width // Portrait
        }
    }

    /**
     * Private listener class to handle HLS fallback from master.m3u8 to playlist.m3u8
     * Tries master.m3u8 first, then playlist.m3u8 if that fails (sequential, not simultaneous)
     */
    private class HLSFallbackListener(
        private val videoUrl: String,
        private val player: ExoPlayer,
        private val mediaSourceFactory: androidx.media3.exoplayer.source.DefaultMediaSourceFactory
    ) : Player.Listener {
        private var hasTriedPlaylist = false

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // Only handle HLS fallback once
            if (!hasTriedPlaylist) {
                hasTriedPlaylist = true
                MediaLog.d { "VideoManager - HLS master.m3u8 failed, trying playlist.m3u8 fallback for URL: $videoUrl" }

                // Construct playlist URL
                val baseUrl = if (videoUrl.endsWith("/")) videoUrl else "$videoUrl/"
                val playlistUrl = "${baseUrl}playlist.m3u8"

                // Try playlist.m3u8 fallback
                val fallbackMediaSource = mediaSourceFactory.createMediaSource(
                    androidx.media3.common.MediaItem.fromUri(playlistUrl)
                )
                
                // Set the fallback media source and prepare
                player.setMediaSource(fallbackMediaSource)
                player.prepare()
                
                MediaLog.d { "VideoManager - Set fallback media source for playlist.m3u8: $playlistUrl" }
            } else {
                // Final failure - no more fallbacks
                if (error.isExpectedNetworkPlaybackIssue()) {
                    Timber.w("VideoManager - HLS attempts hit network issues for URL: $videoUrl")
                } else {
                    Timber.e("VideoManager - All HLS attempts failed for URL: $videoUrl")
                    Timber.e("VideoManager - Final error: ${error.message}")
                }
            }
        }
    }

    private fun isRemotePosterGenerationUnsupported(
        videoUrl: String,
        videoType: MediaType?,
        resolvedHlsUrl: String?
    ): Boolean {
        val isRemote = videoUrl.startsWith("http://") || videoUrl.startsWith("https://")
        val usesRemoteHls = videoType == MediaType.HLS_VIDEO || !resolvedHlsUrl.isNullOrBlank()
        val usesRemoteProgressive = resolvedHlsUrl.isNullOrBlank() && videoType != MediaType.HLS_VIDEO
        return isRemote && (usesRemoteHls || usesRemoteProgressive)
    }

    private fun playerStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }
}
