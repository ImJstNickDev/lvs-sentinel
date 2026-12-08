package org.lvs.sentinel

import android.app.Activity
import android.app.admin.DeviceAdminReceiver
import android.os.Bundle

class AdminReceiver : DeviceAdminReceiver()

/** The DEVICE_POLICY_MANAGEMENT role requires these provisioning activities; Sentinel provisions itself in the setup wizard instead. */
class RoleStubActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        finish()
    }
}
