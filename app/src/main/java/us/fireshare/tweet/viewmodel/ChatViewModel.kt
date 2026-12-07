package us.fireshare.tweet.viewmodel

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.R
import us.fireshare.tweet.chat.ChatRepository
import us.fireshare.tweet.chat.ChatSessionRepository
import us.fireshare.tweet.chat.chatErrorMessage
import us.fireshare.tweet.datamodel.ChatMessage
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.datamodel.toChatMessage
import us.fireshare.tweet.service.PendingChatUploads
import us.fireshare.tweet.service.SendChatMessageWorker

@HiltViewModel( assistedFactory = ChatViewModel.ChatViewModelFactory::class)
class ChatViewModel @AssistedInject constructor(
    @Assisted val receiptId: MimeiId,
    private val chatRepository: ChatRepository,
    private val chatSessionRepository: ChatSessionRepository,
    @param:ApplicationContext private val appContext: Context
    ): ViewModel() {
    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> get() = _chatMessages.asStateFlow()

    private val _receipt =
        MutableStateFlow<User>(User(mid = TW_CONST.GUEST_ID, baseUrl = appUser.baseUrl))
    val receipt: StateFlow<User> get() = _receipt.asStateFlow()

    var message = mutableStateOf("")
    var selectedAttachment = mutableStateOf<Uri?>(null)
    var chatListViewModel: ChatListViewModel? = null

    // Toast message state
    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> get() = _toastMessage.asStateFlow()

    private val _resendingMessageIds = MutableStateFlow<Set<String>>(emptySet())
    val resendingMessageIds: StateFlow<Set<String>> = _resendingMessageIds.asStateFlow()

    // Pagination state
    private val _isLoadingOlderMessages = MutableStateFlow(false)
    val isLoadingOlderMessages: StateFlow<Boolean> get() = _isLoadingOlderMessages.asStateFlow()

    /** Where paging back stands on the server once the local cache is used up. */
    enum class ServerHistory {
        MORE,          // the server may hold older messages
        FAILED,        // the last request failed; a pull retries it
        REACHED_START  // nothing older is stored
    }

    // Older messages come from the local cache first, then from the account's root
    // node, paged back from the oldest message held here.
    private val _serverHistory = MutableStateFlow(ServerHistory.MORE)
    val serverHistory: StateFlow<ServerHistory> get() = _serverHistory.asStateFlow()

    // Set when a restore from the server already reached the conversation start.
    // The screen shows only the newest cached messages, so the start is reported
    // once paging has also used up the cache, without asking the server again.
    private var restoreReachedStart = false

    // State to trigger scroll to bottom when current user sends a message
    private val _shouldScrollToBottom = MutableStateFlow(false)
    val shouldScrollToBottom: StateFlow<Boolean> get() = _shouldScrollToBottom.asStateFlow()

    companion object {
        private const val MESSAGES_PER_PAGE = 10  // Load only 10 most recent messages initially
        private const val OLDER_PAGE_SIZE = 20

        /**
         * Identifies a message across its local and server copies. A message this
         * device sent keeps a local id, but the server copy carries the same author
         * and millisecond timestamp.
         */
        private fun historyKey(message: ChatMessage) = "${message.authorId}|${message.timestamp}"
        
        /**
         * Helper function to check if a message is new (not already in the list)
         */
        private fun isNewMessage(message: ChatMessage, existingMessages: List<ChatMessage>): Boolean {
            val existingIds = existingMessages.map { it.id }.toSet()
            return message.id !in existingIds
        }
    }

    init {
        // Load initial data
        viewModelScope.launch(Dispatchers.IO) {
            // OPTIMIZED: Load cached user data FIRST to avoid blocking screen
            val cachedUser = TweetCacheManager.getCachedUser(receiptId)
            if (cachedUser != null && !cachedUser.isGuest()) {
                _receipt.value = cachedUser
                Timber.tag("ChatViewModel").d("Loaded cached user for chat: ${cachedUser.username}")
            } else {
                // No cached user, use guest placeholder temporarily
                _receipt.value = User(mid = receiptId, username = "loading...", baseUrl = appUser.baseUrl)
                Timber.tag("ChatViewModel").d("No cached user found, using placeholder")
            }
            
            // Messages are loaded by the chat screen (loadMessagesForScreen), not here:
            // chat list rows create this view model too, only for the recipient, and
            // loading here raced the screen's restore from the server.

            // Fetch fresh user data from network in background (slow)
            // This runs asynchronously and doesn't block the screen from appearing
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val freshUser = HproseInstance.fetchUser(receiptId)
                    if (freshUser != null && !freshUser.isGuest()) {
                        _receipt.value = freshUser
                        Timber.tag("ChatViewModel").d("Updated with fresh user data from network: ${freshUser.username}")
                    }
                } catch (e: Exception) {
                    Timber.tag("ChatViewModel").e(e, "Failed to fetch fresh user data, using cached")
                }
            }
        }
        
        // CRITICAL: Start SINGLE event listener for ALL background message uploads
        // This prevents multiple collectors from interfering with each other
        startListeningToMessageEvents()
    }
    
    /**
     * Start listening to message send events from background workers.
     * This should only be called ONCE in init block to prevent multiple collectors.
     */
    private fun startListeningToMessageEvents() {
        viewModelScope.launch {
            Timber.tag("ChatViewModel").d("Starting single event listener for receiptId: $receiptId")
            TweetNotificationCenter.events.collect { event ->
                when (event) {
                    is TweetEvent.ChatMessageSent -> {
                        if (event.message.receiptId == receiptId) {
                            Timber.tag("ChatViewModel").d("Received ChatMessageSent event: ${event.message.id}")
                            
                            _chatMessages.update { messages ->
                                if (messages.any { it.id == event.message.id }) {
                                    messages.map { if (it.id == event.message.id) event.message else it }
                                } else if (isNewMessage(event.message, messages)) {
                                    (messages + event.message).sortedBy { it.timestamp }
                                } else {
                                    messages
                                }
                            }

                            // Insert message to database
                            chatRepository.insertMessage(event.message)
                            
                            // Trigger scroll to bottom for messages from current user
                            if (event.message.authorId == appUser.mid) {
                                _shouldScrollToBottom.value = true
                            }
                            
                            // Update chat session (always update, even if message already exists)
                            val previewMessage = chatSessionRepository.updateChatSessionWithMessage(
                                appUser.mid,
                                receiptId,
                                event.message,
                                hasNews = false
                            )
                            chatListViewModel?.updateSession(previewMessage, hasNews = false)
                        }
                    }

                    is TweetEvent.ChatMessageSendFailed -> {
                        if (event.messageId == null || _chatMessages.value.any { it.id == event.messageId }) {
                            // Keep the attachment, marked failed, so it can be sent again.
                            _chatMessages.update { messages ->
                                messages.map {
                                    if (it.id == event.messageId) it.copy(success = false, errorMsg = event.error) else it
                                }
                            }
                            _toastMessage.value = "Failed to send message: ${event.error}"
                        }
                    }

                    else -> {
                        // Ignore other events
                    }
                }
            }
        }
    }

    suspend fun sendMessage(content: String, attachmentUri: Uri? = null, context: Context? = null) {
        // If there's an attachment, use background worker
        if (attachmentUri != null && context != null) {
            sendMessageWithAttachment(content, attachmentUri, context)
            return
        }

        // For text-only messages, use the original synchronous approach
        sendTextMessage(content)
    }

    private suspend fun sendTextMessage(content: String) {
        val messageContent = content.trim().ifBlank { null }

        // Get or create session ID for this conversation
        val sessionId = chatSessionRepository.getOrCreateSessionId(appUser.mid, receiptId)
        Timber.tag("ChatViewModel").d("sendTextMessage: Using sessionId=$sessionId for message, appUser=${appUser.mid}, receipt=$receiptId")

        val message = ChatMessage(
            receiptId = receiptId,
            authorId = appUser.mid,
            timestamp = System.currentTimeMillis(),
            content = messageContent,
            attachments = null,
            sessionId = sessionId
        )

        try {
            // Add message to UI immediately for instant feedback
            _chatMessages.value += message
            Timber.tag("ChatViewModel").d("sendTextMessage: Inserting message to DB: id=${message.id}, sessionId=${message.sessionId}")
            chatRepository.insertMessage(message)
            
            // Update ChatSession immediately so ChatListView reflects the change
            val previewMessage = chatSessionRepository.updateChatSessionWithMessage(
                appUser.mid,
                receiptId,
                message,
                hasNews = false
            )
            chatListViewModel?.updateSession(previewMessage, hasNews = false)
            
            // Send message and get result
            val (success, errorMsg) = HproseInstance.sendMessage(receiptId, message)
            
            if (success) {
                // Message sent successfully, ensure session is updated (already updated above)
                Timber.tag("ChatViewModel")
                    .d("sendTextMessage message sent successfully: ${message.content}")
                
                // Trigger scroll to bottom
                _shouldScrollToBottom.value = true
            } else {
                // Message failed to send, update the message with failure status
                val failedMessage = message.copy(success = false, errorMsg = errorMsg)
                _chatMessages.update { messages ->
                    messages.map { if (it.id == message.id) failedMessage else it }
                }
                chatRepository.insertMessage(failedMessage)
            }
        } catch (e: Exception) {
            Timber.tag("ChatViewModel").e(e, "Error sending text message")
            // Update message with failure status
            val failedMessage = message.copy(success = false, errorMsg = e.message ?: "Network error")
            _chatMessages.update { messages ->
                messages.map { if (it.id == message.id) failedMessage else it }
            }
            chatRepository.insertMessage(failedMessage)
        }
    }

    private suspend fun sendMessageWithAttachment(
        content: String,
        attachmentUri: Uri,
        context: Context
    ) {
        // Get or create session ID for this conversation
        val sessionId = chatSessionRepository.getOrCreateSessionId(appUser.mid, receiptId)
        
        val messageTimestamp = System.currentTimeMillis()

        // Create optimistic message with local Uri for immediate display
        val optimisticMessage = ChatMessage(
            receiptId = receiptId,
            authorId = appUser.mid,
            timestamp = messageTimestamp,
            content = content.trim().ifBlank { null },
            attachments = null, // Will be filled in when upload completes
            sessionId = sessionId,
            localAttachmentUri = attachmentUri.toString() // Store local Uri for immediate display
        )
        
        // Add optimistic message to UI immediately for instant feedback
        _chatMessages.update { messages ->
            (messages + optimisticMessage).sortedBy { it.timestamp }
        }
        
        // Trigger scroll to bottom
        _shouldScrollToBottom.value = true
        
        Timber.tag("ChatViewModel").d("Created optimistic message with local Uri: ${optimisticMessage.id}")
        PendingChatUploads.add(optimisticMessage)

        // Create work request for background processing
        val workRequest = OneTimeWorkRequestBuilder<SendChatMessageWorker>()
            .setInputData(
                workDataOf(
                    "receiptId" to receiptId,
                    "content" to content,
                    "attachmentUri" to attachmentUri.toString(),
                    "sessionId" to sessionId,
                    "messageTimestamp" to messageTimestamp,
                    "optimisticMessageId" to optimisticMessage.id // Pass message ID to replace later
                )
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                10_000L, // 10 seconds
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            .build()

        // Enqueue the work
        WorkManager.getInstance(context).enqueue(workRequest)
        
        Timber.tag("ChatViewModel").d("Enqueued background message upload worker for receiptId: $receiptId")
        // Worker completion events will be handled by the single event listener in init block
    }

    fun clearToastMessage() {
        _toastMessage.value = null
    }
    
    fun resetScrollToBottomFlag() {
        _shouldScrollToBottom.value = false
    }

    /**
     * Check new messages on writable host of an user.
     * */
    suspend fun fetchNewMessage() {
        val fetchedMessages = HproseInstance.fetchMessages(receiptId) ?: return
        val news = fetchedMessages.toMutableList()
        Timber.tag("ChatViewModel").d("fetchNewMessage fetched ${news.size} messages $receiptId")
        if (news.isNotEmpty()) {
            // Get or create session ID for this conversation
            val sessionId = chatSessionRepository.getOrCreateSessionId(appUser.mid, receiptId)

            // Add session ID to messages
            val updatedNews = news.map { message ->
                message.copy(sessionId = sessionId)
            }

            /**
             * Deduplication logic using unique message IDs to prevent message duplication.
             * Check both in-memory list and database to avoid duplicates from previewMessages.
             */
            val newMessages = chatSessionRepository.filterExistingMessages(updatedNews).filter { message ->
                // Also check in-memory list to avoid adding messages already in UI
                val isNewInMemory = isNewMessage(message, _chatMessages.value)
                
                if (!isNewInMemory) {
                    Timber.tag("ChatViewModel")
                        .d("fetchNewMessage: filtering out duplicate message with ID: ${message.id} (already in memory)")
                }
                isNewInMemory
            }
            Timber.tag("ChatViewModel")
                .d("fetchNewMessage: existing messages count: ${_chatMessages.value.size}, new messages count: ${newMessages.size}, total fetched: ${updatedNews.size}")

            // Insert only new messages to database (avoid duplicates)
            if (newMessages.isNotEmpty()) {
                chatRepository.insertMessages(newMessages)
            }

            _chatMessages.update { existing ->
                (existing + newMessages).sortedBy { it.timestamp }
            }
            // update session in memory - only update if we have new messages
            // Don't call updateChatSessionWithMessage here as it will insert messages again
            // Messages are already inserted above, just update the session metadata
            if (newMessages.isNotEmpty()) {
                val lastMessage = newMessages.maxByOrNull { it.timestamp }
                lastMessage?.let { message ->
                    Timber.tag("ChatViewModel")
                        .d("fetchNewMessage updating session with message: ${message.content}, authorId: ${message.authorId}")
                    // Just update the session, don't insert message again (it's already inserted above)
                    // updateChatSession will find the latest message from the database and update the session
                    chatSessionRepository.updateChatSession(appUser.mid, receiptId, hasNews = false)
                    // Update session in memory - use the message directly (preview will be handled by ChatListViewModel if needed)
                    chatListViewModel?.updateSession(message, hasNews = false)
                }
            } else {
                // No new messages, just mark session as read
                chatSessionRepository.updateChatSession(appUser.mid, receiptId, hasNews = false)
            }
        }
    }

    /**
     * Load the latest 20 messages from database
     */
    private suspend fun loadLatestMessages(receiptId: MimeiId): List<ChatMessage> {
        // Get session ID for this conversation
        val sessionId = chatSessionRepository.getOrCreateSessionId(appUser.mid, receiptId)

        val messages = chatRepository.loadMessagesBySession(sessionId, MESSAGES_PER_PAGE)
        // update session flag to false, means it is read.
        chatSessionRepository.updateExistingChatSession(appUser.mid, receiptId, hasNews = false)
        return messages.map { it.toChatMessage() }
    }

    /**
     * Loads the newest cached messages when the chat screen appears. A conversation
     * this device holds nothing of (a reinstall, or another device) may still be on
     * the account's root node: its two newest pages are restored first. The unread
     * fetch that follows overlaps them only in messages with the same server id,
     * which it skips.
     */
    suspend fun loadMessagesForScreen() {
        val hadCachedMessages = chatSessionRepository.hasCachedMessages(receiptId)
        if (!hadCachedMessages) {
            try {
                val restored = chatSessionRepository.restoreRecentMessages(receiptId)
                // The restore stops at a short page, so fewer than two full pages
                // means it reached the start of the conversation.
                if (restored.size < 2 * ChatSessionRepository.HISTORY_PAGE_SIZE) {
                    restoreReachedStart = true
                }
                if (restored.isNotEmpty()) {
                    chatSessionRepository.updateChatSession(appUser.mid, receiptId, hasNews = false)
                    chatListViewModel?.updateSession(
                        chatSessionRepository.getSession(receiptId)?.lastMessage, hasNews = false
                    )
                }
                Timber.tag("ChatViewModel").d("Restored ${restored.size} messages from the server")
            } catch (e: Exception) {
                Timber.tag("ChatViewModel").e(e, "Error restoring messages from the server")
            }
        }
        reloadMessagesFromDatabase()
        if (hadCachedMessages) mergeNewestServerPage()
    }

    /**
     * Messages from this account's other devices, in either direction, reach this
     * device only through the server's copy of the conversation: merge its newest
     * page. Runs before the unread fetch, which still marks the chat read. (A
     * conversation restored from the server already has this page.)
     */
    private suspend fun mergeNewestServerPage() {
        try {
            val newest = HproseInstance.fetchChatHistory(receiptId, page = 0, pageSize = OLDER_PAGE_SIZE)
            val unseen = unseenServerMessages(newest)
            if (unseen.isNotEmpty()) {
                // Keep the shown window's start; unseen messages older than it wait
                // in the cache for scrolling up.
                _chatMessages.update { messages ->
                    val windowStart = messages.firstOrNull()?.timestamp ?: Long.MIN_VALUE
                    (messages + unseen.filter { it.timestamp >= windowStart }).sortedBy { it.timestamp }
                }
                _shouldScrollToBottom.value = true
            }
            Timber.tag("ChatViewModel").d("Merged ${unseen.size} messages from the server's newest page")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("ChatViewModel").e(e, "Error syncing the newest messages from the server")
        }
    }

    /**
     * The messages of a server page this device does not hold yet, saved to the
     * local cache. Matched by author and millisecond timestamp ([historyKey]),
     * because a message sent from this device keeps its local id.
     */
    private suspend fun unseenServerMessages(batch: List<ChatMessage>): List<ChatMessage> {
        val known = (chatRepository.loadAllMessagesBySession(receiptId) + _chatMessages.value)
            .mapTo(mutableSetOf()) { historyKey(it) }
        val unseen = batch.filter { historyKey(it) !in known }.map { it.copy(sessionId = receiptId) }
        if (unseen.isNotEmpty()) chatRepository.insertMessages(unseen)
        return unseen
    }

    /**
     * Reload messages from database (public method for screen re-entry)
     */
    suspend fun reloadMessagesFromDatabase() {
        val sessionId = chatSessionRepository.getOrCreateSessionId(appUser.mid, receiptId)
        Timber.tag("ChatViewModel").d("reloadMessagesFromDatabase: Loading from sessionId=$sessionId, appUser=${appUser.mid}, receipt=$receiptId")
        val messages = loadLatestMessages(receiptId).sortedBy { it.timestamp }
        val loadedIds = messages.mapTo(mutableSetOf()) { it.id }
        // Attachments still uploading are not stored yet; they come from the
        // app-wide pending list, which outlives this view model.
        val pending = PendingChatUploads.forConversation(receiptId).filter { it.id !in loadedIds }
        _chatMessages.value = (messages + pending).sortedBy { it.timestamp }
        Timber.tag("ChatViewModel").d("reloadMessagesFromDatabase: Loaded ${messages.size} messages from database")
    }

    /**
     * Prepends one page of older messages when the user scrolls to the top or pulls
     * down: from the local cache while it has any older than the oldest shown, then
     * from the server, before the oldest message held. A pull also retries a failed
     * server request; scrolling does not, so a failure cannot loop.
     * Returns whether older messages were found; null means busy, empty, or failed.
     */
    suspend fun loadOlderMessages(isPull: Boolean = false): Boolean? {
        val currentMessages = _chatMessages.value
        if (currentMessages.isEmpty()) return null
        // Scrolling and pulling can both ask at once, from background threads.
        if (!_isLoadingOlderMessages.compareAndSet(expect = false, update = true)) return null
        try {
            val oldestTimestamp = currentMessages.minOf { it.timestamp }
            val localOlder = chatRepository.loadOlderMessagesBySession(receiptId, oldestTimestamp, OLDER_PAGE_SIZE)
                .map { it.toChatMessage() }
            if (localOlder.isNotEmpty()) {
                _chatMessages.update { messages -> (localOlder + messages).sortedBy { it.timestamp } }
                return true
            }
            if (restoreReachedStart) {
                _serverHistory.value = ServerHistory.REACHED_START
                return false
            }
            if (isPull && _serverHistory.value == ServerHistory.FAILED) {
                _serverHistory.value = ServerHistory.MORE
            }
            if (_serverHistory.value != ServerHistory.MORE) {
                return if (_serverHistory.value == ServerHistory.REACHED_START) false else null
            }
            try {
                val batch = HproseInstance.fetchChatHistory(
                    receiptId, page = 0, pageSize = OLDER_PAGE_SIZE, before = oldestTimestamp
                )
                val older = unseenServerMessages(batch)
                if (older.isNotEmpty()) {
                    _chatMessages.update { messages -> (older + messages).sortedBy { it.timestamp } }
                }
                // A short page is the start of the conversation. A page that adds
                // nothing would be asked for again with the same cursor, so it ends
                // paging too.
                if (batch.size < OLDER_PAGE_SIZE || older.isEmpty()) {
                    _serverHistory.value = ServerHistory.REACHED_START
                }
                Timber.tag("ChatViewModel").d("Loaded ${older.size} older messages from the server")
                return older.isNotEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("ChatViewModel").e(e, "Error loading older messages from the server")
                _serverHistory.value = ServerHistory.FAILED
                _toastMessage.value = chatErrorMessage(appContext, e, R.string.older_messages_load_failed)
                return null
            }
        } finally {
            _isLoadingOlderMessages.value = false
        }
    }

    /**
     * Resend a failed message
     */
    suspend fun resendMessage(message: ChatMessage) {
        if (message.success || _resendingMessageIds.getAndUpdate { it + message.id }.contains(message.id)) return
        Timber.tag("ChatViewModel").d("Attempting to resend message: ${message.id}")
        val resendingMessage = message.copy(
            success = true,
            errorMsg = null,
            timestamp = System.currentTimeMillis()
        )
        try {
            val localAttachmentUri = message.localAttachmentUri
            if (localAttachmentUri != null) {
                // The upload itself failed: upload again.
                PendingChatUploads.remove(message.id)
                _chatMessages.update { messages -> messages.filterNot { it.id == message.id } }
                sendMessageWithAttachment(message.content.orEmpty(), localAttachmentUri.toUri(), appContext)
                return
            }

            // Keep the stored failure until the server confirms delivery;
            // retry progress is separate from success.
            val (success, errorMsg) = HproseInstance.sendMessage(receiptId, resendingMessage)
            val resultMessage = resendingMessage.copy(success = success, errorMsg = errorMsg)
            chatRepository.insertMessage(resultMessage)
            PendingChatUploads.remove(message.id)
            _chatMessages.update { messages ->
                messages.map { if (it.id == message.id) resultMessage else it }.sortedBy { it.timestamp }
            }

            if (success) {
                Timber.tag("ChatViewModel").d("Message resent successfully: ${message.content}")
                
                // Update ChatSession
                val previewMessage = chatSessionRepository.updateChatSessionWithMessage(
                    appUser.mid,
                    receiptId,
                    resultMessage,
                    hasNews = false
                )
                chatListViewModel?.updateSession(previewMessage, hasNews = false)
                
                // Trigger scroll to bottom
                _shouldScrollToBottom.value = true
            } else {
                _toastMessage.value = errorMsg ?: appContext.getString(R.string.error_send_outgoing_message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("ChatViewModel").e(e, "Error resending message")
            // Update message with failure status
            val failedMessage = resendingMessage.copy(success = false, errorMsg = e.message ?: "Network error")
            _chatMessages.update { messages ->
                messages.map { if (it.id == message.id) failedMessage else it }.sortedBy { it.timestamp }
            }
            if (message.localAttachmentUri == null) {
                chatRepository.insertMessage(failedMessage)
                PendingChatUploads.remove(message.id)
            }
            _toastMessage.value = failedMessage.errorMsg
        } finally {
            _resendingMessageIds.update { it - message.id }
        }
    }

    @AssistedFactory
    interface ChatViewModelFactory {
        fun create(receiptId: MimeiId): ChatViewModel
    }
}
