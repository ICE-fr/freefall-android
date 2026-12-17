package run.freefall.android.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Exercises [BrainClient] against a tiny in-test RFC 6455 WebSocket server:
 * the handshake, session.create, session.created, computer.commands parsing,
 * binary media frames + media.frame.meta, audio, results, confirmations and
 * computer.input.nack. No Android classes are involved.
 */
class BrainClientTest {
    private data class Frame(val binary: Boolean, val bytes: ByteArray)

    private class MiniWsServer {
        val server = ServerSocket(0)
        val port: Int get() = server.localPort
        val frames = LinkedBlockingQueue<Frame>()
        private var out: OutputStream? = null
        private var socket: Socket? = null
        private val outLock = Any()

        init {
            thread(isDaemon = true) {
                try {
                    val sock = server.accept()
                    socket = sock
                    val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
                    val o = sock.getOutputStream()
                    out = o
                    val header = StringBuilder()
                    while (!header.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        if (b < 0) return@thread
                        header.append(b.toChar())
                    }
                    val key = header.lines()
                        .first { it.lowercase().startsWith("sec-websocket-key:") }
                        .substringAfter(':').trim()
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    )
                    o.write(
                        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                            "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
                    )
                    o.flush()
                    while (true) {
                        val b0 = input.read()
                        if (b0 < 0) break
                        val b1 = input.read()
                        val opcode = b0 and 0x0f
                        val masked = (b1 and 0x80) != 0
                        var len = (b1 and 0x7f).toLong()
                        if (len == 126L) {
                            len = ((input.read() shl 8) or input.read()).toLong()
                        } else if (len == 127L) {
                            len = 0
                            repeat(8) { len = (len shl 8) or input.read().toLong() }
                        }
                        val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
                        val payload = ByteArray(len.toInt()).also { input.readFully(it) }
                        if (mask != null) {
                            for (i in payload.indices) {
                                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                            }
                        }
                        if (opcode == 8) break
                        if (opcode == 9) {
                            send(10, payload)
                            continue
                        }
                        frames.put(Frame(opcode == 2, payload))
                    }
                } catch (_: Throwable) {
                }
            }
        }

        fun send(opcode: Int, payload: ByteArray) {
            val o = out ?: return
            synchronized(outLock) {
                o.write(0x80 or opcode)
                when {
                    payload.size < 126 -> o.write(payload.size)
                    payload.size < 65536 -> {
                        o.write(126)
                        o.write((payload.size shr 8) and 0xff)
                        o.write(payload.size and 0xff)
                    }
                    else -> {
                        o.write(127)
                        for (i in 7 downTo 0) o.write(((payload.size.toLong() shr (8 * i)) and 0xff).toInt())
                    }
                }
                o.write(payload)
                o.flush()
            }
        }

        fun sendText(env: JSONObject) = send(1, env.toString().toByteArray())

        fun next(timeoutMs: Long = 4000): Frame =
            frames.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AssertionError("no WebSocket frame within ${timeoutMs}ms")

