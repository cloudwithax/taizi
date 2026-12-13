package com.taizi.ui.components

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * UI haptics that are also felt on basic vibrators.
 *
 * View.performHapticFeedback(CLOCK_TICK) plays the prebaked TEXTURE_TICK effect,
 * which has no fallback pattern. Handhelds whose vibrator HAL supports no
 * prebaked effects and no compositions (Retroid Pocket Duo / Duo Lite) drop it
 * as "ignored_unsupported", so nothing is felt. The predefined TICK / HEAVY_CLICK
 * effects do have fallback waveforms and play on those vibrators, so use them
 * there. Vibrators that natively support TICK keep the stock View path.
 */
object Haptics {

    /** Selection moved by one step (carousel page, grid cell, scrub detent). */
    fun tick(view: View) =
        play(view, VibrationEffect.EFFECT_TICK, HapticFeedbackConstants.CLOCK_TICK)

    /** A long-press gesture started. */
    fun longPress(view: View) =
        play(view, VibrationEffect.EFFECT_HEAVY_CLICK, HapticFeedbackConstants.LONG_PRESS)

    @Volatile
    private var basicVibrator: Boolean? = null

    private fun play(view: View, effectId: Int, viewConstant: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            view.performHapticFeedback(viewConstant)
            return
        }
        val vibrator = vibrator(view.context)
        if (vibrator == null || !isBasic(vibrator)) {
            view.performHapticFeedback(viewConstant)
            return
        }
        // Direct vibrations skip the View path, so honour the switches it would.
        if (!view.isHapticFeedbackEnabled || !touchFeedbackEnabled(view.context)) return
        val effect = VibrationEffect.createPredefined(effectId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // USAGE_TOUCH: scaled by the user's touch-feedback intensity.
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        } else {
            vibrator.vibrate(effect)
        }
    }

    /** True when the HAL doesn't natively support TICK (it'd drop TEXTURE_TICK too). */
    private fun isBasic(vibrator: Vibrator): Boolean = basicVibrator ?: (
        vibrator.areAllEffectsSupported(VibrationEffect.EFFECT_TICK) !=
            Vibrator.VIBRATION_EFFECT_SUPPORT_YES
        ).also { basicVibrator = it }

    private fun touchFeedbackEnabled(context: Context): Boolean =
        Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0

    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }?.takeIf { it.hasVibrator() }
}
