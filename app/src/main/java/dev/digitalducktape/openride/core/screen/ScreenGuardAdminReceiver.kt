package dev.digitalducktape.openride.core.screen

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Device-admin hook for [ScreenGuard]: the only policy requested is force-lock
 * (`res/xml/screen_guard_admin.xml`), so `lockNow()` can turn the screen off after a phantom
 * wake-up. Activated once over adb (`dpm set-active-admin`); deactivate with
 * `dpm remove-active-admin` or from Android's Device admin apps settings.
 */
class ScreenGuardAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(ScreenGuard.TAG, "device admin enabled")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(ScreenGuard.TAG, "device admin disabled; the guard can no longer lock the screen")
    }
}