        fun close() {
            runCatching { socket?.close() }
            runCatching { server.close() }
        }
    }

    @Test fun speaksProtocolV1ToAWebSocketServer() {
        val ws = MiniWsServer()
        try {
            val created = CountDownLatch(1)
            val commands = LinkedBlockingQueue<List<WireCommand>>()
            val confirms = LinkedBlockingQueue<Triple<String, String, Double>>()
            val says = LinkedBlockingQueue<String>()
            val errors = LinkedBlockingQueue<Pair<String, String>>()
            val listener = object : BrainListener {
                override fun onSessionCreated(session: String, brain: String, provider: String?, decider: String?, stt: String?, voiceLocal: Boolean) {
                    created.countDown()
                }

                override fun onCommands(cmds: List<WireCommand>) {
                    commands.put(cmds)
                }

                override fun onConfirmRequest(confirmId: String, summary: String, countdownS: Double) {
                    confirms.put(Triple(confirmId, summary, countdownS))
                }

                override fun onSay(text: String) {
                    says.put(text)
                }

                override fun onError(code: String, message: String) {
                    errors.put(code to message)
                }
            }
            val client = BrainClient(
                url = "ws://127.0.0.1:${ws.port}/v1/session",
                displays = listOf(DisplayInfo(1, 1080.0, 2400.0, 1.0)),
                capabilities = listOf("ax.query", "draw", "draw.visible"),
                listener = listener,
            )
            client.connect(Mode.DRY_RUN, driveConsent = false, confirmations = true)

            // 1. session.create
            val createEnv = JSONObject(String(ws.next().bytes))
            assertEquals("session.create", createEnv.getString("type"))
            assertTrue(createEnv.has("id"))
            assertTrue(createEnv.has("ts"))
            val create = createEnv.getJSONObject("data")
            assertEquals("dry-run", create.getString("mode"))
            assertEquals("linux", create.getString("platform"))
            assertEquals("screen", create.optString("capture", "screen"))
            assertTrue(create.getBoolean("confirmations"))
            assertEquals(1, create.getJSONArray("displays").getJSONObject(0).getInt("id"))
            assertEquals(1080.0, create.getJSONArray("displays").getJSONObject(0).getDouble("width_pt"), 0.0)
            // Like the Rust client: dry-run, plus the current mode when it is not dry-run.
            assertEquals(1, create.getJSONArray("modes").length())
            assertEquals("dry-run", create.getJSONArray("modes").getString(0))
            assertEquals("draw", create.getJSONArray("capabilities").getString(1))

            // 2. session.created
            ws.sendText(
                JSONObject()
                    .put("type", "session.created").put("id", "evt_1").put("session", "sess_1").put("ts", 1.0)
                    .put("data", JSONObject().put("session", "sess_1").put("brain", "freefall 0.3.0").put("provider", JSONObject.NULL)),
            )
            assertTrue("session.created should resolve the session", created.await(4, TimeUnit.SECONDS))
            assertEquals("sess_1", client.session)

            // 3. brain events: label, say, commands, confirm, error
            ws.sendText(
                JSONObject().put("type", "computer.label.updated").put("id", "evt_2").put("session", "sess_1").put("ts", 1.1)
                    .put("data", JSONObject().put("label", "Thinking").put("detail", "reading screen")),
            )
            ws.sendText(
                JSONObject().put("type", "say").put("id", "evt_3").put("session", "sess_1").put("ts", 1.2)
                    .put("data", JSONObject().put("text", "This is a dry run.")),
            )
            ws.sendText(
                JSONObject().put("type", "computer.commands").put("id", "evt_4").put("session", "sess_1").put("ts", 1.3)
                    .put(
                        "data",
                        JSONObject().put("turn", "t_1").put("frame_seq", 17).put(
                            "cmds",
                            JSONArray()
                                .put(
                                    JSONObject().put("cmd_id", "c_1").put("line", "click 640 360").put("seq", 17)
                                        .put("frame_seq", 17).put("mode", "dry-run")
                                        .put("target", JSONObject().put("x", 640).put("y", 360).put("display", 1)),
                                )
                                .put(JSONObject().put("cmd_id", "c_2").put("line", "circle 100 200 50 keep").put("frame_seq", 17)),
                        ),
                    ),
            )
            ws.sendText(
                JSONObject().put("type", "confirm.request").put("id", "evt_5").put("session", "sess_1").put("ts", 1.4)
                    .put(
                        "data",
                        JSONObject().put("confirm_id", "cf_1").put("cmd_id", "c_9").put("summary", "press return (send)").put("countdown_s", 60),
                    ),
            )
            ws.sendText(
                JSONObject().put("type", "error").put("id", "evt_6").put("session", "sess_1").put("ts", 1.5)
                    .put("data", JSONObject().put("code", "speech_fallback").put("message", "no server STT")),
            )

            val cmds = commands.poll(4, TimeUnit.SECONDS) ?: throw AssertionError("no computer.commands")
            assertEquals(2, cmds.size)
            assertEquals("c_1", cmds[0].cmdId)
            assertEquals(17, cmds[0].frameSeq)
            assertEquals(Mode.DRY_RUN, cmds[0].mode)
            assertEquals(640.0, cmds[0].target!!.first, 0.0)
            assertEquals(360.0, cmds[0].target!!.second, 0.0)
            assertEquals("c_2", cmds[1].cmdId)
            assertEquals(17, cmds[1].frameSeq)
            assertEquals("This is a dry run.", says.poll(4, TimeUnit.SECONDS))
            val cf = confirms.poll(4, TimeUnit.SECONDS) ?: throw AssertionError("no confirm.request")
            assertEquals("cf_1", cf.first)
            assertEquals("press return (send)", cf.second)
            assertEquals(60.0, cf.third, 0.0)
            assertEquals("speech_fallback" to "no server STT", errors.poll(4, TimeUnit.SECONDS))

            // 4. screen frame: binary kind 1 with >BdI header, then media.frame.meta
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
            client.sendFrame(seq = 17, jpeg = jpeg, width = 540, height = 1200, captured = 0.01, scale = 0.5)
            val bin = ws.next()
            assertTrue("frame must be binary", bin.binary)
            assertEquals(13 + jpeg.size, bin.bytes.size)
            val bb = ByteBuffer.wrap(bin.bytes).order(ByteOrder.BIG_ENDIAN)
            assertEquals(Media.KIND_SCREEN_FRAME, bb.get().toInt())
            val frameTs = bb.getDouble()
            assertTrue(frameTs > 0.0)
            assertEquals(17, bb.getInt())
            assertEquals(0xFF.toByte(), bb.get())
            val metaEnv = JSONObject(String(ws.next().bytes))
            assertEquals("media.frame.meta", metaEnv.getString("type"))
            assertEquals("sess_1", metaEnv.getString("session"))
            val meta = metaEnv.getJSONObject("data")
            assertEquals(17, meta.getInt("seq"))
            assertEquals(540, meta.getInt("width"))
            assertEquals(1200, meta.getInt("height"))
            assertEquals(1, meta.getInt("display"))
            assertEquals(0.5, meta.getDouble("scale"), 0.0)
            assertTrue(meta.getDouble("captured") <= frameTs)

            // 5. audio chunk and end-of-utterance pointer
            val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
            client.sendAudio(seq = 0, pcm16le = pcm)
            val audio = ws.next()
            assertTrue(audio.binary)
            val abb = ByteBuffer.wrap(audio.bytes).order(ByteOrder.BIG_ENDIAN)
            assertEquals(Media.KIND_AUDIO_IN, abb.get().toInt())
            abb.getDouble()
            assertEquals(0, abb.getInt())
            assertEquals(6, audio.bytes.size - 13)
            client.sendAudioEnd(10.5, 20.5)
            val endEnv = JSONObject(String(ws.next().bytes))
            assertEquals("input.audio.end", endEnv.getString("type"))
            assertEquals(10.5, endEnv.getJSONObject("data").getJSONObject("pointer").getDouble("x"), 0.0)
            assertEquals(20.5, endEnv.getJSONObject("data").getJSONObject("pointer").getDouble("y"), 0.0)

            // 6. command result with observed object, confirmation reply, nack
            client.sendResults(
                listOf(
                    CommandResult(
                        cmdId = "c_1", ok = true, at = 2.5,
                        observed = JSONObject().put("via", "dry-run").put("planned", JSONArray().put("mouse_move 640.0 360.0")),
                    ),
                ),
            )
            val resEnv = JSONObject(String(ws.next().bytes))
            assertEquals("computer.command.results", resEnv.getString("type"))
            val r = resEnv.getJSONObject("data").getJSONArray("results").getJSONObject(0)
            assertEquals("c_1", r.getString("cmd_id"))
            assertTrue(r.getBoolean("ok"))
            assertEquals(2.5, r.getDouble("at"), 0.0)
            assertFalse(r.has("error"))
            assertEquals("dry-run", r.getJSONObject("observed").getString("via"))
            assertEquals("mouse_move 640.0 360.0", r.getJSONObject("observed").getJSONArray("planned").getString(0))

            client.sendConfirmReply("cf_1", approved = false)
            val replyEnv = JSONObject(String(ws.next().bytes))
            assertEquals("confirm.reply", replyEnv.getString("type"))
            assertEquals("cf_1", replyEnv.getJSONObject("data").getString("confirm_id"))
            assertFalse(replyEnv.getJSONObject("data").getBoolean("approved"))

            client.sendNack("escape", listOf("c_2"), listOf("mouse_left"))
            val nackEnv = JSONObject(String(ws.next().bytes))
            assertEquals("computer.input.nack", nackEnv.getString("type"))
            val nack = nackEnv.getJSONObject("data")
            assertEquals("escape", nack.getString("scope"))
            assertEquals("c_2", nack.getJSONArray("cmd_ids").getString(0))
            assertEquals("mouse_left", nack.getJSONArray("released").getString(0))

            // 7. client.state and ax.result shapes
            client.sendClientState(emptyList(), "Settings", "com.android.settings", 12.0, 34.0, consent = true, axFocusRole = "button", axFocusTitle = "OK")
            val stateEnv = JSONObject(String(ws.next().bytes))
            assertEquals("client.state", stateEnv.getString("type"))
            val st = stateEnv.getJSONObject("data")
            assertEquals("Settings", st.getString("frontmost_app"))
            assertEquals(12.0, st.getJSONObject("pointer").getDouble("x"), 0.0)
            assertTrue(st.getBoolean("drive_consent"))
            assertEquals("button", st.getJSONObject("ax_focus").getString("role"))

            client.sendAxResult("ax_1", "Settings", listOf(AxElementInfo(1, "button", title = "OK", x = 10, y = 20, w = 30, h = 40)), 540 to 1200)
            val axEnv = JSONObject(String(ws.next().bytes))
            assertEquals("ax.result", axEnv.getString("type"))
            val ax = axEnv.getJSONObject("data")
            assertEquals("ax_1", ax.getString("query_id"))
            assertEquals("button", ax.getJSONArray("elements").getJSONObject(0).getString("role"))
            assertEquals("OK", ax.getJSONArray("elements").getJSONObject(0).getString("title"))
            assertEquals(540, ax.getJSONArray("frame").getInt(0))

            client.close()
        } finally {
            ws.close()
        }
    }

    @Test fun ownerTokenIsProvedBeforeSessionCreatedIsAccepted() {
        val ws = MiniWsServer()
        try {
            val token = "k".repeat(32)
            val created = CountDownLatch(1)
            val failed = LinkedBlockingQueue<String>()
            val says = LinkedBlockingQueue<String>()
            val listener = object : BrainListener {
                override fun onSessionCreated(session: String, brain: String, provider: String?, decider: String?, stt: String?, voiceLocal: Boolean) {
                    created.countDown()
                }

                override fun onSay(text: String) {
                    says.put(text)
                }

                override fun onFailure(error: String) {
                    failed.put(error)
                }
            }
            val client = BrainClient(
                url = "ws://127.0.0.1:${ws.port}/v1/session",
                displays = listOf(DisplayInfo(1, 1080.0, 2400.0, 1.0)),
                capabilities = listOf("ax.query"),
                listener = listener,
            )
            client.connect(Mode.DRIVE, driveConsent = true, confirmations = true, ownerToken = token)

            val create = JSONObject(String(ws.next().bytes)).getJSONObject("data")
            assertEquals("drive", create.getString("mode"))
            assertTrue(create.getBoolean("drive_consent"))
            val nonce = create.getString("owner_nonce")
            assertEquals(64, nonce.length)
            assertEquals(Owner.proofForApp(token, nonce), create.getString("owner_proof"))

            // Before session.created is verified, other brain events are ignored.
            ws.sendText(
                JSONObject().put("type", "say").put("id", "evt_1").put("session", "sess_1").put("ts", 1.0)
                    .put("data", JSONObject().put("text", "not verified yet")),
            )
            Thread.sleep(150)
            assertTrue(says.isEmpty())

            // Wrong owner_proof is refused and never reaches onSessionCreated.
            ws.sendText(
                JSONObject().put("type", "session.created").put("id", "evt_2").put("session", "sess_1").put("ts", 1.1)
                    .put("data", JSONObject().put("session", "sess_1").put("brain", "freefall 0.3.0").put("owner_proof", "00".repeat(32))),
            )
            val why = failed.poll(4, TimeUnit.SECONDS) ?: throw AssertionError("mismatched owner_proof must fail")
            assertTrue(why.contains("owner"))
            assertFalse(created.await(100, TimeUnit.MILLISECONDS))
            client.close()
        } finally {
            ws.close()
        }

        val ws2 = MiniWsServer()
        try {
            val token = "k".repeat(32)
            val created = CountDownLatch(1)
            val listener = object : BrainListener {
                override fun onSessionCreated(session: String, brain: String, provider: String?, decider: String?, stt: String?, voiceLocal: Boolean) {
                    created.countDown()
                }
            }
            val client = BrainClient(
                url = "ws://127.0.0.1:${ws2.port}/v1/session",
                displays = listOf(DisplayInfo(1, 1080.0, 2400.0, 1.0)),
                capabilities = listOf("ax.query"),
                listener = listener,
            )
            client.connect(Mode.DRIVE, driveConsent = true, confirmations = true, ownerToken = token)
            val create = JSONObject(String(ws2.next().bytes)).getJSONObject("data")
            val nonce = create.getString("owner_nonce")
            ws2.sendText(
                JSONObject().put("type", "session.created").put("id", "evt_1").put("session", "sess_1").put("ts", 1.0)
                    .put(
                        "data",
                        JSONObject().put("session", "sess_1").put("brain", "freefall 0.3.0")
                            .put("owner_proof", Owner.proofForBrain(token, nonce)),
                    ),
            )
            assertTrue("correct owner_proof must be accepted", created.await(4, TimeUnit.SECONDS))
            assertEquals("sess_1", client.session)
            client.close()
        } finally {
            ws2.close()
        }
    }
}
