package org.lvs.sentinel

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The revocation lock (design §4). While the signed state is "revoked", [LockActivity] is the
 * Home app and runs in lock task: no status bar, Home or recents, also after reboots. It
 * unlocks when Citadel reactivates the license (online), with the unlock QR code (a signed
 * "active" state) or with the typed unlock code (an HMAC of the device's unlock secret);
 * both are tied to a state seq higher than the current one, so each works once.
 */
object RevocationLock {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val CODE_WINDOW = 50      // unlocks Citadel may have issued since the last state seen
    private const val FREE_TRIES = 5

    sealed class Unlock {
        data object Ok : Unlock()
        data object Invalid : Unlock()
        data class Wait(val seconds: Long) : Unlock()
    }

    fun revoked(context: Context) = Store(context).state == "revoked"

    private fun lockComponent(context: Context) = ComponentName(context, LockActivity::class.java)

    /** Engages or releases the lock to match the stored state. Safe to call often. */
    @Synchronized
    fun sync(context: Context) {
        val store = Store(context)
        if (revoked(context)) {
            if (!store.lockEngaged) engage(context)
            lockTask(context)
            show(context)
        } else if (store.lockEngaged) {
            release(context)
        }
    }

    private fun engage(context: Context) {
        Log.i(TAG, "license revoked: locking the tablet")
        Store(context).saveLockEngaged(true)
        if (Store(context).maintUntil != 0L) Maintenance.end(context, "revocation")
        Policy.apply(context)
        if (!DeviceOwner.isOwner(context)) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        context.packageManager.setComponentEnabledSetting(lockComponent(context),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        Kiosk.yield(context)
        // stale Home entries cannot be cleared on this Android: only the lock screen stays enabled
        profileHome()?.let { Kiosk.component(context, it, false) }
        profileHome()?.let { dpm.clearPackagePersistentPreferredActivities(admin, it.packageName) }
        dpm.addPersistentPreferredActivity(admin, homeFilter(), lockComponent(context))
    }

    /**
     * Lock task for Sentinel only. The power menu stays (switching off), and so does the
     * keyguard: without it, a keyguard already showing at boot is left half-disabled, empty
     * and holding the input, so the lock screen could not be touched.
     */
    private fun lockTask(context: Context) {
        if (!DeviceOwner.isOwner(context)) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        dpm.setLockTaskPackages(admin, arrayOf(context.packageName))
        dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD)
    }

    private fun release(context: Context) {
        Log.i(TAG, "license active again: unlocking the tablet")
        Store(context).saveLockEngaged(false)
        if (DeviceOwner.isOwner(context)) {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            val admin = DeviceOwner.admin(context)
            dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
            profileHome()?.let { Kiosk.component(context, it, true) }
            Kiosk.restoreHome(context, open = false)
            dpm.setLockTaskPackages(admin, emptyArray())
        }
        try {
            context.startActivity(Intent(context, LockActivity::class.java)
                .setAction(LockActivity.ACTION_RELEASE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "lock screen not closed", e)
        }
        context.packageManager.setComponentEnabledSetting(lockComponent(context),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        Policy.apply(context)
        Kiosk.sync(context, force = true)        // a fixed kiosk comes back
    }

    private fun show(context: Context) {
        try {
            context.startActivity(Intent(context, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "lock screen not started", e)
        }
    }

    private fun homeFilter() = IntentFilter(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    /** The profile's Home app, restored when the lock or the kiosk is released. */
    fun profileHome(): ComponentName? = try {
        File(Provisioner.PROFILE).takeIf { it.isFile }
            ?.let { JSONObject(it.readText()).optString("home") }
            ?.takeIf { it.isNotEmpty() }?.let { ComponentName.unflattenFromString(it) }
    } catch (e: Exception) {
        null
    }

    /** "LVSU1:<payload>.<signature>": Citadel's signed "active" state for this license. */
    fun unlockWithQr(context: Context, text: String): Unlock {
        val config = LvsConfig.getOrNull() ?: return Unlock.Invalid
        val store = Store(context)
        val trimmed = text.trim()
        if (!trimmed.startsWith("LVSU1:")) return Unlock.Invalid
        val parts = trimmed.removePrefix("LVSU1:").split(".")
        if (parts.size != 2) return Unlock.Invalid
        val p = try {
            Envelope.open(JSONObject().put("p", parts[0]).put("s", parts[1]), config.instanceKey, "unlock")
        } catch (e: Exception) {
            Log.w(TAG, "unlock QR rejected: ${e.message}")
            return Unlock.Invalid
        }
        if (p.optString("license") != config.license || p.optString("instance") != config.instance ||
            p.optString("state") != "active" || p.optLong("seq") <= store.stateSeq
        ) return Unlock.Invalid
        unlocked(context, p.getLong("seq"), "QR")
        return Unlock.Ok
    }

    /** The 12-character code: tried against the next [CODE_WINDOW] state seqs. Throttled. */
    fun unlockWithCode(context: Context, typed: String): Unlock {
        val store = Store(context)
        val license = LvsConfig.getOrNull()?.license ?: return Unlock.Invalid
        val secret = store.unlockSecret ?: return Unlock.Invalid
        val wait = (store.codeLockedUntil - System.currentTimeMillis()) / 1000
        if (wait > 0) return Unlock.Wait(wait + 1)
        val code = typed.uppercase().filter { it.isLetterOrDigit() }
        if (code.length == 12) {
            for (seq in store.stateSeq + 1..store.stateSeq + CODE_WINDOW) {
                if (code == code(B64.dec(secret), license, seq)) {
                    store.saveCodeFailures(0, 0)
                    unlocked(context, seq, "code")
                    return Unlock.Ok
                }
            }
        }
        val failures = store.codeFailures + 1
        val lock = if (failures < FREE_TRIES) 0L else minOf(3600L, 30L shl minOf(failures - FREE_TRIES, 7))
        store.saveCodeFailures(failures, if (lock > 0) System.currentTimeMillis() + lock * 1000 else 0)
        return if (lock > 0) Unlock.Wait(lock) else Unlock.Invalid
    }

    /** Same as Citadel's protocol.unlock_code: 60 bits of HMAC-SHA256 in 12 characters. */
    fun code(secret: ByteArray, license: String, seq: Long): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
            .doFinal("LVS-unlock:$license:$seq".toByteArray())
        var bits = 0L
        for (i in 0 until 8) bits = (bits shl 8) or (mac[i].toLong() and 0xff)
        bits = bits ushr 4
        return (11 downTo 0).map { CODE_ALPHABET[((bits ushr (5 * it)) and 31).toInt()] }.joinToString("")
    }

    private fun unlocked(context: Context, seq: Long, how: String) {
        val store = Store(context)
        store.saveState("active", seq, store.interval)
        Log.i(TAG, "unlocked offline with the $how (state seq $seq)")
        sync(context)
        Scheduler.schedule(context, 5)      // tell Citadel
    }
}

/** The lock screen: device ID, who to contact, unlock with QR or code, check now. */
class LockActivity : Activity() {
    private lateinit var message: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == ACTION_RELEASE) return finishLock()
        setContentView(R.layout.activity_lock)
        message = findViewById(R.id.message)
        val config = LvsConfig.getOrNull()
        findViewById<TextView>(R.id.device_id).text = config?.license ?: "—"
        findViewById<TextView>(R.id.body).text = getString(R.string.lock_body, config?.instanceName ?: "LVS")
        findViewById<Button>(R.id.scan).setOnClickListener {
            startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN)
        }
        findViewById<Button>(R.id.type).setOnClickListener { askCode() }
        findViewById<Button>(R.id.check).setOnClickListener { checkNow(it as Button) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_RELEASE) finishLock()
    }

    override fun onResume() {
        super.onResume()
        if (!RevocationLock.revoked(this)) return finishLock()
        try {
            startLockTask()
        } catch (e: Exception) {
            Log.w(TAG, "lock task refused", e)
        }
        val last = Store(this).lastOk
        findViewById<TextView>(R.id.last_checkin).text = getString(R.string.lock_last_checkin,
            if (last == 0L) getString(R.string.never)
            else DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
    }

    @Deprecated("Deprecated in Java")
    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        // no way out
    }

    private fun finishLock() {
        try {
            stopLockTask()
        } catch (e: Exception) {
            // not in lock task
        }
        finishAndRemoveTask()
    }

    private fun checkNow(button: Button) {
        button.isEnabled = false
        Thread {
            Sentinel.checkin(applicationContext)
            runOnUiThread {
                button.isEnabled = true
                RevocationLock.sync(applicationContext)
                if (!RevocationLock.revoked(this)) finishLock()
                else show(getString(if (Store(this).lastError == null) R.string.lock_still_revoked else R.string.unreachable))
            }
        }.start()
    }

    private fun askCode() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(20))
            hint = "XXXX XXXX XXXX"
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(this).setTitle(R.string.lock_type_code).setView(box)
            .setPositiveButton(R.string.lock_unlock) { _, _ ->
                val text = input.text.toString()
                submit { RevocationLock.unlockWithCode(applicationContext, text) }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun submit(attempt: () -> RevocationLock.Unlock) {
        Thread {
            val r = attempt()
            runOnUiThread {
                when (r) {
                    RevocationLock.Unlock.Ok -> finishLock()
                    RevocationLock.Unlock.Invalid -> show(getString(R.string.lock_invalid))
                    is RevocationLock.Unlock.Wait -> show(getString(R.string.pin_wait, r.seconds.toInt()))
                }
            }
        }.start()
    }

    private fun show(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SCAN) return
        when (resultCode) {
            RESULT_OK -> data?.getStringExtra(ScanActivity.EXTRA_TEXT)?.let { text ->
                submit { RevocationLock.unlockWithQr(applicationContext, text) }
            }
            RESULT_FIRST_USER -> show(getString(R.string.err_camera))
        }
    }

    companion object {
        const val ACTION_RELEASE = "org.lvs.sentinel.LOCK_RELEASE"
        private const val REQ_SCAN = 1
    }
}
