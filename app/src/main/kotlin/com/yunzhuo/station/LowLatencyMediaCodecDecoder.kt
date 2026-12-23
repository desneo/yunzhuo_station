package com.yunzhuo.station

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.yunzhuo.station.protocol.RtpVideoDepacketizer
import com.yunzhuo.station.protocol.RtspSdpParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 超低延迟硬件视频解码器：
 * 1. 优先选择带 FEATURE_LowLatency 的硬件解码器（在 G16 上精准命中 c2.qti.hevc.decoder.low_latency /
 *    c2.qti.avc.decoder.low_latency），彻底绕开普通硬解 10 帧（400ms）输出重排缓冲；
 * 2. 配置标准 KEY_LOW_LATENCY + 高通扩展低延迟参数（带三级安全降级，不黑屏崩溃）；
 * 3. 输入侧采用 4 帧有界最新 IDR 队列防止积压漂移，输出侧调用 releaseOutputBuffer(idx, true) 即解即显。
 */
class LowLatencyMediaCodecDecoder(
    private val codecType: RtspSdpParser.VideoCodecType,
    private val initialCsdUnits: List<ByteArray>,
    private val surface: Surface,
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onStats: (fps: Int, avgPipelineMs: Int, decoderName: String) -> Unit,
    private val onFatalError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val frameQueue = LinkedBlockingDeque<RtpVideoDepacketizer.AccessUnit>(MAX_QUEUE_FRAMES)
    private val arrivalTimesByPts = ConcurrentHashMap<Long, Long>()

    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var activeDecoderName: String = codecType.label
    @Volatile
    private var awaitingKeyFrame: Boolean = true
    @Volatile
    private var pendingParamSets: ByteArray? = null

    private var inputThread: Thread? = null
    private var outputThread: Thread? = null

    fun start(): Boolean {
        if (!surface.isValid) {
            onFatalError("视频 Surface 无效")
            return false
        }
        val created = createAndConfigureCodec() ?: return false
        codec = created
        running.set(true)
        awaitingKeyFrame = true
        pendingParamSets = null

        inputThread = Thread({ runInputLoop(created) }, "ll-dec-in").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        outputThread = Thread({ runOutputLoop(created) }, "ll-dec-out").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    fun enqueueAccessUnit(au: RtpVideoDepacketizer.AccessUnit) {
        if (!running.get()) return

        // 部分推流端将 VPS/SPS/PPS 作为独立 RTP 包在 IDR 前发出：暂存并与紧随的 IDR 合并送入
        if (au.hasParameterSets && !au.isKeyFrame && awaitingKeyFrame) {
            pendingParamSets = concatBytes(pendingParamSets, au.data)
            return
        }

        if (au.isKeyFrame) {
            // 新关键帧到来时清空所有积压旧帧，保证延迟永不累积漂移
            frameQueue.clear()
            awaitingKeyFrame = false
            val prefix = pendingParamSets
            pendingParamSets = null
            val merged = if (prefix != null) {
                au.copy(data = concatBytes(prefix, au.data))
            } else {
                au
            }
            frameQueue.offerLast(merged)
            return
        }

        if (awaitingKeyFrame) return

        if (!frameQueue.offerLast(au)) {
            // 解码线程瞬时来不及消化：清空旧 P 帧并等待下一 IDR 快速恢复，绝不堆积延迟
            frameQueue.clear()
            awaitingKeyFrame = true
            Log.w(TAG, "解码队列满，已丢弃过期积压帧并等待下一关键帧")
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        frameQueue.clear()
        inputThread?.interrupt()
        outputThread?.interrupt()
        runCatching { inputThread?.join(350L) }
        runCatching { outputThread?.join(350L) }
        inputThread = null
        outputThread = null

        val c = codec
        codec = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        arrivalTimesByPts.clear()
    }

    private fun createAndConfigureCodec(): MediaCodec? {
        val candidates = selectOrderedDecoders(codecType.mimeType)
        for (info in candidates) {
            val name = info.name
            val tiers = listOf(ConfigTier.QTI_FULL, ConfigTier.STANDARD_LOW_LATENCY, ConfigTier.BASIC)
            for (tier in tiers) {
                var instance: MediaCodec? = null
                try {
                    instance = MediaCodec.createByCodecName(name)
                    val format = buildMediaFormat(codecType, initialCsdUnits, info, instance, tier)
                    instance.configure(format, surface, null, 0)
                    instance.start()
                    activeDecoderName = name
                    Log.i(TAG, "已启动硬解: $name (${codecType.mimeType}, tier=$tier, csd=${initialCsdUnits.size})")
                    return instance
                } catch (e: Throwable) {
                    Log.w(TAG, "解码器配置失败: $name (tier=$tier): ${e.message}")
                    runCatching { instance?.release() }
                }
            }
        }
        onFatalError("无可用 ${codecType.label} 视频解码器")
        return null
    }

    private fun runInputLoop(mc: MediaCodec) {
        try {
            while (running.get()) {
                val au = frameQueue.pollFirst(20L, TimeUnit.MILLISECONDS) ?: continue
                if (!running.get()) break

                var queued = false
                while (running.get() && !queued) {
                    val inIndex = mc.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val buf = mc.getInputBuffer(inIndex)
                        if (buf != null) {
                            buf.clear()
                            if (au.data.size <= buf.capacity()) {
                                buf.put(au.data)
                                arrivalTimesByPts[au.presentationTimeUs] = au.arrivalNanoTime
                                if (arrivalTimesByPts.size > 32) {
                                    arrivalTimesByPts.clear()
                                    arrivalTimesByPts[au.presentationTimeUs] = au.arrivalNanoTime
                                }
                                val flags = if (au.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                mc.queueInputBuffer(inIndex, 0, au.data.size, au.presentationTimeUs, flags)
                            } else {
                                Log.w(TAG, "单帧过大(${au.data.size} > ${buf.capacity()})，已跳过")
                                mc.queueInputBuffer(inIndex, 0, 0, au.presentationTimeUs, 0)
                            }
                        }
                        queued = true
                    }
                }
            }
        } catch (_: InterruptedException) {
            // 正常停止
        } catch (e: Throwable) {
            if (running.get()) {
                Log.e(TAG, "解码输入线程异常", e)
                onFatalError("视频解码输入异常: ${e.message}")
            }
        }
    }

    private fun runOutputLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var framesInWindow = 0
        var windowStartNs = System.nanoTime()
        var emaPipelineMs = 0.0
        var hasEma = false

        try {
            while (running.get()) {
                val outIndex = mc.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val render = info.size > 0
                        // 核心低延迟点：不传 presentationTimeNs，跳过 VSYNC 节拍排队，解码完即刻上屏
                        mc.releaseOutputBuffer(outIndex, render)
                        if (render) {
                            val nowNs = System.nanoTime()
                            val arrivalNs = arrivalTimesByPts.remove(info.presentationTimeUs)
                            if (arrivalNs != null) {
                                val sampleMs = ((nowNs - arrivalNs) / 1_000_000.0).coerceIn(0.0, 2000.0)
                                emaPipelineMs = if (hasEma) (emaPipelineMs * 0.8 + sampleMs * 0.2) else sampleMs
                                hasEma = true
                            }
                            framesInWindow++
                            val elapsedNs = nowNs - windowStartNs
                            if (elapsedNs >= 1_000_000_000L) {
                                val fps = ((framesInWindow * 1_000_000_000L) / elapsedNs).toInt().coerceAtLeast(1)
                                val avgMs = if (hasEma) emaPipelineMs.toInt() else 0
                                onStats(fps, avgMs, activeDecoderName)
                                framesInWindow = 0
                                windowStartNs = nowNs
                            }
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = mc.outputFormat
                        val (w, h) = extractDisplaySize(fmt)
                        Log.i(TAG, "解码输出格式变更: ${w}x${h}, format=$fmt")
                        onVideoSizeChanged(w, h)
                    }
                }
            }
        } catch (_: InterruptedException) {
            // 正常停止
        } catch (e: Throwable) {
            if (running.get()) {
                Log.e(TAG, "解码输出线程异常", e)
                onFatalError("视频解码输出异常: ${e.message}")
            }
        }
    }

    private enum class ConfigTier {
        QTI_FULL,
        STANDARD_LOW_LATENCY,
        BASIC,
    }

    private fun buildMediaFormat(
        type: RtspSdpParser.VideoCodecType,
        csdUnits: List<ByteArray>,
        codecInfo: MediaCodecInfo,
        codecInstance: MediaCodec,
        tier: ConfigTier,
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(type.mimeType, 1920, 1080)

        // 注入 SDP 提取的初始参数集，加速首帧出图
        if (csdUnits.isNotEmpty()) {
            when (type) {
                RtspSdpParser.VideoCodecType.H265 -> {
                    val merged = ByteArrayOutputStream()
                    csdUnits.forEach { merged.write(it) }
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(merged.toByteArray()))
                }
                RtspSdpParser.VideoCodecType.H264 -> {
                    if (csdUnits.size >= 2) {
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(csdUnits[0]))
                        format.setByteBuffer("csd-1", ByteBuffer.wrap(csdUnits[1]))
                    } else {
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(csdUnits[0]))
                    }
                }
            }
        }

        if (tier == ConfigTier.BASIC) return format

        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }

        if (tier == ConfigTier.QTI_FULL) {
            val lowerName = codecInfo.name.lowercase()
            val supportedVendorKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { codecInstance.supportedVendorParameters }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val isQti = lowerName.contains("qti") || lowerName.contains("qcom")
            if (isQti || supportedVendorKeys.contains(QTI_LOW_LATENCY_KEY)) {
                if (supportedVendorKeys.isEmpty() || supportedVendorKeys.contains(QTI_LOW_LATENCY_KEY)) {
                    format.setInteger(QTI_LOW_LATENCY_KEY, 1)
                }
                if (supportedVendorKeys.isEmpty() || supportedVendorKeys.contains(QTI_PICTURE_ORDER_KEY)) {
                    format.setInteger(QTI_PICTURE_ORDER_KEY, 1)
                }
            }
        }
        return format
    }

    companion object {
        private const val TAG = "LowLatencyDecoder"
        private const val MAX_QUEUE_FRAMES = 4
        private const val QTI_LOW_LATENCY_KEY = "vendor.qti-ext-dec-low-latency.enable"
        private const val QTI_PICTURE_ORDER_KEY = "vendor.qti-ext-dec-picture-order.enable"

        private fun selectOrderedDecoders(mimeType: String): List<MediaCodecInfo> {
            val all = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            val matching = all.filter { info ->
                !info.isEncoder &&
                    !info.name.contains("secure", ignoreCase = true) &&
                    info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
            return matching.sortedBy { info ->
                val lower = info.name.lowercase()
                val isSoftware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    lower.startsWith("omx.google.") || lower.startsWith("c2.android.")
                }
                val hasLowLatencyFeature = runCatching {
                    val caps = info.getCapabilitiesForType(mimeType)
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) ||
                        lower.contains("low_latency")
                }.getOrDefault(false)

                when {
                    !isSoftware && hasLowLatencyFeature -> 0 // 最高优先级：c2.qti.*.decoder.low_latency
                    !isSoftware -> 1
                    else -> 2
                }
            }
        }

        private fun extractDisplaySize(fmt: MediaFormat): Pair<Int, Int> {
            val hasCrop = fmt.containsKey("crop-left") && fmt.containsKey("crop-right") &&
                fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")
            val w = if (hasCrop) {
                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                fmt.getInteger(MediaFormat.KEY_WIDTH)
            } else {
                1920
            }
            var h = if (hasCrop) {
                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                fmt.getInteger(MediaFormat.KEY_HEIGHT)
            } else {
                1080
            }
            if (!hasCrop && h == 1088) h = 1080
            return w to h
        }

        private fun concatBytes(first: ByteArray?, second: ByteArray): ByteArray {
            if (first == null || first.isEmpty()) return second
            val out = ByteArray(first.size + second.size)
            first.copyInto(out, 0)
            second.copyInto(out, first.size)
            return out
        }
    }
}
