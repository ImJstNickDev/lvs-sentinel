package org.lvs.sentinel

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.provider.Settings
import java.lang.reflect.InvocationTargetException

/**
 * Device-owner provisioning through the DEVICE_POLICY_MANAGEMENT role (prototype P2):
 * the role grants MANAGE_PROFILE_AND_DEVICE_OWNERS and a sysconfig entry allows the hidden
 * DevicePolicyManager#setDeviceOwner(ComponentName, int). Works only before setup completes.
 * The admin must be active first (Android 14 refuses "Not active admin" otherwise), so it is
 * activated with the hidden setActiveAdmin (MANAGE_DEVICE_ADMINS, also granted by the role),
 * as `dpm set-device-owner` does.
 */
object DeviceOwner {
    fun admin(context: Context) = ComponentName(context, AdminReceiver::class.java)

    fun isOwner(context: Context): Boolean =
        context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName)

    fun setupComplete(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, "user_setup_complete", 0) == 1

    /** Returns null on success, otherwise the reason. */
    fun claim(context: Context): String? {
        if (isOwner(context)) return null
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val user = Process.myUserHandle().hashCode()
        return try {
            if (!dpm.isAdminActive(admin(context))) {
                DevicePolicyManager::class.java.getMethod(
                    "setActiveAdmin", ComponentName::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType
                ).invoke(dpm, admin(context), false, user)
            }
            val m = DevicePolicyManager::class.java.getMethod(
                "setDeviceOwner", ComponentName::class.java, Int::class.javaPrimitiveType
            )
            m.invoke(dpm, admin(context), user)
            if (isOwner(context)) null else "not device owner after setDeviceOwner"
        } catch (e: InvocationTargetException) {
            e.cause?.message ?: e.cause.toString()
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }
}
