package us.fireshare.tweet.navigation

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.zIndex
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.compose.dialog
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.HproseInstance.appUserState
import us.fireshare.tweet.R
import us.fireshare.tweet.ui.components.WriteFailureDialog
import us.fireshare.tweet.HproseInstance.getAlphaIds
import us.fireshare.tweet.chat.ChatListScreen
import us.fireshare.tweet.chat.ChatScreen
import us.fireshare.tweet.profile.EditProfileScreen
import us.fireshare.tweet.profile.FollowerScreen
import us.fireshare.tweet.profile.FollowingScreen
import us.fireshare.tweet.profile.LoginScreen
import us.fireshare.tweet.profile.ProfileScreen
import us.fireshare.tweet.profile.SystemSettings
import us.fireshare.tweet.profile.UserBookmarks
import us.fireshare.tweet.profile.UserFavorites
import us.fireshare.tweet.service.SearchScreen
import us.fireshare.tweet.service.UploadTweetWorker
import us.fireshare.tweet.service.SearchViewModel
import us.fireshare.tweet.tweet.NewTweetsBanner
import us.fireshare.tweet.tweet.ComposeCommentScreen
import us.fireshare.tweet.tweet.ComposeTweetScreen
import us.fireshare.tweet.tweet.TweetDetailScreen
import us.fireshare.tweet.tweet.TweetFeedScreen
import us.fireshare.tweet.viewmodel.ChatListViewModel
import us.fireshare.tweet.viewmodel.ChatViewModel
import us.fireshare.tweet.viewmodel.TweetFeedViewModel
import us.fireshare.tweet.viewmodel.TweetListViewModel
import us.fireshare.tweet.viewmodel.TweetViewModel
import us.fireshare.tweet.viewmodel.UserViewModel
import us.fireshare.tweet.widget.MediaBrowser
import javax.inject.Inject
import kotlin.reflect.typeOf

val LocalNavController = compositionLocalOf<NavController> {
    error("NavController must be provided in a CompositionLocalProvider")
}

