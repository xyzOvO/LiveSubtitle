package com.wo.livesub.core

import android.content.Context

/**
 * 云翻译 + 离线 MT 熔断回落。
 *
 * 云档失败（网络异常 / 熔断打开 / 能力错误）时，按需加载本地 MT 继续翻译；
 * 本地会话懒创建，避免云档正常时白占 280MB 内存。作废异常直接上抛，
 * 不触发回落——旧句本来就该保留原文。
 */
class FallbackTranslator(
    private val primary: Translator,
    private val context: Context,
    private val sourceLang: String,
    private val targetLang: String,
) : Translator {

    override val label: String get() = "${primary.label}|offline-fallback"

    @Volatile
    private var backup: Translator? = null

    private fun ensureBackup(): Translator? {
        backup?.let { return it }
        synchronized(this) {
            backup?.let { return it }
            val t = if (sourceLang == targetLang) {
                IdentityTranslator()
            } else {
                NeuralTranslator.create(context, sourceLang, targetLang)
                    ?: GlossaryTranslator(sourceLang)
            }
            backup = t
            return t
        }
    }

    /** 最近一次实际使用的翻译来源：api / offline；translate() 开头重置。 */
    @Volatile
    var lastUsedSource: String = "api"
        private set

    override fun translate(
        source: String,
        isStale: () -> Boolean,
        onPartial: ((String) -> Unit)?,
        cacheable: Boolean,
    ): String {
        lastUsedSource = "api"
        return try {
            primary.translate(source, isStale, onPartial, cacheable)
        } catch (e: StaleTranslationException) {
            throw e
        } catch (_: Throwable) {
            val backup = ensureBackup()
                ?: throw RuntimeException("offline fallback unavailable")
            lastUsedSource = "offline"
            backup.translate(source, isStale, null, cacheable)
        }
    }

    override fun close() {
        try { primary.close() } catch (_: Throwable) {}
        try { backup?.close() } catch (_: Throwable) {}
        backup = null
    }
}
