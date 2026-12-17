package run.freefall.android.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary media framing from protocol/freefall-protocol.v1.json (`x-media`):
 * a 13-byte big-endian header `>BdI` (kind, ts, seq) followed by the payload.
 * kind 1 = screen_frame (JPEG), 2 = audio_in (PCM16 24 kHz mono),
 * 3 = voice_out (PCM16 24 kHz mono, brain to client).
 */
object Media {
    const val KIND_SCREEN_FRAME = 1
    const val KIND_AUDIO_IN = 2
    const val KIND_VOICE_OUT = 3
    const val HEADER_BYTES = 13

    fun header(kind: Int, ts: Double, seq: Int): ByteArray {
        require(kind in KIND_SCREEN_FRAME..KIND_VOICE_OUT) { "unknown media kind $kind" }
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            .put(kind.toByte())
            .putDouble(ts)
            .putInt(seq)
            .array()
    }

    fun pack(kind: Int, ts: Double, seq: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): ByteArray {
        val out = ByteArray(HEADER_BYTES + length)
        System.arraycopy(header(kind, ts, seq), 0, out, 0, HEADER_BYTES)
        System.arraycopy(payload, offset, out, HEADER_BYTES, length)
        return out
    }
}
