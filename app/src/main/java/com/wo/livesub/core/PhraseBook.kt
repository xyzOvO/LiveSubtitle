package com.wo.livesub.core

/**
 * 台词后处理：口头禅替换、气音短路、幻觉前缀剥离。
 *
 * 做法是「用户可编辑的 regex → 替换表，落地前逐条应用」，气音用固定映射表；
 * 与常见实现不同，这一步放在「译后」而不是「译前」——观众看到的是中文输出，
 * 在中文上收口才真正决定上屏长什么样。
 */
object PhraseBook {

    data class Rule(val from: String, val to: String)

    /**
     * 固定说法表。左列是「模型每次译法都不同」的口头禅，右列是本机统一说法。
     * 换成模式匹配会误伤正常句子（「なんか」也可能是「什么东西」），所以只做整词替换。
     */
    private val RULES = listOf(
        Rule("えーっと", "那个"),
        Rule("えっと", "那个"),
        Rule("あのー", "那个"),
        Rule("あのう", "那个"),
        Rule("なんか", "怎么说呢"),
        Rule("っていうか", "或者说"),
        Rule("ですけど", "不过"),
        Rule("みたいな", "之类的"),
        // 静音段 Whisper 必出的整句幻觉，整句命中才丢（见 HallucinationFilter 的同类表）
        Rule("ご視聴ありがとうございました", ""),
        Rule("ご清聴ありがとうございました", ""),
        Rule("チャンネル登録よろしくお願いします", ""),
        Rule("チャンネル登録をお願いします", ""),
    )

    /** 模型爱自己造「角色名：」前缀，源 ASR 里没有说话人标签，出现即幻觉。 */
    private val SPEAKER_PREFIX = Regex("^([\\u3040-\\u9FFF]{1,10})[：:]\\s*")

    /**
     * 纯气音：只由这些假名/长音/省略号组成且不超过 6 个字符。
     * 不含 を/が/に/で/と 这类助词——「はは」可以是笑，也可以是助词，所以再短也不猜。
     */
    private val BREATH_SRC = Regex("^[あぃぅぇぉんはひふへほぁぃぅぇぉっー…、。\\s]{1,6}$")

    /** 气音 → 中文定译。宁可保守（只给三种），也不要每次换说法。 */
    private fun breathTo(text: String): String = when {
        'ん' in text -> "嗯…"
        'ふ' in text || 'は' in text -> "呼…"
        else -> "啊…"
    }

    /**
     * 纯气音短路：命中就直接出本地译文，请求都不发。
     * @return null 表示不是气音，需要走正常翻译。
     */
    fun pureBreath(source: String): String? {
        val t = source.trim()
        if (t.isEmpty() || t.length > 6) return null
        if (!BREATH_SRC.matches(t)) return null
        // 至少含一个假名，避免把纯标点/纯空白当气音
        if (t.none { it in '\u3041'..'\u3096' }) return null
        return breathTo(t)
    }

    /**
     * 草稿值不值得发一次翻译请求。
     *
     * 背景：草稿每 1.2 秒发一次，但半句话没有上下文，模型会「补全」出原文里没有的意思。
     * 真机样本（日语 ASMR）：`どら焼きで`（铜锣烧）→「烤年糕啊」；
     * 英文同类：`We have` →「我们有」。定稿到达后整句重译才是准的，所以碎草稿宁可不译。
     *
     * 判据按语种分，且刻意宽松——宁可多翻一句，也不要把正常半句永远卡住：
     *  - ja：≥4 字且（含假名 或 含汉字且 ≥6）。字数不再是主判据——真正挡碎草稿的是
     *    `AsrEngine.DRAFT_MIN_SPEECH_MS`（段内语音 <400ms 不发），这里是文本兜底：
     *    假名条件挡 `るなじか五十` 这类纯汉字误听串（真机被译成「噜啦叽卡五十」），
     *    4 字下限保留 `どら焼き` 这种真词短句。
     *  - zh：≥6 字（中文 6 字已是一个完整小句的体量）。
     *  - en：≥3 个词（1–2 词的草稿必然是半句）。
     */
    fun draftWorthTranslating(source: String, lang: String): Boolean {
        val t = source.trim()
        if (t.isEmpty()) return false
        return when (lang) {
            "ja" -> {
                // 掉到 5 字以下基本是半句：`万ちゃんは`（5 字）会被译成「万酱是」。
                // 代价是 `どら焼き`（4 字）这类真词不提前出草稿，等定稿那 2–3 秒补上。
                if (t.length < 6) return false
                // 以结构助词收尾的短草稿必然是半句，等定稿整句再译。
                // 只收「几乎不可能收句」的 が/を/に/と/の/へ/や：
                // は 结尾有 こんにちは、で 结尾有 それで？、も 结尾有 私も，都不能一棍打死。
                val tail = t.trimEnd('。', '、', '！', '？', '…', 'ー', ' ')
                if (tail.length < 12 && tail.isNotEmpty() && tail.last() in "がをにとのへや") return false
                val hasKana = t.any { it in '\u3041'..'\u309F' || it in '\u30A1'..'\u30FF' }
                val hasKanji = t.any { it in '\u4E00'..'\u9FFF' }
                // 纯假名 4–5 字几乎不可能是完整日语句子（`るなじか` 这类就是误听碎片）；
                // 带汉字的 4 字以上一般已是词/短句（`図書館に`），放行。
                if (hasKana && (hasKanji || t.length >= 6)) return true
                // 纯汉字串要么是专名（`新宿御苑`），要么是误听（`るなじか五十`）。
                // 分不开，只能要求更长：6 字以上才当专名放行。
                t.length >= 6
            }
            "zh" -> t.length >= 6
            else -> t.split(Regex("\\s+")).count { it.isNotBlank() } >= 3
        }
    }

    /**
     * 整句应答词短路：去首尾标点后**整串相等**才命中，绝不做词内替换
     * （`はいります` 不能被改成 `嗯ります`）。
     *
     * 这些词没有语境可丢，走本地直出省掉一次 400ms 级云往返；出现频率高，收益是累加的。
     * 只有 5 条：再多维护成本超过收益。
     */
    fun shortReply(source: String): String? {
        val t = source.trim().trim('。', '、', '！', '!', '？', '?', '…', ' ', '\u3000')
        return SHORT_REPLIES[t]
    }

    private val SHORT_REPLIES = mapOf(
        "はい" to "嗯",
        "ええ" to "嗯",
        "うん" to "嗯",
        "いいえ" to "不",
        "なるほど" to "原来如此"
    )

    /**
     * 译后清洗：剥人名前缀 → 固定说法替换 → 折叠多余空白。
     * 只在译文本身上做，不碰 <CONTEXT>。
     */
    fun apply(text: String): String {
        var t = text.trim()
        if (t.isEmpty()) return t
        t = SPEAKER_PREFIX.replace(t, "").trim()
        if (t.isEmpty()) return ""
        for (rule in RULES) {
            if (rule.from in t) t = t.replace(rule.from, rule.to)
        }
        return t.replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    /** 规则表导出给设置页用（[{key,value}] 扁平数组，前后端同一形状）。 */
    fun describe(): String = RULES.joinToString("\n") { "${it.from} = ${it.to}" }
}
