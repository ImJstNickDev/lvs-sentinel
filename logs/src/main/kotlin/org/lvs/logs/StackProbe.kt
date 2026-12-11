package org.lvs.logs

import android.content.Context
import android.os.DropBoxManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * The system side of a stackshot (Sentinel's Stackshot): what an ordinary app may not read.
 * [sample] is called every 500 ms and must stay cheap: a few small files under /proc and /sys,
 * each one left out when SELinux does not allow it. [dump] streams one larger item at the end.
 */
object StackProbe {
    private val THERMAL = File("/sys/class/thermal")

    fun sample(): String {
        val o = JSONObject()
        read("/proc/stat")?.lineSequence()?.firstOrNull { it.startsWith("cpu ") }?.let { line ->
            // user nice system idle iowait irq softirq steal: Sentinel turns two samples into a percentage
            o.put("cpu", JSONArray(line.trim().split(Regex("\\s+")).drop(1).take(8).map { it.toLongOrNull() ?: 0 }))
        }
        read("/proc/loadavg")?.split(' ')?.take(3)?.let { l -> o.put("load", JSONArray(l.map { it.toDoubleOrNull() ?: 0.0 })) }
        read("/proc/meminfo")?.let { m ->
            fun kb(k: String) = Regex("^$k:\\s+(\\d+)", RegexOption.MULTILINE).find(m)?.groupValues?.get(1)?.toLong()
            o.put("mem", JSONObject().put("total", kb("MemTotal")).put("avail", kb("MemAvailable"))
                .put("swap_free", kb("SwapFree")).put("swap_total", kb("SwapTotal")))
        }
        // pressure stall information: share of time tasks waited for CPU, memory, I/O (avg10, %)
        val psi = JSONObject()
        for (r in listOf("cpu", "memory", "io")) {
            read("/proc/pressure/$r")?.lineSequence()?.firstOrNull { it.startsWith("some") }
                ?.let { Regex("avg10=([0-9.]+)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
                ?.let { psi.put(r, it) }
        }
        if (psi.length() > 0) o.put("psi", psi)
        val zones = JSONObject()
        THERMAL.listFiles { f -> f.name.startsWith("thermal_zone") }?.forEach { z ->
            val t = read("${z.path}/temp")?.trim()?.toLongOrNull() ?: return@forEach
            val type = read("${z.path}/type")?.trim() ?: z.name
            zones.put(type, if (t > 1000) t / 100 / 10.0 else t.toDouble())       // millidegrees → °C
        }
        if (zones.length() > 0) o.put("thermal", zones)
        return o.toString()
    }

    /**
     * One item into [out]: "logcat" (main, system, crash since [since]), "events" (the events
     * buffer: crashes, ANRs, kills), "dropbox" (crash/ANR/tombstone reports since [since]) or
     * "dumpsys:<service>". At most [max] bytes.
     */
    fun dump(context: Context, what: String, since: Long, max: Int, out: OutputStream) {
        val sinceArg = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(since))
        when {
            what == "logcat" -> exec(listOf("/system/bin/logcat", "-d", "-v", "threadtime", "-b", "main,system,crash",
                "-T", sinceArg), max, out)
            what == "events" -> exec(listOf("/system/bin/logcat", "-d", "-v", "threadtime", "-b", "events",
                "-T", sinceArg), max, out)
            what == "dropbox" -> dropbox(context, since, max, out)
            what.startsWith("dumpsys:") -> {
                val svc = what.removePrefix("dumpsys:")
                require(svc in DUMPSYS) { what }
                exec(listOf("/system/bin/dumpsys", "-t", "15") + svc.split(' '), max, out)
            }
            else -> throw IllegalArgumentException(what)
        }
    }

    private fun dropbox(context: Context, since: Long, max: Int, out: OutputStream) {
        val db = context.getSystemService(DropBoxManager::class.java)
        var t = since
        var written = 0
        while (written < max) {
            val e = db.getNextEntry(null, t) ?: break
            t = e.timeMillis
            try {
                if (e.tag !in DROPBOX_TAGS) continue
                val text = e.getText(32 * 1024) ?: continue
                val block = "===== ${e.tag} ${e.timeMillis}\n$text\n".toByteArray()
                val n = minOf(block.size, max - written)
                out.write(block, 0, n)
                written += n
            } finally {
                e.close()
            }
        }
    }

    private fun exec(argv: List<String>, max: Int, out: OutputStream) {
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        p.outputStream.close()
        val reader = Thread {
            var left = max
            val b = ByteArray(16 * 1024)
            try {
                p.inputStream.use { input ->
                    while (true) {
                        val n = input.read(b)
                        if (n < 0) break
                        if (left > 0) {
                            val w = minOf(n, left)
                            out.write(b, 0, w)
                            left -= w
                        }
                    }
                }
            } catch (e: java.io.IOException) {
                // Sentinel closed its end: stop reading
            }
        }.apply { start() }
        if (!p.waitFor(40, TimeUnit.SECONDS)) p.destroyForcibly()
        reader.join(5000)
    }

    private fun read(path: String): String? = try {
        File(path).readText()
    } catch (e: Exception) {
        null
    }

    private val DUMPSYS = setOf("meminfo", "cpuinfo", "battery", "thermalservice", "activity processes",
        "activity top", "power", "connectivity", "gfxinfo", "diskstats", "batterystats")
    private val DROPBOX_TAGS = setOf("data_app_crash", "data_app_anr", "data_app_native_crash", "system_app_crash",
        "system_app_anr", "system_app_native_crash", "system_server_crash", "system_server_anr",
        "system_server_watchdog", "SYSTEM_TOMBSTONE", "SYSTEM_RESTART", "system_server_lowmem")
}
