package us.fireshare.tweet.widget

import android.graphics.Bitmap
import android.view.TextureView
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import timber.log.Timber
import us.fireshare.tweet.HproseInstance.preferenceHelper
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight video preview composable using XML PlayerView layout.
 * All mutable state and error handling logic is extracted into [VideoPreviewState].
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPreview(
    url: String?,
    modifier: Modifier,
    index: Int,
    autoPlay: Boolean = false,
    inPreviewGrid: Boolean = true,
    callback: (Int) -> Unit,
    videoMid: MimeiId? = null,
    videoType: MediaType? = null,
    onLoadComplete: (() -> Unit)? = null,
    onVideoCompleted: (() -> Unit)? = null,
    useIndependentMuteState: Boolean = false,
    enableTapToShowControls: Boolean = false,
    playbackTweetId: MimeiId? = null,
    playbackVideoId: String? = null,
    containerTopY: Float? = null,
    /** The video's uploaded poster image (its attachment's previewMid), if it has one. */
    posterMid: MimeiId? = null,
    /** The video's author, for the poster's route when the URL's node misses it. */
    ownerId: MimeiId? = null
) {
    val context = LocalContext.current
    val rootView = LocalView.current
    val retryScope = rememberCoroutineScope()
    val playerContainerRef = remember { AtomicReference<View?>() }

    // --- State holder (all mutable state lives here) ---
    val state = rememberVideoPreviewState(videoMid, useIndependentMuteState)
    var previousUrl by remember(videoMid) { mutableStateOf(url) }

    // --- Coordinator ---
    val coordinator = LocalVideoCoordinator.current
    val shouldUseCoordinator = playbackTweetId != null && videoMid != null
    val resolvedPlaybackVideoId = playbackVideoId ?: videoMid.orEmpty()
    val playerKey = playbackVideoId ?: videoMid
    val isInFullScreen = videoMid?.let { VideoManager.isVideoInFullScreen(it) } == true
    val shouldPlay = if (isInFullScreen) {
        false
    } else if (shouldUseCoordinator) {
        state.coordinatorWantsToPlay
    } else {
        autoPlay
    }
    val effectivelyVisible = if (isInFullScreen) {
        false
    } else if (shouldUseCoordinator) {
        state.isVideoVisible || shouldPlay
    } else {
        state.isVideoVisible
    }
    val playerGeneration = VideoManager.playerGenerations[playerKey] ?: 0
    val preloadGeneration = VideoManager.preloadGenerations[playerKey] ?: 0
    val hasWarmPlayer = playerKey?.let { VideoManager.hasWarmVideoPlayer(it) } == true
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val visibleToUser = effectivelyVisible && lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    // Retry once on re-entry, including foreground return, even for a video that
    // is visible but not the coordinator's primary video. Errors are not effect keys.
    LaunchedEffect(playerKey, visibleToUser) {
        if (visibleToUser && state.hasError) {
            state.manualRetry(context, url, videoType, retryScope, playerKey)
        }
    }

    LaunchedEffect(url) {
        val oldUrl = previousUrl
        val newUrl = url
        if (!oldUrl.isNullOrBlank() && !newUrl.isNullOrBlank() && oldUrl != newUrl) {
            state.retryCount = 0
            state.blockAutoPrepareAfterError = false
            state.isNetworkRecoveryInProgress = false
            state.hasError = false
            state.isLoading = true

            val retryKey = playerKey ?: videoMid
            val recovered = retryKey?.let {
                VideoManager.attemptVideoRecovery(context, it, newUrl, videoType)
            } == true
            if (!recovered && retryKey != null) {
                VideoManager.forceRecreatePlayer(context, retryKey, newUrl, videoType)
            }
        }
        previousUrl = newUrl
    }
    var resolvedHlsUrl by remember(url, videoType) {
        mutableStateOf(
            if (videoType == MediaType.HLS_VIDEO && url != null) {
                HlsUrlResolver.getCached(context, url)
            } else {
                null
            }
        )
    }
    LaunchedEffect(context, url, videoType) {
        if (videoType == MediaType.HLS_VIDEO && url != null && resolvedHlsUrl == null) {
            resolvedHlsUrl = HlsUrlResolver.resolve(context, url)
        }
    }
    val hlsUrlReady = videoType != MediaType.HLS_VIDEO || resolvedHlsUrl != null
    val shouldAcquirePlayer = !isInFullScreen && (
        !shouldUseCoordinator ||
            effectivelyVisible ||
            shouldPlay ||
            hasWarmPlayer
        ) && hlsUrlReady
    LaunchedEffect(
        playerKey,
        shouldAcquirePlayer,
        shouldPlay,
        effectivelyVisible,
        state.isVideoVisible,
        state.lastVisibilityRatio,
        hlsUrlReady,
        hasWarmPlayer,
        isInFullScreen,
        playerGeneration,
        preloadGeneration,
        resolvedHlsUrl
    ) {
        MediaLog.d("VideoLoading") {
            "Preview decision key=$playerKey mid=$videoMid type=$videoType acquire=$shouldAcquirePlayer " +
                "play=$shouldPlay visible=${state.isVideoVisible} effectiveVisible=$effectivelyVisible " +
                "ratio=${state.lastVisibilityRatio} " +
                "coordinator=$shouldUseCoordinator fullscreen=$isInFullScreen warm=$hasWarmPlayer " +
                "hlsReady=$hlsUrlReady resolvedHls=${resolvedHlsUrl?.substringAfterLast('/')} " +
                "playerGen=$playerGeneration preloadGen=$preloadGeneration urlPresent=${url != null}"
        }
    }

    // --- Coordinator command collection ---
    LaunchedEffect(videoMid, playbackTweetId, resolvedPlaybackVideoId, coordinator) {
        val currentVideoMid = videoMid
        val currentPlaybackTweetId = playbackTweetId
        if (currentVideoMid == null || currentPlaybackTweetId == null) {
            state.coordinatorWantsToPlay = false
            return@LaunchedEffect
        }
        state.coordinatorWantsToPlay = coordinator.shouldAutoPlay(
            currentVideoMid,
            currentPlaybackTweetId,
            resolvedPlaybackVideoId
        )
        coordinator.playbackCommands.collect { command ->
            when (command) {
                is VideoPlaybackCommand.ShouldPlayVideo ->
                    if (command.playbackVideoId == resolvedPlaybackVideoId && command.videoMid == currentVideoMid) {
                        MediaLog.d("VideoLoading") {
                            "Coordinator play command matched key=$playerKey mid=$currentVideoMid tweet=$currentPlaybackTweetId"
                        }
                        state.coordinatorWantsToPlay = true
                        // If this video becomes primary while in error, immediately retry.
                        // "Primary" reflects explicit user intent (tap) or coordinator focus.
                        if (state.hasError) {
                            state.manualRetry(context, url, videoType, retryScope, playerKey)
                        }
                    } else {
                        state.coordinatorWantsToPlay = false
                    }
                is VideoPlaybackCommand.ShouldPauseVideo ->
                    if (command.playbackVideoId == resolvedPlaybackVideoId) {
                        MediaLog.d("VideoLoading") {
                            "Coordinator pause command matched key=$playerKey mid=$currentVideoMid"
                        }
                        state.coordinatorWantsToPlay = false
                    }
                is VideoPlaybackCommand.ShouldStopVideo ->
                    if (command.playbackVideoId == resolvedPlaybackVideoId) {
                        MediaLog.d("VideoLoading") {
                            "Coordinator stop command matched key=$playerKey mid=$currentVideoMid"
                        }
                        state.coordinatorWantsToPlay = false
                    }
                VideoPlaybackCommand.ShouldStopAllVideos -> {
                    MediaLog.d("VideoLoading") {
                        "Coordinator stop-all command observed key=$playerKey mid=$currentVideoMid"
                    }
                    state.coordinatorWantsToPlay = false
                }
            }
        }
    }

    // --- Player acquisition and visibility ownership ---
    DisposableEffect(playerKey, shouldAcquirePlayer, playerGeneration) {
        if (playerKey != null && shouldAcquirePlayer) {
            MediaLog.d("VideoLoading") {
                "Mark active key=$playerKey mid=$videoMid generation=$playerGeneration"
            }
            VideoManager.markVideoActive(playerKey)
        }
        onDispose {
            if (playerKey != null && shouldAcquirePlayer) {
                MediaLog.d("VideoLoading") {
                    "Mark inactive key=$playerKey mid=$videoMid generation=$playerGeneration"
                }
                VideoManager.markVideoInactive(playerKey)
                VideoManager.cleanupInactivePlayersDeferred()
            }
        }
    }

    var wasManagerVisible by remember(playerKey, playerGeneration) { mutableStateOf(false) }
    LaunchedEffect(playerKey, playerGeneration, effectivelyVisible) {
        val key = playerKey ?: return@LaunchedEffect
        if (effectivelyVisible == wasManagerVisible) return@LaunchedEffect
        if (effectivelyVisible) {
            MediaLog.d("VideoLoading") { "Mark visible key=$key mid=$videoMid" }
            VideoManager.markVideoVisible(key)
        } else {
            MediaLog.d("VideoLoading") { "Mark not visible key=$key mid=$videoMid" }
            VideoManager.markVideoNotVisible(key)
        }
        wasManagerVisible = effectivelyVisible
    }

    DisposableEffect(playerKey, playerGeneration) {
        onDispose {
            val key = playerKey
            if (key != null && wasManagerVisible) {
                MediaLog.d("VideoLoading") { "Dispose mark not visible key=$key mid=$videoMid" }
                VideoManager.markVideoNotVisible(key)
                wasManagerVisible = false
            }
        }
    }

    // --- ExoPlayer (regenerated on force-recreate) ---
    val cachedPoster = if (videoMid != null) VideoManager.posterBitmaps[videoMid] else null
    // The uploaded poster covers the box until the player draws its first frame.
    LaunchedEffect(videoMid, posterMid, url) {
        if (videoMid != null && posterMid != null && url != null) {
            VideoManager.showUploadedPoster(context, videoMid, url, posterMid, ownerId, isVisible = true)
        }
    }
    val exoPlayer = remember(playerKey, playerGeneration, preloadGeneration, shouldAcquirePlayer, url, videoType, resolvedHlsUrl) {
        if (!shouldAcquirePlayer || url == null) {
            MediaLog.d("VideoLoading") {
                "No player acquired key=$playerKey mid=$videoMid acquire=$shouldAcquirePlayer urlPresent=${url != null}"
            }
            return@remember null
        }
        MediaLog.d("VideoLoading") {
            "Acquire player key=$playerKey mid=$videoMid type=$videoType resolvedHls=${resolvedHlsUrl?.substringAfterLast('/')}"
        }
        val player = if (playerKey != null) {
            VideoManager.getVideoPlayer(
                context,
                playerKey,
                url,
                videoType,
                resolvedHlsUrl,
                mediaMid = videoMid ?: playerKey
            )
        } else {
            createExoPlayer(context, url, videoType ?: MediaType.Video, resolvedHlsUrl = resolvedHlsUrl)
        }
        MediaLog.d("VideoLoading") {
            "Player acquired key=$playerKey mid=$videoMid state=${videoPreviewPlayerStateName(player.playbackState)} " +
                "playWhenReady=${player.playWhenReady} items=${player.mediaItemCount}"
        }
        player.repeatMode = Player.REPEAT_MODE_OFF
        player
    }

    // --- Lifecycle observer (pause/resume) ---
    val currentExoPlayer by rememberUpdatedState(exoPlayer)
    val currentShouldPlay by rememberUpdatedState(shouldPlay)
    val currentState by rememberUpdatedState(state)
    val currentPlayerKey by rememberUpdatedState(playerKey)
    val currentVideoMid by rememberUpdatedState(videoMid)
    val currentUrl by rememberUpdatedState(url)
    val currentVideoType by rememberUpdatedState(videoType)
    val currentShouldUseCoordinator by rememberUpdatedState(shouldUseCoordinator)
    val currentAutoPlay by rememberUpdatedState(autoPlay)
    val currentPlaybackTweetId by rememberUpdatedState(playbackTweetId)
    val currentResolvedPlaybackVideoId by rememberUpdatedState(resolvedPlaybackVideoId)
    val currentOnLoadComplete by rememberUpdatedState(onLoadComplete)
    val currentOnVideoCompleted by rememberUpdatedState(onVideoCompleted)
    val currentCoordinator by rememberUpdatedState(coordinator)

    DisposableEffect(
        lifecycleOwner,
        shouldUseCoordinator,
        videoMid,
        playbackTweetId,
        resolvedPlaybackVideoId,
        coordinator
    ) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP ->
                    currentExoPlayer?.playWhenReady = false
                Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_START -> {
                    var resumeShouldPlay = currentShouldPlay
                    if (shouldUseCoordinator) {
                        if (state.hasLastGeometry) {
                            val displayFrame = android.graphics.Rect()
                            rootView.getWindowVisibleDisplayFrame(displayFrame)
                            val visibleViewportTop = if (displayFrame.height() > 0) {
                                displayFrame.top.toFloat()
                            } else {
                                state.lastViewportTop
                            }
                            val visibleViewportBottom = if (displayFrame.height() > 0) {
                                displayFrame.bottom.toFloat()
                            } else {
                                state.lastViewportBottom
                            }
                            coordinator.updateVideoGeometry(
                                videoMid = videoMid,
                                playbackVideoId = resolvedPlaybackVideoId,
                                videoTop = state.lastVideoTop,
                                videoBottom = state.lastVideoBottom,
                                visibleViewportTop = visibleViewportTop,
                                visibleViewportBottom = visibleViewportBottom
                            )
                            coordinator.refreshViewportVisibilityFromGeometry()
                        } else {
                            coordinator.updateVideoVisibility(
                                videoMid,
                                playbackTweetId,
                                resolvedPlaybackVideoId,
                                state.lastVisibilityRatio
                            )
                        }
                        resumeShouldPlay = coordinator.shouldAutoPlay(
                            videoMid,
                            playbackTweetId,
                            resolvedPlaybackVideoId
                        )
                        state.coordinatorWantsToPlay = resumeShouldPlay
                    }
                    val vis = if (shouldUseCoordinator) (state.isVideoVisible || resumeShouldPlay) else state.isVideoVisible
                    if (vis && resumeShouldPlay) currentExoPlayer?.playWhenReady = true
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (shouldUseCoordinator) {
                coordinator.removeVideoGeometry(videoMid, resolvedPlaybackVideoId)
                coordinator.updateVideoVisibility(videoMid, playbackTweetId, resolvedPlaybackVideoId, 0f)
                // Nothing is registered any more, so the next layout must report at once.
                state.hasLastGeometry = false
            }
        }
    }

    var playerHasLoadedData by remember { mutableStateOf(false) }

    // --- Player listener (attach/detach with player) ---
    val playerListener = remember {
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val player = currentExoPlayer
                val activeState = currentState
                val activePlayerKey = currentPlayerKey
                val activeVideoMid = currentVideoMid
                val activeShouldPlay = currentShouldPlay
                val activeShouldUseCoordinator = currentShouldUseCoordinator
                MediaLog.d("VideoLoading") {
                    "Playback state key=$activePlayerKey mid=$activeVideoMid state=${videoPreviewPlayerStateName(playbackState)} " +
                        "play=$activeShouldPlay visible=${activeState.isVideoVisible} coordinatorWants=${activeState.coordinatorWantsToPlay} " +
                        "pos=${player?.currentPosition} buffered=${player?.bufferedPosition} duration=${player?.duration} " +
                        "playWhenReady=${player?.playWhenReady} isPlaying=${player?.isPlaying}"
                }
                if (playbackState == Player.STATE_READY && activeVideoMid != null) {
                    playerHasLoadedData = true
                    VideoManager.ensureVideoPoster(context, activeVideoMid, currentUrl, currentVideoType, null)
                }
                if (player == null) return
                val playbackVisible = if (activeShouldUseCoordinator) {
                    activeState.isVideoVisible || activeState.coordinatorWantsToPlay
                } else {
                    activeState.isVideoVisible
                }
                activeState.onPlaybackStateChanged(
                    playbackState, player, activeShouldUseCoordinator, currentAutoPlay,
                    playbackVisible, currentCoordinator, currentPlaybackTweetId,
                    currentResolvedPlaybackVideoId, currentOnLoadComplete, currentOnVideoCompleted
                )
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                MediaLog.d("VideoLoading") {
                    "isPlaying changed key=$currentPlayerKey mid=$currentVideoMid isPlaying=$isPlaying playWhenReady=${currentExoPlayer?.playWhenReady}"
                }
                currentState.isPlaying = isPlaying
                // Frames are actually rendering, so any loading/buffering flag left over from
                // an internal seek (e.g. the end-of-video auto-rewind) is stale — clear it.
                // onPlaybackStateChanged doesn't fire on replay-after-ended since the state
                // stays READY, so isLoading otherwise has no reliable reset point there.
                if (isPlaying) {
                    currentState.isLoading = false
                }
            }
            override fun onRenderedFirstFrame() {
                MediaLog.d("VideoLoading") {
                    "Rendered first frame key=$currentPlayerKey mid=$currentVideoMid"
                }
                playerHasLoadedData = true
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                MediaLog.d("VideoLoading") {
                    "Player error key=$currentPlayerKey mid=$currentVideoMid code=${error.errorCodeName} message=${error.message}"
                }
                currentState.onPlayerError(error, context, currentUrl, currentVideoType, retryScope, currentPlayerKey)
            }
        }
    }

    DisposableEffect(exoPlayer) {
        if (exoPlayer == null) {
            MediaLog.d("VideoLoading") { "No ExoPlayer bound key=$playerKey mid=$videoMid" }
            state.isLoading = false
            playerHasLoadedData = false
            onDispose { }
        } else {
            playerHasLoadedData = exoPlayer.hasLoadedVideoData()
            MediaLog.d("VideoLoading") {
                "Attach listener key=$playerKey mid=$videoMid state=${videoPreviewPlayerStateName(exoPlayer.playbackState)}"
            }
            exoPlayer.addListener(playerListener)
            when (exoPlayer.playbackState) {
                Player.STATE_READY -> {
                    playerHasLoadedData = true
                    state.observePlaybackProgress(
                        exoPlayer,
                        shouldPlay,
                        effectivelyVisible
                    )
                }
                Player.STATE_BUFFERING, Player.STATE_IDLE -> state.isLoading = true
            }
            onDispose {
                playerContainerRef.get()
                    ?.findViewById<PlayerView>(R.id.player_view)
                    ?.saveCurrentVideoFrame(videoMid)
                state.isPlaying = false
                playerHasLoadedData = false
                MediaLog.d("VideoLoading") { "Detach listener key=$playerKey mid=$videoMid" }
                exoPlayer.removeListener(playerListener)
            }
        }
    }

    // --- Playback state changes ---
    LaunchedEffect(state.isVideoVisible, shouldPlay, exoPlayer) {
        exoPlayer?.let {
            MediaLog.d("VideoLoading") {
                "Handle playback change key=$playerKey mid=$videoMid state=${videoPreviewPlayerStateName(it.playbackState)} " +
                    "play=$shouldPlay effectiveVisible=$effectivelyVisible playWhenReady=${it.playWhenReady}"
            }
            state.handlePlaybackStateChange(it, shouldPlay, effectivelyVisible, playerKey)
        }
    }

    LaunchedEffect(exoPlayer, shouldPlay, effectivelyVisible, url, videoType) {
        val player = exoPlayer ?: return@LaunchedEffect
        while (true) {
            if (player.hasLoadedVideoData()) {
                playerHasLoadedData = true
            }
            state.observePlaybackProgress(
                player,
                shouldPlay,
                effectivelyVisible
            )
            delay(500L)
        }
    }

    // --- Mute state ---
    LaunchedEffect(state.isMuted, playerGeneration, exoPlayer) {
        if (exoPlayer == null) return@LaunchedEffect
        try {
            exoPlayer.volume = if (state.isMuted) 0f else 1f
            if (!useIndependentMuteState) preferenceHelper.setSpeakerMute(state.isMuted)
        } catch (e: Exception) {
            Timber.e("VideoPreview - Error setting volume: ${e.message}")
        }
    }

    LaunchedEffect(useIndependentMuteState) {
        if (useIndependentMuteState) return@LaunchedEffect
        preferenceHelper.speakerMuteFlow.collect { globalMuteState ->
            if (state.isMuted != globalMuteState) state.isMuted = globalMuteState
        }
    }

    // --- Auto-hide controls ---
    LaunchedEffect(state.showControls) {
        if (state.showControls && enableTapToShowControls) {
            delay(2000)
            state.showControls = false
        }
    }

    var showLoadingSpinner by remember { mutableStateOf(false) }
    LaunchedEffect(state.isLoading, shouldAcquirePlayer, shouldPlay) {
        val shouldShowSpinner = state.isLoading && shouldAcquirePlayer && shouldPlay
        MediaLog.d("VideoLoading") {
            "Loading flag key=$playerKey mid=$videoMid isLoading=${state.isLoading} " +
                "acquire=$shouldAcquirePlayer play=$shouldPlay showSpinner=$shouldShowSpinner"
        }
        if (shouldShowSpinner) {
            delay(500)
            showLoadingSpinner = true
        } else {
            showLoadingSpinner = false
        }
    }

    // --- XML PlayerView layout ---
    AndroidView(
        factory = { ctx ->
            LayoutInflater.from(ctx).inflate(R.layout.video_player_view, null).apply {
                playerContainerRef.set(this)
                val playerView = findViewById<PlayerView>(R.id.player_view)
                playerView.player = exoPlayer
                findViewById<ImageButton>(R.id.retry_button).setOnClickListener {
                    // This listener is installed once, so it has to read the address that is
                    // current when it is tapped. Capturing `url` here retried whatever the
                    // author route was when the view was first built — which, for the error
                    // this button exists to clear, is exactly the address that failed.
                    currentState.manualRetry(
                        ctx,
                        currentUrl,
                        currentVideoType,
                        retryScope,
                        currentPlayerKey
                    )
                }
                if (enableTapToShowControls) {
                    playerView.useController = true
                    playerView.controllerAutoShow = false
                    playerView.controllerShowTimeoutMs = 3000
                    // The stock listener drives the player without telling the coordinator: a
                    // play would leave the current primary playing alongside this video, and a
                    // pause would be undone the next time the coordinator replays its primary.
                    findViewById<View>(androidx.media3.ui.R.id.exo_play_pause).setOnClickListener {
                        val player = playerView.player
                        val mid = currentVideoMid
                        val tweetId = currentPlaybackTweetId
                        if (mid != null && tweetId != null) {
                            if (Util.shouldShowPlayButton(player)) {
                                currentCoordinator.requestPlay(mid, tweetId, currentResolvedPlaybackVideoId)
                            } else {
                                currentCoordinator.requestPause(mid, currentResolvedPlaybackVideoId)
                            }
                        }
                        Util.handlePlayPauseButtonAction(player)
                        playerView.showController() // Restart the hide timeout, as the stock listener does.
                    }
                } else {
                    playerView.setOnClickListener { callback(index) }
                }
            }
        },
        update = { view ->
            playerContainerRef.set(view)
            val playerView = view.findViewById<PlayerView>(R.id.player_view)
            if (playerView.player !== exoPlayer) {
                playerView.saveCurrentVideoFrame(videoMid)
                playerHasLoadedData = false
                playerView.player = exoPlayer
            }

            val posterView = view.findViewById<ImageView>(R.id.video_poster)
            if (exoPlayer?.hasLoadedVideoData() == true) {
                playerHasLoadedData = true
            }
            val showPoster = cachedPoster != null &&
                (exoPlayer == null || !playerHasLoadedData)
            if (showPoster) {
                posterView.setImageBitmap(cachedPoster)
                posterView.visibility = View.VISIBLE
            } else {
                posterView.visibility = View.GONE
            }

            val playTarget = view.findViewById<View>(R.id.play_button_touch_target)
            val playBtn = view.findViewById<ImageView>(R.id.play_button)
            playTarget.setOnClickListener {
                if (exoPlayer?.playbackState == Player.STATE_ENDED) {
                    exoPlayer.seekTo(0)
                }
                if (videoMid != null && playbackTweetId != null) {
                    coordinator.requestPlay(videoMid, playbackTweetId, resolvedPlaybackVideoId)
                } else {
                    exoPlayer?.playWhenReady = true
                }
            }

            val showPlayButton = !enableTapToShowControls && !shouldPlay && !state.isPlaying && !state.hasError
            if (showPlayButton && playTarget.visibility != View.VISIBLE) {
                playTarget.alpha = 1f
                playTarget.visibility = View.VISIBLE
            } else if (!showPlayButton && playTarget.visibility == View.VISIBLE) {
                playTarget.animate().alpha(0f).setDuration(300).withEndAction {
                    playTarget.visibility = View.GONE
                }.start()
            }
            if (showPlayButton) {
                val density = view.resources.displayMetrics.density
                val playBgDrawable = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.argb(87, 0, 0, 0))
                    setStroke(
                        (1f * density).toInt().coerceAtLeast(1),
                        android.graphics.Color.argb(115, 255, 255, 255)
                    )
                }
                playBtn.background = playBgDrawable
                playBtn.setColorFilter(android.graphics.Color.WHITE)
                playBtn.alpha = 0.78f
            }

            view.findViewById<ProgressBar>(R.id.loading_spinner).visibility =
                if (showLoadingSpinner) View.VISIBLE else View.GONE

            val errorView = view.findViewById<LinearLayout>(R.id.error_view)
            errorView.visibility = if (state.hasError) View.VISIBLE else View.GONE
        },
        modifier = modifier
            .clipToBounds()
            .onGloballyPositioned { layoutCoordinates ->
                val now = System.currentTimeMillis()
                val totalHeight = layoutCoordinates.size.height.toFloat()
                val displayFrame = android.graphics.Rect()
                rootView.getWindowVisibleDisplayFrame(displayFrame)
                val windowPos = layoutCoordinates.positionInWindow()
                val measuredVisibilityRatio = if (totalHeight > 0) {
                    val videoTop = windowPos.y
                    val videoBottom = videoTop + totalHeight
                    val visibleTop = kotlin.math.max(displayFrame.top.toFloat(), videoTop)
                    val visibleBottom = kotlin.math.min(displayFrame.bottom.toFloat(), videoBottom)
                    val visibleHeight = kotlin.math.max(0f, visibleBottom - visibleTop)
                    (visibleHeight / totalHeight).coerceIn(0f, 1f)
                } else 0f
                val previousVisibilityRatio = state.lastVisibilityRatio
                val newVisibility = measuredVisibilityRatio > 0f
                // Report both hysteresis boundaries immediately; throttling the 40%
                // crossing would leave an outgoing primary playing past its stop threshold.
                val crossedVisibilityThreshold =
                    (previousVisibilityRatio >= VideoPlaybackCoordinator.VISIBILITY_THRESHOLD) !=
                        (measuredVisibilityRatio >= VideoPlaybackCoordinator.VISIBILITY_THRESHOLD) ||
                    (previousVisibilityRatio >= VideoPlaybackCoordinator.KEEP_PLAYING_VISIBILITY_THRESHOLD) !=
                        (measuredVisibilityRatio >= VideoPlaybackCoordinator.KEEP_PLAYING_VISIBILITY_THRESHOLD)
                val shouldReportImmediately =
                    !state.hasLastGeometry ||
                        state.isVideoVisible != newVisibility ||
                        crossedVisibilityThreshold
                val timeSinceLastUpdate = now - state.lastVisibilityUpdate
                if (!shouldReportImmediately && timeSinceLastUpdate < state.visibilityUpdateThrottleMs) {
                    return@onGloballyPositioned
                }
                if (shouldReportImmediately) {
                    MediaLog.d("VideoLoading") {
                        "Visibility geometry key=$playerKey mid=$videoMid ratio=$measuredVisibilityRatio " +
                            "was=${state.lastVisibilityRatio} visible=$newVisibility " +
                            "crossedThreshold=$crossedVisibilityThreshold"
                    }
                }
                state.lastVisibilityUpdate = now
                if (state.isVideoVisible != newVisibility) {
                    state.isVideoVisible = newVisibility
                }
                state.lastVisibilityRatio = measuredVisibilityRatio
                if (videoMid != null && playbackTweetId != null) {
                    state.hasLastGeometry = true
                    state.lastVideoTop = windowPos.y
                    state.lastVideoBottom = windowPos.y + totalHeight
                    state.lastViewportTop = displayFrame.top.toFloat()
                    state.lastViewportBottom = displayFrame.bottom.toFloat()
                    coordinator.updateVideoGeometry(
                        videoMid = videoMid,
                        playbackVideoId = resolvedPlaybackVideoId,
                        videoTop = state.lastVideoTop,
                        videoBottom = state.lastVideoBottom,
                        visibleViewportTop = state.lastViewportTop,
                        visibleViewportBottom = state.lastViewportBottom
                    )
                }
            }
            .then(if (enableTapToShowControls) Modifier else Modifier.clickable { callback(index) })
    )
}

