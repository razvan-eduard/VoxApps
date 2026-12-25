package com.voxapps.llamacpp

import com.voxapps.logging.Logger
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/** No JVM has a libllama.so to load, so here the loader always takes the way of a load that fails. */
class LibLlamaTest {

    @Before
    fun setup() {
        mockkObject(Logger)
        every { Logger.log(any(), any()) } returns Unit
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `a packed library that does not load is logged with the reason of the linker`() {
        assertFalse(LibLlama.load(null))

        verify { Logger.log(match { "no llama in java.library.path" in it }, any()) }
    }
}
