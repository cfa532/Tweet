package us.fireshare.tweet

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import hprose.client.HproseClient
import hprose.io.HproseClassManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Protocol
import timber.log.Timber
import us.fireshare.tweet.HproseInstance.fetchTweet
import us.fireshare.tweet.HproseInstance.refreshTweet
import us.fireshare.tweet.datamodel.BlackList
import us.fireshare.tweet.datamodel.CachedTweetDao
import us.fireshare.tweet.datamodel.ChatDatabase
import us.fireshare.tweet.datamodel.ChatMessage
import us.fireshare.tweet.datamodel.ChatMessageDeserializer
import us.fireshare.tweet.datamodel.FeedResetReason
import us.fireshare.tweet.datamodel.HproseService
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiFileType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.Tweet
import us.fireshare.tweet.datamodel.TweetCacheDatabase
import us.fireshare.tweet.datamodel.TweetCacheManager
import us.fireshare.tweet.datamodel.TweetEvent
import us.fireshare.tweet.datamodel.TweetNotificationCenter
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.datamodel.UserRoutes
import us.fireshare.tweet.datamodel.User.Companion.getInstance
import us.fireshare.tweet.datamodel.UserActions
import us.fireshare.tweet.datamodel.UserContentType
import us.fireshare.tweet.network.HproseClientPool
import us.fireshare.tweet.network.UserSession
import us.fireshare.tweet.service.MediaUploadService
import us.fireshare.tweet.service.UploadDeadline
import us.fireshare.tweet.service.runUploadAware
import us.fireshare.tweet.service.SystemNotificationManager
import us.fireshare.tweet.utils.ErrorMessageUtils
import us.fireshare.tweet.widget.Gadget
import us.fireshare.tweet.widget.VideoManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlin.time.Duration.Companion.milliseconds
import us.fireshare.tweet.datamodel.User.Companion.getInstance as getUserInstance

/**
 * NodePool: session source of truth for node IP management
 * 
 * Key Principles:
 * - Tracks access nodes (hostIds[1]) for READ operations only
 * - Each node maintains a list of valid IPs (IPv4 and IPv6)
 * - Nodes persist indefinitely (no pruning)
 * - Prefers IPv4 over IPv6 for better compatibility
 * - Thread-safe operations with mutex protection
 * 
 * Usage Flow:
 * 1. Resolve a user's access node once, then share that node route across users.
 * 2. Treat NodePool as authoritative during the app session.
 * 3. Re-resolve only when the node entry is missing or proven stale.
 */
object NodePool {
    data class NodeInfo(
        val mid: MimeiId,                    // Node MID (hostIds[1])
        var ips: MutableList<String>,        // Array of valid IPs (IPv4 and IPv6)
        var lastUpdate: Long = System.currentTimeMillis()  // When IPs were last updated
    ) {
        fun hasIP(ip: String): Boolean {
            // Extract base IP from URL formats
            val normalizedIP = normalizeIP(ip)
            return ips.any { normalizeIP(it) == normalizedIP }
        }
        
        fun getPreferredIP(): String? {
            // Prefer IPv4 over IPv6 for better compatibility
            // IPv4 addresses don't contain multiple colons
            val ipv4 = ips.firstOrNull { it.count { c -> c == ':' } <= 1 }
            return ipv4 ?: ips.firstOrNull()
        }
        
        private fun normalizeIP(ip: String): String {
            // Remove http:// but keep brackets for IPv6 addresses with ports
            val trimmed = ip.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore("/")
            
            // Keep brackets intact for IPv6 with port: [ipv6]:port
            // IPv6 addresses have multiple colons, need brackets when port is present
            return trimmed
        }
    }
    
    private val nodes = mutableMapOf<MimeiId, NodeInfo>()
    private val nodeMutex = Mutex()

    /**
     * Get IP from user's access node in pool
     * Uses hostIds[1] (access node for READ operations)
     */
    suspend fun getIPFromNode(user: User): String? = nodeMutex.withLock {
        val accessNodeMid = user.hostIds?.getOrNull(1) ?: return@withLock null
        val nodeInfo = nodes[accessNodeMid] ?: return@withLock null
        
        nodeInfo.getPreferredIP()
    }
    
    /**
     * Get IP directly from nodeId (works for both READ and WRITE nodes)
     */
    suspend fun getIPFromNodeId(nodeId: MimeiId): String? = nodeMutex.withLock {
        val nodeInfo = nodes[nodeId] ?: return@withLock null
        nodeInfo.getPreferredIP()
    }
    
    /**
     * Update node's IP list (replaces existing IPs)
     * Called after re-resolution when fetch fails
     */
    suspend fun updateNodeIP(nodeMid: MimeiId, newIP: String) = nodeMutex.withLock {
        val nodeInfo = nodes[nodeMid]
        if (nodeInfo != null) {
            if (nodeInfo.ips.size == 1 && nodeInfo.hasIP(newIP)) {
                return@withLock
            }
            // Replace IP list with new IP
            nodeInfo.ips = mutableListOf(newIP)
            nodeInfo.lastUpdate = System.currentTimeMillis()
            Timber.tag("NodePool").d("Updated node $nodeMid - replaced IPs with: $newIP")
        } else {
            // Create new node entry
            nodes[nodeMid] = NodeInfo(
                mid = nodeMid,
                ips = mutableListOf(newIP)
            )
            Timber.tag("NodePool").d("Added new node $nodeMid with IP: $newIP")
        }
    }
    
    /**
     * Remove node from pool (called when cached IP becomes unhealthy)
     */
    suspend fun removeNode(nodeId: MimeiId) = nodeMutex.withLock {
        val removed = nodes.remove(nodeId)
        if (removed != null) {
            Timber.tag("NodePool").d("Removed node $nodeId from pool (was: ${removed.ips})")
        }
    }
    
    /**
     * Add IP to node's list (doesn't replace existing IPs)
     * Called when discovering new IPs for a node
     */
    suspend fun addIPToNode(nodeMid: MimeiId, ip: String) = nodeMutex.withLock {
        val nodeInfo = nodes[nodeMid]
        if (nodeInfo != null) {
            // Add IP if not already present
            if (!nodeInfo.hasIP(ip)) {
                nodeInfo.ips.add(ip)
                nodeInfo.lastUpdate = System.currentTimeMillis()
                Timber.tag("NodePool").d("Added IP to node $nodeMid: $ip (total: ${nodeInfo.ips.size})")
            }
        } else {
            // Create new node entry
            nodes[nodeMid] = NodeInfo(
                mid = nodeMid,
                ips = mutableListOf(ip)
            )
            Timber.tag("NodePool").d("Added new node $nodeMid with IP: $ip")
        }
    }
    
    /**
     * Update pool from user object (adds discovered IPs)
     * Called after successful fetch
     */
    suspend fun updateFromUser(user: User) {
        val accessNodeMid = user.hostIds?.getOrNull(1) ?: return
        val userIP = user.baseUrl ?: return
        // A post-write route is hostIds[0]'s address; recording it here would describe
        // the access node with the root host's address for every user sharing it.
        if (userIP == user.writableUrl) return
        
        // Extract just the IP:port from baseUrl
        // Normalize IP but keep brackets for IPv6 addresses with ports
        val normalizedIP = userIP.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
        
        addIPToNode(accessNodeMid, normalizedIP)
    }
}

// Encapsulate Hprose client and related operations in a singleton object.
@Suppress("UNCHECKED_CAST")
object HproseInstance {
    private const val RESYNC_USER_TIMEOUT_MS = 300_000
    private const val MIGRATION_TIMEOUT_MS = 60_000
    private const val ADD_QUOTE_TIMEOUT_MS = 180_000
    private const val DELETE_ACCOUNT_TIMEOUT_MS = 300_000
    private const val TOGGLE_MUTATION_TIMEOUT_MS = 60_000
    private const val RETWEET_COUNT_ATTEMPTS = 2
    private const val SAVED_TWEET_MUTATION_TIMEOUT_MS = 120_000
    private const val UPDATE_TWEET_TIMEOUT_MS = 240_000
    private const val GET_TWEET_FEED_TIMEOUT_MS = 15_000
    private const val UPDATE_FOLLOWING_TWEETS_TIMEOUT_MS = 30_000
    private const val STORAGE_CAPABILITY_TTL_MS = 60_000L
    private const val STORAGE_CAPABILITY_TIMEOUT_MS = 5_000
    private const val DATABASE_STORAGE_FORMAT = "database"
    private const val FILE_STORAGE_FORMAT = "tweet-file-v1"
    const val HEAVY_CALL_INTERVAL_MS = 5 * 60 * 1000L
    private var _appId: MimeiId = BuildConfig.APP_ID
    val appId: MimeiId get() = _appId
    
    /**
     * Global flag to enable IPv4-only mode for all backend calls.
     * When true, only IPv4 addresses will be used.
     * When false, both IPv4 and IPv6 addresses can be used.
     */
    var v4Only: Boolean = false
    
    /**
     * Helper function to unwrap v2 API response format
     * v2 responses are wrapped as: {success: true, data: result} or {success: false, message: "..."}
     * @return The unwrapped data if success is true, null otherwise
     */
    /**
     * Render a boolean for an RPC parameter.
     *
     * The Leither transport carries strings only, so a boolean sent from a client
     * reaches the backend already stringified — which is why handlers compare against
     * "true", and why get_tweet's `fromdetailview` accepts nothing else. Send the
     * string the backend actually receives rather than leaning on that coercion, so
     * the wire format is visible at the call site. Matches TweetWeb's `rpcBool`.
     */
    private fun rpcBool(value: Boolean): String = if (value) "true" else "false"

    @Suppress("UNCHECKED_CAST")
    private fun <T> unwrapV2Response(response: Any?, logErrors: Boolean = true): T? {
        if (response == null) return null
        
        return when (response) {
            is Map<*, *> -> {
                val responseMap = response as? Map<String, Any>
                val success = responseMap?.get("success") as? Boolean
                if (success == true) {
                    // Extract data field
                    @Suppress("UNCHECKED_CAST")
                    (responseMap["data"] as? T) ?: response as? T
                } else {
                    // Error response
                    val message = responseMap?.get("message") as? String
                    if (logErrors) {
                        Timber.tag("unwrapV2Response").w("API returned error: $message")
                    }
                    null
                }
            }
            else -> {
                @Suppress("UNCHECKED_CAST")
                response as? T
            }
        }
    }

    private data class BackendStorageCapabilities(
        val formats: Set<String>,
        // health flags beyond storage: userSessions says this node checks the
        // caller's Leither session ("usersid"); commentDelegation says it routes
        // comments through the writer's own root; engagementDelegation does the
        // same for likes, bookmarks and retweet counts.
        val userSessions: Boolean,
        val commentDelegation: Boolean,
        val engagementDelegation: Boolean,
        val independentSavedTweetWrites: Boolean,
        val guestRegistration: Boolean,
        val checkedAt: Long
    )

    private val storageCapabilitiesCache = mutableMapOf<String, BackendStorageCapabilities>()
    private val storageCapabilitiesInFlight =
        mutableMapOf<String, CompletableDeferred<BackendStorageCapabilities>>()
    private val storageCapabilitiesLock = Any()

    private fun normalizedServerBaseUrl(baseUrl: String): String = baseUrl
        .trim()
        .trimEnd('/')
        .removeSuffix("/webapi")

