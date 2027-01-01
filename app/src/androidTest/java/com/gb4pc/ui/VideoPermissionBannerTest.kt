package com.gb4pc.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gb4pc.R
import com.gb4pc.data.PrefsManager
import com.gb4pc.ui.settings.MainSettingsScreen
import com.gb4pc.ui.theme.GB4PCTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The main screen's video-access banner (issue #1500).
 *
 * It composes [MainSettingsScreen] with the permission states passed in, where
 * [MainSettingsScreenTest] reads them from the device. Photo access without video access is the
 * state of an install that was granted photo access before GB4PC asked for video, and no suite
 * sets a device up that way: a test that followed the device's state would only ever see the
 * banner absent.
 */
@RunWith(AndroidJUnit4::class)
class VideoPermissionBannerTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val videoBanner = context.getString(R.string.settings_video_missing)
    private val photoBanner = context.getString(R.string.settings_media_missing)

    private var videoClicks = 0
    private var photoClicks = 0

    private fun showMainScreen(
        hasMedia: Boolean,
        hasVideo: Boolean,
    ) {
        composeRule.setContent {
            GB4PCTheme {
                MainSettingsScreen(
                    prefsManager = PrefsManager(context),
                    isPixelCameraInstalled = true,
                    hasUsageStats = true,
                    hasOverlay = true,
                    hasMedia = hasMedia,
                    hasVideo = hasVideo,
                    hasNotification = true,
                    isBatteryExcluded = true,
                    galleryPackage = null,
                    onMediaPermissionClick = { photoClicks++ },
                    onVideoPermissionClick = { videoClicks++ },
                    onNotificationPermissionClick = {},
                )
            }
        }
    }

    @Test
    fun photoAccessWithoutVideoAccess_showsTheVideoBanner_andItsTapAsksForVideo() {
        showMainScreen(hasMedia = true, hasVideo = false)

        composeRule.onNodeWithText(photoBanner).assertDoesNotExist()
        composeRule.onNodeWithText(videoBanner).assertIsDisplayed().performClick()

        assertEquals(1, videoClicks)
        assertEquals(0, photoClicks)
    }

    /** The photo banner's tap asks for both, so a second banner would ask twice for one grant. */
    @Test
    fun withoutPhotoAccess_onlyThePhotoBannerShows() {
        showMainScreen(hasMedia = false, hasVideo = false)

        composeRule.onNodeWithText(photoBanner).assertIsDisplayed()
        composeRule.onNodeWithText(videoBanner).assertDoesNotExist()
    }

    @Test
    fun withBothGranted_neitherBannerShows() {
        showMainScreen(hasMedia = true, hasVideo = true)

        composeRule.onNodeWithText(photoBanner).assertDoesNotExist()
        composeRule.onNodeWithText(videoBanner).assertDoesNotExist()
    }
}
