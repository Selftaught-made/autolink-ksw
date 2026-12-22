// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/** A CarPlay screen that must not cover the settings. It opens when they close, if its session still runs. */
class HeldScreen {
    private var held = false

    /** True when the screen stays away for now. */
    fun holds(settingsOpen: Boolean): Boolean {
        held = settingsOpen
        return settingsOpen
    }

    /** The settings closed. True when the screen opens now. */
    fun release(live: Boolean): Boolean = (held && live).also { held = false }
}