    /**
     * Query application health, which reports storage support independently of
     * the node's HTTP reachability. A successful legacy health response has no
     * storageFormats field and therefore supports Database objects only.
     */
    private suspend fun storageCapabilities(
        baseUrl: String,
        params: Map<*, *>
    ): BackendStorageCapabilities {
        val normalizedUrl = normalizedServerBaseUrl(baseUrl)
        val aid = params["aid"]?.toString() ?: appId
        val version = params["ver"]?.toString() ?: "last"
        val key = "$normalizedUrl|$aid|$version"
        val now = System.currentTimeMillis()
        val (request, ownsRequest) = synchronized(storageCapabilitiesLock) {
            storageCapabilitiesCache[key]?.takeIf {
                now - it.checkedAt < STORAGE_CAPABILITY_TTL_MS
            }?.let { return it }

            storageCapabilitiesInFlight[key]?.let { it to false }
                ?: CompletableDeferred<BackendStorageCapabilities>().let { newRequest ->
                    storageCapabilitiesInFlight[key] = newRequest
                    newRequest to true
                }
        }

        if (!ownsRequest) {
            return request.await()
        }

        try {
            val probe = HproseClientPool.getRegularClient(
                normalizedUrl,
                STORAGE_CAPABILITY_TIMEOUT_MS
            ) ?: throw IllegalStateException(
                "Unable to create a client for storage capability check"
            )
            val raw = withContext(Dispatchers.IO) {
                probe.runMApp<Any>(
                    "health",
                    mapOf("aid" to aid, "ver" to version)
                )
            }
            val reply = raw as? Map<*, *>
                ?: throw IllegalStateException("Unable to check this server's storage support")
            val succeeded = when (val value = reply["success"]) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                else -> false
            }
            if (!succeeded) {
                throw IllegalStateException("Unable to check this server's storage support")
            }

            val formats = if (reply.containsKey("storageFormats")) {
                val advertised = (reply["storageFormats"] as? List<*>)
                    ?.mapNotNull { it as? String }
                    ?.toSet()
                    ?: throw IllegalStateException("Invalid server storage capabilities")
                if (advertised.isEmpty()) {
                    throw IllegalStateException("Invalid server storage capabilities")
                }
                advertised
            } else {
                setOf(DATABASE_STORAGE_FORMAT)
            }
            val result = BackendStorageCapabilities(
                formats,
                userSessions = reply["userSessions"] == true,
                commentDelegation = reply["commentDelegation"] == true,
                engagementDelegation = reply["engagementDelegation"] == true,
                independentSavedTweetWrites = reply["independentSavedTweetWrites"] == true,
                guestRegistration = reply["guestRegistration"] != false,
                checkedAt = System.currentTimeMillis()
            )
            synchronized(storageCapabilitiesLock) {
                storageCapabilitiesCache[key] = result
            }
            request.complete(result)
            return result
        } catch (error: Throwable) {
            request.completeExceptionally(error)
            throw error
        } finally {
            synchronized(storageCapabilitiesLock) {
                if (storageCapabilitiesInFlight[key] === request) {
                    storageCapabilitiesInFlight.remove(key)
                }
            }
        }
    }

    /**
     * Select a read client that can decode the requested object graph. Even a
     * Database user may own new File tweets, so a dual-format server is preferred
     * whenever one is available. Reads may fall back to the owner's root; writes
     * and explicit synchronization calls continue to use their existing routes.
     */
    private suspend fun storageCompatibleReadRoute(
        owner: User,
        params: Map<*, *>,
        requiredFormat: String? = null,
        timeoutMillis: Int = 30_000
    ): ReadRoute {
        val candidateUrl = UserRoutes.readRoute(owner.mid) ?: owner.baseUrl
            ?: throw IllegalStateException("No read route for ${owner.mid}")
        val candidate = HproseClientPool.getRegularClient(candidateUrl, timeoutMillis)
            ?: throw IllegalStateException("No read client for ${owner.mid}")
        val required = requiredFormat ?: owner.storageFormat ?: DATABASE_STORAGE_FORMAT
        val candidateCapabilities = storageCapabilities(candidateUrl, params)
        if (candidateCapabilities.formats.contains(FILE_STORAGE_FORMAT)
            && candidateCapabilities.formats.contains(required)
        ) {
            return ReadRoute(candidate, normalizedServerBaseUrl(candidateUrl))
        }

        val rootHostId = owner.hostIds?.firstOrNull()
        if (!rootHostId.isNullOrBlank()) {
            val rootAddress = getHostIP(rootHostId, v4Only = "false", usePool = false)
            if (!rootAddress.isNullOrBlank()) {
                val rootUrl = normalizedServerBaseUrl(
                    if (rootAddress.startsWith("http://") || rootAddress.startsWith("https://")) {
                        rootAddress
                    } else {
                        "http://$rootAddress"
                    }
                )
                if (rootUrl != normalizedServerBaseUrl(candidateUrl)) {
                    val rootCapabilities = storageCapabilities(rootUrl, params)
                    if (rootCapabilities.formats.contains(FILE_STORAGE_FORMAT)
                        && rootCapabilities.formats.contains(required)
                    ) {
                        val rootClient = HproseClientPool.getRegularClient(rootUrl, timeoutMillis)
                            ?: throw IllegalStateException("No root read client for ${owner.mid}")
                        return ReadRoute(rootClient, normalizedServerBaseUrl(rootUrl))
                    }
                }
            }
        }

        if (!candidateCapabilities.formats.contains(required)) {
            throw IllegalStateException("This server needs an update to access this account or tweet")
        }
        return ReadRoute(candidate, normalizedServerBaseUrl(candidateUrl))
    }

    /** A read client together with the node it talks to. */
    private data class ReadRoute(val service: HproseService, val baseUrl: String)

    private suspend fun <T> runStorageRead(
        owner: User,
        entry: String,
        params: Map<*, *>,
        requiredFormat: String? = null,
        timeoutMillis: Int = 30_000
    ): T? = runStorageReadFrom<T>(owner, entry, params, requiredFormat, timeoutMillis).first

    /**
     * [runStorageRead] that also reports which node answered, for callers that record
     * it as [Tweet.readNodeUrl]. The node is the one the read actually used, which is
     * not always the owner's route: a node that cannot decode the object graph falls
     * back to the owner's root host.
     *
     * The signed-in user's own posts are read from their root with their session: the
     * backend gives a private post to nobody else, and a session counts only on the root.
     * A failed call looks up the root's address again for the retry. The address is dropped,
     * and the retry takes the ordinary route, only when the root cannot be reached: an upload
     * under way needs it for its session.
     */
    private suspend fun <T> runStorageReadFrom(
        owner: User,
        entry: String,
        params: Map<*, *>,
        requiredFormat: String? = null,
        timeoutMillis: Int = 30_000
    ): Pair<T?, String> {
        val ownRoot = if (ownedAccountKey(entry, params) == owner.mid) {
            owner.writableUrl ?: owner.resolveWritableUrl()
        } else null
        if (ownRoot != null) {
            try {
                val service = storageCompatibleRequestedService(ownRoot, owner, params, requiredFormat, timeoutMillis)
                return runWithSession<T>(ownRoot, service, entry, params) to normalizedServerBaseUrl(ownRoot)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (owner.resolveWritableUrl() == null) owner.writableUrl = null
                throw e
            }
        }
        val route = storageCompatibleReadRoute(owner, params, requiredFormat, timeoutMillis)
        return route.service.runMApp<T>(entry, params) to route.baseUrl
    }

    /** Validate a fixed mutation/recovery route without changing its destination. */
    private suspend fun storageCompatibleRequestedService(
        baseUrl: String,
        owner: User,
        params: Map<*, *>,
        requiredFormat: String? = null,
        timeoutMillis: Int = 30_000
    ): HproseService {
        val required = requiredFormat ?: owner.storageFormat ?: DATABASE_STORAGE_FORMAT
        val capabilities = storageCapabilities(baseUrl, params)
        if (!capabilities.formats.contains(required)) {
            throw IllegalStateException("This server needs an update to access this account or tweet")
        }
        return HproseClientPool.getRegularClient(baseUrl, timeoutMillis)
            ?: throw IllegalStateException("No client for requested server")
    }

    /** Relationship timestamps may be decoded as any Number subtype or a numeric String. */
    private fun relationshipTimestamp(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: value.toDoubleOrNull()?.toLong() ?: 0L
        else -> 0L
    }

    private fun isTweetNotFoundDeleteFailure(error: Throwable? = null, response: Any? = null): Boolean {
        return isTweetNotFoundMessage(error?.message)
                || isTweetNotFoundMessage(error?.localizedMessage)
                || stringValues(response).any(::isTweetNotFoundMessage)
    }

    private fun isTweetNotFoundMessage(message: String?): Boolean {
        val normalized = message
            ?.lowercase()
            ?.replace("_", " ")
            ?.replace("-", " ")
            ?: return false

        return normalized.contains("tweet not found") ||
                normalized.contains("cannot find the tweet") ||
                normalized.contains("cannot find tweet") ||
                normalized.contains("tweet does not exist") ||
                (normalized.contains("tweet") && normalized.contains("not found"))
    }

    private fun stringValues(value: Any?): Sequence<String> = sequence {
        when (value) {
            null -> Unit
            is Map<*, *> -> value.values.forEach { yieldAll(stringValues(it)) }
            is Iterable<*> -> value.forEach { yieldAll(stringValues(it)) }
            is Array<*> -> value.forEach { yieldAll(stringValues(it)) }
            is Throwable -> {
                value.message?.let { yield(it) }
                value.localizedMessage?.let { yield(it) }
            }
            else -> yield(value.toString())
        }
    }
    // Use Application context to avoid memory leaks - Application lives for the entire app lifecycle
    private lateinit var applicationContext: Application
    lateinit var preferenceHelper: PreferenceHelper
    
    // Private backing field for appUser StateFlow
    private val _appUserState = MutableStateFlow(getInstance(TW_CONST.GUEST_ID))
    
    /**
     * StateFlow for observing appUser changes
     */
    val appUserState: StateFlow<User> = _appUserState.asStateFlow()
    
    // Separate StateFlow for avatar to force UI updates
    private val _appUserAvatar = MutableStateFlow<String?>(null)
    val appUserAvatar: StateFlow<String?> = _appUserAvatar.asStateFlow()
    
    // Track if appUser has been fully initialized from server (not just entry IP)
    private val _isAppUserInitialized = MutableStateFlow(false)
    val isAppUserInitialized: StateFlow<Boolean> = _isAppUserInitialized.asStateFlow()

    // Network connectivity state
    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()
    
    // Deduplicate concurrent entry bootstrap resolutions during startup/fallback.
    private data class EntryResolveCache(
        val ip: String,
        val appId: MimeiId,
        val timestampMs: Long
    )
    private data class EntryResolveFailureCache(
        val message: String,
        val timestampMs: Long
    )
    private data class UserRouteRaceResult(
        val userData: Map<String, Any>,
        val baseUrl: String
    )
    private data class TweetRouteRaceResult(
        val tweetData: Map<String, Any>,
        val readNodeUrl: String
    )
    private const val entryResolveCacheTtlMs = 30_000L
    // Keep this short: prevent retry storms, but still allow fast recovery
    // when DNS/network stabilizes a moment later during app startup.
    private const val entryResolveFailureBackoffMs = 1_500L
    private val entryIPResolveMutex = Mutex()
    private var entryIPResolveInFlight: Deferred<String>? = null
    private var entryResolveCache: EntryResolveCache? = null
    private var entryResolveFailureCache: EntryResolveFailureCache? = null

    private val heavyCallDebounceLock = Any()
    private val heavyCallLastRunAtMs = mutableMapOf<String, Long>()

    private fun shouldRunHeavyCall(
        key: String,
        tag: String,
        ignoreDebounce: Boolean = false
    ): Boolean {
        val now = System.currentTimeMillis()
        return synchronized(heavyCallDebounceLock) {
            if (ignoreDebounce) {
                heavyCallLastRunAtMs[key] = now
                return@synchronized true
            }

            val lastRunAt = heavyCallLastRunAtMs[key]
            if (lastRunAt != null) {
                val elapsed = now - lastRunAt
                if (elapsed < HEAVY_CALL_INTERVAL_MS) {
                    val remainingSeconds = (HEAVY_CALL_INTERVAL_MS - elapsed + 999) / 1000
                    Timber.tag(tag).d("Skipping heavy call; ${remainingSeconds}s left in debounce window")
                    return@synchronized false
                }
            }

            heavyCallLastRunAtMs[key] = now
            true
        }
    }
    
    /**
     * Global app user with automatic expiration checking.
     * When accessed, automatically checks if the user has expired (30 minutes)
     * and refreshes from server if needed, similar to other user objects.
     * Includes deduplication to prevent concurrent refresh requests.
     * 
     * For observing changes, use appUserState.collect {} instead.
     */
    var appUser: User
        get() {
            return _appUserState.value
        }
        set(value) {
            val oldBaseUrl = _appUserState.value.baseUrl
            val oldAvatar = _appUserState.value.avatar

            _isInsideAppUserSetter = true
            try {
                // Ensure the singleton instance is updated with all fields from value,
                // so that User.getInstance(mid) and appUser stay in sync.
                if (value !== getInstance(value.mid)) {
                    getInstance(value.mid).from(value)
                }
            } finally {
                _isInsideAppUserSetter = false
            }
            val instance = getInstance(value.mid)

            _appUserState.value = instance
            _appUserAvatar.value = instance.avatar  // Always emit avatar separately

            // Log if avatar changed (helps debug toolbar avatar issues)
            if (oldAvatar != instance.avatar) {
                Timber.tag("appUser").d("Avatar updated: $oldAvatar -> ${instance.avatar}")
            }

            // If baseUrl changed from null to a valid value, trigger tweet feed refresh
            if (oldBaseUrl == null && instance.baseUrl != null && !instance.isGuest()) {
                Timber.tag("appUser").d("BaseUrl became available for logged-in user, triggering tweet feed refresh")
                TweetApplication.applicationScope.launch {
                    try {
                        // Post notification to trigger feed refresh
                        TweetNotificationCenter.post(
                            TweetEvent.FeedResetRequested(FeedResetReason.BASEURL_AVAILABLE)
                        )
                        Timber.tag("appUser").d("Posted FeedResetRequested notification after baseUrl became available: ${instance.baseUrl}")
                    } catch (e: Exception) {
                        Timber.tag("appUser").e(e, "Error triggering tweet refresh after baseUrl became available")
                    }
                }
            }
        }

    // Reentrance guard: when the appUser setter calls from(User)/updateUserInstance,
    // those methods should NOT fire notifyAppUserChanged because the setter already
    // handles its own StateFlow updates and side effects.
    private var _isInsideAppUserSetter = false

    /**
     * Notify that the appUser singleton's fields have been mutated directly
     * (e.g., via User.updateUserInstance, User.from(Map), User.from(User)).
     * Updates StateFlows to trigger UI recomposition and fires side effects
     * (feed refresh when baseUrl becomes available).
     *
     * @param oldBaseUrl the baseUrl before mutation
     * @param oldAvatar  the avatar before mutation
     */
    internal fun notifyAppUserChanged(oldBaseUrl: String?, oldAvatar: MimeiId?) {
        if (_isInsideAppUserSetter) return  // Setter handles notifications itself
        val current = _appUserState.value

        // Always re-emit avatar so observers of appUserAvatar pick up changes
        _appUserAvatar.value = current.avatar

        if (oldAvatar != current.avatar) {
            Timber.tag("appUser").d("Avatar synced: $oldAvatar -> ${current.avatar}")
        }

        // Trigger feed refresh when baseUrl transitions from null → non-null
        if (oldBaseUrl == null && current.baseUrl != null && !current.isGuest()) {
            Timber.tag("appUser").d("BaseUrl became available via user instance update, triggering feed refresh")
            TweetApplication.applicationScope.launch {
                try {
                    TweetNotificationCenter.post(
                        TweetEvent.FeedResetRequested(FeedResetReason.BASEURL_AVAILABLE)
                    )
                } catch (e: Exception) {
                    Timber.tag("appUser").e(e, "Error triggering feed refresh after baseUrl sync")
                }
            }
        }
    }

    internal fun markAppUserInitializedAfterLogin() {
        if (!appUser.isGuest() && !appUser.baseUrl.isNullOrBlank()) {
            _isAppUserInitialized.value = true
        }
    }

    private lateinit var chatDatabase: ChatDatabase
    lateinit var dao: CachedTweetDao
    
    // Data class for tracking incomplete uploads
    data class IncompleteUpload(
        val workId: String,
        val tweetContent: String,
        val attachmentUris: List<String>,
        val isPrivate: Boolean,
        val timestamp: Long,
        val authorId: String? = null,
        val requestId: String? = null,
        val errorDismissed: Boolean = false,
        // Attachments already uploaded, by URI.
        val uploadedAttachments: Map<String, MimeiFileType> = emptyMap()
    )

    suspend fun init(context: Context, onLocalStateReady: (suspend () -> Unit)? = null) {
        // Store Application context to avoid memory leaks
        this.applicationContext = context.applicationContext as Application
        HproseClassManager.register(Tweet::class.java, "Tweet")
        HproseClassManager.register(User::class.java, "User")

        // Register network connectivity callback
        registerNetworkCallback()

        this.preferenceHelper = PreferenceHelper(context)
        chatDatabase = ChatDatabase.getInstance(context)
        val tweetCache = TweetCacheDatabase.getInstance(context)
        dao = tweetCache.tweetDao()

        // Initialize appUser with userId from preferences, or GUEST_ID if not available
        val storedUserId = preferenceHelper.getUserId()
        val initialUserId = if (storedUserId != TW_CONST.GUEST_ID) storedUserId else TW_CONST.GUEST_ID
        
        // STEP 1: Extract cached appUser FIRST, before any network operations
        if (initialUserId != TW_CONST.GUEST_ID) {
            val cachedUser = TweetCacheManager.getCachedUser(initialUserId)
            if (cachedUser != null) {
                // Print detailed cached user data
                Timber.tag("HproseInstance").d("=== CACHED USER DATA ===")
                Timber.tag("HproseInstance").d("  mid: ${cachedUser.mid}")
                Timber.tag("HproseInstance").d("  username: ${cachedUser.username}")
                Timber.tag("HproseInstance").d("  name: ${cachedUser.name}")
                Timber.tag("HproseInstance").d("  avatar: ${cachedUser.avatar}")
                Timber.tag("HproseInstance").d("  baseUrl: ${cachedUser.baseUrl}")
                Timber.tag("HproseInstance").d("  email: ${cachedUser.email}")
                Timber.tag("HproseInstance").d("  profile: ${cachedUser.profile}")
                Timber.tag("HproseInstance").d("  tweetCount: ${cachedUser.tweetCount}")
                Timber.tag("HproseInstance").d("  followingCount: ${cachedUser.followingCount}")
                Timber.tag("HproseInstance").d("  followersCount: ${cachedUser.followersCount}")
                Timber.tag("HproseInstance").d("  timestamp: ${cachedUser.timestamp}")
                Timber.tag("HproseInstance").d("========================")
                
                // Use cached data to populate appUser immediately
                User.updateUserInstance(cachedUser, true)
                appUser = getInstance(initialUserId)
                Timber.tag("HproseInstance").d("✅ Loaded cached appUser at startup: userId=${appUser.mid}, username=${appUser.username}, baseUrl=${appUser.baseUrl}")
            } else {
                // No cached data, create skeleton user
                appUser = getInstance(initialUserId)
                Timber.tag("HproseInstance").d("No cached user found, created skeleton appUser with mid: ${appUser.mid}")
            }
        } else {
            // Guest user
            appUser = getInstance(TW_CONST.GUEST_ID)
            appUser.followingList = getAlphaIds()
            Timber.tag("HproseInstance").d("Guest user initialized")
        }
        
        // Navigation only needs local identity and caches. A deep-link target resolves
        // its own route; do not hold it behind the app user's network bootstrap.
        onLocalStateReady?.invoke()

        // Network readiness remains separate for feed and account operations.
        try {
            initAppEntry()
        } catch (e: Exception) {
            Timber.tag("HproseInstance").e(e, "Error during network initialization, continuing with cached data")
            // Already have cached data loaded in STEP 1, just continue
            // Don't re-throw - allow app to continue in offline mode
            Timber.tag("HproseInstance").w("App initialized in offline mode with cached data")
        }
    }

    /**
     * App_Url is the network entrance of the App. Use it to initiate appId, and BASE_URL.
     * */
    /**
     * Return the entry IP. On foreground return, probe the saved IP before trying the app URLs.
     */
    internal suspend fun findEntryIP(checkCached: Boolean = false): String {
        val request = entryIPResolveMutex.withLock {
            entryIPResolveInFlight?.takeUnless { it.isCompleted }?.let {
                return@withLock it
            }

            val now = System.currentTimeMillis()
            val failure = entryResolveFailureCache
            val cache = entryResolveCache
            if (!checkCached && failure != null && now - failure.timestampMs <= entryResolveFailureBackoffMs) {
                throw IllegalStateException("Entry IP resolution is in failure backoff: ${failure.message}")
            }
            if (!checkCached && cache != null && now - cache.timestampMs <= entryResolveCacheTtlMs) {
                _appId = cache.appId
                return cache.ip
            }

            val savedEntry = cache.takeIf { checkCached }
            // Once revalidation starts, a failed probe must leave no usable entry cached.
            if (checkCached) entryResolveCache = null
            TweetApplication.applicationScope.async {
                try {
                    val resolvedIP = if (savedEntry != null &&
                        isServerHealthy(normalizeHealthCheckUrl(savedEntry.ip), useCache = false)
                    ) {
                        _appId = savedEntry.appId
                        savedEntry.ip
                    } else {
                        resolveEntryIPInternal()
                    }
                    entryIPResolveMutex.withLock {
                        entryResolveCache = EntryResolveCache(resolvedIP, appId, System.currentTimeMillis())
                        entryResolveFailureCache = null
                    }
                    resolvedIP
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    entryIPResolveMutex.withLock {
                        entryResolveFailureCache = EntryResolveFailureCache(
                            message = e.message ?: e.javaClass.simpleName,
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                    throw e
                }
            }.also { entryIPResolveInFlight = it }
        }
        return request.await()
    }

    private suspend fun resolveEntryIPInternal(): String {
        val urls = preferenceHelper.getAppUrls()
        Timber.tag("findEntryIP").d("Attempting to find entry IP with ${urls.size} URL(s): $urls")

        for (url in urls) {
            try {
                Timber.tag("findEntryIP").d("Trying URL: $url")
                /**
                 * retrieve window.Param from page source code of http://base_url
                 * window.setParam({
                 *         CurNode:0,
                 *         log: true,
                 *         ver:"last",
                 *         addrs: [[["183.159.17.7:8081", 3.080655111],["[240e:391:e00:169:1458:aa58:c381:5c85]:8081",
                 *                  3.9642842857833],["192.168.0.94:8081", 281478208946270]]],
                 *         aid: "",
                 *         remote:"::1",
                 *         mid:"d4lRyhABgqOnqY4bURSm_T-4FZ4"
                 * })]
                 * */
                val response: HttpResponse = initHttpClient.get(url)
                val pattern = Pattern.compile("window\\.setParam\\((\\{.*?\\})\\)", Pattern.DOTALL)
                val matcher = pattern.matcher(response.bodyAsText().trimIndent() as CharSequence)
                if (matcher.find()) {
                    matcher.group(1)?.let {
                        val paramMap = Gson().fromJson(it, Map::class.java) as Map<*, *>
                        // For debug builds, always use BuildConfig.APP_ID to ensure correct APP_ID
                        // For release builds, use the server's mid value
                        val serverMid = paramMap["mid"]?.toString()
                        
                        _appId = if (BuildConfig.DEBUG) {
                            // Debug builds: Always use BuildConfig.APP_ID
                            BuildConfig.APP_ID
                        } else {
                            // Release builds: Use server's mid value
                            serverMid ?: BuildConfig.APP_ID
                        }
                        Timber.tag("findEntryIP").d("Build type: ${if (BuildConfig.DEBUG) "DEBUG" else "RELEASE"}, Using APP_ID: $_appId")

                        /**
                         * The code above makes a call to base URL of the app, get a html page
                         * and tries to extract appId and host IP addresses from source code.
                         * For debug builds, APP_ID is always from BuildConfig to ensure debug/release separation.
                         *
                         * addrs is an ArrayList of ArrayList of node's IP address pairs.
                         * Each pair is an ArrayList of two elements. The first is the IP address,
                         * and the second is the time spent to get response from the IP.
                         *
                         * Race two public IPs per node, or two other IPs if that node
                         * has no public route. Keep additional public interfaces for
                         * failover if the initial race cannot reach any node.
                         * */
                        Timber.tag("findEntryIP").d("Successfully parsed paramMap: $paramMap")
                        val nodeList = paramMap["addrs"] as List<*>
                        val candidates = Gadget.entryIpCandidates(nodeList, addressesPerNode = 2)
                        val winner = tryIpAddresses(
                            candidates, "findEntryIP", batchSize = candidates.size, forceFresh = true
                        ) ?: tryIpAddresses(
                            Gadget.entryIpCandidates(nodeList).filterNot { it in candidates },
                            "findEntryIP fallback", forceFresh = true
                        )
                        if (winner != null) return winner
                    }
                } else {
                    Timber.tag("findEntryIP").w("No data found within window.setParam() for URL: $url")
                }
            } catch (e: Exception) {
                val isNetworkError = ErrorMessageUtils.isNetworkError(e)
                if (isNetworkError) {
                    Timber.tag("findEntryIP").w(e, "Network error connecting to URL: $url (will try next URL if available)")
                } else {
                    Timber.tag("findEntryIP").e(e, "Failed to find entry IP from URL: $url")
                }
            }
        }

        // If we reach here, all URLs failed
        val errorMsg = "Failed to find entry IP. Tried ${urls.size} URL(s): ${urls.joinToString(", ")}"
        Timber.tag("findEntryIP").e(errorMsg)
        throw IllegalStateException(errorMsg)
    }

    private suspend fun initAppEntry() {
        if (!isOnline.value) {
            Timber.tag("initAppEntry").d("Offline: skipping network bootstrap, marking app as initialized with cached data")
            _isAppUserInitialized.value = true
            return
        }
        val userId = preferenceHelper.getUserId()
        Timber.tag("initAppEntry").d("Retrieved userId from preferences: $userId")

        if (userId != TW_CONST.GUEST_ID) {
            /**
             * If there is a valid userId in preference, this is a login user.
             * Initiate current account.
             *
             * OPTIMIZATION: Try cached baseUrl first before resolving new IP.
             * Only call findEntryIP() if cached baseUrl fails.
             * */
            Timber.tag("initAppEntry")
                .d("Initializing app for userId: $userId")

            // appUser was already loaded from cache in initialization step
            val hasCachedData = !appUser.username.isNullOrBlank()
            val hasCachedBaseUrl = !appUser.baseUrl.isNullOrBlank()

            if (hasCachedBaseUrl) {
                // Validate the account route before marking network initialization ready.
                // Navigation can already load an independent deep-link target.
                Timber.tag("initAppEntry").d("Health-checking cached baseUrl: ${appUser.baseUrl}")
                val cachedHealthy = withContext(Dispatchers.IO) {
                    isServerHealthy(appUser.baseUrl!!)
                }
                if (cachedHealthy) {
                    Timber.tag("initAppEntry").d("✅ Cached baseUrl is healthy")
                } else {
                    Timber.tag("initAppEntry").w("Cached baseUrl unhealthy, resolving fresh IP...")
                    invalidateIPCache(appUser.baseUrl)
                    try {
                        val providerIP = withContext(Dispatchers.IO) { getProviderIP(userId) }
                        if (providerIP != null) {
                            appUser.baseUrl = if (providerIP.startsWith("http://")) providerIP else "http://$providerIP"
                        } else {
                            val entryIP = findEntryIP()
                            appUser.baseUrl = "http://$entryIP"
                        }
                    } catch (_: Exception) {
                        val entryIP = findEntryIP()
                        appUser.baseUrl = "http://$entryIP"
                    }
                    appUser.clearHproseService()
                    User.updateUserInstance(appUser, true)
                    Timber.tag("initAppEntry").d("✅ Updated baseUrl to: ${appUser.baseUrl}")
                }
            } else {
                // No cached baseUrl, resolve new IP immediately
                val entryIP = findEntryIP()
                appUser.baseUrl = "http://$entryIP"
                Timber.tag("initAppEntry").d("No cached baseUrl, resolved new IP: ${appUser.baseUrl}")
                User.updateUserInstance(appUser, true)
            }

            // Account-dependent requests can proceed once its route is verified.
            if (hasCachedData) {
                _isAppUserInitialized.value = true
                Timber.tag("initAppEntry").d("BaseUrl ready with cached account data")
            }

            // Fetch fresh user data from network
            Timber.tag("initAppEntry").d("Fetching user data from network...")

            var refreshedUser: User? = null
            val maxFetchAttempts = 3

            try {
                for (attempt in 1..maxFetchAttempts) {
                    Timber.tag("initAppEntry").d("User fetch attempt $attempt/$maxFetchAttempts for userId: $userId")

                    refreshedUser = withContext(Dispatchers.IO) {
                        withTimeoutOrNull(20_000.milliseconds) {
                            val baseUrlParam = if (attempt == 1) {
                                appUser.baseUrl ?: ""
                            } else {
                                ""  // Force IP re-resolution on retry
                            }
                            fetchUser(userId, baseUrl = baseUrlParam, forceRefresh = true)
                        }
                    }

                    if (refreshedUser != null && !refreshedUser.baseUrl.isNullOrBlank()) {
                        Timber.tag("initAppEntry").d("✅ User fetch successful on attempt $attempt")
                        break
                    }

                    // If failed and not last attempt, wait before retrying
                    if (attempt < maxFetchAttempts) {
                        val delayMs = 2000L * attempt  // 2s, 4s, 6s
                        Timber.tag("initAppEntry").w("User fetch failed on attempt $attempt, retrying after ${delayMs}ms...")
                        delay(delayMs.milliseconds)
                    } else {
                        Timber.tag("initAppEntry").e("❌ User fetch failed after $maxFetchAttempts attempts")
                    }
                }
                
                if (refreshedUser != null && !refreshedUser.baseUrl.isNullOrBlank()) {
                    // Update on Main dispatcher to ensure UI recomposition happens immediately
                    withContext(Dispatchers.Main) {
                        // Update singleton first, THEN set appUser to the singleton instance
                        User.updateUserInstance(refreshedUser, true)
                        appUser = getInstance(refreshedUser.mid)
                        
                        // Mark appUser as fully initialized (not just entry IP)
                        _isAppUserInitialized.value = true
                        
                        Timber.tag("initAppEntry")
                            .d("✅ User fetch successful - baseUrl: ${appUser.baseUrl}, avatar: ${appUser.avatar}, initialized: true")
                    }
                    
                } else {
                    // All retry attempts failed - ensure we have a usable baseUrl
                    if (appUser.baseUrl.isNullOrBlank()) {
                        val entryIP = findEntryIP()
                        appUser.baseUrl = "http://$entryIP"
                        Timber.tag("initAppEntry")
                            .w("All user fetch attempts failed, resolved fallback baseUrl: ${appUser.baseUrl}")
                    } else {
                        Timber.tag("initAppEntry")
                            .w("All user fetch attempts failed, continuing with existing baseUrl: ${appUser.baseUrl}")
                    }

                }
            } catch (e: Exception) {
                Timber.tag("initAppEntry").e(e, "Error during user fetch retry loop: ${e.message}")
                // Resolve new IP if needed
                if (appUser.baseUrl.isNullOrBlank()) {
                    val entryIP = findEntryIP()
                    appUser.baseUrl = "http://$entryIP"
                    Timber.tag("initAppEntry").w("Exception recovery: resolved new IP ${appUser.baseUrl}")
                }
            }
            
            Timber.tag("initAppEntry")
                .d("User initialized with cached data. $appId, appUser.baseUrl: ${appUser.baseUrl}")
        } else {
            val guestUser = appUser
            val alphaIds = getAlphaIds()
            guestUser.followingList = alphaIds
            // Ensure baseUrl is set so hproseService is non-null for login (getUserId) calls
            if (guestUser.baseUrl.isNullOrBlank()) {
                val entryIP = findEntryIP()
                if (preferenceHelper.getUserId() != TW_CONST.GUEST_ID || !appUser.isGuest()) {
                    Timber.tag("initAppEntry").d("Guest bootstrap finished after login; skipping stale guest state update")
                    return
                }
                guestUser.baseUrl = "http://$entryIP"
                Timber.tag("initAppEntry").d("🔍 Guest user: resolved entry IP for baseUrl: ${guestUser.baseUrl}")
            }
            if (preferenceHelper.getUserId() != TW_CONST.GUEST_ID || !appUser.isGuest()) {
                Timber.tag("initAppEntry").d("Guest bootstrap superseded by login; skipping guest cache/update")
                return
            }
            TweetCacheManager.saveUser(guestUser)
            Timber.tag("initAppEntry").d("🔍 Guest user initialized. appId: $appId")
            Timber.tag("initAppEntry").d("🔍 Guest user alphaIds: $alphaIds")
            Timber.tag("initAppEntry").d("🔍 Guest user baseUrl: ${guestUser.baseUrl}")
            Timber.tag("initAppEntry").d("🔍 Guest user mid: ${guestUser.mid}")
            _isAppUserInitialized.value = true
        }
        // once a workable URL is found, return successfully
        Timber.tag("initAppEntry").d("✅ Successfully initialized app entry (UI ready)")
    }

    /**
     * List of system users to be followed by default
     * */
    fun getAlphaIds(): List<MimeiId> {
        return BuildConfig.ALPHA_ID.split(",").map { it.trim() }
    }

    /** Send through the sender's root, which delivers the recipient's copy. */
    suspend fun sendMessage(receiptId: MimeiId, msg: ChatMessage): Pair<Boolean, String?> {
        if (!isOnline.value) {
            Timber.tag("sendMessage").d("Offline: skipping")
            throw Exception("No network connection")
        }
        return sendToSenderNodeWithRetry(receiptId, msg)
    }

    /**
     * Helper function to send message_outgoing to sender's own node with retry and baseUrl refresh
     */
    private suspend fun sendToSenderNodeWithRetry(
        receiptId: MimeiId,
        msg: ChatMessage,
        maxRetries: Int = 2
    ): Pair<Boolean, String?> {
        var lastError: String? = null
        var lastFailureWasTimeout = false
        
        for (attempt in 0..maxRetries) {
            val forceRefresh = attempt > 0
            if (forceRefresh && lastFailureWasTimeout) {
                Timber.tag("sendMessage").d("🔄 Retry attempt $attempt: previous sender-node send timed out; keeping current baseUrl")
            } else if (forceRefresh) {
                Timber.tag("sendMessage").d("🔄 Retry attempt $attempt: Refreshing sender's baseUrl")
            }
            
            // Refresh appUser's baseUrl if needed
            if (forceRefresh && !lastFailureWasTimeout) {
                val refreshedUser = fetchUser(appUser.mid, baseUrl = "", forceRefresh = true)
                if (refreshedUser != null && refreshedUser.baseUrl != appUser.baseUrl) {
                    appUser.baseUrl = refreshedUser.baseUrl
                    Timber.tag("sendMessage").d("✅ Updated sender's baseUrl to: ${refreshedUser.baseUrl}")
                }
            }
            
            val entry = "message_outgoing"
            // message_outgoing now writes both halves on a delegating backend —
            // the sender's copy, then the recipient's through a cross-node peer
            // call — so the window must cover two writes, not one.
            val params = mapOf<String, Any?>(
                "aid" to appId,
                "ver" to "last",
                "version" to "v2",
                "entry" to entry,
                "userid" to appUser.mid,
                "receiptid" to receiptId,
                "msg" to Json.encodeToString(msg),
                "hostid" to (appUser.hostIds?.first() ?: "")
            )

            val senderClient = messagingClient(appUser, forceResolve = forceRefresh && !lastFailureWasTimeout, timeoutMillis = 30_000)
            if (senderClient == null) {
                val errorMsg = "Failed to create client for sender node"
                Timber.tag("sendMessage").e("❌ $errorMsg - writableUrl: ${appUser.writableUrl}")
                if (attempt < maxRetries) {
                    delay(((attempt + 1) * 1000L).milliseconds)
                    continue
                }
                return Pair(false, errorMsg)
            }

            Timber.tag("sendMessage").d("📤 Sending to sender node (attempt ${attempt + 1}/${maxRetries + 1}) - writableUrl: ${appUser.writableUrl}")

            try {
                val senderUrl = appUser.writableUrl ?: appUser.resolveWritableUrl()
                    ?: throw IllegalStateException("Sender node could not be resolved")
                val response = runWithSession<Any>(senderUrl, senderClient, entry, params)

                // Handle different response types
                val isSuccess = when (response) {
                    is Boolean -> response
                    is Map<*, *> -> {
                        val responseMap = response as? Map<String, Any>
                        val success = responseMap?.get("success") as? Boolean
                        if (success == false) {
                            lastError = responseMap["error"] as? String ?: "Unknown error"
                        }
                        success ?: false
                    }
                    else -> false
                }
                
                if (isSuccess) {
                    Timber.tag("sendMessage").d("✅ Successfully sent to sender node (attempt ${attempt + 1})")
                    return Pair(true, null)
                } else {
                    lastError = lastError ?: applicationContext.getString(R.string.error_send_outgoing_message)
                    Timber.tag("sendMessage").e("❌ Failed to send to sender node (attempt ${attempt + 1}/${maxRetries + 1}): ${lastError.takeIf { it != applicationContext.getString(R.string.error_send_outgoing_message) } ?: "Failed to send outgoing message"}")
                    
                    if (attempt < maxRetries) {
                        val delay = (attempt + 1) * 2000L // 2, 4 seconds
                        Timber.tag("sendMessage").d("⏳ Waiting ${delay / 1000} seconds before retry...")
                        delay(delay.milliseconds)
                        continue
                    }
                }
            } catch (e: Exception) {
                lastFailureWasTimeout = e.hasTimeoutCause()
                lastError = e.message ?: applicationContext.getString(R.string.error_network)
                Timber.tag("sendMessage").e("❌ Error sending to sender node (attempt ${attempt + 1}/${maxRetries + 1}): ${e.message ?: "Network error"}")
                
                if (attempt < maxRetries) {
                    delay(((attempt + 1) * 2000L).milliseconds)
                    continue
                }
            }
        }
        
        // All retries exhausted
        val finalError = lastError ?: "Failed to send message to sender node after ${maxRetries + 1} attempts"
        Timber.tag("sendMessage").e("❌ All retry attempts exhausted for sender node: $finalError")
        return Pair(false, finalError)
    }
    
    // get the recent unread message from a sender.
    // Matches iOS implementation which unwraps v2 response and filters out outgoing messages.
    suspend fun fetchMessages(senderId: MimeiId): List<ChatMessage>? {
        if (!isOnline.value) {
            Timber.tag("fetchMessages").d("Offline: skipping")
            return null
        }
        val entry = "message_fetch"
        val params = mutableMapOf<String, Any?>(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "userid" to appUser.mid,
            "senderid" to senderId
        )

        return try {
            // Get raw response and unwrap v2 format (matching iOS implementation)
            // message_fetch marks the conversation read, so it writes and belongs on
            // the root node that holds the message store. runWrite attaches the
            // caller's session — the entry is owner-checked.
            val rawResponse = runWrite<Any>(appUser, "fetchMessages", entry, params)
            Timber.tag("fetchMessages").d("Raw response type: ${rawResponse?.javaClass?.simpleName}, value: $rawResponse")

            // Handle v2 response format: {success: true, data: [...]} or {success: false, error: ...} or direct array
            val messageArray = when (rawResponse) {
                is Map<*, *> -> {
                    val responseMap = rawResponse as? Map<String, Any>
                    val success = responseMap?.get("success") as? Boolean
                    if (success == true) {
                        // Extract data field which should be a List
                        when (val data = responseMap["data"]) {
                            is List<*> -> data.filterIsInstance<Map<String, Any>>()
                            else -> {
                                Timber.tag("fetchMessages").w("Unexpected data type: ${data?.javaClass?.simpleName}")
                                emptyList()
                            }
                        }
                    } else {
                        // Error response
                        val errorMessage = responseMap?.get("error") as? String
                            ?: responseMap?.get("message") as? String
                            ?: "Unknown error"
                        Timber.tag("fetchMessages").e("Server returned error: $errorMessage")
                        return null
                    }
                }
                is List<*> -> {
                    // Legacy format: direct array
                    rawResponse.filterIsInstance<Map<String, Any>>()
                }
                else -> {
                    Timber.tag("fetchMessages").w("Unexpected response type: ${rawResponse?.javaClass?.simpleName}")
                    emptyList()
                }
            }

            Timber.tag("fetchMessages").d("Received ${messageArray.size} messages from server (before filtering)")
            
            val gson = GsonBuilder()
                .registerTypeAdapter(ChatMessage::class.java, ChatMessageDeserializer())
                .create()

            val allMessages = messageArray.mapNotNull { messageData ->
                try {
                    gson.fromJson(gson.toJson(messageData), ChatMessage::class.java)
                } catch (e: Exception) {
                    Timber.tag("fetchMessages").e(e, "Error decoding message")
                    null
                }
            }

            // Filter to only return incoming messages (sent by others to current user)
            // Filter out messages sent by the current user (matching iOS implementation)
            val incomingMessages = allMessages.filter { message ->
                val isIncoming = message.authorId != appUser.mid
                if (!isIncoming) {
                    Timber.tag("fetchMessages").d("Filtered out outgoing message from ${message.authorId}")
                } else {
                    Timber.tag("fetchMessages").d("Incoming message from ${message.authorId} to ${message.receiptId}")
                }
                isIncoming
            }

            Timber.tag("fetchMessages").d("Returning ${incomingMessages.size} incoming messages (after filtering)")
            return incomingMessages
        } catch (e: Exception) {
            Timber.tag("fetchMessages").e(e, "Error in fetchMessages")
            null
        }
    }

    /**
     * Get a list of unread incoming messages. Only check, do not fetch them.
     * Matches iOS implementation which unwraps v2 response and filters out outgoing messages.
     * */
    suspend fun checkNewMessages(): List<ChatMessage>? {
        if (appUser.isGuest()) return null
        if (!isOnline.value) {
            Timber.tag("checkNewMessages").d("Offline: skipping message check")
            return null
        }
        val entry = "message_check"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "userid" to appUser.mid
        )
        return try {
            // Get raw response and unwrap v2 format (matching iOS implementation)
            // Reads the store message_fetch writes on the root node. Checking through
            // the read route would count unread messages on a replica that never
            // receives them. Only the owner may see them, so it carries the session.
            val rawResponse = messagingClient(appUser, forceResolve = false)?.let { client ->
                appUser.writableUrl?.let { nodeUrl -> runWithSession<Any>(nodeUrl, client, entry, params) }
            }
            Timber.tag("checkNewMessages").d("Raw response type: ${rawResponse?.javaClass?.simpleName}, value: $rawResponse")

            // Handle v2 response format: {success: true, data: [...]} or direct array
            val response = when (rawResponse) {
                is Map<*, *> -> {
                    val responseMap = rawResponse as? Map<String, Any>
                    val success = responseMap?.get("success") as? Boolean
                    if (success == true) {
                        // Extract data field which should be a List
                        when (val data = responseMap["data"]) {
                            is List<*> -> data.filterIsInstance<Map<String, Any>>()
                            else -> {
                                Timber.tag("checkNewMessages").w("Unexpected data type: ${data?.javaClass?.simpleName}")
                                emptyList()
                            }
                        }
                    } else {
                        // Error response
                        val message = responseMap?.get("message") as? String
                        Timber.tag("checkNewMessages").w("API returned error: $message")
                        emptyList()
                    }
                }
                is List<*> -> {
                    // Legacy format: direct array
                    rawResponse.filterIsInstance<Map<String, Any>>()
                }
                else -> {
                    Timber.tag("checkNewMessages").w("Unexpected response type: ${rawResponse?.javaClass?.simpleName}")
                    emptyList()
                }
            }
            
            Timber.tag("checkNewMessages").d("Extracted ${response.size} messages from response")
            Timber.tag("checkNewMessages").d("Received ${response.size} messages from server (before filtering)")
            
            val gson = GsonBuilder()
                .registerTypeAdapter(ChatMessage::class.java, ChatMessageDeserializer())
                .create()

            val allMessages = response.mapNotNull { messageData ->
                try {
                    gson.fromJson(gson.toJson(messageData), ChatMessage::class.java)
                } catch (e: Exception) {
                    Timber.tag("checkNewMessages").e(e, "Error decoding message")
                    null
                }
            }

            // Filter to only return incoming messages (sent by others to current user)
            // Filter out messages sent by the current user (matching iOS implementation)
            val incomingMessages = allMessages.filter { message ->
                val isIncoming = message.authorId != appUser.mid
                if (!isIncoming) {
                    Timber.tag("checkNewMessages").d("Filtered out outgoing message from ${message.authorId}")
                } else {
                    Timber.tag("checkNewMessages").d("Incoming message from ${message.authorId} to ${message.receiptId}")
                }
                isIncoming
            }

            Timber.tag("checkNewMessages").d("Returning ${incomingMessages.size} incoming messages (after filtering)")

            return incomingMessages
        } catch (e: Exception) {
            Timber.tag("checkNewMessages").e(e, "Error in checkNewMessages")
            null
        }
    }

    /**
     * Newest stored message of every conversation the account has on its root
     * node, sent or received, newest conversation first. Marks nothing read.
     */
    suspend fun fetchChatConversations(): List<ChatMessage> =
        decodeChatMessages(invokeOwnMessageStore("message_conversations", emptyMap()))

    /**
     * One page of a conversation from the account's root node, both directions,
     * newest first. Page 0 holds the newest [pageSize] messages; with [before]
     * (milliseconds), the newest ones stored before that time. Read-only.
     */
    suspend fun fetchChatHistory(
        otherId: MimeiId,
        page: Int,
        pageSize: Int,
        before: Long? = null
    ): List<ChatMessage> {
        val params = mutableMapOf<String, Any?>("otherid" to otherId, "pn" to page, "ps" to pageSize)
        if (before != null) params["before"] = before
        return decodeChatMessages(invokeOwnMessageStore("message_history", params))
    }

    /** Deletes this account's copy of one conversation on its root node. The correspondent keeps theirs. */
    suspend fun deleteChatConversation(otherId: MimeiId) {
        invokeOwnMessageStore("message_delete", mapOf("otherid" to otherId))
    }

    /**
     * The message store lives on the account's root node, so these entries go to
     * the writable route with the owner session, as message_fetch does. Throws on
     * a failed request or a server error, so callers can tell the user.
     */
    private suspend fun invokeOwnMessageStore(entry: String, extra: Map<String, Any?>): Any? {
        if (!isOnline.value) throw java.io.IOException(applicationContext.getString(R.string.error_network))
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "userid" to appUser.mid
        ) + extra
        val reply = runWrite<Any>(appUser, entry, entry, params, timeoutMillis = 15_000)
        val replyMap = reply as? Map<*, *>
            ?: throw IllegalStateException("$entry: unexpected reply ${reply?.javaClass?.simpleName}")
        if (replyMap["success"] != true) {
            val error = replyMap["error"] as? String ?: replyMap["message"] as? String
            throw IllegalStateException(error ?: "$entry failed")
        }
        return replyMap["data"]
    }

    private fun decodeChatMessages(data: Any?): List<ChatMessage> {
        val gson = GsonBuilder()
            .registerTypeAdapter(ChatMessage::class.java, ChatMessageDeserializer())
            .create()
        return (data as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { messageData ->
            try {
                gson.fromJson(gson.toJson(messageData), ChatMessage::class.java)
            } catch (e: Exception) {
                Timber.tag("decodeChatMessages").e(e, "Error decoding message")
                null
            }
        }
    }

    suspend fun checkUpgrade(): Map<String, String>? {
        if (!isOnline.value) {
            Timber.tag("checkUpgrade").d("Offline: skipping")
            return null
        }
        val entry = "check_upgrade"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry
        )
        return try {
            val rawResponse =
                appUser.hproseService?.runMApp<Map<String, Any>>(entry, params)
            val response = unwrapV2Response<Map<String, Any>>(rawResponse)
            response?.mapValues { it.value.toString() }
        } catch (e: Exception) {
            Timber.tag("checkUpgrade").e(e)
            null
        }
    }

    suspend fun getUserId(username: String): MimeiId? {
        if (!isOnline.value) {
            Timber.tag("getUserId").d("Offline: skipping")
            return null
        }
        val entry = "get_userid"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "username" to username,
            "v4only" to v4Only.toString()
        )
        Timber.tag("getUserId").d("🔍 v4Only global = $v4Only, sending v4only = $v4Only")
        return try {
            val rawResponse = appUser.hproseService?.runMApp<Any>(entry, params)
            unwrapV2Response<String>(rawResponse)
        } catch (e: Exception) {
            Timber.tag("GetUserId").e(e)
            null
        }
    }

    /**
     * @return a pair. The first is User object, the second is error message.
     * There are two steps for a guest user to login. First, find UserID given username.
     * Second, find the node which has this user's data, and logon to that node.
     * Finally update the baseUrl of the current user with the new ip of the user's node.
     * Includes retry logic with exponential backoff for network-related failures.
     * */
    suspend fun login(
        username: String,
        password: String,
        context: Context,
        maxRetries: Int = 3
    ): Pair<User?, String?> {
        if (!isOnline.value) {
            Timber.tag("login").d("Offline: skipping")
            return Pair(null, "No network connection")
        }
        var lastError: String? = null
        
        repeat(maxRetries) { attempt ->
            try {
                // Get user ID - retry if this fails
                val userId = getUserId(username)
                if (userId == null) {
                    lastError = context.getString(R.string.login_getuserid_fail)
                    Timber.tag("Login").w("getUserId failed for username: $username (attempt ${attempt + 1}/$maxRetries) - Failed to get user ID")
                    if (attempt == maxRetries - 1) {
                        // Last attempt failed
                        return Pair(null, lastError)
                    }
                    // Wait before retry
                    if (attempt < maxRetries - 1) {
                        val delayMs = minOf(5000L, 1000L * (1 shl attempt))
                        Timber.tag("Login").d("Retrying login after getUserId failure in ${delayMs}ms (attempt ${attempt + 2}/$maxRetries)")
                        delay(delayMs.milliseconds)
                    }
                    return@repeat // Continue to next attempt
                }
                
                // Fetch user - retry if this fails  
                val user = fetchUser(userId, "", maxRetries = 1)
                if (user == null) {
                    lastError = context.getString(R.string.login_getuser_fail)
                    Timber.tag("Login").w("fetchUser failed for userId: $userId (attempt ${attempt + 1}/$maxRetries) - Failed to fetch user")
                    if (attempt == maxRetries - 1) {
                        // Last attempt failed
                        return Pair(null, lastError)
                    }
                    // Wait before retry
                    if (attempt < maxRetries - 1) {
                        val delayMs = minOf(5000L, 1000L * (1 shl attempt))
                        Timber.tag("Login").d("Retrying login after fetchUser failure in ${delayMs}ms (attempt ${attempt + 2}/$maxRetries)")
                        delay(delayMs.milliseconds)
                    }
                    return@repeat // Continue to next attempt
                }
                
                val entry = "login"
                val loginParams = mapOf(
                    "aid" to appId,
                    "ver" to "last",
                    "version" to "v2",
                    "username" to username,
                    "password" to password
                )
                val rootUrl = user.resolveWritableUrl()
                val sessionCapabilities = rootUrl?.let { url ->
                    try {
                        storageCapabilities(url, loginParams)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag("Login").w(e, "Could not check login capabilities on the root")
                        null
                    }
                }
                val rootClient = if (rootUrl != null && sessionCapabilities?.userSessions == true) {
                    HproseClientPool.getWritableClient(rootUrl)
                } else null
                val guest = rootClient?.let { UserSession.guestLogin(it, userId, username, password) }
                // A Leither session can only be resolved by the root that issued it.
                val rawResponse = if (guest != null) {
                    rootClient.runMApp<Map<String, Any>>(entry, loginParams + ("usersid" to guest.sid))
                } else {
                    runStorageRead<Map<String, Any>>(user, entry, loginParams)
                }
                val response = unwrapV2Response<Map<String, Any>>(rawResponse)

                // Handle v2 response format: {success: true, data: {user: ..., status: "success"}} or {success: false, message: "..."}
                if (response != null) {
                    val status = response["status"] as? String
                    if (status == "success") {
                        // Update user from response if available
                        val userData = response["user"] as? Map<String, Any>
                        if (userData != null) {
                            user.from(userData)
                        }
                        // A verified legacy password lets the root bind the existing account.
                        if (rootClient != null && rootUrl != null) {
                            val boundGuest = guest ?: try {
                                // A replica may have answered above. Only the root knows
                                // whether the account is already bound to a Leither user.
                                val rootAccount = unwrapV2Response<Map<String, Any>>(
                                    rootClient.runMApp<Map<String, Any>>(entry, loginParams)
                                )?.get("user") as? Map<*, *>
                                if (rootAccount == null || rootAccount["authUid"] != null) null
                                else UserSession.guestRegister(rootClient, userId, username, password)?.takeIf { newGuest ->
                                    val bound = rootClient.runMApp<Map<String, Any>>(
                                        entry, loginParams + ("usersid" to newGuest.sid)
                                    )
                                    unwrapV2Response<Map<String, Any>>(bound)?.get("status") == "success"
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Timber.tag("Login").w(e, "Could not bind the legacy account on its root")
                                null
                            }
                            if (boundGuest != null) {
                                UserSession.storeCredential(applicationContext, userId, boundGuest.name, password)
                                UserSession.rememberSession(userId, rootUrl, boundGuest.sid)
                            }
                        }
                        Timber.tag("Login").d("Login successful for user: ${user.username}")
                        return Pair(user, null)
                    } else {
                        val errorMsg = response["reason"] as? String ?: response["message"] as? String ?: applicationContext.getString(R.string.error_unknown_occurred)
                        lastError = errorMsg
                        // Don't retry for authentication failures (wrong password, etc.)
                        if (errorMsg.contains("password", ignoreCase = true) || 
                            errorMsg.contains("username", ignoreCase = true) ||
                            errorMsg.contains("invalid", ignoreCase = true)) {
                            return Pair(null, errorMsg)
                        }
                        // For other failures, log and continue to retry
                        Timber.tag("Login").w("Login failed with error: $errorMsg (attempt ${attempt + 1}/$maxRetries)")
                    }
                } else {
                    // Response was null or unwrapV2Response returned null (error case)
                    lastError = context.getString(R.string.login_error)
                    Timber.tag("Login").w("Login response was null (attempt ${attempt + 1}/$maxRetries)")
                }
                
                // If this is the last attempt, return failure
                if (attempt == maxRetries - 1) {
                    return Pair(null, lastError)
                }
                
                // Wait before retrying
                val delayMs = minOf(5000L, 1000L * (1 shl attempt)) // Exponential backoff: 1s, 2s, 4s
                Timber.tag("Login").d("Retrying login in ${delayMs}ms (attempt ${attempt + 2}/$maxRetries)")
                delay(delayMs.milliseconds)
            } catch (e: Exception) {
                lastError = ErrorMessageUtils.getNetworkErrorMessage(context, e)
                Timber.tag("Login").e(e, "Login attempt ${attempt + 1}/$maxRetries failed with exception")
                
                // Check if it's a network-related error that should be retried
                val isNetworkError = ErrorMessageUtils.isNetworkError(e)
                
                if (!isNetworkError) {
                    // Don't retry for non-network errors
                    Timber.tag("Login").w("Non-network error detected, not retrying")
                    return Pair(null, lastError)
                }
                
                // If this is the last attempt, return failure
                if (attempt == maxRetries - 1) {
                    return Pair(null, lastError)
                }
                
                // Wait before retrying
                val delayMs = minOf(5000L, 1000L * (1 shl attempt)) // Exponential backoff: 1s, 2s, 4s
                Timber.tag("Login").d("Network error detected, retrying login in ${delayMs}ms (attempt ${attempt + 2}/$maxRetries)")
                delay(delayMs.milliseconds)
            }
        }
        
        // All retries failed
        return Pair(null, lastError ?: context.getString(R.string.login_error))
    }

    /**
     * @param nodeId
     * Find IP addresses of given node and return the best one.
     * Uses the same algorithm as get_provider_ips to test and select the best IP.
     * 
     * Fallback Strategy (mirrors getProviderIP):
     * 1. Check NodePool for cached healthy IP
     * 2. Try lookup using appUser's client
     * 3. If no healthy IPs found AND appUser unhealthy -> try via entry IP
     * 4. Update NodePool with successful result
     *
     * @param usePool whether NodePool may serve and record this resolution. The pool
     * caches read-access nodes only, so write-route resolution passes false: steps 1
     * and 4 are skipped entirely, no pooled entry is reused and none is written back.
     * Mutations are rare next to reads, so resolving hostIds[0] fresh costs nothing.
     * @param forceDiscovery bypass NodePool and consult current node discovery. A forced
     * user refresh uses this because reachability does not prove an address is still the
     * node's currently advertised route.
     * */
    suspend fun getHostIP(
        nodeId: MimeiId,
        v4Only: String = HproseInstance.v4Only.toString(),
        forceHealthCheck: Boolean = false,
        forceDiscovery: Boolean = false,
        excludedIP: String? = null,
        usePool: Boolean = true
    ): String? {
        if (!isOnline.value) {
            Timber.tag("getHostIP").d("Offline: skipping")
            return null
        }

        // Step 1: Check NodePool for known IPs and verify health
        val poolIP = if (usePool && !forceDiscovery) NodePool.getIPFromNodeId(nodeId) else null
        val excludedKey = excludedIP?.let(::normalizeIPHealthCacheKey)
        if (poolIP != null && normalizeIPHealthCacheKey(poolIP) != excludedKey) {
            // Verify the cached IP is still healthy before returning
            val fullUrl = "http://$poolIP"
            
            if (isServerHealthy(fullUrl, useCache = !forceHealthCheck)) {
                // Still healthy - use it!
                Timber.tag("getHostIP").d("✓ Found healthy node $nodeId in NodePool: $poolIP")
                return poolIP
            } else {
                // No longer healthy - remove from cache and continue to fresh lookup
                Timber.tag("getHostIP").w("NodePool IP $poolIP for node $nodeId is no longer healthy, removing from cache")
                NodePool.removeNode(nodeId)
                // Fall through to Step 2
            }
        } else if (poolIP != null) {
            Timber.tag("getHostIP").d(
                "Skipping pooled IP $poolIP for node $nodeId during alternate-route lookup"
            )
        }

        // usePool is part of the key so a write-route lookup never joins (or is joined
        // by) a read-route lookup that would record the result in NodePool.
        val requestKey = "$nodeId|$v4Only|$forceHealthCheck|$forceDiscovery|${excludedKey.orEmpty()}|$usePool"
        val request = hostIPRequestsMutex.withLock {
            hostIPRequests[requestKey]?.takeIf { it.isActive } ?: run {
                val newRequest = TweetApplication.applicationScope.async(Dispatchers.IO) {
                    resolveHostIPAfterPoolMiss(nodeId, v4Only, excludedIP, usePool)
                }
                newRequest.invokeOnCompletion {
                    TweetApplication.applicationScope.launch {
                        hostIPRequestsMutex.withLock {
                            if (hostIPRequests[requestKey] === newRequest) {
                                hostIPRequests -= requestKey
                            }
                        }
                    }
                }
                hostIPRequests[requestKey] = newRequest
                newRequest
            }
        }

        return request.await()
    }

    private suspend fun resolveHostIPAfterPoolMiss(
        nodeId: MimeiId,
        v4Only: String,
        excludedIP: String?,
        usePool: Boolean = true
    ): String? {
        // Step 2: Try lookup using appUser's client
        try {
            val lookupClient = if (!usePool) {
                // Match ordinary reads, including a root adopted after a successful write.
                val discoveryUrl = UserRoutes.readRoute(appUser.mid) ?: appUser.baseUrl
                discoveryUrl?.let { HproseClientPool.getRegularClient(it, MIGRATION_TIMEOUT_MS) }
            } else appUser.hproseService
            val hostIP = _getHostIP(nodeId, v4Only, lookupClient, excludedIP)
            if (hostIP != null) {
                // Successfully resolved healthy IP
                if (usePool) {
                    NodePool.updateNodeIP(nodeId, hostIP)
                    Timber.tag("getHostIP").d("✓ Resolved IP for node $nodeId via appUser: $hostIP, updated NodePool")
                } else {
                    Timber.tag("getHostIP").d("✓ Resolved IP for node $nodeId via appUser: $hostIP (write route, NodePool untouched)")
                }
                return hostIP
            }
            // null means: server responded but no healthy IPs found
            // Continue to fallback logic
        } catch (e: Exception) {
            // Network error occurred
            Timber.tag("getHostIP").w(e, "Network error in _getHostIP for node $nodeId via appUser")
            // Continue to fallback logic instead of giving up
        }
        
        // Write discovery has one route. No entry-node substitution after failure.
        if (!usePool) return null

        // Step 3: No healthy IPs found - check if it's because appUser is unhealthy
        val appUserBaseUrl = appUser.baseUrl
        if (appUserBaseUrl.isNullOrBlank()) {
            Timber.tag("getHostIP").w("Cannot retry for node $nodeId - appUser.baseUrl is null")
            return null
        }
        
        if (!isServerHealthy(appUserBaseUrl)) {
            // AppUser is UNHEALTHY - this could be temporary network issue
            // Try resolving via entry IP as fallback
            Timber.tag("getHostIP").d("appUser server unhealthy at $appUserBaseUrl, trying via entry IP for node $nodeId")
            
            return try {
                val entryIP = findEntryIP()
                val entryClient = HproseClientPool.getRegularClient("http://$entryIP")
                
                val hostIP = _getHostIP(nodeId, v4Only, entryClient, excludedIP)
                if (hostIP != null) {
                    if (usePool) {
                        NodePool.updateNodeIP(nodeId, hostIP)
                        Timber.tag("getHostIP").d("✓ Resolved IP for node $nodeId via entry IP: $hostIP, updated NodePool")
                    } else {
                        Timber.tag("getHostIP").d("✓ Resolved IP for node $nodeId via entry IP: $hostIP (write route, NodePool untouched)")
                    }
                    hostIP
                } else {
                    Timber.tag("getHostIP").w("No IPs found for node $nodeId even via entry IP")
                    null
                }
            } catch (e: Exception) {
                Timber.tag("getHostIP").e(e, "Entry IP lookup failed for node $nodeId")
                null
            }
        } else {
            // AppUser is HEALTHY but node has no healthy IPs - node is genuinely down
            Timber.tag("getHostIP").d("appUser healthy but node $nodeId has no healthy IPs - node genuinely down")
            return null
        }
    }
    
    /**
     * Internal method to get host IP via specified Hprose client
     * @return healthy IP or null if no healthy IPs found
     */
    private suspend fun _getHostIP(
        nodeId: MimeiId, 
        v4Only: String = HproseInstance.v4Only.toString(),
        hproseService: HproseService? = appUser.hproseService,
        excludedIP: String? = null
    ): String? {
        val entry = "get_node_ips"
        val params = mapOf("aid" to appId, "ver" to "last", "version" to "v2", "nodeid" to nodeId, "v4only" to v4Only)
        
        val rawResponse = hproseService?.runMApp<Any>(entry, params)
        val ipArray = unwrapV2Response<List<String>>(rawResponse)
        
        // If ipArray is valid, try each IP and return the best one
        if (!ipArray.isNullOrEmpty()) {
            val excludedKey = excludedIP?.let(::normalizeIPHealthCacheKey)
            val candidateIPs = Gadget.preferredIpAddresses(ipArray).filterNot {
                normalizeIPHealthCacheKey(it) == excludedKey
            }
            val ipCount = candidateIPs.size
            val ipList = candidateIPs.joinToString(", ")
            Timber.tag("getHostIP").d("Received $ipCount IP(s) for node $nodeId: [$ipList]")
            
            val bestIP = tryIpAddresses(candidateIPs, "getHostIP($nodeId)")
            
            if (bestIP != null) {
                Timber.tag("getHostIP").d("Found healthy IP for node $nodeId: $bestIP")
            } else {
                Timber.tag("getHostIP").w("No healthy IPs found for node $nodeId among $ipCount address(es)")
            }
            
            return bestIP
        }
        
        Timber.tag("getHostIP").w("No IPs returned for node $nodeId")
        return null
    }

    /**
     * Follow the configured defaults as the new account. [rootUrl] is where it was just
     * registered, which is its root, and the only address its session is known under.
     */
    private suspend fun autoFollowDefaultUsersAfterRegistration(
        registeredUserId: MimeiId,
        registeredUserHostId: MimeiId,
        rootUrl: String,
        usersid: String
    ) {
        val client = HproseClientPool.getWritableClient(rootUrl, TOGGLE_MUTATION_TIMEOUT_MS)
        if (client == null) {
            Timber.tag("registerUser").w("Could not create registered user's root client")
            return
        }

        // Admin is app-specific. The registration node resolves its ID and
        // handles target routing without waiting for client-side discovery.
        val targets = linkedSetOf<MimeiId>()
        try {
            val reply = client.runMApp<Any>("get_userid", mapOf(
                "aid" to appId, "ver" to "last", "version" to "v2", "username" to "admin"
            ))
            val admin = unwrapV2Response<String>(reply)
            if (!admin.isNullOrBlank()) targets.add(admin)
            else Timber.tag("registerUser").w("No ID returned for @admin")
        } catch (e: Exception) {
            Timber.tag("registerUser").w(e, "Could not resolve @admin")
        }
        targets.addAll(getAlphaIds())

        for (target in targets) {
            if (target.isBlank() || target == registeredUserId) continue
            try {
                val raw = runWithSession<Any>(
                    rootUrl, client, "toggle_following",
                    mapOf(
                        "aid" to appId,
                        "ver" to "last",
                        "version" to "v2",
                        "usersid" to usersid,
                        "followingid" to target,
                        "isfollowing" to rpcBool(true),
                        "userid" to registeredUserId,
                        "userid_hostid" to registeredUserHostId
                    )
                )
                val result = unwrapV2Response<Map<String, Any>>(raw)
                val isFollowing = result?.get("isFollowing") as? Boolean
                    ?: (unwrapV2Response<Boolean>(raw, logErrors = false))
                if (isFollowing != true) {
                    Timber.tag("registerUser").w("Unexpected default-follow response for $target: $raw")
                }
            } catch (e: Exception) {
                Timber.tag("registerUser").e(e, "Failed to follow default user $target")
            }
        }
    }

    /**
     * Register a new user account.
     * @param username Username for the new account
     * @param password Password for the new account
     * @param alias Display name/alias for the user
     * @param profile Profile description/bio
     * @param hostId Optional host ID for the account
     * @param cloudDrivePort Optional cloud drive port number
     * @return Boolean indicating if registration was successful
     */
    suspend fun registerUser(
        username: String,
        password: String,
        alias: String?,
        profile: String,
        hostId: String? = null,
        cloudDrivePort: Int = 0,
        domainToShare: String? = null
    ): Pair<Boolean, String?> {
        if (!isOnline.value) {
            Timber.tag("registerUser").d("Offline: skipping")
            return Pair(false, "No network connection")
        }
        // Validate hostId if provided
        hostId?.let { id ->
            val trimmedId = id.trim()
            if (trimmedId.isNotEmpty() && trimmedId.length < 27) {
                Timber.tag("registerUser").e("Invalid hostId: must be at least 27 characters")
                return Pair(false, "Invalid host ID: must be at least 27 characters")
            }
        }

        val newUser = User(
            mid = appUser.mid,
            name = alias,
            username = username,
            profile = profile,
            cloudDrivePort = cloudDrivePort,
            domainToShare = domainToShare
        ).apply {
            // Set hostIds only if hostId is a valid Mimei ID (at least 27 characters after trimming)
            hostId?.trim()?.takeIf { it.isNotEmpty() && it.length >= 27 }?.let { this.hostIds = listOf(it) }
        }

        try {
            // Leither login and Tweet registration must use the same node.
            val root = hostId?.trim()?.takeIf { it.isNotEmpty() }
            val registrationUrl = if (root != null) {
                val address = getHostIP(root, v4Only = "false", usePool = false)
                    ?: return Pair(false, "Cannot resolve the selected registration host")
                User.resolvedNodeUrl(address)
            } else {
                UserRoutes.readRoute(appUser.mid) ?: appUser.baseUrl
                    ?: return Pair(false, "No registration node is available")
            }
            val registrationClient = HproseClientPool.getWritableClient(registrationUrl, 30_000)
                ?: return Pair(false, "No connection to the registration node")
            val params = mutableMapOf<String, Any?>(
                "aid" to appId, "ver" to "last", "version" to "v2"
            )
            val capabilities = storageCapabilities(registrationUrl, params)
            if (!capabilities.guestRegistration) {
                return Pair(false, "This node does not accept new registrations")
            }

            // Leither keeps the password; the account is created with the session and
            // stores none. Login also handles a retry after Leither registration
            // already succeeded.
            UserSession.leitherRegister(registrationClient, username, password)
            val usersid = UserSession.leitherLogin(registrationClient, username, password)
                ?: return Pair(false, applicationContext.getString(R.string.username_taken))
            params["usersid"] = usersid
            params["user"] = Json.encodeToString(newUser)

            val response = registrationClient.runMApp<Map<String, Any>>("register", params)

            if (response == null) {
                Timber.tag("registerUser").e("Registration failed: No response from server")
                return Pair(false, "No response from server")
            }

            // Check if this is a v2 response with success field
            val success = when (val successValue = response["success"]) {
                is Boolean -> successValue
                is Int -> successValue != 0
                else -> null
            }

            if (success == true) {
                Timber.tag("registerUser").d("Registration successful")

                val userDict = response["user"] as? Map<String, Any>
                val registeredUserId = userDict?.get("mid") as? String
                val registeredUserHostId = (userDict?.get("hostIds") as? List<*>)
                    ?.firstOrNull() as? String

                // The new account writes with the session just opened for it,
                // and the auto-follow below re-uses the credential.
                if (registeredUserId != null) {
                    UserSession.storeCredential(applicationContext, registeredUserId, username, password)
                    UserSession.rememberSession(registeredUserId, registrationUrl, usersid)
                }

                if (registeredUserId != null && !registeredUserHostId.isNullOrBlank()) {
                    // Complete onboarding before the first login loads the following list.
                    withContext(Dispatchers.IO) {
                        autoFollowDefaultUsersAfterRegistration(
                            registeredUserId,
                            registeredUserHostId,
                            registrationUrl,
                            usersid
                        )
                    }
                } else {
                    Timber.tag("registerUser").w("Registration response has no user.mid or user.hostIds[0]; skipping default follow")
                }

                return Pair(true, null)
            } else if (success == false) {
                // Error response - extract error message (like iOS does)
                val message = response["message"] as? String
                    ?: response["reason"] as? String
                    ?: "Registration failed"
                Timber.tag("registerUser").e("Registration failed: $message")
                return Pair(false, message)
            } else {
                // Not a v2 response, try unwrapV2Response for backward compatibility
                val unwrappedResponse = unwrapV2Response<Map<String, Any>>(response)
                if (unwrappedResponse != null) {
                    Timber.tag("registerUser").d("Registration successful (legacy format)")
                    return Pair(true, null)
                } else {
                    Timber.tag("registerUser").e("Registration failed: Invalid response format")
                    return Pair(false, "Invalid response format")
                }
            }
        } catch (e: Exception) {
            Timber.tag("registerUser").e(e, "Registration error")
            return Pair(false, e.message ?: "Unknown error")
        }
    }

    /**
     * Helper function to update appUser in-memory with new values
     */
    private suspend fun updateAppUserInMemory(
        alias: String?,
        profile: String?,
        hostId: String?,
        cloudDrivePort: Int
    ) {
        withContext(Dispatchers.Main) {
            alias?.let { appUser.name = it }
            profile?.let { appUser.profile = it }
            hostId?.let { appUser.hostIds = listOf(it) }
            appUser.cloudDrivePort = cloudDrivePort
        }
    }

    /**
     * Update user profile/core data.
     * @param password Optional new password
     * @param alias Optional new display name/alias
     * @param profile Optional new profile description/bio
     * @param hostId Optional new host ID
     * @param cloudDrivePort New cloud drive port number (0 to clear)
     * @param domainToShare Optional domain to share
     * @return Boolean indicating if update was successful
     */
    suspend fun updateUserCore(
        password: String? = null,
        alias: String? = null,
        profile: String? = null,
        hostId: String? = null,
        cloudDrivePort: Int = 0,
        domainToShare: String? = null
    ): Pair<Boolean, String?> {
        if (!isOnline.value) {
            Timber.tag("updateUserCore").d("Offline: skipping")
            return Pair(false, "No network connection")
        }
        // Validate hostId if provided
        hostId?.let { id ->
            val trimmedId = id.trim()
            if (trimmedId.isNotEmpty() && trimmedId.length < 27) {
                Timber.tag("updateUserCore").e("Invalid hostId: must be at least 27 characters")
                return Pair(false, "Invalid host ID: must be at least 27 characters")
            }
        }

        val destinationHost = hostId?.trim()?.takeIf { it.isNotEmpty() }
        val currentHost = appUser.hostIds?.firstOrNull()
        val migrating = destinationHost != null

        val entry = "set_author_core_data"
        try {
            val destinationUrl = if (migrating) {
                val address = getHostIP(destinationHost, v4Only = "false", usePool = false)
                    ?: return Pair(false, "Cannot resolve the new root host")
                User.resolvedNodeUrl(address)
            } else null
            // Only an explicit host change may write a surviving account copy.
            val source = if (migrating) {
                profileMigrationClient(appUser.mid, currentHost)
            } else {
                val url = appUser.resolveWritableUrl()
                    ?: return Pair(false, "Cannot resolve the account root")
                val client = HproseClientPool.getWritableClient(url)
                    ?: return Pair(false, "No connection to the account root")
                ReadRoute(client, url)
            }
            val sessionPasswords = !password.isNullOrEmpty() &&
                storageCapabilities(source.baseUrl, mapOf("aid" to appId, "ver" to "last")).userSessions
            val credential = if (sessionPasswords) {
                UserSession.loadCredential(applicationContext, appUser.mid)
                    ?: return Pair(false, "Sign in again before changing your password")
            } else null
            val updatedUser = User(
                mid = appUser.mid,
                name = alias,
                password = password.takeUnless { sessionPasswords },
                profile = profile,
                hostIds = destinationHost?.let { listOf(it) },
                cloudDrivePort = cloudDrivePort,
                domainToShare = domainToShare
            )
            val params = mapOf(
                "aid" to appId, "ver" to "last", "version" to "v2",
                "migrate" to rpcBool(migrating),
                "user" to Json.encodeToString(updatedUser)
            )
            val response = runWithSession<Map<String, Any>>(source.baseUrl, source.service, entry, params)

            if (response == null) {
                Timber.tag("updateUserCore").e("Profile update failed: No response from server")
                return Pair(false, "No response from server")
            }

            Timber.tag("updateUserCore").d("Server response: $response")

            // Check for success in response
            val isSuccess = when {
                response["success"] == true -> true
                response["status"] == "success" -> true // Legacy format fallback
                else -> false
            }

            if (isSuccess) {
                if (migrating) {
                    if (response["migrationSaved"] != true) {
                        return Pair(false, "The server did not acknowledge the migration source. Keep this session open and retry with an updated backend.")
                    }
                    val destinationClient = HproseClientPool.getWritableClient(
                        requireNotNull(destinationUrl), MIGRATION_TIMEOUT_MS
                    ) ?: throw IllegalStateException("Cannot create destination migration client")
                    val synced = unwrapV2Response<Map<String, Any>>(destinationClient.runMApp<Any>(
                        "sync_user", mapOf(
                            "aid" to appId, "ver" to "last", "version" to "v2", "mid" to appUser.mid,
                            "hostid" to destinationHost, "migrate" to "true"
                        )
                    ))
                    val user = synced?.get("user") as? Map<*, *>
                    val hosts = user?.get("hostIds") as? List<*>
                    if (synced?.get("migrationComplete") != true || user?.get("mid") != appUser.mid ||
                        hosts?.getOrNull(0) != destinationHost || hosts?.getOrNull(1) != destinationHost) {
                        return Pair(false, "The new root did not confirm migration. Keep this session open and retry the same Host ID.")
                    }
                }
                if (credential != null) {
                    val accountId = appUser.mid
                    val newPassword = requireNotNull(password)
                    val sid = userSession(accountId, source.baseUrl, source.service)
                        ?: return Pair(false, "Could not sign in to change your password")
                    source.service.SetUserInfo(sid, mapOf("newpass" to newPassword))
                    // Confirm the exact password through the same login path used after sign-out.
                    val verifiedSid = UserSession.leitherLogin(source.service, credential.first, newPassword)
                        ?: return Pair(false, "The node did not confirm the new password. Keep this session open and try again.")
                    UserSession.storeCredential(applicationContext, accountId, credential.first, newPassword)
                    UserSession.rememberSession(accountId, source.baseUrl, verifiedSid)
                }
                Timber.tag("updateUserCore").d("Profile update successful")

                // Update in-memory appUser with new values
                updateAppUserInMemory(alias, profile, destinationHost, cloudDrivePort)
                if (destinationUrl != null) appUser.writableUrl = destinationUrl

                // Save updated appUser to cache so cached tweets maintain their author reference
                TweetCacheManager.saveUser(appUser)
                Timber.tag("updateUserCore").d("Saved updated user to cache: ${appUser.mid}")

                adoptWriteRouteForReads(appUser, entry)
                return Pair(true, null)
            } else {
                val errorMessage = response["message"] as? String
                    ?: response["reason"] as? String
                    ?: "Profile update failed"
                Timber.tag("updateUserCore").e("Profile update failed: $errorMessage")
                return Pair(false, errorMessage)
            }
        } catch (e: Exception) {
            Timber.tag("updateUserCore").e(e, "Profile update error")
            if (migrating && e.hasTimeoutCause()) {
                return Pair(false, "Migration timed out and may still be completing. Keep this session open and retry the same Host ID to verify completion.")
            }
            return Pair(false, e.message ?: "Unknown error")
        }
    }

    /** Resolution errors stop migration. Only a failed read permits provider recovery. */
    private suspend fun profileMigrationClient(userId: MimeiId, currentHost: MimeiId?): ReadRoute {
        val hostId = currentHost ?: throw IllegalStateException("Current root host is missing")
        val root = getHostIP(hostId, v4Only = "false", usePool = false)
            ?: throw IllegalStateException("Cannot resolve the current root IP and port")
        suspend fun sourceClient(address: String): ReadRoute? {
            val url = User.resolvedNodeUrl(address)
            val client = HproseClientPool.getWritableClient(url, MIGRATION_TIMEOUT_MS)
                ?: throw IllegalStateException("Cannot create migration client")
            val record = try {
                unwrapV2Response<Map<String, Any>>(client.runMApp<Any>(
                    "get_user_core_data",
                    mapOf("aid" to appId, "ver" to "last", "version" to "v2", "userid" to userId)
                ))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            return if (record != null && record["mid"] == userId &&
                !(record["hostIds"] as? List<*>).isNullOrEmpty()) ReadRoute(client, url) else null
        }
        sourceClient(root)?.let { return it }
        for (address in getProviderCandidatesForDetail(userId)) {
            sourceClient(address)?.let { return it }
        }
        throw IllegalStateException("No surviving account copy is available for migration")
    }

    suspend fun setUserAvatar(user: User, avatar: MimeiId): MimeiId {
        check(isOnline.value) { "No network connection" }
        val entry = "set_user_avatar"
        // v2 preserves the server's error message; the legacy API returns only null.
        val request = mapOf(
            "aid" to appId, "ver" to "last", "version" to "v2",
            "userid" to user.mid, "avatar" to avatar
        )
        val response = runWrite<Map<String, Any>>(user, "setUserAvatar", entry, request)
            ?: throw IllegalStateException("Server did not respond")
        check(response["success"] == true) {
            response["message"] as? String ?: "Avatar update failed"
        }
        val confirmedAvatar = response["data"] as? String
        check(!confirmedAvatar.isNullOrBlank()) { "Server did not confirm the avatar update" }
        adoptWriteRouteForReads(user, entry)
        return confirmedAvatar
    }

    /**
     * Writable client for the messaging entries.
     *
     * The message store lives on the account's root node, so these calls take the
     * writable route rather than the read route. A chat is a stream of writes, and
     * [User.resolveWritableUrl] re-resolves the host every time it is called, so
     * this reuses the route already resolved and only resolves when there is none
     * or a retry asks for a fresh one. Returns null instead of throwing, because
     * the callers retry on a missing client rather than failing outright.
     */
    private suspend fun messagingClient(
        user: User,
        forceResolve: Boolean,
        timeoutMillis: Int? = null
    ): HproseService? {
        if (!forceResolve && timeoutMillis == null) {
            user.writableClient?.let { return it }
        }
        val url = user.resolveWritableUrl()
        if (url.isNullOrBlank()) {
            return null
        }
        if (timeoutMillis == null) {
            return user.writableClient
        }
        return HproseClientPool.getWritableClient(url, timeoutMillis)
    }

    private suspend fun requireWritableClient(
        user: User,
        operation: String,
        timeoutMillis: Int? = null
    ): HproseService {
        val writableUrl = user.resolveWritableUrl()
        if (writableUrl.isNullOrBlank()) {
            throw IllegalStateException("$operation failed: writableUrl could not be resolved for user ${user.mid}")
        }
        val client = if (timeoutMillis == null) {
            user.writableClient
        } else {
            HproseClientPool.getWritableClient(writableUrl, timeoutMillis)
        }
        return client
            ?: throw IllegalStateException("$operation failed: writable client not available for $writableUrl")
    }

    // ------------------------------------------------------------------
    // Caller sessions (owner-only writes)
    // ------------------------------------------------------------------

    /**
     * The account an entry acts for, for the entries where the backend checks
     * that the caller owns it. Mirrors the requireOwner call sites in
     * TweetBackendApp; null for every other entry. A read of posts acts for the
     * viewer, who is given their own private posts.
     */
    private fun ownedAccountKey(entry: String, params: Map<*, *>): String? {
        fun jsonField(raw: Any?, key: String): String? {
            val text = raw as? String ?: return null
            return try {
                val obj = Json.parseToJsonElement(text).let { it as? kotlinx.serialization.json.JsonObject }
                    ?: return null
                (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            } catch (e: Exception) {
                null
            }
        }
        return when (entry) {
            "update_tweet", "toggle_tweet_privacy", "toggle_pinned_tweet", "delete_comment",
            "toggle_favorite", "retweet_added", "retweet_removed",
            "get_tweet", "refresh_tweet", "get_comments", "get_tweets_by_user", "get_pinned_tweets",
            "get_user_meta"
            -> params["appuserid"] as? String
            "delete_tweet", "admin_mutate_tweet", "toggle_following", "toggle_bookmark", "block_user",
            "remove_blacklisted_relationship", "set_user_avatar", "delete_account",
            "message_outgoing", "message_check", "message_fetch", "message_conversations",
            "message_history", "message_delete"
            -> params["userid"] as? String
            "add_tweet", "retweet_comment" -> jsonField(params["tweet"], "authorId")
            "add_comment" -> jsonField(params["comment"], "authorId")
            "set_author_core_data" -> jsonField(params["user"], "mid")
            else -> null
        }
    }

    /**
     * The Leither session proving to the node at nodeUrl that this caller
     * controls accountId. Only an account whose guest credential this device
     * holds can be signed in — an account with no stored credential (an admin
     * acting on another user's data, or a pre-session account that has not
     * signed in since) writes without a session, as before.
     */
    private suspend fun userSession(accountId: String, nodeUrl: String, client: HproseService): String? {
        val credential = UserSession.loadCredential(applicationContext, accountId) ?: return null
        UserSession.cachedSession(accountId, nodeUrl)?.let { return it }
        // The password is shown to the account's own root node and to no other.
        // An owned entry can still be addressed elsewhere — a like or a comment
        // sent in the old form goes to the other user's node — and signing in
        // there would hand that node the password. It could not succeed there
        // either: Leither keeps a guest's credential on the root only.
        if (getInstance(accountId).writableUrl?.trimEnd('/') != nodeUrl.trimEnd('/')) return null
        return try {
            val capabilities = storageCapabilities(nodeUrl, mapOf("aid" to appId, "ver" to "last"))
            if (!capabilities.userSessions) return null
            val sid = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                UserSession.leitherLogin(client, credential.first, credential.second)
            } ?: return null
            UserSession.rememberSession(accountId, nodeUrl, sid)
            sid
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("UserSession").w(e, "session probe failed; writing without a session")
            null
        }
    }

    /**
     * Every write to the signed-in user's own data passes through here, with
     * their session (see [runWithSession]). Resolves the writable client the
     * same way requireWritableClient does.
     */
    private suspend fun <T : Any> runWrite(
        user: User,
        operation: String,
        entry: String,
        params: Map<String, Any?>,
        timeoutMillis: Int? = null
    ): T? {
        val nodeUrl = user.resolveWritableUrl()
        if (nodeUrl.isNullOrBlank()) {
            throw IllegalStateException("$operation failed: writableUrl could not be resolved for user ${user.mid}")
        }
        val client = (if (timeoutMillis == null) HproseClientPool.getWritableClient(nodeUrl)
        else HproseClientPool.getWritableClient(nodeUrl, timeoutMillis))
            ?: throw IllegalStateException("$operation failed: writable client not available for $nodeUrl")

        return runWithSession(nodeUrl, client, entry, params)
    }

    /**
     * Calls an entry with the caller's session. The session is attached when the
     * device holds the account's credential, and a node that dropped the session
     * ("Session invalid") gets one re-signed-in attempt. When no session can be
     * opened the user is told to sign in again.
     */
    private suspend fun <T> runWithSession(
        nodeUrl: String,
        client: HproseService,
        entry: String,
        params: Map<*, *>
    ): T? {
        val owner = ownedAccountKey(entry, params)
        val sid = owner?.let { userSession(it, nodeUrl, client) }
        val request = if (sid != null) params + ("usersid" to sid) else params
        val reply = client.runUploadAware<T>(entry, request)
        if (owner != null && UserSession.isSessionInvalid(reply)) {
            UserSession.discardSession(owner, nodeUrl)
            val renewed = userSession(owner, nodeUrl, client)
                ?: throw IllegalStateException(applicationContext.getString(R.string.session_required))
            return client.runUploadAware<T>(entry, params + ("usersid" to renewed))
        }
        return reply
    }

    /**
     * Whether the node behind this user's writable route advertises a
     * capability flag. No answer or an old backend reads as false, which keeps
     * the old wire form.
     */
    private suspend fun nodeAdvertises(
        user: User,
        flag: (BackendStorageCapabilities) -> Boolean
    ): Boolean {
        return try {
            val url = user.resolveWritableUrl() ?: return false
            flag(storageCapabilities(url, mapOf("aid" to appId, "ver" to "last")))
        } catch (e: Exception) {
            Timber.tag("UserSession").w(e, "capability probe failed; using the old wire form")
            false
        }
    }

    private suspend fun nodeSupportsCommentDelegation(user: User) =
        nodeAdvertises(user) { it.commentDelegation }

    private suspend fun nodeSupportsEngagementDelegation(user: User) =
        nodeAdvertises(user) { it.engagementDelegation }

    /**
     * Signing out ends the caller's identity everywhere: the guest credential
     * and every cached Leither session go with it.
     */
    fun clearOwnerIdentity() {
        UserSession.clearCredential(applicationContext)
        UserSession.clearAll()
    }

    /**
     * Whether the signed-in account has nothing on this device to open a session
     * with, on a root that checks sessions. The credential is saved only when the
     * user types it, so an account that has stayed signed in since before sessions
     * has none, and every write it makes goes out without one.
     */
    suspend fun needsPasswordForSession(): Boolean {
        val user = appUser
        if (user.isGuest() || user.username.isNullOrBlank()) return false
        if (UserSession.loadCredential(applicationContext, user.mid) != null) return false
        return nodeAdvertises(user) { it.userSessions }
    }

    /**
     * Give the signed-in account a session without signing it out, which would
     * empty its chats. Signing in checks the password before anything is
     * registered with Leither. Returns the error to show, or null once the
     * credential is saved.
     */
    suspend fun confirmPasswordForSession(password: String): String? {
        val user = appUser
        val (_, error) = login(user.username.orEmpty(), password, applicationContext)
        if (error != null) return error
        return if (UserSession.loadCredential(applicationContext, user.mid) != null) null
        else applicationContext.getString(R.string.confirm_password_not_linked)
    }

    /**
     * The chat database holds one account's chats: a chat is keyed by the
     * contact alone. Signing out empties it, as iOS does, so the next account
     * on this device starts without them.
     */
    suspend fun clearChatData() = withContext(Dispatchers.IO) {
        chatDatabase.clearAllTables()
        // A shown chat notification names the sender and quotes the message.
        SystemNotificationManager.clearNotification(
            applicationContext, SystemNotificationManager.NOTIFICATION_ID_CHAT_MESSAGE
        )
    }

    /**
     * Point a user's reads at the node that just took a write for them.
     *
     * Writes land on hostIds[0] (the root host) while reads are served by the access
     * node hostIds[1], which copies from the root host on its own schedule. A read in
     * that window returns the pre-write state, and the user cannot tell whether their
     * like, comment or tweet went through. Writes are rare, so moving the read route
     * costs little. This is a route hint and nothing more: any later resolution
     * (NodePool, health repair, an access-node change) may replace it right away.
     *
     * Mirrors iOS HproseInstance.adoptWriteRouteForReads.
     */
    private suspend fun adoptWriteRouteForReads(user: User, reason: String) {
        val writeHostId = user.hostIds?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return
        // Mutations resolve this immediately before sending, so it is normally set here.
        val writableUrl = user.writableUrl?.takeIf { it.isNotBlank() }
            ?: user.resolveWritableUrl()?.takeIf { it.isNotBlank() }
            ?: return

        // Filed under the write host's own MID — never under the access node, whose
        // pool entry other users share.
        val poolIP = writableUrl.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
        NodePool.updateNodeIP(writeHostId, poolIP)

        // Recorded against the user id, so it holds for every copy of this user — the
        // one the write ran through, the ones the cache hands out, and the ones already
        // attached to cached tweets.
        val routeChanged = UserRoutes.readFromWriteHost(user.mid)
        UserRoutes.confirmReadRoute(user.mid, writableUrl, user.baseUrl)
        if (routeChanged) {
            Timber.tag("writeRoute").d("Reading ${user.mid} from write host after $reason: $writableUrl")
        }
    }

    private suspend fun refreshRelationshipListBaseUrl(
        user: User,
        tag: String,
        reason: String,
        forceFresh: Boolean
    ): Boolean {
        if (user.isGuest()) return false

        return try {
            Timber.tag(tag).d("Refreshing user's baseUrl before relationship-list call for userId: ${user.mid}, reason: $reason")
            val refreshedUser = fetchUser(
                user.mid,
                baseUrl = if (forceFresh) "" else user.baseUrl,
                maxRetries = 1,
                forceRefresh = true
            )
            val refreshedBaseUrl = refreshedUser?.baseUrl
            if (refreshedBaseUrl.isNullOrBlank()) {
                Timber.tag(tag).w("Could not refresh baseUrl before relationship-list call for userId: ${user.mid}")
                false
            } else {
                val oldBaseUrl = user.baseUrl
                user.baseUrl = refreshedBaseUrl
                if (oldBaseUrl?.let { normalizeIPHealthCacheKey(it) } != normalizeIPHealthCacheKey(refreshedBaseUrl)) {
                    user.clearHproseService()
                }
                Timber.tag(tag).d("Using refreshed baseUrl for relationship-list call: ${user.baseUrl}")
                true
            }
        } catch (e: Exception) {
            Timber.tag(tag).w(e, "Failed to refresh baseUrl before relationship-list call for userId: ${user.mid}")
            false
        }
    }

    private suspend fun evictNodeRouteAfterFailure(
        user: User,
        attemptedBaseUrl: String?,
        tag: String
    ) {
        val accessNodeMid = user.hostIds?.getOrNull(1)
        if (accessNodeMid == null || attemptedBaseUrl.isNullOrBlank()) return

        // The health check is the source of truth for whether a route should
        // be invalidated. Drop cached health first so this probe is fresh.
        Timber.tag(tag).d("Fetch-user timeout to $attemptedBaseUrl; checking route health before changing NodePool")
        invalidateIPCache(attemptedBaseUrl)
        if (isServerHealthy(attemptedBaseUrl)) {
            Timber.tag(tag).d("Keeping node $accessNodeMid in pool; health check passed after failure to $attemptedBaseUrl")
            return
        }

        val currentPoolIP = NodePool.getIPFromNodeId(accessNodeMid)
        val attemptedKey = normalizeIPHealthCacheKey(attemptedBaseUrl)
        val currentKey = currentPoolIP?.let { normalizeIPHealthCacheKey(it) }
        if (currentKey == attemptedKey) {
            Timber.tag(tag).d("Removing unhealthy node $accessNodeMid from pool after failed health check for $attemptedBaseUrl")
            UserRoutes.stopReadingFromWriteHost(user.mid)
            NodePool.removeNode(accessNodeMid)
            HproseClientPool.clearClient(attemptedBaseUrl)
        } else {
            Timber.tag(tag).d(
                "Keeping node $accessNodeMid in pool after failed health check for stale route " +
                    "attempted=$attemptedBaseUrl current=$currentPoolIP"
            )
        }
    }

    /**
     * Validate the cached read route when a profile opens. Cached profile data remains
     * visible while this runs. A healthy route is retained; an unhealthy route is
     * removed from NodePool and replaced before profile RPCs continue.
     *
     * @return true when a health-verified route is ready for server refresh.
     */
    suspend fun validateAndRepairProfileRoute(user: User): Boolean {
        if (!isOnline.value) {
            Timber.tag("ProfileRoute").d("Offline: keeping cached profile for ${user.mid}")
            return false
        }

        val currentBaseUrl = (UserRoutes.readRoute(user.mid) ?: user.baseUrl)
            ?.trim()
            ?.removeSuffix("/")
        val accessNodeMid = user.hostIds?.getOrNull(1)

        if (!currentBaseUrl.isNullOrBlank()) {
            Timber.tag("ProfileRoute").d("Fresh health check for ${user.mid} at $currentBaseUrl")
            if (isServerHealthy(currentBaseUrl, useCache = false)) {
                Timber.tag("ProfileRoute").d("Current route is healthy for ${user.mid}; refreshing profile data")
                return true
            }

            Timber.tag("ProfileRoute").w("Current route is unhealthy for ${user.mid}: $currentBaseUrl")
            // Reads go back to the access node; the root host stopped answering.
            UserRoutes.stopReadingFromWriteHost(user.mid)
            invalidateIPCache(currentBaseUrl)
            if (accessNodeMid != null) {
                val pooledIP = NodePool.getIPFromNodeId(accessNodeMid)
                if (pooledIP != null &&
                    normalizeIPHealthCacheKey(pooledIP) == normalizeIPHealthCacheKey(currentBaseUrl)
                ) {
                    NodePool.removeNode(accessNodeMid)
                }
            }
            HproseClientPool.clearClient(currentBaseUrl)
        }

        val replacementIP = try {
            accessNodeMid?.let {
                getHostIP(it, forceHealthCheck = true)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("ProfileRoute").w(e, "Failed to resolve replacement route for ${user.mid}")
            null
        }

        val resolvedIP = replacementIP ?: try {
            getProviderIP(user.mid)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("ProfileRoute").w(e, "Provider fallback failed for ${user.mid}")
            null
        }

        if (resolvedIP.isNullOrBlank()) {
            Timber.tag("ProfileRoute").w("No healthy replacement route for ${user.mid}; keeping cached profile")
            return false
        }

        val replacementBaseUrl = if (resolvedIP.startsWith("http://") || resolvedIP.startsWith("https://")) {
            resolvedIP.removeSuffix("/")
        } else {
            "http://${resolvedIP.removeSuffix("/")}"
        }
        val oldBaseUrl = user.baseUrl
        if (oldBaseUrl != replacementBaseUrl) {
            oldBaseUrl?.let(HproseClientPool::clearClient)
            user.baseUrl = replacementBaseUrl
            if (user.mid == appUser.mid) {
                notifyAppUserChanged(oldBaseUrl, user.avatar)
            }
            TweetCacheManager.saveUser(user)
        }
        if (accessNodeMid != null) {
            NodePool.updateNodeIP(accessNodeMid, resolvedIP)
        }
        UserRoutes.confirmReadRoute(user.mid, replacementBaseUrl, user.baseUrl)

        Timber.tag("ProfileRoute").d("Route ready for ${user.mid}: $replacementBaseUrl")
        return true
    }

    private fun setUserBaseUrlForRequest(user: User, newBaseUrl: String) {
        val normalizedBaseUrl = newBaseUrl.trim().removeSuffix("/")
        user.baseUrl = normalizedBaseUrl
    }

    /**
     * Given user object get a list of Field-Value, where Field is user Id,
     * Value is timestamp when the following is added.
     * Uses the current route first, then refreshes route only if the client is
     * missing or the first relationship-list call fails.
     * */
    suspend fun getFollowings(user: User, maxRetries: Int = 1): List<MimeiId> {
        if (!isOnline.value) {
            Timber.tag("getFollowings").d("Offline: skipping")
            return emptyList()
        }
        if (user.isGuest()) return getAlphaIds()
        val entry = "get_followings_sorted"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "userid" to user.mid
        )
        
        var lastFailureWasTimeout = false

        // Retry logic
        for (attempt in 0..maxRetries) {
            try {
                val shouldRefreshRoute = user.hproseService == null || (attempt > 0 && !lastFailureWasTimeout)
                if (shouldRefreshRoute) {
                    val routeReady = refreshRelationshipListBaseUrl(
                        user,
                        tag = "getFollowings",
                        reason = if (attempt == 0) "missing route" else "retry after failure",
                        forceFresh = attempt > 0 && !lastFailureWasTimeout
                    )
                    if (!routeReady) {
                        if (attempt < maxRetries) {
                            Timber.tag("getFollowings").d("Route refresh failed, retrying provider lookup immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                            continue
                        }
                        Timber.tag("getFollowings").w("Route refresh failed; skipping stale get_followings call for userId: ${user.mid}")
                        break
                    }
                }
                
                val rawResponse = runStorageRead<Any>(user, entry, params)
                val response = unwrapV2Response<List<Map<String, Any>>>(rawResponse)
                val result = response?.sortedByDescending { relationshipTimestamp(it["value"]) }
                    ?.mapNotNull { it["field"] as? String } ?: getAlphaIds()
                NodePool.updateFromUser(user)
                
                if (attempt > 0) {
                    Timber.tag("getFollowings").d("✅ Successfully fetched followings after retry (attempt ${attempt + 1}/${maxRetries + 1})")
                }
                return result
                
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    throw e
                }
                lastFailureWasTimeout = e.hasTimeoutCause()
                val isNetworkError = ErrorMessageUtils.isNetworkError(e)
                
                if (isNetworkError && attempt < maxRetries) {
                    if (lastFailureWasTimeout) {
                        Timber.tag("getFollowings").d("Operation timeout detected, retrying same route immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                    } else {
                        Timber.tag("getFollowings").d("Network error detected, refreshing route and retrying immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                    }
                    continue
                }
                
                Timber.tag("Hprose.getFollowings").e(e)
                if (attempt >= maxRetries) {
                    Timber.tag("getFollowings").e("❌ All retry attempts exhausted after ${maxRetries + 1} attempts")
                }
            }
        }
        
        return getAlphaIds()
    }

    /**
     * Given user object get a list of Field-Value, where Field is user Id,
     * Value is timestamp when the follower is added.
     * Uses the current route first, then refreshes route only if the client is
     * missing or the first relationship-list call fails.
     * */
    suspend fun getFans(user: User, maxRetries: Int = 1): List<MimeiId>? {
        if (!isOnline.value) {
            Timber.tag("getFans").d("Offline: skipping")
            return null
        }
        if (user.isGuest()) return null
        val entry = "get_followers_sorted"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "userid" to user.mid
        )
        
        var lastFailureWasTimeout = false

        // Retry logic
        for (attempt in 0..maxRetries) {
            try {
                val shouldRefreshRoute = user.hproseService == null || (attempt > 0 && !lastFailureWasTimeout)
                if (shouldRefreshRoute) {
                    val routeReady = refreshRelationshipListBaseUrl(
                        user,
                        tag = "getFans",
                        reason = if (attempt == 0) "missing route" else "retry after failure",
                        forceFresh = attempt > 0 && !lastFailureWasTimeout
                    )
                    if (!routeReady) {
                        if (attempt < maxRetries) {
                            Timber.tag("getFans").d("Route refresh failed, retrying provider lookup immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                            continue
                        }
                        Timber.tag("getFans").w("Route refresh failed; skipping stale get_followers call for userId: ${user.mid}")
                        break
                    }
                }
                
                val rawResponse = runStorageRead<Any>(user, entry, params)
                val response = unwrapV2Response<List<Map<String, Any>>>(rawResponse)
                val result = response?.sortedByDescending { relationshipTimestamp(it["value"]) }
                    ?.mapNotNull { it["field"] as? String }
                NodePool.updateFromUser(user)
                
                if (attempt > 0) {
                    Timber.tag("getFans").d("✅ Successfully fetched fans after retry (attempt ${attempt + 1}/${maxRetries + 1})")
                }
                return result
                
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    throw e
                }
                lastFailureWasTimeout = e.hasTimeoutCause()
                val isNetworkError = ErrorMessageUtils.isNetworkError(e)
                
                if (isNetworkError && attempt < maxRetries) {
                    if (lastFailureWasTimeout) {
                        Timber.tag("getFans").d("Operation timeout detected, retrying same route immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                    } else {
                        Timber.tag("getFans").d("Network error detected, refreshing route and retrying immediately (attempt ${attempt + 1}/${maxRetries + 1})")
                    }
                    continue
                }
                
                Timber.tag("Hprose.getFans").e(e)
                if (attempt >= maxRetries) {
                    Timber.tag("getFans").e("❌ All retry attempts exhausted after ${maxRetries + 1} attempts")
                }
            }
        }
        
        return null
    }

    /**
     * Load tweets of appUser and its followings from network.
     * Keep null elements in the response list and preserves their positions.
     * Includes retry logic with exponential backoff for network-related failures.
     * Always uses appUser - caller should wait for isAppUserInitialized before calling.
     * */
    private fun normalizeRowTimestamp(value: Any?): Long? {
        val rawTimestamp = when (value) {
            is Number -> value.toLong()
            is String -> value.toDoubleOrNull()?.toLong()
            else -> null
        } ?: return null

        return if (rawTimestamp in 1_000_000_000L until 10_000_000_000L) {
            rawTimestamp * 1000L
        } else {
            rawTimestamp
        }
    }

    private fun tweetRowTimestamp(row: Map<String, Any>?): Long? {
        return normalizeRowTimestamp(row?.get("value"))
    }

    private fun orderedTweetRows(rows: List<Map<String, Any>?>?): List<Map<String, Any>?>? {
        if (rows == null || rows.none { tweetRowTimestamp(it) != null }) {
            return rows
        }

        return rows.sortedWith(compareByDescending {
            tweetRowTimestamp(it) ?: Long.MIN_VALUE
        })
    }

    @Suppress("UNCHECKED_CAST")
    private fun tweetPayload(row: Map<String, Any>): Map<String, Any> {
        return (row["tweet"] as? Map<String, Any>)
            ?: (row["data"] as? Map<String, Any>)
            ?: (row["item"] as? Map<String, Any>)
            ?: row
    }

    // ---- Cache-only page reads (BackgroundTweetPrefetcher) ----
    //
    // Each reads one page of a list straight into the cache, for the read-ahead in
    // BackgroundTweetPrefetcher. They are deliberately narrower than the reads the visible
    // lists use (getTweetFeed, getTweetsByUser, getUserTweetsByType): they decode with
    // [Tweet.decode] and write the cache without going through [Tweet.from], so no entry is
    // added to the shared instance registry. Nothing is published into a visible list and
    // no Tweet model is retained once the page is written. Author ids go back to the
    // prefetcher, which warms their profiles sequentially between pages; these cache writes
    // do not launch per-tweet author requests or saved-comment parent reads.
    //
    // No retry or route switching either. Nobody is waiting on these pages, so a failure is
    // simply reported and BackgroundTweetPrefetcher backs off.
    //
    // Each returns the raw row count (nulls included) and the page's distinct author ids.
    // A page shorter than pageSize means the backend has no more entries.

    data class CachedTweetPage(val rowCount: Int, val authorIds: Set<MimeiId>)

    private fun readAheadAuthorIds(tweet: Tweet): List<MimeiId> =
        listOfNotNull(tweet.authorId, tweet.quotedCommentAuthorId, tweet.originalAuthorId)

    /** One page of the app user's following feed (`get_tweet_feed`). */
    suspend fun cacheMainFeedPage(pageNumber: Int, pageSize: Int): CachedTweetPage {
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "pn" to pageNumber,
            "ps" to pageSize,
            "userid" to appUser.mid,
            "appuserid" to appUser.mid,
            "v4only" to v4Only.toString()
        )

        getTweetFeedService("get_tweet_feed")
            ?: throw IllegalStateException("No feed service for ${appUser.mid}")
        val response = runStorageRead<Map<String, Any>>(
            appUser,
            "get_tweet_feed",
            params,
            timeoutMillis = GET_TWEET_FEED_TIMEOUT_MS
        )
        val feedCacheId = TweetCacheManager.getMainFeedCacheId(appUser.mid)
        @Suppress("UNCHECKED_CAST")
        return cacheTweetListPage(
            response = response,
            tweetsData = response?.get("tweets") as? List<Map<String, Any>?>,
            readNodeUrl = null,
            tag = "cacheMainFeedPage"
        ) { tweet ->
            // getTweetFeed's rule: the feed never carries private tweets.
            if (tweet.isPrivate) null else feedCacheId
        }
    }

    /**
     * One page of a user's own tweets (`get_tweets_by_user`), read from the user's live read
     * route as [getTweetsByUser] reads it, and filed as it files them: under the author,
     * the key the profile list reads.
     */
    suspend fun cacheUserTweetsPage(user: User, pageNumber: Int, pageSize: Int): CachedTweetPage {
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "userid" to user.mid,
            "pn" to pageNumber,
            "ps" to pageSize,
            "appuserid" to appUser.mid,
            "v4only" to v4Only.toString()
        )
        val (response, servedBy) = runStorageReadFrom<Map<String, Any>>(user, "get_tweets_by_user", params)
        val viewerId = appUser.mid
        @Suppress("UNCHECKED_CAST")
        return cacheTweetListPage(
            response = response,
            tweetsData = orderedTweetRows(response?.get("tweets") as? List<Map<String, Any>?>),
            readNodeUrl = servedBy,
            tag = "cacheUserTweetsPage"
        ) { tweet ->
            // A private tweet is shown only to its author.
            if (tweet.isPrivate && tweet.authorId != viewerId) null else tweet.authorId
        }
    }

    /**
     * The `{tweets, originalTweets}` page shared by get_tweet_feed and get_tweets_by_user.
     * [cacheKey] says which list a tweet belongs to, or null to leave it out.
     */
    private fun cacheTweetListPage(
        response: Map<String, Any>?,
        tweetsData: List<Map<String, Any>?>?,
        readNodeUrl: String?,
        tag: String,
        cacheKey: (Tweet) -> MimeiId?
    ): CachedTweetPage {
        if (response?.get("success") as? Boolean != true) {
            val message = response?.get("message") as? String
            throw Exception("Server returned failure: ${message ?: "Unknown error"}")
        }

        val authorIds = linkedSetOf<MimeiId>()
        // Originals are filed under their own author, as the visible lists file them, so a
        // retweet read from cache can find the tweet it embeds.
        @Suppress("UNCHECKED_CAST")
        (response["originalTweets"] as? List<Map<String, Any>?>)?.forEach { json ->
            if (json == null) return@forEach
            try {
                val original = Tweet.decode(json)
                readNodeUrl?.let { original.readNodeUrl = it }
                TweetCacheManager.saveTweet(original, original.authorId, saveAuthor = false)
                authorIds.addAll(readAheadAuthorIds(original))
            } catch (e: Exception) {
                Timber.tag(tag).w("Skipping undecodable original tweet: $e")
            }
        }

        tweetsData?.forEach { row ->
            if (row == null) return@forEach
            try {
                val tweet = Tweet.decode(tweetPayload(row))
                readNodeUrl?.let { tweet.readNodeUrl = it }
                tweet.rowTimestamp = tweetRowTimestamp(row)
                cacheKey(tweet)?.let { key ->
                    TweetCacheManager.saveTweet(tweet, key, saveAuthor = false)
                    authorIds.addAll(readAheadAuthorIds(tweet))
                }
            } catch (e: Exception) {
                Timber.tag(tag).w("Skipping undecodable tweet: $e")
            }
        }

        return CachedTweetPage(tweetsData?.size ?: 0, authorIds)
    }

    /**
     * One page of a user's bookmark or favorite list (`get_user_meta`), read on the route
     * [getUserTweetsByType] uses and filed as it files rows: the page's rank range is
     * cleared, then each row is stored at its absolute rank, so cached pages keep the
     * server's order.
     *
     * Unlike getUserTweetsByType, a saved comment's parent is not fetched; the visible list
     * reads it when it reads the page from the server.
     */
    suspend fun cacheSavedListPage(user: User, type: UserContentType, pageNumber: Int, pageSize: Int): CachedTweetPage {
        require(type == UserContentType.BOOKMARKS || type == UserContentType.FAVORITES) {
            "cacheSavedListPage reads bookmark and favorite lists only, not $type"
        }
        val entry = "get_user_meta"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "userid" to user.mid,
            "type" to type.value,
            "pn" to pageNumber,
            "ps" to pageSize,
            "appuserid" to appUser.mid
        )
        val rows = orderedTweetRows(unwrapV2Response<List<Map<String, Any>?>>(runStorageRead<Any>(user, entry, params)))
            ?: throw IllegalStateException("Invalid $entry response for ${user.mid}")

        val cacheKey = savedListCacheId(user.mid, type)
        // The response is authoritative for this ranked page, as in getUserTweetsByType.
        TweetCacheManager.clearSavedListCachePage(cacheKey, pageNumber, pageSize)
        val isAppUserList = user.mid == appUser.mid
        val authorIds = linkedSetOf<MimeiId>()
        rows.forEachIndexed { index, row ->
            if (row == null || row["savedTweetUnavailable"] == true) return@forEachIndexed
            try {
                val tweet = Tweet.decode(tweetPayload(row))
                tweet.rowTimestamp = tweetRowTimestamp(row)
                // getUserTweetsByType's rule: membership in the app user's own list is
                // authoritative even when the access-node copy has stale viewer flags.
                if (isAppUserList) {
                    if (type == UserContentType.BOOKMARKS) tweet.isBookmarked = true else tweet.isFavorite = true
                }
                TweetCacheManager.saveTweet(
                    tweet,
                    cacheKey,
                    saveAuthor = false,
                    timeCached = TweetCacheManager.savedListCacheTime(pageNumber, index, pageSize)
                )
                authorIds.addAll(readAheadAuthorIds(tweet))
            } catch (e: Exception) {
                Timber.tag("cacheSavedListPage").w("Skipping undecodable saved tweet: $e")
            }
        }
        return CachedTweetPage(rows.size, authorIds)
    }

    private fun savedListCacheId(userId: MimeiId, type: UserContentType): MimeiId = when (type) {
        UserContentType.BOOKMARKS -> TweetCacheManager.getBookmarksCacheId(userId)
        UserContentType.FAVORITES -> TweetCacheManager.getFavoritesCacheId(userId)
        else -> userId // Regular tweets cached by authorId
    }

    /** Pull appUser's assembled feed; following-user replication belongs to Leither. */
    suspend fun syncAppUserForFeedRefresh() = withContext(Dispatchers.IO) {
        val user = appUser
        if (!isOnline.value || user.isGuest()) return@withContext
        val hostIds = user.hostIds.orEmpty()
        val rootHostId = hostIds.firstOrNull()
        check(!rootHostId.isNullOrBlank()) { "Root unavailable for main feed synchronization" }
        val accessHostId = hostIds.getOrNull(1) ?: rootHostId
        if (accessHostId == rootHostId) return@withContext
        val accessUrl = user.baseUrl
        check(!accessUrl.isNullOrBlank()) { "Access route unavailable for main feed synchronization" }

        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "mid" to user.mid,
            "appuserid" to user.mid
        )
        // Use the existing access route and await recovery before get_tweet_feed.
        // Explicit pulls are not gated by a new-tweet count or the background cooldown.
        val rawResponse = storageCompatibleRequestedService(
            accessUrl,
            user,
            params,
            timeoutMillis = RESYNC_USER_TIMEOUT_MS
        ).runMApp<Any>("sync_user", params)
        val result = unwrapV2Response<Map<String, Any>>(rawResponse)
        check(result?.get("success") == true) { "Main feed appUser synchronization failed" }
    }

    suspend fun getTweetFeed(
        pageNumber: Int = 0,
        pageSize: Int = 5,
        entry: String = "get_tweet_feed",
        maxRetries: Int = 1,
        knownTweets: Map<MimeiId, Tweet> = emptyMap(),
        onRetry: ((attempt: Int, maxRetries: Int) -> Unit)? = null
    ): List<Tweet?> = getTweetFeedInternal(
        pageNumber = pageNumber,
        pageSize = pageSize,
        entry = entry,
        maxRetries = maxRetries,
        knownTweets = knownTweets,
        onRetry = onRetry
    )

    /**
     * [knownTweets] are tweets the caller already shows. Their ids go to get_tweet_feed
     * as `known`, and the server answers those slots with a `{"mid", "known": true}`
     * stub, which is returned here as the caller's own tweet.
     */
    private suspend fun getTweetFeedInternal(
        pageNumber: Int,
        pageSize: Int,
        entry: String,
        maxRetries: Int,
        knownTweets: Map<MimeiId, Tweet>,
        onRetry: ((attempt: Int, maxRetries: Int) -> Unit)? = null
    ): List<Tweet?> {
        if (!isOnline.value) {
            Timber.tag("getTweetFeed").d("Offline: skipping network call for page $pageNumber")
            return emptyList()
        }

        val alphaIds = getAlphaIds()
        val userIdForGuest = if (alphaIds.isNotEmpty()) alphaIds.first() else ""
        val isFollowingTweetUpdate = entry == "update_following_tweets"

        // For guest users, if no alpha IDs are configured, return empty list
        if (appUser.isGuest() && (alphaIds.isEmpty() || isFollowingTweetUpdate)) {
            Timber.tag("getTweetFeed").d("Guest user: skipping $entry")
            return emptyList()
        }
        
        val params = mutableMapOf<String, Any?>(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "pn" to pageNumber,
            "ps" to pageSize,
            "userid" to if (!appUser.isGuest()) appUser.mid else userIdForGuest,
            "appuserid" to appUser.mid,
            "v4only" to v4Only.toString()
        )
        if (entry == "update_following_tweets") {
            appUser.hostIds?.first()?.let { hostId ->
                params["hostid"] = hostId
            }
        }
        if (entry == "get_tweet_feed" && knownTweets.isNotEmpty()) {
            params["known"] = org.json.JSONArray(knownTweets.keys.toList()).toString()
        }
        
        var lastFailureWasTimeout = false

        // update_following_tweets is a heavy mutation and must not be retried.
        val effectiveMaxRetries = if (entry == "update_following_tweets") 0 else maxRetries

        // Retry logic
        for (attempt in 0..effectiveMaxRetries) {
            try {
                val forceRefresh = attempt > 0
                if (forceRefresh) {
                    // Notify UI about retry attempt
                    onRetry?.invoke(attempt, effectiveMaxRetries)

                    if (lastFailureWasTimeout) {
                        Timber.tag("getTweetFeed").d("🔄 Retry attempt $attempt: using alternate appUser baseUrl: ${appUser.baseUrl}")
                    } else {
                        Timber.tag("getTweetFeed").d("🔄 Retry attempt $attempt: Refreshing appUser's baseUrl")
                        // Refresh appUser's baseUrl on non-timeout retry
                        val refreshedUser = fetchUser(appUser.mid, baseUrl = "")
                        if (refreshedUser != null) {
                            // Update appUser's baseUrl (hproseService is computed from baseUrl)
                            appUser.baseUrl = refreshedUser.baseUrl
                            Timber.tag("getTweetFeed").d("✅ Refreshed appUser baseUrl: ${appUser.baseUrl}")
                        } else {
                            Timber.tag("getTweetFeed").w("⚠️ Failed to refresh appUser baseUrl on retry")
                        }
                    }
                }
                
                val feedService = getTweetFeedService(entry)
                if (isFollowingTweetUpdate) {
                    if (appUser.isGuest()) {
                        return emptyList()
                    }
                    if (!shouldRunHeavyCall(
                            "update_following_tweets:${appUser.mid}",
                            "getTweetFeed"
                        )
                    ) {
                        return emptyList()
                    }
                }
                // The node that supplied these tweets; recorded on each as its comment source.
                var feedNodeUrl: String? = null
                val response = try {
                    if (entry == "get_tweet_feed") {
                        val (feedResponse, servedBy) = runStorageReadFrom<Map<String, Any>>(
                            appUser,
                            entry,
                            params,
                            timeoutMillis = GET_TWEET_FEED_TIMEOUT_MS
                        )
                        feedNodeUrl = servedBy
                        feedResponse
                    } else {
                        feedService?.runMApp<Map<String, Any>>(entry, params)
                    }
                } catch (e: Exception) {
                    Timber.tag("getTweetFeed").e(e, "Exception calling runMApp for getTweetFeed, entry: $entry, appUser: ${appUser.mid} (attempt ${attempt + 1}/${effectiveMaxRetries + 1})")
                    throw e
                }

                // Check success status first
                val success = response?.get("success") as? Boolean
                if (success != true) {
                    val serverMessage = response?.get("message") as? String
                    Timber.tag("getTweetFeed").w("Feed failed: ${serverMessage ?: "Unknown error occurred"} (attempt ${attempt + 1}/${effectiveMaxRetries + 1})")
                    
                    // Throw exception to trigger retry logic for server failures
                    // This allows baseUrl refresh and retry on different nodes
                    throw Exception("Server returned failure: ${serverMessage ?: "Unknown error"}")
                }

                if (entry == "update_following_tweets") {
                    updateCurrentHostFollowingTweetsIfNeeded(response, params)
                }

                // Extract tweets and originalTweets from the new response format
                val tweetsData = orderedTweetRows(response["tweets"] as? List<Map<String, Any>?>)
                val originalTweetsData = response["originalTweets"] as? List<Map<String, Any>?>
                val authorIdsToRefresh = mutableSetOf<MimeiId>()

                // Cache original tweets by authorId
                originalTweetsData?.forEach { originalTweetJson ->
                    if (originalTweetJson != null) {
                        try {
                            val originalTweet = Tweet.from(originalTweetJson)
                            feedNodeUrl?.let { originalTweet.readNodeUrl = it }
                            
                            // IMPORTANT: Set cached author FIRST (immediate, fast)
                            originalTweet.author = TweetCacheManager.getCachedUser(originalTweet.authorId)
                            authorIdsToRefresh.add(originalTweet.authorId)
                            
                            // The background refresh will publish a reactive author update.
                            if (originalTweet.author == null) {
                                Timber.tag("getTweetFeed").w("⚠️ Failed to get author for original tweet ${originalTweet.mid}, authorId: ${originalTweet.authorId}")
                            }
                            
                            TweetCacheManager.saveTweet(originalTweet, originalTweet.authorId)
                        } catch (e: Exception) {
                            Timber.tag("getTweetFeed").e("Error caching original tweet: $e")
                        }
                    }
                }

                // Process main tweets - cache main feed rows under the signed-in user's feed list key.
                val result = tweetsData?.map { tweetJson ->
                    // If the element is null, keep it as null
                    if (tweetJson == null) {
                        null
                    } else if (tweetJson["known"] == true) {
                        val mid = tweetJson["mid"] as? String
                        knownTweets[mid] ?: throw IllegalStateException(
                            "get_tweet_feed returned a stub for $mid, which was not sent as known"
                        )
                    } else {
                        // Try to decode the tweet
                        try {
                            val tweet = Tweet.from(tweetPayload(tweetJson))
                            feedNodeUrl?.let { tweet.readNodeUrl = it }
                            tweet.rowTimestamp = tweetRowTimestamp(tweetJson)
                            
                            // IMPORTANT: Set cached author FIRST (immediate, fast)
                            // This ensures tweets render with cached author data right away
                            // For appUser's tweets, use appUser directly since it's always the most up-to-date
                            if (tweet.authorId == appUser.mid) {
                                tweet.author = appUser
                            } else {
                                tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)
                            }
                            authorIdsToRefresh.add(tweet.authorId)
                            
                            // The background refresh will publish a reactive author update.
                            if (tweet.author == null) {
                                Timber.tag("getTweetFeed").w("⚠️ Failed to get author for tweet ${tweet.mid}, authorId: ${tweet.authorId}")
                            }

                            // Skip private tweets in feed
                            if (tweet.isPrivate) {
                                null
                            } else {
                                updateCachedTweet(tweet, userId = TweetCacheManager.getMainFeedCacheId(appUser.mid))
                                tweet
                            }
                        } catch (e: Exception) {
                            Timber.tag("getTweetFeed").e("Error decoding tweet: $e")
                            null
                        }
                    }
                } ?: emptyList()

                refreshTweetAuthorsInBackground(authorIdsToRefresh, reason = "tweet feed")
                
                // Success! Return the result
                if (attempt > 0) {
                    Timber.tag("getTweetFeed").d("✅ Successfully fetched tweets after retry (attempt ${attempt + 1}/${effectiveMaxRetries + 1})")
                }
                return result
                
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    throw e
                }
                lastFailureWasTimeout = e.hasTimeoutCause()
                val isNetworkError = ErrorMessageUtils.isNetworkError(e)
                
                if (isNetworkError && attempt < effectiveMaxRetries) {
                    if (lastFailureWasTimeout && !isFollowingTweetUpdate) {
                        val switchedRoute = switchAppUserFeedRouteAfterTimeout(appUser.baseUrl)
                        if (!switchedRoute) {
                            Timber.tag("getTweetFeed").w(
                                "Feed timed out and no alternate reachable route was found; not retrying the same address"
                            )
                            throw e
                        }
                    }
                    val delayMs = minOf(5000L, 1000L * (1 shl attempt)) // Exponential backoff: 1s, 2s, 4s
                    if (lastFailureWasTimeout) {
                        Timber.tag("getTweetFeed").d("⏳ Feed operation timeout detected, waiting ${delayMs / 1000}s before retrying alternate route (attempt ${attempt + 1}/${effectiveMaxRetries + 1})")
                    } else {
                        Timber.tag("getTweetFeed").d("⏳ Network error detected, waiting ${delayMs / 1000}s before retry (attempt ${attempt + 1}/${effectiveMaxRetries + 1})")
                    }
                    delay(delayMs.milliseconds)
                    continue
                }
                
                // Log final error
                Timber.tag("getTweetFeed").e("Exception: $e")
                Timber.tag("getTweetFeed").e("❌ STACK TRACE: ${e.stackTraceToString()}")
                
                if (attempt >= effectiveMaxRetries) {
                    Timber.tag("getTweetFeed").e("❌ Feed request failed after ${effectiveMaxRetries + 1} attempt(s)")
                }
                throw e
            }
        }
        
        // All retries exhausted
        return emptyList()
    }

    /**
     * Pick the node that should execute a feed entry.
     *
     * `get_tweet_feed` is a regular read and uses appUser.baseUrl.
     * `update_following_tweets` mutates appUser's followings_tweets, so it must
     * execute on appUser.hostIds[0], the writable/home host. After that call
     * succeeds and returns new tweets, the client makes a second
     * update_following_tweets call on the current/access host so it pulls the
     * updated home state. The feed still merges the first/home response.
     */
    private suspend fun getTweetFeedService(entry: String): HproseService? {
        if (entry != "update_following_tweets") {
            val baseUrl = appUser.baseUrl ?: return null
            return HproseClientPool.getRegularClient(
                baseUrl,
                GET_TWEET_FEED_TIMEOUT_MS
            )
        }

        val hostIds = appUser.hostIds.orEmpty()
        val homeHostId = hostIds.getOrNull(0)

        if (!homeHostId.isNullOrBlank()) {
            val homeService = requireWritableClient(
                appUser,
                "update_following_tweets",
                UPDATE_FOLLOWING_TWEETS_TIMEOUT_MS
            )
            Timber.tag("getTweetFeed").d(
                "Routing update_following_tweets to appUser home host $homeHostId"
            )
            return homeService
        }

        throw IllegalStateException("update_following_tweets failed: appUser has no home host")
    }

    /**
     * A successful health probe does not guarantee that every RPC is usable on
     * that address. After get_tweet_feed times out, try another advertised and
     * reachable address for the same access node. The attempted address is only
     * excluded from this lookup; it is not marked unhealthy or blacklisted.
     */
    private suspend fun switchAppUserFeedRouteAfterTimeout(attemptedBaseUrl: String?): Boolean {
        val accessNodeMid = appUser.hostIds?.getOrNull(1) ?: return false
        if (attemptedBaseUrl.isNullOrBlank()) return false

        val alternateIP = try {
            getHostIP(
                accessNodeMid,
                forceHealthCheck = true,
                excludedIP = attemptedBaseUrl
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("getTweetFeed").w(e, "Alternate feed-route lookup failed")
            null
        } ?: return false
        val alternateBaseUrl = normalizeHealthCheckUrl(alternateIP).removeSuffix("/")
        if (normalizeIPHealthCacheKey(alternateBaseUrl) == normalizeIPHealthCacheKey(attemptedBaseUrl)) {
            return false
        }

        val oldBaseUrl = appUser.baseUrl
        appUser.baseUrl = alternateBaseUrl
        notifyAppUserChanged(oldBaseUrl, appUser.avatar)
        NodePool.updateNodeIP(accessNodeMid, alternateIP)
        TweetCacheManager.saveUser(appUser)
        Timber.tag("getTweetFeed").d(
            "Switched appUser feed route after timeout: $attemptedBaseUrl -> $alternateBaseUrl"
        )
        return true
    }

    /**
     * A route can answer the lightweight health probe and still be unable to serve a
     * real read. Move the user to another advertised address of the same access node
     * without treating the failed address as globally unhealthy.
     */
    private suspend fun switchUserReadRouteAfterFailure(
        user: User,
        attemptedBaseUrl: String?,
        logTag: String
    ): Boolean {
        if (attemptedBaseUrl.isNullOrBlank()) return false
        val accessNodeMid = user.hostIds?.getOrNull(1) ?: return false
        UserRoutes.stopReadingFromWriteHost(user.mid)

        val alternateIP = try {
            getHostIP(
                accessNodeMid,
                forceHealthCheck = true,
                excludedIP = attemptedBaseUrl
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(logTag).w(e, "Alternate user-route lookup failed")
            null
        } ?: return false
        val alternateBaseUrl = normalizeHealthCheckUrl(alternateIP).removeSuffix("/")
        if (normalizeIPHealthCacheKey(alternateBaseUrl) ==
            normalizeIPHealthCacheKey(attemptedBaseUrl)
        ) {
            return false
        }

        val oldBaseUrl = user.baseUrl
        user.baseUrl = alternateBaseUrl
        if (user.mid == appUser.mid) {
            notifyAppUserChanged(oldBaseUrl, user.avatar)
        }
        UserRoutes.confirmReadRoute(user.mid, alternateBaseUrl, user.baseUrl)
        NodePool.updateNodeIP(accessNodeMid, alternateIP)
        TweetCacheManager.saveUser(user)
        Timber.tag(logTag).w(
            "Switched route for ${user.mid} after a read failure: " +
                "$attemptedBaseUrl -> $alternateBaseUrl"
        )
        return true
    }

    /**
     * First call updates appUser.hostIds[0]. If that home update found new
     * tweets, call update_following_tweets again on hostIds[1] so the current
     * host pulls the updated appUser state. The second response is not used; it
     * should contain the same new tweets as the home response.
     */
    private suspend fun updateCurrentHostFollowingTweetsIfNeeded(
        homeResponse: Map<String, Any>,
        params: Map<String, Any?>
    ) {
        val hostIds = appUser.hostIds.orEmpty()
        val homeHostId = hostIds.getOrNull(0)
        val accessHostId = hostIds.getOrNull(1)
        val homeTweets = homeResponse["tweets"] as? List<*> ?: emptyList<Any>()

        if (homeHostId.isNullOrBlank() ||
            accessHostId.isNullOrBlank() ||
            homeHostId == accessHostId ||
            homeTweets.isEmpty()
        ) {
            return
        }

        try {
            val accessIp = getHostIP(accessHostId)
            val accessBaseUrl = accessIp?.let { "http://$it" }
            val accessService = accessBaseUrl?.let {
                storageCompatibleRequestedService(
                    it,
                    appUser,
                    params,
                    timeoutMillis = UPDATE_FOLLOWING_TWEETS_TIMEOUT_MS
                )
            }

            if (accessService == null) {
                Timber.tag("getTweetFeed").w(
                    "Could not resolve access host $accessHostId after update_following_tweets"
                )
                return
            }

            val accessResponse = accessService.runMApp<Map<String, Any>>(
                "update_following_tweets",
                params + ("homeupdated" to rpcBool(true))
            )
            val success = accessResponse?.get("success") as? Boolean
            if (success != true) {
                val serverMessage = accessResponse?.get("message") as? String
                Timber.tag("getTweetFeed").w(
                    "Current host update_following_tweets failed after home update: ${serverMessage ?: "Unknown error"}"
                )
                return
            }

            Timber.tag("getTweetFeed").d(
                "Updated current host $accessHostId from home host $homeHostId after ${homeTweets.size} new tweets"
            )
        } catch (e: Exception) {
            Timber.tag("getTweetFeed").w(
                e,
                "Failed to update current host $accessHostId from home host $homeHostId"
            )
        }
    }

    /**
     * Load tweets of a specific user by rank.
     * Handles null elements in the response list and preserves their positions.
     * */
    suspend fun getTweetsByUser(
        user: User,
        pageNumber: Int = 0,
        pageSize: Int = 5,
        entry: String = "get_tweets_by_user"
    ): List<Tweet?> {
        if (!isOnline.value) {
            Timber.tag("getTweetsByUser").d("Offline: skipping network call")
            throw IllegalStateException("Cannot load profile tweets while offline")
        }
        var activeUser = user
        var refreshedRoute = false
        var retriedSameRouteAfterTimeout = false
        var usedAlternateAfterTimeout = false
        val initiallyAttemptedBaseUrl = UserRoutes.readRoute(user.mid) ?: user.baseUrl

        while (true) {
            try {
            val params = mapOf(
                "aid" to appId,
                "ver" to "last",
                "userid" to activeUser.mid,
                "pn" to pageNumber,
                "ps" to pageSize,
                "appuserid" to appUser.mid,
                "v4only" to v4Only.toString()
            )
            
            if (activeUser.hproseService == null) {
                Timber.tag("getTweetsByUser").e("❌ user.hproseService is NULL! Cannot fetch tweets")
                throw IllegalStateException("Profile client is not initialized for ${activeUser.mid}")
            }
            
            var profileNodeUrl: String? = null
            val response = try {
                val (profileResponse, servedBy) = runStorageReadFrom<Map<String, Any>>(activeUser, entry, params)
                profileNodeUrl = servedBy
                profileResponse
            } catch (e: Exception) {
                Timber.tag("getTweetsByUser").e(e, "❌ Exception calling runMApp for getTweetsByUser, userId: ${activeUser.mid}")
                throw e
            }
            
            Timber.tag("getTweetsByUser").d("🔍 Response received: ${response != null}")

            // Check success status first
            val success = response?.get("success") as? Boolean
            if (success != true) {
                val serverMessage = response?.get("message") as? String
                Timber.tag("getTweetsByUser")
                    .e("Tweets loading failed for user ${activeUser.mid}: ${serverMessage ?: "Unknown error occurred"}")

                throw IllegalStateException(serverMessage ?: "Profile tweet request failed")
            }

            // Extract tweets and originalTweets from the new response format
            val tweetsData = orderedTweetRows(response["tweets"] as? List<Map<String, Any>?>)
            val originalTweetsData = response["originalTweets"] as? List<Map<String, Any>?>
            val authorIdsToRefresh = mutableSetOf<MimeiId>()

            // Cache original tweets by authorId
            originalTweetsData?.forEach { originalTweetJson ->
                if (originalTweetJson != null) {
                    try {
                        val originalTweet = Tweet.from(originalTweetJson)
                        profileNodeUrl?.let { originalTweet.readNodeUrl = it }
                        
                        // IMPORTANT: Set cached author FIRST (immediate, fast)
                        // For appUser's tweets, use appUser directly since it's always the most up-to-date
                        if (originalTweet.authorId == appUser.mid) {
                            originalTweet.author = appUser
                        } else {
                            originalTweet.author = TweetCacheManager.getCachedUser(originalTweet.authorId)
                        }
                        authorIdsToRefresh.add(originalTweet.authorId)
                        
                        // Log warning if author is still null
                        if (originalTweet.author == null) {
                            Timber.tag("getTweetsByUser").w("⚠️ Failed to get author for original tweet ${originalTweet.mid}, authorId: ${originalTweet.authorId}")
                        }
                        
                        TweetCacheManager.saveTweet(
                            originalTweet,
                            originalTweet.authorId,
                            saveAuthor = false
                        )
                        Timber.tag("getTweetsByUser")
                            .d("Cached original tweet: ${originalTweet.mid}")
                    } catch (e: Exception) {
                        Timber.tag("getTweetsByUser").e(e, "Error caching original tweet")
                    }
                }
            }

            val result = tweetsData?.map { tweetJson ->
                // If the element is null, keep it as null
                        if (tweetJson == null) {
                    null
                } else {
                    // Try to decode the tweet
                    try {
                        val tweet = Tweet.from(tweetPayload(tweetJson))
                        profileNodeUrl?.let { tweet.readNodeUrl = it }
                        tweet.rowTimestamp = tweetRowTimestamp(tweetJson)

                        tweet.author = activeUser
                        // Note: originalTweet is no longer loaded here, it will be loaded on-demand in the UI
                        // Cache all tweets by their authorId
                        updateCachedTweet(
                            tweet,
                            userId = tweet.authorId,
                            saveAuthor = false
                        )
                        tweet
                    } catch (e: Exception) {
                        Timber.tag("getTweetsByUser").e(e, "Error decoding tweet")
                        null
                    }
                }
            } ?: emptyList()

            Timber.tag("getTweetsByUser")
                .d("Received ${tweetsData?.size ?: 0} tweets (${result.filterNotNull().size} valid) and ${originalTweetsData?.size ?: 0} original tweets for user: ${activeUser.mid}")

            refreshTweetAuthorsInBackground(authorIdsToRefresh, reason = "profile tweet list")
            NodePool.updateFromUser(activeUser)
            return result
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // The iOS path gives a freshly resolved or alternate route one attempt.
            // Do not restart the original recovery ladder from that new destination.
            if (refreshedRoute || usedAlternateAfterTimeout) {
                Timber.tag("getTweetsByUser").e(
                    "Error fetching tweets for user after route refresh: ${activeUser.mid}: ${e.message}"
                )
                throw e
            }

            if (e.hasTimeoutCause()) {
                if (!retriedSameRouteAfterTimeout) {
                    Timber.tag("getTweetsByUser").w(e, "Tweet fetch timed out for ${activeUser.mid}; retrying same route once")
                    retriedSameRouteAfterTimeout = true
                    continue
                }
                if (!usedAlternateAfterTimeout && switchUserReadRouteAfterFailure(
                        activeUser,
                        initiallyAttemptedBaseUrl,
                        "getTweetsByUser"
                    )
                ) {
                    usedAlternateAfterTimeout = true
                    continue
                }
                Timber.tag("getTweetsByUser").w(e, "Tweet fetch timed out again for ${activeUser.mid}; no alternate route is available")
                throw e
            }

            Timber.tag("getTweetsByUser").w(e, "Tweet fetch failed for ${activeUser.mid}; resolving fresh route and retrying once")
            val refreshedUser = fetchUser(
                activeUser.mid,
                baseUrl = "",
                maxRetries = 2,
                forceRefresh = true
            )
            if (refreshedUser == null || refreshedUser.baseUrl.isNullOrBlank()) {
                Timber.tag("getTweetsByUser").e("Route refresh failed for ${activeUser.mid}; keeping existing profile tweets")
                throw e
            }
            activeUser = refreshedUser
            refreshedRoute = true
        }
    }
    }

    /**
     * Get core data of the tweet. Do Not fetch its original tweet if there is any.
     * Let the caller to decide if go further on the tweet hierarchy.
     * Fetch a tweet by ID
     * */
    /**
     * Get tweet from the current provider of the tweet.
     * 
     * This function retrieves tweet data from the current provider node, which may not be the most
     * up-to-date version. It does NOT sync data from the author's host node. Use this for fetching
     * original tweets in retweets/quoted tweets where you just need the tweet data quickly.
     * 
     * For the latest data, use [refreshTweet] instead, which syncs from the author's host before retrieving.
     *
     * @param tweetId The ID of the tweet to retrieve
     * @param authorId The ID of the tweet's author
     * @return The tweet object, or null if not found
     */
    suspend fun fetchTweet(
        tweetId: MimeiId,
        authorId: MimeiId,
        originalReadNodeUrl: String? = null
    ): Tweet? {
        if (TweetCacheManager.isTweetDeleted(tweetId)) return null

        if (!isOnline.value) {
            Timber.tag("fetchTweet").d("Offline: skipping")
            return null
        }
        // Check if tweet is blacklisted
        if (isReliabilityBlacklistedTweet(tweetId)) {
            Timber.tag("fetchTweet").d("Tweet $tweetId is blacklisted, returning null")
            return null
        }

        return try {
            // Check cache first using TweetCacheManager
            val cachedTweet = TweetCacheManager.getCachedTweet(tweetId)
            if (cachedTweet != null) {
                // The caller observes the returned Tweet reference, not later field mutations.
                // Resolve a missing author before returning so embedded tweets render reliably.
                if (cachedTweet.author == null) {
                    cachedTweet.author = TweetCacheManager.getCachedUser(authorId) ?: fetchUser(authorId)
                }

                refreshTweetAuthorsInBackground(
                    setOf(authorId),
                    reason = "cached tweet detail"
                )

                return cachedTweet
            }

            val entry = "get_tweet"
            val params = mapOf(
                "aid" to appId,
                "ver" to "last",
                "version" to "v2",
                "tweetid" to tweetId,
                "appuserid" to appUser.mid
            )

            // Get cached author for immediate use
            val cachedAuthor = TweetCacheManager.getCachedUser(authorId)
            val authorForApi = if (originalReadNodeUrl == null) fetchUser(authorId) ?: cachedAuthor
            else cachedAuthor ?: getUserInstance(authorId)

            var servedBy: String? = null
            val rawResponse = try {
                authorForApi?.let { owner ->
                    val requiredFormat = Tweet.findInstance(tweetId)?.storageFormat
                    val (raw, node) = if (originalReadNodeUrl == null) {
                        runStorageReadFrom<Map<String, Any>>(owner, entry, params, requiredFormat)
                    } else {
                        val service = storageCompatibleRequestedService(originalReadNodeUrl, owner, params, requiredFormat)
                        service.runMApp<Map<String, Any>>(entry, params) to originalReadNodeUrl
                    }
                    servedBy = node
                    raw
                }
            } catch (e: Exception) {
                Timber.tag("fetchTweet").e(e, "Exception calling runMApp for fetchTweet, tweetId: $tweetId, authorId: $authorId")
                throw e
            }
            val tweetData = unwrapV2Response<Map<String, Any>>(rawResponse)
            tweetData?.let {
                if (TweetCacheManager.isTweetDeleted(tweetId)) return null

                // Record successful access
                recordReliabilitySuccessTweet(tweetId)

                Tweet.from(it).apply {
                    readNodeUrl = servedBy
                    // Attach the author before returning; Compose will not observe a later
                    // mutation of this plain Tweet property from a background coroutine.
                    this.author = authorForApi

                    // Cache tweet by authorId, not appUser.mid
                    TweetCacheManager.saveTweet(
                        this,
                        userId = authorId
                    )
                }
            }
        } catch (e: Exception) {
            // Record failed access
            recordReliabilityFailureTweet(tweetId)

            Timber.tag("fetchTweet").e("Error fetching tweet: $tweetId, author: $authorId")
            Timber.tag("fetchTweet").e("Exception: $e")

            null
        }
    }

    /**
     * Update cached but keep its timestamp when it was cached.
     * @param userId The user ID to cache under. Defaults to tweet.authorId
     * */
    fun updateCachedTweet(
        tweet: Tweet,
        userId: MimeiId? = null,
        saveAuthor: Boolean = true
    ) {
        val cacheUserId = userId ?: tweet.authorId
        TweetCacheManager.updateCachedTweet(tweet, cacheUserId, saveAuthor)
    }

    /**
     * Refresh tweet by syncing from author's host and retrieving the latest data.
     * 
     * This function not only retrieves the tweet but also updates the current provider's data to match
     * the host of the author (where the tweet is actually written to). This ensures you get the most
     * up-to-date version of the tweet, including any recent changes or updates.
     * 
     * Use this in detail views where you need the latest data. For quick retrieval of original tweets
     * in retweets/quoted tweets, use [fetchTweet] instead.
     * 
     * Called when the given tweet is visible in a detail view.
     *
     * @param tweetId The ID of the tweet to refresh
     * @param authorId The ID of the tweet's author
     * @return The refreshed tweet object, or null if not found
     */
    @Suppress("SENSELESS_COMPARISON")
    /**
     * READ a tweet from the author's read node (hostIds[1]). If a detail read
     * misses there, discover the tweet ID's own providers and try them once.
     *
     * Mirrors iOS `HproseInstance.getTweet(bypassCache:)`. Used by the detail-view
     * READ path on screen-open and pull-to-refresh. Does NOT trigger cross-node
     * `refresh_tweet` sync work — use `refreshTweet()` for that (the SYNC path).
     *
     * - When `bypassCache` is false and a cached tweet exists, the cached value
     *   is returned immediately.
     * - When `bypassCache` is true (the detail-view case), always hits the
     *   server. Author discovery remains first because its larger provider set
     *   resolves faster; tweet-provider discovery is the bounded fallback.
     */
    suspend fun getTweet(
        tweetId: MimeiId?,
        authorId: MimeiId?,
        bypassCache: Boolean = false,
        resolvedAuthor: User? = null,
        storageAuthorId: MimeiId? = null
    ): Tweet? {
        if (!isOnline.value) {
            Timber.tag("getTweet").d("Offline: skipping")
            return null
        }
        if (tweetId == null || authorId == null) return null
        if (TweetCacheManager.isTweetDeleted(tweetId)) return null

        // A user-triggered detail read gets one bounded recovery attempt even when
        // an older route failure put this tweet on the reliability blacklist.
        if (isReliabilityBlacklistedTweet(tweetId) && !bypassCache) {
            Timber.tag("getTweet").d("Tweet $tweetId blacklisted, returning cached")
            return TweetCacheManager.getCachedTweet(tweetId)
        }

        if (!bypassCache) {
            TweetCacheManager.getCachedTweet(tweetId)?.let { cached ->
                if (cached.author == null) {
                    cached.author = TweetCacheManager.getCachedUser(authorId) ?: fetchUser(authorId)
                }
                refreshTweetAuthorsInBackground(
                    setOf(authorId),
                    reason = "cached tweet detail"
                )
                return cached
            }
        }

        return try {
            val cached = Tweet.findInstance(tweetId) ?: TweetCacheManager.getCachedTweet(tweetId)
            val commentOwnerId = commentStorageAuthorId(cached, storageAuthorId)
            if (commentOwnerId != null) {
                return readCommentAtRoot(tweetId, authorId, commentOwnerId, cached?.storageFormat)
            }
            val author = (resolvedAuthor
                ?: if (bypassCache) fetchUserForDetail(authorId)
                else TweetCacheManager.getCachedUser(authorId) ?: fetchUser(authorId))
                ?: run {
                    Timber.tag("getTweet").w("No author for tweetId=$tweetId, authorId=$authorId")
                    return null
                }
            if (author.hproseService == null) {
                Timber.tag("getTweet").w("No author service for tweetId=$tweetId, authorId=$authorId")
                return null
            }

            val params = mutableMapOf<String, Any>(
                "aid" to appId,
                "ver" to "last",
                "version" to "v2",
                "tweetid" to tweetId,
                "appuserid" to appUser.mid
            )
            // Opening a detail view lets the access node become a provider when it
            // is neither the author's root host nor already serving the tweet.
            // On a local miss the server uses the storage owner's root for the pull.
            if (bypassCache) {
                params["fromdetailview"] = rpcBool(true)
                author.hostIds?.firstOrNull()?.let { params["authorhostid"] = it }
            }

            val requiredFormat = Tweet.findInstance(tweetId)?.storageFormat
                ?: TweetCacheManager.getCachedTweet(tweetId)?.storageFormat
            var initialFailure: Exception? = null
            var authorRouteNode: String? = null
            val authorRouteData = try {
                val (raw, servedBy) = runStorageReadFrom<Any>(author, "get_tweet", params, requiredFormat)
                authorRouteNode = servedBy
                unwrapV2Response<Map<String, Any>>(raw)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                initialFailure = e
                Timber.tag("getTweet").d(e, "Author route failed for $tweetId")
                null
            }

            if (authorRouteData != null) {
                if (TweetCacheManager.isTweetDeleted(tweetId)) return null
                recordReliabilitySuccessTweet(tweetId)
                return publishDetailTweet(authorRouteData, author, authorRouteNode)
            }

            // User-provider discovery is intentionally first because it is much
            // faster. A new tweet may not have propagated to that access node yet;
            // only then discover the tweet's own smaller provider set and try once.
            if (bypassCache) {
                val fallback = fetchTweetFromProviders(
                    tweetId = tweetId,
                    author = author,
                    params = params,
                    requiredFormat = requiredFormat,
                    excludedRoutes = setOf(normalizeIPHealthCacheKey(author.baseUrl.orEmpty()))
                )
                if (fallback != null) {
                    if (TweetCacheManager.isTweetDeleted(tweetId)) return null
                    recordReliabilitySuccessTweet(tweetId)
                    return publishDetailTweet(fallback.tweetData, author, fallback.readNodeUrl)
                }
            }

            initialFailure?.let { Timber.tag("getTweet").d(it, "Tweet-provider fallback also failed for $tweetId") }
            Timber.tag("getTweet").d("Tweet not found after author and tweet-provider reads: $tweetId")
            recordReliabilityFailureTweet(tweetId)
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            recordReliabilityFailureTweet(tweetId)
            Timber.tag("getTweet").e(e, "Error fetching tweet $tweetId")
            null
        }
    }

    private suspend fun publishDetailTweet(
        data: Map<String, Any>,
        author: User,
        readNodeUrl: String?,
        storageAuthor: User? = null
    ): Tweet {
        val tweet = Tweet.replaceFromDetail(data, author, readNodeUrl)
        if (storageAuthor != null) tweet.interactionHostAuthor = storageAuthor
        TweetCacheManager.saveTweet(tweet, author.mid)
        TweetNotificationCenter.post(TweetEvent.TweetUpdated(tweet))
        return tweet
    }

    private suspend fun commentParentAuthorId(parentId: MimeiId, servingNode: String?): MimeiId {
        val cached = Tweet.findInstance(parentId) ?: TweetCacheManager.getCachedTweet(parentId)
        cached?.authorId?.takeIf { it.isNotBlank() }?.let { return it }

        val client = servingNode?.let { HproseClientPool.getRegularClient(it, 15_000) }
            ?: error("Parent tweet $parentId is not available")
        val response = client.runMApp<Any>(
            "get_tweet",
            mapOf("aid" to appId, "ver" to "last", "version" to "v2",
                "tweetid" to parentId, "appuserid" to appUser.mid)
        )
        val parent = unwrapV2Response<Map<String, Any>>(response)
        check(parent?.get("mid") == parentId) { "Parent tweet $parentId is not available" }
        return (parent?.get("authorId") as? String)?.takeIf { it.isNotBlank() }
            ?: error("Parent tweet $parentId has no author")
    }

    private suspend fun commentStorageAuthorId(tweet: Tweet?, knownAuthorId: MimeiId?): MimeiId? {
        knownAuthorId?.takeIf { it.isNotBlank() }?.let { return it }
        tweet?.interactionHostAuthor?.mid?.let { return it }
        // Older standalone quote posts may carry a parent ID. Their original
        // reference does not make them a child stored on somebody else's node.
        if (tweet == null || tweet.originalTweetId != null) return null
        val parentId = tweet.parentTweetId ?: return null
        check(parentId != tweet.mid) { "Invalid parent reference for ${tweet.mid}" }
        return tweet.savedParentTweet?.authorId ?: commentParentAuthorId(parentId, tweet.readNodeUrl)
    }

    private suspend fun readCommentAtRoot(
        tweetId: MimeiId,
        authorId: MimeiId,
        storageAuthorId: MimeiId,
        requiredFormat: String?,
        refresh: Boolean = false
    ): Tweet? {
        val storageAuthor = getUserInstance(storageAuthorId).takeIf { !it.hostIds?.firstOrNull().isNullOrBlank() }
            ?: TweetCacheManager.getCachedUser(storageAuthorId)?.takeIf { !it.hostIds?.firstOrNull().isNullOrBlank() }
            ?: fetchUser(storageAuthorId)
            ?: error("Parent author $storageAuthorId is not available")
        val hostId = storageAuthor.hostIds?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: error("Parent author $storageAuthorId has no root")
        val address = getHostIP(hostId, v4Only = "false", usePool = false)
            ?: error("Cannot resolve comment storage root $hostId")
        val root = User.resolvedNodeUrl(address)
        val params = mutableMapOf(
            "aid" to appId, "ver" to "last", "version" to "v2",
            "tweetid" to tweetId, "appuserid" to appUser.mid
        )
        val entry = if (refresh) {
            params["hostid"] = hostId
            "refresh_tweet"
        } else {
            "get_tweet"
        }
        val client = storageCompatibleRequestedService(root, storageAuthor, params, requiredFormat)
        val record = unwrapV2Response<Map<String, Any>>(client.runMApp<Any>(entry, params)) ?: return null
        check(record["mid"] == tweetId && record["authorId"] == authorId) { "Unexpected comment record for $tweetId" }
        if (TweetCacheManager.isTweetDeleted(tweetId)) return null

        val writer = TweetCacheManager.getCachedUser(authorId) ?: getUserInstance(authorId)
        refreshTweetAuthorsInBackground(setOf(authorId), reason = "comment detail")
        recordReliabilitySuccessTweet(tweetId)
        return publishDetailTweet(record, writer, normalizedServerBaseUrl(root), storageAuthor)
    }

    suspend fun refreshTweet(
        tweetId: MimeiId?,
        authorId: MimeiId?,
        storageAuthorId: MimeiId? = null
    ): Tweet? {
        if (!isOnline.value) {
            Timber.tag("refreshTweet").d("Offline: skipping")
            return null
        }
        if (tweetId == null || authorId == null) {
            Timber.tag("refreshTweet").w("Null parameters: tweetId=$tweetId, authorId=$authorId")
            return null
        }
        if (TweetCacheManager.isTweetDeleted(tweetId)) return null

        return try {
            val cached = Tweet.findInstance(tweetId) ?: TweetCacheManager.getCachedTweet(tweetId)
            val commentOwnerId = commentStorageAuthorId(cached, storageAuthorId)
            if (commentOwnerId != null) {
                return readCommentAtRoot(tweetId, authorId, commentOwnerId, cached?.storageFormat, refresh = true)
            }
            if (isReliabilityBlacklistedTweet(tweetId)) {
                Timber.tag("refreshTweet").d("Tweet $tweetId is blacklisted, returning null")
                return null
            }

            // Get cached author for immediate use
            val cachedAuthor = TweetCacheManager.getCachedUser(authorId)
            if (cachedAuthor == null) {
                Timber.tag("refreshTweet").w("⚠️ No cached author available for tweet $tweetId, authorId: $authorId")
            }

            // Try to get fresh author for API call, fallback to cached
            val authorForApi = fetchUser(authorId) ?: cachedAuthor
            if (authorForApi == null) {
                Timber.tag("refreshTweet").w("⚠️ Failed to get any author for tweet $tweetId, authorId: $authorId")
                return null
            }
            val entry = "refresh_tweet"
            val sourceHost = authorForApi.hostIds?.firstOrNull()
            val params = mapOf(
                "aid" to appId,
                "ver" to "last",
                "version" to "v2",
                "tweetid" to tweetId,
                "appuserid" to appUser.mid,
                "userid" to authorId,
                "hostid" to sourceHost.orEmpty()
            )
            var refreshedFrom: String? = null
            val rawResponse = try {
                val requiredFormat = Tweet.findInstance(tweetId)?.storageFormat
                    ?: TweetCacheManager.getCachedTweet(tweetId)?.storageFormat
                if (authorId == appUser.mid) {
                    // The user's own post is read from their root, which has nothing to refresh from.
                    val (raw, servedBy) = runStorageReadFrom<Map<String, Any>>(authorForApi, entry, params, requiredFormat)
                    refreshedFrom = servedBy
                    raw
                } else {
                    val baseUrl = UserRoutes.readRoute(authorForApi.mid) ?: authorForApi.baseUrl
                        ?: throw IllegalStateException("No refresh route for $authorId")
                    refreshedFrom = normalizedServerBaseUrl(baseUrl)
                    storageCompatibleRequestedService(baseUrl, authorForApi, params, requiredFormat)
                        .runMApp<Map<String, Any>>(entry, params)
                }
            } catch (e: Exception) {
                Timber.tag("refreshTweet").e(e, "Exception calling runMApp for refresh_tweet, tweetId: $tweetId, authorId: $authorId")
                throw e
            }
            
            // Unwrap v2 response format: {success: true, data: result} or {success: false, message: "..."}
            val tweetData = if (rawResponse != null && rawResponse.containsKey("success")) {
                val success = when (val successValue = rawResponse["success"]) {
                    is Boolean -> successValue
                    is Int -> successValue != 0
                    else -> false
                }
                if (success) {
                    rawResponse["data"] as? Map<String, Any> ?: rawResponse
                } else {
                    null
                }
            } else {
                rawResponse
            }
            
            tweetData?.let {
                if (TweetCacheManager.isTweetDeleted(tweetId)) return null
                recordReliabilitySuccessTweet(tweetId)
                publishDetailTweet(it, authorForApi, refreshedFrom)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Record failed access
            recordReliabilityFailureTweet(tweetId)

            Timber.tag("refreshTweet").e("Error refreshing tweet: $tweetId, author: $authorId")
            Timber.tag("refreshTweet").e("Exception: $e")

            null
        }
    }

    private fun registerNetworkCallback() {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
        // Set initial state
        val network = cm.activeNetwork
        val caps = if (network != null) cm.getNetworkCapabilities(network) else null
        _isOnline.value = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        Timber.tag("Network").d("Initial online state: ${_isOnline.value}")

        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                _isOnline.value = true
                Timber.tag("Network").d("Network available")
            }
            override fun onLost(network: android.net.Network) {
                _isOnline.value = false
                Timber.tag("Network").d("Network lost")
                // Stop all video players to prevent futile network retries
                VideoManager.stopAllVideos()
            }
        })
    }

    suspend fun loadCachedTweets(
        startRank: Int,  // earlier in time, therefore smaller timestamp
        count: Int,
    ): List<Tweet> = withContext(Dispatchers.IO) {
        return@withContext try {
            val cacheId = TweetCacheManager.getMainFeedCacheId(appUser.mid)
            Timber.tag("loadCachedTweets").d("Loading cached tweets for main feed cache: $cacheId")

            val primaryRows = dao.getCachedTweetsByUser(cacheId, startRank, count)
            val cachedRows = if (primaryRows.isEmpty() && startRank == 0) {
                Timber.tag("loadCachedTweets").d("No rows in $cacheId, trying legacy main feed cache: ${appUser.mid}")
                dao.getCachedTweetsByUser(appUser.mid, startRank, count)
            } else {
                primaryRows
            }

            val tweets = cachedRows.mapNotNull { cachedTweet ->
                val tweet = cachedTweet.originalTweet
                
                // Skip tweets with null authorId (should never happen, but safety check)
                if (tweet.authorId.isEmpty()) {
                    Timber.tag("loadCachedTweets").w("⚠️ Skipping tweet ${tweet.mid} with null/empty authorId")
                    return@mapNotNull null
                }
                // Skip private tweets in mainfeed
                if (tweet.isPrivate) {
                    return@mapNotNull null
                }
                
                // Always populate author from user cache (author field is not serialized with tweet)
                // For appUser's tweets, use appUser directly since it's always the most up-to-date singleton
                if (tweet.authorId == appUser.mid) {
                    tweet.author = appUser
                } else {
                    tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)
                    
                    // If no cached user found, create a skeleton user object as placeholder for offline loading
                    if (tweet.author == null) {
                        tweet.author = getUserInstance(tweet.authorId)
                        Timber.tag("loadCachedTweets").w("Created skeleton user placeholder for tweet ${tweet.mid}, authorId: ${tweet.authorId}")
                    }
                }
                
                tweet
            }
            refreshTweetAuthorsInBackground(
                tweets.map { it.authorId }.toSet(),
                reason = "cached tweet page"
            )
            tweets
        } catch (e: Exception) {
            Timber.tag("loadCachedTweets").e("❌ Error loading cached tweets: $e")
            emptyList()
        }
    }

    /**
     * Load cached tweets for a specific user profile (filtered by authorId)
     * Used for offline loading of user profile tweets
     * 
     * Profiles are keyed by the profile user's mid, independent of the main feed cache.
     */
    suspend fun loadCachedTweetsByAuthor(
        authorId: MimeiId,
        startRank: Int,
        count: Int,
    ): List<Tweet> = withContext(Dispatchers.IO) {
        return@withContext try {
            val tweets = dao.getCachedTweetsByUser(authorId, startRank, count).mapNotNull { cachedTweet ->
                val tweet = cachedTweet.originalTweet
                if (tweet.authorId.isEmpty() || tweet.authorId != authorId) {
                    return@mapNotNull null
                }

                // Comments are authored by their writer but are not top-level
                // profile tweets. This also hides rows polluted by older toggle code.
                if (tweet.parentTweetId != null) {
                    return@mapNotNull null
                }

                // Filter out private tweets unless viewing appUser's own profile
                if (tweet.isPrivate && authorId != appUser.mid) {
                    return@mapNotNull null
                }

                // Always populate author from user cache (author field is not serialized with tweet)
                // For appUser's tweets, use appUser directly since it's always the most up-to-date singleton
                if (tweet.authorId == appUser.mid) {
                    tweet.author = appUser
                } else {
                    tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)

                    // If no cached user found, create a skeleton user object as placeholder for offline loading
                    if (tweet.author == null) {
                        tweet.author = getUserInstance(tweet.authorId)
                    }
                }

                tweet
            }
            refreshTweetAuthorsInBackground(
                tweets.map { it.authorId }.toSet(),
                reason = "cached profile tweet page"
            )
            tweets
        } catch (e: Exception) {
            Timber.tag("loadCachedTweetsByAuthor").e("Error loading cached tweets by author: $e")
            emptyList()
        }
    }

    /**
     * Load cached bookmarks for the app user
     * Bookmarks are cached with special userId to prevent main feed pollution
     */
    suspend fun loadCachedBookmarks(
        pageNumber: Int,
        pageSize: Int
    ): List<Tweet> = withContext(Dispatchers.IO) {
        return@withContext try {
            val bookmarksCacheId = TweetCacheManager.getBookmarksCacheId(appUser.mid)
            Timber.tag("loadCachedBookmarks").d("Loading cached bookmarks from cache ID: $bookmarksCacheId")
            
            TweetCacheManager.loadSavedListCachePage(bookmarksCacheId, pageNumber, pageSize).mapNotNull { cachedTweet ->
                val tweet = cachedTweet.originalTweet
                
                // Skip tweets with null authorId
                if (tweet.authorId.isEmpty()) {
                    Timber.tag("loadCachedBookmarks").w("⚠️ Skipping tweet ${tweet.mid} with null/empty authorId")
                    return@mapNotNull null
                }
                // Populate author from user cache
                if (tweet.authorId == appUser.mid) {
                    tweet.author = appUser
                } else {
                    tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)
                    
                    // If no cached user found, create a skeleton user object
                    if (tweet.author == null) {
                        tweet.author = getUserInstance(tweet.authorId)
                        Timber.tag("loadCachedBookmarks").w("Created skeleton user placeholder for bookmarked tweet ${tweet.mid}, authorId: ${tweet.authorId}")
                    }
                }
                
                tweet.copy().also { displayTweet ->
                    displayTweet.author = tweet.author
                    displayTweet.savedParentTweet = tweet.parentTweetId?.let { TweetCacheManager.getCachedTweet(it) }
                }
            }
        } catch (e: Exception) {
            Timber.tag("loadCachedBookmarks").e("❌ Error loading cached bookmarks: $e")
            emptyList()
        }
    }

    /**
     * Load cached favorites for the app user
     * Favorites are cached with special userId to prevent main feed pollution
     */
    suspend fun loadCachedFavorites(
        pageNumber: Int,
        pageSize: Int
    ): List<Tweet> = withContext(Dispatchers.IO) {
        return@withContext try {
            val favoritesCacheId = TweetCacheManager.getFavoritesCacheId(appUser.mid)
            Timber.tag("loadCachedFavorites").d("Loading cached favorites from cache ID: $favoritesCacheId")
            
            TweetCacheManager.loadSavedListCachePage(favoritesCacheId, pageNumber, pageSize).mapNotNull { cachedTweet ->
                val tweet = cachedTweet.originalTweet
                
                // Skip tweets with null authorId
                if (tweet.authorId.isEmpty()) {
                    Timber.tag("loadCachedFavorites").w("⚠️ Skipping tweet ${tweet.mid} with null/empty authorId")
                    return@mapNotNull null
                }
                // Populate author from user cache
                if (tweet.authorId == appUser.mid) {
                    tweet.author = appUser
                } else {
                    tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)
                    
                    // If no cached user found, create a skeleton user object
                    if (tweet.author == null) {
                        tweet.author = getUserInstance(tweet.authorId)
                        Timber.tag("loadCachedFavorites").w("Created skeleton user placeholder for favorited tweet ${tweet.mid}, authorId: ${tweet.authorId}")
                    }
                }
                
                tweet.copy().also { displayTweet ->
                    displayTweet.author = tweet.author
                    displayTweet.savedParentTweet = tweet.parentTweetId?.let { TweetCacheManager.getCachedTweet(it) }
                }
            }
        } catch (e: Exception) {
            Timber.tag("loadCachedFavorites").e("❌ Error loading cached favorites: $e")
            emptyList()
        }
    }

    /**
     * Increase/decrease the retweetCount of the original tweet mimei.
     * @param originalTweet is the original tweet
     * @param retweetId of the retweet.
     * @param direction to indicate increase or decrease retweet count.
     * @return the updated original tweet.
     * */
    suspend fun updateRetweetCount(
        originalTweet: Tweet,
        retweetId: MimeiId,
        direction: Int = 1
    ): Tweet? {
        if (!isOnline.value) {
            Timber.tag("updateRetweetCount").d("Offline: skipping")
            return null
        }
        val entry = if (direction == 1) "retweet_added" else "retweet_removed"
        val params = mutableMapOf<String, Any?>(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "tweetid" to originalTweet.mid,
            "appuserid" to appUser.mid,
            "retweetid" to retweetId,
            "authorid" to originalTweet.authorId
        )
        return try {
            val author = originalTweet.author ?: fetchUser(originalTweet.authorId)
                ?: throw IllegalStateException("Original tweet author is not available")
            // On a delegating backend the retweeter's own root performs the
            // request and the original author's node is only the target of its
            // delegation.
            val targetUser = if (nodeSupportsEngagementDelegation(author)) appUser else author
            // Both entries key the original's retweet list by retweet id, so they are safe
            // to repeat. Try twice, a second apart, as iOS does: one dropped call would
            // leave the original counting a retweet that no longer exists.
            var response: Map<String, Any>? = null
            for (attempt in 1..RETWEET_COUNT_ATTEMPTS) {
                try {
                    response = unwrapV2Response<Map<String, Any>>(
                        runWrite<Map<String, Any>>(targetUser, "updateRetweetCount", entry, params, TOGGLE_MUTATION_TIMEOUT_MS)
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("updateRetweetCount").w(e, "$entry attempt $attempt/$RETWEET_COUNT_ATTEMPTS failed, tweetId: ${originalTweet.mid}")
                }
                if (response != null) break
                if (attempt < RETWEET_COUNT_ATTEMPTS) delay(1_000L)
            }
            if (response == null) return null
            adoptWriteRouteForReads(author, entry)
            response?.let { Tweet.from(it) }?.also { updated ->
                // The RPC response carries the server's authoritative counts but no author,
                // so fill in presentation state before publishing it — TweetFeedViewModel
                // swaps the list entry wholesale and would otherwise drop the avatar/name.
                updated.author = updated.author ?: originalTweet.author ?: author
                updated.content = updated.content ?: originalTweet.content
                updated.attachments = updated.attachments ?: originalTweet.attachments

                // Publish so every screen showing the original picks up the new count:
                // feed, detail and profile all observe TweetUpdated.
                updateCachedTweet(updated, userId = updated.authorId)
                TweetNotificationCenter.post(TweetEvent.TweetUpdated(updated))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("updateRetweetCount()").e(e)
            null
        }
    }

    class TweetSessionRequiredException : IllegalStateException("Tweet submission requires a valid user session")

    suspend fun uploadTweet(
        tweet: Tweet,
        requestId: String = UUID.randomUUID().toString(),
        quotedCommentId: MimeiId? = null
    ): Tweet? {
        check(isOnline.value) { "No network connection" }
        return try {
            submitTweet(tweet, requestId, quotedCommentId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Timber.tag("uploadTweet").e(e, "Out of memory during tweet upload")
            null
        } catch (e: Exception) {
            Timber.tag("uploadTweet").e(e, "Tweet upload failed")
            null
        }
    }

    internal suspend fun submitTweet(
        tweet: Tweet, requestId: String, quotedCommentId: MimeiId? = null, isNewPost: Boolean = false
    ): Tweet {
        check(isOnline.value) { "No network connection" }
        val entry = if (quotedCommentId == null) "add_tweet" else "retweet_comment"
        val payload = Json.encodeToJsonElement(Tweet.serializer(), tweet).jsonObject
        val originalAuthorHost = tweet.originalAuthorId?.let { authorId ->
            getUserInstance(authorId).hostIds?.firstOrNull()
                ?: TweetCacheManager.getCachedUser(authorId)?.hostIds?.firstOrNull()
        }
        val submitted = if (quotedCommentId == null) payload
        else JsonObject(payload + ("quotedCommentId" to JsonPrimitive(quotedCommentId)))
        // The request ID names this submission so a retry after a lost response
        // resolves the same tweet instead of creating a duplicate.
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "hostid" to (appUser.hostIds?.first() ?: ""),
            "tweet" to submitted.toString(),
            "originalauthorhostid" to originalAuthorHost.orEmpty(),
            "requestid" to "tw-$requestId"
        )
        val reply = if (isNewPost) {
            UploadDeadline(UploadDeadline.JSON_MS).run {
                runWrite<Map<String, Any>>(appUser, "uploadTweet", entry, params, UploadDeadline.JSON_MS)
            }
        } else {
            runWrite<Map<String, Any>>(appUser, "uploadTweet", entry, params, ADD_QUOTE_TIMEOUT_MS)
        }
        val response = unwrapV2Response<Map<String, Any>>(reply)
        val newTweetId = response?.get("mid") as? String ?: run {
            val message = reply?.get("message") as? String
            if (UserSession.isSessionInvalid(reply) || message?.endsWith("is not bound to an identity; sign in again") == true) {
                throw TweetSessionRequiredException()
            }
            error("Tweet submission returned no tweet ID")
        }

        // Read the stored tweet from its root while the access node catches up.
        val commentQuoteId = if (quotedCommentId != null) {
            checkNotNull((response["commentQuoteId"] as? String)?.takeIf { it.isNotBlank() && it != newTweetId }) {
                "Comment retweet returned no generated quote"
            }
        } else null
        adoptWriteRouteForReads(appUser, entry)
        val updatedTweet = if (commentQuoteId != null) {
            Tweet(
                mid = newTweetId,
                authorId = tweet.authorId,
                originalTweetId = commentQuoteId,
                originalAuthorId = tweet.authorId,
                author = appUser,
                isPrivate = tweet.isPrivate
            )
        } else {
            tweet.copy(mid = newTweetId, author = appUser)
        }
        // The original's root records the retweet after add_tweet answers, so a current
        // server sends no confirmed total; count this retweet on the original then.
        val originalCount = (response["originalRetweetCount"] as? Number)?.toInt()
        tweet.originalTweetId?.let { TweetCacheManager.getCachedTweet(it) }?.let { cached ->
            // A new copy: lists compare by equality, so an in-place change can go unseen.
            // The signed-in user now holds a retweet of it, which lights its retweet button.
            val flags = (cached.favorites ?: mutableListOf()).toMutableList()
            while (flags.size <= UserActions.RETWEET) flags.add(false)
            flags[UserActions.RETWEET] = true
            val original = cached.copy(
                retweetCount = originalCount ?: (cached.retweetCount + 1),
                favorites = flags
            )
            updateCachedTweet(original, userId = original.authorId)
            TweetNotificationCenter.post(TweetEvent.TweetUpdated(original))
        }
        if (tweet.originalTweetId == null) {
            TweetNotificationCenter.post(TweetEvent.TweetUploaded(updatedTweet))
        }

        // A confirmed post must not wait for a second network round trip.
        val author = appUser
        suspend fun refreshAuthor() {
            try {
                val refreshedUser = fetchUser(author.mid, author.baseUrl, maxRetries = 1, forceRefresh = true)
                if (refreshedUser != null && !refreshedUser.isGuest() && appUser.mid == author.mid) {
                    User.updateUserInstance(refreshedUser, true)
                    appUser = getInstance(refreshedUser.mid)
                    TweetNotificationCenter.post(TweetEvent.UserDataUpdated(appUser))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("uploadTweet").w(e, "Failed to refresh appUser after upload")
            }
        }
        if (!isNewPost) refreshAuthor()
        else TweetApplication.applicationScope.launch(Dispatchers.IO) { refreshAuthor() }

        Timber.tag("uploadTweet").d("Tweet uploaded: $newTweetId")
        return updatedTweet
    }

    suspend fun delComment(parentTweet: Tweet, commentId: MimeiId, callback: (MimeiId) -> Unit) {
        if (!isOnline.value) {
            Timber.tag("delComment").d("Offline: skipping")
            throw Exception("No network connection")
        }
        val entry = "delete_comment"
        // As with add_comment: on a delegating backend the request goes to the
        // deleter's own root, signed by their session; the param naming the
        // deleter is appuserid on the new contract.
        val params = mutableMapOf<String, Any?>(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "tweetid" to parentTweet.mid,
            "commentid" to commentId,
            "appuserid" to appUser.mid,
            "hostid" to (parentTweet.author?.hostIds?.first() ?: "")
        )
        // Failures propagate: TweetViewModel.deleteComment undoes its optimistic removal
        // only when this throws.
        val parentAuthor = parentTweet.author ?: fetchUser(parentTweet.authorId)
            ?: throw IllegalStateException("Parent tweet author is not available")
        val targetUser = if (nodeSupportsCommentDelegation(parentAuthor)) appUser else parentAuthor
        val rawResponse = try {
            runWrite<Any>(targetUser, "delComment", entry, params, TOGGLE_MUTATION_TIMEOUT_MS)
        } catch (e: Exception) {
            Timber.tag("delComment").e(e, "Exception calling runMApp for delComment, tweetId: ${parentTweet.mid}, commentId: $commentId")
            throw e
        }
        // The backend answers {success: true, commentId, count}, or {success: false,
        // message} for a refused or failed deletion; unwrap yields null for the latter.
        if (unwrapV2Response<Any>(rawResponse) !is Map<*, *>) {
            throw Exception("Failed to delete comment $commentId")
        }

        adoptWriteRouteForReads(parentAuthor, entry)
        // Post notification for successful comment deletion
        TweetNotificationCenter.post(TweetEvent.CommentDeleted(commentId, parentTweet.mid))
        callback(commentId)
    }

    /**
     * Called when appUser clicks the Follow button.
     * @param followedId is the user that appUser is following or unfollowing.
     * */
    suspend fun toggleFollowing(
        followedId: MimeiId,
        isFollowing: Boolean,
        followingId: MimeiId = appUser.mid
    ): Boolean? {
        if (!isOnline.value) {
            Timber.tag("toggleFollowing").d("Offline: skipping")
            throw Exception("No network connection")
        }
        val entry = "toggle_following"
        val targetRoot = getInstance(followedId).hostIds?.firstOrNull()
            ?: TweetCacheManager.getCachedUser(followedId)?.hostIds?.firstOrNull()
        val params = mutableMapOf<String, Any?>(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "followingid" to followedId,
            "userid" to followingId,
            "isfollowing" to rpcBool(isFollowing)
        )
        if (!targetRoot.isNullOrBlank()) params["followingid_hostid"] = targetRoot
        return try {
            // The acting user's root owns the relationship write.
            val actingUser = if (followingId == appUser.mid) {
                appUser
            } else {
                fetchUser(followingId)
                    ?: throw IllegalStateException("Acting user $followingId is not available")
            }
            Timber.tag("toggleFollowing").d("Calling toggle_following: followedId=$followedId, followingId=$followingId, homeHostId=${actingUser.hostIds?.firstOrNull()}")
            Timber.tag("toggleFollowing").d("About to call runMApp with entry=$entry, params=$params")
            val startTime = System.currentTimeMillis()

            // Wrap in try-catch to catch any exceptions from hprose client.
            // runWrite attaches the caller's session when this device holds
            // the acting account's credential.
            val rawResponse = try {
                runWrite<Any>(actingUser, "toggleFollowing", entry, params, TOGGLE_MUTATION_TIMEOUT_MS)
            } catch (e: Throwable) {
                Timber.tag("toggleFollowing").e(e, "Exception thrown by runMApp: ${e.javaClass.simpleName}, message: ${e.message}")
                Timber.tag("toggleFollowing").e(e, "Full exception: $e")
                // Re-throw to be caught by outer catch
                throw e
            }
            
            val duration = System.currentTimeMillis() - startTime
            Timber.tag("toggleFollowing").d("toggle_following completed in ${duration}ms, rawResponse: $rawResponse (type: ${rawResponse?.javaClass?.simpleName})")
            adoptWriteRouteForReads(actingUser, entry)
            
            when (rawResponse) {
                is Boolean -> {
                    // Legacy format: direct boolean response
                    Timber.tag("toggleFollowing").d("toggle_following returned boolean: $rawResponse")
                    rawResponse
                }
                is Map<*, *> -> {
                    val responseMap = rawResponse as? Map<String, Any>
                    // Check for v2 error response
                    if (responseMap?.get("success") == false) {
                        val error = responseMap["message"] as? String ?: "Unknown error"
                        Timber.tag("toggleFollowing").e("Server returned error: $error")
                        null
                    } else {
                        // For v2 API: server returns {success: true, data: {isFollowing: bool}}
                        // Extract isFollowing from the data dictionary
                        when (val data = responseMap?.get("data")) {
                            is Map<*, *> -> {
                                val dataMap = data as? Map<String, Any>
                                val isFollowing = dataMap?.get("isFollowing") as? Boolean
                                if (isFollowing != null) {
                                    Timber.tag("toggleFollowing").d("toggle_following returned v2 format isFollowing: $isFollowing")
                                    isFollowing
                                } else {
                                    Timber.tag("toggleFollowing").e("toggle_following v2 response missing isFollowing field: $dataMap")
                                    null
                                }
                            }
                            is Boolean -> {
                                // Direct boolean in data field
                                Timber.tag("toggleFollowing").d("toggle_following returned boolean in data field: $data")
                                data
                            }
                            else -> {
                                // Try direct isFollowing field in response
                                val isFollowing = responseMap?.get("isFollowing") as? Boolean
                                if (isFollowing != null) {
                                    Timber.tag("toggleFollowing").d("toggle_following returned isFollowing directly: $isFollowing")
                                    isFollowing
                                } else {
                                    Timber.tag("toggleFollowing").e("toggle_following returned Map but couldn't extract isFollowing: $responseMap")
                                    null
                                }
                            }
                        }
                    }
                }
                null -> {
                    Timber.tag("toggleFollowing").w("toggle_following returned null after ${duration}ms - backend may have failed, timed out, or returned undefined")
                    Timber.tag("toggleFollowing").w("This could indicate: 1) Server error/exception, 2) Timeout, 3) Server returned undefined")
                    null
                }
                else -> {
                    Timber.tag("toggleFollowing").e("toggle_following returned unexpected type: ${rawResponse.javaClass.simpleName}, value: $rawResponse")
                    null
                }
            }
        } catch (e: Exception) {
            Timber.tag("toggleFollowing").e(e, "Error calling toggle_following: ${e.message}")
            Timber.tag("toggleFollowing").e(e, "Exception type: ${e.javaClass.simpleName}")
            Timber.tag("toggleFollowing").e(e, "Full stack trace:")
            e.printStackTrace()
            null
        } catch (e: Throwable) {
            // Catch any other throwables (like Errors)
            Timber.tag("toggleFollowing").e(e, "Throwable caught calling toggle_following: ${e.message}")
            Timber.tag("toggleFollowing").e(e, "Throwable type: ${e.javaClass.simpleName}")
            e.printStackTrace()
            null
        }
    }



    /**
     * Send a retweet request to backend and get a new tweet object back.
     * */
    suspend fun retweet(
        tweet: Tweet,
        commentParent: Tweet? = null,
        knownParentId: MimeiId? = null,
        knownParentAuthorId: MimeiId? = null
    ) {
        if (!isOnline.value) {
            Timber.tag("retweet").d("Offline: skipping")
            throw Exception("No network connection")
        }
        try {
            val parent = commentParent ?: tweet.savedParentTweet
            val parentId = parent?.mid ?: knownParentId
                ?: tweet.parentTweetId?.takeIf { tweet.originalTweetId == null }
            val isComment = parentId != null
            check(isComment || (knownParentAuthorId == null && tweet.interactionHostAuthor == null)) {
                "Missing parent for comment ${tweet.mid}"
            }
            val originalAuthorId = if (parentId != null) {
                check(parentId != tweet.mid) { "Invalid parent reference for ${tweet.mid}" }
                parent?.authorId ?: knownParentAuthorId ?: tweet.interactionHostAuthor?.mid
                    ?: commentParentAuthorId(parentId, tweet.readNodeUrl)
            } else tweet.authorId
            val retweet = uploadTweet(
                Tweet(
                    mid = TW_CONST.GUEST_ID,
                    authorId = appUser.mid,
                    originalTweetId = parentId ?: tweet.mid,
                    originalAuthorId = originalAuthorId,
                    title = if (isComment) tweet.title else null,
                    content = if (isComment) tweet.content else null,
                    attachments = if (isComment) tweet.attachments?.map { it.copy(url = null) } else null
                ),
                quotedCommentId = tweet.mid.takeIf { isComment }
            ) ?: throw IllegalStateException("Retweet upload failed")

            // Cache the retweet by its authorId
            updateCachedTweet(retweet, userId = retweet.authorId)

            // Post notification for retweet
            TweetNotificationCenter.post(TweetEvent.TweetRetweeted(tweet, retweet))
        } catch (e: Exception) {
            Timber.tag("retweet").e(e.toString())
            throw e
        }
    }

    private enum class SavedTweetList {
        FAVORITES,
        BOOKMARKS
    }

    private fun savedTweetCacheKey(list: SavedTweetList): MimeiId = when (list) {
        SavedTweetList.FAVORITES -> TweetCacheManager.getFavoritesCacheId(appUser.mid)
        SavedTweetList.BOOKMARKS -> TweetCacheManager.getBookmarksCacheId(appUser.mid)
    }

    private suspend fun resolveSavedTweetStorageAuthor(tweet: Tweet): User {
        tweet.interactionHostAuthor?.let { return it }

        val parentTweetId = tweet.parentTweetId
        if (parentTweetId != null) {
            val parentTweet = TweetCacheManager.getCachedTweet(parentTweetId)
                ?: throw IllegalStateException("Parent tweet $parentTweetId is not available")
            return parentTweet.author ?: fetchUser(parentTweet.authorId)
                ?: throw IllegalStateException("Parent tweet author ${parentTweet.authorId} is not available")
        }

        return tweet.author ?: fetchUser(tweet.authorId)
            ?: throw IllegalStateException("Tweet author ${tweet.authorId} is not available")
    }

    private fun optimisticSavedTweetResult(
        tweet: Tweet,
        list: SavedTweetList,
        wanted: Boolean
    ): Tweet = tweet.copy(
        favorites = tweet.favorites?.toMutableList()
    ).also { updatedTweet ->
        updatedTweet.favoriteOverride = tweet.favoriteOverride
        updatedTweet.bookmarkOverride = tweet.bookmarkOverride
        when (list) {
            SavedTweetList.FAVORITES -> {
                updatedTweet.isFavorite = wanted
                updatedTweet.favoriteOverride = wanted
            }
            SavedTweetList.BOOKMARKS -> {
                updatedTweet.isBookmarked = wanted
                updatedTweet.bookmarkOverride = wanted
            }
        }
    }

    suspend fun toggleFavorite(tweet: Tweet, isFavorite: Boolean): Tweet? =
        toggleSavedTweet(tweet, SavedTweetList.FAVORITES, isFavorite)

    suspend fun toggleBookmark(tweet: Tweet, isBookmarked: Boolean): Tweet? =
        toggleSavedTweet(tweet, SavedTweetList.BOOKMARKS, isBookmarked)

    private suspend fun toggleSavedTweet(tweet: Tweet, list: SavedTweetList, wanted: Boolean): Tweet {
        if (!isOnline.value) throw Exception("No network connection")

        val (entry, userParam, stateParam) = when (list) {
            SavedTweetList.FAVORITES -> Triple("toggle_favorite", "appuserid", "isfavorite")
            SavedTweetList.BOOKMARKS -> Triple("toggle_bookmark", "userid", "isbookmarked")
        }
        val actingUser = appUser
        val capabilityParams = mapOf("aid" to appId, "ver" to "last")
        val ownerUrl = try {
            actingUser.resolveWritableUrl()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(entry).w(e, "Could not resolve the user's root")
            null
        }
        val independent = ownerUrl?.let { url ->
            try {
                storageCapabilities(url, capabilityParams).independentSavedTweetWrites
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(entry).w(e, "Could not check saved-list support on the user's root")
                false
            }
        } == true

        val params = mutableMapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            userParam to actingUser.mid,
            "tweetid" to tweet.mid,
            "userhostid" to actingUser.hostIds?.firstOrNull().orEmpty(),
            stateParam to rpcBool(wanted)
        )

        val nodeUrl: String
        var writeRouteAuthor: User? = null
        if (independent) {
            nodeUrl = checkNotNull(ownerUrl)
            val storageTweet = tweet.parentTweetId?.let { TweetCacheManager.getCachedTweet(it) }
                ?: tweet.takeIf { it.parentTweetId == null }
            val author = tweet.interactionHostAuthor ?: storageTweet?.author
                ?: storageTweet?.authorId?.let { TweetCacheManager.getCachedUser(it) }
            (author?.mid ?: storageTweet?.authorId)?.let { params["authorid"] = it }
            author?.hostIds?.firstOrNull()?.takeIf { it.isNotEmpty() }?.let { params["hostid"] = it }
        } else {
            val authorRoute = try {
                val author = resolveSavedTweetStorageAuthor(tweet)
                val url = author.resolveWritableUrl()
                    ?: throw IllegalStateException("Saved tweet author's writable host is unavailable")
                author to url
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (wanted) throw e
                val removalUrl = ownerUrl ?: actingUser.resolveWritableUrl() ?: throw e
                if (!storageCapabilities(removalUrl, capabilityParams).engagementDelegation) throw e
                null
            }
            val author = authorRoute?.first
            val authorUrl = authorRoute?.second
            val delegates = if (authorUrl != null) {
                try {
                    storageCapabilities(authorUrl, capabilityParams).engagementDelegation
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(entry).w(e, "Capability probe failed; using the old wire form")
                    false
                }
            } else {
                true
            }
            if (author != null) {
                params["authorid"] = author.mid
                author.hostIds?.firstOrNull()?.takeIf { it.isNotEmpty() }?.let { params["hostid"] = it }
            }
            nodeUrl = if (delegates) {
                ownerUrl ?: actingUser.resolveWritableUrl()
                    ?: throw IllegalStateException("Signed-in user's writable host is unavailable")
            } else {
                checkNotNull(authorUrl)
            }
            writeRouteAuthor = author
        }

        val client = HproseClientPool.getWritableClient(nodeUrl, SAVED_TWEET_MUTATION_TIMEOUT_MS)
            ?: throw IllegalStateException("$entry failed: writable client not available for $nodeUrl")
        val rawResponse = runWithSession<Map<String, Any>>(nodeUrl, client, entry, params)
        val response = unwrapV2Response<Map<String, Any>>(rawResponse)
            ?: throw IllegalStateException("$entry returned invalid data")
        writeRouteAuthor?.let { adoptWriteRouteForReads(it, entry) }
        adoptWriteRouteForReads(actingUser, entry)
        @Suppress("UNCHECKED_CAST")
        val updatedUserData = response["user"] as? Map<String, Any>
        if (updatedUserData != null) {
            actingUser.from(updatedUserData)
            TweetCacheManager.saveUser(actingUser)
        }
        val updatedTweet = (response["tweet"] as? Map<String, Any>)?.let { updatedTweetData ->
            Tweet.from(updatedTweetData).also {
                when (list) {
                    SavedTweetList.FAVORITES -> it.favoriteOverride = it.isFavorite
                    SavedTweetList.BOOKMARKS -> it.bookmarkOverride = it.isBookmarked
                }
                it.author = tweet.author ?: TweetCacheManager.getCachedUser(it.authorId)
            }
        }
        val saved = response["saved"] as? Boolean ?: wanted
        val result = updatedTweet ?: if (updatedUserData != null) {
            optimisticSavedTweetResult(tweet, list, saved)
        } else {
            throw IllegalStateException("$entry did not confirm the saved-list change")
        }
        // Recorded only after the reply confirmed the change. Every later server read
        // of this tweet carries the confirmed state, even one from a node whose copy
        // of the viewer's account has not caught up yet.
        Tweet.recordConfirmedSavedFlag(
            actingUser.mid,
            tweet.mid,
            if (list == SavedTweetList.FAVORITES) 0 else 1,
            saved
        )
        Tweet.findInstance(tweet.mid)?.let { cached ->
            when (list) {
                SavedTweetList.FAVORITES -> cached.favoriteOverride = saved
                SavedTweetList.BOOKMARKS -> cached.bookmarkOverride = saved
            }
        }
        if (!saved) {
            TweetCacheManager.removeTweetFromCache(tweet.mid, savedTweetCacheKey(list))
        }
        return result
    }

    /**
     * Load favorite tweets, bookmarks or comments of an user.
     * Handles null elements in the response list and preserves their positions.
     * Caches bookmarks and favorites separately from main feed to prevent pollution.
     * */
    suspend fun getUserTweetsByType(
        user: User,
        type: UserContentType,
        pageNumber: Int = 0,
        pageSize: Int = TW_CONST.PAGE_SIZE
    ): List<Tweet?> {
        if (!isOnline.value) {
            Timber.tag("getUserTweetsByType").d("Offline: skipping")
            return emptyList()
        }
        val entry = "get_user_meta"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "entry" to entry,
            "userid" to user.mid,
            "type" to type.value,
            "pn" to pageNumber,
            "ps" to pageSize,
            "appuserid" to appUser.mid
        )
        return try {
            val rawResponse = try {
                runStorageRead<Any>(user, entry, params)
            } catch (e: Exception) {
                Timber.tag("getUserTweetsByType").e(e, "Exception calling runMApp for getUserTweetsByType, userId: ${user.mid}, type: $type")
                throw e
            }
            val response = orderedTweetRows(unwrapV2Response<List<Map<String, Any>?>>(rawResponse))

            val cacheUserId = savedListCacheId(user.mid, type)
            val isSavedList = type == UserContentType.BOOKMARKS || type == UserContentType.FAVORITES

            // Each response is authoritative for its ranked page of the saved-list cache:
            // clear that page, then store every row at its absolute rank (below), so
            // removed or nullified saved tweets cannot reappear on a cache-first render
            // and pages written by the read-ahead keep their place.
            if (response != null && isSavedList) {
                TweetCacheManager.clearSavedListCachePage(cacheUserId, pageNumber, pageSize)
            }

            response?.mapIndexed { rowIndex, tweetJson ->
                // A missing or unavailable tweet is not shown. Its slot stays null so the
                // page keeps its size, which is how the list knows there are more pages.
                if (tweetJson == null || tweetJson["savedTweetUnavailable"] == true) {
                    null
                } else {
                    // Try to decode the tweet
                    try {
                        val tweet = Tweet.from(tweetPayload(tweetJson))
                        tweet.rowTimestamp = tweetRowTimestamp(tweetJson)
                        var savedParentTweet: Tweet? = null

                        // Membership in the saved list is authoritative even when
                        // the access-node interaction flags are stale.
                        if (user.mid == appUser.mid) {
                            when (type) {
                                UserContentType.BOOKMARKS -> {
                                    tweet.isBookmarked = true
                                    tweet.bookmarkOverride = true
                                }
                                UserContentType.FAVORITES -> {
                                    tweet.isFavorite = true
                                    tweet.favoriteOverride = true
                                }
                                else -> Unit
                            }
                        }

                        // Reuse the existing quote-tweet presentation for a saved
                        // comment, with its immediate parent as embedded context.
                        if ((type == UserContentType.BOOKMARKS || type == UserContentType.FAVORITES)
                            && tweet.parentTweetId != null
                        ) {
                            try {
                                val parentRaw = runStorageRead<Any>(
                                    user,
                                    "get_tweet",
                                    mapOf(
                                        "aid" to appId,
                                        "ver" to "last",
                                        "version" to "v2",
                                        "tweetid" to tweet.parentTweetId!!,
                                        "appuserid" to appUser.mid
                                    ),
                                    tweet.storageFormat
                                )
                                val parentData = unwrapV2Response<Map<String, Any>>(parentRaw)
                                if (parentData != null) {
                                    val parent = Tweet.from(parentData)
                                    parent.author = TweetCacheManager.getCachedUser(parent.authorId)
                                        ?: fetchUser(parent.authorId)
                                    TweetCacheManager.saveTweet(parent, parent.authorId)
                                    savedParentTweet = parent
                                }
                            } catch (e: Exception) {
                                Timber.tag("getUserTweetsByType").w(e, "Parent unavailable for saved comment ${tweet.mid}")
                            }
                        }

                        // IMPORTANT: Set cached author FIRST (immediate, fast)
                        tweet.author = TweetCacheManager.getCachedUser(tweet.authorId)

                        // Then fetch fresh author from server (slow network call)
                        val fetchedAuthor = fetchUser(tweet.authorId)
                        if (fetchedAuthor != null) {
                            tweet.author = fetchedAuthor
                        }

                        // Log warning if author is still null
                        if (tweet.author == null) {
                            Timber.tag("getUserTweetsByType").w("⚠️ Failed to get author for tweet ${tweet.mid}, authorId: ${tweet.authorId}")
                        }

                        // Cache the tweet with appropriate cache ID
                        // Bookmarks and favorites use special cache IDs to prevent main feed pollution
                        if (isSavedList) {
                            TweetCacheManager.saveTweet(
                                tweet,
                                cacheUserId,
                                timeCached = TweetCacheManager.savedListCacheTime(pageNumber, rowIndex, pageSize)
                            )
                        } else {
                            TweetCacheManager.saveTweet(tweet, cacheUserId)
                        }
                        Timber.tag("getUserTweetsByType").d("Cached tweet ${tweet.mid} under userId: $cacheUserId (type: ${type.value})")

                        tweet.copy().also { displayTweet ->
                            displayTweet.author = tweet.author
                            displayTweet.rowTimestamp = tweet.rowTimestamp
                            displayTweet.savedParentTweet = savedParentTweet
                        }
                    } catch (e: Exception) {
                        Timber.tag("getUserTweetsByType").e("Error decoding tweet: $e")
                        null
                    }
                }
            } ?: emptyList()
        } catch (e: Exception) {
            // Rethrow: an empty list here read as "no more entries" to the list view and, for
            // page 0, replaced the saved list with nothing. A failed read is not an empty one.
            Timber.tag("getUserTweetsByType").e(e)
            throw e
        }
    }

    internal fun canModerateTweet(tweet: Tweet, user: User): Boolean =
        !user.isGuest() && user.username == "admin" &&
            (tweet.parentTweetId.isNullOrBlank() || !tweet.originalTweetId.isNullOrBlank())

    suspend fun editTweetAsAdmin(
        tweet: Tweet,
        content: String,
        attachments: List<MimeiFileType>?,
        isPrivate: Boolean?
    ) {
        val admin = appUser
        check(canModerateTweet(tweet, admin)) { "Only admin can moderate a top-level tweet" }

        val delegated = tweet.authorId != admin.mid
        val entry = if (delegated) "admin_mutate_tweet" else "update_tweet"
        val params = mutableMapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "userid" to admin.mid,
            "appuserid" to admin.mid,
            "authorid" to tweet.authorId,
            "tweetid" to tweet.mid,
            "content" to content
        )
        if (delegated) params["action"] = "update"
        if (attachments != null) {
            params["attachments"] = Json.encodeToString(attachments.map { it.copy(url = null) })
        }
        if (isPrivate != null) params["isPrivate"] = isPrivate.toString()
        val raw = runWrite<Map<String, Any>>(admin, "editTweetAsAdmin", entry, params, UPDATE_TWEET_TIMEOUT_MS)
        val response = unwrapV2Response<Map<String, Any>>(raw)
        check(response?.get("mid") == tweet.mid) {
            raw?.get("message") as? String ?: "The server did not confirm the edit"
        }

        publishTweetEdit(tweet) {
            it.content = content
            if (attachments != null) it.attachments = attachments
            if (isPrivate != null) it.isPrivate = isPrivate
        }
        adoptWriteRouteForReads(admin, entry)
    }

    /** Tweets whose privacy change is waiting for the server's reply. */
    private val _privacyUpdates = MutableStateFlow<Set<MimeiId>>(emptySet())
    val privacyUpdates: StateFlow<Set<MimeiId>> = _privacyUpdates.asStateFlow()

    /**
     * Switch the app user's own tweet between public and private.
     *
     * The request flips whatever the server holds, so it is sent once and never
     * retried: a request that timed out may still be applied. The new state is taken
     * from the reply. A second request before the reply would undo the first, so it is
     * ignored; menus disable the item meanwhile through [privacyUpdates].
     */
    suspend fun toggleTweetPrivacy(tweet: Tweet) {
        if (tweet.mid in _privacyUpdates.getAndUpdate { it + tweet.mid }) return
        val author = appUser
        val entry = "toggle_tweet_privacy"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "appuserid" to author.mid,
            "tweetid" to tweet.mid
        )
        try {
            val raw = runWrite<Map<String, Any>>(author, "toggleTweetPrivacy", entry, params)
            val isPrivate = unwrapV2Response<Map<String, Any>>(raw)?.get("isPrivate") as? Boolean
            checkNotNull(isPrivate) {
                raw?.get("message") as? String ?: "The server did not confirm the change"
            }
            publishTweetEdit(tweet) { it.isPrivate = isPrivate }
        } finally {
            _privacyUpdates.update { it - tweet.mid }
        }
        adoptWriteRouteForReads(author, entry)
    }

    /**
     * Applies a change the server confirmed to this device's copies of the tweet.
     * The change goes on a new copy: a list may hold the current one, and editing that in
     * place makes the updated list compare equal to the old, so its row is never redrawn.
     */
    private suspend fun publishTweetEdit(tweet: Tweet, change: (Tweet) -> Unit) {
        val current = Tweet.findInstance(tweet.mid) ?: tweet
        val updated = current.copy().also {
            it.rowTimestamp = current.rowTimestamp
            it.favoriteOverride = current.favoriteOverride
            it.bookmarkOverride = current.bookmarkOverride
            change(it)
        }
        Tweet.replaceInstance(updated)
        updateCachedTweet(updated)
        // The feed never carries private tweets; its saved copy still says public.
        if (updated.isPrivate) {
            TweetCacheManager.removeTweetFromCache(updated.mid, TweetCacheManager.getMainFeedCacheId(appUser.mid))
        }
        TweetNotificationCenter.post(TweetEvent.TweetUpdated(updated))
    }

    /**
     * Direct deletes run on the requesting user's root. Admins delegate
     * permanent deletion of another author's tweet from that same root.
     * @param originalTweetId link captured before the caller evicts the tweet from cache
     * @param originalAuthorId author of that linked tweet
     */
    suspend fun deleteTweet(
        tweetId: MimeiId,
        tweetAuthorId: MimeiId = appUser.mid,
        originalTweetId: MimeiId? = null,
        originalAuthorId: MimeiId? = null
    ): MimeiId {
        if (!isOnline.value) throw IllegalStateException("No network connection")
        val requestUser = appUser
        val isOwnTweet = requestUser.mid == tweetAuthorId
        val delegated = !isOwnTweet && requestUser.username == "admin"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v3",
            "userid" to requestUser.mid,
            "authorid" to tweetAuthorId,
            "tweetid" to tweetId
        )

        val cached = TweetCacheManager.getCachedTweet(tweetId)
        val linkedOriginalId = originalTweetId ?: cached?.originalTweetId
        val linkedOriginalAuthorId = originalAuthorId ?: cached?.originalAuthorId

        suspend fun delete(entry: String, request: Map<String, String>): Map<String, Any>? =
            runWrite(requestUser, "deleteTweet", entry, request, TOGGLE_MUTATION_TIMEOUT_MS)

        var entry = if (delegated) "admin_mutate_tweet" else "delete_tweet"
        var peerUpdateDeferred = false
        val deletedTweetId = try {
            var raw = delete(entry, if (delegated) params + ("action" to "delete") else params)
            if (delegated && raw?.get("success") == false &&
                raw["message"] == "User $tweetAuthorId is not known here"
            ) {
                // With no author route, the admin can still remove the feed entry.
                entry = "delete_tweet"
                raw = delete(entry, params)
            }
            val response = unwrapV2Response<Map<String, Any>>(raw)
            when {
                response?.get("tweetid") == tweetId -> {
                    peerUpdateDeferred = response["peerUpdateDeferred"] == true
                    tweetId
                }
                response == null && isTweetNotFoundDeleteFailure(response = raw) -> tweetId
                else -> throw IllegalStateException(
                    raw?.get("message") as? String ?: "The server did not confirm the deletion"
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTweetNotFoundDeleteFailure(error = e)) throw e
            tweetId
        }

        TweetCacheManager.evictDeletedTweet(deletedTweetId)
        if (entry == "admin_mutate_tweet") {
            // The author's node already deleted the object and unlinked any retweet.
            // Clearing the admin's own lists is a separate, feed-only write.
            TweetApplication.applicationScope.launch(Dispatchers.IO) {
                try {
                    val cleanup = unwrapV2Response<Map<String, Any>>(delete("delete_tweet", params))
                    check(cleanup?.get("tweetid") == tweetId) { "The server did not confirm admin feed cleanup" }
                    adoptWriteRouteForReads(requestUser, "delete_tweet")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("deleteTweet").w(e, "Tweet deleted, but admin feed cleanup failed for $tweetId")
                }
            }
        }
        adoptWriteRouteForReads(requestUser, entry)

        if (!peerUpdateDeferred && isOwnTweet && linkedOriginalId != null && linkedOriginalAuthorId != null) {
            val original = TweetCacheManager.getCachedTweet(linkedOriginalId)
                ?: getTweet(linkedOriginalId, linkedOriginalAuthorId)
            if (original != null) updateRetweetCount(original, tweetId, -1)
        }

        try {
            val refreshed = fetchUser(requestUser.mid, requestUser.baseUrl, maxRetries = 1, forceRefresh = true)
            if (refreshed != null && !refreshed.isGuest() && appUser.mid == requestUser.mid) {
                User.updateUserInstance(refreshed, true)
                appUser = getInstance(refreshed.mid)
                TweetNotificationCenter.post(TweetEvent.UserDataUpdated(appUser))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("deleteTweet").w(e, "Failed to refresh app user after deletion")
        }
        return deletedTweetId
    }

    suspend fun deleteAccount(): Map<String, Any> {
        val entry = "delete_account"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "userid" to appUser.mid
        )
        // Mutation: route through appUser's writable host (hostIds[0]).
        val rawResponse = runWrite<Any>(appUser, "deleteAccount", entry, params, DELETE_ACCOUNT_TIMEOUT_MS)
        return unwrapV2Response<Map<String, Any>>(rawResponse) ?: emptyMap()
    }

    /**
     * Load all comments of a tweet.
     * @param pageNumber
     * Page-by-page comment fetch that mirrors iOS `fetchComments`.
     *
     * Returns `comments`, preserving nil positions for failed parses (so callers
     * can show placeholders if they want); each successful entry has its author
     * resolved. A comment ID that fails to parse here means it either hasn't
     * synced from the author's write node to the read node yet, or is genuinely
     * gone — either way, the server (`get_comments`) now handles cleaning up
     * IDs it can confirm are stale, so the client no longer needs to sync or
     * retry individual comment IDs itself.
     */
    suspend fun fetchComments(
        tweet: Tweet,
        pageNumber: Int = 0,
        pageSize: Int = 20
    ): List<Tweet?> {
        if (!isOnline.value) {
            throw IllegalStateException("Cannot load comments while offline")
        }
        return try {
            // Comments are read from the node that served the parent tweet, not from wherever
            // the author's own route currently points (same rule as iOS and TweetWeb). That
            // node is recorded by the tweet read, so a parent that has not been read yet has
            // no comment source; callers read the tweet first.
            val readNodeUrl = tweet.readNodeUrl
                ?: throw IllegalStateException("Read the parent tweet before loading its comments")
            if (tweet.author == null) {
                if (tweet.authorId == appUser.mid) {
                    tweet.author = appUser
                } else {
                    tweet.author = TweetCacheManager.getCachedUser(tweet.authorId) ?: fetchUser(tweet.authorId)
                }
            }
            // The author is still needed for storage-format negotiation and for the
            // comments' interaction host, but not for routing.
            val owner = tweet.author
                ?: throw IllegalStateException("Cannot resolve comment parent author ${tweet.authorId}")

            val params = mapOf(
                "aid" to appId,
                "ver" to "last",
                "version" to "v2",
                "tweetid" to tweet.mid,
                "appuserid" to appUser.mid,
                "pn" to pageNumber,
                "ps" to pageSize
            )
            val service = storageCompatibleRequestedService(readNodeUrl, owner, params, tweet.storageFormat)
            val raw = runWithSession<Any>(readNodeUrl, service, "get_comments", params)
            val response = checkNotNull(unwrapV2Response<List<Map<String, Any>?>>(raw)) {
                "Invalid comments response"
            }

            val comments = mutableListOf<Tweet?>()
            for (entry in response) {
                if (entry == null) {
                    comments.add(null)
                    continue
                }
                val commentId = entry["mid"] as? String
                val commentAuthorId = entry["authorId"] as? String
                if (commentId.isNullOrBlank() || commentAuthorId.isNullOrBlank()) {
                    Timber.tag("fetchComments").w(
                        "Skipping malformed comment payload in tweet ${tweet.mid}: mid=$commentId, authorId=$commentAuthorId"
                    )
                    comments.add(null)
                    continue
                }
                try {
                    val locallyKnown = Tweet.findInstance(commentId)
                        ?: TweetCacheManager.getCachedTweet(commentId)
                    val favoriteOverride = locallyKnown?.favoriteOverride
                    val bookmarkOverride = locallyKnown?.bookmarkOverride
                    val comment = Tweet.from(entry)
                    // A comment's own replies are read from the node that served it.
                    comment.readNodeUrl = readNodeUrl
                    comment.parentTweetId = tweet.mid
                    favoriteOverride?.let { comment.isFavorite = it }
                    bookmarkOverride?.let { comment.isBookmarked = it }
                    comment.favoriteOverride = favoriteOverride
                    comment.bookmarkOverride = bookmarkOverride
                    comment.interactionHostAuthor = tweet.author
                    comment.author = TweetCacheManager.getUserStateFlow(comment.authorId).value.user
                    comments.add(comment)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Cancellation must not become an unresolved comment row.
                    throw e
                } catch (e: Exception) {
                    Timber.tag("fetchComments").w(
                        "Failed to parse comment in tweet ${tweet.mid}: mid=$commentId, error=${e.message}"
                    )
                    comments.add(null)
                }
            }
            // Return bodies immediately. CommentItem observes the user cache's StateFlow,
            // which fetchUser updates when these independent author lookups finish.
            comments.filterNotNull().groupBy { it.authorId }.forEach { (authorId, rows) ->
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val author = fetchUser(authorId)
                        rows.forEach { it.author = author }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag("fetchComments").w(e, "Comment author lookup failed: $authorId")
                    }
                }
            }
            comments
        } catch (e: kotlinx.coroutines.CancellationException) {
            // CancellationException is an Exception on the JVM, so the general catch
            // below would swallow it and report a cancelled screen as "no comments".
            throw e
        } catch (e: Exception) {
            Timber.tag("fetchComments").e(e, "Error fetching comments for tweet ${tweet.mid}")
            throw e
        }
    }

    /**
     * The mid of "comment" is updated here, used to be null.
     * @Return the updated parent tweet.
     * */
    suspend fun uploadComment(tweet: Tweet, comment: Tweet, requestId: String): Tweet? {
        if (!isOnline.value) {
            Timber.tag("uploadComment").d("Offline: skipping")
            throw Exception("No network connection")
        }
        val entry = "add_comment"
        return try {
            val rawResponse = try {
                val parentAuthor = tweet.author ?: fetchUser(tweet.authorId)
                    ?: throw IllegalStateException("Parent author ${tweet.authorId} is unavailable")
                val parentHostId = parentAuthor.hostIds?.firstOrNull()
                    ?: throw IllegalStateException("Parent author ${tweet.authorId} has no writable host")
                // A backend with commentDelegation takes add_comment on the
                // signed-in user's own root, signed by their session; that node
                // asks the parent author's node to perform the write, so a guest
                // never needs a session anywhere but their own node. An older
                // backend takes the request on the parent author's node, in the
                // old form. The requestid names this submission: a retry after a
                // lost response resolves the same comment instead of creating a
                // duplicate.
                val params = mutableMapOf<String, Any?>(
                    "aid" to appId,
                    "ver" to "last",
                    "version" to "v2",
                    "entry" to entry,
                    "tweetid" to tweet.mid,
                    "comment" to Json.encodeToString(comment),
                    "tweetauthorid" to parentAuthor.mid,
                    "hostid" to parentHostId,
                    "requestid" to "cmt-$requestId"
                )
                val targetUser = if (nodeSupportsCommentDelegation(parentAuthor)) appUser else parentAuthor
                val added = runWrite<Map<String, Any>>(targetUser, "uploadComment", entry, params)
                adoptWriteRouteForReads(parentAuthor, entry)
                added
            } catch (e: Exception) {
                Timber.tag("uploadComment").e(e, "Exception calling runMApp for uploadComment, tweetId: ${tweet.mid}")
                throw e
            }
            val response = unwrapV2Response<Map<String, Any>>(rawResponse)

            if (response != null) {
                // update mid of comment, which was null when passed as argument
                val newCommentId = response["mid"] as? MimeiId ?: comment.mid
                val updatedComment = comment.copy(mid = newCommentId, author = appUser)

                val updatedTweet = tweet.copy(
                    commentCount = (response["count"] as? Number)?.toInt() ?: tweet.commentCount
                )
                // Cache by authorId
                updateCachedTweet(updatedTweet, userId = updatedTweet.authorId)

                // Post notification for successful comment upload
                TweetNotificationCenter.post(
                    TweetEvent.CommentUploaded(
                        updatedComment,
                        updatedTweet
                    )
                )
                updatedTweet
            } else {
                val serverMessage = rawResponse?.get("message") as? String
                Timber.tag("uploadComment").e("Failed to upload comment: ${serverMessage ?: "Unknown error"}")
                null
            }
        } catch (e: Exception) {
            Timber.tag("uploadComment()").e(e)
            null
        }
    }

    fun getMediaUrl(mid: MimeiId?, baseUrl: String?): String? {
        if (mid != null && baseUrl != null) {
            return if (mid.length > 27) {
                "$baseUrl/ipfs/$mid"
            } else {
                "$baseUrl/mm/$mid"
            }
        }
        return null
    }

    // Reliability blacklist typed wrappers (avoid accidental cross-domain usage).
    suspend fun isReliabilityBlacklistedTweet(tweetId: MimeiId): Boolean {
        return BlackList.isBlacklisted(tweetId)
    }

    suspend fun isReliabilityBlacklistedUser(userId: MimeiId): Boolean {
        return BlackList.isBlacklisted(userId)
    }

    suspend fun isReliabilityBlacklistedMedia(mediaId: MimeiId): Boolean {
        return BlackList.isBlacklisted(mediaId)
    }

    suspend fun recordReliabilityFailureTweet(tweetId: MimeiId) {
        BlackList.recordFailure(tweetId)
    }

    suspend fun recordReliabilityFailureUser(userId: MimeiId) {
        BlackList.recordFailure(userId)
    }

    suspend fun recordReliabilityFailureMedia(mediaId: MimeiId) {
        BlackList.recordFailure(mediaId)
    }

    suspend fun recordReliabilitySuccessTweet(tweetId: MimeiId) {
        BlackList.recordSuccess(tweetId)
    }

    suspend fun recordReliabilitySuccessUser(userId: MimeiId) {
        BlackList.recordSuccess(userId)
    }

    suspend fun recordReliabilitySuccessMedia(mediaId: MimeiId) {
        BlackList.recordSuccess(mediaId)
    }

    // Track ongoing user updates to prevent concurrent calls for the same user
    private val ongoingUserUpdates = mutableSetOf<String>()
    private val userUpdateMutex = Mutex()

    /**
     * Given userId, get baseUrl where user data can be accessed.
     * A user mimei may be stored on many nodes.
     *
     * Algorithm based on iOS implementation:
     * 1. Check user cache first (if baseUrl matches appUser.baseUrl)
     * 2. If no baseUrl provided, get provider IP for the user
     * 3. Fetch user data from server using "get_user" entry
     * 4. Handle both user data and provider IP responses
     * 5. Update cache with fetched user data
     *
     * Cache expiration: Users are cached for 30 minutes. Expired users are refreshed from backend.
     * Includes retry logic with exponential backoff for network-related failures.
     */
    /**
     * Performs user update and cache save, handling success and error cases
     * @param userId User ID being fetched
     * @param user User instance to update
     * @param maxRetries Maximum retry attempts
     * @param skipRetryAndBlacklist Skip retry and blacklist logic
     * @param logContext Logging context
     * @param baseUrlHint Hint for cache logic ("" forces refresh, null uses defaults)
     * @return User if successful, null otherwise
     **/
    @Suppress("SENSELESS_COMPARISON")
    private suspend fun performUserUpdate(
        userId: MimeiId,
        user: User,
        maxRetries: Int,
        skipRetryAndBlacklist: Boolean,
        logContext: String = "fetchUser",
        baseUrlHint: String? = null
    ): User? {
        return try {
            val effectiveMaxRetries = if (skipRetryAndBlacklist) 1 else maxRetries
            val fetchSuccess = updateUserFromServerWithRetry(user, effectiveMaxRetries, skipRetryAndBlacklist, baseUrlHint)
            
            if (fetchSuccess && isValidUserData(user)) {
                TweetCacheManager.saveUser(user)
                user
            } else {
                Timber.tag(logContext).w("Failed to fetch valid user data: userId: $userId")
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Propagate cancellation without logging as error
            Timber.tag(logContext).d("Fetch cancelled for userId: $userId")
            throw e
        } catch (e: Exception) {
            Timber.tag(logContext).e(e, "Exception in user update: userId: $userId")
            null
        }
    }

    /**
     * Starts background refresh for expired cached user
     */
    private fun startBackgroundRefresh(
        userId: MimeiId,
        maxRetries: Int,
        skipRetryAndBlacklist: Boolean,
        baseUrlHint: String?
    ) {
        TweetApplication.applicationScope.launch {
            try {
                val userInstance = getUserInstance(userId)
                // Don't overwrite user's baseUrl - keep their cached value
                // baseUrlHint will control whether to force IP resolution
                
                performUserUpdate(userId, userInstance, maxRetries, skipRetryAndBlacklist, "getUser.backgroundRefresh", baseUrlHint)
            } catch (e: Exception) {
                Timber.tag("getUser").e(e, "Background refresh error for userId: $userId")
            } finally {
                userUpdateMutex.withLock {
                    ongoingUserUpdates.remove(userId)
                }
            }
        }
    }

    /**
     * Tweet rows render immediately with cached authors, then use an ordinary get_user
     * read to refresh author data and routing in the background. The centralized route
     * confirmation lease keeps repeated rows from probing the same author continuously.
     */
    fun refreshTweetAuthorsInBackground(userIds: Set<MimeiId>, reason: String) {
        userIds.asSequence()
            .filter { it.isNotBlank() && it != TW_CONST.GUEST_ID }
            .distinct()
            .forEach { userId ->
                TweetApplication.applicationScope.launch(Dispatchers.IO) {
                    try {
                        val cachedUser = TweetCacheManager.getCachedUser(userId)
                        val accessRoute = cachedUser?.baseUrl ?: getUserInstance(userId).baseUrl
                        if (UserRoutes.hasRecentRouteConfirmation(userId, accessRoute)) {
                            return@launch
                        }

                        fetchUser(
                            userId,
                            baseUrl = "",
                            maxRetries = 2,
                            forceRefresh = true
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag("tweetAuthorRefresh")
                            .w(e, "Background author refresh failed for $userId ($reason)")
                    }
                }
            }
    }

    /**
     * Waits for concurrent update to complete with timeout
     * @return The result cached by the owner of the in-flight refresh. Forced callers
     * only accept it when that refresh confirmed the effective route.
     */
    private suspend fun waitForConcurrentUpdate(userId: MimeiId, baseUrl: String?, maxRetries: Int, forceRefresh: Boolean): User? {
        val requiresConfirmedRoute = forceRefresh || baseUrl.isNullOrBlank()
        val maxWaitTime = if (requiresConfirmedRoute) 15_000L else 6_000L
        val startTime = System.currentTimeMillis()
        
        while (true) {
            delay(200.milliseconds)
            
            if (System.currentTimeMillis() - startTime > maxWaitTime) {
                Timber.tag("getUser").w("Timeout waiting for concurrent update to complete for userId: $userId")
                if (requiresConfirmedRoute) {
                    Timber.tag("getUser").w("Route confirmation required; returning null instead of stale cached user for userId: $userId")
                    return null
                }
                return TweetCacheManager.getCachedUser(userId)
                    ?.takeIf { it.username != null }
            }
            
            val isStillUpdating = userUpdateMutex.withLock {
                ongoingUserUpdates.contains(userId)
            }
            
            if (!isStillUpdating) {
                val refreshedUser = TweetCacheManager.getCachedUser(userId)
                    ?.takeIf { it.username != null }
                    ?: getUserInstance(userId).takeIf { it.username != null }
                if (requiresConfirmedRoute) {
                    return refreshedUser?.takeIf {
                        UserRoutes.hasRecentRouteConfirmation(userId, it.baseUrl)
                    }
                }
                return refreshedUser ?: fetchUser(userId, baseUrl, maxRetries, forceRefresh)
            }
        }
    }

    /**
     * Resolve the author for a deep-link detail load, checking the saved route before
     * discovery. Only the deep-link path uses it: a detail opened from a feed already
     * has an author with a working route, so it keeps plain discovery.
     *
     * Discovery goes through the entry node, so a stalled entry node failed a
     * cold-start deep link even when the author's saved route was alive. A profile
     * opens fine on that same route because it probes it first;
     * [validateAndRepairProfileRoute] is that probe (fresh health check, replacement
     * route when it fails). Only an author with no saved route, or none that can be
     * made healthy, falls through to [fetchUserForDetail]. A healthy route is not proof
     * the profile fields are current; profile and feed reads refresh those.
     * Mirrors iOS `HproseInstance.authorForDetail`.
     */
    suspend fun authorForDetail(userId: MimeiId): User? {
        val cached = TweetCacheManager.getCachedUser(userId)
        val hasSavedRoute = cached != null && !cached.username.isNullOrBlank() &&
            !(UserRoutes.readRoute(cached.mid) ?: cached.baseUrl).isNullOrBlank()
        if (cached != null && hasSavedRoute && validateAndRepairProfileRoute(cached)) {
            return cached
        }
        return fetchUserForDetail(userId)
    }

    /**
     * Resolve a detail-page author by racing actual get_user reads in batches of
     * three. Cached content is rendered by the ViewModel before this starts and is
     * not treated as proof that its old route still serves the author.
     */
    suspend fun fetchUserForDetail(userId: MimeiId): User? {
        val candidates = getProviderCandidatesForDetail(userId)
        if (candidates.isEmpty()) return null
        val winningRoute = raceUserRoutes(getUserInstance(userId), candidates)
        if (winningRoute == null) {
            recordReliabilityFailureUser(userId)
            return null
        }

        val user = getUserInstance(userId)
        setUserBaseUrlForRequest(user, winningRoute.baseUrl)
        processUserDataResponse(user, winningRoute.userData, skipRetryAndBlacklist = false)
        UserRoutes.confirmReadRoute(user.mid, winningRoute.baseUrl, user.baseUrl)
        user.hostIds?.getOrNull(1)?.let { accessNodeMid ->
            NodePool.updateNodeIP(
                accessNodeMid,
                winningRoute.baseUrl.removePrefix("http://").removePrefix("https://")
            )
        }
        TweetCacheManager.saveUser(user)
        return user
    }

    /** Resolve the image owner's route without changing the account's read or write routing. */
    internal suspend fun resolveImageOwnerRoute(userId: MimeiId, suppliedBaseUrl: String?): String? {
        if (!isOnline.value) return null
        val owner = TweetCacheManager.getCachedUser(userId) ?: getUserInstance(userId)
        val knownRoutes = listOfNotNull(owner.baseUrl, suppliedBaseUrl, UserRoutes.readRoute(userId))
            .filter { it.isNotBlank() }
            .distinctBy(::normalizeIPHealthCacheKey)
        val previousAppId = appId
        for (address in knownRoutes) {
            readUserAtRoute(owner, address)?.let { return it.baseUrl }
        }
        val candidates = getProviderCandidatesForDetail(userId)
        // Discovery can update the manifest used by get_user, so retry candidates under the new ID.
        if (appId != previousAppId) return raceUserRoutes(owner, candidates)?.baseUrl
        val attemptedRoutes = knownRoutes.map(::normalizeIPHealthCacheKey).toSet()
        return raceUserRoutes(owner, candidates.filterNot { normalizeIPHealthCacheKey(it) in attemptedRoutes })?.baseUrl
    }

    private suspend fun readUserAtRoute(owner: User, address: String): UserRouteRaceResult? {
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v3",
            "userid" to owner.mid,
            "v4only" to v4Only.toString()
        )
        return try {
            val baseUrl = normalizeHealthCheckUrl(address).removeSuffix("/")
            withTimeoutOrNull(15_000L) {
                val service = storageCompatibleRequestedService(baseUrl, owner, params, timeoutMillis = 15_000)
                val raw = service.runMApp<Any>("get_user", params)
                val userData = unwrapV2Response<Map<String, Any>>(raw) ?: return@withTimeoutOrNull null
                val username = userData["username"] as? String
                val hostIds = userData["hostIds"] as? List<*>
                if (userData["mid"] != owner.mid || username.isNullOrBlank() || hostIds.isNullOrEmpty()) {
                    return@withTimeoutOrNull null
                }
                UserRouteRaceResult(userData, baseUrl)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("get_user").d(e, "get_user failed via $address")
            null
        }
    }

    /**
     * A coroutineScope would wait for cancelled losers whose blocking Hprose
     * calls still hold a socket. Give each read-only batch its own scope so the
     * first valid response returns immediately. Cancellation of the caller's
     * select still cancels every attempt in finally; only the winner is merged.
     */
    private suspend fun <T> firstSuccessfulRoute(
        addresses: List<String>,
        read: suspend (String) -> T?
    ): T? {
        val attempts = CoroutineScope(Dispatchers.IO)
        try {
            val activeJobs = addresses.map { address ->
                attempts.async { read(address) }
            }.toMutableList()
            while (activeJobs.isNotEmpty()) {
                val (completed, result) = select<Pair<Deferred<T?>, T?>> {
                    activeJobs.forEach { job -> job.onAwait { job to it } }
                }
                activeJobs.remove(completed)
                if (result != null) return result
            }
            return null
        } finally {
            attempts.cancel()
        }
    }

    private suspend fun raceUserRoutes(owner: User, candidates: List<String>): UserRouteRaceResult? {
        for ((batchIndex, batch) in candidates.chunked(3).withIndex()) {
            Timber.tag("fetchUserForDetail").d(
                "Racing get_user batch ${batchIndex + 1} with ${batch.size} route(s) for ${owner.mid}"
            )
            val winner = firstSuccessfulRoute(batch) { address -> readUserAtRoute(owner, address) }
            if (winner != null) return winner
        }
        return null
    }

    /**
     * A detail read discovers user providers first because that set is faster to
     * resolve. Only after the selected user node misses a newly-published tweet do
     * we discover and race the tweet's own, typically smaller provider set.
     */
    private suspend fun fetchTweetFromProviders(
        tweetId: MimeiId,
        author: User,
        params: Map<String, Any>,
        requiredFormat: String?,
        excludedRoutes: Set<String>
    ): TweetRouteRaceResult? {
        val candidates = getProviderCandidatesForDetail(tweetId)
            .filterNot { normalizeIPHealthCacheKey(it) in excludedRoutes }

        for ((batchIndex, batch) in candidates.chunked(3).withIndex()) {
            Timber.tag("fetchTweetFromProviders").d(
                "Racing get_tweet batch ${batchIndex + 1} with ${batch.size} route(s) for $tweetId"
            )
            val winner = firstSuccessfulRoute(batch) { address ->
                try {
                    val baseUrl = normalizeHealthCheckUrl(address).removeSuffix("/")
                    withTimeoutOrNull(15_000L) {
                        val service = storageCompatibleRequestedService(
                            baseUrl,
                            author,
                            params,
                            requiredFormat,
                            timeoutMillis = 15_000
                        )
                        val raw = service.runMApp<Any>("get_tweet", params)
                        val tweetData = unwrapV2Response<Map<String, Any>>(raw)
                            ?: return@withTimeoutOrNull null
                        if (tweetData["mid"] != tweetId || tweetData["authorId"] != author.mid) {
                            return@withTimeoutOrNull null
                        }
                        TweetRouteRaceResult(tweetData, normalizedServerBaseUrl(baseUrl))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("fetchTweetFromProviders").d(e, "get_tweet failed via $address")
                    null
                }
            }
            if (winner != null) return winner
        }
        return null
    }

    /**
     * Cache-first author preload. Refresh expired/incomplete profiles inside the caller's
     * job; fetchUser's usual stale-cache path would start detached refreshes per author.
     */
    suspend fun preloadTweetAuthor(userId: MimeiId): User? {
        val cached = TweetCacheManager.getCachedUser(userId)
        if (cached?.username != null && !cached.hasExpired && !cached.baseUrl.isNullOrBlank()) return cached
        if (isReliabilityBlacklistedUser(userId)) return cached
        return fetchUser(userId, maxRetries = 1, forceRefresh = true)
    }

    /**
     * Fetch user data with intelligent retry and caching
     * 
     * @param userId User ID to fetch
     * @param baseUrl Base URL hint (empty string forces fresh IP resolution)
     * @param maxRetries Maximum retry attempts (default 2)
     * @param forceRefresh Skip cache and force fresh fetch
     * @param skipRetryAndBlacklist Skip retry logic and blacklist checks (for internal use)
     */
    suspend fun fetchUser(
        userId: MimeiId?, 
        baseUrl: String? = null,
        maxRetries: Int = 2, 
        forceRefresh: Boolean = false, 
        skipRetryAndBlacklist: Boolean = false
    ): User? {
        if (userId == null) {
            Timber.tag("getUser").w("Null userId, returning null")
            return null
        }

        if (!skipRetryAndBlacklist && !forceRefresh && isReliabilityBlacklistedUser(userId)) {
            val cachedUser = TweetCacheManager.getCachedUser(userId)
                ?.takeIf { it.username != null }
            Timber.tag("getUser").d("User $userId is blacklisted, returning cached=${cachedUser != null}")
            return cachedUser
        }

        // When offline, return cached user only
        if (!isOnline.value) {
            val cachedUser = TweetCacheManager.getCachedUser(userId)
            Timber.tag("getUser").d("Offline: returning cached user for $userId (found=${cachedUser != null})")
            return cachedUser
        }

        // Check cache first (if not forcing refresh)
        if (!forceRefresh) {
            val cachedUser = TweetCacheManager.getCachedUser(userId)
            if (cachedUser != null && cachedUser.username != null) {
                val needsRouteRefresh = cachedUser.baseUrl.isNullOrEmpty()
                if (cachedUser.hasExpired || needsRouteRefresh) {
                    // Start background refresh if not already running
                    val shouldStartBackgroundRefresh = userUpdateMutex.withLock {
                        if (!ongoingUserUpdates.contains(userId)) {
                            ongoingUserUpdates.add(userId)
                            true
                        } else {
                            false
                        }
                    }

                    if (shouldStartBackgroundRefresh) {
                        startBackgroundRefresh(
                            userId,
                            maxRetries,
                            skipRetryAndBlacklist,
                            if (needsRouteRefresh) "" else baseUrl
                        )
                    }
                }
                // Always return cached user immediately so UI can render profile
                // details, even if the route is missing and being resolved.
                return cachedUser
            }
        } else {
            Timber.tag("fetchUser").d("📡 forceRefresh=true, skipping cache and fetching from server for userId: $userId")
        }

        // Check if update already in progress
        val shouldProceed = userUpdateMutex.withLock {
            if (ongoingUserUpdates.contains(userId)) {
                false
            } else {
                ongoingUserUpdates.add(userId)
                true
            }
        }

        if (!shouldProceed) {
            Timber.tag("fetchUser").d("⏳ Concurrent update in progress, waiting... userId: $userId")
            return waitForConcurrentUpdate(userId, baseUrl, maxRetries, forceRefresh)
        }

        Timber.tag("fetchUser").d("🚀 Starting fresh server fetch for userId: $userId, baseUrl param: ${baseUrl ?: "null"}")
        try {
            val user = getUserInstance(userId)

            // Hydrate missing singleton fields from cache before a forced refresh so
            // partial server responses cannot save a skeleton over a full cached user.
            val cachedUser = TweetCacheManager.getCachedUser(userId)
            if (cachedUser != null) {
                if (user.username.isNullOrBlank()) {
                    user.from(cachedUser)
                    Timber.tag("fetchUser").d("📥 Hydrated singleton from cached user before fetch: userId: $userId")
                } else {
                    if (user.baseUrl.isNullOrEmpty()) user.baseUrl = cachedUser.baseUrl
                    if (user.name == null) user.name = cachedUser.name
                    if (user.avatar == null) user.avatar = cachedUser.avatar
                    if (user.email == null) user.email = cachedUser.email
                    if (user.profile == null) user.profile = cachedUser.profile
                    if (user.domainToShare == null) user.domainToShare = cachedUser.domainToShare
                    if (user.hostIds.isNullOrEmpty()) user.hostIds = cachedUser.hostIds
                }
            }

            // CRITICAL: The baseUrl parameter is a HINT for cache logic, NOT the actual baseUrl to use!
            // Each user has their own baseUrl (their own server/node).
            // - If baseUrl param is "" (empty): forces IP resolution (bypasses cache even if valid)
            // - If baseUrl param is null/default: use normal cache logic
            // - User's actual baseUrl comes from their singleton (cached from previous fetch OR loaded above from cache)
            //
            // DO NOT modify user.baseUrl here! Let resolveAndUpdateBaseUrl handle it.
            // This prevents clearing appUser.baseUrl if fetch fails.
            
            // performUserUpdate handles retry logic with NodePool integration
            // Pass baseUrl parameter as hint for IP resolution logic
            return performUserUpdate(userId, user, maxRetries, skipRetryAndBlacklist, "getUser", baseUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Propagate cancellation without logging as error
            Timber.tag("getUser").d("Fetch cancelled for userId: $userId")
            throw e
        } catch (e: Exception) {
            Timber.tag("getUser").e(e, "Exception in getUser: userId: $userId")
            return null
        } finally {
            userUpdateMutex.withLock {
                ongoingUserUpdates.remove(userId)
            }
        }
    }

    /**
     * Validates user data is complete and valid
     */
    private fun isValidUserData(user: User): Boolean = user.mid.isNotEmpty() && !user.username.isNullOrBlank()

    /**
     * Processes user data response from server
     * @return true if successful, throws exception otherwise
     */
    private suspend fun processUserDataResponse(user: User, response: Map<*, *>, skipRetryAndBlacklist: Boolean): Boolean {
        @Suppress("UNCHECKED_CAST")
        val typedResponse = response as Map<String, Any>
        val candidate = user.copy()
        candidate.from(typedResponse)

        if (!isValidUserData(candidate)) {
            Timber.tag("updateUserFromServer").w("❌ INVALID USER DATA: userId: ${user.mid}, mid: ${candidate.mid}, username: ${candidate.username}")
            if (!skipRetryAndBlacklist) {
                recordReliabilityFailureUser(user.mid)
            }
            throw InvalidUserDataException("Invalid user data received for userId: ${user.mid}")
        }

        user.from(typedResponse)
        if (!skipRetryAndBlacklist) {
            recordReliabilitySuccessUser(user.mid)
        }
        return true
    }

    private class InvalidUserDataException(message: String) : Exception(message)


    /**
     * Resolves and updates user's baseUrl (for first attempt or retries).
     * 
     * NodePool Integration:
     * - NodePool is the app-session source of truth for read-node routing.
     * - First attempt uses the access-node entry from NodePool when available.
     * - Re-resolution is a repair path for a missing or proven-stale node entry.
     * - After successful resolution, update NodePool so all users on that node share it.
     */
    private suspend fun resolveAndUpdateBaseUrl(
        user: User, 
        attempt: Int, 
        maxRetries: Int, 
        forceFreshIP: Boolean, 
        userHasBaseUrl: Boolean,
        hasExpired: Boolean,
        originalBaseUrl: String?
    ) {
        // A read route that is already this user's own write host was put there by a
        // successful write (adoptWriteRouteForReads). The pool only ever knows the
        // access node — the copy that has not caught up yet — so applying it here would
        // undo the write route before the very next read uses it. Route repair still
        // moves the user off the write host the moment it stops answering.
        val writableUrl = user.writableUrl
        if (attempt == 1 && !forceFreshIP && writableUrl != null && user.baseUrl == writableUrl) {
            Timber.tag("updateUserFromServer").d("📡 Keeping post-write route $writableUrl for userId: ${user.mid}")
            return
        }

        if (attempt == 1 && !forceFreshIP) {
            val accessNodeMid = user.hostIds?.getOrNull(1)
            val poolIP = accessNodeMid?.let { NodePool.getIPFromNodeId(it) }
            if (poolIP != null) {
                setUserBaseUrlForRequest(user, "http://$poolIP")
                Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - Using NodePool IP by access node: $poolIP for userId: ${user.mid}")
                return
            }
        }

        if (attempt == 1 && !forceFreshIP && userHasBaseUrl) {
            // NodePool is trusted only once for performance.
            val poolIP = NodePool.getIPFromNode(user)
            if (poolIP != null) {
                setUserBaseUrlForRequest(user, "http://$poolIP")
                Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - Using NodePool IP once: $poolIP for userId: ${user.mid}")
                return
            }

            if (!originalBaseUrl.isNullOrBlank()) {
                setUserBaseUrlForRequest(user, originalBaseUrl)
                Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - NodePool miss; trying cached baseUrl once for userId: ${user.mid}")
                return
            }

            Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - No cached route for userId: ${user.mid}; resolving provider IP")
        }
        
        // Direct read-node discovery is the strongest fallback for known users:
        // baseUrl may be stale, while hostIds[1] identifies the node that serves reads.
        val reason = if (attempt > 1) {
            "retry attempt - resolving fresh IP"
        } else {
            when {
                forceFreshIP -> "forcing fresh IP resolution"
                hasExpired -> "forcing fresh IP resolution (user cache expired, baseUrl also considered expired)"
                else -> "no baseUrl"
            }
        }

        val accessNodeMid = user.hostIds?.getOrNull(1)
        if (accessNodeMid != null) {
            Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - Resolving read node $accessNodeMid for userId: ${user.mid}, reason: $reason")
            val accessIP = getHostIP(
                accessNodeMid,
                forceHealthCheck = forceFreshIP,
                forceDiscovery = forceFreshIP
            )
            if (!accessIP.isNullOrBlank()) {
                val newBaseUrl = if (accessIP.startsWith("http://") || accessIP.startsWith("https://")) {
                    accessIP
                } else {
                    "http://$accessIP"
                }
                setUserBaseUrlForRequest(user, newBaseUrl)
                Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - Using resolved read-node IP: ${user.baseUrl} for userId: ${user.mid}")
                return
            }
            Timber.tag("updateUserFromServer").w("⚠️ getHostIP returned null for read node $accessNodeMid, falling back to provider IP for userId: ${user.mid}")
        }
        
        Timber.tag("updateUserFromServer").d("📡 ATTEMPT $attempt/$maxRetries - Resolving provider IP for userId: ${user.mid}, old baseUrl: ${user.baseUrl ?: ""}, reason: $reason")
        
        try {
            val providerIP = getProviderIP(user.mid)
            if (providerIP != null) {
                val newBaseUrl = if (providerIP.startsWith("http://")) {
                    providerIP
                } else {
                    "http://$providerIP"
                }
                
                setUserBaseUrlForRequest(user, newBaseUrl)
                
                // Update NodePool with newly resolved IP (replaces old IPs for this node).
                // Provider discovery can land on the user's own root host; filing that
                // address here would describe the access node with the root host's
                // address for every user reading through it.
                val accessNodeMid = user.hostIds?.getOrNull(1)
                if (accessNodeMid != null && newBaseUrl != user.writableUrl) {
                    // Extract IP:port from baseUrl for pool
                    val ipWithPort = newBaseUrl.removePrefix("http://").removePrefix("https://")
                    NodePool.updateNodeIP(accessNodeMid, ipWithPort)
                }
                
                if (user.hproseService == null) {
                    Timber.tag("updateUserFromServer").e("hproseService is null after setting baseUrl: ${user.baseUrl} for userId: ${user.mid}")
                }
            } else {
                Timber.tag("updateUserFromServer").w("⚠️ getProviderIP returned null for userId: ${user.mid} - user not found or no healthy IPs available")
                user.baseUrl = null
                user.clearHproseService()
                throw Exception("No healthy provider IP found for userId: ${user.mid}")
            }
        } catch (e: Exception) {
            // Resolution failed or returned no healthy IP; retry will ask getProviderIP again.
            Timber.tag("updateUserFromServer").w(e, "🔴 Failed to resolve provider IP for userId: ${user.mid}, attempt: $attempt/$maxRetries")
            throw e  // Re-throw to trigger retry logic
        }
    }

    /**
     * Update user data from server using "get_user" entry with retry logic
     * Matches iOS implementation: forceFreshIP is determined by user's baseUrl, not the parameter
     * @param user User instance to update
     * @param maxRetries Maximum retry attempts
     * @param skipRetryAndBlacklist Skip retry and blacklist logic
     * @param baseUrlHint Hint from fetchUser parameter (for future use, not currently used)
     * @return true if user data was successfully fetched and updated, false otherwise
     */
    private suspend fun updateUserFromServerWithRetry(
        user: User, 
        maxRetries: Int = 2, 
        skipRetryAndBlacklist: Boolean = false,
        baseUrlHint: String? = null
    ): Boolean {
        val originalBaseUrl = user.baseUrl
        val hasExpired = user.hasExpired
        val userHasBaseUrl = !user.baseUrl.isNullOrEmpty()
        // A normal profile refresh should try the cached route first. Callers
        // pass an empty baseUrl only after a route has actually failed.
        val forceFreshIP = baseUrlHint == "" || originalBaseUrl.isNullOrEmpty()
        
        var lastError: Exception? = null
        
        for (attempt in 1..maxRetries) {
            try {
                // Resolve and update baseUrl
                resolveAndUpdateBaseUrl(user, attempt, maxRetries, forceFreshIP, userHasBaseUrl, hasExpired, originalBaseUrl)
                
                // Prepare server request
                val entry = "get_user"
                val params = mapOf(
                    "aid" to appId,
                    "ver" to "last",
                    "version" to "v3",
                    "userid" to user.mid,
                    "v4only" to v4Only.toString()
                )
                
                if (user.hproseService == null) {
                    Timber.tag("updateUserFromServer").e("Cannot call get_user: hproseService is null for userId: ${user.mid}, baseUrl: ${user.baseUrl}")
                    throw Exception("hproseService is null - cannot fetch user data")
                }

                val attemptedReadRoute = UserRoutes.readRoute(user.mid) ?: user.baseUrl
                
                // Make server call
                val rawResponse = try {
                    runStorageRead<Any>(user, entry, params)
                } catch (e: Exception) {
                    Timber.tag("updateUserFromServer").e(e, "Exception calling runMApp for get_user, userId: ${user.mid}")
                    throw e
                }
                
                Timber.tag("updateUserFromServer").d("get_user rawResponse received: ${rawResponse?.javaClass?.simpleName}, isNull: ${rawResponse == null}")

                // v3 API returns JSON response with success field: {success: true, data: userObject} or {success: false, message: "..."}
                val userData = unwrapV2Response<Map<String, Any>>(rawResponse)
                val success = if (userData != null) {
                    processUserDataResponse(user, userData, skipRetryAndBlacklist)
                } else {
                    // Null/error get_user response means the user data is missing or broken.
                    // It is not evidence that the node IP is stale.
                    Timber.tag("updateUserFromServer").w("❌ NULL USER DATA RESPONSE: userId: ${user.mid}, attempt: $attempt/$maxRetries")
                    if (!skipRetryAndBlacklist) {
                        recordReliabilityFailureUser(user.mid)
                    }
                    throw InvalidUserDataException("Null user data received for userId: ${user.mid}")
                }
                
                // On success, replace the access-node fast path with the route
                // that actually served this read, matching the iOS behavior.
                if (success) {
                    UserRoutes.confirmReadRoute(user.mid, attemptedReadRoute, user.baseUrl)
                    val accessNodeMid = user.hostIds?.getOrNull(1)
                    val workingIP = user.baseUrl
                        ?.trim()
                        ?.removePrefix("http://")
                        ?.removePrefix("https://")
                        ?.substringBefore("/")
                    // Filing a write-host address under the access node would hand the
                    // root host's address to every other user reading through that node.
                    val servedByWriteHost = user.baseUrl != null && user.baseUrl == user.writableUrl
                    if (accessNodeMid != null && !workingIP.isNullOrBlank() && !servedByWriteHost) {
                        NodePool.updateNodeIP(accessNodeMid, workingIP)
                    }
                }
                
                return success
            } catch (e: Exception) {
                // Handle cancellation specially - don't log as failure, don't retry
                if (e is kotlinx.coroutines.CancellationException) {
                    Timber.tag("updateUserFromServer").d("🔄 Fetch cancelled for userId: ${user.mid}, attempt: $attempt/$maxRetries")
                    throw e  // Propagate cancellation immediately
                }

                if (e is InvalidUserDataException) {
                    Timber.tag("updateUserFromServer").e("❌ USER DATA INVALID: userId: ${user.mid}, error: ${e.message}")
                    return false
                }
                
                lastError = e
                Timber.tag("updateUserFromServer").e("❌ USER UPDATE FAILED: userId: ${user.mid}, attempt: $attempt/$maxRetries, error: ${e.message}")

                if (e.hasTimeoutCause()) {
                    evictNodeRouteAfterFailure(
                        user,
                        user.baseUrl,
                        "updateUserFromServer"
                    )
                }

                if (skipRetryAndBlacklist) {
                    return false
                }

                if (attempt < maxRetries) {
                    Timber.tag("updateUserFromServer").d("Retrying get_user after failure; route health will decide whether IP changes")
                }
            }
        }
        
        Timber.tag("updateUserFromServer").e("❌ ALL RETRIES FAILED: userId: ${user.mid}, maxRetries: $maxRetries")

        if (!skipRetryAndBlacklist && lastError != null) {
            recordReliabilityFailureUser(user.mid)
        }
        return false
    }

    /**
     * Cache for tested IP addresses with timestamps
     * Key: IP address, Value: Pair<isHealthy, timestamp>
     */
    private val ipHealthCache = mutableMapOf<String, Pair<Boolean, Long>>()
    private val ipCacheMutex = Mutex()
    private const val IP_CACHE_DURATION_MS = 5 * 60 * 1000 // Five minutes for either probe result

    private val providerIPRequests = mutableMapOf<Pair<MimeiId, Boolean>, Deferred<String?>>()
    private val providerIPRequestsMutex = Mutex()
    private val hostIPRequests = mutableMapOf<String, Deferred<String?>>()
    private val hostIPRequestsMutex = Mutex()

    private fun normalizeIPHealthCacheKey(ipAddress: String): String {
        val trimmed = ipAddress.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")

        if (trimmed.startsWith("[") && trimmed.contains("]")) {
            return trimmed
        }

        val colonCount = trimmed.count { it == ':' }
        if (colonCount > 1) {
            val lastColonIndex = trimmed.lastIndexOf(":")
            val potentialPort = trimmed.substring(lastColonIndex + 1)
            val portNumber = potentialPort.toIntOrNull()
            if (portNumber != null && portNumber in 1..65535) {
                val ipPart = trimmed.take(lastColonIndex)
                return "[$ipPart]:$portNumber"
            }
        }

        return trimmed
    }

    /**
     * Check if an IP is in cache and still valid
     * @return true if healthy, false if unhealthy or not in cache, null if cache expired
     */
    private suspend fun getCachedHealth(ipAddress: String): Boolean? = ipCacheMutex.withLock {
        val cacheKey = normalizeIPHealthCacheKey(ipAddress)
        val cached = ipHealthCache[cacheKey] ?: return@withLock null
        val (isHealthy, timestamp) = cached
        val now = System.currentTimeMillis()
        
        if (now - timestamp >= IP_CACHE_DURATION_MS) {
            // Cache expired, remove it
            ipHealthCache.remove(cacheKey)
            return@withLock null
        }
        
        return@withLock isHealthy
    }

    /**
     * Store IP health check result in cache
     */
    private suspend fun cacheIPHealth(ipAddress: String, isHealthy: Boolean) = ipCacheMutex.withLock {
        ipHealthCache[normalizeIPHealthCacheKey(ipAddress)] = Pair(isHealthy, System.currentTimeMillis())
    }

    /**
     * Invalidate IP cache entry so retry's getProviderIP() health check
     * won't return stale "healthy" for a failed IP
     */
    private suspend fun invalidateIPCache(baseUrl: String?) {
        if (baseUrl.isNullOrEmpty()) return
        val cacheKey = normalizeIPHealthCacheKey(baseUrl)
        ipCacheMutex.withLock {
            ipHealthCache.remove(cacheKey)
        }
    }

    /**
     * Race IP addresses in batches, returning the first reachable address.
     * Entry discovery races its per-node sample together; other lookups use pairs.
     * Cached unhealthy IPs are skipped briefly, but cached healthy IPs are probed
     * again so an old cache hit cannot keep selecting a slow route.
     * @param rawAddresses List of IP addresses to test
     * @param logPrefix Prefix for logging messages
     * @return First healthy IP address in a pair, or null if none found
     */
    private suspend fun tryIpAddresses(
        rawAddresses: List<String>,
        logPrefix: String = "",
        batchSize: Int = 2,
        forceFresh: Boolean = false
    ): String? = coroutineScope {
        // Provider lists are already selected per node by the backend. A global
        // public-only filter would discard a private-only node's valid fallback.
        val ipAddresses = rawAddresses.map(String::trim).filter { Gadget.isValidIpAddress(it) }.distinct()

        if (ipAddresses.isEmpty()) {
            return@coroutineScope null
        }

        if (logPrefix.isNotEmpty()) {
            Timber.tag("getProviderIP").d("$logPrefix - Racing ${ipAddresses.size} IP health checks in batches of $batchSize")
        }

        // Entry selection races two addresses from every node together. Other
        // discovery calls retain their existing limit of two probes at a time.
        for (pair in ipAddresses.withIndex().chunked(batchSize)) {
            val activeJobs = pair.map { (globalIndex, ipAddress) ->
                async(Dispatchers.IO) {
                    try {
                        if (!forceFresh && getCachedHealth(ipAddress) == false) {
                            return@async null
                        }

                        val testURL = normalizeHealthCheckUrl(ipAddress)
                        val isHealthy = isServerHealthy(testURL, useCache = false)
                        cacheIPHealth(ipAddress, isHealthy)

                        if (isHealthy) {
                            if (logPrefix.isNotEmpty()) {
                                Timber.tag("getProviderIP").d("$logPrefix - IP ${globalIndex + 1}/${ipAddresses.size} ($ipAddress) is healthy")
                            }
                            ipAddress
                        } else {
                            null
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        cacheIPHealth(ipAddress, false)
                        null
                    }
                }
            }.toMutableList()

            while (activeJobs.isNotEmpty()) {
                val (completedJob, result) = select<Pair<Deferred<String?>, String?>> {
                    activeJobs.forEach { job ->
                        job.onAwait { job to it }
                    }
                }

                activeJobs.remove(completedJob)
                if (result != null) {
                    activeJobs.forEach { it.cancel() }
                    return@coroutineScope result
                }
            }
        }

        if (logPrefix.isNotEmpty()) {
            Timber.tag("getProviderIP").d("$logPrefix - No healthy IPs found among ${ipAddresses.size} addresses")
        }

        null
    }

    private fun normalizeHealthCheckUrl(ipAddress: String): String {
        if (ipAddress.startsWith("http")) {
            return ipAddress.trim()
        }

        val trimmedIP = ipAddress.trim()
        val colonCount = trimmedIP.count { it == ':' }
        if (colonCount > 1 && !trimmedIP.startsWith("[")) {
            val lastColonIndex = trimmedIP.lastIndexOf(":")
            val potentialPort = trimmedIP.substring(lastColonIndex + 1)
            val portNumber = potentialPort.toIntOrNull()
            return if (portNumber != null && portNumber in 1..65535) {
                val ipPart = trimmedIP.take(lastColonIndex)
                "http://[$ipPart]:$portNumber"
            } else {
                "http://[$trimmedIP]"
            }
        }

        return "http://$trimmedIP"
    }

    /**
     * Resync user data on the server - matches iOS ProfileView behavior.
     * This triggers a backend operation to refresh the user's data on the server side.
     * Called explicitly from profile pull-to-refresh rather than on profile open.
     * 
     * @param user The user to resync
     * @return The updated User object and synced tweets from server, or null if failed
     */
    data class ResyncUserResult(
        val user: User,
        val tweets: List<Tweet>
    )

    suspend fun resyncUser(
        userId: MimeiId,
        ignoreDebounce: Boolean = false
    ): ResyncUserResult? {
        if (!isOnline.value) {
            Timber.tag("resyncUser").d("Offline: skipping")
            return null
        }
        if (!shouldRunHeavyCall("resync_user:$userId", "resyncUser", ignoreDebounce)) {
            return null
        }
        return try {
            Timber.tag("resyncUser").d("Starting resync for user: $userId")
            
            // Get the user instance to access their baseUrl
            val user = getUserInstance(userId)
            
            if (user.baseUrl.isNullOrBlank()) {
                val cachedBaseUrl = TweetCacheManager.getCachedUser(userId)?.baseUrl
                if (!cachedBaseUrl.isNullOrBlank()) {
                    user.baseUrl = cachedBaseUrl
                    user.clearHproseService()
                }
            }

            if (user.baseUrl.isNullOrBlank()) {
                Timber.tag("resyncUser").d("Route unavailable for resync user $userId; skipping")
                return null
            }
            
            val entry = "resync_user"
            val params = mapOf(
                "aid" to appId,
                "ver" to "last",
                "version" to "v3",
                "userid" to userId,
                "appuserid" to appUser.mid
            )
            
            val baseUrl = user.baseUrl?.trim()?.removeSuffix("/")
            if (baseUrl.isNullOrBlank()) {
                Timber.tag("resyncUser").e("No baseUrl available for resync user $userId, hostIds=${user.hostIds}")
                return null
            }
            
            Timber.tag("resyncUser").d("Calling resync_user API for user: $userId with baseUrl: $baseUrl")
            
            // Make the API call
            val rawResponse = withContext(Dispatchers.IO) {
                storageCompatibleRequestedService(
                    baseUrl,
                    user,
                    params,
                    timeoutMillis = RESYNC_USER_TIMEOUT_MS
                ).runMApp<Any>(entry, params)
            }
            
            Timber.tag("resyncUser").d("Got response for user $userId: ${rawResponse?.javaClass?.simpleName}")
            
            // v3 returns { user: <userData>, tweets: [<tweetData>] }. Keep a
            // legacy fallback for older unwrapped user-only responses.
            val responseData = rawResponse.asStringAnyMap()
            if (responseData == null) {
                Timber.tag("resyncUser").w("Unexpected response type for user $userId: ${rawResponse?.javaClass}")
                return null
            }

            val userData = responseData["user"].asStringAnyMap()
                ?: responseData.takeIf { it.containsKey("username") }
            val tweetDataList = (responseData["tweets"] as? List<*>)
                ?.flatMap { it.asTweetDataMaps() }
                .orEmpty()
            
            // Validate response: must have userData and username (required field)
            if (userData.isNullOrEmpty()) {
                Timber.tag("resyncUser").e("Null or empty user data for user $userId, ignoring result")
                return null
            }
            
            val username = userData["username"] as? String
            if (username.isNullOrBlank()) {
                Timber.tag("resyncUser").e("Invalid user data for user $userId (no username), ignoring result")
                return null
            }
            
            // Valid response - update user fields
            user.from(userData)

            val syncedTweets = tweetDataList.mapNotNull { tweetData ->
                try {
                    Tweet.from(tweetData).also { tweet ->
                        tweet.author = if (tweet.authorId == user.mid) {
                            user
                        } else {
                            TweetCacheManager.getCachedUser(tweet.authorId)
                        }
                        TweetCacheManager.saveTweet(tweet, tweet.authorId)
                    }
                } catch (e: Exception) {
                    Timber.tag("resyncUser").w(e, "Ignoring invalid synced tweet for user $userId")
                    null
                }
            }
            
            // Save updated user to cache
            TweetCacheManager.saveUser(user)
            Timber.tag("resyncUser").d("✅ Successfully resynced user $userId with ${syncedTweets.size} tweets")
            
            ResyncUserResult(user = user, tweets = syncedTweets)
        } catch (e: kotlinx.coroutines.CancellationException) {
            Timber.tag("resyncUser").d("Cancelled resync for user $userId")
            throw e
        } catch (e: Exception) {
            if (e.hasTimeoutCause()) {
                Timber.tag("resyncUser").w("Timed out resyncing user $userId after ${RESYNC_USER_TIMEOUT_MS / 1000}s, baseUrl=${getUserInstance(userId).baseUrl}")
                return null
            }
            Timber.tag("resyncUser").e(e, "Failed to resync user $userId")
            null
        }
    }

    private fun Throwable.hasTimeoutCause(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (
                current is java.util.concurrent.TimeoutException ||
                current is java.net.SocketTimeoutException ||
                current.message?.contains("timeout", ignoreCase = true) == true ||
                current.message?.contains("timed out", ignoreCase = true) == true
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun Any?.asStringAnyMap(): Map<String, Any>? {
        val map = this as? Map<*, *> ?: return null
        return map.entries.mapNotNull { (key, value) ->
            val stringKey = key as? String ?: return@mapNotNull null
            if (value == null) null else stringKey to value
        }.toMap()
    }

    private fun Any?.asTweetDataMaps(): List<Map<String, Any>> {
        return when (this) {
            is List<*> -> flatMap { it.asTweetDataMaps() }
            else -> listOfNotNull(this.asStringAnyMap())
        }
    }

    /**
     * Get provider IP for a user using "get_provider_ips" entry
     *
     * getProviderIP is the source of truth after the one allowed cached route
     * attempt. Always query it through the entry node so another user's stale or
     * healthy provider node is never used as a fallback route.
     */
    suspend fun getProviderIP(mid: MimeiId, requireIPv4: Boolean = v4Only): String? = coroutineScope {
        if (!isOnline.value) {
            Timber.tag("getProviderIP").d("Offline: skipping")
            return@coroutineScope null
        }
        // Safety check: never try to get provider IP for GUEST_ID
        if (mid == TW_CONST.GUEST_ID) {
            Timber.tag("getProviderIP").e("❌ Refusing to get provider IP for GUEST_ID")
            return@coroutineScope null
        }

        val requestKey = mid to requireIPv4
        val request = providerIPRequestsMutex.withLock {
            providerIPRequests[requestKey]?.takeIf { it.isActive } ?: run {
                val newRequest = TweetApplication.applicationScope.async(Dispatchers.IO) {
                    resolveProviderIP(mid, requireIPv4)
                }
                newRequest.invokeOnCompletion {
                    TweetApplication.applicationScope.launch {
                        providerIPRequestsMutex.withLock {
                            if (providerIPRequests[requestKey] === newRequest) {
                                providerIPRequests -= requestKey
                            }
                        }
                    }
                }
                providerIPRequests[requestKey] = newRequest
                newRequest
            }
        }

        request.await()
    }

    private suspend fun resolveProviderIP(mid: MimeiId, requireIPv4: Boolean): String? {
        // MATCH iOS: get_provider_ips is a discovery operation — always use the entry node,
        // not appUser.hproseService which may point to a stale provider IP.
        return try {
            val entryIP = findEntryIP()
            val baseUrl = "http://$entryIP"
            val entryClient = HproseClientPool.getRegularClient(baseUrl)
            _getProviderIP(mid, entryClient, requireIPv4)
        } catch (e: Exception) {
            Timber.tag("getProviderIP").w(e, "Network error in getProviderIP for $mid")
            throw e
        }
    }

    /** Return advertised provider routes without selecting one through HEAD. */
    private suspend fun getProviderCandidatesForDetail(mid: MimeiId): List<String> {
        if (!isOnline.value || mid == TW_CONST.GUEST_ID) return emptyList()
        val entryIP = findEntryIP()
        val entryClient = HproseClientPool.getRegularClient("http://$entryIP") ?: return emptyList()
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "mid" to mid,
            "v4only" to v4Only.toString(),
            "refresh" to "true"
        )
        val raw = entryClient.runMApp<Any>("get_provider_ips", params)
        return unwrapV2Response<List<String>>(raw)
            .orEmpty()
            .map(String::trim)
            .filter { it.isNotEmpty() && Gadget.isValidIpAddress(it) }
            .distinctBy(::normalizeIPHealthCacheKey)
    }

    private suspend fun _getProviderIP(
        mid: MimeiId,
        hproseService: HproseService?,
        requireIPv4: Boolean
    ): String? {
        val entry = "get_provider_ips"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "mid" to mid,
            "v4only" to requireIPv4.toString()
        )
        Timber.tag("_getProviderIP").d("🔍 Sending v4only = $requireIPv4")

        // Let exceptions propagate - caller will decide whether to retry
        val rawResponse = hproseService?.runMApp<Any>(entry, params)
        val ipArray = unwrapV2Response<List<String>>(rawResponse)
        Timber.tag("_getProviderIP").d("🔍 Received IPs from server: $ipArray")

        // Health check all returned IPs - no pre-filtering needed
        if (!ipArray.isNullOrEmpty()) {
            Timber.tag("_getProviderIP").d("🔍 Testing ${ipArray.size} IPs via health check")
            return tryIpAddresses(ipArray)
        }
        
        // Return null means: server responded successfully but no IPs found (user not found or no IPs)
        return null
    }

    /**
     * Dedicated HTTP client for health checks with shorter timeouts
     * Uses OkHttp engine for better Android performance and reliability
     */
    private val healthCheckHttpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(6, TimeUnit.SECONDS)
                readTimeout(5, TimeUnit.SECONDS)
                writeTimeout(5, TimeUnit.SECONDS)
                // HTTP/2 and HTTP/1.1 support for better performance
                protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            }
        }
    }

    /**
     * Check if a server is healthy by making an HTTP HEAD request
     * This is a lightweight check that only verifies the server is alive
     * Uses the IP health cache to avoid repeated checks
     * @param url The server URL to check
     * @return true if server responds to HEAD request, false otherwise
     */
    private suspend fun isServerHealthy(url: String, useCache: Boolean = true): Boolean {
        // Check cache first to avoid repeated health checks
        if (useCache) {
            val cachedHealth = getCachedHealth(url)
            if (cachedHealth != null) {
                return cachedHealth
            }
        }
        
        // Not in cache, perform actual health check
        return try {
            healthCheckHttpClient.head(url)
            // Any HTTP response means the server is reachable — only a network-level
            // exception (refused, timeout) means it is not. Mirrors TweetWeb probe.
            cacheIPHealth(url, true)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) {
                throw e
            }
            // Only log at debug level for expected network failures (timeout, unreachable)
            val message = e.message ?: e.toString()
            if (message.contains("timeout", ignoreCase = true) || 
                message.contains("unreachable", ignoreCase = true) ||
                message.contains("failed to connect", ignoreCase = true)) {
                Timber.tag("isServerHealthy").d("Health check failed for $url: ${e.message}")
            } else {
                Timber.tag("isServerHealthy").w("Health check (HEAD) exception for $url: ${e.message}")
            }
            // Cache the failure
            cacheIPHealth(url, false)
            false
        }
    }

    /**
     * Return the current tweet list that is pinned to top.
     * */
    suspend fun togglePinnedTweet(tweetId: MimeiId): Boolean? {
        if (!isOnline.value) {
            Timber.tag("togglePinnedTweet").d("Offline: skipping")
            return null
        }
        val entry = "toggle_pinned_tweet"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "appuserid" to appUser.mid,
            "tweetid" to tweetId
        )
        return try {
            // Mutation: route through appUser's writable host (hostIds[0]).
            // For v2 API: server returns {success: true, data: {isPinned: bool}}
            // After unwrapping, we need to extract isPinned from the data dictionary
            val rawResponse = runWrite<Any>(appUser, "togglePinnedTweet", entry, params)
            adoptWriteRouteForReads(appUser, entry)
            when (rawResponse) {
                is Boolean -> {
                    // Legacy format: direct boolean response
                    rawResponse
                }
                is Map<*, *> -> {
                    val responseMap = rawResponse as? Map<String, Any>
                    // Check for v2 error response
                    if (responseMap?.get("success") == false) {
                        val error = responseMap["message"] as? String ?: "Unknown error"
                        Timber.tag("togglePinnedTweet").e("Server returned error: $error")
                        null
                    } else {
                        // Try to extract from v2 format: {success: true, data: {isPinned: bool}}
                        when (val data = responseMap?.get("data")) {
                            is Map<*, *> -> {
                                val dataMap = data as? Map<String, Any>
                                dataMap?.get("isPinned") as? Boolean
                            }
                            is Boolean -> {
                                // Direct boolean in data field
                                data
                            }
                            else -> {
                                // Try direct isPinned field in response
                                responseMap?.get("isPinned") as? Boolean
                            }
                        }
                    }
                }
                null -> {
                    Timber.tag("togglePinnedTweet").w("Server returned null response")
                    null
                }
                else -> {
                    Timber.tag("togglePinnedTweet").e("Unexpected response type: ${rawResponse.javaClass.simpleName}")
                    null
                }
            }
        } catch (e: Exception) {
            Timber.tag("togglePinnedTweet").e("Error toggling pinned tweet: $tweetId $e")
            null
        }
    }

    /**
     * Return a list of {tweet: Tweet, timestamp: Long} for each pinned Tweet. The timestamp is when
     * the tweet is pinned.
     * */
    suspend fun getPinnedTweetsWithTimestamp(user: User): List<Map<String, Any>>? {
        if (!isOnline.value) {
            Timber.tag("getPinnedTweetsWithTimestamp").d("Offline: skipping")
            return null
        }
        val entry = "get_pinned_tweets"
        val params = mapOf(
            "aid" to appId,
            "ver" to "last",
            "version" to "v2",
            "userid" to user.mid,
            "appuserid" to appUser.mid
        )
        return try {
            val rawResponse = runStorageRead<Any>(user, entry, params)
            unwrapV2Response<List<Map<String, Any>>>(rawResponse)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("getPinnedList").e("Error getting pinned tweets for user: ${user.mid}")
            Timber.tag("getPinnedList").e("Exception: $e")
            null
        }
    }

    /**
     * Upload media file to node and return its IPFS cid with its media type.
     * Delegates to MediaUploadService for all upload operations.
     * */
    @OptIn(UnstableApi::class)
    suspend fun uploadToIPFS(
        uri: Uri,
        referenceId: MimeiId? = null,
        uploadUser: User = appUser
    ): MimeiFileType? {
        if (!isOnline.value) {
            Timber.tag("uploadToIPFS").d("Offline: skipping")
            return null
        }
        return MediaUploadService(applicationContext, uploadHttpClient, uploadUser, appId)
            .uploadToIPFS(uri, referenceId)
    }

    /**
     * HTTP client specifically for app initialization with short timeouts
     * Uses OkHttp engine for better Android performance and reliability
     */
    private val initHttpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(15, TimeUnit.SECONDS)
                writeTimeout(15, TimeUnit.SECONDS)
                protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            }
        }
    }

    /**
     * Ktor HTTP client for general API calls
     * Uses OkHttp engine for better Android performance, connection pooling, and reliability
     * OkHttp automatically handles connection pooling, keep-alive, and HTTP/2
     */
    val httpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(30, TimeUnit.SECONDS)
                readTimeout(60, TimeUnit.SECONDS)
                writeTimeout(60, TimeUnit.SECONDS)
                // HTTP/2 for multiplexing and better performance
                protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                // OkHttp's default connection pool (5 connections, 5 min keep-alive)
            }
        }
    }
    
    /**
     * Dedicated HTTP client for large file uploads
     * Uses OkHttp engine with extended timeouts for large video/image uploads
     */
    val uploadHttpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(60, TimeUnit.SECONDS)
                readTimeout(50, TimeUnit.MINUTES)
                writeTimeout(50, TimeUnit.MINUTES)
                protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            }
        }
    }
    
    /**
     * Save incomplete upload to SharedPreferences
     */
    fun saveIncompleteUpload(context: Context, upload: IncompleteUpload, replacesWorkId: String? = null) {
        val prefs = context.getSharedPreferences("incomplete_uploads", Context.MODE_PRIVATE)
        val uploadJson = Gson().toJson(upload)
        prefs.edit {
            replacesWorkId?.let { remove(it) }
            putString(upload.workId, uploadJson)
        }
        Timber.tag("HproseInstance").d("Saved incomplete upload: ${upload.workId}")
    }
    
    /** Keeps an upload's finished attachments with its draft, so a rerun skips them. */
    fun recordUploadedAttachments(context: Context, workId: String, uploaded: Map<String, MimeiFileType>) {
        val prefs = context.getSharedPreferences("incomplete_uploads", Context.MODE_PRIVATE)
        val draft = prefs.getString(workId, null)?.let { Gson().fromJson(it, IncompleteUpload::class.java) } ?: return
        saveIncompleteUpload(context, draft.copy(uploadedAttachments = uploaded))
    }

    /**
     * Remove incomplete upload from SharedPreferences and release URI permissions
     */
    fun removeIncompleteUpload(context: Context, workId: String) {
        // First get the upload data to release URI permissions
        val prefs = context.getSharedPreferences("incomplete_uploads", Context.MODE_PRIVATE)
        val uploadJson = prefs.getString(workId, null)
        if (uploadJson != null) {
            try {
                val upload = Gson().fromJson(uploadJson, IncompleteUpload::class.java)
                // Release persistent URI permissions
                upload.attachmentUris.forEach { uriString ->
                    try {
                        val uri = uriString.toUri()
                        context.contentResolver.releasePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Exception) {
                        Timber.tag("HproseInstance").w("Failed to release permission for URI: $uriString")
                    }
                }
            } catch (_: Exception) {
                Timber.tag("HproseInstance").w("Failed to parse upload data for permission cleanup: $workId")
            }
        }

        prefs.edit { remove(workId) }
        Timber.tag("HproseInstance").d("Removed incomplete upload: $workId")
    }

    /**
     * Get all incomplete uploads from SharedPreferences
     */
    fun getIncompleteUploads(context: Context): List<IncompleteUpload> {
        val prefs = context.getSharedPreferences("incomplete_uploads", Context.MODE_PRIVATE)
        val allEntries = prefs.all
        val uploads = mutableListOf<IncompleteUpload>()
        
        for ((key, value) in allEntries) {
            try {
                val upload = Gson().fromJson(value as String, IncompleteUpload::class.java)
                // Only include uploads from the last 24 hours
                if (System.currentTimeMillis() - upload.timestamp < 24 * 60 * 60 * 1000) {
                    uploads.add(upload)
                } else {
                    // Remove old uploads
                    prefs.edit { remove(key) }
                }
            } catch (e: Exception) {
                Timber.tag("HproseInstance").e("Error parsing incomplete upload: $e")
                // Remove corrupted entries
                prefs.edit {remove(key) }
            }
        }
        
        return uploads
    }
    
}
