package com.yunzhuo.station

import com.yunzhuo.station.protocol.AishengProtocol
import com.yunzhuo.station.protocol.SeekerCommandPlanner
import com.yunzhuo.station.protocol.SeekerModel
import com.yunzhuo.station.protocol.VirtualSeekerEngine
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 导引头统一通信链路抽象：
 * - [VirtualSeekerTransport]：完整跑通 45B 控制帧编码 -> 虚拟导引头状态机 -> 104B 遥测帧流式解码（50Hz）
 * - [TcpSeekerTransport]：真实 TCP 客户端直连导引头/网关 8001 端口，断线自动重连并维持心跳
 */
interface SeekerTransport {
    interface Listener {
        fun onConnectionChanged(connected: Boolean, summary: String)
        fun onTelemetry(frame: AishengProtocol.TelemetryFrame, hz: Int)
        fun onLog(message: String)
    }

    fun start()
    fun stop()
    fun sendPlanned(steps: List<SeekerCommandPlanner.PlannedStep>)
    fun sendRawControl(frame: AishengProtocol.ControlFrame, description: String? = null)
    fun virtualSceneSnapshot(): VirtualSeekerEngine.SceneSnapshot? = null
}

/**
 * 虚拟导引头协议仿真传输层（用于无真机连接时在 G16 上做完整协议闭环测试）。
 */
class VirtualSeekerTransport(
    private val model: SeekerModel,
    private val initialLens: AishengProtocol.LensMode,
    private val listener: SeekerTransport.Listener,
) : SeekerTransport {

    private val engine = VirtualSeekerEngine(model, initialLens)
    private val parser = AishengProtocol.TelemetryStreamParser()
    private val running = AtomicBoolean(false)
    private val rxCounter = AtomicInteger(0)
    @Volatile
    private var currentHz = 50
    private var scheduler: ScheduledExecutorService? = null

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        engine.resetForModel(model, initialLens)
        parser.reset()
        rxCounter.set(0)
        listener.onConnectionChanged(true, "虚拟仿真 ${model.displayName}")
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "virtual-seeker-loop").apply { isDaemon = true }
        }
        scheduler = exec

        // 50 Hz 虚拟协议遥测回环（编码 104B -> 走真实流式解析器解码）
        exec.scheduleAtFixedRate({
            if (!running.get()) return@scheduleAtFixedRate
            val rawTelemetry = engine.stepAndEncodeTelemetry(20L)
            val decoded = parser.feed(rawTelemetry)
            for (frame in decoded) {
                rxCounter.incrementAndGet()
                listener.onTelemetry(frame, currentHz)
            }
        }, 0L, 20L, TimeUnit.MILLISECONDS)

        exec.scheduleAtFixedRate({
            currentHz = rxCounter.getAndSet(0)
        }, 1000L, 1000L, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        scheduler?.shutdownNow()
        scheduler = null
        listener.onConnectionChanged(false, "已停止")
    }

    override fun sendPlanned(steps: List<SeekerCommandPlanner.PlannedStep>) {
        val exec = scheduler ?: return
        var accDelay = 0L
        for (step in steps) {
            accDelay += step.delayBeforeMs
            exec.schedule({
                if (running.get()) {
                    sendRawControl(step.frame, step.description)
                }
            }, accDelay, TimeUnit.MILLISECONDS)
        }
    }

    override fun sendRawControl(frame: AishengProtocol.ControlFrame, description: String?) {
        val exec = scheduler ?: return
        exec.execute {
            if (!running.get()) return@execute
            val bytes = AishengProtocol.encodeControlFrame(
                frame.copy(timestampMs = System.currentTimeMillis() and 0xFFFFFFFFL)
            )
            val accepted = engine.onControlBytes(bytes)
            if (description != null) {
                val suffix = if (accepted) "" else "（已被导引头忽略/条件未满足）"
                listener.onLog(description + suffix)
            }
        }
    }

    override fun virtualSceneSnapshot(): VirtualSeekerEngine.SceneSnapshot = engine.snapshotScene()
}

/**
 * 真实导引头 / 仿真网关 TCP 传输层（主动连接 host:8001，50Hz 接收 104B 遥测帧，带冷却控制）。
 */
