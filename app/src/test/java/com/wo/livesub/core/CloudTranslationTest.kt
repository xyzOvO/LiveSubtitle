package com.wo.livesub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 云翻译纯函数的 JVM 单测：不依赖 Android 运行时、不发网络请求。 */
class CloudTranslationTest {

    @Test
    fun tokenEstimateCjkAndAscii() {
        assertEquals(4, PromptBuilder.estimateTokens("一二三四"))
        assertEquals(2, PromptBuilder.estimateTokens("abcdefgh")) // 8 ASCII ≈ 2 token
        assertTrue(PromptBuilder.estimateTokens("hello世界") >= 3)
    }

    @Test
    fun contextKeepsChronologicalOrderAndBudget() {
        val history = listOf("第一句", "第二句", "第三句", "第四句")
        val ctx = PromptBuilder.buildContext(history, "当前句", maxLines = 3, maxChars = 100)
        assertEquals(listOf("第二句", "第三句", "第四句"), ctx.lines())
        val tiny = PromptBuilder.buildContext(history, "当前句", maxLines = 3, maxChars = 5)
        assertEquals("第四句", tiny)
    }

    @Test
    fun contextSkipsSameAndBlank() {
        val ctx = PromptBuilder.buildContext(listOf("", "当前句", "上一句"), "当前句", maxLines = 5)
        assertEquals("上一句", ctx)
    }

    @Test
    fun userRqlMarkersAndGlossaryOnlyInSystem() {
        val user = PromptBuilder.buildUser("前文", "现在这句")
        assertTrue(user.contains("<CONTEXT>\n前文\n</CONTEXT>"))
        assertTrue(user.contains("<CURRENT>\n现在这句\n</CURRENT>"))
        val sys = PromptBuilder.systemPrompt("ja", PromptBuilder.buildGlossaryHint(
            listOf(TermGlossary.Entry("艾琳娜", listOf("Elena", "埃琳娜")))
        ))
        assertTrue(sys.contains("艾琳娜 = Elena|埃琳娜"))
        assertTrue(!sys.contains("<CURRENT>") || sys.contains("绝不能翻译"))
    }

    @Test
    fun requestBodyReflectsThinkingAndStream() {
        val auto = PromptBuilder.buildRequestBody("gpt-4o-mini", "s", "u", 400, null, false)
        assertTrue(!auto.contains("\"thinking\""))
        assertTrue(!auto.contains("\"stream\""))
        val enabled = PromptBuilder.buildRequestBody("deepseek-reasoner", "s", "u", 400, "enabled", true)
        assertTrue(enabled.contains("\"thinking\":{\"type\":\"enabled\"}"))
        assertTrue(enabled.contains("\"stream\":true"))
    }

    @Test
    fun jsonQuoteEscapesControlChars() {
        assertEquals("\"a\\nb\\\"c\\\\d\"", PromptBuilder.quote("a\nb\"c\\d"))
    }

    @Test
    fun sanitizerStripsThinkBlockAndPrefix() {
        val out = TranslationSanitizer.sanitize("<think>推理过程</think>译文：今天天气不错", "今日はいい天気ですね")
        assertEquals("今天天气不错", out)
    }

    @Test
    fun sanitizerRejectsHallucinatedOverlong() {
        val out = TranslationSanitizer.sanitize("这是模型 hallucination 出来的一长串完全不是字幕内容的东西啊".repeat(6), "はい")
        assertNull(out)
    }

    @Test
    fun sanitizerMultilinePicksClosestLength() {
        val out = TranslationSanitizer.sanitize("推理附属文字\n今天开会\n另外一行更长的无关说明文字", "开会")
        assertEquals("今天开会", out)
    }

    @Test
    fun sanitizerDropsReasoningLinesBeforeLengthPick() {
        // reasoning 行长度恰好接近原文：若不过滤会被误选（顾问复核的边界场景）。
        val out = TranslationSanitizer.sanitize("reasoning: 开会\n今天开会", "开会")
        assertEquals("今天开会", out)
        val out2 = TranslationSanitizer.sanitize("<think>开会</think>\n今天开会", "开会")
        assertEquals("今天开会", out2)
    }

    @Test
    fun sanitizerKeepsBlankPlaceholder() {
        val out = TranslationSanitizer.sanitize("", "test")
        assertNull(out)
        assertEquals("\u200B", TranslationSanitizer.BLANK_PLACEHOLDER)
    }
}
