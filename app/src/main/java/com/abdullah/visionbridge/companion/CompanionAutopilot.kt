package com.abdullah.visionbridge.companion

import com.abdullah.visionbridge.data.network.UplinkMeter

/**
 * The companion's self-management: the decisions the user should never have to make.
 *
 * The model understands what the user is doing and says so ([setActivity], [trackTask]); this class
 * turns that into how the phone behaves, and watches over the conversation: which pictures to send
 * and how detailed, when an answer is overdue, which question was lost with a connection, when the
 * companion is talking too much. It is pure state and arithmetic — no audio, sockets or clocks of
 * its own — so every rule is covered by a unit test.
 *
 * It never mutes the companion by guesswork: muting after head movements is what made build 87
 * silent while walking. Sound is withheld only inside a quiet time the user asked for.
 */
internal class CompanionAutopilot(private val continuity: Continuity = Continuity()) {
    enum class Activity(val wire: String, val detailed: Boolean, val restMs: Long, val rule: String) {
        GENERAL("general", false, 3_000, "Watch quietly and help when it is useful."),
        HOME("home", false, 3_000, "Be very quiet; answer, and speak unprompted only about something the user is looking for."),
        READING("reading", true, 2_000, "Use read_text_exactly and quote it. If the print is cut off or blurred, give the one movement that fixes it."),
        SHOPPING("shopping", true, 2_000, "Track the list. Name a listed product when it comes into view. Read price, size and expiry with read_text_exactly. Compare when two options are in view."),
        SEARCHING("searching", false, 1_000, "Use guide_task and target_offset. Say where it was last seen if recall_observations knows."),
        WALKING("walking", false, 1_500, "One short phrase at a time: doors, stairs, counters, signs and seats that matter to the goal. Never say the way is clear or safe."),
        EATING("eating", true, 3_000, "Read the menu by section. Use clock positions for what is on the table. Remember the order."),
        DEVICE("device", true, 1_500, "Read the display and the buttons with read_text_exactly. Offer finger guidance to the right button."),
        MONEY("money", true, 2_000, "Count each note once by its printed value, then give the total."),
        TALKING("talking", false, 5_000, "The user is talking with someone. Stay silent unless the user speaks to you.");

        companion object { fun of(value: String) = entries.firstOrNull { it.wire == value.trim().lowercase() } }
    }

    /** How to send the next pictures. [fastMs] applies while the user is active, [restMs] otherwise. */
    data class FramePlan(val fastMs: Long, val restMs: Long, val edge: Int, val quality: Int)

    /** What the user was doing, kept in memory across connections and mode switches; never stored. */
    class Continuity {
        internal var activity = Activity.GENERAL
        internal var place = ""
        internal var goal = ""
        internal var remaining = ""
        internal var done = ""
        internal var at = Long.MIN_VALUE / 2
        @Synchronized fun clear() {
            activity = Activity.GENERAL; place = ""; goal = ""; remaining = ""; done = ""; at = Long.MIN_VALUE / 2
        }
    }

    enum class Action { NONE, THINKING_TONE, RECOVER }

    val activity: Activity get() = continuity.activity
    val goal: String get() = continuity.goal

    private var stillSince: Long? = null
    private var strained = false
    private var congestedAt = Long.MIN_VALUE / 2

    private val question = StringBuilder()
    private var wordsAt: Long? = null
    private var serverAt = Long.MIN_VALUE / 2
    private var spokeAt = Long.MIN_VALUE / 2
    private var tones = 0
    private var toneAt = 0L
    private var recoveredAt = Long.MIN_VALUE / 2
    var fruitlessRecoveries = 0
        private set
    private var lost: Pair<String, Long>? = null

    private var turnOpen = false
    private var turnUnprompted = false
    private var turnWithheld = false
    /** An interruption is followed by the cut turn's own turnComplete; that is not the next turn's. */
    private var cutTurnClosing = false
    private var quietUntil = Long.MIN_VALUE / 2
    private val unprompted = ArrayDeque<Long>()
    private val cutShort = ArrayDeque<Long>()
    private var notedAt = Long.MIN_VALUE / 2

    /** Drops what is too old to still be what the user is doing. */
    fun begin(now: Long) {
        if (now - continuity.at !in 0..CONTINUITY_MS) continuity.clear()
    }

    // ---- What the user is doing -------------------------------------------------------------

    fun setActivity(value: String, place: String, now: Long): Boolean {
        val next = Activity.of(value) ?: return false
        continuity.activity = next
        if (place.isNotBlank()) continuity.place = compact(place, 80)
        continuity.at = now
        stillSince = null
        return true
    }

    fun trackTask(goal: String, remaining: String, done: String, now: Long): Boolean {
        continuity.goal = compact(goal, 160)
        continuity.remaining = if (continuity.goal.isEmpty()) "" else compact(remaining, 400)
        continuity.done = if (continuity.goal.isEmpty()) "" else compact(done, 400)
        continuity.at = now
        return true
    }

