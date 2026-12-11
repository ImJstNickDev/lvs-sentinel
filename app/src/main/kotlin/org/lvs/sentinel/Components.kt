package org.lvs.sentinel

import android.app.Activity
import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle

class AdminReceiver : DeviceAdminReceiver() {
    override fun onLockTaskModeExiting(context: Context, intent: Intent) = Kiosk.onLockTaskExiting(context)
}

/** The DEVICE_POLICY_MANAGEMENT role requires these provisioning activities; Sentinel provisions itself in the setup wizard instead. */
class RoleStubActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        finish()
    }
}
