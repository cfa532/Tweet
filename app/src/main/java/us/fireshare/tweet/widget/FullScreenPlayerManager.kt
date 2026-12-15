package us.fireshare.tweet.widget

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.BuildConfig
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.datamodel.MediaItem
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.Tweet

/**
 * Singleton manager for the independent fullscreen video player.
 * Handles automatic video progression and maintains tweet list context.
 */
object FullScreenPlayerManager {
    private const val FULLSCREEN_PROTECTED_NEIGHBOR_COUNT = 2
    private const val FULLSCREEN_MIN_BUFFER_MS = 30_000
    private const val FULLSCREEN_MAX_BUFFER_MS = 30_000
    private const val FULLSCREEN_BUFFER_FOR_PLAYBACK_MS = 1_500
    private const val FULLSCREEN_BUFFER_AFTER_REBUFFER_MS = 8_000
    private const val FULLSCREEN_PROGRESS_MONITOR_INTERVAL_MS = 2_000L
    private const val FULLSCREEN_NO_PROGRESS_GRACE_MS = 15_000L
    private var exoPlayer: ExoPlayer? = null
    private val _playerFlow = MutableStateFlow<ExoPlayer?>(null)
    /** Observe this instead of polling getCurrentPlayer() every 100ms. */
    val playerFlow: StateFlow<ExoPlayer?> = _playerFlow.asStateFlow()
    private var currentVideoList: List<Pair<MimeiId, MediaType>>? = null
    private var explicitVideoUrlMap: Map<MimeiId, String> = emptyMap()
    private var videoBaseUrlMap: Map<MimeiId, String> = emptyMap() // Map videoMid to author's baseUrl
    private var currentVideoIndex: Int = 0
    private var onVideoChanged: ((MimeiId, Int) -> Unit)? = null
    private var onPlayerStateChanged: ((PlayerState) -> Unit)? = null
    private var onAdvancingToNext: (suspend () -> Unit)? = null
    private var applicationContext: Context? = null // Use Application context to avoid memory leaks
    private var autoAdvanceListener: Player.Listener? = null // Track listener to remove before adding new one
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var warmedNextIndex: Int = -1
    private var warmedNextVideoMid: MimeiId? = null
    private var loadGeneration: Int = 0
    private var loadingVideoMid: MimeiId? = null
    private var ownedFullScreenVideoMid: MimeiId? = null
    private var progressMonitorJob: Job? = null
    
    /**
     * Initialize the singleton player instance
     */
    fun initialize(context: Context) {
        // Store Application context to avoid memory leaks
        this.applicationContext = context.applicationContext
        // No placeholder player — playCurrentVideo() will create the real one.
        // Creating a player with empty URL causes immediate Source error.
    }
    
    /**
     * Set the video list context and start playing from the specified index
     */
    fun setVideoList(videoList: List<Pair<MimeiId, MediaType>>, startIndex: Int) {
        Timber.d("FullScreenPlayerManager - Setting video list with ${videoList.size} videos, start index: $startIndex")
        if (videoList.isEmpty()) {
            cleanup()
            return
        }
        currentVideoList = videoList
        currentVideoIndex = startIndex.coerceIn(0, videoList.size - 1)
        resetNextVideoWarmup()
        protectCurrentWindow()
        scope.launch { playCurrentVideo() }
    }

    fun setVideoListFromMediaItems(mediaItems: List<MediaItem>, startMediaIndex: Int, startPlayback: Boolean = false) {
        val videoItems = mutableListOf<Pair<MimeiId, MediaType>>()
        val urlMap = mutableMapOf<MimeiId, String>()
        val tappedVideoMid = mediaItems.getOrNull(startMediaIndex)?.takeIf { isVideoType(it.type) }
            ?.mid

        mediaItems.forEach { mediaItem ->
            val mediaType = mediaItem.type ?: MediaType.Unknown
            if (isVideoType(mediaType)) {
                val videoMid = mediaItem.mid
                videoItems.add(videoMid to mediaType)
                urlMap[videoMid] = mediaItem.url
            }
        }

        if (videoItems.isEmpty()) return

        currentVideoList = videoItems
        explicitVideoUrlMap = urlMap
        videoBaseUrlMap = emptyMap()
        currentVideoIndex = tappedVideoMid?.let { mid ->
            videoItems.indexOfFirst { it.first == mid }
        }?.takeIf { it >= 0 } ?: startMediaIndex.coerceIn(0, videoItems.lastIndex)
        resetNextVideoWarmup()
        protectCurrentWindow()

        if (startPlayback) {
            scope.launch { playCurrentVideo() }
        }
    }

