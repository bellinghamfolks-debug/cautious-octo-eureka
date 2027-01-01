package com.abdullah.visionbridge.trial

import android.os.SystemClock
import com.abdullah.visionbridge.companion.DuplexAudio
import com.abdullah.visionbridge.data.speech.LiveAudioOutput
import com.abdullah.visionbridge.data.speech.PlaybackPace
import com.abdullah.visionbridge.data.speech.ReadingPlayout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong

internal fun now() = SystemClock.elapsedRealtime()

/** Everything that happened, one JSON line each, with the time since the trial began. */
internal class TrialLog(private val file: File) {
    private val start = now()
    private val out = file.bufferedWriter()
    @Synchronized fun add(type: String, vararg fields: Pair<String, Any?>) {
        out.write(JSONObject().put("t", now() - start).put("type", type).apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }.toString())
        out.newLine(); out.flush()
    }
}

/** What the run has cost so far at list price, without any discount for cached input; the trial stops at the limit. */
internal class Purse(val limit: Double) {
    private var spent = 0.0
    /** What was asked and not billed yet: an answer that is cut never reports its price, so it is assumed, on the high side. */
    private var open = 0.0
    private var lost = 0.0
    @Synchronized fun asked(images: Int) { lost += open; open = .004 + .003 * images }
    @Synchronized fun add(usage: JSONObject): Double {
        fun sum(name: String, price: (String) -> Double): Double {
            val parts = usage.optJSONArray(name) ?: return 0.0
            return (0 until parts.length()).sumOf { i -> parts.getJSONObject(i).let { it.optInt("tokenCount") * price(it.optString("modality")) } }
        }
        spent += (sum("promptTokensDetails") { if (it == "AUDIO") 3.0 else if (it == "TEXT") .75 else 1.0 } +
            sum("responseTokensDetails") { if (it == "AUDIO") 12.0 else 4.5 } + usage.optInt("thoughtsTokenCount") * 4.5) / 1_000_000
        open = 0.0
        return total()
    }
    @Synchronized fun total() = spent + lost + open
    fun empty() = total() >= limit
}

/** The line between the app and the service: counts, records, and can be made slow or cut. */
internal class Line(private val real: WebSocket.Factory, private val log: TrialLog, private val purse: Purse) : WebSocket.Factory {
    /** Bytes a second the phone may send; null is as fast as it goes. */
    @Volatile var upload: Long? = null
    @Volatile var frozen = false
    val sent = AtomicLong()
    /** Where the requests are kept word for word, to try other wordings on the same pictures. */
    private val dump = System.getenv("VB_DUMP")?.let { File(it).apply { mkdirs() } }
    private val dumped = java.util.concurrent.atomic.AtomicInteger()
    private val open = mutableListOf<Slow>()

    fun cut() { synchronized(open) { open.toList() }.forEach { it.break_() } }

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket = Slow(request, listener).also {
        synchronized(open) { open += it }
        it.start()
    }