@RequiresApi(Build.VERSION_CODES.R)
@Composable
fun TweetNavGraph(
    appLinkIntent: Intent?,
    appLinkIntentSequence: Long,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController()
) {
    val initialDeepLinkDestination = remember { parseDeepLink(appLinkIntent) }
    val startDestination = remember {
        initialDeepLinkDestination ?: if (appUser.isGuest()) {
            val alphaId = getAlphaIds().firstOrNull { it.isNotBlank() }
            if (alphaId != null) {
                NavTweet.UserProfile(alphaId)
            } else {
                NavTweet.TweetFeed
            }
        } else {
            NavTweet.TweetFeed
        }
    }
    val activity = LocalActivity.current as ComponentActivity
    val sharedViewModel: SharedViewModel = hiltViewModel()
    sharedViewModel.appUserViewModel =
        hiltViewModel<UserViewModel, UserViewModel.UserViewModelFactory>(
            activity, key = "${appUser.mid}_${appUser.avatar}_${appUser.name}_${appUser.profile}"
        ) { factory ->
            factory.create(appUser.mid)
        }
    // Use activity-scoped TweetFeedViewModel to ensure single instance across the app
    val tweetFeedViewModel: TweetFeedViewModel = hiltViewModel(viewModelStoreOwner = activity)
    val pendingNewTweets by tweetFeedViewModel.pendingNewTweets.collectAsState()
    val renderedTweets by tweetFeedViewModel.tweets.collectAsState()
    val visiblePendingNewTweets = remember(pendingNewTweets, renderedTweets) {
        tweetFeedViewModel.visiblePendingNewTweetsSnapshot()
    }
    val showNewTweetsBanner by tweetFeedViewModel.showNewTweetsBanner.collectAsState()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val shouldShowMainFeedNewTweetsBanner =
        currentRoute?.contains("TweetFeed") == true
    
    // Initialize TweetListViewModel
    sharedViewModel.tweetListViewModel = hiltViewModel<TweetListViewModel>()

    // Track the last processed deeplink event. A cold-start deeplink is already
    // represented by startDestination, so mark the startup event processed here.
    var lastProcessedDeepLinkSequence by remember {
        mutableStateOf(if (initialDeepLinkDestination != null) appLinkIntentSequence else 0L)
    }
    
    // Handle deep link navigation when app is already running (onNewIntent)
    LaunchedEffect(appLinkIntentSequence) {
        if (appLinkIntentSequence != 0L &&
            appLinkIntentSequence != lastProcessedDeepLinkSequence
        ) {
            parseDeepLink(appLinkIntent)?.let { destination ->
                navController.openExternalDeepLink(destination)
                lastProcessedDeepLinkSequence = appLinkIntentSequence
            } ?: run {
                lastProcessedDeepLinkSequence = appLinkIntentSequence
            }
        }
    }

    CompositionLocalProvider(LocalNavController provides navController) {
        Box(modifier = modifier) {
            NavHost(
                modifier = Modifier.fillMaxSize(),
                navController = navController,
                startDestination = startDestination
            ) {
            composable<NavTweet.TweetFeed> {
                TweetFeedScreen(navController, it, 0, tweetFeedViewModel)
            }
            composable<NavTweet.TweetDetail> { navBackStackEntry ->
                val args = navBackStackEntry.toRoute<NavTweet.TweetDetail>()
                TweetDetailScreen(
                    authorId = args.authorId,
                    tweetId = args.tweetId,
                    parentEntry = navBackStackEntry,
                    parentTweetId = args.parentTweetId,
                    parentAuthorId = args.parentAuthorId
                )
            }
            composable<NavTweet.ComposeTweet> { entry ->
                ComposeTweetScreen(navController, entry.toRoute<NavTweet.ComposeTweet>().draftWorkId)
            }
            composable<ComposeComment> {
                var lastClickTime by remember { mutableLongStateOf(0L) }
                val debounceTime = 500L
                ComposeCommentScreen {
                    // manually prevent fast continuous click of a button
                    // which may produce multiple popBackStack() calls.
                    val currentTime = SystemClock.elapsedRealtime()
                    if (currentTime - lastClickTime > debounceTime) {
                        navController.popBackStack()
                    }
                }
            }
            composable<NavTweet.UserProfile> {
                val parentEntry = remember(it) {
                    it
                }
                val userId = it.toRoute<NavTweet.UserProfile>().userId
                // reassign the appUserViewModel here, in case the user login with
                // a different username.
                sharedViewModel.appUserViewModel =
                    hiltViewModel<UserViewModel, UserViewModel.UserViewModelFactory>(
                        LocalActivity.current as ComponentActivity, key = "${appUser.mid}_${appUser.avatar}_${appUser.name}_${appUser.profile}"
                    ) { factory ->
                        factory.create(appUser.mid)
                    }
                ProfileScreen(navController, userId, parentEntry, sharedViewModel.appUserViewModel)
            }
            composable<ProfileEditor> {
                EditProfileScreen(navController, sharedViewModel.appUserViewModel)
            }
            composable<NavTweet.Favorites> {
                val parentEntry = remember(it) {
                    it
                }
                UserFavorites(sharedViewModel.appUserViewModel, parentEntry)
            }
            composable<NavTweet.Bookmarks> {
                val parentEntry = remember(it) {
                    it
                }
                UserBookmarks(sharedViewModel.appUserViewModel, parentEntry)
            }
            composable<NavTweet.ChatBox> {
                // go to individual chatbox
                val args = it.toRoute<NavTweet.ChatBox>()
                // Use NavBackStackEntry as viewModelStoreOwner for proper lifecycle management
                val viewModel = hiltViewModel<ChatViewModel, ChatViewModel.ChatViewModelFactory>(
                    viewModelStoreOwner = it,
                    key = args.receiptId
                ) { factory ->
                    factory.create(receiptId = args.receiptId)
                }
                // Use activity as ViewModelStoreOwner so ChatListViewModel is shared with ChatList screen
                viewModel.chatListViewModel = hiltViewModel<ChatListViewModel>(
                    LocalActivity.current as ComponentActivity
                )
                ChatScreen(viewModel)
            }
            composable<NavTweet.ChatList> {
                // Use activity as ViewModelStoreOwner so ChatListViewModel is shared with ChatBox screen
                val viewModel = hiltViewModel<ChatListViewModel>(
                    LocalActivity.current as ComponentActivity
                )
                ChatListScreen(viewModel, sharedViewModel.appUserViewModel)
            }
            // A floating destination retains the originating feed under the dim backdrop.
            dialog<NavTweet.MediaViewer>(
                dialogProperties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                typeMap = mapOf(typeOf<MediaViewerParams>() to TweetNavType.MediaViewerType)
            ) { navBackStackEntry ->
                val parentEntry = remember(navBackStackEntry) {
                    navBackStackEntry
                }
                val md = navBackStackEntry.toRoute<NavTweet.MediaViewer>()
                MediaBrowser(
                    parentEntry,
                    navController,
                    md.params
                )
            }

            composable<NavTweet.Login> {
                val register: () -> Unit = {
                    navController.navigate(NavTweet.Registration)
                }
                val scope = rememberCoroutineScope()
                LoginScreen(register) {
                    scope.launch(Dispatchers.Main) {
                        navController.navigate(NavTweet.TweetFeed) {
                            popUpTo(navController.graph.startDestinationId) {
                                inclusive = true
                            }
                            launchSingleTop = true
                        }
                    }
                }
            }
            composable<NavTweet.Registration> {
                EditProfileScreen(navController, sharedViewModel.appUserViewModel)
            }
            composable<NavTweet.Settings> {
                SystemSettings(navController, sharedViewModel.appUserViewModel)
            }
            composable<NavTweet.Following> {
                val parentEntry = remember(it) {
                    it
                }
                val user = it.toRoute<NavTweet.Following>()
                FollowingScreen(user.userId, parentEntry, sharedViewModel.appUserViewModel)
            }
            composable<NavTweet.Follower> {
                val parentEntry = remember(it) {
                    it
                }
                val user = it.toRoute<NavTweet.Follower>()
                FollowerScreen(user.userId, parentEntry, sharedViewModel.appUserViewModel)
            }
            composable<NavTweet.Search> {
                // Preserve the query/results across navigation, with a scope that stays
                // active until the activity is cleared rather than a Search entry is popped.
                val viewModel: SearchViewModel = hiltViewModel(viewModelStoreOwner = activity)
                SearchScreen(viewModel)
            }
            /**
             * Deeplink carries the tweetId and authorId only.
             * Need to extract tweet data from Mimei DB.
             * */
            composable<NavTweet.DeepLink> {
                val parentEntry = remember(it) {
                    it
                }
                val tweetId = it.toRoute<NavTweet.DeepLink>().tweetId
                val authorId = it.toRoute<NavTweet.DeepLink>().authorId
                TweetDetailScreen(authorId, tweetId, parentEntry)
            }
            }

            if (shouldShowMainFeedNewTweetsBanner) {
                NewTweetsBanner(
                    pendingTweets = visiblePendingNewTweets,
                    visible = showNewTweetsBanner && visiblePendingNewTweets.isNotEmpty(),
                    onClick = {
                        tweetFeedViewModel.applyPendingNewTweets()
                        BottomBarState.opacity = 0.98f
                        BottomBarState.homeTapTrigger++
                    },
                    onAutoHide = tweetFeedViewModel::dismissNewTweetsBanner,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .zIndex(1500f)
                )
            }
        }
        TweetUploadFailureDialog(
            onEditDraft = if (currentRoute?.contains("ComposeTweet") == true) {
                null
            } else {
                { workId -> navController.navigate(NavTweet.ComposeTweet(workId)) }
            }
        )
        WriteFailureDialog()
    }
}

