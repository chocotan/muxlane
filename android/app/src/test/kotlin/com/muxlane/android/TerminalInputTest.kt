package com.muxlane.android

import androidx.compose.ui.geometry.Offset
import com.muxlane.android.ui.terminal.ModifierKeyState
import com.muxlane.android.ui.terminal.applyTerminalModifiers
import com.muxlane.android.ui.terminal.consumeOneShotModifier
import com.muxlane.android.ui.terminal.cycleModifierState
import com.muxlane.android.ui.terminal.terminalCellAt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TerminalInputTest {
    @Test
    fun forwardsCommittedTextWithoutMirroringTheRemoteCommandLine() {
        assertEquals("hello", terminalCommittedText("hello"))
        assertEquals("不对😀", terminalCommittedText("不对😀"))
        assertEquals("one\rtwo\rthree", terminalCommittedText("one\r\ntwo\nthree"))
        assertEquals("\u007f", terminalDeleteSequence(1, 0))
        assertEquals("\u007f\u007f\u001b[3~", terminalDeleteSequence(2, 1))
    }

    @Test
    fun forwardsTerminalKeysInsteadOfEditingALocalField() {
        assertEquals("\r", terminalKeySequence(android.view.KeyEvent.KEYCODE_ENTER))
        assertEquals("\r", terminalKeySequence(android.view.KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals("\u007f", terminalKeySequence(android.view.KeyEvent.KEYCODE_DEL))
        assertEquals("\u001b[3~", terminalKeySequence(android.view.KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals("\u001b[D", terminalKeySequence(android.view.KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("\u001b[A", terminalKeySequence(android.view.KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("\u001b", terminalKeySequence(android.view.KeyEvent.KEYCODE_ESCAPE))
        assertEquals("\t", terminalKeySequence(android.view.KeyEvent.KEYCODE_TAB))
        assertNull(terminalKeySequence(android.view.KeyEvent.KEYCODE_A))
    }

    @Test
    fun appliesControlAndAltModifiers() {
        assertEquals("\u0003", applyTerminalModifiers("C", ctrl = true, alt = false))
        assertEquals("\u0000", applyTerminalModifiers(" ", ctrl = true, alt = false))
        assertEquals("\u007f", applyTerminalModifiers("?", ctrl = true, alt = false))
        assertEquals("\u001bx", applyTerminalModifiers("x", ctrl = false, alt = true))
    }

    @Test
    fun stickyModifierStateCyclesAndConsumesOneShotOnly() {
        assertEquals(ModifierKeyState.ONE_SHOT, cycleModifierState(ModifierKeyState.OFF))
        assertEquals(ModifierKeyState.LOCKED, cycleModifierState(ModifierKeyState.ONE_SHOT))
        assertEquals(ModifierKeyState.OFF, cycleModifierState(ModifierKeyState.LOCKED))

        assertEquals(ModifierKeyState.OFF, consumeOneShotModifier(ModifierKeyState.OFF))
        assertEquals(ModifierKeyState.OFF, consumeOneShotModifier(ModifierKeyState.ONE_SHOT))
        assertEquals(ModifierKeyState.LOCKED, consumeOneShotModifier(ModifierKeyState.LOCKED))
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

    @Test
    fun visibleScreenTextExtractsTrimmedViewportLines() {
        val terminal = muxlane.term.VirtualTerminal(20, 4)
        terminal.write("hello world\r\nsecond line".toByteArray())
        assertEquals("hello world\nsecond line", terminal.visibleScreenText())
    }
}
