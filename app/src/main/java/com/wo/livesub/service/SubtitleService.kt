package com.wo.livesub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.wo.livesub.MainActivity
import com.wo.livesub.R
import com.wo.livesub.core.AsrEngine
import com.wo.livesub.core.AsrListener
import com.wo.livesub.core.ApiConfig
import com.wo.livesub.core.ApiTranslator
import com.wo.livesub.core.AudioCapture
import com.wo.livesub.core.DisplayMode
import com.wo.livesub.core.FallbackTranslator
import com.wo.livesub.core.GlossaryTranslator
import com.wo.livesub.core.IdentityTranslator
import com.wo.livesub.core.ModelAssets
import com.wo.livesub.core.NeuralTranslator
import com.wo.livesub.core.OverlayController
import com.wo.livesub.core.PhraseBook
import com.wo.livesub.core.Punctuator
import com.wo.livesub.core.SegmentMerger
import com.wo.livesub.core.SettingsStore
import com.wo.livesub.core.StaleTranslationException
import com.wo.livesub.core.SubtitleLine
import com.wo.livesub.core.SubtitleRecorder
import com.wo.livesub.core.SubtitleState
import com.wo.livesub.core.TermGlossary
import com.wo.livesub.core.TranslationTimeoutException
import com.wo.livesub.core.Translator
import com.wo.livesub.core.renderLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class SubtitleService : Service(), AsrListener {

    companion object {
        const val ACTION_START = "com.wo.livesub.action.START"
        const val ACTION_STOP = "com.wo.livesub.action.STOP"
        const val ACTION_RETRY = "com.wo.livesub.action.RETRY"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_SOURCE_LANG = "sourceLang"
        const val EXTRA_TARGET_LANG = "targetLang"
        const val EXTRA_DISPLAY_MODE = "displayMode"
        const val EXTRA_FAST_CUT = "fastCut"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "livesubtitle"
        private const val QUEUE_CAPACITY = 8
        private const val SILENCE_HINT_MS = 4_000L
        private const val PERF_TAG = "LiveSubLatency"
        private const val WARMUP_TEXT = "hello"
        /** 草稿最短字符数：中日按字，英文走 englishDraftTooThin 另判。 */
        private const val DRAFT_MIN_CHARS = 5
        /** 只比上次多出几个字时不重译：译文开头不会变。 */
        private const val DRAFT_EXTEND_SKIP_CHARS = 6
        /** 草稿翻译节流：单次 100–200ms，1.2s 一次不会排满 worker。 */
        private const val DRAFT_TRANSLATE_MS = 1_200L
        /**
         * 英文草稿的碎片判据：按词数与结尾虚词判断，字符数对英文无效
         * （`We have` 只有 7 字符、`It's a` 6 字符，全都过得了 DRAFT_MIN_CHARS，
         * 但翻出来是「我们有」这种半句）。真机 294 条英文草稿里，1–2 词占 27%，
         * 以虚词结尾的占 20%。
         */
        private val EN_DRAFT_STOPWORDS = setOf(
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
            "am", "my", "your", "his", "her", "its", "our", "their",
            "we", "i", "you", "he", "she", "they", "it", "us", "them", "him",
            "of", "to", "in", "on", "at", "by", "with", "for", "from", "into",
            "and", "or", "but", "so", "if", "as", "that", "this", "these", "those",
            "have", "has", "had", "do", "does", "did",
            "will", "would", "can", "could", "should", "may", "might", "must",
            "not", "no", "yes", "very", "just", "also", "then", "than",
        )
        private const val EN_DRAFT_MIN_WORDS = 3

    /** 英文草稿太碎：词数不够，或停在虚词上（`in your seat. He was an` 这种）。 */
        private fun englishDraftTooThin(text: String): Boolean {
            val words = text.trim().split(WHITESPACE_RE).filter { it.isNotEmpty() }
            if (words.size < EN_DRAFT_MIN_WORDS) return true
            val tail = words.last().trim('.', ',', '!', '?', ';', ':', '"', '\'').lowercase()
            return tail in EN_DRAFT_STOPWORDS
        }

        private val WHITESPACE_RE = Regex("\\s+")
    }

    /** 浮层一次刷新要用的四路状态，避免 combine 里嵌套 Triple。 */
    private data class OverlaySnapshot(
        val lines: List<SubtitleLine>,
        val draft: String,
        val draftTrans: String,
        val partial: String
    )

    private data class PendingSegment(
        val version: Long,
        val source: String,
        val startMs: Long,
        val endMs: Long,
        val finalAtMs: Long = SystemClock.elapsedRealtime(),
        // 语音起点的绝对墙钟；补译路径为 0，不打端到端埋点。
        val speechStartWallMs: Long = 0L,
        val retryIndex: Int? = null
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /**
     * 字幕落盘的专用线程：单独一个单线程 executor + 独立 scope。
     *
     * 为什么不复用 serviceScope / Dispatchers.Default：那个池子在跑 ASR、草稿翻译和
     * 主翻译，定稿句子每句只有一次写盘机会，不该跟它们抢 CPU，更不该让文件 IO 去占
     * 翻译线程（会直接体现在 sentenceMs 上）。
     * 为什么不用 Dispatchers.IO：IO 池不保证先后顺序，同一秒内连出两句时可能后一句先落盘，
     * SRT 序号会错位；单线程天然串行，配合 SubtitleRecorder 里的 synchronized 双保险。
     * 为什么单独持有 executor：IO 异常/服务重启不能留下野线程，onDestroy 里要显式 shutdown。
     */
    private val recorderExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livesub-recorder").apply { isDaemon = true }
    }
    private val recorderDispatcher = recorderExecutor.asCoroutineDispatcher()
    private val recorderScope = CoroutineScope(SupervisorJob() + recorderDispatcher)
    private val pending = Channel<PendingSegment>(
        capacity = QUEUE_CAPACITY * 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val latestRequested = AtomicLong(0L)
    private val activeVersion = AtomicLong(0L)
    // 手动补译的目标行：重试时用它覆盖同一 index，而不是新加一行。
    @Volatile private var retryTarget: SubtitleLine? = null
    private val lineNo = AtomicLong(0L)

    @Volatile private var pipelineStarted = false
    @Volatile private var lastSoundAtMs = 0L
    @Volatile private var failureStatus: String? = null

    private var projection: MediaProjection? = null
    private var audio: AudioCapture? = null
    private var asr: AsrEngine? = null
    private var mediaProjectionManager: MediaProjectionManager? = null
    // 短段合并器：攒够一句才吐给翻译，null 表示还没创建。
    private var merger: SegmentMerger? = null
    // 术语表：译文落地前的统一替换。翻译协程与配置监听跨线程读写，必须。
    @Volatile private var glossary: List<TermGlossary.Entry> = emptyList()
    // 过载提示只弹一次，避免每句都刷一条状态。
    @Volatile private var overloadStatusShown = false
    // onDestroy 之后 recorderExecutor 已 shutdown，再 submit 会被拒。
    @Volatile private var recorderClosed = false

    /** 本次采集会话的起点墙钟：落盘要把会话内偏移折成绝对时间。 */
    @Volatile
    private var sessionStartWallMs = 0L
    // 短段合并：把切碎的半句攒成一句再翻译；定时由本服务的协程驱动。
    private var mergerFlushJob: Job? = null
    private var translator: Translator? = null
    /** 云档草稿 translator：无上下文、短超时、失败静默；离线档为 null 时复用主 translator。 */
    private var draftTranslator: Translator? = null

    /** 在途草稿任务：新草稿会取消它，保证同一时刻只有一个草稿请求。 */
    private var draftJob: kotlinx.coroutines.Job? = null

    /** 草稿序号：只有序号最新的那次允许把译文写进屏幕。 */
    @Volatile private var draftSeq = 0L
    private var overlay: OverlayController? = null
    private var modeLabel: String = ""
    private var sourceLang: String = "en"
    private var targetLang: String = "zh"
    private var displayMode: DisplayMode = DisplayMode.TRANSLATED
    private var fastCut = false
    private var lastStatusWasSilence = false
    // 草稿翻译：每 DRAFT_TRANSLATE_MS 最多一次。草稿会被 ASR 整体改写，
    // 所以同一句只在上次文本不再变化时才重新翻。
    @Volatile private var lastDraftSrc = ""
    /** 草稿译文被"回退型更新"拒绝的连续次数，到 3 就强制接受一次。 */
    private var draftRejectCount = 0
    // 语音起点墙钟：onSpeechStart 写入，端到端延迟埋点用；0 表示本次没有。
    @Volatile private var speechStartWallMs = 0L
    // 草稿翻译节流用的时间戳：距上次草稿翻译不足 DRAFT_TRANSLATE_MS 就不再发请求。
    // 主线程与翻译协程跨线程读写，所以字段本身是 @Volatile。
    private var lastDraftTransAtMs = 0L
    // 本句语音起点墙钟「首字是否已记」：量草稿路线的端到端首字延迟。
    @Volatile private var draftFirstLogged = false
    // 术语表：译文落地前的统一替换。翻译协程与配置监听跨线程读写，必须。
    private var glossaryListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.i(PERF_TAG, "onStartCommand ACTION_STOP -> stopSelf")
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_RETRY) {
            requestRetry()
            return START_NOT_STICKY
        }
        if (pipelineStarted) return START_NOT_STICKY
        sourceLang = ModelAssets.normalizeLang(intent?.getStringExtra(EXTRA_SOURCE_LANG))
        targetLang = ModelAssets.normalizeTarget(intent?.getStringExtra(EXTRA_TARGET_LANG))
        displayMode = parseDisplayMode(intent?.getStringExtra(EXTRA_DISPLAY_MODE))
        fastCut = intent?.getBooleanExtra(EXTRA_FAST_CUT, false) == true

        createNotificationChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        if (!permissionsReady()) {
            failAndStop(getString(R.string.status_waiting_permission))
            return START_NOT_STICKY
        }
        if (!ModelAssets.asrPresent(this, sourceLang)) {
            failAndStop(getString(R.string.status_model_missing))
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }
        if (resultCode != android.app.Activity.RESULT_OK || resultData == null) {
            failAndStop(getString(R.string.status_waiting_permission))
            return START_NOT_STICKY
        }

        // 顺序不能反：MediaProjection 必须在 startForeground 之后才允许获取。
        // 而且 token 不可复用，一次会话只取一次，所以这里现取现用。
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (_: Throwable) {
            null
        }
        if (mediaProjection == null) {
            failAndStop(getString(R.string.status_waiting_permission))
            return START_NOT_STICKY
        }
        projection = mediaProjection

        SubtitleState.clear()
        SubtitleState.setRunning(true)
        lastSoundAtMs = SystemClock.elapsedRealtime()
        // 先占住 pipelineStarted：下面整段是异步的，这期间用户再点一次开始不能重入。
        pipelineStarted = true

        // 建管线是重活：NeuralTranslator 要加载 ONNX（几百毫秒）、AudioCapture 构造要过
        // IAudioRecord binder（真机实测 375ms）。这些全放主线程会把首帧冻住，
        // 日志里那条 "msg 1 took 399ms" 就是它。View 相关（overlay）仍回主线程做。
        serviceScope.launch {
            val newTranslator = createTranslator()
            val newDraft = if (newTranslator != null) createDraftTranslator() else null
            // 轻语开关从设置里读：服务可能被系统重启，不能只依赖 Intent 里的值。
            val newAsr = if (newTranslator != null) {
                AsrEngine.create(this@SubtitleService, this@SubtitleService, sourceLang, fastCut, SettingsStore.lightMode(this@SubtitleService))
            } else {
                null
            }
            val newAudio = AudioCapture.create(mediaProjection)
            withContext(Dispatchers.Main.immediate) { startPipeline(newTranslator, newDraft, newAsr, newAudio) }
        }

        return START_NOT_STICKY
    }

    /** 管线就绪后回主线程收尾：建浮层、挂收集器、起三条循环。 */
    private fun startPipeline(
        newTranslator: Translator?,
        newDraft: Translator?,
        newAsr: AsrEngine?,
        newAudio: AudioCapture?
    ) {
        // 落盘用的会话起点墙钟：与 AsrEngine 的 sessionStartMs 几乎同时，差几毫秒不影响字幕对位。
        sessionStartWallMs = System.currentTimeMillis()
        Log.i(
            PERF_TAG,
            "startPipeline enter tr=${newTranslator != null} draft=${newDraft != null} " +
                "asr=${newAsr != null} audio=${newAudio != null}"
        )
        if (newTranslator == null) {
            failAndStop(getString(R.string.status_model_missing))
            return
        }
        translator = newTranslator
        draftTranslator = newDraft
        if (newAsr == null) {
            failAndStop(getString(R.string.status_model_missing))
            return
        }
        asr = newAsr
        if (newAudio == null) {
            failAndStop(getString(R.string.status_silence))
            return
        }
        audio = newAudio

        overlay = OverlayController(this)
        // 浮层必须在收集字幕之前真的加进 WindowManager，否则 update() 只是往没挂载的
        // 视图写文字：界面上什么也看不到。没有悬浮窗权限时 show() 返回 false，
        // 主界面历史照常可用，不阻断采集。
        if (overlay?.show() != true) {
            Log.w(PERF_TAG, "overlay not shown (SYSTEM_ALERT_WINDOW denied?)")
        }
        // 无时静默降级：主界面仍能看历史
        combine(
            SubtitleState.lines,
            SubtitleState.draft,
            SubtitleState.draftTranslation,
            SubtitleState.partialTranslation
        ) { lines, draft, draftTrans, partial ->
            OverlaySnapshot(lines, draft, draftTrans, partial)
        }.onEach { s ->
            overlay?.update(s.lines, s.draft, s.draftTrans, s.partial, displayMode)
        }.launchIn(mainScope)

        SubtitleState.setStatus(baseStatus())
        failureStatus = null
        merger = SegmentMerger(
            lang = sourceLang,
            emit = ::enqueueMerged,
            scheduleFlush = ::scheduleMergerFlush,
            log = { msg -> Log.i("LiveSubAsr", msg) }
        )
        // 术语表：运行中改配置也要下一句就生效，所以注册监听而不是启动时读一次。
        // 但监听只在「配置变化」时回调，启动时还得自己读一遍，否则内置译名与用户术语
        // 在第一次改动之前完全没生效（真机日志 terms=0 就是这么来的）。
        glossary = TermGlossary.load(this)
        glossaryListener?.let { TermGlossary.unregisterListener(this, it) }
        glossaryListener = TermGlossary.registerListener(this) { entries -> glossary = entries }
        Log.i(PERF_TAG, "pipeline start src=$sourceLang dst=$targetLang fastCut=$fastCut terms=${glossary.size} light=${SettingsStore.lightMode(this)}")

        // 3 天保留：会话启动清一次过期文件，清理放后台，不拖慢开跑。
        recorderScope.launch { SubtitleRecorder.purgeOld(this@SubtitleService) }

        startTranslationLoop()
        startSilenceWatcher()
        startCaptureLoop()
    }

    private fun createTranslator(): Translator? {
        if (sourceLang == targetLang) {
            modeLabel = getString(R.string.status_identity)
            return IdentityTranslator()
        }
        val apiCfg = ApiConfig.load(this)
        if (apiCfg.enabled && apiCfg.endpoint.isNotBlank() && apiCfg.model.isNotBlank()) {
            val api = ApiTranslator(apiCfg, isDraft = false, context = this)
            // 状态行要能看出「现在走的是云」，否则断网回落时用户分不清。
            modeLabel = getString(R.string.status_api)
            Log.i(PERF_TAG, "cloud translator on: provider=${apiCfg.providerName} model=${apiCfg.model} thinking=${apiCfg.thinking}")
            return FallbackTranslator(api, this, sourceLang, targetLang)
        }
        val neural = NeuralTranslator.create(this, sourceLang, targetLang)
        if (neural != null) {
            modeLabel = getString(R.string.status_neural)
            return neural
        }
        // 加载失败不再静默：状态栏标「模型加载失败词典演示模式」，并在记方向。
        modeLabel = if (ModelAssets.mtPresent(this, sourceLang, targetLang)) {
            getString(R.string.status_error_model)
        } else {
            getString(R.string.status_glossary)
        }
        return GlossaryTranslator(sourceLang)
    }

    /** 草稿：云档用独立的无上下文 / 短超时实例，失败静默且不持任何本地模型。 */
    private fun createDraftTranslator(): Translator? {
        if (sourceLang == targetLang) return null
        val cfg = ApiConfig.load(this)
        if (!cfg.enabled || cfg.endpoint.isBlank() || cfg.model.isBlank()) return null
        return ApiTranslator(cfg, isDraft = true, context = this)
    }

    private fun parseDisplayMode(raw: String?): DisplayMode = when (raw) {
        "BILINGUAL" -> DisplayMode.BILINGUAL
        "SOURCE_ONLY" -> DisplayMode.SOURCE_ONLY
        else -> DisplayMode.TRANSLATED
    }

    private fun failAndStop(status: String) {
        Log.i(
            PERF_TAG,
            "failAndStop status=$status\n" + Log.getStackTraceString(Throwable())
        )
        failureStatus = status
        SubtitleState.setStatus(status)
        // 失败也必须把按钮复位：旧代码只 stopSelf 不改 running，界面会永远停在「停止」。
        SubtitleState.setRunning(false)
        stopSelf()
    }

    private fun baseStatus(): String {
        val from = when (sourceLang) {
            "ja" -> getString(R.string.lang_japanese)
            "zh" -> getString(R.string.lang_chinese)
            else -> getString(R.string.lang_english)
        }
        val to = when (targetLang) {
            "ja" -> getString(R.string.lang_japanese)
            "en" -> getString(R.string.lang_english)
            else -> getString(R.string.lang_chinese)
        }
        return getString(R.string.status_capture, from, to) + " · " + modeLabel
    }

    private fun permissionsReady(): Boolean {
        val record = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val notify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return record && notify
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle(getString(R.string.notification_title))
        .setContentText(getString(R.string.notification_text))
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        .build()

    private fun startCaptureLoop() {
        val capture = audio ?: return
        val engine = asr ?: return
        serviceScope.launch {
            try {
                capture.startReading { samples ->
                    var peak = 0f
                    for (s in samples) {
                        val a = abs(s)
                        if (a > peak) peak = a
                    }
                    if (peak > 0.005f) lastSoundAtMs = SystemClock.elapsedRealtime()
                    engine.acceptWaveform(samples)
                }
            } catch (_: CancellationException) {
            } catch (_: Throwable) {
                SubtitleState.setStatus(getString(R.string.status_silence))
            }
        }
    }

    private fun startSilenceWatcher() {
        serviceScope.launch {
            while (isActive) {
                delay(1_000L)
                val silentFor = SystemClock.elapsedRealtime() - lastSoundAtMs
                if (silentFor > SILENCE_HINT_MS) {
                    if (!lastStatusWasSilence) {
                        SubtitleState.setStatus(getString(R.string.status_silence))
                        lastStatusWasSilence = true
                    }
                } else if (lastStatusWasSilence) {
                    SubtitleState.setStatus(baseStatus())
                    lastStatusWasSilence = false
                }
            }
        }
    }

    private fun startTranslationLoop() {
        serviceScope.launch {
            val engine = translator ?: return@launch
            // A5 首句预热：与真实句子串行（同一 OrtSession 不并发），把图优化、线程池、
            // 内存页的开销挪到第一句之前，避免用户第一句话额外等一次冷启动。
            // 离线引擎的 warmup 要真跑一次完整解码，冷启动反而更费，直接跳过。
            if (engine.label.contains("offline")) {
                Log.i(PERF_TAG, "warmup skipped label=${engine.label}")
            } else {
                try {
                    engine.translate(WARMUP_TEXT, isStale = { false })
                    Log.i(PERF_TAG, "warmup done label=${engine.label}")
                } catch (_: Throwable) {
                    Log.w(PERF_TAG, "warmup failed label=${engine.label}")
                }
            }

            // 标点模型预热：ct-transformer 是 285MB float32，首次加载实测 900ms，
            // 不预热的话这笔开销要落第一句中文上（用户正在等第一行字）。
            // 放在 IO 线程且让 300ms 路，避开 ASR/MT 自己的 warmup 抢 CPU。
            if (sourceLang == "zh") {
                launch(Dispatchers.IO) {
                    delay(300L)
                    val p0 = SystemClock.elapsedRealtime()
                    try {
                        Punctuator.punctuate(this@SubtitleService, "预热标点模型")
                        Log.i(PERF_TAG, "punctWarmMs=${SystemClock.elapsedRealtime() - p0}")
                    } catch (_: Throwable) {
                        Log.w(PERF_TAG, "punctWarm failed")
                    }
                }
            }

            while (isActive) {
                var item = pending.receive()
                // 过载保护：只译最新的待译版本；被跳过的定稿句以原文落行，不直接丢句。
                val skippedItems = ArrayList<PendingSegment>()
                var skipped = 0
                while (true) {
                    val next = pending.tryReceive().getOrNull() ?: break
                    skippedItems.add(item)
                    item = next
                    skipped++
                }
                if (skipped > 0) {
                    for (old in skippedItems) appendSourceOnly(old)
                    SubtitleState.setStatus(
                        baseStatus() + getString(R.string.status_overload, skipped)
                    )
                    overloadStatusShown = true
                }
                activeVersion.set(item.version)
                SubtitleState.setPartialTranslation("")

                val finalAtMs = item.finalAtMs
                val speechStartWallMs = item.speechStartWallMs
                var firstPartialLogged = false
                val onPartial: (String) -> Unit = { text ->
                    // 已作废的句子不再刷新译文前缀。
                    if (latestRequested.get() == activeVersion.get()) {
                        if (!firstPartialLogged) {
                            firstPartialLogged = true
                            val atMs = SystemClock.elapsedRealtime()
                            Log.i(PERF_TAG, "firstPartialMs=${atMs - finalAtMs} label=${engine.label}")
                            // 端到端首字延迟：语音起点 → 浮层出现第一个译文字。
                            // speechStartWallMs=0 表示补译路径，不计入实时指标。
                            if (speechStartWallMs > 0L) {
                                Log.i(
                                    PERF_TAG,
                                    "e2eFirstMs=${(atMs - speechStartWallMs).coerceAtLeast(0L)} " +
                                        "asrMs=${(finalAtMs - speechStartWallMs).coerceAtLeast(0L)} " +
                                        "label=${engine.label}"
                                )
                            }
                        }
                        try { SubtitleState.setPartialTranslation(text) } catch (_: Throwable) {}
                    }
                }

                // 译声纪律：新定稿句进来后，旧翻译结果作废（不猜测后半句、不写回旧行）。
                val isStale: () -> Boolean = {
                    !isActive || latestRequested.get() != activeVersion.get()
                }

                // 应答词整句直出：`はい` 这种没有语境可丢，走本地直出省掉一次云往返，
                // 也避免模型把它扩写成原文没有的句子。只在日语定稿上生效。
                val canned = if (sourceLang == "ja") PhraseBook.shortReply(item.source) else null
                val translated = if (canned != null) canned else try {
                    try {
                        withTimeout(NeuralTranslator.DEFAULT_DEADLINE_MS + 2_000L) {
                            engine.translate(item.source, isStale, onPartial)
                        }
                    } catch (_: TimeoutCancellationException) {
                        null
                    } catch (_: CancellationException) {
                        throw CancellationException("service stopped")
                    } catch (_: StaleTranslationException) {
                        // 译声纪律：旧结果作废，但这一句本身不能丢，保留原文。
                        continue
                    } catch (_: TranslationTimeoutException) {
                        null
                    } catch (_: Throwable) {
                        null
                    }
                } finally {
                    // 定稿、失败、作废都不残留半句译文。
                }
                Log.i(
                    PERF_TAG,
                    "sentenceMs=${SystemClock.elapsedRealtime() - finalAtMs} " +
                        "ok=${translated != null} label=${engine.label} " +
                        "src=${item.source.take(48)} dst=${translated?.take(56) ?: ""}"
                )

                if (!isActive || latestRequested.get() != activeVersion.get()) {
                    // 结果算完但已被新句作废：保留原文，不写回旧行、也不丢句。
                    appendSourceOnly(item)
                    continue
                }
                // 失败保留原文：不丢弃这句，用户可稍后手动补译。
                // 术语表只改译文：原文行必须保持原样，补译要拿它重跑。
                val text = if (translated != null) {
                    // 先 PhraseBook 再术语表：口头禅与「人名：」幻觉前缀必须在术语表之前剥掉，
                    // 否则术语表会把幻影名字当术语替换回一个更像真的译名。
                    TermGlossary.apply(PhraseBook.apply(translated), glossary)
                } else {
                    item.source
                }
                val line = SubtitleLine(
                    index = item.retryIndex ?: lineNo.getAndIncrement().toInt(),
                    startMs = item.startMs,
                    endMs = item.endMs,
                    source = item.source,
                    text = text
                )
                if (item.retryIndex != null) {
                    SubtitleState.replace(line.index, line)
                    retryTarget = null
                } else {
                    SubtitleState.append(line)
                    if (translated == null) {
                        retryTarget = line
                        refreshUntranslatedStatus()
                    }
                    // 定稿即落盘（开关关着时 recordFinal 内部直接返回）。
                    recordFinal(line)
                    // 有新行落地说明采集正常：状态复位放在这里，避免每句都刷一次状态行。
                }
                if (lastStatusWasSilence || overloadStatusShown) {
                    SubtitleState.setStatus(baseStatus())
                    lastStatusWasSilence = false
                    overloadStatusShown = false
                }
            }
        }
    }
    /**
     * 有句子没译出来时，把「未译 N 句」写进状态行。
     *
     * 旧行为只在「过载提示」那一次把状态改成 overload，之后就被下一次 baseStatus() 冲掉，
     * 用户看不出「这句只出了原文」。现在每次落地未译行都刷新一次，并在成功翻译后自动归零。
     */
    private fun refreshUntranslatedStatus() {
        val pending = SubtitleState.snapshot().count { it.text == it.source }
        if (pending <= 0) return
        SubtitleState.setStatus(
            getString(R.string.status_untranslated, pending) + " · " + modeLabel
        )
    }

    /** 过载 / 队列满 / 被新句作废时保留原文，用户可用「重试」补译这一句。 */
    private fun appendSourceOnly(segment: PendingSegment) {
        val line = SubtitleLine(
            index = segment.retryIndex ?: lineNo.getAndIncrement().toInt(),
            startMs = segment.startMs,
            endMs = segment.endMs,
            source = segment.source,
            text = segment.source
        )
        if (segment.retryIndex != null) {
            // 补译句被作废时只替换原行，不新增重复字幕。
        } else {
            SubtitleState.append(line)
            recordFinal(line)
            refreshUntranslatedStatus()
        }
    }

    /**
     * 定稿字幕自动落盘（开关关着时直接返回）。调用点只负责判断「什么时候算定稿」。
     *
     * 三条约束：
     * 1. 只在这句**真的新增了一行**时调用（补译走 SubtitleState.replace，同 index 换文本），
     *    再追加一次会在同一天的文件里留下两条时间相同、序号不同的重复字幕；
     * 2. 存的是上屏文本：和 SrtExporter 一样过 renderLine，保证自动保存的文件和用户手动
     *    导出的文件口径一致（BILINGUAL 下原文/译文的换行由 Recorder 压成空格）；
     * 3. 这里只读开关（SharedPreferences 首次读之后是内存 Map，微秒级），
     *    文件 IO 全部交给 recorderScope；launch 外包 try 是因为 onDestroy 之后
     *    executor 已 shutdown，再 submit 会被拒绝，异常绝不能冒回翻译链路。
     */
    private fun recordFinal(line: SubtitleLine) {
        if (recorderClosed) return
        if (!SettingsStore.saveSubtitles(this)) return
        val body = renderLine(line, displayMode)
        val startMs = line.startMs
        val endMs = line.endMs
        try {
            val base = if (sessionStartWallMs > 0L) sessionStartWallMs else System.currentTimeMillis()
            recorderScope.launch {
                // 会话内偏移 + 会话起点墙钟 = 绝对时间；Recorder 再折算成当天偏移写 SRT。
                SubtitleRecorder.append(
                    this@SubtitleService, base + startMs, base + endMs, body
                )
            }
        } catch (_: Throwable) {
            // 落盘失败不能冒回翻译链路：字幕已经在屏幕上，这里只记一次。
            Log.w(PERF_TAG, "recordFinal failed")
        }
    }

    private fun requestRetry() {
        if (!pipelineStarted) {
            // 服务没在跑却被 ACTION_RETRY 拉起时，别留一个没有通知的常驻实例。
            stopSelf()
            return
        }
        val line = retryTarget ?: SubtitleState.snapshot().lastOrNull { it.text == it.source } ?: return
        val version = latestRequested.incrementAndGet()
        pending.trySend(
            PendingSegment(version, line.source, line.startMs, line.endMs, retryIndex = line.index)
        )
    }

    override fun onSpeechStart(wallMs: Long) {
        speechStartWallMs = wallMs
        draftFirstLogged = false
    }

    override fun onDraft(text: String) {
        // 碎片草稿直接丢掉，连原文都不刷。
        // 丢掉之后浮层保持上一句不动，比每 200ms 闪一次「嗯」/「It's a」要稳。
        // 判据按语种分：中日按字（假名/汉字一个字就是一个信息单位），
        // 英文按词数 + 结尾词性（字符数对英文完全无效）。
        val tooThin = if (sourceLang == "en") {
            englishDraftTooThin(text)
        } else {
            text.trim().length < DRAFT_MIN_CHARS
        }
        if (tooThin) return
        // 原文立即显示；译文由草稿翻译异步补上，不阻塞 ASR 的 200ms 草稿节奏。
        SubtitleState.setDraft(text)
        maybeTranslateDraft(text)
    }

    /**
     * 草稿译文：说话过程中先把未定稿的这句翻出来，定稿到达时整句替换。
     *
     * 三条闸门缺一不可：
     * 1. 有定稿在排队（latestRequested != activeVersion）时直接放弃——定稿必须优先拿到 ONNX 会话；
     * 2. 文本没变不重译；
     * 3. 800ms 节流，单次翻译 100–200ms，不会把 worker 排满。
     */
    private fun maybeTranslateDraft(text: String) {
        if (displayMode == DisplayMode.SOURCE_ONLY) return
        // 纯气音直接本地出字：这类句子占 ASMR 场景很大一块，
        // 送出去翻译既慢又每次都换说法（"嗯…" / "唔…" / "嗯哼"）。
        PhraseBook.pureBreath(text)?.let {
            SubtitleState.setDraftTranslation(it)
            lastDraftSrc = text
            return
        }
        // 整句应答词（はい/ええ/うん/いいえ/なるほど）本地直出：没有语境可丢，
        // 省一次云往返；`はいります` 这类不会被命中（要求整串相等）。
        PhraseBook.shortReply(text)?.let {
            SubtitleState.setDraftTranslation(it)
            lastDraftSrc = text
            return
        }
        // 碎草稿不译：半句没有上下文，模型会自己补全（真机「どら焼きで」→「烤年糕啊」）。
        if (!PhraseBook.draftWorthTranslating(text, sourceLang)) return
        if (text.isBlank() || text == lastDraftSrc) return
        // 只是在上次译文后面多出几个字：译文开头不会变，跳过这次推理。
        if (text.startsWith(lastDraftSrc) &&
            text.length - lastDraftSrc.length < DRAFT_EXTEND_SKIP_CHARS
        ) return
        if (latestRequested.get() != activeVersion.get()) return
        // 草稿优先用轻量引擎（没配就退回主引擎）：草稿只活 1.2 秒，不值得占主引擎。
        val engine = draftTranslator ?: translator ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDraftTransAtMs < DRAFT_TRANSLATE_MS) return
        lastDraftSrc = text
        lastDraftTransAtMs = now
        // 草稿只保留最新一份：1900ms 超时 + 900ms 间隔必然重叠，不取消旧请求
        // 就会出现旧草稿覆盖新草稿（ADVISOR Q5 的实现约束）。
        draftJob?.cancel()
        // cancel() 只能打断挂起点：engine.translate 是阻塞调用，取消后它仍会跑完，
        // 回来的赋值又能把屏幕改回旧结果。所以再加一个单调序号，落地前比对。
        val mySeq = ++draftSeq
        draftJob = serviceScope.launch(Dispatchers.Default) {
            val t0 = SystemClock.elapsedRealtime()
            val out = try {
                // 草稿必须能被定稿打断：以前写死 isStale={false}，定稿要等草稿跑完才能拿到
                // ONNX 会话，既拖慢 sentenceMs 又白烧一次 CPU。
                // 草稿不进译文缓存：它每 1.2 秒变一次、几乎不重复，进去只会挤掉真正会复现的整句。
                engine.translate(
                    text,
                    isStale = { latestRequested.get() != activeVersion.get() },
                    cacheable = false
                )
            } catch (_: StaleTranslationException) {
                ""
            } catch (_: Throwable) {
                ""
            }
            // 不是最新的那一次草稿，结果一律丢弃（否则旧结果覆盖新结果）。
            if (mySeq != draftSeq) return@launch
            if (out.isNotBlank()) {
                val fixed = TermGlossary.apply(PhraseBook.apply(out), glossary)
                // 追加式保护：新译文必须以已提交的旧译文为前缀，否则判为改口、不写回。
                // 新草稿必须接在旧草稿后面。回退型更新会让浮层闪一下再改回去，
                // 观感上比"晚 200ms 出现"差得多。连续 3 次被拒就放行，免得永远卡在错误前缀。
                val prev = SubtitleState.draftTranslation.value
                val keepOld = prev.isNotBlank() && !fixed.startsWith(prev) &&
                    ++draftRejectCount < 3
                if (keepOld) return@launch
                draftRejectCount = 0
                SubtitleState.setDraftTranslation(fixed)
                val at = SystemClock.elapsedRealtime()
                // 草稿译文落地耗时：用来确认它没有把定稿链路拖慢。
                // 带上原文/译文：真机评质量时唯一的取样口（浮层是 overlay 窗口，
                // uiautomator 抓不到，截图又没法逐条对齐）。
                Log.i(
                    PERF_TAG,
                    "draftTransMs=${at - t0} chars=${fixed.length} " +
                        "src=${text.take(40)} dst=${fixed.take(48)}"
                )
                if (!draftFirstLogged && speechStartWallMs > 0L) {
                    draftFirstLogged = true
                    // 新口径：开口 → 屏幕上出现第一句（草稿）译文。
                    Log.i(PERF_TAG, "draftE2eMs=${(at - speechStartWallMs).coerceAtLeast(0L)}")
                }
            }
        }
    }


    override fun onFinal(text: String, startMs: Long, endMs: Long, speechStartWallMs: Long) {
        val p = SegmentMerger.Pending(
            source = text,
            startMs = startMs,
            endMs = endMs,
            speechStartWallMs = speechStartWallMs,
            finalAtMs = SystemClock.elapsedRealtime()
        )
        // hold 期间刻意不清草稿：继续刷新草稿，浮层不会空出一截；
        // 真正落地时由统一清，用户感知不到这段等待窗口。
        val m = merger
        if (m != null) m.onFinal(p) else enqueueMerged(p)
    }

    /**
     * 合并器吐出的一句话：清草稿、分配版本号、入翻译队列。
     * version 只在真正落地时递增，被合并掉的定稿不会让草稿 stale 判定空跳一拍。
     * finalAtMs 保留首段时刻，sentenceMs 会如实把 hold 等待计入，便于真机量化代价。
     */
    private fun enqueueMerged(p: SegmentMerger.Pending) {
        SubtitleState.setDraft("")
        SubtitleState.setPartialTranslation("")
        val version = latestRequested.incrementAndGet()
        // 中文在这补标点：paraformer 出的是无标点长串，落地前补一遍才好当字幕读。
        // 只有定稿走这一步，草稿（每 200ms 重刷）不补，避免白烧 CPU 和标点闪烁。
        val sourceText = if (sourceLang == "zh") {
            // punctuate 内部对模型加载失败已退回原文，这里不需要 try。
            val p0 = SystemClock.elapsedRealtime()
            val fixed = Punctuator.punctuate(this, p.source)
            Log.i(PERF_TAG, "punctMs=${SystemClock.elapsedRealtime() - p0} chars=${p.source.length}->${fixed.length} out=${fixed.take(80)}")
            fixed
        } else {
            p.source
        }
        val segment = PendingSegment(
            version, sourceText, p.startMs, p.endMs,
            finalAtMs = p.finalAtMs,
            speechStartWallMs = p.speechStartWallMs
        )
        val result = pending.trySend(segment)
        if (!result.isSuccess) {
            appendSourceOnly(segment)
            // 队列不可用时不丢句：直接以原文落行，后续可手动补译。
            Log.i(PERF_TAG, "queueFullKeepSource version=$version")
        }
    }

    private fun scheduleMergerFlush(delayMs: Long, seq: Long) {
        mergerFlushJob?.cancel()
        mergerFlushJob = serviceScope.launch {
            delay(delayMs)
            merger?.flush(seq = seq)
        }
    }

    override fun onDestroy() {
        // 用户点停止、系统杀服务、失败退出都走这里：按钮与状态必须复位。
        SubtitleState.setRunning(false)
        if (failureStatus == null) {
            SubtitleState.setStatus(getString(R.string.status_idle))
        }
        // 复位之后再打日志：这条日志要看的是「退出后界面处于什么状态」，
        // 打在复位之前只会永远显示 running=true，误导排查。
        Log.i(PERF_TAG, "onDestroy status=${SubtitleState.status.value} running=${SubtitleState.running.value}")
        pipelineStarted = false
        // 停止前把暂缓的半句吐出来，绝不因为服务退出丢句子。
        mergerFlushJob?.cancel()
        mergerFlushJob = null
        try { merger?.flush("STOP") } catch (_: Throwable) {}
        merger = null
        glossaryListener?.let { TermGlossary.unregisterListener(this, it) }
        glossaryListener = null
        serviceScope.cancel()
        mainScope.cancel()
        // 落盘线程收尾：先关入口再 shutdown，否则 shutdown 之后 recordFinal 的 launch
        // 仍会往已关闭的 executor 提交（守卫永远为假）。
        recorderClosed = true
        recorderExecutor.shutdown()
        try { audio?.close() } catch (_: Throwable) {}
        try { asr?.close() } catch (_: Throwable) {}
        Punctuator.release()
        try { draftJob?.cancel() } catch (_: Throwable) {}
        draftJob = null
        try { draftTranslator?.close() } catch (_: Throwable) {}
        try { translator?.close() } catch (_: Throwable) {}
        try { overlay?.dismiss() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        audio = null
        asr = null
        translator = null
        draftTranslator = null
        overlay = null
        projection = null
        SubtitleState.setPartialTranslation("")
        SubtitleState.setRunning(false)
        if (failureStatus == null) {
            SubtitleState.setStatus(getString(R.string.status_stopped))
        }
        super.onDestroy()
    }
}
