package com.abdullah.visionbridge.companion

/**
 * Notices an answer the user is owed that the service will not produce by itself.
 *
 * The newest models decide for themselves whether to speak, and two cases leave the user waiting in
 * silence on a healthy connection: a turn that ends empty after a clear question, and the result of
 * a tool that arrives and is never spoken. Waiting for the hang watchdog costs twelve seconds and a
 * new session; one short request on the same session costs a moment. A question is only asked about
 * again once, and the request itself lets the model stay silent if the words were for someone else.
 */
internal class OwedAnswer {
    enum class Kind { TOOL_RESULT, QUESTION }
    data class Due(val kind: Kind, val question: String)

    private var waiting: Due? = null
    private var since = 0L
    private var askedAt: Long? = null

    /** The model was given something it must now say. */
    fun resultSent(now: Long) { waiting = Due(Kind.TOOL_RESULT, ""); since = now }

    /** A turn ended without a word after the user had said [question]. */
    fun endedEmpty(question: String, now: Long) {
        if (question.isBlank() || waiting != null || askedAt?.let { now - it < GAP_MS } == true) return
        waiting = Due(Kind.QUESTION, question.trim())
        since = now
    }

    /** The model spoke, or the connection went: nothing is owed on this turn. */
    fun settle() { waiting = null }

    /** The user is talking again: the old question is replaced, a result they wait for is not. */
    fun userSpoke() { if (waiting?.kind == Kind.QUESTION) waiting = null }

    fun due(now: Long): Due? {
        val owed = waiting ?: return null
        if (now - since < if (owed.kind == Kind.TOOL_RESULT) RESULT_MS else QUESTION_MS) return null
        waiting = null
        askedAt = now
        return owed
    }

    companion object {
        const val RESULT_MS = 3_000L
        const val QUESTION_MS = 1_200L
        const val GAP_MS = 15_000L
    }
}
