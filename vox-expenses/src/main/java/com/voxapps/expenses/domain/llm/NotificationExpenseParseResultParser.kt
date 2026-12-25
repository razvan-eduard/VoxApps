package com.voxapps.expenses.domain.llm

import com.voxapps.datahygiene.optCleanString
import com.voxapps.expenses.data.TransactionDirection
import org.json.JSONObject

/**
 * Parses Commander's reply to a [NotificationExpenseParsePromptBuilder] request. The two ways for a
 * reply to hold no expense are told apart: [declines] knows an answer that the message is not a
 * payment, which ends the capture, and [parse] returns null for whatever else yields none, which
 * leaves an entry in the review queue (see [com.voxapps.recordflow.RecordFlow.deliver]).
 */
object NotificationExpenseParseResultParser {
    data class Parsed(
        val title: String?,
        val totalAmount: Double,
        val currency: String?,
        val vendor: String?,
        val category: String?,
        val bank: String?,
        val direction: TransactionDirection = TransactionDirection.OUTGOING
    )

    /**
     * [presetAmount] is a deterministically pre-resolved amount the prompt told the model not to
     * produce (see NotificationPreParse) — the reply lacking one is then by design, not a failed
     * parse, and the preset value is the record's amount.
     *
     * [presetIsPayment]: the template memory confirmed this shape is a transaction and the prompt
     * neither asked the question nor offered the escape — a reply without the field is then by
     * design, not a rejection.
     */
    fun parse(json: String, presetAmount: Double? = null, presetIsPayment: Boolean = false): Parsed? = try {
        val o = JSONObject(json)
        if (!presetIsPayment && !o.optBoolean("isPayment", false)) {
            null
        } else {
            val totalAmount = presetAmount ?: (if (o.has("totalAmount") && !o.isNull("totalAmount")) {
                o.optDouble("totalAmount").takeIf { !it.isNaN() }
            } else {
                null
            } ?: return null)

            Parsed(
                title = o.optCleanString("title").dropIfExamplePlaceholder(),
                totalAmount = totalAmount,
                currency = o.optCleanString("currency"),
                vendor = o.optCleanString("vendor").dropIfExamplePlaceholder(),
                category = o.optCleanString("category"),
                bank = o.optCleanString("bank"),
                direction = o.optTransactionDirection()
            )
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Whether the reply says outright that the message is not a payment. A reply without the field,
     * or one that cannot be read, says nothing of the kind. Nor does any reply where
     * [presetIsPayment] holds, since the prompt did not ask then.
     */
    fun declines(json: String, presetIsPayment: Boolean = false): Boolean = try {
        !presetIsPayment && !JSONObject(json).optBoolean("isPayment", true)
    } catch (e: Exception) {
        false
    }

    /**
     * A prompt-level "don't copy this" instruction can't be trusted to actually stop a small local
     * model from leaking few-shot example content into the reply for a notification that names a
     * merchant of its own. This is the deterministic backstop — strip the field back out in code
     * regardless of what the model does, rather than relying on wording alone.
     */
    private fun String?.dropIfExamplePlaceholder(): String? =
        if (this != null && this.equals(NotificationExpenseParsePromptBuilder.EXAMPLE_VENDOR_PLACEHOLDER, ignoreCase = true)) {
            null
        } else {
            this
        }
}
