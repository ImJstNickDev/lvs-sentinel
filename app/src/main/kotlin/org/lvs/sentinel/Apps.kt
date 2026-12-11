package org.lvs.sentinel

import android.app.ActivityManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Apps from Citadel (M6): the inventory sent with the check-in when it changes, and the app
 * commands. Installing and uninstalling are blocked by the user restrictions, so the install
 * window of [Policy] is opened for the time of the operation.
 */
object Apps {
    private const val RESULT_ACTION = "org.lvs.sentinel.APP_RESULT"
    private const val MAX_APK = 300L * 1024 * 1024

    // --- inventory ---------------------------------------------------------------------------

    /** Apps with a launcher entry (also system ones), every app not part of the image, and Sentinel. */
    fun inventory(context: Context): JSONArray {
        val pm = context.packageManager
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        val owner = DeviceOwner.isOwner(context)
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS.toLong() or
            PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS.toLong()
        val launcher = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(flags)
        ).map { it.activityInfo.packageName }.toSet()
        val out = JSONArray()
        for (p in pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags)).sortedBy { it.packageName }) {
            val ai = p.applicationInfo ?: continue
            val system = ai.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (system && p.packageName !in launcher && p.packageName != context.packageName) continue
            out.put(JSONObject()
                .put("p", p.packageName).put("v", p.longVersionCode).put("n", p.versionName ?: "")
                .put("l", pm.getApplicationLabel(ai).toString().take(80))
                .put("e", ai.enabled).put("s", system)
                .put("b", owner && dpm.isUninstallBlocked(admin, p.packageName)))
        }
        return out
    }

    /** The inventory and its hash when Citadel does not have it yet, otherwise null. */
    fun changed(context: Context, store: Store): Pair<JSONArray, String>? {
        val list = try {
            inventory(context)
        } catch (e: Exception) {
            Log.w(TAG, "app inventory", e)
            return null
        }
        val hash = sha256(list.toString().toByteArray()).hex()
        return if (hash == store.appsHash) null else list to hash
    }

    // --- commands ----------------------------------------------------------------------------

    /** Null when done, otherwise the error. */
    fun execute(context: Context, id: Long, type: String, a: JSONObject): String? {
        val pkg = a.getString("package")
        val self = pkg == context.packageName
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        val pm = context.packageManager
        if (type != "app_install" && !installed(context, pkg)) return "not installed"
        return when (type) {
            "app_install" -> install(context, id, a)
            "app_uninstall" -> if (self) "Sentinel cannot be uninstalled" else uninstall(context, pkg)
            "app_enable", "app_disable" -> {
                if (self) return "Sentinel cannot be disabled"
                pm.setApplicationEnabledSetting(pkg,
                    if (type == "app_enable") PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0)
                null
            }
            "app_open" -> {
                val intent = pm.getLaunchIntentForPackage(pkg) ?: return "no screen to open"
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                null
            }
            "app_stop" -> {
                if (self) return "Sentinel cannot be closed"
                // hidden API (Sentinel is allowed in sysconfig); FORCE_STOP_PACKAGES is privileged
                ActivityManager::class.java.getMethod("forceStopPackage", String::class.java)
                    .invoke(context.getSystemService(ActivityManager::class.java), pkg)
                null
            }
            "app_permission" -> {
                val state = when (a.getString("state")) {
                    "grant" -> DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    "deny" -> DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
                    else -> DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
                }
                // a device owner set up with setDeviceOwner may not grant sensor permissions
                if (dpm.setPermissionGrantState(admin, pkg, a.getString("permission"), state)) null
                else "not accepted: not a runtime permission of this app, or a sensor permission (location, camera, microphone)"
            }
            "app_block_uninstall", "app_allow_uninstall" -> {
                dpm.setUninstallBlocked(admin, pkg, type == "app_block_uninstall")
                null
            }
            else -> "unknown command"
        }
    }

    private fun installed(context: Context, pkg: String) = try {
        context.packageManager.getPackageInfo(pkg,
            PackageManager.PackageInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong()))
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Downloads the APK from this tablet's Citadel (the URL carries a token for this license),
     * checks size and SHA-256 while writing it into the install session, and installs it.
     * Updating Sentinel itself ends this process: its result is given after the restart
     * ([selfUpdateResult]).
     */
    private fun install(context: Context, id: Long, a: JSONObject): String? {
        val pkg = a.getString("package")
        val size = a.getLong("size")
        val code = a.getLong("version_code")
        if (size <= 0 || size > MAX_APK) return "bad size"
        val store = Store(context)
        val config = LvsConfig.getOrNull() ?: return "not configured"
        // the restriction already refuses to create the session
        return withInstallWindow(context) { installNow(context, id, a, pkg, size, code, store, config) }
    }

    private fun installNow(context: Context, id: Long, a: JSONObject, pkg: String, size: Long, code: Long,
                           store: Store, config: LvsConfig): String? {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(size)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                download(Sentinel.url(store, config).trimEnd('/') + a.getString("url"), size, a.getString("sha256"), session)
                    ?.let { return it }
                if (pkg == context.packageName) store.saveSelfUpdate(id, code)
                committed = true
                val error = await(context) { sender -> session.commit(sender) }
                if (pkg == context.packageName) store.saveSelfUpdate(0, 0)     // still running: it failed
                if (error == null) Log.i(TAG, "installed $pkg ${a.optString("version_name")} ($code)")
                return error
            }
        } finally {
            if (!committed) installer.abandonSession(sessionId)
        }
    }

    /** Streams the APK into the session. Null when size and SHA-256 match, otherwise the error. */
    private fun download(url: String, size: Long, sha256: String, session: PackageInstaller.Session): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "LVS-Sentinel/${BuildConfig.VERSION_NAME}")
            if (conn.responseCode != 200) return "download: HTTP ${conn.responseCode}"
            session.openWrite("base.apk", 0, size).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > size) return "download larger than expected"
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
                session.fsync(out)
            }
        } finally {
            conn.disconnect()
        }
        if (total != size) return "download incomplete"
        if (digest.digest().hex() != sha256) return "SHA-256 does not match"
        return null
    }

    private fun uninstall(context: Context, pkg: String): String? = withInstallWindow(context) {
        await(context) { sender -> context.packageManager.packageInstaller.uninstall(pkg, sender) }
    }

    /** After a restart: the result of a Sentinel update, if one was running. */
    fun selfUpdateResult(context: Context) {
        val store = Store(context)
        val id = store.selfUpdateId
        if (id <= 0) return
        val ok = BuildConfig.VERSION_CODE.toLong() >= store.selfUpdateCode
        store.addCmdResult(id, ok, if (ok) null else "Sentinel not updated")
        store.saveSelfUpdate(0, 0)
        Log.i(TAG, "command $id app_install (Sentinel ${BuildConfig.VERSION_NAME}): ${if (ok) "ok" else "failed"}")
    }

    /** Lifts the install and uninstall restrictions for the time of [block]. */
    private fun <T> withInstallWindow(context: Context, block: () -> T): T {
        val store = Store(context)
        val wasOpen = store.installWindowOpen
        if (!wasOpen) {
            store.setInstallWindow(10)
            Policy.apply(context)
        }
        try {
            return block()
        } finally {
            if (!wasOpen) {
                store.setInstallWindow(0)
                Policy.apply(context)
            }
        }
    }

    /** Runs a PackageInstaller operation and waits for its result. Null when it succeeded. */
    private fun await(context: Context, start: (IntentSender) -> Unit): String? {
        val results = LinkedBlockingQueue<Intent>()
        val thread = HandlerThread("lvs-app-result").apply { start() }
        val action = "$RESULT_ACTION.${System.nanoTime()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                results.put(intent)
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), null, Handler(thread.looper), Context.RECEIVER_NOT_EXPORTED)
        try {
            val pi = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            start(pi.intentSender)
            val r = results.poll(3, TimeUnit.MINUTES) ?: return "no answer from the installer"
            return when (val status = r.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> null
                PackageInstaller.STATUS_PENDING_USER_ACTION -> "the installer asked for confirmation"
                else -> "status $status: ${r.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "failed"}"
            }
        } finally {
            context.unregisterReceiver(receiver)
            thread.quitSafely()
        }
    }
}
