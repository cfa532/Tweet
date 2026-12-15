package us.fireshare.tweet.widget

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MediaItem
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.navigation.SharedViewModel
import us.fireshare.tweet.service.OrientationManager
import us.fireshare.tweet.tweet.BookmarkButton
import us.fireshare.tweet.tweet.CommentButton
import us.fireshare.tweet.tweet.LikeButton
import us.fireshare.tweet.tweet.RetweetButton
import us.fireshare.tweet.tweet.ShareButton
import us.fireshare.tweet.viewmodel.TweetFeedViewModel
import us.fireshare.tweet.viewmodel.TweetViewModel
import kotlin.coroutines.resume
import kotlin.math.abs

/** Same length as the iOS fullscreen push to the next video. */
private const val NEXT_VIDEO_PUSH_MS = 500

/** The old frame shrinks to this size as it is pushed up, as on iOS. */
private const val OUTGOING_FRAME_END_SCALE = 0.8f

/**
 * Independent fullscreen video player that automatically progresses through videos in a tweet list.
 * Uses the FullScreenPlayerManager singleton for video management.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RequiresApi(Build.VERSION_CODES.R)
@Composable
fun IndependentFullScreenPlayer(
    startIndex: Int,
    modifier: Modifier = Modifier,
    tappedMediaIndex: Int = startIndex,
    tappedVideoMid: MimeiId? = null,
    fallbackMediaItems: List<MediaItem> = emptyList(),
    tappedTweet: Tweet? = null, // The tweet that was actually tapped
    parentEntry: NavBackStackEntry,
    onClose: () -> Unit,
    onHorizontalSwipe: ((Int) -> Unit)? = null,
    onDismissDrag: (Float) -> Unit = {}
) {
    val context = LocalContext.current

    // Use the video list from FullScreenPlayerManager (synced by the coordinator when video was tapped)
    val fullScreenVideoList = FullScreenPlayerManager.getVideoList()
    val requestedVideoMid = tappedVideoMid ?: if (tappedTweet != null) {
        // Find the video mid from the tapped tweet's attachments
        tappedTweet.attachments?.firstOrNull { attachment ->
            val mediaType = inferMediaTypeFromAttachment(attachment)
            mediaType == MediaType.Video || mediaType == MediaType.HLS_VIDEO
        }?.mid
    } else {
        null
    }
    val fallbackVideoList = remember(fallbackMediaItems) {
        fallbackMediaItems
            .filter { it.type == MediaType.Video || it.type == MediaType.HLS_VIDEO }
            .map { it.mid to (it.type ?: MediaType.Video) }
    }
    val managerHasRequestedVideo = requestedVideoMid != null &&
        fullScreenVideoList?.any { it.first == requestedVideoMid } == true
    val actualVideoList = if (managerHasRequestedVideo) {
        fullScreenVideoList.orEmpty()
    } else {
        fallbackVideoList
    }
    val actualStartIndex = requestedVideoMid?.let { videoMid ->
        actualVideoList.indexOfFirst { it.first == videoMid }
    }?.takeIf { it >= 0 } ?: startIndex.coerceIn(0, actualVideoList.lastIndex.coerceAtLeast(0))
    val initializationKey = requestedVideoMid
        ?: "${fallbackVideoList.joinToString("|") { it.first }}:$tappedMediaIndex:$startIndex"
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    
    var showControls by remember { mutableStateOf(false) }
    var currentTweet by remember { mutableStateOf<Tweet?>(tappedTweet) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var totalVideos by remember { mutableIntStateOf(0) }
    var verticalDragOffset by remember { mutableFloatStateOf(0f) }
    var videoScale by remember { mutableFloatStateOf(1f) }
    var videoOffset by remember { mutableFloatStateOf(0f) }
    var isClosing by remember { mutableStateOf(false) }
    var shouldResumeAfterLifecyclePause by remember { mutableStateOf(false) }
    var initializedKey by remember { mutableStateOf<String?>(null) }

    // All exit gestures share one latch until the destination is disposed.
    val closePlayer: () -> Unit = {
        if (!isClosing) {
            isClosing = true
            onClose()
        }
    }
    
    // Initialize the singleton player
    LaunchedEffect(actualVideoList, actualStartIndex, managerHasRequestedVideo, fallbackMediaItems, tappedMediaIndex, initializationKey) {
        if (actualVideoList.isEmpty()) return@LaunchedEffect
        if (initializedKey == initializationKey) return@LaunchedEffect
        initializedKey = initializationKey

        if (requestedVideoMid != null) {
            Timber.d("IndependentFullScreenPlayer - Requested video $requestedVideoMid resolved to index $actualStartIndex")
        } else {
            Timber.d("IndependentFullScreenPlayer - No requested video, using startIndex: $actualStartIndex")
        }
        Timber.d("IndependentFullScreenPlayer - Initializing with ${actualVideoList.size} videos, start index: $actualStartIndex")
        Timber.d("IndependentFullScreenPlayer - Tapped tweet: ${tappedTweet?.mid}")
        
        FullScreenPlayerManager.initialize(context)
        
        // Set the video list
        Timber.d("IndependentFullScreenPlayer - Setting video list with ${actualVideoList.size} videos")
        if (!managerHasRequestedVideo && fallbackMediaItems.isNotEmpty()) {
            FullScreenPlayerManager.setVideoListFromMediaItems(
                mediaItems = fallbackMediaItems,
                startMediaIndex = tappedMediaIndex,
                startPlayback = true
            )
        } else {
            FullScreenPlayerManager.setVideoList(actualVideoList, actualStartIndex)
        }
        
        // Set up callbacks
        FullScreenPlayerManager.setOnVideoChanged { videoMid, index ->
            Timber.d("IndependentFullScreenPlayer - Video changed to index $index: $videoMid")
            // For now, keep using tappedTweet for actions if we don't have per-video tweet mapping
            // TODO: Map videoMid to the correct Tweet instance for accurate context
            currentIndex = index
            totalVideos = FullScreenPlayerManager.getTotalVideos()
        }
        
        // Set initial values
        val currentVideoMid = FullScreenPlayerManager.getCurrentVideoMid()
        // Keep using tappedTweet as the current tweet context for now
        currentIndex = FullScreenPlayerManager.getCurrentIndex()
        totalVideos = FullScreenPlayerManager.getTotalVideos()
    }
    
    // Reactively observe player changes via StateFlow instead of polling every 100ms
    val exoPlayer by FullScreenPlayerManager.playerFlow.collectAsState()

    // Push to the next video: the outgoing frame is frozen in an image that slides up
    // while the video view, now showing the next video, slides in from below. One
    // surface plays one video, so the outgoing page can only be a still copy.
    var videoView by remember { mutableStateOf<ZoomableVideoPlayerView?>(null) }
    var outgoingFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    val pushProgress = remember { Animatable(1f) }

    LaunchedEffect(Unit) {
        // Runs before the next player is created or claimed: once the outgoing player is
        // released its frame can no longer be copied (PixelCopy reports no data).
        FullScreenPlayerManager.setOnAdvancingToNext {
            if (outgoingFrame == null) {
                outgoingFrame = videoView?.copyDisplayedFrame()?.asImageBitmap()
                pushProgress.snapTo(0f)
            }
        }
    }

    LaunchedEffect(exoPlayer) {
        val player = exoPlayer ?: return@LaunchedEffect
        if (outgoingFrame == null) return@LaunchedEffect
        // Slow nodes can take seconds; the frozen frame stays until there is something to push in.
        player.awaitRenderedFirstFrame()
        pushProgress.animateTo(1f, tween(NEXT_VIDEO_PUSH_MS, easing = FastOutSlowInEasing))
        outgoingFrame = null
    }

    // Handle immersive mode and allow rotation during fullscreen
    LaunchedEffect(Unit) {
        activity?.let { act ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val controller = act.window.insetsController
                controller?.hide(android.view.WindowInsets.Type.systemBars())
                controller?.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                @Suppress("DEPRECATION")
                act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
            OrientationManager.allowRotation(act)
        }
    }
    
    // Pause fullscreen playback when app goes to background
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer?.let { player ->
                    Timber.d("IndependentFullScreenPlayer - Lifecycle ${event.name}, pausing fullscreen video")
                    shouldResumeAfterLifecyclePause = player.isPlaying || player.playWhenReady
                    player.playWhenReady = false
                    player.pause()
                }
            } else if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                exoPlayer?.let { player ->
                    if (shouldResumeAfterLifecyclePause && player.playbackState != Player.STATE_ENDED) {
                        Timber.d("IndependentFullScreenPlayer - Lifecycle ${event.name}, resuming fullscreen video")
                        player.playWhenReady = true
                    }
                    shouldResumeAfterLifecyclePause = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    
    // Cleanup immersive mode and restore portrait on dispose
    DisposableEffect(Unit) {
        onDispose {
            activity?.let { act ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    act.window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
                } else {
                    @Suppress("DEPRECATION")
                    act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                }
                OrientationManager.lockToPortrait(act)
            }
        }
    }
    
    Box(
        modifier = modifier
            .fillMaxSize()
    ) {
        // Video player view with gesture-based scaling
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = videoScale
                    scaleY = videoScale
                    val pushOffset = if (outgoingFrame != null) (1f - pushProgress.value) * size.height else 0f
                    translationY = videoOffset + pushOffset
                },
            factory = {
                ZoomableVideoPlayerView(context).also { videoView = it }.apply {
                    useController = true
                    controllerAutoShow = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setKeepContentOnPlayerReset(true)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility ->
                            val isVisible = visibility == android.view.View.VISIBLE
                            if (showControls != isVisible) {
                                showControls = isVisible
                            }
                        }
                    )
                }
            },
            update = { playerView ->
                // Keep letterboxing transparent; the browser owns the stationary dim layer.
                playerView.setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                // Update the player when exoPlayer changes
                playerView.player = exoPlayer
                playerView.onNavigationCancel = {
                    verticalDragOffset = 0f
                    onDismissDrag(0f)
                    videoScale = 1f
                    videoOffset = 0f
                }
                playerView.onNavigationDrag = { dx, dy ->
                    verticalDragOffset = if (abs(dy) > abs(dx)) dy else 0f
                    onDismissDrag(verticalDragOffset.coerceAtLeast(0f))
                    val shrinkDistance = if (verticalDragOffset < 0) 1000f else 800f
                    videoScale = (1f - abs(verticalDragOffset) / shrinkDistance).coerceAtLeast(0.8f)
                    videoOffset = verticalDragOffset / 2f
                }
                playerView.onNavigationEnd = { dx, dy ->
                    if (!isClosing) {
                        if (abs(dx) > abs(dy) && abs(dx) > 100f) {
                            onHorizontalSwipe?.invoke(if (dx > 0) -1 else 1)
                        } else if (abs(dy) > abs(dx) && abs(dy) > 150f) {
                            if (dy > 300f || totalVideos == 1) {
                                closePlayer()
                            } else if (dy < 0) {
                                FullScreenPlayerManager.playNextVideo()
                            }
                        }
                    }
                    playerView.onNavigationCancel()
                }
            },
            onRelease = { it.player = null }
        )

        outgoingFrame?.let { frame ->
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val progress = pushProgress.value
                        translationY = -progress * size.height
                        scaleX = 1f - progress * (1f - OUTGOING_FRAME_END_SCALE)
                        scaleY = scaleX
                    }
            )
        }
        
        // Video information overlay
        val controlsAlpha by animateFloatAsState(
            targetValue = if (showControls) 1f else 0f,
            animationSpec = tween(durationMillis = 300),
            label = "controls_alpha"
        )
        
        if (showControls && currentTweet != null) {
            VideoInfoOverlay(
                tweet = currentTweet!!,
                currentIndex = currentIndex,
                totalVideos = totalVideos,
                onClose = closePlayer,
                onNext = { FullScreenPlayerManager.playNextVideo() },
                onPrevious = { FullScreenPlayerManager.playPreviousVideo() },
                parentEntry = parentEntry,
                modifier = Modifier.alpha(controlsAlpha)
            )
        }
        // Native controller visibility is the only clock for this button, so it
        // stays available while the user interacts with playback controls.
        if (showControls) {
            IconButton(
                onClick = closePlayer,
                enabled = !isClosing,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(16.dp)
                    .size(48.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.close),
                    tint = Color.White
                )
            }
        }
    }
    
    // Autoplay when entering fullscreen
    LaunchedEffect(exoPlayer) {
        exoPlayer?.let { player ->
            // Wait a bit for player to be ready, then autoplay
            kotlinx.coroutines.delay(200)
            if (player.playbackState == androidx.media3.common.Player.STATE_READY) {
                Timber.d("IndependentFullScreenPlayer - Player ready, autoplaying")
                player.playWhenReady = true
            } else {
                // If not ready yet, wait and try again
                kotlinx.coroutines.delay(300)
                if (player.playbackState == androidx.media3.common.Player.STATE_READY) {
                    Timber.d("IndependentFullScreenPlayer - Player ready after delay, autoplaying")
                    player.playWhenReady = true
                }
            }
        }
    }
    
    // Cleanup on dispose
    DisposableEffect(Unit) {
        onDispose {
            Timber.d("IndependentFullScreenPlayer - Disposing, stopping playback and cleaning up manager")
            // Stop playback before cleanup
            exoPlayer?.pause()
            exoPlayer?.playWhenReady = false
            FullScreenPlayerManager.cleanup()
        }
    }
}

/** Copies the frame now on the video surface, or null when there is none to copy. */
private suspend fun PlayerView.copyDisplayedFrame(): Bitmap? {
    val surfaceView = videoSurfaceView as? SurfaceView ?: return null
    if (surfaceView.width == 0 || surfaceView.height == 0 || !surfaceView.holder.surface.isValid) return null
    val bitmap = Bitmap.createBitmap(surfaceView.width, surfaceView.height, Bitmap.Config.ARGB_8888)
    return suspendCancellableCoroutine { continuation ->
        PixelCopy.request(surfaceView, bitmap, { result ->
            continuation.resume(if (result == PixelCopy.SUCCESS) bitmap else null)
        }, Handler(Looper.getMainLooper()))
    }
}

