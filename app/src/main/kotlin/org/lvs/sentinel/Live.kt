package org.lvs.sentinel

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Every start of Sentinel's process (boot, job, screen) brings up the live channel. */
class SentinelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LiveService.start(this)
    }
}

/**
 * Keeps Sentinel's process, and so the live channel, running: a foreground service of the
 * "system exempted" type (allowed to the device owner), with a silent, minimal notification.
 */
class LiveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.live_channel),
            NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_lvs_tile)
            .setContentTitle(getString(R.string.live_notification))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } catch (e: Exception) {
            Log.w(TAG, "live service not in foreground", e)
        }
        Live.start(this)
        return START_STICKY
    }

    companion object {
        private const val CHANNEL = "live"
        private const val ID = 7

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, LiveService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "live service not started", e)     // e.g. not device owner yet
                Live.start(context)
            }
        }
    }
}

/**
 * The live channel to Citadel (M7): one WebSocket always open, with a heartbeat every few
 * seconds. Citadel uses it to make the tablet check in at once ("sync") and, while someone
 * watches the license page or Sentinel is on screen, the tablet sends its status every few
 * seconds. Changes still come only through the signed check-in.
 */
object Live {
    private const val MAX_BACKOFF = 30_000L
    private val sync = Executors.newSingleThreadExecutor()
    @Volatile private var thread: Thread? = null
    @Volatile private var socket: WebSocket? = null

    /** Sends a message on the live channel. False when it is not open. */
    fun sendMessage(m: JSONObject): Boolean {
        val ws = socket ?: return false
        return try {
            ws.send(m)
            true
        } catch (e: IOException) {
            false
        }
    }
    @Volatile var foreground = false
    @Volatile var connected = false
        private set

    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext
        if (thread?.isAlive == true) return
        thread = Thread({ loop(app) }, "lvs-live").apply { isDaemon = true; start() }
        // a new network: reconnect at once instead of waiting for the old socket to time out
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    socket?.close()
                }
            })
    }

    private fun loop(context: Context) {
        var backoff = 2_000L
        while (true) {
            val store = Store(context)
            val config = LvsConfig.getOrNull()
            if (config == null || !store.activated || store.keyAlias == null) {
                Thread.sleep(60_000)
                continue
            }
            val started = System.currentTimeMillis()
            try {
                session(context, store, config)
            } catch (e: Exception) {
                Log.i(TAG, "live channel: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                Terminal.closeAll()
                Tunnel.closeAll()
                Screen.closeAll()
                RemoteFiles.closeAll()
                connected = false
                socket?.close()
                socket = null
            }
            if (System.currentTimeMillis() - started > 60_000) backoff = 2_000L
            Thread.sleep(backoff + SecureRandom().nextInt(1000))
            backoff = minOf(backoff * 2, MAX_BACKOFF)
        }
    }

    private fun session(context: Context, store: Store, config: LvsConfig) {
        val ws = WebSocket.open(URI(Sentinel.url(store, config)), "/api/v1/live")
        socket = ws
        val hello = ws.receive(15_000) ?: throw IOException("no hello")
        val nonce = hello.getString("nonce")
        val heartbeat = hello.optInt("heartbeat", 10).coerceIn(5, 120) * 1000L
        val key = DeviceKey.private(store.keyAlias!!) ?: throw IOException("device key missing")
        val sig = DeviceKey.sign(key, "LVS1-live\n${config.license}\n$nonce".toByteArray())
        ws.send(JSONObject().put("t", "auth").put("license", config.license).put("sig", B64.enc(sig)))
        if (ws.receive(15_000)?.optString("t") != "ok") throw IOException("not accepted")
        connected = true
        Log.i(TAG, "live channel open")
        checkinSoon(context)                          // catch up with what changed while away
        var liveUntil = 0L
        var every = 3_000L
        var lastHb = System.currentTimeMillis()
        var lastStatus = 0L
        while (true) {
            val m = ws.receive(1_000)
            val now = System.currentTimeMillis()
            when (m?.optString("t")) {
                "sync" -> checkinSoon(context)
                "shell_open", "shell_in", "shell_restart", "shell_close" -> Terminal.handle(ws, config, m)
                "tun_open", "tun_data", "tun_close" -> Tunnel.handle(context, ws, config, m)
                "screen_open", "screen_close" -> Screen.handle(context, ws, config, m)
                "files_open", "files_close" -> RemoteFiles.handle(context, ws, config, m)
                "live" -> {
                    liveUntil = now + m.optInt("for", 20).coerceIn(1, 120) * 1000L
                    every = m.optInt("every", 3).coerceIn(1, 60) * 1000L
                }
            }
            if ((now < liveUntil || foreground) && now - lastStatus >= every) {
                ws.send(JSONObject().put("t", "status").put("status", DeviceStatus.collect(context, store)))
                lastStatus = now
                lastHb = now
            } else if (now - lastHb >= heartbeat) {
                ws.send(JSONObject().put("t", "hb"))
                lastHb = now
            }
            Terminal.idle(ws)
            Tunnel.check(context)
            if (ws.closed) throw IOException("closed by Citadel")
            if (now - ws.lastReceived > heartbeat * 3 + 10_000) throw IOException("no answer from Citadel")
        }
    }

    /** A check-in now, off the channel's thread; the next periodic one is scheduled after it. */
    private fun checkinSoon(context: Context) {
        sync.execute {
            var next = Sentinel.checkin(context)
            // results of the commands just run go up at once, not with the next check-in
            var again = 0
            while (Store(context).cmdResults.length() > 0 && again++ < 3) next = Sentinel.checkin(context)
            if (next > 0) Scheduler.schedule(context, next)
        }
    }
}