class TcpSeekerTransport(
    private val model: SeekerModel,
    private val host: String,
    private val port: Int,
    private val listener: SeekerTransport.Listener,
) : SeekerTransport {

    private data class QueuedTx(
        val frame: AishengProtocol.ControlFrame,
        val delayBeforeMs: Long,
        val description: String?,
    )

    private val running = AtomicBoolean(false)
    private val txQueue = LinkedBlockingQueue<QueuedTx>(64)
    private val parser = AishengProtocol.TelemetryStreamParser()
    private val rxCounter = AtomicInteger(0)

    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var connectingSocket: Socket? = null
    @Volatile
    private var currentHz: Int = 0
    @Volatile
    private var lastNonHeartbeatCmd: Int = -1
    @Volatile
    private var lastNonHeartbeatAtMs: Long = 0L

    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var hbScheduler: ScheduledExecutorService? = null

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        parser.reset()
        rxCounter.set(0)

        rxThread = Thread({ rxLoop() }, "seeker-tcp-rx").apply {
            isDaemon = true
            start()
        }
        txThread = Thread({ txLoop() }, "seeker-tcp-tx").apply {
            isDaemon = true
            start()
        }
        hbScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "seeker-tcp-hb").apply { isDaemon = true }
        }.also { exec ->
            exec.scheduleAtFixedRate({
                if (running.get() && socket?.isConnected == true) {
                    txQueue.offer(QueuedTx(AishengProtocol.ControlFrame(AishengProtocol.CMD_HEARTBEAT), 0L, null))
                }
            }, 150L, 150L, TimeUnit.MILLISECONDS)
            exec.scheduleAtFixedRate({
                currentHz = rxCounter.getAndSet(0)
            }, 1000L, 1000L, TimeUnit.MILLISECONDS)
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        hbScheduler?.shutdownNow()
        hbScheduler = null
        closeSocket()
        rxThread?.interrupt()
        txThread?.interrupt()
        txQueue.clear()
        listener.onConnectionChanged(false, "已断开")
    }

    override fun sendPlanned(steps: List<SeekerCommandPlanner.PlannedStep>) {
        for (step in steps) {
            txQueue.offer(QueuedTx(step.frame, step.delayBeforeMs, step.description))
        }
    }

    override fun sendRawControl(frame: AishengProtocol.ControlFrame, description: String?) {
        txQueue.offer(QueuedTx(frame, 0L, description))
    }

    private fun rxLoop() {
        val buf = ByteArray(2048)
        while (running.get()) {
            val s = ensureConnected()
            if (s == null) {
                sleepQuietly(800L)
                continue
            }
            try {
                val n = s.getInputStream().read(buf)
                if (n < 0) {
                    closeSocket()
                    listener.onConnectionChanged(false, "TCP 对端断开，准备重连...")
                    continue
                }
                if (n > 0) {
                    val frames = parser.feed(buf, n)
                    for (frame in frames) {
                        rxCounter.incrementAndGet()
                        listener.onTelemetry(frame, currentHz)
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                // 正常超时轮询，继续检查 running
            } catch (e: IOException) {
                closeSocket()
                if (running.get()) {
                    listener.onConnectionChanged(false, "TCP 断开（${e.message ?: "IO错误"}），重连中...")
                    sleepQuietly(800L)
                }
            }
        }
    }

    private fun txLoop() {
        while (running.get()) {
            val item = try {
                txQueue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (item.delayBeforeMs > 0L) {
                sleepQuietly(item.delayBeforeMs)
            }
            val cmd = item.frame.command
            if (cmd != AishengProtocol.CMD_HEARTBEAT && lastNonHeartbeatCmd >= 0) {
                val minGap = if (lastNonHeartbeatCmd == AishengProtocol.CMD_FRAME_MOVE) {
                    model.moveCooldownMs
                } else {
                    model.discreteCooldownMs
                }
                val elapsed = System.currentTimeMillis() - lastNonHeartbeatAtMs
                if (elapsed in 0 until minGap) {
                    sleepQuietly(minGap - elapsed)
                }
            }
            val s = socket
            if (s == null || !s.isConnected || s.isClosed) {
                if (item.description != null) {
                    listener.onLog("未连接 TCP $host:$port，无法发送：${item.description}")
                }
                continue
            }
            try {
                val bytes = AishengProtocol.encodeControlFrame(
                    item.frame.copy(timestampMs = System.currentTimeMillis() and 0xFFFFFFFFL)
                )
                synchronized(s) {
                    s.getOutputStream().write(bytes)
                    s.getOutputStream().flush()
                }
                if (cmd != AishengProtocol.CMD_HEARTBEAT) {
                    lastNonHeartbeatCmd = cmd
                    lastNonHeartbeatAtMs = System.currentTimeMillis()
                }
                if (item.description != null) {
                    listener.onLog(item.description)
                }
            } catch (e: IOException) {
                closeSocket()
                if (item.description != null) {
                    listener.onLog("发送失败（${e.message}）：${item.description}")
                }
            }
        }
    }

    private fun ensureConnected(): Socket? {
        if (!running.get()) return null
        val current = socket
        if (current != null && current.isConnected && !current.isClosed) return current
        val s = Socket()
        connectingSocket = s
        return try {
            s.tcpNoDelay = true
            s.soTimeout = 200
            s.connect(InetSocketAddress(host, port), 2000)
            connectingSocket = null
            if (!running.get()) {
                runCatching { s.close() }
                return null
            }
            parser.reset()
            socket = s
            listener.onConnectionChanged(true, "TCP $host:$port 已连接")
            s
        } catch (_: IOException) {
            connectingSocket = null
            runCatching { s.close() }
            if (running.get()) {
                listener.onConnectionChanged(false, "TCP 未连接 ($host:$port)")
            }
            null
        }
    }

    private fun closeSocket() {
        val pending = connectingSocket
        connectingSocket = null
        if (pending != null) {
            runCatching { pending.close() }
        }
        val s = socket
        socket = null
        if (s != null) {
            runCatching { s.close() }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
