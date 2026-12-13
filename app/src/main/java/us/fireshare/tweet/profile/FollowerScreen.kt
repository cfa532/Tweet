package us.fireshare.tweet.profile

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavBackStackEntry
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.navigation.BottomNavigationBar
import us.fireshare.tweet.navigation.LocalNavController
import us.fireshare.tweet.viewmodel.UserViewModel
import us.fireshare.tweet.viewmodel.collectUserAsState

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
                    FollowUserItem(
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
