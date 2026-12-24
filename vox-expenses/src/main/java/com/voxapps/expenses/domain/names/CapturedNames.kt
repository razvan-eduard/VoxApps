package com.voxapps.expenses.domain.names

import com.voxapps.expenses.data.FieldVocabularies
import com.voxapps.textmatch.extract.VocabularyClassifier
import com.voxapps.textmatch.extract.VocabularyFinding

/**
 * The names a scanned page's own text carries: the bank and the shop, wherever on the page a term
 * of this app's lists is printed.
 *
 * A notification and a scanned page are different shapes — two short fields against a wall of
 * printed lines — so a notification has a reading of its own (see
 * [com.voxapps.expenses.domain.llm.NotificationPreParse]). But *the names* are the same question
 * asked of the same lists, and a name that is read here is asked of no model.
 *
 * The certainty rule: exactly one, or nothing. Text naming two banks has named neither, and picking
 * the first would be picking by position.
 */
object CapturedNames {

    data class Read(val bank: String?, val vendor: String?)

    fun of(text: String?, vocabularies: List<VocabularyClassifier.Vocabulary>): Read {
        if (text.isNullOrBlank()) return Read(null, null)
        val findings = VocabularyClassifier.classify(text, vocabularies)
        return Read(
            bank = soleTerm(findings, FieldVocabularies.VOCAB_BANK),
            vendor = soleTerm(findings, FieldVocabularies.VOCAB_VENDOR)
        )
    }

    /** The listed spelling, not the line it was found in — one merchant written three ways across a
     *  month of documents is still one merchant, and the word somebody put in the list is what they
     *  call it. */
    private fun soleTerm(
        findings: List<VocabularyFinding>,
        vocabulary: String
    ): String? = findings
        .filter { it.vocabulary == vocabulary }
        .map { it.term }
        .distinctBy { it.lowercase() }
        .singleOrNull()
}
