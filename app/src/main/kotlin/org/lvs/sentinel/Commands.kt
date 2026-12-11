package org.lvs.sentinel

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * System commands from Citadel (design §6, M5), in the signed state. Each id runs once, in
 * order; its result goes back with the next check-in. Restart and power off wait until that
 * result has reached Citadel; a new Citadel address is kept only if it answers.
 */
object Commands {
    const val DEFERRED = "\u0000deferred"
    @Volatile private var current = 0L

    /** Runs the new commands. True when something ran (the caller checks in again soon). */
    fun run(context: Context, list: JSONArray?): Boolean {
        if (list == null) return false
        val store = Store(context)
        interrupted(store)
        Stackshot.interrupted(context)
        var ran = false
        for (i in 0 until list.length()) {
            val c = list.optJSONObject(i) ?: continue
            val id = c.optLong("id")
            if (id <= store.cmdLastId) continue
            store.saveCmdLastId(id)
            store.saveCmdRunning(id)
            current = id
            ran = true
            val type = c.optString("type")
            val args = c.optJSONObject("args") ?: JSONObject()
            val extra = JSONObject()
            val error = try {
                when (type) {
                    "shell" -> shell(args, extra)
                    "logcat" -> if (args.optBoolean("full")) fullLogcat(context, args, extra) else logcat(args, extra)
                    "screenshot" -> Screenshots.take(context, id)
                    "stackshot" -> Stackshot.start(context, id, args)
                    "wifi_scan" -> WifiScan.scan(context, extra)
                    else -> execute(context, id, type, args)
                }
            } catch (e: Exception) {
                Log.w(TAG, "command $id $type failed", e)
                e.message ?: e.javaClass.simpleName
            }
            store.saveCmdRunning(0)
            current = 0
            if (error != DEFERRED) {
                store.addCmdResult(id, error == null, error, extra)
                Log.i(TAG, "command $id $type: ${error ?: "ok"}")
            }
        }
        return ran
    }

    /**
     * A command that was running when Sentinel stopped (crash, kill): reported as failed, so
     * that it does not stay pending. A Sentinel update reports its own result
     * ([Apps.selfUpdateResult]); [Store.addCmdResult] keeps the first result of an id.
     */
    fun interrupted(store: Store) {
        val id = store.cmdRunning
        if (id <= 0 || id == current) return              // still running in this process
        store.saveCmdRunning(0)
        store.addCmdResult(id, false, "interrupted: Sentinel restarted while running it")
        Log.w(TAG, "command $id was interrupted")
    }

