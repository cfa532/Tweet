package us.fireshare.tweet.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.HproseInstance
import us.fireshare.tweet.HproseInstance.appUser
import us.fireshare.tweet.HproseInstance.uploadToIPFS
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.ChatDatabase
import us.fireshare.tweet.datamodel.ChatMessage
import us.fireshare.tweet.datamodel.ChatSession
import us.fireshare.tweet.datamodel.ChatSessionEntity
import us.fireshare.tweet.datamodel.toEntity
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import us.fireshare.tweet.utils.ErrorMessageUtils
import java.util.concurrent.ConcurrentHashMap

/**
 * Attachment messages that are not stored yet: ones still uploading, and ones
 * whose send failed. A chat screen shows them from here, so they last as long as
 * the send rather than as long as the chat screen that started it: leaving the
 * chat and coming back still shows the attachment being sent, or failed with its
 * error mark to tap and send again. Kept in memory only; after a process restart
 * the worker still delivers a message, which appears once it is stored.
 */
object PendingChatUploads {
    private val pending = ConcurrentHashMap<String, ChatMessage>()

    fun add(message: ChatMessage) {
        pending[message.id] = message
    }

    fun remove(messageId: String) {
        pending.remove(messageId)
    }

    /** Replaces a pending message, e.g. with its uploaded attachments once the send itself failed. */
    fun replace(message: ChatMessage) {
        pending.computeIfPresent(message.id) { _, _ -> message }
    }

    fun markFailed(messageId: String) {
        pending.computeIfPresent(messageId) { _, message -> message.copy(success = false) }
    }

    fun forConversation(receiptId: String): List<ChatMessage> =
        pending.values.filter { it.receiptId == receiptId }

    /** On sign-out: the listed sends belong to the account that is leaving. */
    fun clear() {
        pending.clear()
    }
}

