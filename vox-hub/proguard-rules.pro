# Hub has no database of its own and no SQLCipher. Its settings backup goes through Gson's
# reflection: :core:backup's consumer rules keep the field names of HubSettings, and no rule keeps
# those of AppBackupConfig, which HubSettings holds. For the rest the default AGP + AndroidX
# consumer rules (DataStore, Compose, kotlinx.coroutines) are sufficient beyond the Tink and Ktor
# rules below.

# androidx.security.crypto (EncryptedSharedPreferences, used by domain/sync/SyncPeerStore) pulls in
# Google Tink, which references a handful of compile-time-only annotation classes (errorprone,
# javax.annotation) that aren't on the runtime classpath — safe to silence per R8's own
# missing_rules.txt suggestion; Tink's actual crypto code doesn't need these present at runtime.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi
-dontwarn javax.annotation.Nullable
-dontwarn javax.annotation.concurrent.GuardedBy

# Ktor server (core:voxconnect's VoxConnectServer) optionally probes for an attached IntelliJ/JVM
# debugger via java.lang.management — a desktop/server-JVM-only API that doesn't exist on Android.
# The code path is dev-tooling-only and never actually reached at runtime here; safe to silence.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
