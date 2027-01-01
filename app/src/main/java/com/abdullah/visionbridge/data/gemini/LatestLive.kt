package com.abdullah.visionbridge.data.gemini

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The newest Live model serves reading, describing, the companion and the voice samples, and
 * nothing here ever moves to an older model by itself: a model that changes in the middle of a
 * walk changes the voice, the speed and the accuracy without the user knowing why. When it cannot
 * serve, the app says so, and the user decides, with one switch in settings, to use the previous
 * models ([LiveTurnPolicy], CompanionProtocol.PREVIOUS) exactly as build 97 chose them.
 */
object LatestLive {
    const val MODEL = "gemini-live-1"

    /**
     * Added to the reading and describing instructions. This model decides for itself whether an
     * input deserves an answer and may fill a pause with "let me look"; here every picture is a
     * request made for the user by the app, and nobody speaks to prompt it.
     */
    const val CLOUD_RULES =
        " ANSWERING. Every user turn in this session is a real request that needs a spoken answer now, " +
            "although no one is talking and the image may look like the one before. Unmistakably: always " +
            "answer aloud, never stay silent, never wait for the user to speak. Begin with the answer's " +
            "first word: no greeting, no acknowledgement, no «لحظة», no «دعني أنظر», no statement of what " +
            "you are about to do, and nothing after the answer. Give the whole answer in one continuous " +
            "turn. Answer only by speaking. A new user turn replaces the one before it: stop that answer and give only the new one."

    /** Added to the companion's instructions, where staying silent is often right but not always. */
    const val COMPANION_RULES = """
WHEN TO ANSWER. You decide whether to speak, so be exact about it. Always answer aloud when the user asks or
tells you something, including short, stuttered, repeated or unfinished-sounding requests once they pause; when
unsure whether the words were for you and they fit what the camera shows, answer. Stay silent only for other people's
talk, background sound, television and echoes of your own voice. Never end a turn empty after a question.
Begin with the answer itself. Do not fill a wait with "let me check" more than once, and never leave it at that:
when a tool result arrives that the user is waiting for, speak the answer from it at once.
"""
}

/**
 * Whether a server message ends the whole turn.
 *
 * The newest models may close every spoken utterance with `turnComplete` and say beside it whether
 * the work goes on: `interactionStatus` IN_PROGRESS means more of the same answer may follow, IDLE
 * that it is over. Taking the first `turnComplete` for the end would cut an answer after its first
 * sentence. Models that send no status end a turn with `turnComplete` alone, as before.
 */
object LiveTurnEnd {
    /** How long after an utterance marked IN_PROGRESS silence is taken for the end after all. */
    const val QUIET_AFTER_UTTERANCE_MS = 4_000L

    fun status(server: JSONObject): String? =
        server.optString("interactionStatus").takeIf { it.isNotBlank() && !it.endsWith("UNSPECIFIED") }

    fun endsTurn(server: JSONObject): Boolean =
        server.optBoolean("turnComplete", false) && status(server) != "IN_PROGRESS"

    fun endsUtteranceOnly(server: JSONObject): Boolean =
        server.optBoolean("turnComplete", false) && status(server) == "IN_PROGRESS"
}

/** Why the server would not serve a session. */
enum class LiveRefusal {
    KEY, QUOTA, MODEL_UNAVAILABLE,
    /** Something in the setup message; leaving out an optional field may be enough. */
    SETUP,
    /** The connection or the server failed; nothing is known about the setup. */
    TRANSPORT;

    companion object {
        /** The service itself failed, as against a connection lost on the way to it. */
        fun serverFailed(code: Int): Boolean = code == 1011 || code == 1013 || code in 500..599

        /** [code] is a WebSocket close code, or the HTTP status of a handshake that never opened. */
        fun of(code: Int, reason: String): LiveRefusal {
            val text = reason.lowercase()
            return when {
                code == 401 || code == 403 || text.contains("api key") || text.contains("permission") -> KEY
                code == 429 || text.contains("quota") || text.contains("resource exhausted") ||
                    text.contains("rate limit") || text.contains("billing") || text.contains("credits") -> QUOTA
                code == 404 || text.contains("not found") && !text.contains("session") -> MODEL_UNAVAILABLE
                code == 1007 || code == 400 -> SETUP
                code == 1008 && text.isNotBlank() -> SETUP
                text.contains("not supported") || text.contains("unknown name") || text.contains("invalid argument") -> SETUP
                else -> TRANSPORT
            }
        }
    }
}

