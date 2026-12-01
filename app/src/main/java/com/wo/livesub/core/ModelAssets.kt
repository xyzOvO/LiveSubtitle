package com.wo.livesub.core

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 模型包契约。模型全部随 APK 预置在 assets，运行时零联网。
 *
 * ASR：sherpa-onnx 直接经 AssetManager 读 assets 相对路径。
 * MT ：ONNX Runtime createSession(String) 只吃文件系统路径，先 copy 到 filesDir 再加载。
 *
 * 两套输出语言路由：
 *   mt/en/    = en→zh；mt/ja/ = ja→zh。
 *   v3 起只保留「外语 → 中文」两条路线：原 mt/en_ja（英→日）、mt/ja_en（日→英）
 *   已随 assets 一起裁掉，省 291MB——产品定位是给直播 / 影视配中文字幕，
 *   英日互译没有使用场景，留着只是白占安装包。
 *   每套都有 spm.tsv 与 decoder_with_past_model_quantized.onnx：ja 的成对 KV cache 图
 *   由 v4 ONNX 反推权重后重导，1.0.3 起 en / ja 两条路线都走 KV cache，旧注释已失效。
 *   源语 == 目标语时由 IdentityTranslator 透传，不加载 MT 权重。
 */
object ModelAssets {

    const val ASR_ENCODER = "asr/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01/encoder-epoch-99-avg-1.int8.onnx"
    const val ASR_DECODER = "asr/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01/decoder-epoch-99-avg-1.onnx"
    const val ASR_JOINER = "asr/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01/joiner-epoch-99-avg-1.int8.onnx"
    const val ASR_TOKENS = "asr/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01/tokens.txt"
    const val ASR_VAD = "asr/silero_vad.onnx"

    /**
     * 英文 ASR：whisper-base.en int8（encoder 28MB + decoder 125MB + tokens）。
     *
     * 1.0.x 一直用 tiny.en（103MB），短句够用但长句容易漏词；换成 base.en 后
     * 体积 +51MB、解码更慢（decoder 宽一倍），换来的是英文专有名词与连读处
     * 明显更稳。base.en 仍是英专模型，不支持多语种。
     */
    const val ASR_EN_ENCODER = "asr/sherpa-onnx-whisper-base.en/base.en-encoder.int8.onnx"
    const val ASR_EN_DECODER = "asr/sherpa-onnx-whisper-base.en/base.en-decoder.int8.onnx"
    const val ASR_EN_TOKENS = "asr/sherpa-onnx-whisper-base.en/base.en-tokens.txt"

    /**
     * 中文标点：ct-transformer（中文标点专用，词表 272727，中英混排）。
     * 用 int8 版（72MB）。float32 版是 281MB，官方两份都发了，实测 int8 的
     * 标点位置与 float32 一致到肉眼看不出差别，没有理由多背 209MB。
     * 只在中文定稿后跑一遍，草稿不跑；纯英文整句会被 Punctuator 直接放过。
     */
    const val PUNCT_MODEL = "punct/model.int8.onnx"
    const val PUNCT_TOKENS = "punct/tokens.json"

    /**
     * 中文 ASR：paraformer-zh 标准版 int8（中英双语，非流式 CTC）。
     * 与 zipformer 不同，它是**单图 + tokens.txt**，没有 encoder/decoder/joiner 三件套。
     *
     * 曾经用 small 版（82MB）是为了省体积、也让草稿路线跑得动；但真机对照显示
     * small 在同音字上明显更差（坚守→接守、植根→植跟、休戚与共→休妻与共），
     * 转录场景以准确为先，换成标准版 int8（217MB）。
     * 代价：草稿路线每 200ms 对最近 2 秒窗口重跑整段，大模型单次推理更久，
     * 首字与定稿延迟要重新实测（见 AsrEngine.DRAFT_INTERVAL_MS）。
     */
    const val ASR_ZH_MODEL = "asr/sherpa-onnx-paraformer-zh-2024-03-09/model.int8.onnx"
    const val ASR_ZH_TOKENS = "asr/sherpa-onnx-paraformer-zh-2024-03-09/tokens.txt"

    // 兼容常量：默认英语→中文。
    const val MT_ENCODER = "mt/en/encoder_model.onnx"
    const val MT_DECODER = "mt/en/decoder_model.onnx"
    const val MT_SOURCE_VOCAB = "mt/en/source_vocab.tsv"
    const val MT_TARGET_VOCAB = "mt/en/target_vocab.tsv"
    const val MT_CONFIG = "mt/en/config.tsv"

    val ASR_FILES: List<String> = asrFiles("en")
    val MT_FILES: List<String> = mtPaths("en", "zh").requiredFiles()

    data class MtPaths(
        val encoder: String,
        val decoder: String,
        val sourceVocab: String,
        val targetVocab: String,
        val config: String,
        val prefix: String,
        val spm: String,
        val withPastDecoder: String
    ) {
        fun requiredFiles(): List<String> =
            listOf(encoder, decoder, sourceVocab, targetVocab, config, spm)
    }

    /**
     * 源语归一化。**这是全链路的开关**：`zh` 不被识别时会被当成 en，
     * 于是中文语音会喂给 whisper-tiny.en，表现为一串英文乱码。
     */
    fun normalizeLang(lang: String?): String = when (lang) {
        "ja" -> "ja"
        "zh" -> "zh"
        else -> "en"
    }

