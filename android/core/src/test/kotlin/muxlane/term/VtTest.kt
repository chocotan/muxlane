package muxlane.term

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VtTest {
    @Test
    fun sgrColorsAndText() {
        val vt = VirtualTerminal(20, 4)
        vt.write("\u001b[31mred\u001b[0m plain".toByteArray())
        assertEquals("red plain", vt.visibleLine(0))
        assertEquals(0xFFC81E1E.toInt(), vt.screen()[0][0].fg)
    }

    @Test
    fun trueColorAndIndexed() {
        val vt = VirtualTerminal(10, 2)
        vt.write("\u001b[38;2;1;2;3mA\u001b[38;5;196mB".toByteArray())
        assertEquals(0xFF010203.toInt(), vt.screen()[0][0].fg)
        assertTrue(vt.screen()[0][1].fg != DEFAULT_FG)
    }

    @Test
    fun cjkWideAndNewline() {
        val vt = VirtualTerminal(4, 2)
        vt.write("你\n好".toByteArray(Charsets.UTF_8))
        assertEquals("你", vt.visibleLine(0).trim())
        assertEquals("好", vt.visibleLine(1).trim())
    }

    @Test
    fun resetClearsScreen() {
        val vt = VirtualTerminal(8, 2)
        vt.write("hello".toByteArray())
        vt.reset()
        assertEquals("", vt.visibleLine(0))
        assertEquals(0, vt.cursor.col)
    }

    @Test
    fun viewportCanReadScrollback() {
        val vt = VirtualTerminal(4, 2)
        vt.write("one\ntwo\nthree".toByteArray())
        assertTrue(vt.maxScrollRows > 0)
        val oldest = vt.viewport(vt.maxScrollRows).first().joinToString("") { it.ch }
        assertTrue(oldest.contains("one"))
    }

    @Test
    fun iso2022CharsetDoesNotPrintB() {
        val vt = VirtualTerminal(20, 2)
        vt.write("ok\u001b(Btext".toByteArray())
        assertEquals("oktext", vt.visibleLine(0))
    }

    @Test
    fun kittyApcAndPlaceholderAreIgnored() {
        val vt = VirtualTerminal(20, 2)
        vt.write("A\u001b_Ga=T,f=100,i=1;xxxx\u001b\\B".toByteArray())
        assertEquals("AB", vt.visibleLine(0))
        vt.reset()
        vt.write(byteArrayOf(0x41, 0xF4.toByte(), 0x8E.toByte(), 0xBB.toByte(), 0xAE.toByte(), 0x42))
        assertEquals("AB", vt.visibleLine(0))
    }

    @Test
    fun supplementaryUnicodeGlyphsArePreserved() {
        val vt = VirtualTerminal(20, 2)
        vt.write("📁⚡".toByteArray())
        assertEquals("📁 ⚡", vt.visibleLine(0))
    }

    @Test
    fun lfPreservesColumnWhileCrResetsColumn() {
        val vt = VirtualTerminal(20, 4)
        vt.write("abc\ndef\r\nghi".toByteArray())
        assertEquals("abc", vt.visibleLine(0))
        assertEquals("   def", vt.visibleLine(1))
        assertEquals("ghi", vt.visibleLine(2))
        assertEquals(3, vt.cursor.col)
        assertEquals(2, vt.cursor.row)
    }

    @Test
    fun pendingWrapDoesNotScrollOnLastCellOfBottomRow() {
        val vt = VirtualTerminal(4, 2)
        vt.write("12345678".toByteArray())
        assertEquals("1234", vt.visibleLine(0))
        assertEquals("5678", vt.visibleLine(1))
        assertEquals(0, vt.maxScrollRows)
        assertEquals(3, vt.cursor.col)
        assertEquals(1, vt.cursor.row)

        vt.write("9".toByteArray())
        assertEquals("5678", vt.visibleLine(0))
        assertEquals("9", vt.visibleLine(1))
        assertEquals(1, vt.maxScrollRows)
        assertEquals(1, vt.cursor.col)
        assertEquals(1, vt.cursor.row)
    }

    @Test
    fun chaVpaAndRepPositionCursorAccurately() {
        val vt = VirtualTerminal(20, 4)
        vt.write("A\u001b[4b\u001b[10GX\u001b[3dY".toByteArray())
        assertEquals("AAAAA    X", vt.visibleLine(0))
        assertEquals("          Y", vt.visibleLine(2))
        assertEquals(11, vt.cursor.col)
        assertEquals(2, vt.cursor.row)
    }

    @Test
    fun saveAndRestoreCursorHandlesZshRightPromptPattern() {
        val vt = VirtualTerminal(20, 2)
        vt.write("$ ls\u001b7\u001b[16G[main]\u001b8".toByteArray())
        assertEquals(4, vt.cursor.col)
        assertEquals(0, vt.cursor.row)
        assertEquals("$ ls           [main", vt.visibleLine(0))
    }

    @Test
    fun csi2JPreservesCursorPosition() {
        val vt = VirtualTerminal(10, 3)
        vt.write("\u001b[2;5Hhello\u001b[2J".toByteArray())
        assertEquals("", vt.visibleLine(1))
        assertEquals(9, vt.cursor.col)
        assertEquals(1, vt.cursor.row)
    }

    @Test
    fun dectcemTogglesCursorVisibility() {
        val vt = VirtualTerminal(10, 2)
        assertTrue(vt.cursorVisible)
        vt.write("\u001b[?25l".toByteArray())
        assertTrue(!vt.cursorVisible)
        vt.write("\u001b[?25h".toByteArray())
        assertTrue(vt.cursorVisible)
    }

    @Test
    fun altScreenRestoresPrimaryBufferAndCursor() {
        val vt = VirtualTerminal(12, 3)
        vt.write("prompt> ".toByteArray())
        assertEquals(8, vt.cursor.col)
        assertEquals(0, vt.cursor.row)

        vt.write("\u001b[?1049h\u001b[2;2HTUI".toByteArray())
        assertTrue(vt.inAltScreen)
        assertEquals(" TUI", vt.visibleLine(1))
        assertEquals(4, vt.cursor.col)
        assertEquals(1, vt.cursor.row)

        vt.write("\u001b[?1049l".toByteArray())
        assertTrue(!vt.inAltScreen)
        assertEquals("prompt>", vt.visibleLine(0))
        assertEquals(8, vt.cursor.col)
        assertEquals(0, vt.cursor.row)
    }

    @Test
    fun scrollRegionAndEditOpsKeepCursorAccurate() {
        val vt = VirtualTerminal(10, 4)
        vt.write("row0\r\nrow1\r\nrow2\r\nrow3".toByteArray())
        vt.write("\u001b[2;3r\u001b[2;1H\u001bMtop".toByteArray())
        assertEquals("row0", vt.visibleLine(0))
        assertEquals("top", vt.visibleLine(1))
        assertEquals("row1", vt.visibleLine(2))
        assertEquals("row3", vt.visibleLine(3))
        assertEquals(3, vt.cursor.col)
        assertEquals(1, vt.cursor.row)

        vt.write("\u001b[1;2H\u001b[1P".toByteArray())
        assertEquals("rw0", vt.visibleLine(0))
        assertEquals(1, vt.cursor.col)
        assertEquals(0, vt.cursor.row)

        vt.write("\u001b[1@O".toByteArray())
        assertEquals("rOw0", vt.visibleLine(0))
        assertEquals(2, vt.cursor.col)
        assertEquals(0, vt.cursor.row)
    }

    @Test
    fun dcsAndZeroWidthVariationSelectorDoNotDriftCursor() {
        val vt = VirtualTerminal(20, 2)
        vt.write("\u001bP+q544e\u001b\\A\u26A0\uFE0FB".toByteArray(Charsets.UTF_8))
        assertEquals(3, vt.cursor.col)
        assertEquals("A⚠B", vt.visibleLine(0))
    }

    @Test
    fun colonSgrParsesTrueColorCleanly() {
        val vt = VirtualTerminal(10, 2)
        vt.write("\u001b[38:2::10:20:30mZ".toByteArray())
        assertEquals(0xFF0A141E.toInt(), vt.screen()[0][0].fg)
        assertEquals(1, vt.cursor.col)
    }

    @Test
    fun kittyDiacriticsAfterPlaceholderDoNotLeakGarbledMarks() {
        val vt = VirtualTerminal(20, 2)
        // U+10EEEE followed by Cyrillic/Hebrew/Arabic Kitty ROWCOLUMN_DIACRITICS (0x0487, 0x0592, 0x0616)
        val placeholder = String(Character.toChars(0x10EEEE))
        val text = "A$placeholder\u0305\u0487\u0592\u0616B"
        vt.write(text.toByteArray(Charsets.UTF_8))
        assertEquals("AB", vt.visibleLine(0))
        assertEquals(2, vt.cursor.col)
    }
}

