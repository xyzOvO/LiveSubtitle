package com.wo.livesub.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 轻量设置开关。
 *
 * 为什么单独一个文件：ApiConfig / TermGlossary / OverlayController 各自封装自己的 prefs，
 * 但「字幕自动保存」不属于其中任何一块。UI 只依赖这里、Service 也只依赖这里，
 * 两边不必互相引用，开关的读写口径只有一处。
 *
 * 存储沿用项目现有约定：普通 SharedPreferences（PREF_NAME = app_settings，与 ApiConfig 同一个
 * 文件但 key 不冲突），不新增依赖。
 */
object SettingsStore {

    private const val PREF_NAME = "app_settings"
    private const val KEY_SAVE_SUBTITLES = "save_subtitles"
    private const val KEY_LIGHT_MODE = "light_mode"
    private const val KEY_LIGHT_MODE_LEGACY = "asmr_mode"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /**
     * 是否把定稿字幕自动写到 filesDir/subtitles/。
     *
     * 默认 false：开启后是「持续写盘」，用户没主动打开就不该替他产生文件；
     * 也给「导出 SRT」留出独立路径，两者不互相代表。
     */
    fun saveSubtitles(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SAVE_SUBTITLES, false)

    /**
     * 开关写入口（供 UI 调用）。
     * apply() 是内存立即生效 + 异步落盘：服务那边每句都重新读一次，
     * 运行中改开关下一句就生效，不需要重启字幕，也不需要注册监听。
     */
    fun setSaveSubtitles(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SAVE_SUBTITLES, value).apply()
    }

    /**
     * 轻语模式：给「很近的麦克风、很小的音量、耳语或气声」用的识别参数档。
     * 中/英/日通用——VAD 阈值下调、端点延迟拉长、fastCut 关闭，闸门放宽短句判据，
     * 并豁免耳语视频的固定收尾台词。具体参数在 AsrEngine / AsrQualityGate 内部，
     * 这里只负责存取，不在开关层复制判断逻辑。
     *
     * 默认 false：阈值调低会让正常客厅环境的噪声也进识别，只在用户明确要时打开。
     */
    fun lightMode(context: Context): Boolean {
        val p = prefs(context)
        // 迁移：旧包写的是 asmr_mode，用户勾过的设置不能因为改名再丢一次。
        return if (p.contains(KEY_LIGHT_MODE)) p.getBoolean(KEY_LIGHT_MODE, false)
        else p.getBoolean(KEY_LIGHT_MODE_LEGACY, false)
    }

    fun setLightMode(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIGHT_MODE, value).apply()
    }
}
