package org.lvs.sentinel

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.HardwarePropertiesManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Stackshot (in the style of a sysdiagnose): for a while, a measurement every 500 ms (CPU,
 * memory, pressure, temperatures, battery, network, foreground app), screenshots along the way,
 * then the system log of that window, crash/ANR reports and a few dumpsys. Everything goes in
 * one zip, sent to Citadel on the live channel; Citadel finds and deduplicates the problems.
 * Runs in its own thread: the command's result comes when the bundle has been sent.
 * Without "full" (requested by a non-Owner) the system-wide log, the crash reports and
 * dumpsys are left out: only measurements, screenshots and Sentinel's own log.
 */
object Stackshot {
    private const val INTERVAL_MS = 500L
    private const val CHUNK = 256 * 1024
    private const val PREFS = "stackshot"

    class Level(val seconds: Int, val shotEvery: Int, val logMax: Int, val dumps: List<String>)

    private val BASE = listOf("meminfo", "cpuinfo", "battery", "thermalservice", "activity top")
    private val LEVELS = mapOf(
        "quick" to Level(15, 0, 2 shl 20, emptyList()),
        "standard" to Level(60, 20, 4 shl 20, BASE),
        "deep" to Level(300, 30, 8 shl 20, BASE + listOf("activity processes", "power", "connectivity", "gfxinfo",
            "diskstats", "batterystats")),
    )

    @Volatile private var running = 0L
    private val TEMPS = listOf("cpu" to HardwarePropertiesManager.DEVICE_TEMPERATURE_CPU,
        "gpu" to HardwarePropertiesManager.DEVICE_TEMPERATURE_GPU, "skin" to HardwarePropertiesManager.DEVICE_TEMPERATURE_SKIN,
        "battery" to HardwarePropertiesManager.DEVICE_TEMPERATURE_BATTERY)

    private fun p(context: Context) = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Starts it; [Commands.DEFERRED], or the reason it cannot start. */
    fun start(context: Context, id: Long, args: JSONObject): String? {
        val name = args.optString("level", "standard")
        val level = LEVELS[name] ?: return "unknown level"
        synchronized(this) {
            if (running != 0L) return "a stackshot is already running (#$running)"
            if (!Live.connected) return "no live connection to Citadel"
            running = id
        }
        val app = context.applicationContext
        p(app).edit().putLong("id", id).commit()
        Log.i(TAG, "stackshot $id: $name, ${level.seconds} s")
        Thread({
            val error = try {
                record(app, id, name, level, args.optBoolean("full"))
            } catch (e: Throwable) {
                Log.e(TAG, "stackshot $id failed", e)
                e.message ?: e.javaClass.simpleName
            }
            Log.i(TAG, "stackshot $id: ${error ?: "done"}")
            Store(app).addCmdResult(id, error == null, error)
            p(app).edit().clear().commit()
            running = 0
            Scheduler.schedule(app, 5)                       // the result to Citadel now
        }, "stackshot").start()
        return Commands.DEFERRED
    }

    /** A stackshot that was running when Sentinel stopped: reported as failed. */
    fun interrupted(context: Context) {
        val id = p(context).getLong("id", 0)
        if (id <= 0 || id == running) return
        Store(context).addCmdResult(id, false, "interrupted: Sentinel restarted during the stackshot")
        p(context).edit().clear().commit()
    }

