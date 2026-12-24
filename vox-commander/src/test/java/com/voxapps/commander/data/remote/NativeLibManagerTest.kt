package com.voxapps.commander.data.remote

import com.voxapps.commander.BuildConfig
import com.voxapps.nativelibs.NativeLibs
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * A debug build packs every library in both DLC modes, so whichever mode `voxDlc` asks for,
 * [NativeLibManager] has to load them from the APK and download nothing.
 *
 * The mode is a compile-time constant, so a run covers the one mode it was built with: the default
 * run covers `minimal`, and `-PvoxDlc=full` covers the mode in which release builds leave the
 * libraries out.
 */
class NativeLibManagerTest {

    @Test
    fun `a debug build treats the libraries it packs as bundled`() {
        // A release build in `full` leaves the libraries out, so it rightly reports `full`.
        assumeTrue(BuildConfig.DEBUG)

        val bundled = NativeLibs::class.java.getDeclaredField("bundled")
            .apply { isAccessible = true }
            .getBoolean(NativeLibManager)

        assertTrue(
            "this build packs ${NativeLibManager.libs} but does not treat them as bundled: " +
                "BuildConfig.DLC_MODE is \"${BuildConfig.DLC_MODE}\"",
            bundled
        )
    }
}
