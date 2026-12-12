package org.lvs.sentinel

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

/**
 * "LVS license" step. Inside LineageOS' setup wizard it is started for result through
 * org.lineageos.settings.device.SUW_SETTINGS (prototype P3): RESULT_OK moves to the next
 * step, RESULT_CANCELED to the previous one. There is no way to skip it. Outside the
 * wizard (from Sentinel's main screen) the same screen activates an already set-up tablet.
 */
class ActivationActivity : Activity() {
    private val inWizard get() = intent.action == ACTION_SUW
    private lateinit var message: TextView
    private lateinit var progress: View
    private lateinit var actions: View
    private lateinit var codeRow: View
    private lateinit var codeInput: EditText
    private lateinit var next: Button
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_activation)
        message = findViewById(R.id.message)
        progress = findViewById(R.id.progress)
        actions = findViewById(R.id.actions)
        codeRow = findViewById(R.id.code_row)
        codeInput = findViewById(R.id.code)
        next = findViewById(R.id.next)
        val back = findViewById<Button>(R.id.back)

        val config = LvsConfig.getOrNull()
        findViewById<TextView>(R.id.device).text = if (config != null)
            getString(R.string.activation_device, config.license, config.instanceName) else ""

        findViewById<View>(R.id.scan).setOnClickListener {
            startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN)
        }
        findViewById<View>(R.id.type).setOnClickListener {
            codeRow.visibility = View.VISIBLE
            codeInput.requestFocus()
        }
        findViewById<View>(R.id.activate).setOnClickListener { submitTyped() }
        codeInput.setOnEditorActionListener { _, id, _ -> (id == EditorInfo.IME_ACTION_DONE).also { if (it) submitTyped() } }

        // in the wizard there is no way back (the system back is hidden too, by the LVS Setup
        // Wizard): the left button opens the Wi-Fi picker until the license is active
        if (inWizard) {
            back.text = getString(R.string.wifi)
            back.setOnClickListener {
                if (!busy) startActivity(Intent(ACTION_WIFI_SETUP).putExtra("extra_prefs_show_button_bar", true))
            }
        } else {
            back.text = getString(R.string.close)
            back.setOnClickListener { leave(RESULT_CANCELED) }
        }
        next.setOnClickListener { leave(RESULT_OK) }
        next.visibility = if (inWizard) View.VISIBLE else View.GONE

        when {
            config == null -> showError(getString(R.string.err_no_config), allowRetry = false)
            Store(this).activated && !DeviceOwner.isOwner(this) && !DeviceOwner.setupComplete(this) -> retryOwner()
            Store(this).activated -> showActivated(null)
            else -> next.isEnabled = false
        }
    }

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SCAN) return
        when (resultCode) {
            RESULT_OK -> data?.getStringExtra(ScanActivity.EXTRA_TEXT)?.let { submit(it) }
            RESULT_FIRST_USER -> showError(getString(R.string.err_camera), allowRetry = true)
        }
    }

    @Deprecated("Back handling without AndroidX")
    override fun onBackPressed() {
        if (!inWizard) leave(RESULT_CANCELED)
    }

    private fun submitTyped() {
        val license = LvsConfig.getOrNull()?.license ?: return
        val typed = codeInput.text.toString()
        // Accept the whole "LVS1:…" text, or the code printed under the QR (with or without the license number).
        if (typed.trim().uppercase().startsWith("LVS1:")) return submit(typed)
        val clean = typed.uppercase().filter { it.isLetterOrDigit() }
        submit(Sentinel.typedCode(license, if (clean.length == 30 && clean.startsWith(license)) clean.substring(4) else clean))
    }

    private fun submit(code: String) {
        if (busy) return
        busy = true
        progress.visibility = View.VISIBLE
        actions.visibility = View.GONE
        message.visibility = View.GONE
        Thread {
            val result = Sentinel.activate(applicationContext, code)
            val ownerError = if (result == Sentinel.Result.Ok && !DeviceOwner.isOwner(this) && !DeviceOwner.setupComplete(this))
                DeviceOwner.claim(applicationContext) else null
            if (result == Sentinel.Result.Ok) {
                Scheduler.schedule(applicationContext, 5)
                Provisioner.schedule(applicationContext, 3)
            }
            runOnUiThread {
                busy = false
                progress.visibility = View.GONE
                if (result == Sentinel.Result.Ok) showActivated(ownerError) else showError(describe(result), allowRetry = true)
            }
        }.start()
    }

    private fun describe(r: Sentinel.Result): String = when (r) {
        is Sentinel.Result.WrongLicense -> getString(R.string.err_wrong_license, r.scanned, r.own)
        Sentinel.Result.BadFormat -> getString(R.string.err_format)
        Sentinel.Result.NoConfig -> getString(R.string.err_no_config)
        Sentinel.Result.InvalidCode -> getString(R.string.err_invalid_code)
        Sentinel.Result.Revoked -> getString(R.string.err_revoked)
        Sentinel.Result.Throttled -> getString(R.string.err_throttled)
        is Sentinel.Result.Network -> explain(r.code, r.url)
        is Sentinel.Result.Server -> explain(Diagnosis.http(r.code, null), r.url)
        is Sentinel.Result.BadReply -> explain("reply", r.url)
        Sentinel.Result.Ok -> ""
    }

    /** What went wrong and what to do, on two lines. */
    private fun explain(code: String, url: String): String {
        val (what, fix) = Diagnosis.describe(this, code, url)
        return if (fix.isEmpty()) what else "$what\n\n$fix"
    }

    private fun showError(text: String, allowRetry: Boolean) {
        message.text = text
        message.setTextColor(getColor(R.color.lvs_red_text))
        message.visibility = View.VISIBLE
        actions.visibility = if (allowRetry) View.VISIBLE else View.GONE
        next.isEnabled = false
    }

    /** Back in the step after an activation whose device-owner claim failed: try again. */
    private fun retryOwner() {
        busy = true
        progress.visibility = View.VISIBLE
        actions.visibility = View.GONE
        Thread {
            val ownerError = DeviceOwner.claim(applicationContext)
            runOnUiThread {
                busy = false
                progress.visibility = View.GONE
                showActivated(ownerError)
            }
        }.start()
    }

    private fun showActivated(ownerError: String?) {
        actions.visibility = View.GONE
        codeRow.visibility = View.GONE
        message.text = if (ownerError == null) getString(R.string.activated)
                       else getString(R.string.activated_no_owner, ownerError)
        message.setTextColor(getColor(if (ownerError == null) R.color.lvs_ok else R.color.lvs_red_text))
        message.visibility = View.VISIBLE
        if (ownerError != null) Log.w(TAG, "device owner: $ownerError")
        next.isEnabled = true
        if (inWizard) findViewById<Button>(R.id.back).visibility = View.INVISIBLE
        else findViewById<Button>(R.id.back).text = getString(R.string.close)
    }

    private fun leave(result: Int) {
        if (busy) return
        setResult(result)
        finish()
    }

    companion object {
        const val ACTION_SUW = "org.lineageos.settings.device.SUW_SETTINGS"
        /** Settings' Wi-Fi picker for the setup wizard, as the wizard's own network step. */
        private const val ACTION_WIFI_SETUP = "android.settings.NETWORK_PROVIDER_SETUP"
        private const val REQ_SCAN = 1
    }
}
