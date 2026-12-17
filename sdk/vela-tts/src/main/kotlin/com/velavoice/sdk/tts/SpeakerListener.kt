package com.velavoice.sdk.tts

/**
 * Progress callbacks for [VelaSpeaker]. All methods are invoked on the main
 * thread. Implementations should stay cheap.
 */
interface SpeakerListener {
    /** First utterance of a batch started playing. */
    fun onSpeakingStarted() {}

    /** Every queued utterance finished (or the queue was drained by stop). */
    fun onSpeakingFinished() {}

    /** The platform TTS layer reported an error. */
    fun onError(message: String) {}
}
