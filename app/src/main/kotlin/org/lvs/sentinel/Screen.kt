package org.lvs.sentinel

import android.content.ContentProviderClient
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Remote screen for Citadel: LVS Logs (system user) mirrors and encodes the screen, Sentinel
 * carries the packets to Citadel on a WebSocket of their own (/api/v1/screen), so the live
 * channel stays free, and passes touches and keys back to LVS Logs. A session starts only
 * with an authorization signed by the instance key (60 s, once). One at a time; nothing is
 * shown on the tablet.
 *
 * When the network is slower than the video, the packets waiting are dropped and the encoder
 * is asked for a key frame: the picture jumps ahead instead of falling behind.
 */
object Screen {
    private const val MAX_QUEUED_BYTES = 1_500_000
    private val INPUTS = setOf("touch", "scroll", "key", "text", "keyframe", "bitrate")

    private class Session(val sid: String) {
        @Volatile var stopped = false
        @Volatile var ws: WebSocket? = null
        @Volatile var read: ParcelFileDescriptor? = null
    }

    @Volatile private var current: Session? = null
    private val used = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun handle(context: Context, live: WebSocket, config: LvsConfig, m: JSONObject) {
        val sid = m.optString("sid")
        when (m.optString("t")) {
            "screen_open" -> {
                val error = authorize(config, sid, m.optJSONObject("auth"))
                if (error != null) {
                    Log.w(TAG, "remote screen refused: $error")
                    reply(live, sid, error)
                    return
                }
                current?.let { stop(it) }
                val s = Session(sid)
                current = s
                val bitrate = m.optInt("bitrate", 3_000_000)
                val max = m.optInt("max", 1280)
                Thread({ run(context.applicationContext, live, config, s, bitrate, max) }, "lvs-screen").apply {
                    isDaemon = true; start()
                }
            }
            "screen_close" -> current?.takeIf { it.sid == sid }?.let { stop(it) }
        }
    }

    private fun authorize(config: LvsConfig, sid: String, auth: JSONObject?): String? {
        if (auth == null || sid.isEmpty()) return "no authorization"
        val p = try {
            Envelope.open(auth, config.instanceKey, "screen")
        } catch (e: Exception) {
            return "authorization not signed by this Citadel"
        }
        if (p.optString("license") != config.license || p.optString("instance") != config.instance) return "not for this tablet"
        if (p.optString("sid") != sid) return "not for this session"
        if (p.optLong("exp") + 300 < System.currentTimeMillis() / 1000) return "authorization expired"
        if (!used.add(sid)) return "authorization already used"
        while (used.size > 100) used.remove(used.first())
        return null
    }

    private fun reply(live: WebSocket, sid: String, error: String) {
        try {
            live.send(JSONObject().put("t", "screen_error").put("sid", sid).put("msg", error))
        } catch (e: IOException) {
            // channel gone
        }
    }

    private fun stop(s: Session) {
        s.stopped = true
        s.ws?.close()
        try { s.read?.close() } catch (e: IOException) { /* closed */ }
        if (current === s) current = null
    }

    fun closeAll() {
        current?.let { stop(it) }
    }

