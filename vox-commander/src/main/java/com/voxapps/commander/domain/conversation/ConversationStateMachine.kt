package com.voxapps.commander.domain.conversation

import com.voxapps.logging.Logger

/**
 * States for the conversation pipeline (STT → LLM → TTS with barge-in).
 *
 * The transitions that [ConversationStateMachine] accepts; it logs any other and ignores it:
 *   IDLE              → LISTENING_COMMAND, SPEAKING
 *   LISTENING_COMMAND → PROCESSING, IDLE
 *   PROCESSING        → SPEAKING, IDLE
 *   SPEAKING          → IDLE, BARGE_IN
 *   BARGE_IN          → LISTENING_COMMAND, IDLE
 *
 * A wake word heard during SPEAKING is a barge-in: [ConversationHandler.handleBargeIn] stops TTS
 * and goes from SPEAKING to IDLE. What it sets to LISTENING_COMMAND is the voice state of the app,
 * which is not this state.
 */
enum class ConversationState {
    IDLE,               // No active conversation
    LISTENING_COMMAND,  // Recording user's command via STT
    PROCESSING,         // LLM is generating a response
    SPEAKING,           // TTS is playing back the response
    BARGE_IN            // Wake word detected during SPEAKING — interrupting
}

/**
 * Simple state machine for conversation flow.
 * Thread-safe via synchronized blocks.
 */
class ConversationStateMachine {

    companion object {
        private const val TAG = "ConversationStateMachine"
    }

    @Volatile
    private var _state: ConversationState = ConversationState.IDLE
    val state: ConversationState get() = _state

    private val listeners = mutableListOf<(ConversationState) -> Unit>()

    @Synchronized
    fun transitionTo(newState: ConversationState) {
        val oldState = _state
        if (!isValidTransition(oldState, newState)) {
            Logger.log("Invalid conversation transition: $oldState → $newState (ignored)", TAG)
            return
        }
        _state = newState
        Logger.log("Conversation state: $oldState → $newState", TAG)
        listeners.forEach { it(newState) }
    }

    fun onStateChange(listener: (ConversationState) -> Unit) {
        synchronized(this) {
            listeners.add(listener)
        }
    }

    fun reset() {
        transitionTo(ConversationState.IDLE)
    }

    /**
     * Returns true if the transition from [from] to [to] is valid.
     */
    private fun isValidTransition(from: ConversationState, to: ConversationState): Boolean {
        return when (from) {
            ConversationState.IDLE -> to == ConversationState.LISTENING_COMMAND || to == ConversationState.SPEAKING
            ConversationState.LISTENING_COMMAND -> to == ConversationState.PROCESSING || to == ConversationState.IDLE
            ConversationState.PROCESSING -> to == ConversationState.SPEAKING || to == ConversationState.IDLE
            ConversationState.SPEAKING -> to == ConversationState.IDLE || to == ConversationState.BARGE_IN
            ConversationState.BARGE_IN -> to == ConversationState.LISTENING_COMMAND || to == ConversationState.IDLE
        }
    }
}
