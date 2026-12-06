package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.domain.model.AnalysisMode

/**
 * Every decision the live transport makes about a turn, in one place and free of Android.
 *
 * Each rule here replaces one that failed on a real device, and the 2026-09-26 16:33 session is the
 * reference for most of them. That session proved the hard part works — `report_visible_text`
 * returned a whole page, 747 characters over 35 lines, on a live audio session — and then showed the
 * app undoing its own result six different ways: striking off the model that had just answered,
 * touring four models that never answer on this device, letting a 23-character spoken summary stop
 * the 747-character page from being read, bursting three frames in half a second, starting five
 * seconds late, and reading the same page twice.
 *
 * None of those were Gemini's. They were decisions, and decisions belong somewhere they can be
 * tested against the timeline that exposed them without a device, a socket or a build.
 */
object LiveTurnPolicy {

    // region which model

    /**
     * The only two models ever measured answering on this account, in the order they are used.
     *
     * The catalogue has nine Live models and every other one has been tried on this device. The
     * native-audio family refuses `ar-XA`, then answers a turn with silence; transcribe, translate,
     * robotics and extended-thinking refuse or ignore a reading outright. Discovering that again at
     * the start of every session cost 48 seconds of the 16:33 session alone. The list is a
     * measurement, so it is written down rather than rediscovered.
     */
    const val PRIMARY_MODEL = "gemini-3.8-live"
    const val FALLBACK_MODEL = "gemini-3.1-flash-live-preview"
    val PINNED_MODELS = listOf(PRIMARY_MODEL, FALLBACK_MODEL)

    /**
     * The newest Live model, tried first for reading only. The companion already runs on it. It has
     * not been measured reading on this account, so one failed handshake, refusal or silent first
     * turn sends reading back to [PINNED_MODELS] for the rest of the process.
     */
    const val READING_MODEL = "gemini-4-live"

    /** Consecutive connection failures on one model before the other is tried. */
    const val CONNECT_FAILURES_BEFORE_SWITCH = 3

    /** How long the fallback is used before the primary is given another chance. */
    const val RETURN_TO_PRIMARY_AFTER_MS = 60_000L

    /**
     * The model the next connection should use.
     *
     * A model is left only after it has failed to connect repeatedly — never because one turn was
     * slow or quiet, which says nothing about whether it can answer. And the fallback is a detour,
     * not a destination: after a minute the primary is tried again, so a passing outage does not
     * leave a session on the second-best model for good.
     */
    fun nextModel(
        current: String,
        consecutiveConnectFailures: Int,
        onCurrentSinceMs: Long,
        nowMs: Long,
    ): String {
        val model = current.takeIf { it in PINNED_MODELS } ?: PRIMARY_MODEL
        if (consecutiveConnectFailures >= CONNECT_FAILURES_BEFORE_SWITCH) return otherThan(model)
        if (model != PRIMARY_MODEL && nowMs - onCurrentSinceMs >= RETURN_TO_PRIMARY_AFTER_MS) {
            return PRIMARY_MODEL
        }
        return model
    }

    private fun otherThan(model: String) = if (model == PRIMARY_MODEL) FALLBACK_MODEL else PRIMARY_MODEL

    /**
     * How long after a failed handshake the next one may start.
     *
     * Short, because there are only two models and each is allowed three failures: at the fifteen
     * seconds this used to be, one bad minute of network put every frame of the next forty-five
     * seconds on the per-frame fallback before the second model was even tried.
     */
    const val SETUP_RETRY_INTERVAL_MS = 3_000L

    // endregion

    // region what counts as an answer

    /**
     * Any sign the model responded to this turn.
     *
     * A function call is an answer. At 8.56 s in the 16:33 session gemini-3.8-live called
     * `report_visible_text` with an empty list of lines — it looked and found nothing legible — and
     * 0.6 s later the watchdog, which counted only audio and transcript, declared the turn silent and
     * struck off the best model on the account. Everything after that was the app touring models
     * that could not replace it.
     */
    fun answered(audio: Boolean, transcript: Boolean, toolCall: Boolean): Boolean =
        audio || transcript || toolCall

    /** How long a turn may go without any sign of an answer before the lane is freed. */
    const val FIRST_ANSWER_DEADLINE_MS = 9_000L

    /**
     * Quiet turns in a row on one socket before it is reopened, to the same model.
     *
     * One. In the 17:28 session (build 66) a socket went quiet for three turns — eighteen seconds —
     * and the moment it was reopened the model delivered a 938-character page 82 ms later: the
     * answer had been stuck, not absent. Every other quiet turn in that session was the app
     * discarding an answer it had received, which is fixed separately, so a quiet turn that is
     * left is a stuck socket, and reopening it costs about a second.
     */
    const val SILENT_TURNS_BEFORE_RECONNECT = 1

    enum class AfterSilence {
        /** Stop waiting for this turn and let the newest frame go out. */
        FREE_LANE,

        /** The socket has gone quiet; reopen it, to the same model. */
        RECONNECT_SAME_MODEL,
    }

