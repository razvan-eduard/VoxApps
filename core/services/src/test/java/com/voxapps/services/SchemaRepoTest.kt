package com.voxapps.services

import org.junit.Assert.assertEquals
import org.junit.Test

/** The address of a schema file, from the address of a repository that the user wrote. */
class SchemaRepoTest {

    private fun address(baseUrl: String): String =
        SchemaRepo.fileUrl(baseUrl, "commander/x.json").substringBefore("?t=")

    @Test
    fun `a page on GitHub is read from the raw host, on the branch behind the at sign`() {
        assertEquals(
            "https://raw.githubusercontent.com/you/fork/dev/remote-schemas/commander/x.json",
            address("https://github.com/you/fork@dev")
        )
        assertEquals(
            "https://raw.githubusercontent.com/you/fork/feature/x/remote-schemas/commander/x.json",
            address("https://github.com/you/fork@feature/x")
        )
    }

    @Test
    fun `a branch may hold an at sign and end in a slash`() {
        val expected = "https://raw.githubusercontent.com/you/fork/a@b/remote-schemas/commander/x.json"
        assertEquals(expected, address("https://github.com/you/fork@a@b"))
        assertEquals(expected, address("https://github.com/you/fork/@a@b/"))
    }

    @Test
    fun `the case that was typed stays, and spaces around the address do not`() {
        assertEquals(
            "https://raw.githubusercontent.com/You/Fork/Dev/remote-schemas/commander/x.json",
            address(" https://GitHub.com/You/Fork@Dev ")
        )
        assertEquals("https://Host/Repo/remote-schemas/commander/x.json", address(" https://Host/Repo "))
    }

    @Test
    fun `an address on the raw host names its branch in the path`() {
        assertEquals(
            "https://raw.githubusercontent.com/you/fork/dev/remote-schemas/commander/x.json",
            address("https://raw.githubusercontent.com/you/fork/dev/")
        )
    }

    @Test
    fun `without a branch it is main`() {
        assertEquals(
            "https://raw.githubusercontent.com/you/fork/main/remote-schemas/commander/x.json",
            address("https://github.com/you/fork/")
        )
    }

    @Test
    fun `an address elsewhere is taken as it stands, with its at sign`() {
        assertEquals(
            "https://user:pw@host/repo/remote-schemas/commander/x.json",
            address("https://user:pw@host/repo")
        )
        assertEquals("https://host/repo@dev/remote-schemas/commander/x.json", address("https://host/repo@dev/"))
    }

    @Test
    fun `a host that only has the name in it is not GitHub`() {
        assertEquals(
            "https://github.company.com/you/fork/remote-schemas/commander/x.json",
            address("https://github.company.com/you/fork")
        )
        assertEquals(
            "https://host/github.com/fork/remote-schemas/commander/x.json",
            address("https://host/github.com/fork")
        )
    }
}
