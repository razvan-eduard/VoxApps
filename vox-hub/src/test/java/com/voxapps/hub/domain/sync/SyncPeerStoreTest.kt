package com.voxapps.hub.domain.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/** Reading the stored peers back: a damaged entry must not take the others with it. */
class SyncPeerStoreTest {

    @Test
    fun `a text that is no list holds no peer`() {
        assertEquals(emptyList<PairedPeer>(), SyncPeerStore.parsePeers("no json"))
    }

    @Test
    fun `an entry that cannot be read leaves the others`() {
        val peers = SyncPeerStore.parsePeers(
            """[
                {"peerId":"a","lastSyncAtByApp":{"notes":"never"}},
                {"peerId":"b","label":"Tablet","lastSyncAtByApp":{"notes":5}}
            ]"""
        )
        assertEquals(listOf("b"), peers.map { it.peerId })
        assertEquals(mapOf("notes" to 5L), peers.single().lastSyncAtByApp)
    }
}
