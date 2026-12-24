package com.voxapps.docread

import com.voxapps.textmatch.extract.AmountText
import kotlin.math.abs

/**
 * Reads line items by trying every way it knows and keeping the one the document's own arithmetic
 * proves.
 *
 * No template is trusted for looking plausible. A candidate is accepted only when both hold:
 *
 *  1. every row read as a quantity, a unit price and a value multiplies out,
 *     `quantity × unitPrice = value`. A row read by its value without a unit price has no such
 *     check: the loosest pattern reads every row so, and so do the columns where no two of them
 *     multiply to the value; and
 *  2. the rows together sum to a figure the document actually prints — the invoice's own total, its
 *     net subtotal, that subtotal plus its VAT, or a bare figure of its foot or of a totals row
 *     ([Targets]). On a page without marked sections the foot is the whole plain text.
 *
 * That is what makes trying many candidates safe rather than reckless. A template written for
 * someone else's receipt has to sum to a printed figure by chance before it can damage this one;
 * short of that it loses and nothing is emitted. The loosest pattern is the likeliest to meet such
 * a chance, which is why it stands last in [BUILT_IN].
 *
 * The sum may miss the figure by the rounding of the printed cents and no more. With a list of
 * candidates, a percentage tolerance would eventually crown a wrong reading by luck.
 */
object LineItemBattery {

    /** Slack for one comparison: printed figures are rounded to the cent and rows accumulate that. */
    private const val TOLERANCE = 0.02

    data class Row(val name: String, val quantity: Double, val unitPrice: Double, val vatAmount: Double? = null) {
        val value: Double get() = quantity * unitPrice
    }

    /**
     * @property templateId which candidate read the document; [read] takes it as
     *  preferredTemplateId.
     * @property matchedTarget the printed figure the rows summed to, i.e. what proved them.
     */
    data class Reading(val templateId: String, val rows: List<Row>, val matchedTarget: Double)

    /**
     * The figures a correct item list is allowed to sum to.
     *
     * [labelledOther] are the amounts printed in the document's foot or on a totals row of its
     * table, taken whether a label names them or not — a subtotal above a totals block, a figure
     * whose caption was lost to OCR. They are admitted as candidates because the check they face is
     * not "is this number plausible" but "do the rows, each reconstructing its own printed amount,
     * sum to it" — which a number that means something else seldom survives. The tax can, so it is
     * left out where the document prints it with its net and their sum. Requiring a caption instead
     * would throw away correct readings for want of a word.
     */
    data class Targets(
        val invoiceTotal: Double?,
        val netSubtotal: Double? = null,
        val vatTotal: Double? = null,
        val labelledOther: List<Double> = emptyList()
    ) {
        internal fun accepted(): List<Double> {
            val labelled = InvoiceTotalsReconciler.acceptedTargets(invoiceTotal, netSubtotal, vatTotal)
            // Only the unlabelled figures are filtered: a total this app recognised by its caption
            // says what it is, and a small invoice against a large balance carried forward would
            // otherwise look like tax on that balance.
            return labelled +
                InvoiceTotalsReconciler.withoutTaxComponents(labelledOther, labelled + labelledOther)
        }
    }

    /**
     * @property continuation the shape of a line that is no row itself and belongs to the
     *  description of one — matched *before* the row it precedes, the way a wrapped description is
     *  printed above the line holding its amounts.
     */
    data class Template(
        val id: String,
        val row: Regex,
        val continuation: Regex? = null,
        /**
         * Whether a row's description is the single line above it rather than everything unmatched
         * since the last row.
         *
         * Accumulating is right where a description wraps: the lines belong together and the row is
         * their conclusion. It is wrong where the name is simply printed above its figures, because
         * then everything before the first row — the letterhead, the address, the column captions —
         * has nowhere else to go and lands on it.
         */
        val descriptionIsTheNearestLine: Boolean = false
    )

