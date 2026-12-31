package dev.digitalducktape.openride

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.digitalducktape.openride.core.ride.RideSessionState
import dev.digitalducktape.openride.core.screen.ScreenGuard
import dev.digitalducktape.openride.ui.navigation.OpenRideNavHost
import dev.digitalducktape.openride.ui.theme.OpenRideTheme
import dev.digitalducktape.openride.ui.designsystem.riderAccent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import dev.digitalducktape.openride.ui.music.LocalNowPlaying
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The activity for the whole Compose app (per project scaffold ticket). All screens are
 * destinations within [OpenRideNavHost] rather than separate Activities; the one exception is
 * the mini-games host (`games.GameHostActivity`), which embeds the Godot engine.
 *
 * The [AppContainer] and the app-wide startup (auto-backup, update check, heart-rate manager)
 * belong to [OpenRideApplication], so they are shared with the games host and run once per
 * process rather than once per activity instance.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hideSystemBars()

        // As the tablet's home screen (launched through HomeLauncherAlias), Back at the root
        // destination must not finish the activity: that would uncover whatever task sits
        // beneath, on the bike usually the stock Peloton app. Registered before setContent so
        // the NavHost's own back callbacks take priority while there is something to pop.
        if (intent?.hasCategory(Intent.CATEGORY_HOME) == true) {
            onBackPressedDispatcher.addCallback(this) { /* home screen: swallow Back at root */ }
        }

        // The WebView class player can make the system re-show the bars on its first video
        // play (media playback tickles the system UI without any window-focus change, so
        // onWindowFocusChanged never fires) — leaving the nav bar parked over the metrics
        // bar. Watching the insets catches every "bars became visible" path and re-hides.
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.systemBars())) hideSystemBars()
            insets
        }

        // PRD P0-10: keep the screen on for the duration of an active ride, and let normal
        // display timeout resume the instant it isn't. Driven from the activity (rather than
        // a screen-local effect) so the flag can't be left dangling by screen
        // navigation/recomposition while a ride is still active.
        // Fork: Paused counts too. The bike's OS timeout is short (45 s), and a ride that
        // auto-paused because the rider stopped pedaling must not go dark under them.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    appContainer.rideSessionManager.state,
                    appContainer.screenGuard.keepScreenOn,
                ) { state, guardHold ->
                    state is RideSessionState.Active || state is RideSessionState.Paused || guardHold
                }.collect { active ->
                    if (active) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }

        setContent {
            // The UI colour is the active rider's avatar colour (riderAccent), lime before one is picked.
            val rider by appContainer.activeProfile.collectAsState()
            OpenRideTheme(accent = riderAccent(rider?.avatarColor)) {
                CompositionLocalProvider(LocalNowPlaying provides appContainer.nowPlaying) {
                    Box(Modifier.fillMaxSize()) {
                        OpenRideNavHost(appContainer = appContainer)
                        // Wake veil (core/screen): solid black over everything during the
                        // wake decision window, so a phantom wake shows nothing. It swallows
                        // the touch that lifts it; dispatchTouchEvent has already told the
                        // guard about that touch.
                        val veil by appContainer.screenGuard.veil.collectAsState()
                        if (veil) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(Color.Black)
                                    .pointerInput(Unit) {
                                        awaitPointerEventScope { while (true) awaitPointerEvent() }
                                    },
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * The Games hub's invariant (spec §10): no games visit stays live while the rider is in the
     * app. A rider who left games by Home or back without Exit gets the visit saved now, just
     * as Exit would (the summary follows through `VisitNavigator`); the next Enter Games starts
     * a new visit.
     */
    override fun onResume() {
        super.onResume()
        appContainer.gameVisitManager.endIfLive("app_resumed")
    }

    /**
     * Phantom-touch defences (core/touch, core/screen): the filter logs and may swallow a
     * gesture; a gesture it lets through counts as real activity for the screen guard.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val r = appContainer.touchFilter.filter(ev)
        // A real touch beginning is enough to end the wake veil or a storm cool-down (the rider
        // wants light now); the idle clock is stricter: a real gesture that ended quickly. The
        // Bike+ ghost contacts can stay down for minutes, so long presses don't count.
        if (r.realDown) appContainer.screenGuard.onTouchDown()
        r.realUpDurationMs?.let { if (it <= ScreenGuard.MAX_REAL_GESTURE_MS) appContainer.screenGuard.onUserActivity() }
        val out = r.event ?: return true
        return try {
            super.dispatchTouchEvent(out)
        } finally {
            if (r.synthetic) out.recycle()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Bars can be restored by the system (dialogs, app switches); re-hide whenever the
        // window regains focus so the app stays truly full-screen on the bike.
        if (hasFocus) hideSystemBars()
    }

    /**
     * Full-screen kiosk mode: the tablet's OS navigation bar otherwise overlays the app's
     * own bottom UI (the in-ride metrics bar especially — the app is edge-to-edge and
     * deliberately doesn't inset for a bar the rider never needs mid-ride). Immersive
     * sticky: a swipe from the screen edge shows the system bars transiently, over the
     * app, then they auto-hide again.
     */
    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
