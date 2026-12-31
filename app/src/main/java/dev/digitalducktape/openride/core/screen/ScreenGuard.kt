package dev.digitalducktape.openride.core.screen

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.digitalducktape.openride.core.ride.RideSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ScreenGuardConfig(
    val enabled: Boolean = true,
    /** Seconds without a real touch, outside a ride, before the screen is put to sleep. */
    val graceSeconds: Int = 45,
    /** Wake-dim: park the backlight at minimum while asleep and ramp it up on wake. */
    val dimOnWake: Boolean = true,
    /** Seconds the ramp from minimum to normal brightness takes when nobody touches. */
    val rampSeconds: Int = 10,
    /** Fraction of the ramp by which a real touch must arrive, else the wake was a phantom: sleep. */
    val sleepAtFraction: Float = 0.5f,
    /** Storm: this many phantom wakes within [stormWindowSeconds] starts a cool-down. */
    val stormCount: Int = 3,
    val stormWindowSeconds: Int = 60,
    /** Cool-down: stay on, veiled and dark, for at most this long before trying to sleep again. */
    val coolDownSeconds: Int = 120,
)

interface ScreenGuardStore {
    fun load(): ScreenGuardConfig
    fun save(config: ScreenGuardConfig)
    /** The rider's own brightness, remembered while the backlight is parked low. */
    var normalBrightness: Int
}

class SharedPrefsScreenGuardStore(context: Context) : ScreenGuardStore {
    private val prefs = context.getSharedPreferences("screen_guard", Context.MODE_PRIVATE)
    override fun load() = ScreenGuardConfig(
        enabled = prefs.getBoolean("enabled", true),
        graceSeconds = prefs.getInt("grace_seconds", 45),
        dimOnWake = prefs.getBoolean("dim_on_wake", true),
        rampSeconds = prefs.getInt("ramp_seconds", 10),
        sleepAtFraction = prefs.getFloat("sleep_at_fraction", 0.5f),
        stormCount = prefs.getInt("storm_count", 3),
        stormWindowSeconds = prefs.getInt("storm_window_seconds", 60),
        coolDownSeconds = prefs.getInt("cool_down_seconds", 120),
    )
    override fun save(config: ScreenGuardConfig) {
        prefs.edit()
            .putBoolean("enabled", config.enabled)
            .putInt("grace_seconds", config.graceSeconds)
            .putBoolean("dim_on_wake", config.dimOnWake)
            .putInt("ramp_seconds", config.rampSeconds)
            .putFloat("sleep_at_fraction", config.sleepAtFraction)
            .putInt("storm_count", config.stormCount)
            .putInt("storm_window_seconds", config.stormWindowSeconds)
            .putInt("cool_down_seconds", config.coolDownSeconds)
            .apply()
    }
    override var normalBrightness: Int
        get() = prefs.getInt("normal_brightness", -1)
        set(value) { prefs.edit().putInt("normal_brightness", value).apply() }
}

/**
 * Screen policy for the bike, built around a touch panel that wakes the tablet by itself.
 *
 * The Bike+ panel (ilitek) reports KEY_POWER as a tap-to-wake gesture, which can't be turned
 * off without root, and it misfires: the tablet wakes with nobody there, sometimes followed by
 * a ghost contact that stays down for minutes. Three layers deal with that:
 *
 * 1. **Wake-dim.** When the screen goes off, the backlight setting is parked at its minimum, so
 *    a wake-up starts as dark as the panel allows instead of flashing to full. On wake, outside
 *    a ride, brightness ramps toward the rider's normal level over [ScreenGuardConfig.rampSeconds].
 *    A touch the [dev.digitalducktape.openride.core.touch.TouchFilter] accepted snaps it to
 *    normal at once. If no such touch arrives by [ScreenGuardConfig.sleepAtFraction] of the ramp,
 *    the wake was a phantom and the screen goes back to sleep, having never got bright.
 * 2. **Idle clock.** Whenever the screen is on outside a ride (Active or Paused), the screen
 *    sleeps after [ScreenGuardConfig.graceSeconds] without a real touch, whatever the OS timeout
 *    says: ghost contacts count as activity to the OS but not here. Only gestures that ended
 *    within [MAX_REAL_GESTURE_MS] count; a dead-zone touch while the clock runs locks at once
 *    ([onGhostTouch]).
 * 3. **Never under a rider.** Nothing locks during a ride, and nothing locks while another app
 *    is in front, since touches there are invisible here (the OS timeout covers that case).
 *
 * Locking uses `DevicePolicyManager.lockNow()` (device admin with force-lock,
 * [ScreenGuardAdminReceiver]; see [activationCommand]); brightness uses
 * `Settings.System.SCREEN_BRIGHTNESS`, which needs the WRITE_SETTINGS app-op
 * ([brightnessCommand]). With no lock screen set, lock means screen off.
 */
