package com.voxapps.design

/**
 * Decoding for enums that are persisted by `name` — settings values, DataStore/Room columns, and
 * IPC/JSON payloads, all of which store an enum as a plain [String] and must survive reading back a
 * name that no longer exists (a constant renamed or removed between versions, or a value written by
 * a newer build of a sibling app).
 *
 * [Enum.valueOf] throws on an unknown name. Spelled out at the call site, the way around that is
 * `runCatching { SomeEnum.valueOf(raw) }.getOrDefault(SomeEnum.FALLBACK)`, which names the enum
 * twice and buries the actual intent — pick this value, or this default — inside exception plumbing.
 * `reified` [E] lets the type come from the default instead, so the call reads as the substitution
 * it is.
 *
 * Lives here rather than in a general utility module because every app already depends on
 * `:core:design` and reads back enums of this module: [VoxDarkMode] in each of them,
 * [com.voxapps.design.effects.TodayEffect] and [com.voxapps.design.effects.TodayEffectStyle] in some.
 */
inline fun <reified E : Enum<E>> String?.toEnumOr(default: E): E =
    if (isNullOrBlank()) default else runCatching { enumValueOf<E>(this) }.getOrDefault(default)

/**
 * As [toEnumOr], but null for an unrecognized name — for a caller that has something to ask ahead of
 * a fixed constant, such as the value that the local record already holds.
 */
inline fun <reified E : Enum<E>> String?.toEnumOrNull(): E? =
    if (isNullOrBlank()) null else runCatching { enumValueOf<E>(this) }.getOrNull()
