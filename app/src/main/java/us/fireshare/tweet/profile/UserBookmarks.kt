package us.fireshare.tweet.profile

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.UserContentType
import us.fireshare.tweet.service.BackgroundTweetPrefetcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.fireshare.tweet.navigation.BottomBarState
import us.fireshare.tweet.navigation.BottomNavigationBar
import us.fireshare.tweet.navigation.LocalNavController
import us.fireshare.tweet.navigation.NavTweet
import us.fireshare.tweet.tweet.ScrollDirection
import us.fireshare.tweet.tweet.ScrollState
import us.fireshare.tweet.tweet.TweetListView
import us.fireshare.tweet.viewmodel.UserViewModel
import us.fireshare.tweet.widget.LocalVideoCoordinator
import us.fireshare.tweet.widget.VideoPlaybackCoordinator
import timber.log.Timber

@RequiresApi(Build.VERSION_CODES.R)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserBookmarks(
    viewModel: UserViewModel,    // appUserViewModel
    parentEntry: NavBackStackEntry
) {
    val navController = LocalNavController.current
    val bookmarks by viewModel.bookmarks.collectAsState()
    val bookmarksInitialLoadComplete by viewModel.bookmarksInitialLoadComplete.collectAsState()

    val bookmarksCoordinator = remember { VideoPlaybackCoordinator() }
    DisposableEffect(bookmarksCoordinator) {
        onDispose {
            bookmarksCoordinator.clear()
        }
    }

    // Track scroll-to-top trigger
    var scrollToTopTrigger by remember { mutableIntStateOf(0) }

    // State to track scroll state for bottom bar opacity
    var scrollState by remember { mutableStateOf(ScrollState(false, ScrollDirection.NONE)) }
    val coroutineScope = rememberCoroutineScope()

    // Start listening to tweet and comment notifications
    LaunchedEffect(Unit) {
        viewModel.startListeningToNotifications()
    }

    // Hydrate an empty list from cache, then refresh page 0 whenever the screen opens.
    // TweetListView handles subsequent pagination.
    LaunchedEffect(Unit) {
        if (bookmarks.isEmpty()) {
            withContext(Dispatchers.IO) {
                viewModel.loadInitialBookmarksFromCache()
            }
            // Give Compose one frame to display cached rows before starting the
            // normal access-node refresh.
            withFrameNanos { }
        }
        withContext(Dispatchers.IO) {
            try {
                viewModel.getBookmarks(0)
            } catch (e: Exception) {
                // The cached rows stay on screen; a failed refresh must not crash the screen.
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.tag("getBookmarks").w(e, "Initial refresh failed")
            }
        }
        // Then read ahead of the visible list while the network is idle, so paging down
        // paints from cache instead of waiting on a page read.
        BackgroundTweetPrefetcher.prefetchSavedList(UserContentType.BOOKMARKS)
    }
    DisposableEffect(Unit) {
        onDispose { BackgroundTweetPrefetcher.stopSavedList(UserContentType.BOOKMARKS) }
    }

    // Only scroll to top on first-ever load (list was empty on entry).
    // On navigation back, ViewModel still holds data so list won't be empty.
    val wasEmptyOnEntry = remember { bookmarks.isEmpty() }
    LaunchedEffect(bookmarksInitialLoadComplete) {
        if (bookmarksInitialLoadComplete && wasEmptyOnEntry) {
            scrollToTopTrigger++
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        titleContentColor = MaterialTheme.colorScheme.primary,
                    ),
                    title = {
                        Text(
                            text = stringResource(R.string.your_bookmarks),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = {
                            navController.popBackStack()
                        })
                        {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.back),
                            )
                        }
                    },
                )
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(color = MaterialTheme.colorScheme.background)
                    .padding(innerPadding),
            ) {
                CompositionLocalProvider(LocalVideoCoordinator provides bookmarksCoordinator) {
                    TweetListView(
                        tweets = bookmarks,
                        fetchTweets = { pageNumber ->
                            viewModel.getBookmarks(pageNumber)
                        },
                        context = "appUserBookmarks",
                        showPrivateTweets = true,
                        parentEntry = parentEntry,
                        isInitialLoading = bookmarks.isEmpty() && !bookmarksInitialLoadComplete,
                        scrollToTopTrigger = scrollToTopTrigger,
                        onScrollStateChange = { newScrollState ->
                            scrollState = newScrollState
                            when (newScrollState.direction) {
                                ScrollDirection.UP -> {
                                    BottomBarState.opacity = 0.98f
                                }
                                ScrollDirection.DOWN -> {
                                    coroutineScope.launch {
                                        delay(100)
                                        if (scrollState.direction == ScrollDirection.DOWN) {
                                            BottomBarState.opacity = 0.2f
                                        }
                                    }
                                }
                                ScrollDirection.NONE -> {}
                            }
                        }
                    )
                }
            }
        }

        BottomNavigationBar(
            Modifier
                .alpha(BottomBarState.opacity)
                .align(Alignment.BottomCenter),
            navController,
            0
        )
    }
}
