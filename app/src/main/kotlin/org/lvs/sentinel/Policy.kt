package org.lvs.sentinel

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager
import android.util.Log

/**
 * The device-owner restrictions that hold outside maintenance. Settings stays visible: what
 * they block is greyed out there. Wi-Fi, Bluetooth, brightness, volume and the screen lock
 * stay free. Applied only once the setup wizard has finished (its date and time page needs
 * them off).
 */
object Policy {
    private val BASE = listOf(
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
        UserManager.DISALLOW_UNINSTALL_APPS,
        UserManager.DISALLOW_APPS_CONTROL,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_USER_SWITCH,
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_CONFIG_LOCALE,
        UserManager.DISALLOW_MODIFY_ACCOUNTS,
        UserManager.DISALLOW_CONFIG_CREDENTIALS,
        UserManager.DISALLOW_CONFIG_VPN,
        UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
        UserManager.DISALLOW_NETWORK_RESET,
        UserManager.DISALLOW_USB_FILE_TRANSFER,
        UserManager.DISALLOW_CONFIG_DEFAULT_APPS,
    )

    /** A development image (ro.debuggable=1) keeps USB debugging: it is the way back in. */
    val devBuild: Boolean by lazy { debuggable() }

    @SuppressLint("PrivateApi")   // SystemProperties: Sentinel is a system app of this image
    private fun debuggable(): Boolean =
        try {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "ro.debuggable") == "1"
        } catch (e: Exception) {
            false
        }

    private fun desired(context: Context): Set<String> {
        val revoked = RevocationLock.revoked(context)
        if (!revoked && Maintenance.active(context)) return emptySet()
        val want = BASE.toMutableSet()
        if (devBuild) want -= UserManager.DISALLOW_DEBUGGING_FEATURES
        if (revoked) return want
        // Sentinel installs the image's apps and Citadel's itself; the restrictions would stop it too
        if (Store(context).installWindowOpen) {
            want -= UserManager.DISALLOW_INSTALL_APPS
            want -= UserManager.DISALLOW_UNINSTALL_APPS
        }
        return want
    }

    /** Brings the restrictions in line with the current state. False if not applicable yet. */
    @Synchronized
    fun apply(context: Context): Boolean {
        if (!DeviceOwner.isOwner(context) || !DeviceOwner.setupComplete(context)) return false
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = DeviceOwner.admin(context)
        val current = dpm.getUserRestrictions(admin)
        val want = desired(context)
        val changed = mutableListOf<String>()
        for (r in BASE) {
            val on = current.getBoolean(r)
            if (r in want && !on) dpm.addUserRestriction(admin, r).also { changed += "+$r" }
            else if (r !in want && on) dpm.clearUserRestriction(admin, r).also { changed += "-$r" }
        }
        if (changed.isNotEmpty()) Log.i(TAG, "restrictions: ${changed.joinToString(" ")}")
        return true
    }
}