    /** What a new connection must know to carry on; empty when there is nothing to carry. */
    fun carryOver(guidance: String?, now: Long): String = buildList {
        if (activity != Activity.GENERAL) add("activity=${activity.wire}. ${activity.rule}")
        if (continuity.place.isNotEmpty()) add("place=${quote(continuity.place)}")
        if (continuity.goal.isNotEmpty()) add("goal=${quote(continuity.goal)}; remaining=${quote(continuity.remaining)}; done=${quote(continuity.done)}")
        if (quiet(now)) add("The user asked for quiet: do not speak unprompted.")
        if (guidance != null) add("guidance in progress: $guidance. Keep calling target_offset.")
    }.joinToString("\n")

    // ---- Pictures --------------------------------------------------------------------------

    /** The picture changed, or the user is acting: not a still scene. */
    fun sceneMoved() { stillSince = null }

    fun uplinkCongested(now: Long) { congestedAt = now }

    /** Heat or an almost empty battery: fewer and smaller pictures rather than a stop. */
    fun deviceState(thermalStatus: Int, batteryPercent: Int, charging: Boolean): Boolean {
        val next = thermalStatus >= THERMAL_SEVERE || (!charging && batteryPercent in 0..BATTERY_LOW)
        val changed = next != strained
        strained = next
        return changed
    }

    fun framePlan(now: Long, guided: Boolean, asking: Boolean): FramePlan {
        val since = stillSince ?: now.also { stillSince = it }
        val congested = now - congestedAt in 0..CONGESTION_MS
        val detailed = guided || asking || activity.detailed
        val edge = if (congested) 640 else if (detailed && !strained) 1_200 else 760
        val quality = if (congested) 66 else if (edge == 1_200) 84 else 74
        // A scene that has not changed for a minute needs few pictures; any change is sent at once.
        val rest = if (now - since >= STILL_MS) maxOf(activity.restMs, 6_000L) else activity.restMs
        return if (strained && !guided) FramePlan(2_000, rest * 2, edge, quality) else FramePlan(1_000, rest, edge, quality)
    }

    /**
     * The same plan for a link that carries less. The user's voice goes first, so what is given up is
     * the pictures between questions; the one that belongs to a question keeps the most detail it can.
     */
    fun forUplink(plan: FramePlan, level: UplinkMeter.Level, asking: Boolean): FramePlan = when (level) {
        UplinkMeter.Level.GOOD -> plan
        UplinkMeter.Level.WEAK -> plan.copy(fastMs = maxOf(plan.fastMs, 1_500L), restMs = maxOf(plan.restMs, 6_000L),
            edge = minOf(plan.edge, if (asking) 1_200 else 760), quality = minOf(plan.quality, if (asking) 74 else 68))
        UplinkMeter.Level.POOR -> plan.copy(fastMs = maxOf(plan.fastMs, 3_000L), restMs = maxOf(plan.restMs, 12_000L),
            edge = minOf(plan.edge, if (asking) 960 else 560), quality = minOf(plan.quality, if (asking) 68 else 60))
    }

    /** A question of which the words are known is waiting to be asked again. */
    fun hasLostQuestion(now: Long): Boolean = lost?.let { now - it.second <= QUESTION_MS } == true

    // ---- Answers that are due --------------------------------------------------------------

    /**
     * Words of the user as transcribed by the service. [voiceAt] is when the phone last heard a
     * voice: a transcript can arrive after its own answer, and must not count as a new question.
     */
    fun userWords(text: String, voiceAt: Long, now: Long) {
        if (text.isBlank() || (wordsAt == null && voiceAt < spokeAt)) return
        if (wordsAt == null) { question.clear(); tones = 0 }
        lost = null
        question.append(text)
        if (question.length > 400) question.delete(0, question.length - 400)
        wordsAt = now
    }

    /** The service is at work (a tool call): an answer may still be coming. */
    fun serverBusy(now: Long) { serverAt = now }

    private fun answered(now: Long) {
        serverAt = now
        spokeAt = now
        wordsAt = null
        fruitlessRecoveries = 0
        question.clear()
    }

    /** Called about twice a second while connected. */
    fun tick(now: Long, pauseMs: Int): Action {
        val asked = wordsAt ?: return Action.NONE
        if (activity == Activity.TALKING) return Action.NONE
        val waiting = now - maxOf(asked, serverAt)
        if (waiting >= pauseMs + RECOVER_MS && fruitlessRecoveries < 2 && now - recoveredAt >= RECOVER_GAP_MS) {
            recoveredAt = now
            fruitlessRecoveries++
            return Action.RECOVER
        }
        if (now - asked >= pauseMs + FIRST_TONE_MS && tones < MAX_TONES && (tones == 0 || now - toneAt >= TONE_GAP_MS)) {
            tones++
            toneAt = now
            return Action.THINKING_TONE
        }
        return Action.NONE
    }

