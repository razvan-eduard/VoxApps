package com.voxapps.docread

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reading that adds up perfectly, to the wrong figure.
 *
 * The table of the fixture carries a value column and, as its last, a tax column, so a pattern
 * taking the last amount on each row reads the tax throughout. Those rows sum to the tax total,
 * which the document really does print, and a reading that took it for a target would close.
 *
 * What makes the case worth keeping is that nothing about it looks wrong: every row reconstructs an
 * amount actually on the page, and their sum is actually printed on it. Only the document's own
 * arithmetic distinguishes the two figures — the smaller is a share of the larger that a tax can be
 * and the two add to the printed total, so the smaller is the tax on the larger, and line items sum
 * to the net, not to its tax.
 */
class VatColumnIsNotATargetTest {

    private val scan: String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("scan-invoice-vat-column.txt"))
            .bufferedReader().use { it.readText() }

    /** What the value column sums to, and the tax on it; the two make the printed total. */
    private val net = 384.29
    private val tax = 80.71

    @Test
    fun `the tax total is not a figure line items may sum to`() {
        val targets = LineItemBattery.Targets(
            invoiceTotal = 465.00,
            labelledOther = listOf(net, tax, 465.00)
        )
        val accepted = targets.accepted()
        assertTrue("the net has to stay acceptable", accepted.any { kotlin.math.abs(it - net) <= 0.02 })
        assertTrue("the tax must not be acceptable", accepted.none { kotlin.math.abs(it - tax) <= 0.02 })
    }

    /** A balance carried forward pairs with the invoice total arithmetically, as a tax does with
     *  its net. Here the smaller of the two is a greater share of the larger than a tax can be, so
     *  the rate bound keeps both. */
    @Test
    fun `a balance carried forward is still acceptable`() {
        val targets = LineItemBattery.Targets(
            invoiceTotal = 66.63,
            labelledOther = listOf(22.21, 44.42, 66.63)
        )
        val accepted = targets.accepted()
        assertTrue(accepted.any { kotlin.math.abs(it - 22.21) <= 0.02 })
        assertTrue(accepted.any { kotlin.math.abs(it - 44.42) <= 0.02 })
    }

    /**
     * End to end on the scan itself. The tax total is no target, so this must not come back as
     * items summing to it — either the value column is read, or nothing is, and an empty result is
     * the safe half of that.
     */
    @Test
    fun `the scan no longer reads its tax column as line items`() {
        val result = ScanReading.of(scan, TableItemsPreParse.plainText(scan))
        val items = result.items
        if (items != null) {
            val sum = items.sumOf { it.quantity * it.unitPrice }
            assertNotEquals("the tax column must not be read as the line values", tax, sum, 0.02)
        }
    }
}
