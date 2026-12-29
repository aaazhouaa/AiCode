package com.aicode.feature.agent.data.provider

/**
 * 兜底识别上游误写进正文通道的 `<thinking>` / `<think>` 文本标签。
 *
 * 正常渠道的思考走 `reasoning_content` 等独立字段，由各适配器经 `ReasoningDelta` 上抛；
 * 但中转网关、或历史被这类文本标签污染后的模型模仿，会把思考连同标签直接写进 `content`。
 * 判定规则（避免误伤正文里正常讨论标签的说明文字）：
 * - 围栏代码块与行内代码里的字面量不算标签，模型讲解这段代码时不会触发；
 * - 开标签到配对闭标签之间的文本归入思考；闭标签容忍 `>` 前的空白（`</think >`）；
 * - 正文里没有配对开标签的孤立闭标签直接丢弃；
 * - 单层配对：思考段内不再认开标签（按普通文本处理），第一个闭标签即结束；
 * - 整条流结束仍未闭合时，标签之后的文本全部归入思考。
 */
internal sealed interface InlineThinkingPart {
    data class Reasoning(val text: String) : InlineThinkingPart
    data class Content(val text: String) : InlineThinkingPart
}

/** 整段文本按思考标签拆分的结果：标签内为思考，标签外为正文。 */
internal data class InlineThinkingSplit(val reasoning: String, val content: String)

private val OPEN_TAGS = listOf("<thinking>", "<think>")
private val CLOSE_TAGS = listOf("</thinking>", "</think>")

/** 闭标签 `>` 前允许的空白上限：超过就不再当作未完成的标签，避免长串空白一直扣住正文。 */
private const val MAX_CLOSE_TAG_SPACE = 8

/**
 * 整段文本版本（非流式响应、回传历史清洗）：全文没有任何思考标签时返回 null，调用方原样保留。
 */
internal fun splitInlineThinking(text: String): InlineThinkingSplit? {
    if (text.isEmpty()) return null
    val filter = InlineThinkingFilter()
    val parts = filter.feed(text) + filter.finish()
    if (!filter.sawTag) return null
    val reasoning = StringBuilder()
    val content = StringBuilder()
    for (part in parts) {
        when (part) {
            is InlineThinkingPart.Reasoning -> reasoning.append(part.text)
            is InlineThinkingPart.Content -> content.append(part.text)
        }
    }
    return InlineThinkingSplit(reasoning.toString(), content.toString())
}

/**
 * 流式版本：按增量喂入正文，吐出应归入思考或正文的片段；流结束时必须调用 [finish] 收尾。
 * 状态跨 chunk 保持：标签被切在相邻 chunk 里也能正确识别，正文之后再次出现的标签同样会
 * 重新进入思考段。
 */
internal class InlineThinkingFilter {
    private val pending = StringBuilder()
    private var thinking = false
    private var contentStarted = false
    /** 是否命中过思考标签；整段文本版本据此判断要不要拆分。 */
    var sawTag = false
        private set
    /** 处于 ``` 围栏代码块内：块里的标签字面量只是文本。 */
    private var inFence = false
    /** 处于行内代码 `` ` `` 内：反引号里的标签字面量只是文本。 */
    private var inInlineCode = false
    /** 行首尚未出现非空白字符，且连续反引号数（用于识别围栏行）。 */
    private var lineStart = true
    private var fencePrefix = 0
    private var lastWasBacktick = false
    /** 刚结束思考段：紧随闭标签的空白（模型常留空行）裁掉。 */
    private var trimLeading = false

    fun feed(text: String): List<InlineThinkingPart> {
        if (text.isEmpty()) return emptyList()
        pending.append(text)
        val out = ArrayList<InlineThinkingPart>(2)
        val segment = StringBuilder()
        var i = 0
        while (i < pending.length) {
            val c = pending[i]
            // 正文里的围栏代码块与行内代码：里面的标签字面量只是文本，不参与识别
            val inCode = !thinking && (inFence || inInlineCode)
            if (c == '<' && !inCode) {
                val closeLen = closeTagLenAt(pending, i)
                if (closeLen > 0) {
                    if (thinking) {
                        emitReasoning(out, segment)
                        thinking = false
                        trimLeading = true
                    } else {
                        emitContent(out, segment)
                    }
                    segment.setLength(0)
                    sawTag = true
                    i += closeLen
                    continue
                }
                val canOpen = !thinking
                val openLen = if (canOpen) openTagLenAt(pending, i) else -1
                if (openLen > 0) {
                    emitContent(out, segment)
                    segment.setLength(0)
                    sawTag = true
                    thinking = true
                    i += openLen
                    continue
                }
                // 尾部可能是被 chunk 截断的标签：先扣住，等后续字符再判定
                if (couldBeCloseTagPrefix(pending, i) || (canOpen && couldBeOpenTagPrefix(pending, i))) break
            }
            segment.append(c)
            updateLineState(c)
            i++
        }
        pending.delete(0, i)
        if (thinking) emitReasoning(out, segment) else emitContent(out, segment)
        return out
    }

