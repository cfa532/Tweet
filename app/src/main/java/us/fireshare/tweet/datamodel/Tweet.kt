package us.fireshare.tweet.datamodel

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import kotlinx.serialization.Serializable
import timber.log.Timber
import us.fireshare.tweet.HproseInstance

@Serializable
@Entity(tableName = "tweets")
data class Tweet(
    @PrimaryKey var mid: MimeiId,
    val authorId: MimeiId,        // mid of the author, is also the mimei database Id
    var content: String? = null,   // content or attachments must have one.
    var timestamp: Long = System.currentTimeMillis(),
    var title: String? = null,

    var originalTweetId: MimeiId? = null, // this is retweet id of the original tweet
    var originalAuthorId: MimeiId? = null,  // authorId of the forwarded tweet
    var parentTweetId: MimeiId? = null, // immediate parent for comments and replies

    // the following five attributes are for display only. Not stored in database.
    var author: User? = null,

    // if the current user has liked or bookmarked this tweet
    var favorites: MutableList<Boolean>? = mutableListOf(false, false, false),

    var favoriteCount: Int = 0,     // Number of likes
    var bookmarkCount: Int = 0, // Number of bookmarks

    // retweets ID, without comments.
    var retweetCount: Int = 0,  // Number of retweets

    // comments (tweets) Id on this tweet.
    var commentCount: Int = 0,  // Number of comments

    // List of media IDs attached to the tweet
    var attachments: List<MimeiFileType>? = null,
    var isPrivate: Boolean = false,     // Viewable by the author only, if true.
    var downloadable: Boolean = false,  // only used in web version.
    var storageFormat: String? = null,
    // The node that served this tweet. Its comments/replies are read from that same node
    // (the node that supplied the parent), so it is persisted with the cached tweet and
    // deliberately independent of the author's current route. Null until a read records it.
    var readNodeUrl: String? = null,
    var quotedCommentAuthorId: MimeiId? = null,
) {
    val displayedAuthorId: MimeiId get() = quotedCommentAuthorId ?: authorId

    companion object {
        // Singleton dictionary to store tweet instances
        private val instances = mutableMapOf<String, Tweet>()
        private val instanceLock = Any()

        /**
         * Get or create a tweet instance with the given parameters
         */
        @Synchronized
        fun getInstance(
            mid: String,
            authorId: String,
            content: String? = null,
            timestamp: Long = System.currentTimeMillis(),
            title: String? = null,
            originalTweetId: String? = null,
            originalAuthorId: String? = null,
            parentTweetId: String? = null,
            favorites: List<Boolean>? = listOf(false, false, false),
            favoriteCount: Int = 0,
            bookmarkCount: Int = 0,
            retweetCount: Int = 0,
            commentCount: Int = 0,
            attachments: List<MimeiFileType>? = null,
            isPrivate: Boolean = false,
            downloadable: Boolean = false,
            storageFormat: String? = null,
            quotedCommentAuthorId: MimeiId? = null
        ): Tweet {
            synchronized(instanceLock) {
                val existingInstance = instances[mid]
                if (existingInstance != null) {
                    // Update existing instance with new values
                    content?.let { existingInstance.content = it }
                    title?.let { existingInstance.title = it }
                    parentTweetId?.let { existingInstance.parentTweetId = it }
                    favorites?.let { existingInstance.favorites = it.toMutableList() }
                    existingInstance.favoriteCount = favoriteCount
                    existingInstance.bookmarkCount = bookmarkCount
                    existingInstance.retweetCount = retweetCount
                    existingInstance.commentCount = commentCount
                    attachments?.let { existingInstance.attachments = it }
                    existingInstance.isPrivate = isPrivate
                    existingInstance.downloadable = downloadable
                    existingInstance.storageFormat = storageFormat ?: existingInstance.storageFormat
                    quotedCommentAuthorId?.let { existingInstance.quotedCommentAuthorId = it }
                    return existingInstance
                }

                val newInstance = Tweet(
                    mid = mid,
                    authorId = authorId,
                    content = content,
                    timestamp = timestamp,
                    title = title,
                    originalTweetId = originalTweetId,
                    originalAuthorId = originalAuthorId,
                    parentTweetId = parentTweetId,
                    favorites = favorites?.toMutableList(),
                    favoriteCount = favoriteCount,
                    bookmarkCount = bookmarkCount,
                    retweetCount = retweetCount,
                    commentCount = commentCount,
                    attachments = attachments,
                    isPrivate = isPrivate,
                    downloadable = downloadable,
                    storageFormat = storageFormat,
                    quotedCommentAuthorId = quotedCommentAuthorId
                )
                instances[mid] = newInstance
                return newInstance
            }
        }

        /**
         * Clear all tweet instances
         */
        @Synchronized
        fun clearAllInstances() {
            synchronized(instanceLock) {
                instances.clear()
            }
        }

        @Synchronized
        fun findInstance(mid: MimeiId): Tweet? = synchronized(instanceLock) { instances[mid] }

        @Synchronized
        fun clearInstance(mid: MimeiId) {
            synchronized(instanceLock) {
                instances.remove(mid)
            }
        }

        /**
         * The viewer's confirmed like/bookmark state per tweet for this session, as iOS
         * and web keep it. A node other than the viewer's root reads the save flags from
         * its replica of the viewer's account, which can lag a like, so every server
         * tweet [decode]s with these flags written into [favorites] until a read on the
         * viewer's root confirms them. Writing them into [favorites] rather than an
         * override keeps them on every copy: lists and rows detect changes by data-class
         * equality, which sees [favorites] and nothing outside the constructor.
         * Keyed by viewer, so one account's state never shows for another.
         */
        private val confirmedSavedFlags =
            mutableMapOf<MimeiId, MutableMap<MimeiId, MutableMap<Int, Boolean>>>()

        /** Record a like (index 0) or bookmark (index 1) the viewer's root confirmed. */
        fun recordConfirmedSavedFlag(viewerId: MimeiId, tweetId: MimeiId, index: Int, saved: Boolean) {
            synchronized(confirmedSavedFlags) {
                confirmedSavedFlags.getOrPut(viewerId) { mutableMapOf() }
                    .getOrPut(tweetId) { mutableMapOf() }[index] = saved
            }
        }

        internal fun applyConfirmedSavedFlags(tweet: Tweet, viewerId: MimeiId, readAtViewerRoot: Boolean) {
            synchronized(confirmedSavedFlags) {
                val forViewer = confirmedSavedFlags[viewerId] ?: return
                if (readAtViewerRoot) {
                    forViewer.remove(tweet.mid)
                    return
                }
                val saved = forViewer[tweet.mid] ?: return
                val flags = tweet.favorites?.toMutableList() ?: mutableListOf()
                while (flags.size < 3) flags.add(false)
                saved.forEach { (index, value) -> flags[index] = value }
                tweet.favorites = flags
            }
        }

        /** Clear interaction state that belongs to the previously logged-in user. */
        @Synchronized
        fun clearInteractionOverrides() {
            synchronized(instanceLock) {
                instances.values.forEach { tweet ->
                    tweet.favoriteOverride = null
                    tweet.bookmarkOverride = null
                }
            }
        }

        /**
         * Creates a Tweet from a dictionary returned by the network call
         */
        fun from(dict: Map<String, Any>): Tweet {
            val tweet = decode(dict)
            return getInstance(
                    mid = tweet.mid,
                    authorId = tweet.authorId,
                    content = tweet.content,
                    timestamp = tweet.timestamp,
                    title = tweet.title,
                    originalTweetId = tweet.originalTweetId,
                    originalAuthorId = tweet.originalAuthorId,
                    parentTweetId = tweet.parentTweetId,
                    favorites = tweet.favorites,
                    favoriteCount = tweet.favoriteCount,
                    bookmarkCount = tweet.bookmarkCount,
                    retweetCount = tweet.retweetCount,
                    commentCount = tweet.commentCount,
                    attachments = tweet.attachments,
                    isPrivate = tweet.isPrivate,
                    downloadable = tweet.downloadable,
                    storageFormat = tweet.storageFormat,
                    quotedCommentAuthorId = tweet.quotedCommentAuthorId
            ).also {
                if (dict["viewerSavedStateAtRoot"] == true) {
                    it.favoriteOverride = null
                    it.bookmarkOverride = null
                }
            }
        }

        /** Make [tweet] the shared snapshot, leaving the previous one untouched. */
        fun replaceInstance(tweet: Tweet) {
            synchronized(instanceLock) { instances[tweet.mid] = tweet }
        }

        /** Replace the shared snapshot without mutating a tweet already held by a UI list. */
        fun replaceFromDetail(dict: Map<String, Any>, author: User, readNodeUrl: String?): Tweet {
            val tweet = decode(dict).apply {
                this.author = author
                this.readNodeUrl = readNodeUrl
            }
            synchronized(instanceLock) {
                instances[tweet.mid]?.let { previous ->
                    tweet.parentTweetId = tweet.parentTweetId ?: previous.parentTweetId
                    tweet.storageFormat = tweet.storageFormat ?: previous.storageFormat
                    tweet.rowTimestamp = previous.rowTimestamp
                    tweet.savedParentTweet = previous.savedParentTweet
                    tweet.interactionHostAuthor = previous.interactionHostAuthor
                    if (dict["viewerSavedStateAtRoot"] != true) {
                        tweet.favoriteOverride = previous.favoriteOverride
                        tweet.bookmarkOverride = previous.bookmarkOverride
                    }
                }
                instances[tweet.mid] = tweet
            }
            return tweet
        }

        /**
         * Decode a network dictionary into a standalone Tweet WITHOUT registering it in
         * [instances].
         *
         * [from] is the normal path and returns the shared instance so the UI observes
         * one object per tweet. Callers that only want to write to the cache use this
         * instead: a read-ahead that goes through [from] would pin every tweet it
         * touched in the registry for the life of the process.
         */
        fun decode(dict: Map<String, Any>): Tweet {
            try {
                val gson = GsonBuilder()
                    .registerTypeAdapter(MediaType::class.java, MediaTypeDeserializer())
                    .create()
                
                // Pre-process the dictionary to handle scientific notation in numeric fields
                val processedDict = dict.toMutableMap()
                
                // Validate required fields before processing
                val mid = processedDict["mid"] as? String
                val authorId = processedDict["authorId"] as? String
                
                @Suppress("SENSELESS_COMPARISON")
                if (mid == null || authorId == null) {
                    Timber.e("Tweet.from() - Missing required fields: mid=$mid, authorId=$authorId, dict=$dict")
                    throw IllegalArgumentException("Tweet missing required fields: mid=$mid, authorId=$authorId")
                }
                
                // Handle timestamp field
                processedDict["timestamp"]?.let { value ->
                    when (value) {
                        is Number -> processedDict["timestamp"] = value.toLong()
                        is String -> {
                            try {
                                processedDict["timestamp"] = value.toDouble().toLong()
                            } catch (_: NumberFormatException) {
                                Timber.w("Failed to parse timestamp: $value")
                            }
                        }
                    }
                }
                
                // Handle attachments timestamps if present
                val attachments = processedDict["attachments"] as? List<*>
                if (attachments != null) {
                    val processedAttachments = attachments.map { attachment ->
                        if (attachment is Map<*, *>) {
                            val attachmentMap = attachment.toMutableMap()
                            attachmentMap["timestamp"]?.let { value ->
                                when (value) {
                                    is Number -> attachmentMap["timestamp"] = value.toLong()
                                    is String -> {
                                        try {
                                            attachmentMap["timestamp"] = value.toDouble().toLong()
                                        } catch (_: NumberFormatException) {
                                            Timber.w("Failed to parse attachment timestamp: $value")
                                        }
                                    }
                                }
                            }
                            attachmentMap
                        } else {
                            attachment
                        }
                    }
                    processedDict["attachments"] = processedAttachments
                }
                
                val jsonString = gson.toJson(processedDict)
                return gson.fromJson(jsonString, Tweet::class.java).also {
                    applyConfirmedSavedFlags(
                        it,
                        HproseInstance.appUser.mid,
                        dict["viewerSavedStateAtRoot"] == true
                    )
                }
            } catch (e: Exception) {
                Timber.e("Error converting dictionary to Tweet: $e")
                throw RuntimeException("Cannot convert dictionary to Tweet", e)
            }
        }
    }

    // Computed properties for user interaction states
    var isFavorite: Boolean
        get() = favoriteOverride ?: favorites?.getOrNull(0) ?: false
        set(value) {
            if (favorites == null) {
                favorites = mutableListOf(false, false, false)
            }
            favorites!![0] = value
        }

    var isBookmarked: Boolean
        get() = bookmarkOverride ?: favorites?.getOrNull(1) ?: false
        set(value) {
            if (favorites == null) {
                favorites = mutableListOf(false, false, false)
            }
            favorites!![1] = value
        }

    @kotlin.jvm.Transient
    @kotlinx.serialization.Transient
    var rowTimestamp: Long? = null

    /** Saved-list-only presentation context; never serialized as retweet state. */
    @kotlin.jvm.Transient
    @kotlinx.serialization.Transient
    var savedParentTweet: Tweet? = null

    /** Author whose root stores this comment; used for comment interactions. */
    @kotlin.jvm.Transient
    @kotlinx.serialization.Transient
    var interactionHostAuthor: User? = null

    @kotlin.jvm.Transient
    @kotlinx.serialization.Transient
    var favoriteOverride: Boolean? = null

    @kotlin.jvm.Transient
    @kotlinx.serialization.Transient
    var bookmarkOverride: Boolean? = null

    /**
     * Updates the tweet instance with values from another tweet
     */
    fun update(from: Tweet) {
        // Update all properties except author and originalTweet
        from.content?.let { this.content = it }
        from.title?.let { this.title = it }
        from.parentTweetId?.let { this.parentTweetId = it }
        from.favorites?.let { this.favorites = it.toMutableList() }
        this.favoriteCount = from.favoriteCount
        this.bookmarkCount = from.bookmarkCount
        this.retweetCount = from.retweetCount
        this.commentCount = from.commentCount
        from.attachments?.let { this.attachments = it }
        this.isPrivate = from.isPrivate
        this.downloadable = from.downloadable
        this.timestamp = from.timestamp
        from.readNodeUrl?.let { this.readNodeUrl = it }
        from.quotedCommentAuthorId?.let { this.quotedCommentAuthorId = it }
    }

    /**
     * Updates the tweet instance with values from a dictionary
     */
    fun update(dict: Map<String, Any>) {
        try {
            val gson = Gson()
            
            // Pre-process the dictionary to handle scientific notation in numeric fields
            val processedDict = dict.toMutableMap()
            
            // Handle timestamp field
            processedDict["timestamp"]?.let { value ->
                when (value) {
                    is Number -> processedDict["timestamp"] = value.toLong()
                    is String -> {
                        try {
                            processedDict["timestamp"] = value.toDouble().toLong()
                        } catch (_: NumberFormatException) {
                            Timber.w("Failed to parse timestamp: $value")
                        }
                    }
                }
            }
            
            // Handle attachments timestamps and type conversion if present
            val attachments = processedDict["attachments"] as? List<*>
            if (attachments != null) {
                Timber.d("Processing ${attachments.size} attachments")
                val processedAttachments = attachments.map { attachment ->
                    if (attachment is Map<*, *>) {
                        Timber.d("Processing attachment: $attachment")
                        val attachmentMap = attachment.toMutableMap()
                        
                        // Handle timestamp conversion
                        attachmentMap["timestamp"]?.let { value ->
                            when (value) {
                                is Number -> attachmentMap["timestamp"] = value.toLong()
                                is String -> {
                                    try {
                                        attachmentMap["timestamp"] = value.toDouble().toLong()
                                    } catch (_: NumberFormatException) {
                                        Timber.w("Failed to parse attachment timestamp: $value")
                                    }
                                }
                            }
                        }
                        
                        Timber.d("Final processed attachment: $attachmentMap")
                        attachmentMap
                    } else {
                        attachment
                    }
                }
                processedDict["attachments"] = processedAttachments
            }
            
            val jsonElement: JsonElement = gson.toJsonTree(processedDict)
            val tempTweet = gson.fromJson(jsonElement, Tweet::class.java)

            // Update this instance with the new values
            tempTweet.content?.let { this.content = it }
            tempTweet.title?.let { this.title = it }
            tempTweet.author?.let { this.author = it }
            tempTweet.quotedCommentAuthorId?.let { this.quotedCommentAuthorId = it }
            tempTweet.favorites?.let { this.favorites = it.toMutableList() }
            this.favoriteCount = tempTweet.favoriteCount
            this.bookmarkCount = tempTweet.bookmarkCount
            this.retweetCount = tempTweet.retweetCount
            this.commentCount = tempTweet.commentCount
            tempTweet.attachments?.let { this.attachments = it }
            this.isPrivate = tempTweet.isPrivate
            this.downloadable = tempTweet.downloadable
            this.timestamp = tempTweet.timestamp
        } catch (e: Exception) {
            Timber.e("Error updating tweet from dictionary: $e")
            throw RuntimeException("Cannot update tweet from dictionary", e)
        }
    }
}

