// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.view.KeyEvent
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswKnob

/**
 * Pure, deterministic BMW iDrive rotary/tilt/D-pad navigation policy for the Executive launcher.
 *
 * On KSW units, turning the iDrive wheel arrives as [KeyEvent.KEYCODE_DPAD_UP]/[KeyEvent.KEYCODE_DPAD_DOWN],
 * while tilting the controller up/down arrives as [KswKnob.TILT_UP]/[KswKnob.TILT_DOWN].
 * Standard Android rotary events ([KeyEvent.KEYCODE_NAVIGATE_PREVIOUS]/[KeyEvent.KEYCODE_NAVIGATE_NEXT])
 * are supported on both KSW and non-KSW units.
 */
object ExecutiveRotaryFocusPolicy {

    enum class Action { NEXT, PREV, LEFT, RIGHT, UP, DOWN, NONE }

    fun resolveAction(keyCode: Int, isKswKnob: Boolean): Action = when (keyCode) {
        KeyEvent.KEYCODE_NAVIGATE_NEXT -> Action.NEXT
        KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> Action.PREV
        KswKnob.TILT_UP -> Action.UP
        KswKnob.TILT_DOWN -> Action.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> Action.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Action.RIGHT
        KeyEvent.KEYCODE_DPAD_UP -> if (isKswKnob) Action.PREV else Action.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> if (isKswKnob) Action.NEXT else Action.DOWN
        else -> Action.NONE
    }

    /**
     * Clamped linear stepping (BMW iDrive stops at the ends rather than wrapping invisibly).
     * When [currentIndex] is outside `0 until count` (e.g. entering from touch mode), lands on [defaultIndex].
     */
    fun stepLinear(currentIndex: Int, count: Int, forward: Boolean, defaultIndex: Int = 0): Int {
        if (count <= 0) return -1
        if (currentIndex !in 0 until count) return defaultIndex.coerceIn(0, count - 1)
        return if (forward) (currentIndex + 1).coerceAtMost(count - 1)
        else (currentIndex - 1).coerceAtLeast(0)
    }

    fun defaultTileIndex(activeTileIndex: Int, tileCount: Int): Int =
        if (tileCount <= 0) -1 else if (activeTileIndex in 0 until tileCount) activeTileIndex else 0

    /** CR7-15: knob press / confirm keys that wake a hidden highlight before firing a click. */
    fun isKnobPressKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
}
