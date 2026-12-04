package com.wo.livesub.core

/**
 * 云翻译 prompt 构造与 token 估算（纯函数，可 JVM 单测）。
 *
 * 把上文与当前句分成 <CONTEXT>/<CURRENT> 两个分区，让模型知道哪一句才是要翻的；
 * 另叠一层 token 预算：按条数 + 字符预算双上限，中文按 1 字 = 1 token 估算。
 */
object PromptBuilder {

    const val MAX_CONTEXT_CHARS = 2000
    const val RESPONSE_RESERVE = 400

    /** 中文/日文一个汉字近似一个 token；ASCII 约 4 字符一个 token。 */
    fun estimateTokens(s: String): Int {
        var cjk = 0
        for (ch in s) {
            val c = ch.code
            if (c in 0x3040..0x9FFF || c in 0xF900..0xFAFF ||
                c in 0x3000..0x303F || c in 0xFF00..0xFFEF
            ) cjk++
        }
        return cjk + (s.length - cjk + 3) / 4
    }

    /**
     * 从已上屏的历史行取最近 n 条「源文」作为上下文。
     * 跳过空句、与当前句相同的句子；时间正序；字符预算硬顶。
     */
    fun buildContext(history: List<String>, current: String, maxLines: Int, maxChars: Int = MAX_CONTEXT_CHARS): String {
        if (maxLines <= 0) return ""
        val out = ArrayDeque<String>()
        var used = 0
        for (line in history.asReversed()) {
            if (out.size >= maxLines) break
            val t = line.trim()
            if (t.isEmpty() || t == current.trim()) continue
            val cost = t.length + 1
            if (used + cost > maxChars) break
            used += cost
            out.addFirst(t)
        }
        return out.joinToString("\n")
    }

    /**
     * 术语表进 system：限 30 条，纯文本，绝不拼进 user（避免被当成待译内容）。
     *
     * 只发「本窗口真的出现过」的条目（抄 asmr 项目 prompt-builder.ts 的 filterGlossary）：
     * 全量塞进去会挤掉上下文，还会让模型硬套无关术语——错译人名多半是这么来的。
     */
    fun buildGlossaryHint(entries: List<TermGlossary.Entry>, windowText: String = ""): String {
        if (entries.isEmpty()) return ""
        val hit = if (windowText.isBlank()) entries else entries.filter { e ->
            windowText.contains(e.canonical) || e.aliases.any { it.isNotBlank() && windowText.contains(it) }
        }
        if (hit.isEmpty()) return ""
        val body = hit.take(30).joinToString("\n") { e ->
            "${e.canonical} = ${e.aliases.joinToString("|")}"
        }
        return "\n术语表（必须按此统一译名）：\n$body"
    }

    /**
     * 定稿 system。
     *
     * 刻意保留句末终止标点：问句去了「？」会被读成陈述，字幕里那是信息损失；
     * 终止符同时是「这句完了」的强信号，比写三遍「不要解释」更能抑制续写。
     * 草稿与定稿必须同策略，否则草稿→定稿替换时句末会多跳一个字符。
     */
    fun systemPrompt(sourceLang: String, glossaryHint: String, thinking: Boolean = false): String = buildString {
        append("你是实时字幕翻译器。把 <CURRENT> 的内容翻译成自然、口语化的中文。\n")
        append("规则：\n")
        append("1. 只输出译文本身。不要解释、不要注释、不要加引号或括号补充、不要 Markdown、不要「译文：」之类前缀。\n")
        append("2. <CONTEXT> 只是前文，用来判断代词和省略；绝不能翻译、复述、总结或提及它。\n")
        append("3. <CURRENT> 若是不完整的半句，就按半句译。不要补全、不要猜测后文、不要用省略号代替。\n")
        append("4. 用口语，不用书面语，不堆成语，不用「其」「之」这类文言虚词。\n")
        append("5. 句末保留一个终止标点（。？！），语气与原文一致。不加引号、书名号、括号、破折号，不重复标点。\n")
        append("6. 译文超过约 40 个汉字时，先删修饰语、称呼和语气词，保住主干；宁可直译，不要扩写。\n")
        append("7. 术语表给定的译法优先于你自己的习惯译法。\n")
        append("8. 不改变原文情态：传闻、推测、义务、可能各自的语气照原样译。")
        append("日语「〜そうです／〜らしい」译「据说／好像」，不要译成「必须／应该／得」；「〜ことになる」是「就相当于」，不是「不得不」。\n")
        append("9. 同一个事物全篇用同一个词，已在上文出现过的译法沿用，不要换说法。\n")
        append("源语言：$sourceLang。目标语言：简体中文。")
        if (thinking) append("\n直接给译文，不要输出思考过程。")
        if (glossaryHint.isNotEmpty()) append(glossaryHint)
    }

    /**
     * 草稿通道：900ms、零上下文、thinking 固定 disabled。
     * 四条与定稿锁死一致——只输出译文、半句不补全、句末留一个标点、40 字压主干，
     * 这样草稿被定稿整行替换时视觉上是"补齐"而不是"改写"。
     */
    fun draftSystemPrompt(sourceLang: String): String =
        "实时字幕翻译。把 <CURRENT> 译成口语中文，只输出译文，不要解释、不要括号、不要 Markdown。" +
        "半句就译半句，不补全。句末保留一个标点。超过 40 字就压主干。不改变原文情态（据说是据说，不是必须）。目标：简体中文。"

    /**
     * 输出 token 预算。
     *
     * 单句中文字幕极少超过 150 token，400 已是约 3 倍余量：真正的瓶颈是模型跑偏，
     * 不是被截断，所以上限不抬，只把短句的余量压下来换首字延迟。
     */
    fun outputBudget(source: String, draft: Boolean): Int {
        if (draft) return 160
        val need = 100 + 3 * estimateTokens(source)
        return need.coerceIn(160, RESPONSE_RESERVE)
    }

    fun buildUser(context: String, current: String): String = when {
        context.isEmpty() -> "<CURRENT>\n${current.trim()}\n</CURRENT>"
        else -> "<CONTEXT>\n$context\n</CONTEXT>\n<CURRENT>\n${current.trim()}\n</CURRENT>"
    }

    /**
     * 请求体 JSON（无第三方依赖）。
     * @param stream 定稿走 true（首字即显），草稿走 false。
     * @param thinkingField 由 ApiConfig.Thinking.wire 决定，null 时不下发。
     */
    fun buildRequestBody(
        model: String,
        system: String,
        user: String,
        maxTokens: Int,
        thinkingField: String?,
        stream: Boolean,
    ): String {
        val sb = StringBuilder(512)
        sb.append("{\"model\":").append(quote(model))
        sb.append(",\"messages\":[")
        sb.append("{\"role\":\"system\",\"content\":").append(quote(system)).append("},")
        sb.append("{\"role\":\"user\",\"content\":").append(quote(user)).append("}]")
        sb.append(",\"temperature\":0")
        sb.append(",\"max_tokens\":").append(maxTokens)
        if (thinkingField != null) {
            sb.append(",\"thinking\":{\"type\":").append(quote(thinkingField)).append("}")
        }
        if (stream) sb.append(",\"stream\":true")
        sb.append('}')
        return sb.toString()
    }

    /** JSON 字符串转义：覆盖控制字符，避免模型输出里的引号破坏 payload。 */
    fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch.code < 0x20 -> append("\\u%04x".format(ch.code))
            else -> append(ch)
        }
        append('"')
    }
}
