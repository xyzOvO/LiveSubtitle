package com.wo.livesub.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 云翻译 API 配置（L1.5）。
 *
 * 设计约束：
 * - 与离线档共存：enabled=false 时全链路行为与 v1.1.0 完全一致（Translator 工厂仍返回本地实例）。
 * - 不新增依赖：配置存普通 SharedPreferences，apiKey 不写任何日志。
 * - provider 只是 "baseUrl + model" 的预设，用户可改；Gemini 走 OpenAI 兼容端点，
 *   本地 Ollama/LM Studio 走 http://，需要 network_security_config 白名单。
 */
object ApiConfig {
    private const val PREF_NAME = "app_settings"
    private const val KEY_ENABLED = "api_enabled"
    private const val KEY_PROVIDER = "api_provider"
    private const val KEY_ENDPOINT = "api_endpoint"
    private const val KEY_MODEL = "api_model"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_THINKING = "api_thinking"
    private const val KEY_CONTEXT_N = "api_context_n"

    enum class Provider(
        val label: String,
        val endpoint: String,
        val model: String,
        val needKey: Boolean
    ) {
        OPENAI_COMPAT("OpenAI 兼容", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini", true),
        DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1/chat/completions", "deepseek-chat", true),
        GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.0-flash", true),
        OLLAMA("Ollama（本机）", "http://127.0.0.1:11434/v1/chat/completions", "qwen2.5:3b", false),
        CUSTOM("自定义", "", "", true);
    }

    /** thinking 三态：auto 不下发字段，enabled/disabled 显式下发。 */
    enum class Thinking(val wire: String?) {
        AUTO(null), ENABLED("enabled"), DISABLED("disabled");

        companion object {
            fun parse(raw: String?): Thinking = when (raw?.trim()?.lowercase()) {
                "enabled" -> ENABLED
                "disabled" -> DISABLED
                else -> AUTO
            }
        }
    }

    data class Config(
        val enabled: Boolean,
        val providerName: String,
        val endpoint: String,
        val model: String,
        val apiKey: String,
        val thinking: Thinking,
        val contextN: Int,
    ) {
        /** 供 OCR/日志使用：绝不输出 apiKey。 */
        override fun toString(): String =
            "Config(enabled=$enabled, provider=$providerName, model=$model, thinking=$thinking, contextN=$contextN)"

        companion object {
            val OFFLINE = Config(
                enabled = false, providerName = "OPENAI_COMPAT", endpoint = "",
                model = "", apiKey = "", thinking = Thinking.DISABLED, contextN = 3
            )
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val p = prefs(context)
        val provider = runCatching { Provider.valueOf(p.getString(KEY_PROVIDER, "OPENAI_COMPAT") ?: "OPENAI_COMPAT") }
            .getOrDefault(Provider.OPENAI_COMPAT)
        val endpoint = p.getString(KEY_ENDPOINT, "")?.trim().takeUnless { it.isNullOrEmpty() } ?: provider.endpoint
        val model = p.getString(KEY_MODEL, "")?.trim().takeUnless { it.isNullOrEmpty() } ?: provider.model
        return Config(
            enabled = p.getBoolean(KEY_ENABLED, false),
            providerName = provider.name,
            endpoint = endpoint,
            model = model,
            apiKey = p.getString(KEY_API_KEY, "") ?: "",
            thinking = Thinking.parse(p.getString(KEY_THINKING, "disabled")),
            contextN = (p.getInt(KEY_CONTEXT_N, 3)).coerceIn(0, 10),
        )
    }

    fun save(
        context: Context,
        enabled: Boolean,
        provider: String,
        endpoint: String,
        model: String,
        apiKey: String,
        thinking: String,
        contextN: Int,
    ) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_PROVIDER, provider)
            .putString(KEY_ENDPOINT, endpoint.trim())
            .putString(KEY_MODEL, model.trim())
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_THINKING, thinking)
            .putInt(KEY_CONTEXT_N, contextN.coerceIn(0, 10))
            .apply()
    }

    /** API 配置变化监听：服务运行中改配置，下一句生效，不必重启字幕。 */
    fun registerListener(context: Context, listener: (Config) -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val keys = setOf(KEY_ENABLED, KEY_PROVIDER, KEY_ENDPOINT, KEY_MODEL, KEY_API_KEY, KEY_THINKING, KEY_CONTEXT_N)
        val cb = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            if (key == null || key in keys) listener(load(context))
        }
        prefs(context).registerOnSharedPreferenceChangeListener(cb)
        return cb
    }

    fun unregisterListener(context: Context, cb: SharedPreferences.OnSharedPreferenceChangeListener) {
        try { prefs(context).unregisterOnSharedPreferenceChangeListener(cb) } catch (_: Throwable) {}
    }
}
