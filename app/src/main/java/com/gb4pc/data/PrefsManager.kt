package com.gb4pc.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.gb4pc.Constants
import org.json.JSONObject

/**
 * Manages all app settings via SharedPreferences (DA-01).
 *
 * Settings live in two files (issue #1235). [prefs] holds the user's choices, which cloud backup
 * and device transfer may carry to a new phone. [installPrefs] holds state that is true of this
 * install only: whether the service is on, whether setup has finished, which permission dialogs
 * have been shown, and whether the one-time backfill of that record has run. The backup rules
 * exclude that file, because a carried value would describe permissions the new phone has never
 * granted or been asked for.
 *
 * Overlay positions are serialized as JSON keyed by quantized aspect ratio (DA-02).
 */
class PrefsManager(
    context: Context,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)

    private val installPrefs: SharedPreferences =
        context.getSharedPreferences(Constants.INSTALL_PREFS_NAME, Context.MODE_PRIVATE)

    var isServiceEnabled: Boolean
        get() = installPrefs.getBoolean(Constants.PREF_SERVICE_ENABLED, false)
        set(value) = installPrefs.edit { putBoolean(Constants.PREF_SERVICE_ENABLED, value) }

    var galleryPackage: String?
        get() = prefs.getString(Constants.PREF_GALLERY_PACKAGE, null)
        set(value) = prefs.edit { putString(Constants.PREF_GALLERY_PACKAGE, value) }

    var isSetupCompleted: Boolean
        get() = installPrefs.getBoolean(Constants.PREF_SETUP_COMPLETED, false)
        set(value) = installPrefs.edit { putBoolean(Constants.PREF_SETUP_COMPLETED, value) }

    var cameraDebounceMs: Long
        get() = prefs.getLong(Constants.PREF_CAMERA_DEBOUNCE_MS, Constants.CAMERA_DEBOUNCE_MS)
        set(value) = prefs.edit { putLong(Constants.PREF_CAMERA_DEBOUNCE_MS, value) }

    var focusableOverlay: Boolean
        get() = prefs.getBoolean(Constants.PREF_FOCUSABLE_OVERLAY, false)
        set(value) = prefs.edit { putBoolean(Constants.PREF_FOCUSABLE_OVERLAY, value) }

    var suppressOverlayOnVideo: Boolean
        get() = prefs.getBoolean(Constants.PREF_SUPPRESS_OVERLAY_ON_VIDEO, true)
        set(value) = prefs.edit { putBoolean(Constants.PREF_SUPPRESS_OVERLAY_ON_VIDEO, value) }

    /**
     * Whether the system permission dialog for [permission] has ever been fired by this app
     * (issue #572).
     *
     * `Activity.shouldShowRequestPermissionRationale()` cannot answer this on its own: it returns
     * `false` both before the first-ever ask *and* after a permanent denial, two states that need
     * opposite handling (show the dialog vs. fall back to Settings). Recording the first ask here
     * is what separates them. See `PermissionHelper.permissionRequestRoute`.
     */
    fun hasRequestedRuntimePermission(permission: String): Boolean =
        installPrefs.getBoolean(Constants.PREF_PERMISSION_REQUESTED_PREFIX + permission, false)

    /**
     * Whether the one-time backfill of [hasRequestedRuntimePermission] has already run on this
     * install (issue #572). See `PermissionHelper.seedPermissionRequestHistoryForUpgrade`.
     */
    var isPermissionHistorySeeded: Boolean
        get() = installPrefs.getBoolean(Constants.PREF_PERMISSION_HISTORY_SEEDED, false)
        set(value) = installPrefs.edit { putBoolean(Constants.PREF_PERMISSION_HISTORY_SEEDED, value) }

    fun setRuntimePermissionRequested(
        permission: String,
        requested: Boolean,
    ) = installPrefs.edit { putBoolean(Constants.PREF_PERMISSION_REQUESTED_PREFIX + permission, requested) }

    /**
     * Returns the overlay position for the given aspect ratio.
     * Falls back to the closest stored ratio (PS-04), then to defaults.
     */
    fun getOverlayPosition(aspectRatio: String): OverlayPosition {
        val positions = loadPositions()
        // Exact match
        positions[aspectRatio]?.let { return it }
        // Closest ratio fallback (PS-04)
        val closest = AspectRatioUtil.findClosestRatio(aspectRatio, positions.keys)
        if (closest != null) {
            positions[closest]?.let { return it }
        }
        return OverlayPosition.default()
    }

    fun saveOverlayPosition(
        aspectRatio: String,
        position: OverlayPosition,
    ) {
        val positions = loadPositions().toMutableMap()
        positions[aspectRatio] = position
        prefs.edit { putString(Constants.PREF_OVERLAY_POSITIONS, positionsToJson(positions)) }
    }

    fun resetOverlayPosition(aspectRatio: String) {
        val positions = loadPositions().toMutableMap()
        positions.remove(aspectRatio)
        prefs.edit { putString(Constants.PREF_OVERLAY_POSITIONS, positionsToJson(positions)) }
    }

    private fun loadPositions(): Map<String, OverlayPosition> {
        val json = prefs.getString(Constants.PREF_OVERLAY_POSITIONS, "") ?: ""
        return positionsFromJson(json)
    }
}

private fun positionsToJson(positions: Map<String, OverlayPosition>): String {
    val root = JSONObject()
    for ((ratio, pos) in positions) {
        val obj =
            JSONObject().apply {
                put("x", pos.xPercent.toDouble())
                put("y", pos.yPercent.toDouble())
                put("size", pos.sizePercent.toDouble())
            }
        root.put(ratio, obj)
    }
    return root.toString()
}

private fun positionsFromJson(json: String): Map<String, OverlayPosition> {
    if (json.isBlank()) return emptyMap()
    return try {
        val root = JSONObject(json)
        val result = mutableMapOf<String, OverlayPosition>()
        for (key in root.keys()) {
            val obj = root.getJSONObject(key)
            result[key] =
                OverlayPosition(
                    xPercent = obj.getDouble("x").toFloat(),
                    yPercent = obj.getDouble("y").toFloat(),
                    sizePercent = obj.getDouble("size").toFloat(),
                )
        }
        result
    } catch (e: Exception) {
        emptyMap()
    }
}
