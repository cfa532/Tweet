package us.fireshare.tweet.datamodel

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.lang.reflect.Type
import java.util.UUID

// Custom deserializer to handle both Long and Double timestamp values
class ChatMessageDeserializer : JsonDeserializer<ChatMessage> {
    /**
     * Validates that a MimeiFileType has all required non-null fields properly set.
     * This is needed because Gson can bypass Kotlin's null-safety at runtime.
     */
    private fun isValidAttachment(attachment: MimeiFileType?): Boolean {
        if (attachment == null) return false
        // Check mid - must be non-null and non-blank
        val midValue = try { attachment.mid } catch (_: Exception) { null }
        return !midValue.isNullOrBlank()
    }
    
    override fun deserialize(
        json: JsonElement?,
        typeOfT: Type?,
        context: JsonDeserializationContext?
    ): ChatMessage {
        val jsonObject = json?.asJsonObject ?: throw JsonParseException("Invalid JSON")
        
        val id = jsonObject.get("id")?.asString
        val receiptId = jsonObject.get("receiptId")?.asString ?: ""
        val authorId = jsonObject.get("authorId")?.asString ?: ""
        val content = jsonObject.get("content")?.asString
        
        // Handle timestamp - convert Double to Long if needed
        val timestampElement = jsonObject.get("timestamp")
        val timestamp = when {
            timestampElement?.isJsonPrimitive == true -> {
                val primitive = timestampElement.asJsonPrimitive
                when {
                    primitive.isNumber -> {
                        when (val number = primitive.asNumber) {
                            is Long -> number
                            is Double -> number.toLong()
                            is Int -> number.toLong()
                            else -> number.toLong()
                        }
                    }
                    else -> throw JsonParseException("Timestamp must be a number")
                }
            }
            else -> throw JsonParseException("Timestamp is required")
        }
        
        // Handle sessionId (optional)
        val sessionId = jsonObject.get("sessionId")?.asString
        
        // Handle attachments (optional) - handle both array and single object
        val attachmentsElement = jsonObject.get("attachments")
        val attachments = when {
            attachmentsElement == null -> null
            attachmentsElement.isJsonArray -> {
                try {
                    // Use GsonBuilder with MediaTypeDeserializer to properly handle MediaType enum
                    val gson = GsonBuilder()
                        .registerTypeAdapter(MediaType::class.java, MediaTypeDeserializer())
                        .create()
                    val deserialized = gson.fromJson(attachmentsElement, Array<MimeiFileType>::class.java)
                    // Validate and filter out invalid attachments (mid and type must not be null)
                    val validAttachments = deserialized.filterNotNull()
                        .filter { attachment ->
                            val isValid = isValidAttachment(attachment)
                            if (!isValid) {
                                Timber.tag("ChatMessageDeserializer")
                                    .w("Filtering out invalid attachment: mid=${try { attachment.mid } catch (_: Exception) { "null" }}, type=${try { attachment.type } catch (_: Exception) { "null" }}")
                            }
                            isValid
                        }
                        .map { attachment ->
                            // Infer media type if it's Unknown
                            if (attachment.type == MediaType.Unknown) {
                                val inferredType = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(attachment)
                                Timber.tag("ChatMessageDeserializer")
                                    .d("Inferred type for attachment ${attachment.mid}: $inferredType from fileName: ${attachment.fileName}")
                                attachment.copy(type = inferredType)
                            } else {
                                attachment
                            }
                        }
                    // Return null if all attachments were invalid, otherwise return the valid list
                    validAttachments.ifEmpty {
                        Timber.tag("ChatMessageDeserializer")
                            .w("All attachments were invalid, returning null instead of empty list")
                        null
                    }
                } catch (e: Exception) {
                    // Log deserialization error but don't fail the whole message
                    Timber.tag("ChatMessageDeserializer").e(e, "Failed to deserialize attachments array")
                    null
                }
            }
            attachmentsElement.isJsonObject -> {
                // Handle single attachment as object (convert to list)
                try {
                    // Use GsonBuilder with MediaTypeDeserializer to properly handle MediaType enum
                    val gson = GsonBuilder()
                        .registerTypeAdapter(MediaType::class.java, MediaTypeDeserializer())
                        .create()
                    val deserialized = gson.fromJson(attachmentsElement, MimeiFileType::class.java)
                    // Validate attachment (mid and type must not be null)
                    if (isValidAttachment(deserialized)) {
                        // Infer media type if it's Unknown
                        val finalAttachment = if (deserialized.type == MediaType.Unknown) {
                            val inferredType = us.fireshare.tweet.widget.inferMediaTypeFromAttachment(deserialized)
                            Timber.tag("ChatMessageDeserializer")
                                .d("Inferred type for single attachment ${deserialized.mid}: $inferredType from fileName: ${deserialized.fileName}")
                            deserialized.copy(type = inferredType)
                        } else {
                            deserialized
                        }
                        listOf(finalAttachment)
                    } else {
                        Timber.tag("ChatMessageDeserializer")
                            .w("Filtering out invalid single attachment: mid=${try { deserialized?.mid } catch (_: Exception) { "null" }}, type=${try { deserialized?.type } catch (_: Exception) { "null" }}")
                        null
                    }
                } catch (e: Exception) {
                    // Log deserialization error but don't fail the whole message
                    Timber.tag("ChatMessageDeserializer").e(e, "Failed to deserialize single attachment object")
                    null
                }
            }
            else -> null
        }
        
        // Handle success and errorMsg (optional)
        val success = jsonObject.get("success")?.asBoolean ?: true
        val errorMsg = jsonObject.get("errorMsg")?.asString
        
        // Generate deterministic ID based on message characteristics if server doesn't provide one
        // This ensures the same message fetched multiple times has the same ID for deduplication
        val messageId = id ?: ChatMessage.generateDeterministicId(authorId, receiptId, timestamp)
        
        return ChatMessage(
            id = messageId,
            receiptId = receiptId,
            authorId = authorId,
            content = content,
            attachments = attachments,
            timestamp = timestamp,
            sessionId = sessionId,
            success = success,
            errorMsg = errorMsg
        )
    }
}

