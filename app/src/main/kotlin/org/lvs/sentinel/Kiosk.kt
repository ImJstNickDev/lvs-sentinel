package org.lvs.sentinel

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The kiosk (design §6–7): WebView Kiosk showing one web page, set by Citadel.
 *
 * - off: nothing changes;
 * - shortcut: WebView Kiosk is configured, opened from the app drawer or the "LVS Kiosk" tile;
 * - fixed: WebView Kiosk is the Home app and runs in lock task (no status bar, Home or
 *   recents). Holding Volume up + Volume down for 3 s ([KioskKeys]) opens the PIN prompt:
 *   maintenance suspends the kiosk until it ends.
 *
 * Sentinel is the only authority: WebView Kiosk's own unlock and settings are behind a random
 * password nobody knows ([Store.kioskSecret]), and if it leaves lock task anyway Sentinel
 * starts it again ([onLockTaskExiting]). The revocation lock takes precedence over the kiosk.
 */
object Kiosk {
    const val PACKAGE = "uk.nktnet.webviewkiosk"
    val MAIN = ComponentName(PACKAGE, "$PACKAGE.MainActivity")
    private val HOME = ComponentName(PACKAGE, "$PACKAGE.HomeActivity")
    const val OFF = "off"
    const val SHORTCUT = "shortcut"
    const val FIXED = "fixed"
    private const val TILE_KIOSK = "custom(org.lvs.sentinel/.KioskTile)"
    private const val TILE_LVS = "custom(org.lvs.sentinel/.LvsTile)"

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** The fixed kiosk is running now (not suspended by maintenance or by the revocation lock). */
    fun engaged(context: Context): Boolean = Store(context).kioskMode == FIXED &&
        !RevocationLock.revoked(context) && !Maintenance.active(context) &&
        DeviceOwner.isOwner(context) && DeviceOwner.setupComplete(context) && installed(context)

    /** For the check-in status: off, shortcut, fixed or suspended. */
    fun status(context: Context): String {
        val mode = Store(context).kioskMode
        return if (mode == FIXED && !engaged(context)) "suspended" else mode
    }

    /**
     * Citadel's kiosk from the signed state. Returns true when something changed (the caller
     * then checks in again soon, so Citadel sees it).
     */
    fun fromCitadel(context: Context, k: JSONObject?): Boolean {
        val store = Store(context)
        val mode = k?.optString("mode")?.takeIf { it in setOf(OFF, SHORTCUT, FIXED) } ?: OFF
        val url = k?.optString("url").orEmpty()
        val restart = k?.optLong("restart") ?: 0
        val changed = mode != store.kioskMode || url != store.kioskUrl
        if (changed) {
            store.saveKiosk(mode, url)
            Log.i(TAG, "kiosk: $mode ${url.ifEmpty { "(no page)" }}")
        }
        sync(context, force = changed)
        if (restart > store.kioskRestart) {
            store.saveKioskRestart(restart)
            if (engaged(context)) launch(context, fresh = true)
            Log.i(TAG, "kiosk restart $restart")
            return true
        }
        return changed
    }

    /**
     * Brings WebView Kiosk, the Home app, lock task and the exit keys in line with the stored
     * mode, maintenance and license state. Safe to call often.
     */
    @Synchronized
    fun sync(context: Context, force: Boolean = false) {
        if (!DeviceOwner.isOwner(context) || !DeviceOwner.setupComplete(context)) return
        if (RevocationLock.revoked(context)) return          // RevocationLock owns Home and lock task
        val store = Store(context)
        val engaged = engaged(context)
        configure(context, engaged, force)
        keys(context, store.kioskMode == FIXED)
        tile(context, TILE_KIOSK, store.kioskMode != OFF)
        tile(context, TILE_LVS, true)
        if (engaged && !store.kioskEngaged) engage(context)
        else if (!engaged && store.kioskEngaged) release(context)
        else if (engaged) lockTask(context)
        if (installed(context)) homeEnabled(context, engaged)
    }

    /**
     * WebView Kiosk's Home screen is enabled only while the fixed kiosk is engaged. On this
     * Android the device policy engine adds a Home entry at every change and clearing does not
     * remove the old ones, so the system could pick a stale WebView Kiosk entry; a disabled
     * activity is skipped. (The revocation lock does the same with its own screen.)
     */
    private fun homeEnabled(context: Context, on: Boolean) {
        component(context, HOME, on)
        RevocationLock.profileHome()?.let { component(context, it, !on) }   // and the other way round
    }

