package com.voxapps.commander

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxapps.commander.data.remote.NativeLibManager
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
 * regression here fails the assertion on the status. It loads the libraries that NativeLibManager
 * lists and no other. libonnxruntime4j_jni.so is not among them, so an onnxruntime-android version
 * that does not match the packed runtime passes here: `vox check pairing` finds that one, and
 * docs/BUILD_TIME_DEPENDENCIES.md's onnxruntime-android section says which versions have to match.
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
