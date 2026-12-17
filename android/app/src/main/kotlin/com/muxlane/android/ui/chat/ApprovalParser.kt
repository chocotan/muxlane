package com.muxlane.android.ui.chat

import muxlane.chat.ApprovalOption
import muxlane.chat.PendingApproval

internal data class ParsedPromptOption(
    val optionId: String,
    val indexLabel: String?,
    val headline: String,
    val description: String?,
    val isCustom: Boolean,
    val isReject: Boolean,
)

internal data class ParsedPromptPreview(
    val title: String,
    val body: String,
)

internal data class ParsedApprovalPrompt(
    val isQuestion: Boolean,
    val isInputOnly: Boolean,
    val isMultiSelectInput: Boolean,
    val useListLayout: Boolean,
    val badge: String,
    val questionTitle: String,
    val hint: String?,
    val previews: List<ParsedPromptPreview>,
    val options: List<ParsedPromptOption>,
    val embeddedOptions: List<ParsedPromptOption>,
)

private val customSentinelRegex = Regex("^(type something\\.?|other|自定义输入|输入其他.*)$", RegexOption.IGNORE_CASE)
private val leadingIndexRegex = Regex("^(\\d+)[.)、]\\s+(.+)$", setOf(RegexOption.DOT_MATCHES_ALL))
private val headerTagRegex = Regex("^\\[([^\\[\\]\\n]{1,32})]\\s*(.*)$")
private val previewHeaderRegex = Regex("^---\\s*(.+?)\\s*---$")
private val multiSelectHintRegex = Regex("(comma-separated|all that apply|numbers|多选)", RegexOption.IGNORE_CASE)
private val typeYourAnswerRegex = Regex("^type your answer:?$", RegexOption.IGNORE_CASE)

private fun splitHeadlineAndDescription(body: String): Pair<String, String?> {
    for (sep in listOf(" — ", " – ")) {
        val idx = body.indexOf(sep)
        if (idx > 0) {
            val left = body.substring(0, idx).trim()
            val right = body.substring(idx + sep.length).trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                return left to right
            }
        }
    }
    val dashIdx = body.indexOf(" - ")
    if (dashIdx in 1..48) {
        val left = body.substring(0, dashIdx).trim()
        val right = body.substring(dashIdx + 3).trim()
        if (left.isNotEmpty() && right.isNotEmpty()) {
            return left to right
        }
    }
    return body to null
}

internal fun parsePromptOption(
    option: ApprovalOption,
    fallbackIndex: Int,
    showFallbackIndex: Boolean,
): ParsedPromptOption {
    val rawLabel = option.label.replace("\r\n", "\n").trim()
    val idxMatch = leadingIndexRegex.matchEntire(rawLabel)
    val indexLabel = idxMatch?.groupValues?.get(1)
        ?: if (showFallbackIndex) (fallbackIndex + 1).toString() else null
    val body = (idxMatch?.groupValues?.get(2) ?: rawLabel).trim()
    val isCustom = customSentinelRegex.matches(body)
    val kindLower = option.kind.orEmpty().lowercase()
    val idLower = option.optionId.lowercase()
    val isReject = kindLower.startsWith("reject") ||
        "deny" in kindLower ||
        idLower == "deny" ||
        idLower == "reject" ||
        "reject_" in idLower ||
        "deny_" in idLower

    if (isCustom) {
        return ParsedPromptOption(
            optionId = option.optionId,
            indexLabel = indexLabel,
            headline = "自定义输入",
            description = "填写其他回答",
            isCustom = true,
            isReject = false,
        )
    }

    val (headline, description) = splitHeadlineAndDescription(body)
    return ParsedPromptOption(
        optionId = option.optionId,
        indexLabel = indexLabel,
        headline = headline.ifBlank { rawLabel },
        description = description,
        isCustom = false,
        isReject = isReject,
    )
}

