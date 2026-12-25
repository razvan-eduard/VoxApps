package com.voxapps.testing

import org.junit.Assert.assertTrue
import java.io.File

/**
 * The check every module needs and none can run for another: are the classes this module parses
 * with Gson kept from R8?
 *
 * A stripped field is invisible where it is cheap to look. The code compiles, unit tests pass —
 * they run without R8 — and only the release build reads an object with no fields in it. A schema
 * that the repository serves whole is then refused on the device, as one that did not parse or
 * arrived empty.
 *
 * So this asserts *coverage* rather than the presence of some rules: it reads the module's own
 * source for the types handed to Gson, then checks the module's proguard file keeps each one.
 */
object GsonKeepRules {

    /**
     * Every `X::class.java` and `TypeToken<X>` in the module.
     *
     * Deliberately not trying to recognise *which* call is a Gson call: the shapes vary
     * (`fromJson`, a `RemoteSchema` constructor argument, a round-trip helper), and a pattern that
     * misses one is worse than useless — it reports a clean bill of health for a module it never
     * looked at properly.
     *
     * The filter is applied afterwards, on what the type *is* rather than where it appears.
     */
    private val CLASS_LITERALS = listOf(
        Regex("""(\w+)::class\.java"""),
        Regex("""TypeToken<\s*(\w+)\s*>""")
    )

    private val DATA_CLASS = Regex("""data class (\w+)""")

    /** A declaration at the start of a line, whatever modifiers and annotations stand before it on
     *  that line: a class of any kind, an object or an interface. */
    private val TOP_LEVEL =
        Regex("""^(?:@\S+ +)*(?:\w+ +)*(?:object|class|interface) +(\w+)""", RegexOption.MULTILINE)

    /** Types of the JVM, Kotlin and Gson, and a type parameter: none is the module's own. */
    private val BUILT_IN = setOf(
        "Map", "List", "Set", "String", "Int", "Long", "Float", "Double", "Boolean", "Array", "Any",
        "MutableMap", "MutableList", "JsonObject", "JsonElement", "T"
    )

    /**
     * Fails when [moduleDir] parses a type its proguard rules do not keep.
     *
     * [moduleDir] is the module root — the folder holding `src/` and `proguard-rules.pro`.
     */
    fun assertParsedTypesAreKept(moduleDir: File) {
        val sources = File(moduleDir, "src/main").walkTopDown()
            .filter { it.extension == "kt" }
            .toList()

        // What this module declares as a data class — the shape a JSON payload is parsed into.
        // Activities, services and databases also appear as class literals and are kept by other
        // means; they are not what Gson fills in field by field.
        val dataClasses = sources
            .flatMap { file -> DATA_CLASS.findAll(file.readText()).map { it.groupValues[1] } }
            .toSet()

        val parsed = sources
            .flatMap { file ->
                val text = file.readText()
                CLASS_LITERALS.flatMap { pattern -> pattern.findAll(text).map { it.groupValues[1] }.toList() }
            }
            .filterNot { it in BUILT_IN }
            .filter { it in dataClasses }
            .toSet()

        if (parsed.isEmpty()) return

        // Fully qualified, because a keep rule matches a package too — and a rule for one package
        // says nothing about a class in another. That the rules file holds a wildcard somewhere is
        // no proof either.
        val packageOf = sources.associate { file ->
            file to PACKAGE.find(file.readText())?.groupValues?.get(1).orEmpty()
        }
        val qualified = parsed.associateWith { type ->
            val declaring = sources.firstOrNull { DATA_CLASS_OF(type).containsMatchIn(it.readText()) }
            val pkg = declaring?.let { packageOf[it] }.orEmpty()
            // A nested declaration is kept as Outer$Inner, which is a different name from
            // package.Inner — and reporting the latter as unkept is a false alarm about a rule that
            // is right there. The indentation says which of the two it is, and what an indented one
            // stands in is whatever was declared last at the start of a line before it. A type two
            // levels deep is looked for as if it stood one level deep, and so reported.
            val text = declaring?.readText().orEmpty()
            val declaration = DATA_CLASS_OF(type).find(text)
            val enclosing = declaration?.takeIf { it.groupValues[1].isNotEmpty() }?.let {
                TOP_LEVEL.findAll(text.substring(0, it.range.first)).lastOrNull()?.groupValues?.get(1)
            }
            val simple = if (enclosing != null) "$enclosing\$$type" else type
            if (pkg.isEmpty()) simple else "$pkg.$simple"
        }

        val patterns = File(moduleDir, "proguard-rules.pro").takeIf { it.exists() }
            ?.readText()
            ?.replace(COMMENT, "")
            ?.let { rules -> KEEP_RULE.findAll(rules) }
            ?.filter { rule -> rule.groupValues[2].split(';').any { it.trim() in EVERY_FIELD } }
            ?.map { it.groupValues[1].toKeepRegex() }
            ?.toList()
            .orEmpty()

        val unkept = qualified.filterValues { name -> patterns.none { it.matches(name) } }.keys

        assertTrue(
            "these types are parsed by Gson in ${moduleDir.name} but no proguard rule keeps them, " +
                "so R8 will strip their fields in a release build: $unkept",
            unkept.isEmpty()
        )
    }

    private val PACKAGE = Regex("""^package ([\w.]+)""", RegexOption.MULTILINE)
    private val COMMENT = Regex("""#.*""")

    /**
     * A rule that keeps members, with the class it names and its body, which can stand on several
     * lines. Nothing else keeps the fields: not a rule without a body, since R8 may then drop the
     * members, and not one with a modifier such as `allowobfuscation` or a condition such as
     * `extends`, which are not read here.
     */
    private val KEEP_RULE =
        Regex("""-keep(?:classmembers)?(?:\s+\w+)*\s+class\s+([\w.*$]+)\s*\{([^}]*)\}""")

    /** The members of a rule that take in every field of the class. */
    private val EVERY_FIELD = setOf("*", "<fields>")

    /** The declaration of [type], with its indentation as the first group. */
    private fun DATA_CLASS_OF(type: String) =
        Regex("""^([ \t]*)(?:@\S+ +)*(?:\w+ +)*data class $type[\s(<]""", RegexOption.MULTILINE)

    /** ProGuard's globs: `**` spans packages and `*` stays inside one, except for a name that is
     *  nothing but `*`, which is every class. */
    private fun String.toKeepRegex(): Regex {
        if (this == "*") return Regex(".*")
        val name = GLOB_PIECE.findAll(this).joinToString("") { piece ->
            when (piece.value) {
                "**" -> ".*"
                "*" -> "[^.]*"
                else -> Regex.escape(piece.value)
            }
        }
        return Regex("""$name(\$.*)?""")
    }

    private val GLOB_PIECE = Regex("""\*\*|\*|[^*]+""")

    /** Finds a module root from whichever directory the test happens to run in. */
    fun moduleDir(name: String): File =
        listOf(File("."), File(".."), File("../..")).map { File(it, name) }
            .firstOrNull { File(it, "proguard-rules.pro").exists() || File(it, "src/main").exists() }
            ?: error("module $name not found from ${File(".").absolutePath}")
}
