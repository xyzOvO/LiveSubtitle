package com.wo.livesub.core

/**
 * 日语 ASR 后处理纠错表（纯函数，可 JVM 单测）。
 *
 * 中文那一路有 [ZhConfusions]，日语此前只有一条「大級→大型」——真机 2026-12-04 的纪录片音轨
 * 暴露了同类问题：zipformer transducer 跑在手机上，没有可靠的领域词注入通道，只能事后修。
 *
 * 收词原则（比中文更严，因为日语同音词成对合法的情况极多）：
 *  1. **错串在日语里不成立或极罕见**（「大級」不是词，「万華経」不是词）；
 *  2. 正确写法唯一，不存在一对多歧义；
 *  3. 只在**整词位置**替换：前后不能紧邻假名，否则会把片段塞进更长的词里；
 *  4. 有明显合法反例的（対象/対照、機械/機会、保証/補償）**一律不收**——
 *     「迷ったら変更しない」，改错比不改更糟。
 *
 * 现取 11 条全部满足第 1 条的低风险项。另有一批「两边都是合法词、只有靠上下文才敢改」的
 * 高风险的项，只写进 `docs/LIGHT_MODE_PROFILE.md` 供 LLM 校正参考，不进这张表。
 *
 * 依据：日语同音误听的实测样本（電子万華経→電子万華鏡）与一条通用判据——
 * 只有「错侧不成词」才敢无条件替换。
 */
internal object JaConfusions {

    /**
     * @param wrong 错串
     * @param right 正确写法
     * @param notAfter 命中位置的前一个字属于这些字符时不替换（复合词保护，如 特大級）
     * @param skipAfter 命中串后面紧跟这些词时不替换（合法搭配，如「それ以外と比較する」）
     */
    private data class Rule(
        val wrong: String,
        val right: String,
        val notAfter: String = "",
        val skipAfter: List<String> = emptyList()
    )

    private val RULES: List<Rule> = listOf(
        // 真机 2026-12-04 16:26 纪录片音轨：「大級のメスになると三億個もの卵を産むが」
        // 「大級」在日语里没有独立词位，只在「特大級」「超特大級」这类复合中出现。
        Rule("大級", "大型", notAfter = "特超"),
        // 経/鏡 同音（きょう）字面混同。
        Rule("万華経", "万華鏡"),
        // てんてき 同音字面混淆；「天的」不成词，自然纪录片里只会是「天敵」。
        Rule("天的", "天敵"),
        // 「以外」是名词性接尾，不能直接接「と」；但「それ以外と比較する」合法，故看后继词。
        Rule(
            "以外と", "意外と",
            skipAfter = listOf("比較", "比べ", "違う", "異な", "同じ")
        ),
        // 「関心」是名词，不能直接 +する；感心する 才是动词。
        Rule("関心する", "感心する"),
        // 固定搭配：関心が高い。加了助词后错侧不成立。
        Rule("感心が高い", "関心が高い"),
        Rule("対象的", "対照的"),
        Rule("気象衛生", "気象衛星"),
        Rule("容易する", "用意する")
    )

    // ADVISOR 复核（2026-12-04）删掉两条：`品質補償→品質保証` 是语义替换不是同音纠错
    // （品质补偿在日本商务/法务语境是真词），`機械を逃す→機会を逃す` 是短语级、依赖上下文。
    /** 按错串长度降序：长串优先命中，避免短键抢先。 */
    private val ORDERED: List<Rule> = RULES.filter { it.wrong != it.right }
        .sortedByDescending { it.wrong.length }

    /**
     * @return 纠错后的文本；无命中时原样返回。
     *
     * 边界判定：命中位置的前一个字符与后一个字符都不能是假名
     * （这里只排除「前后紧邻假名」的情形，因为那说明它是更长词的一部分）。
     */
    fun fix(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for (rule in ORDERED) {
            out = replaceWholeWord(out, rule)
        }
        return out
    }

    private fun replaceWholeWord(src: String, rule: Rule): String {
        val wrong = rule.wrong
        var from = 0
        var out: StringBuilder? = null
        while (true) {
            val at = src.indexOf(wrong, from)
            if (at < 0) break
            val afterIdx = at + wrong.length
            val before = if (at > 0) src[at - 1] else ' '
            val after = if (afterIdx < src.length) src[afterIdx] else ' '
            val glued = isKana(before) || isKana(after)
            val protectedPrefix = rule.notAfter.isNotEmpty() && rule.notAfter.indexOf(before) >= 0
            val protectedSuffix = rule.skipAfter.any { src.startsWith(it, afterIdx) }
            if (glued || protectedPrefix || protectedSuffix) {
                // 这一处不动，继续找下一处。
                from = at + wrong.length
                continue
            }
            val sb = out ?: StringBuilder(src.length + 8)
            out = sb
            sb.append(src, from, at)
            sb.append(rule.right)
            from = afterIdx
        }
        val tail = out ?: return src
        tail.append(src, from, src.length)
        return tail.toString()
    }

    private fun isKana(c: Char): Boolean =
        c in '\u3041'..'\u309F' || c in '\u30A1'..'\u30FF'
}
