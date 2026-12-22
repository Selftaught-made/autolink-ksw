// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.30 (I-6): the note never says the head unit lowered music it cannot lower. */
class PromptDuckNoteTest {
    @Test fun withoutStaticFocusOnlyThePhoneCanLowerTheMusic() {
        val line = PromptDuckNote.line(musicPlaying = true, staticAudioFocus = false)
        assertTrue(line, "not lowered by this head unit" in line && "only the phone" in line)
    }

    @Test fun withStaticFocusTheMixerLowersIt() {
        val line = PromptDuckNote.line(musicPlaying = true, staticAudioFocus = true)
        assertTrue(line, "lowered by this head unit's mixer" in line)
    }

    @Test fun withoutMusicNothingIsSaidAboutLowering() {
        val line = PromptDuckNote.line(musicPlaying = false, staticAudioFocus = true)
        assertTrue(line, "no music" in line && "lowered" !in line)
    }
}
