package com.voxapps.expenses.domain.llm

import com.voxapps.expenses.data.preferences.ExpensesSettings
import com.voxapps.recordflow.LlmLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The promise the setting makes is that nothing leaves the device, so it has to be kept before a
 * prompt exists — not before one is sent.
 *
 * Checked against the source rather than by running the listener, which needs a live
 * NotificationListenerService: what matters is the *order* of two statements, and order is a
 * property of the code. The scan path is guarded the same way, for the same reason — see
 * [ScanPathsHonourTheSettingTest].
 */
class NotificationPathHonoursTheSettingTest {

    /**
     * The listener's statements only — imports and comments dropped.
     *
     * Both names looked for below also appear in the file's own prose and import list, above
     * everything: reading those as the call would make the order assertion pass on any arrangement
     * of the code, including a wrong one.
     */
    private fun source(): String =
        listOf(
            "src/main/java/com/voxapps/expenses/receiver/PaymentNotificationListenerService.kt",
            "vox-expenses/src/main/java/com/voxapps/expenses/receiver/PaymentNotificationListenerService.kt"
        ).map(::File).first { it.exists() }.readText()
            .lineSequence()
            .filterNot { line ->
                val t = line.trim()
                t.startsWith("import ") || t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")

    /**
     * The listener composes no prompt of its own. The only prompt that can be sent is the one the
     * flow produces, and the flow produces it only where the policy asked for it. One built here
     * would bypass the level entirely.
     */
    @Test
    fun `the listener never composes a prompt itself`() {
        val text = source()
        assertTrue(
            "the capture has to run through the shared flow",
            text.contains("RecordFlow.dispatch(")
        )
        assertFalse(
            "a prompt built here would bypass the level entirely",
            text.contains("NotificationExpenseParsePromptBuilder.build(")
        )
    }

    /** And the listener sends a request only in the flow's own send step, once the policy asked for
     *  one. */
    @Test
    fun `sending happens only inside the flow's own send step`() {
        val text = source()
        val dispatch = text.indexOf("RecordFlow.dispatch(")
        val send = text.indexOf("pendingLlmRequestQueue.enqueueAndSend(")
        assertTrue("nothing is sent before the flow has decided", dispatch in 0 until send)
    }

    /** The prompt of a gutted delivery holds a title at the most, so the answer to it must not end
     *  the capture. Only the listener knows which it was. */
    @Test
    fun `a question without a body is held as one`() {
        val text = source()
        assertTrue(text.contains("redacted = redacted || fullText == null"))
        assertTrue(text.indexOf("redacted = redacted\n") > text.indexOf("ScanPreParse("))
    }

    /** The flow's source for the rules below, its comments and imports included. */
    private fun flowSource(): String =
        listOf(
            "src/main/java/com/voxapps/expenses/domain/llm/NotificationExpenseFlow.kt",
            "vox-expenses/src/main/java/com/voxapps/expenses/domain/llm/NotificationExpenseFlow.kt"
        ).map(::File).first { it.exists() }.readText()

    /**
     * Auto-accept is asked about on the half of the flow that files the record.
     *
     * The policy consults `autoAcceptWhenProven` when a capture is *dispatched*, and a reply
     * arriving later never passes through the policy at all — so a delivery half that does not ask
     * files an answered notification whatever the setting says. A behavioural test cannot catch
     * that without a device, a database and a broadcast.
     */
    @Test
    fun `the record is filed only when auto-accept allows it`() {
        val text = flowSource()
        val commit = text.indexOf("override suspend fun commit(")
        val create = text.indexOf("createExpenseFromParsed", commit)
        val asks = text.indexOf("autoAcceptWhenProven()", commit)

        assertTrue("commit has to ask before it files", asks in 0 until create)
        assertTrue(
            "and queue when the answer is not allowed to file itself",
            text.indexOf("queueForReview(reading, parsed)", commit) in 0 until create
        )
    }

    /**
     * A model saying nothing for a field says it with an empty string as readily as by omitting it.
     * `?:` catches only the omission. An empty string that passed for an answer would stand where
     * the device read a value from the notification's own characters, so the fallback itself counts
     * a blank as absent.
     */
    @Test
    fun `a blank field from the model falls back to what the device read`() {
        val text = flowSource()
        assertTrue(
            "the fallback has to treat blank as absent",
            text.contains("fun String?.orRead(")
        )
        assertFalse(
            "a raw elvis on a model field lets an empty string through",
            Regex("""parsed\?\.(vendor|title|category|currency)\s*\?:""").containsMatchIn(text)
        )
    }

    /**
     * The source notification's key has to reach every entry queued from a reading, not only a
     * redacted one — it is what lets a repeat capture of the same still-shade notification fold
     * into its existing row instead of appending a duplicate, and what lets approving/dismissing it
     * later take the notification out of the shade too. A gate here would silently drop that for
     * every entry the gate excludes.
     */
    @Test
    fun `queueForReview keeps the source key for every entry, not only a redacted one`() {
        val text = flowSource()
        assertTrue(text.contains("sourceKey = f?.sourceKey"))
        assertFalse(
            "a redacted-only gate here strands every ordinary entry without a dedup/dismiss key",
            text.contains("sourceKey = f?.sourceKey.takeIf")
        )
    }

    @Test
    fun `only the none setting keeps the sentence on the device`() {
        assertEquals(
            LlmLevel.NONE,
            ExpensesSettings.notificationLevelOf(ExpensesSettings.NOTIFICATION_MODEL_NONE)
        )
        assertEquals(
            LlmLevel.FULL,
            ExpensesSettings.notificationLevelOf(ExpensesSettings.NOTIFICATION_MODEL_FULL)
        )
        assertTrue(LlmLevel.NONE.staysOnDevice)
        assertFalse(LlmLevel.FULL.staysOnDevice)
    }

    /** An install that never touched the setting asks a model: the full level is the default. A
     *  default that kept the sentence on the device would leave its meaning to a person, on an
     *  install where nobody chose that. */
    @Test
    fun `the default is unchanged behaviour`() {
        assertEquals(LlmLevel.FULL, ExpensesSettings.notificationLevelOf(ExpensesSettings().notificationModelUse))
    }
}
