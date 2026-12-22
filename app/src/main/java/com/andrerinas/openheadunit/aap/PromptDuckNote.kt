// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.aap

/**
 * 0.30 (I-6): one line as each Android Auto navigation prompt starts, saying who lowers the music under it. With
 * Static Audio Focus on, the head unit's shared mixer does (its ducking envelope). With it off, every channel plays on
 * its own and the head unit lowers nothing: only the phone can, by ducking its own music before sending it. Whether
 * the phone did is not visible here. The phone sends no focus request per prompt (the 0.29 parked test: only the
 * prompt's Media Start and Stop), so this is the one place a prompt shows.
 */
internal object PromptDuckNote {
    fun line(musicPlaying: Boolean, staticAudioFocus: Boolean): String =
        "AapAudio: navigation prompt starts, " + when {
            !musicPlaying -> "no music on the media channel"
            staticAudioFocus -> "music on the media channel is lowered by this head unit's mixer (Static Audio Focus on)"
            else -> "music on the media channel is not lowered by this head unit (Static Audio Focus off); only the phone can lower it"
        }
}
