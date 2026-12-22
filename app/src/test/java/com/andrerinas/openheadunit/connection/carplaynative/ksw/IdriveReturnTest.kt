// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdriveReturnTest {
    private val policy = IdriveReturnPolicy().apply {
        resumed()
        focus(0, true)
    }

    /** The times of the log of 2026-12-16 13:43. */
    @Test fun homeRightAfterTheReturnBringsTheProjectionBack() {
        policy.focus(12_582, false)
        policy.focus(15_810, true)
        assertTrue(policy.paused(16_174, onPurpose = false))
    }

    @Test fun homeWithoutAVisitToTheCarsScreenIsTheUsers() = assertFalse(policy.paused(60_000, onPurpose = false))

    @Test fun homeLaterIsTheUsers() {
        policy.focus(10_000, false)
        policy.focus(20_000, true)
        assertFalse(policy.paused(22_000, onPurpose = false))
    }

    @Test fun theAppsOwnWayOutStands() {
        policy.focus(10_000, false)
        policy.focus(20_000, true)
        assertFalse(policy.paused(20_100, onPurpose = true))
    }

    @Test fun aShortLossOfFocusIsNoVisit() {
        policy.focus(10_000, false)
        policy.focus(10_300, true)
        assertFalse(policy.paused(10_500, onPurpose = false))
    }

    @Test fun anotherAppInFrontIsNoVisit() {
        assertFalse(policy.paused(10_000, onPurpose = false))
        policy.focus(10_050, false)
        policy.resumed()
        policy.focus(30_000, true)
        assertFalse(policy.paused(30_300, onPurpose = false))
    }

    @Test fun broughtBackTheSecondHomeStands() {
        policy.focus(10_000, false)
        policy.focus(20_000, true)
        assertTrue(policy.paused(20_400, onPurpose = false))
        policy.focus(20_500, false)
        policy.resumed()
        policy.focus(21_100, true)
        assertFalse(policy.paused(21_500, onPurpose = false))
    }
}
