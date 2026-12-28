package com.aicode.feature.agent.data.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineThinkingTagTest {

    private fun collect(chunks: List<String>): Pair<String, String> {
        val filter = InlineThinkingFilter()
        val reasoning = StringBuilder()
        val content = StringBuilder()
        fun apply(parts: List<InlineThinkingPart>) {
            parts.forEach {
                when (it) {
                    is InlineThinkingPart.Reasoning -> reasoning.append(it.text)
                    is InlineThinkingPart.Content -> content.append(it.text)
                }
            }
        }
        chunks.forEach { apply(filter.feed(it)) }
        apply(filter.finish())
        return reasoning.toString() to content.toString()
    }

    // ── 整段文本 ────────────────────────────────────────────────────

    @Test
    fun split_closedTag_splitsReasoningAndContent() {
        assertEquals(
            InlineThinkingSplit("先想一下", "答案"),
            splitInlineThinking("<thinking>先想一下</thinking>答案")
        )
        assertEquals(
            InlineThinkingSplit("先想一下", "\n\n答案"),
            splitInlineThinking("  \n<think>先想一下</think>\n\n答案")
        )
    }

    @Test
    fun split_unclosedTag_keepsRestAsReasoning() {
        assertEquals(InlineThinkingSplit("只有思考", ""), splitInlineThinking("<thinking>只有思考"))
    }

    @Test
    fun split_noLeadingTag_returnsNull() {
        assertNull(splitInlineThinking("普通回复"))
        assertNull(splitInlineThinking("提到 <thinking> 字面量"))
        assertNull(splitInlineThinking(""))
        assertNull(splitInlineThinking("   "))
    }

    // ── 流式 ───────────────────────────────────────────────────────

    @Test
    fun stream_closedTagInOneChunk() {
        val (reasoning, content) = collect(listOf("<thinking>想</thinking>答"))
        assertEquals("想", reasoning)
        assertEquals("答", content)
    }

    @Test
    fun stream_tagSplitAcrossChunks_charByChar() {
        val text = "<thinking>逐步思考</thinking>最终答案"
        val (reasoning, content) = collect(text.map { it.toString() })
        assertEquals("逐步思考", reasoning)
        assertEquals("最终答案", content)
    }

    @Test
    fun stream_leadingWhitespaceBeforeTag_isDropped() {
        val (reasoning, content) = collect(listOf("  ", "<think>想", "</think>", "答"))
        assertEquals("想", reasoning)
        assertEquals("答", content)
    }

    @Test
    fun stream_plainContent_passesThroughUnchanged() {
        val (reasoning, content) = collect(listOf("你好", "，世界"))
        assertEquals("", reasoning)
        assertEquals("你好，世界", content)
    }

    @Test
    fun stream_lessThanNotTag_staysContent() {
        val (reasoning, content) = collect(listOf("<", "div>"))
        assertEquals("", reasoning)
        assertEquals("<div>", content)
    }

    @Test
    fun stream_unclosedTag_flushesRestAsReasoning() {
        val (reasoning, content) = collect(listOf("<thinking>未闭合", "的思考"))
        assertEquals("未闭合的思考", reasoning)
        assertEquals("", content)
    }

    @Test
    fun stream_tagNotAtStart_staysContent() {
        val (reasoning, content) = collect(listOf("先说一句 ", "<thinking>x</thinking>"))
        assertEquals("", reasoning)
        assertEquals("先说一句 <thinking>x</thinking>", content)
    }
}
