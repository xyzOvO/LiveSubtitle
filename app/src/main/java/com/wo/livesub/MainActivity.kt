package com.wo.livesub

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.wo.livesub.core.ApiConfig
import com.wo.livesub.core.ApiTranslator
import com.wo.livesub.core.DisplayMode
import com.wo.livesub.core.FallbackTranslator
import com.wo.livesub.core.IdentityTranslator
import com.wo.livesub.core.NeuralTranslator
import com.wo.livesub.core.SettingsStore
import com.wo.livesub.core.ShortGlossary
import com.wo.livesub.core.SrtExporter
import com.wo.livesub.core.SubtitleLine
import com.wo.livesub.core.SubtitleState
import com.wo.livesub.core.TermGlossary
import com.wo.livesub.core.Translator
import com.wo.livesub.core.renderLine
import com.wo.livesub.service.SubtitleService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var history: TextView
    private lateinit var historyScroll: android.widget.ScrollView
    private lateinit var btnStart: Button
    // btn_stop 已并入 btnStart：同一个按钮按 SubtitleState.running 判断显示「开始」还是「停止」，
    // 不再单独建控件，也就没有两个按钮都灰着的状态。
    private lateinit var btnOverlay: Button
    private lateinit var btnRetry: Button
    private lateinit var btnClearHistory: Button
    private lateinit var tvApiSummary: TextView
    private lateinit var langJa: RadioButton
    private lateinit var langEn: RadioButton
    private lateinit var langZh: RadioButton
    private lateinit var chkBilingual: CheckBox
    private lateinit var chkFastCut: CheckBox
    private lateinit var switchLightMode: Switch
    private lateinit var switchSaveSubtitles: Switch
    private lateinit var tvVersion: TextView
    // 三个 tab 共用一块内容区，切的是容器 visibility；底栏文字色与指示条跟着切。
    // 工程没有 material 依赖，用不了 TabLayout，只能自己维护这三处。
    private lateinit var tabContentLang: View
    private lateinit var tabContentTranslate: View
    private lateinit var tabContentSettings: View
    private lateinit var tabLang: TextView
    private lateinit var tabTranslate: TextView
    private lateinit var tabSettings: TextView
    private lateinit var tabIndicatorLang: View
    private lateinit var tabIndicatorTranslate: View
    private lateinit var tabIndicatorSettings: View
    private lateinit var etTextInput: EditText
    private lateinit var btnTextTranslate: Button
    private lateinit var btnTextClear: Button
    private lateinit var btnTextCopy: Button
    private lateinit var tvTextResult: TextView
    private lateinit var tvTextSource: TextView
    private lateinit var etGlossary: EditText
    private lateinit var tvGlossaryStatus: TextView

    private lateinit var chkApiEnabled: CheckBox
    private lateinit var spinnerApiProvider: Spinner
    private lateinit var etApiEndpoint: EditText
    private lateinit var etApiModel: EditText
    private lateinit var etApiKey: EditText
    private lateinit var spinnerApiThinking: Spinner
    private lateinit var etApiContext: EditText
    private lateinit var btnApiModels: Button

    private val appPrefs by lazy { getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE) }
    private var syncingFastCut = false
    // 用户是否手改过端点 / 模型：改过就别被 provider 预设覆盖；拉取模型列表后也算手改。
    private var modelTouched = false
    private var endpointTouched = false
    private var providerReady = false
    private var runButtonRunning: Boolean? = null
    // 上次应用过的按钮态：状态流每来一句字幕都会重发一次，这里做幂等判断，
    // 否则每句都重设一次背景，按下的水波会一直被打断。

    // 文字翻译单独持一个 translator：换语向或换配置才重建，按 textTranslatorKey 判断。
    private var textTranslator: Translator? = null
    private var textTranslatorKey = ""
    private var lastTextResult = ""

    // 渲染总线：partial 每来一个 token 就发一次（10–20Hz），直接照单全渲染会让主线程满负荷。
    // CONFLATED 只保留最新一帧，主线程忙时中间帧自动丢弃。
    private val renderBus = Channel<RenderState>(Channel.CONFLATED)
    private var lastRender: RenderState? = null
    // 历史块按 List 引用缓存：SubtitleState 每次都是整块替换，引用变才需要重拼 200 行。
    private var cachedLines: List<SubtitleLine>? = null
    private var cachedMode: DisplayMode? = null
    private var cachedRecent = ""
    private var lastHistoryText = ""
    private var lastScrollLen = -1

    // 只有「快速模式」需要跨启动保留：它影响切句策略，用户调一次就该记住；
    // 起按源语种分开记，日语英语互不影响。
    // 程序化同步复选框时屏蔽写盘监听，避免切换语种把值写串。

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            val record = granted[Manifest.permission.RECORD_AUDIO] == true
            val notify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                granted[Manifest.permission.POST_NOTIFICATIONS] == true
            if (record && notify) {
                requestProjection()
            } else {
                status.text = getString(R.string.status_waiting_permission)
            }
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK || result.data == null) {
                status.text = getString(R.string.status_waiting_permission)
                return@registerForActivityResult
            }
            val intent = Intent(this, SubtitleService::class.java).apply {
                action = SubtitleService.ACTION_START
                putExtra(SubtitleService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(SubtitleService.EXTRA_RESULT_DATA, result.data)
                putExtra(SubtitleService.EXTRA_SOURCE_LANG, selectedSourceLang())
                putExtra(SubtitleService.EXTRA_TARGET_LANG, selectedTargetLang())
                putExtra(SubtitleService.EXTRA_DISPLAY_MODE, selectedDisplayMode().name)
                putExtra(SubtitleService.EXTRA_FAST_CUT, chkFastCut.isChecked)
            }
            ContextCompat.startForegroundService(this, intent)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        wireButtons()
        observeState()
        // 服务正在跑（例如从通知点进来）时，不能把状态覆盖成「未启动」。
        if (!SubtitleState.running.value) {
            SubtitleState.setStatus(getString(R.string.status_idle))
        }
    }

    private fun bindViews() {
        status = findViewById(R.id.status)
        history = findViewById(R.id.history)
        historyScroll = findViewById(R.id.history_scroll)
        btnStart = findViewById(R.id.btn_start)
        btnOverlay = findViewById(R.id.btn_overlay)
        btnRetry = findViewById(R.id.btn_retry)
        btnClearHistory = findViewById(R.id.btn_clear_history)
        langJa = findViewById(R.id.lang_ja)
        langEn = findViewById(R.id.lang_en)
        langZh = findViewById(R.id.lang_zh)
        chkBilingual = findViewById(R.id.chk_bilingual)
        chkFastCut = findViewById(R.id.chk_fast_cut)
        // 恢复上次选的源语（要在读 fastCut 之前，否则会按默认英语取到别的语种的档）。
        when (appPrefs.getString(KEY_SOURCE_LANG, null)) {
            "ja" -> langJa.isChecked = true
            "zh" -> langZh.isChecked = true
            "en" -> langEn.isChecked = true
        }
        // 老版本只有一个 fast_cut 键，升级用户按语种分键后要先迁移，否则设置回到默认。
        migrateFastCutPrefs()
        // 先恢复状态再挂监听，避免初始化时误触发一次写盘和。
        chkFastCut.isChecked = appPrefs.getBoolean(fastCutKey(selectedSourceLang()), false)
        chkFastCut.setOnCheckedChangeListener { _, checked ->
            if (syncingFastCut) return@setOnCheckedChangeListener
            appPrefs.edit().putBoolean(fastCutKey(selectedSourceLang()), checked).apply()
            if (SubtitleState.running.value) {
                Toast.makeText(this, getString(R.string.fast_cut_need_restart), Toast.LENGTH_SHORT).show()
            }
        }
        // 切换源语种时把复选框切到该语种自己的设置；运行中语言按钮是禁用的，不会中途串值。
        findViewById<RadioGroup>(R.id.lang_group).setOnCheckedChangeListener { _, _ ->
            appPrefs.edit().putString(KEY_SOURCE_LANG, selectedSourceLang()).apply()
            syncFastCutForLang()
            if (!SubtitleState.running.value) {
                chkBilingual.isEnabled = selectedSourceLang() != "zh"
            }
        }
        etTextInput = findViewById(R.id.et_text_input)
        btnTextTranslate = findViewById(R.id.btn_text_translate)
        btnTextClear = findViewById(R.id.btn_text_clear)
        btnTextCopy = findViewById(R.id.btn_text_copy)
        tvTextResult = findViewById(R.id.tv_text_result)
        tvTextSource = findViewById(R.id.tv_text_source)
        etGlossary = findViewById(R.id.et_glossary)
        tvGlossaryStatus = findViewById(R.id.tv_glossary_status)
        switchSaveSubtitles = findViewById(R.id.switch_save_subtitles)
        switchSaveSubtitles.isChecked = SettingsStore.saveSubtitles(this)
        switchSaveSubtitles.setOnCheckedChangeListener { _, v ->
            SettingsStore.setSaveSubtitles(this@MainActivity, v)
        }
        switchLightMode = findViewById(R.id.switch_light_mode)
        switchLightMode.isChecked = SettingsStore.lightMode(this)
        switchLightMode.setOnCheckedChangeListener { _, v ->
            SettingsStore.setLightMode(this@MainActivity, v)
        }
        tvVersion = findViewById(R.id.tv_version)
        tvVersion.text = getString(R.string.version_format, appVersionName().ifBlank { "—" })
        setupGlossary()
        setupApiEntry()
        setupTabs()
    }

    /** 云配置表单：选中服务商自动填预设，用户可覆盖 endpoint / model；保存前校验。 */
    /** 设置页只留一行摘要；所有字段都在弹窗里，点开才出现。 */
    private fun setupApiEntry() {
        tvApiSummary = findViewById(R.id.tv_api_summary)
        updateApiSummary()
        findViewById<Button>(R.id.btn_api_open).setOnClickListener { openApiDialog() }
    }

    /** 摘要行：一句话说清当前是否走云翻译、用的哪个服务商。 */
    private fun updateApiSummary() {
        val cfg = ApiConfig.load(this)
        tvApiSummary.text = if (!cfg.enabled) {
            getString(R.string.api_summary_off)
        } else {
            val label = ApiConfig.Provider.entries.firstOrNull { it.name == cfg.providerName }?.label
                ?: cfg.providerName
            getString(R.string.api_summary_on, label, cfg.model)
        }
    }

    private fun openApiDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_api_config, null)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.section_api)
            .setView(dialogView)
            .setNegativeButton(R.string.cancel, null)
            .create()
        chkApiEnabled = dialogView.findViewById(R.id.chk_api_enabled)
        spinnerApiProvider = dialogView.findViewById(R.id.spinner_api_provider)
        etApiEndpoint = dialogView.findViewById(R.id.et_api_endpoint)
        etApiModel = dialogView.findViewById(R.id.et_api_model)
        etApiKey = dialogView.findViewById(R.id.et_api_key)
        spinnerApiThinking = dialogView.findViewById(R.id.spinner_api_thinking)
        etApiContext = dialogView.findViewById(R.id.et_api_context)
        btnApiModels = dialogView.findViewById(R.id.btn_api_models)

        val providers = ApiConfig.Provider.entries.toTypedArray()
        spinnerApiProvider.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, providers.map { it.label })
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinnerApiThinking.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(getString(R.string.api_thinking_auto), getString(R.string.api_thinking_off), getString(R.string.api_thinking_on))
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        val cfg = ApiConfig.load(this)
        chkApiEnabled.isChecked = cfg.enabled
        spinnerApiProvider.setSelection(providers.indexOfFirst { it.name == cfg.providerName }.coerceAtLeast(0))
        etApiEndpoint.setText(cfg.endpoint)
        etApiModel.setText(cfg.model)
        etApiKey.setText(cfg.apiKey)
        spinnerApiThinking.setSelection(
            when (cfg.thinking) {
                ApiConfig.Thinking.AUTO -> 0
                ApiConfig.Thinking.DISABLED -> 1
                ApiConfig.Thinking.ENABLED -> 2
            }
        )
        etApiContext.setText(cfg.contextN.toString())

        etApiEndpoint.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { endpointTouched = true }
        })
        etApiModel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { modelTouched = true }
        })
        spinnerApiProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                // Spinner 首次布局会补发一次回调，那时回填还没跑完，不能拿预设覆盖用户已填的值。
                if (!providerReady) return
                val p = providers[position]
                if (!endpointTouched && p.endpoint.isNotBlank()) etApiEndpoint.setText(p.endpoint)
                if (!modelTouched && p.model.isNotBlank()) etApiModel.setText(p.model)
                if (p.needKey && etApiKey.text.isBlank()) {
                    Toast.makeText(this@MainActivity, getString(R.string.api_warn_key), Toast.LENGTH_SHORT).show()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spinnerApiProvider.post { providerReady = true }

        btnApiModels.setOnClickListener { fetchModels() }

        dialogView.findViewById<Button>(R.id.btn_api_save).setOnClickListener {
            val endpoint = etApiEndpoint.text.toString().trim()
            val model = etApiModel.text.toString().trim()
            if (chkApiEnabled.isChecked && (endpoint.isEmpty() || model.isEmpty())) {
                etApiEndpoint.error = getString(R.string.api_endpoint)
                etApiModel.error = getString(R.string.api_model)
                return@setOnClickListener
            }
            val ctxN = etApiContext.text.toString().trim().toIntOrNull()?.coerceIn(0, 10) ?: 3
            ApiConfig.save(
                this,
                enabled = chkApiEnabled.isChecked,
                provider = providers[spinnerApiProvider.selectedItemPosition].name,
                endpoint = endpoint,
                model = model,
                apiKey = etApiKey.text.toString().trim(),
                thinking = when (spinnerApiThinking.selectedItemPosition) {
                    1 -> ApiConfig.Thinking.DISABLED.name.lowercase()
                    2 -> ApiConfig.Thinking.ENABLED.name.lowercase()
                    else -> ApiConfig.Thinking.AUTO.name.lowercase()
                },
                contextN = ctxN,
            )
            etApiContext.setText(ctxN.toString())
            Toast.makeText(this, getString(R.string.api_saved), Toast.LENGTH_SHORT).show()
            updateApiSummary()
            dialog.dismiss()
            if (SubtitleState.running.value) {
                Toast.makeText(this, getString(R.string.fast_cut_need_restart), Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }

    /** 从当前 endpoint 推导 /models 地址，拉 OpenAI 兼容模型列表供选择。 */
    private fun fetchModels() {
        val raw = etApiEndpoint.text.toString().trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, getString(R.string.api_models_empty), Toast.LENGTH_SHORT).show()
            return
        }
        val endpoint = raw.trimEnd('/')
        val modelsUrl = when {
            endpoint.endsWith("/chat/completions") -> endpoint.removeSuffix("/chat/completions") + "/models"
            endpoint.endsWith("/completions") -> endpoint.removeSuffix("/completions") + "/models"
            endpoint.endsWith("/models") -> endpoint
            else -> endpoint.trimEnd('/') + "/models"
        }
        val key = etApiKey.text.toString().trim()
        btnApiModels.isEnabled = false
        btnApiModels.text = getString(R.string.api_models_loading)
        lifecycleScope.launch(Dispatchers.IO) {
            val ids: List<String> = try {
                val conn = java.net.URL(modelsUrl).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 3_000
                conn.readTimeout = 6_000
                if (key.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $key")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw RuntimeException("HTTP $code")
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val arr = JSONObject(body).optJSONArray("data")
                    (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                        arr?.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
                    }.sorted()
                } finally { conn.disconnect() }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, getString(R.string.api_models_error, e.message ?: "error"), Toast.LENGTH_LONG).show()
                }
                emptyList()
            }
            withContext(Dispatchers.Main) {
                btnApiModels.isEnabled = true
                btnApiModels.text = getString(R.string.api_models)
                if (ids.isEmpty()) {
                    Toast.makeText(this@MainActivity, getString(R.string.api_models_empty), Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val current = etApiModel.text.toString().trim()
                val items = (listOf(current).filter { it.isNotEmpty() } + ids).distinct().toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(R.string.api_model)
                    .setItems(items) { _, which ->
                        etApiModel.setText(items[which])
                        modelTouched = true
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** 快速模式按源语种分别保存：ja / en / zh 各记一次，互不串味。 */
    private fun fastCutKey(lang: String): String = when (lang) {
        "ja" -> KEY_FAST_CUT_JA
        "zh" -> KEY_FAST_CUT_ZH
        else -> KEY_FAST_CUT_EN
    }

    /**
     * 旧版（≤1.0.5）只有一个全局 fast_cut。升级后把它的值铺成两个语种的初值，
     * 用户原来的设置不会丢；只跑一次，之后两个 key 各自独立演化。 */
    private fun migrateFastCutPrefs() {
        if (appPrefs.contains(KEY_FAST_CUT_JA) || appPrefs.contains(KEY_FAST_CUT_EN)) return
        val legacy = appPrefs.getBoolean(KEY_FAST_CUT_LEGACY, false)
        appPrefs.edit()
            .putBoolean(KEY_FAST_CUT_JA, legacy)
            .putBoolean(KEY_FAST_CUT_EN, legacy)
            .apply()
    }

    /** 切换源语种时把复选框切到该语种自己的值；程序化赋值期间不写盘。 */
    private fun syncFastCutForLang() {
        syncingFastCut = true
        chkFastCut.isChecked = appPrefs.getBoolean(fastCutKey(selectedSourceLang()), false)
        syncingFastCut = false
    }

    private fun wireButtons() {
        btnStart.setOnClickListener {
            if (SubtitleState.running.value) {
                stopService(Intent(this, SubtitleService::class.java))
            } else {
                startFlow()
            }
        }
        btnRetry.setOnClickListener {
            startService(Intent(this, SubtitleService::class.java).apply {
                action = SubtitleService.ACTION_RETRY
            })
        }
        btnClearHistory.setOnClickListener {
            // 只清屏幕与内存里的历史行，不动正在跑的采集/翻译会话；
            // 开着自动保存时，已经落盘的历史文件也不删。
            SubtitleState.clear()
            history.text = getString(R.string.history_empty)
            Toast.makeText(this, getString(R.string.history_cleared), Toast.LENGTH_SHORT).show()
        }
        btnOverlay.setOnClickListener { openOverlaySettings() }
        findViewById<Button>(R.id.btn_copy).setOnClickListener {
            val rows = SubtitleState.snapshot()
            if (rows.isEmpty()) {
                Toast.makeText(this, getString(R.string.nothing_to_copy), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val mode = selectedDisplayMode()
            val text = rows.joinToString("\n") { renderLine(it, mode) }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("subtitle", text))
            Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btn_export).setOnClickListener { exportSrt() }
        findViewById<TextView>(R.id.repo_link).setOnClickListener { openRepo() }
        btnTextTranslate.setOnClickListener { translateText() }
        btnTextClear.setOnClickListener {
            etTextInput.setText("")
            tvTextResult.text = getString(R.string.text_result_placeholder)
            lastTextResult = ""
            btnTextCopy.isEnabled = false
        }
        btnTextCopy.setOnClickListener {
            if (lastTextResult.isBlank()) return@setOnClickListener
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText("text_translation", lastTextResult)
            )
            Toast.makeText(this, getString(R.string.text_copied), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 本地文字翻译：复用主页已选语向，按需加载一份离线 ONNX 会话并缓存。 */
    @Synchronized
    private fun ensureTextTranslator(src: String, tgt: String): Translator? {
        val cfg = ApiConfig.load(this)
        val key = "$src->$tgt|" +
            if (cfg.enabled && cfg.endpoint.isNotBlank() && cfg.model.isNotBlank()) {
                "api:${cfg.providerName}:${cfg.model}:${cfg.thinking}"
            } else "offline"
        if (textTranslator != null && textTranslatorKey == key) return textTranslator
        try { textTranslator?.close() } catch (_: Throwable) {}
        textTranslator = null
        textTranslatorKey = key
        textTranslator = when {
            src == tgt -> IdentityTranslator()
            cfg.enabled && cfg.endpoint.isNotBlank() && cfg.model.isNotBlank() ->
                FallbackTranslator(ApiTranslator(cfg, isDraft = false, context = this), this, src, tgt)
            else -> NeuralTranslator.create(this, src, tgt)
        }
        return textTranslator
    }

    /**
     * 译名对照表：逐行「标准译名=写法1|写法2」。每次输入都落盘（内容量极小），服务端注册。 */
    private fun setupGlossary() {
        etGlossary.setText(TermGlossary.loadRaw(this))
        refreshGlossaryStatus(etGlossary.text.toString())
        etGlossary.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString() ?: ""
                TermGlossary.save(this@MainActivity, raw)
                refreshGlossaryStatus(raw)
            }
        })
    }

    private fun refreshGlossaryStatus(raw: String) {
        val entries = TermGlossary.parse(raw)
        val badLines = raw.lineSequence().count { line ->
            val t = line.trim()
            t.isNotEmpty() && (t.indexOf('=') < 0 || t.substringAfter('=').isBlank())
        }
        tvGlossaryStatus.text = when {
            entries.isEmpty() && badLines == 0 -> getString(R.string.glossary_empty)
            entries.isEmpty() -> getString(R.string.glossary_invalid, badLines)
            badLines > 0 ->
                getString(R.string.glossary_active, entries.size) + " · " +
                    getString(R.string.glossary_invalid, badLines)
            else -> getString(R.string.glossary_active, entries.size)
        }
    }

    private fun translateText() {
        val input = etTextInput.text.toString().trim()
        if (input.isBlank()) {
            Toast.makeText(this, getString(R.string.text_empty_input), Toast.LENGTH_SHORT).show()
            return
        }
        val src = selectedSourceLang()
        val tgt = selectedTargetLang()
        val errModel = getString(R.string.text_model_unavailable)
        val errFailed = getString(R.string.text_failed)
        val identityHint = getString(R.string.text_identity_hint)
        val apiCfg = ApiConfig.load(this)
        val cloudOn = apiCfg.enabled && apiCfg.endpoint.isNotBlank() && apiCfg.model.isNotBlank()
        // 交互反馈：翻译中禁用按钮，结果出来前不给「复制」，避免重复点击加载多份模型。
        btnTextTranslate.isEnabled = false
        btnTextCopy.isEnabled = false
        tvTextResult.text = getString(R.string.text_translating)
        lifecycleScope.launch(Dispatchers.IO) {
            val glossed = ShortGlossary.lookup(input, src)
            val outcome: Triple<String, Boolean, String> = try {
                // 术语表能整句命中就短路走词典：不必加载模型，也不发请求。
                if (glossed != null) {
                    Log.i("LiveSubPerf", "glossary fast path chars=${input.length} lang=$src")
                    val fixed = TermGlossary.apply(glossed, TermGlossary.load(this@MainActivity))
                    Triple(if (src == tgt) fixed + "\n\n" + identityHint else fixed, true, "glossary")
                } else {
                    val translator = ensureTextTranslator(src, tgt)
                    if (translator == null) {
                        Triple(errModel, false, "off")
                    } else {
                        val result = translator.translate(input, isStale = { false }).ifBlank { input }
                        // 和语音字幕用同一张术语表，保证两条路径的译名一致。
                        val fixed = TermGlossary.apply(result, TermGlossary.load(this@MainActivity))
                        val decorated = if (src == tgt) fixed + "\n\n" + identityHint else fixed
                        val source = if (cloudOn && translator is FallbackTranslator &&
                            translator.lastUsedSource == "offline") "fallback" else if (cloudOn) "cloud" else "off"
                        Triple(decorated, true, source)
                    }
                }
            } catch (_: Throwable) {
                Triple(errFailed, false, "off")
            }
            withContext(Dispatchers.Main) {
                tvTextResult.text = outcome.first
                if (outcome.second) {
                    lastTextResult = outcome.first
                    btnTextCopy.isEnabled = true
                    val badge = when (outcome.third) {
                        "cloud" -> getString(R.string.text_result_cloud, apiCfg.model)
                        "fallback" -> getString(R.string.text_result_fallback, apiCfg.model)
                        "glossary" -> getString(R.string.text_result_glossary)
                        else -> getString(R.string.text_result_offline)
                    }
                    tvTextSource.text = badge
                    tvTextSource.visibility = android.view.View.VISIBLE
                } else {
                    tvTextSource.visibility = android.view.View.GONE
                }
                btnTextTranslate.isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        try { textTranslator?.close() } catch (_: Throwable) {}
        textTranslator = null
        super.onDestroy()
    }

    /**
     * 底部三个 tab。项目没有引 material 的 TabLayout，就用三个容器切 visibility。
     * 好处是三个 tab 的控件实例自始至终都在，savedInstanceState 之外 UI 状态也能保持。 */
    private fun setupTabs() {
        tabContentLang = findViewById(R.id.tab_content_lang)
        tabContentTranslate = findViewById(R.id.tab_content_translate)
        tabContentSettings = findViewById(R.id.tab_content_settings)
        tabLang = findViewById(R.id.tab_lang)
        tabTranslate = findViewById(R.id.tab_translate)
        tabSettings = findViewById(R.id.tab_settings)
        tabIndicatorLang = findViewById(R.id.tab_indicator_lang)
        tabIndicatorTranslate = findViewById(R.id.tab_indicator_translate)
        tabIndicatorSettings = findViewById(R.id.tab_indicator_settings)

        tabLang.setOnClickListener { selectTab(0) }
        tabTranslate.setOnClickListener { selectTab(1) }
        tabSettings.setOnClickListener { selectTab(2) }
        selectTab(0)
    }

    /** 切换 tab：容器 visibility、tab 文字色、底部指示条三处必须同步，否则中间态会骗人。 */
    private fun selectTab(index: Int) {
        val contents = listOf(tabContentLang, tabContentTranslate, tabContentSettings)
        val labels = listOf(tabLang, tabTranslate, tabSettings)
        val indicators = listOf(tabIndicatorLang, tabIndicatorTranslate, tabIndicatorSettings)
        contents.forEachIndexed { i, container ->
            container.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        labels.forEachIndexed { i, label ->
            label.setTextColor(
                ContextCompat.getColor(this, if (i == index) R.color.deep_teal else R.color.muted)
            )
        }
        indicators.forEachIndexed { i, bar ->
            bar.visibility = if (i == index) View.VISIBLE else View.INVISIBLE
        }
        // 翻译页在后台时不渲染字幕文本，切回来必须补刷一帧，否则看到的是切走前的旧内容。
        if (index == 1) lastRender?.let { renderBus.trySend(it) }
    }

    /**
     * 主按钮二态：未运行=「开始」主色，运行中=「停止」警示色（btn_stop 已并入此按钮）。 */
    private fun applyRunButtonState(running: Boolean) {
        if (runButtonRunning == running) return
        runButtonRunning = running
        btnStart.setText(if (running) R.string.stop else R.string.action_start)
        // 运行中字幕每 120ms 重写一次整块：可选中状态下长按选区、光标与 TextWatcher 都很贵，
        // 而且边滚动边选中本来也没法用。停止后恢复，复制照旧。
        history.setTextIsSelectable(!running)
        btnStart.setBackgroundResource(
            if (running) R.drawable.bg_stop_button else R.drawable.bg_primary_button
        )
    }

    /** 版本号从 PackageManager 取（本工程未开 buildConfig）；取不到就给个破折号。 */
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun observeState() {
        combine(
            SubtitleState.lines,
            SubtitleState.draft,
            SubtitleState.partialTranslation,
            SubtitleState.status,
            SubtitleState.running
        ) { lines, draft, partial, state, running ->
            RenderState(lines, draft, partial, state, running)
        }.onEach { s ->
            // 只往总线里塞一帧，真正的渲染由下面这条限频循环负责。
            renderBus.trySend(s)
        }.launchIn(lifecycleScope)

        // 先渲染、再等 120ms：连续 token 会被合并成一次，且停止说话后最后一帧一定会落地。
        // 不能用 collectLatest { delay() }，那会在 token 不断到来时永远刷新不出去。
        lifecycleScope.launch {
            for (s in renderBus) {
                applyRender(s)
                delay(RENDER_INTERVAL_MS)
            }
        }
    }

    private fun applyRender(s: RenderState) {
        lastRender = s
        status.text = s.status
        // 只有「翻译」tab 可见时才拼字幕文本：在语言/设置页拼 12KB 是纯白烧。
        if (tabContentTranslate.visibility == View.VISIBLE) {
            val mode = selectedDisplayMode()
            val pieces = ArrayList<String>(3)
            val recent = recentBlock(s.lines, mode)
            if (recent.isNotBlank()) pieces.add(recent)
            if (s.draft.isNotBlank()) pieces.add(s.draft + "…")
            // A4：正在解码的译文前缀，只即时显示，不进历史行 / SRT / 复制。
            if (s.partial.isNotBlank() && mode != DisplayMode.SOURCE_ONLY) pieces.add(s.partial + "…")
            val text = pieces.joinToString("\n").ifBlank { getString(R.string.history_empty) }
            if (text != lastHistoryText) {
                lastHistoryText = text
                history.text = text
            }
            // 内容变长才滚：不变的重复 post 会在主线程忙时堆成一串 fullScroll。
            if (text.length != lastScrollLen) {
                lastScrollLen = text.length
                historyScroll.post { historyScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        // 按钮文字/样式跟着 running 走：漏了这一步，点开始以后永远是「开始」。
        applyRunButtonState(s.running)
        btnRetry.isEnabled = s.running
        listOf(langJa, langEn, langZh, switchLightMode, switchSaveSubtitles)
            .forEach { it.isEnabled = !s.running }
        // 中文模式原文即译文：不给双语开关，避免出两行一样的内容。
        chkBilingual.isEnabled = !s.running && selectedSourceLang() != "zh"
    }

    private fun recentBlock(lines: List<SubtitleLine>, mode: DisplayMode): String {
        if (lines === cachedLines && mode == cachedMode) return cachedRecent
        cachedRecent = lines.takeLast(HISTORY_VIEW_LINES).joinToString("\n") { renderLine(it, mode) }
        cachedLines = lines
        cachedMode = mode
        return cachedRecent
    }

    private data class RenderState(
        val lines: List<SubtitleLine>,
        val draft: String,
        val partial: String,
        val status: String,
        val running: Boolean
    )

    /** 默认英语：layout 里 lang_en checked=true；显式选了日语/中文才走 ja / zh。 */
    private fun selectedSourceLang(): String = when {
        langZh.isChecked -> "zh"
        langJa.isChecked -> "ja"
        else -> "en"
    }

    /** v3 起输出语言固定中文，英日互译的模型已从 assets 裁掉。 */
    private fun selectedTargetLang(): String = "zh"

    /** 中文源语原文即译文：强制单行，双语开关在该模式下不参与。 */
    private fun selectedDisplayMode(): DisplayMode = when {
        selectedSourceLang() == "zh" -> DisplayMode.SOURCE_ONLY
        chkBilingual.isChecked -> DisplayMode.BILINGUAL
        else -> DisplayMode.TRANSLATED
    }

    private fun startFlow() {
        val needs = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) needs.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) needs.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needs.isNotEmpty()) {
            permissionLauncher.launch(needs.toTypedArray())
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun openOverlaySettings() {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.overlay_granted), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {}
    }

    /**
     * 底部项目地址：交给系统浏览器打开，本应用自身不需要 INTERNET 权限。 */
    private fun openRepo() {
        val url = getString(R.string.repo_url)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("repo", url))
            Toast.makeText(this, getString(R.string.repo_copied), Toast.LENGTH_SHORT).show()
        }
    }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val mode = selectedDisplayMode()
            lifecycleScope.launch(Dispatchers.IO) {
                val content = SrtExporter.export(SubtitleState.snapshot(), mode)
                try {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, getString(R.string.exported), Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Throwable) {}
            }
        }

    private fun exportSrt() {
        // 没字时直接提示，别让用户先过一遍系统文件选择器再拿到空文件。
        if (SubtitleState.snapshot().isEmpty()) {
            Toast.makeText(this, getString(R.string.nothing_to_export), Toast.LENGTH_SHORT).show()
            return
        }
        exportLauncher.launch("livesubtitle.srt")
    }

    private companion object {
        const val PREF_NAME = "app_settings"
        // 起按源语种分别记忆；旧只用于一次性迁移，不再写入。
        const val KEY_FAST_CUT_JA = "fast_cut_ja"
        const val KEY_FAST_CUT_EN = "fast_cut_en"
        const val KEY_FAST_CUT_ZH = "fast_cut_zh"
        const val KEY_FAST_CUT_LEGACY = "fast_cut"
        // 上次选的源语：日语用户不该每次开 App 都重选一遍。
        const val KEY_SOURCE_LANG = "source_lang"
        // 主界面渲染上限约 8Hz：partial 是每 token 一次（10–20Hz），不合并会吃掉整帧预算。
        const val RENDER_INTERVAL_MS = 120L
        // 屏幕上最多回看 200 行：再多也没人看，拼接与 measure 成本却线性涨。
        const val HISTORY_VIEW_LINES = 200
    }
}
