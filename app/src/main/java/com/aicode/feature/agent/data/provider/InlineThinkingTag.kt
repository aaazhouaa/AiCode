package com.aicode.feature.agent.data.provider

/**
 * 兜底识别上游误写进正文通道的 `<thinking>` / `<think>` 文本标签。
 *
 * 正常渠道的思考走 `reasoning_content` 等独立字段，由各适配器经 `ReasoningDelta` 上抛；
 * 但中转网关、或历史被这类文本标签污染后的模型模仿，会把思考连同标签直接写进 `content`。
 * 这里只认正文开头（可带前导空白）的思考标签：命中后标签内文本归入思考，闭合标签之后
 * 仍作正文；整段流结束仍未闭合时，标签后的文本全部归入思考。正文其它位置出现的标签
 * 不受影响，避免误伤引用该字面量的回答。
 */
internal sealed interface InlineThinkingPart {
    data class Reasoning(val text: String) : InlineThinkingPart
    data class Content(val text: String) : InlineThinkingPart
}

/** 整段文本按思考标签拆分的结果：标签内为思考，标签外为正文。 */
internal data class InlineThinkingSplit(val reasoning: String, val content: String)

private val OPEN_TAGS = listOf("<thinking>", "<think>")
private val CLOSE_TAGS = listOf("</thinking>", "</think>")

/** 最长的闭合标签 "</thinking>" 的长度，流式解析用它决定尾部需要扣住多少字符。 */
private const val MAX_CLOSE_TAG_LEN = 11

/**
 * 整段文本版本（非流式响应、回传历史清洗）：正文不以思考标签开头时返回 null，调用方原样保留。
 */
internal fun splitInlineThinking(text: String): InlineThinkingSplit? {
    if (text.isEmpty()) return null
    val start = text.indexOfFirst { !it.isWhitespace() }
    if (start < 0) return null
    val openLen = OPEN_TAGS.firstOrNull { startsWithTag(text, start, it) }?.length ?: return null
    val body = text.substring(start + openLen)
    val close = findCloseTag(body)
    return if (close == null) {
        InlineThinkingSplit(reasoning = body, content = "")
    } else {
        InlineThinkingSplit(
            reasoning = body.substring(0, close.first),
            content = body.substring(close.first + close.second)
        )
    }
}

/**
 * 流式版本：按增量喂入正文，吐出应归入思考或正文的片段；流结束时必须调用 [finish] 收尾。
 * 状态跨 chunk 保持，开头标签与闭合标签被拆在两个 chunk 里也能正确识别。
 */
internal class InlineThinkingFilter {
    private enum class State { UNDECIDED, THINKING, CONTENT }

    private var state = State.UNDECIDED
    private val pending = StringBuilder()

    fun feed(text: String): List<InlineThinkingPart> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<InlineThinkingPart>(2)
        when (state) {
            State.CONTENT -> out.add(InlineThinkingPart.Content(text))
            State.UNDECIDED -> {
                pending.append(text)
                resolveUndecided(out)
            }
            State.THINKING -> {
                pending.append(text)
                drainThinking(out)
            }
        }
        return out
    }

    fun finish(): List<InlineThinkingPart> {
        val out = ArrayList<InlineThinkingPart>(1)
        when (state) {
            State.UNDECIDED -> if (pending.isNotEmpty()) {
                out.add(InlineThinkingPart.Content(pending.toString()))
                pending.setLength(0)
            }
            State.THINKING -> if (pending.isNotEmpty()) {
                out.add(InlineThinkingPart.Reasoning(pending.toString()))
                pending.setLength(0)
            }
            State.CONTENT -> Unit
        }
        return out
    }

    private fun resolveUndecided(out: MutableList<InlineThinkingPart>) {
        val start = pending.indexOfFirst { !it.isWhitespace() }
        // 全是空白时还判断不了后面是否跟思考标签，继续等
        if (start < 0) return
        val openLen = OPEN_TAGS.firstOrNull { startsWithTag(pending, start, it) }?.length
        if (openLen != null) {
            pending.delete(0, start + openLen)
            state = State.THINKING
            drainThinking(out)
            return
        }
        if (isOpenTagPrefix(pending, start)) return
        state = State.CONTENT
        out.add(InlineThinkingPart.Content(pending.toString()))
        pending.setLength(0)
    }

    private fun drainThinking(out: MutableList<InlineThinkingPart>) {
        val close = findCloseTag(pending)
        if (close != null) {
            if (close.first > 0) out.add(InlineThinkingPart.Reasoning(pending.substring(0, close.first)))
            pending.delete(0, close.first + close.second)
            state = State.CONTENT
            if (pending.isNotEmpty()) {
                out.add(InlineThinkingPart.Content(pending.toString()))
                pending.setLength(0)
            }
            return
        }
        // 尾部可能是被 chunk 截断的闭合标签，先扣住最后 MAX_CLOSE_TAG_LEN-1 个字符
        val safeLen = pending.length - (MAX_CLOSE_TAG_LEN - 1)
        if (safeLen > 0) {
            out.add(InlineThinkingPart.Reasoning(pending.substring(0, safeLen)))
            pending.delete(0, safeLen)
        }
    }
}

private fun startsWithTag(text: CharSequence, offset: Int, tag: String): Boolean {
    if (offset + tag.length > text.length) return false
    for (i in tag.indices) {
        if (text[offset + i].lowercaseChar() != tag[i]) return false
    }
    return true
}

/** 从 [offset] 起的内容是否还可能是某个开头标签的前缀（尚未完整、也没有失配）。 */
private fun isOpenTagPrefix(text: CharSequence, offset: Int): Boolean {
    val len = text.length - offset
    if (len == 0) return false
    return OPEN_TAGS.any { tag ->
        len < tag.length && (0 until len).all { i -> tag[i] == text[offset + i].lowercaseChar() }
    }
}

/** 找最早的闭合标签（同一位置优先更长的 `</thinking>`）；没有则返回 null。 */
private fun findCloseTag(text: CharSequence): Pair<Int, Int>? {
    var bestIndex = -1
    var bestLen = 0
    for (tag in CLOSE_TAGS) {
        val index = indexOfTag(text, tag)
        if (index < 0) continue
        if (bestIndex < 0 || index < bestIndex || (index == bestIndex && tag.length > bestLen)) {
            bestIndex = index
            bestLen = tag.length
        }
    }
    return if (bestIndex >= 0) bestIndex to bestLen else null
}

private fun indexOfTag(text: CharSequence, tag: String): Int {
    val last = text.length - tag.length
    if (last < 0) return -1
    outer@ for (start in 0..last) {
        for (i in tag.indices) {
            if (text[start + i].lowercaseChar() != tag[i]) continue@outer
        }
        return start
    }
    return -1
}