private suspend fun Player.awaitRenderedFirstFrame() = suspendCancellableCoroutine { continuation ->
    val listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            removeListener(this)
            continuation.resume(Unit)
        }
    }
    addListener(listener)
    continuation.invokeOnCancellation { removeListener(listener) }
}

@Composable
private fun VideoInfoOverlay(
    tweet: Tweet,
    currentIndex: Int,
    totalVideos: Int,
    onClose: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    parentEntry: NavBackStackEntry,
    modifier: Modifier = Modifier
) {
    // TweetViewModel for action buttons, scoped to the same NavBackStackEntry
    val viewModel = hiltViewModel<TweetViewModel, TweetViewModel.TweetViewModelFactory>(
        parentEntry,
        key = tweet.mid
    ) { factory ->
        factory.create(tweet)
    }

    Box(
        modifier = modifier.fillMaxSize()
    ) {
        // Tweet action buttons row – floated above the native progress bar
        // Use slightly transparent white so they blend with fullscreen controls
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 16.dp, bottom = 72.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val actionColor = Color.White.copy(alpha = 0.7f)
            CommentButton(viewModel, color = actionColor)
            RetweetButton(viewModel, color = actionColor)
            LikeButton(viewModel, color = actionColor)
            BookmarkButton(viewModel, color = actionColor)
            ShareButton(viewModel, color = actionColor)
        }
    }
}

