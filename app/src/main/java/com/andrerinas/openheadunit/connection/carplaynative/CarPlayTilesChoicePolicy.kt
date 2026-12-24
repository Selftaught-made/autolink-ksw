// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative

import android.content.Intent

/**
 * CR7-09: Pure decision rules for returning to live wireless CarPlay when driver tiles are enabled.
 *
 * Bare starts (e.g. KSW Apps drawer) carry no action, no extras, no `FLAG_ACTIVITY_REORDER_TO_FRONT`,
 * and no `FLAG_ACTIVITY_CLEAR_TOP`. Tested by ABSENT flags rather than equality so benign launcher
 * flags (e.g. `FLAG_ACTIVITY_NEW_TASK`, `FLAG_ACTIVITY_RESET_TASK_IF_NEEDED`) still match.
 */
object CarPlayTilesChoicePolicy {

    fun isBareStart(action: String?, hasExtras: Boolean, flags: Int): Boolean =
        action == null &&
            !hasExtras &&
            (flags and (Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_CLEAR_TOP)) == 0

    fun isBareStart(intent: Intent?): Boolean {
        if (intent == null) return false
        val extras = intent.extras
        val hasExtras = extras != null && !extras.isEmpty
        return isBareStart(intent.action, hasExtras, intent.flags)
    }

    fun isIconTap(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)

    fun isHomeKey(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)

    /**
     * Exact CR7-09 rule 4 order (only with driver tiles on):
     * check executiveEnabled, wirelessLive, !tilesChosen, !setupWizardOpen first, then call
     * `raiseCarPlayNative()`, which asks the settings hold and reverse camera hold itself.
     */
    fun shouldRaiseCarPlayOnMainResume(
        executiveEnabled: Boolean,
        wirelessLive: Boolean,
        tilesChosen: Boolean,
        setupWizardOpen: Boolean,
    ): Boolean = executiveEnabled && wirelessLive && !tilesChosen && !setupWizardOpen
}
