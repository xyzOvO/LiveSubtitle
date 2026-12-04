package com.wo.livesub.core

/**
 * 中文 ASR 后处理纠错表（纯函数，可 JVM 单测）。
 *
 * 为什么需要它：sherpa-onnx 的上下文偏置（hotwords / prompt）只对 transducer 与 whisper 生效，
 * paraformer 这条路**没有**任何把领域词提前告诉模型的途径。真机实测的同音替换只能事后修：
 *
 *   通缉令 → 攻缉令      故事 → 故程        杂兵 → 杂冰
 *   狙击枪 → 老枪        子弹 → 主板        韦斯利 → 维斯利
 *
 * 收词原则（三条同时满足才收）：
 *  1. **错词本身不是正常中文词**，或在本应用场景里绝不可能是原意
 *     （「主板」是正常词，但影视解说里出现「甩出了拐弯主板」必错——这类只收成对短语，不做单词替换）；
 *  2. 正确写法唯一，不存在一对多的歧义；
 *  3. 替换后不改变长度语义（只做等长或近似等长替换）。
 *
 * 只做整串/短语替换，不做模糊匹配：宁可漏改，也不能把本来正确的句子改坏。
 */
internal object ZhConfusions {

    /**
     * 错 → 对。键是 ASR 输出里实际出现的错串，按长度从长到短匹配，
     * 避免「故程」被「程」这类短键抢先命中的问题（当前没有单字键，保留顺序规则以防后续加）。
     */
    private val ENTRIES: Map<String, String> = linkedMapOf(
        // 影视解说实测（《通缉令》那期，12-04 13:00–13:08 logcat）
        "攻缉令" to "通缉令",
        "故程" to "故事",
        "杂冰" to "杂兵",
        "维斯利" to "韦斯利",
        "性觉" to "幻觉",
        "道骑逵" to "道奇",
        "推盖儿" to "推开盖儿",
        // 「主板」只在明显搭配错误时替换，避免误伤真正的硬件语境
        "拐弯主板" to "拐弯子弹",
        "甩出了主板" to "甩出了子弹",
        // 通用同音
        "在坐" to "在座",
        "按装" to "安装",
        "必竟" to "毕竟",
        "既使" to "即使",
        "做为" to "作为",
        "报导" to "报道"
    ).filterKeys { it.isNotEmpty() }

    /** 按键长降序，长串优先命中。 */
    private val ORDERED: List<Pair<String, String>> =
        ENTRIES.entries.sortedByDescending { it.key.length }.map { it.key to it.value }

    /**
     * @return 替换后的文本；无命中时原样返回（同一实例判断，调用方可据此跳过日志）。
     */
    fun fix(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for ((wrong, right) in ORDERED) {
            if (wrong == right) continue
            if (out.contains(wrong)) out = out.replace(wrong, right)
        }
        return out
    }
}
