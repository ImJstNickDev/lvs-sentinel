package org.lvs.sentinel

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Maintenance: the restrictions of [Policy] lifted for a while, started with the technician PIN
 * on the tablet or by Citadel in the signed state. A fixed notification shows it and ends it.
 * Its end is kept across reboots ([refresh] at boot and from an alarm).
 */
object Maintenance {
    const val FOREVER = -1L
    private const val CHANNEL = "maintenance"
    private const val NOTIFICATION = 1
    const val ACTION_END = "org.lvs.sentinel.MAINTENANCE_END"
    const val ACTION_EXPIRE = "org.lvs.sentinel.MAINTENANCE_EXPIRE"

    fun active(context: Context): Boolean {
        val until = Store(context).maintUntil
        return until == FOREVER || until > System.currentTimeMillis()
    }

    /** [minutes] < 0: until ended by hand. [adbWifi]: wireless debugging too (same LVS key, no pairing). */
    fun start(context: Context, minutes: Int, adb: Boolean, source: String, adbWifi: Boolean = false) {
        if (RevocationLock.revoked(context)) {
            Log.w(TAG, "maintenance refused: the license is revoked")
            return
        }
        val until = if (minutes < 0) FOREVER else System.currentTimeMillis() + minutes * 60_000L
        Store(context).saveMaintenance(until, adb)
        Store(context).saveMaintAdbWifi(adbWifi)
        Policy.apply(context)
        if (adb || adbWifi) setAdb(context, true)
        if (adbWifi) AdbWifi.start(context)
        Kiosk.sync(context)
        schedule(context, until)
        notify(context)
        Log.i(TAG, "maintenance started by $source: ${if (minutes < 0) "no limit" else "$minutes min"}, adb=$adb wifi=$adbWifi")
    }

    fun end(context: Context, source: String) {
        val store = Store(context)
        val adb = store.maintAdb || store.maintAdbWifi
        if (store.maintAdbWifi) AdbWifi.stop(context)
        store.saveMaintenance(0, false)
        store.saveMaintAdbWifi(false)
        Policy.apply(context)
        if (adb && !Policy.devBuild) setAdb(context, false)
        alarm(context).cancel(expiry(context))
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        Kiosk.sync(context)
        Log.i(TAG, "maintenance ended by $source")
    }

    /** At boot and when the alarm fires: end an expired session, or restore its notification. */
    fun refresh(context: Context) {
        val until = Store(context).maintUntil
        if (until == 0L) return
        if (!active(context)) end(context, "timeout") else {
            schedule(context, until)
            notify(context)
            if (Store(context).maintAdbWifi) AdbWifi.start(context)
        }
    }

    /**
     * Citadel's request from the signed state. Each request id is acted on once. Returns true when
     * something changed (the caller then checks in again soon, so Citadel sees it).
     */
    fun fromCitadel(context: Context, m: JSONObject?): Boolean {
        val store = Store(context)
        val id = m?.optLong("id") ?: return false
        if (id <= store.maintRemoteId) return false
        store.saveMaintRemoteId(id)
        val minutes = m.optInt("minutes")
        if (minutes == 0) {
            if (store.maintUntil != 0L) end(context, "Citadel")
        } else {
            start(context, minutes, m.optBoolean("adb"), "Citadel", m.optBoolean("adb_wifi"))
        }
        return true
    }

    /** Seconds since the epoch, -1 without limit, 0 when off: for the check-in status. */
    fun statusUntil(context: Context): Long {
        val until = Store(context).maintUntil
        return when {
            until == FOREVER -> -1
            active(context) -> until / 1000
            else -> 0
        }
    }

    private fun setAdb(context: Context, on: Boolean) {
        try {
            val cr = context.contentResolver
            if (on) Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, if (on) 1 else 0)
            if (!on) Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
        } catch (e: Exception) {
            Log.w(TAG, "USB debugging not switched ${if (on) "on" else "off"}", e)
        }
    }

    private fun alarm(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun expiry(context: Context): PendingIntent = PendingIntent.getBroadcast(context, 1,
        Intent(context, MaintenanceReceiver::class.java).setAction(ACTION_EXPIRE), PendingIntent.FLAG_IMMUTABLE)

    private fun schedule(context: Context, until: Long) {
        if (until == FOREVER) alarm(context).cancel(expiry(context))
        else alarm(context).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, until, expiry(context))
    }

    private fun notify(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.maintenance),
            NotificationManager.IMPORTANCE_LOW))
        grantNotifications(context)
        val until = Store(context).maintUntil
        val text = if (until == FOREVER) context.getString(R.string.maint_forever)
        else context.getString(R.string.maint_until, DateFormat.getTimeFormat(context).format(until))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(context, 2,
            Intent(context, MaintenanceReceiver::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_maintenance)
            .setContentTitle(context.getString(R.string.maint_active))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.maint_end), stop).build())
            .build()
        nm.notify(NOTIFICATION, n)
    }

    /** POST_NOTIFICATIONS is a runtime permission; the device owner grants it to itself. */
    private fun grantNotifications(context: Context) {
        try {
            context.getSystemService(DevicePolicyManager::class.java).setPermissionGrantState(
                DeviceOwner.admin(context), context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        } catch (e: Exception) {
            Log.w(TAG, "notification permission not granted", e)
        }
    }
}

