package com.voxapps.backup

/** The caller's existing session-validity check (e.g. `sessionManager::isSessionValid`). */
fun interface VoxSessionValidityCheck {
    fun isValid(timeoutMinutes: Int): Boolean
}

/**
 * The lock check at the top of a backup's export and import in Expenses, Notes and Calendar — an
 * export/import request while the app is locked must never touch the DB. Locked means that the app
 * requires a biometric unlock and has no valid session; nothing here prompts for one. The reads,
 * the device sync and the screens of these apps write the same condition out by hand, so a change
 * of it goes there too.
 */
object VoxBiometricGate {
    fun isLocked(
        isBiometricRequired: Boolean,
        sessionTimeoutMinutes: Int,
        sessionValidityCheck: VoxSessionValidityCheck
    ): Boolean = isBiometricRequired && !sessionValidityCheck.isValid(sessionTimeoutMinutes)
}