internal fun parseApprovalPrompt(approval: PendingApproval): ParsedApprovalPrompt {
    val method = approval.method.lowercase()
    val isInputOnly = method == "input" || method == "editor"
    val isQuestion = method == "select" || isInputOnly

    val normalized = approval.title.replace("\r\n", "\n").trim()
    val blocks = normalized
        .split(Regex("\\n{2,}"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    var badge = if (isQuestion) {
        if (isInputOnly) "等待输入" else "单选提问"
    } else {
        "需要确认"
    }
    val questionLines = ArrayList<String>()
    val previews = ArrayList<ParsedPromptPreview>()
    val embeddedOptions = ArrayList<ParsedPromptOption>()
    val hintLines = ArrayList<String>()

    blocks.forEachIndexed { blockIndex, block ->
        val lines = block.split("\n")
        val firstTrimmed = lines.firstOrNull()?.trim().orEmpty()
        val previewMatch = previewHeaderRegex.matchEntire(firstTrimmed)
        if (previewMatch != null) {
            previews.add(
                ParsedPromptPreview(
                    title = previewMatch.groupValues[1].trim(),
                    body = lines.drop(1).joinToString("\n").trim(),
                ),
            )
            return@forEachIndexed
        }

        if (blockIndex == 0) {
            val tagMatch = headerTagRegex.matchEntire(firstTrimmed)
            if (tagMatch != null && tagMatch.groupValues[1].trim().isNotEmpty()) {
                badge = tagMatch.groupValues[1].trim()
                val restFirst = tagMatch.groupValues[2].trim()
                if (restFirst.isNotEmpty()) questionLines.add(restFirst)
                lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }.forEach { questionLines.add(it) }
            } else {
                lines.map { it.trim() }.filter { it.isNotEmpty() }.forEach { questionLines.add(it) }
            }
            return@forEachIndexed
        }

        val nonEmptyLines = lines.map { it.trim() }.filter { it.isNotEmpty() }
        val allNumbered = nonEmptyLines.isNotEmpty() && nonEmptyLines.all { leadingIndexRegex.matches(it) }
        if (allNumbered && isInputOnly) {
            nonEmptyLines.forEachIndexed { i, line ->
                embeddedOptions.add(
                    parsePromptOption(
                        ApprovalOption(optionId = line, label = line, kind = "select"),
                        i,
                        true,
                    ),
                )
            }
            return@forEachIndexed
        }

        if (isInputOnly && blockIndex == blocks.lastIndex) {
            hintLines.add(nonEmptyLines.joinToString("\n"))
        } else {
            questionLines.add(nonEmptyLines.joinToString("\n"))
        }
    }

    val rawHint = hintLines.joinToString("\n").trim().takeIf { it.isNotEmpty() }
    val isMultiSelectInput = isInputOnly &&
        embeddedOptions.isNotEmpty() &&
        rawHint != null &&
        multiSelectHintRegex.containsMatchIn(rawHint)

    val hint = when {
        isMultiSelectInput -> {
            if (badge == "等待输入") badge = "多选提问"
            "可直接点选上方选项，或输入序号（如 1,3）与自定义内容"
        }
        rawHint != null && typeYourAnswerRegex.matches(rawHint) -> "请输入你的自定义回答"
        else -> rawHint
    }

    val parsedOptions = approval.options.mapIndexed { idx, opt ->
        parsePromptOption(opt, idx, method == "select")
    }
    val useListLayout = method == "select" ||
        parsedOptions.size > 2 ||
        parsedOptions.any { !it.description.isNullOrBlank() || it.headline.length > 18 }

    return ParsedApprovalPrompt(
        isQuestion = isQuestion,
        isInputOnly = isInputOnly,
        isMultiSelectInput = isMultiSelectInput,
        useListLayout = useListLayout,
        badge = badge,
        questionTitle = questionLines.joinToString("\n").trim().ifBlank { normalized.ifBlank { "等待回复" } },
        hint = hint,
        previews = previews,
        options = parsedOptions,
        embeddedOptions = embeddedOptions,
    )
}

internal fun toggleMultiSelectNumber(current: String, indexLabel: String): String {
    val trimmed = current.trim()
    if (trimmed.isEmpty()) return indexLabel
    val tokens = trimmed.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
    if (!tokens.all { tok -> tok.all { it.isDigit() } }) {
        return indexLabel
    }
    val next = if (indexLabel in tokens) {
        tokens.filterNot { it == indexLabel }
    } else {
        tokens + indexLabel
    }
    return next.sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }.joinToString(",")
}
