package com.gb4pc.service

import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.gb4pc.Constants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [PixelCameraVideoRows] (issue #1500): which video rows count as a recording in
 * progress, and which notifications name a row.
 *
 * A stand-in provider answers for MediaStore. It returns each row's columns by name, in the
 * order the query asks for them, so a filter that read the wrong column would fail here. What it
 * cannot show is which rows the real MediaStore lets GB4PC see; `PixelCameraOverlayE2ETest`
 * covers that on a device.
 */
@RunWith(RobolectricTestRunner::class)
class PixelCameraVideoRowsRobolectricTest {
    /** A video row as MediaStore would describe it. */
    private data class Row(
        val path: String,
        val pending: Boolean,
        val owner: String?,
    )

    /** Answers a query for one video row by its id from [rows]. */
    class StandInMediaProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): Cursor {
            queriedUris.add(uri)
            if (refuseQueries) throw SecurityException("no video read access")
            val cursor = MatrixCursor(projection)
            rows[ContentUris.parseId(uri)]?.let { row ->
                val values =
                    projection!!.map { column ->
                        when (column) {
                            MediaStore.MediaColumns.DATA -> row.path
                            MediaStore.MediaColumns.IS_PENDING -> if (row.pending) 1 else 0
                            MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> row.owner
                            else -> error("Unexpected column $column")
                        }
                    }
                cursor.addRow(values)
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<String>?,
        ) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<String>?,
        ) = 0
    }

    private companion object {
        val rows = mutableMapOf<Long, Row>()
        val queriedUris = mutableListOf<Uri>()
        var refuseQueries = false

        const val PENDING_FILE = "/storage/emulated/0/DCIM/Camera/.pending-1798700400-_PXL_5942.mp4"
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val videoRows = PixelCameraVideoRows(app.contentResolver)

    @Before
    fun setUp() {
        rows.clear()
        queriedUris.clear()
        refuseQueries = false
        Robolectric.buildContentProvider(StandInMediaProvider::class.java).create(MediaStore.AUTHORITY)
    }

    // ── Which rows count ──────────────────────────────────────────────────────

    @Test
    fun `a pending row of Pixel Camera's gives its file`() {
        rows[7] = Row(PENDING_FILE, pending = true, owner = Constants.PIXEL_CAMERA_PACKAGE)

        assertEquals(PENDING_FILE, videoRows.pendingRecordingPath(7))
        assertEquals(
            "The row is asked for by its id, which is what returns a pending row",
            listOf(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, 7)),
            queriedUris,
        )
    }

    /** A download, a screen recording, or a clip a messaging app saves while the camera is open. */
    @Test
    fun `another app's pending row does not count`() {
        rows[7] = Row("/storage/emulated/0/Movies/.pending-1798700400-clip.mp4", pending = true, owner = "com.example.recorder")

        assertNull(videoRows.pendingRecordingPath(7))
    }

    @Test
    fun `a pending row with no owner does not count`() {
        rows[7] = Row(PENDING_FILE, pending = true, owner = null)

        assertNull(videoRows.pendingRecordingPath(7))
    }

    /** The row of a recording that has been saved: this is what ends the file signal. */
    @Test
    fun `a published row of Pixel Camera's does not count`() {
        rows[7] = Row("/storage/emulated/0/DCIM/Camera/PXL_20261231_065304554.mp4", pending = false, owner = Constants.PIXEL_CAMERA_PACKAGE)

        assertNull(videoRows.pendingRecordingPath(7))
    }

    @Test
    fun `a row that is gone does not count`() {
        assertNull(videoRows.pendingRecordingPath(7))
    }

    /** Video read access can be revoked after the observer was registered. */
    @Test
    fun `a refused query counts nothing`() {
        rows[7] = Row(PENDING_FILE, pending = true, owner = Constants.PIXEL_CAMERA_PACKAGE)
        refuseQueries = true

        assertNull(videoRows.pendingRecordingPath(7))
    }

    /** MediaStore has no pending rows, and neither of the two columns, below API 29. */
    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `nothing is queried below API 29`() {
        rows[7] = Row(PENDING_FILE, pending = true, owner = Constants.PIXEL_CAMERA_PACKAGE)

        assertNull(videoRows.pendingRecordingPath(7))
        assertEquals(emptyList<Uri>(), queriedUris)
    }

    // ── Which notifications name a row ────────────────────────────────────────

    @Test
    fun `a notification for one row gives its id`() {
        val rowUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, 1234)

        assertEquals(1234L, videoRows.rowIdOf(rowUri))
    }

    @Test
    fun `a notification for the collection as a whole, or with no uri, names no row`() {
        assertNull(videoRows.rowIdOf(MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
        assertNull(videoRows.rowIdOf(null))
    }
}
