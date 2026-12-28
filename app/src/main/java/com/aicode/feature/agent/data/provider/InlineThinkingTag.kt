package com.aicode.feature.agent.data.provider

/**
 * 兜底识别上游误写进正文通道的 `<thinking>` / `<think>` 文本标签。
 *
 * 正常渠道的思考走 `reasoning_content` 等独立字段，由各适配器经 `ReasoningDelta` 上抛；
 * 但中转网关、或历史被这类文本标签污染后的模型模仿，会把思考连同标签直接写进 `content`，
 * 而且不一定出现在正文开头——常见形态是正文之后又冒出一整段 `</thinking></thinking>…`。
 * 因此这里按整段扫描：开标签到配对闭标签之间的文本归入思考，没有配对开标签的孤立闭标签
 * 直接丢弃，其余仍作正文；整条流结束仍未闭合时，标签之后的文本全部归入思考。
 */
internal sealed interface InlineThinkingPart {
    data class Reasoning(val text: String) : InlineThinkingPart
    data class Content(val text: String) : InlineThinkingPart
}

/** 整段文本按思考标签拆分的结果：标签内为思考，标签外为正文。 */
internal data class InlineThinkingSplit(val reasoning: String, val content: String)

private val OPEN_TAGS = listOf("<thinking>", "<think>")
private val CLOSE_TAGS = listOf("</thinking>", "</think>")

private val ALL_TAGS = OPEN_TAGS + CLOSE_TAGS

/** 最长标签（`</thinking>`）的长度：流式解析用它决定尾部要扣住多少字符，跨 chunk 的标签才不会被切坏。 */
private val MAX_TAG_LEN = ALL_TAGS.maxOf { it.length }

private class TagHit(val index: Int, val len: Int, val open: Boolean)

/**
 * 整段文本版本（非流式响应、回传历史清洗）：全文没有任何思考标签时返回 null，调用方原样保留。
 */
internal fun splitInlineThinking(text: String): InlineThinkingSplit? {
    val reasoning = StringBuilder()
    val content = StringBuilder()
    var thinking = false
    var found = false
    var index = 0
    while (true) {
        val hit = findTag(text, index) ?: break
        found = true
        val head = text.substring(index, hit.index)
        if (thinking) reasoning.append(head) else appendContent(content, head)
        // 闭标签只有在思考段里才有配对语义；正文里孤立的闭标签直接丢掉
        thinking = hit.open
        index = hit.index + hit.len
    }
    if (!found) return null
    if (index < text.length) {
        val rest = text.substring(index)
        if (thinking) reasoning.append(rest) else appendContent(content, rest)
    }
    return InlineThinkingSplit(reasoning.toString(), content.toString())
}

/**
 * 流式版本：按增量喂入正文，吐出应归入思考或正文的片段；流结束时必须调用 [finish] 收尾。
 * 状态跨 chunk 保持：标签被切在相邻 chunk 里也能正确识别，正文之后再次出现的标签同样会
 * 重新进入思考段，不会像「只看开头」那样一旦判定为正文就彻底失效。
 */
internal class InlineThinkingFilter {
    private val pending = StringBuilder()
    private var thinking = false

    /** 是否已经吐出过非空正文；未吐出前标签前的换行/空白不单独上抛。 */
    private var contentStarted = false

    fun feed(text: String): List<InlineThinkingPart> {
        if (text.isEmpty()) return emptyList()
        pending.append(text)
        val out = ArrayList<InlineThinkingPart>(2)
        while (true) {
            val hit = findTag(pending) ?: break
            val head = pending.substring(0, hit.index)
            if (thinking) emitReasoning(out, head) else emitContent(out, head)
            pending.delete(0, hit.index + hit.len)
            thinking = hit.open
        }
        flushPending(out)
        return out
    }

    fun finish(): List<InlineThinkingPart> {
        val out = ArrayList<InlineThinkingPart>(1)
        // 流结束时被截断的半截标签没有语义，直接丢掉；其余按当前状态收尾
        val keep = pending.length - partialTagSuffixLen(pending)
        val text = if (keep > 0) pending.substring(0, keep) else ""
        pending.setLength(0)
        if (text.isEmpty()) return out
        if (thinking) emitReasoning(out, text) else emitContent(out, text)
        return out
    }

    private fun flushPending(out: MutableList<InlineThinkingPart>) {
        val safeLen = pending.length - partialTagSuffixLen(pending)
        if (safeLen <= 0) return
        val text = pending.substring(0, safeLen)
        // 还没出现过正文时，纯空白前缀先留着，等下一段判断后面是否跟思考标签
        if (!thinking && !contentStarted && text.isBlank()) return
        pending.delete(0, safeLen)
        if (thinking) emitReasoning(out, text) else emitContent(out, text)
    }

    private fun emitReasoning(out: MutableList<InlineThinkingPart>, text: String) {
        if (text.isNotEmpty()) out.add(InlineThinkingPart.Reasoning(text))
    }

    private fun emitContent(out: MutableList<InlineThinkingPart>, text: String) {
        if (text.isEmpty()) return
        if (contentStarted) {
            out.add(InlineThinkingPart.Content(text))
            return
        }
        val start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return
        contentStarted = true
        out.add(InlineThinkingPart.Content(text.substring(start)))
    }
}

/** 追加正文；正文还没开始时丢掉开头的空白（标签之后模型常留空行）。 */
private fun appendContent(target: StringBuilder, text: String) {
    if (text.isEmpty()) return
    if (target.isNotEmpty()) {
        target.append(text)
        return
    }
    val start = text.indexOfFirst { !it.isWhitespace() }
    if (start >= 0) target.append(text, start, text.length)
}

/** 找 [from] 之后最早的思考标签；同一位置优先更长的那个。没有则返回 null。 */
private fun findTag(text: CharSequence, from: Int = 0): TagHit? {
    var best = earliestTag(text, OPEN_TAGS, from, open = true, current = null)
    best = earliestTag(text, CLOSE_TAGS, from, open = false, current = best)
    return best
}

private fun earliestTag(text: CharSequence, tags: List<String>, from: Int, open: Boolean, current: TagHit?): TagHit? {
    var best = current
    for (tag in tags) {
        val index = indexOfTag(text, tag, from)
        if (index < 0) continue
        if (best == null || index < best.index || (index == best.index && tag.length > best.len)) {
            best = TagHit(index, tag.length, open)
        }
    }
    return best
}

/** 尾部可能是被 chunk 截断的标签，返回必须扣住的字符数（0 表示尾部可以安全上抛）。 */
private fun partialTagSuffixLen(text: CharSequence): Int {
    val max = minOf(text.length, MAX_TAG_LEN - 1)
    for (len in max downTo 1) {
        val offset = text.length - len
        if (ALL_TAGS.any { tag -> len < tag.length && tag.regionMatches(0, text, offset, len, ignoreCase = true) }) {
            return len
        }
    }
    return 0
}

private fun indexOfTag(text: CharSequence, tag: String, from: Int): Int {
    val last = text.length - tag.length
    for (start in from.coerceAtLeast(0)..last) {
        if (tag.regionMatches(0, text, start, tag.length, ignoreCase = true)) return start
    }
    return -1
}
