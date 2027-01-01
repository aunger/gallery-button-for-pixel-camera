package com.gb4pc.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.gb4pc.Constants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

/**
 * Issue #1500: how [OverlayService] connects Android to [RecordingDetector].
 *
 * [RecordingDetectorTest] covers the rule for when the button is suppressed, with both signals
 * injected. These tests cover what the service injects: the microphone signal as Android's
 * `AudioManager` reports it, and the registration of the video row observer that feeds the file
 * signal. Robolectric supplies an `AudioManager` whose active recordings a test can set, and a
 * `ContentResolver` that records its observers.
 *
 * The file signal past that registration is not covered here. It reads another app's pending
 * MediaStore row and the blocks its file occupies, and Robolectric's `Os.stat` reports no blocks
 * for any file. `PixelCameraOverlayE2ETest` covers it on a device.
 */
@RunWith(RobolectricTestRunner::class)
class OverlayServiceRecordingRobolectricTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val audioManager = shadowOf(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager)

    private lateinit var controller: ServiceController<OverlayService>
    private var destroyed = false

    @Before
    fun setUp() {
        // The service refuses to start without Pixel Camera (OV-04), and the overlay is not
        // shown without the overlay permission.
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = Constants.PIXEL_CAMERA_PACKAGE })
        ShadowSettings.setCanDrawOverlays(true)
    }

    @After
    fun tearDown() {
        // onDestroy clears the companion-object flags these tests read.
        if (!destroyed) destroyService()
    }

    private fun destroyService() {
        controller.destroy()
        destroyed = true
    }

    /** Creates and starts the service through its real `onCreate` and `onStartCommand`. */
    private fun startService(): OverlayService {
        controller = Robolectric.buildService(OverlayService::class.java).create().startCommand(0, 0)
        return controller.get()
    }

    /**
     * Activates the overlay by the one route that needs no camera or foreground app: the overlay
     * window regaining the focus, which shows it if it is not showing.
     *
     * Reflection for the reason `OverlayServiceMediaObserverGateTest` gives: what is asserted is
     * the service's observable state, so there is no reason to widen the field.
     */
    private fun OverlayService.activateOverlay() {
        val logic =
            OverlayService::class.java
                .getDeclaredField("logic")
                .apply { isAccessible = true }
                .get(this) as OverlayServiceLogic
        logic.onOverlayFocusGained()
        assertTrue("Precondition: the overlay must be active", OverlayService.isOverlayActive)
    }

    private fun setActiveCapture(vararg audioSources: Int) {
        val configs =
            audioSources.mapIndexed {
                session,
                source,
                ->
                audioManager.createActiveRecordingConfiguration(session, source, "a.camera")
            }
        audioManager.setActiveRecordingConfigurations(configs, true)
        ShadowLooper.idleMainLooper()
    }

    private fun overlayView(): View {
        val windowManager = shadowOf(app.getSystemService(WindowManager::class.java)) as ShadowWindowManagerImpl
        assertEquals("The overlay window must be added exactly once", 1, windowManager.views.size)
        return windowManager.views[0]
    }

    private fun videoObserverCount(): Int =
        shadowOf(app.contentResolver).getContentObservers(MediaStore.Video.Media.EXTERNAL_CONTENT_URI).size

    // ── Microphone signal ─────────────────────────────────────────────────────

    @Test
    fun `a camcorder capture suppresses the button of an active overlay, and its end restores it`() {
        startService().activateOverlay()
        assertFalse(OverlayService.isButtonSuppressed)
        assertEquals(View.VISIBLE, overlayView().visibility)

        setActiveCapture(MediaRecorder.AudioSource.CAMCORDER)

        assertTrue(OverlayService.isButtonSuppressed)
        assertEquals(View.GONE, overlayView().visibility)
        assertTrue("A suppressed button is still an active overlay", OverlayService.isOverlayActive)

        setActiveCapture()

        assertFalse(OverlayService.isButtonSuppressed)
        assertEquals(View.VISIBLE, overlayView().visibility)
    }

    /** A voice call or a voice assistant captures audio too, from another source. */
    @Test
    fun `a capture from another audio source does not suppress the button`() {
        startService().activateOverlay()

        setActiveCapture(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION)

        assertFalse(OverlayService.isButtonSuppressed)
        assertEquals(View.VISIBLE, overlayView().visibility)
    }

    /** Registering the callback does not deliver the current state, so activation has to read it. */
    @Test
    fun `a camcorder capture already running when the overlay activates suppresses the button`() {
        val service = startService()
        setActiveCapture(MediaRecorder.AudioSource.CAMCORDER)
        assertFalse("Nothing is suppressed while the overlay is inactive", OverlayService.isButtonSuppressed)

        service.activateOverlay()

        assertTrue(OverlayService.isButtonSuppressed)
        assertEquals("The overlay must come up with its button already hidden", View.GONE, overlayView().visibility)
    }

    // ── File signal: the video row observer ───────────────────────────────────

    /**
     * It is registered when the service starts, not when the overlay activates: Pixel Camera can
     * insert its video row before the overlay is up.
     */
    @Test
    fun `the video row observer is registered at service start when the video permission is granted`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)

        startService()

        assertEquals(1, videoObserverCount())
    }

    /** The state of an install that was granted photo access before GB4PC asked for video. */
    @Test
    fun `the video row observer is not registered with the image permission alone`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        startService()

        assertEquals(0, videoObserverCount())
    }

    /** The main screen asks for the permission while the service runs. */
    @Test
    fun `the video row observer is registered at the next activation once the permission is granted`() {
        val service = startService()
        assertEquals("Precondition: nothing is registered without the permission", 0, videoObserverCount())

        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        service.activateOverlay()

        assertEquals(1, videoObserverCount())
    }

    /**
     * MediaStore has no pending rows below API 29, so only the microphone signal exists there.
     *
     * The registration is invoked by reflection on a service that is created and not started:
     * at this API level Robolectric cannot run `onStartCommand`, whose screen-event receiver
     * needs a permission that only the built app's manifest declares.
     */
    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `the video row observer is not registered below API 29`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        controller = Robolectric.buildService(OverlayService::class.java).create()

        OverlayService::class.java
            .getDeclaredMethod("registerVideoRowObserver")
            .apply { isAccessible = true }
            .invoke(controller.get())

        assertEquals(0, videoObserverCount())
    }

    @Test
    fun `destroying the service unregisters the observer and clears the suppression`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        startService().activateOverlay()
        setActiveCapture(MediaRecorder.AudioSource.CAMCORDER)
        assertTrue(OverlayService.isButtonSuppressed)

        destroyService()

        assertFalse(OverlayService.isButtonSuppressed)
        assertEquals(0, videoObserverCount())
    }
}
