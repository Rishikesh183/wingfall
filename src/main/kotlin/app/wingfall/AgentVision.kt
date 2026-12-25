package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Base64
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

private const val LONG_SIDE = 960f
private const val MAX_BYTES = 480 * 1024

/**
 * Takes a picture of the app's own window, so notifications, the keyboard and Drift are never in it.
 * [ready] gets it as a data URL, or null. [onBusy] is called instead if Android wants a pause first.
 */
internal fun ControlService.agentImage(
    source: SelectionSource, onBusy: (() -> Unit)? = null, mask: HeaderMask? = null, ready: (String?) -> Unit
) {
    fun allowed() = agentVision && tree.activeWindowId() == source.windowId
    if (Build.VERSION.SDK_INT < 34 || !allowed()) return ready(null)
    val callback = object : AccessibilityService.TakeScreenshotCallback {
        override fun onFailure(errorCode: Int) {
            val tooSoon = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
            if (tooSoon && onBusy != null) onBusy() else ready(null)
        }

        override fun onSuccess(screenshot: ScreenshotResult) {
            val buffer = screenshot.hardwareBuffer
            fun discard() {
                buffer.close()
                ready(null)
            }
            if (!allowed()) return discard()
            try {
                reads.execute {
                    val picture = buffer.use {
                        runCatching { Bitmap.wrapHardwareBuffer(it, screenshot.colorSpace)?.toDataUrl(mask) }.getOrNull()
                    }
                    mainExecutor.execute { ready(picture) }
                }
            } catch (_: RejectedExecutionException) {
                discard()
            }
        }
    }
    try {
        takeScreenshotOfWindow(source.windowId, mainExecutor, callback)
    } catch (_: RuntimeException) {
        ready(null)
    }
}

/** Uses the bitmap up. */
private fun Bitmap.toDataUrl(mask: HeaderMask?): String? {
    val full = if (mask == null) this else covered(mask) ?: return null
    val ratio = (LONG_SIDE / maxOf(full.width, full.height)).coerceAtMost(1f)
    val small = full.scale((full.width * ratio).roundToInt(), (full.height * ratio).roundToInt())
    val jpeg = ByteArrayOutputStream()
    val written = small.compress(Bitmap.CompressFormat.JPEG, 78, jpeg)
    if (small !== full) small.recycle()
    full.recycle()
    if (!written || jpeg.size() > MAX_BYTES) return null
    return "data:image/jpeg;base64," + Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
}

/** Blacks out the top before anything else is done with the picture. Null if the phone was turned meanwhile. */
private fun Bitmap.covered(mask: HeaderMask): Bitmap? {
    val fits = width == mask.width && height == mask.height
    val copy = if (fits) copy(Bitmap.Config.ARGB_8888, true) else null
    recycle()
    if (copy != null) {
        val black = Paint().apply { color = Color.BLACK }
        Canvas(copy).drawRect(0f, 0f, mask.width.toFloat(), mask.through.toFloat(), black)
    }
    return copy
}
