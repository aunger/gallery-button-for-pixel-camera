package com.gb4pc.service

import android.os.Handler
import com.gb4pc.Constants
import com.gb4pc.util.DebugLog

/**
 * Tells whether Pixel Camera is recording a video, so the button can give way to the pause
 * control Pixel Camera puts in its place (issue #1500).
 *
 * It reports a recording while the overlay is active and either of two signals holds. The
 * choice of signals, the measurements behind it, and the options rejected are in
 * `docs/video-recording-detection.md`.
 *
 * - **Microphone.** [isCamcorderCaptureActive] says an audio capture with the `CAMCORDER` source
 *   is running. It is read again on every [onRecordingConfigsChanged] and on activation, and no
 *   state is kept between reads: registering a recording callback does not deliver the current
 *   state, and two callbacks can arrive out of order.
 * - **File.** One of Pixel Camera's pending video rows has a file with space allocated. Rows are
 *   learned from [onVideoRowChanged]. A row counts from its first reading above zero until it is
 *   found published or deleted; a pause writes nothing, so growth is not required.
 *
 * MediaStore is read only while the overlay is active, and so are the files, but for one read of
 * each tracked file when the cameras are released ([onCamerasReleased]):
 *
 * - A row that changes while the overlay is inactive is only noted, and looked up when the
 *   overlay activates. It has to be noted, because Pixel Camera can insert its row before the
 *   overlay activates. It is not looked up then, because the service hears of every video row
 *   that changes on the device for as long as it runs.
 * - The file of each tracked row is read every [pollIntervalMs]. A row whose file cannot be read
 *   is looked up again, which is how the end of a recording is noticed when the notification of
 *   the publish does not arrive: publishing renames the file, so the pending file is gone.
 *
 * All Android access is behind the constructor's lambdas, so this class runs in plain JVM unit
 * tests, like [OverlayServiceLogic]. Every method is to be called on [handler]'s thread.
 *
 * @param pendingRecordingPath The file of video row `rowId` if that row is pending and owned by
 *   Pixel Camera, else null.
 * @param allocatedBlocks The file's `st_blocks`, or null when it cannot be read: the file is
 *   gone, or the read came too soon after the row's insert, when it can fail.
 * @param onRecordingChanged Called with the new answer each time it changes.
 */
class RecordingDetector(
    private val handler: Handler,
    private val isCamcorderCaptureActive: () -> Boolean,
    private val pendingRecordingPath: (rowId: Long) -> String?,
    private val allocatedBlocks: (path: String) -> Long?,
    private val onRecordingChanged: (Boolean) -> Unit,
    private val pollIntervalMs: Long = Constants.RECORDING_FILE_POLL_MS,
) {
    var isRecording: Boolean = false
        private set

    private var overlayActive = false

    /**
     * One of Pixel Camera's pending video rows.
     *
     * @property written Whether the file has been read with space allocated.
     */
    private class TrackedRow(
        var path: String,
        var written: Boolean = false,
    )

    /** Pixel Camera's pending video rows, by MediaStore id. */
    private val trackedRows = mutableMapOf<Long, TrackedRow>()

    /**
     * The rows that changed while the overlay was inactive and have not been looked up, oldest
     * first. Held to [MAX_NOTED_ROWS], so a folder of videos copied or deleted while the camera
     * is closed costs nothing now and a bounded number of queries at the next activation.
     */
    private val notedRows = LinkedHashSet<Long>()

    private var pollRunnable: Runnable? = null

    fun onOverlayActivated() {
        overlayActive = true
        notedRows.forEach(::lookUp)
        notedRows.clear()
        evaluate()
    }

    fun onOverlayDeactivated() {
        overlayActive = false
        evaluate()
    }

    /** The set of active audio captures changed. */
    fun onRecordingConfigsChanged() {
        if (overlayActive) evaluate()
    }

    /** MediaStore reported a change to video row [rowId]: an insert, an update, or a delete. */
    fun onVideoRowChanged(rowId: Long) {
        if (!overlayActive) {
            // Removed first, so that the row moves to the newest end.
            notedRows.remove(rowId)
            notedRows.add(rowId)
            if (notedRows.size > MAX_NOTED_ROWS) notedRows.remove(notedRows.first())
            return
        }
        // Every video row that changes on the device arrives here. One that was not tracked and
        // still is not changes nothing, so the files are not read again for it.
        val wasTracked = rowId in trackedRows
        lookUp(rowId)
        if (wasTracked || rowId in trackedRows) evaluate()
    }

    /**
     * Every camera has been released, so nothing is recording.
     *
     * A row whose file has space allocated at this moment is one Pixel Camera left behind, after a
     * crash for example, and forgetting it keeps it from hiding the button on a later visit. A row
     * whose file is still empty is no leftover of a recording. Pixel Camera inserts one on entering
     * Video mode and can record into it later, and a release can be as brief as a switch of
     * cameras that outlasts the debounce. Such a row is noted, and looked up at the next
     * activation like any row that changed while the overlay was inactive.
     */
    fun onCamerasReleased() {
        val emptyRows = trackedRows.filterValues { !it.written && allocatedBlocks(it.path) == 0L }.keys
        forgetRows()
        notedRows.addAll(emptyRows)
        if (overlayActive) evaluate()
    }

    /** Called when the service is destroyed. */
    fun reset() {
        forgetRows()
        onOverlayDeactivated()
    }

    private fun forgetRows() {
        trackedRows.clear()
        notedRows.clear()
    }

    /** Asks MediaStore about [rowId], and tracks the row or stops tracking it by the answer. */
    private fun lookUp(rowId: Long) {
        val path = pendingRecordingPath(rowId)
        if (path == null) {
            trackedRows.remove(rowId)
        } else {
            trackedRows.getOrPut(rowId) { TrackedRow(path) }.path = path
        }
    }

    private fun evaluate() {
        cancelPoll()
        if (!overlayActive) {
            report(recording = false, signal = "overlay inactive")
            return
        }
        // A copy, because a look-up can remove the row.
        for ((rowId, row) in trackedRows.toList()) {
            val blocks = allocatedBlocks(row.path)
            if (blocks == null) {
                lookUp(rowId)
            } else if (blocks > 0L) {
                row.written = true
            }
        }
        if (trackedRows.isNotEmpty()) schedulePoll()
        val microphone = isCamcorderCaptureActive()
        val file = trackedRows.values.any { it.written }
        report(recording = microphone || file, signal = "microphone=$microphone, file=$file")
    }

    private fun report(
        recording: Boolean,
        signal: String,
    ) {
        if (recording == isRecording) return
        isRecording = recording
        DebugLog.log("Recording: recording=$recording ($signal)")
        onRecordingChanged(recording)
    }

    private fun schedulePoll() {
        val runnable =
            Runnable {
                pollRunnable = null
                evaluate()
            }
        pollRunnable = runnable
        handler.postDelayed(runnable, pollIntervalMs)
    }

    private fun cancelPoll() {
        pollRunnable?.let { handler.removeCallbacks(it) }
        pollRunnable = null
    }

    private companion object {
        /**
         * Pixel Camera inserts one row for a recording, or two for a time lapse, and the rows of
         * the visit being opened are the newest to change. The rest is room for other apps' rows
         * changing in the same moments.
         */
        const val MAX_NOTED_ROWS = 16
    }
}
