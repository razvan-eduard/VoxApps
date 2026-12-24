package com.voxapps.expenses.domain.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class ExpenseDeduplicationRepositoryTest {

    @Test
    fun `re-running the same check does not grow the pending list`() {
        // Repeated taps of "Find duplicate expenses" can find the same anchor expense again. Its
        // group has to be recognized as the suggestion already pending, not appended as a fresh,
        // structurally-identical one.
        val first = listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L, 3L)))
        val second = listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L, 3L)))

        val afterFirst = mergeGroupsByKeepId(emptyList(), first)
        val afterSecond = mergeGroupsByKeepId(afterFirst, second)

        assertEquals(listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L, 3L))), afterSecond)
    }

    @Test
    fun `a later run that finds an additional duplicate for the same anchor unions the ids`() {
        val first = listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L)))
        val second = listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(3L)))

        val merged = mergeGroupsByKeepId(first, second)

        assertEquals(listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L, 3L))), merged)
    }

    @Test
    fun `groups anchored to different kept expenses stay separate`() {
        val current = listOf(DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L)))
        val newGroups = listOf(DuplicateGroup(keepId = 5L, duplicateIds = listOf(6L)))

        val merged = mergeGroupsByKeepId(current, newGroups)

        assertEquals(
            listOf(
                DuplicateGroup(keepId = 1L, duplicateIds = listOf(2L)),
                DuplicateGroup(keepId = 5L, duplicateIds = listOf(6L))
            ),
            merged
        )
    }
}
