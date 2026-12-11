package org.lvs.logs

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Remote screen for Citadel (Sentinel's "screen" sessions): the main display mirrored into a
 * virtual display and encoded in H.264 by the hardware encoder; the packets go to Sentinel
 * through a pipe. The system user may mirror the screen without MediaProjection, so nothing
 * shows on the tablet. Touches and keys from Citadel are injected here (INJECT_EVENTS).
 *
 * Pipe format, one packet after the other: kind (1 byte: 0 meta JSON, 1 codec config, 2 frame),
 * flags (1 byte: 1 key frame), presentation time in µs (8 bytes), length (4 bytes), data.
 */
object ScreenStream {
    private const val TAG = "LvsLogs"
    const val META = 0
    const val CONFIG = 1
    const val FRAME = 2

    private class Session(val out: ParcelFileDescriptor, val maxSize: Int, @Volatile var bitrate: Int, val fps: Int) {
        @Volatile var stopped = false
        @Volatile var restart = false
        @Volatile var codec: MediaCodec? = null
    }

    @Volatile private var current: Session? = null

    @Synchronized
    fun start(context: Context, args: Bundle): String {
        @Suppress("DEPRECATION")
        val out = args.getParcelable<ParcelFileDescriptor>("out") ?: throw IllegalArgumentException("out")
        stop()
        val s = Session(out, args.getInt("max", 1280).coerceIn(320, 1920),
            args.getInt("bitrate", 3_000_000).coerceIn(250_000, 12_000_000), args.getInt("fps", 30).coerceIn(5, 60))
        current = s
        Thread({ run(context.applicationContext, s) }, "lvs-screen").apply { isDaemon = true; start() }
        return "started"
    }

    @Synchronized
    fun stop() {
        current?.let { it.stopped = true }
        current = null
    }

    /** Asks the encoder for a key frame now (a new viewer, or frames dropped on the way). */
    fun keyframe() {
        current?.codec?.let { c ->
            try {
                c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (e: IllegalStateException) {
                // being restarted
            }
        }
    }

    fun bitrate(bps: Int) {
        val s = current ?: return
        s.bitrate = bps.coerceIn(250_000, 12_000_000)
        try {
            s.codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, s.bitrate) })
        } catch (e: IllegalStateException) {
            // being restarted
        }
    }

    private fun realSize(dm: DisplayManager): Point {
        val p = Point()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    private fun run(context: Context, s: Session) {
        val dm = context.getSystemService(DisplayManager::class.java)
        val ht = HandlerThread("lvs-screen-display").apply { start() }
        val listener = object : DisplayManager.DisplayListener {
            var last = realSize(dm)
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) {
                if (id != Display.DEFAULT_DISPLAY) return
                val now = realSize(dm)
                if (now != last) {           // rotated: a new encoder with the new size
                    last = now
                    s.restart = true
                }
            }
        }
        dm.registerDisplayListener(listener, Handler(ht.looper))
        val out = DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(s.out), 64 * 1024))
        Log.i(TAG, "screen stream started")
        try {
            while (!s.stopped) encode(context, dm, s, out)
        } catch (e: IOException) {
            // Sentinel closed the pipe: the session is over
        } catch (e: Exception) {
            Log.w(TAG, "screen stream failed", e)
        } finally {
            dm.unregisterDisplayListener(listener)
            ht.quitSafely()
            try { out.close() } catch (e: IOException) { /* gone */ }
            synchronized(this) { if (current === s) current = null }
            Log.i(TAG, "screen stream stopped")
        }
    }

    /** One encoder, until stopped or rotated. */
    private fun encode(context: Context, dm: DisplayManager, s: Session, out: DataOutputStream) {
        s.restart = false
        val real = realSize(dm)
        val scale = minOf(1f, s.maxSize.toFloat() / maxOf(real.x, real.y))
        val w = (real.x * scale).toInt() / 8 * 8
        val h = (real.y * scale).toInt() / 8 * 8
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, s.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, s.fps)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, s.fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000)   // a frame now and then on a still screen
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var display: VirtualDisplay? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            s.codec = codec
            val dpi = context.resources.displayMetrics.densityDpi
            // AUTO_MIRROR: the default display's content, scaled; SECURE: also windows that
            // hide from screenshots (the system user holds CAPTURE_SECURE_VIDEO_OUTPUT)
            display = dm.createVirtualDisplay("lvs-screen", w, h, dpi, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE)
            packet(out, META, 0, 0, JSONObject().put("codec", "h264").put("w", w).put("h", h)
                .put("dw", real.x).put("dh", real.y).put("encoder", codec.name).toString().toByteArray())
            out.flush()
            val info = MediaCodec.BufferInfo()
            while (!s.stopped && !s.restart) {
                val i = codec.dequeueOutputBuffer(info, 100_000)
                if (i < 0) continue
                try {
                    if (info.size > 0) {
                        val buf = codec.getOutputBuffer(i)!!
                        buf.position(info.offset).limit(info.offset + info.size)
                        val data = ByteArray(info.size).also { buf.get(it) }
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (config || key) constrained(data)
                        packet(out, if (config) CONFIG else FRAME, if (key) 1 else 0, info.presentationTimeUs, data)
                        out.flush()
                    }
                } finally {
                    codec.releaseOutputBuffer(i, false)
                }
            }
        } finally {
            s.codec = null
            display?.release()
            try { codec.stop() } catch (e: IllegalStateException) { /* not started */ }
            codec.release()
        }
    }

    /**
     * The encoder marks its stream "Baseline" while producing Constrained Baseline (no FMO, ASO
     * or redundant slices); VA-API decoders (Firefox on Intel and AMD) know only the latter and
     * refuse the stream. Sets constraint_set1 in every SPS (NAL type 7) of [data].
     */
    private fun constrained(data: ByteArray) {
        var i = 0
        while (i + 5 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 &&
                (data[i + 3].toInt() and 0x1f) == 7 && data[i + 4].toInt() == 66) {
                data[i + 5] = (data[i + 5].toInt() or 0x40).toByte()
                i += 5
            }
            i++
        }
    }

    private fun packet(out: DataOutputStream, kind: Int, flags: Int, pts: Long, data: ByteArray) {
        out.writeByte(kind)
        out.writeByte(flags)
        out.writeLong(pts)
        out.writeInt(data.size)
        out.write(data)
    }

    // ---- input from Citadel ----

    private val inject by lazy {
        InputManager::class.java.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }
    private var downTime = 0L

    private fun send(context: Context, e: InputEvent) {
        inject.invoke(context.getSystemService(InputManager::class.java), e, 0)   // 0: asynchronous
    }

    private fun point(context: Context, a: Bundle): Pair<Float, Float> {
        val real = realSize(context.getSystemService(DisplayManager::class.java))
        return a.getFloat("x").coerceIn(0f, 1f) * (real.x - 1) to a.getFloat("y").coerceIn(0f, 1f) * (real.y - 1)
    }

    /** One input: "touch" (a: down, move, up; x, y from 0 to 1 of the screen), "scroll" (x, y,
     *  dy), "key" (code: an Android key code, meta), "text" (s), "keyframe", "bitrate" (bps). */
    @Synchronized
    fun input(context: Context, a: Bundle): String {
        val now = SystemClock.uptimeMillis()
        when (a.getString("t")) {
            "touch" -> {
                val (x, y) = point(context, a)
                val action = when (a.getString("a")) {
                    "down" -> { downTime = now; MotionEvent.ACTION_DOWN }
                    "up" -> MotionEvent.ACTION_UP
                    "move" -> MotionEvent.ACTION_MOVE
                    else -> throw IllegalArgumentException("a")
                }
                val e = MotionEvent.obtain(downTime, now, action, x, y, if (action == MotionEvent.ACTION_UP) 0f else 1f,
                    1f, 0, 1f, 1f, 0, 0)
                e.source = InputDevice.SOURCE_TOUCHSCREEN
                send(context, e)
                e.recycle()
            }
            "scroll" -> {
                val (px, py) = point(context, a)
                val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
                val coords = arrayOf(MotionEvent.PointerCoords().apply {
                    x = px
                    y = py
                    setAxisValue(MotionEvent.AXIS_VSCROLL, a.getFloat("dy").coerceIn(-10f, 10f))
                })
                val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_MOUSE, 0)
                send(context, e)
                e.recycle()
            }
            "key" -> {
                val code = a.getInt("code")
                if (code <= 0 || code > KeyEvent.getMaxKeyCode()) throw IllegalArgumentException("code")
                val meta = a.getInt("meta")
                send(context, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                    0, InputDevice.SOURCE_KEYBOARD))
                send(context, KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
            }
            "text" -> {
                val text = a.getString("s").orEmpty().take(500)
                val map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                for (ch in text) {
                    // characters the virtual keyboard has as keys; others (accents, emoji) as a
                    // "characters" event, which text fields accept
                    val events = map.getEvents(charArrayOf(ch))
                    if (events != null) events.forEach { send(context, it) }
                    else {
                        @Suppress("DEPRECATION")
                        send(context, KeyEvent(now, ch.toString(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
                    }
                }
            }
            "keyframe" -> keyframe()
            "bitrate" -> bitrate(a.getInt("bps"))
            else -> throw IllegalArgumentException("t")
        }
        return "ok"
    }
}
