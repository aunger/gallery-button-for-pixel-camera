package com.gb4pc.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gb4pc.Constants
import com.gb4pc.R
import com.gb4pc.data.PrefsManager
import com.gb4pc.overlay.OverlayManager
import com.gb4pc.ui.settings.MainActivity
import com.gb4pc.util.DebugLog
import com.gb4pc.util.PermissionHelper
import com.gb4pc.viewer.MediaItem
import com.gb4pc.viewer.SessionTracker

/**
 * Foreground service that monitors camera hardware and manages the overlay (§3, §7).
 */
class OverlayService : Service() {
    private lateinit var cameraManager: CameraManager
    private lateinit var foregroundDetector: ForegroundDetector
    private lateinit var prefsManager: PrefsManager
    private lateinit var overlayManager: OverlayManager
    private lateinit var cameraState: CameraState
    private lateinit var handler: Handler
    private lateinit var logic: OverlayServiceLogic

    // H7: Track registration state to avoid re-registering on each onStartCommand
    private var callbackRegistered = false

    // H3/M1: BroadcastReceiver for screen-off (start session) and user-present (end session)
    private var screenEventReceiver: BroadcastReceiver? = null

    // H4: ContentObserver registered at session start, unregistered at session end
    private var mediaObserver: ContentObserver? = null
    private var thumbnailObserver: ContentObserver? = null
    private var overlayActiveTimestamp: Long = 0L

    // Issue #509: post the "can't read photos" notification at most once per service instance,
    // so it is not re-alerted on every camera open. Reset if the permission is later granted.
    private var mediaPermissionNotified = false
    private lateinit var mediaChangeDispatcher: MediaObserverRetry<List<MediaItem>>
    private lateinit var thumbnailChangeDispatcher: MediaObserverRetry<MediaItem?>

    // Issue #1500: the two signals that say Pixel Camera is recording a video. Both registrations
    // last as long as the service, not as long as the overlay: Pixel Camera can insert its video
    // row before the overlay activates, and RecordingDetector ignores either signal while the
    // overlay is inactive.
    private lateinit var audioManager: AudioManager
    private lateinit var recordingDetector: RecordingDetector
    private var recordingCallbackRegistered = false
    private var videoRowObserver: ContentObserver? = null