/**
 * Shell sessions opened from Citadel's terminal (M7), through the live channel. A session
 * starts only with an authorization signed by the instance key, for this license, not
 * expired and used once. The shell runs as Sentinel's user, without a TTY.
 */
object Terminal {
    private const val MAX_SESSIONS = 2
    private const val IDLE_MS = 15 * 60_000L
    private const val CLOCK_SKEW_S = 300

    private class Session(val sid: String, val ws: WebSocket) {
        @Volatile var process: Process = start()
        @Volatile var lastInput = System.currentTimeMillis()

        fun start(): Process {
            val p = ProcessBuilder("/system/bin/sh").redirectErrorStream(true).directory(java.io.File("/")).start()
            Thread({ pump(p) }, "lvs-term-$sid").apply { isDaemon = true; start() }
            return p
        }

        /** Sends the output as it comes, in small pieces (decoded as UTF-8). */
        private fun pump(p: Process) {
            val reader = java.io.InputStreamReader(p.inputStream, Charsets.UTF_8)
            val buf = CharArray(4096)
            try {
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    ws.send(JSONObject().put("t", "shell_out").put("sid", sid).put("data", String(buf, 0, n)))
                }
                val code = p.waitFor()
                if (process === p) ws.send(JSONObject().put("t", "shell_exit").put("sid", sid).put("code", code))
            } catch (e: Exception) {
                // closed or restarted
            }
        }