@Serializable
data class ChatMessage(
    val id: String = generateUniqueId(),     // unique message ID - always generated
    val receiptId: MimeiId,     // receiver of the message
    val authorId: MimeiId,      // author of the message
    val content: String? = null,  // optional content
    val attachments: List<MimeiFileType>? = null,  // optional media files
    val timestamp: Long = System.currentTimeMillis(),
    val sessionId: String? = null,  // reference to the chat session (created locally)
    val success: Boolean = true,  // whether the message was sent successfully
    val errorMsg: String? = null,  // error message if sending failed
    @kotlinx.serialization.Transient
    val localAttachmentUri: String? = null  // local file Uri for optimistic display (not serialized, not stored in DB)
) {
    init {
        // Validate that either content or attachments or localAttachmentUri must be present
        require(content?.isNotBlank() == true || !attachments.isNullOrEmpty() || localAttachmentUri != null) {
            "ChatMessage must have either non-empty content, attachments, or localAttachmentUri"
        }
    }
    
    companion object {
        /**
         * Generate a unique message ID using UUID
         * This is used for client-generated messages before sending to server
         */
        fun generateUniqueId(): String {
            return UUID.randomUUID().toString()
        }
        
        /**
         * Generate a deterministic message ID based on message characteristics
         * This ensures the same message from server gets the same ID every time for deduplication
         * Uses authorId + receiptId + timestamp as the unique identifier
         */
        fun generateDeterministicId(authorId: String, receiptId: String, timestamp: Long): String {
            val combinedString = "${authorId}_${receiptId}_${timestamp}"
            return UUID.nameUUIDFromBytes(combinedString.toByteArray()).toString()
        }
    }
}

@Serializable
data class ChatSession(
    val id: String = "",  // UUID session ID
    var timestamp: Long = System.currentTimeMillis(),    // last time the chat screen is opened
    val userId: MimeiId,    // always the appUser
    val receiptId: MimeiId, // whom the app user is chatting with
    var hasNews: Boolean,   // new message hasn't been read.
    var lastMessage: ChatMessage    // the most recent msg, could be from either appUser or the other party
) {
    companion object {
        /**
         * Generate a unique session ID using UUID
         * This creates a new UUID for each session
         */
        fun generateSessionId(): String {
            return UUID.randomUUID().toString()
        }
        
        /**
         * Generate a deterministic session ID based on user IDs
         * This ensures consistent sessionId for the same chat participants
         * Note: sessionId is only stored locally in Room database, not in backend
         */
        fun generateDeterministicSessionId(userId: MimeiId, receiptId: MimeiId): String {
            // Create a deterministic hash based on sorted user IDs to ensure consistency
            // This allows us to recreate the same sessionId when loading from backend
            val sortedIds = listOf(userId, receiptId).sorted()
            val combinedString = "${sortedIds[0]}_${sortedIds[1]}"
            return UUID.nameUUIDFromBytes(combinedString.toByteArray()).toString()
        }
        
        /**
         * Get or create a session for the given participants
         * This ensures we always have a valid sessionId for message tracking
         */
        suspend fun getOrCreateSession(
            userId: MimeiId,
            receiptId: MimeiId,
            chatSessionDao: ChatSessionDao
        ): String {
            val sessionId = generateDeterministicSessionId(userId, receiptId)
            
            // Try to get existing session
            val existingSession = chatSessionDao.getSessionById(sessionId)
            if (existingSession != null) {
                return sessionId
            }
            
            // Create new session if it doesn't exist
            val newSession = ChatSessionEntity(
                id = sessionId,
                timestamp = System.currentTimeMillis(),
                userId = userId,
                receiptId = receiptId,
                hasNews = false,
                lastMessageId = 0 // Will be updated when first message is added
            )
            chatSessionDao.insertSession(newSession)
            return sessionId
        }
    }
}