@Serializable
enum class MediaType {
    Image, Video, HLS_VIDEO, Audio, PDF, Word, Excel, PPT, Zip, Txt, Html, Unknown
}

@Serializable
data class MediaItem(
    val mid: MimeiId,
    val url: String,
    var type: MediaType? = MediaType.Unknown
)

typealias MimeiId = String      // 27 or 64 character long string

// some application wise constants
object TW_CONST {
    const val GUEST_ID = "000000000000000000000000000"      // 27
    const val CHUNK_SIZE = 1024 * 1024 * 1      // 1MB in bytes
    const val MAX_FILE_SIZE = 512L * 1024L * 1024L  // 512MB in bytes - max file size for attachments
    const val PAGE_SIZE = 10
    const val USER_BATCH_SIZE = 20      // Batch size for user fetching
}

object UserActions {
    const val FAVORITE = 0
    const val BOOKMARK = 1
    const val RETWEET = 2
}
enum class UserContentType(val value: String) {
    FAVORITES("favorite_list"),
    BOOKMARKS("bookmark_list"),
    COMMENTS("comment_list"),
    FOLLOWER("get_followers_sorted"),      // follower list of an user
    FOLLOWING("get_followings_sorted")    // following list
}

/**
 * When tweet is added or removed from the tweet feed list,
 * update tweet list in ProfileScreen, also add or remove it.
 * */

@Serializable
data class MimeiFileType(
    val mid: MimeiId,
    var type: MediaType,
    val size: Long? = null,
    val fileName: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val aspectRatio: Float? = null,   // only used for video
    var url: String? = null,    // will not be persisted.
    // Feeds use this smaller image; detail/fullscreen and downloads keep using mid.
    val previewMid: MimeiId? = null,
)
