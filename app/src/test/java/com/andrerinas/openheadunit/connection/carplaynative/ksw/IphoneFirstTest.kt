// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IphoneFirstTest {
    @Test fun anIphoneEndsTheExchangeAndItsCleanupHasRun() = runBlocking {
        var iphone = false
        var claimHeld = true
        val took = withTimeout(5_000) {
            IphoneFirst.serve({ iphone }) {
                try { iphone = true; awaitCancellation() } finally { claimHeld = false }
            }
        }
        assertTrue(took)
        assertFalse(claimHeld)
    }

    @Test fun anExchangeWithoutAnIphoneRunsToItsEnd() = runBlocking {
        var done = false
        val took = withTimeout(5_000) { IphoneFirst.serve({ false }) { delay(120); done = true } }
        assertFalse(took)
        assertTrue(done)
    }

    @Test fun aFailureOfTheExchangeIsPassedOn() = runBlocking {
        val failure = runCatching { withTimeout(5_000) { IphoneFirst.serve({ false }) { throw IOException("gone") } } }
        assertTrue(failure.exceptionOrNull() is IOException)
    }
}