    private fun run(context: Context, live: WebSocket, config: LvsConfig, s: Session, bitrate: Int, max: Int) {
        // held for the whole session: it keeps LVS Logs' process as important as Sentinel's
        val client = context.contentResolver.acquireUnstableContentProviderClient(Uri.parse("content://org.lvs.logs"))
        if (client == null) {
            reply(live, s.sid, "LVS Logs is not installed")
            return
        }
        var error: String? = null
        try {
            val ws = WebSocket.open(URI(Sentinel.url(Store(context), config)), "/api/v1/screen")
            s.ws = ws
            val hello = ws.receive(15_000) ?: throw IOException("no hello")
            val key = DeviceKey.private(Store(context).keyAlias ?: throw IOException("no device key"))
                ?: throw IOException("device key missing")
            val sig = DeviceKey.sign(key, "LVS1-screen\n${config.license}\n${s.sid}\n${hello.getString("nonce")}".toByteArray())
            ws.send(JSONObject().put("t", "auth").put("license", config.license).put("sid", s.sid).put("sig", B64.enc(sig)))
            if (ws.receive(15_000)?.optString("t") != "ok") throw IOException("not accepted by Citadel")

            val pipe = ParcelFileDescriptor.createPipe()
            s.read = pipe[0]
            val r = try {
                client.call("screen_start", null, Bundle().apply {
                    putParcelable("out", pipe[1]); putInt("bitrate", bitrate); putInt("max", max)
                })
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("LVS Logs 1.4 or later is needed")
            } finally {
                pipe[1].close()                           // LVS Logs has its own copy
            }
            r?.getString("error")?.let { throw IllegalStateException(it) }
            Log.i(TAG, "remote screen started")

            val queue = LinkedBlockingDeque<ByteArray>()
            val queued = AtomicInteger()
            Thread({ readPackets(client, s, queue, queued) }, "lvs-screen-read").apply { isDaemon = true; start() }
            Thread({ inputs(client, s, ws) }, "lvs-screen-input").apply { isDaemon = true; start() }
            while (!s.stopped && !ws.closed) {
                val p = queue.poll(1, TimeUnit.SECONDS) ?: continue
                queued.addAndGet(-p.size)
                ws.sendBinary(p)
            }
        } catch (e: Exception) {
            if (!s.stopped) error = e.message ?: e.javaClass.simpleName
        } finally {
            try { client.call("screen_stop", null, null) } catch (e: Exception) { /* LVS Logs gone */ }
            client.close()
            stop(s)
            Log.i(TAG, "remote screen stopped${error?.let { ": $it" } ?: ""}")
            error?.let { reply(live, s.sid, it) }
        }
    }

    /** Packets from LVS Logs (see its ScreenStream): the length is dropped, the rest goes as is. */
    private fun readPackets(client: ContentProviderClient, s: Session, queue: LinkedBlockingDeque<ByteArray>,
                            queued: AtomicInteger) {
        var waitKey = false
        try {
            val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(s.read))
            while (!s.stopped) {
                val kind = input.readUnsignedByte()
                val flags = input.readUnsignedByte()
                val pts = input.readLong()
                val len = input.readInt()
                if (len < 0 || len > 8 * 1024 * 1024) throw IOException("bad packet")
                val p = ByteArray(10 + len)
                p[0] = kind.toByte(); p[1] = flags.toByte()
                for (i in 0 until 8) p[2 + i] = (pts shr (56 - 8 * i)).toByte()
                input.readFully(p, 10, len)
                if (kind == 2) {
                    val key = flags and 1 != 0
                    if (queued.get() > MAX_QUEUED_BYTES) {
                        // the network does not keep up: drop the frames waiting, go on from a key frame
                        val kept = queue.filter { it[0].toInt() != 2 }
                        queue.clear(); queued.set(0)
                        kept.forEach { queue.add(it); queued.addAndGet(it.size) }
                        waitKey = true
                        input(client, Bundle().apply { putString("t", "keyframe") })
                    }
                    if (waitKey && !key) continue
                    if (key) waitKey = false
                }
                queue.add(p)
                queued.addAndGet(p.size)
            }
        } catch (e: IOException) {
            // the stream ended
        }
        s.stopped = true
        s.ws?.close()
    }

    /** Touches, keys and requests from Citadel, to LVS Logs. */
    private fun inputs(client: ContentProviderClient, s: Session, ws: WebSocket) {
        while (!s.stopped && !ws.closed) {
            val m = ws.receive(1_000) ?: continue
            val t = m.optString("t")
            if (t !in INPUTS) continue
            input(client, Bundle().apply {
                putString("t", t)
                m.optString("a").takeIf { it.isNotEmpty() }?.let { putString("a", it) }
                if (m.has("x")) putFloat("x", m.optDouble("x").toFloat())
                if (m.has("y")) putFloat("y", m.optDouble("y").toFloat())
                if (m.has("dy")) putFloat("dy", m.optDouble("dy").toFloat())
                if (m.has("code")) putInt("code", m.optInt("code"))
                if (m.has("meta")) putInt("meta", m.optInt("meta"))
                if (m.has("bps")) putInt("bps", m.optInt("bps"))
                m.optString("s").takeIf { it.isNotEmpty() }?.let { putString("s", it) }
            })
        }
    }

    private fun input(client: ContentProviderClient, b: Bundle) {
        try {
            client.call("screen_input", null, b)?.getString("error")?.let { Log.w(TAG, "screen input: $it") }
        } catch (e: Exception) {
            Log.w(TAG, "screen input", e)
        }
    }
}
