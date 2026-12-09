package us.fireshare.tweet.widget

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiId
import kotlin.math.min

/**
 * Caches roughly the first [HEAD_SECONDS] of an off-screen video on disk without creating a
 * player, so its playback starts from disk when its row scrolls in. Used by the list's idle
 * media preload ([IdleMediaPreload]).
 *
 * Every read goes through [videoCacheDataSourceFactory], the data source the feed players
 * use, so the bytes land in the shared video cache under the keys the player looks up.
 *
 * - Progressive (MP4): the container header is parsed through the cache (which also caches
 *   the moov box the player needs first, wherever it sits in the file), then bytes from the
 *   start of the file up to `size x seconds / duration` are cached. Average bitrate is a
 *   good enough estimate of where the first seconds end.
 * - HLS: the playlist the player resolves, the variant playlist the player's track
 *   selection will start on, and enough of that variant's first segments to cover the
 *   seconds.
 *
 * Unlike iOS there is no local proxy in between: the player reads the node through the
 * cache directly, and segment reads stream with a per-read timeout, so there is no
 * whole-segment wait to outlast.
 */
@OptIn(UnstableApi::class)
object VideoHeadPrefetch {

    private const val TAG = "HeadPrefetch"

    /** Seconds of each off-screen video the idle preload caches on disk. */
    const val HEAD_SECONDS = 4.0

    /** Feed players cap video size here (see createExoPlayer); their track selection skips larger variants. */
    private const val FEED_MAX_VIDEO_DIMENSION = 2560

