package com.voxapps.ipc

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a stored request goes out again. It goes to Commander, on this phone. */
class RetryConditionTest {

    @Test
    fun `a model on the device answers without a network`() = runTest {
        assertTrue(canBeAnswered(online = false) { true })
    }

    @Test
    fun `a remote model does not`() = runTest {
        assertFalse(canBeAnswered(online = false) { false })
    }

    @Test
    fun `with a network nobody is asked which it is`() = runTest {
        assertTrue(canBeAnswered(online = true) { error("asked") })
    }
}