    fun hasVideo(videoMid: MimeiId): Boolean {
        return currentVideoList?.any { it.first == videoMid } == true
    }
    
    /**
     * Update video list from VideoPlaybackCoordinator (consolidated tracking)
     * Similar to iOS FullScreenVideoManager.updateVideoList()
     * This allows VideoPlaybackCoordinator to share its video list with FullScreenPlayerManager
     */
    fun updateVideoList(videoList: List<Pair<MimeiId, MediaType>>, tweets: List<Tweet>) {
        Timber.d("FullScreenPlayerManager - Updating video list from VideoPlaybackCoordinator: ${videoList.size} videos, ${tweets.size} tweets")
        
        // Build map from videoMid to author's baseUrl
        videoBaseUrlMap = buildBaseUrlMap(videoList, tweets)
        explicitVideoUrlMap = emptyMap()
        
        // Only update the list if we don't have a current list or if the current video is no longer in the new list
        val currentMid = getCurrentVideoMid()
        if (currentVideoList == null || currentMid?.let { currentVideoMid ->
            !videoList.any { it.first == currentVideoMid }
        } == true) {
            // Current video not in new list, update but don't auto-play
            currentVideoList = videoList
            if (currentVideoIndex >= videoList.size) {
                currentVideoIndex = 0
            }
            resetNextVideoWarmup()
        } else {
            // Current video still in list, just update the list reference
            currentVideoList = videoList
            currentMid?.let { currentVideoMid ->
                val updatedIndex = videoList.indexOfFirst { it.first == currentVideoMid }
                if (updatedIndex >= 0) {
                    currentVideoIndex = updatedIndex
                }
            }
            resetNextVideoWarmup()
        }
        protectCurrentWindow()
    }
    
    /**
     * Build a map from videoMid to author's baseUrl by finding the tweet containing each video
     */
    private fun buildBaseUrlMap(videoList: List<Pair<MimeiId, MediaType>>, tweets: List<Tweet>): Map<MimeiId, String> {
        val baseUrlMap = mutableMapOf<MimeiId, String>()
        
        for ((videoMid, _) in videoList) {
            val tweet = findTweetContainingVideo(videoMid, tweets)
            val baseUrl = tweet?.author?.baseUrl ?: HproseInstance.appUser.baseUrl
            if (baseUrl != null) {
                baseUrlMap[videoMid] = baseUrl
            }
        }
        
        return baseUrlMap
    }
    
    /**
     * Find the tweet containing the given video, checking both own attachments and original tweet's attachments (for retweets/quotes)
     */
    private fun findTweetContainingVideo(videoMid: MimeiId, tweets: List<Tweet>): Tweet? {
        for (tweet in tweets) {
            // Check if video is in this tweet's own attachments
            if (tweet.attachments?.any { it.mid == videoMid } == true) {
                return tweet
            }
            // Check if video is in this tweet's original tweet (for retweets/quotes)
            tweet.originalTweetId?.let { originalId ->
                val originalTweet = tweets.find { it.mid == originalId }
                if (originalTweet?.attachments?.any { it.mid == videoMid } == true) {
                    return originalTweet // Use original tweet's author baseUrl
                }
            }
        }
        return null
    }
    
    /**
     * Play the next video in the list
     */
    fun playNextVideo() {
        val videoList = currentVideoList ?: return
        Timber.d("FullScreenPlayerManager - Playing next video, current index: $currentVideoIndex, total videos: ${videoList.size}")

        if (currentVideoIndex < videoList.size - 1) {
            val nextIndex = currentVideoIndex + 1
            val (nextVideoMid, nextMediaType) = videoList[nextIndex]
            Timber.d("FullScreenPlayerManager - Moving from index $currentVideoIndex to $nextIndex, next video: $nextVideoMid, type: $nextMediaType")
            currentVideoIndex = nextIndex
            protectCurrentWindow()
            // The outgoing video is frozen for the push transition; its sound must stop too.
            exoPlayer?.pause()
            scope.launch {
                // The outgoing player stays alive until the view has copied its frame.
                onAdvancingToNext?.invoke()
                playCurrentVideo()
            }
        } else {
            // End of list - stop playing
            Timber.d("FullScreenPlayerManager - End of list, stopping playback")
            exoPlayer?.stop()
        }
    }
    
