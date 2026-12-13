package us.fireshare.tweet.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavBackStackEntry
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.HproseInstance.fetchUser
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.datamodel.collectCachedUserAsState
import us.fireshare.tweet.navigation.BottomNavigationBar
import us.fireshare.tweet.navigation.LocalNavController
import us.fireshare.tweet.navigation.NavTweet
import us.fireshare.tweet.viewmodel.UserViewModel
import us.fireshare.tweet.viewmodel.collectUserAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FollowerScreen(
    userId: MimeiId,
    parentEntry: NavBackStackEntry,
    appUserViewModel: UserViewModel
) {
    val navController = LocalNavController.current
    val viewModel = if (userId == appUser.mid) appUserViewModel
    else hiltViewModel<UserViewModel, UserViewModel.UserViewModelFactory>(
        parentEntry, key = userId
    ) { factory ->
        factory.create(userId)
    }
    val userOfProfile by viewModel.collectUserAsState()

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.primary,
                ),
                title = {
                    if (userId == appUser.mid) {
                        Text(
                            text = stringResource(R.string.your_fans),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else {
                        // Another user's list: a small avatar with the title beside it.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            UserAvatar(user = userOfProfile, size = 36)
                            Text(
                                text = stringResource(
                                    R.string.fans_at_username,
                                    userOfProfile.name ?: userOfProfile.username ?: stringResource(R.string.no_one)
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() })
                    {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
            )
        },
        bottomBar = { BottomNavigationBar(navController = navController, selectedIndex = 0) }
    ) { innerPadding ->
        Surface(modifier = Modifier.padding(innerPadding)) {
            UserListView(
                fetchUserIds = { batchNumber ->
                    viewModel.fetchFollowers(batchNumber)
                },
                contentPadding = PaddingValues(bottom = 60.dp),
                userItem = { followerUserId ->
                    FollowerItem(
                        userId = followerUserId,
                        viewModel = if (followerUserId == appUser.mid) appUserViewModel
                        else hiltViewModel<UserViewModel, UserViewModel.UserViewModelFactory>(
                            parentEntry, key = followerUserId
                        ) { factory ->
                            factory.create(followerUserId)
                        },
                        appUserViewModel = appUserViewModel
                    )
                },
                currentUserId = userId
            )
        }
    }
}

private const val FOLLOWER_RESOLVE_TIMEOUT_MS = 15_000L

@Composable
fun FollowerItem(
    userId: MimeiId,
    viewModel: UserViewModel,
    appUserViewModel: UserViewModel
) {
    val viewModelUser by viewModel.collectUserAsState()
    val cachedUser by collectCachedUserAsState(userId)
    val navController = LocalNavController.current
    // A follower whose user object was deleted never resolves. Unlike the followings
    // list, where the row stays so it can be unfollowed, there is nothing to do with it
    // here, so the row is dropped once it has failed to resolve in time. Saveable, so a
    // dropped row does not spin again when it is scrolled back into view.
    var resolveTimedOut by rememberSaveable(userId) { mutableStateOf(false) }

    LaunchedEffect(userId) {
        if (userId.isNotEmpty() && userId != TW_CONST.GUEST_ID && cachedUser?.username.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                fetchUser(userId)
            }
        }
    }
    LaunchedEffect(userId) {
        delay(FOLLOWER_RESOLVE_TIMEOUT_MS)
        resolveTimedOut = true
    }

    val user = cachedUser?.takeIf { !it.username.isNullOrBlank() } ?: viewModelUser
    val isLoading = user.username.isNullOrEmpty()

    if (isLoading && resolveTimedOut) return

    // Show loading placeholder
    if (isLoading) {
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 1.dp),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHighest
        )
        Row(
            modifier = Modifier
                .padding(vertical = 8.dp)
                .padding(start = 4.dp, end = 8.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar with loading spinner
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .padding(8.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 3.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                // Shimmering placeholder for name
                Card(
                    modifier = Modifier
                        .width(140.dp)
                        .height(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                ) {}
                Spacer(modifier = Modifier.height(6.dp))
                // Shimmering placeholder for username
                Card(
                    modifier = Modifier
                        .width(100.dp)
                        .height(14.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    )
                ) {}
            }
        }
        return
    }

    HorizontalDivider(
        modifier = Modifier.padding(vertical = 1.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !user.isGuest()) {
                navController.navigate(NavTweet.UserProfile(user.mid))
            }
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
            .wrapContentHeight(Alignment.CenterVertically)
    ) {
        IconButton(
            onClick = {
                if (!user.isGuest()) {
                    navController.navigate(NavTweet.UserProfile(user.mid))
                }
            },
            modifier = Modifier.size(52.dp)
        ) {
            UserAvatar(user = user, size = 48)
        }
        Spacer(modifier = Modifier.width(4.dp))
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    UserRowIdentityText(
                        displayName = user.name ?: stringResource(R.string.no_one),
                        username = user.username
                    )
                    Text(
                        text = stringResource(R.string.profile_joined_date, formatUserCreationDate(user.timestamp, androidx.compose.ui.platform.LocalLocale.current.platformLocale)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                ToggleFollowingButton(userId, viewModel, appUserViewModel)
            }
            Text(
                text = user.profile?.trim() ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatUserCreationDate(timestamp: Long, locale: Locale): String {
    val date = Date(timestamp)
    val dateFormat = SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, "yMMM"), locale)
    return dateFormat.format(date)
}