@Composable
private fun TweetUploadFailureDialog(onEditDraft: ((String) -> Unit)?) {
    val context = LocalContext.current
    val account by appUserState.collectAsState()
    val workManager = remember(context) { WorkManager.getInstance(context) }
    val uploadWork by remember(workManager) {
        workManager.getWorkInfosByTagFlow(UploadTweetWorker::class.java.name)
    }.collectAsState(initial = emptyList())
    var dismissed by remember(account.mid) { mutableStateOf(emptySet<String>()) }

    val failure = remember(uploadWork, account.mid, dismissed) {
        if (account.isGuest()) return@remember null
        val failedWork = uploadWork.filter {
            it.state == WorkInfo.State.FAILED || it.state == WorkInfo.State.CANCELLED
        }.associateBy { it.id.toString() }
        HproseInstance.getIncompleteUploads(context)
            .filter { draft ->
                (draft.authorId == null || draft.authorId == account.mid) &&
                    !draft.errorDismissed && draft.workId !in dismissed && draft.workId in failedWork
            }
            .minByOrNull { it.timestamp }
            ?.let { it to failedWork.getValue(it.workId) }
    } ?: return
    val (draft, work) = failure
    val error = work.outputData.getString("error") ?: stringResource(R.string.tweet_failed)
    val dismiss: () -> Unit = {
        HproseInstance.saveIncompleteUpload(context, draft.copy(errorDismissed = true))
        dismissed = dismissed + draft.workId
    }
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        text = { Text(error) },
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                onEditDraft?.invoke(draft.workId)
            }) {
                Text(stringResource(if (onEditDraft == null) R.string.close else R.string.edit))
            }
        },
        dismissButton = if (onEditDraft != null) {
            { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } }
        } else {
            null
        }
    )
}