    /** Enables or disables one Home screen (see [homeEnabled]). */
    fun component(context: Context, c: ComponentName, on: Boolean) {
        val pm = context.packageManager
        val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        try {
            if (pm.getComponentEnabledSetting(c) == want) return
            pm.setComponentEnabledSetting(c, want, PackageManager.DONT_KILL_APP)
            Log.i(TAG, "Home screen ${c.flattenToShortString()} ${if (on) "enabled" else "disabled"}")
        } catch (e: Exception) {
            Log.w(TAG, "Home screen ${c.flattenToShortString()} not switched", e)
        }
    }

    private fun engage(context: Context) {
        Log.i(TAG, "fixed kiosk: locking WebView Kiosk")
        Store(context).saveKioskEngaged(true)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        homeEnabled(context, true)
        RevocationLock.profileHome()?.let { dpm.clearPackagePersistentPreferredActivities(admin, it.packageName) }
        dpm.addPersistentPreferredActivity(admin, homeFilter(), HOME)
        lockTask(context)
        launch(context, fresh = true)
    }

    private fun release(context: Context) {
        Log.i(TAG, "fixed kiosk suspended or off: releasing WebView Kiosk")
        Store(context).saveKioskEngaged(false)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        dpm.clearPackagePersistentPreferredActivities(admin, PACKAGE)
        homeEnabled(context, false)
        dpm.setLockTaskPackages(admin, emptyArray())            // ends WebView Kiosk's lock task
        restoreHome(context, open = true)
    }

    /** Called by RevocationLock when it takes over Home and lock task. */
    fun yield(context: Context) {
        val store = Store(context)
        if (installed(context)) component(context, HOME, false)
        if (!store.kioskEngaged) return
        store.saveKioskEngaged(false)
        context.getSystemService(DevicePolicyManager::class.java)
            .clearPackagePersistentPreferredActivities(DeviceOwner.admin(context), PACKAGE)
    }

