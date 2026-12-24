package cz.garon.pulselane

import android.content.Context

/**
 * Why an attempt had to stop (task 3.3). Every place in GameActivity and GameAudioPlayer that ends an attempt has its
 * own stable code; the interruption panel shows it and diagnostics keep it. Codes never change meaning: a new place
 * gets a new code.
 */
enum class AttemptBreak(val code: String, val message: Int) {
    /** The native audio track stopped in a way the attempt cannot fairly survive. */
    AUDIO_INTERRUPTED("Z1", R.string.attempt_audio_interrupted),
    /** The frame clock found the audio transport interrupted while advancing the song. */
    FRAME_INTERRUPTED("Z2", R.string.attempt_audio_stopped),
    /** A pause found no current audio clock to stop on. */
    PAUSE_CLOCK_UNAVAILABLE("P1", R.string.attempt_pause_clock_unavailable),
    /** The audio track did not confirm a pause. */
    PAUSE_UNCONFIRMED("P2", R.string.attempt_pause_unconfirmed),
    /** A pause in the silent tail after the song could not be placed. */
    END_PAUSE_IMPOSSIBLE("P3", R.string.attempt_end_pause_impossible),
    /** A pause in the silent tail was not confirmed. */
    END_PAUSE_UNCONFIRMED("P4", R.string.attempt_end_pause_unconfirmed),
    /** The pause moment was not mapped to the audio clock in time. */
    PAUSE_CLOCK_LATE("P5", R.string.attempt_pause_clock_late),
    /** The pause moment was mapped to another audio segment. */
    PAUSE_CLOCK_MISMATCH("P6", R.string.attempt_pause_interrupted),
    /** The pause moment could not be committed to the audio clock. */
    PAUSE_COMMIT_FAILED("P7", R.string.attempt_pause_interrupted),
    /** The game could not ask the audio clock for a pause. */
    PAUSE_REQUEST_FAILED("P8", R.string.attempt_pause_interrupted),
    /** Too many touches waited for their audio time. */
    INPUTS_LATE("V1", R.string.attempt_inputs_late),
    /** A touch could not get an audio time request. */
    INPUT_REQUEST_FAILED("V2", R.string.attempt_input_interrupted),
    /** A touch did not get its audio time in time. */
    INPUT_CLOCK_LATE("V3", R.string.attempt_input_clock_late),
    /** A touch was mapped to another audio segment. */
    INPUT_CLOCK_MISMATCH("V4", R.string.attempt_input_mismatch),
    /** A touch could not be committed to the audio clock. */
    INPUT_COMMIT_FAILED("V5", R.string.attempt_input_commit_failed),
    /** The attempt was already invalid without a recorded cause. */
    UNKNOWN("X0", R.string.attempt_audio_stopped);

    /** Panel text: the message (the string [message] unless given) and the code to report. */
    fun panelText(context: Context, message: String = context.getString(this.message)): String =
        context.getString(R.string.attempt_panel, message, code)
}
