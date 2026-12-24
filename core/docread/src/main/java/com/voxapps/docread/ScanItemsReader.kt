package com.voxapps.docread

import com.voxapps.logging.Logger

private const val TAG = "ScanItemsReader"

/**
 * The one place a scan's line items are read deterministically.
 *
 * Two readings are tried against the same document, in order of how much of the page's structure
 * they rely on: the geometric column reconstruction first, then the text patterns
 * ([LineItemBattery]), over the items section and over the plain reading-order text. Every one of
 * them has to end at the same place, rows that sum to a figure the document prints. The looser a
 * text pattern is, the likelier it reaches one by chance.
 *
 * Callers get items or nothing. A document none of the readings can explain produces no items at
 * all, which is the outcome that matters: an empty list is a record a person can complete, while an
 * invented one is a record they have to notice is wrong first.
 */
object ScanItemsReader {

    /** @property templateId which reading answered; [read] takes it as preferredTemplateId. */
    data class Result(val items: List<TableItemsPreParse.Item>, val templateId: String)

    fun read(
        rawText: String,
        totals: ReceiptTotalRegexParser.Result,
        preferredTemplateId: String? = null,
        templates: List<LineItemBattery.Template> = LineItemBattery.BUILT_IN,
        quiet: Boolean = false
    ): Result? {
        val sections = ReceiptSections.split(rawText)
        val targets = LineItemBattery.Targets(
            invoiceTotal = totals.invoiceTotal ?: totals.total,
            // The pre-tax subtotal and the tax are not told by their captions here, so both stay
            // null. Where the document prints them they come in below, among the bare figures.
            netSubtotal = null,
            vatTotal = null,
            // The amounts printed in the foot, labelled or not, and those of a totals row inside
            // the table. A subtotal is routinely printed above its totals block with the caption to
            // one side, and OCR loses captions far more readily than it loses figures. Admitting
            // the bare figures costs little, because a candidate still has to reconstruct every
            // row's own amount and sum to one of them, and a figure that the page shows to be the
            // tax on another is taken out (see LineItemBattery.Targets).
            labelledOther = footerAmounts(sections.footer) + totalsRowAmounts(sections.itemBlocks)
        )

        // The column reconstruction still reads the table its own way — it resolves which column is
        // which by arithmetic rather than by a declared order, which is stronger than any pattern
        // when the geometry survived.
        // One photo's table at a time, and only the items section of it. A letterhead reconstructs
        // into rows too, with a column count of its own, and the columnar parse requires every row
        // to agree on how many columns there are — so an address block above the table, or a second
        // photograph whose columns came out differently, is enough to disqualify a perfect table.
        // The first block that proves itself wins; a stitched capture's shots are competing
        // readings of the same rows, so the best one is the answer rather than their sum.
        val columnar = sections.itemBlocks
            .firstNotNullOfOrNull { block -> TableItemsPreParse.parse(block, targets.invoiceTotal) }
            ?.map { LineItemBattery.Row(it.name, it.quantity, it.unitPrice, it.vatAmount) }

        // Two bodies of text are worth reading, and which one carries the rows varies by scan.
        //
        // The items section holds the column reconstruction, whose cells are separated by " | " and
        // whose gaps are "-" — a shape the stricter patterns cannot match, so it is flattened back
        // to plain spacing for them. The plain reading-order text is the other: it sits before the
        // markers, belongs to no section, and on a well-photographed page a row of it already ends
        // in its quantity, unit price and value, exactly what the strict pattern wants. A
        // reconstruction that fragmented a row can leave the plain text the better of the two, so
        // both are offered and the arithmetic decides.
        val candidates = (sections.itemBlocks.map { flattenColumns(it) } + sections.plain)
            .filter { it.isNotBlank() }

        val reading = candidates.firstNotNullOfOrNull { text ->
            LineItemBattery.read(
                itemsText = text,
                targets = targets,
                columnarRows = columnar,
                preferredTemplateId = preferredTemplateId,
                templates = templates
            )
        } ?: run {
            // Quiet while a combination search is still trying other footers: a failed candidate is
            // an ordinary step of the search, not an outcome worth reporting.
            if (!quiet) {
                Logger.d(
                    TAG,
                    "No reading of this document reconciles — emitting no items " +
                        "(targets: ${targets.accepted().joinToString()})"
                )
            }
            return null
        }

        Logger.d(
            TAG,
            "Items read by '${reading.templateId}': ${reading.rows.size} row(s) summing to " +
                "${reading.matchedTarget}, which the document prints"
        )
        return Result(
            items = reading.rows.map {
                TableItemsPreParse.Item(
                    name = it.name,
                    quantity = it.quantity,
                    unitPrice = it.unitPrice,
                    vatAmount = it.vatAmount
                )
            },
            templateId = reading.templateId
        )
    }

