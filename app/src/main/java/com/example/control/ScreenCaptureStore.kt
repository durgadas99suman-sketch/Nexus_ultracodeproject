package com.example.control

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hands the most recent screen image (downscaled JPEG, Base64) to the agent.
 *
 * Audit change: frames are now produced ON DEMAND from the newest captured image (see [setFrameProvider]) instead of
 * being re-encoded for every display frame behind a 650 ms throttle. The throttle dropped the LAST frame of every
 * animation burst, so the agent usually saw the screen from just before its action (stale), and it burned CPU copying
 * ~60 bitmaps per second.
 */
object ScreenCaptureStore {
    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val latestFrame = AtomicReference<String?>(null)

    @Volatile
    private var frameProvider: (() -> String?)? = null

    fun setActive(active: Boolean) {
        _isActive.value = active
        if (!active) {
            latestFrame.set(null)
            frameProvider = null
        }
    }

    /** The capture service installs a function that encodes its newest held image when (and only when) asked. */
    fun setFrameProvider(provider: (() -> String?)?) {
        frameProvider = provider
    }

    /** Downscales to at most 720 px on the long side and returns a Base64 JPEG (quality 62). Does not recycle [bitmap]. */
    fun encodeJpegBase64(bitmap: Bitmap): String {
        val maxDim = 720f
        val scale = minOf(maxDim / bitmap.width.coerceAtLeast(1), maxDim / bitmap.height.coerceAtLeast(1), 1f)
        val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, targetW, targetH, true) else bitmap

        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 62, stream)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    /** Push-style API kept for compatibility: stores an already captured bitmap as the latest frame. */
    fun updateBitmap(bitmap: Bitmap) {
        latestFrame.set(encodeJpegBase64(bitmap))
    }

    fun latestJpegBase64(): String? {
        if (!_isActive.value) return null
        val provider = frameProvider
        if (provider != null) {
            val fresh = runCatching { provider() }.getOrNull()
            if (fresh != null) return fresh
        }
        return latestFrame.get()
    }
}
