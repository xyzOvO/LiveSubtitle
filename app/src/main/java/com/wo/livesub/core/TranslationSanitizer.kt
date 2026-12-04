package com.wo.livesub.core

/**
 * LLM 译文清洗（纯函数，可 JVM 单测）。
 *
 * 只「取最后一行」会在模型输出「译文：xxx」或整段解释时截错；
 * 这里改成四层清洗 + 失败返回 null，让调用方自然走
 * 「保留原文 + 可手动补译」分支。
 */
object TranslationSanitizer {

    private val THINK_BLOCK = Regex("(?is)<think[^>]*>.*?</think\\s*>")
    /**
     * 前缀：模型爱在译文前加「译文：」「中文：」「Translation:」「以下是翻译」。
     * 剥完若短于原文 30% 说明剥过头（原文本身就在讲"翻译"这件事），回退不剥。
     */
    private val PREFIX = Regex(
        "^(译文|翻译|中文|字幕|译作|Translated text|Translation|Chinese)\\s*[:：]\\s*|" +
        "^以下是(本句的)?(中文)?(翻译|译文)[：:,，]?\\s*",
        RegexOption.IGNORE_CASE
    )
    private val THINK_LEAK = Regex("(?is)^(reasoning|thinking|思考过程)\\s*[:：]")
    /** reasoning 标记行整行丢弃：只剥前缀会留下内容行，极短原文时被长度先验误选。 */
    private val REASONING_LINE = Regex("""(?i)^\s*(<|\[)?\s*(think|thinking|reasoning|analysis|思考过程)\s*(>|])?\s*[:：]?""")
    private val PUNCT_ONLY = { c: Char -> c.isWhitespace() || c in "。，,、…·-—" }

    /**
     * 字面量 null 兜底。
     *
     * 来源：OpenAI 兼容流里 content 为 JSON null 时，org.json 的 optString 会返回字符串
     * "null"（不是 fallback），拼进累积串就变成 "null译文null"。ApiTranslator 已改走
     * opt() + as? String 从源头掐掉，这里再守一道：任何实现（含第三方网关自拼的 JSON）
     * 把裸 null 拼进译文时，都不能让它上屏。
     */
    /** Markdown 残留：加粗/斜体/行内代码/标题井号/引用号，只剥成对与行首，避免误伤算式与 C#。 */
    private val MD_BOLD = Regex("\\*\\*(.+?)\\*\\*")
    private val MD_ITALIC = Regex("(?<![\\w*])\\*([^*\\n]+?)\\*(?![\\w*])")
    private val MD_CODE = Regex("`([^`\\n]+?)`")
    private val MD_HEAD = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val MD_QUOTE = Regex("(?m)^\\s{0,3}>\\s?")
    /** 成对包裹引号：模型常把整句塞进引号里，字幕上不该带。 */
    private val QUOTE_PAIRS = listOf(
        '"' to '"', '\'' to '\'', '\u201C' to '\u201D', '\u300C' to '\u300D', '\u300E' to '\u300F'
    )
    /** 重复标点：流式累积和模型抖动都会产生，多敲几个不影响语义。 */
    private val DUP_PUNCT = Regex("([。！？，、；：])\\1+")
    private val MULTI_SPACE = Regex("[ \t]{2,}")
    private val ZERO_WIDTH = Regex("[\u200B-\u200D\u2060\uFEFF]")
    /** 半角标点：前后都不是 ASCII 字母数字时才转，避免把小数、版本号、URL 改坏。 */
    private val HALF_PUNCT = Regex("(?<![A-Za-z0-9])[.,?!;:](?![A-Za-z0-9])")