    /**
     * Play the previous video in the list
     */
    fun playPreviousVideo() {
        val videoList = currentVideoList ?: return
        Timber.d("FullScreenPlayerManager - Playing previous video, current index: $currentVideoIndex")

        if (currentVideoIndex > 0) {
            currentVideoIndex--
        } else {
            // Beginning of list - loop to end
            Timber.d("FullScreenPlayerManager - Beginning of list, looping to end")
            currentVideoIndex = videoList.size - 1
        }
        protectCurrentWindow()
        scope.launch { playCurrentVideo() }
    }

    /**
     * Play the video at the current index
     */
    private suspend fun playCurrentVideo() {
        val videoList = currentVideoList ?: return
        val (videoMid, mediaType) = videoList[currentVideoIndex]

        Timber.d("FullScreenPlayerManager - Playing video at index $currentVideoIndex: $videoMid, type: $mediaType")
        protectCurrentWindow()
        VideoManager.markVideoInFullScreen(videoMid)
        VideoManager.suspendFeedActivityForFullScreen(protecting = videoMid)
        VideoManager.pauseVideo(videoMid)

        if (loadingVideoMid == videoMid && exoPlayer?.currentMediaItem != null) {
            Timber.d("FullScreenPlayerManager - Ignoring duplicate load for current video: $videoMid")
            exoPlayer?.playWhenReady = true
            return
        }

        // Every request is recorded here, including one served by a claimed feed player.
        // Recording only inside loadVideo left loadingVideoMid naming an older video after a
        // claim, so going back to that video was ignored as a duplicate, and a slow load
        // still in flight could replace the claimed video when it finished.
        loadGeneration += 1
        val generation = loadGeneration
        loadingVideoMid = videoMid

        // 1. Claim a feed/preload player if one is already prepared for this video.
        VideoManager.takePlayerForFullScreen(videoMid)?.let { claimedPlayer ->
            Timber.d("FullScreenPlayerManager - Using prepared feed/preload player for $videoMid")
            prepareClaimedPlayer(claimedPlayer)
            switchToPlayer(videoMid, claimedPlayer)
            onVideoChanged?.invoke(videoMid, currentVideoIndex)
            return
        }

        // 2. Create a new player with resolved HLS URL
        val explicitUrl = explicitVideoUrlMap[videoMid]
        val baseUrl = videoBaseUrlMap[videoMid] ?: HproseInstance.appUser.baseUrl ?: "http://${BuildConfig.BASE_URL}"
        val videoUrl = explicitUrl ?: HproseInstance.getMediaUrl(videoMid, baseUrl)
        if (videoUrl != null) {
            Timber.d("FullScreenPlayerManager - Loading video: $videoUrl, type: $mediaType")
            loadVideo(videoMid, videoUrl, mediaType, generation)
        } else {
            Timber.w("FullScreenPlayerManager - Could not generate video URL for attachment: $videoMid")
            skipFailedVideo(videoMid)
        }
    }

    /**
     * A video that cannot play (no address, player creation failed, or ExoPlayer gave up
     * after its own load retries) moves the list on, as the end of a video does.
     * Without this the list stopped on the dead video until the user swiped.
     */
    private fun skipFailedVideo(videoMid: MimeiId) {
        if (getCurrentVideoMid() != videoMid) return
        Timber.w("FullScreenPlayerManager - Skipping video that failed to play: $videoMid")
        playNextVideo()
    }

