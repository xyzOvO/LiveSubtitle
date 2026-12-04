package com.wo.livesub.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

interface AsrListener {
    /** 监测到语音起点，携带 SystemClock.elapsedRealtime()；用于量「开口→首字」的端到端延迟。 */
    fun onSpeechStart(wallMs: Long) {}

    /** 模拟流式草稿，内容可随时改写；只用于显示，不翻译、不猜测后半句。 */
    fun onDraft(text: String)

    /**
     * VAD 判定一句话说完，定稿后才交给翻译。startMs / endMs 相对本次采集会话，仅用于 SRT。
     * @param speechStartWallMs 语音起点的 SystemClock.elapsedRealtime() 值，
     * 服务侧据此计算「语音起点 → 浮层首个译文字出现」的端到端延迟。 */
    fun onFinal(text: String, startMs: Long, endMs: Long, speechStartWallMs: Long)
}

/**
 * 日语 / 英语 ASR：sherpa-onnx OfflineRecognizer + Silero VAD。
 * 用的是 OFFLINE transducer（ReazonSpeech zipformer-ja），不是原生流式模型。
 * 音频采集线程只入队，识别在独立 worker 线程：offline recognize 是同步阻塞调用，
 * 早期版本直接在 AudioRecord.read 回调里跑，导致 AudioFlinger RecordThread
 * overflow 丢采样，ASR 定稿只剩 1–2 个字符。不要再把 recognize 挪回采集线程。
 * SileroVad 的 maxSpeechDuration 在 1.12.33 真机上挡不住 66 秒超长段，
 * 所以按墙钟 12s 主动 vad.flush() 强制定稿、再 reset()；超长段另按 12s 切片识别拼接。 */
