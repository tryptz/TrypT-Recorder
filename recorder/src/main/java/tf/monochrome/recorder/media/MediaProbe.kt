package tf.monochrome.recorder.media

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tf.monochrome.recorder.editor.model.MediaRef

/** Reads what the editor needs to know about a file before it goes on the timeline. */
object MediaProbe {
    suspend fun probe(context: Context, uri: Uri): MediaRef? = withContext(Dispatchers.IO) {
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (type != null && type.startsWith("image/")) return@withContext still(context, uri, type)
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: return@withContext null
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            // Players and Media3 show the frame upright; so does the editor.
            if (rotation % 180 != 0) w = h.also { h = w }
            MediaRef(
                uri = uri.toString(),
                displayName = displayName(context, uri),
                durationUs = durationMs * 1000,
                width = w,
                height = h,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                frameRate = if (hasVideo) frameRate(context, uri) else 0f,
            )
        } catch (e: Exception) {
            Log.w("MediaProbe", "cannot read $uri", e)
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * A still picture: its size as shown, which for a photo the camera saved
     * sideways means turned by its EXIF orientation — Media3 turns it the
     * same way when it draws it. Only the header is read; nothing is decoded.
     */
    private fun still(context: Context, uri: Uri, type: String): MediaRef? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var w = bounds.outWidth
        var h = bounds.outHeight
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        if (orientation in SIDEWAYS) w = h.also { h = w }
        if (w <= 0 || h <= 0) {
            null
        } else {
            MediaRef(
                uri = uri.toString(),
                displayName = displayName(context, uri),
                durationUs = MediaRef.STILL_MAX_US,
                width = w,
                height = h,
                hasVideo = true,
                hasAudio = false,
                frameRate = MediaRef.STILL_FPS,
                stillMime = type,
            )
        }
    } catch (e: Exception) {
        Log.w("MediaProbe", "cannot read picture $uri", e)
        null
    }

    /** EXIF orientations that turn the picture a quarter turn, so width and height swap. */
    private val SIDEWAYS = setOf(
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE,
    )

    /**
     * Reads the timestamps of the first few hundred video frames — sample
     * metadata only, nothing is decoded — and estimates the rate the motion
     * was recorded at ([FrameTiming]).
     */
    private fun frameRate(context: Context, uri: Uri): Float {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return 0f
            ex.selectTrack(track)
            val times = ArrayList<Long>(FRAMES_SAMPLED)
            while (times.size < FRAMES_SAMPLED && ex.sampleTime >= 0) {
                times += ex.sampleTime
                if (!ex.advance()) break
            }
            FrameTiming.peakFrameRate(times)
        } catch (e: Exception) {
            Log.w("MediaProbe", "frame timing unreadable for $uri", e)
            0f
        } finally {
            runCatching { ex.release() }
        }
    }

    private const val FRAMES_SAMPLED = 600

    fun displayName(context: Context, uri: Uri): String =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Clip"
}
