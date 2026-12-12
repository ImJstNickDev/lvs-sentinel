package org.lvs.sentinel

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.app.WallpaperManager
import android.app.admin.DevicePolicyManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Applies the device profile shipped in the system image (`profile.json`, written by Citadel)
 * once Android's setup is complete: settings, display, apps, Home, wallpapers, disabled
 * packages. Every step is idempotent; the whole profile is applied again when its content
 * changes (a new image), and pending steps (e.g. waiting for an app install) are retried.
 */
object Provisioner {
    const val PROFILE = "/product/etc/lvs/profile.json"
    const val APPS_DIR = "/product/etc/lvs/apps"
    /** Profile steps that wait for the end of the setup wizard. */
    private val SETUP_ONLY = setOf("disable_packages")
    /** LVS OS overlay that hides SystemUI's wired-charging ripple (lvs-os overlays/nochargingripple). */
    private const val NO_CHARGING_RIPPLE = "org.lvs.overlay.nochargingripple"
    private const val JOB_PROVISION = 2
    private const val JOB_SETUP_WATCH = 3

    /**
     * Run after [delaySeconds]. During the setup wizard (right after activation) everything but
     * [SETUP_ONLY] is applied, so apps, home and wallpapers are ready when the wizard ends; the
     * rest runs as soon as `user_setup_complete` changes.
     */
    fun schedule(context: Context, delaySeconds: Long = 0) {
        if (!File(PROFILE).isFile) return
        val js = context.getSystemService(JobScheduler::class.java)
        val component = ComponentName(context, ProvisionJob::class.java)
        if (!DeviceOwner.setupComplete(context)) {
            val uri = Settings.Secure.getUriFor("user_setup_complete")
            js.schedule(JobInfo.Builder(JOB_SETUP_WATCH, component)
                .addTriggerContentUri(JobInfo.TriggerContentUri(uri, 0))
                .setTriggerContentUpdateDelay(1000).build())
            if (!DeviceOwner.isOwner(context)) return   // no owner yet: wait for the wizard's end
        }
        js.schedule(JobInfo.Builder(JOB_PROVISION, component)
            .setMinimumLatency(delaySeconds * 1000).setPersisted(true).build())
    }

    private val running = Any()

    /**
     * At boot with a profile not applied yet (a new image): apply it now in the background
     * instead of waiting for the job, which Android may start minutes later. The job is still
     * scheduled; whichever comes second finds nothing left to do.
     */
    fun applyIfNew(context: Context) {
        val hash = profileHash() ?: return
        if (Store(context).profileApplied == hash) return
        val app = context.applicationContext
        Thread({ applyNow(app) }, "lvs-profile").start()
    }

    /** One pass (the job's work): profile, policy, kiosk. Returns true when nothing is left. */
    fun applyNow(context: Context): Boolean = synchronized(running) {
        val done = run(context)
        if (done) Store(context).setInstallWindow(0)
        Policy.apply(context)   // also the first time, when the setup wizard ends
        Kiosk.sync(context, force = true)   // the profile may have set its Home app again
        done
    }

    fun profileHash(): String? = File(PROFILE).takeIf { it.isFile }?.let { sha256(it.readBytes()).hex() }