/**
 * Wireless debugging during maintenance. adbd trusts the LVS key in /adb_keys over TLS too, so
 * the PC connects without pairing: `adb connect <ip>:<port>`. The port is random; Sentinel finds
 * it with mDNS (adbd announces _adb-tls-connect._tcp), shows it and reports it to Citadel.
 */
object AdbWifi {
    private const val SETTING = "adb_wifi_enabled"
    @Volatile var address: String? = null
        private set
    /** Called on the main thread when the address is found (the open Sentinel screen). */
    @Volatile var onFound: (() -> Unit)? = null

    /** Looks for the port again if this process does not know it (Sentinel was restarted). */
    fun ensure(context: Context) {
        if (address == null && current == null && Maintenance.active(context) && Store(context).maintAdbWifi) discover(context)
    }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    fun start(context: Context, attempt: Int = 0) {
        val cr = context.contentResolver
        try {
            Settings.Global.putInt(cr, SETTING, 1)
        } catch (e: Exception) {
            Log.w(TAG, "wireless debugging not switched on", e)
            return
        }
        // the system may switch it off again right after the first try: check and retry
        handler.postDelayed({
            if (!Maintenance.active(context) || !Store(context).maintAdbWifi) return@postDelayed
            if (Settings.Global.getInt(cr, SETTING, 0) != 1 && attempt < 3) start(context, attempt + 1)
            else discover(context)
        }, 4000)
    }

    fun stop(context: Context) {
        address = null
        try {
            Settings.Global.putInt(context.contentResolver, SETTING, 0)
        } catch (e: Exception) {
            Log.w(TAG, "wireless debugging not switched off", e)
        }
    }

    @Suppress("DEPRECATION")      // resolveService: enough for one local service
    private fun discover(context: Context) {
        val nsd = context.getSystemService(android.net.nsd.NsdManager::class.java)
        val ip = wifiIp(context) ?: return
        val listener = object : android.net.nsd.NsdManager.DiscoveryListener {
            override fun onServiceFound(info: android.net.nsd.NsdServiceInfo) {
                nsd.resolveService(info, object : android.net.nsd.NsdManager.ResolveListener {
                    override fun onServiceResolved(r: android.net.nsd.NsdServiceInfo) {
                        if (r.host?.hostAddress != ip) return
                        address = "$ip:${r.port}"
                        Log.i(TAG, "wireless debugging at $address")
                        handler.post { onFound?.invoke() }
                        stopDiscovery(nsd)
                        Scheduler.schedule(context, 3)          // tell Citadel
                    }
                    override fun onResolveFailed(i: android.net.nsd.NsdServiceInfo, code: Int) = Unit
                })
            }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceLost(info: android.net.nsd.NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        }
        current = listener
        nsd.discoverServices("_adb-tls-connect._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD, listener)
        handler.postDelayed({ stopDiscovery(nsd) }, 20_000)
    }

    private var current: android.net.nsd.NsdManager.DiscoveryListener? = null

    private fun stopDiscovery(nsd: android.net.nsd.NsdManager) {
        val l = current ?: return
        current = null
        try {
            nsd.stopServiceDiscovery(l)
        } catch (e: IllegalArgumentException) {
            // already stopped
        }
    }

    /** The tablet's IPv4 address on Wi-Fi, or null. */
    fun wifiIp(context: Context): String? {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
            cm.getLinkProperties(n)?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }
                ?.let { return it.address.hostAddress }
        }
        return null
    }
}

/** The technician PIN: Citadel sends only a salted PBKDF2 hash, kept in [Store]. */
object Pin {
    sealed class Check {
        data object Ok : Check()
        data object Wrong : Check()
        data object NotSet : Check()
        data class Wait(val seconds: Long) : Check()
    }

    private const val FREE_TRIES = 5

    fun save(store: Store, pin: JSONObject?) {
        if (pin == null) store.savePin(null, null, 0)
        else store.savePin(pin.getString("salt"), pin.getString("hash"), pin.getInt("iter"))
    }

    /** Slow (PBKDF2): call off the main thread. After 5 wrong tries the wait doubles, from 30 s up to 1 h. */
    fun check(context: Context, pin: String): Check {
        val store = Store(context)
        val salt = store.pinSalt ?: return Check.NotSet
        val hash = store.pinHash ?: return Check.NotSet
        val wait = (store.pinLockedUntil - System.currentTimeMillis()) / 1000
        if (wait > 0) return Check.Wait(wait + 1)
        val spec = PBEKeySpec(pin.toCharArray(), B64.dec(salt), store.pinIter, 256)
        val digest = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        if (MessageDigest.isEqual(digest, B64.dec(hash))) {
            store.savePinFailures(0, 0)
            return Check.Ok
        }
        val failures = store.pinFailures + 1
        val lock = if (failures < FREE_TRIES) 0L
        else minOf(3600L, 30L shl minOf(failures - FREE_TRIES, 7))
        store.savePinFailures(failures, if (lock > 0) System.currentTimeMillis() + lock * 1000 else 0)
        return if (lock > 0) Check.Wait(lock) else Check.Wrong
    }
}

class MaintenanceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Maintenance.ACTION_END -> Maintenance.end(context, "notification")
            Maintenance.ACTION_EXPIRE -> Maintenance.refresh(context)
        }
    }
}