    /** Null when done, otherwise the error. [DEFERRED]: the result comes later. */
    private fun execute(context: Context, id: Long, type: String, a: JSONObject): String? {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        return when (type) {
            "reboot", "shutdown" -> {
                Store(context).savePowerAction(type)     // after the result has reached Citadel
                null
            }
            "message" -> {
                context.startActivity(Intent(context, MessageActivity::class.java)
                    .putExtra(MessageActivity.EXTRA_TEXT, a.getString("text"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                null
            }
            "brightness" -> {
                val level = (a.getInt("percent").coerceIn(0, 100) * 255 / 100).coerceAtLeast(1)
                dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL.toString())
                dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS, level.toString())
                null
            }
            "volume" -> {
                val am = context.getSystemService(AudioManager::class.java)
                val p = a.getInt("percent").coerceIn(0, 100)
                for (stream in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING,
                    AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_ALARM)) {
                    try {
                        am.setStreamVolume(stream, (am.getStreamMaxVolume(stream) * p + 50) / 100, 0)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "volume of stream $stream not set: ${e.message}")   // Do Not Disturb
                    }
                }
                null
            }
            "screen_timeout" -> {
                dpm.setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, (a.getInt("seconds") * 1000).toString())
                null
            }
            "timezone" -> {
                dpm.setAutoTimeZoneEnabled(admin, false)
                if (dpm.setTimeZone(admin, a.getString("tz"))) null else "time zone not accepted"
            }
            "wifi_add" -> NetGuard.guarded(context, id) {
                wifiAdd(context, a.getString("ssid"), a.optString("password"), a.optBoolean("hidden"), a.optString("security"))
            }
            "wifi_update" -> NetGuard.guarded(context, id) { WifiScan.call(context, "wifi_update", a.toString()); null }
            "wifi_remove" -> NetGuard.guarded(context, id) { WifiScan.call(context, "wifi_forget", a.getString("ssid")); null }
            "bt_name" -> {
                Provisioner.setDeviceName(context, a.getString("name"))   // used when Bluetooth is on
                null
            }
            "citadel_url" -> {
                LvsConfig.checkUrl(a.getString("url"))     // HTTPS, no path
                Store(context).saveUrlCandidate(a.getString("url"), id)
                DEFERRED                                  // tried at the next check-in
            }
            else -> if (type.startsWith("app_")) Apps.execute(context, id, type, a) else "unknown command"
        }
    }

    /**
     * A shell command as Sentinel's own user (P6, option 1): its permissions and SELinux
     * domain, not adb's `shell`. Output (stdout and stderr) and exit code go in [out]; the
     * command is killed after `timeout` seconds. Null when it ran, whatever the exit code.
     */
    private fun shell(a: JSONObject, out: JSONObject): String? =
        run(listOf("/system/bin/sh", "-c", a.getString("cmd")), a.optInt("timeout", 30).coerceIn(1, 120), MAX_OUTPUT, out)

    /** The system log (logcat -d), its last lines from a level up, optionally filtered by a regex. */
    private fun logcat(a: JSONObject, out: JSONObject): String? {
        val level = a.optString("level", "W").takeIf { it in setOf("V", "D", "I", "W", "E", "F") } ?: "W"
        val argv = mutableListOf("logcat", "-d", "-v", "threadtime", "-t", a.optInt("lines", 300).coerceIn(1, 5000).toString(), "*:$level")
        a.optString("filter").takeIf { it.isNotEmpty() }?.let { argv += listOf("-e", it) }
        return run(argv, 30, MAX_LOGCAT, out)
    }

    /**
     * The full system log (every app) through LVS Logs, a helper that runs as the system user:
     * Android gives other apps only their own lines without a consent on screen.
     */
    private fun fullLogcat(context: Context, a: JSONObject, out: JSONObject): String? {
        val extras = android.os.Bundle().apply {
            putInt("lines", a.optInt("lines", 300))
            putString("level", a.optString("level", "W"))
            putString("filter", a.optString("filter"))
            putInt("max", MAX_LOGCAT)
        }
        val r = try {
            WifiScan.logs(context, "logcat", null, extras)
        } catch (e: Exception) {
            Log.w(TAG, "LVS Logs", e)
            return "LVS Logs refused: ${e.message}"
        } ?: return "LVS Logs is not installed on this tablet"
        out.put("output", r.getString("output", ""))
        out.put("exit", r.getInt("exit", -1))
        if (r.getBoolean("truncated")) out.put("truncated", true)
        return null
    }

    /** Runs a process without a shell in between; output and exit code go in [out]. */
    private fun run(argv: List<String>, timeout: Int, max: Int, out: JSONObject): String? {
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        p.outputStream.close()
        val buf = java.io.ByteArrayOutputStream()
        val reader = Thread {
            val b = ByteArray(8192)
            try {
                p.inputStream.use { input ->
                    while (true) {
                        val n = input.read(b)
                        if (n < 0) break
                        synchronized(buf) { if (buf.size() < max) buf.write(b, 0, minOf(n, max - buf.size())) }
                    }
                }
            } catch (e: java.io.IOException) {
                // the process was killed (time limit)
            }
        }.apply { start() }
        val finished = p.waitFor(timeout.toLong(), java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) p.destroyForcibly()
        reader.join(2_000)
        synchronized(buf) {
            out.put("output", buf.toString(Charsets.UTF_8.name()))
            if (buf.size() >= max) out.put("truncated", true)
        }
        if (!finished) return "timed out after $timeout s"
        out.put("exit", p.exitValue())
        return null
    }

    private const val MAX_OUTPUT = 16 * 1024
    private const val MAX_LOGCAT = 64 * 1024

    private fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun network(ssid: String, security: Int, password: String, hidden: Boolean) = WifiConfiguration().apply {
        SSID = quoted(ssid)
        hiddenSSID = hidden
        setSecurityParams(security)
        if (security == WifiConfiguration.SECURITY_TYPE_PSK || security == WifiConfiguration.SECURITY_TYPE_SAE) preSharedKey = quoted(password)
    }

    /** Adds the network, or updates the saved one with the same name and security. */
    @Suppress("DEPRECATION")      // WifiConfiguration: the device owner may still add networks with it
    private fun wifiAdd(context: Context, ssid: String, password: String, hidden: Boolean, kind: String): String? {
        val wm = context.getSystemService(WifiManager::class.java)
        // kind from the scan list (Citadel): "sae" = WPA3 only, "owe" = enhanced open; else by password
        val security = when {
            kind == "sae" -> WifiConfiguration.SECURITY_TYPE_SAE
            kind == "owe" -> WifiConfiguration.SECURITY_TYPE_OWE
            password.isEmpty() -> WifiConfiguration.SECURITY_TYPE_OPEN
            else -> WifiConfiguration.SECURITY_TYPE_PSK
        }
        val netId = wm.addNetwork(network(ssid, security, password, hidden))
        if (netId < 0) return "network not added"
        wm.enableNetwork(netId, false)
        return null
    }

    /** After a check-in that delivered the results: restart or power off, if asked. */
    fun powerAction(context: Context) {
        val store = Store(context)
        val action = store.powerAction ?: return
        if (store.cmdResults.length() > 0) return        // results not delivered yet
        store.savePowerAction(null)
        Log.i(TAG, "command: $action")
        if (action == "reboot") {
            context.getSystemService(DevicePolicyManager::class.java).reboot(DeviceOwner.admin(context))
        } else {
            val pm = context.getSystemService(PowerManager::class.java)
            // hidden PowerManager.shutdown(confirm, reason, wait); REBOOT is privileged (privapp-permissions)
            PowerManager::class.java.getMethod("shutdown", Boolean::class.javaPrimitiveType, String::class.java,
                Boolean::class.javaPrimitiveType).invoke(pm, false, "LVS Citadel", false)
        }
    }
}

/** A message from Citadel, full screen until acknowledged; it wakes the screen. */
class MessageActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // seen also when the screen is off or locked
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContentView(R.layout.activity_message)
        show(intent)
        findViewById<Button>(R.id.ok).setOnClickListener { finish() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        show(intent)
    }

    private fun show(intent: Intent) {
        findViewById<TextView>(R.id.text).text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        findViewById<TextView>(R.id.from).text =
            getString(R.string.message_from, LvsConfig.getOrNull()?.instanceName ?: "LVS")
    }

    companion object {
        const val EXTRA_TEXT = "text"
    }
}