    /** The connection is going: keeps a question that has had no answer. */
    fun connectionLost(now: Long) {
        val asked = wordsAt
        if (asked != null && question.isNotBlank() && now - asked <= QUESTION_MS && activity != Activity.TALKING) {
            lost = question.toString().trim() to asked
        }
        wordsAt = null
        question.clear()
        turnOpen = false; turnUnprompted = false; turnWithheld = false; cutTurnClosing = false
    }

    /** The unanswered question, once, for the new connection; null when none or too old. */
    fun takeLostQuestion(now: Long): String? {
        val (text, at) = lost ?: return null
        lost = null
        if (now - at > QUESTION_MS) return null
        // It is due again, on the new connection.
        wordsAt = now
        tones = 0
        question.append(text)
        return text
    }

    // ---- Talking the right amount ----------------------------------------------------------

    fun quietFor(minutes: Double, now: Long): Boolean {
        if (minutes.isNaN() || minutes < 0) return false
        quietUntil = if (minutes == 0.0) Long.MIN_VALUE / 2 else now + (minutes.coerceAtMost(MAX_QUIET_MIN) * 60_000).toLong()
        return true
    }

    fun quiet(now: Long) = now < quietUntil

    /**
     * Sound or words of the model. [asked] is whether the user spoke recently or a guidance is on.
     * Returns false when this turn is to be withheld: only an unprompted one, only in quiet time.
     */
    fun modelSpeaks(now: Long, asked: Boolean): Boolean {
        cutTurnClosing = false
        if (!turnOpen) {
            turnOpen = true
            turnUnprompted = !asked && wordsAt == null
            turnWithheld = turnUnprompted && quiet(now)
            if (turnUnprompted && !turnWithheld) remember(unprompted, now)
        }
        answered(now)
        return !turnWithheld
    }

    fun turnEnded(now: Long, interrupted: Boolean, complete: Boolean) {
        if (!interrupted && cutTurnClosing) { cutTurnClosing = false; return }
        cutTurnClosing = interrupted && !complete
        if (interrupted && turnOpen && turnUnprompted) remember(cutShort, now)
        // A turn that ended without a word is the model's choice to stay silent, not a hang. An
        // interruption is the user starting to speak, so the question that follows stays due.
        if (!interrupted) answered(now)
        turnOpen = false; turnUnprompted = false; turnWithheld = false
    }

    /**
     * Something the model should know about its own behaviour, at most every two minutes. It rides
     * on a tool result: a message of its own would cut off whatever is being said.
     */
    fun note(now: Long): String? {
        if (now - notedAt < NOTE_GAP_MS) return null
        val cuts = cutShort.count { now - it <= TEN_MINUTES_MS }
        val remarks = unprompted.count { now - it <= TWO_MINUTES_MS }
        val text = when {
            quiet(now) -> "The user asked for quiet. Do not speak unprompted for ${(quietUntil - now + 59_999) / 60_000} more minutes."
            cuts >= 2 -> "The user cut off $cuts of your unprompted remarks. Speak unprompted only about the goal or the user's own things."
            remarks >= 4 -> "You made $remarks unprompted remarks in two minutes. Be quieter."
            else -> return null
        }
        notedAt = now
        return text
    }

    fun forget() {
        continuity.clear()
        question.clear(); wordsAt = null; lost = null
    }

    private fun remember(times: ArrayDeque<Long>, now: Long) {
        times.addLast(now)
        while (times.size > 20) times.removeFirst()
    }

    private fun compact(text: String, max: Int) = text.trim().replace(SPACES, " ").take(max)
    private fun quote(text: String) = org.json.JSONObject.quote(text)

    companion object {
        private val SPACES = Regex("\\s+")
        const val CONTINUITY_MS = 30 * 60_000L
        private const val THERMAL_SEVERE = 3
        private const val BATTERY_LOW = 8
        private const val CONGESTION_MS = 15_000L
        private const val STILL_MS = 60_000L
        private const val FIRST_TONE_MS = 1_200L
        private const val TONE_GAP_MS = 3_500L
        private const val MAX_TONES = 3
        /** No sound, word or tool call for this long after a question: the session is hung. */
        private const val RECOVER_MS = 12_000L
        private const val RECOVER_GAP_MS = 60_000L
        private const val QUESTION_MS = 45_000L
        private const val MAX_QUIET_MIN = 240.0
        private const val NOTE_GAP_MS = 120_000L
        private const val TWO_MINUTES_MS = 120_000L
        private const val TEN_MINUTES_MS = 600_000L
        /** One task and activity for the process, so switching modes and back does not lose them. */
        val shared = Continuity()
    }
}
