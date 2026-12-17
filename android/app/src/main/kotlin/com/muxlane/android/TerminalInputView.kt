package com.muxlane.android

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.muxlane.android.ui.terminal.applyTerminalModifiers

/** Keyboard endpoint for the terminal. Only an unfinished IME composition is stored locally. */
internal class TerminalInputView(context: Context) : View(context) {
    var onText: (String) -> Unit = {}
    var onKey: (String) -> Unit = {}
    var onFocused: () -> Unit = {}
    private var connection: TerminalInputConnection? = null
    private var deadAccent = 0
    private val inputMethod get() = context.getSystemService(InputMethodManager::class.java)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = "终端键盘"
        setOnFocusChangeListener { _, focused -> if (focused) onFocused() }
    }

    fun showKeyboard() {
        if (!isEnabled) return
        requestFocus()
        post { if (isFocused && isEnabled) inputMethod.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT) }
    }

    fun hideKeyboard() {
        inputMethod.hideSoftInputFromWindow(windowToken, 0)
    }

    fun resetInput() {
        connection?.active = false
        connection?.clearBuffer()
        connection = null
        deadAccent = 0
        inputMethod.restartInput(this)
    }

    fun sendTerminalKey(sequence: String) {
        if (!isEnabled) return
        val hasComposition = connection?.editable?.isNotEmpty() == true
        if (sequence == "\u001b" || sequence == "\u0003") {
            connection?.clearBuffer()
        } else if ((sequence == "\u007f" || sequence == "\u001b[3~") && hasComposition) {
            connection?.deleteSurroundingTextInCodePoints(if (sequence == "\u007f") 1 else 0, if (sequence == "\u007f") 0 else 1)
            return
        } else {
            connection?.flushComposition()
        }
        if (sequence.firstOrNull()?.isISOControl() == false) onText(sequence) else onKey(sequence)
        // Only reset a pending candidate, so ordinary Enter/arrows cannot drop queued key events.
        if (hasComposition) resetInput()
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!isEnabled) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        connection?.active = false
        return TerminalInputConnection().also { connection = it }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return false
        val sequence = terminalKeySequence(keyCode)
        if (sequence != null) {
            sendTerminalKey(sequence)
            return true
        }
        // Get the printable character before Ctrl/Alt conversion, retaining Shift and the keymap.
        val plainUnicode = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        val layoutUnicode = event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_MASK.inv())
        val altGr = event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 && layoutUnicode != 0 && layoutUnicode != plainUnicode
        val unicode = if (altGr) layoutUnicode else plainUnicode
        if (unicode == 0) return super.onKeyDown(keyCode, event)
        if (unicode and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadAccent = unicode and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        val combined = if (deadAccent == 0) 0 else KeyCharacterMap.getDeadChar(deadAccent, unicode)
        val text = if (deadAccent != 0 && combined == 0) {
            String(Character.toChars(deadAccent)) + String(Character.toChars(unicode))
        } else {
            String(Character.toChars(if (combined != 0) combined else unicode))
        }
        deadAccent = 0
        val modified = applyTerminalModifiers(text, event.isCtrlPressed && !altGr, event.isAltPressed && !altGr)
        if (modified == "\u0003" || modified == "\u001b") {
            sendTerminalKey(modified)
        } else {
            connection?.flushComposition()
            onText(modified)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        terminalKeySequence(keyCode) != null || event.unicodeChar != 0 || super.onKeyUp(keyCode, event)

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        val text = event.characters ?: return super.onKeyMultiple(keyCode, repeatCount, event)
        if (!isEnabled) return false
        connection?.flushComposition()
        onText(terminalCommittedText(text))
        return true
    }

    private inner class TerminalInputConnection : BaseInputConnection(this@TerminalInputView, true) {
        var active = true
        private val buffer = SpannableStringBuilder().also { Selection.setSelection(it, 0) }
        private val acceptsInput get() = active && isEnabled

        override fun getEditable(): Editable = buffer

        fun clearBuffer() {
            removeComposingSpans(buffer)
            buffer.clear()
            Selection.setSelection(buffer, 0)
            updateSelection()
        }

        private fun updateSelection() {
            if (acceptsInput) inputMethod.updateSelection(
                this@TerminalInputView, Selection.getSelectionStart(buffer), Selection.getSelectionEnd(buffer),
                getComposingSpanStart(buffer), getComposingSpanEnd(buffer),
            )
        }

        fun flushComposition() {
            if (!acceptsInput) return
            val text = buffer.toString()
            clearBuffer()
            if (text.isNotEmpty()) onText(terminalCommittedText(text))
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!acceptsInput) return false
            val result = super.setComposingText(text, newCursorPosition)
            updateSelection()
            return result
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!acceptsInput) return false
            super.commitText(text, newCursorPosition)
            flushComposition()
            return true
        }

        override fun finishComposingText(): Boolean {
            if (!acceptsInput) return false
            super.finishComposingText()
            flushComposition()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (!acceptsInput || beforeLength < 0 || afterLength < 0) return false
            if (buffer.isNotEmpty()) return deleteComposition(beforeLength, afterLength, codePoints = false)
            terminalDeleteSequence(beforeLength, afterLength).takeIf { it.isNotEmpty() }?.let(onKey)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (!acceptsInput || beforeLength < 0 || afterLength < 0) return false
            if (buffer.isNotEmpty()) return deleteComposition(beforeLength, afterLength, codePoints = true)
            return deleteSurroundingText(beforeLength, afterLength)
        }

        private fun deleteComposition(before: Int, after: Int, codePoints: Boolean): Boolean {
            val a = Selection.getSelectionStart(buffer).coerceIn(0, buffer.length)
            val b = Selection.getSelectionEnd(buffer).coerceIn(0, buffer.length)
            val start = minOf(a, b)
            val end = maxOf(a, b)
            val text = buffer.toString()
            var from = if (codePoints) text.offsetByCodePoints(start, -minOf(before, text.codePointCount(0, start)))
                else (start - before).coerceAtLeast(0)
            var to = if (codePoints) text.offsetByCodePoints(end, minOf(after, text.codePointCount(end, text.length)))
                else (end + after.toLong()).coerceAtMost(text.length.toLong()).toInt()
            if (from > 0 && from < text.length && text[from].isLowSurrogate() && text[from - 1].isHighSurrogate()) from--
            if (to > 0 && to < text.length && text[to - 1].isHighSurrogate() && text[to].isLowSurrogate()) to++
            buffer.delete(end, to)
            buffer.delete(from, start)
            Selection.setSelection(buffer, from, from + end - start)
            updateSelection()
            return true
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            if (!acceptsInput) return false
            sendTerminalKey("\r")
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (!acceptsInput) return false
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
                KeyEvent.ACTION_MULTIPLE -> onKeyMultiple(event.keyCode, event.repeatCount, event)
                else -> false
            }
        }

        override fun closeConnection() {
            active = false
            clearBuffer()
            super.closeConnection()
        }
    }
}

