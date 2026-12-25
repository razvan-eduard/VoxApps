package com.voxapps.testing

import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the check takes for a kept type, on a module of one source file and one rule file.
 *
 * Each source parses its data class with Gson, so the check has something to look for.
 */
class GsonKeepRulesTest {

    @get:Rule val folder = TemporaryFolder()

    private fun check(source: String, rules: String) {
        val module = folder.newFolder()
        File(module, "src/main/java/Source.kt").apply { parentFile!!.mkdirs() }.writeText(source.trimIndent())
        File(module, "proguard-rules.pro").writeText(rules.trimIndent())
        GsonKeepRules.assertParsedTypesAreKept(module)
    }

    private fun assertReported(source: String, rules: String) {
        assertThrows(AssertionError::class.java) { check(source, rules) }
    }

    private val foo = """
        package com.pkg
        data class Foo(val a: Int = 0)
        val foo = Gson().fromJson("", Foo::class.java)
    """

    private val subFoo = foo.replace("package com.pkg", "package com.pkg.sub")

    @Test
    fun `a full name keeps its class and no other`() {
        check(foo, "-keep class com.pkg.Foo { *; }")
        assertReported(foo, "-keep class com.pkg.Fo { *; }")
        assertReported(foo, "-keep class com.pkgXFoo { *; }")
        assertReported(foo, "")
    }

    @Test
    fun `one star stays inside a package and two go on`() {
        check(foo, "-keep class com.pkg.* { *; }")
        assertReported(subFoo, "-keep class com.pkg.* { *; }")
        check(subFoo, "-keep class com.pkg.** { *; }")
        check(subFoo, "-keep class com.*.sub.F* { *; }")
        check(subFoo, "-keep class * { *; }")
    }

    /** R8 may still drop the fields of a class that is kept by its name alone. */
    @Test
    fun `a rule has to keep the fields`() {
        assertReported(foo, "-keep class com.pkg.Foo")
        assertReported(foo, "-keep class com.pkg.Foo { <init>(); }")
        assertReported(foo, "-keep class com.pkg.Foo\n-keep class com.pkg.Bar { *; }")
        assertReported(foo, "-keep,allowobfuscation class com.pkg.Foo { *; }")
        check(foo, "-keep class com.pkg.Foo { <fields>; }")
        check(foo, "-keep class com.pkg.Foo { <init>(); *; }")
    }

    @Test
    fun `a rule for the members alone counts, on several lines too`() {
        check(foo, "-keepclassmembers class com.pkg.Foo { <fields>; }")
        check(
            foo,
            """
            -keepclassmembers class com.pkg.Foo {
                <fields>;
            }
            """
        )
        assertReported(foo, "-keepclassmembers class com.pkg.Foo { <methods>; }")
    }

    @Test
    fun `a rule for some fields only does not count`() {
        assertReported(
            foo,
            """
            -keepclassmembers class * {
                @com.google.gson.annotations.SerializedName <fields>;
            }
            """
        )
    }

    @Test
    fun `a rule in a comment does not count`() {
        assertReported(foo, "# -keep class com.pkg.Foo { *; }")
    }

    @Test
    fun `a class at the top level has no outer name, whatever stands above it`() {
        val source = """
            package com.pkg
            class A {
                val foo = Gson().fromJson("", Foo::class.java)
            }
            data class Foo(val a: Int = 0)
        """
        check(source, "-keep class com.pkg.Foo { *; }")
        assertReported(source, "-keep class com.pkg.A { *; }")
    }

    @Test
    fun `a nested class goes by the name of what it stands in`() {
        for (outer in listOf("sealed interface S", "internal object S", "abstract class S", "enum class S", "class S")) {
            check(
                """
                package com.pkg
                $outer {
                    data class Foo(val a: Int = 0)
                }
                val foo = Gson().fromJson("", Foo::class.java)
                """,
                "-keep class com.pkg.S\$Foo { *; }"
            )
        }
    }
}