/**
 * The optional parts of a session setup the server has refused, left out from then on.
 *
 * A newer model can refuse a field an older one accepted, and the whole session with it. The
 * answer is the same model with a plainer setup, not an older model. The field the server names
 * goes; when it names none, they go one at a time, the least useful first and picture detail near
 * the end. When nothing is left to leave out the fields were not the cause: they all come back.
 */
class LiveSetupCorrections {
    private val omitted = LinkedHashSet<String>()
    private var exhausted = false

    @Synchronized fun omitted(): List<String> = omitted.toList()

    /** Returns the field to be left out next, or null when a plainer setup will not help. */
    @Synchronized fun refuse(reason: String, sent: JSONObject?): String? {
        if (exhausted) return null
        val said = plain(reason)
        val present = OPTIONAL.filter { it !in omitted && (sent == null || contains(sent, it)) }
        val next = present.firstOrNull { said.contains(plain(it.substringAfterLast('.'))) } ?: present.firstOrNull()
        if (next == null) {
            exhausted = true
            omitted.clear()
            return null
        }
        omitted += next
        return next
    }

    /** A session opened: what is left out now is right, and a later refusal is a new question. */
    @Synchronized fun accepted() { exhausted = false }

    /** Removes the refused fields from a complete `{"setup":…}` message. */
    @Synchronized fun apply(message: JSONObject): JSONObject {
        val setup = message.optJSONObject("setup") ?: return message
        omitted.forEach { path ->
            val parent = parentOf(setup, path)
            parent?.remove(path.substringAfterLast('.'))
        }
        return message
    }

    companion object {
        /** In the order they are given up when the server does not say which one it means. */
        val OPTIONAL = listOf(
            "generationConfig.temperature",
            "generationConfig.speechConfig.languageCode",
            "proactivity",
            "generationConfig.maxOutputTokens",
            "sessionResumption",
            "contextWindowCompression",
            "realtimeInputConfig",
            "generationConfig.mediaResolution",
            "generationConfig.speechConfig",
        )

        private val shared = ConcurrentHashMap<String, LiveSetupCorrections>()

        /** One per kind of session: what reading may not send says nothing about the companion. */
        fun of(kind: String): LiveSetupCorrections = shared.getOrPut(kind) { LiveSetupCorrections() }

        private fun plain(text: String) = text.lowercase().filter { it in 'a'..'z' }

        private fun parentOf(setup: JSONObject, path: String): JSONObject? =
            path.split('.').dropLast(1).fold(setup as JSONObject?) { at, name -> at?.optJSONObject(name) }

        private fun contains(message: JSONObject, path: String): Boolean =
            message.optJSONObject("setup")?.let { parentOf(it, path) }?.has(path.substringAfterLast('.')) == true
    }
}

/**
 * Decides when the user must be told that the newest model is not serving them.
 *
 * Silence is the worst answer a blind user can get, and no older model takes over in secret, so
 * trouble is counted until the next answer and then said aloud, at most once in
 * [REPEAT_MS]. Errors of the service count; a connection lost to the network does not: the app already handles that, and
 * an older model would not fix it.
 */
class LatestModelHealth {
    enum class Trouble(val weight: Int) {
        /** The key or the quota: no retry will help, so it is said at once. */
        KEY(3), QUOTA(3), UNAVAILABLE(3), SETUP_REFUSED(3),
        /** A whole deadline passed without a sign of an answer. */
        SILENT(2),
        /** The server closed a session before answering what it was asked. */
        CLOSED(1),
        /** A turn ended with no sound, no words and no tool call. */
        EMPTY(1),
    }

    private var score = 0
    private var saidAt: Long? = null

    @Synchronized fun answered() { score = 0 }

    /** The sentence to speak now, or null. */
    @Synchronized fun trouble(kind: Trouble, nowMs: Long): String? {
        score += kind.weight
        if (score < SPEAK_AT || saidAt?.let { nowMs - it < REPEAT_MS } == true) return null
        saidAt = nowMs
        score = 0
        return when (kind) {
            Trouble.KEY -> KEY_NOTICE
            Trouble.QUOTA -> QUOTA_NOTICE
            else -> MODEL_NOTICE
        }
    }

    companion object {
        const val SPEAK_AT = 3
        const val REPEAT_MS = 60_000L
        const val MODEL_NOTICE = "لا يصلني جواب من نموذج جيميناي الجديد، وما زلت أحاول. تحقق من الإنترنت، أو فعّل النماذج السابقة من الإعدادات."
        const val QUOTA_NOTICE = "وصل حساب جيميناي إلى حد الاستخدام. راجع الحصة أو الرصيد في حسابك."
        const val KEY_NOTICE = "رفض جيميناي المفتاح أو صلاحياته. راجع المفتاح في الإعدادات."
    }
}
