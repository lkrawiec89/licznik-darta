package pl.licznikdarta

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.runtime.compositionLocalOf

/** Czy klawisze i zdarzenia w grze mają wibrować (z ustawień). */
val LocalVibration = compositionLocalOf { true }

object Haptics {
    private fun vibrator(ctx: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    /** Krótkie stuknięcie przy wpisaniu lotki. */
    fun tap(ctx: Context) = vibrate(ctx, longArrayOf(0, 15), intArrayOf(0, 120))

    /** Wyraźny podwójny impuls przy przedupieniu. */
    fun bust(ctx: Context) = vibrate(ctx, longArrayOf(0, 120, 80, 120), intArrayOf(0, 255, 0, 255))

    /** Dłuższy impuls przy zamknięciu lega. */
    fun checkout(ctx: Context) = vibrate(ctx, longArrayOf(0, 300), intArrayOf(0, 200))

    private fun vibrate(ctx: Context, timings: LongArray, amplitudes: IntArray) {
        val v = vibrator(ctx) ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(timings, -1)
            }
        } catch (_: Exception) {
        }
    }
}
