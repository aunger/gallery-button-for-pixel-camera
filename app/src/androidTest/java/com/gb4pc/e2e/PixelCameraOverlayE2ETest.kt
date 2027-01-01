package com.gb4pc.e2e

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gb4pc.Constants
import com.gb4pc.data.PrefsManager
import com.gb4pc.e2e.visual.ColorMatch
import com.gb4pc.e2e.visual.Rgb
import com.gb4pc.e2e.visual.Screenshot
import com.gb4pc.service.OverlayService
import com.gb4pc.util.DebugLog
import com.gb4pc.util.PermissionHelper
import com.gb4pc.viewer.MediaItem
import com.gb4pc.viewer.SessionTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * End-to-end tests for the overlay lifecycle against a real Pixel Camera process.
 *
 * Prerequisites:
 *   - Run on an emulator or device set up via scripts/ci/test-support/setup-e2e-emulator.sh
 *   - Pixel Camera (com.google.android.GoogleCamera) must be installed
 *   - PACKAGE_USAGE_STATS and SYSTEM_ALERT_WINDOW must be granted (done by setup script)
 *
 * These tests exercise the real OverlayService, real ForegroundDetector (UsageStatsManager),
 * and real CameraManager.AvailabilityCallback; not OverlayServiceLogic wired by hand.
 *
 * Run with: ./gradlew connectedE2EAndroidTest
 *
 * future-work: emulator tests use a mock-camera stub and cannot cover:
 *   - UsageStats lag (stub returns synthetic data; real app accumulates
 *     foreground-time across reboots and lifecycle transitions)
 *   - Camera-mode switching (Photo/Video/Portrait intent/result codes
 *     not exercised; transition-state UI bugs invisible)
 *   - PairIP / hardware-feature compatibility gating (stub bypasses
 *     device-compatibility checks that gate UI surfaces on real hardware)
 *   - Package-signature validation (stub installed under same package ID
 *     but not signed the same way as real Pixel Camera)
 * True E2E on a physical Pixel device is tracked in issue #15.
 *
 * ### [E2EFixture.launchPixelCamera] already waits for overlay activation (issue #233 / #362 / #369)
 *
 * [E2EFixture.launchPixelCamera] does not return until `OverlayService.isOverlayActive` is
 * already `true` (or its own ~27 s retry budget is exhausted). Every test below that calls
 * `launchPixelCamera()` and then polls `isOverlayActive` (directly or via
 * [E2EFixture.waitForOverlayActive]) therefore observes `true` on its very first poll in the
 * healthy case; `launchPixelCamera()` just finished waiting for exactly that condition. Any
 * `timeoutMs` passed to that follow-up poll is mostly headroom for the unlikely case that the
 * overlay deactivates again (e.g. via the debounce/deactivation path in `OverlayServiceLogic`)
 * between `launchPixelCamera()` returning and the check running, not the primary mechanism that
 * exercises activation (including the DT-06a `ACTIVATION_RETRY_MS` retry, which has normally
 * already run to completion inside `launchPixelCamera()`).
 */
@E2ETest
@RunWith(AndroidJUnit4::class)
class PixelCameraOverlayE2ETest {
    @get:Rule
    val screenshotRule = ScreenshotTestRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val fixture =
        E2EFixture(
            context = instrumentation.targetContext,
            uiAutomation = instrumentation.uiAutomation,
        )

    // Dismiss the PIN-secured keyguard before the start-of-test toast so the slate renders over the
    // app UI rather than behind the lock screen (issue #761 / #765). The suite's own setUp() only
    // wires fixture.wakeAndDismissKeyguard() (a swipe), which does nothing against the secure
    // keyguard scripts/ci/test-support/setup-e2e-emulator.sh configures, and it runs from @Before, after the toast
    // has already fired; if the keyguard has reasserted between CI steps the marker would be
    // occluded.
    private val keyguardDismiss =
        object : ExternalResource() {
            override fun before() {
                fixture.dismissSecureKeyguard()
            }
        }

    private val testNameToastRule = TestNameToastRule()

    @get:Rule
    val ruleChain: RuleChain =
        // keyguardDismiss is outermost so the secure keyguard is cleared before testNameToastRule
        // (innermost) shows the slate; the toast's ~3s duration therefore sits after dismissal,
        // preserving the keyguard-dismissal-then-launch ordering TestNameToastRule.kt documents (the
        // camera launch itself happens later, in each test body, via fixture.launchPixelCamera()).
        RuleChain.outerRule(keyguardDismiss).around(testNameToastRule)

    @Before
    fun setUp() = fixture.setUp()

