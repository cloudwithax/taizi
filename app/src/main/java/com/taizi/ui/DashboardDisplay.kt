package com.taizi.ui

import android.app.ActivityOptions
import android.app.Presentation
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taizi.ui.components.BackHoldGate
import com.taizi.ui.screens.Dashboard
import com.taizi.ui.screens.MainViewModel
import com.taizi.ui.screens.NowPlayingScreen
import com.taizi.ui.theme.TaiziTheme
import kotlinx.coroutines.launch

/**
 * The Retroid Pocket Duo's bottom panel. Shows the RG DS dashboard while the
 * launcher runs on the main panel, and the Now Playing guard while a game runs.
 *
 * Taizi is the home app, so it never moves between panels (a home task can't,
 * Android spawns a second copy instead). This window carries the bottom-panel
 * UI on its own.
 *
 * - Dashboard: up only while Taizi is in the foreground. Read-only; never takes
 *   focus, so the controller stays on the launcher. Steps aside when a game
 *   covers Taizi so dual-screen emulators get the panel.
 * - Guard: stays up while the game runs, even with Taizi stopped. Tap the
 *   panel to focus it, then hold Back to leave, which returns home.
 */
class DashboardDisplay(
    private val activity: ComponentActivity,
    private val viewModel: MainViewModel
) : DefaultLifecycleObserver {

    private val displayManager = activity.getSystemService(DisplayManager::class.java)
    private var presentation: BottomPanel? = null
    private var started = false

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    fun attach() {
        if (!DualScreen.isRetroidDuo()) return
        viewModel.setGuardOnBottomPanel(true)
        activity.lifecycle.addObserver(this)
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        activity.lifecycleScope.launch {
            viewModel.nowPlaying.collect { refresh() }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        refresh()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        displayManager.unregisterDisplayListener(listener)
        dismiss()
    }

    private fun refresh() {
        if (activity.isDestroyed) return
        val guard = viewModel.nowPlaying.value != null
        val target = if (started || guard) DualScreen.secondaryDisplay(activity) else null
        val current = presentation
        if (current != null && current.isShowing && current.display.displayId == target?.displayId) {
            current.setInteractive(guard)
            return
        }
        dismiss()
        if (target == null) return
        val panel = BottomPanel(
            activity, target, viewModel,
            onExitGuard = ::exitGuard,
            onTouchedIdle = ::reclaimFocus
        )
        try {
            panel.show()
            panel.setInteractive(guard)
            presentation = panel
        } catch (_: WindowManager.InvalidDisplayException) {
        }
    }

    /**
     * Held Back on the guard: drop it and go back to browsing on the main panel.
     * Relaunching Taizi on display 0 also moves input focus back there; without
     * it the controller stays on the bottom panel (the stock secondary launcher
     * once the guard is gone). Taizi is the top home instance, so this delivers
     * to it rather than spawning a copy.
     */
    private fun exitGuard() {
        presentation?.setInteractive(false)
        viewModel.dismissNowPlaying()
        reclaimFocus()
    }

    /**
     * Touching the bottom panel moves input focus to that display. The dashboard
     * can't hold focus, so it would land on the stock launcher underneath and
     * the controller would drive that instead. Pull focus back to the main panel.
     */
    private fun reclaimFocus() {
        val intent = Intent(activity, activity.javaClass)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
        runCatching { activity.startActivity(intent, options) }
    }

    /**
     * Called from MainActivity.onTopResumedActivityChanged. Losing top focus while
     * the dashboard covers the bottom panel means focus went to the hidden stock
     * launcher there (after a stray touch, or a system dialog that has since
     * closed). Nothing on that panel should own the controller unless the guard
     * is up, so take it back. Skipped when Taizi is stopped: then a game has it.
     */
    fun onTopResumedChanged(isTop: Boolean) {
        if (isTop || !started || viewModel.nowPlaying.value != null) return
        val panel = presentation ?: return
        if (!panel.isShowing) return
        Handler(Looper.getMainLooper()).postDelayed({
            if (started && viewModel.nowPlaying.value == null &&
                !activity.isFinishing && presentation === panel
            ) reclaimFocus()
        }, 300)
    }

    private fun dismiss() {
        presentation?.let { runCatching { it.dismiss() } }
        presentation = null
    }
}

private class BottomPanel(
    activity: ComponentActivity,
    display: Display,
    private val viewModel: MainViewModel,
    private val onExitGuard: () -> Unit,
    private val onTouchedIdle: () -> Unit
) : Presentation(activity, display) {

    private var interactive = false

    // Own lifecycle: the activity stops while a game is in front, which would
    // pause Compose and freeze the guard's timer and hold progress.
    private val owner = PanelOwner()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        owner.create()
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(owner)
            it.setViewTreeViewModelStoreOwner(owner)
            it.setViewTreeSavedStateRegistryOwner(owner)
        }
        setContentView(ComposeView(context).apply {
            setContent {
                TaiziTheme {
                    val playing by viewModel.nowPlaying.collectAsState()
                    val scrapeStatus by viewModel.scrapeStatus.collectAsState()
                    val game = playing
                    if (game != null) {
                        NowPlayingScreen(
                            game = game.game,
                            systemId = game.systemId,
                            systemName = game.systemName,
                            emulatorLabel = game.emulatorLabel,
                            startedAt = game.startedAt,
                            scrapeStatus = scrapeStatus,
                            onExit = onExitGuard
                        )
                    } else {
                        Dashboard(bottomState = viewModel.bottomUiData)
                    }
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        owner.resume()
    }

    override fun onStop() {
        owner.destroy()
        super.onStop()
    }

    /**
     * Dashboard: not focusable, so input stays on the launcher. Guard: focusable,
     * so tapping the panel hands it the Back key for the hold-to-leave.
     */
    fun setInteractive(interactive: Boolean) {
        this.interactive = interactive
        val w = window ?: return
        if (interactive) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        BackHoldGate.consume(event) || super.dispatchKeyEvent(event)

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (!interactive) {
            if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) onTouchedIdle()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }
}

private class PanelOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore = ViewModelStore()
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    fun create() {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    fun resume() { registry.currentState = Lifecycle.State.RESUMED }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}