    /** 展示层清洗：去掉一切不是"读者要看的字"的东西。 */
    private fun tidy(raw: String): String {
        var t = raw.trim()
        // P1 零宽与 BOM：复制粘贴、跨网关转码都会带进来，肉眼不可见但会破坏"全标点"判断
        t = ZERO_WIDTH.replace(t, "")
        t = t.replace('\u3000', ' ')
        // P4 中文语境的半角标点转全角；两边都是 ASCII 字母数字时不动（保护 3.14 / v1.2 与网址）
        t = HALF_PUNCT.replace(t) { m ->
            when (m.value) {
                "." -> "。" ; "," -> "，" ; "?" -> "？" ; "!" -> "！" ; ";" -> "；" ; ":" -> "："
                else -> m.value
            }
        }
        t = MD_BOLD.replace(t, "$1")
        t = MD_CODE.replace(t, "$1")
        t = MD_ITALIC.replace(t, "$1")
        t = MD_HEAD.replace(t, "")
        t = MD_QUOTE.replace(t, "")
        t = DUP_PUNCT.replace(t, "$1")
        t = MULTI_SPACE.replace(t, " ")
        // 成对引号只剥一层：剥多了会把台词里的引语也吃掉。
        for ((open, close) in QUOTE_PAIRS) {
            if (t.length >= 2 && t.first() == open && t.last() == close) {
                val inner = t.substring(1, t.length - 1).trim()
                if (inner.isNotEmpty()) t = inner
                break
            }
        }
        return t.trim()
    }

    private val EDGE_NULL = Regex("(?i)^(null\\s*)+|(\\s*null)+$")

    private fun stripLiteralNull(s: String): String {
        if (s.isEmpty()) return s
        if (s.equals("null", ignoreCase = true)) return ""
        return EDGE_NULL.replace(s, "").trim()
    }

    /**
     * @return null 表示清洗后不可信，调用方应保留原文。
     */
    fun sanitize(raw: String?, source: String, rtl: Boolean = false): String? {
        if (raw == null) return null
        var t = raw.trim().removePrefix("\uFEFF").trim()
        if (t.isEmpty()) return null
        t = stripLiteralNull(t)
        if (t.isEmpty()) return null
        // L1 剥 <think>...</think> 整块
        t = THINK_BLOCK.replace(t, "").trim()
        if (t.isEmpty()) return null

        val picked: String
        if ('\n' in t) {
            // 多行：先在原文形态下丢掉 reasoning 整行，再逐行剥前缀，
            // 最后取「与原文长度最接近」的一段，而不是盲取最后一行。
            // 顺序很关键：若先全局剥前缀，reasoning 行会退化成普通短句，
            // 极短原文时反而被长度先验选中（11 单测里踩过这个坑）。
            // 有 reasoning 头的场合，模型把思考过程写在前面、译文写在最后；
            // 这时按长度挑会挑中思考内容（它更接近原文长度），所以直接取最后一行。
            val hadReasoning = t.lineSequence().any { REASONING_LINE.containsMatchIn(it) }
            val lines = t.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !REASONING_LINE.containsMatchIn(it) }
                .map { PREFIX.replace(THINK_LEAK.replace(it, ""), "").trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (lines.isEmpty()) return null
            picked = if (hadReasoning) lines.last()
                     else lines.minByOrNull { kotlin.math.abs(it.length - source.length) } ?: return null
        } else {
            // 单行：L2 剥 thinking 前缀，L3 剥「译文：」等前缀
            t = THINK_LEAK.replace(t, "").trim()
            picked = PREFIX.replace(t, "").trim()
        }
        if (picked.isEmpty()) return null
        // 单行/多行都可能挑到裸 "null"（多行时它是候选之一）
        val body = stripLiteralNull(picked)
        if (body.isEmpty()) return null
        // L4 长度异常即弃（幻觉 / 把上下文整段翻出来的典型特征）
        if (body.length > source.length * 5 + 20) return null
        // 只剩标点/空白视为失败
        if (body.all(PUNCT_ONLY)) return null
        val tidy = tidy(body)
        if (tidy.isEmpty()) return null
        return if (rtl) "\u202B$tidy" else tidy
    }

    /** 空字幕占位：空串常被宿主当成失败而回显原文，浮层同理。 */
    const val BLANK_PLACEHOLDER = "\u200B"

    /** 流式累积时的即时清洗：只做剥块和 trim，不做长度/多行判决。 */
    fun partial(raw: String): String {
        var t = raw.trim().removePrefix("\uFEFF").trim()
        t = THINK_BLOCK.replace(t, "").trim()
        t = THINK_LEAK.replace(t, "").trim()
        t = PREFIX.replace(t, "").trim()
        // 流式首 chunk 常带 "content": null，累积串会以字面量 null 开头；
        // 每帧都剥一次，草稿才不会先闪一下「null正在翻译」。
        return tidy(stripLiteralNull(t))
    }
}