    /**
     * Launching Pixel Camera's viewfinder triggers the CameraManager callback, which (after
     * UsageStats catches up) causes the overlay to appear.
     */
    @Test
    fun overlayAppearsWhenViewfinderOpens() {
        fixture.launchPixelCamera()

        val appeared = fixture.waitForCondition(timeoutMs = 30000L) { OverlayService.isOverlayActive }
        assertTrue("Overlay should appear within 30 s of launching Pixel Camera viewfinder", appeared)
    }

    /**
     * Sending Pixel Camera to the background releases the camera hardware. After the debounce
     * delay (CAMERA_DEBOUNCE_MS = 500 ms) the overlay should be hidden.
     */
    @Test
    fun overlayDisappearsWhenViewfinderCloses() {
        // Pre-condition: bring overlay up. If it doesn't appear, that is itself a failure.
        fixture.launchPixelCamera()
        val appeared = fixture.waitForCondition(timeoutMs = 10000L) { OverlayService.isOverlayActive }
        assertTrue("Pre-condition: overlay must appear within 10 s after launching PC", appeared)

        // Send PC to background; camera is released.
        fixture.goHome()

        val disappeared = fixture.waitForCondition(timeoutMs = 10000L) { !OverlayService.isOverlayActive }
        assertTrue(
            "Overlay should disappear within 10 s after Pixel Camera viewfinder closes",
            disappeared,
        )
    }

    /**
     * Regression test for the UsageStats-lag retry (DT-06a / Constants.ACTIVATION_RETRY_MS) and a
     * final-state assertion that the overlay is active after [E2EFixture.launchPixelCamera].
     *
     * When Pixel Camera starts, the CameraManager fires onCameraUnavailable almost immediately,
     * but UsageStatsManager may not reflect Pixel Camera as the foreground app for ~800 ms (and
     * longer under CI load). Without the retry in OverlayServiceLogic, the overlay never appears if
     * the initial evaluateForeground() call finds no foreground package. The retry re-schedules
     * itself up to Constants.ACTIVATION_RETRY_MAX_ATTEMPTS times (issue #249), so lag longer than a
     * single ACTIVATION_RETRY_MS interval is tolerated rather than permanently dropping activation.
     *
     * See the class-level note above on [E2EFixture.launchPixelCamera] (issue #233 / #362 /
     * #369): in the healthy case the DT-06a retry has normally already completed inside
     * `launchPixelCamera()`, so the `waitForCondition` call below is mostly a final-state
     * assertion plus headroom for a deactivate-and-reactivate race.
     */
    @Test
    fun overlayAppearsAfterUsageStatsLag() {
        // Launch PC; camera unavailable fires quickly; UsageStats may lag behind.
        // launchPixelCamera() already waits (internally) for isOverlayActive to become true; see
        // the class-level note above.
        fixture.launchPixelCamera()

        // Headroom window: covers the unlikely case that the overlay deactivates again between
        // launchPixelCamera() returning and the check below, e.g. via the debounce/deactivation
        // path in OverlayServiceLogic. 9 s camera-open + the full activation-retry budget
        // (ACTIVATION_RETRY_MS x ACTIVATION_RETRY_MAX_ATTEMPTS) + 5 s headroom. This is deliberately
        // smaller than the 20 s default in E2EFixture.waitForOverlayActive(), because that method's
        // budget covers a primary wait for activation, whereas launchPixelCamera() has already
        // established isOverlayActive == true here in the common case; this window only needs to
        // cover a re-activation after a deactivation, not the original 9 s camera-open latency from
        // a cold start. Even so, it is intentionally generous: a tight timeout here (e.g. the
        // previous 7 s) risked flaking under CI load (issue #249) without making the assertion any
        // more meaningful.
        val timeoutMs =
            9000L + Constants.ACTIVATION_RETRY_MS * Constants.ACTIVATION_RETRY_MAX_ATTEMPTS + 5000L
        val appeared = fixture.waitForCondition(timeoutMs) { OverlayService.isOverlayActive }
        assertTrue(
            "Overlay should be active after launchPixelCamera() (and remain or become active " +
                "again within $timeoutMs ms if it had deactivated)",
            appeared,
        )
    }

    // ── Video recording (issue #1500) ─────────────────────────────────────────
    //
    // While it records, Pixel Camera draws its pause control where its gallery button was, which
    // is where GB4PC's button sits. These tests have the mock camera do the same, and check that
    // the button gives way. The mock's two kinds of recording each produce one of the two signals
    // GB4PC detects a recording by (see E2EFixture.startRecording).

