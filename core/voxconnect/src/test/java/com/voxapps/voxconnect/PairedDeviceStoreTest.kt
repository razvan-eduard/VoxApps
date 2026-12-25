package com.voxapps.voxconnect

import org.junit.Assert.assertEquals
import org.junit.Test

/** Reading the stored devices back. A look-up runs on every request and on the settings screen, so
 *  nothing in the store may end it. */
class PairedDeviceStoreTest {

    private val key = AesGcmCipher.keyToBase64(ByteArray(AesGcmCipher.KEY_LENGTH_BYTES))

    @Test
    fun `a text that is no list holds no device`() {
        assertEquals(emptyList<PairedDevice>(), PairedDeviceStore.parseDevices("no json"))
    }

    @Test
    fun `an entry that cannot be read leaves the others`() {
        val devices = PairedDeviceStore.parseDevices(
            """[
                {"deviceId":"a","label":"PC","sessionKeyBase64":"not base64!","pairedAt":1},
                {"deviceId":"b","label":"Laptop","sessionKeyBase64":"$key","pairedAt":2}
            ]"""
        )
        assertEquals(listOf("b"), devices.map { it.deviceId })
        assertEquals("Laptop", devices.single().label)
    }
}
