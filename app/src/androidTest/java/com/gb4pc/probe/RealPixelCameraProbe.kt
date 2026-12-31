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
import com.gb4pc.util.PermissionHelper
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Temporary probe for issue #1500, for a physical Pixel with the genuine Pixel Camera. It drives
 * the camera through every recording mode and logs, under the tag PROBE, what GB4PC could see:
 * the pending video row, the disk space its file uses, and microphone use. Steps that do not
 * work are logged rather than failed, so that one run reports as much as it can.
 */
@RunWith(AndroidJUnit4::class)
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
    fun signalsInEveryRecordingMode() {
        setUpDevice()
        val observer = Observer()
        observer.start()

        launch("android.media.action.STILL_IMAGE_CAMERA")
        dismissFirstRunScreens()
        pause(4.0)
        look("photo")
        holdShutter()

        launch("android.media.action.VIDEO_CAMERA")
        dismissFirstRunScreens()
        for (mode in listOf("Video", "Blur", "Pan", "Slow Motion", "Time Lapse", "Time Lapse")) {
            val chip = tapChip(mode)
            log("=== $mode, idle: $chip")
            if (chip == null) continue
            pause(3.0)
            dismissFirstRunScreens()
            pause(4.0)
            look("$mode-idle")
            log("=== $mode: tap record: ${tapShutter()}")
            pause(7.0)
            look("$mode-recording")
            log("=== $mode: tap pause: ${tapPause()}")
            pause(4.0)
            log("=== $mode: tap stop: ${tapShutter()}")
            pause(7.0)
        }
        look("end")

        observer.stop()
        sh("am force-stop $camera")
    }

    /** Holds the shutter in Photo mode, which records a quick video for as long as it is held. */
    private fun holdShutter() {
        val b = bounds(shutter() ?: return log("hold: no shutter element"))
        log("=== long press: hold")
        automation.executeShellCommand("input swipe ${b.centerX()} ${b.centerY()} ${b.centerX()} ${b.centerY()} 7000").close()
        pause(4.0)
        look("long-press")
        pause(5.0)
        log("=== long press: released")
        pause(5.0)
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

    /** Saves a screenshot, and logs every labelled or clickable element on screen. */
    private fun look(name: String) {
        val file = "$SHOT_DIR/%02d-%s.png".format(++shots, name.replace(' ', '-'))
        sh("screencap -p $file")
        log("screen $name -> $file")
        val slot = nodes().filter { n -> listOf("thumbnail", "pause").any { it in n.viewIdResourceName.orEmpty() } }
        log("slot $name: ${slot.map { describe(it) }}")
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

    /** Picks a mode from the strip, going by way of Video when the strip has scrolled past it. */
    private fun tapChip(mode: String): String? {
        fun chip(name: String) = nodes().firstOrNull { it.text?.toString().equals(name, ignoreCase = true) }
        if (chip(mode) == null) {
            listOf("Blur", "Slow Motion", "Video").forEach { step ->
                chip(step)?.let { tapNode(it) }
                pause(2.0)
            }
        }
        return chip(mode)?.let { tapNode(it) }
    }

    private fun tapPause(): String? =
        nodes().firstOrNull { it.viewIdResourceName.orEmpty().endsWith("pause_resume_button") }?.let { tapNode(it) }

    private fun tapNode(node: AccessibilityNodeInfo): String {
        val b = bounds(node)
        sh("input tap ${b.centerX()} ${b.centerY()}")
        return describe(node)
    }

    private fun shutter() =
        nodes().firstOrNull { n ->
            val id = n.viewIdResourceName.orEmpty()
            id.endsWith("shutter_button") || id.endsWith("ComposeShutter")
        }

    private fun tapShutter(): String {
        shutter()?.let { return tapNode(it) }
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
