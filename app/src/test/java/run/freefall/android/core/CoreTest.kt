package run.freefall.android.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CoreTest {
    @Test fun mediaHeaderIsBigEndianBdI() {
        val h = Media.header(Media.KIND_SCREEN_FRAME, 1.5, 0x01020304)
        assertEquals(13, h.size)
        val bb = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN)
        assertEquals(1, bb.get().toInt())
        assertEquals(1.5, bb.getDouble(), 0.0)
        assertEquals(0x01020304, bb.getInt())
        val packed = Media.pack(Media.KIND_AUDIO_IN, 2.0, 7, byteArrayOf(1, 2, 3, 4), 1, 2)
        assertEquals(15, packed.size)
        assertArrayEquals(byteArrayOf(2, 3), packed.copyOfRange(13, 15))
        assertEquals(2, packed[0].toInt())
    }

    @Test fun mappingMatchesRustFormula() {
        val m = Mapping(doubleArrayOf(100.0, 50.0, 640.0, 400.0), 1280, 800)
        val p = m.toGlobal(0, 0)
        assertEquals(100.25, p.first, 1e-9)
        assertEquals(50.25, p.second, 1e-9)
        val q = m.toGlobal(1279, 799)
        assertEquals(739.75, q.first, 1e-9)
        assertEquals(449.75, q.second, 1e-9)
        try {
            m.toGlobal(1280, 0)
            throw AssertionError("expected out of frame")
        } catch (_: IllegalArgumentException) {
        }
        try {
            m.toGlobal(-1, 0)
            throw AssertionError("expected out of frame")
        } catch (_: IllegalArgumentException) {
        }
        val ring = FrameMappings(2)
        ring.put(1, m)
        ring.put(2, m)
        ring.put(3, m)
        assertNull(ring.get(1))
        assertEquals(m.frameW, ring.newest()!!.frameW)
    }

    @Test fun modeGateMirrorsSafetyCheck() {
        assertNull(Safety.checkMode(Mode.DRY_RUN, null, false, false))
        assertEquals("bad_command: guide mode never acts", Safety.checkMode(Mode.GUIDE, null, true, true))
        assertEquals("no_target_app", Safety.checkMode(Mode.BACKGROUND, null, true, false))
        assertNull(Safety.checkMode(Mode.BACKGROUND, null, true, true))
        assertEquals("bad_command: drive needs consent", Safety.checkMode(Mode.DRIVE, null, false, true))
        assertNull(Safety.checkMode(Mode.DRIVE, null, true, true))
        assertEquals("bad_command: mode drive in a dry-run session", Safety.checkMode(Mode.DRY_RUN, Mode.DRIVE, true, true))
    }

    @Test fun killSwitchNeedsTwoEscapesWithinOneSecond() {
        val k = KillSwitch()
        assertFalse(k.onEscape(0.0))
        assertFalse(k.onEscape(1.5))
        assertFalse(k.onEscape(3.0))
        assertTrue(k.onEscape(3.8))
        assertEquals("stop pressed twice", k.reason)
    }

    @Test fun embeddedBrainEndpointParsesLoopbackAndRemoteUrls() {
        val local = parseEndpoint("ws://127.0.0.1:8765/v1/session")
        assertEquals(Endpoint("127.0.0.1", 8765), local)
        assertTrue(local!!.loopback)
        assertTrue(parseEndpoint("ws://localhost/v1/session")!!.let { it.port == 80 && it.loopback })
        assertTrue(parseEndpoint("wss://example.com/v1/session")!!.let { it.port == 443 && !it.loopback })
        assertNull(parseEndpoint("http://127.0.0.1:8765"))
        assertNull(parseEndpoint("not a url"))
    }

    @Test fun ownerProofsMatchTheBrainsHmac() {
        val token = "t".repeat(32)
        val nonce = "n".repeat(32)
        assertEquals("414478ee5e3b3849c5c20943ae231d5df63f434a806eda17eb925f534425b349", Owner.proofForApp(token, nonce))
        assertEquals("7347298f512ba4252d77c5c7b308848cf08b82624d70ba197e0e83f342a32351", Owner.proofForBrain(token, nonce))
        assertTrue(Owner.matches("abc", "abc"))
        assertFalse(Owner.matches("abc", "abd"))
        assertEquals(64, Owner.randomHex().length)
    }

    @Test fun displayInfoJsonMatchesProtocol() {
        val d = DisplayInfo(1, 1080.0, 2400.0, 1.0).toJson()
        assertEquals(1, d.getInt("id"))
        assertEquals(1080.0, d.getDouble("width_pt"), 0.0)
        assertEquals(2, d.getJSONArray("origin").length())
    }
}
