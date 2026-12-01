package us.fireshare.tweet.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import us.fireshare.tweet.ActivityViewModel
import us.fireshare.tweet.datamodel.MimeiFileType
import us.fireshare.tweet.tweet.downloadFile
import us.fireshare.tweet.viewmodel.SHARE_DEEPLINK_DOMAIN
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import timber.log.Timber
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.ChatMessage
import us.fireshare.tweet.datamodel.MediaItem
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.navigation.LocalNavController
import us.fireshare.tweet.navigation.MediaViewerParams
import us.fireshare.tweet.navigation.NavTweet
import us.fireshare.tweet.navigation.requireAuthenticatedUser
import us.fireshare.tweet.profile.UserAvatar
import us.fireshare.tweet.service.BadgeStateManager
import us.fireshare.tweet.service.SystemNotificationManager
import us.fireshare.tweet.viewmodel.ChatViewModel
import us.fireshare.tweet.widget.FullScreenPlayerManager
import us.fireshare.tweet.widget.SelectableText
import us.fireshare.tweet.widget.VideoManager
import us.fireshare.tweet.widget.inferMediaTypeFromAttachment
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.core.net.toUri

@RequiresApi(Build.VERSION_CODES.R)
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterialApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel
) {
    val chatMessages by viewModel.chatMessages.collectAsState()
    val navController = LocalNavController.current
    val receipt by viewModel.receipt.collectAsState()
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val isLoadingOlderMessages by viewModel.isLoadingOlderMessages.collectAsState()
    val serverHistory by viewModel.serverHistory.collectAsState()
    // A pull shows the pull indicator instead of the in-list spinner.
    var isPullLoading by remember { mutableStateOf(false) }
    val showOlderSpinner = isLoadingOlderMessages && !isPullLoading
    val showNoMoreMessages = serverHistory == ChatViewModel.ServerHistory.REACHED_START &&
        chatMessages.isNotEmpty() && !isLoadingOlderMessages
    val leadingNonMessageItemCount =
        (if (showOlderSpinner) 1 else 0) + (if (showNoMoreMessages) 1 else 0)
    var didApplyInitialMessageAnchor by remember { mutableStateOf(false) }

    fun openChatVideoInSharedViewer(message: ChatMessage, tappedAttachmentMid: String) {
        val visualMediaItems = message.attachments.orEmpty()
            .mapNotNull { attachment ->
                val type = inferMediaTypeFromAttachment(attachment)
                if (type != MediaType.Image && type != MediaType.Video && type != MediaType.HLS_VIDEO) {
                    return@mapNotNull null
                }
                MediaItem(
                    mid = attachment.mid,
                    url = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, appUser.baseUrl).orEmpty(),
                    type = type
                )
            }
        val startIndex = visualMediaItems.indexOfFirst { it.mid == tappedAttachmentMid }
            .takeIf { it >= 0 }
            ?: return
        val params = MediaViewerParams(
            mediaItems = visualMediaItems,
            index = startIndex,
            tweetId = message.id,
            authorId = message.authorId,
            imageOwnerId = appUser.mid
        )
        FullScreenPlayerManager.setVideoListFromMediaItems(params.mediaItems, params.index)
        VideoManager.suspendFeedActivityForFullScreen(tappedAttachmentMid)
        VideoManager.pauseVideo(tappedAttachmentMid)
        navController.navigate(NavTweet.MediaViewer(params))
    }
    
    // Use visibility-based video loading with debouncing
    val visibleMessages by remember(listState, chatMessages, leadingNonMessageItemCount) {
        derivedStateOf {
            listState.layoutInfo.visibleItemsInfo
                .mapNotNull { item ->
                    chatMessages.getOrNull(item.index - leadingNonMessageItemCount)
                }
                .distinctBy { it.id }
        }
    }

    // Reload messages from database when screen appears (in case ViewModel was recreated)
    LaunchedEffect(key1 = Unit) {
        // Always reload messages from database when screen appears to ensure they're displayed
        // This handles the case where ViewModel was recreated or messages were cleared
        withContext(Dispatchers.IO) { viewModel.loadMessagesForScreen() }
        // Then get unread messages from network
        viewModel.fetchNewMessage()
    }
    
    // Preload videos for visible messages with shorter debouncing for LAN
    LaunchedEffect(visibleMessages, chatMessages.size) {
        delay(100) // 0.1 second debounce for faster LAN response
        visibleMessages.forEach { message ->
            message.attachments?.forEach { attachment ->
                if (attachment.type == MediaType.Video || attachment.type == MediaType.HLS_VIDEO) {
                    val mediaUrl = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, appUser.baseUrl).toString()
                    VideoManager.preloadVideo(context, attachment.mid, mediaUrl, attachment.type)
                }
            }
        }
    }
    val shouldScrollToBottom by viewModel.shouldScrollToBottom.collectAsState()
    
    // Pulling down at the top loads older messages; after a failed server
    // request it is also the retry.
    val pullRefreshState = rememberPullRefreshState(
        refreshing = isPullLoading,
        onRefresh = {
            if (!isLoadingOlderMessages) {
                coroutineScope.launch {
                    isPullLoading = true
                    try {
                        withContext(Dispatchers.IO) { viewModel.loadOlderMessages(isPull = true) }
                    } finally {
                        isPullLoading = false
                    }
                }
            }
        }
    )

    // Load older messages each time the list reaches its top. The previous
    // effect was keyed on a remembered state object, so it ran only once.
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.totalItemsCount > 0 && listState.firstVisibleItemIndex <= 2 }
            .distinctUntilChanged()
            .filter { it }
            .collect { withContext(Dispatchers.IO) { viewModel.loadOlderMessages() } }
    }
    
    // Observe toast messages
    val toastMessage by viewModel.toastMessage.collectAsState()
    LaunchedEffect(toastMessage) {
        toastMessage?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            viewModel.clearToastMessage()
        }
    }
    val focusManager = LocalFocusManager.current
    
    // Global state to control full screen display
    var showFullScreen by remember { mutableStateOf(false) }
    var fullScreenAttachment by remember { mutableStateOf<us.fireshare.tweet.datamodel.MimeiFileType?>(null) }
    var fullScreenBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var fullScreenMessage by remember { mutableStateOf<ChatMessage?>(null) } // Store message to access all attachments

    var pendingScrollJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            pendingScrollJob?.cancel()
            pendingScrollJob = null
        }
    }

    fun scrollToBottom() {
        if (chatMessages.isNotEmpty()) {
            pendingScrollJob?.cancel()
            val job = coroutineScope.launch {
                try {
                    val newestMessageIndex = leadingNonMessageItemCount + chatMessages.lastIndex
                    listState.scrollToItem(newestMessageIndex)
                } finally {
                    pendingScrollJob = null
                }
            }
            pendingScrollJob = job
        }
    }

    SideEffect {
        if (!didApplyInitialMessageAnchor && chatMessages.isNotEmpty()) {
            val newestMessageIndex = leadingNonMessageItemCount + chatMessages.lastIndex
            listState.requestScrollToItem(newestMessageIndex)
            didApplyInitialMessageAnchor = true
        }
    }

    LaunchedEffect(Unit) {
        // Clear badge when entering chat screen
        BadgeStateManager.clearBadge()
        
        // Clear system notifications when entering chat screen
        SystemNotificationManager.clearNotification(context, 1001)
        
        // Assume user read new message when opening this chat screen.
        // Upon opening ChatBox, set new message flag to false in chatSession list.
        viewModel.chatListViewModel?.updateSession(null,
            hasNews = false, receiptId = viewModel.receiptId)
        
        // Add a small delay before starting periodic fetching to avoid immediate recompositions
        delay(1000)
        
        while (true) {
            try {
                withContext(Dispatchers.IO) {
                    viewModel.fetchNewMessage()
                }
            } catch (e: Exception) {
                // Log error but don't let it break the periodic fetching
                Timber.e("ChatScreen - Error fetching new messages: ${e.message}")
                // Add longer delay on error to prevent rapid retries
                delay(5000)
            }
            delay(15_000)
        }
    }

    // Scroll to bottom when current user sends a message
    LaunchedEffect(shouldScrollToBottom) {
        if (shouldScrollToBottom && chatMessages.isNotEmpty()) {
            val newestMessageIndex = leadingNonMessageItemCount + chatMessages.lastIndex
            listState.animateScrollToItem(newestMessageIndex)
            // Reset the flag
            viewModel.resetScrollToBottomFlag()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.primary,
                ),
                title = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        UserAvatar(user = receipt, size = 40)
                        Text(
                            text = "${receipt.name} @${receipt.username}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                        Spacer(modifier = Modifier.fillMaxWidth())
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
//        bottomBar = { BottomNavigationBar(navController, 1) }
    ) { innerPadding ->
        Surface(modifier = Modifier.padding(innerPadding)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        // Hide keyboard when tapping outside
                        keyboardController?.hide()
                        focusManager.clearFocus()
                    }
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pullRefresh(pullRefreshState)
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = 80.dp), // Increased padding for new input design
                        state = listState,
                        verticalArrangement = Arrangement.Top
                    ) {
                        // Show loading indicator at the top when loading older messages
                        if (showOlderSpinner) {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.loading_older_messages),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                        )
                                    }
                                }
                            }
                        }

                        // Show "No more messages" indicator at the top if no more messages
                        if (showNoMoreMessages) {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.no_more_messages),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        }

                        itemsIndexed(
                            chatMessages,
                            key = { _, msg -> msg.id }
                        ) { index, msg ->
                            // Add time divider if more than 1 hour difference from previous message
                            if (index > 0) {
                                val previousMessage = chatMessages[index - 1]
                                val timeDifference = msg.timestamp - previousMessage.timestamp
                                val oneHourInMillis = 60L * 60L * 1000L // 1 hour in milliseconds

                                if (timeDifference > oneHourInMillis) {
                                    // Time divider
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 0.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.Center
                                        ) {
                                            HorizontalDivider(
                                                modifier = Modifier
                                                    .padding(start = 8.dp)
                                                    .weight(1f),
                                                thickness = 1.dp,
                                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                                            )
                                            Text(
                                                text = formatTimestamp(msg.timestamp),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface.copy(
                                                    alpha = 0.6f
                                                ),
                                                modifier = Modifier.padding(horizontal = 12.dp)
                                            )
                                            HorizontalDivider(
                                                modifier = Modifier
                                                    .padding(end = 8.dp)
                                                    .weight(1f),
                                                thickness = 1.dp,
                                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                                            )
                                        }
                                    }
                                }
                            }

                            ChatItem(
                                viewModel = viewModel,
                                message = msg,
                                messages = chatMessages,
                                onImageClick = { attachment, bitmap ->
                                    fullScreenAttachment = attachment
                                    fullScreenBitmap = bitmap
                                    fullScreenMessage = msg // Store message for navigation
                                    showFullScreen = true
                                },
                                onVideoClick = { attachment ->
                                    openChatVideoInSharedViewer(msg, attachment.mid)
                                }
                            )
                        }
                    }

                    PullRefreshIndicator(
                        refreshing = isPullLoading,
                        state = pullRefreshState,
                        modifier = Modifier.align(Alignment.TopCenter)
                    )
                }
                ChatInput(
                    viewModel = viewModel,
                    onFocusGained = { scrollToBottom() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 4.dp, vertical = 8.dp)
                )
            }
        }
    }
    
    // Full screen overlays - rendered at the top level (same as MediaItemView)
    if (showFullScreen && fullScreenAttachment != null) {
        val attachment = fullScreenAttachment!!
        
        when (attachment.type) {
            MediaType.Image -> {
                // Get all image attachments from the message for navigation
                val message = fullScreenMessage
                val allAttachments = message?.attachments ?: emptyList()
                val imageAttachments = allAttachments.mapIndexedNotNull { idx, item ->
                    val inferredType = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(item)
                    if (inferredType == MediaType.Image) {
                        Triple(idx, item.mid, us.fireshare.tweet.HproseInstance.getMediaUrl(item.mid, appUser.baseUrl).toString())
                    } else {
                        null
                    }
                }
                
                // Find current image index
                val currentImageIndexInList = imageAttachments.indexOfFirst { (idx, _, _) ->
                    allAttachments[idx].mid == attachment.mid
                }
                
                // Get list of image URLs
                val imageUrls = imageAttachments.map { (_, _, url) -> url }
                
                Dialog(
                    onDismissRequest = { 
                        showFullScreen = false
                        fullScreenAttachment = null
                        fullScreenBitmap = null
                        fullScreenMessage = null
                    },
                    properties = DialogProperties(
                        usePlatformDefaultWidth = false,
                        dismissOnBackPress = true,
                        dismissOnClickOutside = true,
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                    ) {
                        us.fireshare.tweet.widget.AdvancedImageViewer(
                            imageUrl = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, appUser.baseUrl),
                            imageMid = attachment.mid,
                            ownerId = appUser.mid,
                            enableLongPress = true,
                            initialBitmap = fullScreenBitmap,
                            onClose = { 
                                showFullScreen = false
                                fullScreenAttachment = null
                                fullScreenBitmap = null
                                fullScreenMessage = null
                            },
                            modifier = Modifier.fillMaxSize(),
                            imageUrls = if (imageUrls.size > 1) imageUrls else null,
                            onNextImage = {
                                if (imageAttachments.isNotEmpty() && message != null) {
                                    // Wrap around: if at last image, go to first
                                    val nextIndex = if (currentImageIndexInList >= imageAttachments.size - 1) {
                                        0 // Wrap to first image
                                    } else {
                                        currentImageIndexInList + 1
                                    }
                                    val (nextMediaIndex, _, _) = imageAttachments[nextIndex]
                                    fullScreenAttachment = message.attachments!![nextMediaIndex]
                                    fullScreenBitmap = null // Reset bitmap to load new image
                                }
                            },
                            onPreviousImage = {
                                if (imageAttachments.isNotEmpty() && message != null) {
                                    // Wrap around: if at first image, go to last
                                    val prevIndex = if (currentImageIndexInList <= 0) {
                                        imageAttachments.size - 1 // Wrap to last image
                                    } else {
                                        currentImageIndexInList - 1
                                    }
                                    val (prevMediaIndex, _, _) = imageAttachments[prevIndex]
                                    fullScreenAttachment = message.attachments!![prevMediaIndex]
                                    fullScreenBitmap = null // Reset bitmap to load new image
                                }
                            }
                        )
                    }
                }
            }
            MediaType.Video, MediaType.HLS_VIDEO -> Unit
            else -> {
                // For other file types, do nothing
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.R)
@Composable
fun ChatItem(
    viewModel: ChatViewModel,
    message: ChatMessage,
    messages: List<ChatMessage>,
    onImageClick: (us.fireshare.tweet.datamodel.MimeiFileType, android.graphics.Bitmap?) -> Unit,
    onVideoClick: (us.fireshare.tweet.datamodel.MimeiFileType) -> Unit
) {
    val attachmentWidth = LocalConfiguration.current.screenWidthDp.dp * 0.6f
    val isSentByCurrentUser = message.authorId == appUser.mid
    val receipt by viewModel.receipt.collectAsState()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val guestReminderText = stringResource(R.string.guest_reminder)
    
    val pendingAttachment = message.localAttachmentUri?.takeIf { isSentByCurrentUser }

    // Determine if this is the last message from this party
    val currentMessageIndex = messages.indexOf(message)
    val isLastMessageFromParty = if (isSentByCurrentUser) {
        // Check if this is the last message from current user
        currentMessageIndex == messages.lastIndex || 
        (currentMessageIndex < messages.lastIndex && 
         messages[currentMessageIndex + 1].authorId != appUser.mid)
    } else {
        // Check if this is the last message from other user
        currentMessageIndex == messages.lastIndex || 
        (currentMessageIndex < messages.lastIndex && 
         messages[currentMessageIndex + 1].authorId == appUser.mid)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 4.dp),
        horizontalAlignment = if (isSentByCurrentUser) Alignment.End else Alignment.Start
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isSentByCurrentUser) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Top
        ) {
            if (!isSentByCurrentUser) {
                UserAvatar(user = receipt, size = 32)
                Spacer(modifier = Modifier.width(8.dp))
            } else {
                // Reserve the other party's avatar column (32dp avatar + 8dp spacing)
                // so long bubbles fill the middle area and stop exactly where their
                // bubble would start, matching the iOS chat layout.
                Spacer(modifier = Modifier.width(40.dp))
            }

            // Message content in a column with two rows. weight(1f) fills the
            // space between the two avatar columns.
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = if (isSentByCurrentUser) Alignment.End else Alignment.Start
            ) {
                if (message.content?.isNotBlank() == true) {
                    var copyMenuExpanded by remember { mutableStateOf(false) }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = if (isLastMessageFromParty) {
                            ChatBubbleShape(isSentByCurrentUser)
                        } else {
                            regularChatBubbleShape()
                        },
                        modifier = Modifier.padding(4.dp)
                    ) {
                        Box {
                            // SelectableText renders URLs/mentions via buildAnnotatedText
                            // (same as tweet bodies) and opens URL taps in the browser.
                            // selectable=false: no selection handles; long-press shows
                            // the copy menu through SelectableText's own gesture
                            // detector (a parent's separate detector never fires).
                            SelectableText(
                                text = message.content,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectable = false,
                                onLongPress = { copyMenuExpanded = true },
                                modifier = Modifier.padding(8.dp)
                            )
                            DropdownMenu(
                                expanded = copyMenuExpanded,
                                onDismissRequest = { copyMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.copy_text)) },
                                    leadingIcon = {
                                        Icon(Icons.Filled.ContentCopy, contentDescription = null)
                                    },
                                    onClick = {
                                        message.content?.let {
                                            val clipboardManager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            clipboardManager.setPrimaryClip(ClipData.newPlainText("Chat message", it))
                                        }
                                        copyMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
                
                // Second row: Media preview grid (if attachments exist)
                message.attachments?.let { attachments ->
                    if (attachments.isNotEmpty()) {
                    // Long-press menu (Save / Share). The multi-attachment layout
                    // names no single file, so it only applies to one attachment.
                    val menuAttachment = attachments.singleOrNull()
                    var attachmentMenuExpanded by remember { mutableStateOf(false) }
                    Box(
                        modifier = if (menuAttachment != null) {
                            Modifier.onAttachmentLongPress { attachmentMenuExpanded = true }
                        } else Modifier
                    ) {
                        // Check if all attachments are documents
                        val allDocuments = attachments.all { 
                            val type = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(it)
                            isDocumentType(type)
                        }
                        
                        if (allDocuments) {
                            // Document messages: no background container
                            us.fireshare.tweet.widget.DocumentAttachmentsView(
                                documents = attachments,
                                baseUrl = appUser.baseUrl,
                                maxDocuments = null,
                                modifier = Modifier.padding(4.dp).width(attachmentWidth)
                            )
                        } else {
                            // Media messages: keep background container
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = if (isLastMessageFromParty) {
                                    ChatBubbleShape(isSentByCurrentUser)
                                } else {
                                    regularChatBubbleShape()
                                },
                                modifier = Modifier.padding(4.dp)
                            ) {
                                ChatMediaPreview(
                                    attachments = attachments,
                                    modifier = Modifier.width(attachmentWidth),
                                    onImageClick = { bitmap -> onImageClick(attachments.first(), bitmap) },
                                    onVideoClick = { onVideoClick(attachments.first()) }
                                )
                            }
                        }
                        if (menuAttachment != null) {
                            ChatAttachmentMenu(
                                attachment = menuAttachment,
                                expanded = attachmentMenuExpanded,
                                onDismiss = { attachmentMenuExpanded = false }
                            )
                        }
                    }
                    }
                }
                
                if (pendingAttachment != null) {
                    ChatMediaPreview(
                        attachments = emptyList(),
                        modifier = Modifier.width(attachmentWidth),
                        localAttachmentUri = pendingAttachment
                    )
                    // A failed upload shows the error mark beside it instead.
                    if (message.success) Row(
                        modifier = Modifier.width(attachmentWidth).padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.sending_attachment_background),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            // Show failure icon for failed messages sent by current user (behind message)
            if (isSentByCurrentUser && !message.success) {
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.Error,
                    contentDescription = stringResource(R.string.message_failed_send_tap_error),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .size(20.dp)
                        .align(Alignment.CenterVertically)
                        .clickable {
                            if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                                return@clickable
                            }

                            viewModel.viewModelScope.launch(Dispatchers.IO) {
                                viewModel.resendMessage(message)
                            }
                        }
                )
            }
            
            if (isSentByCurrentUser) {
                Spacer(modifier = Modifier.width(8.dp))
                UserAvatar(user = appUser, size = 32)
            } else {
                // Reserve the current user's avatar column (see comment on the left side).
                Spacer(modifier = Modifier.width(40.dp))
            }
        }

        // Timestamps only appear as the centered divider in the message list when
        // two consecutive messages are more than an hour apart.
    }
}