    private inner class Slow(private val req: Request, private val listener: WebSocketListener) : WebSocket {
        private val waiting = LinkedBlockingDeque<String>()
        private val queued = AtomicLong()
        @Volatile private var inner: WebSocket? = null
        @Volatile private var over = false
        private var setup: String? = null

        fun start() {
            log.add("connecting")
            inner = real.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { if (!over) listener.onOpen(this@Slow, response) }
                override fun onMessage(webSocket: WebSocket, text: String) = pass(text)
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = pass(bytes.utf8())
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { log.add("closing", "code" to code, "reason" to reason); if (!over) listener.onClosing(this@Slow, code, reason) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (!over) listener.onClosed(this@Slow, code, reason); end() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    log.add("failed", "error" to t.toString().take(200), "http" to response?.code)
                    if (!over) listener.onFailure(this@Slow, t, response); end()
                }
            })
            Thread({
                while (!over) {
                    val next = waiting.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    val size = next.length.toLong()
                    var left = size
                    while (left > 0 && !over) {
                        if (frozen) { Thread.sleep(20); continue }
                        val rate = upload
                        val step = if (rate == null) left else minOf(left, maxOf(1, rate / 50))
                        if (rate != null) Thread.sleep(20)
                        left -= step; sent.addAndGet(step)
                    }
                    if (over) break
                    inner?.send(next)
                    queued.addAndGet(-size)
                }
            }, "trial-line").apply { isDaemon = true }.start()
        }

        private fun end() { over = true; synchronized(open) { open.remove(this) } }

        private fun pass(raw: String) {
            if (over) return
            val root = runCatching { JSONObject(raw) }.getOrNull()
            if (root != null) {
                if (root.has("setupComplete")) log.add("ready")
                root.optJSONObject("usageMetadata")?.let { log.add("usage", "spent" to purse.add(it), "prompt" to it.optInt("promptTokenCount"),
                    "cached" to it.optInt("cachedContentTokenCount"), "answer" to it.optInt("responseTokenCount"), "thought" to it.optInt("thoughtsTokenCount")) }
                root.optJSONObject("toolCall")?.let { log.add("tool", "call" to it.toString().take(600)) }
                root.optJSONObject("goAway")?.let { log.add("goAway", "left" to it.optString("timeLeft")) }
                root.optJSONObject("serverContent")?.let { s ->
                    s.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { log.add("said", "text" to it) }
                    s.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { log.add("heardUser", "text" to it) }
                    val flags = listOf("interrupted", "generationComplete", "turnComplete", "waitingForInput").filter { s.optBoolean(it) }
                    if (flags.isNotEmpty()) log.add("flags", "flags" to flags.joinToString(","), "status" to s.optString("interactionStatus"))
                }
            }
            listener.onMessage(this, raw)
        }

        fun break_() { if (over) return; over = true; log.add("cut"); inner?.cancel(); synchronized(open) { open.remove(this) }
            Thread { listener.onFailure(this, java.io.IOException("trial: connection cut"), null) }.start() }

        override fun request() = req
        override fun queueSize() = queued.get()
        override fun send(text: String): Boolean {
            if (over) return false
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (dump != null && root != null && (root.has("setup") || root.has("clientContent"))) File(dump, "%03d.json".format(dumped.incrementAndGet())).writeText(text)
            root?.optJSONObject("clientContent")?.let { c ->
                val parts = c.getJSONArray("turns").getJSONObject(0).getJSONArray("parts")
                val images = (0 until parts.length()).count { parts.getJSONObject(it).has("inlineData") }
                val words = (0 until parts.length()).mapNotNull { parts.getJSONObject(it).optString("text").takeIf(String::isNotEmpty) }.joinToString(" ")
                purse.asked(images)
                log.add("asked", "images" to images, "bytes" to text.length, "words" to words.take(500))
            }
            root?.optJSONObject("realtimeInput")?.let { r ->
                if (r.has("video")) log.add("picture", "bytes" to text.length)
                if (r.optBoolean("audioStreamEnd")) log.add("voiceEnd")
            }
            queued.addAndGet(text.length.toLong()); waiting.add(text)
            return true
        }
        override fun send(bytes: ByteString) = send(bytes.utf8())
        override fun close(code: Int, reason: String?): Boolean { log.add("closedByApp", "reason" to reason); over = true; synchronized(open) { open.remove(this) }; return inner?.close(1000, null) ?: false }
        override fun cancel() { log.add("cancelledByApp"); over = true; synchronized(open) { open.remove(this) }; inner?.cancel()
            Thread { listener.onFailure(this, java.io.IOException("Canceled"), null) }.start() }
    }
}

/**
 * The user's ear: plays what the app plays, in real time and at the app's own pace, and notes when
 * sound begins, when it runs dry in the middle, and what was thrown away unheard.
 */
internal class Ear(private val log: TrialLog, private val wav: File, private val speed: Float) : LiveAudioOutput, DuplexAudio {
    private class Cue(val reading: ReadingPlayout?) { var total = 0; var played = 0; var ended = false; var full = false; var started = false }
    private class Chunk(val epoch: Long, val bytes: ByteArray, val cue: Cue?) { var at = 0 }
    private val lock = Any()
    private val queue = ArrayDeque<Chunk>()
    private val cues = linkedMapOf<String, Cue>()
    private var epoch = 0L
    private val pace = PlaybackPace()
    private var whole = false
    private var playing = false
    private var drySince: Long? = null
    private val heard = ByteArrayOutputStream()
    private val running = java.util.concurrent.atomic.AtomicBoolean(true)
    /** Sound reaching the ear this moment; a real microphone would hear some of it. */
    @Volatile var sounding = false