    suspend fun run(context: Context, videoUrl: String, mid: MimeiId, type: MediaType) =
        withContext(Dispatchers.IO) {
            val dataSource = videoCacheDataSourceFactory(context).createDataSource()
            try {
                if (type == MediaType.HLS_VIDEO) {
                    prefetchHls(context, dataSource, videoUrl, mid)
                } else {
                    prefetchProgressive(dataSource, videoUrl, mid)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Timber.tag(TAG).d("$mid head prefetch failed: $e")
            }
        }

    // ---- Progressive ----

    private suspend fun prefetchProgressive(dataSource: CacheDataSource, videoUrl: String, mid: MimeiId) {
        val uri = Uri.parse(videoUrl)
        val (durationUs, total) = runInterruptible { readMp4Header(dataSource, uri) } ?: run {
            Timber.tag(TAG).d("$mid progressive head skipped: no MP4 duration/size")
            return
        }
        val headEnd = min(total, (total * min(1.0, HEAD_SECONDS * C.MICROS_PER_SECOND / durationUs)).toLong())
        val key = dataSource.cacheKeyFactory.buildCacheKey(DataSpec(uri))
        val cachedBefore = dataSource.cache.getCachedBytes(key, 0, headEnd)
        if (cachedBefore < headEnd) {
            cacheSpan(dataSource, DataSpec.Builder().setUri(uri).setPosition(0).setLength(headEnd).build())
        }
        Timber.tag(TAG).d(
            "$mid MP4 head cached: fetched ${(headEnd - cachedBefore) / 1024} KB toward the first " +
                "${HEAD_SECONDS.toInt()}s (${headEnd / 1024} KB of ${total / 1024} KB, ${durationUs / 1000} ms)"
        )
    }

    /**
     * Parses the MP4 header the way the player's extractor does, stopping once the moov box
     * yields a duration. Returns (durationUs, file length), or null when either is unknown.
     */
    private fun readMp4Header(dataSource: CacheDataSource, uri: Uri): Pair<Long, Long>? {
        var seekMap: SeekMap? = null
        val extractor = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
            override fun endTracks() = Unit
            override fun seekMap(map: SeekMap) {
                seekMap = map
            }
        })
        val positionHolder = PositionHolder()
        var position = 0L
        var total = C.LENGTH_UNSET.toLong()
        try {
            while (seekMap == null) {
                val opened = dataSource.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
                if (total == C.LENGTH_UNSET.toLong() && opened != C.LENGTH_UNSET.toLong()) {
                    total = position + opened
                }
                try {
                    val input = DefaultExtractorInput(dataSource, position, total)
                    var result = Extractor.RESULT_CONTINUE
                    while (result == Extractor.RESULT_CONTINUE && seekMap == null) {
                        result = extractor.read(input, positionHolder)
                    }
                    when (result) {
                        Extractor.RESULT_SEEK -> position = positionHolder.position
                        Extractor.RESULT_END_OF_INPUT -> return null
                    }
                } finally {
                    dataSource.close()
                }
            }
        } finally {
            extractor.release()
        }
        val durationUs = seekMap?.durationUs ?: C.TIME_UNSET
        if (durationUs == C.TIME_UNSET || durationUs <= 0 || total <= 0) return null
        return durationUs to total
    }

    // ---- HLS ----

    private suspend fun prefetchHls(context: Context, dataSource: CacheDataSource, videoUrl: String, mid: MimeiId) {
        // The same master/playlist choice the player is created with.
        val playlistUrl = HlsUrlResolver.resolve(context, videoUrl)
        val parser = HlsPlaylistParser()
        val media = when (val playlist = readPlaylist(dataSource, parser, Uri.parse(playlistUrl))) {
            is HlsMediaPlaylist -> playlist
            is HlsMultivariantPlaylist -> {
                val variants = playlist.variants
                if (variants.isEmpty()) return
                val chosen = startingVariant(context, variants)
                // The player prepares from the first listed variant, then switches to its
                // track selection's choice: cache both playlists.
                if (chosen !== variants.first()) readPlaylist(dataSource, parser, variants.first().url)
                readPlaylist(dataSource, parser, chosen.url) as? HlsMediaPlaylist ?: return
            }
            else -> return
        }

        media.segments.firstOrNull()?.initializationSegment?.let { init ->
            cacheSpan(dataSource, segmentSpec(media, init))
        }
        var cachedUs = 0L
        for (segment in media.segments) {
            if (cachedUs >= (HEAD_SECONDS * C.MICROS_PER_SECOND).toLong()) break
            cacheSpan(dataSource, segmentSpec(media, segment))
            cachedUs += segment.durationUs
        }
        Timber.tag(TAG).d(
            "$mid HLS head cached: ${"%.1f".format(cachedUs / 1e6)}s of segments " +
                "(${media.baseUri.substringAfterLast("/mm/").substringAfter('/')})"
        )
    }

    /** The DataSpec HlsMediaChunk builds for a segment, so the cache key matches the player's. */
    private fun segmentSpec(media: HlsMediaPlaylist, segment: HlsMediaPlaylist.SegmentBase): DataSpec =
        DataSpec.Builder()
            .setUri(UriUtil.resolveToUri(media.baseUri, segment.url))
            .setPosition(segment.byteRangeOffset)
            .setLength(segment.byteRangeLength)
            .build()

    private suspend fun readPlaylist(
        dataSource: CacheDataSource,
        parser: HlsPlaylistParser,
        uri: Uri
    ): HlsPlaylist = runInterruptible {
        DataSourceInputStream(dataSource, DataSpec(uri)).use { stream -> parser.parse(uri, stream) }
    }

    /**
     * The variant AdaptiveTrackSelection starts on: the highest bitrate within the shared
     * bandwidth estimate times its default bandwidth fraction, else the lowest, among the
     * variants the feed player's size cap allows.
     */
    private fun startingVariant(
        context: Context,
        variants: List<HlsMultivariantPlaylist.Variant>
    ): HlsMultivariantPlaylist.Variant {
        val allowed = variants.filter { variant ->
            variant.format.width <= FEED_MAX_VIDEO_DIMENSION && variant.format.height <= FEED_MAX_VIDEO_DIMENSION
        }.ifEmpty { variants }.sortedByDescending { it.format.bitrate }
        val estimate = DefaultBandwidthMeter.getSingletonInstance(context).bitrateEstimate
        val budget = (estimate * AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION).toLong()
        return allowed.firstOrNull { it.format.bitrate <= budget } ?: allowed.last()
    }

    // ---- Cache writes ----

    /**
     * Caches one span, skipping what is already on disk. CacheWriter blocks; its progress
     * callback (after each buffer) is where a cancelled coroutine stops it.
     */
    private suspend fun cacheSpan(dataSource: CacheDataSource, spec: DataSpec) {
        val job: Job = currentCoroutineContext().job
        lateinit var writer: CacheWriter
        writer = CacheWriter(dataSource, spec, null) { _, _, _ ->
            if (!job.isActive) writer.cancel()
        }
        runInterruptible { writer.cache() }
        currentCoroutineContext().ensureActive()
    }
}