    /**
     * Warm the next video's cache/metadata without creating a second fullscreen player.
     */
    private fun warmNextVideo() {
        val videoList = currentVideoList ?: return
        val nextIndex = currentVideoIndex + 1
        if (nextIndex >= videoList.size) return

        val (nextVideoMid, nextMediaType) = videoList[nextIndex]
        val ctx = applicationContext ?: return

        if (warmedNextIndex == nextIndex && warmedNextVideoMid == nextVideoMid) return

        if (VideoManager.isVideoPreloaded(nextVideoMid)) {
            Timber.d("FullScreenPlayerManager - Next video $nextVideoMid already has a prepared player, skip warmup")
            warmedNextIndex = nextIndex
            warmedNextVideoMid = nextVideoMid
            return
        }

        warmedNextIndex = nextIndex
        warmedNextVideoMid = nextVideoMid
        scope.launch {
            try {
                val expectedCurrentIndex = currentVideoIndex
                val baseUrl = videoBaseUrlMap[nextVideoMid]
                    ?: HproseInstance.appUser.baseUrl
                    ?: "http://${BuildConfig.BASE_URL}"
                val videoUrl = explicitVideoUrlMap[nextVideoMid]
                    ?: HproseInstance.getMediaUrl(nextVideoMid, baseUrl)
                    ?: return@launch

                val stillNext = currentVideoIndex == expectedCurrentIndex &&
                    currentVideoList?.getOrNull(nextIndex)?.first == nextVideoMid
                if (!stillNext) {
                    Timber.d("FullScreenPlayerManager - Ignoring stale next warmup for $nextVideoMid")
                    return@launch
                }

                Timber.d("FullScreenPlayerManager - Warming next video index $nextIndex without creating a player: $nextVideoMid")
                VideoManager.preloadVideo(
                    context = ctx,
                    videoMid = nextVideoMid,
                    videoUrl = videoUrl,
                    videoType = nextMediaType,
                    warmPlayer = false
                )
            } catch (e: Exception) {
                Timber.e("FullScreenPlayerManager - Failed to warm next video: ${e.message}")
            }
        }
    }

    private fun resetNextVideoWarmup() {
        warmedNextIndex = -1
        warmedNextVideoMid = null
    }

    /**
     * Switch to a new player, disposing the old one properly.
     */
    private fun switchToPlayer(videoMid: MimeiId, newPlayer: ExoPlayer) {
        ownedFullScreenVideoMid?.let { VideoManager.clearVideoInFullScreen(it) }
        VideoManager.markVideoInFullScreen(videoMid)
        ownedFullScreenVideoMid = videoMid
        val old = exoPlayer
        if (old != null && old !== newPlayer) {
            autoAdvanceListener?.let { old.removeListener(it) }
            old.release()
        }

        exoPlayer = newPlayer
        _playerFlow.value = newPlayer

        newPlayer.volume = 1f
        newPlayer.playWhenReady = true
        addAutoAdvanceListener(newPlayer)
        startProgressMonitor(videoMid, newPlayer)
        warmNextVideo()
    }

    /**
     * IPFS can be slow. Do not recreate a fullscreen player simply because it buffers.
     * Only nudge playback when neither playback position nor buffered position moves
     * for a grace window.
     */
    private fun startProgressMonitor(videoMid: MimeiId, player: ExoPlayer) {
        progressMonitorJob?.cancel()
        progressMonitorJob = scope.launch {
            var lastPosition = player.currentPosition
            var lastBufferedPosition = player.bufferedPosition
            var lastProgressAt = System.currentTimeMillis()

            while (exoPlayer === player && ownedFullScreenVideoMid == videoMid) {
                delay(FULLSCREEN_PROGRESS_MONITOR_INTERVAL_MS)

                val currentPosition = player.currentPosition
                val currentBufferedPosition = player.bufferedPosition
                val madeProgress = currentPosition > lastPosition || currentBufferedPosition > lastBufferedPosition
                if (madeProgress || player.isPlaying) {
                    lastProgressAt = System.currentTimeMillis()
                    lastPosition = currentPosition
                    lastBufferedPosition = currentBufferedPosition
                    continue
                }

                val isWaitingForData = player.playbackState == Player.STATE_BUFFERING ||
                    (player.playWhenReady && !player.isPlaying && player.playbackState == Player.STATE_READY)
                if (!isWaitingForData || player.playerError != null || player.playbackState == Player.STATE_ENDED) {
                    lastProgressAt = System.currentTimeMillis()
                    lastPosition = currentPosition
                    lastBufferedPosition = currentBufferedPosition
                    continue
                }

                val idleFor = System.currentTimeMillis() - lastProgressAt
                if (idleFor >= FULLSCREEN_NO_PROGRESS_GRACE_MS) {
                    Timber.d(
                        "FullScreenPlayerManager - No fullscreen progress for ${idleFor}ms on $videoMid; nudging current player at ${currentPosition}ms buffered=${currentBufferedPosition}ms"
                    )
                    try {
                        player.seekTo(currentPosition.coerceAtLeast(0L))
                        if (player.playbackState == Player.STATE_IDLE) {
                            player.prepare()
                        }
                        player.playWhenReady = true
                    } catch (e: Exception) {
                        Timber.w("FullScreenPlayerManager - Progress nudge failed for $videoMid: ${e.message}")
                    }
                    lastProgressAt = System.currentTimeMillis()
                    lastPosition = player.currentPosition
                    lastBufferedPosition = player.bufferedPosition
                }
            }
        }
    }

