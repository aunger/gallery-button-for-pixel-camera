package com.gb4pc.probe

import android.app.KeyguardManager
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
import android.os.SystemClock
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gb4pc.Constants
import com.gb4pc.data.AspectRatioUtil
import com.gb4pc.data.OverlayPosition
import com.gb4pc.data.PrefsManager
import com.gb4pc.e2e.E2EFixture
import com.gb4pc.service.OverlayService
import com.gb4pc.util.PermissionHelper
import com.gb4pc.viewer.SessionTracker
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Temporary probe for PR #1505, for a physical Pixel with the genuine Pixel Camera. With GB4PC
 * running and its button over Pixel Camera's gallery button, it records in each mode that has a
 * signal of its own, and logs under the tag PROBE what issues #1507, #1508, #1506 and #1512 ask:
 * whether the pause control is uncovered and can be tapped, when the button goes and returns,
 * what an idle pending row occupies, what the microphone does while idle, and what the
 * thumbnail and the secure viewer show after a recording. Steps that do not work are logged
 * rather than failed, so that one run reports as much as it can.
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

    private val fixture = E2EFixture(context, automation)
    private var mock = false

    @Test
    fun step1_unlocked() {
        setUpDevice()
        startGb4pc()
        val observer = Observer().apply { start() }
        launch("android.media.action.${if (mock) "STILL_IMAGE_CAMERA" else "VIDEO_CAMERA"}")
        dismissFirstRunScreens()
        placeButton()
        for (mode in listOf("Time Lapse", "Time Lapse", "Pan", "Video")) {
            val chip = tapChip(mode)
            log("=== $mode, idle: $chip")
            if (chip == null && !mock) continue
            pause(3.0)
            dismissFirstRunScreens()
            pause(7.0)
            state("$mode idle")
            look("$mode-idle")
            recordWithGb4pc(mode)
        }
        observer.stop()
        sh("am force-stop $camera")
        pause(2.0)
    }

    @Test
    fun step2_fromTheLockScreen() {
        setUpDevice()
        startGb4pc()
        val observer = Observer().apply { start() }
        sh("settings put secure lock_screen_lock_after_timeout 0")
        log("=== LOCK SCREEN: set-pin: ${sh("locksettings set-pin 1234")}")
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        log("device secure=${keyguard.isDeviceSecure}")
        try {
            fixture.lockScreen()
            fixture.launchSecureCamera()
            pause(3.0)
            dismissFirstRunScreens()
            state("locked, camera open")
            look("locked-photo-mode")
            log("take photo: ${if (mock) "mock".also { fixture.captureOnePhoto() } else tapShutter()}")
            pause(8.0)
            session("after the photo")
            log("to Video: ${tapVideoMode()}")
            pause(3.0)
            dismissFirstRunScreens()
            pause(3.0)
            look("locked-video-idle")
            recordWithGb4pc("Locked Video")
            log("keyguard locked=${keyguard.isKeyguardLocked}")
            session("after the recording")
            fixture.tapOverlay()
            pause(4.0)
            log("after tapping the button: front=${fixture.foregroundPackage()}")
            look("secure-viewer")
            val metrics = context.resources.displayMetrics
            val y = metrics.heightPixels / 2
            sh("input swipe ${metrics.widthPixels * 9 / 10} $y ${metrics.widthPixels / 10} $y 200")
            pause(3.0)
            look("secure-viewer-next")
        } catch (e: Throwable) {
            log("LOCK SCREEN part failed: $e")
            look("locked-failure")
        } finally {
            try {
                fixture.dismissSecureKeyguard()
            } catch (e: Throwable) {
                log("dismissing the keyguard failed: $e")
            }
            log("clear pin: ${sh("locksettings clear --old 1234")}")
            observer.stop()
            sh("am force-stop $camera")
            OverlayService.stop(context)
        }
    }

    /** Records, pauses, resumes and stops, timing GB4PC's button against each tap. */
    private fun recordWithGb4pc(mode: String) {
        val idle = pauseControl()
        log("=== $mode: tap record: ${if (mock) "mock".also { fixture.startRecording(mode.endsWith("Video")) } else tapShutter()}")
        log("RESULT $mode: suppressed after ${timeUntil(12_000) { OverlayService.isButtonSuppressed }}")
        pause(4.0)
        state("$mode recording")
        look("$mode-recording")
        val before = pauseControl()
        log("=== $mode: tap pause: ${tapPause()}")
        pause(1.5)
        log("RESULT $mode: control before recording=$idle, before the tap=$before, after it=${pauseControl()}")
        pause(3.0)
        state("$mode paused")
        look("$mode-paused")
        log("=== $mode: tap resume: ${tapPause()}")
        pause(3.0)
        state("$mode resumed")
        log("=== $mode: tap stop: ${if (mock) "mock".also { fixture.stopRecording() } else tapShutter()}")
        log("RESULT $mode: restored after ${timeUntil(12_000) { !OverlayService.isButtonSuppressed }}")
        pause(5.0)
        state("$mode stopped")
        look("$mode-stopped")
    }

    private fun pauseControl(): String? =
        nodes().firstOrNull { it.viewIdResourceName.orEmpty().endsWith("pause_resume_button") }?.contentDescription?.toString()

    private fun timeUntil(
        limitMs: Long,
        condition: () -> Boolean,
    ): String {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < limitMs) {
            if (condition()) return "${SystemClock.elapsedRealtime() - start} ms"
            Thread.sleep(20)
        }
        return "NOT within $limitMs ms"
    }

    private fun state(name: String) =
        log(
            "STATE $name: overlayActive=${OverlayService.isOverlayActive} suppressed=${OverlayService.isButtonSuppressed} " +
                "button=${fixture.overlayBounds().toShortString()}",
        )

    private fun session(name: String) =
        log(
            "SESSION $name: active=${SessionTracker.instance.isSessionActive} " +
                SessionTracker.instance.getSessionMedia().map { "${it.uri} video=${it.isVideo}" },
        )

    private fun startGb4pc() {
        // With no gallery chosen, a tap on the button while locked opens no viewer. Any installed
        // app will do as the choice.
        val photos = "com.google.android.apps.photos"
        fixture.seedGalleryPrefs(if (PermissionHelper.isAppInstalled(context, photos)) photos else "com.android.settings")
        OverlayService.start(context)
        pause(2.0)
    }

    /** Puts GB4PC's button exactly over Pixel Camera's gallery button. */
    private fun placeButton() {
        val target = nodes().firstOrNull { it.viewIdResourceName.orEmpty().endsWith("thumbnail_button") }
        if (target == null) return log("place: no gallery button found, keeping the default position")
        val b = bounds(target)
        val screen = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val (w, h) = screen.width() to screen.height()
        PrefsManager(context).saveOverlayPosition(
            AspectRatioUtil.quantize(w, h),
            OverlayPosition(
                xPercent = 100f * b.exactCenterX() / w,
                yPercent = 100f * b.exactCenterY() / h,
                sizePercent = 100f * b.width() / w,
            ),
        )
        OverlayService.reshowOverlay(context)
        pause(1.0)
        log("place: gallery button ${b.toShortString()}, GB4PC's button ${fixture.overlayBounds().toShortString()}")
    }

    private fun tapVideoMode(): String? =
        nodes()
            .firstOrNull { n ->
                n.viewIdResourceName.orEmpty().endsWith("video_supermode") || n.contentDescription?.toString() == "Switch to Video Camera"
            }?.let { tapNode(it) } ?: tapChip("Video")

    private fun setUpDevice() {
        val props = listOf("ro.product.model", "ro.build.version.sdk", "ro.build.fingerprint")
        log("device: " + props.joinToString { sh("getprop $it") })
        val path = sh("pm path $camera")
        log("camera path: $path")
        log("camera version: " + sh("dumpsys package $camera").lines().filter { "versionName" in it }.map { it.trim() })
        assertTrue("Pixel Camera is not installed on this device", path.startsWith("package:"))
        mock = "versionName=1.0.test" in sh("dumpsys package $camera")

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
                "usage=${PermissionHelper.hasUsageStatsPermission(context)} media=${PermissionHelper.hasMediaPermission(context)} " +
                "video=${PermissionHelper.hasVideoPermission(context)}",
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
        if (chip(mode) == null) {
            chip("Slow Motion")?.let { tapNode(it) }
            pause(2.0)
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
            if (nodes().any { it.viewIdResourceName.orEmpty().endsWith("sheet_title") }) {
                log("dismiss: back, for an introduction sheet")
                sh("input keyevent KEYCODE_BACK")
                pause(1.5)
            }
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
        // Outside shared storage, so that no screenshot reaches MediaStore and GB4PC's thumbnail.
        const val SHOT_DIR = "/data/local/tmp/probe"
        const val POLL_MS = 500L
    }
}
