package com.wo.livesub.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 系统声音采集：MediaProjection + AudioPlaybackCapture（Android 10 / API 29+）。
 *
 * 官方硬约束（AudioPlaybackCaptureConfiguration）：
 * - 被抓 App 的 usage 必须是 USAGE_UNKNOWN / USAGE_GAME / USAGE_MEDIA，其他 usage 抓不到；
 * - 被抓 App 的 capture policy 取 AudioManager 与 AudioAttributes 里最严格的一个，
 *   必须 ALLOW_CAPTURE_BY_ALL；allowAudioPlaybackCapture=false / ALLOW_CAPTURE_BY_NONE 一票否决；
 * - 必须同一 user profile；必须由用户先授权 createScreenCaptureIntent()。
 * 因此「浮层在但没有字幕」是合法结果，不是 bug，也不做合规绕过。
 */
class AudioCapture private constructor(
    private val record: AudioRecord,
    private val projection: MediaProjection
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val TAG = "LiveSubAudio"

        /** 建 AudioRecord 的最大尝试次数：上一轮 REMOTE_SUBMIX 没释放时可以靠重试救回来。 */
        private const val CREATE_ATTEMPTS = 3

        /**
         * 建 AudioRecord 必须在**有 Looper 的线程**上做：`AudioRecord.Builder#build()` 内部
         * 会 `new Handler()` 处理录制回调，在普通协程 worker（没有 Looper.prepare）上会直接抛
         * `RuntimeException: Can't create handler inside thread ... that has not called Looper.prepare()`。
         * 真机 2026-12-04 17:04 就是这么失败的。
         *
         * 但构造要过 IAudioRecord binder（真机约 200–400ms），放主线程会让首帧卡住。
         * 折中：起一个临时 HandlerThread 在后台建，建完就退出，不占主线程。
         */
        fun create(projection: MediaProjection): AudioCapture? {
            val thread = HandlerThread("livesub-audiorecord")
            thread.start()
            val latch = CountDownLatch(1)
            val out = AtomicReference<AudioCapture?>(null)
            try {
                val posted = Handler(thread.looper).post {
                    out.set(buildWithRetry(projection))
                    latch.countDown()
                }
                if (!posted) {
                    Log.w(TAG, "create: handler post rejected")
                    return null
                }
                if (!latch.await(6L, TimeUnit.SECONDS)) {
                    Log.w(TAG, "create: timeout waiting AudioRecord")
                    return null
                }
                return out.get()
            } finally {
                thread.quitSafely()
            }
        }

        private fun buildWithRetry(projection: MediaProjection): AudioCapture? {
            var lastReason = "unknown"
            repeat(CREATE_ATTEMPTS) { attempt ->
                try {
                    val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .build()

                    val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
                    if (minBytes <= 0) {
                        lastReason = "minBufferSize=$minBytes"
                        Log.w(TAG, "create attempt=$attempt $lastReason")
                    } else {
                        val record = AudioRecord.Builder()
                            .setAudioPlaybackCaptureConfig(config)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(ENCODING)
                                    .setSampleRate(SAMPLE_RATE)
                                    .setChannelMask(CHANNEL)
                                    .build()
                            )
                            .setBufferSizeInBytes(minBytes * 2)
                            .build()
                        if (record.state == AudioRecord.STATE_INITIALIZED) {
                            Log.i(TAG, "create ok attempt=$attempt")
                            return AudioCapture(record, projection)
                        }
                        lastReason = "state=${record.state}"
                        Log.w(TAG, "create attempt=$attempt $lastReason")
                        try {
                            record.release()
                        } catch (_: Throwable) {
                        }
                    }
                } catch (e: Throwable) {
                    // 真机上这条以前被整个吞掉，于是「独占混音没释放」被误报成「对方禁止采集」。
                    lastReason = "${e.javaClass.simpleName}: ${e.message}"
                    Log.w(TAG, "create attempt=$attempt failed $lastReason")
                }
                if (attempt < CREATE_ATTEMPTS - 1) {
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                    }
                }
            }
            Log.w(TAG, "create giving up after $CREATE_ATTEMPTS attempts, last=$lastReason")
            return null
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // 用户撤回投屏授权：音频会变静音，交给 Service 收尾。
            try { record.stop() } catch (_: Throwable) {}
        }
    }

    init {
        // 必须注册 Callback；忘记注销会在第二次授权时抛异常。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.registerCallback(projectionCallback, null)
        }
    }

    fun startReading(onSamples: (FloatArray) -> Unit) {
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.w(TAG, "startRecording failed state=${record.recordingState}")
            return
        }
        val buffer = ShortArray(SAMPLE_RATE / 10) // 100ms
        var errorStreak = 0
        while (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            val n = record.read(buffer, 0, buffer.size)
            if (n > 0) {
                errorStreak = 0
                val floats = FloatArray(n) { buffer[it] / 32768.0f }
                onSamples(floats)
                continue
            }
            if (n == 0) continue
            // 负数是 AudioRecord 错误码（DEAD_OBJECT / INVALID_OPERATION 等）。
            // 旧写法对 n<=0 一律 continue，采集失效后会在这里空转烧 CPU；连续出错直接退出。
            errorStreak++
            Log.w(TAG, "read error=$n streak=$errorStreak")
            if (errorStreak >= 5) break
        }
    }

    fun stop() {
        try { record.stop() } catch (_: Throwable) {}
    }

    fun close() {
        stop()
        try { projection.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
        try { record.release() } catch (_: Throwable) {}
        // MediaProjection 由 Service 统一 stop()，此处不重复 stop。
    }
}