        fun stop() = process.destroyForcibly()
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()
    private val used = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun handle(ws: WebSocket, config: LvsConfig, m: JSONObject) {
        val sid = m.optString("sid")
        when (m.optString("t")) {
            "shell_open" -> {
                val error = authorize(config, sid, m.optJSONObject("auth"))
                if (error != null || sessions.size >= MAX_SESSIONS) {
                    Log.w(TAG, "terminal refused: ${error ?: "too many sessions"}")
                    ws.send(JSONObject().put("t", "shell_error").put("sid", sid).put("msg", error ?: "too many sessions"))
                    return
                }
                sessions[sid] = Session(sid, ws)
                Log.i(TAG, "terminal opened")
            }
            "shell_in" -> sessions[sid]?.let { s ->
                s.lastInput = System.currentTimeMillis()
                try {
                    s.process.outputStream.write(m.optString("data").toByteArray())
                    s.process.outputStream.flush()
                } catch (e: IOException) {
                    ws.send(JSONObject().put("t", "shell_error").put("sid", sid).put("msg", "shell closed"))
                }
            }
            "shell_restart" -> sessions[sid]?.let { s ->
                val old = s.process
                s.process = s.start()
                old.destroyForcibly()
            }
            "shell_close" -> sessions.remove(sid)?.let {
                it.stop()
                Log.i(TAG, "terminal closed")
            }
        }
    }

    private fun authorize(config: LvsConfig, sid: String, auth: JSONObject?): String? {
        if (auth == null || sid.isEmpty()) return "no authorization"
        val p = try {
            Envelope.open(auth, config.instanceKey, "shell")
        } catch (e: Exception) {
            return "authorization not signed by this Citadel"
        }
        if (p.optString("license") != config.license || p.optString("instance") != config.instance) return "not for this tablet"
        if (p.optString("sid") != sid) return "not for this session"
        if (p.optLong("exp") + CLOCK_SKEW_S < System.currentTimeMillis() / 1000) return "authorization expired"
        if (!used.add(sid)) return "authorization already used"
        while (used.size > 100) used.remove(used.first())
        return null
    }

    /** Closes the sessions nobody has typed in for a while. */
    fun idle(ws: WebSocket) {
        val now = System.currentTimeMillis()
        for (s in sessions.values) if (now - s.lastInput > IDLE_MS) {
            sessions.remove(s.sid)
            s.stop()
            try {
                ws.send(JSONObject().put("t", "shell_error").put("sid", s.sid).put("msg", "closed after 15 minutes without input"))
            } catch (e: IOException) {
                // channel gone
            }
        }
    }

    fun closeAll() {
        for (s in sessions.values) s.stop()
        sessions.clear()
    }
}

/**
 * adb tunnels (M7): Citadel connects the LVS installer on a PC to this tablet's adbd through
 * the live channel. Only during maintenance with wireless debugging, only with an
 * authorization signed by the instance key (60 s, once); the tablet connects to its own
 * adbd on 127.0.0.1 and copies bytes both ways. Closed when maintenance ends.
 */
object Tunnel {
    private const val MAX = 2

    private class Session(val sid: String, val socket: java.net.Socket)

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()
    private val used = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun handle(context: Context, ws: WebSocket, config: LvsConfig, m: JSONObject) {
        val sid = m.optString("sid")
        when (m.optString("t")) {
            "tun_open" -> {
                val error = open(context, ws, config, sid, m.optJSONObject("auth"))
                if (error != null) {
                    Log.w(TAG, "adb tunnel refused: $error")
                    reply(ws, JSONObject().put("t", "tun_error").put("sid", sid).put("msg", error))
                }
            }
            "tun_data" -> sessions[sid]?.let { s ->
                try {
                    s.socket.getOutputStream().write(android.util.Base64.decode(m.optString("data"),
                        android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP))
                } catch (e: Exception) {
                    close(ws, sid)
                }
            }
            "tun_close" -> sessions.remove(sid)?.let {
                try { it.socket.close() } catch (e: IOException) { /* gone */ }
                Log.i(TAG, "adb tunnel closed")
            }
        }
    }

