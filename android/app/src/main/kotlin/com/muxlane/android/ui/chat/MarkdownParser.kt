package com.muxlane.android.ui.chat

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxColors

internal sealed class MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock()
    data class Paragraph(val text: String) : MarkdownBlock()
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock()
    data class BulletItem(val marker: String, val text: String) : MarkdownBlock()
    data class Quote(val text: String) : MarkdownBlock()
    data object HorizontalRule : MarkdownBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock()
}

private val headingRegex = Regex("""^(#{1,4})\s+(.+)$""")
private val bulletRegex = Regex("""^([-*]|\d+\.)\s+(.+)$""")
private val hrRegex = Regex("""^([-*_])\1{2,}\s*$""")
private val tableSeparatorRegex = Regex("""^\|?(\s*:?-{3,}:?\s*\|)+\s*:?-{3,}:?\s*\|?$""")

private fun splitTableRow(line: String): List<String> {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    return trimmed.split("|").map { it.trim() }
}

internal fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    if (raw.isBlank()) return emptyList()
    val lines = raw.replace("\r\n", "\n").lines()
    val blocks = ArrayList<MarkdownBlock>()
    val para = StringBuilder()

    fun flushPara() {
        val trimmed = para.toString().trimEnd()
        if (trimmed.isNotEmpty()) blocks.add(MarkdownBlock.Paragraph(trimmed))
        para.clear()
    }

    var idx = 0
    while (idx < lines.size) {
        val line = lines[idx]
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```")) {
            flushPara()
            val lang = trimmed.removePrefix("```").trim()
            val code = StringBuilder()
            idx += 1
            while (idx < lines.size && !lines[idx].trimStart().startsWith("```")) {
                if (code.isNotEmpty()) code.append('\n')
                code.append(lines[idx])
                idx += 1
            }
            blocks.add(MarkdownBlock.CodeBlock(lang, code.toString()))
            idx += 1
            continue
        }
        if (trimmed.isEmpty()) {
            flushPara()
            idx += 1
            continue
        }
        if (hrRegex.matches(trimmed)) {
            flushPara()
            blocks.add(MarkdownBlock.HorizontalRule)
            idx += 1
            continue
        }
        // Markdown pipe table: header row followed by separator row
        if (trimmed.contains("|") && idx + 1 < lines.size && tableSeparatorRegex.matches(lines[idx + 1].trim())) {
            flushPara()
            val headers = splitTableRow(trimmed)
            val rows = ArrayList<List<String>>()
            idx += 2
            while (idx < lines.size) {
                val candidate = lines[idx].trim()
                if (candidate.isEmpty() || !candidate.contains("|")) break
                rows.add(splitTableRow(candidate))
                idx += 1
            }
            if (headers.isNotEmpty()) {
                blocks.add(MarkdownBlock.Table(headers, rows))
            }
            continue
        }
        val headingMatch = headingRegex.matchEntire(trimmed)
        if (headingMatch != null) {
            flushPara()
            blocks.add(MarkdownBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
            idx += 1
            continue
        }
        if (trimmed.startsWith("> ")) {
            flushPara()
            val quote = StringBuilder(trimmed.removePrefix("> ").trim())
            while (idx + 1 < lines.size && lines[idx + 1].trimStart().startsWith("> ")) {
                idx += 1
                quote.append('\n').append(lines[idx].trimStart().removePrefix("> ").trim())
            }
            blocks.add(MarkdownBlock.Quote(quote.toString()))
            idx += 1
            continue
        }
        val bulletMatch = bulletRegex.matchEntire(trimmed)
        if (bulletMatch != null) {
            flushPara()
            val marker = if (bulletMatch.groupValues[1] in listOf("-", "*")) "•" else bulletMatch.groupValues[1]
            blocks.add(MarkdownBlock.BulletItem(marker, bulletMatch.groupValues[2]))
            idx += 1
            continue
        }
        if (para.isNotEmpty()) para.append('\n')
        para.append(line)
        idx += 1
    }
    flushPara()
    return blocks
}

private val inlineTokenRegex = Regex("""(`[^`]+`|\[[^\]\n]+\]\(https?://[^)\s]+\)|\*\*[^*]+\*\*|~~[^~]+~~|\*[^*]+\*)""")
private val linkPartsRegex = Regex("""^\[([^\]]+)\]\((https?://[^)\s]+)\)$""")

internal fun inlineMarkdown(text: String, colors: MuxColors): AnnotatedString = buildAnnotatedString {
    var lastIndex = 0
    for (match in inlineTokenRegex.findAll(text)) {
        if (match.range.first > lastIndex) {
            append(text.substring(lastIndex, match.range.first))
        }
        val tok = match.value
        when {
            tok.startsWith("`") && tok.endsWith("`") -> {
                withStyle(SpanStyle(fontFamily = MonoFamily, background = colors.codeBg, color = colors.fg0)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            tok.startsWith("[") && tok.endsWith(")") -> {
                val linkMatch = linkPartsRegex.matchEntire(tok)
                if (linkMatch != null) {
                    val label = linkMatch.groupValues[1]
                    val url = linkMatch.groupValues[2]
                    withLink(
                        LinkAnnotation.Url(
                            url = url,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = colors.cobalt,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ),
                        ),
                    ) {
                        append(label)
                    }
                } else {
                    append(tok)
                }
            }
            tok.startsWith("**") && tok.endsWith("**") -> {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.fg0)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("~~") && tok.endsWith("~~") -> {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.fg2)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("*") && tok.endsWith("*") -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            else -> append(tok)
        }
        lastIndex = match.range.last + 1
    }
    if (lastIndex < text.length) append(text.substring(lastIndex))
}