    fun finish(): List<InlineThinkingPart> {
        // 循环只在遇到半截标签时提前退出，此时 pending 里只剩没有语义的标签残片，直接丢掉。
        pending.setLength(0)
        return emptyList()
    }

    private fun emitReasoning(out: MutableList<InlineThinkingPart>, text: CharSequence) {
        if (text.isNotEmpty()) out.add(InlineThinkingPart.Reasoning(text.toString()))
    }

    private fun emitContent(out: MutableList<InlineThinkingPart>, text: CharSequence) {
        if (text.isEmpty()) return
        if (contentStarted && !trimLeading) {
            out.add(InlineThinkingPart.Content(text.toString()))
            return
        }
        val start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return
        contentStarted = true
        trimLeading = false
        out.add(InlineThinkingPart.Content(text.substring(start)))
    }

    private fun updateLineState(c: Char) {
        when {
            c == '\n' -> {
                lineStart = true
                fencePrefix = 0
                inInlineCode = false
                lastWasBacktick = false
            }
            c.isWhitespace() -> {
                lastWasBacktick = false
            }
            c == '`' && lineStart -> {
                fencePrefix++
                if (fencePrefix == 3) {
                    inFence = !inFence
                    inInlineCode = false
                    lineStart = false
                }
            }
            c == '`' -> {
                if (!inFence && !lastWasBacktick) inInlineCode = !inInlineCode
                lastWasBacktick = true
            }
            else -> {
                if (fencePrefix in 1..2) inInlineCode = true
                fencePrefix = 0
                lineStart = false
                lastWasBacktick = false
            }
        }
    }
}

private fun openTagLenAt(text: CharSequence, offset: Int): Int {
    for (tag in OPEN_TAGS) {
        if (offset + tag.length <= text.length && tag.regionMatches(0, text, offset, tag.length, ignoreCase = true)) {
            return tag.length
        }
    }
    return -1
}

/** 闭标签容忍 `>` 前的空白（上游偶尔写成 `</think >`）。 */
private fun closeTagLenAt(text: CharSequence, offset: Int): Int {
    if (offset + 2 >= text.length || text[offset] != '<' || text[offset + 1] != '/') return -1
    var i = offset + 2
    val nameStart = i
    while (i < text.length && text[i].isLetter()) i++
    val name = text.substring(nameStart, i).lowercase()
    if (name != "think" && name != "thinking") return -1
    while (i < text.length && text[i].isWhitespace()) i++
    if (i >= text.length || text[i] != '>') return -1
    return i - offset + 1
}

private fun couldBeOpenTagPrefix(text: CharSequence, offset: Int): Boolean {
    val len = text.length - offset
    return OPEN_TAGS.any { tag -> len < tag.length && tag.regionMatches(0, text, offset, len, ignoreCase = true) }
}

private fun couldBeCloseTagPrefix(text: CharSequence, offset: Int): Boolean {
    val len = text.length - offset
    for (tag in CLOSE_TAGS) {
        if (len < tag.length && tag.regionMatches(0, text, offset, len, ignoreCase = true)) return true
    }
    // `>` 前允许空白：`</think `、`</thinking  ` 也还算未完成的标签
    for (tag in CLOSE_TAGS) {
        val body = tag.substring(0, tag.length - 1)
        if (len <= body.length || len >= tag.length + MAX_CLOSE_TAG_SPACE) continue
        if (!body.regionMatches(0, text, offset, body.length, ignoreCase = true)) continue
        var allBlank = true
        for (i in offset + body.length until text.length) {
            if (!text[i].isWhitespace()) {
                allBlank = false
                break
            }
        }
        if (allBlank) return true
    }
    return false
}
