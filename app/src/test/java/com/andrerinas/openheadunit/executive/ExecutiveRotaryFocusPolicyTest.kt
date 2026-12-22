// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.view.KeyEvent
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswKnob
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Deterministic unit tests for [ExecutiveRotaryFocusPolicy] covering BMW KSW iDrive rotary/tilt
 * mapping, non-KSW D-pad fallback, clamped linear stepping, and default tile selection.
 */
class ExecutiveRotaryFocusPolicyTest {

    @Test
    fun `KSW knob maps wheel turns to PREV NEXT and tilts to UP DOWN`() {
        assertEquals(ExecutiveRotaryFocusPolicy.Action.PREV, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_UP, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NEXT, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_DOWN, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.UP, ExecutiveRotaryFocusPolicy.resolveAction(KswKnob.TILT_UP, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.DOWN, ExecutiveRotaryFocusPolicy.resolveAction(KswKnob.TILT_DOWN, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.LEFT, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_LEFT, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.RIGHT, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_RIGHT, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.PREV, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_NAVIGATE_PREVIOUS, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NEXT, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_NAVIGATE_NEXT, isKswKnob = true))
    }

    @Test
    fun `non-KSW D-pad preserves UP DOWN while leaving click back and volume unhandled`() {
        assertEquals(ExecutiveRotaryFocusPolicy.Action.UP, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_UP, isKswKnob = false))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.DOWN, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_DOWN, isKswKnob = false))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.PREV, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_NAVIGATE_PREVIOUS, isKswKnob = false))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NEXT, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_NAVIGATE_NEXT, isKswKnob = false))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NONE, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_DPAD_CENTER, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NONE, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_BACK, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NONE, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_VOLUME_UP, isKswKnob = true))
        assertEquals(ExecutiveRotaryFocusPolicy.Action.NONE, ExecutiveRotaryFocusPolicy.resolveAction(KeyEvent.KEYCODE_VOLUME_DOWN, isKswKnob = true))
    }

    @Test
    fun `stepLinear enters at defaultIndex from unfocused and clamps at both ends`() {
        assertEquals(-1, ExecutiveRotaryFocusPolicy.stepLinear(0, count = 0, forward = true))
        assertEquals(1, ExecutiveRotaryFocusPolicy.stepLinear(-1, count = 4, forward = true, defaultIndex = 1))
        assertEquals(1, ExecutiveRotaryFocusPolicy.stepLinear(-1, count = 4, forward = false, defaultIndex = 1))
        assertEquals(3, ExecutiveRotaryFocusPolicy.stepLinear(99, count = 4, forward = true, defaultIndex = 99))
        assertEquals(0, ExecutiveRotaryFocusPolicy.stepLinear(0, count = 4, forward = false))
        assertEquals(1, ExecutiveRotaryFocusPolicy.stepLinear(0, count = 4, forward = true))
        assertEquals(2, ExecutiveRotaryFocusPolicy.stepLinear(3, count = 4, forward = false))
        assertEquals(3, ExecutiveRotaryFocusPolicy.stepLinear(3, count = 4, forward = true))
    }

    @Test
    fun `defaultTileIndex prefers active target tile else falls back to first or none`() {
        assertEquals(-1, ExecutiveRotaryFocusPolicy.defaultTileIndex(activeTileIndex = 0, tileCount = 0))
        assertEquals(1, ExecutiveRotaryFocusPolicy.defaultTileIndex(activeTileIndex = 1, tileCount = 2))
        assertEquals(0, ExecutiveRotaryFocusPolicy.defaultTileIndex(activeTileIndex = -1, tileCount = 2))
        assertEquals(0, ExecutiveRotaryFocusPolicy.defaultTileIndex(activeTileIndex = 5, tileCount = 2))
    }
}
