package com.voxapps.expenses.domain.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What is held for a reply has to come back as it was, since the reply does not bring it. */
class ScanPreParseRepositoryTest {

    @Test
    fun `a capture without a body is still marked when its answer comes`() {
        val held = mapOf(
            "redacted" to ScanPreParse(templateHash = "h", redacted = true, storedAt = 1L),
            "whole" to ScanPreParse(templateHash = "h", isPaymentKnown = true, storedAt = 1L)
        )
        assertEquals(held, ScanPreParseRepository.decode(ScanPreParseRepository.encode(held)))
        assertFalse("the mark alone is worth holding", ScanPreParse(redacted = true).isEmpty)
    }
}
