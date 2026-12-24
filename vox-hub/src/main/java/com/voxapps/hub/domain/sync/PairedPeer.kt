package com.voxapps.hub.domain.sync

/**
 * A remembered peer device this phone has NFC-paired with for peer-to-peer data sync. Persisted in
 * [SyncPeerStore]. Containers travel by name in the actual sync payloads (bank accounts for
 * Expenses, categories for Notes, calendars for Calendar — see each satellite's `*SyncHandler`), so
 * [scopeNamesByApp] does too. Sharing is opt-in per container: an app with no entry here has
 * nothing ticked, and the orchestrator sends its handler an EMPTY scope list (= share nothing);
 * only records the user pushed by hand still travel. The handlers' `scopeNames == null` ("share
 * everything") is never sent for a paired peer — it exists for the satellites' own ALL sync level,
 * which ignores scope entirely.
 *
 * [isServerRole]/[bluetoothMac] are asymmetric by design: Android forbids an app from reading its own
 * Bluetooth MAC address (privacy restriction since API 23), so only the CLIENT side ever resolves and
 * stores a MAC — the SERVER side just listens on a fixed app UUID and never needs to know its own
 * address. Which side is which is decided at each NFC pairing tap (see [PairingHceService] vs
 * [NfcPairingReader]) and holds until the next one, for every sync with this peer (menu-triggered or
 * scheduled), not just the pairing tap itself.
 *
 * [label] is the peer's own self-declared device name (see [SyncPeerStore.localDeviceName]),
 * refreshed from every pairing tap and every sync session's handshake — it is also what merge
 * stamps onto inserted rows as their provenance display name.
 */
data class PairedPeer(
    val peerId: String,
    val label: String,
    val isServerRole: Boolean,
    val sharedKeyBase64: String,
    val bluetoothMac: String? = null,
    val pairedAt: Long,
    val autoSyncEnabled: Boolean = false,
    val autoSyncIntervalMinutes: Int = DEFAULT_AUTO_SYNC_INTERVAL_MINUTES,
    val lastSyncAtByApp: Map<String, Long> = emptyMap(),
    val scopeNamesByApp: Map<String, List<String>> = emptyMap(),
    /** When the last *attempt* at a sync with this peer ended, success or not (see
     *  [SyncOrchestrator.syncNow]) — distinct from [lastSyncAtByApp], which only moves per app once
     *  the peer has acknowledged a delta. Stored, but nothing decides by it: the auto-sync cadence
     *  goes by [SyncAlarmScheduler]'s wall-clock slots. */
    val lastAttemptedSyncAt: Long? = null,
    /** Record uids queued by each satellite's "sync with device" multi-select action, keyed by the
     *  satellite's package. A session forces them into its export regardless of sync level or scope,
     *  as they stood when its caller read this peer. Once the peer accepts an app's delta,
     *  [SyncOrchestrator.syncNow] clears that app's whole queue: uids queued in between are dropped,
     *  though no session has taken them. */
    val pendingPushUidsByApp: Map<String, List<String>> = emptyMap()
) {
    companion object {
        const val DEFAULT_AUTO_SYNC_INTERVAL_MINUTES = 60
    }
}
