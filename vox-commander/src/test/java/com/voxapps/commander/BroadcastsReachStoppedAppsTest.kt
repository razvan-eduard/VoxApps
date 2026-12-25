package com.voxapps.commander

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * A satellite that was force-stopped, or installed and never opened, receives a broadcast only if
 * the sender asks for that, and nobody learns when it did not. `voxBroadcast` asks for it, so no
 * intent of the bus is built here by hand.
 *
 * Checked against the source, since the senders need a live Context, a container and a broadcast.
 */
class BroadcastsReachStoppedAppsTest {

    @Test
    fun `every broadcast to a satellite starts from the shared helper`() {
        val sources = listOf("src/main/java", "vox-commander/src/main/java").map(::File).first { it.exists() }
        val byHand = sources.walkTopDown()
            .filter { it.extension == "kt" }
            .filter { Regex("""\bIntent\(\s*VoxIpc\.ACTION_""").containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()

        assertEquals(emptyList<String>(), byHand)
    }
}
