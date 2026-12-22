// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.view.KeyEvent

/**
 * The knob of the car as KSW units report it: a turn comes as up and down keys, one per click, and tilting it up or down
 * as two keys of their own. Left, right and the press are the usual keys.
 */
object KswKnob {
    const val TILT_UP = 691
    const val TILT_DOWN = 692

    /** The key that Android Auto gets for [keyCode] of this unit. */
    fun forAndroidAuto(keyCode: Int): Int = when (keyCode) {
        // These two are what the transport sends on as clicks of the scroll wheel.
        KeyEvent.KEYCODE_DPAD_UP -> KeyEvent.KEYCODE_SOFT_LEFT
        KeyEvent.KEYCODE_DPAD_DOWN -> KeyEvent.KEYCODE_SOFT_RIGHT
        TILT_UP -> KeyEvent.KEYCODE_DPAD_UP
        TILT_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
        else -> keyCode
    }
}