/**
 * Calls [onLongPress] when the attachment is held. It watches the Initial pass because
 * the image, video and document views below consume the press in their own tap
 * handlers, so a normal detector here would never fire. Once the long press fires,
 * the rest of the gesture is consumed so the attachment's tap action does not also
 * run on release. Moving past the touch slop (a scroll) cancels it.
 */
private fun Modifier.onAttachmentLongPress(onLongPress: () -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var cancelled = false
            val timedOut = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (!cancelled) {
                    val change = awaitPointerEvent(PointerEventPass.Initial)
                        .changes.firstOrNull { it.id == down.id }
                    cancelled = change == null || !change.pressed || change.isConsumed ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                }
            } == null
            if (timedOut) {
                onLongPress()
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }

@Composable
private fun ChatAttachmentMenu(
    attachment: MimeiFileType,
    expanded: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val activityViewModel: ActivityViewModel = hiltViewModel(LocalActivity.current as ComponentActivity)
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        // An HLS video is a playlist package, not a single downloadable file.
        if (attachment.type != MediaType.HLS_VIDEO) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.save)) },
                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                onClick = {
                    onDismiss()
                    saveChatAttachment(context, attachment)
                }
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.share)) },
            leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
            onClick = {
                onDismiss()
                shareChatAttachmentLink(context, attachment, activityViewModel.systemDomainToShare.value)
            }
        )
    }
}

