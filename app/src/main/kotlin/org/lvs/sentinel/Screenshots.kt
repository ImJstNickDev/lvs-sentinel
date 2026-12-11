package org.lvs.sentinel

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Screenshot on demand (M7). Android gives screenshots without a prompt only to an
 * accessibility service that declares canTakeScreenshot: [ScreenGrab] is switched on just for
 * the capture (Sentinel holds WRITE_SECURE_SETTINGS) and off again. The JPEG goes to Citadel on
 * the live channel. No notice on the tablet (user's choice); every screenshot is in Citadel's log.
 */
object Screenshots {
    private const val MAX_WIDTH = 1280
    private const val QUALITY = 70

    @Volatile var service: ScreenGrab? = null
    @Volatile private var connected = CountDownLatch(1)

    /** Null when the screenshot reached Citadel, otherwise the error. */
    fun take(context: Context, id: Long): String? {
        if (!Live.connected) return "no live connection to Citadel"
        val jpeg = try {
            capture(context) ?: return "screenshot not taken"
        } finally {
            enable(context, false)
        }
        val data = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        if (!Live.sendMessage(JSONObject().put("t", "screenshot").put("id", id).put("data", data)))
            return "live connection lost"
        Log.i(TAG, "screenshot sent (${jpeg.size / 1024} KB)")
        return null
    }

    /** For a stackshot: a JPEG, with the service left on for the next one ([release] at the end). */
    fun grab(context: Context): ByteArray? = try {
        capture(context)
    } catch (e: Exception) {
        Log.w(TAG, "stackshot screenshot", e)
        null
    }

    fun release(context: Context) = enable(context, false)

    private fun capture(context: Context): ByteArray? {
        var s = service
        if (s == null) {
            connected = CountDownLatch(1)
            enable(context, true)
            connected.await(5, TimeUnit.SECONDS)
            s = service ?: return null
        }
        val done = CountDownLatch(1)
        val result = AtomicReference<ByteArray?>()
        s.takeScreenshot(Display.DEFAULT_DISPLAY, context.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                    shot.hardwareBuffer.close()
                    if (hw != null) {
                        var bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                        if (bmp.width > MAX_WIDTH) {
                            val scaled = Bitmap.createScaledBitmap(bmp, MAX_WIDTH, bmp.height * MAX_WIDTH / bmp.width, true)
                            bmp.recycle()
                            bmp = scaled
                        }
                        val out = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
                        bmp.recycle()
                        result.set(out.toByteArray())
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "screenshot encoding", e)
                } finally {
                    done.countDown()
                }
            }

            override fun onFailure(errorCode: Int) {
                Log.w(TAG, "screenshot failed: $errorCode")
                done.countDown()
            }
        })
        done.await(10, TimeUnit.SECONDS)
        return result.get()
    }

    private fun enable(context: Context, on: Boolean) {
        val cr = context.contentResolver
        val me = ComponentName(context, ScreenGrab::class.java).flattenToString()
        val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.split(':')?.filter { it.isNotEmpty() }.orEmpty()
        val want = if (on) (list - me) + me else list - me
        if (want == list) return
        try {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, want.joinToString(":"))
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, if (want.isEmpty()) 0 else 1)
        } catch (e: Exception) {
            Log.w(TAG, "screenshot service not switched ${if (on) "on" else "off"}", e)
        }
    }

    internal fun onConnected(s: ScreenGrab) {
        service = s
        connected.countDown()
    }
}

/** Accessibility service used only to take a screenshot; on only for the capture. */
class ScreenGrab : AccessibilityService() {
    override fun onServiceConnected() = Screenshots.onConnected(this)

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (Screenshots.service === this) Screenshots.service = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}
