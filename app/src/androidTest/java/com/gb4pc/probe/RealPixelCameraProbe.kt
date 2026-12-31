package com.gb4pc.probe

import android.app.UiAutomation
import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gb4pc.Constants
import com.gb4pc.service.OverlayService
import com.gb4pc.util.PermissionHelper
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Temporary probe for issue #1500, for a physical Pixel with the genuine Pixel Camera. It drives
 * the camera through video and time lapse and logs, under the tag PROBE, what GB4PC could see:
 * the pending video row, the disk space its file uses, and microphone use. Steps that do not
 * work are logged rather than failed, so that one run reports as much as it can.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealPixelCameraProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val automation: UiAutomation = instrumentation.uiAutomation
    private val camera = Constants.PIXEL_CAMERA_PACKAGE
    private var shots = 0

    private fun log(message: String) {
        Log.i("PROBE", message)
    }

    private fun sh(command: String): String =
        ParcelFileDescriptor
            .AutoCloseInputStream(automation.executeShellCommand(command))
            .use { it.readBytes().decodeToString().trim() }

    private fun pause(seconds: Double) = Thread.sleep((seconds * 1000).toLong())

    @Test
    fun step1_signals() {
        setUpDevice()
        val observer = Observer()
        observer.start()

        log("=== PHOTO, idle")
        launch("android.media.action.STILL_IMAGE_CAMERA")
        dismissFirstRunScreens()
        pause(6.0)
        look("photo")

        log("=== VIDEO, idle")
        launch("android.media.action.VIDEO_CAMERA")
        dismissFirstRunScreens()
        pause(8.0)
        look("video-idle")
        record("video", withPause = true)

        log("=== TIME LAPSE, idle")
        log("tap Time Lapse: ${tap("time lapse", "timelapse")}")
        dismissFirstRunScreens()
        pause(8.0)
        look("timelapse-idle")
        record("timelapse", withPause = false)

        observer.stop()
        sh("am force-stop $camera")
    }

    @Test
    fun step2_buttonOverRecordingControls() {
        setUpDevice()
        OverlayService.start(context)
        pause(2.0)
        launch("android.media.action.VIDEO_CAMERA")
        pause(8.0)
        log("=== WITH GB4PC, idle: overlayActive=${OverlayService.isOverlayActive}")
        look("gb4pc-idle")
        log("tap shutter: ${tapShutter()}")
        pause(5.0)
        log("=== WITH GB4PC, recording: overlayActive=${OverlayService.isOverlayActive}")
        look("gb4pc-recording")
        log("tap shutter: ${tapShutter()}")
        pause(3.0)
        OverlayService.stop(context)
        sh("am force-stop $camera")
    }

    private fun setUpDevice() {
        val props = listOf("ro.product.model", "ro.build.version.sdk", "ro.build.fingerprint")
        log("device: " + props.joinToString { sh("getprop $it") })
        val path = sh("pm path $camera")
        log("camera path: $path")
        log("camera version: " + sh("dumpsys package $camera").lines().filter { "versionName" in it }.map { it.trim() })
        assertTrue("Pixel Camera is not installed on this device", path.startsWith("package:"))

        sh("input keyevent KEYCODE_WAKEUP")
        sh("wm dismiss-keyguard")
        sh("mkdir -p $SHOT_DIR")
        val me = context.packageName
        sh("appops set $me SYSTEM_ALERT_WINDOW allow")
        sh("appops set $me GET_USAGE_STATS allow")
        for (p in listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "POST_NOTIFICATIONS")) sh("pm grant $me android.permission.$p")
        for (p in listOf("CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION")) {
            sh("pm grant $camera android.permission.$p")
        }
        log(
            "GB4PC grants: overlay=${PermissionHelper.hasOverlayPermission(context)} " +
                "usage=${PermissionHelper.hasUsageStatsPermission(context)} media=${PermissionHelper.hasMediaPermission(context)}",
        )
    }

    private fun launch(action: String) {
        log("launch $action: " + sh("am start -W -a $action -p $camera").replace("\n", " | "))
        pause(4.0)
    }

    private fun record(
        name: String,
        withPause: Boolean,
    ) {
        log("=== $name: tap record: ${tapShutter()}")
        pause(8.0)
        look("$name-recording")
        if (withPause) {
            log("=== $name: tap pause: ${tap("pause")}")
            pause(5.0)
            look("$name-paused")
            log("=== $name: tap resume: ${tap("resume")}")
            pause(4.0)
        } else {
            pause(8.0)
        }
        log("=== $name: tap stop: ${tapShutter()}")
        pause(8.0)
        look("$name-stopped")
    }

    /** Saves a screenshot, and logs every labelled or clickable element on screen. */
    private fun look(name: String) {
        val file = "$SHOT_DIR/%02d-%s.png".format(++shots, name)
        sh("screencap -p $file")
        log("screen $name -> $file")
        nodes().forEach { log("  ui ${describe(it)}") }
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && (node.isClickable || node.text != null || node.contentDescription != null)) found += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(automation.rootInActiveWindow)
        return found
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }

    private fun describe(node: AccessibilityNodeInfo) =
        "id=${node.viewIdResourceName?.substringAfter('/')} text=${node.text} desc=${node.contentDescription} " +
            "click=${node.isClickable} ${bounds(node).toShortString()}"

    /** Taps the middle of the first element whose text or description holds one of [labels]. */
    private fun tap(vararg labels: String): String {
        val node =
            nodes().firstOrNull { n ->
                labels.any { l -> n.text?.contains(l, true) == true || n.contentDescription?.contains(l, true) == true }
            } ?: return "not found"
        return tapNode(node)
    }

    private fun tapNode(node: AccessibilityNodeInfo): String {
        val b = bounds(node)
        sh("input tap ${b.centerX()} ${b.centerY()}")
        return describe(node)
    }

    private fun tapShutter(): String {
        val node = nodes().firstOrNull { it.viewIdResourceName?.endsWith("shutter_button") == true }
        if (node != null) return tapNode(node)
        sh("input keyevent KEYCODE_CAMERA")
        return "no shutter element, sent KEYCODE_CAMERA"
    }

    private fun dismissFirstRunScreens() {
        val labels =
            setOf("got it", "next", "skip", "continue", "ok", "done", "no thanks", "not now", "while using the app", "allow", "dismiss")
        repeat(8) {
            val node = nodes().firstOrNull { it.text?.toString()?.lowercase() in labels } ?: return
            log("dismiss: ${tapNode(node)}")
            pause(1.5)
        }
    }

    /** Logs what an ordinary app sees of Pixel Camera's recording. */
    private inner class Observer {
        private val thread = HandlerThread("probe").apply { start() }
        private val handler = Handler(thread.looper)
        private val audio = context.getSystemService(AudioManager::class.java)
        private val rows = sortedMapOf<Long, String>()

        private val video =
            object : ContentObserver(handler) {
                override fun onChange(
                    selfChange: Boolean,
                    uris: Collection<Uri>,
                    flags: Int,
                ) {
                    log("change flags=$flags $uris")
                    uris.filter { "/video/media/" in it.path.orEmpty() }.forEach { uri ->
                        uri.lastPathSegment?.toLongOrNull()?.let { rows.putIfAbsent(it, "") }
                    }
                }
            }

        private val mic =
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) =
                    log("mic " + configs.map { "source=${it.clientAudioSource} silenced=${it.isClientSilenced}" })
            }

        private val poll =
            object : Runnable {
                override fun run() {
                    for ((id, last) in rows.toMap()) {
                        val now = read(id)
                        if (now != last) log("row $id $now")
                        rows[id] = now
                    }
                    handler.postDelayed(this, POLL_MS)
                }
            }

        fun start() {
            context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, video)
            audio.registerAudioRecordingCallback(mic, handler)
            handler.post(poll)
        }

        fun stop() {
            context.contentResolver.unregisterContentObserver(video)
            audio.unregisterAudioRecordingCallback(mic)
            thread.quitSafely()
        }

        private fun read(id: Long): String =
            try {
                val uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "$id")
                val columns = arrayOf("_data", "is_pending", "owner_package_name", "_display_name")
                context.contentResolver.query(uri, columns, null, null, null).use { c ->
                    if (c == null || !c.moveToFirst()) return "gone"
                    val disk =
                        try {
                            Os.stat(c.getString(0)).let { "blocks=${it.st_blocks} size=${it.st_size}" }
                        } catch (e: Exception) {
                            "stat failed: ${e.message}"
                        }
                    "pending=${c.getInt(1)} $disk owner=${c.getString(2)} name=${c.getString(3)}"
                }
            } catch (e: Exception) {
                "query failed: $e"
            }
    }

    private companion object {
        const val SHOT_DIR = "/sdcard/Download/probe"
        const val POLL_MS = 500L
    }
}
