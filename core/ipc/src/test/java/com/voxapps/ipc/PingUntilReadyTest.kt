package com.voxapps.ipc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How often an app is asked while it does not answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class PingUntilReadyTest {

    private suspend fun TestScope.ask(ping: suspend (Long) -> Boolean): Boolean =
        VoxAppsDiscovery.pingUntilReady(30_000, 5_000, now = { currentTime }, ping = ping)

    /** The broadcast goes on at once without an app whose process dies while it starts. */
    @Test
    fun `an app that fails at once is asked about once a second`() = runTest {
        var asked = 0
        val ready = ask {
            check(++asked <= 100) { "asked without a pause" }
            false
        }
        assertFalse(ready)
        assertTrue("asked $asked times", asked in 25..31)
        assertEquals(30_000, currentTime)
    }

    @Test
    fun `an app that is slow to start is found`() = runTest {
        var asked = 0
        assertTrue(ask { timeout -> if (++asked < 3) { delay(timeout); false } else true })
        assertEquals(3, asked)
    }

    @Test
    fun `no attempt runs past the end`() = runTest {
        assertFalse(ask { timeout -> delay(timeout); false })
        assertEquals(30_000, currentTime)
    }
}
