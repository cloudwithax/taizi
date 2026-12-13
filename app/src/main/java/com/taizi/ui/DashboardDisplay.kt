package com.taizi.ui

import android.app.Presentation
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taizi.ui.screens.Dashboard
import com.taizi.ui.screens.MainViewModel
import com.taizi.ui.theme.TaiziTheme

/**
 * Shows the RG DS dashboard on the Retroid Pocket Duo's bottom panel while the
 * launcher runs on the main one. Read-only: it never takes focus or touches.
 *
 * Only up while Taizi is started on the default display. When a game covers
 * Taizi, or the Now Playing guard moves Taizi to the bottom panel, it steps
 * aside so the panel is free for the emulator or the guard.
 */
class DashboardDisplay(
    private val activity: ComponentActivity,
    private val viewModel: MainViewModel
) : DefaultLifecycleObserver {

    private val displayManager = activity.getSystemService(DisplayManager::class.java)
    private var presentation: Presentation? = null
    private var started = false

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    fun attach() {
        if (DualScreen.isRetroidDuo()) activity.lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        started = true
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        displayManager.unregisterDisplayListener(listener)
        dismiss()
    }

    private fun refresh() {
        @Suppress("DEPRECATION")
        val onMain = activity.windowManager.defaultDisplay.displayId == Display.DEFAULT_DISPLAY
        val target = if (started && onMain && !activity.isFinishing) {
            DualScreen.secondaryDisplay(activity)
        } else {
            null
        }
        val current = presentation
        if (current != null && current.isShowing && current.display.displayId == target?.displayId) return
        dismiss()
        if (target == null) return
        val p = DashboardPresentation(activity, target, viewModel)
        try {
            p.show()
            presentation = p
        } catch (_: WindowManager.InvalidDisplayException) {
        }
    }

    private fun dismiss() {
        presentation?.let { runCatching { it.dismiss() } }
        presentation = null
    }
}

private class DashboardPresentation(
    private val activity: ComponentActivity,
    display: Display,
    private val viewModel: MainViewModel
) : Presentation(activity, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(activity)
            it.setViewTreeViewModelStoreOwner(activity)
            it.setViewTreeSavedStateRegistryOwner(activity)
        }
        setContentView(ComposeView(context).apply {
            setContent { TaiziTheme { Dashboard(bottomState = viewModel.bottomUiData) } }
        })
    }
}
