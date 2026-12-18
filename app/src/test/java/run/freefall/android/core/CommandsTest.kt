package run.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandsTest {
    @Test fun parsesTheDemoScriptAndElements() {
        assertEquals(Line.Move(640, 360), Commands.parse("move 640 360"))
        assertEquals(
            Line.Click(640, 360, Button.RIGHT, 2),
            Commands.parse("click 640 360 right x2"),
        )
        assertEquals(Line.TypeText("hello \"you\"\n"), Commands.parse("type \"hello \\\"you\\\"\\n\""))
        assertEquals(Line.Press(listOf("cmd", "space")), Commands.parse("press cmd+Space"))
        assertEquals(Line.PressElement(3), Commands.parse("press #3"))
        assertEquals(Line.PressElement(3), Commands.parse("click #3"))
        assertEquals(Line.TypeElement(2, "Jev"), Commands.parse("type #2 \"Jev\""))
        assertEquals(Line.FocusElement(9), Commands.parse("focus #9"))
        assertEquals(Line.NoInput("say"), Commands.parse("say \"This is a dry run.\""))
        assertEquals(1L to 2L, Commands.parse("drag 1 2 3 4").point())
        assertEquals(Line.Hold("control"), Commands.parse("hold Control"))
        assertEquals(Line.Hold("mouse_left"), Commands.parse("hold mouse"))
        assertEquals(Line.Hold("mouse_right"), Commands.parse("hold mouse right"))
        assertEquals(Line.Release("mouse_left"), Commands.parse("release mouse"))
        assertEquals(Line.Release("all"), Commands.parse("release all"))
        try {
            Commands.parse("hold mouse sideways")
            fail("expected bad command")
        } catch (_: BadCommand) {
        }
    }

    @Test fun readsLinesAsModelsWriteThem() {
        assertEquals(Line.Click(10, 20, Button.LEFT, 1), Commands.parse("CLICK 10, 20"))
        assertEquals(Line.Click(11, 20, Button.LEFT, 1), Commands.parse("click 10.6 20.5"))
        assertEquals(Line.Click(3, 4, Button.RIGHT, 1), Commands.parse("right_click 3 4"))
        assertEquals(Line.DoubleClick(3, 4), Commands.parse("double_click 3 4"))
        assertEquals(Line.Move(3, 4), Commands.parse("hover 3 4"))
        assertEquals(Line.Wait(250), Commands.parse("sleep 250 ms"))
        assertEquals(Line.Press(listOf("ctrl", "t")), Commands.parse("hotkey ctrl + t"))
        assertEquals(Line.Press(listOf("cmd", "+")), Commands.parse("press cmd++"))
        assertEquals(Line.Press(listOf("cmd", ",")), Commands.parse("press cmd+,"))
        assertEquals(Line.TypeText("hello"), Commands.parse("type hello"))
        assertEquals(Line.TypeText("hi"), Commands.parse("write 'hi'"))
        assertEquals(Line.TypeText("a"), Commands.parse("type: \"a\""))
        assertEquals(Line.TypeText("it's"), Commands.parse("type \"it\\'s\""))
        assertEquals(Line.TypeText("C:\\dir"), Commands.parse("type \"C:\\dir\""))
        assertEquals(Line.TypeText("\"a\" b"), Commands.parse("type \"a\" b"))
    }

    @Test fun openAndPointProse() {
        assertEquals(Line.Open("Settings"), Commands.parse("open \"Settings\""))
        assertEquals(Line.Open("https://example.com"), Commands.parse("open https://example.com"))
        assertEquals(Line.NoInput("point"), Commands.parse("point \"Click the Apply button\""))
        assertTrue(!Commands.parse("inspect 1 2 3 4").postsInput())
        assertTrue(!Commands.parse("wait 10").postsInput())
        assertTrue(!Commands.parse("done \"ok\"").postsInput())
    }

    @Test fun rejectsBadLines() {
        for (line in listOf("", "fly away", "wait -5", "type", "open \"\"", "focus #0", "press +")) {
            try {
                val parsed = Commands.parse(line)
                // "open \"\"" is the only line with empty target; others must throw
                fail("expected bad command for '$line', got $parsed")
            } catch (_: BadCommand) {
            }
        }
    }

    @Test fun parsesDrawLinesCanonically() {
        val circle = Draw.parse("circle 100 200 50 color=#FF453A keep width=4")!!
        assertEquals("circle", circle.verb)
        assertEquals(100.0, circle.x!!, 0.0)
        assertEquals(50.0, circle.r!!, 0.0)
        assertTrue(circle.keep)
        assertEquals(4, circle.width)

        val box = Draw.parse("box 10 20 300 100 \"Search\" @b1 color=blue")!!
        assertEquals("Search", box.label)
        assertEquals("b1", box.id)

        val arrow = Draw.parse("arrow 10 10 300 300 \"Here\" straight color=mint")!!
        assertTrue(arrow.straight)

        val stroke = Draw.parse("stroke 1 2 3 4 5 6")!!
        assertEquals(3, stroke.pts.size)

        val pen = Draw.parse("pen 100 100 10 0 10 0 -5 5 width=3 speed=normal")!!
        assertEquals(3, pen.moves.size)
        assertEquals(100.0, pen.x!!, 0.0)

        val step = Draw.parse("step 2 300 200 \"Search\" @s2")!!
        assertEquals(2, step.step)

        val card = Draw.parse("card 50 50 \"line1\\nline2\" keep")!!
        assertEquals("line1\nline2", card.text)

        val answer = Draw.parse("answer \"## Title\\n- item\"")!!
        assertEquals("## Title\n- item", answer.text)

        val erase = Draw.parse("erase @b1")!!
        assertEquals("b1", erase.id)

        val eraseRect = Draw.parse("erase 1 2 3 4")!!
        assertEquals(3.0, eraseRect.w!!, 0.0)

        assertEquals("clear", Draw.parse("clear")!!.verb)

        // point is a no-input command line, never a drawing
        assertEquals(null, Draw.parse("point 640 360 \"Search here\""))
        assertEquals(Line.NoInput("point"), Commands.parse("point 640 360 \"Search here\""))
        // prose is not a draw line
        assertEquals(null, Draw.parse("Label the field"))
        // brain's canonical draw lines round-trip through the parser
        val canonical = listOf(
            "box 10.0 20.0 300.0 100.0 \"Search\" @b1 color=#FF453A width=3 keep",
            "highlight 1 2 3 4 color=yellow",
            "circle 5 6 7",
            "ellipse 1 2 3 4",
            "line 1 2 3 4",
            "arrow 1 2 3 4 \"Here\" straight",
            "stroke 1 2 3 4 5 6 color=#0A84FF",
            "step 1 10 20 \"Tap\"",
            "label 10 20 \"Tag\"",
            "card 50 50 \"a\\nb\" keep",
            "text 10 20 \"plain\"",
            "pen 100 100 10 0 0 10 width=3 speed=normal",
            "marker 100 100 10 0 0 10",
            "erase @b1",
            "erase 1 2 3 4",
            "clear",
            "answer \"## Hi\\n- a\" keep",
        )
        for (line in canonical) {
            assertTrue("expected a drawing: $line", Draw.parse(line) != null)
        }
        try {
            Draw.parse("box #3 \"Search\"")
            fail("element drawings need ax.elements")
        } catch (_: BadCommand) {
        }
        // Android native commands
        val alarm = Commands.parse("alarm 08:30 \"明天八点半\" tomorrow") as Line.Alarm
        assertEquals(8, alarm.hour); assertEquals(30, alarm.minute)
        assertEquals("明天八点半", alarm.label); assertEquals("tomorrow", alarm.days)
        val alarm2 = Commands.parse("alarm 7:05") as Line.Alarm
        assertEquals(7, alarm2.hour); assertEquals(5, alarm2.minute); assertEquals(null, alarm2.label); assertEquals(null, alarm2.days)
        val alarm3 = Commands.parse("alarm 19:00 \"tea\" mon,wed,fri") as Line.Alarm
        assertEquals("tea", alarm3.label); assertEquals("mon,wed,fri", alarm3.days)
        val timer = Commands.parse("timer 600 \"tea\"") as Line.Timer
        assertEquals(600, timer.seconds); assertEquals("tea", timer.label)
        assertEquals(45, (Commands.parse("timer 45") as Line.Timer).seconds)
        for (badLine in listOf("alarm 25:00", "alarm 8", "alarm 08:30 \"x\" never", "timer 0", "timer 999999")) {
            try {
                Commands.parse(badLine)
                fail("expected bad command: $badLine")
            } catch (_: BadCommand) {
            }
        }

        assertEquals(null, Draw.parse("type \"hello\""))
        assertEquals(null, Draw.parse("open \"Settings\""))
        assertEquals(null, Draw.parse("click 10 20"))
    }

    @Test fun parsesExtendedAndroidNativeCommands() {
        val sms = Commands.parse("sms +86 138-0013-8000 \"查话费\"") as Line.Sms
        assertEquals("+86 138-0013-8000", sms.number); assertEquals("查话费", sms.text)
        val sms2 = Commands.parse("sms 10086 \"a \\\"b\\\" c\"") as Line.Sms
        assertEquals("10086", sms2.number); assertEquals("a \"b\" c", sms2.text)
        assertEquals(Line.Call("10086"), Commands.parse("call 10086"))
        assertEquals(Line.Url("https://example.com/a?b=1"), Commands.parse("url https://example.com/a?b=1"))
        assertEquals(Line.Url("https://example.com"), Commands.parse("url \"https://example.com\""))
        assertEquals(Line.Volume("50"), Commands.parse("volume 50"))
        assertEquals(Line.Volume("up"), Commands.parse("volume UP"))
        assertEquals(Line.Volume("mute"), Commands.parse("volume mute"))
        assertEquals(Line.Brightness("30"), Commands.parse("brightness 30"))
        assertEquals(Line.Brightness("down"), Commands.parse("brightness down"))
        assertEquals(Line.Flashlight(true), Commands.parse("flashlight on"))
        assertEquals(Line.Flashlight(false), Commands.parse("flashlight off"))
        assertEquals(Line.Navigate("北京西站"), Commands.parse("navigate \"北京西站\""))
        assertEquals(Line.Share("hello world"), Commands.parse("share \"hello world\""))
        for (line in listOf("sms 10086", "sms 10086 hello", "sms 10086 \"x\" extra", "sms abc \"x\"", "call", "call abc",
            "url example.com", "url ftp://x", "volume 101", "volume 10 up", "brightness mute", "flashlight maybe",
            "navigate \"\"", "share \"\"", "share \"unterminated", "navigate \"unterminated", "url \"https://x.com")) {
            try {
                Commands.parse(line)
                fail("expected bad command: $line")
            } catch (_: BadCommand) {
            }
        }
        assertTrue(Commands.parse("sms 10086 \"hi\"").isNative())
        assertTrue(Commands.parse("share \"hi\"").isNative())
        assertTrue(!Commands.parse("click 1 2").isNative())
    }

    @Test fun drawColorNamesAndHex() {
        assertEquals(0xFFFF453A.toInt(), Draw.colorArgb("red", 0))
        assertEquals(0x800A84FF.toInt(), Draw.colorArgb("#0A84FF80", 0))
        assertEquals(0xFF112233.toInt(), Draw.colorArgb("#112233", 0x11223344))
        assertEquals(0x11223344, Draw.colorArgb("nonsense", 0x11223344))
    }
}
