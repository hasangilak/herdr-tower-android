package dev.herdertower.phone.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/** What the hand feels, so an answer needs no second look. Android leaves it out where the user turned touch feedback off. */
enum class Feel {
    /** An answer was taken. */
    Taken,
    /** It was taken back. */
    Back,
    /** It didn't go in. */
    Wrong,
}

@Composable
fun rememberFeel(): (Feel) -> Unit {
    val view = LocalView.current
    return remember(view) {
        { f ->
            view.performHapticFeedback(
                when (f) {
                    Feel.Taken -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                    Feel.Back -> HapticFeedbackConstants.CLOCK_TICK
                    Feel.Wrong -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
                },
            )
        }
    }
}
