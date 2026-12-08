package org.lvs.sentinel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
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
            .put("android", Build.VERSION.RELEASE)
            .put("device_owner", DeviceOwner.isOwner(context))
            .put("setup_complete", DeviceOwner.setupComplete(context))
            .put("state_seq", store.stateSeq)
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

    private fun network(context: Context): String {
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
