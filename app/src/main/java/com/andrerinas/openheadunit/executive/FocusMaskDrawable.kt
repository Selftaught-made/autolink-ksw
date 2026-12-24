// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.graphics.drawable.Drawable
import androidx.appcompat.graphics.drawable.DrawableWrapperCompat

/**
 * CR7-15: Drawing-only focus mask wrapping selector backgrounds on Executive launcher controls.
 * Strips [android.R.attr.state_focused] from the drawable state whenever [isFocusHidden] is true,
 * hiding the focus ring visually after 8 s of knob inactivity without EVER calling `clearFocus()`.
 */
internal class FocusMaskDrawable(
    wrapped: Drawable,
    private val isFocusHidden: () -> Boolean,
) : DrawableWrapperCompat(wrapped) {

    override fun setState(stateSet: IntArray): Boolean {
        val effective = if (isFocusHidden()) {
            var hasFocused = false
            for (s in stateSet) {
                if (s == android.R.attr.state_focused) {
                    hasFocused = true
                    break
                }
            }
            if (hasFocused) {
                val filtered = IntArray(stateSet.size - 1)
                var out = 0
                for (s in stateSet) {
                    if (s != android.R.attr.state_focused) {
                        filtered[out++] = s
                    }
                }
                filtered
            } else {
                stateSet
            }
        } else {
            stateSet
        }
        return super.setState(effective)
    }
}
