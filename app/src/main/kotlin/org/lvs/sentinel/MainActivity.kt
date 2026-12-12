package org.lvs.sentinel

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

/** Device information and Sentinel status. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<TextView>(R.id.version).text = "LVS Sentinel ${BuildConfig.VERSION_NAME}"
        findViewById<Button>(R.id.checkin).setOnClickListener { checkinNow(it as Button) }
        findViewById<Button>(R.id.activate).setOnClickListener {
            startActivity(Intent(this, ActivationActivity::class.java))
        }
        findViewById<Button>(R.id.maint_button).setOnClickListener {
            if (Maintenance.active(this)) {
                Maintenance.end(applicationContext, "app")
                refresh()
            } else askPin()
        }
        findViewById<Button>(R.id.act_reboot).setOnClickListener {
            AlertDialog.Builder(this).setMessage(R.string.act_reboot_confirm)
                .setPositiveButton(R.string.act_reboot) { _, _ ->
                    getSystemService(DevicePolicyManager::class.java).reboot(DeviceOwner.admin(this))
                }.setNegativeButton(R.string.cancel, null).show()
        }
        findViewById<Button>(R.id.act_kiosk).setOnClickListener { Kiosk.launch(applicationContext, fresh = true) }
        findViewById<Button>(R.id.act_settings).setOnClickListener { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        findViewById<Button>(R.id.act_url).setOnClickListener { askUrl() }
        if (intent.getBooleanExtra(EXTRA_ASK_PIN, false)) askPin()
    }

    /** Maintenance only: a new Citadel address, kept only if Citadel answers there. */
    private fun askUrl() {
        val config = LvsConfig.getOrNull() ?: return
        val pad = (24 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Sentinel.url(Store(this@MainActivity), config))
        }
        val box = LinearLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.act_url).setMessage(R.string.url_help).setView(box)
            .setPositiveButton(R.string.url_try, null).setNegativeButton(R.string.cancel, null).create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ok.setOnClickListener {
                val url = input.text.toString().trim().trimEnd('/')
                try {
                    LvsConfig.checkUrl(url)
                } catch (e: Exception) {
                    input.error = getString(R.string.url_invalid)
                    return@setOnClickListener
                }
                ok.isEnabled = false
                Thread {
                    val store = Store(applicationContext)
                    store.saveUrlCandidate(url, 0)
                    val next = Sentinel.checkin(applicationContext)
                    if (next > 0) Scheduler.schedule(applicationContext, next)
                    val kept = Sentinel.url(store, config) == url
                    runOnUiThread {
                        ok.isEnabled = true
                        if (kept) { dialog.dismiss(); refresh() } else input.error = getString(R.string.url_unreachable)
                    }
                }.start()
            }
        }
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_ASK_PIN, false) && !Maintenance.active(this)) askPin()
    }

    companion object {
        /** From the kiosk exit keys: the PIN prompt opens at once. */
        const val EXTRA_ASK_PIN = "org.lvs.sentinel.ASK_PIN"
    }

    /** PIN, duration and USB debugging; the PIN is checked off the main thread (PBKDF2). */
    private fun askPin() {
        if (Store(this).pinHash == null) {
            Toast.makeText(this, R.string.pin_not_set, Toast.LENGTH_LONG).show()
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val pin = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(12))
            hint = getString(R.string.pin_hint)
        }
        val durations = listOf(15 to R.string.maint_15m, 60 to R.string.maint_60m,
            1440 to R.string.maint_1440m, -1 to R.string.maint_unlimited)
        val group = RadioGroup(this)
        for ((minutes, label) in durations) {
            group.addView(RadioButton(this).apply { id = View.generateViewId(); tag = minutes; setText(label) })
        }
        group.check(group.getChildAt(0).id)
        val adb = CheckBox(this).apply { setText(R.string.maint_adb) }
        val wifi = CheckBox(this).apply { setText(R.string.maint_adb_wifi) }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(pin); addView(group); addView(adb); addView(wifi)
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.maint_start).setView(layout)
            .setPositiveButton(R.string.maint_start_short, null).setNegativeButton(R.string.cancel, null).create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ok.setOnClickListener {
                ok.isEnabled = false
                val typed = pin.text.toString()
                val minutes = group.findViewById<View>(group.checkedRadioButtonId).tag as Int
                val withAdb = adb.isChecked
                val withWifi = wifi.isChecked
                Thread {
                    val result = Pin.check(applicationContext, typed)
                    if (result == Pin.Check.Ok) Maintenance.start(applicationContext, minutes, withAdb, "PIN", withWifi)
                    runOnUiThread {
                        ok.isEnabled = true
                        when (result) {
                            Pin.Check.Ok -> { dialog.dismiss(); AdbWifi.onFound = { refresh() }; refresh() }
                            Pin.Check.Wrong -> { pin.text.clear(); pin.error = getString(R.string.pin_wrong) }
                            Pin.Check.NotSet -> pin.error = getString(R.string.pin_not_set)
                            is Pin.Check.Wait -> { pin.text.clear(); pin.error = getString(R.string.pin_wait, result.seconds.toInt()) }
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        AdbWifi.onFound = { refresh() }
        AdbWifi.ensure(applicationContext)
        Live.foreground = true             // status to Citadel every few seconds while on screen
        Live.start(applicationContext)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        Live.foreground = false
        AdbWifi.onFound = null
    }

    private fun checkinNow(button: Button) {
        button.isEnabled = false
        Thread {
            val next = Sentinel.checkin(applicationContext)
            if (next > 0) Scheduler.schedule(applicationContext, next)
            runOnUiThread { button.isEnabled = true; refresh() }
        }.start()
    }

    private fun refresh() {
        val store = Store(this)
        val config = LvsConfig.getOrNull()
        fun set(id: Int, text: CharSequence) { findViewById<TextView>(id).text = text }
        set(R.id.device_id, config?.license ?: "—")
        set(R.id.instance, config?.instanceName ?: getString(R.string.err_no_config_short))
        set(R.id.url, config?.let { Sentinel.url(store, it) } ?: "—")
        set(R.id.license_state, when {
            !store.activated -> getString(R.string.state_not_activated)
            store.state == "revoked" -> getString(R.string.state_revoked)
            else -> getString(R.string.state_active)
        })
        set(R.id.owner, getString(if (DeviceOwner.isOwner(this)) R.string.yes else R.string.no))
        set(R.id.profile, when {
            Provisioner.profileHash() == null -> "—"
            store.profileApplied == Provisioner.profileHash() -> getString(R.string.profile_applied)
            store.profilePending != null -> getString(R.string.profile_pending, store.profilePending)
            else -> getString(R.string.profile_waiting)
        })
        set(R.id.last_checkin, when {
            !store.activated -> "—"
            store.lastOk == 0L -> getString(R.string.never)
            else -> DateUtils.getRelativeTimeSpanString(store.lastOk, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        })
        val err = store.lastError
        val url = config?.let { Sentinel.url(store, it) } ?: ""
        val (what, fix) = if (err != null) Diagnosis.describe(this, err, url) else "" to ""
        val showErr = store.activated && err != null
        findViewById<TextView>(R.id.last_error).apply {
            visibility = if (showErr) View.VISIBLE else View.GONE
            text = getString(R.string.last_error, what)
        }
        findViewById<TextView>(R.id.last_fix).apply {
            visibility = if (showErr && fix.isNotEmpty()) View.VISIBLE else View.GONE
            text = fix
        }
        // diagnostics, in maintenance only
        val diag = Maintenance.active(this) && config != null
        findViewById<View>(R.id.diag).visibility = if (diag) View.VISIBLE else View.GONE
        if (diag && config != null) {
            set(R.id.diag_image, config.imageBuild?.let { getString(R.string.diag_image_value, it, config.imageRelease ?: "?") }
                ?: getString(R.string.diag_image_unknown))
            set(R.id.diag_image_url, config.imageUrl + if (store.urlOverride != null) " " + getString(R.string.diag_overridden) else "")
            set(R.id.diag_last_attempt, if (store.lastAttempt == 0L) getString(R.string.never) else
                DateUtils.getRelativeTimeSpanString(store.lastAttempt, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS))
            set(R.id.diag_failures, store.failures.toString())
            set(R.id.diag_network_now, DeviceStatus.network(this))
            set(R.id.diag_clock_now, DateFormat.getDateFormat(this).format(System.currentTimeMillis()) + " " +
                DateFormat.getTimeFormat(this).format(System.currentTimeMillis()))
            set(R.id.diag_code, err ?: "—")
        }
        findViewById<View>(R.id.maint_card).visibility =
            if (DeviceOwner.isOwner(this) && !RevocationLock.revoked(this)) View.VISIBLE else View.GONE
        val until = store.maintUntil
        set(R.id.maint_state, when {
            !Maintenance.active(this) -> getString(R.string.maint_off)
            until == Maintenance.FOREVER -> getString(R.string.maint_active) + " · " + getString(R.string.maint_forever)
            else -> getString(R.string.maint_active) + " · " +
                getString(R.string.maint_until, DateFormat.getTimeFormat(this).format(until))
        })
        findViewById<TextView>(R.id.maint_wifi).apply {
            val on = Maintenance.active(this@MainActivity) && store.maintAdbWifi
            visibility = if (on) View.VISIBLE else View.GONE
            text = getString(R.string.maint_wifi_at, AdbWifi.address ?: getString(R.string.maint_wifi_searching))
        }
        val owner = DeviceOwner.isOwner(this) && !RevocationLock.revoked(this)
        val maint = Maintenance.active(this)
        findViewById<View>(R.id.actions).visibility = if (owner) View.VISIBLE else View.GONE
        findViewById<View>(R.id.act_kiosk).visibility = if (store.kioskMode != Kiosk.OFF) View.VISIBLE else View.GONE
        findViewById<View>(R.id.act_settings).visibility = if (maint) View.VISIBLE else View.GONE
        findViewById<View>(R.id.act_url).visibility = if (maint && config != null) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.maint_button).setText(
            if (Maintenance.active(this)) R.string.maint_end_button else R.string.maint_start)
        findViewById<View>(R.id.checkin).visibility = if (store.activated) View.VISIBLE else View.GONE
        findViewById<View>(R.id.activate).visibility = if (!store.activated && config != null) View.VISIBLE else View.GONE
    }
}
