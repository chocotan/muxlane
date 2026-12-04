package com.muxlane.android

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TerminalInputTest {
    @Test
    fun convertsImeEditsToTerminalInput() {
        assertEquals("hello", terminalInputDelta("", "hello"))
        assertEquals("\u007f", terminalInputDelta("hello", "hell"))
        assertEquals("\r", terminalInputDelta("hello", "hello\n"))
        assertNull(terminalInputDelta("same", "same"))
    }

    @Test
    fun appliesControlAndAltModifiers() {
        assertEquals("\u0003", applyTerminalModifiers("C", ctrl = true, alt = false))
        assertEquals("\u001bx", applyTerminalModifiers("x", ctrl = false, alt = true))
    }

    @Test
    fun targetsTheTouchedCliBodyWhenTheTextCursorIsInTheFooter() {
        val terminal = muxlane.term.VirtualTerminal(40, 12)
        terminal.write("\u001b[12;8Hinput> ".toByteArray())
        val (col, row) = terminalCellAt(Offset(75f, 95f), 10f, 20f, terminal.cols, terminal.rows)

        assertEquals(11, terminal.cursor.row)
        assertEquals(7 to 4, col to row)
        assertEquals(listOf(0x1B, 0x5B, 0x4D, 0x60, 0x28, 0x25), tmuxWheelReport(true, col, row).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x1B, 0x5B, 0x4D, 0x61, 0x28, 0x25), tmuxWheelReport(false, col, row).map { it.toInt() and 0xFF })
    }

    @Test
    fun mapsTouchesUsingScaledCellsAndClampsToTheTerminal() {
        assertEquals(3 to 2, terminalCellAt(Offset(75f, 95f), 20f, 40f, 40, 12))
        assertEquals(0 to 0, terminalCellAt(Offset(-5f, -10f), 10f, 20f, 40, 12))
        assertEquals(39 to 11, terminalCellAt(Offset(400f, 240f), 10f, 20f, 40, 12))
    }

    @Test
    fun encodesTmuxWheelReports() {
        assertEquals(listOf(0x1B, 0x5B, 0x4D, 0x60, 0x28, 0x29), tmuxWheelReport(true, 7, 8).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x1B, 0x5B, 0x4D, 0x61, 0x21, 0x21), tmuxWheelReport(false, -1, -1).map { it.toInt() and 0xFF })
    }
}