@HiltWorker
class SendChatMessageWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val result = send()
        // A sent message is stored now; a failed one stays, marked failed, until it
        // is sent again. A retry keeps it pending, and so does a cancellation, which
        // throws past this: WorkManager reschedules the work.
        inputData.getString("optimisticMessageId")?.let { messageId ->
            when (result) {
                is Result.Success -> PendingChatUploads.remove(messageId)
                is Result.Failure -> PendingChatUploads.markFailed(messageId)
                else -> Unit
            }
        }
        return result
    }

    private suspend fun send(): Result {
        val optimisticMessageId = inputData.getString("optimisticMessageId")
        val receiptId = inputData.getString("receiptId") ?: run {
            Timber.tag("SendChatMessageWorker").e("Missing receiptId in input data")
            TweetNotificationCenter.postAsync(TweetEvent.ChatMessageSendFailed("Missing recipient ID", optimisticMessageId))
            return Result.failure()
        }
        
        val content = inputData.getString("content") ?: ""
        val attachmentUri = inputData.getString("attachmentUri")
        val messageTimestamp = inputData.getLong("messageTimestamp", System.currentTimeMillis())

        Timber.tag("SendChatMessageWorker").d("Starting message send: receiptId=$receiptId, content=$content, attachmentUri=$attachmentUri, optimisticMessageId=$optimisticMessageId")

        val powerManager =
            applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Chat:SendMessageWakeLockTag"
        )
        // A video can take longer than the ten minutes this used to allow; match
        // the tweet upload worker.
        wakeLock.acquire(3 * 60 * 60 * 1000L)

        return try {
            var attachments: List<us.fireshare.tweet.datamodel.MimeiFileType>? = null

            // Upload attachment if provided
            if (attachmentUri != null) {
                // Run as foreground work, as tweet uploads do, so the upload keeps
                // going while the app is in the background.
                try {
                    setForeground(sendForegroundInfo())
                } catch (e: IllegalStateException) {
                    // Android refuses to start a foreground service from the
                    // background (a retry can start there); upload without one.
                    Timber.tag("SendChatMessageWorker").w(e, "Could not run as foreground work")
                }
                try {
                    Timber.tag("SendChatMessageWorker").d("Starting attachment upload: $attachmentUri")
                    val uri = attachmentUri.toUri()
                    val uploadedFile = withContext(Dispatchers.IO) {
                        uploadToIPFS(uri)
                    }
                    if (uploadedFile != null) {
                        attachments = listOf(uploadedFile)
                        Timber.tag("SendChatMessageWorker")
                            .d("File uploaded successfully: ${uploadedFile.mid}")
                        
                        // Cache the local file immediately with the uploaded mid
                        // This way it's available instantly when the message is displayed
                        withContext(Dispatchers.IO) {
                            try {
                                when (uploadedFile.type) {
                                    us.fireshare.tweet.datamodel.MediaType.Image -> {
                                        // Cache local image file
                                        us.fireshare.tweet.widget.ImageCacheManager.cacheLocalImageFile(
                                            applicationContext,
                                            uploadedFile.mid,
                                            uri
                                        )
                                        Timber.tag("SendChatMessageWorker")
                                            .d("Cached local image for mid: ${uploadedFile.mid}")
                                    }
                                    us.fireshare.tweet.datamodel.MediaType.Video,
                                    us.fireshare.tweet.datamodel.MediaType.HLS_VIDEO -> {
                                        // Cache local video file
                                        us.fireshare.tweet.widget.VideoManager.cacheLocalVideoFile(
                                            applicationContext,
                                            uploadedFile.mid,
                                            uri
                                        )
                                        Timber.tag("SendChatMessageWorker")
                                            .d("Cached local video for mid: ${uploadedFile.mid}")
                                    }
                                    else -> {
                                        // For other file types, we don't need to cache
                                        Timber.tag("SendChatMessageWorker")
                                            .d("Skipping cache for non-media file type: ${uploadedFile.type}")
                                    }
                                }
                            } catch (e: Exception) {
                                Timber.tag("SendChatMessageWorker")
                                    .w(e, "Failed to cache local file, will download from network later")
                                // Don't fail the whole operation if caching fails
                            }
                        }
                    } else {
                        Timber.tag("SendChatMessageWorker").e("Failed to upload file - uploadToIPFS returned null")
                        // Show localized error message to user
                        val errorMessage = applicationContext.getString(R.string.attachment_upload_failed)
                        TweetNotificationCenter.postAsync(TweetEvent.ChatMessageSendFailed(errorMessage, optimisticMessageId))
                        return Result.failure()
                    }
                } catch (e: Exception) {
                    Timber.tag("SendChatMessageWorker").e(e, "Error uploading file: $attachmentUri")
                    // Show localized error message to user
                    val errorMessage = applicationContext.getString(R.string.attachment_upload_failed)
                    TweetNotificationCenter.postAsync(TweetEvent.ChatMessageSendFailed(errorMessage, optimisticMessageId))
                    return Result.failure()
                }
            }

            // Determine content for the message
            val messageContent = when {
                content.trim().isNotBlank() -> content.trim()
                !attachments.isNullOrEmpty() -> null // Don't show any text for attachment-only messages
                else -> null
            }

            // Generate session ID for this conversation
            val conversationSessionId =
                ChatSession.generateDeterministicSessionId(appUser.mid, receiptId)

            val message = ChatMessage(
                id = optimisticMessageId ?: ChatMessage.generateUniqueId(),
                receiptId = receiptId,
                authorId = appUser.mid,
                timestamp = messageTimestamp,
                content = messageContent,
                attachments = attachments,
                sessionId = conversationSessionId
            )

            Timber.tag("SendChatMessageWorker").d("Sending message: ${message.id}")

            // Send message via network
            val (success, errorMsg) = withContext(Dispatchers.IO) {
                try {
                    HproseInstance.sendMessage(receiptId, message)
                } catch (e: Exception) {
                    Timber.tag("SendChatMessageWorker").e(e, "Error sending message via network")
                    Pair(false, ErrorMessageUtils.getNetworkErrorMessage(applicationContext, e))
                }
            }

            if (success) {
                // Persist message and update chat session in database immediately,
                // so lastMessage is updated even if the user has left the chat screen.
                try {
                    val db = ChatDatabase.getInstance(applicationContext)
                    val chatMessageDao = db.chatMessageDao()
                    val chatSessionDao = db.chatSessionDao()

                    // Insert message to database
                    val entity = message.toEntity().copy(sessionId = receiptId)
                    chatMessageDao.insertMessage(entity)
                    val insertedEntity = chatMessageDao.getMessageByMessageId(message.id)

                    if (insertedEntity != null) {
                        // Update or create chat session
                        val existingSession = chatSessionDao.getSessionById(receiptId)
                        if (existingSession == null) {
                            chatSessionDao.insertSession(
                                ChatSessionEntity(
                                    id = receiptId,
                                    timestamp = insertedEntity.timestamp,
                                    userId = appUser.mid,
                                    receiptId = receiptId,
                                    hasNews = false,
                                    lastMessageId = insertedEntity.id
                                )
                            )
                        } else {
                            chatSessionDao.updateSession(
                                sessionId = receiptId,
                                timestamp = insertedEntity.timestamp,
                                lastMessageId = insertedEntity.id,
                                hasNews = false
                            )
                        }
                        Timber.tag("SendChatMessageWorker").d("Chat session updated in database for: ${message.id}")
                    }
                } catch (e: Exception) {
                    Timber.tag("SendChatMessageWorker").e(e, "Failed to update chat session in database")
                }

                // Notify success (for UI update if ChatViewModel is still alive)
                Timber.tag("SendChatMessageWorker").d("Message sent successfully: ${message.id}")
                TweetNotificationCenter.postAsync(TweetEvent.ChatMessageSent(message))
                Result.success(
                    workDataOf(
                        "receiptId" to receiptId,
                        "messageId" to message.timestamp.toString()
                    )
                )
            } else {
                // Create failed message with error info
                Timber.tag("SendChatMessageWorker").e("Message send failed: $errorMsg")
                val failedMessage = message.copy(success = false, errorMsg = errorMsg)
                // The attachment is uploaded; sending again needs only the message.
                PendingChatUploads.replace(failedMessage)
                TweetNotificationCenter.postAsync(TweetEvent.ChatMessageSent(failedMessage))
                Result.failure()
            }
        } catch (e: CancellationException) {
            // A system-driven cancellation (constraints, app standby) is not a
            // failed send; rethrow so WorkManager reschedules instead of the
            // optimistic message being marked failed.
            throw e
        } catch (e: Exception) {
            Timber.tag("SendChatMessageWorker").e(e, "Unexpected error in doWork")
            if (runAttemptCount < 1) {
                // Transient errors use the configured backoff for one retry;
                // the failure event is only posted on the final attempt.
                Result.retry()
            } else {
                TweetNotificationCenter.postAsync(
                    TweetEvent.ChatMessageSendFailed("Message send failed: ${e.message}", optimisticMessageId)
                )
                Result.failure()
            }
        } finally {
            try {
                wakeLock.release()
                Timber.tag("SendChatMessageWorker").d("Wake lock released")
            } catch (e: Exception) {
                Timber.tag("SendChatMessageWorker").e(e, "Error releasing wake lock")
            }
        }
    }

    private fun sendForegroundInfo(): ForegroundInfo {
        val context = applicationContext
        val channelId = "tweet_upload_channel"
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(channelId, context.getString(R.string.uploading), NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle(context.getString(R.string.uploading))
            .setContentText(context.getString(R.string.sending_attachment_background))
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setProgress(0, 0, true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        return ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}