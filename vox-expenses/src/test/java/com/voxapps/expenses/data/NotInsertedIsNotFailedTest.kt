package com.voxapps.expenses.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Not every refusal to insert is a failure to save.
 *
 * Three outcomes mean the record is already in the list, so a caller that reports failures has to
 * leave out all of them, by the set and not one by one. Told that the payment has not saved, the user
 * would look for a loss while the payment sits in their list, and trying again would be refused for
 * the same reason.
 */
class NotInsertedIsNotFailedTest {

    /** The rule the reply handler applies. */
    private fun reportsFailure(result: Long) = result <= 0 && result !in RECOGNIZED_NOT_INSERTED

    @Test
    fun `a duplicate refused at insert is not a failure`() {
        assertFalse(reportsFailure(DUPLICATE_ENTRY_RESULT))
    }

    @Test
    fun `a near-duplicate folded into an existing record is not a failure`() {
        assertFalse(reportsFailure(NEAR_DUPLICATE_MERGED_RESULT))
    }

    @Test
    fun `a capture answered a second time is not a failure`() {
        assertFalse(reportsFailure(ALREADY_PRESENT_RESULT))
    }

    @Test
    fun `a real database failure still is`() {
        assertTrue(reportsFailure(-1L))
        assertTrue(reportsFailure(0L))
    }

    @Test
    fun `an inserted row is never reported as a failure`() {
        assertFalse(reportsFailure(1L))
        assertFalse(reportsFailure(9_999L))
    }

    /**
     * The set has to hold every sentinel that means "already there". The list below is written by
     * hand: a sentinel added to the repository has to be added here too, or its absence from the set
     * goes unnoticed.
     */
    @Test
    fun `every already-there sentinel is accounted for`() {
        val sentinels = listOf(DUPLICATE_ENTRY_RESULT, NEAR_DUPLICATE_MERGED_RESULT, ALREADY_PRESENT_RESULT)
        assertTrue(RECOGNIZED_NOT_INSERTED.containsAll(sentinels))
        assertTrue("distinct values, or one masks another", sentinels.distinct().size == sentinels.size)
    }
}