@Entity(
    tableName = "chat_messages",
    indices = [androidx.room.Index(value = ["messageId"], unique = true)]
)
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: String,  // unique message ID from server - now required
    val receiptId: String,
    val authorId: String,
    val content: String? = null,  // optional content
    val attachments: List<MimeiFileType>? = null,
    val timestamp: Long,
    val sessionId: String? = null,
    val success: Boolean = true,  // whether the message was sent successfully
    val errorMsg: String? = null  // error message if sending failed
)

@Entity(tableName = "chat_sessions")
data class ChatSessionEntity(
    @PrimaryKey val id: String = "",  // UUID session ID
    val timestamp: Long,
    val userId: String,
    val receiptId: String,
    val hasNews: Boolean,
    val lastMessageId: Long
)

fun ChatMessage.toEntity(): ChatMessageEntity {
    return ChatMessageEntity(
        messageId = this.id,
        receiptId = this.receiptId,
        authorId = this.authorId,
        content = this.content,
        attachments = this.attachments,
        timestamp = this.timestamp,
        sessionId = this.sessionId,
        success = this.success,
        errorMsg = this.errorMsg
    )
}

fun ChatMessageEntity.toChatMessage(): ChatMessage {
    return ChatMessage(
        id = this.messageId,
        receiptId = this.receiptId,
        authorId = this.authorId,
        content = this.content,
        attachments = this.attachments,
        timestamp = this.timestamp,
        sessionId = this.sessionId,
        success = this.success,
        errorMsg = this.errorMsg
    )
}

fun ChatSession.toEntity(lastMessageId: Long): ChatSessionEntity {
    return ChatSessionEntity(
        id = this.id,
        timestamp = this.timestamp,
        userId = this.userId,
        receiptId = this.receiptId,
        hasNews = this.hasNews,
        lastMessageId = lastMessageId
    )
}

fun ChatSessionEntity.toChatSession(lastMessage: ChatMessage): ChatSession {
    return ChatSession(
        id = this.id,
        timestamp = this.timestamp,
        userId = this.userId,
        receiptId = this.receiptId,
        hasNews = this.hasNews,
        lastMessage = lastMessage
    )
}

