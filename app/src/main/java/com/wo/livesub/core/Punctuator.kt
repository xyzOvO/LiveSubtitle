package com.wo.livesub.core

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig

/**
 * 中文标点恢复。
 *
 * paraformer-zh 是 CTC 模型，输出**不带任何标点**——一段 12 秒、五六十个字
 * 连成一片，做字幕几乎没法读（真机对照里那 59 字的长句就是这个问题）。
 * 这里用 ct-transformer 在**定稿之后**补一遍标点，草稿不补：
 * 草稿每 200ms 重刷一次，插标点纯属白烧 CPU，而且草稿跳变时标点会来回闪。
 *
 * 三条硬约束：
 *  1. 只对中文调用。ct-transformer 的词表是 zh-en，喂日文会乱插。
 *  2. 模型 281MB float32，加载慢、占内存 → 懒加载，第一次真要补标点才开。
 *  3. **任何异常都必须退化成原文**。字幕缺一个逗号是瑕疵，丢一整句是事故。
 */
object Punctuator {

    private const val TAG = "LiveSubPunct"

    /** 补完标点后长度翻倍以上，只可能是模型吐了重复内容，按原文处理。 */
    private const val MAX_GROWTH = 2.0

    private var engine: OfflinePunctuation? = null
    private var unavailable = false

    private val PUNCT_CHARS = "，。、；：？！,.?!;:\"'“”‘’()（）《》[]【】—…·".toSet()

    /**
     * 给一句中文补标点。失败、模型缺失、输出异常时原样返回入参，不抛异常。
     * @Synchronized：sherpa-onnx 的 JNI 句柄不是线程安全的，而合并器 flush
     * 与正常定稿可能同时落到这里。
     */
    @Synchronized
    fun punctuate(context: Context, text: String): String {
        if (text.isBlank() || unavailable) return text
        // 纯英文整句直接放过：ct-transformer 的标点是中文标点，真机实测把
        // "they contain chlorophyll which helps create various colors" 插成
        // 「they contain clorrofill，which helps create various colors。」——
        // 中文逗号句号硬塞英文句子里比没有标点更糟。中文模式下夹几个人名英文词
        // 不会被这条拦下（占比不到七成），只有真的整句英文才跳过。
        if (asciiHeavy(text)) return text
        val e = engine ?: open(context) ?: return text
        val out = try {
            e.addPunctuation(text)
        } catch (t: Throwable) {
            Log.w(TAG, "punct_failed ${t.javaClass.simpleName}: ${t.message}")
            return text
        }
        if (out.isBlank()) return text
        if (out.length > text.length * MAX_GROWTH) {
            Log.w(TAG, "punct_overshoot in=${text.length} out=${out.length}")
            return text
        }
        return out
    }

    /** 非空白、非标点字符里 ASCII 占到七成以上，就当整句英文处理。 */
    private fun asciiHeavy(text: String): Boolean {
        var ascii = 0
        var total = 0
        for (c in text) {
            if (c.isWhitespace()) continue
            if (c in PUNCT_CHARS) continue
            total++
            if (c.code < 128) ascii++
        }
        return total > 0 && ascii * 10 >= total * 7
    }

    private fun open(context: Context): OfflinePunctuation? {        if (unavailable) return null
        if (!ModelAssets.assetExists(context, ModelAssets.PUNCT_MODEL)) {
            // 模型没打进包：降级成无标点，不阻断字幕。
            Log.w(TAG, "punct_asset_missing ${ModelAssets.PUNCT_MODEL}")
            unavailable = true
            return null
        }
        return try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val created = OfflinePunctuation(
                assetManager = context.assets,
                config = OfflinePunctuationConfig(
                    model = OfflinePunctuationModelConfig(
                        ctTransformer = ModelAssets.PUNCT_MODEL,
                        numThreads = 2,
                        debug = false,
                        provider = "cpu"
                    )
                )
            )
            Log.i(TAG, "punct_ready initMs=${android.os.SystemClock.elapsedRealtime() - t0}")
            created.also { engine = it }
        } catch (t: Throwable) {
            Log.w(TAG, "punct_init_failed ${t.javaClass.simpleName}: ${t.message}")
            unavailable = true
            null
        }
    }

    @Synchronized
    fun release() {
        try {
            engine?.release()
        } catch (_: Throwable) {
        }
        engine = null
    }
}
