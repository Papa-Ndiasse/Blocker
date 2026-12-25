package com.blocker.app.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import com.blocker.app.BuildConfig
import com.blocker.app.ui.BlockedActivity

/**
 * Android Device Owner / Device Admin Receiver.
 *
 * Activated via ADB:
 *   adb shell dpm set-device-owner com.blocker.app/.admin.BlockerDeviceAdminReceiver
 *
 * Intentionally provides NO deactivation or clearDeviceOwnerApp path.
 */
class BlockerDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(TAG, "Blocker Device Admin enabled")
        val controller = DeviceOwnerController(context)
        if (controller.isDeviceOwner()) {
            controller.enforcePermanentLockdown()
        }
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        Log.i(TAG, "Blocker provisioning complete")
        val controller = DeviceOwnerController(context)
        if (controller.isDeviceOwner()) {
            controller.enforcePermanentLockdown()
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        if (!BuildConfig.EMERGENCY_DISABLE) {
            runCatching {
                val blockIntent = Intent(context, BlockedActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(
                        BlockedActivity.EXTRA_REASON,
                        "Désactivation de l'administrateur Blocker verrouillée de façon permanente."
                    )
                }
                context.startActivity(blockIntent)
            }
        }
        return "La protection Blocker est verrouillée de façon permanente."
    }

    companion object {
        private const val TAG = "BlockerAdminReceiver"

        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, BlockerDeviceAdminReceiver::class.java)
        }
    }
}
