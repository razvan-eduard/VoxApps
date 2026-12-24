package com.voxapps.hub.domain.sync

import com.voxapps.voxconnect.AesGcmCipher

/**
 * App-level AES-256-GCM for every message [SecureSyncChannel] sends over the raw, unbonded,
 * insecure RFCOMM socket [BluetoothSyncTransport] opens — this is what actually protects a sync
 * session's contents, standing in for the OS-level Bluetooth pairing this design deliberately skips
 * (see [BluetoothSyncTransport]'s doc comment). The key itself is [PairedPeer.sharedKeyBase64],
 * established over NFC at the pairing tap and never sent over Bluetooth. The cipher itself is
 * [AesGcmCipher] — the one implementation that VoxConnect's request and response bodies use too.
 */
object SyncCrypto {
    fun encrypt(keyBytes: ByteArray, plaintext: ByteArray): ByteArray =
        AesGcmCipher.encryptBytes(keyBytes, plaintext)

    fun decrypt(keyBytes: ByteArray, payload: ByteArray): ByteArray =
        AesGcmCipher.decryptBytes(keyBytes, payload)
}
