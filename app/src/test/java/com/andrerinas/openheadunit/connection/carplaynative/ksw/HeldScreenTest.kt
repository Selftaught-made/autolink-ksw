// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldScreenTest {
    private val screen = HeldScreen()

    @Test fun carPlayWaitsForTheSettingsToClose() {
        assertTrue(screen.holds(settingsOpen = true))
        assertTrue(screen.release(live = true))
        assertFalse(screen.release(live = true))
    }

    @Test fun withoutSettingsItOpensAtOnce() {
        assertFalse(screen.holds(settingsOpen = false))
        assertFalse(screen.release(live = true))
    }

    @Test fun aSessionThatEndedBehindTheSettingsDoesNotOpen() {
        assertTrue(screen.holds(settingsOpen = true))
        assertFalse(screen.release(live = false))
        assertFalse(screen.release(live = true))
    }
}
