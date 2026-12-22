// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class KswKnobTest {
    @Test
    fun `a turn of the knob reaches Android Auto as a turn, a tilt as a tilt`() {
        assertEquals(KeyEvent.KEYCODE_SOFT_LEFT, KswKnob.forAndroidAuto(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(KeyEvent.KEYCODE_SOFT_RIGHT, KswKnob.forAndroidAuto(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, KswKnob.forAndroidAuto(KswKnob.TILT_UP))
        assertEquals(KeyEvent.KEYCODE_DPAD_DOWN, KswKnob.forAndroidAuto(KswKnob.TILT_DOWN))
    }

    @Test
    fun `every other key stays what it is`() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_NEXT)) {
            assertEquals(key, KswKnob.forAndroidAuto(key))
        }
    }
}
