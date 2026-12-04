package com.wo.livesub.core

import android.content.Context
import android.util.Log

/**
 * 日语热词（sherpa-onnx 上下文偏置）的落地件。
 *
 * 为什么必须自己过一遍词表：sherpa 的 `EncodeHotwords`（csrc/utils.cc 的 `EncodeBase`）
 * 遇到词表里没有的字**不会丢掉整条热词**，只打一行 `Cannot find ID for token ...`，
 * 然后把缺字的残缺序列照样塞进上下文图——等于花了算力去偏置一个错词。
 * 所以校验放在构建期脚本 tools/verify_hotwords.py 里做（运行时不能改写 assets）。
 *
 * 事实依据（v1.12.33 源码）：
 * - 热词只对 transducer + `modified_beam_search` 生效，`greedy_search` 是静默忽略；
 * - `modelingUnit` 只认 `cjkchar` / `bpe` / `bbpe` / `cjkchar+bpe`，其它值（含空串）
 *   会直接 `exit(-1)`，Kotlin 侧 catch 不到；
 * - 本模型 `tokens.txt` 是**纯字符级**（5224 行，0 个 `▁`），所以用 `cjkchar`，
 *   热词按原样写假名/汉字，不加 `▁` 前缀；
 * - 每 token 加分，所以短词相对更"贵"：不要放 2 字以下的词。
 */
internal object JaHotwords {

    private const val TAG = "LiveSubAsr"
    private const val RAW = "asr/hotwords_ja.txt"

    /** 单条热词的加分。文档示例与 C++ 默认在 1.5–2.0 之间；再高容易把近音词强行掰成热词。 */
    const val SCORE = 2.0f

    /**
     * 生成可直接交给 `hotwordsFile` 的路径。
     *
     * 必须是 **asset 相对路径**：本工程的 `OfflineRecognizer` 是带着 `assetManager` 建的
     * （模型都在 assets 里），此时 sherpa 会用 assetManager 去读该字段——
     * 传绝对路径会被当成 asset 名去查，直接 `Load ... failed` 并在 native 层退出
     * （真机证据：`You are using an absolute path ..., but assetManager is NOT set to null`
     * 紧跟 `Read binary file: Load ... failed`，进程随即死亡）。
     * 所以词表校验改到构建期脚本 `tools/verify_hotwords.py` 里做，这里只做运行时点检。
     *
     * @return null 表示没有可用热词（或读取失败），调用方应保持热词关闭。
     */
    fun prepare(context: Context): String? {
        return try {
            val lines = context.assets.open(RAW).bufferedReader().use { it.readLines() }
            val kept = lines.map { it.trim().substringBeforeLast(':', it).trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && it.length >= MIN_WORD_LEN }
            if (kept.isEmpty()) {
                Log.w(TAG, "hotwords: asset empty after filter, skip")
                return null
            }
            Log.i(TAG, "hotwords ready n=${kept.size} score=$SCORE path=$RAW")
            RAW
        } catch (e: Throwable) {
            Log.w(TAG, "hotwords prepare failed ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /** 与 `tools/verify_hotwords.py` 的阈值保持一致：两字词会被单 token 白送分，反而带偏。 */
    private const val MIN_WORD_LEN = 3
}