    /** The profile's Home app (after the kiosk or the revocation lock). */
    fun restoreHome(context: Context, open: Boolean) {
        val home = RevocationLock.profileHome() ?: return
        try {
            context.getSystemService(DevicePolicyManager::class.java)
                .addPersistentPreferredActivity(DeviceOwner.admin(context), homeFilter(), home)
            if (open) context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "home not restored", e)
        }
    }

    /** Same features as the revocation lock: power menu and keyguard only. */
    private fun lockTask(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        dpm.setLockTaskPackages(admin, arrayOf(context.packageName, PACKAGE))
        dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD)
    }

    /** Opens WebView Kiosk; while engaged, in lock task. [fresh]: a new task at the home page. */
    fun launch(context: Context, fresh: Boolean) {
        try {
            var flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (fresh) flags = flags or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val intent = Intent(Intent.ACTION_MAIN).setComponent(MAIN).addFlags(flags)
            if (engaged(context)) {
                context.startActivity(intent, ActivityOptions.makeBasic().setLockTaskEnabled(true).toBundle())
            } else context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "kiosk not started", e)
        }
    }

    /**
     * WebView Kiosk's managed configuration (android.content.APP_RESTRICTIONS): only what
     * Sentinel must own (the page, the lock, the way out). In maintenance its settings open
     * without a password, so the technician can change the rest there; outside maintenance
     * they stay closed also with the kiosk off. Set again only when it changes (WebView Kiosk
     * reacts to every change).
     */
    private fun configure(context: Context, engaged: Boolean, force: Boolean) {
        val store = Store(context)
        if (!installed(context)) return
        val open = Maintenance.active(context)
        val signature = "${store.kioskMode}|${store.kioskUrl}|$engaged|$open"
        if (!force && signature == store.kioskConfigured) return
        val b = Bundle().apply {
            if (store.kioskUrl.isNotEmpty()) putString("web_content.home_url", store.kioskUrl)
            putBoolean("web_lifecycle.lock_on_launch", engaged)
            putString("device.custom_auth_password", secret(store))
            putString("device.unlock_auth_requirement", if (open) "OFF" else "REQUIRE")
            putString("device.settings_auth_requirement", if (open) "OFF" else "REQUIRE")
            putStringArray("web_browsing.kiosk_control_panel_actions", arrayOf("BACK", "FORWARD", "REFRESH", "HOME"))
        }
        try {
            context.getSystemService(DevicePolicyManager::class.java)
                .setApplicationRestrictions(DeviceOwner.admin(context), PACKAGE, b)
            store.saveKioskConfigured(signature)
            Log.i(TAG, "kiosk configuration: ${if (engaged) "locked" else "unlocked"}, settings ${if (open) "open" else "closed"}")
        } catch (e: Exception) {
            Log.w(TAG, "kiosk configuration not set", e)
        }
    }

    /** At boot the Home app alone is not enough: open the kiosk, already in lock task. */
    fun atBoot(context: Context) {
        if (engaged(context)) launch(context, fresh = true)
    }

    private fun secret(store: Store): String = store.kioskSecret ?: ByteArray(24).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING) }
        .also { store.saveKioskSecret(it) }

    /** [KioskKeys] is on only while the mode is fixed (Sentinel holds WRITE_SECURE_SETTINGS). */
    private fun keys(context: Context, on: Boolean) {
        val cr = context.contentResolver
        val me = ComponentName(context, KioskKeys::class.java).flattenToString()
        val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.split(':')?.filter { it.isNotEmpty() }.orEmpty()
        val want = if (on) (list - me) + me else list - me
        val enabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        if (want == list && enabled == want.isNotEmpty()) return
        try {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, want.joinToString(":"))
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, if (want.isEmpty()) 0 else 1)
        } catch (e: Exception) {
            Log.w(TAG, "kiosk keys not switched ${if (on) "on" else "off"}", e)
        }
    }

    /** Adds or removes one of Sentinel's quick settings tiles in SystemUI's tile list. */
    private fun tile(context: Context, spec: String, on: Boolean) {
        val cr = context.contentResolver
        val tiles = Settings.Secure.getString(cr, "sysui_qs_tiles") ?: return
        val list = tiles.split(',').filter { it.isNotEmpty() }
        val want = when {
            on && spec in list -> list
            on -> list + spec
            else -> list - spec
        }
        if (want == list) return
        try {
            Settings.Secure.putString(cr, "sysui_qs_tiles", want.joinToString(","))
        } catch (e: Exception) {
            Log.w(TAG, "kiosk tile not changed", e)
        }
    }

    private fun homeFilter() = IntentFilter(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    /** From [AdminReceiver]: WebView Kiosk left lock task (its own unlock): start it again. */
    fun onLockTaskExiting(context: Context) {
        if (!engaged(context)) return
        Handler(Looper.getMainLooper()).postDelayed({
            if (engaged(context)) {
                Log.w(TAG, "kiosk left lock task: starting it again")
                lockTask(context)
                launch(context, fresh = false)
            }
        }, 1500)
    }
}

/**
 * The way out of the fixed kiosk: Volume up + Volume down held for 3 s opens Sentinel's PIN
 * prompt. The keys still change the volume. Enabled only while the kiosk mode is fixed.
 */
class KioskKeys : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val down = mutableSetOf<Int>()
    private val open = Runnable {
        if (!Kiosk.engaged(this)) return@Runnable
        Log.i(TAG, "kiosk exit keys: asking for the PIN")
        try {
            startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ASK_PIN, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        } catch (e: Exception) {
            Log.w(TAG, "PIN prompt not opened", e)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                down += code
                if (down.size == 2) handler.postDelayed(open, HOLD_MS)
            }
            KeyEvent.ACTION_UP -> {
                down -= code
                handler.removeCallbacks(open)
            }
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object {
        private const val HOLD_MS = 3000L
    }
}

/** "LVS Kiosk" quick settings tile: opens the kiosk (shortcut mode). */
class KioskTile : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = if (Store(this@KioskTile).kioskMode == Kiosk.OFF) Tile.STATE_UNAVAILABLE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        val intent = Intent(Intent.ACTION_MAIN).setComponent(Kiosk.MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
    }
}

/** "LVS" quick settings tile: the device ID and the IP address; opens Sentinel. */
class LvsTile : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            label = "LVS " + (LvsConfig.getOrNull()?.license ?: "")
            subtitle = AdbWifi.wifiIp(this@LvsTile) ?: getString(R.string.tile_no_network)
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
    }
}
