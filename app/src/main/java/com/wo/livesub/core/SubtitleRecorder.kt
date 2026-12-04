package com.wo.livesub.core

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 字幕落盘：一天一个 SRT，追加写。
 *
 * 三条纪律：
 * 1. 只追加、不改写。文件可能正被播放器打开或被网盘同步，改写会让两端互相打架；
 *    追加是唯一对「正在被读的文件」也安全的写方式。
 * 2. 序号按当天已有条目数续写。进程被杀、用户重开字幕都得能接着往后写，
 *    序号从 1 重新数会让同一天的文件里出现重复编号，播放器只认第一段。
 * 3. 任何异常只 Log.w 不外抛。保存是附加功能，失败绝不能影响字幕本身——
 *    用户正盯着屏幕看字幕，不能因为写盘失败把这一句吞掉。
 *
 * 线程模型：调用方负责不在主线程 / 翻译线程上做 IO；本对象内部再 synchronized 兜一层，
 * 避免并发调用时两条字幕抢同一个写入位置（序号算重、内容交叉）。
 *
 * 时间轴：入参与文件名都按**墙钟**口径。早期版本写的是会话内相对毫秒，同一天第二次
 * 开播时新块会整体退回 00:00，真机 `2026-12-04.srt` 因此出现 233/301 个倒退块——
 * 播放器只认第一段。现在按「块所在那天 00:00」折算偏移，同文件内单调、跨零点自动换文件。
 */
internal object SubtitleRecorder {

    private const val TAG = "LiveSubRecorder"
    private const val DIR_NAME = "subtitles"
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private val NEWLINE_RE = Regex("[\\r\\n]+")

