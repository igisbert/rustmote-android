package com.rustmote.android

import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Pads a root view with the system-bar insets. Needed because targetSdk 35
 * enforces edge-to-edge on Android 15+, so the old decorFits opt-out no
 * longer keeps content out from under the status/navigation bars.
 * Keeps whatever padding the layout already declared (e.g. 16dp margins).
 */
fun View.applySystemBarsPadding() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    val baseLeft = paddingLeft
    val baseTop = paddingTop
    val baseRight = paddingRight
    val baseBottom = paddingBottom
    setOnApplyWindowInsetsListener { view, insets ->
        val bars = insets.getInsets(WindowInsets.Type.systemBars())
        view.setPadding(
            baseLeft + bars.left,
            baseTop + bars.top,
            baseRight + bars.right,
            baseBottom + bars.bottom
        )
        insets
    }
}
