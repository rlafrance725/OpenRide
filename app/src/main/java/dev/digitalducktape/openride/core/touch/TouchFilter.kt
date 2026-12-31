package dev.digitalducktape.openride.core.touch

import android.content.Context
import android.util.Log
import android.view.MotionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A rectangle of screen pixels (window coordinates, 1920x1080 landscape on the bike) whose
 * touches are dropped before they reach the UI.
 */
data class DeadZone(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
    override fun toString() = "$left,$top,$right,$bottom"

    companion object {
        /** Parses `left,top,right,bottom`; null when malformed. */
        fun parse(text: String): DeadZone? {
            val parts = text.trim().split(',').map { it.trim().toIntOrNull() ?: return null }
            if (parts.size != 4) return null
            return DeadZone(parts[0], parts[1], parts[2], parts[3])
        }
    }
}

/**
 * Touch filtering and diagnostics (phantom-touch investigation on the Bike+ tablet).
 *
 * - [log]: every pointer down and up goes to logcat under [TouchFilter.TAG] with position,
 *   contact size, pressure, tool type and duration, so phantom touches can be told apart from
 *   real ones.
 * - [deadZones]: a pointer that lands inside one is dropped.
 * - [minTouchMajor] / [minPressure]: a pointer whose first contact is smaller or lighter than
 *   this is dropped. `0` disables the check.
 */
data class TouchFilterConfig(
    val log: Boolean = false,
    val deadZones: List<DeadZone> = emptyList(),
    val minTouchMajor: Float = 0f,
    val minPressure: Float = 0f,
) {
    val zonesText: String get() = deadZones.joinToString(";")

    companion object {
        fun parseZones(text: String): List<DeadZone> =
            text.split(';').filter { it.isNotBlank() }.mapNotNull(DeadZone::parse)
    }
}

interface TouchFilterStore {
    fun load(): TouchFilterConfig
    fun save(config: TouchFilterConfig)
}

class SharedPrefsTouchFilterStore(context: Context) : TouchFilterStore {
    private val prefs = context.getSharedPreferences("touch_filter", Context.MODE_PRIVATE)

    override fun load() = TouchFilterConfig(
        log = prefs.getBoolean(KEY_LOG, false),
        deadZones = TouchFilterConfig.parseZones(prefs.getString(KEY_ZONES, "") ?: ""),
        minTouchMajor = prefs.getFloat(KEY_MIN_MAJOR, 0f),
        minPressure = prefs.getFloat(KEY_MIN_PRESSURE, 0f),
    )

    override fun save(config: TouchFilterConfig) {
        prefs.edit()
            .putBoolean(KEY_LOG, config.log)
            .putString(KEY_ZONES, config.zonesText)
            .putFloat(KEY_MIN_MAJOR, config.minTouchMajor)
            .putFloat(KEY_MIN_PRESSURE, config.minPressure)
            .apply()
    }

    private companion object {
        const val KEY_LOG = "log"
        const val KEY_ZONES = "zones"
        const val KEY_MIN_MAJOR = "min_major"
        const val KEY_MIN_PRESSURE = "min_pressure"
    }
}

/** What the activity should do with one incoming event. */
class FilterResult(
    /** The event to dispatch: the original, a synthetic one (see [synthetic]), or null to consume. */
    val event: MotionEvent?,
    /** True when [event] was built here and must be recycled after dispatch. */
    val synthetic: Boolean,
    /** A real (accepted) gesture began with this event. */
    val realDown: Boolean,
    /** A real gesture ended with this event, after this many ms; null otherwise. */
    val realUpDurationMs: Long?,
)

/**
 * Sits in `Activity.dispatchTouchEvent`. Pointers are judged one by one when they land: a
 * pointer in a dead zone (or too small or too light) is a ghost and never reaches the UI;
 * every other pointer does.
 *
 * Why per pointer and not per gesture: the Bike+ panel's ghost contact fires many times a
 * second, and at times stays down for minutes. Android folds a rider's finger that lands
 * meanwhile into the same gesture as a second pointer. Judging the gesture as a whole made
 * the tablet unresponsive for as long as the ghost was active (2026-12-13). So when a
 * gesture mixes ghost and real pointers, the ghost pointers are cut out and the UI is handed
 * a rebuilt event stream that contains only the real ones, with its own DOWN and UP, as if
 * the ghost were not there.
 */
