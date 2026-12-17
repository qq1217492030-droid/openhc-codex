package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.core.iplink.IpPacketPort
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 没有 TUN 时的隧道：把 NCM 数据面（[NcmDataPath]）和用户态协议栈（`core:iplink`）用一个有界队列对起来。
 *
 * ```
 * 手机 → NCM → [PacketTunnel.write] → 收包队列 → [IpPacketPort.receive] → IpStack.onPacket（会话线程）
 * 手机 ← NCM ← [PacketTunnel.read]  ← 发包队列 ← [IpPacketPort.send]    ← IpStack 要发的包
 * ```
 *
 * 两侧各在自己的线程上跑：[PacketTunnel] 那侧是数据面的收/发线程，[IpPacketPort] 那侧是会话协议线程。
 * 队列有界，满了就丢——TCP 有重传兜底，UDP 保活丢一个数据报也没有影响。
 *
 * 本类不拥有 [NcmDataPath]，也不驱动协议栈：它只是一段管道。会话结束时由创建方 [close]。
 */
class IpStackTunnel(
    /** 收包队列长度（手机 → 车机）。按包数算，256 个约 380 KB。 */
    inboundCapacity: Int = DEFAULT_INBOUND_CAPACITY,
    /** 发包队列长度（车机 → 手机）。 */
    outboundCapacity: Int = DEFAULT_OUTBOUND_CAPACITY,
) : PacketTunnel, IpPacketPort {

    init {
        require(inboundCapacity > 0) { "inboundCapacity 必须为正" }
        require(outboundCapacity > 0) { "outboundCapacity 必须为正" }
    }

    /** 计数快照，排查用。 */
    class Stats(
        val packetsIn: Long,
        val bytesIn: Long,
        val droppedIn: Long,
        val packetsOut: Long,
        val bytesOut: Long,
        val droppedOut: Long,
    ) {
        override fun toString(): String =
            "收 $packetsIn（$bytesIn 字节，丢 $droppedIn），发 $packetsOut（$bytesOut 字节，丢 $droppedOut）"
    }

    private val inbound = ArrayBlockingQueue<ByteArray>(inboundCapacity)
    private val outbound = ArrayBlockingQueue<ByteArray>(outboundCapacity)
    private val closed = AtomicBoolean(false)

    private val packetsIn = AtomicLong()
    private val bytesIn = AtomicLong()
    private val droppedIn = AtomicLong()
    private val packetsOut = AtomicLong()
    private val bytesOut = AtomicLong()
    private val droppedOut = AtomicLong()

    val isClosed: Boolean get() = closed.get()

    fun stats(): Stats = Stats(
        packetsIn = packetsIn.get(),
        bytesIn = bytesIn.get(),
        droppedIn = droppedIn.get(),
        packetsOut = packetsOut.get(),
        bytesOut = bytesOut.get(),
        droppedOut = droppedOut.get(),
    )

    // ---------------------------------------------------------------- 数据面那一侧（PacketTunnel）

    /** 数据面读：取一个要发给手机的包。0 表示暂时没有，负数表示管道已关。 */
    override fun read(buffer: ByteArray, offset: Int, maxLength: Int): Int {
        if (closed.get() && outbound.isEmpty()) return -1
        val packet = try {
            outbound.poll(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1
        }
        if (packet == null) return if (closed.get()) -1 else 0
        if (packet.size > maxLength) {
            // 缓冲比包小：丢掉这一个，不能截断（截断的 IP 包会被对端当校验错丢掉，还会掩盖真问题）。
            droppedOut.incrementAndGet()
            return 0
        }
        System.arraycopy(packet, 0, buffer, offset, packet.size)
        packetsOut.incrementAndGet()
        bytesOut.addAndGet(packet.size.toLong())
        return packet.size
    }

    /** 数据面写：手机来的包进收包队列。 */
    override fun write(buffer: ByteArray, offset: Int, length: Int): Boolean {
        if (length <= 0) return false
        if (closed.get()) return false
        val copy = ByteArray(length)
        System.arraycopy(buffer, offset, copy, 0, length)
        if (!inbound.offer(copy)) {
            droppedIn.incrementAndGet()
            return false
        }
        return true
    }

    /** 让正在阻塞的 [read] 尽快返回负数。可在任意线程、重复调用；调用之后管道不再接受新包。 */
    override fun wakeup() {
        closed.set(true)
    }

    /** 关闭并释放队列里剩下的包。之后 [read] / [receive] 返回负数，[write] / [send] 返回 false。 */
    fun close() {
        closed.set(true)
        outbound.clear()
        inbound.clear()
    }

    // ---------------------------------------------------------------- 协议栈那一侧（IpPacketPort）

    /** 栈取包：从收包队列里取一个手机发来的包。0 表示暂时没有，负数表示管道已关。 */
    override fun receive(buffer: ByteArray, offset: Int, maxLength: Int): Int {
        val packet = inbound.poll() ?: return if (closed.get()) -1 else 0
        if (packet.size > maxLength) {
            droppedIn.incrementAndGet()
            return 0
        }
        System.arraycopy(packet, 0, buffer, offset, packet.size)
        packetsIn.incrementAndGet()
        bytesIn.addAndGet(packet.size.toLong())
        return packet.size
    }

    /** 栈发包：进发包队列，等数据面来取。 */
    override fun send(packet: ByteArray, length: Int): Boolean {
        if (length <= 0) return false
        if (closed.get()) return false
        // IpStack 每个包都是新分配的定长数组，长度等于包长，可以直接入队；不一致时才复制。
        val stored = if (packet.size == length) packet else packet.copyOf(length)
        if (!outbound.offer(stored)) {
            droppedOut.incrementAndGet()
            return false
        }
        return true
    }

    private companion object {
        const val DEFAULT_INBOUND_CAPACITY = 256
        const val DEFAULT_OUTBOUND_CAPACITY = 512

        /** [read] 一次最多阻塞多久。数据面的发送循环拿到 0 就再读一次，这个值只影响关停的灵敏度。 */
        const val READ_TIMEOUT_MS = 200L
    }
}
