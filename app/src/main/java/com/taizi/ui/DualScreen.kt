package com.taizi.ui

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.taizi.MainActivity

/**
 * Two-display handhelds where Taizi and the game share one Android display
 * stack (Retroid Pocket Duo / Duo Lite: 1080p top panel = display 0, 4:3
 * bottom panel = a presentation display).
 *
 * On the RG DS the emulator already lands on the other panel and Taizi stays
 * visible on its own. Here a launch would cover Taizi, so for parity Taizi
 * hops to the bottom panel with the Now Playing guard and the game takes the
 * main one. Gated by model so the RG DS path is untouched.
 */
object DualScreen {

    // "Retroid Pocket Duo", "Retroid Pocket Duo Lite"
    fun isRetroidDuo(): Boolean =
        Build.MODEL.startsWith("Retroid Pocket Duo", ignoreCase = true)

    /** The panel Taizi's guard should move to, or null when there isn't one. */
    fun guardDisplayId(context: Context): Int? {
        if (!isRetroidDuo()) return null
        return secondaryDisplay(context)?.displayId
    }

    /** The bottom panel: first non-default presentation display that's on. */
    fun secondaryDisplay(context: Context): Display? =
        context.getSystemService(DisplayManager::class.java)
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF }

    /** Moves Taizi's (singleTask) activity to [displayId]. */
    fun moveTaizi(context: Context, displayId: Int) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { context.startActivity(intent, launchOn(displayId)) }
    }

    fun launchOn(displayId: Int) =
        ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
}
