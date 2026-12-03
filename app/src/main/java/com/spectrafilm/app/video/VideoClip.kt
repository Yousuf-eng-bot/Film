/*
 * Film (Yousuf-eng-bot) — video source wrapper. GPLv3.
 * Film modeling powered by spektrafilm (Andrea Volpato).
 *
 * MediaMetadataRetriever behind a narrow, closeable surface for the Video Lab:
 * open a picked clip, read its metadata (duration/size/fps/transfer) and pull
 * individual frames as scaled ARGB bitmaps. Frames are returned upright (the
 * retriever applies rotation) — width/height below are the FRAME's, which is what
 * the preview surface and the exporter both need.
 *
 * Deliberately conservative API use: MediaMetadataRetriever.getFrameAtTime +
 * MediaExtractor for track colour-transfer. The newer one-shot scaled-frame
 * retrieval (API 27) and retriever.getTrackFormat (API 28) do not resolve against
 * this project's compileSdk 37 android.jar (removed in the media rewrite), and
 * the older paths work on every minSdk 24+ device anyway.
 *
 * Everything returns null instead of throwing; the caller shows a status and
 * keeps working.
 */
package com.spectrafilm.app.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.spectrafilm.app.VideoTransfer
import com.spectrafilm.app.classifyVideoTransfer
import com.spectrafilm.app.isHdr

/** One clip's routing-relevant metadata. All values are best-effort. */
internal data class VideoMeta(
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val fps: Float,
    val transfer: VideoTransfer,
) {
    val durationSeconds: Float get() = durationUs / 1_000_000f
    /** True when the clip carries an HDR transfer this build cannot simulate yet. */
    val isHdr: Boolean get() = transfer.isHdr()
}

/**
 * One open clip. Thread-safe by construction: every retriever call runs under the
 * clip's own lock (the Video Lab's bake probe, scrub, playback loop and export loop
 * all decode from different coroutines — concurrent getFrameAtTime on one retriever
 * crashes on real devices with IllegalStateException("Image is already closed"), the
 * field report this fixes). All frame calls return null instead of throwing.
 */
internal class VideoClip private constructor(
    private val ctx: Context,
    private val uri: Uri,
    private var retriever: MediaMetadataRetriever,
    val meta: VideoMeta,
) : AutoCloseable {

    private val lock = Any()

    @Volatile
    private var closed = false

    override fun close() {
        synchronized(lock) {
            closed = true
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) retriever.close() else retriever.release()
            }
        }
    }

    /**
     * Nearest frame at [us], scaled so the long edge is about [longEdge] px (never
     * enlarged). Returns null when that timestamp has no frame or the clip is closed.
     * One decoder hiccup rebuilds the retriever and retries once: a retriever that
     * wedged mid-decode keeps failing otherwise, which read as "video never plays".
     */
    fun frameArgb(us: Long, longEdge: Int): Bitmap? = synchronized(lock) {
        if (closed) return null
        val first = decodeFrame(us, longEdge)
        if (first != null) return first
        if (closed) return null
        if (!rebuildRetriever()) return null
        if (closed) return null
        decodeFrame(us, longEdge)
    }

    private fun decodeFrame(us: Long, longEdge: Int): Bitmap? {
        // Fall back through the seek options: OPTION_CLOSEST (exact frame) times out or
        // returns null on some devices for large/HEVC frames (a 4K clip read "frames
        // can't be read" on a Snapdragon 750G), while the sync variants reliably return
        // a nearby keyframe. A preview/export frame from the nearest keyframe is far
        // better than no frame; OPTION_CLOSEST is tried first, so exact frames win
        // wherever the device supports them.
        for (option in DECODE_OPTIONS) {
            val source = try {
                retriever.getFrameAtTime(us, option) ?: continue
            } catch (_: Exception) {
                // A released/failed retriever throws framework exceptions (e.g. "Image
                // is already closed"); the caller only understands "no frame".
                continue
            }
            val longSource = maxOf(source.width, source.height)
            if (longSource <= longEdge) return source
            val scale = longEdge.toFloat() / longSource
            val targetW = (source.width * scale).toInt().coerceAtLeast(1)
            val targetH = (source.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
            if (scaled !== source) source.recycle()
            return scaled
        }
        return null
    }

    /** Reopen the data source once, after a decode failure. False when impossible. */
    private fun rebuildRetriever(): Boolean = runCatching {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) retriever.close() else retriever.release()
        }
        val fresh = MediaMetadataRetriever()
        fresh.setDataSource(ctx, uri)
        retriever = fresh
        true
    }.getOrDefault(false)

    companion object {
        private const val FALLBACK_FPS = 24f

        /** Frame-seek options tried in order; see [decodeFrame]. */
        private val DECODE_OPTIONS = intArrayOf(
            MediaMetadataRetriever.OPTION_CLOSEST,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
            MediaMetadataRetriever.OPTION_NEXT_SYNC,
        )

        /** Open a local clip; null when unreadable or plainly not a video. */
        fun open(ctx: Context, uri: Uri): VideoClip? = runCatching {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(ctx, uri)
            val durationUs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull()?.times(1000) ?: return null
            val width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
            )?.toIntOrNull() ?: return null
            val height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
            )?.toIntOrNull() ?: return null
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
            )?.toIntOrNull() ?: 0
            val fps = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE,
            )?.toFloatOrNull()?.takeIf { it in 1f..240f } ?: FALLBACK_FPS
            val transfer = classifyTrackTransfer(ctx, uri)
            // 90/270 clips: the retriever's frames come back upright, so swap.
            val uprightW = if (rotation == 90 || rotation == 270) height else width
            val uprightH = if (rotation == 90 || rotation == 270) width else height
            VideoClip(
                ctx, uri, retriever,
                VideoMeta(durationUs, uprightW, uprightH, fps, transfer),
            )
        }.getOrNull()

        /**
         * Read the video track's colour transfer via MediaExtractor (works on every
         * supported API level, unlike retriever.getTrackFormat which is gone from
         * the compileSdk 37 stubs). UNKNOWN when nothing honest is declared.
         */
        private fun classifyTrackTransfer(ctx: Context, uri: Uri): VideoTransfer {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(ctx, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/")) continue
                    val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    } else null
                    return classifyVideoTransfer(transfer)
                }
                return VideoTransfer.UNKNOWN
            } catch (_: Exception) {
                return VideoTransfer.UNKNOWN
            } finally {
                extractor.release()
            }
        }
    }
}
