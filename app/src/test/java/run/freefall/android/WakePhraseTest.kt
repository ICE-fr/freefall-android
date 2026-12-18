package run.freefall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakePhraseTest {
    private val wake = WakePhrase(listOf("hey freehand", "hey free hand", "okay freehand", "okay free hand"))

    @Test
    fun acceptsEnglishSpellingAndWordBoundaries() {
        assertEquals("hey freehand", wake.match("Hey, Freehand!"))
        assertEquals("okay free hand", wake.match("okay free hand please"))
        assertEquals("hey free hand", wake.match("HEY FREE HAND"))
    }

    @Test
    fun ignoresSubstringsAndQuotedPhrasesInConversation() {
        assertNull(wake.match("oh hey freehand"))
        assertNull(wake.match("hey freehanded"))
        assertNull(wake.match("hey free handle"))
        assertNull(wake.match(""))
    }
}
