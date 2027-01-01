package com.abdullah.visionbridge.data.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * How every Gemini Live session reaches the server.
 *
 * In the build-98 field test other programs went on working on a weak Wi-Fi where this app did not:
 * a handshake was tried once and waited on for up to fourteen seconds, and a send buffer of several
 * megabytes hid that nothing was leaving the phone. Here a second connection starts when the first is
 * slow and the quicker one serves; a name that was looked up recently is not looked up again; and the
 * send buffer is small, so [WebSocket.queueSize] says what is really waiting.
 */
object LiveConnector {
    private val dns = RememberedDns()

    fun client(sockets: SocketFactory = SocketFactory.getDefault(), names: Dns = dns): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .socketFactory(SmallSendBuffer(sockets))
            .dns(names)
            .build()

    /** A factory whose sockets open by whichever of up to three attempts answers first. */
    fun hedged(client: WebSocket.Factory): WebSocket.Factory =
        HedgedWebSockets(client, onSlow = dns::forget)
}

/** The kernel holds little unsent data, so a stalled uplink is visible at once. Still about 800 kB/s at 150 ms. */
internal class SmallSendBuffer(private val sockets: SocketFactory) : SocketFactory() {
    override fun createSocket(): Socket = sockets.createSocket().apply {
        runCatching { sendBufferSize = BYTES }
        runCatching { tcpNoDelay = true }
    }
    override fun createSocket(host: String?, port: Int): Socket = sockets.createSocket(host, port)
    override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int): Socket =
        sockets.createSocket(host, port, local, localPort)
    override fun createSocket(host: InetAddress?, port: Int): Socket = sockets.createSocket(host, port)
    override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int): Socket =
        sockets.createSocket(host, port, local, localPort)

    companion object { const val BYTES = 64 * 1024 }
}

/** Keeps the last good answer for a name: a lookup on a weak link can cost seconds, or fail outright. */
internal class RememberedDns(
    private val system: Dns = Dns.SYSTEM,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : Dns {
    private data class Known(val addresses: List<InetAddress>, val at: Long)
    private val known = ConcurrentHashMap<String, Known>()
    @Volatile private var distrusted = false

    override fun lookup(hostname: String): List<InetAddress> {
        val kept = known[hostname]
        if (kept != null && !distrusted && now() - kept.at < FRESH_MS) return kept.addresses
        return try {
            system.lookup(hostname).also { known[hostname] = Known(it, now()); distrusted = false }
        } catch (failed: IOException) {
            kept?.addresses ?: throw failed
        }
    }

    /** The remembered address was slow to answer; the next lookup asks again. */
    fun forget() { distrusted = true }

    private companion object { const val FRESH_MS = 10 * 60_000L }
}

/**
 * One WebSocket, opened by racing attempts. Only the opening is raced: the first attempt that
 * completes the upgrade carries the session and the others are cancelled before anything is sent on
 * them, so the server never sees two sessions.
 */
internal class HedgedWebSockets(
    private val sockets: WebSocket.Factory,
    private val delaysMs: List<Long> = listOf(2_500L, 6_000L),
    private val timer: ScheduledExecutorService = shared,
    private val onSlow: () -> Unit = {},
) : WebSocket.Factory {
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
        Race(request, listener).also { it.start() }

    private inner class Race(private val original: Request, private val listener: WebSocketListener) : WebSocket {
        private val attempts = mutableListOf<WebSocket>()
        private val timers = mutableListOf<ScheduledFuture<*>>()
        private var winner: WebSocket? = null
        private var failures = 0
        private var launched = 0
        private var over = false

        fun start() {
            attempt()
            synchronized(this) {
                if (winner != null || over) return
                delaysMs.forEach { delay ->
                    timers += timer.schedule({ onSlow(); attempt() }, delay, TimeUnit.MILLISECONDS)
                }
            }
        }

        private fun attempt() {
            synchronized(this) {
                if (winner != null || over || launched > delaysMs.size) return
                launched++
            }
            val socket = sockets.newWebSocket(original, Attempt())
            val late = synchronized(this) {
                attempts += socket
                over || (winner != null && winner !== socket)
            }
            if (late) socket.cancel()
        }

        /** Returns false when another attempt already carries the session. */
        private fun won(socket: WebSocket): Boolean {
            val losers = synchronized(this) {
                if (over || (winner != null && winner !== socket)) return false
                winner = socket
                timers.forEach { it.cancel(false) }
                attempts.filter { it !== socket }
            }
            losers.forEach { it.cancel() }
            return true
        }

        private fun carries(socket: WebSocket) = synchronized(this) { winner === socket }

        private inner class Attempt : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (won(webSocket)) listener.onOpen(this@Race, response) else webSocket.cancel()
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (carries(webSocket)) listener.onMessage(this@Race, text)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (carries(webSocket)) listener.onMessage(this@Race, bytes)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (carries(webSocket)) listener.onClosing(this@Race, code, reason)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (carries(webSocket)) listener.onClosed(this@Race, code, reason)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                var others = emptyList<WebSocket>()
                val report = synchronized(this@Race) {
                    when {
                        winner === webSocket -> true
                        winner != null -> false
                        else -> {
                            failures++
                            // An HTTP answer is the server's verdict; asking twice would not change it.
                            val final = response != null || failures >= launched
                            if (final && !over) {
                                over = true
                                timers.forEach { it.cancel(false) }
                                others = attempts.filter { it !== webSocket }
                                true
                            } else false
                        }
                    }
                }
                others.forEach { it.cancel() }
                if (report) listener.onFailure(this@Race, t, response)
            }
        }

        override fun request(): Request = original
        override fun queueSize(): Long = synchronized(this) { winner }?.queueSize() ?: 0L
        override fun send(text: String): Boolean = synchronized(this) { winner }?.send(text) ?: false
        override fun send(bytes: ByteString): Boolean = synchronized(this) { winner }?.send(bytes) ?: false
        override fun close(code: Int, reason: String?): Boolean {
            synchronized(this) { winner }?.let { return it.close(code, reason) }
            cancel()
            return true
        }
        override fun cancel() {
            val all = synchronized(this) {
                timers.forEach { it.cancel(false) }
                winner?.let { listOf(it) } ?: attempts.toList()
            }
            all.forEach { it.cancel() }
        }
    }

    private companion object {
        val shared: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { work ->
            Thread(work, "live-hedge").apply { isDaemon = true }
        }
    }
}