    private fun record(context: Context, id: Long, name: String, level: Level, full: Boolean): String? {
        val dir = File(context.cacheDir, "stackshot").apply { deleteRecursively(); mkdirs() }
        val zipFile = File(dir, "$id.zip")
        val pm = context.getSystemService(PowerManager::class.java)
        val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lvs:stackshot")
        wake.acquire((level.seconds + 300) * 1000L)
        val startWall = System.currentTimeMillis()
        val start = SystemClock.elapsedRealtime()
        phase(id, "measuring", level.seconds)
        var shots = 0
        val logs = hasLogs(context)
        try {
            ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
                // ---- measurements and screenshots ----
                val samples = StringBuilder()
                var tick = 0L
                var nextShot = 0L
                var lastShot = -1L
                val sampler = Sampler(context)
                while (true) {
                    val t = SystemClock.elapsedRealtime() - start
                    if (t > level.seconds * 1000L) break
                    samples.append(sampler.sample(t, logs, tick % 2 == 0L)).append('\n')
                    val shotNow = if (level.shotEvery > 0) t >= nextShot else tick == 0L
                    if (shotNow) {
                        Screenshots.grab(context)?.let { put(zip, "screens/%02d-%03ds.jpg".format(shots++, t / 1000), it) }
                        lastShot = t
                        nextShot += level.shotEvery * 1000L
                    }
                    tick++
                    val wait = start + tick * INTERVAL_MS - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                }
                val end = SystemClock.elapsedRealtime() - start
                if (end - lastShot >= 5_000) {                // the screen at the end, unless just taken
                    Screenshots.grab(context)?.let { put(zip, "screens/%02d-%03ds.jpg".format(shots++, end / 1000), it) }
                }
                Screenshots.release(context)
                put(zip, "samples.jsonl", samples.toString().toByteArray())
                // ---- logs and reports of the window ----
                phase(id, "collecting")
                if (full && logs) {
                    dump(context, zip, "logcat.txt", "logcat", startWall - 5_000, level.logMax)
                    dump(context, zip, "events.txt", "events", startWall - 5_000, level.logMax / 4)
                    dump(context, zip, "dropbox.txt", "dropbox", startWall - 60_000, 2 shl 20)
                    for (d in level.dumps) dump(context, zip, "dumpsys/${d.replace(' ', '-')}.txt", "dumpsys:$d", 0, 2 shl 20)
                } else {
                    zip.putNextEntry(ZipEntry("logcat-sentinel.txt"))
                    ownLog(startWall - 5_000, level.logMax, zip)
                    zip.closeEntry()
                }
                val manifest = JSONObject()
                    .put("format", 1).put("id", id).put("level", name).put("seconds", level.seconds)
                    .put("interval_ms", INTERVAL_MS).put("started", startWall).put("ended", System.currentTimeMillis())
                    .put("full", full && logs).put("lvs_logs", logs).put("screens", shots)
                    .put("device", DeviceStatus.info()).put("status", DeviceStatus.collect(context, Store(context)))
                put(zip, "manifest.json", manifest.toString(1).toByteArray())
            }
        } finally {
            Screenshots.release(context)
            if (wake.isHeld) wake.release()
        }
        val error = upload(id, zipFile)
        dir.deleteRecursively()
        return error
    }

    /** Sends the bundle in chunks; waits up to 5 minutes for the live channel. */
    private fun upload(id: Long, file: File): String? {
        val deadline = SystemClock.elapsedRealtime() + 5 * 60_000
        while (!Live.connected) {
            if (SystemClock.elapsedRealtime() > deadline) return "no live connection to Citadel: the bundle was not sent"
            Thread.sleep(2000)
        }
        phase(id, "sending")
        val sha = MessageDigest.getInstance("SHA-256")
        val size = file.length()
        var sent = 0L
        var n = 0
        file.inputStream().use { input ->
            val buf = ByteArray(CHUNK)
            do {
                val r = maxOf(input.readNBytes(buf, 0, CHUNK), 0)
                sha.update(buf, 0, r)
                sent += r
                val last = sent >= size
                val m = JSONObject().put("t", "stackshot").put("id", id).put("n", n++).put("last", last)
                    .put("data", Base64.encodeToString(buf, 0, r, Base64.NO_WRAP))
                if (last) m.put("size", size).put("sha256", sha.digest().joinToString("") { "%02x".format(it) })
                if (!Live.sendMessage(m)) return "live connection lost while sending the bundle"
            } while (!last)
        }
        Log.i(TAG, "stackshot $id sent (${size / 1024} KB in $n parts)")
        return null
    }

    /** What it is doing, for the progress on Citadel's page (best effort). */
    private fun phase(id: Long, name: String, seconds: Int = 0) {
        Live.sendMessage(JSONObject().put("t", "stackshot_state").put("id", id).put("phase", name).put("seconds", seconds))
    }

    private fun put(zip: ZipOutputStream, name: String, data: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(data)
        zip.closeEntry()
    }

    private fun hasLogs(context: Context) = try {
        WifiScan.logs(context, "stack_sample", null, null)?.getString("output") != null
    } catch (e: Exception) {
        false                                              // LVS Logs missing or older than 1.3
    }

    /** One report from LVS Logs, through a pipe (too large for a Bundle). */
    private fun dump(context: Context, zip: ZipOutputStream, name: String, what: String, since: Long, max: Int) {
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        zip.putNextEntry(ZipEntry(name))
        val copier = Thread {
            ParcelFileDescriptor.AutoCloseInputStream(read).use { it.copyTo(NoClose(zip)) }
        }.apply { start() }
        try {
            val r = WifiScan.logs(context, "stack_dump", null, Bundle().apply {
                putParcelable("out", write); putString("what", what); putLong("since", since); putInt("max", max)
            })
            r?.getString("error")?.let { Log.w(TAG, "stackshot $what: $it") }
        } catch (e: Exception) {
            Log.w(TAG, "stackshot $what", e)
        } finally {
            write.close()                                  // our copy: the reader then sees the end
            copier.join(60_000)
            zip.closeEntry()
        }
    }

    /** Sentinel's own log (all an app may read without LVS Logs). */
    private fun ownLog(since: Long, max: Int, out: OutputStream) {
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(since))
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-T", fmt).redirectErrorStream(true).start()
        var left = max
        val b = ByteArray(16 * 1024)
        p.inputStream.use { input ->
            while (true) {
                val n = input.read(b)
                if (n < 0) break
                if (left > 0) { val w = minOf(n, left); out.write(b, 0, w); left -= w }
            }
        }
        p.waitFor()
    }

    private class NoClose(val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() = Unit
    }

    /** One line of samples.jsonl. */
    private class Sampler(val context: Context) {
        val battery: BatteryManager = context.getSystemService(BatteryManager::class.java)
        val pm: PowerManager = context.getSystemService(PowerManager::class.java)
        val am: ActivityManager = context.getSystemService(ActivityManager::class.java)
        val cm: ConnectivityManager = context.getSystemService(ConnectivityManager::class.java)
        val wm: WifiManager = context.getSystemService(WifiManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        val hw: HardwarePropertiesManager = context.getSystemService(HardwarePropertiesManager::class.java)

        @Suppress("DEPRECATION")
        fun sample(t: Long, logs: Boolean, slow: Boolean): String {
            val o = JSONObject().put("t", t).put("ts", System.currentTimeMillis())
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { b ->
                o.put("bat", JSONObject()
                    .put("level", b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1))
                    .put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
                    .put("mv", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
                    .put("ua", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
                    .put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)))
            }
            o.put("thermal", pm.currentThermalStatus)
            // CPU time per core and temperatures from the HALs: allowed to the device owner, while
            // SELinux keeps /proc/stat and the thermal zones from apps (LVS Logs included)
            try {
                hw.cpuUsages?.takeIf { it.isNotEmpty() }?.let { u ->
                    o.put("cores", JSONArray(u.map { JSONArray(listOf(it.active, it.total)) }))
                }
                val temps = JSONObject()
                for ((name, type) in TEMPS) {
                    hw.getDeviceTemperatures(type, HardwarePropertiesManager.TEMPERATURE_CURRENT)
                        .filter { !it.isNaN() && it > -100 && it < 200 }.maxOrNull()?.let { temps.put(name, it.toDouble()) }
                }
                if (temps.length() > 0) o.put("temps", temps)
            } catch (e: SecurityException) {
                // not device owner: no CPU or temperatures
            }
            am.getMemoryInfo(mi)
            o.put("mem", JSONObject().put("avail", mi.availMem).put("total", mi.totalMem).put("low", mi.lowMemory)
                .put("threshold", mi.threshold))
            val n = JSONObject().put("rx", TrafficStats.getTotalRxBytes()).put("tx", TrafficStats.getTotalTxBytes())
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            n.put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val info = wm.connectionInfo
                n.put("rssi", info.rssi).put("link", info.linkSpeed)
            }
            o.put("net", n)
            o.put("screen", pm.isInteractive)
            try {
                am.getRunningTasks(1).firstOrNull()?.topActivity?.let { o.put("top", it.packageName) }   // REAL_GET_TASKS
            } catch (e: SecurityException) {
                // not granted: no foreground app
            }
            if (logs) {
                try {
                    WifiScan.logs(context, "stack_sample", null, null)?.getString("output")?.let { o.put("sys", JSONObject(it)) }
                } catch (e: Exception) {
                    // LVS Logs busy or being updated: this sample without it
                }
            }
            return o.toString()
        }
    }
}
