package org.lvs.sentinel

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Failsafe for Wi-Fi changes from Citadel (add, change, forget), like a firewall's "commit
 * confirmed": before the first change LVS Logs keeps a snapshot of the saved networks; the
 * change is confirmed by a check-in that reaches Citadel at least [SETTLE_MS] after it. With
 * no such check-in within [WINDOW_MS], the snapshot is put back. The commands' results wait
 * until then: Citadel sees them as running, then done, or failed with "rolled back".
 * More changes before the confirmation keep the first snapshot and restart the window.
 */
object NetGuard {
    const val WINDOW_MS = 10 * 60_000L
    private const val SETTLE_MS = 90_000L
    private const val PREFS = "netguard"
    const val ROLLED_BACK = "rolled back: the tablet did not reach Citadel within 10 minutes, the Wi-Fi settings are as before"

    private fun p(context: Context) = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun until(context: Context): Long = p(context).getLong("until", 0)

    private fun ids(context: Context): List<Long> =
        p(context).getString("ids", "").orEmpty().split(",").mapNotNull { it.toLongOrNull() }

    /**
     * Runs a Wi-Fi change under the failsafe. Without a snapshot nothing is changed. Returns the
     * error, or [Commands.DEFERRED] (the result comes with the confirmation or the rollback).
     */
    @Synchronized
    fun guarded(context: Context, id: Long, change: () -> String?): String? {
        try {
            WifiScan.call(context, "wifi_snapshot")
        } catch (e: Exception) {
            return "not changed: no failsafe snapshot (${e.message})"
        }
        val error = try { change() } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
        if (error != null) {
            if (ids(context).isEmpty()) release(context)            // nothing else waiting: drop the snapshot
            return error
        }
        val now = System.currentTimeMillis()
        p(context).edit().putString("ids", (ids(context) + id).joinToString(","))
            .putLong("changed", now).putLong("until", now + WINDOW_MS).commit()
        arm(context, now + WINDOW_MS)
        Log.i(TAG, "wifi change $id under the failsafe until ${now + WINDOW_MS}")
        return Commands.DEFERRED
    }

    /** After a check-in that reached Citadel. True when a change was confirmed now. */
    @Synchronized
    fun confirm(context: Context): Boolean {
        val ids = ids(context)
        if (ids.isEmpty() || System.currentTimeMillis() - p(context).getLong("changed", 0) < SETTLE_MS) return false
        val store = Store(context)
        for (id in ids) store.addCmdResult(id, true, null)
        release(context)
        Log.i(TAG, "wifi changes $ids confirmed: Citadel reachable")
        return true
    }

    /** The window ended without a check-in: back to the snapshot. */
    @Synchronized
    fun expire(context: Context) {
        val ids = ids(context)
        if (ids.isEmpty() || System.currentTimeMillis() < until(context)) return
        val why = try {
            WifiScan.call(context, "wifi_restore"); null
        } catch (e: Exception) {
            Log.e(TAG, "wifi restore failed", e); e.message
        }
        val store = Store(context)
        for (id in ids) store.addCmdResult(id, false, if (why == null) ROLLED_BACK else "$ROLLED_BACK (restore failed: $why)")
        p(context).edit().clear().commit()
        cancel(context)
        Log.w(TAG, "wifi changes $ids rolled back")
        Scheduler.schedule(context, 20)
    }

    /** At boot and after an update: alarms are gone, set again (or restore now if late). */
    fun resume(context: Context) {
        val until = until(context)
        if (until <= 0) return
        if (System.currentTimeMillis() >= until) Thread { expire(context) }.start() else arm(context, until)
    }

    private fun release(context: Context) {
        try {
            WifiScan.call(context, "wifi_commit")
        } catch (e: Exception) {
            Log.w(TAG, "wifi snapshot not dropped: ${e.message}")
        }
        p(context).edit().clear().commit()
        cancel(context)
    }

    private fun intent(context: Context) = PendingIntent.getBroadcast(context, 3,
        Intent(context, NetGuardReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)

    @android.annotation.SuppressLint("MissingPermission")     // USE_EXACT_ALARM, checked below
    private fun arm(context: Context, at: Long) {
        val am = context.getSystemService(AlarmManager::class.java)
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(context))
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(context))
    }

    private fun cancel(context: Context) = context.getSystemService(AlarmManager::class.java).cancel(intent(context))
}

class NetGuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try { NetGuard.expire(context.applicationContext) } finally { pending.finish() }
        }.start()
    }
}
