package com.example.control

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.NexusApplication
import com.example.R

/**
 * Android 14+ compliant MediaProjection foreground service for user-approved
 * visual screen observation.
 *
 * Audit changes (NOT verifiable in the JVM sandbox — needs an on-device check):
 *  - the newest ImageReader image is HELD and encoded only when the agent asks (no per-frame bitmap copy, no stale frame);
 *  - a second start releases the previous projection instead of leaking it;
 *  - SecurityException from startForeground/getMediaProjection (Android 14 token rules) is handled, not crashed on;
 *  - the notification text no longer claims frames are shared "locally" (they go to the chosen AI provider);
 *  - capture is stopped by the Emergency Stop (see NexusApplication) because pixels may contain private content.
 */
class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    private val frameLock = Any()
    private var heldImage: Image? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            releaseProjectionResources()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseProjectionResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val dataIntent = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || dataIntent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // A repeated start must not leak the previous projection / reader / thread.
        releaseProjectionResources()

        try {
            startForegroundCompat(buildNotification())
        } catch (e: SecurityException) {
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, dataIntent)
        } catch (e: SecurityException) {
            // Android 14+: a consent token can be used once; a stale/reused token throws.
            null
        }
        if (projection == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val thread = HandlerThread("NexusScreenCapture").apply { start() }
        handlerThread = thread
        val h = Handler(thread.looper)
        handler = h

        mediaProjection = projection
        // Android 14+: the callback MUST be registered before createVirtualDisplay().
        projection.registerCallback(projectionCallback, h)

        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels / 2).coerceAtLeast(360)
        val height = (metrics.heightPixels / 2).coerceAtLeast(640)
        val density = metrics.densityDpi
        captureWidth = width
        captureHeight = height

        // maxImages = 3: one image is held (the newest frame) while the next one is acquired.
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val newest = try {
                r.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener
            synchronized(frameLock) {
                runCatching { heldImage?.close() }
                heldImage = newest
            }
        }, h)

        virtualDisplay = projection.createVirtualDisplay(
            "NexusVisionDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            h
        )
        ScreenCaptureStore.setActive(true)
        ScreenCaptureStore.setFrameProvider { encodeHeldFrame() }
        return START_NOT_STICKY
    }

    /** Encodes the newest held image. Called by the agent thread, so it is fully synchronized with the listener. */
    private fun encodeHeldFrame(): String? = synchronized(frameLock) {
        val image = heldImage ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind() // the image is read many times; the buffer position must not carry over
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val padded = Bitmap.createBitmap(
                captureWidth + rowPadding / pixelStride,
                captureHeight,
                Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(padded, 0, 0, captureWidth, captureHeight)
            if (cropped !== padded) padded.recycle()
            try {
                ScreenCaptureStore.encodeJpegBase64(cropped)
            } finally {
                cropped.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            200,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            201,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NexusApplication.CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setContentTitle("NEXUS Vision Capture Active")
            .setContentText("Screen images are sent to your chosen AI provider (over the network) only while a task runs.")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Capture", stopIntent)
            .build()
    }

    private fun releaseProjectionResources() {
        ScreenCaptureStore.setActive(false)
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        synchronized(frameLock) {
            runCatching { heldImage?.close() }
            heldImage = null
        }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        }
        mediaProjection = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        handler = null
    }

    override fun onDestroy() {
        releaseProjectionResources()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.nexusultracode.operator.CAPTURE_START"
        const val ACTION_STOP = "com.nexusultracode.operator.CAPTURE_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val NOTIFICATION_ID = 4102

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            context.startForegroundService(intent)
        }

        /**
         * stopService (not startService): safe from ANY app state. startService from a background process throws
         * IllegalStateException on Android 8+, and this is also invoked from the Emergency Stop path.
         * onDestroy() releases the projection.
         */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ScreenCaptureService::class.java)) }
        }
    }
}
