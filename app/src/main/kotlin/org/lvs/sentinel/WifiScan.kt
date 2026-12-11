package org.lvs.sentinel

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

/**
 * Wi-Fi through LVS Logs (system user): Sentinel would need the location switch and background
 * location, which a device owner may not grant itself here ("admin can grant sensors
 * permissions: false"), and only the system user reads saved networks with their keys and
 * changes their IP settings. Commands: wifi_scan, wifi_update, wifi_remove (see [NetGuard]).
 */
object WifiScan {
    /**
     * A call to LVS Logs through an unstable reference: with a stable one (ContentResolver.call)
     * Android kills Sentinel whenever LVS Logs is updated or stopped. Null: not installed.
     */
    fun logs(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? {
        val client = context.contentResolver.acquireUnstableContentProviderClient(Uri.parse("content://org.lvs.logs"))
            ?: return null
        return client.use { it.call(method, arg, extras) }
    }

    /** One LVS Logs call: its output, or an exception with the reason. */
    fun call(context: Context, method: String, arg: String? = null): String {
        val r = try {
            logs(context, method, arg, null)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("LVS Logs 1.2 or later is needed")      // missing, or an older version
        } ?: throw IllegalStateException("LVS Logs is not installed")
        r.getString("error")?.let { throw IllegalStateException(it) }
        return r.getString("output") ?: throw IllegalStateException("no answer from LVS Logs")
    }

    /** Networks in range and saved ones; with the failsafe deadline, when one is running. */
    fun scan(context: Context, out: JSONObject): String? {
        val data = JSONObject(call(context, "wifi_scan"))
        NetGuard.until(context).takeIf { it > 0 }?.let { data.put("guard", JSONObject().put("until", it / 1000)) }
        out.put("output", data.toString())
        return null
    }
}