    init {
        pace.restart(speed)
        Thread({
            var last = System.nanoTime(); var pacedAt = 0L; var rate = speed
            while (running.get()) {
                Thread.sleep(10)
                val t = System.nanoTime(); val ms = (t - last) / 1e6; last = t
                val done = mutableListOf<Pair<Cue, Boolean>>(); val begun = mutableListOf<Cue>()
                synchronized(lock) {
                    val hand = queue.sumOf { it.bytes.size - it.at } / 48L
                    if (now() - pacedAt >= PlaybackPace.EVERY_MS) { pacedAt = now(); rate = pace.next(speed, hand, whole || (cues.isNotEmpty() && cues.values.all { it.ended })) }
                    var take = (ms * 48 * rate).toInt() / 2 * 2
                    if (queue.isEmpty()) {
                        sounding = false
                        if (playing && drySince == null) drySince = now()
                        if (playing && now() - (drySince ?: now()) > 4_000) { playing = false; drySince = null; log.add("quiet") }
                    } else {
                        sounding = true
                        if (!playing) { playing = true; log.add("soundBegins") }
                        drySince?.let { since -> val gap = now() - since; if (gap >= 60) { log.add("gap", "ms" to gap); heard.write(ByteArray((gap * 48).toInt() / 2 * 2)) } }
                        drySince = null
                        while (take > 0 && queue.isNotEmpty()) {
                            val c = queue.first(); val n = minOf(take, c.bytes.size - c.at)
                            heard.write(c.bytes, c.at, n); c.at += n; take -= n
                            c.cue?.let { if (!it.started) { it.started = true; begun += it }; it.played += n / 2 }
                            if (c.at >= c.bytes.size) queue.removeFirst()
                        }
                    }
                    cues.entries.filter { it.value.ended && it.value.played >= it.value.total }.forEach { cues.remove(it.key); done += it.value to it.value.full }
                }
                begun.forEach { it.reading?.started?.invoke(SystemClock.elapsedRealtimeNanos()) }
                done.forEach { (c, full) -> c.reading?.finished?.invoke(full) }
            }
        }, "trial-ear").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        val pcm = heard.toByteArray()
        wav.outputStream().use { o ->
            fun i(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            o.write("RIFF".toByteArray()); o.write(i(36 + pcm.size)); o.write("WAVEfmt ".toByteArray()); o.write(i(16)); o.write(byteArrayOf(1, 0, 1, 0))
            o.write(i(24_000)); o.write(i(48_000)); o.write(byteArrayOf(2, 0, 16, 0)); o.write("data".toByteArray()); o.write(i(pcm.size)); o.write(pcm)
        }
    }

    private fun fresh() { if (!playing) pace.restart(speed); whole = false }
    override fun currentEpoch() = synchronized(lock) { epoch }
    override fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int): Unit = synchronized(lock) { if (packetEpoch == epoch) { fresh(); queue.addLast(Chunk(epoch, bytes, null)) } }
    override fun enqueueReading(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout): Boolean = synchronized(lock) {
        if (packetEpoch != epoch) return false
        fresh(); val cue = cues.getOrPut(reading.id) { Cue(reading) }; cue.total += bytes.size / 2; queue.addLast(Chunk(epoch, bytes, cue)); true
    }
    override fun finishReading(packetEpoch: Long, cueId: String, generatedFully: Boolean): Unit = synchronized(lock) { cues[cueId]?.let { it.ended = true; it.full = generatedFully } }
    override fun interrupt(reason: String) {
        val cut = synchronized(lock) {
            val left = queue.sumOf { it.bytes.size - it.at } / 48
            if (left > 0) log.add("soundCut", "reason" to reason, "unheardMs" to left)
            epoch++; queue.clear(); playing = false; drySince = null; cues.values.toList().also { cues.clear() }
        }
        cut.forEach { c -> c.reading?.finished?.invoke(false) }
    }
    override fun playedFrames(cueId: String): Int? = synchronized(lock) { cues[cueId]?.played }
    override fun answerArrived(epoch: Long) { whole = true }
    override fun setSpeed(rate: Float) = Unit
    // The companion's side.
    override fun start() = Unit
    override fun interrupt() = interrupt("companion")
    override fun offer(bytes: ByteArray): Boolean { enqueue(currentEpoch(), bytes, 24_000); return true }
    override fun close() = Unit
    override fun pendingMs(): Long = synchronized(lock) { queue.sumOf { it.bytes.size - it.at } / 48L }
    override fun answerArrived() { whole = true }
}