class AsrEngine private constructor(
    private val recognizer: OfflineRecognizer,
    private val vad: Vad,
    private val listener: AsrListener,
    private val language: String,
    /** 快速模式：说满 2.5 秒后，短静音就提前切句，把长句的首字延迟砍一半。 */
    private val fastCut: Boolean,
    /**
     * 轻语模式（中/英/日通用）：耳语、气声、离麦克风很近时字幕本来就弱；
     * 这类收尾台词会和 YouTube 幻觉词表撞车，需要单独的判定豁免。 */
    private val lightMode: Boolean = false
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val VAD_WINDOW = 512
        // 英语草稿 400ms：whisper 解 2 秒窗口约 200ms，200ms 一拍等于满占空比，
        // 会把日语那个「队列积满丢帧」的问题原样复制到英语路径。
        private const val DRAFT_INTERVAL_MS = 400L
        // 语音起始后多久发第一版草稿：太早窗口里全是上一句的尾巴，太晚又是「不出字」。
        private const val FIRST_DRAFT_AFTER_MS = 400L
        // 日语草稿另给一档长间隔：ja 走 modified_beam_search，单次 2 秒窗口解码要
        // 300–600ms，200ms 一拍会一直追不上实时，worker 队列积到 20 秒后开始成片丢帧
        // （真机 2026-12-04：dropped 每 3 秒 +20，e2eFirst 被拖到 32.9s）。
        private const val DRAFT_INTERVAL_MS_JA = 900L

    // 段内有效语音不足这个长度就不发草稿：半截音频上解码只会让模型瞎猜
    // （真机 `るなじか五十` 就是 6 个字全是误听）。比字数判据更接近根因。
    private const val DRAFT_MIN_SPEECH_MS = 400L
        // 草稿只识别最近 2 秒窗口：offline 模型对整段音频重跑会把 CPU 打满。
        private const val DRAFT_WINDOW_SAMPLES = SAMPLE_RATE * 2
        private const val MAX_BUFFER_SAMPLES = SAMPLE_RATE * 4
        // 入队帧上限 200 × 100ms ≈ 20 秒，满则丢最旧并打点。
        private const val FRAME_QUEUE_CAPACITY = 200
        // 12 秒是单次识别的安全上界，超长段由 worker 按墙钟强制 flush。
        private const val MAX_SEGMENT_MS = 12_000L
        private const val MAX_RECOGNIZE_SAMPLES = SAMPLE_RATE * 12
        // 日语上限 10 秒：允许更大延迟换整句，同时避免 20 秒段把字幕拖到两句之前。
        private const val MAX_SEGMENT_MS_JA = 10_000L
        // 超长的兜底放行：spilledMs 超过上限后，要么再多等 800ms，要么等到 120ms 静音。
        private const val FLUSH_GRACE_MS = 800L
        private const val FLUSH_MIN_SILENCE_MS = 120L
        // VAD 一窗的实际时长（512 / 16000 ≈ 32ms），把静音累积换算成毫秒。
        private const val VAD_FRAME_MS = VAD_WINDOW * 1000L / SAMPLE_RATE
        // 快速模式：说满 2.5s 后改用短静音提前切句。
        private const val FAST_CUT_AFTER_MS = 2_500L
        private const val FAST_CUT_SILENCE_MS = 160L
        // 英语的爆破音闭塞本身就有 150–250ms 静音，门槛抬到 350ms 减少切在词中。
        private const val FAST_CUT_SILENCE_MS_EN = 350L
        // 快速模式的硬上限：说满这么久无条件切句（6s 是切词中与追画面之间的折中）。
        private const val FAST_MAX_SEGMENT_MS = 6_000L
        // 短停顿判定用能量而不是 vad.isSpeechDetected()：后者在 minSilenceDuration 窗口内一直为真。
        private const val QUIET_RMS = 0.012f
        // 识别线程数：四核以上给 4，出现 buffer overflow 就降回 3。
        private const val ASR_THREADS = 4
        // VAD 断句门槛按语种与场景分开。
        private const val VAD_THRESHOLD_DEFAULT = 0.5f
        private const val VAD_THRESHOLD_JA = 0.35f
        private const val VAD_THRESHOLD_LIGHT = 0.35f
        private const val VAD_THRESHOLD_LIGHT_JA = 0.28f
        private const val MIN_SILENCE_DURATION_JA = 1.0f
        private const val MIN_SILENCE_DURATION_EN = 0.6f
        private const val MIN_SILENCE_DURATION_ZH = 0.6f
        // 接缝去重阈值：日语假名密度高，5 字即可；英语 8 字起步。
        private const val MIN_OVERLAP_CHARS_JA = 5
        private const val MIN_OVERLAP_CHARS_ZH = 6
        private const val MIN_OVERLAP_CHARS_EN = 8
        // 去重后剩不下这么多字符，说明整段都是上一句的尾巴，直接丢弃。
        private const val MIN_KEEP_CHARS = 2
        // 记尾部供下一段查重叠的长度。
        private const val SEAM_TAIL_CHARS = 24
        private const val TAG = "LiveSubAsr"

        fun create(context: Context, listener: AsrListener): AsrEngine? =
            create(context, listener, "ja")

        fun create(context: Context, listener: AsrListener, lang: String?): AsrEngine? =
            create(context, listener, lang, false)

        fun create(
            context: Context,
            listener: AsrListener,
            lang: String?,
            fastCut: Boolean,
            lightMode: Boolean = false
        ): AsrEngine? {
            val language = ModelAssets.normalizeLang(lang)
            if (!ModelAssets.asrPresent(context, language)) return null
            val baseSilence = when (language) {
                "ja" -> MIN_SILENCE_DURATION_JA
                "zh" -> MIN_SILENCE_DURATION_ZH
                else -> MIN_SILENCE_DURATION_EN
            }
            val minSilence = if (lightMode && language != "ja") baseSilence + 0.15f else baseSilence
            // 轻语模式下中英再多等 0.15s：气声之间停顿更长，早切就会切在半句上。
            // 日语不参与这条加成，它本来就有 1.0s 的整句等待。
            // 日语一律不走 fastCut：气声上 160ms 能量判定基本随机，会切出「やめ」这种半句。
            val useFastCut = fastCut && language != "ja" && !lightMode
            // 只有 transducer 认 modified_beam_search，whisper/paraformer 忽略该字段。
            val useBeam = language == "ja"
            val vadThreshold = when {
                lightMode && language == "ja" -> VAD_THRESHOLD_LIGHT_JA
                lightMode -> VAD_THRESHOLD_LIGHT
                language == "ja" -> VAD_THRESHOLD_JA
                else -> VAD_THRESHOLD_DEFAULT
            }
            Log.i(
                TAG,
                "vad config lang=$language minSilence=${minSilence}s maxSpeech=20s " +
                    "fastCut=$useFastCut threshold=$vadThreshold light=$lightMode " +
                    "threads=$ASR_THREADS draft=${language != "zh"}"
            )
            var recognizer: OfflineRecognizer? = null
            var vad: Vad? = null
            try {
                // 日语热词：只在 transducer + modified_beam_search 下有效（greedy 会被静默忽略）。
                // 词表校验与文件写入都在 JaHotwords 里做，失败就返回 null，等于不开热词。
                val hotwordsPath = if (language == "ja" && useBeam) JaHotwords.prepare(context) else null
                val modelConfig = when (language) {
                    "en" -> OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = ModelAssets.ASR_EN_ENCODER,
                            decoder = ModelAssets.ASR_EN_DECODER,
                            language = "en",
                            task = "transcribe"
                        ),
                        tokens = ModelAssets.ASR_EN_TOKENS,
                        numThreads = ASR_THREADS,
                        debug = false,
                        provider = "cpu",
                        modelType = "whisper"
                    )

                    "zh" -> OfflineModelConfig(
                        paraformer = OfflineParaformerModelConfig(
                            model = ModelAssets.ASR_ZH_MODEL
                        ),
                        tokens = ModelAssets.ASR_ZH_TOKENS,
                        numThreads = ASR_THREADS,
                        debug = false,
                        provider = "cpu",
                        modelType = "paraformer"
                    )

                    else -> OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = ModelAssets.ASR_ENCODER,
                            decoder = ModelAssets.ASR_DECODER,
                            joiner = ModelAssets.ASR_JOINER
                        ),
                        tokens = ModelAssets.ASR_TOKENS,
                        numThreads = ASR_THREADS,
                        debug = false,
                        provider = "cpu",
                        modelType = "transducer",
                        // 只在真的带热词时才填：cjkchar 之外的值（含空串）在 C++ 里会 exit(-1)，
                        // 而空串是 Kotlin 侧的默认值，所以不开热词时也不能乱填别的。
                        modelingUnit = if (hotwordsPath != null) "cjkchar" else ""
                    )
                }
                // 解码方式只对 transducer 生效：whisper / paraformer 不读这个字段，
                // 传进来也不会报错，所以这里统一给值，不再按语种分支。
                val recognizerConfig = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelConfig,
                    decodingMethod = if (useBeam) "modified_beam_search" else "greedy_search",
                    // 热词走 Aho-Corasick 查表，每个 non-blank token 走一步，对几秒一段的
                    // 离线识别耗时影响可忽略；没有热词时这三个字段不生效。
                    hotwordsFile = hotwordsPath ?: "",
                    hotwordsScore = JaHotwords.SCORE,
                    maxActivePaths = 4
                )
                recognizer = OfflineRecognizer(assetManager = context.assets, config = recognizerConfig)

                val vadConfig = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = ModelAssets.ASR_VAD,
                        // 阈值按语种/模式取：气声能量低，0.5 直接判成静音。
                        threshold = vadThreshold,
                        // 停顿多久算一句说完：日语按「整句为界」放到 1.0s。
                        minSilenceDuration = minSilence,
                        // 最短语音时长：太短会把词间停顿当成一句话。
                        // 0.1s 会把连续对白按词间停顿切碎；0.4s 仍不足以覆盖日语句内换气
                        // （真机：定稿中位）。改按语种取，见上方常量。
                        minSpeechDuration = 0.3f,
                        windowSize = VAD_WINDOW,
                        maxSpeechDuration = 20f
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
                vad = Vad(assetManager = context.assets, config = vadConfig)
                return AsrEngine(recognizer, vad, listener, language, useFastCut, lightMode)
            } catch (t: Throwable) {
                try { vad?.release() } catch (_: Throwable) {}
                try { recognizer?.release() } catch (_: Throwable) {}
                return null
            }
        }
    }

    private val sessionStartMs = SystemClock.elapsedRealtime()
    // 定长环形缓冲：旧实现每样本装箱一次，且到上限后每帧整段搬移，改 FloatArray 后两项都消失。
    private val buffer = FloatRing(MAX_BUFFER_SAMPLES)
    private val vadPending = FloatArray(VAD_WINDOW)
    private var vadFill = 0
    // 本段语音的原始采样（上限 12s），强制切段时兜底用。
    private val segmentSamples = FloatRing(MAX_RECOGNIZE_SAMPLES)
    private val frames = ArrayBlockingQueue<FloatArray>(FRAME_QUEUE_CAPACITY)
    private var speechStarted = false
    private var segmentStartMs = 0L
    private var lastDraftAtMs = 0L
    // ---- 每 30 秒一行的运行指标：用来判断优化是否真的生效，而不是靠体感 ----
    private var lastStatAtMs = 0L
    private var statFrames = 0L
    private var statDropped = 0
    private var statDraftN = 0
    private var statDraftMs = 0L
    private var statFinalN = 0
    private var statFinalMs = 0L
    private var droppedFrames = 0
    // 连续非语音窗累计时长：快速模式据此在短静音处提前切句。
    private var silenceRunMs = 0L
    // 接缝去重状态：上一句定稿的尾部，以及下句是否需要查重叠。
    private var lastTail = ""
    private var dedupeNext = false
    /** 接缝去重阈值按语种取：日语假名密度高，门槛低；英语按词，门槛高。 */
    private val minOverlapChars = when (language) {
        "ja" -> MIN_OVERLAP_CHARS_JA
        "zh" -> MIN_OVERLAP_CHARS_ZH
        else -> MIN_OVERLAP_CHARS_EN
    }

    @Volatile
    private var closed = false

    /**
     * 音频读取线程只入队立即返回；VAD / 草稿 / 定稿全在 worker 线程。 */
    private val worker = Thread({
        run {
        // 队列帧足够覆盖预热耗时。
            try {
                val t0 = SystemClock.elapsedRealtime()
                recognize(FloatArray(SAMPLE_RATE / 2))
                Log.i(TAG, "warmupMs=${SystemClock.elapsedRealtime() - t0}")
            } catch (_: Throwable) {
            }
        }
        while (!closed) {
            val frame = try {
                frames.poll(200L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (frame == null) continue
            if (closed) break
            try {
                processFrame(frame)
            } catch (t: Throwable) {
                Log.w(TAG, "worker frame failed: ${t.javaClass.simpleName}")
            }
            statFrames++
            maybeLogStats()
        }
        // 资源由独占清理，避免与并发修改。
        vadFill = 0
        segmentSamples.clear()
        try { vad.release() } catch (_: Throwable) {}
        try { recognizer.release() } catch (_: Throwable) {}
    }, "livesub-asr-worker").apply { isDaemon = true }

    init { worker.start() }

    // 30 秒一行运行指标：丢帧率、草稿/定稿解码耗时均值。优化前后就拿这几列对比。
    private fun maybeLogStats() {
        val now = SystemClock.elapsedRealtime()
        if (lastStatAtMs == 0L) {
            lastStatAtMs = now
            return
        }
        val span = now - lastStatAtMs
        if (span < 30_000L) return
        val dropped = droppedFrames - statDropped
        val seen = statFrames
        val total = seen + dropped
        val rate = if (total > 0) dropped * 100L / total else 0L
        val draftAvg = if (statDraftN > 0) statDraftMs / statDraftN else 0L
        val finalAvg = if (statFinalN > 0) statFinalMs / statFinalN else 0L
        Log.i(
            TAG,
            "stats ${span / 1000}s frames=$seen dropped=$dropped dropRate=${rate}% " +
                "draft n=$statDraftN avg=${draftAvg}ms final n=$statFinalN avg=${finalAvg}ms"
        )
        lastStatAtMs = now
        statFrames = 0
        statDropped = droppedFrames
        statDraftN = 0
        statDraftMs = 0L
        statFinalN = 0
        statFinalMs = 0L
    }

    fun acceptWaveform(samples: FloatArray) {        if (closed || samples.isEmpty()) return
        val copy = samples.copyOf()
        if (!frames.offer(copy)) {
            frames.poll()
            droppedFrames++
            if (droppedFrames == 1 || droppedFrames % 20 == 0) {
                Log.w(TAG, "frame queue full, dropped=$droppedFrames")
            }
            frames.offer(copy)
        }
    }

    private fun processFrame(samples: FloatArray) {
        for (s in samples) {
            buffer.add(s)
            vadPending[vadFill++] = s
            if (vadFill >= VAD_WINDOW) {
                vadFill = 0
                vad.acceptWaveform(vadPending)
                val speaking = vad.isSpeechDetected()
                // 没在说话时只看「有没有起音」；已经在说话则只累计静音，供切句判定用。
                if (!speechStarted) {
                    if (speaking) {
                        speechStarted = true
                        segmentStartMs = SystemClock.elapsedRealtime()
                        // 首版草稿在 400ms 后就发（不等满一个间隔），否则开头一句要等
                        // 900ms 才有第一版，用户眼里「半天不出字」。
                        val firstDraftAfter = if (language == "ja") DRAFT_INTERVAL_MS_JA else DRAFT_INTERVAL_MS
                        lastDraftAtMs = segmentStartMs - firstDraftAfter + FIRST_DRAFT_AFTER_MS
                        silenceRunMs = 0L
                        segmentSamples.clear()
                        try { listener.onSpeechStart(segmentStartMs) } catch (_: Throwable) {}
                    }
                } else if (rmsOf(vadPending) < QUIET_RMS) {
                    silenceRunMs += VAD_FRAME_MS
                } else {
                    silenceRunMs = 0L
                }
            }
        }
        if (speechStarted) {
            for (s in samples) segmentSamples.add(s)
        }

        // 草稿：说话期间每隔一个间隔用 ring buffer 尾部重解一次，只给界面提示，
        // 不进历史也不落盘。中文不走草稿——paraformer 每拍重跑 2 秒窗口纯浪费。
        // 草稿要同时满足：非中文（paraformer 重跑浪费）、段内语音够长（不是刚开口）。
        val nowDraft = SystemClock.elapsedRealtime()
        if (speechStarted && language != "zh" &&
            nowDraft - segmentStartMs >= DRAFT_MIN_SPEECH_MS
        ) {
            val now = nowDraft
            val draftIntervalMs = if (language == "ja") DRAFT_INTERVAL_MS_JA else DRAFT_INTERVAL_MS
            if (now - lastDraftAtMs >= draftIntervalMs) {
                // 必须先记时间：编码事故修复时这行丢了，节流失效 → 每帧都跑一次 2 秒解码，
                // worker 长期 100% CPU，队列 20 秒积满后成片丢帧（真机 2026-12-04 16:09 复现）。
                lastDraftAtMs = now
                val window = buffer.tail(DRAFT_WINDOW_SAMPLES)
                val dt0 = SystemClock.elapsedRealtime()
                val draft = recognize(window).text
                statDraftMs += SystemClock.elapsedRealtime() - dt0
                statDraftN++
                if (draft.isNotBlank()) listener.onDraft(draft)
            }
        }

        // 在真机上没挡住段；
        val spilledMs = segmentSamples.length * 1000L / SAMPLE_RATE
        // 英语爆破音闭塞本身有 150–250ms 静音，快速模式门槛单独放宽。
        val fastSilenceMs = if (language == "en") FAST_CUT_SILENCE_MS_EN else FAST_CUT_SILENCE_MS
        val maxSegmentMs = when {
            fastCut -> FAST_MAX_SEGMENT_MS
            language == "ja" -> MAX_SEGMENT_MS_JA
            else -> MAX_SEGMENT_MS
        }
        // 超长强制切：攒到上限再多一档宽限，或到上限且已静音一小段，就收这一句。
        val longFlush = speechStarted && (
            spilledMs >= maxSegmentMs + FLUSH_GRACE_MS ||
                (spilledMs >= maxSegmentMs && silenceRunMs >= FLUSH_MIN_SILENCE_MS)
            )
        // 快速模式切：句中静音够了就切，代价是长句被切碎，只给按词停顿的语言开。
        val fastFlush = speechStarted && fastCut && !longFlush &&
            spilledMs >= FAST_CUT_AFTER_MS && silenceRunMs >= fastSilenceMs
        if (longFlush) {
            vad.flush()
            Log.i(TAG, "forceFlush afterMs=$spilledMs limitMs=$maxSegmentMs")
        } else if (fastFlush) {
            vad.flush()
            Log.i(TAG, "fastCut afterMs=$spilledMs silenceMs=$silenceRunMs")
        }
        val flushed = longFlush || fastFlush

        var produced = 0
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            produced++
            emitSegment(segment.samples, flushed)
        }
        if (flushed && produced == 0 && segmentSamples.length > 0) {
            // 没吐出段：用自己累积的音频定稿，避免这段语音直接消失。
            emitSegment(segmentSamples.toArray(), longFlush)
        }
        if (produced > 0 || flushed) {
            buffer.clear()
            vadFill = 0
            segmentSamples.clear()
            speechStarted = false
            silenceRunMs = 0L
        }
        if (flushed) {
            // 重置内部状态，避免下一帧重复触发；新语音会重新起段。
        }
    }

    private fun emitSegment(samples: FloatArray, forced: Boolean) {
        val t0 = SystemClock.elapsedRealtime()
        val (rawText, slices, speechEndSec) = recognizeSegmented(samples)
        val recMs = SystemClock.elapsedRealtime() - t0
        statFinalMs += recMs
        statFinalN++
        val segSec = samples.size.toFloat() / SAMPLE_RATE
        // 时间戳只统计到语音结束：切片模式下尾部静音不该算进这一句的时长。
        val speechMs = if (slices > 0) {
            (speechEndSec * 1000f).toLong()
        } else {
            (segSec * 1000f).toLong()
        }
        val seamText = if (dedupeNext && lastTail.isNotBlank()) {
            dropOverlap(lastTail, rawText)
        } else {
            rawText
        }
        if (seamText !== rawText) {
            if (seamText.length < MIN_KEEP_CHARS) {
                // 整段都是上一句的尾巴，没有新内容，不上屏。
                dedupeNext = false
                return
            }
            Log.i(
                TAG,
                "seam FIX chars=${rawText.length}->${seamText.length} minK=$minOverlapChars " +
                    "lang=$language raw=${rawText.take(40)}"
            )
        }
        // 同音替换逐语种查表：中文错字多来自同音，日语错词多来自同音汉字。
        // 闸门看到的必须是「将要上屏的文字」，所以纠错放在 check 之前。
        val fixedText = when (language) {
            "zh" -> ZhConfusions.fix(seamText)
            "ja" -> JaConfusions.fix(seamText)
            else -> seamText
        }
        val verdict = AsrQualityGate.check(fixedText, segSec, language, lightMode)
        if (!verdict.accepted) {
            Log.i(
                TAG,
                "gate DROP reason=${verdict.dropReason} segSec=$segSec recMs=$recMs " +
                    "slices=$slices forced=$forced chars=${seamText.length} text=${seamText.take(40)}"
            )
            dedupeNext = false
            return
        }
        if (verdict.note != null) {
            Log.i(TAG, "gate FIX note=${verdict.note} chars=${rawText.length}->${verdict.text.length}")
        }
        val finalText = verdict.text
        if (finalText.isNotBlank()) {
            val startRelMs = (segmentStartMs - sessionStartMs).coerceAtLeast(0L)
            // 结束时间按语音长度算，不按整段 buffer，避免静音把时间轴越拖越长。
            val endRelMs = startRelMs + speechMs
            Log.i(
                TAG,
                "final durMs=${endRelMs - startRelMs} segSec=$segSec recMs=$recMs " +
                    "slices=$slices forced=$forced chars=${finalText.length} text=${finalText.take(40)}"
            )
            // 记录尾巴供下一段查重叠：只有本段是强制切开时，下一段才可能重复这段的结尾。
            dedupeNext = forced
            listener.onFinal(finalText, startRelMs, endRelMs, segmentStartMs)
        } else {
            Log.i(TAG, "final EMPTY segSec=$segSec recMs=$recMs slices=$slices forced=$forced")
        }
    }

    /**
     * 超长段按 12s 切片识别后拼接，绕开 offline transducer 对长音频的退化。
     * @return (文本, 切片数, 真实语音结束秒数)。结束秒数是「最后一片的偏移 + 片内位置」，
     * 切片时必须累加偏移，否则只拿到最后一片的时间。 */
    private fun recognizeSegmented(samples: FloatArray): Triple<String, Int, Float> {
        if (samples.size <= MAX_RECOGNIZE_SAMPLES) {
            val one = recognize(samples)
            return Triple(one.text, 1, one.speechEndSec)
        }
        val sb = StringBuilder()
        var slices = 0
        var from = 0
        var endSec = 0f
        while (from < samples.size) {
            val end = minOf(from + MAX_RECOGNIZE_SAMPLES, samples.size)
            val part = recognize(samples.copyOfRange(from, end))
            slices++
            if (part.text.isNotBlank()) sb.append(part.text)
            if (part.speechEndSec > 0f) {
                val offsetSec = from.toFloat() / SAMPLE_RATE
                endSec = (offsetSec + part.speechEndSec).coerceAtMost(samples.size.toFloat() / SAMPLE_RATE)
            }
            from = end
        }
        return Triple(sb.toString().trim(), slices, endSec)
    }

    /**
     * 去掉 cur 开头与 prevTail 结尾重叠的部分。
     * VAD 段两端自带 padding，强制切点两侧会包含同一小截音频，识别出来就是重复；
     * 至少重合这么多个字符才认（按语种取值），避免误删正常口语里刻意的重复。 */
    private fun dropOverlap(prevTail: String, cur: String): String {
        val maxK = minOf(prevTail.length, cur.length, SEAM_TAIL_CHARS)
        for (k in maxK downTo minOverlapChars) {
            if (prevTail.regionMatches(prevTail.length - k, cur, 0, k, ignoreCase = true)) {
                return cur.substring(k).trimStart()
            }
        }
        return cur
    }

    private fun rmsOf(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += (s * s).toDouble()
        return sqrt(sum / samples.size).toFloat()
    }

    /** 一次 offline 识别的结果；speechEndSec 相对本次传入音频的起点（秒）。 */
    private data class RecResult(val text: String, val speechEndSec: Float)

    private fun recognize(samples: FloatArray): RecResult {
        if (samples.isEmpty()) return RecResult("", 0f)
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val text = result.text.trim()
            val ts = result.timestamps
            val dur = result.durations
            val limit = samples.size.toFloat() / SAMPLE_RATE
            val endSec = if (ts.isNotEmpty()) {
                val lastDur = if (dur.size == ts.size) dur[ts.size - 1] else 0f
                (ts[ts.size - 1] + lastDur).coerceIn(0f, limit)
            } else {
                limit
            }
            RecResult(text, endSec)
        } catch (_: Throwable) {
            RecResult("", 0f)
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    fun close() {
        closed = true
        frames.clear()
        worker.interrupt()
        // 不做 join：本方法由 Service.onDestroy() 在主线程调用，native decode 不可中断，
        // 等待会造成主线程卡死 / ANR。worker 退出时自行清理 buffer 并释放 native 资源。
    }
}

/**
 * 定长浮点环形缓冲：语义等价于「只保留最近 capacity 个样本」，但没有任何搬移。
 *
 * 替掉 ArrayList<Float> 是为了消掉两个常驻开销：
 * 1. 逐样本装箱——16kHz 下每秒 1.6 万个 Float 对象，GC 一直在抖；
 * 2. 到上限后 `subList(0, n).clear()` 每帧整段搬移——4 秒窗口等于每帧搬 6.4 万元素，
 *    连没人说话的时候也在搬。
 */
private class FloatRing(private val capacity: Int) {
    private val data = FloatArray(capacity)
    private var head = 0
    var length = 0
        private set

    fun clear() {
        head = 0
        length = 0
    }

    fun add(value: Float) {
        data[head] = value
        head = if (head + 1 == capacity) 0 else head + 1
        if (length < capacity) length++
    }

    /** 按时间顺序返回最近 n 个样本；不足 n 时返回全部。 */
    fun tail(n: Int): FloatArray {
        val k = if (n < length) n else length
        val out = FloatArray(k)
        if (k == 0) return out
        var at = head - k
        if (at < 0) at += capacity
        for (i in 0 until k) {
            out[i] = data[at]
            at++
            if (at == capacity) at = 0
        }
        return out
    }

    fun toArray(): FloatArray = tail(length)
}
