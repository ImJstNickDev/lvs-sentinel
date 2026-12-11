package org.lvs.sentinel

import android.content.ContentProviderClient
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Citadel's file manager: the tablet's shared storage, handled by LVS Logs (system user;
 * Sentinel may not touch other apps' files), carried on a WebSocket of its own
 * (/api/v1/files) opened when Citadel asks on the live channel with an authorization signed
 * by the instance key (60 s, once).
 *
 * From Citadel: {"t": "op", "id", "a": {...}} (list, create, rename, move, delete…),
 * {"t": "get", "id", "paths", "zip"}, {"t": "thumb", "id", "path", "size"},
 * {"t": "put", "id", "path", "size", "mode"} then binary [1, id (4 bytes), data]… and
 * {"t": "put_end", "id"}; {"t": "cancel", "id"}. To Citadel: {"t": "res", "id", "ok", "data" |
 * "error"}, binary [2, id, data]… and {"t": "end", "id"} after contents.
 */
object RemoteFiles {
    private const val MAX_SESSIONS = 3
    private const val CHUNK = 64 * 1024

    private class Session(val sid: String) {
        @Volatile var stopped = false
        @Volatile var ws: WebSocket? = null
        val puts = ConcurrentHashMap<Int, OutputStream>()
        val gets = ConcurrentHashMap<Int, ParcelFileDescriptor>()
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val used = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun handle(context: Context, live: WebSocket, config: LvsConfig, m: JSONObject) {
        val sid = m.optString("sid")
        when (m.optString("t")) {
            "files_open" -> {
                val error = authorize(config, sid, m.optJSONObject("auth"))
                    ?: if (sessions.size >= MAX_SESSIONS) "too many file sessions" else null
                if (error != null) {
                    Log.w(TAG, "files refused: $error")
                    reply(live, sid, error)
                    return
                }
                val s = Session(sid)
                sessions[sid] = s
                Thread({ run(context.applicationContext, live, config, s) }, "lvs-files").apply { isDaemon = true; start() }
            }
            "files_close" -> sessions[sid]?.let { stop(it) }
        }
    }

    private fun authorize(config: LvsConfig, sid: String, auth: JSONObject?): String? {
        if (auth == null || sid.isEmpty()) return "no authorization"
        val p = try {
            Envelope.open(auth, config.instanceKey, "files")
        } catch (e: Exception) {
            return "authorization not signed by this Citadel"
        }
        if (p.optString("license") != config.license || p.optString("instance") != config.instance) return "not for this tablet"
        if (p.optString("sid") != sid) return "not for this session"
        if (p.optLong("exp") + 300 < System.currentTimeMillis() / 1000) return "authorization expired"
        if (!used.add(sid)) return "authorization already used"
        synchronized(used) { while (used.size > 100) used.remove(used.first()) }
        return null
    }

    private fun reply(live: WebSocket, sid: String, error: String) {
        try {
            live.send(JSONObject().put("t", "files_error").put("sid", sid).put("msg", error))
        } catch (e: IOException) {
            // channel gone
        }
    }

    private fun quiet(c: Closeable?) {
        try {
            c?.close()
        } catch (e: IOException) {
            // already closed
        }
    }

    private fun stop(s: Session) {
        s.stopped = true
        s.ws?.close()
        s.puts.values.forEach { quiet(it) }
        s.gets.values.forEach { quiet(it) }
        sessions.remove(s.sid)
    }

    fun closeAll() {
        sessions.values.forEach { stop(it) }
    }

    private fun run(context: Context, live: WebSocket, config: LvsConfig, s: Session) {
        // held for the whole session: it keeps LVS Logs' process as important as Sentinel's
        val client = context.contentResolver.acquireUnstableContentProviderClient(Uri.parse("content://org.lvs.logs"))
        if (client == null) {
            reply(live, s.sid, "LVS Logs is not installed")
            sessions.remove(s.sid)
            return
        }
        val ops = Executors.newFixedThreadPool(2)
        val transfers = Executors.newCachedThreadPool()
        var error: String? = null
        try {
            if (!hasFiles(client)) throw IllegalStateException("LVS Logs 1.5 or later is needed")
            val ws = WebSocket.open(URI(Sentinel.url(Store(context), config)), "/api/v1/files")
            s.ws = ws
            val hello = ws.receive(15_000) ?: throw IOException("no hello")
            val key = DeviceKey.private(Store(context).keyAlias ?: throw IOException("no device key"))
                ?: throw IOException("device key missing")
            val sig = DeviceKey.sign(key, "LVS1-files\n${config.license}\n${s.sid}\n${hello.getString("nonce")}".toByteArray())
            ws.send(JSONObject().put("t", "auth").put("license", config.license).put("sid", s.sid).put("sig", B64.enc(sig)))
            if (ws.receive(15_000)?.optString("t") != "ok") throw IOException("not accepted by Citadel")
            Log.i(TAG, "file manager opened")
            while (!s.stopped && !ws.closed) {
                when (val m = ws.receiveAny(1_000)) {
                    is ByteArray -> if (m.size >= 5 && m[0].toInt() == 1) {
                        val id = id(m)
                        s.puts[id]?.let { out ->
                            try {
                                out.write(m, 5, m.size - 5)
                            } catch (e: IOException) {
                                s.puts.remove(id)                  // LVS Logs stopped: its answer says why
                            }
                        }
                    }
                    is JSONObject -> dispatch(client, s, ws, m, ops, transfers)
                }
            }
        } catch (e: Exception) {
            if (!s.stopped) error = e.message ?: e.javaClass.simpleName
        } finally {
            stop(s)
            ops.shutdownNow()
            transfers.shutdownNow()
            client.close()
            Log.i(TAG, "file manager closed${error?.let { ": $it" } ?: ""}")
            error?.let { reply(live, s.sid, it) }
        }
    }

    private fun hasFiles(client: ContentProviderClient): Boolean = try {
        client.call("files_op", JSONObject().put("op", "space").toString(), null)
        true
    } catch (e: IllegalArgumentException) {
        false
    }

    private fun id(b: ByteArray): Int =
        ((b[1].toInt() and 0xff) shl 24) or ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 8) or (b[4].toInt() and 0xff)

    private fun send(ws: WebSocket, m: JSONObject) {
        try {
            ws.send(m)
        } catch (e: IOException) {
            // session closing
        }
    }

    private fun result(ws: WebSocket, id: Int, r: Bundle?) {
        val err = r?.getString("error") ?: if (r == null) "no answer from LVS Logs" else null
        val m = JSONObject().put("t", "res").put("id", id).put("ok", err == null)
        if (err != null) {
            m.put("error", err)
        } else {
            r?.getString("output")?.let { out -> m.put("data", if (out.startsWith("{")) JSONObject(out) else out) }
        }
        send(ws, m)
    }

    private fun error(msg: String) = Bundle().apply { putString("error", msg) }

    private fun dispatch(client: ContentProviderClient, s: Session, ws: WebSocket, m: JSONObject,
                         ops: ExecutorService, transfers: ExecutorService) {
        val id = m.optInt("id")
        when (m.optString("t")) {
            "op" -> ops.execute {
                result(ws, id, call(client, "files_op", m.optJSONObject("a")?.toString() ?: "{}", null))
            }
            "thumb" -> ops.execute {
                val r = call(client, "files_thumb", null, Bundle().apply {
                    putString("path", m.optString("path")); putInt("size", m.optInt("size", 256))
                })
                val data = r?.getByteArray("data")
                if (data == null) {
                    result(ws, id, r?.takeIf { it.getString("error") != null } ?: error("no preview"))
                } else {
                    try {
                        binary(ws, id, data, data.size)
                    } catch (e: IOException) {
                        return@execute
                    }
                    send(ws, JSONObject().put("t", "end").put("id", id))
                }
            }
            "get" -> transfers.execute { get(client, s, ws, id, m) }
            "put" -> {
                val pipe = ParcelFileDescriptor.createPipe()
                s.puts[id] = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
                transfers.execute {
                    val r = try {
                        call(client, "files_write", null, Bundle().apply {
                            putParcelable("in", pipe[0]); putString("path", m.optString("path"))
                            putLong("size", m.optLong("size")); putString("mode", m.optString("mode", "fail"))
                        })
                    } finally {
                        quiet(pipe[0])
                        quiet(s.puts.remove(id))
                    }
                    result(ws, id, r)
                }
            }
            "put_end" -> quiet(s.puts.remove(id))
            "cancel" -> {
                quiet(s.puts.remove(id))
                quiet(s.gets.remove(id))
            }
        }
    }

    private fun call(client: ContentProviderClient, method: String, arg: String?, extras: Bundle?): Bundle? = try {
        client.call(method, arg, extras)
    } catch (e: Exception) {
        error(e.message ?: e.javaClass.simpleName)
    }

    private fun binary(ws: WebSocket, id: Int, data: ByteArray, n: Int) {
        val b = ByteArray(5 + n)
        b[0] = 2
        b[1] = (id shr 24).toByte(); b[2] = (id shr 16).toByte(); b[3] = (id shr 8).toByte(); b[4] = id.toByte()
        System.arraycopy(data, 0, b, 5, n)
        ws.sendBinary(b)
    }

    /** A file, or a zip, from LVS Logs through a pipe, to Citadel in pieces. */
    private fun get(client: ContentProviderClient, s: Session, ws: WebSocket, id: Int, m: JSONObject) {
        val arr = m.optJSONArray("paths")
        val paths = Array(arr?.length() ?: 0) { arr!!.getString(it) }
        val pipe = ParcelFileDescriptor.createPipe()
        s.gets[id] = pipe[0]
        var r: Bundle? = null
        val writer = Thread {
            try {
                r = call(client, "files_read", null, Bundle().apply {
                    putParcelable("out", pipe[1]); putStringArray("paths", paths); putBoolean("zip", m.optBoolean("zip"))
                })
            } finally {
                quiet(pipe[1])                                // our copy: the reader then sees the end
            }
        }.apply { isDaemon = true; start() }
        var failed: String? = null
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    binary(ws, id, buf, n)
                }
            }
        } catch (e: IOException) {
            failed = if (s.gets.containsKey(id)) e.message ?: "read failed" else "cancelled"
        } finally {
            s.gets.remove(id)
        }
        writer.join(10_000)
        val err = failed ?: r?.getString("error")
        if (err != null) {
            send(ws, JSONObject().put("t", "res").put("id", id).put("ok", false).put("error", err))
        } else {
            send(ws, JSONObject().put("t", "end").put("id", id))
        }
    }
}
