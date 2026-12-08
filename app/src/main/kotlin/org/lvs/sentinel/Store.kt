package org.lvs.sentinel

import android.content.Context
import android.content.SharedPreferences

/**
 * Sentinel's state, in device-protected storage so that it is readable before the user
 * unlocks the tablet (the revocation lock re-arms at LOCKED_BOOT_COMPLETED).
 */
class Store(context: Context) {
    private val p: SharedPreferences = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("sentinel", Context.MODE_PRIVATE)

    val activated get() = p.getBoolean("activated", false)
    val keyAlias get() = p.getString("key_alias", null)
    val seq get() = p.getLong("seq", 0)
    val state get() = p.getString("state", null)
    val stateSeq get() = p.getLong("state_seq", 0)
    val interval get() = p.getInt("interval", DEFAULT_INTERVAL)
    val lastOk get() = p.getLong("last_ok", 0)
    val lastAttempt get() = p.getLong("last_attempt", 0)
    val lastError get() = p.getString("last_error", null)
    val failures get() = p.getInt("failures", 0)
    val urlOverride get() = p.getString("url_override", null)

    /** Reserve the next request counter; written synchronously before the request leaves. */
    fun nextSeq(): Long {
        val next = seq + 1
        p.edit().putLong("seq", next).commit()
        return next
    }

    fun resyncSeq(last: Long) {
        p.edit().putLong("seq", maxOf(seq, last)).commit()
    }

    fun saveActivation(alias: String, state: String, stateSeq: Long, interval: Int, unlockSecret: String) {
        p.edit()
            .putBoolean("activated", true).putString("key_alias", alias).putLong("seq", 1)
            .putString("state", state).putLong("state_seq", stateSeq).putInt("interval", interval)
            .putString("unlock_secret", unlockSecret)
            .putLong("last_ok", System.currentTimeMillis()).putLong("last_attempt", System.currentTimeMillis())
            .remove("last_error").putInt("failures", 0)
            .commit()
    }

    fun saveState(state: String, stateSeq: Long, interval: Int) {
        val now = System.currentTimeMillis()
        p.edit().putString("state", state).putLong("state_seq", stateSeq).putInt("interval", interval)
            .putLong("last_ok", now).putLong("last_attempt", now).remove("last_error").putInt("failures", 0)
            .commit()
    }

    fun saveFailure(error: String) {
        p.edit().putLong("last_attempt", System.currentTimeMillis()).putString("last_error", error)
            .putInt("failures", failures + 1).commit()
    }

    companion object {
        const val DEFAULT_INTERVAL = 300
    }
}
