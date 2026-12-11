package org.lvs.sentinel

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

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
    val profileApplied get() = p.getString("profile_applied", null)
    val profilePending get() = p.getString("profile_pending", null)
    /** Profile hash applied during the setup wizard, except the steps that wait for its end. */
    val profileEarly get() = p.getString("profile_early", null)
    /** Maintenance end (ms since the epoch), [Maintenance.FOREVER], or 0 when off. */
    val maintUntil get() = p.getLong("maint_until", 0)
    val maintAdb get() = p.getBoolean("maint_adb", false)
    /** Last maintenance request from Citadel already acted on. */
    val maintRemoteId get() = p.getLong("maint_remote_id", 0)
    val pinSalt get() = p.getString("pin_salt", null)
    val pinHash get() = p.getString("pin_hash", null)
    val pinIter get() = p.getInt("pin_iter", 0)
    val pinFailures get() = p.getInt("pin_failures", 0)
    val pinLockedUntil get() = p.getLong("pin_locked_until", 0)
    /** Seeds the offline unlock codes (base64url, from the activation). */
    val unlockSecret get() = p.getString("unlock_secret", null)
    val lockEngaged get() = p.getBoolean("lock_engaged", false)
    val codeFailures get() = p.getInt("code_failures", 0)
    val codeLockedUntil get() = p.getLong("code_locked_until", 0)
    val installWindowOpen get() = p.getLong("install_window", 0) > System.currentTimeMillis()
    /** Kiosk from Citadel: off, shortcut or fixed; the page; the last restart request acted on. */
    val kioskMode get() = p.getString("kiosk_mode", null) ?: "off"
    val kioskUrl get() = p.getString("kiosk_url", null).orEmpty()
    val kioskRestart get() = p.getLong("kiosk_restart", 0)
    val kioskEngaged get() = p.getBoolean("kiosk_engaged", false)
    /** WebView Kiosk's own password: random, never shown, so only Sentinel lets people out. */
    val kioskSecret get() = p.getString("kiosk_secret", null)
    /** Last command id acted on; results not yet delivered to Citadel ([{"id", "ok", "error"}]). */
    val cmdLastId get() = p.getLong("cmd_last_id", 0)
    /** The command being run now (0: none); see Commands.interrupted. */
    val cmdRunning get() = p.getLong("cmd_running", 0)
    /** Hash of the app inventory Citadel has (M6). */
    val appsHash get() = p.getString("apps_hash", null)
    /** A Sentinel update in progress: its command id and the version it installs. */
    val selfUpdateId get() = p.getLong("self_update_id", 0)
    val selfUpdateCode get() = p.getLong("self_update_code", 0)
    val cmdResults: JSONArray get() = try {
        JSONArray(p.getString("cmd_results", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }
    /** "reboot" or "shutdown", once the results have reached Citadel. */
    val powerAction get() = p.getString("power_action", null)
    /** A new Citadel address to try at the next check-in, and the command that asked (0: the tablet). */
    val urlCandidate get() = p.getString("url_candidate", null)
    val urlCandidateId get() = p.getLong("url_candidate_id", 0)
    val maintAdbWifi get() = p.getBoolean("maint_adb_wifi", false)
    /** What WebView Kiosk was last configured with (mode, page, lock, maintenance). */
    val kioskConfigured get() = p.getString("kiosk_configured", null)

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

    fun saveProfile(applied: String?, pending: String?, early: String? = null) {
        p.edit().putString("profile_applied", applied).putString("profile_pending", pending)
            .putString("profile_early", early).commit()
    }

    fun saveLockEngaged(on: Boolean) {
        p.edit().putBoolean("lock_engaged", on).commit()
    }

    fun saveCodeFailures(failures: Int, lockedUntil: Long) {
        p.edit().putInt("code_failures", failures).putLong("code_locked_until", lockedUntil).commit()
    }

    fun saveMaintenance(until: Long, adb: Boolean) {
        p.edit().putLong("maint_until", until).putBoolean("maint_adb", adb).commit()
    }

    fun saveMaintRemoteId(id: Long) {
        p.edit().putLong("maint_remote_id", id).commit()
    }

    fun savePin(salt: String?, hash: String?, iter: Int) {
        if (salt == pinSalt && hash == pinHash) return
        p.edit().putString("pin_salt", salt).putString("pin_hash", hash).putInt("pin_iter", iter)
            .putInt("pin_failures", 0).putLong("pin_locked_until", 0).commit()
    }

    fun savePinFailures(failures: Int, lockedUntil: Long) {
        p.edit().putInt("pin_failures", failures).putLong("pin_locked_until", lockedUntil).commit()
    }

    fun saveKiosk(mode: String, url: String) {
        p.edit().putString("kiosk_mode", mode).putString("kiosk_url", url).commit()
    }

    fun saveKioskRestart(id: Long) {
        p.edit().putLong("kiosk_restart", id).commit()
    }

    fun saveKioskEngaged(on: Boolean) {
        p.edit().putBoolean("kiosk_engaged", on).commit()
    }

    fun saveCmdRunning(id: Long) {
        p.edit().putLong("cmd_running", id).commit()
    }

    fun saveCmdLastId(id: Long) {
        p.edit().putLong("cmd_last_id", id).commit()
    }

    @Synchronized
    fun addCmdResult(id: Long, ok: Boolean, error: String?, extra: JSONObject? = null) {
        val existing = cmdResults
        for (i in 0 until existing.length()) if (existing.optJSONObject(i)?.optLong("id") == id) return
        val r = (extra ?: JSONObject()).put("id", id).put("ok", ok).apply { if (error != null) put("error", error.take(300)) }
        val list = cmdResults.put(r)
        p.edit().putString("cmd_results", list.toString()).commit()
    }

    /** Drops the results Citadel has received. */
    @Synchronized
    fun removeCmdResults(ids: Set<Long>) {
        val all = cmdResults
        val left = JSONArray()
        for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.optLong("id") !in ids }?.let { left.put(it) }
        p.edit().putString("cmd_results", left.toString()).commit()
    }

    fun savePowerAction(action: String?) {
        p.edit().putString("power_action", action).commit()
    }

    fun saveUrlCandidate(url: String?, commandId: Long) {
        p.edit().putString("url_candidate", url).putLong("url_candidate_id", commandId).commit()
    }

    fun saveUrlOverride(url: String?) {
        p.edit().putString("url_override", url).commit()
    }

    fun saveMaintAdbWifi(on: Boolean) {
        p.edit().putBoolean("maint_adb_wifi", on).commit()
    }

    fun saveKioskConfigured(signature: String) {
        p.edit().putString("kiosk_configured", signature).commit()
    }

    fun saveKioskSecret(secret: String) {
        p.edit().putString("kiosk_secret", secret).commit()
    }

    /** Lets Sentinel install the image's apps for [minutes] (see [Policy]); 0 closes it. */
    fun saveAppsHash(hash: String) {
        p.edit().putString("apps_hash", hash).commit()
    }

    fun saveSelfUpdate(id: Long, code: Long) {
        p.edit().putLong("self_update_id", id).putLong("self_update_code", code).commit()
    }

    fun setInstallWindow(minutes: Int) {
        p.edit().putLong("install_window", if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0).commit()
    }

    companion object {
        const val DEFAULT_INTERVAL = 300
    }
}
