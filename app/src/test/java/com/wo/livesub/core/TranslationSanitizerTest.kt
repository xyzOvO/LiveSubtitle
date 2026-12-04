package com.wo.livesub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * null 污染回归（2026-12-04 真机事故）。
 *
 * 现象：英语、日语定稿译文上屏成 `null发电机…null`。
 * 根因：OpenAI 兼容流的首尾 chunk 带 `"content": null`，org.json 的
 * `optString(name, fallback)` 在「字段存在且为 JSON null」时返回字符串 "null"
 * 而不是 fallback，累积串就变成 "null" + 译文 + "null"。
 *
 * ApiTranslator 已改成 `opt() as? String` 从源头掐断；这里守的是第二道：
 * 即使别的网关/实现把裸 null 拼进译文，sanitize 也必须把它剥掉或判失败。
 */
class TranslationSanitizerTest {

    @Test
    fun `裸 null 整串视为失败`() {
        assertNull(TranslationSanitizer.sanitize("null", "hello"))
        assertNull(TranslationSanitizer.sanitize("NULL", "hello"))
        assertNull(TranslationSanitizer.sanitize(" null ", "hello"))
    }

    @Test
    fun `首尾 null 被剥掉`() {
        assertEquals(
            "发电机可同时作为电动机和发电机使用。",
            TranslationSanitizer.sanitize("null发电机可同时作为电动机和发电机使用。null", "x")
        )
        assertEquals("有的", TranslationSanitizer.sanitize("null有的null", "あるの"))
        assertEquals("先生 先生", TranslationSanitizer.sanitize("null先生 先生null", "Mr Mr"))
    }

    @Test
    fun `正文里合法的 null 不被误伤`() {
        // SQL 语境里 "null" 是正常输出，只剥首尾、不做全局删除
        assertEquals("字段可以是 null 值", TranslationSanitizer.sanitize("字段可以是 null 值", "field can be null"))
    }

    @Test
    fun `partial 也不放行裸 null`() {
        assertEquals("", TranslationSanitizer.partial("null"))
        assertEquals("正在翻译", TranslationSanitizer.partial("null正在翻译"))
    }
}