    /** Returns true when the profile is fully applied (nothing left to retry). */
    fun run(context: Context): Boolean {
        val file = File(PROFILE)
        if (!file.isFile) return true
        val setupComplete = DeviceOwner.setupComplete(context)
        if (!setupComplete && !DeviceOwner.isOwner(context)) return false
        val store = Store(context)
        val bytes = file.readBytes()
        val hash = sha256(bytes).hex()
        if (store.profileApplied == hash) return true
        if (!setupComplete && store.profileEarly == hash) return true   // the rest waits for the end
        // after the wizard, a profile already applied during it needs only the remaining steps
        val lateOnly = setupComplete && store.profileEarly == hash
        val p = JSONObject(String(bytes))
        val license = LvsConfig.getOrNull()?.license ?: ""
        val pending = mutableListOf<String>()
        fun step(name: String, block: () -> Boolean) {
            if (lateOnly && name !in SETUP_ONLY) return
            try {
                if (!block()) pending += name
            } catch (e: Exception) {
                val cause = (e as? java.lang.reflect.InvocationTargetException)?.cause ?: e
                Log.w(TAG, "profile step $name failed", cause)
                pending += "$name: ${cause.message ?: cause.javaClass.simpleName}"
            }
        }
        val cr = context.contentResolver
        step("global") { putAll(p.optJSONObject("global")) { k, v -> Settings.Global.putString(cr, k, v) } }
        step("secure") { putAll(p.optJSONObject("secure")) { k, v -> Settings.Secure.putString(cr, k, v) } }
        step("system") { putAll(p.optJSONObject("system")) { k, v -> Settings.System.putString(cr, k, v) } }
        step("lineage") { putAll(p.optJSONObject("lineage_system")) { k, v -> lineagePut(context, "system", k, v) } }
        step("lineage_secure") { putAll(p.optJSONObject("lineage_secure")) { k, v -> lineagePut(context, "secure", k, v) } }
        if (p.has("density")) step("density") { setDensity(p.getInt("density")) }
        if (p.has("night_mode")) step("night_mode") {
            context.getSystemService(UiModeManager::class.java).nightMode =
                if (p.getBoolean("night_mode")) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            true
        }
        if (p.has("color_mode")) step("color_mode") { setColorMode(context, p.getInt("color_mode")) }
        if (p.optBoolean("gestural_navigation")) step("navigation") {
            overlayExclusive("com.android.internal.systemui.navbar.gestural")
        }
        // the ripple played when a charger is plugged in (and at boot with the cable connected);
        // SystemUI picks up the change when it next starts
        if (p.has("charging_ripple")) step("charging_ripple") {
            overlayEnabled(NO_CHARGING_RIPPLE, !p.getBoolean("charging_ripple"))
        }
        p.optString("time_zone").takeIf { it.isNotEmpty() }?.let { tz ->
            step("time_zone") { context.getSystemService(AlarmManager::class.java).setTimeZone(tz); true }
        }
        p.optString("device_name").takeIf { it.isNotEmpty() }?.let { name ->
            step("device_name") { setDeviceName(context, name.replace("{license}", license)) }
        }
        p.optJSONObject("wallpaper")?.let { w -> step("wallpaper") { setWallpapers(context, w) } }
        step("apps") { installApps(context) }
        p.optString("home").takeIf { it.isNotEmpty() }?.let { home -> step("home") { setHome(context, home) } }
        // disabling packages may stop the setup wizard itself: only once it has finished
        p.optJSONArray("disable_packages")?.let { list ->
            step("disable_packages") {
                if (!setupComplete) return@step false   // pending until the wizard ends
                for (i in 0 until list.length()) disable(context, list.getString(i))
                true
            }
        }
        if (pending.isEmpty()) {
            store.saveProfile(hash, null)
            Log.i(TAG, "profile applied ($hash)")
            return true
        }
        if (!setupComplete && pending.all { it in SETUP_ONLY }) {
            store.saveProfile(null, pending.joinToString("; "), early = hash)
            Log.i(TAG, "profile applied for the setup wizard, $pending at its end")
            return true   // the user_setup_complete watch runs the rest
        }
        store.saveProfile(null, pending.joinToString("; "))
        Log.i(TAG, "profile pending: $pending")
        return false
    }

    private fun putAll(o: JSONObject?, put: (String, String) -> Boolean): Boolean {
        if (o == null) return true
        var ok = true
        for (k in o.keys()) if (!put(k, o.get(k).toString())) ok = false
        return ok
    }

    private fun lineagePut(context: Context, table: String, key: String, value: String): Boolean {
        val values = ContentValues().apply { put("name", key); put("value", value) }
        return context.contentResolver.insert(Uri.parse("content://lineagesettings/$table"), values) != null
    }

