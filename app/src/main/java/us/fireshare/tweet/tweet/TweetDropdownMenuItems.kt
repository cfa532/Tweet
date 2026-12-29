package us.fireshare.tweet.tweet

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavBackStackEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.R
import us.fireshare.tweet.ui.components.WriteFailures
import us.fireshare.tweet.TweetApplication.Companion.applicationScope
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.navigation.LocalNavController
import us.fireshare.tweet.navigation.requireAuthenticatedUser
import us.fireshare.tweet.navigation.SharedViewModel
import us.fireshare.tweet.viewmodel.ShareLinkStyle
import us.fireshare.tweet.viewmodel.TweetFeedViewModel
import us.fireshare.tweet.viewmodel.TweetViewModel

/**
 * Shorten tweet ID by showing first 6 and last 6 characters with ellipsis in the middle
 */
private fun shortenTweetId(tweetId: String): String {
    return if (tweetId.length > 12) {
        "${tweetId.take(6)}...${tweetId.takeLast(6)}"
    } else {
        tweetId
    }
}

@Composable
fun TweetDropdownMenuItems(
    tweet: Tweet,
    parentEntry: NavBackStackEntry,
    onDismissRequest: () -> Unit,
    onEditRequest: () -> Unit,
    contextType: String = "default", // Context to determine where this dropdown is shown
    viewModel: TweetViewModel? = null
) {
    val sharedViewModel: SharedViewModel = hiltViewModel()
    val appUserViewModel = sharedViewModel.appUserViewModel

    val activity = LocalActivity.current as ComponentActivity
    val tweetFeedViewModel = hiltViewModel<TweetFeedViewModel>(viewModelStoreOwner = activity)
    val navController = LocalNavController.current
    val context = LocalContext.current
    // Capture string resources at composable level to avoid Android Studio warnings
    val deleteFailedText = stringResource(R.string.delete_failed)
    val networkErrorText = stringResource(R.string.network_error_connection_lost)
    val guestReminderText = stringResource(R.string.guest_reminder)
    var showDeleteConfirmation by remember(tweet.mid) { mutableStateOf(false) }

    val canModerate = HproseInstance.canModerateTweet(tweet, appUser)
    val shouldShowDeleteButton = canModerate || when (contextType) {
        "followingsTweet" -> true // Show delete for all tweets in main feed
        "appUserProfile" -> tweet.authorId == appUser.mid // Show delete only for app user's tweets in profile
        "tweetDetail" -> tweet.authorId == appUser.mid // Show delete for user's own tweets in detail view
        else -> false // Don't show delete in other contexts
    }
    val originTweetViewModel = if (tweet.originalTweetId != null) hiltViewModel<TweetViewModel, TweetViewModel.TweetViewModelFactory>(
        parentEntry, key = tweet.originalTweetId
    ) { factory ->
        factory.create(Tweet.getInstance(tweet.originalTweetId!!, tweet.originalAuthorId!!))
    } else null

    if (canModerate) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.edit_by_admin)) },
            leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
            onClick = {
                onDismissRequest()
                onEditRequest()
            }
        )
    }

    if (shouldShowDeleteButton) {
        DropdownMenuItem(
            modifier = Modifier.alpha(0.8f),
            onClick = {
                if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                    onDismissRequest()
                    return@DropdownMenuItem
                }

                // Validate that we can actually delete this tweet
                if (tweet.mid.isBlank()) {
                    Timber.tag("TweetDropdownMenuItems").w("Cannot delete tweet: tweet.mid is null or blank")
                    Toast.makeText(
                        context,
                        deleteFailedText,
                        Toast.LENGTH_SHORT
                    ).show()
                    onDismissRequest()
                    return@DropdownMenuItem
                }

                // Check if hproseService is available
                if (!canModerate && appUser.hproseService == null) {
                    Timber.tag("TweetDropdownMenuItems").w("Cannot delete tweet: hproseService is null")
                    Toast.makeText(
                        context,
                        networkErrorText,
                        Toast.LENGTH_LONG
                    ).show()
                    onDismissRequest()
                    return@DropdownMenuItem
                }

                showDeleteConfirmation = true
            },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(8.dp)) // Add some space between the icon and the text
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        )
    }
    if (showDeleteConfirmation) {
        AlertDialog(
            onDismissRequest = {
                showDeleteConfirmation = false
                onDismissRequest()
            },
            title = { Text(stringResource(R.string.delete_tweet_confirmation_title)) },
            text = {
                Text(
                    stringResource(
                        when {
                            tweet.authorId == appUser.mid -> R.string.delete_tweet_confirmation_message
                            canModerate -> R.string.admin_delete_tweet_confirmation_message
                            else -> R.string.remove_tweet_from_feed_confirmation_message
                        }
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onDismissRequest()
                        // Preserve the existing optimistic delete behavior, but
                        // only begin it after explicit confirmation.
                        applicationScope.launch(IO) {
                            try {
                                Timber.tag("TweetDropdownMenuItems").d("Starting optimistic deletion of tweet: ${tweet.mid}")

                                tweetFeedViewModel.delTweet(tweet, appUserViewModel) {
                                    Timber.tag("TweetDropdownMenuItems").d("Tweet ${tweet.mid} deleted successfully")

                                }
                            } catch (e: Exception) {
                                Timber.tag("TweetDropdownMenuItems")
                                    .e(e, "Failed to delete tweet: ${e.message}")

                                val reason = e.message?.substringAfter("Failed to delete tweet: ")
                                WriteFailures.report(
                                    R.string.delete_failed,
                                    reason?.let { if (it.length > 80) it.take(80) + "..." else it }
                                )
                            } catch (e: Throwable) {
                                Timber.tag("TweetDropdownMenuItems")
                                    .e(e, "Unexpected error deleting tweet: ${e.message}")
                                WriteFailures.report(R.string.delete_failed)
                            }
                        }
                    }
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showDeleteConfirmation = false
                    onDismissRequest()
                }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
    // Only author can pin the current Tweet to top list
    if (tweet.authorId == appUser.mid) {
        DropdownMenuItem(
            modifier = Modifier.alpha(1f),
            onClick = {
                if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                    onDismissRequest()
                    return@DropdownMenuItem
                }

                appUserViewModel.viewModelScope.launch(IO) {
                    onDismissRequest()
                    appUserViewModel.pinToTop(tweet)
                }
            },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Favorite,
                        contentDescription = stringResource(R.string.pin_to_top),
                        tint = MaterialTheme.colorScheme.surfaceTint
                    )
                    Spacer(modifier = Modifier.width(8.dp)) // Add some space between the icon and the text
                    Text(
                        text = if (appUserViewModel.hasPinned(tweet)) stringResource(R.string.unpin)
                        else stringResource(R.string.pin),
                        color = MaterialTheme.colorScheme.surfaceTint
                    )
                }
            }
        )
        val privacyUpdates by HproseInstance.privacyUpdates.collectAsState()
        val isUpdatingPrivacy = tweet.mid in privacyUpdates
        val privacyLabel = stringResource(
            when {
                isUpdatingPrivacy -> R.string.privacy_updating
                tweet.isPrivate -> R.string.make_public
                else -> R.string.make_private
            }
        )
        val privacyColor = if (isUpdatingPrivacy) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            else MaterialTheme.colorScheme.surfaceTint
        DropdownMenuItem(
            enabled = !isUpdatingPrivacy,
            onClick = {
                onDismissRequest()
                if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                    return@DropdownMenuItem
                }
                // Outlives this screen: the change is applied even if the user leaves.
                applicationScope.launch(IO) {
                    try {
                        HproseInstance.toggleTweetPrivacy(tweet)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag("TweetDropdownMenuItems").e(e, "Failed to change privacy of ${tweet.mid}")
                        WriteFailures.report(R.string.privacy_update_failed)
                    }
                }
            },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = when {
                            isUpdatingPrivacy -> Icons.Filled.HourglassEmpty
                            tweet.isPrivate -> Icons.Filled.Public
                            else -> Icons.Filled.Lock
                        },
                        contentDescription = null,
                        tint = privacyColor
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = privacyLabel, color = privacyColor)
                }
            }
        )
    }
    DropdownMenuItem(
        modifier = Modifier.alpha(1f),
        onClick = {
            // Copy tweet ID to clipboard
            val clipboardManager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipData = ClipData.newPlainText("Tweet ID", tweet.mid)
            clipboardManager.setPrimaryClip(clipData)
            
            // Show confirmation toast
            Toast.makeText(
                context,
                "Tweet ID copied to clipboard",
                Toast.LENGTH_SHORT
            ).show()
            
            onDismissRequest()
        },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = stringResource(R.string.copy_tweet_id),
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.width(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = shortenTweetId(tweet.mid),
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
    )
    if (viewModel != null) {
        val shareContext = LocalContext.current
        val isDetailViewDropdown = contextType == "tweetDetail"
        val shareMenuIcon = if (isDetailViewDropdown) Icons.Filled.Link else Icons.Filled.Share
        val shareMenuLabel = if (isDetailViewDropdown) {
            stringResource(R.string.share_link)
        } else {
            stringResource(R.string.share)
        }
        // Detail and feed dropdowns share the same link: the check_upgrade domain.
        // PROVIDER_IP stays available for a DNS-free link — see ShareLinkStyle.
        val shareLinkStyle = ShareLinkStyle.WEB_DOMAIN
        DropdownMenuItem(
            modifier = Modifier.alpha(1f),
            onClick = {
                onDismissRequest()
                applicationScope.launch(IO) {
                    viewModel.shareTweet(shareContext, linkStyle = shareLinkStyle)
                }
            },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = shareMenuIcon,
                        contentDescription = shareMenuLabel,
                        tint = MaterialTheme.colorScheme.secondary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = shareMenuLabel,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        )
    }
}
