package com.voxapps.location

/**
 * The seam a host app implements over its own settings repo (DataStore-backed) so
 * [VoxLocationResolver] and [com.voxapps.location.ui.VoxLocationSettingsCard] never depend on any
 * particular app's persistence layer. The cached fix is kept out of that repo, in the
 * SharedPreferences file of [PrefsCachedFix]. Reads are synchronous, so a composable can take its
 * initial state from them; writes are suspend since most of them hit DataStore.
 */
interface VoxLocationStore {
    fun getCachedLocationSync(): CachedCoordinate?
    fun getCacheTtlSync(): LocationCacheTtl
    fun getHomeTownSync(): HomeTown?
    fun getAlwaysUseHomeTownSync(): Boolean

    suspend fun setCachedLocation(coord: CachedCoordinate?)
    suspend fun setCacheTtl(ttl: LocationCacheTtl)
    suspend fun setHomeTown(homeTown: HomeTown?)
    suspend fun setAlwaysUseHomeTown(enabled: Boolean)
}
