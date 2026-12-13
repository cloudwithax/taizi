package com.taizi.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

/**
 * Retroid Pocket Duo / Duo Lite: 1080p top panel = display 0, 4:3 bottom
 * panel = a presentation display. Gated by model so the RG DS is untouched.
 */
object DualScreen {

    // "Retroid Pocket Duo", "Retroid Pocket Duo Lite"
    fun isRetroidDuo(): Boolean =
        Build.MODEL.startsWith("Retroid Pocket Duo", ignoreCase = true)

    /** The bottom panel: first non-default presentation display that's on. */
    fun secondaryDisplay(context: Context): Display? =
        context.getSystemService(DisplayManager::class.java)
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF }
}