    /**
     * 删除超过 keepDays 天的日文件。
     *
     * 判据用 lastModified 而不是文件名里的日期：文件名记的是「这天的字幕」，
     * lastModified 记的是「这个文件多久没动过」，后者才是「还有没有人在用」；
     * 顺带也能覆盖手动改名、从别处拷进来的文件。
     */
    fun purgeOld(context: Context, keepDays: Int = 3) {
        try {
            val dir = File(context.filesDir, DIR_NAME)
            if (!dir.isDirectory) return
            // keepDays 下限卡 1：传 0 或负数会把今天正在写的文件也删掉。
            val cutoff = System.currentTimeMillis() - keepDays.coerceAtLeast(1) * DAY_MS
            val files = dir.listFiles() ?: return
            var removed = 0
            for (f in files) {
                if (!f.isFile || !f.name.endsWith(".srt", ignoreCase = true)) continue
                if (f.lastModified() >= cutoff) continue
                if (f.delete()) removed++
            }
            if (removed > 0) Log.i(TAG, "purgeOld removed=$removed keepDays=$keepDays")
        } catch (t: Throwable) {
            Log.w(TAG, "purgeOld failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 追加一条定稿字幕到它所属那天的日文件。
     *
     * startWallMs / endWallMs 是**墙钟毫秒**（调用方用「会话起点墙钟 + 会话内偏移」算好）。
     * 写入 SRT 的时间是「相对当天 00:00 的偏移」，这样同一文件里的块天然单调，
     * 跨零点的句子会自动落到新文件。
     */
    fun append(context: Context, startWallMs: Long, endWallMs: Long, text: String) {
        // SRT 一个块只允许一行文本；双语渲染（原文\n译文）会带换行，压成空格。
        val body = text.replace(NEWLINE_RE, " ").trim()
        if (body.isEmpty()) return
        synchronized(this) {
            try {
                val dir = File(context.filesDir, DIR_NAME)
                if (!dir.isDirectory && !dir.mkdirs()) {
                    Log.w(TAG, "append skipped: cannot create $dir")
                    return
                }
                // 用句子开始的墙钟决定「哪一天」，而不是 Date()：跨零点的长句要落到它开口那天。
                val dayStart = dayStartMs(startWallMs)
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(dayStart))
                val file = File(dir, "$day.srt")
                val builder = StringBuilder(64 + body.length)
                // 序号 = 当天已有块数 + 1（不是按行数数：正文里出现纯数字行会被误算成序号）。
                val stats = scanFile(file)
                builder.append(stats.blocks + 1).append('\n')
                // 合并/补译可能让新块的开口早于上一块的收尾（真机出现 66–130ms 的重叠），
                // 播放器遇到重叠块会跳过或错位，所以在这里把时间轴压平。
                val rawStart = (startWallMs - dayStart).coerceAtLeast(0L)
                val startOffset = rawStart.coerceAtLeast(stats.lastEndMs)
                val endOffset = (endWallMs - dayStart).coerceAtLeast(startOffset + 1L)
                builder.append(formatTime(startOffset)).append(" --> ").append(formatTime(endOffset)).append('\n')
                builder.append(body).append("\n\n")
                FileOutputStream(file, true).use { out ->
                    out.write(builder.toString().toByteArray(Charsets.UTF_8))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "append failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * 数「空行分隔的块」，顺带取最后一块的收尾偏移（毫秒）。
     *
     * 不用 `^\d+$` 行数：字幕正文本身可能是「2024」这种纯数字。
     * 每次追加都重读整个文件（一天几百条、几十 KB），换来不需要额外的计数元文件；
     * 真到了每天上万句的量级再改成 sidecar 计数。
     */
    private class FileStats(val blocks: Int, val lastEndMs: Long)

    private fun scanFile(file: File): FileStats {
        if (!file.isFile) return FileStats(0, 0L)
        var blocks = 0
        var lastEnd = 0L
        var inBlock = false
        try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (line.isBlank()) {
                        if (inBlock) {
                            blocks++
                            inBlock = false
                        }
                    } else {
                        inBlock = true
                        val arrow = line.indexOf("-->")
                        if (arrow > 0) {
                            val end = line.substring(arrow + 3).trim().substringBefore(' ')
                            lastEnd = maxOf(lastEnd, parseTime(end))
                        }
                    }
                    line = reader.readLine()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "scanFile failed: ${t.javaClass.simpleName}: ${t.message}")
            return FileStats(0, 0L)
        }
        if (inBlock) blocks++
        return FileStats(blocks, lastEnd)
    }

    /** HH:mm:ss,mmm → 毫秒。解析不了按 0 处理，宁可时间轴不动也不能抛。 */
    private fun parseTime(s: String): Long {
        return try {
            val hm = s.split(':')
            if (hm.size != 3) return 0L
            val secMs = hm[2].split(',')
            val h = hm[0].trim().toLong()
            val m = hm[1].trim().toLong()
            val sec = secMs[0].trim().toLong()
            val ms = if (secMs.size > 1) secMs[1].trim().toLong() else 0L
            ((h * 60 + m) * 60 + sec) * 1000 + ms
        } catch (_: Throwable) {
            0L
        }
    }

    /** 该墙钟时刻所在那天的 00:00（本地时区）。用 Calendar 而不是取模：
     *  时区偏移可能是 30/45 分钟，且夏令时会让一天不是 24 小时。
     */
    private fun dayStartMs(wallMs: Long): Long {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = wallMs
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * HH:mm:ss,mmm。算法与 SrtExporter.formatTime 一致（那边是 private，改可见性没必要，
     * 但格式必须一模一样，否则自动存的文件和手动导出的文件在播放器里表现不同）。
     * 这里额外固定 Locale.US：SrtExporter 用默认 locale，在阿拉伯语等区域会输出非 ASCII 数字，
     * SRT 规范只认 ASCII 数字。
     */
    private fun formatTime(msRaw: Long): String {
        val ms = msRaw.coerceAtLeast(0L)
        val hours = ms / 3_600_000
        val minutes = (ms % 3_600_000) / 60_000
        val seconds = (ms % 60_000) / 1_000
        val millis = ms % 1_000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }
}
