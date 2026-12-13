package com.taizi.ui.companion

import android.app.Presentation
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taizi.ui.screens.MainViewModel

/**
 * Drives a second built-in panel (Retroid Pocket Duo / Duo Lite bottom screen,
 * clamshell handhelds) with a read-only view of whatever is focused on the main
 * screen. The panel never takes input focus, so the controller stays on the
 * main screen. It's torn down whenever Taizi stops, freeing the panel for
 * dual-screen emulators.
 */
class CompanionDisplay(
    private val activity: ComponentActivity,
    private val viewModel: MainViewModel
) : DefaultLifecycleObserver {

    private val displayManager = activity.getSystemService(DisplayManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var presentation: CompanionPresentation? = null
    private var started = false

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    fun attach() = activity.lifecycle.addObserver(this)

    override fun onStart(owner: LifecycleOwner) {
        started = true
        displayManager.registerDisplayListener(listener, handler)
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        displayManager.unregisterDisplayListener(listener)
        dismiss()
    }

    private fun targetDisplay(): Display? = displayManager
        .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF }

    private fun refresh() {
        if (!started || activity.isFinishing) return
        val target = targetDisplay()
        val current = presentation
        if (current != null && current.display.displayId == target?.displayId && current.isShowing) return
        dismiss()
        if (target == null) return
        presentation = CompanionPresentation(activity, target, viewModel).also {
            try {
                it.show()
            } catch (_: WindowManager.InvalidDisplayException) {
                presentation = null
            }
        }
    }

    private fun dismiss() {
        presentation?.let { runCatching { it.dismiss() } }
        presentation = null
    }
}

private class CompanionPresentation(
    private val activity: ComponentActivity,
    display: Display,
    private val viewModel: MainViewModel
) : Presentation(activity, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            // Input stays on the main screen; touches on this panel are ignored.
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(activity)
            it.setViewTreeViewModelStoreOwner(activity)
            it.setViewTreeSavedStateRegistryOwner(activity)
        }
        setContentView(
            ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent { CompanionScreen(viewModel) }
            }
        )
    }
}