internal fun terminalCommittedText(text: String): String = text.replace("\r\n", "\n").replace('\n', '\r')

internal fun terminalDeleteSequence(beforeLength: Int, afterLength: Int): String =
    "\u007f".repeat(beforeLength) + "\u001b[3~".repeat(afterLength)

internal fun terminalKeySequence(keyCode: Int): String? = when (keyCode) {
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
    KeyEvent.KEYCODE_DEL -> "\u007f"
    KeyEvent.KEYCODE_FORWARD_DEL -> "\u001b[3~"
    KeyEvent.KEYCODE_ESCAPE -> "\u001b"
    KeyEvent.KEYCODE_TAB -> "\t"
    KeyEvent.KEYCODE_DPAD_UP -> "\u001b[A"
    KeyEvent.KEYCODE_DPAD_DOWN -> "\u001b[B"
    KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001b[C"
    KeyEvent.KEYCODE_DPAD_LEFT -> "\u001b[D"
    KeyEvent.KEYCODE_MOVE_HOME -> "\u001b[H"
    KeyEvent.KEYCODE_MOVE_END -> "\u001b[F"
    KeyEvent.KEYCODE_PAGE_UP -> "\u001b[5~"
    KeyEvent.KEYCODE_PAGE_DOWN -> "\u001b[6~"
    KeyEvent.KEYCODE_INSERT -> "\u001b[2~"
    else -> null
}
