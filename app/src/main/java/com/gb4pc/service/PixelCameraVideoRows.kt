package com.gb4pc.service

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.gb4pc.Constants
import com.gb4pc.util.DebugLog

/**
 * What [OverlayService] reads of MediaStore's video rows for the file signal of a recording
 * (issue #1500; see [RecordingDetector]).
 *
 * The filter in [pendingRecordingPath] is what keeps another app's pending video, such as a
 * download or a screen recording in progress, from hiding the button.
 */
internal class PixelCameraVideoRows(
    private val contentResolver: ContentResolver,
) {
    /**
     * The id of the video row a change notification names, or null when [uri] names no single
     * row, as a change to the collection as a whole does.
     */
    fun rowIdOf(uri: Uri?): Long? = uri?.lastPathSegment?.toLongOrNull()

    /**
     * The file of video row [rowId] if the row is pending and Pixel Camera's, else null.
     *
     * A query for a row by its id returns a pending row, which a query for the collection leaves
     * out by default. The row of another app is returned only with video read access.
     */
    fun pendingRecordingPath(rowId: Long): String? {
        // Pending rows, and the two columns that describe them, exist from API 29.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        // DATA is deprecated as a way to open a file. It is used here for the path alone, which
        // is what Os.stat takes; MediaProvider refuses to open another app's pending file anyway.
        @Suppress("DEPRECATION")
        val projection =
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            )
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rowId)
        return try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val pending = cursor.getInt(1) == 1
                val owner = cursor.getString(2)
                if (pending && owner == Constants.PIXEL_CAMERA_PACKAGE) cursor.getString(0) else null
            }
        } catch (e: SecurityException) {
            // The video permission was revoked after the observer was registered.
            DebugLog.log("Video row query refused: ${e.message}")
            null
        }
    }
}