    /** Hidden system service interface (allowed by the sysconfig hidden-API entry). */
    @SuppressLint("PrivateApi")
    private fun service(name: String, iface: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, name) as IBinder
        return Class.forName("$iface\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    private fun setDensity(dpi: Int): Boolean {
        val wm = service("window", "android.view.IWindowManager")
        wm.javaClass.getMethod("setForcedDisplayDensityForUser", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(wm, 0 /* default display */, dpi, android.os.Process.myUserHandle().hashCode() /* user id */)
        return true
    }

    @SuppressLint("PrivateApi")   // hidden ColorDisplayManager, see service()
    private fun setColorMode(context: Context, mode: Int): Boolean {
        val cdm = context.getSystemService(Class.forName("android.hardware.display.ColorDisplayManager"))
        cdm.javaClass.getMethod("setColorMode", Int::class.javaPrimitiveType).invoke(cdm, mode)
        return true
    }

    private fun overlayExclusive(pkg: String): Boolean {
        val om = service("overlay", "android.content.om.IOverlayManager")
        om.javaClass.getMethod("setEnabledExclusiveInCategory", String::class.java, Int::class.javaPrimitiveType)
            .invoke(om, pkg, 0)
        val info = om.javaClass.getMethod("getOverlayInfo", String::class.java, Int::class.javaPrimitiveType)
            .invoke(om, pkg, 0) ?: return false
        return info.javaClass.getMethod("isEnabled").invoke(info) as Boolean
    }

    /** Switch a non-static overlay; true once it is in the requested state. */
    private fun overlayEnabled(pkg: String, enable: Boolean): Boolean {
        val om = service("overlay", "android.content.om.IOverlayManager")
        om.javaClass.getMethod("setEnabled", String::class.java, Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType).invoke(om, pkg, enable, 0)
        val info = om.javaClass.getMethod("getOverlayInfo", String::class.java, Int::class.javaPrimitiveType)
            .invoke(om, pkg, 0) ?: return false
        return info.javaClass.getMethod("isEnabled").invoke(info) as Boolean == enable
    }

    fun setDeviceName(context: Context, name: String): Boolean {
        Settings.Global.putString(context.contentResolver, "device_name", name)
        Settings.Secure.putString(context.contentResolver, "bluetooth_name", name)
        val perm = android.Manifest.permission.BLUETOOTH_CONNECT
        if (DeviceOwner.isOwner(context)) {
            context.getSystemService(DevicePolicyManager::class.java).setPermissionGrantState(
                DeviceOwner.admin(context), context.packageName, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        }
        if (context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) return true
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return true
        if (adapter.isEnabled && adapter.name != name) adapter.name = name
        return true
    }

    private fun setWallpapers(context: Context, w: JSONObject): Boolean {
        val wm = WallpaperManager.getInstance(context)
        for ((key, which) in listOf("home" to WallpaperManager.FLAG_SYSTEM, "lock" to WallpaperManager.FLAG_LOCK)) {
            val path = w.optString(key).takeIf { it.isNotEmpty() } ?: continue
            File(path).inputStream().use { wm.setStream(it, null, true, which) }
        }
        return true
    }

    /** Installs the APKs shipped in the image as normal, updatable apps. True when all are installed. */
    private fun installApps(context: Context): Boolean {
        val apks = File(APPS_DIR).listFiles { f -> f.name.endsWith(".apk") }?.sortedBy { it.name } ?: return true
        val pm = context.packageManager
        var done = true
        for (apk in apks) {
            val info = pm.getPackageArchiveInfo(apk.path, 0) ?: continue
            val installed = try {
                pm.getPackageInfo(info.packageName, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
            if (installed != null && installed.longVersionCode >= info.longVersionCode) continue
            done = false
            if (!Store(context).installWindowOpen) {
                Store(context).setInstallWindow(10)
                Policy.apply(context)
            }
            install(context, apk, info.packageName)
        }
        return done
    }

    private fun shipped(context: Context, pkg: String): Boolean =
        File(APPS_DIR).listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
            .any { context.packageManager.getPackageArchiveInfo(it.path, 0)?.packageName == pkg }

    private fun install(context: Context, apk: File, pkg: String) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(pi.intentSender)
        }
        Log.i(TAG, "installing $pkg from ${apk.name}")
    }

    private fun setHome(context: Context, home: String): Boolean {
        val component = ComponentName.unflattenFromString(home) ?: return true
        try {
            context.packageManager.getPackageInfo(component.packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return !shipped(context, component.packageName)   // wait only for an APK the image installs
        }
        if (!DeviceOwner.isOwner(context)) return true
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        context.getSystemService(DevicePolicyManager::class.java)
            .addPersistentPreferredActivity(DeviceOwner.admin(context), filter, component)
        return true
    }

    private fun disable(context: Context, pkg: String) {
        val pm = context.packageManager
        try {
            if (pm.getApplicationEnabledSetting(pkg) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) return
            pm.setApplicationEnabledSetting(pkg, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0)
        } catch (e: IllegalArgumentException) {
            // not on this build
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot disable $pkg: ${e.message}")   // protected package
        }
    }
}

class ProvisionJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val done = Provisioner.applyNow(applicationContext)
            if (!done) Provisioner.schedule(applicationContext, 15)
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        if (status == PackageInstaller.STATUS_SUCCESS) {
            Log.i(TAG, "installed $pkg")
            Provisioner.schedule(context, 2)
        } else {
            Log.w(TAG, "install of $pkg failed: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        }
    }
}