    /**
     * The patterns, the loosest one last.
     *
     * Order is the only priority mechanism: the first candidate that reconciles wins, so a pattern
     * that constrains more — one demanding a quantity, a unit price and a value — gets to answer
     * before one that would match almost any line with a number at the end.
     */
    val BUILT_IN: List<Template> = listOf(
        // Row ends in quantity, unit price, value (and possibly VAT), with the description before
        // them; unnumbered lines above continue that description. This is the shape of an invoice
        // whose service descriptions wrap over several printed lines.
        Template(
            id = "numeric-tail",
            row = Regex("""^(?<desc>.*?\S)\s+(?<qty>-?[\d.,]+)\s+(?<unit>-?[\d.,]+)\s+(?<value>-?[\d.,]+)(?:\s+-?[\d.,]+)?\s*$"""),
            continuation = Regex("""^\s*(?<desc>[^\d\s][^\d]*)$""")
        ),
        // "Paine integrala 500g 1 buc x 6,50 RON ..... 6,50 RON" — a fiscal receipt line, where the
        // unit of measure, the currency and the dotted filler are all optional noise.
        Template(
            id = "qty-unit-x-price-value",
            row = Regex(
                """^(?<desc>.+?)\s+(?<qty>[\d.,]+)\s*[a-zA-Z]{0,4}\s*[xX*]\s*(?<unit>[\d.,]+)\s*[a-zA-Z]{0,4}\s*\.*\s*(?<value>[\d.,]+)\s*[a-zA-Z]{0,4}\s*$"""
            )
        ),
        // The same without a separate line total: quantity times price IS the amount.
        Template(
            id = "qty-x-price",
            row = Regex("""^(?<desc>.+?)\s+(?<qty>[\d.,]+)\s*[xX*]\s*(?<unit>[\d.,]+)\s*$""")
        ),
        // Quantity first, then the name, then one amount — tills and restaurant bills.
        Template(
            id = "qty-first",
            row = Regex("""^(?<qty>\d{1,3})\s+(?<desc>\D.*?)\s+(?<value>[\d.,]+)\s*$""")
        ),
        // A row that is figures only, with its name printed on the line above. Every pattern before
        // this one wants the description beside the numbers, and the continuation they carry extends
        // a description onto a row that already has one — neither reaches a row that has none, so no
        // amount of loosening them expresses this shape.
        //
        // Strict where it can afford to be: all three figures must carry two decimals, which is what
        // keeps a line of column numbers or of bare counts from passing as a row.
        //
        // A column rule printed hard against a figure survives recognition in three ways — kept as
        // a bar, absorbed onto the number as a trailing 1, or lost entirely — so all three are
        // admitted between columns. Dropping that digit is safe: as a third decimal it is worth a
        // thousandth, and the row's own multiplication still has to close.
        Template(
            id = "figures-under-name",
            row = Regex("""^\W*(?<qty>\d+[.,]\d{2})1?\s*\|?\s+(?<unit>\d+[.,]\d{2})1?\s*\|?\s+(?<value>\d+[.,]\d{2})\s*$"""),
            continuation = Regex("""^\s*(?<desc>(?=.*\p{L}).+?)\s*$"""),
            descriptionIsTheNearestLine = true
        ),
        // Weakest on purpose, and therefore last: a name and one amount. It matches nearly any line,
        // so it only ever survives on a document where the sum reconciles exactly.
        Template(
            id = "name-amount",
            row = Regex("""^(?<desc>[^\d\s].*?)\s+(?<value>[\d.,]+)\s*$""")
        )
    )

    /**
     * The reading the document proves, or null when nothing does.
     *
     * [columnarRows] is the geometric reconstruction's own answer (see [TableItemsPreParse]) — it is
     * tried first when present, because columns recovered from the page's geometry beat any guess
     * made from flattened text. [preferredTemplateId] is a hint, not a decision: it is tried before
     * the rest and, failing to reconcile, simply falls back to the full run.
     */
    fun read(
        itemsText: String,
        targets: Targets,
        columnarRows: List<Row>? = null,
        preferredTemplateId: String? = null,
        templates: List<Template> = BUILT_IN
    ): Reading? {
        if (targets.accepted().isEmpty()) return null

        columnarRows?.let { rows ->
            proven(rows, targets)?.let { return Reading("columnar", rows, it) }
        }

        val ordered = preferredTemplateId
            ?.let { id -> templates.filter { it.id == id } + templates.filter { it.id != id } }
            ?: templates

        for (template in ordered) {
            val rows = applyTemplate(itemsText, template)
            if (rows.size < MIN_ROWS) continue
            proven(rows, targets)?.let { return Reading(template.id, rows, it) }
        }
        return null
    }

    /** A single row proves nothing — one line matching one pattern is a coincidence, not a table. */
    private const val MIN_ROWS = 2

    /** The printed figure these rows sum to, or null if they sum to none of them. */
    private fun proven(rows: List<Row>, targets: Targets): Double? {
        if (rows.isEmpty()) return null
        val sum = rows.sumOf { it.value }
        return targets.accepted().firstOrNull { abs(sum - it) <= TOLERANCE }
    }

    private fun applyTemplate(itemsText: String, template: Template): List<Row> {
        val rows = mutableListOf<Row>()
        val pendingDescription = StringBuilder()

        for (line in itemsText.lines()) {
            if (line.isBlank()) continue

            val match = template.row.find(line)
            if (match == null) {
                // Only a template that says descriptions wrap keeps unmatched lines; for every other
                // one an unmatched line is simply not a row.
                template.continuation?.find(line)?.let { cont ->
                    val text = cont.groupOrNull("desc")?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        if (template.descriptionIsTheNearestLine) pendingDescription.setLength(0)
                        if (pendingDescription.isNotEmpty()) pendingDescription.append(' ')
                        pendingDescription.append(text)
                    }
                }
                continue
            }

            val qty = match.groupOrNull("qty")?.let { AmountText.normalize(it) } ?: 1.0
            val unit = match.groupOrNull("unit")?.let { AmountText.normalize(it) }
            val value = match.groupOrNull("value")?.let { AmountText.normalize(it) }

            // A pattern that names no quantity means one piece. Of the unit price and the value,
            // either gives the other. A row that cannot be completed — or whose printed figures
            // contradict each other — ends the candidate, which is what stops a pattern from
            // matching a line it does not understand.
            val unitPrice = when {
                unit != null && value != null -> {
                    if (qty <= 0.0 || abs(qty * unit - value) > TOLERANCE) return emptyList()
                    unit
                }
                unit != null -> unit
                value != null && qty > 0.0 -> value / qty
                else -> return emptyList()
            }
            if (unitPrice <= 0.0 || qty <= 0.0) return emptyList()

            val own = match.groupOrNull("desc")?.trim().orEmpty()
            val name = listOf(pendingDescription.toString().trim(), own)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            pendingDescription.setLength(0)
            if (name.isEmpty()) return emptyList()

            rows += Row(name = name, quantity = qty, unitPrice = unitPrice)
        }
        return rows
    }

    /** Named groups a pattern may or may not declare — asking for an absent one must not throw. */
    private fun MatchResult.groupOrNull(name: String): String? =
        runCatching { groups[name]?.value }.getOrNull()?.takeIf { it.isNotBlank() }
}