/**
 * Fetch tweets from current context (feed, bookmarks, favorites, etc.)
 * This implementation accesses the current navigation context to get the appropriate tweet list
 */
@Composable
private fun fetchTweetsFromCurrentContext(
    currentTweet: Tweet,
    navController: NavController
): List<Tweet> {
    val context = LocalContext.current
    
    // Get current navigation route to determine context
    val currentRoute = navController.currentBackStackEntry?.destination?.route
    
    Timber.d("IndependentFullScreenPlayer - Current route: $currentRoute")
    Timber.d("IndependentFullScreenPlayer - Fetching context for tweet: ${currentTweet.mid}")
    
    return when {
        // If we're in MediaViewer, we need to get the parent context
        currentRoute?.contains("MediaViewer") == true -> {
            fetchTweetsFromParentContext(currentTweet, navController)
        }
        // If we're in a specific screen, try to get tweets from that context
        else -> {
            fetchTweetsFromScreenContext(currentTweet, currentRoute, context)
        }
    }
}

/**
 * Fetch tweets from parent context when in MediaViewer
 */
@Composable
private fun fetchTweetsFromParentContext(
    currentTweet: Tweet,
    navController: NavController
): List<Tweet> {
    // Get the previous entry to understand where we came from
    val previousEntry = navController.previousBackStackEntry
    val previousRoute = previousEntry?.destination?.route
    
    Timber.d("IndependentFullScreenPlayer - Previous route: $previousRoute")
    
    return when {
        previousRoute?.contains("TweetFeed") == true -> {
            // We came from tweet feed - get tweets from TweetFeedViewModel
            fetchTweetsFromFeed(currentTweet)
        }
        previousRoute?.contains("Bookmarks") == true -> {
            // We came from bookmarks - get tweets from UserViewModel bookmarks
            fetchTweetsFromBookmarks(currentTweet)
        }
        previousRoute?.contains("Favorites") == true -> {
            // We came from favorites - get tweets from UserViewModel favorites
            fetchTweetsFromFavorites(currentTweet)
        }
        previousRoute?.contains("UserProfile") == true -> {
            // We came from user profile - get tweets from UserViewModel tweets
            fetchTweetsFromUserProfile(currentTweet)
        }
        else -> {
            // Default fallback - return just current tweet
            Timber.d("IndependentFullScreenPlayer - Unknown context, returning single tweet")
            listOf(currentTweet)
        }
    }
}