class TouchFilter(
    private val store: TouchFilterStore,
    /** Called when a pointer is dropped for landing inside a dead zone: a known ghost spot. */
    private val onZoneDrop: () -> Unit = {},
) {
    private val _config = MutableStateFlow(store.load())
    val config: StateFlow<TouchFilterConfig> = _config.asStateFlow()

    /** Pointers seen / dropped since process start, for the status line. */
    @Volatile var seen: Long = 0; private set
    @Volatile var dropped: Long = 0; private set

    private val ghostIds = HashSet<Int>()
    private val realIds = HashSet<Int>()
    private val downTimes = HashMap<Int, Long>()
    private var realDownTime = 0L
    private var rebuilding = false
    private var pointerNumber = 0L

    private val props = Array(MAX_POINTERS) { MotionEvent.PointerProperties() }
    private val coords = Array(MAX_POINTERS) { MotionEvent.PointerCoords() }

    fun update(transform: (TouchFilterConfig) -> TouchFilterConfig) {
        val next = transform(_config.value)
        _config.value = next
        store.save(next)
        Log.i(TAG, "config: $next")
    }

    fun status(): String {
        val c = _config.value
        return "log=${c.log} zones=[${c.zonesText}] minMajor=${c.minTouchMajor} " +
            "minPressure=${c.minPressure} seen=$seen dropped=$dropped"
    }

    fun filter(ev: MotionEvent): FilterResult {
        val c = _config.value
        val action = ev.actionMasked
        val idx = ev.actionIndex
        val id = ev.getPointerId(idx)
        var realDown = false
        var realUpDuration: Long? = null

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (action == MotionEvent.ACTION_DOWN) reset()
                seen++
                pointerNumber++
                downTimes[id] = ev.eventTime
                val reason = dropReason(ev, idx, c)
                if (reason != null) {
                    dropped++
                    ghostIds += id
                    if (c.log) Log.i(TAG, "DROP($reason) ${describe(ev, idx)}")
                    if (reason.startsWith("zone")) onZoneDrop()
                } else {
                    if (realIds.isEmpty()) { realDownTime = ev.eventTime; realDown = true }
                    realIds += id
                    if (c.log) Log.i(TAG, "DOWN ${describe(ev, idx)}")
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val dur = ev.eventTime - (downTimes[id] ?: ev.downTime)
                val ghost = id in ghostIds
                if (c.log) Log.i(TAG, "UP dur=${dur}ms ${describe(ev, idx)}${if (ghost) " (dropped)" else ""}")
                if (!ghost && realIds.size == 1 && id in realIds) realUpDuration = ev.eventTime - realDownTime
            }
            MotionEvent.ACTION_CANCEL -> if (c.log) Log.i(TAG, "CANCEL ${describe(ev, 0)}")
        }

        val result = build(ev, action, idx, id, realDown, realUpDuration)

        // Bookkeeping after the event is built: lifted pointers leave the sets.
        when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> reset()
            MotionEvent.ACTION_POINTER_UP -> { ghostIds -= id; realIds -= id; downTimes -= id }
        }
        return result
    }

    private fun build(ev: MotionEvent, action: Int, idx: Int, id: Int, realDown: Boolean, realUp: Long?): FilterResult {
        // Fast path: nothing ghostly in this gesture so far, pass the event through untouched.
        if (ghostIds.isEmpty() && !rebuilding) return FilterResult(ev, false, realDown, realUp)
        rebuilding = true

        // The real pointers this event is about. For a lift, the lifting pointer is still part
        // of the event (that is how Android reports POINTER_UP), so include it.
        val realIdx = (0 until ev.pointerCount).filter { ev.getPointerId(it) !in ghostIds }
        if (realIdx.isEmpty()) return FilterResult(null, false, false, null)

        val actingIsGhost = id in ghostIds
        val n = realIdx.size.coerceAtMost(MAX_POINTERS)
        val outAction: Int = when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                if (actingIsGhost) {
                    // A ghost joined a real gesture: the real pointers did not change.
                    if (realIds.isEmpty()) return FilterResult(null, false, false, null)
                    MotionEvent.ACTION_MOVE
                } else if (n == 1) {
                    MotionEvent.ACTION_DOWN
                } else {
                    MotionEvent.ACTION_POINTER_DOWN or (realIdx.indexOf(idx) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                if (actingIsGhost) {
                    if (realIds.isEmpty()) return FilterResult(null, false, false, null)
                    MotionEvent.ACTION_MOVE
                } else if (n == 1) {
                    MotionEvent.ACTION_UP
                } else {
                    MotionEvent.ACTION_POINTER_UP or (realIdx.indexOf(idx) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                }
            MotionEvent.ACTION_CANCEL -> MotionEvent.ACTION_CANCEL
            else -> MotionEvent.ACTION_MOVE
        }
        for ((k, i) in realIdx.take(n).withIndex()) {
            ev.getPointerProperties(i, props[k])
            ev.getPointerCoords(i, coords[k])
        }
        val out = MotionEvent.obtain(
            realDownTime, ev.eventTime, outAction, n, props, coords,
            ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision,
            ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
        )
        return FilterResult(out, true, realDown, realUp)
    }

    private fun reset() {
        ghostIds.clear()
        realIds.clear()
        downTimes.clear()
        rebuilding = false
    }

    private fun dropReason(ev: MotionEvent, idx: Int, c: TouchFilterConfig): String? {
        val x = ev.getX(idx)
        val y = ev.getY(idx)
        c.deadZones.firstOrNull { it.contains(x, y) }?.let { return "zone $it" }
        if (c.minTouchMajor > 0f && ev.getTouchMajor(idx) < c.minTouchMajor) return "major<${c.minTouchMajor}"
        if (c.minPressure > 0f && ev.getPressure(idx) < c.minPressure) return "pressure<${c.minPressure}"
        return null
    }

    private fun describe(ev: MotionEvent, idx: Int): String {
        val i = idx.coerceIn(0, ev.pointerCount - 1)
        return "#$pointerNumber x=%.0f y=%.0f major=%.1f minor=%.1f pressure=%.2f size=%.3f tool=%d id=%d pointers=%d dev=%d".format(
            ev.getX(i), ev.getY(i), ev.getTouchMajor(i), ev.getTouchMinor(i),
            ev.getPressure(i), ev.getSize(i), ev.getToolType(i), ev.getPointerId(i),
            ev.pointerCount, ev.deviceId,
        )
    }

    companion object {
        const val TAG = "TouchDebug"
        private const val MAX_POINTERS = 10
    }
}
