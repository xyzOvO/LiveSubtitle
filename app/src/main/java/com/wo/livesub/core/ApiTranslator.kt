package com.wo.livesub.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 云翻译器（草稿 / 定稿双通道，零新增依赖）。
 *
 * - 草稿通道：stream=false、零上下文、thinking 固定 disabled、900ms 超时、失败静默。
 * - 定稿通道：stream=true、3 句上下文、thinking 三态、首字即显、可取消。
 * - 网络异常统一抛 StaleTranslationException 之外的 RuntimeException，
 *   由调用方 SubtitleService 的 try/catch 兜底为「保留原文」。
 */
class ApiTranslator(
    private val config: ApiConfig.Config,
    private val isDraft: Boolean,
    private val context: Context,
) : Translator {

    override val label: String = if (isDraft) "api-draft" else "api-final"

    private companion object {
        const val TAG = "LiveSubApi"
    }

    @Volatile
    private var failed = 0
    @Volatile
    private var circuitUntilMs = 0L
    /** 会话级降级锁：能力型错误（不支持 thinking / stream）后不再下发该字段。 */
    @Volatile
    private var disableThinking = false
    @Volatile
    private var disableStream = false
    /** 上一次请求的 finish_reason（stop/length/...）：length 占比 >5% 才说明 400 不够。 */
    @Volatile
    private var lastFinish = ""

    // 草稿 1900ms：首字节 600–1450 + 输出 300 ≈ 1750，1600 仍会切（ADVISOR 复核）。
    // 定稿 3200ms：实测 final avg 455ms、sentenceMs 1105ms，6000 是 5 倍余量；
    // 超时期间屏幕上挂的是旧草稿，用户感知的「卡住」比「回落离线」更糟。
    private val timeoutMs = if (isDraft) 1_900 else 3_200

    /** 一次请求的固定输入：通道差异全部在这里定好，重试时不再重算。 */
    private data class Plan(
        val system: String,
        val user: String,
        val maxTokens: Int,
        val stream: Boolean,
        val thinking: ApiConfig.Thinking,
    )

    private fun buildPlan(source: String): Plan {
        val thinking = if (isDraft || disableThinking) ApiConfig.Thinking.DISABLED else config.thinking
        val glossaryHint = if (isDraft) "" else PromptBuilder.buildGlossaryHint(TermGlossary.load(context), source)
        // thinking 必须传进 prompt：开了推理的模型要显式要求"直接给译文"，
        // 否则它把推理过程当正文吐，sanitizer 只能事后剥，白烧 token 又拖慢首字。
        val wantReasoning = thinking == ApiConfig.Thinking.ENABLED
        val system = if (isDraft) PromptBuilder.draftSystemPrompt(config.providerName)
                     else PromptBuilder.systemPrompt(config.providerName, glossaryHint, wantReasoning)
        val historySources = if (isDraft) emptyList()
                             else SubtitleState.snapshot().takeLast(24).map { it.source }
        val contextText = if (isDraft) "" else
            PromptBuilder.buildContext(historySources, source, config.contextN)
        val user = if (isDraft) source.trim() else PromptBuilder.buildUser(contextText, source)
        val stream = !isDraft && !disableStream && onPartialWanted.get()
        return Plan(
            system = system,
            user = user,
            maxTokens = PromptBuilder.outputBudget(source, isDraft),
            stream = stream,
            thinking = thinking,
        )
    }

    /** 本次调用是否要流式：onPartial 的可见性由调用方在 translate 里置位。 */
    private val onPartialWanted = AtomicBoolean(false)

    override fun translate(
        source: String,
        isStale: () -> Boolean,
        onPartial: ((String) -> Unit)?,
        cacheable: Boolean,
    ): String {
        if (isStale()) throw StaleTranslationException()
        if (cacheable && System.currentTimeMillis() < circuitUntilMs) {
            throw RuntimeException("api circuit open")
        }
        if (source.isBlank()) return TranslationSanitizer.BLANK_PLACEHOLDER

        onPartialWanted.set(onPartial != null)
        val plan = buildPlan(source)
        var attempt = 0
        while (true) {
            attempt++
            val t0 = System.currentTimeMillis()
            try {
                val out = send(plan, source, isStale, onPartial, t0, attempt - 1)
                failed = 0
                return out
            } catch (e: StaleTranslationException) {
                throw e
            } catch (e: ApiRetryableException) {
                // 只追一次，且只在定稿通道：草稿预算 900ms，塞进 300ms 退避 + 二次 RTT
                // 必然超时，重试是纯亏。条件见 ApiRetryableException.retryableSoon。
                if (isDraft || attempt > 1 || !e.retryableSoon || isStale()) {
                    failed++
                    maybeOpenCircuit()
                    Log.i(TAG, "chan=$label status=fail code=${e.code} retry=${attempt - 1} " +
                        "total_ms=${System.currentTimeMillis() - t0}")
                    throw RuntimeException("api error: ${e.message ?: ""}")
                }
                Log.i(TAG, "chan=$label status=retry code=${e.code} wait_ms=${e.retryDelayMs}")
                try { Thread.sleep(e.retryDelayMs) } catch (_: InterruptedException) { throw StaleTranslationException() }
            } catch (e: Throwable) {
                if (isStale()) throw StaleTranslationException()
                failed++
                maybeOpenCircuit()
                Log.i(TAG, "chan=$label status=fail err=${e.javaClass.simpleName} " +
                    "total_ms=${System.currentTimeMillis() - t0}")
                throw RuntimeException("api error: ${e.javaClass.simpleName}: ${e.message ?: ""}")
            }
        }
    }

    private fun maybeOpenCircuit() {
        if (!isDraft && failed >= 5) {
            circuitUntilMs = System.currentTimeMillis() + 5 * 60 * 1000L
            failed = 0
        }
    }

    private fun send(
        plan: Plan,
        source: String,
        isStale: () -> Boolean,
        onPartial: ((String) -> Unit)?,
        t0: Long,
        retries: Int,
    ): String {
        val body = PromptBuilder.buildRequestBody(
            model = config.model,
            system = plan.system,
            user = plan.user,
            maxTokens = plan.maxTokens,
            thinkingField = plan.thinking.wire,
            stream = plan.stream,
        )

        val conn = URL(config.endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = if (isDraft) 800 else 3_000
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        if (config.apiKey.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        }
        conn.doOutput = true
        conn.instanceFollowRedirects = true

        val cancelled = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val cancelCheck = {
            if (isStale() && cancelled.compareAndSet(false, true)) {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        }
        // withTimeout 靠线程 interrupt，打不断 HttpURLConnection 的 socket 阻塞；
        // 单起一个守护线程轮询 isStale，一旦作废主动 disconnect() 唤醒读阻塞。
        val watchdog = Thread {
            while (!finished.get()) {
                if (cancelled.get() || isStale()) {
                    if (cancelled.compareAndSet(false, true)) {
                        try { conn.disconnect() } catch (_: Throwable) {}
                    }
                    break
                }
                try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
            }
        }
        watchdog.isDaemon = true
        watchdog.start()

        var firstTokenMs = -1L
        val markFirst = {
            if (firstTokenMs < 0) firstTokenMs = System.currentTimeMillis() - t0
        }
        try {
            conn.outputStream.use { os: OutputStream ->
                os.write(body.toByteArray(StandardCharsets.UTF_8))
                os.flush()
            }
            if (cancelled.get()) throw StaleTranslationException()

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(400) ?: ""
                if (code == 401 || code == 403) {
                    throw ApiAuthException("HTTP $code: ${err.take(80)}")
                }
                if (code == 400 && (err.contains("thinking") || err.contains("stream"))) {
                    if (err.contains("thinking")) disableThinking = true
                    if (err.contains("stream")) disableStream = true
                    throw ApiCapabilityException(err.take(120))
                }
                if (code == 429 || code in 500..599) {
                    throw ApiRetryableException(
                        "HTTP $code", code,
                        conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.times(1000L) ?: -1L,
                    )
                }
                throw RuntimeException("HTTP $code: ${err.take(120)}")
            }

            val result = if (plan.stream) {
                readStream(conn, source, onPartial, cancelCheck, { cancelled.get() }, markFirst)
            } else {
                val text = conn.inputStream.use { it.bufferedReader().readText() }
                markFirst()
                parseNonStream(text, source)
            }
            if (cancelled.get() || isStale()) throw StaleTranslationException()
            Log.i(
                TAG,
                "chan=$label status=ok retry=$retries first_ms=$firstTokenMs " +
                    "total_ms=${System.currentTimeMillis() - t0} finish=$lastFinish " +
                    "src=${source.length} dst=${result.length}"
            )
            return result
        } finally {
            finished.set(true)
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun readStream(
        conn: HttpURLConnection,
        source: String,
        onPartial: ((String) -> Unit)?,
        cancelCheck: () -> Unit,
        wasCancelled: () -> Boolean,
        onFirstToken: () -> Unit,
    ): String {
        val acc = StringBuilder()
        val reader = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8))
        reader.use {
            while (true) {
                cancelCheck()
                if (wasCancelled()) throw StaleTranslationException()
                val line = it.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                try {
                    val root = JSONObject(payload)
                    root.optJSONArray("choices")?.optJSONObject(0)
                        ?.optString("finish_reason", "")?.takeIf { it.isNotEmpty() }
                        ?.let { lastFinish = it }
                    // 注意：optString(name, fallback) 在「字段存在但值是 JSON null」时
                    // 返回的是字符串 "null"（JSON.toString(JSONObject.NULL) 的结果），
                    // 不是 fallback。首尾两个 chunk（role 帧、usage 收尾帧）都带
                    // content:null，直接 append 就会拼出 "null译文null"。
                    // 所以这里必须用 opt() + as? String，把 JSONObject.NULL 判掉。
                    val delta = root.optJSONArray("choices")
                        ?.optJSONObject(0)?.optJSONObject("delta")
                        ?.opt("content") as? String
                    if (!delta.isNullOrBlank()) {
                        if (acc.isEmpty()) onFirstToken()
                        acc.append(delta)
                        val partial = TranslationSanitizer.partial(acc.toString())
                        if (partial.isNotEmpty()) {
                            try { onPartial?.invoke(partial) } catch (_: Throwable) {}
                        }
                    }
                } catch (_: Throwable) {
                    // 单行解析失败跳过，不中断整条流
                }
            }
        }
        return TranslationSanitizer.sanitize(acc.toString(), source)
            ?: throw RuntimeException("empty stream result")
    }

    private fun parseNonStream(text: String, source: String): String {
        val root = JSONObject(text)
        root.optJSONArray("choices")?.optJSONObject(0)
            ?.optString("finish_reason", "")?.takeIf { it.isNotEmpty() }
            ?.let { lastFinish = it }
        root.optJSONObject("error")?.let { throw RuntimeException("api error: ${it.optString("message", "")}") }
        // 同 readStream：JSON null 必须判掉，否则 sanitize 会把 "null" 当正常译文放行。
        val content = root.optJSONArray("choices")
            ?.optJSONObject(0)?.optJSONObject("message")
            ?.opt("content") as? String ?: ""
        return TranslationSanitizer.sanitize(content, source)
            ?: throw RuntimeException("empty translation result")
    }

    override fun close() {
        // HttpURLConnection 无长连接资源，逐句 disconnect() 已在 finally 完成。
    }

    class ApiAuthException(msg: String) : RuntimeException(msg)
    /** 可重试错误：code 与 Retry-After 决定这一句还值不值得再发一次。 */
    class ApiRetryableException(
        msg: String,
        val code: Int = 0,
        val retryAfterMs: Long = -1L,
    ) : RuntimeException(msg) {
        /** 502/503 视为短时抖动；429 只在明确要求 1s 内重试时才算"很快就好了"。 */
        val retryableSoon: Boolean
            get() = code == 502 || code == 503 || (code == 429 && retryAfterMs in 0..1000L)
        val retryDelayMs: Long
            get() = if (retryAfterMs in 1..1000L) retryAfterMs else 300L
    }
    class ApiCapabilityException(msg: String) : RuntimeException(msg)
}