    private fun open(context: Context, ws: WebSocket, config: LvsConfig, sid: String, auth: JSONObject?): String? {
        if (auth == null || sid.isEmpty()) return "no authorization"
        val p = try {
            Envelope.open(auth, config.instanceKey, "tunnel")
        } catch (e: Exception) {
            return "authorization not signed by this Citadel"
        }
        if (p.optString("license") != config.license || p.optString("instance") != config.instance) return "not for this tablet"
        if (p.optString("sid") != sid) return "not for this session"
        if (p.optLong("exp") + 300 < System.currentTimeMillis() / 1000) return "authorization expired"
        if (!used.add(sid)) return "authorization already used"
        if (!Maintenance.active(context)) return "maintenance is off"
        val port = AdbWifi.address?.substringAfterLast(':')?.toIntOrNull() ?: return "wireless debugging is off"
        if (sessions.size >= MAX) return "too many tunnels"
        val socket = try {
            java.net.Socket().apply { connect(java.net.InetSocketAddress("127.0.0.1", port), 3000); tcpNoDelay = true }
        } catch (e: IOException) {
            return "adbd not reachable"
        }
        sessions[sid] = Session(sid, socket)
        reply(ws, JSONObject().put("t", "tun_ok").put("sid", sid))
        Thread({ pump(ws, sid, socket) }, "lvs-tunnel").apply { isDaemon = true; start() }
        Log.i(TAG, "adb tunnel opened")
        return null
    }

    private fun pump(ws: WebSocket, sid: String, socket: java.net.Socket) {
        val buf = ByteArray(16 * 1024)
        try {
            val input = socket.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val data = android.util.Base64.encodeToString(buf, 0, n,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                ws.send(JSONObject().put("t", "tun_data").put("sid", sid).put("data", data))
            }
        } catch (e: Exception) {
            // closed
        }
        close(ws, sid)
    }

    private fun close(ws: WebSocket, sid: String) {
        val s = sessions.remove(sid) ?: return
        try { s.socket.close() } catch (e: IOException) { /* gone */ }
        reply(ws, JSONObject().put("t", "tun_close").put("sid", sid))
    }

    private fun reply(ws: WebSocket, m: JSONObject) {
        try { ws.send(m) } catch (e: IOException) { /* channel gone */ }
    }

    /** Maintenance ended: no more tunnels. */
    fun check(context: Context) {
        if (sessions.isNotEmpty() && !Maintenance.active(context)) closeAll()
    }

    fun closeAll() {
        for (s in sessions.values) try { s.socket.close() } catch (e: IOException) { /* gone */ }
        sessions.clear()
    }
}

/** A small WebSocket client (RFC 6455): text and binary messages, ping/pong, close. */
class WebSocket private constructor(private val sock: Socket) {
    private val input: InputStream = BufferedInputStream(sock.getInputStream())
    private val output: OutputStream = sock.getOutputStream()
    // bounded: a fast sender (file uploads) waits for us instead of filling the memory
    private val messages = LinkedBlockingQueue<Any>(64)
    private val random = SecureRandom()
    @Volatile var closed = false
        private set
    @Volatile var lastReceived = System.currentTimeMillis()
        private set

