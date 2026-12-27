package us.fireshare.tweet.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.util.UnstableApi
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MediaType
import us.fireshare.tweet.datamodel.MimeiFileType
import us.fireshare.tweet.datamodel.MimeiId
import us.fireshare.tweet.datamodel.TW_CONST
import us.fireshare.tweet.datamodel.User
import us.fireshare.tweet.network.HproseClientPool
import us.fireshare.tweet.video.LocalVideoProcessingService
import us.fireshare.tweet.video.VideoNormalizer
import us.fireshare.tweet.widget.VideoManager
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/**
 * Service for handling media upload operations including:
 * - IPFS upload for various media types
 * - Video processing (HLS conversion or normalization)
 * - Image aspect ratio calculation
 * - File size calculation
 */
class MediaUploadService(
    private val context: Context,
    private val httpClient: HttpClient,
    private val appUser: User,
    private val appId: MimeiId,
) {

    companion object {
        private const val TAG = "MediaUploadService"
        private const val PROGRESSIVE_VIDEO_THRESHOLD_BYTES = 50L * 1024L * 1024L
        private const val UPLOAD_IPFS_TIMEOUT_MS = 120_000
        private const val MIB = 1024L * 1024L
        private const val MAX_CHUNK_TIMEOUT_MS = 240_000

        // Same whole-minute tiers as iOS. Files above 100 MiB share the top
        // tier without changing the picker limit. Older receipts may omit size.
        internal fun attachmentTimeoutMillis(bytes: Long?): Int {
            val minutes = when {
                bytes == null -> 4
                bytes <= MIB -> 1
                bytes <= 5 * MIB -> ((bytes + MIB - 1) / MIB).toInt()
                bytes <= 20 * MIB -> 6
                bytes <= 50 * MIB -> 8
                else -> 10
            }
            return minutes * 60_000
        }
    }

    private data class NormalizedVideo(
        val uri: Uri,
        val file: File,
        val sizeBytes: Long,
        val resolutionValue: Int?,
        val sourceBitrateK: Int?
    )

    private fun getFileTimestamp(uri: Uri): Long {
        val fallback = System.currentTimeMillis()

        try {
            if (uri.scheme == "file") {
                val lastModified = uri.path?.let { File(it).lastModified() } ?: 0L
                return if (lastModified > 0L) lastModified else fallback
            }

            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    if (index != -1) {
                        val value = cursor.getLong(index)
                        if (value > 0L) {
                            return if (value < 10_000_000_000L) value * 1000L else value
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w("Failed to get file timestamp: ${e.message}")
        }

        return fallback
    }

    /**
     * Upload media file to node and return its IPFS cid with its media type.
     * For videos, first tries to upload to net disk URL, then falls back to IPFS method.
     */
    @OptIn(UnstableApi::class)
    suspend fun uploadToIPFS(
        uri: Uri,
        referenceId: MimeiId? = null
    ): MimeiFileType? {
        // Get file name
        var fileName: String? = null
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if ((cursor.moveToFirst()) && (cursor.columnCount > 0)) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        fileName = cursor.getString(nameIndex)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG)
                .w("Failed to get file name from content resolver: ${e.message}")
            // Fallback: try to get filename from URI
            fileName = uri.lastPathSegment
        }

        val fileTimestamp = getFileTimestamp(uri)

        // Determine MediaType based on MIME type
        val mimeType = try {
            context.contentResolver.getType(uri)
        } catch (e: Exception) {
            Timber.tag(TAG).w("Failed to get MIME type: ${e.message}")
            null
        }

        // HEIC/HEIF cannot be shown by Chrome, Edge or Firefox. Post it as JPEG at
        // 80%, as iOS and TweetWeb do.
        if (mimeType == "image/heic" || mimeType == "image/heif" ||
            fileName?.substringAfterLast('.', "")?.lowercase() in setOf("heic", "heif")
        ) {
            val jpeg = heicToJpeg(uri) ?: return null
            return try {
                val jpegName = (fileName?.substringBeforeLast('.') ?: "image") + ".jpg"
                uploadToIPFSOriginal(Uri.fromFile(jpeg), jpegName, fileTimestamp, referenceId, MediaType.Image)
            } finally {
                jpeg.delete()
            }
        }

        val mediaType = when {
            mimeType?.startsWith("image/") == true -> MediaType.Image
            mimeType?.startsWith("video/") == true -> MediaType.Video
            mimeType?.startsWith("audio/") == true -> MediaType.Audio
            mimeType == "application/pdf" -> MediaType.PDF
            mimeType == "application/zip" || mimeType == "application/x-zip-compressed" || 
            mimeType == "application/x-rar-compressed" || mimeType == "application/x-7z-compressed" -> MediaType.Zip
            mimeType == "application/msword" || mimeType == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> MediaType.Word
            mimeType == "application/vnd.ms-excel" || mimeType == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> MediaType.Excel
            mimeType == "application/vnd.ms-powerpoint" || mimeType == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> MediaType.PPT
            mimeType?.startsWith("text/plain") == true -> MediaType.Txt
            mimeType?.startsWith("text/html") == true -> MediaType.Html
            else -> {
                // Fallback: try to determine type from file extension
                val extension = fileName?.substringAfterLast('.', "")?.lowercase()
                val extensionType = when (extension) {
                    "jpg", "jpeg", "png", "gif", "webp", "bmp", "tiff", "tif" -> MediaType.Image
                    "mp4", "avi", "mov", "mkv", "webm", "m4v", "3gp" -> MediaType.Video
                    "mp3", "wav", "aac", "ogg", "flac", "m4a" -> MediaType.Audio
                    "pdf" -> MediaType.PDF
                    "zip", "rar", "7z" -> MediaType.Zip
                    "doc", "docx" -> MediaType.Word
                    "xls", "xlsx" -> MediaType.Excel
                    "ppt", "pptx" -> MediaType.PPT
                    "txt", "rtf", "csv" -> MediaType.Txt
                    "html", "htm" -> MediaType.Html
                    else -> MediaType.Unknown
                }
                
                // If extension detection failed, use FileTypeDetector for magic bytes detection
                if (extensionType == MediaType.Unknown) {
                    FileTypeDetector.detectFileType(context, uri, fileName)
                } else {
                    extensionType
                }
            }
        }

        // Regular videos are normalized first, then routed to progressive MP4 or HLS by size.
        // HLS_VIDEO type is already processed and uploads directly.
        if (mediaType == MediaType.Video || mediaType == MediaType.HLS_VIDEO) {
            return if (mediaType == MediaType.Video) {
                processVideoWithRouting(uri, fileName, fileTimestamp, referenceId)
            } else {
                // HLS_VIDEO type - already processed, upload directly
                uploadToIPFSOriginal(uri, fileName, fileTimestamp, referenceId, MediaType.HLS_VIDEO)
            }
        }

        // Fall back to original IPFS method for non-video files
        return uploadToIPFSOriginal(uri, fileName, fileTimestamp, referenceId, mediaType)
    }

    /**
     * Route normal video uploads like iOS:
     * - Full/play normalize to MP4 first.
     * - Normalized videos up to 50MB upload as progressive MP4.
     * - Larger videos use HLS when the cloud drive service is configured.
     */
    private suspend fun processVideoWithRouting(
        uri: Uri,
        fileName: String?,
        fileTimestamp: Long,
        referenceId: MimeiId?
    ): MimeiFileType? {
        return try {
            val originalFileSize = getFileSize(uri) ?: 0L
            val sourceBitrateK = VideoManager.getVideoBitrate(context, uri)?.let { it / 1000 }
            val normalizedVideo = normalizeVideoToFile(uri)
                ?: return uploadToIPFSOriginal(uri, fileName, fileTimestamp, referenceId, MediaType.Video)

            try {
                Timber.tag(TAG).d("Normalized video size: ${normalizedVideo.sizeBytes / (1024 * 1024)}MB")

                if (normalizedVideo.sizeBytes <= PROGRESSIVE_VIDEO_THRESHOLD_BYTES) {
                    Timber.tag(TAG).d("Normalized video <=50MB, uploading as progressive MP4")
                    return uploadToIPFSOriginal(
                        normalizedVideo.uri,
                        fileName,
                        fileTimestamp,
                        referenceId,
                        MediaType.Video
                    )
                }

                if (appUser.cloudDrivePort <= 0) {
                    Timber.tag(TAG).w("No valid cloudDrivePort; falling back from HLS to progressive video")
                    showProgressiveVideoFallbackToast()
                    return uploadToIPFSOriginal(
                        normalizedVideo.uri,
                        fileName,
                        fileTimestamp,
                        referenceId,
                        MediaType.Video
                    )
                }

                if (!isConversionServerAvailable()) {
                    Timber.tag(TAG).w("HLS conversion server unavailable; falling back to progressive video")
                    return uploadToIPFSOriginal(
                        normalizedVideo.uri,
                        fileName,
                        fileTimestamp,
                        referenceId,
                        MediaType.Video
                    )
                }

                Timber.tag(TAG).d("Normalized video >50MB, uploading through HLS path")
                val processingService = LocalVideoProcessingService(context, httpClient, appUser)
                when (val result = processingService.processNormalizedVideo(
                    uri = normalizedVideo.uri,
                    fileName = fileName ?: "video",
                    fileTimestamp = fileTimestamp,
                    referenceId = referenceId,
                    originalFileSize = originalFileSize,
                    normalizedSize = normalizedVideo.sizeBytes,
                    normalizedResolution = normalizedVideo.resolutionValue,
                    sourceBitrateK = normalizedVideo.sourceBitrateK ?: sourceBitrateK
                )) {
                    is LocalVideoProcessingService.VideoProcessingResult.Success -> result.mimeiFile
                    is LocalVideoProcessingService.VideoProcessingResult.Error -> {
                        Timber.tag(TAG).w("HLS processing failed: ${result.message}; falling back to progressive video")
                        uploadToIPFSOriginal(
                            normalizedVideo.uri,
                            fileName,
                            fileTimestamp,
                            referenceId,
                            MediaType.Video
                        )
                    }
                }
            } finally {
                if (normalizedVideo.file.exists()) {
                    normalizedVideo.file.delete()
                }
            }
            
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error in video processing")
            uploadToIPFSOriginal(uri, fileName ?: "video", fileTimestamp, referenceId, MediaType.Video)
        }
    }

    /**
     * Normalize video to MP4 format and upload via IPFS
     * - Converts video to MP4 format
     * - If resolution > 720p, reduces to 720p
     * - Otherwise keeps original resolution
     * - Uploads the normalized video
     */
    private suspend fun normalizeAndUploadVideo(
        uri: Uri,
        fileName: String?,
        fileTimestamp: Long,
        referenceId: MimeiId?
    ): MimeiFileType? {
        return try {
            val normalizedVideo = normalizeVideoToFile(uri)
            if (normalizedVideo == null) {
                Timber.tag(TAG).d("Falling back to uploading original video as progressive video")
                return uploadToIPFSOriginal(uri, fileName, fileTimestamp, referenceId, MediaType.Video)
            }

            try {
                val result = uploadToIPFSOriginal(
                    normalizedVideo.uri,
                    fileName,
                    fileTimestamp,
                    referenceId,
                    MediaType.Video
                )
                result?.also {
                    Timber.tag(TAG).d("Video uploaded: ${it.mid}")
                }
                result
            } finally {
                if (normalizedVideo.file.exists()) {
                    normalizedVideo.file.delete()
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error in video normalization and upload")
            null
        }
    }

    private suspend fun normalizeVideoToFile(uri: Uri): NormalizedVideo? = withContext(Dispatchers.IO) {
        try {
            Timber.tag(TAG).d("Normalizing video to MP4 before upload routing")

            val videoResolution = VideoManager.getVideoResolution(context, uri)
            val resolutionValue = VideoManager.getVideoResolutionValue(videoResolution)
            val sourceBitrateK = VideoManager.getVideoBitrate(context, uri)?.let { it / 1000 }
            val needsResampling = (resolutionValue ?: 0) > 720

            if (needsResampling) {
                Timber.tag(TAG).d("Video ${videoResolution?.first}x${videoResolution?.second} will be resampled to 720p")
            } else {
                Timber.tag(TAG).d("Video ${videoResolution?.first}x${videoResolution?.second} will keep original resolution")
            }

            val normalizer = VideoNormalizer(context)
            val normalizedFile = File(context.cacheDir, "normalized_${System.currentTimeMillis()}.mp4")

            when (val result = normalizer.normalizeVideo(uri, normalizedFile, needsResampling)) {
                is VideoNormalizer.NormalizationResult.Success -> {
                    val normalizedUri = Uri.fromFile(result.outputFile)
                    val normalizedResolution = VideoManager.getVideoResolutionValue(
                        VideoManager.getVideoResolution(context, normalizedUri)
                    )
                    NormalizedVideo(
                        uri = normalizedUri,
                        file = result.outputFile,
                        sizeBytes = result.outputFile.length(),
                        resolutionValue = normalizedResolution,
                        sourceBitrateK = sourceBitrateK
                    )
                }
                is VideoNormalizer.NormalizationResult.Error -> {
                    Timber.tag(TAG).e("Video normalization failed: ${result.message}")
                    if (normalizedFile.exists()) {
                        normalizedFile.delete()
                    }
                    null
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error normalizing video")
            null
        }
    }

    private suspend fun showProgressiveVideoFallbackToast() {
        withContext(Dispatchers.Main) {
            Toast.makeText(
                context.applicationContext,
                context.getString(R.string.video_upload_progressive_format_warning),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private suspend fun isConversionServerAvailable(): Boolean {
        return try {
            Timber.tag(TAG).d(
                "Checking HLS conversion server - cloudDrivePort: ${appUser.cloudDrivePort}"
            )

            if (appUser.cloudDrivePort <= 0) {
                Timber.tag(TAG).d("No cloudDrivePort configured")
                return false
            }

            val resolvedUrl = appUser.resolveWritableUrl()
            if (resolvedUrl.isNullOrEmpty()) {
                Timber.tag(TAG).w("Cannot resolve writableUrl for HLS conversion server")
                return false
            }

            val tusServerUrl = appUser.tusServerUrl ?: run {
                Timber.tag(TAG).w("No TUS server URL available for HLS conversion")
                return false
            }

            val response = withContext(Dispatchers.IO) {
                try {
                    httpClient.get("$tusServerUrl/health")
                } catch (e: Exception) {
                    Timber.tag(TAG).w("HLS conversion server health check failed: ${e.message}")
                    null
                }
            }

            response?.status == HttpStatusCode.OK
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to check HLS conversion server availability")
            false
        }
    }

    /**
     * Original IPFS upload method for non-video files or fallback
     */
    /**
     * Decodes a HEIC/HEIF image (ImageDecoder applies its rotation) and writes it as
     * a JPEG in the cache directory. Null when it cannot be decoded or written.
     */
    private suspend fun heicToJpeg(uri: Uri): File? = withContext(Dispatchers.IO) {
        try {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, _, _ ->
                // A hardware bitmap cannot be compressed.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val file = File.createTempFile("heic-", ".jpg", context.cacheDir)
            try {
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            } finally {
                bitmap.recycle()
            }
            Timber.tag(TAG).d("HEIC converted to JPEG: ${file.length() / 1024}KB")
            file
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Could not convert HEIC to JPEG")
            null
        }
    }

    private suspend fun uploadToIPFSOriginal(
        uri: Uri,
        fileName: String?,
        fileTimestamp: Long,
        referenceId: MimeiId?,
        mediaType: MediaType
    ): MimeiFileType? {
        currentCoroutineContext().ensureActive()
        // Resolve writableUrl before using writableClient (with retry)
        var resolvedUrl: String? = null
        var lastError: String?
        for (attempt in 1..3) {
            resolvedUrl = appUser.resolveWritableUrl()
            if (!resolvedUrl.isNullOrEmpty()) {
                Timber.tag(TAG).d("Successfully resolved writableUrl on attempt $attempt: $resolvedUrl")
                break
            } else {
                lastError = "Failed to resolve writableUrl (attempt $attempt/3)"
                Timber.tag(TAG).w(lastError)
                if (attempt < 3) {
                    delay((1000 * attempt).milliseconds)
                }
            }
        }
        
        if (resolvedUrl.isNullOrEmpty()) {
            Timber.tag(TAG).e("Failed to resolve writableUrl after 3 attempts")
            return null
        }
        val writableClient = HproseClientPool.getWritableClient(
            resolvedUrl,
            UPLOAD_IPFS_TIMEOUT_MS
        ) ?: run {
            Timber.tag(TAG).e("Writable client not available after resolving writableUrl: $resolvedUrl")
            return null
        }

        var offset = 0L
        var byteRead: Int
        val buffer = ByteArray(TW_CONST.CHUNK_SIZE)
        val request = mutableMapOf("aid" to appId, "ver" to "last", "offset" to "0")

        try {
            Timber.tag(TAG).d("Starting file upload, opening input stream...")
            context.contentResolver.openInputStream(uri)?.use { stream ->
                Timber.tag(TAG).d("Input stream opened, starting upload loop...")
                var chunkCount = 0
                while (stream.read(buffer).also { byteRead = it } != -1) {
                    currentCoroutineContext().ensureActive()
                    chunkCount++
                    if (chunkCount % 10 == 0) {
                        Timber.tag(TAG).d("Upload progress: $chunkCount chunks, ${offset / 1024}KB uploaded")
                    }
                    val chunk = if (byteRead == buffer.size) buffer else buffer.copyOf(byteRead)
                    val handle = writableClient.runUploadAware<String>("upload_ipfs", request, listOf(chunk), MAX_CHUNK_TIMEOUT_MS)
                    if (handle.isNullOrBlank()) {
                        Timber.tag(TAG).e("Attachment upload chunk at offset $offset was not acknowledged")
                        return null
                    }
                    request["fsid"] = handle
                    offset += byteRead
                    request["offset"] = offset.toString()
                    currentCoroutineContext()[UploadDeadline]?.progressed("upload_ipfs", offset)
                }
                Timber.tag(TAG).d("Upload loop completed: $chunkCount chunks, ${offset / 1024}KB total")
            } ?: run {
                Timber.tag(TAG).e("Failed to open input stream for URI: $uri")
                return null
            }
            if (offset == 0L) return null
            // Do not know the tweet mid yet, cannot add reference as 2nd argument.
            // Do it later when uploading tweet.
            request["finished"] = "true"
            referenceId?.let { request["referenceid"] = it }

            Timber.tag(TAG).d("Calling final upload_ipfs to complete upload...")
            val cid = writableClient.runUploadAware<String>("upload_ipfs", request.toMap())
            Timber.tag(TAG).d("Final upload_ipfs returned: ${cid ?: "null"}")
            if (cid == null) {
                Timber.tag(TAG).e("Final upload_ipfs returned null")
                return null
            }

            // Calculate file size - use the offset which represents total bytes uploaded
            val fileSize = offset

            // Calculate aspect ratio for image or video
            val aspectRatio = when (mediaType) {
                MediaType.Image -> {
                    val ratio = getImageAspectRatio(uri)
                    // Fallback to 4:3 if aspect ratio calculation fails
                    ratio ?: (4f / 3f).also { 
                        Timber.tag(TAG).w("Using fallback aspect ratio 4:3 for image")
                    }
                }
                MediaType.Video -> {
                    VideoManager.getVideoAspectRatio(context, uri)
                }
                else -> null
            }

            Timber.tag(TAG).d("Upload complete: $cid (${fileSize / 1024}KB)")
            return MimeiFileType(cid, mediaType, fileSize, fileName, fileTimestamp, aspectRatio)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Attachment upload failed")
        }
        return null
    }

    /**
     * Calculate file size from URI
     * @param uri File URI
     * @return File size in bytes, or null if calculation fails
     */
    suspend fun getFileSize(uri: Uri): Long? =
        withContext(Dispatchers.IO) {
            return@withContext try {
                var fileSize = 0L
                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    val buffer = ByteArray(8192) // 8KB buffer
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        fileSize += bytesRead
                    }
                }
                fileSize
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to calculate file size for URI: $uri")
                null
            }
        }

    /**
     * Get image aspect ratio considering EXIF orientation
     */
    suspend fun getImageAspectRatio(uri: Uri): Float? =
        withContext(Dispatchers.IO) {
            return@withContext try {
                // Try multiple methods to get image dimensions with EXIF orientation consideration
                var width = 0
                var height = 0
                var orientation = ExifInterface.ORIENTATION_NORMAL
                
                // Method 1: BitmapFactory with inJustDecodeBounds
                try {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        BitmapFactory.decodeStream(input, null, options)
                    }
                    if (options.outWidth > 0 && options.outHeight > 0) {
                        width = options.outWidth
                        height = options.outHeight
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w("BitmapFactory method failed: ${e.message}")
                }
                
                // Method 2: Get EXIF data including orientation
                try {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val exif = ExifInterface(input)
                        
                        // Get dimensions from EXIF if BitmapFactory failed
                        if (width == 0) {
                            width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                            height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                        }
                        
                        // Get orientation for proper aspect ratio calculation
                        orientation = exif.getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w("ExifInterface method failed: ${e.message}")
                }
                
                if (width > 0 && height > 0) {
                    // Calculate aspect ratio considering EXIF orientation
                    val aspectRatio = when (orientation) {
                        ExifInterface.ORIENTATION_ROTATE_90,
                        ExifInterface.ORIENTATION_ROTATE_270,
                        ExifInterface.ORIENTATION_TRANSPOSE,
                        ExifInterface.ORIENTATION_TRANSVERSE -> {
                            // For 90/270 degree rotations, swap width and height
                            height.toFloat() / width.toFloat()
                        }
                        else -> {
                            // For normal orientation, use width/height
                            width.toFloat() / height.toFloat()
                        }
                    }
                    
                    aspectRatio
                } else {
                    Timber.tag(TAG).w("Could not determine image dimensions")
                    null
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error calculating image aspect ratio for URI: $uri")
                null
            }
        }
}
