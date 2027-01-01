package com.abdullah.visionbridge.trial

import android.util.Base64
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

/** Enough of the service to try the trial itself without one: it answers everything in three seconds of tone. */
internal class PretendService : WebSocket.Factory {
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket = Pretend(request, listener)

    private class Pretend(private val req: Request, private val listener: WebSocketListener) : WebSocket {
        @Volatile private var over = false
        @Volatile private var answer = 0
        init { Thread { Thread.sleep(200); if (!over) listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("OK").build()) }.start() }
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            if (over) return false
            val root = JSONObject(text)
            if (root.has("setup")) say("""{"setupComplete":{}}""")
            else if (root.has("clientContent") || root.optJSONObject("realtimeInput")?.optBoolean("audioStreamEnd") == true) answer()
            return true
        }
        private fun say(json: String) { if (!over) listener.onMessage(this, json) }
        private fun answer() {
            val mine = ++answer
            Thread {
                Thread.sleep(700)
                val tone = ByteArray(9_600) { i -> if (i % 2 == 1) (if (i / 2 % 100 < 50) 8 else -8).toByte() else 0 }
                val audio = Base64.encodeToString(tone, Base64.NO_WRAP)
                for (i in 0 until 15) {
                    if (mine != answer || over) { say("""{"serverContent":{"interrupted":true}}"""); return@Thread }
                    say("""{"serverContent":{"outputTranscription":{"text":"كلمة$i "},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$audio"}}]}}}""")
                    Thread.sleep(if (i < 4) 40 else 200)
                }
                say("""{"serverContent":{"generationComplete":true}}""")
                say("""{"serverContent":{"turnComplete":true,"interactionStatus":"IDLE"},"usageMetadata":{"promptTokenCount":1500,"promptTokensDetails":[{"modality":"IMAGE","tokenCount":1100}],"responseTokenCount":75,"responseTokensDetails":[{"modality":"AUDIO","tokenCount":75}]}}""")
            }.start()
        }
        override fun send(bytes: ByteString) = send(bytes.utf8())
        override fun close(code: Int, reason: String?): Boolean { over = true; return true }
        override fun cancel() { over = true }
    }
}