    /** The next text (JSON) message; binary ones are skipped. */
    fun receive(timeoutMs: Long): JSONObject? {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = until - System.currentTimeMillis()
            when (val m = messages.poll(maxOf(0, left), TimeUnit.MILLISECONDS)) {
                null -> return null
                is JSONObject -> return m
            }
            if (left <= 0) return null
        }
    }

    /** The next message: a JSONObject (text) or a ByteArray (binary). */
    fun receiveAny(timeoutMs: Long): Any? = messages.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun send(json: JSONObject) = frame(0x1, json.toString().toByteArray())

    fun sendBinary(data: ByteArray) = frame(0x2, data)

    fun close() {
        closed = true
        try {
            sock.close()
        } catch (e: IOException) {
            // already closed
        }
    }

    @Synchronized
    private fun frame(opcode: Int, payload: ByteArray) {
        if (closed) throw IOException("closed")
        val head = when {
            payload.size < 126 -> 2
            payload.size < 65536 -> 4
            else -> 10
        }
        val f = ByteArray(head + 4 + payload.size)
        f[0] = (0x80 or opcode).toByte()
        when (head) {
            2 -> f[1] = (0x80 or payload.size).toByte()
            4 -> { f[1] = (0x80 or 126).toByte(); f[2] = (payload.size shr 8).toByte(); f[3] = payload.size.toByte() }
            else -> {
                f[1] = (0x80 or 127).toByte()
                for (i in 0 until 8) f[2 + i] = (payload.size.toLong() shr (56 - 8 * i)).toByte()
            }
        }
        val mask = ByteArray(4).also { random.nextBytes(it) }
        System.arraycopy(mask, 0, f, head, 4)
        val off = head + 4
        for (i in payload.indices) f[off + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        output.write(f)
        output.flush()
    }

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("connection closed")
            off += r
        }
        return b
    }

    /** Waits while the queue is full, unless the socket is closed meanwhile. */
    private fun deliver(m: Any) {
        while (!closed && !messages.offer(m, 1, TimeUnit.SECONDS)) { /* the consumer is busy */ }
    }

    private fun reader() {
        val text = ByteArrayOutputStream()
        var binary = false                                 // the message being continued
        try {
            while (true) {
                val h = readFully(2)
                val fin = h[0].toInt() and 0x80 != 0
                val opcode = h[0].toInt() and 0x0f
                var len = (h[1].toInt() and 0x7f).toLong()
                if (len == 126L) len = readFully(2).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
                else if (len == 127L) len = readFully(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
                if (len > MAX_MESSAGE) throw IOException("message too large")
                val payload = readFully(len.toInt())          // frames from the server are not masked
                lastReceived = System.currentTimeMillis()
                when (opcode) {
                    0x0, 0x1, 0x2 -> {
                        if (opcode != 0x0) binary = opcode == 0x2
                        if (text.size() + payload.size > MAX_MESSAGE) throw IOException("message too large")
                        text.write(payload)
                        if (fin) {
                            if (binary) deliver(text.toByteArray())
                            else try {
                                deliver(JSONObject(text.toString(Charsets.UTF_8.name())))
                            } catch (e: org.json.JSONException) {
                                // not JSON: ignored
                            }
                            text.reset()
                        }
                    }
                    0x8 -> break
                    0x9 -> frame(0xA, payload)
                }
            }
        } catch (e: IOException) {
            // connection closed
        } finally {
            close()
        }
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_MESSAGE = 256 * 1024

        private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

        /** [base]: Citadel's address (https; http only for localhost, as LvsConfig allows). */
        fun open(base: URI, path: String): WebSocket {
            val secure = base.scheme == "https"
            val host = base.host
            val port = if (base.port > 0) base.port else if (secure) 443 else 80
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), 15_000)
            val sock: Socket = if (secure) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                ssl.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    ssl.close()
                    throw IOException("certificate does not match $host")
                }
                ssl
            } else raw
            sock.soTimeout = 15_000
            val key = b64(ByteArray(16).also { SecureRandom().nextBytes(it) })
            val hostHeader = if (base.port > 0) "$host:$port" else host
            val req = "GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n" +
                "User-Agent: LVS-Sentinel/${BuildConfig.VERSION_NAME}\r\n\r\n"
            sock.getOutputStream().write(req.toByteArray())
            val ws = WebSocket(sock)
            val head = StringBuilder()                     // response headers up to the blank line
            while (!head.endsWith("\r\n\r\n")) {
                val c = ws.input.read()
                if (c < 0 || head.length > 8192) throw IOException("bad handshake")
                head.append(c.toChar())
            }
            val lines = head.split("\r\n")
            if (!lines[0].contains(" 101 ")) throw IOException("handshake: ${lines[0]}")
            val accept = b64(MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray()))
            if (lines.none { it.equals("Sec-WebSocket-Accept: $accept", ignoreCase = true) }) throw IOException("bad accept")
            sock.soTimeout = 0
            Thread(ws::reader, "lvs-live-read").apply { isDaemon = true; start() }
            return ws
        }
    }
}
