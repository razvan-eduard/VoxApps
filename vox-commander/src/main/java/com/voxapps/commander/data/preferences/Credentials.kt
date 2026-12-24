package com.voxapps.commander.data.preferences

/**
 * The API keys held in encrypted storage, keyed by the engine that uses them.
 *
 * One key per engine, not one key per app. The engines that need a credential already say so — they
 * declare the `requires_api_key` capability in the schema — so who needs a key is data, and this is
 * simply the store shaped to match: a map, addressed by the same engine key everything else uses.
 *
 * Cloud intent parsing and cloud transcription are separate services billed separately, so each has
 * a slot of its own. With one field for both, a key entered for one would silently become the key
 * for the other. No engine reads the slot of another: two use the same credential only where the
 * same value stands in both slots.
 *
 * Storage lives in `EncryptedSharedPreferences`, under a name prefix for each of the two maps, and is
 * managed like every other setting: [SettingsRepository.credentialsFlow] to observe,
 * [SettingsRepository.getCredentialsSnapshot] to read, [SettingsRepository.setEngineApiKey] and
 * [SettingsRepository.setSearchProviderApiKey] to write.
 */
data class Credentials(
    val byEngine: Map<String, String> = emptyMap(),
    /** The same store, for the search providers that own a key rather than borrowing an engine's.
     *  They are declared in a schema of their own and addressed by provider name, so they cannot
     *  share the engine map. [SettingsRepository.getSearchProviderApiKeySync] and
     *  [SettingsRepository.getAllSearchProviderApiKeys] read the same entries of the store. */
    val bySearchProvider: Map<String, String> = emptyMap()
) {

    /** The credential for [engineKey], or null when it has none. Blank counts as none: an emptied
     *  text field must read as "not configured" rather than as a key that happens to be empty. */
    fun forEngine(engineKey: String): String? = byEngine[engineKey]?.takeIf { it.isNotBlank() }

    fun has(engineKey: String): Boolean = forEngine(engineKey) != null

    fun forSearchProvider(providerName: String): String? =
        bySearchProvider[providerName]?.takeIf { it.isNotBlank() }
}
