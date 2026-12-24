package com.voxapps.vision

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Native code finds classes and members of OpenCV and ONNX Runtime by name, which R8 does not see: it
 * would strip or rename what no Kotlin caller uses — and that fails at first OCR, with an
 * UnsatisfiedLinkError for one, not in the build. proguard-rules.pro is this module's own defence, and
 * for org.opencv the only one: the consumer rules of :vendor:ppocr-sdk and :vendor:docquad-sdk keep
 * the other two as well. This pins the packages it must keep.
 */
class KeepRulesTest {

    private fun repoFile(relative: String): File =
        listOf(File(relative), File("../$relative"), File("vox-vision/$relative"))
            .firstOrNull { it.exists() }
            ?: error("$relative not found from ${File(".").absolutePath}")

    @Test
    fun `the native bridge packages are kept`() {
        val rules = repoFile("proguard-rules.pro").readText()
        val required = listOf("org.opencv", "ai.onnxruntime", "com.paddle.ocr")

        val missing = required.filterNot { pkg ->
            Regex("""-keep[a-z,]*\s+class\s+${Regex.escape(pkg)}""").containsMatchIn(rules)
        }

        assertTrue(
            "proguard-rules.pro no longer keeps: $missing — R8 will strip their JNI bridge classes",
            missing.isEmpty()
        )
    }
}
