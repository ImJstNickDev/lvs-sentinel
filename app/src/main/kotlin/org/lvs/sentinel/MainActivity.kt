package org.lvs.sentinel

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.TextView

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
    }

    override fun onResume() {
        super.onResume()
        refresh()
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
        set(R.id.last_checkin, when {
            !store.activated -> "—"
            store.lastOk == 0L -> getString(R.string.never)
            else -> DateUtils.getRelativeTimeSpanString(store.lastOk, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        })
        val err = store.lastError
        findViewById<TextView>(R.id.last_error).apply {
            visibility = if (store.activated && err != null) View.VISIBLE else View.GONE
            text = getString(R.string.last_error, if (err == NETWORK_ERROR) getString(R.string.unreachable) else err ?: "")
        }
        findViewById<View>(R.id.checkin).visibility = if (store.activated) View.VISIBLE else View.GONE
        findViewById<View>(R.id.activate).visibility = if (!store.activated && config != null) View.VISIBLE else View.GONE
    }
}