    /**
     * What a turn that missed its deadline means.
     *
     * Never that the model cannot answer. A quiet turn is a slow turn, and a run of them is a quiet
     * socket; neither is evidence about the model, and striking one off for it is exactly what cost
     * the 16:33 session its best model at 9.19 s.
     */
    fun afterSilentTurn(consecutiveSilentTurns: Int): AfterSilence =
        if (consecutiveSilentTurns >= SILENT_TURNS_BEFORE_RECONNECT) {
            AfterSilence.RECONNECT_SAME_MODEL
        } else {
            AfterSilence.FREE_LANE
        }

    // endregion

    // region how much the session remembers

    /**
     * When the server trims a session's history, and what it trims it to.
     *
     * Small, because neither mode reads its answers out of memory any more. Reading is handed the
     * words the user last heard as text (see [CloudReading]); describing is handed its previous
     * description of the view as text (see SceneInstruction). Old images and old speech in the
     * context only cost money and invite the model to recite them: in the build-85 bundle a receipt
     * read at 161 s was "continued" over a bare room at 197 s.
     *
     * A Live session's history may be processed again on each turn, so the window bounds the cost
     * of every turn as well. Build 85 trimmed at 32k tokens down to 12k; this keeps about a quarter
     * of that. The trigger still holds a whole turn: one image is about 1.1k tokens and three
     * minutes of a page read aloud about 4.5k.
     */
    fun compressionTriggerTokens(mode: AnalysisMode): Int = when (mode) {
        AnalysisMode.TEXT_READING -> 10_000
        AnalysisMode.SCENE_DESCRIPTION -> 8_000
    }

    fun compressionTargetTokens(mode: AnalysisMode): Int = when (mode) {
        AnalysisMode.TEXT_READING -> 3_000
        AnalysisMode.SCENE_DESCRIPTION -> 3_000
    }

    // endregion

    // region who speaks

    /** Both cloud modes play the model's own voice; in reading it reads the print aloud itself. */
    fun playsModelAudio(mode: AnalysisMode): Boolean =
        mode == AnalysisMode.SCENE_DESCRIPTION || mode == AnalysisMode.TEXT_READING

    /** Whether the session is set up with the reading tool. */
    fun declaresReadingTool(mode: AnalysisMode): Boolean = mode == AnalysisMode.TEXT_READING

    // endregion

    // region frames

    /** Frames on the socket are at least this far apart. */
    const val MIN_FRAME_SPACING_MS = 1_000L

    /**
     * Whether a frame may be sent now, given when the last one went out.
     *
     * Measured from the last frame *sent*, not the last one reserved. The 16:33 session reserved
     * frames a second apart while the first handshake was still running, then sent all three as soon
     * as it finished — at 5.63, 5.91 and 6.18 s — each one superseding the last before it could be
     * answered.
     */
    fun frameMaySend(nowMs: Long, lastSentAtMs: Long?): Boolean =
        lastSentAtMs == null || nowMs - lastSentAtMs >= MIN_FRAME_SPACING_MS

    /**
     * Whether a frame is still the newest one waiting to be sent.
     *
     * Every frame takes a ticket before it queues for the socket. When its turn comes, a frame whose
     * ticket is no longer the latest is older than something already waiting behind it, and is
     * dropped rather than sent to be immediately superseded.
     */
    fun isNewest(ticket: Long, latestTicket: Long): Boolean = ticket == latestTicket

    /**
     * Whether a target change should act before the first frame of a session has been sent.
     *
     * It should not. The tracker has no settled reference yet, and in the 16:33 session it declared
     * three strong changes in the first half second, before any socket existed — interrupting
     * nothing but the start-up announcement.
     */
    fun honoursTargetChange(firstFrameSent: Boolean): Boolean = firstFrameSent

    /** How long a view that came back with no legible text waits before it is looked at again. */
    const val EMPTY_READING_RETRY_MS = 3_000L

    /** The longest a view with nothing to read waits between looks. */
    const val EMPTY_READING_RETRY_MAX_MS = 12_000L

    /**
     * The wait before looking again at a view that has come back empty [emptyAnswers] times.
     *
     * Doubling, from three seconds to twelve. In the build-85 bundle a bare floor was sent every
     * 3.8 to 4.7 s, and every look was answered aloud. The first retry stays quick, because a held
     * page takes a moment to come into focus; a wall that stays a wall is asked about less and less.
     */
    fun emptyRetryMs(emptyAnswers: Int): Long =
        (EMPTY_READING_RETRY_MS shl (emptyAnswers - 1).coerceIn(0, 2)).coerceAtMost(EMPTY_READING_RETRY_MAX_MS)

    /**
     * Whether the view already answered may be sent again, before the tracker has seen it change.
     *
     * A scene is sampled again as soon as its answer has finished: a room keeps changing whether or
     * not the tracker notices. A page is not — re-sending it only interrupts its own reading — unless
     * the last look at it found nothing to read. Held glasses take a moment to focus, and a page
     * judged illegible while blurred would otherwise never be looked at again until the user moved.
     */
    fun resendsSameView(
        mode: AnalysisMode,
        inFlight: Boolean,
        lastAnswerHadText: Boolean,
        sinceLastSentMs: Long,
        emptyAnswers: Int = 1,
    ): Boolean = when {
        inFlight -> false
        mode == AnalysisMode.SCENE_DESCRIPTION -> true
        else -> !lastAnswerHadText && sinceLastSentMs >= emptyRetryMs(emptyAnswers)
    }

    // endregion
}
