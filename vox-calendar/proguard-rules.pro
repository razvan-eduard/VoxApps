# Room entities/DAOs are covered by Room's own bundled consumer-rules.pro.
# SQLCipher's classes, native methods included, are covered by the keep rules that the library
# brings along for its own package, net.zetetic.database. The two rules below name net.sqlcipher, a
# package that no dependency of this app has a class in.
-keep class net.sqlcipher.** { *; }
-dontwarn net.sqlcipher.**

# androidx.security.crypto bundles Google Tink, which references errorprone/javax.annotation
# annotation classes that are compile-time-only and genuinely absent at runtime — safe to ignore,
# this is Tink's well-known standard R8 warning, not a real missing dependency.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# biweekly (ICS import/export) isn't audited for R8 — it's a third-party library not maintained
# with Android/R8 in mind, so keep it wholesale rather than risk reflection-based property parsing
# silently breaking.
-keep class biweekly.** { *; }
-dontwarn biweekly.**

# Jetpack Glance (home-screen widget) renders content via a WorkManager background worker and
# resolves click actions (ActionCallback subclasses) by reflectively loading their class name from
# a RemoteViews PendingIntent extra — R8 can't see either path via static analysis. Without these
# keeps the worker silently fails to start ("WM-WorkerWrapper: Could not create Input Merger
# androidx.work.OverwritingInputMerger") and the widget never advances past its static placeholder.
-keep class androidx.work.** { *; }
-keep class androidx.glance.** { *; }
-keep class com.voxapps.calendarapp.ui.widget.** { *; }

# Parsed from JSON by Gson for settings backup and restore, so the field names must survive R8.
# A stripped field is not a compile error and not a unit-test failure — the release build simply
# reads an object with nothing in it, and a restore quietly produces defaults.
-keep class com.voxapps.calendarapp.data.preferences.CalendarSettings { *; }
