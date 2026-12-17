package muxlane.term

data class Cell(
    val ch: String = " ",
    val fg: Int = DEFAULT_FG,
    val bg: Int = DEFAULT_BG,
    val bold: Boolean = false,
    val underline: Boolean = false,
    val inverse: Boolean = false,
    val isContinuation: Boolean = false,
)

data class Cursor(var col: Int = 0, var row: Int = 0)

const val DEFAULT_FG: Int = 0xFF0F1115.toInt()
const val DEFAULT_BG: Int = 0xFFFFFFFF.toInt()

private val ANSI16 = intArrayOf(
    0xFF171A21.toInt(), 0xFFC81E1E.toInt(), 0xFF166534.toInt(), 0xFFA16207.toInt(),
    0xFF1D4ED8.toInt(), 0xFF7E22CE.toInt(), 0xFF0E7490.toInt(), 0xFF4B5563.toInt(),
    0xFF6B7280.toInt(), 0xFFDC2626.toInt(), 0xFF15803D.toInt(), 0xFFB45309.toInt(),
    0xFF2563EB.toInt(), 0xFF9333EA.toInt(), 0xFF0891B2.toInt(), 0xFF111827.toInt(),
)

private data class SavedCursorState(
    val col: Int = 0,
    val row: Int = 0,
    val fg: Int = DEFAULT_FG,
    val bg: Int = DEFAULT_BG,
    val bold: Boolean = false,
    val underline: Boolean = false,
    val inverse: Boolean = false,
    val originMode: Boolean = false,
    val pendingWrap: Boolean = false,
)

private data class ScreenBackup(
    var grid: Array<Array<Cell>>,
    var cursor: Cursor,
    var pendingWrap: Boolean,
    var scrollTop: Int,
    var scrollBottom: Int,
    var originMode: Boolean,
    var savedCursor: SavedCursorState,
)

