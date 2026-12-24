package com.voxapps.textmatch.extract

/**
 * Reads a printed figure as a number. Both separator conventions resolve without assuming a
 * locale: with both present the rightmost is the decimal one; with one present it is decimal only
 * when one or two digits follow it — what separates the thousands run "1.234" from the amount
 * "12.34". The extractors here and readers of `:core:docread` share this rule, since a copy of a
 * parsing rule that drifts is a wrong amount in a record.
 */
object AmountText {

    /** A figure with an optional thousands run and an optional fractional part, either
     *  convention. Bare integers qualify — not every document prints minor units. */
    val pattern = Regex("""$START\d{1,3}(?:[ .,]\d{3})*(?:[.,]\d{1,2})?|$START\d+(?:[.,]\d{1,2})?""")

    /**
     * A figure a document *printed as an amount*: minor units required, and a thousands run only
     * where one actually follows.
     *
     * The distinction earns its place on scanned text. Recognition runs a stray number into the
     * amount beside it, and under [pattern] the stray one is a figure too, which then competes to be
     * somebody's total. Requiring the fractional part leaves it out, except where it can be a
     * thousands group: a space counts as a thousands separator whether or not one is meant, so up to
     * three digits ahead of an amount with three integer digits are read as part of that amount.
     * Callers that want figures without minor units too use [pattern].
     */
    val printed = Regex("""$START(?:\d{1,3}(?:[ .,]\d{3})+[.,]\d{1,2}|\d+[.,]\d{1,2})""")

    /**
     * A match may not begin part way through a number.
     *
     * Without this, a search goes on from inside a number, so the last digits of a long one open a
     * thousands run with the figure after the space: a reading the page never printed. Anchoring
     * every reading to where a number actually starts removes that whole class of invented figure.
     */
    private const val START = "(?<![\\d.,])"

    fun normalize(raw: String): Double? {
        val cleaned = raw.replace(" ", "")
        val lastDot = cleaned.lastIndexOf('.')
        val lastComma = cleaned.lastIndexOf(',')
        val decimalAt = maxOf(lastDot, lastComma)
        val normalized = when {
            lastDot >= 0 && lastComma >= 0 ->
                cleaned.substring(0, decimalAt).replace(Regex("""[.,]"""), "") +
                    "." + cleaned.substring(decimalAt + 1)
            decimalAt >= 0 && cleaned.length - decimalAt - 1 in 1..2 ->
                cleaned.substring(0, decimalAt) + "." + cleaned.substring(decimalAt + 1)
            else -> cleaned.replace(Regex("""[.,]"""), "")
        }
        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
}

/**
 * Every figure with a currency marker directly beside it, either side, either spelling. The
 * marker requirement is what separates money from the other numbers a message carries — card
 * fragments, reference codes, counts. Reports all of them, in document order (field by field,
 * line by line, left to right within a line); choosing among them is the caller's — see
 * [com.voxapps.textmatch.extract.TwoFieldPreParse]'s handling of the purchase-plus-balance case,
 * which relies on that ordering.
 */
object CurrencyMarkedAmounts {

    private val marked = Regex(
        """(?:(?:RON|LEI|EUR|USD|GBP|CHF|[\p{Sc}])\s?(${AmountText.pattern.pattern}))""" +
            """|(?:(${AmountText.pattern.pattern})\s?(?:RON|LEI|EUR|USD|GBP|CHF|[\p{Sc}]))""",
        RegexOption.IGNORE_CASE
    )

    fun find(text: String): List<AmountFinding> {
        val out = mutableListOf<AmountFinding>()
        text.lineSequence().forEachIndexed { index, line ->
            marked.findAll(line).forEach { m ->
                val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
                AmountText.normalize(raw)?.takeIf { it > 0.0 }?.let {
                    out += AmountFinding(value = it, label = "currency", raw = m.value, lineIndex = index)
                }
            }
        }
        return out
    }
}
