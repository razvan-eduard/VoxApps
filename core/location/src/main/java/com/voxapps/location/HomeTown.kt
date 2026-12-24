package com.voxapps.location

/**
 * The user's manually-set fallback location ("Home town" in the settings card). Never written by
 * [VoxLocationResolver] itself; this value changes when the user edits it via
 * [com.voxapps.location.ui.VoxLocationSettingsCard], restores a settings backup or, in Commander,
 * resets all settings.
 */
data class HomeTown(val lat: Double, val lon: Double)
