package com.abdullah.visionbridge.data.network

import okhttp3.Dns
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class LiveConnectorTest {
    private class Inner(val req: Request, val listener: WebSocketListener) : WebSocket {
        @Volatile var cancelled = false
        val sent = CopyOnWriteArrayList<String>()
        override fun request() = req
        override fun queueSize() = 7L
        override fun send(text: String) = sent.add(text)
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
        fun open() = listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("OK").build())
    }
    private class Heard : WebSocketListener() {
        val events = CopyOnWriteArrayList<String>()
        override fun onOpen(webSocket: WebSocket, response: Response) { events += "open"; webSocket.send("setup") }
        override fun onMessage(webSocket: WebSocket, text: String) { events += text }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { events += "failed ${response?.code}" }
    }
    private val request = Request.Builder().url("https://example.com/").build()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private fun until(what: () -> Boolean) { val end = System.nanoTime() + 3_000_000_000; while (!what() && System.nanoTime() < end) Thread.sleep(5) }

    @Test fun `the quicker attempt carries the session and the slower one is never used`() {
        val inner = CopyOnWriteArrayList<Inner>()
        val heard = Heard()
        val socket = HedgedWebSockets({ r, l -> Inner(r, l).also(inner::add) }, listOf(40L, 5_000L), timer).newWebSocket(request, heard)
        until { inner.size == 2 }
        assertEquals(0L, socket.queueSize())
        inner[1].open()
        assertEquals(listOf("open"), heard.events.toList())
        assertTrue(inner[0].cancelled)
        inner[0].open()
        inner[0].listener.onMessage(inner[0], "late")
        inner[0].listener.onFailure(inner[0], IOException("Canceled"), null)
        inner[1].listener.onMessage(inner[1], "hello")
        assertEquals(listOf("open", "hello"), heard.events.toList())
        assertEquals(listOf("setup"), inner[1].sent.toList())
        assertTrue(inner[0].sent.isEmpty())
        assertEquals(7L, socket.queueSize())
        inner[1].listener.onFailure(inner[1], IOException("gone"), null)
        assertEquals("failed null", heard.events.last())
    }

    @Test fun `a refusal is final and a lost attempt is not while another runs`() {
        val inner = CopyOnWriteArrayList<Inner>()
        val heard = Heard()
        HedgedWebSockets({ r, l -> Inner(r, l).also(inner::add) }, listOf(30L), timer).newWebSocket(request, heard)
        until { inner.size == 2 }
        inner[0].listener.onFailure(inner[0], IOException("timeout"), null)
        assertTrue(heard.events.isEmpty())
        inner[1].listener.onFailure(inner[1], IOException("no"), Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(403).message("no").build())
        assertEquals(listOf("failed 403"), heard.events.toList())
    }

    @Test fun `a cancelled race stays quiet and starts nothing more`() {
        val inner = CopyOnWriteArrayList<Inner>()
        HedgedWebSockets({ r, l -> Inner(r, l).also(inner::add) }, listOf(60L), timer).newWebSocket(request, Heard()).cancel()
        Thread.sleep(150)
        assertEquals(1, inner.size)
        assertTrue(inner[0].cancelled)
    }

    @Test fun `a known address is kept through a failing lookup`() {
        var fail = false; var asked = 0; var now = 0L
        val address = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))
        val dns = RememberedDns(object : Dns { override fun lookup(hostname: String): List<InetAddress> { asked++; if (fail) throw IOException("dns"); return listOf(address) } }) { now }
        dns.lookup("a"); dns.lookup("a")
        assertEquals(1, asked)
        fail = true; dns.forget()
        assertEquals(listOf(address), dns.lookup("a"))
        assertEquals(2, asked)
    }

    @Test fun `the uplink is judged only while something waits`() {
        var sent = 0L
        val meter = UplinkMeter { sent }
        for (t in 0L..5_000L step 100) { sent += 100; meter.sample(t, 0) }
        assertEquals(UplinkMeter.Level.GOOD, meter.level(5_000)); assertNull(meter.bytesPerSecond); assertEquals(0L, meter.stalledMs(5_000))
        for (t in 5_000L..8_000L step 100) { sent += 3_000; meter.sample(t, 90_000) }
        assertEquals(UplinkMeter.Level.POOR, meter.level(8_000)); assertTrue(meter.stalledMs(8_000) < 300)
        for (t in 8_000L..11_500L step 100) meter.sample(t, 90_000)
        assertTrue(meter.stalledMs(11_500) >= 3_000)
        for (t in 12_000L..15_000L step 100) { sent += 30_000; meter.sample(t, 90_000) }
        assertEquals(UplinkMeter.Level.GOOD, meter.level(15_000))
    }
}