    /**
     * A recording with sound, which the microphone signal detects: the button gives way to the
     * pause control, a tap where the button was reaches the camera, and the button comes back
     * when the recording stops.
     *
     * The tap is the measurement of whether a hidden button's window still takes the touches in
     * its bounds: if it did, the tap would open the gallery and the pause control would keep its
     * color.
     */
    @Test
    fun buttonGivesWayToThePauseControlDuringARecordingWithSound() {
        val bounds = launchCameraWithGalleryIconButton()

        fixture.startRecording(sound = true)
        assertPauseControlUncovered(bounds, "recording")

        fixture.tapOverlay()
        val tapped = fixture.captureScreenUntil { coverage(it, Rgb.PAUSED_CONTROL, bounds) >= CONTROL_MIN_COVERAGE }
        Screenshot.saveForArtifact(tapped, "tapped.png")
        assertTrue(
            "A tap where GB4PC's button was must reach the mock camera's pause control, which " +
                "then turns to its paused color. It covers " +
                "${coverage(tapped, Rgb.PAUSED_CONTROL, bounds) * 100f}% of the button's bounds " +
                "(foreground package: ${fixture.foregroundPackage()}). Check the tapped.png artifact.",
            coverage(tapped, Rgb.PAUSED_CONTROL, bounds) >= CONTROL_MIN_COVERAGE,
        )
        assertTrue("The overlay must stay active while its button is suppressed", OverlayService.isOverlayActive)

        fixture.stopRecording()
        assertButtonBack(bounds)
    }

    /**
     * A recording without sound (Pixel Camera's Pan and Time Lapse modes), which only the file
     * signal detects: a pending video row of Pixel Camera's whose file is being written.
     *
     * This is also the measurement of whether GB4PC, holding the video permission, can read
     * another app's pending row and the space its file occupies.
     */
    @Test
    fun buttonGivesWayToThePauseControlDuringARecordingWithoutSound() {
        assertTrue(
            "Pre-condition: the file signal needs the video permission, which " +
                "connectedE2EAndroidTest grants",
            PermissionHelper.hasVideoPermission(instrumentation.targetContext),
        )
        val bounds = launchCameraWithGalleryIconButton()

        fixture.startRecording(sound = false)
        assertPauseControlUncovered(bounds, "recording")
        assertTrue("The overlay must stay active while its button is suppressed", OverlayService.isOverlayActive)

        // Stopping publishes the row, which is what ends the file signal.
        fixture.stopRecording()
        assertButtonBack(bounds)
    }

    /**
     * Suppressing the button must not deactivate the overlay: deactivation ends a locked secure
     * session, and with it the session's photos (SF-01).
     */
    @Test
    fun lockedSecureSessionKeepsItsPhotosAcrossARecording() {
        fixture.clearCameraRoll()
        fixture.lockScreen()
        fixture.launchSecureCamera()
        fixture.waitForOverlayActive()
        fixture.captureOnePhoto()
        fixture.waitForSessionMedia()
        val photos = SessionTracker.instance.getSessionMedia()

        fixture.startRecording(sound = true)
        fixture.waitForButtonSuppressed(true)
        assertSessionIntact(photos, "while the button is suppressed")

        fixture.stopRecording()
        fixture.waitForButtonSuppressed(false)
        assertSessionIntact(photos, "after the recording")
    }

    /**
     * In the experimental focusable mode the overlay deactivates when its window loses the input
     * focus. If hiding the button takes the focus from its window, that loss must not deactivate
     * the overlay.
     *
     * The hold is what measures it: a deactivation by focus loss is immediate, so an overlay that
     * is still active after [FOCUS_LOSS_HOLD_MS] of suppression was not deactivated by one.
     *
     * Whether Android does take the focus from a window whose only view is hidden is not known,
     * and the test passes either way; it writes which it saw to logcat.
     */
    @Test
    fun suppressionDoesNotDeactivateAFocusableOverlay() {
        val prefs = PrefsManager(instrumentation.targetContext)
        prefs.focusableOverlay = true
        try {
            fixture.launchPixelCamera()
            fixture.waitForOverlayActive()

            val recordingStartedAt = System.currentTimeMillis()
            fixture.startRecording(sound = true)
            fixture.waitForButtonSuppressed(true)
            val stayedActive = !fixture.waitForCondition(FOCUS_LOSS_HOLD_MS) { !OverlayService.isOverlayActive }
            // Under a tag the CI artifact keeps, so that a run tells.
            val focusLossSeen =
                DebugLog.getEntries().any {
                    it.timestamp >= recordingStartedAt && it.message.startsWith(IGNORED_FOCUS_LOSS_LOG_PREFIX)
                }
            Log.i(E2E_LOG_TAG, "suppressionDoesNotDeactivateAFocusableOverlay: focus loss while suppressed seen=$focusLossSeen")
            assertTrue(
                "A focusable overlay must stay active while its button is suppressed; it " +
                    "deactivated within $FOCUS_LOSS_HOLD_MS ms (focus loss seen: $focusLossSeen). " +
                    "GB4PC's debug log, newest last:\n${fixture.recentDebugLog()}",
                stayedActive,
            )

            fixture.stopRecording()
            fixture.waitForButtonSuppressed(false)
            assertTrue("The overlay must still be active once its button is back", OverlayService.isOverlayActive)
        } finally {
            prefs.focusableOverlay = false
        }
    }

