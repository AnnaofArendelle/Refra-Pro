/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.exifinterface.media.ExifInterface as Exif
import app.photocompressor.engine.EngineResult
import app.photocompressor.engine.ImageInfo
import app.photocompressor.engine.VideoInfo
import app.photocompressor.engine.video.VideoInspector
import app.photocompressor.model.ImageFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Re-check engine results in the private directory before a MediaStore row exists. */
internal object KeepVerifier {
    private val tags = listOf(Exif.TAG_MAKE, Exif.TAG_MODEL, Exif.TAG_SOFTWARE, Exif.TAG_ARTIST,
        Exif.TAG_COPYRIGHT, Exif.TAG_IMAGE_DESCRIPTION, Exif.TAG_USER_COMMENT, Exif.TAG_DATETIME,
        Exif.TAG_DATETIME_ORIGINAL, Exif.TAG_DATETIME_DIGITIZED, Exif.TAG_OFFSET_TIME,
        Exif.TAG_OFFSET_TIME_ORIGINAL, Exif.TAG_OFFSET_TIME_DIGITIZED, Exif.TAG_SUBSEC_TIME,
        Exif.TAG_SUBSEC_TIME_ORIGINAL, Exif.TAG_SUBSEC_TIME_DIGITIZED, Exif.TAG_CAMERA_OWNER_NAME,
        Exif.TAG_BODY_SERIAL_NUMBER, Exif.TAG_LENS_MODEL, Exif.TAG_IMAGE_UNIQUE_ID, Exif.TAG_GPS_LATITUDE,
        Exif.TAG_GPS_LONGITUDE, Exif.TAG_GPS_LATITUDE_REF, Exif.TAG_GPS_LONGITUDE_REF,
        Exif.TAG_GPS_ALTITUDE, Exif.TAG_GPS_TIMESTAMP, Exif.TAG_GPS_DATESTAMP, Exif.TAG_XMP)

    fun verify(context: Context, uri: Uri, result: EngineResult.Compressed, preserve: Boolean): Long? {
        val out = result.output
        check(out.file.isFile && out.file.length() == out.sizeBytes && out.sizeBytes > 0)
        return when (val input = result.info) {
            is ImageInfo -> {
                val format = out.format as ImageFormat
                val source = checkNotNull(context.contentResolver.openInputStream(uri)).use { Exif(it) }
                val target = Exif(out.file)
                val orientation = target.getAttributeInt(Exif.TAG_ORIENTATION, Exif.ORIENTATION_NORMAL)
                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                val bitmap = checkNotNull(BitmapFactory.decodeFile(out.file.path, opts)) { "Output image did not decode" }
                bitmap.recycle()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(out.file.path, bounds)
                check(ImageFormat.fromMimeType(bounds.outMimeType) == format)
                check(KeepPolicy.imageGeometry(bounds.outWidth, bounds.outHeight, orientation, input.exifOrientation,
                    preserve && format.supportsExifWrite, input.width, input.height)) { "Image orientation changed" }
                check(tags.all { tag ->
                    val expected = if (preserve) source.getAttribute(tag) else null
                    target.getAttribute(tag) == expected
                }) { "EXIF policy could not be verified for ${format.displayName}" }
                source.dateTimeOriginal?.takeIf { it > 0 }
            }
            is VideoInfo -> {
                val inspector = VideoInspector(context)
                val source = checkNotNull(inspector.probe(uri, input.sizeBytes))
                val target = checkNotNull(inspector.probe(Uri.fromFile(out.file), out.sizeBytes))
                check(target.containerMime == "video/mp4" && (!input.hasAudio || target.audioTracks > 0))
                check(target.width == out.width && target.height == out.height &&
                    KeepPolicy.videoGeometry(source.width, source.height, target.width, target.height,
                        source.videoDurationMs, target.videoDurationMs)) { "Video orientation or duration changed" }
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(out.file.path)
                    val frame = checkNotNull(retriever.getScaledFrameAtTime(0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 96, 96)) { "Output video did not decode" }
                    frame.recycle()
                } finally { retriever.release() }
                source.captureDate?.let { date ->
                    runCatching {
                        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT).apply {
                            timeZone = TimeZone.getTimeZone("UTC")
                            isLenient = false
                        }.parse(date)?.time?.takeIf { it > 0 }
                    }.getOrNull()
                }
            }
            else -> error("Unknown media type")
        }
    }
}
