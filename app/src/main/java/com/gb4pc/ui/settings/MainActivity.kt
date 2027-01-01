package com.gb4pc.ui.settings

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.gb4pc.R
import com.gb4pc.data.PrefsManager
import com.gb4pc.service.OverlayService
import com.gb4pc.service.ServiceChecker
import com.gb4pc.ui.picker.PickerActivity
import com.gb4pc.ui.setup.SetupActivity
import com.gb4pc.ui.theme.GB4PCTheme
import com.gb4pc.util.PermissionHelper

class MainActivity : ComponentActivity() {
    private lateinit var prefsManager: PrefsManager

    // Permission states updated in onResume so Compose reacts to changes
    private var isPixelCameraInstalled = mutableStateOf(false)
    private var hasUsageStats = mutableStateOf(false)
    private var hasOverlay = mutableStateOf(false)
    private var hasMedia = mutableStateOf(false)
    private var hasVideo = mutableStateOf(false)
    private var hasNotification = mutableStateOf(true)
    private var isBatteryExcluded = mutableStateOf(false)
    private var galleryPackage = mutableStateOf<String?>(null)

    /**
     * One launcher serves every runtime permission this screen asks for: the permissions are an
     * argument to `launch()`, not a property of the launcher, and every banner handles its result
     * the same way (in `onResume`). A launcher per permission only creates the chance of handing
     * a banner the wrong one. It takes several permissions because the photo banner asks for
     * photo and video access together.
     */
    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { /* onResume re-reads the real grant state */ }