    /**
     * v3 起输出语言固定中文。
     * 保留参数是为了兼容旧 Intent（MainActivity 仍会带 EXTRA_TARGET_LANG），
     * 也让 mtPaths / mtPresent 的签名契约不用改。
     */
    @Suppress("UNUSED_PARAMETER")
    fun normalizeTarget(lang: String?): String = "zh"

    fun asrFiles(lang: String?): List<String> = when (normalizeLang(lang)) {
        "en" -> listOf(ASR_EN_ENCODER, ASR_EN_DECODER, ASR_EN_TOKENS, ASR_VAD)
        "zh" -> listOf(ASR_ZH_MODEL, ASR_ZH_TOKENS, ASR_VAD)
        else -> listOf(ASR_ENCODER, ASR_DECODER, ASR_JOINER, ASR_TOKENS, ASR_VAD)
    }

    private fun routeDir(sourceLang: String?, targetLang: String?): String {
        val src = normalizeLang(sourceLang)
        val tgt = normalizeTarget(targetLang)
        if (src == tgt) return ""
        // 目标语恒为中文，只剩 en→zh / ja→zh 两条路线。
        // zh→zh 已在上面返回空串（IdentityTranslator 透传），不会有 mt/zh 目录。
        return if (src == "en") "mt/en" else "mt/ja"
    }

    fun mtPaths(lang: String?): MtPaths = mtPaths(lang, "zh")

    fun mtPaths(sourceLang: String?, targetLang: String?): MtPaths {
        val dir = routeDir(sourceLang, targetLang)
        if (dir.isEmpty()) throw IllegalArgumentException("identity route has no MT assets")
        return MtPaths(
            encoder = "$dir/encoder_model.onnx",
            decoder = "$dir/decoder_model.onnx",
            sourceVocab = "$dir/source_vocab.tsv",
            targetVocab = "$dir/target_vocab.tsv",
            config = "$dir/config.tsv",
            prefix = "$dir/prefix.txt",
            spm = "$dir/spm.tsv",
            withPastDecoder = "$dir/decoder_with_past_model_quantized.onnx"
        )
    }

    fun assetExists(context: Context, assetPath: String): Boolean = try {
        context.assets.open(assetPath).use { true }
    } catch (_: IOException) {
        false
    }

    fun asrPresent(context: Context): Boolean = asrPresent(context, "en")

    fun asrPresent(context: Context, lang: String?): Boolean =
        asrFiles(lang).all { assetExists(context, it) }

    fun mtPresent(context: Context): Boolean = mtPresent(context, "en", "zh")

    fun mtPresent(context: Context, lang: String?): Boolean = mtPresent(context, lang, "zh")

    fun mtPresent(context: Context, sourceLang: String?, targetLang: String?): Boolean {
        if (normalizeLang(sourceLang) == normalizeTarget(targetLang)) return false
        val p = mtPaths(sourceLang, targetLang)
        return p.requiredFiles().all { assetExists(context, it) }
    }

    fun missingAsr(context: Context): List<String> =
        asrFiles("en").filterNot { assetExists(context, it) }

    fun missingMt(context: Context): List<String> =
        MT_FILES.filterNot { assetExists(context, it) }

    /**
     * 模型资产拷到 filesDir 后再交给 ONNX Runtime。
     *
     * 先写同目录 `.tmp` 再 rename：进程被杀 / 两个模块同时首次加载同一个模型时，
     * 都不会留下「非空但截断」的坏文件（旧实现只判断 length>0，半写文件会被当成已缓存）。
     * `@Synchronized` 覆盖同进程内 Service 与「本地文字翻译」并发调用的情况。
     */
    @Synchronized
    @Throws(IOException::class)
    fun copyAssetToFile(context: Context, assetPath: String): String {
        val out = File(context.filesDir, "models/$assetPath")
        val parent = out.parentFile ?: context.filesDir
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("cannot create model dir: ${parent.absolutePath}")
        }
        // 只判断「存在且非空」会永远复用旧缓存：模型换版后新 asset 拷不进去。
        // 真机上因此踩过——ja 换成了带 present 输出的 decoder，设备仍在用旧的，
        // KV cache 路径静默失效、一直走 noCache。改成比对 asset 与目标的字节数。
        val assetLen = assetLength(context, assetPath)
        if (out.exists() && out.length() > 0L && (assetLen <= 0L || out.length() == assetLen)) {
            return out.absolutePath
        }
        val tmp = File(parent, out.name + ".tmp")
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(out)) {
                // rename 失败（目标被占用等）：退化为覆盖拷贝，保证最终文件完整。
                tmp.copyTo(out, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return out.absolutePath
    }

    /**
     * asset 的未压缩字节数；拿不到（asset 被压缩 / 平台不支持）时返回 -1，调用方退化为旧行为。
     * onnx/tsv 等已在 build.gradle 的 noCompress 里声明，正常都能拿到。
     */
    private fun assetLength(context: Context, assetPath: String): Long = try {
        context.assets.openFd(assetPath).use { it.length }
    } catch (_: IOException) {
        -1L
    }

    @Throws(IOException::class)
    fun readAssetText(context: Context, assetPath: String): String =
        context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }

    fun readAssetTextOrEmpty(context: Context, assetPath: String): String = try {
        readAssetText(context, assetPath)
    } catch (_: IOException) {
        ""
    }
}