/** Saves the original file with the system download manager: images to Pictures,
 *  videos to Movies, audio to Music, everything else to Downloads. */
private fun saveChatAttachment(context: Context, attachment: MimeiFileType) {
    val url = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, appUser.baseUrl) ?: return
    val type = inferMediaTypeFromAttachment(attachment)
    val directory = when (type) {
        MediaType.Image -> Environment.DIRECTORY_PICTURES
        MediaType.Video -> Environment.DIRECTORY_MOVIES
        MediaType.Audio -> Environment.DIRECTORY_MUSIC
        else -> Environment.DIRECTORY_DOWNLOADS
    }
    val fileName = attachment.fileName?.trim()?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
        ?: "${attachment.mid}.${defaultExtension(type)}"
    downloadFile(context, url, fileName, directory)
}

private fun defaultExtension(type: MediaType): String = when (type) {
    MediaType.Image -> "jpg"
    MediaType.Video -> "mp4"
    MediaType.Audio -> "m4a"
    MediaType.PDF -> "pdf"
    MediaType.Word -> "docx"
    MediaType.Excel -> "xlsx"
    MediaType.PPT -> "pptx"
    MediaType.Zip -> "zip"
    MediaType.Txt -> "txt"
    MediaType.Html -> "html"
    MediaType.HLS_VIDEO, MediaType.Unknown -> "bin"
}

