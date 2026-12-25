package com.voxapps.expenses.domain.llm

import com.voxapps.expenses.data.preferences.ExpensesSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * When a captured notification may be taken out of the shade.
 *
 * Clearing one removes the only copy of a message this app did not write. Both places that file a
 * capture, the listener and the receiver of an answer, ask the one rule.
 */
class DismissOnCaptureTest {

    private fun dismisses(
        kept: NotificationExpenseFlow.Kept,
        enabled: Boolean,
        withheld: Boolean = false,
        recovery: Boolean = false
    ): Boolean = NotificationExpenseFlow.mayClearSource(
        kept, withheld,
        ExpensesSettings(dismissNotificationOnCapture = enabled, guardNotificationEnabled = recovery)
    )

    @Test
    fun `nothing is dismissed unless it was asked for`() {
        assertFalse(dismisses(NotificationExpenseFlow.Kept.RECORD, enabled = false))
        assertFalse(dismisses(NotificationExpenseFlow.Kept.REVIEW, enabled = false))
    }

    @Test
    fun `the default is to leave notifications alone`() {
        assertFalse(
            "clearing a message the app did not write has no undo",
            ExpensesSettings().dismissNotificationOnCapture
        )
    }

    /**
     * A message the app read and threw away is a message you still have to see. This is the case the
     * whole [NotificationExpenseFlow.Kept] distinction exists for: the outcome the flow reports to
     * RecordFlow is the same `Discarded` whether it queued for review or kept nothing at all.
     */
    @Test
    fun `a capture that kept nothing leaves the notification alone`() {
        assertFalse(dismisses(NotificationExpenseFlow.Kept.NOTHING, enabled = true))
    }

    @Test
    fun `a filed expense clears its notification`() {
        assertTrue(dismisses(NotificationExpenseFlow.Kept.RECORD, enabled = true))
    }

    /** The shade holds the one whole copy then, and the recovery reads the figure from it. */
    @Test
    fun `a withheld message stays where it can still be recovered from`() {
        val review = NotificationExpenseFlow.Kept.REVIEW
        assertFalse(dismisses(review, enabled = true, withheld = true, recovery = true))
        assertTrue("nothing reads it again", dismisses(review, enabled = true, withheld = true, recovery = false))
        assertTrue("a whole message is kept here", dismisses(review, enabled = true, withheld = false, recovery = true))
    }

    /** The two places are a listener and a receiver, which no test here can run. */
    @Test
    fun `neither place has a rule of its own`() {
        fun source(name: String) = listOf("src/main/java", "vox-expenses/src/main/java")
            .map { File(it, "com/voxapps/expenses/receiver/$name.kt") }.first { it.exists() }.readText()

        for (name in listOf("PaymentNotificationListenerService", "LlmResultReceiver")) {
            assertTrue(name, source(name).contains("mayClearSource("))
            assertFalse(name, source(name).contains("settings.dismissNotificationOnCapture"))
        }
        assertTrue(source("LlmResultReceiver").contains("withheld = preParse == null || preParse.redacted"))
    }

    /** A review entry counts: the app has the capture, and the queue is on the same settings page. */
    @Test
    fun `a capture waiting for approval clears its notification too`() {
        assertTrue(dismisses(NotificationExpenseFlow.Kept.REVIEW, enabled = true))
    }
}