    /**
     * Ask for a dangerous runtime permission by whichever route can still work: the system dialog
     * while Android will still show it, this app's Settings page once it will not (issue #572).
     *
     * The media banner used to open Settings unconditionally, which sent a user who had merely
     * skipped the setup step, and so had never seen the dialog, on a detour for a grant that one
     * in-app tap could have collected.
     */
    private fun requestRuntimePermission(permission: String) =
        PermissionHelper.requestRuntimePermission(
            activity = this,
            permission = permission,
            prefsManager = prefsManager,
        ) { permissionLauncher.launch(arrayOf(permission)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefsManager = PrefsManager(this)
        galleryPackage.value = prefsManager.galleryPackage

        // Redirect to setup if not completed
        if (!prefsManager.isSetupCompleted) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        // Issue #67: recover a service that should be running but was killed
        ServiceChecker.ensureServiceRunningIfEnabled(this, prefsManager)

        // setContent called only once here (H2 fix)
        setContent {
            GB4PCTheme {
                MainSettingsScreen(
                    prefsManager = prefsManager,
                    isPixelCameraInstalled = isPixelCameraInstalled.value,
                    hasUsageStats = hasUsageStats.value,
                    hasOverlay = hasOverlay.value,
                    hasMedia = hasMedia.value,
                    hasVideo = hasVideo.value,
                    hasNotification = hasNotification.value,
                    isBatteryExcluded = isBatteryExcluded.value,
                    galleryPackage = galleryPackage.value,
                    onMediaPermissionClick = {
                        PermissionHelper.requestMediaPermissions(this, prefsManager) { permissionLauncher.launch(it) }
                    },
                    onVideoPermissionClick = { requestRuntimePermission(PermissionHelper.videoPermission) },
                    onNotificationPermissionClick = {
                        // The banner never shows below API 33 (hasNotificationPermission is true
                        // there), and the permission does not exist; same guard as SetupActivity.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestRuntimePermission(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-check permissions on every resume so banners appear/disappear correctly (H1 fix)
        isPixelCameraInstalled.value = PermissionHelper.isPixelCameraInstalled(this)
        hasUsageStats.value = PermissionHelper.hasUsageStatsPermission(this)
        hasOverlay.value = PermissionHelper.hasOverlayPermission(this)
        hasMedia.value = PermissionHelper.hasMediaPermission(this)
        hasVideo.value = PermissionHelper.hasVideoPermission(this)
        hasNotification.value = PermissionHelper.hasNotificationPermission(this)
        isBatteryExcluded.value = PermissionHelper.isBatteryOptimizationExcluded(this)
        galleryPackage.value = prefsManager.galleryPackage
    }
}

@Composable
fun MainSettingsScreen(
    prefsManager: PrefsManager,
    isPixelCameraInstalled: Boolean,
    hasUsageStats: Boolean,
    hasOverlay: Boolean,
    hasMedia: Boolean,
    hasVideo: Boolean,
    hasNotification: Boolean,
    isBatteryExcluded: Boolean,
    galleryPackage: String?,
    onMediaPermissionClick: () -> Unit,
    onVideoPermissionClick: () -> Unit,
    onNotificationPermissionClick: () -> Unit,
) {
    val context = LocalContext.current
    var isServiceEnabled by remember { mutableStateOf(prefsManager.isServiceEnabled) }
    var isFocusableOverlay by remember { mutableStateOf(prefsManager.focusableOverlay) }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(16.dp)
                    .fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(bottom = 16.dp),
            )

            // UI-03: Pixel Camera not installed notice
            if (!isPixelCameraInstalled) {
                Card(
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_pixel_camera_missing),
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            // UI-02: Missing permission banners.
            //
            // POST_NOTIFICATIONS (API 33+) had no banner at all until #572: the setup step was the
            // only place it could ever be granted, so a user who skipped or permanently denied it
            // there had no way back inside the app, even though the foreground service the whole
            // app depends on needs it (PM-05). Always true below API 33, where it is not a runtime
            // permission and this banner never appears.
            if (!hasNotification) {
                PermissionBanner(
                    message = stringResource(R.string.settings_notification_missing),
                    onClick = onNotificationPermissionClick,
                )
            }
            if (!hasUsageStats) {
                PermissionBanner(
                    message = stringResource(R.string.settings_permission_missing, "Usage Access"),
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    },
                )
            }
            if (!hasOverlay) {
                PermissionBanner(
                    message = stringResource(R.string.settings_permission_missing, "Draw Over Apps"),
                    onClick = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                "package:${context.packageName}".toUri(),
                            ),
                        )
                    },
                )
            }

            // Issue #509: photo read access missing (or limited). Unlike the special permissions
            // above, this is an ordinary dangerous runtime permission, so the tap fires the system
            // dialog while Android will still show it and falls back to the app's details page
            // (where the "Photos and videos" Allow-all grant lives) once it will not (issue #572).
            // The tap asks for video access in the same request (issue #1500), so the video
            // banner below has nothing to add while this one shows.
            if (!hasMedia) {
                PermissionBanner(
                    message = stringResource(R.string.settings_media_missing),
                    onClick = onMediaPermissionClick,
                )
            } else if (!hasVideo) {
                // Issue #1500: photo access without video access is where an install stands that
                // was granted photo access before GB4PC asked for video. Without it a recording
                // that makes no sound is not detected, and the button covers the pause control.
                PermissionBanner(
                    message = stringResource(R.string.settings_video_missing),
                    onClick = onVideoPermissionClick,
                )
            }

            // UI-04: Battery optimization warning
            if (!isBatteryExcluded) {
                PermissionBanner(
                    message = stringResource(R.string.settings_battery_warning),
                    onClick = {
                        context.startActivity(PermissionHelper.ignoreBatteryOptimizationsIntent(context))
                    },
                )
            }

            // UI-01.1: Master toggle
            if (isPixelCameraInstalled) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_service_toggle),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Switch(
                        checked = isServiceEnabled,
                        onCheckedChange = { enabled ->
                            isServiceEnabled = enabled
                            prefsManager.isServiceEnabled = enabled
                            if (enabled) {
                                OverlayService.start(context)
                            } else {
                                OverlayService.stop(context)
                            }
                        },
                    )
                }

                HorizontalDivider()

                // UI-01.2: Gallery app row
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                context.startActivity(Intent(context, PickerActivity::class.java))
                            }.padding(vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_gallery_app),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text =
                                galleryPackage
                                    ?.let { getAppLabel(context, it) }
                                    ?: stringResource(R.string.settings_gallery_not_set),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider()

                // UI-01.4: Experimental responsiveness boost toggle (#55)
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_focusable_overlay_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_focusable_overlay_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = isFocusableOverlay,
                        onCheckedChange = { enabled ->
                            isFocusableOverlay = enabled
                            prefsManager.focusableOverlay = enabled
                            // Re-apply window flags on the running overlay immediately
                            // so the toggle takes effect without a camera open/close cycle.
                            if (prefsManager.isServiceEnabled) {
                                OverlayService.reshowOverlay(context)
                            }
                        },
                    )
                }

                HorizontalDivider()

                // UI-01.3: Advanced Settings
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                context.startActivity(Intent(context, AdvancedSettingsActivity::class.java))
                            }.padding(vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.padding(end = 12.dp))
                    Text(
                        text = stringResource(R.string.settings_advanced),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}

@Composable
fun PermissionBanner(
    message: String,
    onClick: () -> Unit,
) {
    Card(
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            ),
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.padding(end = 8.dp),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun getAppLabel(
    context: android.content.Context,
    packageName: String,
): String =
    try {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(appInfo).toString()
    } catch (_: Exception) {
        packageName
    }
