package dev.digitalducktape.openride.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.digitalducktape.openride.appContainer
import dev.digitalducktape.openride.core.touch.TouchFilterConfig

/**
 * Tunes the touch filter and the screen guard over adb (phantom-touch investigation). Debug
 * builds only. Every extra is optional; with none, it just logs the current status.
 *
 *   adb shell am broadcast -n dev.digitalducktape.openride.real/dev.digitalducktape.openride.debug.TouchDebugReceiver \
 *     --ez log true \
 *     --es zones "0,0,1920,30;0,1050,1920,1080" \
 *     --ef min_major 0 --ef min_pressure 0 \
 *     --ez guard true --ei grace 45 \
 *     --ez dim true --ei ramp 10 --ef sleep_at 0.5
 *
 * `zones` is `left,top,right,bottom` rectangles in window pixels separated by `;`; an empty
 * string clears them. Watch the result with `adb logcat -s TouchDebug ScreenGuard`.
 */
class TouchDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = context.appContainer
        val extras = intent.extras
        if (extras != null && !extras.isEmpty) {
            container.touchFilter.update { c ->
                c.copy(
                    log = extras.getBooleanOr("log", c.log),
                    deadZones = extras.getString("zones")?.let(TouchFilterConfig::parseZones) ?: c.deadZones,
                    minTouchMajor = extras.getFloatOr("min_major", c.minTouchMajor),
                    minPressure = extras.getFloatOr("min_pressure", c.minPressure),
                )
            }
            container.screenGuard.update { g ->
                g.copy(
                    enabled = extras.getBooleanOr("guard", g.enabled),
                    graceSeconds = extras.getIntOr("grace", g.graceSeconds),
                    dimOnWake = extras.getBooleanOr("dim", g.dimOnWake),
                    rampSeconds = extras.getIntOr("ramp", g.rampSeconds),
                    sleepAtFraction = extras.getFloatOr("sleep_at", g.sleepAtFraction),
                    stormCount = extras.getIntOr("storm_n", g.stormCount),
                    stormWindowSeconds = extras.getIntOr("storm_window", g.stormWindowSeconds),
                    coolDownSeconds = extras.getIntOr("cooldown", g.coolDownSeconds),
                )
            }
        }
        Log.i(TAG, "touch: ${container.touchFilter.status()}")
        Log.i(TAG, "guard: ${container.screenGuard.status()}")
        if (!container.screenGuard.isAdminActive) Log.i(TAG, "activate the guard with: ${container.screenGuard.activationCommand()}")
        if (!container.screenGuard.canWriteBrightness) Log.i(TAG, "allow wake-dim with: ${container.screenGuard.brightnessCommand()}")
    }

    private fun android.os.Bundle.getBooleanOr(key: String, default: Boolean) = if (containsKey(key)) getBoolean(key) else default
    private fun android.os.Bundle.getFloatOr(key: String, default: Float) = if (containsKey(key)) getFloat(key) else default
    private fun android.os.Bundle.getIntOr(key: String, default: Int) = if (containsKey(key)) getInt(key) else default

    private companion object {
        const val TAG = "TouchDebug"
    }
}