    /**
     * Opens the mock camera with GB4PC's button drawing the mock gallery's icon, whose
     * [Rgb.BLUE] makes the button recognizable in a screenshot, and returns the button's bounds
     * once it is on screen.
     */
    private fun launchCameraWithGalleryIconButton(): Rect {
        // With a gallery chosen and no photo to show, the button draws the gallery's icon.
        fixture.seedGalleryPrefs(MOCK_GALLERY_PACKAGE)
        fixture.clearCameraRoll()
        fixture.launchPixelCamera()
        fixture.waitForOverlayActive()
        val bounds = fixture.overlayBounds()
        val before = fixture.captureScreenUntilColorVisibleWithCameraFeed(Rgb.BLUE)
        Screenshot.saveForArtifact(before, "before.png")
        assertTrue(
            "Pre-condition: GB4PC's button must be on screen over the camera feed before the " +
                "recording starts. Check the before.png artifact.",
            E2EFixture.greenCoverage(before) >= E2EFixture.CAMERA_FEED_MIN_COVERAGE &&
                coverage(before, Rgb.BLUE, bounds) > 0f,
        )
        return bounds
    }

    /**
     * Asserts that GB4PC reports its button suppressed and that the screen shows the mock's whole
     * pause control in [bounds], with nothing of the button over it.
     */
    private fun assertPauseControlUncovered(
        bounds: Rect,
        artifact: String,
    ) {
        fixture.waitForButtonSuppressed(true)
        val screen = fixture.captureScreenUntil { coverage(it, Rgb.PAUSE_CONTROL, bounds) >= CONTROL_MIN_COVERAGE }
        Screenshot.saveForArtifact(screen, "$artifact.png")
        assertTrue(
            "The mock camera's pause control must show where GB4PC's button was. It covers " +
                "${coverage(screen, Rgb.PAUSE_CONTROL, bounds) * 100f}% of the button's bounds " +
                "(expected >= ${CONTROL_MIN_COVERAGE * 100f}%), and the button's blue covers " +
                "${coverage(screen, Rgb.BLUE, bounds) * 100f}%. Check the $artifact.png artifact.",
            coverage(screen, Rgb.PAUSE_CONTROL, bounds) >= CONTROL_MIN_COVERAGE,
        )
    }

    /** Asserts that GB4PC reports its button restored and that it is on screen in [bounds] again. */
    private fun assertButtonBack(bounds: Rect) {
        fixture.waitForButtonSuppressed(false)
        val screen = fixture.captureScreenUntil { coverage(it, Rgb.BLUE, bounds) > 0f }
        Screenshot.saveForArtifact(screen, "after.png")
        assertTrue(
            "GB4PC's button must be back on screen once the recording has stopped. Check the " +
                "after.png artifact.",
            coverage(screen, Rgb.BLUE, bounds) > 0f,
        )
        assertTrue("The overlay must still be active once its button is back", OverlayService.isOverlayActive)
    }

    private fun assertSessionIntact(
        photos: List<MediaItem>,
        moment: String,
    ) {
        assertTrue("The overlay must be active $moment", OverlayService.isOverlayActive)
        assertTrue("The secure session must be running $moment", SessionTracker.instance.isSessionActive)
        assertEquals("The secure session must hold its photos $moment", photos, SessionTracker.instance.getSessionMedia())
    }

    /** Fraction of [region] of [screen] that matches [color]. */
    private fun coverage(
        screen: Bitmap,
        color: Rgb,
        region: Rect,
    ): Float = ColorMatch.coverageFraction(ColorMatch.mask(screen, color), region)

    private companion object {
        const val MOCK_GALLERY_PACKAGE = "com.gb4pc.mockgallery"

        /**
         * How much of the button's bounds the pause control must fill to count as uncovered. The
         * control fills them exactly, so the allowance is for the anti-aliased edge alone. GB4PC's
         * button, drawn over it, would leave far less.
         */
        const val CONTROL_MIN_COVERAGE = 0.95f

        /** How long a suppressed focusable overlay is watched for a deactivation. */
        const val FOCUS_LOSS_HOLD_MS = 3_000L

        /** How `OverlayManager` starts the debug-log line for a focus loss it ignored. */
        const val IGNORED_FOCUS_LOSS_LOG_PREFIX = "Overlay lost window focus while its button is suppressed"

        /** A logcat tag that `scripts/ci/test-support/filter_logcat.sh` keeps in the CI artifact. */
        const val E2E_LOG_TAG = "GB4PC_E2E"
    }
}