/**
 * Fetch tweets from specific screen context
 */
@Composable
private fun fetchTweetsFromScreenContext(
    currentTweet: Tweet,
    currentRoute: String?,
    context: Context
): List<Tweet> {
    return when {
        currentRoute?.contains("TweetFeed") == true -> {
            fetchTweetsFromFeed(currentTweet)
        }
        currentRoute?.contains("Bookmarks") == true -> {
            fetchTweetsFromBookmarks(currentTweet)
        }
        currentRoute?.contains("Favorites") == true -> {
            fetchTweetsFromFavorites(currentTweet)
        }
        currentRoute?.contains("UserProfile") == true -> {
            fetchTweetsFromUserProfile(currentTweet)
        }
        else -> {
            Timber.d("IndependentFullScreenPlayer - Unknown screen context, returning single tweet")
            listOf(currentTweet)
        }
    }
}

/**
 * Fetch tweets from TweetFeedViewModel
 */
@Composable
private fun fetchTweetsFromFeed(currentTweet: Tweet): List<Tweet> {
    // Get activity-scoped TweetFeedViewModel to ensure single instance
    val activity = LocalActivity.current as ComponentActivity
    val tweetFeedViewModel = hiltViewModel<TweetFeedViewModel>(viewModelStoreOwner = activity)
    val tweets by tweetFeedViewModel.tweets.collectAsState()
    
    Timber.d("IndependentFullScreenPlayer - Fetched ${tweets.size} tweets from feed")
    
    // Filter for tweets with videos and return
    val videoTweets = tweets.filter { tweet ->
        tweet.attachments?.any { attachment ->
            attachment.type == MediaType.Video || 
            attachment.type == MediaType.HLS_VIDEO
        } == true
    }
    
    Timber.d("IndependentFullScreenPlayer - Found ${videoTweets.size} video tweets in feed")
    return if (videoTweets.isEmpty()) listOf(currentTweet) else videoTweets
}