    private val recordingCallback =
        object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                // The detector reads the current list itself: two callbacks can arrive out of order.
                recordingDetector.onRecordingConfigsChanged()
            }
        }

    private val cameraCallback =
        object : CameraManager.AvailabilityCallback() {
            override fun onCameraUnavailable(cameraId: String) {
                DebugLog.log("Camera $cameraId unavailable")
                logic.onCameraUnavailable(cameraId)
            }

            override fun onCameraAvailable(cameraId: String) {
                DebugLog.log("Camera $cameraId available")
                logic.onCameraAvailable(cameraId)
            }
        }

    override fun onCreate() {
        super.onCreate()
        DebugLog.log("Service onCreate")
        handler = Handler(Looper.getMainLooper())
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        foregroundDetector = ForegroundDetector(usm, packageName)
        prefsManager = PrefsManager(this)
        overlayManager =
            OverlayManager(
                context = this,
                prefsManager = prefsManager,
                onFocusLost = { logic.onOverlayFocusLost() },
                onFocusGained = { logic.onOverlayFocusGained() },
                onGalleryLaunched = { logic.onGalleryLaunched() },
                onSecureViewerLaunched = { logic.onSecureViewerLaunched() },
            )
        cameraState = CameraState()
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        // Capture once so the helper's retryDelayMs and the log strings can't drift if the
        // constant is ever overridden in tests or via a future settings hook.
        val mediaRetryDelayMs = Constants.MEDIA_OBSERVER_RETRY_MS

        mediaChangeDispatcher =
            MediaObserverRetry(
                handler = handler,
                retryDelayMs = mediaRetryDelayMs,
                query = ::queryAllMedia,
                isSuccess = { false },
                handleResult = { items, isRetry ->
                    items.forEach { item ->
                        SessionTracker.instance.addMedia(item)
                        DebugLog.log(
                            if (isRetry) {
                                "Media added to session (retry): ${item.uri}"
                            } else {
                                "Media added to session: ${item.uri}"
                            },
                        )
                    }
                    if (items.isEmpty() && !isRetry) {
                        DebugLog.log("Media query returned empty; scheduling retry in ${mediaRetryDelayMs}ms")
                    }
                },
            )

        thumbnailChangeDispatcher =
            MediaObserverRetry(
                handler = handler,
                retryDelayMs = mediaRetryDelayMs,
                query = ::queryLatestMedia,
                isSuccess = { item -> item != null },
                handleResult = { item, isRetry ->
                    if (item != null) {
                        overlayManager.showLatestPhotoThumbnail(item.uri)
                        DebugLog.log(
                            if (isRetry) {
                                "Thumbnail updated (retry): ${item.uri}"
                            } else {
                                "Thumbnail updated: ${item.uri}"
                            },
                        )
                    } else {
                        DebugLog.log("Thumbnail query returned null")
                    }
                },
            )

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        recordingDetector =
            RecordingDetector(
                handler = handler,
                isCamcorderCaptureActive = ::isCamcorderCaptureActive,
                pendingRecordingPath = ::queryPendingRecordingPath,
                allocatedBlocks = ::allocatedBlocks,
                onRecordingChanged = { recording ->
                    overlayManager.setSuppressed(recording)
                    isButtonSuppressed = recording
                },
            )

        logic =
            OverlayServiceLogic(
                hasUsageStatsPermission = { PermissionHelper.hasUsageStatsPermission(this) },
                hasOverlayPermission = { PermissionHelper.hasOverlayPermission(this) },
                overlayManager = overlayManager,
                cameraState = cameraState,
                foregroundDetector = foregroundDetector,
                sessionTracker = SessionTracker.instance,
                handler = handler,
                debounceMs = prefsManager.cameraDebounceMs,
                onUsageAccessLost = {
                    postPermissionNotification(
                        Constants.NOTIFICATION_PERMISSION_ID,
                        getString(R.string.notification_usage_access_lost),
                    )
                },
                onOverlayPermissionLost = {
                    postPermissionNotification(
                        Constants.NOTIFICATION_PERMISSION_ID,
                        getString(R.string.notification_overlay_lost),
                    )
                },
                isKeyguardLocked = { km.isKeyguardLocked },
                onRegisterMediaObserver = ::registerMediaObserver,
                onUnregisterMediaObserver = ::unregisterMediaObserver,
                onRegisterThumbnailObserver = ::registerThumbnailObserver,
                onUnregisterThumbnailObserver = ::unregisterThumbnailObserver,
                onOverlayStateChanged = { active ->
                    isOverlayActive = active
                    if (active) {
                        // Again on each activation: the video permission can be granted while
                        // the service runs.
                        registerVideoRowObserver()
                        recordingDetector.onOverlayActivated()
                    } else {
                        recordingDetector.onOverlayDeactivated()
                    }
                },
                onCamerasReleased = recordingDetector::onCamerasReleased,
            )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            DebugLog.log("Service stop requested")
            prefsManager.isServiceEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RESHOW_OVERLAY) {
            if (callbackRegistered) {
                // Service already running; re-apply window flags immediately.
                DebugLog.log("Reshow overlay requested (focusable-overlay pref changed)")
                overlayManager.reshow()
                return START_STICKY
            }
            // Service was not running; fall through to normal startup so it initialises
            // correctly (startForeground, camera callback registration, etc.).
        }

        // H6: Refuse to start if Pixel Camera is not installed (OV-04)
        if (!PermissionHelper.isPixelCameraInstalled(this)) {
            DebugLog.log("Pixel Camera not installed; stopping service (OV-04)")
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(Constants.NOTIFICATION_ID, buildNotification())
        registerCameraCallbacks()
        registerScreenEventReceiver()
        registerRecordingCallback()
        registerVideoRowObserver()
        DebugLog.log("Service started")
        return START_STICKY
    }

    override fun onDestroy() {
        DebugLog.log("Service destroyed")
        isOverlayActive = false
        logic.reset()
        recordingDetector.reset()
        isButtonSuppressed = false
        unregisterRecordingCallback()
        unregisterVideoRowObserver()
        if (callbackRegistered) {
            cameraManager.unregisterAvailabilityCallback(cameraCallback)
            callbackRegistered = false
        }
        unregisterScreenEventReceiver()
        unregisterThumbnailObserver()
        unregisterMediaObserver()
        overlayManager.hide()
        cameraState.reset()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerCameraCallbacks() {
        // H7: Only register if not already registered
        if (callbackRegistered) return
        // DT-01: Register for all camera IDs
        try {
            cameraManager.registerAvailabilityCallback(cameraCallback, handler)
            callbackRegistered = true
            val ids = cameraManager.cameraIdList
            DebugLog.log("Registered camera callback for ${ids.size} cameras: ${ids.joinToString()}")
        } catch (e: Exception) {
            DebugLog.log("Failed to register camera callback: ${e.message}")
        }
    }

    // H3/M1: Register receiver for screen-off and user-present events
    private fun registerScreenEventReceiver() {
        if (screenEventReceiver != null) return
        screenEventReceiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> onScreenOff()
                        Intent.ACTION_USER_PRESENT -> onUserPresent()
                    }
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        ContextCompat.registerReceiver(this, screenEventReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        DebugLog.log("Screen event receiver registered")
    }

    private fun unregisterScreenEventReceiver() {
        screenEventReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
            screenEventReceiver = null
        }
    }

    // H3: When screen turns off while overlay is active but session not started, start session
    private fun onScreenOff() {
        DebugLog.log("Screen off received")
        if (logic.isOverlayActive && !SessionTracker.instance.isSessionActive) {
            SessionTracker.instance.startSession()
            registerMediaObserver()
            DebugLog.log("Secure camera session started on screen off")
        }
    }

    // M1: When device unlocks while session is active, end the session
    private fun onUserPresent() {
        DebugLog.log("User present (device unlocked)")
        if (SessionTracker.instance.isSessionActive) {
            SessionTracker.instance.endSession()
            unregisterMediaObserver()
            DebugLog.log("Secure camera session ended on device unlock")
        }
    }

    // H4: Register ContentObserver on session start (SF-03)
    private fun registerMediaObserver() {
        if (mediaObserver != null) return

        // Issue #565: the same blindness registerThumbnailObserver guards against, on the secure
        // filmstrip instead of the overlay thumbnail. Without full media read access every
        // MediaStore query returns only this app's own rows (scoped storage, API 29+), never Pixel
        // Camera's, so queryAllMedia can only ever hand SessionTracker an empty list however often
        // the observer fires. Skip the futile registration rather than doing that work per shutter.
        //
        // Below API 29 it was worse than futile. minSdk is 26, and on API 26-28 a MediaStore
        // external query without READ_EXTERNAL_STORAGE throws SecurityException rather than
        // quietly filtering. queryAllFromMediaStore does not catch it and mediaChangeDispatcher
        // runs the query on the main looper, so an ungated observer crashed the app on the first
        // shutter press of a locked session. This gate is the only thing standing in front of that.
        //
        // Deliberately silent: registerThumbnailObserver fires the tap-to-fix notification on the
        // same camera open, and a second one from here would double up behind a locked screen.
        // What the filmstrip itself should say when it is blind is issue #906.
        if (!PermissionHelper.hasMediaPermission(this)) {
            DebugLog.log(
                "Media read permission not granted; secure session media cannot be tracked (issue #565). " +
                    "Grant it in setup.",
            )
            return
        }

        val sessionStartMs = SessionTracker.instance.sessionStartTimestamp
        mediaObserver =
            object : ContentObserver(handler) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    mediaChangeDispatcher.onChange(sessionStartMs)
                }
            }
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            mediaObserver!!,
        )
        contentResolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            true,
            mediaObserver!!,
        )
        DebugLog.log("ContentObserver registered at session start")
    }

    private fun unregisterMediaObserver() {
        mediaObserver?.let {
            contentResolver.unregisterContentObserver(it)
            mediaObserver = null
            DebugLog.log("ContentObserver unregistered")
        }
    }

    private fun registerThumbnailObserver() {
        if (thumbnailObserver != null) return

        // Issue #509 service-level check: without full media read access, every MediaStore query
        // returns only this app's own rows (scoped storage), never Pixel Camera's, so the thumbnail
        // can never update no matter how many times the observer fires. The camera is already on
        // screen here, so it is too late to prompt (see the permission-timing principle in SPEC §2):
        // make do with what we have -- keep the gallery icon, skip the futile observer, and surface
        // a tap-to-fix notification the user can act on after leaving the camera.
        if (!PermissionHelper.hasMediaPermission(this)) {
            DebugLog.log("Media read permission not granted; thumbnail cannot update (issue #509). Grant it in setup.")
            if (!mediaPermissionNotified) {
                mediaPermissionNotified = true
                postPermissionNotification(
                    Constants.NOTIFICATION_MEDIA_PERMISSION_ID,
                    getString(R.string.notification_media_permission_missing),
                )
            }
            return
        }
        mediaPermissionNotified = false

        overlayActiveTimestamp = System.currentTimeMillis()
        val startMs = overlayActiveTimestamp
        thumbnailObserver =
            object : ContentObserver(handler) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    thumbnailChangeDispatcher.onChange(startMs)
                }
            }
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            thumbnailObserver!!,
        )
        contentResolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            true,
            thumbnailObserver!!,
        )
        DebugLog.log("Thumbnail observer registered")
    }

    private fun unregisterThumbnailObserver() {
        thumbnailObserver?.let {
            contentResolver.unregisterContentObserver(it)
            thumbnailObserver = null
            DebugLog.log("Thumbnail observer unregistered")
        }
    }

    // ── Issue #1500: recording signals ──────────────────────────────────────

    private fun registerRecordingCallback() {
        if (recordingCallbackRegistered) return
        audioManager.registerAudioRecordingCallback(recordingCallback, handler)
        recordingCallbackRegistered = true
    }

    private fun unregisterRecordingCallback() {
        if (!recordingCallbackRegistered) return
        audioManager.unregisterAudioRecordingCallback(recordingCallback)
        recordingCallbackRegistered = false
    }

    /**
     * Microphone signal: some app is capturing audio with the `CAMCORDER` source, silenced or not.
     * Needs no permission. The list does not say which app is capturing, and the overlay is active
     * only while Pixel Camera is in front.
     */
    private fun isCamcorderCaptureActive(): Boolean =
        audioManager.activeRecordingConfigurations.any {
            it.clientAudioSource == MediaRecorder.AudioSource.CAMCORDER
        }

    /**
     * File signal, the row that changed: tells [recordingDetector] which video row it was.
     *
     * Registered apart from the thumbnail and secure-session observers on the same collection.
     * Those ignore which row changed, last only as long as the overlay or the session, and are
     * gated on the image permission; this one needs [PermissionHelper.hasVideoPermission], without
     * which the query for another app's row returns nothing. Without that permission nothing is
     * registered and the microphone signal works alone. The service does not prompt for it (the
     * permission-timing principle in SPEC section 2); the main screen does.
     *
     * Pending rows exist from API 29.
     */
    private fun registerVideoRowObserver() {
        if (videoRowObserver != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!PermissionHelper.hasVideoPermission(this)) {
            DebugLog.log("Video read permission not granted; a recording without sound cannot be detected (issue #1500)")
            return
        }
        val observer =
            object : ContentObserver(handler) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    // A change to one row names it; a change to the collection as a whole does not.
                    val rowId = uri?.lastPathSegment?.toLongOrNull() ?: return
                    recordingDetector.onVideoRowChanged(rowId)
                }
            }
        contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        videoRowObserver = observer
        DebugLog.log("Video row observer registered")
    }

    private fun unregisterVideoRowObserver() {
        videoRowObserver?.let {
            contentResolver.unregisterContentObserver(it)
            videoRowObserver = null
        }
    }

    /**
     * File signal, the row: the file of video row [rowId] if the row is pending and Pixel
     * Camera's, else null. A query for a row by its id returns a pending row, which a query for
     * the collection leaves out by default.
     */
    private fun queryPendingRecordingPath(rowId: Long): String? {
        // Pending rows, and the two columns that describe them, exist from API 29.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        // DATA is deprecated as a way to open a file. It is used here for the path alone, which
        // is what Os.stat takes; MediaProvider refuses to open another app's pending file anyway.
        @Suppress("DEPRECATION")
        val projection =
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            )
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rowId)
        return try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val pending = cursor.getInt(1) == 1
                val owner = cursor.getString(2)
                if (pending && owner == Constants.PIXEL_CAMERA_PACKAGE) cursor.getString(0) else null
            }
        } catch (e: SecurityException) {
            // The video permission was revoked after the observer was registered.
            DebugLog.log("Video row query refused: ${e.message}")
            null
        }
    }

    /**
     * File signal, the file: the space the file at [path] occupies, in 512-byte blocks, or null
     * when it cannot be read. It is `st_blocks` and not the size, which stands still while a
     * pending file grows.
     */
    private fun allocatedBlocks(path: String): Long? =
        try {
            Os.stat(path).st_blocks
        } catch (_: ErrnoException) {
            null
        }

    // H4: Query for all committed media items added after session start.
    // Used by mediaChangeDispatcher to populate the secure session.
    private fun queryAllMedia(sessionStartMs: Long): List<MediaItem> {
        val projection =
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.DATE_TAKEN,
            )
        // Apply SESSION_TIMESTAMP_TOLERANCE_MS (same tolerance used by SessionTracker.isMediaInSession)
        // so photos whose DATE_ADDED was rounded to the same second as session start are not missed.
        val effectiveStartSec = (sessionStartMs - Constants.SESSION_TIMESTAMP_TOLERANCE_MS) / 1000
        val selectionArgs = arrayOf(effectiveStartSec.toString())

        val result = mutableListOf<MediaItem>()
        result.addAll(queryAllFromMediaStore(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selectionArgs, isVideo = false))
        result.addAll(queryAllFromMediaStore(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selectionArgs, isVideo = true))
        return result
    }

    // H4: Query for the most recent committed media item added after startMs.
    // Used by thumbnailChangeDispatcher to update the overlay button.
    private fun queryLatestMedia(startMs: Long): MediaItem? {
        val projection =
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.DATE_TAKEN,
            )
        val effectiveStartSec = (startMs - Constants.SESSION_TIMESTAMP_TOLERANCE_MS) / 1000
        val selectionArgs = arrayOf(effectiveStartSec.toString())

        val imageResult = queryAllFromMediaStore(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selectionArgs, isVideo = false)
        if (imageResult.isNotEmpty()) return imageResult.first()
        val videoResult = queryAllFromMediaStore(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selectionArgs, isVideo = true)
        return videoResult.firstOrNull()
    }

    private fun queryAllFromMediaStore(
        contentUri: Uri,
        projection: Array<String>,
        selectionArgs: Array<String>,
        isVideo: Boolean,
    ): List<MediaItem> {
        val selection = "${MediaStore.MediaColumns.DATE_ADDED} >= ?"
        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        val items = mutableListOf<MediaItem>()
        contentResolver.query(contentUri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                val dateTakenCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val dateTaken = if (dateTakenCol >= 0) cursor.getLong(dateTakenCol) else System.currentTimeMillis()
                val uri = ContentUris.withAppendedId(contentUri, id)
                items.add(MediaItem(uri.toString(), dateTaken, isVideo))
            }
        }
        return items
    }

    private fun buildNotification(): Notification {
        val openIntent =
            Intent(this, MainActivity::class.java).let { notifIntent ->
                PendingIntent.getActivity(
                    this,
                    0,
                    notifIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val stopIntent =
            Intent(this, OverlayService::class.java)
                .apply {
                    action = ACTION_STOP
                }.let { stopInt ->
                    PendingIntent.getService(
                        this,
                        0,
                        stopInt,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                }

        return NotificationCompat
            .Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_running))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun postPermissionNotification(
        id: Int,
        message: String,
    ) {
        val intent =
            Intent(this, MainActivity::class.java).let { notifIntent ->
                PendingIntent.getActivity(
                    this,
                    id,
                    notifIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val notification =
            NotificationCompat
                .Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(message)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build()

        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.notify(id, notification)
    }

    companion object {
        const val ACTION_STOP = "com.gb4pc.STOP_SERVICE"

        /**
         * Sent to a running service to re-apply window flags after
         * [PrefsManager.focusableOverlay] is toggled in settings.
         * No-op if the service is not running or the overlay is not currently visible.
         */
        const val ACTION_RESHOW_OVERLAY = "com.gb4pc.RESHOW_OVERLAY"

        /**
         * True while the overlay is active, whether or not its button is suppressed (see
         * [isButtonSuppressed]). Updated by the running service instance;
         * resets to false when the service is destroyed. Observable by E2E tests without binding.
         */
        @Volatile
        @JvmField
        var isOverlayActive: Boolean = false

        /**
         * True while the button of an active overlay is hidden because Pixel Camera is recording a
         * video (issue #1500). [isOverlayActive] stays true meanwhile. Observable by E2E tests
         * without binding.
         */
        @Volatile
        @JvmField
        var isButtonSuppressed: Boolean = false

        fun start(context: Context) {
            val intent = Intent(context, OverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        /**
         * Tells a running service to re-apply window flags immediately.
         * If the service is not currently running, the intent falls through to normal
         * startup (startForeground + camera callback registration).
         */
        fun reshowOverlay(context: Context) {
            val intent =
                Intent(context, OverlayService::class.java).apply {
                    action = ACTION_RESHOW_OVERLAY
                }
            context.startForegroundService(intent)
        }
    }
}
