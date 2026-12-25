package com.voxapps.datahygiene

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JsonExtensionsTest {

    @Test
    fun `a genuine JSON null is treated as null, not the literal string null`() {
        val o = JSONObject("""{"vendor":null}""")
        assertNull(o.optCleanString("vendor"))
    }

    @Test
    fun `the literal string null as a value is also treated as null`() {
        val o = JSONObject("""{"vendor":"null"}""")
        assertNull(o.optCleanString("vendor"))
    }

    @Test
    fun `an absent key is treated as null`() {
        val o = JSONObject("""{}""")
        assertNull(o.optCleanString("vendor"))
    }

    @Test
    fun `a punctuation-only value is treated as null`() {
        val o = JSONObject("""{"vendor":"."}""")
        assertNull(o.optCleanString("vendor"))
    }

    @Test
    fun `a real value is returned trimmed`() {
        val o = JSONObject("""{"vendor":"  eMAG  "}""")
        assertEquals("eMAG", o.optCleanString("vendor"))
    }

    @Test
    fun `a stored list keeps what can be read`() {
        val read = { raw: String -> readStoredList(raw, "numbers") { it.getInt("n") } }

        assertEquals(listOf(1, 3), read("""[{"n":1},{"n":"two"},{"n":3},"four",null]"""))
        assertEquals(emptyList<Int>(), read("[]"))
        assertEquals(emptyList<Int>(), read("no json"))
        assertEquals(emptyList<Int>(), read("""{"n":1}"""))
    }
}
