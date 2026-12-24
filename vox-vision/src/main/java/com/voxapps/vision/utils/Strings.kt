package com.voxapps.vision.utils

/**
 * Technical ID constants for the localization system (mirrors vox-notes'/vox-commander's Strings.kt).
 * Nothing in Vision reads them, since :core:i18n's LanguageManager has its own. No user-facing text
 * lives here; the translated one is in the assets/translations JSON files.
 */
object Strings {
    object Translations {
        const val DIR = "translations/"
        const val DIR_LIST = "translations"
        const val JSON_EXTENSION = ".json"
    }

    object Languages {
        const val DEFAULT = "en"
    }
}