class ScreenGuard(
    private val context: Context,
    private val rideState: StateFlow<RideSessionState>,
    private val store: ScreenGuardStore,
) {
    @Volatile var config: ScreenGuardConfig = store.load(); private set

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val admin = ComponentName(context, ScreenGuardAdminReceiver::class.java)
    private val resolver = context.contentResolver

    private var armedAt: Long = 0L
    private var screenOn = true
    private var started = false

    /** Wake-dim ramp state: 0 when no ramp is running. */
    private var rampStartedAt: Long = 0L
    private var rampTouched = false

    /**
     * True during the wake decision window: MainActivity draws a solid black layer over the UI
     * so a phantom wake shows a black panel at minimum backlight, not a dim home screen.
     */
    private val _veil = MutableStateFlow(false)
    val veil: StateFlow<Boolean> = _veil.asStateFlow()

    /**
     * Storm cool-down. Sleeping during a ghost storm just makes the panel wake the tablet again
     * two seconds later, a blink every few seconds for as long as the fault lasts. After
     * [ScreenGuardConfig.stormCount] phantom wakes inside [ScreenGuardConfig.stormWindowSeconds],
     * the screen instead stays on, veiled black at minimum backlight, for at most
     * [ScreenGuardConfig.coolDownSeconds]; then it tries to sleep again. A real touch or a ride
     * ends the cool-down at once and hands the rider a normal, bright OpenRide. MainActivity holds
     * the screen on while [keepScreenOn] is true.
     */
    private val _keepScreenOn = MutableStateFlow(false)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()
    private val phantomTimes = ArrayDeque<Long>()
    private var coolDownUntil: Long = 0L
    private var lastCoolDownEnd: Long = 0L
    private val inCoolDown: Boolean get() = coolDownUntil != 0L
    private val coolDownRunnable = Runnable { endCoolDown("cool-down over", thenSleep = true) }

    @Volatile var wakes: Int = 0; private set
    @Volatile var locks: Int = 0; private set
    @Volatile var ghostLocks: Int = 0; private set
    @Volatile var rampLocks: Int = 0; private set
    @Volatile var resets: Int = 0; private set
    @Volatile var coolDowns: Int = 0; private set

    private val lockRunnable = Runnable { lockIfStillIdle() }
    private val rampRunnable = object : Runnable { override fun run() = rampTick() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> { screenOn = true; wakes++; onScreenOn() }
                Intent.ACTION_SCREEN_OFF -> { screenOn = false; onScreenOff() }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        scope.launch {
            rideState.collect { state ->
                if (state.inRide) {
                    if (inCoolDown) endCoolDown("ride ${state::class.simpleName}", thenSleep = false)
                    endRamp("ride ${state::class.simpleName}")
                    restoreBrightness("ride ${state::class.simpleName}")
                    disarm("ride ${state::class.simpleName}")
                } else {
                    arm("ride over")
                }
            }
        }
        screenOn = powerManager.isInteractive
        // Crash safety: if the process died with the backlight parked low, bring it back.
        if (screenOn && currentBrightness() <= DIM_BRIGHTNESS && store.normalBrightness > DIM_BRIGHTNESS) {
            restoreBrightness("started with backlight parked")
        }
        arm("started")
        Log.i(TAG, "started: ${status()}")
    }

    val isAdminActive: Boolean get() = dpm.isAdminActive(admin)
    val canWriteBrightness: Boolean get() = Settings.System.canWrite(context)

    /** The adb command that activates the device admin (no root needed). */
    fun activationCommand(): String =
        "adb shell dpm set-active-admin ${context.packageName}/${admin.className}"

    /** The adb command that lets the app set the system brightness (no root needed). */
    fun brightnessCommand(): String = "adb shell appops set ${context.packageName} WRITE_SETTINGS allow"

    fun update(transform: (ScreenGuardConfig) -> ScreenGuardConfig) {
        config = transform(config)
        store.save(config)
        Log.i(TAG, "config: $config")
        if (!config.dimOnWake) endRamp("wake-dim disabled")
        if (config.enabled) arm("config") else disarm("disabled")
    }

    fun status(): String =
        "enabled=${config.enabled} grace=${config.graceSeconds}s dim=${config.dimOnWake} ramp=${config.rampSeconds}s " +
            "sleepAt=${config.sleepAtFraction} admin=$isAdminActive writeSettings=$canWriteBrightness " +
            "brightness=${currentBrightness()} normal=${store.normalBrightness} screenOn=$screenOn " +
            "inRide=${rideState.value.inRide} armed=${armedAt != 0L} ramping=${rampStartedAt != 0L} " +
            "coolDown=${inCoolDown} storm=${config.stormCount}/${config.stormWindowSeconds}s max=${config.coolDownSeconds}s " +
            "wakes=$wakes locks=$locks ghostLocks=$ghostLocks rampLocks=$rampLocks coolDowns=$coolDowns resets=$resets"

    /** A gesture the filter accepted has begun: somebody is here, so give them the light now. */
    fun onTouchDown() {
        if (inCoolDown) { endCoolDown("touch", thenSleep = false); return }
        if (rampStartedAt != 0L) {
            rampTouched = true
            endRamp("touch")
        }
    }

    /** A gesture the filter accepted that ended quickly: restart the idle clock. */
    fun onUserActivity() {
        if (armedAt == 0L) return
        resets++
        arm(null)
    }

    /**
     * A touch inside a dead zone while the clock runs: the panel's own ghost contact, so the
     * screen was woken (or kept on) by nobody. Locks now, with the usual ride and foreground
     * checks.
     */
    fun onGhostTouch() {
        if (inCoolDown) return // expected during a storm; the veil already hides it
        // Only decisive inside the wake decision window, before any real touch: then the wake
        // was the ghost's. Once a rider has touched (veil down), ghosts are merely dropped; the
        // idle clock decides. Locking on every ghost made the tablet unusable during a storm
        // (12 ghost taps a second, 2026-12-13).
        if (rampStartedAt == 0L || rampTouched) return
        if (rideState.value.inRide) return
        if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        Log.i(TAG, "ghost touch in a dead zone ${SystemClock.uptimeMillis() - rampStartedAt}ms after waking")
        handler.removeCallbacks(rampRunnable)
        handler.removeCallbacks(lockRunnable)
        rampStartedAt = 0L
        armedAt = 0L
        ghostLocks++
        phantomLock("ghost touch")
    }

    // ---- phantom wakes and storms --------------------------------------------------------------

    /**
     * The screen was woken by nobody. Normally: back to sleep. In a storm: cool down instead.
     */
    private fun phantomLock(why: String) {
        val now = SystemClock.uptimeMillis()
        val windowMs = config.stormWindowSeconds * 1000L
        phantomTimes.addLast(now)
        while (phantomTimes.isNotEmpty() && now - phantomTimes.first() > windowMs) phantomTimes.removeFirst()
        val stormResumed = lastCoolDownEnd != 0L && now - lastCoolDownEnd < windowMs
        if (phantomTimes.size >= config.stormCount || stormResumed) {
            enterCoolDown(if (stormResumed) "$why right after a cool-down" else "$why, ${phantomTimes.size} phantom wakes in ${config.stormWindowSeconds}s")
            return
        }
        Log.i(TAG, "$why; phantom wake ${phantomTimes.size}/${config.stormCount}, sleeping")
        setBrightness(DIM_BRIGHTNESS)
        runCatching { dpm.lockNow() }.onFailure { Log.w(TAG, "lockNow failed: $it") }
    }

    private fun enterCoolDown(why: String) {
        coolDowns++
        coolDownUntil = SystemClock.uptimeMillis() + config.coolDownSeconds * 1000L
        rampStartedAt = 0L
        armedAt = 0L
        handler.removeCallbacks(rampRunnable)
        handler.removeCallbacks(lockRunnable)
        handler.removeCallbacks(coolDownRunnable)
        _veil.value = true
        setBrightness(DIM_BRIGHTNESS)
        _keepScreenOn.value = true
        handler.postDelayed(coolDownRunnable, config.coolDownSeconds * 1000L)
        Log.i(TAG, "storm cool-down: $why. Staying on, veiled and dark, for up to ${config.coolDownSeconds}s; a real touch opens OpenRide")
    }

    /** Ends a cool-down: [thenSleep] after the bounded time, otherwise for a rider or a ride. */
    private fun endCoolDown(why: String, thenSleep: Boolean) {
        if (!inCoolDown) return
        val held = SystemClock.uptimeMillis() - (coolDownUntil - config.coolDownSeconds * 1000L)
        handler.removeCallbacks(coolDownRunnable)
        coolDownUntil = 0L
        phantomTimes.clear()
        _keepScreenOn.value = false
        if (thenSleep) {
            lastCoolDownEnd = SystemClock.uptimeMillis()
            Log.i(TAG, "cool-down over after ${held / 1000}s; trying to sleep again")
            setBrightness(DIM_BRIGHTNESS)
            runCatching { dpm.lockNow() }.onFailure { Log.w(TAG, "lockNow failed: $it") }
            // The veil stays up until SCREEN_OFF so the UI never flashes before the screen goes.
        } else {
            lastCoolDownEnd = 0L
            _veil.value = false
            restoreBrightness("cool-down ended by $why after ${held / 1000}s")
            Log.i(TAG, "cool-down ended by $why; OpenRide is yours")
            arm("cool-down ended")
        }
    }

    // ---- screen on / off -------------------------------------------------------------------

    private fun onScreenOn() {
        if (inCoolDown) return // the screen is held on during a cool-down; nothing to do
        arm("screen on")
        if (!config.enabled || !config.dimOnWake || !canWriteBrightness) return
        if (rideState.value.inRide) { restoreBrightness("woke during a ride"); return }
        if (store.normalBrightness <= DIM_BRIGHTNESS) return // nothing parked, nothing to ramp
        rampStartedAt = SystemClock.uptimeMillis()
        rampTouched = false
        _veil.value = true
        handler.removeCallbacks(rampRunnable)
        handler.post(rampRunnable)
        Log.i(TAG, "woke dark behind the veil; sleeping in ${windowMs() / 1000f}s without a real touch, " +
            "full brightness (${store.normalBrightness}) on the first real touch")
    }

    private fun onScreenOff() {
        disarm("screen off")
        if (rampStartedAt != 0L) { handler.removeCallbacks(rampRunnable); rampStartedAt = 0L }
        if (inCoolDown) {
            // Something else (power button, OS) turned the screen off mid cool-down.
            handler.removeCallbacks(coolDownRunnable)
            coolDownUntil = 0L
            lastCoolDownEnd = SystemClock.uptimeMillis()
            _keepScreenOn.value = false
            Log.i(TAG, "screen off during cool-down")
        }
        _veil.value = false
        parkBrightness()
    }

    /** The decision window: [ScreenGuardConfig.rampSeconds] x [ScreenGuardConfig.sleepAtFraction]. */
    private fun windowMs(): Long = (config.rampSeconds * 1000L * config.sleepAtFraction).toLong().coerceAtLeast(500L)

    // ---- wake-dim ramp -----------------------------------------------------------------------

    private fun rampTick() {
        if (rampStartedAt == 0L) return
        val elapsed = SystemClock.uptimeMillis() - rampStartedAt
        val inFront = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (elapsed < windowMs()) { handler.postDelayed(rampRunnable, RAMP_STEP_MS); return }
        // Window over with no real touch. In front and idle: a phantom wake, back to sleep with
        // the backlight still at minimum. Otherwise (another app in front, or a ride began) just
        // lift the veil and give the light back; the OS timeout or the ride owns it from here.
        if (!rampTouched && inFront && !rideState.value.inRide && isAdminActive) {
            rampStartedAt = 0L
            rampLocks++
            handler.removeCallbacks(lockRunnable)
            armedAt = 0L
            phantomLock("no real touch within ${windowMs()}ms of waking")
            return
        }
        endRamp("window over")
    }

    private fun endRamp(why: String) {
        handler.removeCallbacks(rampRunnable)
        _veil.value = false
        if (rampStartedAt == 0L) return
        val took = SystemClock.uptimeMillis() - rampStartedAt
        rampStartedAt = 0L
        restoreBrightness("$why after ${took}ms")
    }

    // ---- brightness ----------------------------------------------------------------------------

    private fun currentBrightness(): Int =
        Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)

    private fun setBrightness(value: Int) {
        if (!canWriteBrightness) return
        runCatching { Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, value.coerceIn(DIM_BRIGHTNESS, 255)) }
            .onFailure { Log.w(TAG, "cannot set brightness: $it. ${brightnessCommand()}") }
    }

    /** Remember the rider's level and drop to minimum, so the next wake starts dark. */
    private fun parkBrightness() {
        if (!config.enabled || !config.dimOnWake || !canWriteBrightness) return
        val now = currentBrightness()
        if (now > DIM_BRIGHTNESS) store.normalBrightness = now
        if (store.normalBrightness > DIM_BRIGHTNESS) setBrightness(DIM_BRIGHTNESS)
    }

    private fun restoreBrightness(why: String) {
        if (!canWriteBrightness) return
        val normal = store.normalBrightness
        if (normal > DIM_BRIGHTNESS && currentBrightness() != normal) {
            setBrightness(normal)
            Log.i(TAG, "brightness restored to $normal: $why")
        }
    }

    // ---- idle clock ----------------------------------------------------------------------------

    /** (Re)starts the idle clock when the conditions hold; [why] null for a quiet reset. */
    private fun arm(why: String?) {
        handler.removeCallbacks(lockRunnable)
        if (!config.enabled || !screenOn || rideState.value.inRide) {
            if (armedAt != 0L && why != null) Log.i(TAG, "not arming ($why): ${status()}")
            armedAt = 0L
            return
        }
        if (!isAdminActive) {
            armedAt = 0L
            if (why != null) Log.w(TAG, "cannot arm ($why): device admin not active. ${activationCommand()}")
            return
        }
        armedAt = SystemClock.uptimeMillis()
        handler.postDelayed(lockRunnable, config.graceSeconds * 1000L)
        if (why != null) Log.i(TAG, "idle clock armed ($why): sleeping in ${config.graceSeconds}s without a real touch")
    }

    private fun disarm(why: String) {
        handler.removeCallbacks(lockRunnable)
        if (armedAt == 0L) return
        armedAt = 0L
        Log.i(TAG, "idle clock stopped: $why")
    }

    private fun lockIfStillIdle() {
        if (armedAt == 0L) return
        armedAt = 0L
        if (rideState.value.inRide) { Log.i(TAG, "clock ran out but a ride is on; leaving the screen on"); return }
        if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            Log.i(TAG, "clock ran out but OpenRide is not in front; leaving the screen on")
            arm(null)
            return
        }
        runCatching { dpm.lockNow() }
            .onSuccess { locks++; Log.i(TAG, "no real touch for ${config.graceSeconds}s outside a ride; screen off") }
            .onFailure { Log.w(TAG, "lockNow failed: $it"); arm(null) }
    }

    private val RideSessionState.inRide: Boolean
        get() = this is RideSessionState.Active || this is RideSessionState.Paused

    companion object {
        const val TAG = "ScreenGuard"

        /** Longest press that still counts as a rider (ghost contacts stayed down 41 s and 154 s). */
        const val MAX_REAL_GESTURE_MS = 5_000L

        /** The panel's minimum backlight setting (PowerManager minimum on the Bike+). */
        const val DIM_BRIGHTNESS = 10

        private const val RAMP_STEP_MS = 200L
    }
}