    /**
     * Load a video into the player (creates a new ExoPlayer)
     */
    private suspend fun loadVideo(videoMid: MimeiId, videoUrl: String, mediaType: MediaType, generation: Int) {
        val ctx = applicationContext ?: return

        try {
            // Resolve HLS URL to avoid trial-and-error (master.m3u8 → playlist.m3u8)
            val resolvedHlsUrl = if (mediaType == MediaType.HLS_VIDEO) {
                withContext(Dispatchers.IO) {
                    HlsUrlResolver.resolve(ctx, videoUrl)
                }
            } else null

            if (generation != loadGeneration) {
                Timber.d("FullScreenPlayerManager - Ignoring stale load completion for $videoMid")
                return
            }

            Timber.d("FullScreenPlayerManager - Creating new ExoPlayer (resolvedHls=${resolvedHlsUrl != null})")
            val newPlayer = createExoPlayer(
                ctx,
                videoUrl,
                mediaType,
                resolvedHlsUrl = resolvedHlsUrl,
                minBufferMs = FULLSCREEN_MIN_BUFFER_MS,
                maxBufferMs = FULLSCREEN_MAX_BUFFER_MS,
                bufferForPlaybackMs = FULLSCREEN_BUFFER_FOR_PLAYBACK_MS,
                bufferForPlaybackAfterRebufferMs = FULLSCREEN_BUFFER_AFTER_REBUFFER_MS,
                maxVideoWidth = null,
                maxVideoHeight = null,
                maxVideoBitrate = null
            )

            if (generation != loadGeneration) {
                newPlayer.release()
                Timber.d("FullScreenPlayerManager - Released stale player for $videoMid")
                return
            }

            switchToPlayer(videoMid, newPlayer)
            onVideoChanged?.invoke(videoMid, currentVideoIndex)

            Timber.d("FullScreenPlayerManager - Video player created and ready, starting playback")
        } catch (e: Exception) {
            Timber.e("FullScreenPlayerManager - Error loading video: ${e.message}")
            if (generation == loadGeneration) skipFailedVideo(videoMid)
        }
    }

