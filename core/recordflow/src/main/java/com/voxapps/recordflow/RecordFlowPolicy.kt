package com.voxapps.recordflow

/**
 * What the device established on its own, before anything was asked of a model.
 *
 * [usable] is the floor: whether there is enough here to be worth keeping at all — an amount for an
 * expense, a body for a note. Below it there is no record to write and nothing to review, so at the
 * level that sends nothing the flow drops the capture, which is what makes a promotional message
 * harmless there; whether the person hears of it is up to the caller, which gets
 * [RecordFlow.Outcome.Discarded]. At any other level the decision is to ask the model.
 *
 * [complete] is the ceiling: whether everything the record needs was *proved*, not merely present.
 * A field that had to be assumed does not count, because the whole point of the distinction is that
 * an assumption is what a person or a model is supposed to resolve.
 */
data class DeterministicReading<T>(
    val fields: T,
    val usable: Boolean,
    val complete: Boolean
) {
    init {
        require(!complete || usable) { "a reading cannot be complete without being usable" }
    }
}

/** What the flow does next. */
enum class Decision {
    /** Write the record now. */
    COMMIT,

    /** Keep it where a person decides — the answer for a usable reading with something unproven
     *  where no model is asked, and for a proved one that may not be written without review. */
    QUEUE_FOR_REVIEW,

    /** Compose the satellite's prompt and send it; the reply arrives later. */
    ASK_MODEL,

    /** Nothing worth keeping. No record, no queue entry, no request. */
    DISCARD
}

/**
 * The one switch, as a function of what is known — the same for every satellite and every input.
 *
 * What differs between them is the input to this function, not part of it: the level that was
 * chosen, what the device could prove, and whether even a proved reading waits for a person.
 */
object RecordFlowPolicy {

    /**
     * @param autoAcceptWhenProven whether a fully proved reading may be written without review.
     *  Off, a reading that would be written goes to a person instead, which suits a channel that
     *  nobody triggered on purpose, as a notification is. A model's answer is another matter: a
     *  reply never passes this function, so a flow that wants it reviewed as well asks the same
     *  question in its `commit`.
     */
    fun decide(
        level: LlmLevel,
        reading: DeterministicReading<*>,
        autoAcceptWhenProven: Boolean = true
    ): Decision = when (level.asks) {
        // Nothing may be sent, so what was not proved is a person's to answer. A reading below the
        // floor leaves nothing to review either, and the flow drops the capture.
        AskScope.NOTHING -> when {
            !reading.usable -> Decision.DISCARD
            reading.complete && autoAcceptWhenProven -> Decision.COMMIT
            else -> Decision.QUEUE_FOR_REVIEW
        }

        // Only what is missing is asked about — so a reading that proved everything asks nothing at
        // all. Not an optimisation: there was no question. Where the deterministic pass established
        // nothing, every field is unproven and the ask is total; that this coincides with the wider
        // scopes is not a gap in the distinction but the honest consequence of it.
        AskScope.MISSING_HEAD -> when {
            !reading.complete -> Decision.ASK_MODEL
            autoAcceptWhenProven -> Decision.COMMIT
            else -> Decision.QUEUE_FOR_REVIEW
        }

        // The wider scopes ask regardless of what was proved; they part company only when the answer
        // comes back — see [RecordFlow.deliver] and [LlmLevel.applies].
        AskScope.ALL_HEAD, AskScope.EVERYTHING -> Decision.ASK_MODEL
    }
}
