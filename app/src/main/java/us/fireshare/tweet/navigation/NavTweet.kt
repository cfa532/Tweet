package us.fireshare.tweet.navigation

import android.net.Uri
import android.os.Bundle
import androidx.navigation.NavType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import us.fireshare.tweet.datamodel.MediaItem
import us.fireshare.tweet.datamodel.MimeiId


@Serializable
data class ComposeComment(val tweetId: MimeiId)

@Serializable
object ProfileEditor

@Serializable
sealed interface NavTweet {

    @Serializable
    data object TweetFeed : NavTweet

    @Serializable
    data class TweetDetail(
        val authorId: MimeiId,
        val tweetId: MimeiId,
        val parentTweetId: MimeiId? = null,
        val parentAuthorId: MimeiId? = null
    ) : NavTweet

    @Serializable
    data object Search : NavTweet

    @Serializable
    data class ComposeTweet(val draftWorkId: String? = null) : NavTweet

    @Serializable
    data object ChatList: NavTweet

    @Serializable
    data class ChatBox(val receiptId: MimeiId) : NavTweet

    @Serializable
    data object Registration : NavTweet

    @Serializable
    data object Login : NavTweet

    @Serializable
    data object Settings : NavTweet

    @Serializable
    data class UserProfile(val userId: MimeiId) : NavTweet

    @Serializable
    data class Following(val userId: MimeiId) : NavTweet        // accounts the user is following

    @Serializable
    data class Follower(val userId: MimeiId) : NavTweet

    @Serializable
    data class MediaViewer(val params: MediaViewerParams) : NavTweet

    @Serializable
    data class DeepLink(val tweetId: MimeiId, val authorId: MimeiId) : NavTweet

    @Serializable
    data class Bookmarks(val userId: MimeiId) : NavTweet

    @Serializable
    data class Favorites(val userId: MimeiId) : NavTweet
}

@Serializable
data class MediaViewerParams(
    val mediaItems: List<MediaItem>,
    val index: Int = 0,     // the index of the media item to show
    val tweetId: MimeiId,    // the tweet that the media items belong to
    val authorId: MimeiId,
    val imageOwnerId: MimeiId? = null
)

@Serializable
object TweetNavType {
    val MediaViewerType = object : NavType<MediaViewerParams>(
        isNullableAllowed = false
    ) {
        override fun get(bundle: Bundle, key: String): MediaViewerParams? {
            return Json.decodeFromString(bundle.getString(key) ?: return null)
        }

        override fun parseValue(value: String): MediaViewerParams {
            return Json.decodeFromString(Uri.decode(value))
        }

        override fun put(bundle: Bundle, key: String, value: MediaViewerParams) {
            bundle.putString(key, Json.encodeToString(value))
        }

        override fun serializeAsValue(value: MediaViewerParams): String {
            return Uri.encode(Json.encodeToString(value))
        }
    }
}

/**
 * Supports the tweet share URL /#tweet/{tweetId}/{authorId} and the profile share
 * URL /#author/{userId} (TweetWeb writes them #/tweet/... and #/author/...), and
 * the path forms /tweet/{tweetId}/{authorId} and /author/{userId}, as iOS does.
 */
internal fun deepLinkDestination(pathSegments: List<String>, fragment: String?): NavTweet? {
    val routeSegments = if (pathSegments.firstOrNull() in setOf("tweet", "author")) {
        pathSegments
    } else {
        fragment
            ?.split("/")
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    }

    when (routeSegments.firstOrNull()) {
        "tweet" -> {
            if (routeSegments.size < 3) {
                Timber.tag("DeepLink").w("Invalid deep link format: expected tweet route with at least 3 segments")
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
        "author" -> {
            val userId = routeSegments.getOrNull(1)?.substringBefore('?')
            if (userId.isNullOrBlank()) {
                Timber.tag("DeepLink").w("Invalid deep link: author route without a user id")
                return null
            }
            return NavTweet.UserProfile(userId)
        }
        else -> {
            Timber.tag("DeepLink").w("Invalid deep link format: unknown route '${routeSegments.firstOrNull()}'")
            return null
        }
    }
}
