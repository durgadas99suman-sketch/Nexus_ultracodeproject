package com.example.control

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.NexusApplication
import com.example.R
import com.example.security.EmergencyStopController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Visible foreground service displaying ongoing automation status,
 * a persistent Emergency Stop notification action, and an optional
 * user-approved floating Emergency Stop overlay button.
 */
class AutomationForegroundService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * NEVER sticky. With START_STICKY the system restarted this service after a process kill with a null intent, which
     * re-posted an "Automation Active" notification (and Emergency Stop button) although no automation existed, and
     * could hit background-start restrictions. Nothing is ever resumed after a restart.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EMERGENCY_STOP -> {
                // Latch FIRST (local, no network, no AI), then tear down.
                EmergencyStopController.triggerEmergencyStop(
                    reason = "Emergency Stop pressed from foreground notification",
                    source = "Notification"
                )
                tearDownNow()
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVICE -> {
                tearDownNow()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_OVERLAY -> {
                val showOverlay = intent.getBooleanExtra(EXTRA_SHOW_OVERLAY, false)
                if (showOverlay) showOverlayIfPermitted() else removeOverlay()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val statusText = intent.getStringExtra(EXTRA_STATUS) ?: "Automation active — tap Emergency Stop anytime."
                val showOverlay = intent.getBooleanExtra(EXTRA_SHOW_OVERLAY, false)
                shutdownRequested = false
                startForegroundCompat(buildNotification(statusText))
                _isRunning.value = true
                if (showOverlay) {
                    showOverlayIfPermitted()
                }
                return START_NOT_STICKY
            }
            else -> {
                // Null/unknown intent (e.g. a stray restart). If we were started with startForegroundService() we must
                // still call startForeground() or the OS kills the app; then leave immediately, claiming nothing.
                shutdownRequested = true
                runCatching { startForegroundCompat(buildNotification("Stopping…")) }
                tearDownNow()
                return START_NOT_STICKY
            }
        }
    }

    private fun tearDownNow() {
        shutdownRequested = true
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        _isRunning.value = false
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, AutomationForegroundService::class.java).apply {
                action = ACTION_EMERGENCY_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NexusApplication.CHANNEL_AUTOMATION)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setContentTitle("NEXUS ULTRA CODE — Automation Active")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // Android 12+ may delay a foreground-service notification by ~10 s; the Emergency Stop action must not wait.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_delete,
                getString(R.string.emergency_stop),
                stopIntent
            )
            .build()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlayIfPermitted() {
        if (!Settings.canDrawOverlays(this) || overlayView != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val button = Button(this).apply {
            text = "STOP"
            setTextColor(Color.WHITE)
            textSize = 13f
            isAllCaps = true
            setPadding(34, 18, 34, 18)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 48f
                setColor(Color.parseColor("#E11D48"))
                setStroke(3, Color.parseColor("#FDA4AF"))
            }
            setOnClickListener {
                EmergencyStopController.triggerEmergencyStop(
                    reason = "Emergency Stop pressed from floating overlay",
                    source = "FloatingOverlay"
                )
                tearDownNow()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 220
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        button.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    wm.updateViewLayout(v, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) v.performClick()
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(button, params)
            overlayView = button
            _overlayVisible.value = true
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        runCatching { windowManager?.removeView(view) }
        overlayView = null
        _overlayVisible.value = false
    }

    /**
     * The user swiped NEXUS away from Recents while an automation was running: halt it. A background agent that keeps
     * driving the phone after its app was dismissed is the opposite of "the user stays in control".
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (_isRunning.value) {
            EmergencyStopController.triggerEmergencyStop(
                reason = "NEXUS was removed from Recents while automation was running",
                source = "System"
            )
            tearDownNow()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Destroyed without us asking (e.g. user pressed "Stop" in the Android Task Manager, or the OS reclaimed us)
        // while a task was running => halt the task instead of letting it continue with no visible indicator.
        val unexpected = _isRunning.value && !shutdownRequested
        removeOverlay()
        _isRunning.value = false
        if (unexpected) {
            EmergencyStopController.triggerEmergencyStop(
                reason = "Automation foreground service was terminated unexpectedly",
                source = "System"
            )
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.nexusultracode.operator.START_AUTOMATION"
        const val ACTION_STOP_SERVICE = "com.nexusultracode.operator.STOP_SERVICE"
        const val ACTION_EMERGENCY_STOP = "com.nexusultracode.operator.EMERGENCY_STOP"
        const val ACTION_UPDATE_OVERLAY = "com.nexusultracode.operator.UPDATE_OVERLAY"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_SHOW_OVERLAY = "extra_show_overlay"
        private const val NOTIFICATION_ID = 4101

        /** True once the APP asked for the service to end (so onDestroy knows it was not an unexpected kill). */
        @Volatile
        private var shutdownRequested = false

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _overlayVisible = MutableStateFlow(false)
        val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

        /** @return false if the OS refused to start the foreground service (caller must then NOT run unattended). */
        fun start(context: Context, status: String, showOverlay: Boolean): Boolean {
            shutdownRequested = false
            val intent = Intent(context, AutomationForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_SHOW_OVERLAY, showOverlay)
            }
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException / SecurityException / IllegalStateException
                false
            }
        }

        /**
         * stopService (not startService): works from any app state. startService() from a backgrounded process throws
         * IllegalStateException on Android 8+, which crashed task finalisation / the Emergency Stop path.
         */
        fun stop(context: Context) {
            shutdownRequested = true
            runCatching { context.stopService(Intent(context, AutomationForegroundService::class.java)) }
        }

        fun updateOverlay(context: Context, show: Boolean) {
            if (!_isRunning.value) return
            context.startService(
                Intent(context, AutomationForegroundService::class.java).apply {
                    action = ACTION_UPDATE_OVERLAY
                    putExtra(EXTRA_SHOW_OVERLAY, show)
                }
            )
        }
    }
}
