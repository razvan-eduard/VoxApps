package com.voxapps.services

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthDeclarationTest {

    private fun parsed(json: String): AuthDeclaration = Gson().fromJson(json, AuthDeclaration::class.java)

    /** Gson takes an explicit null past the default and past the type. */
    @Test
    fun `setup steps written as null are no steps`() {
        assertTrue(parsed("""{"setup_help_keys":null}""").setupHelpKeys.isEmpty())
        assertTrue(parsed("{}").setupHelpKeys.isEmpty())
    }

    @Test
    fun `the setup steps keep their order`() {
        assertEquals(listOf("a", "b"), parsed("""{"setup_help_keys":["a","b"]}""").setupHelpKeys)
    }
}
