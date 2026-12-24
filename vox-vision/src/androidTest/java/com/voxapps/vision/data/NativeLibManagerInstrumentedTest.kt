package com.voxapps.vision.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxapps.nativelibs.NativeLibs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on a real device/emulator, not the JVM — a unit test cannot catch a native-linking
 * regression: a library that needs a symbol no other library exports compiles and passes unit
 * tests cleanly, and throws UnsatisfiedLinkError ("cannot locate symbol") when the real device
 * linker resolves it. NativeLibManager.init() catches that and ends in Status.ERROR, so a genuine
 * regression here fails the assertion on the status.
 */
@RunWith(AndroidJUnit4::class)
class NativeLibManagerInstrumentedTest {

    @Test
    fun essentialNativeLibsLoadSuccessfully() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        NativeLibManager.init(context)
        assertEquals(NativeLibs.Status.READY, NativeLibManager.status.value)
    }
}