private fun PlayerView.saveCurrentVideoFrame(videoMid: MimeiId?) {
    if (videoMid == null) return
    val player = player ?: return
    val currentPosition = try {
        player.currentPosition
    } catch (_: Exception) {
        return
    }
    val playbackState = try {
        player.playbackState
    } catch (_: Exception) {
        return
    }
    if (playbackState == Player.STATE_IDLE || !player.hasLoadedVideoData()) return
    val textureView = videoSurfaceView as? TextureView ?: return
    if (textureView.width <= 0 || textureView.height <= 0 || !textureView.isAvailable) return

    val maxDimension = 640
    val largerDimension = maxOf(textureView.width, textureView.height)
    val scale = if (largerDimension > maxDimension) {
        maxDimension.toFloat() / largerDimension.toFloat()
    } else {
        1f
    }
    val targetWidth = (textureView.width * scale).toInt().coerceAtLeast(1)
    val targetHeight = (textureView.height * scale).toInt().coerceAtLeast(1)

    val bitmap = try {
        Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also { target ->
            textureView.getBitmap(target)
        }
    } catch (e: Exception) {
        MediaLog.d("VideoLoading") {
            "Save video frame failed mid=$videoMid message=${e.message}"
        }
        null
    } ?: return

    VideoManager.saveVideoPoster(videoMid, bitmap)
    MediaLog.d("VideoLoading") {
        "Saved video frame poster mid=$videoMid size=${bitmap.width}x${bitmap.height} pos=$currentPosition"
    }
}

private fun Player.hasLoadedVideoData(): Boolean {
    return try {
        playbackState == Player.STATE_READY ||
            playbackState == Player.STATE_ENDED ||
            currentPosition > 0L ||
            bufferedPosition > currentPosition
    } catch (_: Exception) {
        false
    }
}

private fun videoPreviewPlayerStateName(state: Int): String = when (state) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> "UNKNOWN($state)"
}
