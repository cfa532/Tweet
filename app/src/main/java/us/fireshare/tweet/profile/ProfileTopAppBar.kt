package us.fireshare.tweet.profile

import android.content.Intent
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavHostController
import us.fireshare.tweet.HproseInstance.appUserState
import us.fireshare.tweet.HproseInstance.getMediaUrl
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.navigation.NavTweet
import us.fireshare.tweet.navigation.requireAuthenticatedUser
import us.fireshare.tweet.viewmodel.SHARE_DEEPLINK_DOMAIN
import us.fireshare.tweet.viewmodel.UserViewModel
import us.fireshare.tweet.viewmodel.collectUserAsState
import us.fireshare.tweet.widget.AdvancedImageViewer
import us.fireshare.tweet.widget.LocalVideoCoordinator
import us.fireshare.tweet.widget.SelectableText
import java.text.SimpleDateFormat
import java.util.Date
import androidx.compose.ui.platform.LocalLocale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileTopAppBar(viewModel: UserViewModel,
                     navController: NavHostController,
                     scrollBehavior: TopAppBarScrollBehavior? = null
) {
    val user by viewModel.collectUserAsState()
    // Observe appUser changes via StateFlow
    val appUser by appUserState.collectAsState()
    val context = LocalContext.current
    val guestReminderText = stringResource(R.string.guest_reminder)
    val scrollFraction = scrollBehavior?.state?.collapsedFraction ?: 0f
    var showDialog by remember { mutableStateOf(false) }    // show full Avatar image

    // manually prevent fast continuous click of a button
    var lastClickTime by remember { mutableLongStateOf(0L) }
    val debounceTime = 500L

    if (showDialog) {
        ImageModalDialog(user, onDismiss = { showDialog = false })
    }

    // Keep the compact toolbar separate: LargeTopAppBar measures the full profile
    // in both rows, so its hidden avatar also increases the navigation row's height.
    Column {
        TopAppBar(
            title = {
                Text(
                    text = user.name ?: stringResource(R.string.no_one),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .graphicsLayer { alpha = scrollFraction }
                        .then(if (scrollFraction < 0.5f) Modifier.clearAndSetSemantics {} else Modifier)
                )
            },
            navigationIcon = {
                IconButton(onClick = {
                    val currentTime = SystemClock.elapsedRealtime()
                    if (currentTime - lastClickTime > debounceTime) {
                        // Navigate back to tweet feed to prevent navigation issues
                        try {
                            // First try to pop back stack
                            if (!navController.popBackStack()) {
                                // If popBackStack returns false, navigate to tweet feed
                                navController.navigate(NavTweet.TweetFeed) {
                                    // Clear the back stack to prevent multiple back navigation
                                    popUpTo(NavTweet.TweetFeed) { inclusive = true }
                                }
                            }
                        } catch (_: Exception) {
                            // Fallback: navigate to tweet feed
                            navController.navigate(NavTweet.TweetFeed) {
                                popUpTo(NavTweet.TweetFeed) { inclusive = true }
                            }
                        }
                    }
                }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.back),
                    )
                }
            },
            actions = {
                if (appUser.mid != user.mid) {
                    IconButton(onClick = {
                        if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                            return@IconButton
                        }
                        navController.navigate(NavTweet.ChatBox(user.mid))
                    }) {
                        Icon(
                            imageVector = Icons.Default.MailOutline,
                            contentDescription = stringResource(R.string.message)
                        )
                    }
                }
                IconButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(
                            Intent.EXTRA_TEXT,
                            profileShareText(user.mid, user.name, user.username, user.profile)
                        )
                    }
                    context.startActivity(Intent.createChooser(send, null))
                }) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = stringResource(R.string.share)
                    )
                }
            }
        )
        // Only this row owns the scroll offset. Material's app bar handles its
        // measured collapse range, clipping, dragging and fling/snap behavior.
        TopAppBar(
            expandedHeight = 80.dp,
            windowInsets = TopAppBarDefaults.windowInsets.only(WindowInsetsSides.Horizontal),
            colors = TopAppBarDefaults.topAppBarColors(
                scrolledContainerColor = MaterialTheme.colorScheme.surface
            ),
            scrollBehavior = scrollBehavior,
            title = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { alpha = 1f - scrollFraction }
                        .then(if (scrollFraction >= 0.5f) Modifier.clearAndSetSemantics {} else Modifier)
                        .padding(
                            start = 0.dp,
                            end = 8.dp
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    // Reserve button space before measuring the identity on narrow screens.
                    Row(
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        UserAvatar(
                            user = user,
                            size = 80,
                            onClick = { showDialog = true }
                        )
                        Column(
                            modifier = Modifier.padding(start = 8.dp, top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Text(
                                text = user.name ?: stringResource(R.string.no_one),
                                fontSize = 18.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = user.username?.let { "@$it" } ?: stringResource(R.string.no_one),
                                fontSize = 14.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(start = 0.dp)
                            )
                            // Show registration date
                            val date = Date(user.timestamp)
                            val locale = LocalLocale.current.platformLocale
                            val dateFormat = SimpleDateFormat(
                                DateFormat.getBestDateTimePattern(locale, "yMMM"),
                                locale
                            )
                            Text(
                                text = stringResource(R.string.profile_joined_date, dateFormat.format(date)),
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 0.dp)
                            )
                        }
                    }
                    Box(modifier = Modifier.align(Alignment.CenterVertically)) {
                        ProfileTopBarButton(viewModel, navController, scrollBehavior)
                    }
                }
            }
        )
    }
}

/**
 * Display large image of user avatar in a Modal Dialog.
 * */
@Composable
fun ImageModalDialog(
    user: User,
    onDismiss: () -> Unit
) {
    val scrollState = rememberScrollState()
    val currentBaseUrl = user.baseUrl

    // The viewer pauses every player itself. Pause the coordinator too, so that closing
    // replays its video, as MediaItemView does for tweet images.
    val videoCoordinator = LocalVideoCoordinator.current
    DisposableEffect(videoCoordinator) {
        videoCoordinator.onHostPaused()
        onDispose { videoCoordinator.onHostResumed() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
            ) {
                SelectableText(
                    modifier = Modifier.padding(start = 12.dp, end = 56.dp, top = 12.dp, bottom = 20.dp),
                    text = user.mid + "\n" + user.hostIds?.first() + "\n" + currentBaseUrl,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.Gray
                )
                user.avatar?.let { avatarMid ->
                    AdvancedImageViewer(
                        imageUrl = getMediaUrl(avatarMid, currentBaseUrl?.takeIf { it.isNotBlank() }),
                        imageMid = avatarMid,
                        ownerId = user.mid
                    )
                }
            }

            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(R.string.close),
                    tint = Color.White
                )
            }
        }
    }
}

/**
 * Display name (or @username) and bio, then the profile link
 * `https://dtweet.com/#author/{userId}`, as iOS shares a profile. The link opens
 * the profile in the app when it is installed, and in the web app otherwise.
 */
internal fun profileShareText(userId: String, name: String?, username: String?, bio: String?): String {
    val title = name?.trim()?.takeIf { it.isNotEmpty() }
        ?: username?.trim()?.takeIf { it.isNotEmpty() }?.let { "@$it" }
    val header = listOfNotNull(title, bio?.trim()?.takeIf { it.isNotEmpty() }).joinToString("\n")
    val link = "$SHARE_DEEPLINK_DOMAIN/#author/$userId"
    return if (header.isEmpty()) link else "$header\n\n$link"
}