private fun NavHostController.openExternalDeepLink(destination: NavTweet.DeepLink) {
    navigate(destination) {
        popUpTo(graph.startDestinationId) {
            inclusive = true
        }
        launchSingleTop = true
    }
}

/**
 * Parse deep link from intent
 * Expected URL format: http://dtweet.com/#tweet/{tweetId}/{authorId}
 */
private fun parseDeepLink(intent: Intent?): NavTweet.DeepLink? {
    if (intent?.action != Intent.ACTION_VIEW) {
        return null
    }
    
    val appLinkData = intent.data
    if (appLinkData == null) {
        return null
    }
    
    val pathSegments = appLinkData.pathSegments
    val routeSegments = if (pathSegments.firstOrNull() == "tweet") {
        pathSegments
    } else {
        appLinkData.fragment
            ?.split("/")
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    }

    // Supports both the legacy /tweet/{tweetId}/{authorId} path and the
    // fragment-form /#tweet/{tweetId}/{authorId} share URL.
    if (routeSegments.size < 3) {
        Timber.tag("DeepLink").w("Invalid deep link format: expected tweet route with at least 3 segments")
        return null
    }
    
    if (routeSegments[0] != "tweet") {
        Timber.tag("DeepLink").w("Invalid deep link format: first segment should be 'tweet', got '${routeSegments[0]}'")
        return null
    }
    
    val tweetId = routeSegments[1]
    val authorId = routeSegments[2].substringBefore('?')
    
    if (tweetId.isBlank() || authorId.isBlank()) {
        Timber.tag("DeepLink").w("Invalid deep link: tweetId or authorId is blank")
        return null
    }
    
    return NavTweet.DeepLink(tweetId, authorId)
}

@HiltViewModel
class SharedViewModel @Inject constructor(
) : ViewModel() {
    lateinit var appUserViewModel: UserViewModel
    lateinit var tweetViewModel: TweetViewModel
    lateinit var tweetListViewModel: TweetListViewModel
}