    /**
     * Every figure this document prints where a total may appear — its foot, and any totals row
     * carried inside the table. Offered so a caller can re-derive the totals from the amounts when
     * the captions are not to be trusted; see [InvoiceTotalsReconciler.repair].
     */
    fun printedAmounts(rawText: String): List<Double> {
        val sections = ReceiptSections.split(rawText)
        return (footerAmounts(sections.footer) + totalsRowAmounts(sections.itemBlocks)).distinct()
    }

    /**
     * Every amount printed in the document's foot.
     *
     * Deliberately unfussy: a figure only becomes a target by having a correct-looking item list sum
     * to it exactly, so there is no need to decide here which of them is a total. Bounded so a long
     * footer cannot turn into a lottery of candidates.
     */
    private fun footerAmounts(footer: String): List<Double> =
        com.voxapps.textmatch.extract.AmountText.printed.findAll(footer)
            .mapNotNull { com.voxapps.textmatch.extract.AmountText.normalize(it.value) }
            .filter { it > 0.0 }
            .distinct()
            .take(MAX_FOOTER_CANDIDATES)
            .toList()

    /**
     * The amounts on a totals row printed *inside* the table.
     *
     * A subtotal line is part of the table to the eye — same columns, same ruling — so the
     * reconstruction files it among the rows, and it arrives with its description cell empty
     * because a total names no product. That empty description is the signal, and
     * [TableItemsPreParse] reads it the same way: it makes no item of such a row. The row is no
     * *item*, but it is *evidence*: a foot can hold the grand totals alone, and then this row is
     * where the document prints what its rows add up to.
     */
    private fun totalsRowAmounts(itemBlocks: List<String>): List<Double> =
        itemBlocks.flatMap { block ->
            val rows = block.lines().filter { it.contains(" | ") }
            val descriptionless = rows.filter { it.substringBefore(" | ").isBlank() }
            // A subtotal is the exception in a table, not the rule. Where most of a block's rows
            // have no description, the descriptions were lost rather than never written — a poorly
            // framed photograph of the same table does exactly that — and its figures are stray item
            // amounts, which as targets would invite a wrong reading to match one of them.
            val described = rows.size - descriptionless.size
            if (descriptionless.size > MAX_TOTALS_ROWS || described < MIN_DESCRIBED_ROWS) {
                emptyList()
            } else {
                descriptionless.flatMap { line -> com.voxapps.textmatch.extract.AmountText.printed.findAll(line).map { it.value }.toList() }
            }
        }
            .mapNotNull { com.voxapps.textmatch.extract.AmountText.normalize(it) }
            .filter { it > 0.0 }
            .distinct()
            .take(MAX_FOOTER_CANDIDATES)

    /** More descriptionless rows than this and they are not subtotals but damage. */
    private const val MAX_TOTALS_ROWS = 2

    /** A block with fewer described rows than this is not a table anyone can reason about. */
    private const val MIN_DESCRIBED_ROWS = 3

    /**
     * The reconstruction's rows as ordinary spaced text: cell separators become spaces and empty
     * cells disappear.
     *
     * The columns are still doing their work — this is the reconstruction's own row grouping, which
     * is what makes each line one printed row — but the patterns read words and numbers, not a
     * table format, so the punctuation that carried the structure is removed before they see it.
     */
    private fun flattenColumns(itemsSection: String): String =
        itemsSection.lines()
            .joinToString("\n") { line ->
                line.split(" | ")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != "-" }
                    .joinToString(" ")
            }
            .trim()

    
    /** A foot holds a handful of figures; anything past that is not a totals block. */
    private const val MAX_FOOTER_CANDIDATES = 12
}