class VirtualTerminal(
    var cols: Int = 80,
    var rows: Int = 24,
) {
    var cursor = Cursor()
        private set
    var cursorVisible: Boolean = true
        private set
    var inAltScreen: Boolean = false
        private set
    var scrollback = ArrayDeque<List<Cell>>()
        private set

    private var grid = Array(rows) { Array(cols) { Cell() } }
    private var fg = DEFAULT_FG
    private var bg = DEFAULT_BG
    private var bold = false
    private var underline = false
    private var inverse = false
    private var pendingWrap = false
    private var autoWrap = true
    private var originMode = false
    private var scrollTop = 0
    private var scrollBottom = (rows - 1).coerceAtLeast(0)
    private var lastPrintedChar = ' '.code
    private var savedCursor = SavedCursorState()
    private var primaryBackup: ScreenBackup? = null
    private var parser = AnsiParser()
    val maxScrollback: Int = 1000

    fun screen(): Array<Array<Cell>> = Array(rows) { r -> grid[r].copyOf() }

    fun viewport(scrollRows: Int = 0): List<List<Cell>> {
        if (inAltScreen) {
            return grid.map { it.asList() }
        }
        val offset = scrollRows.coerceIn(0, scrollback.size)
        val history = scrollback.toList()
        val all = history + grid.map { it.asList() }
        val end = (all.size - offset).coerceAtLeast(rows)
        val start = (end - rows).coerceAtLeast(0)
        return all.subList(start, end)
    }

    val maxScrollRows: Int
        get() = if (inAltScreen) 0 else scrollback.size

    fun visibleLine(row: Int): String = grid[row].joinToString("") { it.ch }.trimEnd()

    fun visibleScreenText(scrollRows: Int = 0): String =
        viewport(scrollRows)
            .map { row ->
                row.filterNot { it.isContinuation }
                    .joinToString("") { it.ch }
                    .trimEnd()
            }
            .dropLastWhile { it.isEmpty() }
            .joinToString("\n")

    fun resize(newCols: Int, newRows: Int) {
        val safeCols = newCols.coerceAtLeast(1)
        val safeRows = newRows.coerceAtLeast(1)
        grid = resizeGrid(grid, safeCols, safeRows)
        primaryBackup?.let { backup ->
            backup.grid = resizeGrid(backup.grid, safeCols, safeRows)
            backup.cursor = Cursor(
                backup.cursor.col.coerceIn(0, safeCols - 1),
                backup.cursor.row.coerceIn(0, safeRows - 1),
            )
            backup.scrollTop = 0
            backup.scrollBottom = safeRows - 1
            backup.pendingWrap = false
        }
        cols = safeCols
        rows = safeRows
        scrollTop = 0
        scrollBottom = rows - 1
        pendingWrap = false
        cursor.col = cursor.col.coerceIn(0, cols - 1)
        cursor.row = cursor.row.coerceIn(0, rows - 1)
    }

    private fun resizeGrid(src: Array<Array<Cell>>, newCols: Int, newRows: Int): Array<Array<Cell>> {
        val oldRows = src.size
        val oldCols = src.firstOrNull()?.size ?: 0
        return Array(newRows) { r ->
            Array(newCols) { c ->
                if (r < oldRows && c < oldCols) {
                    val cell = src[r][c]
                    if (c == newCols - 1 && c + 1 < oldCols && src[r][c + 1].isContinuation) {
                        Cell()
                    } else {
                        cell
                    }
                } else {
                    Cell()
                }
            }
        }
    }

    fun reset() {
        grid = Array(rows) { Array(cols) { Cell() } }
        cursor = Cursor()
        cursorVisible = true
        inAltScreen = false
        primaryBackup = null
        fg = DEFAULT_FG
        bg = DEFAULT_BG
        bold = false
        underline = false
        inverse = false
        pendingWrap = false
        autoWrap = true
        originMode = false
        scrollTop = 0
        scrollBottom = (rows - 1).coerceAtLeast(0)
        lastPrintedChar = ' '.code
        savedCursor = SavedCursorState()
        parser = AnsiParser()
        scrollback.clear()
    }

    fun write(bytes: ByteArray) {
        parser.feed(bytes) { action ->
            when (action) {
                is Action.Print -> printChar(action.ch)
                is Action.Execute -> execute(action.b)
                is Action.Csi -> csi(action)
                is Action.Osc -> {}
                is Action.Esc -> esc(action.ch)
            }
        }
    }

    private fun blankCell(): Cell = Cell(" ", DEFAULT_FG, bg)

    private fun clearWideAt(row: Int, col: Int) {
        if (row !in 0 until rows || col !in 0 until cols) return
        val line = grid[row]
        if (line[col].isContinuation && col > 0) {
            line[col - 1] = blankCell()
        }
        if (col + 1 < cols && line[col + 1].isContinuation) {
            line[col + 1] = blankCell()
        }
    }

    private fun printChar(ch: Int) {
        if (ch == 0 || isKittyPlaceholder(ch) || isZeroWidth(ch)) return
        val width = if (isWide(ch)) 2 else 1
        val glyph = String(Character.toChars(ch))
        lastPrintedChar = ch

        if (pendingWrap) {
            pendingWrap = false
            if (autoWrap) {
                cursor.col = 0
                lineFeed()
            }
        }

        if (width == 2 && cursor.col == cols - 1) {
            if (!autoWrap || cols < 2) return
            clearWideAt(cursor.row, cursor.col)
            grid[cursor.row][cursor.col] = blankCell()
            cursor.col = 0
            lineFeed()
        }

        val r = cursor.row
        val c = cursor.col
        if (r !in 0 until rows || c !in 0 until cols) return

        clearWideAt(r, c)
        grid[r][c] = Cell(glyph, fg, bg, bold, underline, inverse, isContinuation = false)
        if (width == 2 && c + 1 < cols) {
            clearWideAt(r, c + 1)
            grid[r][c + 1] = Cell(" ", fg, bg, bold, underline, inverse, isContinuation = true)
        }

        val nextCol = c + width
        if (nextCol >= cols) {
            cursor.col = cols - 1
            pendingWrap = autoWrap
        } else {
            cursor.col = nextCol
            pendingWrap = false
        }
    }

    private fun lineFeed() {
        if (cursor.row == scrollBottom) {
            scrollRegionUp(scrollTop, scrollBottom, 1, recordScrollback = !inAltScreen && scrollTop == 0 && scrollBottom == rows - 1)
        } else if (cursor.row < rows - 1) {
            cursor.row += 1
        }
    }

    private fun reverseIndex() {
        if (cursor.row == scrollTop) {
            scrollRegionDown(scrollTop, scrollBottom, 1)
        } else if (cursor.row > 0) {
            cursor.row -= 1
        }
    }

    private fun scrollRegionUp(top: Int, bottom: Int, count: Int, recordScrollback: Boolean) {
        if (top < 0 || bottom >= rows || top > bottom) return
        val regionHeight = bottom - top + 1
        val n = count.coerceIn(1, regionHeight)
        if (recordScrollback && top == 0) {
            for (i in 0 until n) {
                scrollback.addLast(grid[i].toList())
                if (scrollback.size > maxScrollback) scrollback.removeFirst()
            }
        }
        for (r in top..bottom - n) {
            grid[r] = grid[r + n]
        }
        for (r in (bottom - n + 1)..bottom) {
            grid[r] = Array(cols) { blankCell() }
        }
    }

    private fun scrollRegionDown(top: Int, bottom: Int, count: Int) {
        if (top < 0 || bottom >= rows || top > bottom) return
        val regionHeight = bottom - top + 1
        val n = count.coerceIn(1, regionHeight)
        for (r in bottom downTo top + n) {
            grid[r] = grid[r - n]
        }
        for (r in top until top + n) {
            grid[r] = Array(cols) { blankCell() }
        }
    }

    private fun execute(b: Int) {
        when (b) {
            0x08 -> {
                pendingWrap = false
                cursor.col = (cursor.col - 1).coerceAtLeast(0)
            }
            0x09 -> {
                pendingWrap = false
                cursor.col = ((cursor.col / 8 + 1) * 8).coerceAtMost(cols - 1)
            }
            0x0A, 0x0B, 0x0C -> {
                pendingWrap = false
                lineFeed()
            }
            0x0D -> {
                pendingWrap = false
                cursor.col = 0
            }
        }
    }

    private fun esc(ch: Char) {
        when (ch) {
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> {
                pendingWrap = false
                lineFeed()
            }
            'E' -> {
                pendingWrap = false
                cursor.col = 0
                lineFeed()
            }
            'M' -> {
                pendingWrap = false
                reverseIndex()
            }
            'c' -> reset()
        }
    }

    private fun saveCursor() {
        savedCursor = SavedCursorState(
            col = cursor.col,
            row = cursor.row,
            fg = fg,
            bg = bg,
            bold = bold,
            underline = underline,
            inverse = inverse,
            originMode = originMode,
            pendingWrap = pendingWrap,
        )
    }

    private fun restoreCursor() {
        cursor.col = savedCursor.col.coerceIn(0, cols - 1)
        cursor.row = savedCursor.row.coerceIn(0, rows - 1)
        fg = savedCursor.fg
        bg = savedCursor.bg
        bold = savedCursor.bold
        underline = savedCursor.underline
        inverse = savedCursor.inverse
        originMode = savedCursor.originMode
        pendingWrap = savedCursor.pendingWrap
    }

    private fun enterAltScreen(savePrimaryCursor: Boolean, clear: Boolean) {
        if (savePrimaryCursor) saveCursor()
        if (!inAltScreen) {
            primaryBackup = ScreenBackup(
                grid = grid,
                cursor = Cursor(cursor.col, cursor.row),
                pendingWrap = pendingWrap,
                scrollTop = scrollTop,
                scrollBottom = scrollBottom,
                originMode = originMode,
                savedCursor = savedCursor,
            )
            inAltScreen = true
            grid = Array(rows) { Array(cols) { Cell() } }
            scrollTop = 0
            scrollBottom = rows - 1
            originMode = false
            pendingWrap = false
            if (clear) {
                cursor = Cursor(0, 0)
            }
        } else if (clear) {
            grid = Array(rows) { Array(cols) { Cell() } }
            cursor = Cursor(0, 0)
            pendingWrap = false
        }
    }

    private fun leaveAltScreen(restorePrimaryCursor: Boolean) {
        val backup = primaryBackup ?: return
        primaryBackup = null
        inAltScreen = false
        grid = backup.grid
        scrollTop = backup.scrollTop.coerceIn(0, rows - 1)
        scrollBottom = backup.scrollBottom.coerceIn(scrollTop, rows - 1)
        originMode = backup.originMode
        savedCursor = backup.savedCursor
        if (restorePrimaryCursor) {
            restoreCursor()
        } else {
            cursor = Cursor(
                backup.cursor.col.coerceIn(0, cols - 1),
                backup.cursor.row.coerceIn(0, rows - 1),
            )
            pendingWrap = backup.pendingWrap
        }
    }

    private fun csi(action: Action.Csi) {
        if (action.intermediate.isNotEmpty()) return
        if (action.prefix == '?') {
            privateMode(action.params, action.final)
            return
        }
        if (action.prefix != null) return

        val p = action.params
        fun n(i: Int, default: Int = 1) = p.getOrNull(i)?.takeIf { it > 0 } ?: default

        when (action.final) {
            'A' -> {
                pendingWrap = false
                val top = if (cursor.row >= scrollTop) scrollTop else 0
                cursor.row = (cursor.row - n(0)).coerceAtLeast(top)
            }
            'B' -> {
                pendingWrap = false
                val bottom = if (cursor.row <= scrollBottom) scrollBottom else rows - 1
                cursor.row = (cursor.row + n(0)).coerceAtMost(bottom)
            }
            'C' -> {
                pendingWrap = false
                cursor.col = (cursor.col + n(0)).coerceAtMost(cols - 1)
            }
            'D' -> {
                pendingWrap = false
                cursor.col = (cursor.col - n(0)).coerceAtLeast(0)
            }
            'E' -> {
                pendingWrap = false
                val bottom = if (cursor.row <= scrollBottom) scrollBottom else rows - 1
                cursor.row = (cursor.row + n(0)).coerceAtMost(bottom)
                cursor.col = 0
            }
            'F' -> {
                pendingWrap = false
                val top = if (cursor.row >= scrollTop) scrollTop else 0
                cursor.row = (cursor.row - n(0)).coerceAtLeast(top)
                cursor.col = 0
            }
            'G', '`' -> {
                pendingWrap = false
                cursor.col = (n(0) - 1).coerceIn(0, cols - 1)
            }
            'd' -> {
                pendingWrap = false
                val base = if (originMode) scrollTop else 0
                val maxR = if (originMode) scrollBottom else rows - 1
                cursor.row = (base + n(0) - 1).coerceIn(base, maxR)
            }
            'H', 'f' -> {
                pendingWrap = false
                val base = if (originMode) scrollTop else 0
                val maxR = if (originMode) scrollBottom else rows - 1
                cursor.row = (base + n(0) - 1).coerceIn(base, maxR)
                cursor.col = (n(1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> {
                pendingWrap = false
                eraseDisplay(p.getOrNull(0) ?: 0)
            }
            'K' -> {
                pendingWrap = false
                eraseLine(p.getOrNull(0) ?: 0)
            }
            'L' -> {
                pendingWrap = false
                if (cursor.row in scrollTop..scrollBottom) {
                    scrollRegionDown(cursor.row, scrollBottom, n(0))
                }
            }
            'M' -> {
                pendingWrap = false
                if (cursor.row in scrollTop..scrollBottom) {
                    scrollRegionUp(cursor.row, scrollBottom, n(0), recordScrollback = false)
                }
            }
            '@' -> {
                pendingWrap = false
                insertChars(n(0))
            }
            'P' -> {
                pendingWrap = false
                deleteChars(n(0))
            }
            'X' -> {
                pendingWrap = false
                eraseChars(n(0))
            }
            'S' -> {
                pendingWrap = false
                scrollRegionUp(
                    scrollTop,
                    scrollBottom,
                    n(0),
                    recordScrollback = !inAltScreen && scrollTop == 0 && scrollBottom == rows - 1,
                )
            }
            'T' -> {
                pendingWrap = false
                scrollRegionDown(scrollTop, scrollBottom, n(0))
            }
            'b' -> {
                val count = n(0).coerceAtMost(cols * rows)
                repeat(count) { printChar(lastPrintedChar) }
            }
            'r' -> {
                pendingWrap = false
                val top = (n(0, 1) - 1).coerceIn(0, rows - 1)
                val bottom = (n(1, rows) - 1).coerceIn(0, rows - 1)
                if (top < bottom) {
                    scrollTop = top
                    scrollBottom = bottom
                } else {
                    scrollTop = 0
                    scrollBottom = rows - 1
                }
                cursor.row = if (originMode) scrollTop else 0
                cursor.col = 0
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'm' -> sgr(action.rawParams)
        }
    }

    private fun privateMode(params: List<Int>, final: Char) {
        val enable = when (final) {
            'h' -> true
            'l' -> false
            else -> return
        }
        for (mode in params) {
            when (mode) {
                6 -> {
                    originMode = enable
                    pendingWrap = false
                    cursor.row = if (originMode) scrollTop else 0
                    cursor.col = 0
                }
                7 -> {
                    autoWrap = enable
                    if (!enable) pendingWrap = false
                }
                25 -> cursorVisible = enable
                47 -> if (enable) enterAltScreen(savePrimaryCursor = false, clear = false) else leaveAltScreen(restorePrimaryCursor = false)
                1047 -> if (enable) enterAltScreen(savePrimaryCursor = false, clear = true) else leaveAltScreen(restorePrimaryCursor = false)
                1048 -> if (enable) saveCursor() else restoreCursor()
                1049 -> if (enable) enterAltScreen(savePrimaryCursor = true, clear = true) else leaveAltScreen(restorePrimaryCursor = true)
            }
        }
    }

    private fun insertChars(count: Int) {
        val row = grid[cursor.row]
        val start = cursor.col.coerceIn(0, cols - 1)
        val n = count.coerceIn(1, cols - start)
        clearWideAt(cursor.row, start)
        for (c in cols - 1 downTo start + n) {
            row[c] = row[c - n]
        }
        for (c in start until start + n) {
            row[c] = blankCell()
        }
        if (cols > 0 && row[cols - 1].isContinuation) {
            // Continuation cell at end of line stays valid only if preceded by its lead cell
        }
        if (start + n < cols && row[start + n].isContinuation) {
            row[start + n] = blankCell()
        }
    }

    private fun deleteChars(count: Int) {
        val row = grid[cursor.row]
        val start = cursor.col.coerceIn(0, cols - 1)
        val n = count.coerceIn(1, cols - start)
        clearWideAt(cursor.row, start)
        if (start + n < cols && row[start + n].isContinuation) {
            row[start + n] = blankCell()
        }
        for (c in start until cols - n) {
            row[c] = row[c + n]
        }
        for (c in (cols - n) until cols) {
            row[c] = blankCell()
        }
    }

    private fun eraseChars(count: Int) {
        val row = grid[cursor.row]
        val start = cursor.col.coerceIn(0, cols - 1)
        val end = (start + count.coerceAtLeast(1)).coerceAtMost(cols)
        clearWideAt(cursor.row, start)
        if (end < cols && row[end].isContinuation) {
            row[end] = blankCell()
        }
        for (c in start until end) {
            row[c] = blankCell()
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            2 -> {
                grid = Array(rows) { Array(cols) { blankCell() } }
            }
            3 -> {
                scrollback.clear()
            }
            0 -> {
                eraseLine(0)
                for (r in cursor.row + 1 until rows) grid[r] = Array(cols) { blankCell() }
            }
            1 -> {
                for (r in 0 until cursor.row) grid[r] = Array(cols) { blankCell() }
                eraseLine(1)
            }
        }
    }

    private fun eraseLine(mode: Int) {
        val row = grid[cursor.row]
        val range = when (mode) {
            1 -> {
                clearWideAt(cursor.row, cursor.col)
                0..cursor.col
            }
            2 -> 0 until cols
            else -> {
                clearWideAt(cursor.row, cursor.col)
                cursor.col until cols
            }
        }
        for (c in range) row[c] = blankCell()
    }

    private fun sgr(rawParams: String) {
        if (rawParams.isEmpty()) {
            resetAttrs()
            return
        }
        val tokens = rawParams.split(';')
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            if (token.contains(':')) {
                applyColonSgr(token)
                i += 1
                continue
            }
            val p = token.toIntOrNull() ?: 0
            when (p) {
                0 -> resetAttrs()
                1 -> bold = true
                4 -> underline = true
                7 -> inverse = true
                22 -> bold = false
                24 -> underline = false
                27 -> inverse = false
                in 30..37 -> fg = ANSI16[p - 30]
                39 -> fg = DEFAULT_FG
                in 40..47 -> bg = ANSI16[p - 40]
                49 -> bg = DEFAULT_BG
                in 90..97 -> fg = ANSI16[p - 90 + 8]
                in 100..107 -> bg = ANSI16[p - 100 + 8]
                38, 48 -> {
                    val targetFg = p == 38
                    val mode = tokens.getOrNull(i + 1)?.toIntOrNull()
                    if (mode == 5) {
                        val idx = tokens.getOrNull(i + 2)?.toIntOrNull() ?: 0
                        val color = indexedColor(idx)
                        if (targetFg) fg = color else bg = color
                        i += 2
                    } else if (mode == 2) {
                        val r = tokens.getOrNull(i + 2)?.toIntOrNull() ?: 0
                        val g = tokens.getOrNull(i + 3)?.toIntOrNull() ?: 0
                        val b = tokens.getOrNull(i + 4)?.toIntOrNull() ?: 0
                        val color = rgb(r, g, b)
                        if (targetFg) fg = color else bg = color
                        i += 4
                    }
                }
                58 -> {
                    val mode = tokens.getOrNull(i + 1)?.toIntOrNull()
                    if (mode == 5) i += 2 else if (mode == 2) i += 4
                }
            }
            i += 1
        }
    }

    private fun applyColonSgr(token: String) {
        val parts = token.split(':')
        val code = parts.firstOrNull()?.toIntOrNull() ?: return
        when (code) {
            4 -> underline = (parts.getOrNull(1)?.toIntOrNull() ?: 1) != 0
            38, 48 -> {
                val targetFg = code == 38
                val mode = parts.getOrNull(1)?.toIntOrNull()
                if (mode == 5) {
                    val idx = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    val color = indexedColor(idx)
                    if (targetFg) fg = color else bg = color
                } else if (mode == 2) {
                    // ISO 8613-6: 38:2:colorspace:r:g:b (6 parts) or shorthand 38:2:r:g:b (5 parts)
                    val offset = if (parts.size >= 6) 3 else 2
                    val r = parts.getOrNull(offset)?.toIntOrNull() ?: 0
                    val g = parts.getOrNull(offset + 1)?.toIntOrNull() ?: 0
                    val b = parts.getOrNull(offset + 2)?.toIntOrNull() ?: 0
                    val color = rgb(r, g, b)
                    if (targetFg) fg = color else bg = color
                }
            }
        }
    }

    private fun resetAttrs() {
        fg = DEFAULT_FG
        bg = DEFAULT_BG
        bold = false
        underline = false
        inverse = false
    }
}

private fun rgb(r: Int, g: Int, b: Int): Int =
    (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

private fun indexedColor(index: Int): Int {
    if (index in 0..15) return ANSI16[index]
    if (index in 16..231) {
        val n = index - 16
        fun level(v: Int) = if (v == 0) 0 else 55 + v * 40
        return rgb(level(n / 36), level((n / 6) % 6), level(n % 6))
    }
    if (index in 232..255) {
        val v = 8 + (index - 232) * 10
        return rgb(v, v, v)
    }
    return DEFAULT_FG
}

private fun isKittyPlaceholder(code: Int): Boolean =
    code == 0x10EEEE || code in 0xEE00..0xEEFF

private fun isZeroWidth(code: Int): Boolean {
    val type = Character.getType(code)
    if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt()) {
        return true
    }
    return code in 0x0300..0x036F ||
        code in 0x1AB0..0x1AFF ||
        code in 0x1DC0..0x1DFF ||
        code in 0x200B..0x200F ||
        code in 0x202A..0x202E ||
        code in 0x2060..0x206F ||
        code in 0x20D0..0x20FF ||
        code in 0xFE00..0xFE0F ||
        code in 0xFE20..0xFE2F ||
        code == 0xFEFF ||
        code in 0xE0100..0xE01EF
}

private fun isWide(code: Int): Boolean {
    return code in 0x1100..0x115F ||
        code in 0x231A..0x231B ||
        code in 0x23E9..0x23F3 ||
        code in 0x23F8..0x23FA ||
        code in 0x25FD..0x25FE ||
        code in 0x2614..0x2615 ||
        code in 0x2648..0x2653 ||
        code == 0x267F ||
        code == 0x2693 ||
        code == 0x26A1 ||
        code in 0x26AA..0x26AB ||
        code in 0x26BD..0x26BE ||
        code in 0x26C4..0x26C5 ||
        code == 0x26CE ||
        code == 0x26D4 ||
        code == 0x26EA ||
        code in 0x26F2..0x26F3 ||
        code == 0x26F5 ||
        code == 0x26FA ||
        code == 0x26FD ||
        code == 0x2705 ||
        code in 0x270A..0x270B ||
        code == 0x2728 ||
        code == 0x274C ||
        code == 0x274E ||
        code in 0x2753..0x2755 ||
        code == 0x2757 ||
        code in 0x2795..0x2797 ||
        code == 0x27B0 ||
        code == 0x27BF ||
        code in 0x2B1B..0x2B1C ||
        code == 0x2B50 ||
        code == 0x2B55 ||
        code in 0x2E80..0xA4CF ||
        code in 0xAC00..0xD7A3 ||
        code in 0xF900..0xFAFF ||
        code in 0xFE10..0xFE19 ||
        code in 0xFE30..0xFE6F ||
        code in 0xFF00..0xFF60 ||
        code in 0xFFE0..0xFFE6 ||
        code in 0x1F300..0x1FAFF ||
        code in 0x20000..0x3FFFD
}

private sealed class Action {
    data class Print(val ch: Int) : Action()
    data class Execute(val b: Int) : Action()
    data class Csi(
        val params: List<Int>,
        val rawParams: String,
        val final: Char,
        val prefix: Char? = null,
        val intermediate: String = "",
    ) : Action()
    data class Osc(val payload: String) : Action()
    data class Esc(val ch: Char) : Action()
}

private class AnsiParser {
    private enum class State { GROUND, ESC, CSI, OSC, OSC_ESC, ST_STRING, ST_STRING_ESC, CHARSET }

    private var state = State.GROUND
    private var csiPrefix: Char? = null
    private val csiParams = StringBuilder()
    private val csiIntermediates = StringBuilder()
    private val osc = StringBuilder()
    private val utf8 = ByteArray(4)
    private var utf8Need = 0
    private var utf8Got = 0

    private fun resetUtf8() {
        utf8Need = 0
        utf8Got = 0
    }

    fun feed(bytes: ByteArray, emit: (Action) -> Unit) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v == 0x18 || v == 0x1A) {
                resetUtf8()
                state = State.GROUND
                continue
            }
            when (state) {
                State.GROUND -> when {
                    v == 0x1B -> {
                        resetUtf8()
                        state = State.ESC
                    }
                    v < 0x20 -> {
                        resetUtf8()
                        emit(Action.Execute(v))
                    }
                    v == 0x7F -> resetUtf8()
                    v < 0x80 -> {
                        resetUtf8()
                        emit(Action.Print(v))
                    }
                    else -> utf8Byte(v, emit)
                }
                State.ESC -> when (v.toChar()) {
                    '[' -> {
                        csiPrefix = null
                        csiParams.clear()
                        csiIntermediates.clear()
                        state = State.CSI
                    }
                    ']' -> {
                        osc.clear()
                        state = State.OSC
                    }
                    'P', 'X', '^', '_' -> state = State.ST_STRING
                    '(', ')', '*', '+' -> state = State.CHARSET
                    else -> {
                        if (v < 0x20) {
                            emit(Action.Execute(v))
                        } else {
                            emit(Action.Esc(v.toChar()))
                            state = State.GROUND
                        }
                    }
                }
                State.CHARSET -> state = State.GROUND
                State.ST_STRING -> when (v) {
                    0x1B -> state = State.ST_STRING_ESC
                    0x9C -> state = State.GROUND
                }
                State.ST_STRING_ESC -> state = if (v == 0x5C) State.GROUND else State.ST_STRING
                State.CSI -> when {
                    v == 0x1B -> state = State.ESC
                    v < 0x20 -> emit(Action.Execute(v))
                    v in 0x40..0x7E -> {
                        val raw = csiParams.toString()
                        emit(
                            Action.Csi(
                                params = parseParams(raw),
                                rawParams = raw,
                                final = v.toChar(),
                                prefix = csiPrefix,
                                intermediate = csiIntermediates.toString(),
                            ),
                        )
                        state = State.GROUND
                    }
                    v in 0x3C..0x3F && csiParams.isEmpty() && csiIntermediates.isEmpty() && csiPrefix == null -> {
                        csiPrefix = v.toChar()
                    }
                    v in 0x20..0x2F -> csiIntermediates.append(v.toChar())
                    v in 0x30..0x3B -> csiParams.append(v.toChar())
                    else -> {}
                }
                State.OSC -> when (v) {
                    0x07, 0x9C -> {
                        emit(Action.Osc(osc.toString()))
                        state = State.GROUND
                    }
                    0x1B -> state = State.OSC_ESC
                    else -> osc.append(v.toChar())
                }
                State.OSC_ESC -> {
                    if (v == 0x5C) {
                        emit(Action.Osc(osc.toString()))
                        state = State.GROUND
                    } else if (v == '['.code) {
                        csiPrefix = null
                        csiParams.clear()
                        csiIntermediates.clear()
                        state = State.CSI
                    } else {
                        state = State.GROUND
                    }
                }
            }
        }
    }

    private fun utf8Byte(v: Int, emit: (Action) -> Unit) {
        if (utf8Need > 0 && (v and 0xC0) != 0x80) {
            resetUtf8()
        }
        if (utf8Need == 0) {
            utf8Need = when {
                v and 0xE0 == 0xC0 -> 2
                v and 0xF0 == 0xE0 -> 3
                v and 0xF8 == 0xF0 -> 4
                else -> {
                    emit(Action.Print('?'.code))
                    return
                }
            }
            utf8Got = 0
        }
        utf8[utf8Got++] = v.toByte()
        if (utf8Got == utf8Need) {
            val text = String(utf8, 0, utf8Got, Charsets.UTF_8)
            if (text.isNotEmpty()) emit(Action.Print(text.codePointAt(0)))
            resetUtf8()
        }
    }
}

private fun parseParams(raw: String): List<Int> {
    if (raw.isEmpty()) return emptyList()
    return raw.split(';').map { part ->
        val lead = part.substringBefore(':')
        lead.toIntOrNull() ?: 0
    }
}
