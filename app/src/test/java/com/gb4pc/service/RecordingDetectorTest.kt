package com.gb4pc.service

import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Unit tests for [RecordingDetector] (issue #1500): each signal alone, a pause, activation while
 * a recording is already running, a row that is deleted, a row that is published with no
 * notification, rows that change while the overlay is inactive, and the rows forgotten and kept
 * when the cameras are released.
 *
 * The microphone, the MediaStore rows, and the files' disk usage are plain fields the tests set,
 * and the handler is a mock that keeps what is posted to it, so the tests run on the plain JVM
 * and decide when a poll fires.
 */
class RecordingDetectorTest {
    private var camcorderActive = false

    /** What a query for each row returns: the file of a pending Pixel Camera row, else absent. */
    private val pendingPaths = mutableMapOf<Long, String>()

    /**
     * `st_blocks` by path. A path that is absent cannot be read, as straight after an insert or
     * once the file is gone.
     */
    private val blocks = mutableMapOf<String, Long>()

    private val posted = mutableListOf<Runnable>()
    private val reported = mutableListOf<Boolean>()
    private var fileReads = 0
    private val rowQueries = mutableListOf<Long>()

    private lateinit var detector: RecordingDetector

    @Before
    fun setUp() {
        val handler: Handler =
            mock {
                on { postDelayed(any(), any()) } doAnswer {
                    posted.add(it.getArgument(0))
                    true
                }
            }
        doAnswer {
            posted.remove(it.getArgument<Runnable>(0))
            null
        }.whenever(handler).removeCallbacks(any<Runnable>())
        detector =
            RecordingDetector(
                handler = handler,
                isCamcorderCaptureActive = { camcorderActive },
                pendingRecordingPath = {
                    rowQueries.add(it)
                    pendingPaths[it]
                },
                allocatedBlocks = {
                    fileReads++
                    blocks[it]
                },
                onRecordingChanged = { reported.add(it) },
            )
    }

    /** Runs the poll that is waiting, failing if there is not exactly one. */
    private fun firePoll() {
        assertEquals("Exactly one poll should be waiting", 1, posted.size)
        posted.removeAt(0).run()
    }

    private fun insertPendingRow(
        rowId: Long,
        path: String,
        allocated: Long?,
    ) {
        pendingPaths[rowId] = path
        if (allocated != null) blocks[path] = allocated
        detector.onVideoRowChanged(rowId)
    }

    private fun publishOrDeleteRow(rowId: Long) {
        pendingPaths.remove(rowId)
        detector.onVideoRowChanged(rowId)
    }

    // ── Microphone signal ───────────────────────────────────────────────────

    @Test
    fun `a camcorder capture starts and stops a recording`() {
        detector.onOverlayActivated()
        assertFalse(detector.isRecording)

        camcorderActive = true
        detector.onRecordingConfigsChanged()
        assertTrue(detector.isRecording)

        camcorderActive = false
        detector.onRecordingConfigsChanged()
        assertFalse(detector.isRecording)
        assertEquals(listOf(true, false), reported)
    }

    @Test
    fun `a capture already running when the overlay activates is found without a callback`() {
        camcorderActive = true

        detector.onOverlayActivated()

        assertTrue("Registering a recording callback does not deliver the current state", detector.isRecording)
    }

    @Test
    fun `a capture while the overlay is inactive reports nothing`() {
        camcorderActive = true
        detector.onRecordingConfigsChanged()

        assertFalse(detector.isRecording)
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `a callback that changes nothing is not reported again`() {
        detector.onOverlayActivated()
        camcorderActive = true
        detector.onRecordingConfigsChanged()
        detector.onRecordingConfigsChanged()

        assertEquals(listOf(true), reported)
    }

    // ── File signal ─────────────────────────────────────────────────────────

    @Test
    fun `a pending row counts once its file has space allocated and until it is published`() {
        detector.onOverlayActivated()

        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)
        assertFalse("An empty pending file is Video mode idling, not a recording", detector.isRecording)

        blocks["/dcim/a.mp4"] = 8
        firePoll()
        assertTrue(detector.isRecording)

        publishOrDeleteRow(7)
        assertFalse(detector.isRecording)
        assertEquals(listOf(true, false), reported)
    }

    @Test
    fun `a pause, where the file stops growing, keeps the recording`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 2160)
        assertTrue(detector.isRecording)

        // An update to the row that leaves it pending, and a file that has not grown.
        detector.onVideoRowChanged(7)

        assertTrue(detector.isRecording)
        assertEquals(listOf(true), reported)
    }

    @Test
    fun `a file that cannot be read yet is read again at the next poll`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = null)
        assertFalse(detector.isRecording)

        blocks["/dcim/a.mp4"] = 8
        firePoll()

        assertTrue(detector.isRecording)
    }

    @Test
    fun `polling goes on for as long as a row is tracked, written or not`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)

        firePoll()
        firePoll()
        blocks["/dcim/a.mp4"] = 8
        firePoll()
        assertTrue(detector.isRecording)
        firePoll()

        publishOrDeleteRow(7)
        assertTrue("Nothing is left to read", posted.isEmpty())
    }

    /**
     * The notification of a publish is not delivered reliably on every device, least of all a
     * locked one (see [MediaObserverRetry]). Publishing renames the file, so the next read of the
     * pending file fails, and the row is looked up again.
     */
    @Test
    fun `a written row published with no notification ends the recording at the next poll`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/.pending-a.mp4", allocated = 912)
        assertTrue(detector.isRecording)

        // Published: the row is no longer pending and its file has its final name. No
        // onVideoRowChanged follows.
        pendingPaths.remove(7)
        blocks.remove("/dcim/.pending-a.mp4")
        firePoll()

        assertFalse(detector.isRecording)
        assertTrue("Nothing is left to read", posted.isEmpty())
        assertEquals(listOf(true, false), reported)
    }

    @Test
    fun `a written row whose file cannot be read once, and is still pending, keeps the recording`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/.pending-a.mp4", allocated = 912)

        blocks.remove("/dcim/.pending-a.mp4")
        firePoll()

        assertTrue("The row is still pending, so the recording goes on", detector.isRecording)
        assertEquals(listOf(true), reported)
    }

    @Test
    fun `an unwritten row deleted with no notification stops being read`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/.pending-a.mp4", allocated = 0)

        pendingPaths.remove(7)
        blocks.remove("/dcim/.pending-a.mp4")
        firePoll()

        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `of a time lapse's two rows the written one is enough and the empty one keeps being read`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)
        insertPendingRow(8, "/dcim/b.mp4", allocated = 8)

        assertTrue(detector.isRecording)
        assertEquals("The empty row is still polled", 1, posted.size)

        // At the stop the empty row is deleted and the written one is published.
        publishOrDeleteRow(7)
        assertTrue(detector.isRecording)
        publishOrDeleteRow(8)
        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a row that is deleted, not published, ends the recording`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)
        assertTrue(detector.isRecording)

        publishOrDeleteRow(7)

        assertFalse(detector.isRecording)
    }

    @Test
    fun `a row that is not a pending Pixel Camera row is ignored`() {
        detector.onOverlayActivated()
        blocks["/movies/other.mp4"] = 4096

        // The query finds nothing for this row: another app's, or already published.
        detector.onVideoRowChanged(9)

        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `another app's row changing does not read the tracked files again`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)
        val readsBefore = fileReads

        detector.onVideoRowChanged(8)

        assertEquals(listOf(7L, 8L), rowQueries)
        assertEquals("A row that is not tracked must not cost a read of the tracked files", readsBefore, fileReads)
        assertEquals("The poll of the tracked row must still be waiting", 1, posted.size)
    }

    @Test
    fun `a row inserted before the overlay activates is read on activation`() {
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)
        assertFalse(detector.isRecording)
        assertEquals("No file is read while the overlay is inactive", 0, fileReads)
        assertTrue("MediaStore is not queried while the overlay is inactive", rowQueries.isEmpty())

        detector.onOverlayActivated()

        assertTrue(detector.isRecording)
    }

    /**
     * The service hears of every video row that changes on the device, for as long as it runs. A
     * folder of videos copied while the camera is closed must not cost a query for each.
     */
    @Test
    fun `only the newest rows to change while the overlay is inactive are looked up at activation`() {
        for (rowId in 1L..100L) detector.onVideoRowChanged(rowId)
        insertPendingRow(101, "/dcim/a.mp4", allocated = 8)
        assertTrue(rowQueries.isEmpty())

        detector.onOverlayActivated()

        assertTrue("Pixel Camera's row, the newest, must be among those looked up", detector.isRecording)
        assertEquals((86L..101L).toList(), rowQueries)
    }

    @Test
    fun `a row published while the overlay is inactive does not count at the next activation`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)
        // A focus loss in the focusable mode, with the recording still running.
        detector.onOverlayDeactivated()

        publishOrDeleteRow(7)
        blocks.remove("/dcim/a.mp4")
        detector.onOverlayActivated()

        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `deactivation ends the report and the polling, and reactivation finds the recording again`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)
        insertPendingRow(8, "/dcim/b.mp4", allocated = 0)

        // A focus loss in the focusable mode: the recording may be continuing.
        detector.onOverlayDeactivated()
        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())

        detector.onOverlayActivated()
        assertTrue(detector.isRecording)
        assertEquals(listOf(true, false, true), reported)
    }

    @Test
    fun `a row left behind is forgotten once the cameras are released`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)
        assertTrue(detector.isRecording)

        // Pixel Camera crashes: the row stays pending, and the cameras are released.
        detector.onCamerasReleased()
        detector.onOverlayDeactivated()

        detector.onOverlayActivated()
        assertFalse("A leftover row must not hide the button on a later visit", detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `an empty row is kept across a release of the cameras, and counts once it is written`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)

        // The cameras are released for longer than the debounce, as in a slow switch of cameras.
        detector.onOverlayDeactivated()
        detector.onCamerasReleased()
        detector.onOverlayActivated()

        assertEquals("The row must be looked up again at the activation", listOf(7L, 7L), rowQueries)
        assertFalse(detector.isRecording)
        blocks["/dcim/a.mp4"] = 8
        firePoll()
        assertTrue("A recording into the row Pixel Camera already had must be found", detector.isRecording)
    }

    @Test
    fun `a row written since it was last read is forgotten at the release`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 0)

        // Pixel Camera writes to the file and crashes before the next poll.
        blocks["/dcim/a.mp4"] = 8
        detector.onOverlayDeactivated()
        detector.onCamerasReleased()
        detector.onOverlayActivated()

        assertEquals("A row left with data in it must not be looked up again", listOf(7L), rowQueries)
        assertFalse(detector.isRecording)
        assertTrue(posted.isEmpty())
    }

    // ── Both signals ────────────────────────────────────────────────────────

    @Test
    fun `the recording lasts until neither signal holds`() {
        detector.onOverlayActivated()
        camcorderActive = true
        detector.onRecordingConfigsChanged()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 912)

        // At the stop the microphone goes first and the row is published after it.
        camcorderActive = false
        detector.onRecordingConfigsChanged()
        assertTrue(detector.isRecording)

        publishOrDeleteRow(7)
        assertFalse(detector.isRecording)
        assertEquals(listOf(true, false), reported)
    }

    @Test
    fun `reset ends the report and forgets the rows`() {
        detector.onOverlayActivated()
        insertPendingRow(7, "/dcim/a.mp4", allocated = 8)

        detector.reset()
        assertFalse(detector.isRecording)

        detector.onOverlayActivated()
        assertFalse(detector.isRecording)
    }
}