/**
 * Shares the attachment's link on the share domain from Settings (the user's own
 * domain, else the backend's, else dtweet.com), in the same /ipfs/ or /mm/ form the
 * app itself downloads from.
 */
private fun shareChatAttachmentLink(context: Context, attachment: MimeiFileType, systemDomain: String?) {
    // The user's own domain keeps http:// when bare; the backend domain is an
    // HTTPS app-link host (dtweet Worker), as on iOS.
    var domain = appUser.domainToShare?.trim()?.takeIf { it.isNotEmpty() }
        ?: systemDomain?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        ?: SHARE_DEEPLINK_DOMAIN
    if (!domain.startsWith("http://") && !domain.startsWith("https://")) {
        domain = "http://$domain"
    }
    val link = us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, domain.trimEnd('/')) ?: return
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        putExtra(Intent.EXTRA_TEXT, link)
        type = "text/plain"
    }
    context.startActivity(Intent.createChooser(sendIntent, null))
}

@Composable
fun ChatInput(
    viewModel: ChatViewModel,
    modifier: Modifier = Modifier,
    onFocusGained: () -> Unit = {},
) {
    val textState by viewModel.message
    val selectedAttachment by viewModel.selectedAttachment
    val hasInput = textState.isNotBlank() || selectedAttachment != null
    val isSending = remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val guestReminderText = stringResource(R.string.guest_reminder)
    
    // Track focus state
    var isFocused by remember { mutableStateOf(false) }
    
    // Call onFocusGained when focus is gained
    LaunchedEffect(isFocused) {
        if (isFocused) {
            // Add a small delay to allow keyboard to start appearing
            delay(100)
            onFocusGained()
        }
    }
    
    // Function to send message while maintaining focus
    fun sendMessage() {
        // Check if there's input and we're not already sending
        val currentText = textState
        val currentAttachment = selectedAttachment
        val hasCurrentInput = currentText.isNotBlank() || currentAttachment != null
        
        if (hasCurrentInput && !isSending.value) {
            if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                return
            }

            isSending.value = true
            
            // Clear input immediately to show it's been sent
            viewModel.message.value = ""
            viewModel.selectedAttachment.value = null
            
            // Send message in background
            viewModel.viewModelScope.launch(Dispatchers.IO) {
                viewModel.sendMessage(currentText, currentAttachment, context)
                isSending.value = false
                // Ensure focus is maintained after sending
                withContext(Dispatchers.Main) {
                    focusRequester.requestFocus()
                }
            }
        }
    }
    
    // Function to check if file is within size limits
    fun isFileSizeValid(uri: Uri): Boolean {
        return try {
            val inputStream = context.contentResolver.openInputStream(uri)
            val fileSize = inputStream?.available() ?: 0
            inputStream?.close()
            fileSize <= TW_CONST.MAX_FILE_SIZE
        } catch (_: Exception) {
            false
        }
    }
    
    // File picker launcher for single file selection
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            if (isFileSizeValid(it)) {
                viewModel.selectedAttachment.value = it
            } else {
                val videoTooLargeMessage = context.getString(R.string.video_file_too_large)
                Toast.makeText(context, videoTooLargeMessage, Toast.LENGTH_LONG).show()
            }
        }
    }
    
    // Function to get filename from URI
    @Composable
    fun getFileName(uri: Uri): String {
        val unknownFile = stringResource(R.string.unknown_file)
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                cursor.moveToFirst()
                cursor.getString(nameIndex) ?: unknownFile
            } ?: unknownFile
        } catch (_: Exception) {
            unknownFile
        }
    }

    Column(
        modifier = modifier.fillMaxWidth()
    ) {
        // Top shadow as divider
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f),
//                    shape = RoundedCornerShape(0.dp)
                )
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Attachment button
            IconButton(
                onClick = {
                    if (!requireAuthenticatedUser(context, navController, guestReminderText)) {
                        return@IconButton
                    }
                    filePickerLauncher.launch(arrayOf("*/*"))
                },
                modifier = Modifier.size(40.dp),
                enabled = !isSending.value
            ) {
                Icon(
                    imageVector = Icons.Default.AttachFile,
                    contentDescription = stringResource(R.string.attached_file),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Text input field with rounded corners
            OutlinedTextField(
                value = textState,
                onValueChange = { viewModel.message.value = it },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(max = 120.dp)
                    .focusRequester(focusRequester)
                    .onFocusChanged { focusState ->
                        isFocused = focusState.isFocused
                    },
                placeholder = {
                    Text(
                        text = stringResource(R.string.type_message),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                },
                keyboardOptions = KeyboardOptions.Default.copy(
                    imeAction = ImeAction.Default,
                    keyboardType = KeyboardType.Text
                ),
                keyboardActions = KeyboardActions(
                    onSend = {
                        sendMessage()
                    }
                ),
                shape = RoundedCornerShape(20.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                singleLine = false,
                maxLines = 5,
                enabled = true
            )

            Spacer(modifier = Modifier.width(8.dp))

            // Send button without background decoration
            IconButton(
                onClick = {
                    sendMessage()
                },
                modifier = Modifier.size(40.dp),
                enabled = hasInput
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(R.string.send),
                    tint = if (hasInput)
                        MaterialTheme.colorScheme.primary
                    else
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    modifier = Modifier
                        .size(24.dp)
                        .scale(scaleX = -1f, scaleY = 1f)
                )
            }
        }
        
        // Display selected attachment filename with remove button
        selectedAttachment?.let { uri ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Remove button
                IconButton(
                    onClick = {
                        viewModel.selectedAttachment.value = null
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.remove_attachment),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
                
                Spacer(modifier = Modifier.width(8.dp))
                
                // Filename
                Text(
                    text = getFileName(uri),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun formatTimestamp(timestamp: Long): String {
    val date = Date(timestamp)
    val calendar = java.util.Calendar.getInstance()
    val messageCalendar = java.util.Calendar.getInstance().apply { time = date }
    
    val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    
    return when {
        // Same day
        calendar.get(java.util.Calendar.YEAR) == messageCalendar.get(java.util.Calendar.YEAR) &&
        calendar.get(java.util.Calendar.DAY_OF_YEAR) == messageCalendar.get(java.util.Calendar.DAY_OF_YEAR) -> {
            timeFormat.format(date)
        }
        // Yesterday
        calendar.get(java.util.Calendar.YEAR) == messageCalendar.get(java.util.Calendar.YEAR) &&
        calendar.get(java.util.Calendar.DAY_OF_YEAR) == messageCalendar.get(java.util.Calendar.DAY_OF_YEAR) + 1 -> {
            "${stringResource(R.string.yesterday)} ${timeFormat.format(date)}"
        }
        // Other days
        else -> {
            dateFormat.format(date)
        }
    }
}

/**
 * Determines if a media type is a document (should be in DocumentAttachmentsView)
 */
private fun isDocumentType(type: MediaType): Boolean {
    return when (type) {
        MediaType.PDF, MediaType.Word, MediaType.Excel, MediaType.PPT,
        MediaType.Zip, MediaType.Txt, MediaType.Html, MediaType.Unknown -> true
        else -> false
    }
}

@RequiresApi(Build.VERSION_CODES.R)
@Composable
fun ChatMediaPreview(
    attachments: List<us.fireshare.tweet.datamodel.MimeiFileType>,
    modifier: Modifier = Modifier.fillMaxWidth(0.8f),
    localAttachmentUri: String? = null,
    onImageClick: ((android.graphics.Bitmap?) -> Unit)? = null,
    onVideoClick: (() -> Unit)? = null
) {
    if (attachments.isEmpty() && localAttachmentUri == null) return

    // Determine if we're displaying from local Uri or from network
    val isLocalDisplay = localAttachmentUri != null && attachments.isEmpty()
    
    // For chat messages, we'll show a simple preview of the first attachment
    val attachment = if (attachments.isNotEmpty()) attachments.first() else null
    val mediaUrl = if (attachment != null) {
        us.fireshare.tweet.HproseInstance.getMediaUrl(attachment.mid, appUser.baseUrl)
    } else {
        null
    }

    // Video preloading is handled by the main ChatScreen component with debouncing

    // Helper function to apply aspect ratio rule: use 0.8 if aspect ratio is smaller than 0.8, otherwise use original value
    fun applyAspectRatioRule(originalAspectRatio: Float?): Float {
        return when {
            originalAspectRatio == null -> 16f / 9f // Default aspect ratio
            originalAspectRatio < 0.8f -> 0.8f // Use 0.8 if smaller than 0.8
            else -> originalAspectRatio // Use original value if >= 0.8
        }
    }

    val adjustedAspectRatio = applyAspectRatioRule(attachment?.aspectRatio)

    Box(
        modifier = modifier
            .aspectRatio(adjustedAspectRatio)
            .heightIn(max = 200.dp)
            .clip(RoundedCornerShape(8.dp))
    ) {
        // Handle local display (optimistic UI)
        when {
            isLocalDisplay -> {
                // Display from local Uri
                val context = LocalContext.current
                val localUri = remember(localAttachmentUri) { localAttachmentUri.toUri() }
                
                // Detect media type from local file
                var mediaType by remember(localUri) { mutableStateOf(MediaType.Unknown) }
                LaunchedEffect(localUri) {
                    mediaType = withContext(Dispatchers.IO) {
                        us.fireshare.tweet.service.FileTypeDetector.detectFileType(context, localUri)
                    }
                }
                
                when (mediaType) {
                    MediaType.Image -> {
                        // Display local image
                        var localBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
                        
                        LaunchedEffect(localUri) {
                            withContext(Dispatchers.IO) {
                                try {
                                    val source = android.graphics.ImageDecoder.createSource(context.contentResolver, localUri)
                                    localBitmap = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                                        val dimension = maxOf(info.size.width, info.size.height)
                                        decoder.setTargetSampleSize((dimension / 640).coerceAtLeast(1))
                                    }
                                } catch (e: Exception) {
                                    Timber.tag("ChatMediaPreview").e(e, "Error loading local image")
                                }
                            }
                        }
                        
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { onImageClick?.invoke(localBitmap) }
                        ) {
                            localBitmap?.let { bitmap ->
                                androidx.compose.foundation.Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = stringResource(R.string.local_image),
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                                )
                            } ?: run {
                                // Show loading placeholder
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(32.dp),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                    MediaType.Video, MediaType.HLS_VIDEO -> {
                        // Display local video preview (thumbnail)
                        var videoThumbnail by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
                        
                        LaunchedEffect(localUri) {
                            withContext(Dispatchers.IO) {
                                // FIX P0-3: Ensure MediaMetadataRetriever is always released
                                val retriever = android.media.MediaMetadataRetriever()
                                try {
                                    retriever.setDataSource(context, localUri)
                                    videoThumbnail = retriever.getScaledFrameAtTime(
                                        0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640
                                    )
                                } catch (e: Exception) {
                                    Timber.tag("ChatMediaPreview").e(e, "Error loading video thumbnail")
                                } finally {
                                    try {
                                        retriever.release()
                                    } catch (e: Exception) {
                                        // Ignore release errors
                                        Timber.tag("ChatMediaPreview").w(e, "Error releasing MediaMetadataRetriever")
                                    }
                                }
                            }
                        }
                        
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { onVideoClick?.invoke() }
                        ) {
                            videoThumbnail?.let { bitmap ->
                                androidx.compose.foundation.Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = stringResource(R.string.video_thumbnail),
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                                )
                                // Play icon overlay
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = stringResource(R.string.play),
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .size(48.dp)
                                        .background(Color.Black.copy(alpha = 0.5f), androidx.compose.foundation.shape.CircleShape),
                                    tint = Color.White
                                )
                            } ?: run {
                                // Show loading placeholder
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(32.dp),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        // Show the selected filename for documents and audio.
                        var fileName by remember(localUri) { mutableStateOf<String?>(null) }
                        LaunchedEffect(localUri) {
                            fileName = withContext(Dispatchers.IO) {
                                try {
                                    context.contentResolver.query(
                                        localUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                                    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                                } catch (_: RuntimeException) {
                                    null
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = fileName ?: stringResource(R.string.unknown_file),
                                modifier = Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            attachment != null -> {
                // Display from network (normal flow)
                when (attachment.type) {
                    MediaType.Image -> {
                // Track visibility for priority-based loading (same as MediaItemView)
                var isVisible by remember { mutableStateOf(true) }
                var currentBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
                
                // Use a Box with clickable modifier to handle image clicks (same as MediaItemView)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .onGloballyPositioned { layoutCoordinates ->
                            // Update visibility based on actual layout - if item has size, it's visible
                            val hasSize = layoutCoordinates.size.width > 0 && layoutCoordinates.size.height > 0
                            isVisible = hasSize
                        }
                        .clickable { onImageClick?.invoke(currentBitmap) }
                ) {
                    us.fireshare.tweet.widget.ImageViewer(
                        imageUrl = mediaUrl,
                        imageMid = attachment.mid,
                        ownerId = appUser.mid,
                        modifier = Modifier.fillMaxSize(),
                        enableLongPress = false, // Disable long press to allow clickable to work
                        inPreviewGrid = true, // Use preview grid mode like MediaCell
                        isVisible = isVisible, // Track visibility for priority loading
                        loadOriginalImage = false, // Load compressed images first for preview (same as MediaCell)
                        onBitmapLoaded = { bitmap -> currentBitmap = bitmap }
                    )
                }
            }

            MediaType.Video, MediaType.HLS_VIDEO -> {
                // Use a completely stable approach with key (same as MediaCell)
                val videoMid = attachment.mid

                // Use key with stable identifier to prevent recreation (same as MediaItemView)
                key("chat_video_${videoMid}_0") {
                    us.fireshare.tweet.widget.VideoPreview(
                        url = mediaUrl,
                        modifier = Modifier.fillMaxSize(),
                        index = 0,
                        autoPlay = true,
                        inPreviewGrid = true,
                        callback = { _ ->
                            // Open full-screen with the same video player
                            onVideoClick?.invoke()
                        },
                        videoMid = videoMid,
                        videoType = attachment.type
                    )
                }
            }

            MediaType.Audio -> {
                us.fireshare.tweet.widget.AudioPlayer(
                    attachments,
                    0,
                )
            }

            else -> {
                // Check if this is a document type
                val inferredType = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(attachment)
                if (isDocumentType(inferredType)) {
                    // Show documents using DocumentAttachmentsView
                    // Separate documents from media if there are multiple attachments
                    val documentAttachments = attachments.filter { 
                        val type = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(it)
                        isDocumentType(type)
                    }
                    val mediaAttachments = attachments.filter { 
                        val type = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(it)
                        !isDocumentType(type)
                    }
                    
                    Column(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // Show media attachments first if any
                        if (mediaAttachments.isNotEmpty()) {
                            ChatMediaPreview(
                                attachments = mediaAttachments,
                                localAttachmentUri = null, // This is for existing messages, no local Uri
                                onImageClick = onImageClick,
                                onVideoClick = onVideoClick
                            )
                        }
                        
                        // Show document attachments
                        if (documentAttachments.isNotEmpty()) {
                            us.fireshare.tweet.widget.DocumentAttachmentsView(
                                documents = documentAttachments,
                                baseUrl = appUser.baseUrl,
                                maxDocuments = null // Show all documents in chat
                            )
                        }
                    }
                } else {
                    // For unknown file types, show a file icon with filename
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.AttachFile,
                            contentDescription = stringResource(R.string.file_attachment),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = attachment.fileName ?: stringResource(R.string.unknown_file),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
                }
            }
            else -> {
                // No valid display source
            }
        }
    }
}