/**
 * Fetch tweets from UserViewModel bookmarks
 */
@Composable
private fun fetchTweetsFromBookmarks(currentTweet: Tweet): List<Tweet> {
    // Get appUserViewModel from SharedViewModel
    val sharedViewModel: SharedViewModel = hiltViewModel()
    val userViewModel = sharedViewModel.appUserViewModel
    val bookmarks by userViewModel.bookmarks.collectAsState()
    
    Timber.d("IndependentFullScreenPlayer - Fetched ${bookmarks.size} bookmarks")
    
    // Filter for tweets with videos and return
    val videoTweets = bookmarks.filter { tweet ->
        tweet.attachments?.any { attachment ->
            attachment.type == MediaType.Video || 
            attachment.type == MediaType.HLS_VIDEO
        } == true
    }
    
    Timber.d("IndependentFullScreenPlayer - Found ${videoTweets.size} video tweets in bookmarks")
    return if (videoTweets.isEmpty()) listOf(currentTweet) else videoTweets
}

/**
 * Fetch tweets from UserViewModel favorites
 */
@Composable
private fun fetchTweetsFromFavorites(currentTweet: Tweet): List<Tweet> {
    // Get appUserViewModel from SharedViewModel
    val sharedViewModel: SharedViewModel = hiltViewModel()
    val userViewModel = sharedViewModel.appUserViewModel
    val favorites by userViewModel.favorites.collectAsState()
    
    Timber.d("IndependentFullScreenPlayer - Fetched ${favorites.size} favorites")
    
    // Filter for tweets with videos and return
    val videoTweets = favorites.filter { tweet ->
        tweet.attachments?.any { attachment ->
            attachment.type == MediaType.Video || 
            attachment.type == MediaType.HLS_VIDEO
        } == true
    }
    
    Timber.d("IndependentFullScreenPlayer - Found ${videoTweets.size} video tweets in favorites")
    return if (videoTweets.isEmpty()) listOf(currentTweet) else videoTweets
}

/**
 * Fetch tweets from UserViewModel user profile tweets
 */
@Composable
private fun fetchTweetsFromUserProfile(currentTweet: Tweet): List<Tweet> {
    // Get appUserViewModel from SharedViewModel
    val sharedViewModel: SharedViewModel = hiltViewModel()
    val userViewModel = sharedViewModel.appUserViewModel
    val tweets by userViewModel.tweets.collectAsState()
    
    Timber.d("IndependentFullScreenPlayer - Fetched ${tweets.size} tweets from user profile")
    
    // Filter for tweets with videos and return
    val videoTweets = tweets.filter { tweet ->
        tweet.attachments?.any { attachment ->
            attachment.type == MediaType.Video || 
            attachment.type == MediaType.HLS_VIDEO
        } == true
    }
    
    Timber.d("IndependentFullScreenPlayer - Found ${videoTweets.size} video tweets in user profile")
    return if (videoTweets.isEmpty()) listOf(currentTweet) else videoTweets
}
