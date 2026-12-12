package org.lvs.sentinel

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject

/** The short status sent with every check-in. Cheap to collect: no polling, no listeners. */
object DeviceStatus {
    fun collect(context: Context, store: Store): JSONObject {
        val battery = context.getSystemService(BatteryManager::class.java)
        val stat = StatFs(Environment.getDataDirectory().path)
        return JSONObject()
            .put("battery", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", battery.isCharging)
            .put("uptime", SystemClock.elapsedRealtime() / 1000)
            .put("storage_free", stat.availableBytes)
            .put("storage_total", stat.totalBytes)
            .put("network", network(context))
            .put("sentinel", BuildConfig.VERSION_NAME)
            .put("sentinel_code", BuildConfig.VERSION_CODE)
            .put("build", Build.DISPLAY)
            .apply { LvsConfig.getOrNull()?.imageBuild?.let { put("image_build", it) } }
            .put("android", Build.VERSION.RELEASE)
            .put("device_owner", DeviceOwner.isOwner(context))
            .put("setup_complete", DeviceOwner.setupComplete(context))
            .put("state_seq", store.stateSeq)
            .put("maintenance_until", Maintenance.statusUntil(context))
            .put("maintenance_id", store.maintRemoteId)
            .put("pin_set", store.pinHash != null)
            .put("kiosk", Kiosk.status(context))
            .put("kiosk_restart", store.kioskRestart)
            .put("cmd_last", store.cmdLastId)            // Citadel renumbers commands it has below this
            .put("adb_wifi", if (Maintenance.active(context) && store.maintAdbWifi) AdbWifi.address ?: "" else "")
            .put("ip", AdbWifi.wifiIp(context) ?: "")
            .also { privateDns(context, it) }
            .also { screen(context, it) }
    }

    /** Brightness and volume in percent, screen timeout in seconds: what Citadel's sliders show. */
    private fun screen(context: Context, out: JSONObject) {
        val cr = context.contentResolver
        try {
            out.put("brightness", (Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) * 100 + 127) / 255)
            out.put("brightness_auto", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == 1)
            out.put("screen_timeout", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT) / 1000)
        } catch (e: Settings.SettingNotFoundException) {
            // not set yet: Citadel shows its default
        }
        out.put("timezone", java.util.TimeZone.getDefault().id)
        Settings.Global.getString(cr, Settings.Global.DEVICE_NAME)?.let { out.put("device_name", it) }
        val am = context.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max > 0) out.put("volume", (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 + max / 2) / max)
    }

    fun info(): JSONObject = JSONObject()
        .put("serial", serial())
        .put("model", Build.MODEL)
        .put("manufacturer", Build.MANUFACTURER)
        .put("build", Build.DISPLAY)
        .put("android", Build.VERSION.RELEASE)
        .put("sentinel", BuildConfig.VERSION_NAME)
        .put("sentinel_code", BuildConfig.VERSION_CODE)

    private fun serial(): String = try {
        Build.getSerial()
    } catch (e: SecurityException) {
        Build.UNKNOWN
    }

    /** Android's Private DNS, shown read-only on Citadel: mode (off, opportunistic, hostname),
     *  the host in strict mode, and whether DNS over TLS is in use on the current network. */
    private fun privateDns(context: Context, o: org.json.JSONObject) {
        val mode = try {
            android.provider.Settings.Global.getString(context.contentResolver, "private_dns_mode")
        } catch (e: SecurityException) {
            null
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork)
        val host = lp?.privateDnsServerName
            ?: android.provider.Settings.Global.getString(context.contentResolver, "private_dns_specifier").takeIf { mode == "hostname" }
        o.put("private_dns", mode ?: if (host != null) "hostname" else "opportunistic")   // Android's default
        o.put("private_dns_host", host ?: "")
        o.put("private_dns_active", lp?.isPrivateDnsActive == true)
    }

    fun network(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> "usb"
            else -> "other"
        }
    }
}