    /**
     * Add listener for auto-advance on video end.
     * Removes any previously added auto-advance listener first to prevent accumulation.
     */
    private fun addAutoAdvanceListener(player: ExoPlayer) {
        // Remove previous listener from the old player (if different) or same player
        autoAdvanceListener?.let { oldListener ->
            // Remove from current player in case it's the same player being re-adopted
            player.removeListener(oldListener)
            // Also remove from the previous exoPlayer if it was different
            exoPlayer?.takeIf { it !== player }?.removeListener(oldListener)
        }

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Timber.d("FullScreenPlayerManager - Playback state changed: $playbackState")
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        // The list has already moved on when the user navigated while this
                        // video was still loading or playing; advancing again would skip one.
                        // Comparing the playing video with the list position replaces a flag
                        // that stayed set when the next video failed to load.
                        if (ownedFullScreenVideoMid == getCurrentVideoMid()) {
                            Timber.d("FullScreenPlayerManager - Video ended, auto-playing next video")
                            playNextVideo()
                        } else {
                            Timber.d("FullScreenPlayerManager - Video ended while navigation is pending")
                        }
                    }
                    Player.STATE_READY -> {
                        Timber.d("FullScreenPlayerManager - Video ready to play")
                    }
                    Player.STATE_BUFFERING -> {
                        Timber.d("FullScreenPlayerManager - Video buffering")
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (error.isExpectedNetworkPlaybackIssue()) {
                    Timber.w("FullScreenPlayerManager - Network playback issue: ${error.errorCodeName}")
                } else {
                    Timber.e(error, "FullScreenPlayerManager - Player error: ${error.message}")
                }
                // ExoPlayer has exhausted its load retries. Decide after every listener has
                // run: the HLS fallback listener may re-prepare this player with another URL.
                val failedMid = ownedFullScreenVideoMid ?: return
                scope.launch {
                    if (exoPlayer === player && player.playerError != null) skipFailedVideo(failedMid)
                }
            }
        }
        autoAdvanceListener = listener
        player.addListener(listener)
    }

    private fun protectCurrentWindow() {
        val videoList = currentVideoList ?: return
        if (videoList.isEmpty()) return

        val start = (currentVideoIndex - FULLSCREEN_PROTECTED_NEIGHBOR_COUNT).coerceAtLeast(0)
        val end = (currentVideoIndex + FULLSCREEN_PROTECTED_NEIGHBOR_COUNT).coerceAtMost(videoList.lastIndex)
        val protectedMids = (start..end).map { videoList[it].first }
        VideoManager.protectVideosForFullScreen(protectedMids)
    }

    private fun isVideoType(mediaType: MediaType?): Boolean {
        return mediaType == MediaType.Video || mediaType == MediaType.HLS_VIDEO
    }

    private fun prepareClaimedPlayer(player: ExoPlayer) {
        try {
            when (player.playbackState) {
                Player.STATE_IDLE -> player.prepare()
                Player.STATE_ENDED -> {
                    player.seekTo(0)
                    player.prepare()
                }
            }
            player.volume = 1f
            player.playWhenReady = false
        } catch (e: Exception) {
            Timber.w("FullScreenPlayerManager - Error preparing claimed player: ${e.message}")
        }
    }
    
    /**
     * Get the current ExoPlayer instance
     */
    fun getCurrentPlayer(): ExoPlayer? = exoPlayer
    
    /**
     * Get the current video mid
     */
    fun getCurrentVideoMid(): MimeiId? = currentVideoList?.getOrNull(currentVideoIndex)?.first
    
    /**
     * Get the current video index
     */
    fun getCurrentIndex(): Int = currentVideoIndex
    
    /**
     * Get the total number of videos in the current list
     */
    fun getTotalVideos(): Int = currentVideoList?.size ?: 0
    
    /**
     * Get the current video list (from VideoPlaybackCoordinator)
     */
    fun getVideoList(): List<Pair<MimeiId, MediaType>>? = currentVideoList
    
    /**
     * Set callback for when video changes
     */
    fun setOnVideoChanged(callback: (MimeiId, Int) -> Unit) {
        onVideoChanged = callback
    }
    
    /**
     * Set callback run when the list moves on to the next video, before the next
     * player replaces the outgoing one.
     */
    fun setOnAdvancingToNext(callback: suspend () -> Unit) {
        onAdvancingToNext = callback
    }

    /**
     * Set callback for player state changes
     */
    fun setOnPlayerStateChanged(callback: (PlayerState) -> Unit) {
        onPlayerStateChanged = callback
    }
    
    /**
     * Clean up resources
     */
    fun cleanup() {
        Timber.d("FullScreenPlayerManager - Cleaning up resources")
        resetNextVideoWarmup()

        exoPlayer?.let { player ->
            autoAdvanceListener?.let { player.removeListener(it) }
            player.playWhenReady = false
            player.pause()
            player.clearVideoSurface()
            player.stop()
            player.clearMediaItems()
            player.release()
        }
        progressMonitorJob?.cancel()
        progressMonitorJob = null
        autoAdvanceListener = null
        exoPlayer = null
        _playerFlow.value = null
        ownedFullScreenVideoMid?.let { VideoManager.clearVideoInFullScreen(it) }
        VideoManager.clearFullScreenProtectedVideos()
        ownedFullScreenVideoMid = null
        currentVideoList = null
        explicitVideoUrlMap = emptyMap()
        videoBaseUrlMap = emptyMap()
        currentVideoIndex = 0
        loadGeneration += 1
        loadingVideoMid = null
        applicationContext = null
        onVideoChanged = null
        onPlayerStateChanged = null
        onAdvancingToNext = null
    }
    
    /**
     * Check if the player is initialized
     */
    fun isInitialized(): Boolean = exoPlayer != null
}

/**
 * Player state for callbacks
 */
data class PlayerState(
    val isPlaying: Boolean,
    val currentPosition: Long,
    val duration: Long,
    val bufferedPosition: Long
)
