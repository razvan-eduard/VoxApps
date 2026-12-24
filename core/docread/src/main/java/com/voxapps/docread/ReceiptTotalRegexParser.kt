package com.voxapps.docread

import com.voxapps.textmatch.extract.LabelledAmountExtractor

/**
 * Expenses' reading of a document's total. The finding of candidates belongs to
 * [LabelledAmountExtractor], which reports every amount printed under one of the labels below and
 * rules on none of them; what remains here is the part that is an expense decision rather than a
 * fact about text.
 *
 * That decision is to take the largest candidate. Where a document states several totals, the
 * inclusive one is the amount the record is for — a subtotal, a per-period charge or a tax line is
 * smaller than the sum containing it. Labels are required, which is what keeps figures that
 * routinely exceed the total out of the running: cash tendered, a credit limit and a carried-over
 * balance are printed under headings of their own. Such a figure is a candidate only where one of
 * the labels stands on its line, or on the line before it when that one holds no figure.
 *
 * Largest-wins is an opinion, though, and one document can hold several honest totals — a bill that
 * suggests what to add for service prints a labelled total per suggestion, every one of them above
 * the amount actually charged. [others] exists for that: the runners-up, offered so the arithmetic
 * can settle which was the real one. [ScanReading] tries them after this parser's answer, and takes
 * one only in a reading whose rows reconcile.
 */
object ReceiptTotalRegexParser {

    /**
     * Words that introduce a total, matched case-insensitively as substrings so the qualified forms
     * documents print are covered too ("Total de plată", "TOTAL LEI", "Gesamtbetrag"). Substring
     * matching also admits "subtotal". A total that contains it is at least as large, so the
     * largest-wins rule passes it over; where a discount takes the total below it, it is the one
     * taken.
     */
    private val totalLabels = listOf(
        "total", "totaal", "totalt", "gesamt", "summe", "suma", "sumă", "importe",
        "montant", "de plata", "de plată", "amount due", "balance due"
    )

    /** Labels naming an INVOICE's own total. It is reported beside the largest labelled amount,
     *  which on an invoice routinely includes a carried-over balance, and dropped where it is no
     *  smaller. */
    private val invoiceTotalLabels = listOf(
        "total factura", "total factură", "invoice total", "total invoice",
        "rechnungsbetrag", "total facture"
    )

    /** Labels naming a balance carried from before this document. */
    private val previousBalanceLabels = listOf(
        "sold anterior", "sold precedent", "previous balance", "saldo anterior",
        "restanta", "restanță", "restante", "restanțe", "overdue"
    )

    data class Result(
        /** The record's headline amount: the grand total, what actually gets paid. From [parse] it
         *  is the LARGEST labelled total, or [invoiceTotal] where only that one is labelled; an
         *  invoice's smaller figures are extras. */
        val total: Double?,
        /** The invoice's OWN charges when labelled. [parse] drops them where they are no smaller
         *  than the largest amount under the total labels, which keeps them where a larger total
         *  with a carried balance is printed. The deterministic line-items gate validates against
         *  THIS where it is set, since items sum to the invoice's own charges, never to someone's
         *  unpaid history. */
        val invoiceTotal: Double? = null,
        val previousBalance: Double? = null
    )

    fun parse(text: String): Result {
        val largest = LabelledAmountExtractor.find(text, totalLabels).maxOfOrNull { it.value }
        val invoiceTotal = LabelledAmountExtractor.find(text, invoiceTotalLabels).maxOfOrNull { it.value }
            ?.takeIf { largest == null || it < largest }
        val previousBalance = LabelledAmountExtractor.find(text, previousBalanceLabels).maxOfOrNull { it.value }
        return Result(
            total = largest ?: invoiceTotal,
            invoiceTotal = invoiceTotal,
            previousBalance = previousBalance
        )
    }

    /**
     * Every other labelled total in [text], largest first, without the one [parse] already returned.
     *
     * Offered to the reading as further candidates to try after that one, never ahead of it, so a
     * document whose rows add up to a figure this parser passed over can still prove it.
     */
    fun others(text: String): List<Double> {
        val all = LabelledAmountExtractor.find(text, totalLabels).map { it.value }
        val chosen = all.maxOrNull() ?: return emptyList()
        return all.filterNot { it == chosen }.distinct().sortedDescending()
    }
}