@Dao
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
interface ChatMessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<ChatMessageEntity>)

    @Query("""
        SELECT * FROM chat_messages 
        WHERE sessionId = :sessionId 
        ORDER BY timestamp DESC 
        LIMIT :limit
    """)
    // Load messages by sessionId - all messages in the same session
    suspend fun loadMessagesBySession(sessionId: String, limit: Int): List<ChatMessageEntity>

    @Query("""
        SELECT * FROM chat_messages 
        WHERE sessionId = :sessionId 
        AND timestamp < :beforeTimestamp
        ORDER BY timestamp DESC 
        LIMIT :limit
    """)
    // Load older messages before a specific timestamp for pagination
    suspend fun loadOlderMessagesBySession(sessionId: String, beforeTimestamp: Long, limit: Int): List<ChatMessageEntity>

    @Query("""
        SELECT * FROM chat_messages 
        WHERE sessionId = :sessionId 
        ORDER BY timestamp ASC
    """)
    // Load all messages in a session in chronological order
    suspend fun loadAllMessagesBySession(sessionId: String): List<ChatMessageEntity>

    @Query("""
        SELECT * FROM chat_messages 
        WHERE sessionId = :sessionId 
        ORDER BY timestamp DESC 
        LIMIT 1
    """)
    // Get the latest message in a session
    suspend fun getLatestMessageBySession(sessionId: String): ChatMessageEntity?

    @Query("SELECT * FROM chat_messages WHERE id = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: Long): ChatMessageEntity?

    @Query("SELECT * FROM chat_messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getMessageByMessageId(messageId: String): ChatMessageEntity?

    // A message this device sent keeps its local id, while the server copy carries
    // a stamp-derived one; both share the author and the millisecond timestamp.
    @Query("""
        SELECT * FROM chat_messages
        WHERE sessionId = :sessionId AND authorId = :authorId AND timestamp = :timestamp
        LIMIT 1
    """)
    suspend fun findMessageInSession(sessionId: String, authorId: String, timestamp: Long): ChatMessageEntity?

    // Legacy methods for backward compatibility (deprecated)
    @Query("""
        SELECT * FROM chat_messages 
        WHERE (authorId = :userId AND receiptId = :receiptId) 
           OR (authorId = :receiptId AND receiptId = :userId) 
        ORDER BY timestamp DESC 
        LIMIT :limit
    """)
    @Deprecated("Use loadMessagesBySession instead")
    suspend fun loadMessages(userId: String, receiptId: String, limit: Int): List<ChatMessageEntity>

    @Query("""
        SELECT * FROM chat_messages 
        WHERE (authorId = :userId AND receiptId = :receiptId) 
           OR (authorId = :receiptId AND receiptId = :userId) 
        ORDER BY timestamp DESC 
        LIMIT 1
    """)
    @Deprecated("Use getLatestMessageBySession instead")
    suspend fun getLatestMessage(userId: String, receiptId: String): ChatMessageEntity?

    @Query("DELETE FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun deleteMessagesBySession(sessionId: String)

    @Query("""
        DELETE FROM chat_messages 
        WHERE (authorId = :userId AND receiptId = :receiptId) 
           OR (authorId = :receiptId AND receiptId = :userId)
    """)
    suspend fun deleteMessages(userId: String, receiptId: String)
    
    @Query("""
        UPDATE chat_messages 
        SET sessionId = :sessionId 
        WHERE (sessionId IS NULL OR sessionId = '')
        AND ((authorId = :userId AND receiptId = :receiptId) 
           OR (authorId = :receiptId AND receiptId = :userId))
    """)
    suspend fun updateMessagesWithSessionId(userId: String, receiptId: String, sessionId: String)

    @Query("DELETE FROM chat_messages WHERE authorId = :authorId AND receiptId = :receiptId AND timestamp = :timestamp")
    suspend fun deleteMessage(authorId: String, receiptId: String, timestamp: Long)
}

@Dao
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
interface ChatSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ChatSessionEntity)

    @Query("SELECT * FROM chat_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: String): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE userId = :userId ORDER BY timestamp DESC")
    // get all chat sessions of the current user
    suspend fun getAllSessions(userId: String): List<ChatSessionEntity>

    @Query("UPDATE chat_sessions SET timestamp = :timestamp, lastMessageId = :lastMessageId, hasNews = :hasNews WHERE id = :sessionId")
    suspend fun updateSession(sessionId: String, timestamp: Long, lastMessageId: Long, hasNews: Boolean)

    // Legacy methods for backward compatibility (deprecated)
    @Query("SELECT * FROM chat_sessions WHERE userId = :userId AND receiptId = :receiptId LIMIT 1")
    @Deprecated("Use getSessionById instead")
    suspend fun getSession(userId: String, receiptId: String): ChatSessionEntity?

    @Query("UPDATE chat_sessions SET timestamp = :timestamp, lastMessageId = :lastMessageId, hasNews = :hasNews WHERE userId = :userId AND receiptId = :receiptId")
    @Deprecated("Use updateSession with sessionId instead")
    suspend fun updateSession(userId: String, receiptId: String, timestamp: Long, lastMessageId: Long, hasNews: Boolean)

    @Query("DELETE FROM chat_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Query("DELETE FROM chat_sessions WHERE userId = :userId AND receiptId = :receiptId")
    suspend fun deleteSession(userId: String, receiptId: String)
}

@Database(entities = [ChatMessageEntity::class, ChatSessionEntity::class], version = 9, exportSchema = false)
@TypeConverters(MimeiFileTypeListConverter::class)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun chatSessionDao(): ChatSessionDao

    companion object {
        @Volatile
        private var INSTANCE: ChatDatabase? = null



        fun getInstance(context: Context): ChatDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                                context.applicationContext,
                                ChatDatabase::class.java,
                                "chat_database"
                            )
                            .fallbackToDestructiveMigration(true) // Always force destructive migration - delete and recreate database
                            .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

class MimeiFileTypeListConverter {
    @TypeConverter
    fun fromList(list: List<MimeiFileType>?): String? {
        return list?.let { Json.encodeToString(it) }
    }

    @TypeConverter
    fun toList(data: String?): List<MimeiFileType>? {
        return data?.let { Json.decodeFromString<List<MimeiFileType>>(it) }
    }
}