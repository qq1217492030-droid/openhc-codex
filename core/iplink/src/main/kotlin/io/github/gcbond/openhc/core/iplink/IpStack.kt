package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_MTU = 1400

/** IPv4 要求的最小 MTU（RFC 791）。再小就没法承载正常报文了。 */
private const val MIN_MTU = 576

private const val FIRST_EPHEMERAL_PORT = 49152
private const val LAST_EPHEMERAL_PORT = 65535

/** 监听队列默认长度。 */
private const val DEFAULT_BACKLOG = 8

/**
 * 用户态 IPv4 端点：只收发**完整的 IP 包**，不碰网卡、不碰路由。
 *
 * 使用方式（单线程驱动，不是线程安全的）：
 * - 收到的包交给 [onPacket]；
 * - 要发的包由 [sink] 同步拿走（必须立刻消费，不要留引用）；
 * - 收到的 UDP 数据报经 [listener] 回调，TCP 事件经 [tcpHandler] 回调；
 * - 重传/超时靠 [tick] 推进（建议每 20～100 毫秒调一次），时间从 [clockSource] 取。
 *
 * 这一层代替的是 TUN 网卡：有线连接在没有 VpnService 授权时，由它接管 NCM 链路上的 IP 包。
 * UDP 用于 HiCar 的 keepalive；TCP 覆盖控制与视频流（见 [TcpSocket] 里的简化说明）。
 *
 * 不做分片、不做转发：目的地址不是本机的包直接丢。
 */
class IpStack(
    localAddress: ByteArray,
    private val mtu: Int = DEFAULT_MTU,
    private val sink: Sink,
    private val listener: Listener,
    private val tcpHandler: TcpHandler = TcpHandler.NOOP,
    private val log: (String) -> Unit = {},
    private val clockSource: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    init {
        require(localAddress.size == Ipv4Address.LENGTH) { "本机地址必须是 4 字节: ${localAddress.size}" }
        require(mtu >= MIN_MTU) { "MTU 太小: $mtu" }
    }

    private val local = localAddress.copyOf()

    /** 本机地址的点分十进制，日志用。 */
    val localText: String get() = Ipv4Address.format(local)

    private val udpByPort = HashMap<Int, UdpSocket>()
    private val tcpByKey = HashMap<Long, TcpSocket>()
    private val listenersByPort = HashMap<Int, TcpListener>()
    private val tcpSockets = LinkedHashSet<TcpSocket>()
    private val random = java.util.Random(0x4F50454E4843L)
    private var nextEphemeralPort = FIRST_EPHEMERAL_PORT
    private var identification = 0
    private var closed = false

    /** 本机地址（4 字节，内部用，调用方不要改）。 */
    internal val localAddressBytes: ByteArray get() = local

    /** TCP 单段最大数据长度：MTU 减掉 IP 头与 TCP 头。 */
    internal val maxSegmentSize: Int get() = mtu - Ipv4.MIN_HEADER_LENGTH - TcpSegment.MIN_HEADER_LENGTH

    internal fun now(): Long = clockSource()

    private val packetsIn = AtomicLong()
    private val malformed = AtomicLong()
    private val foreignAddress = AtomicLong()
    private val udpReceived = AtomicLong()
    private val udpSent = AtomicLong()
    private val udpDropped = AtomicLong()
    private val badChecksum = AtomicLong()
    private val tcpPackets = AtomicLong()
    private val otherProtocol = AtomicLong()
    private val tcpSegmentsIn = AtomicLong()
    private val tcpSegmentsOut = AtomicLong()
    private val tcpBytesIn = AtomicLong()
    private val tcpBytesOut = AtomicLong()
    private val tcpDropped = AtomicLong()
    private val tcpResets = AtomicLong()
    private val tcpRetransmits = AtomicLong()
    private val tcpOutOfOrder = AtomicLong()
    private val tcpAccepted = AtomicLong()

    val stats: Stats
        get() = Stats(
            packetsIn = packetsIn.get(),
            malformed = malformed.get(),
            foreignAddress = foreignAddress.get(),
            udpReceived = udpReceived.get(),
            udpSent = udpSent.get(),
            udpDropped = udpDropped.get(),
            badChecksum = badChecksum.get(),
            tcpPackets = tcpPackets.get(),
            otherProtocol = otherProtocol.get(),
            tcpSegmentsIn = tcpSegmentsIn.get(),
            tcpSegmentsOut = tcpSegmentsOut.get(),
            tcpBytesIn = tcpBytesIn.get(),
            tcpBytesOut = tcpBytesOut.get(),
            tcpDropped = tcpDropped.get(),
            tcpResets = tcpResets.get(),
            tcpRetransmits = tcpRetransmits.get(),
            tcpOutOfOrder = tcpOutOfOrder.get(),
            tcpAccepted = tcpAccepted.get(),
        )

    // ---------------------------------------------------------------- 收

    /** 处理一个从链路收到的 IP 包。可以带尾部补齐字节，实际长度以 IP 头里的总长为准。 */
    fun onPacket(packet: ByteArray, offset: Int, length: Int) {
        if (closed) return
        packetsIn.incrementAndGet()
        val total = try {
            Ipv4.checkedTotalLength(packet, offset, length)
        } catch (e: MalformedMessageException) {
            malformed.incrementAndGet()
            log("丢弃非法 IPv4 包：${e.message}")
            return
        }
        if (!Ipv4Address.same(packet, Ipv4.destinationAt(offset), local)) {
            foreignAddress.incrementAndGet()
            return
        }
        when (Ipv4.protocol(packet, offset)) {
            Ipv4.PROTOCOL_UDP -> onUdp(packet, offset, total)
            Ipv4.PROTOCOL_TCP -> onTcp(packet, offset, total)
            else -> otherProtocol.incrementAndGet()
        }
    }

    private fun onUdp(packet: ByteArray, offset: Int, total: Int) {
        val segmentAt = Ipv4.payloadOffset(packet, offset)
        val segmentLength = total - Ipv4.headerLength(packet, offset)
        val header = try {
            UdpDatagram.parse(packet, segmentAt, segmentLength)
        } catch (e: MalformedMessageException) {
            malformed.incrementAndGet()
            log("丢弃非法 UDP 段：${e.message}")
            return
        }
        val socket = udpByPort[header.destinationPort]
        if (socket == null) {
            udpDropped.incrementAndGet()
            return
        }
        val fromKnownPeer = header.sourcePort == socket.remotePort &&
            Ipv4Address.same(packet, Ipv4.sourceAt(offset), socket.remoteAddress)
        if (socket.remotePort != 0 && !fromKnownPeer) {
            udpDropped.incrementAndGet()
            return
        }
        val stored = packet.u16be(segmentAt + UdpDatagram.CHECKSUM_OFFSET)
        if (stored != 0) {
            val computed = UdpDatagram.checksum(packet, offset, segmentAt, header.length)
            // 算出来是 0 时发送方按 RFC 768 写成 0xFFFF，这两种都算正确。
            val ok = computed == stored || (computed == 0 && stored == 0xFFFF)
            if (!ok) {
                badChecksum.incrementAndGet()
                return
            }
        }
        udpReceived.incrementAndGet()
        listener.onDatagram(socket, packet, segmentAt + UdpDatagram.HEADER_LENGTH, header.payloadLength)
    }

    // ---------------------------------------------------------------- TCP 收

    private fun onTcp(packet: ByteArray, offset: Int, total: Int) {
        tcpPackets.incrementAndGet()
        val segmentAt = Ipv4.payloadOffset(packet, offset)
        val segmentLength = total - Ipv4.headerLength(packet, offset)
        val header = try {
            TcpSegment.parse(packet, segmentAt, segmentLength)
        } catch (e: MalformedMessageException) {
            malformed.incrementAndGet()
            log("丢弃非法 TCP 段：${e.message}")
            return
        }
        tcpSegmentsIn.incrementAndGet()
        val stored = packet.u16be(segmentAt + TcpSegment.CHECKSUM_OFFSET)
        if (stored != TcpSegment.checksum(packet, offset, segmentAt, segmentLength)) {
            badChecksum.incrementAndGet()
            tcpDropped.incrementAndGet()
            return
        }

        val now = clockSource()
        val peerKey = packet.addressAt(Ipv4.sourceAt(offset))
        val socket = tcpByKey[tcpKey(header.destinationPort, header.sourcePort, peerKey)]
        if (socket != null) {
            socket.onSegment(packet, segmentAt, segmentLength, header, segmentLength - header.dataOffset, now)
            return
        }

        val listening = listenersByPort[header.destinationPort]
        if (listening != null && header.hasSyn && !header.hasAck) {
            if (listening.isFull) {
                log("端口 ${listening.localPort} 的等待队列已满，复位新连接")
                tcpDropped.incrementAndGet()
                sendReset(packet, offset, header)
                return
            }
            openPassive(listening, packet, offset, header, peerKey, now)
            return
        }

        // 这个四元组没人认领：回 RST。对 RST 本身不再回，免得两端互相打。
        if (!header.hasRst) sendReset(packet, offset, header)
        tcpDropped.incrementAndGet()
    }

    private fun openPassive(
        listener: TcpListener,
        packet: ByteArray,
        offset: Int,
        header: TcpSegment.Header,
        peerKey: Int,
        now: Long,
    ) {
        val peer = packet.copyOfRange(Ipv4.sourceAt(offset), Ipv4.sourceAt(offset) + Ipv4Address.LENGTH)
        val socket = TcpSocket(this, listener.localPort, peer, header.sourcePort)
        tcpByKey[tcpKey(listener.localPort, header.sourcePort, peerKey)] = socket
        tcpSockets.add(socket)
        socket.openPassive(header.sequence, header.window, now, random.nextInt())
        listener.enqueue(socket)
        tcpAccepted.incrementAndGet()
    }

    /** 给一个没人认领的段回 RST（源/目的地址与端口对调）。 */
    private fun sendReset(packet: ByteArray, offset: Int, header: TcpSegment.Header) {
        val peer = packet.copyOfRange(Ipv4.sourceAt(offset), Ipv4.sourceAt(offset) + Ipv4Address.LENGTH)
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val out = ByteArray(segmentAt + TcpSegment.MIN_HEADER_LENGTH)
        var ack = header.sequence + (Ipv4.payloadLength(packet, offset) - header.dataOffset)
        if (header.hasSyn) ack += 1
        if (header.hasFin) ack += 1
        val seq = if (header.hasAck) header.acknowledgement else 0
        TcpSegment.writeHeader(
            out = out,
            segmentOffset = segmentAt,
            sourcePort = header.destinationPort,
            destinationPort = header.sourcePort,
            sequence = seq,
            acknowledgement = ack,
            flags = TcpSegment.FLAG_RST or TcpSegment.FLAG_ACK,
            window = 0,
            options = null,
        )
        Ipv4.writeHeader(
            out = out,
            payloadOffset = segmentAt,
            payloadLength = TcpSegment.MIN_HEADER_LENGTH,
            protocol = Ipv4.PROTOCOL_TCP,
            source = local,
            destination = peer,
            identification = nextIdentification(),
        )
        TcpSegment.writeChecksum(out, 0, segmentAt, TcpSegment.MIN_HEADER_LENGTH)
        transmitTcp(out, 0)
    }

    // ---------------------------------------------------------------- TCP 生命周期

    /**
     * 监听 [port]。端口已被监听、被 UDP 或临时端口占用时返回 null。
     * [backlog] 是等待 [TcpListener.accept] 取走的连接上限。
     */
    fun listenTcp(port: Int, backlog: Int = DEFAULT_BACKLOG): TcpListener? {
        if (closed) return null
        if (port !in 1..65535) return null
        if (backlog < 1) return null
        if (listenersByPort.containsKey(port) || portOccupied(port)) {
            log("端口 $port 已被占用，不能监听")
            return null
        }
        val listener = TcpListener(this, port, backlog)
        listenersByPort[port] = listener
        return listener
    }

    /**
     * 主动连接 [remoteAddress]:[remotePort]，立刻返回 socket（握手是异步的，完成时回调
     * [TcpHandler.onConnected]）。临时端口用完或参数非法时返回 null。
     */
    fun connectTcp(remoteAddress: ByteArray, remotePort: Int): TcpSocket? {
        if (closed) return null
        if (remoteAddress.size != Ipv4Address.LENGTH) return null
        if (remotePort !in 1..65535) return null
        val port = allocatePort() ?: return null
        val socket = TcpSocket(this, port, remoteAddress, remotePort)
        tcpByKey[tcpKey(port, remotePort, socket.addressKey)] = socket
        tcpSockets.add(socket)
        socket.openActive(random.nextInt(), clockSource())
        return socket
    }

    /** 推进 TCP 定时器（重传、零窗口探测、TIME_WAIT 到期）。建议 20～100 毫秒调一次。 */
    fun tick() {
        if (closed) return
        val now = clockSource()
        for (socket in tcpSockets.toList()) socket.onTick(now)
    }

    internal fun isListening(listener: TcpListener): Boolean = listenersByPort[listener.localPort] === listener

    internal fun closeListener(listener: TcpListener) {
        if (isListening(listener)) listenersByPort.remove(listener.localPort)
    }

    internal fun detachTcp(socket: TcpSocket) {
        tcpSockets.remove(socket)
        tcpByKey.remove(tcpKey(socket.localPort, socket.remotePort, socket.addressKey))
    }

    /** TCP 包从链路发出。返回 false 表示链路没写出去。 */
    internal fun transmitTcp(packet: ByteArray, payloadBytes: Int): Boolean {
        if (closed) return false
        if (!sink.send(packet, packet.size)) {
            tcpDropped.incrementAndGet()
            return false
        }
        tcpSegmentsOut.incrementAndGet()
        if (payloadBytes > 0) tcpBytesOut.addAndGet(payloadBytes.toLong())
        return true
    }

    internal fun notifyConnected(socket: TcpSocket) {
        tcpHandler.onConnected(socket)
    }

    internal fun deliverTcpData(socket: TcpSocket, packet: ByteArray, offset: Int, length: Int) {
        tcpBytesIn.addAndGet(length.toLong())
        tcpHandler.onData(socket, packet, offset, length)
    }

    internal fun notifyEof(socket: TcpSocket) {
        tcpHandler.onEof(socket)
    }

    internal fun notifyClosed(socket: TcpSocket, reason: CloseReason) {
        if (reason == CloseReason.RESET) tcpResets.incrementAndGet()
        tcpHandler.onClosed(socket, reason)
    }

    internal fun noteTcpRetransmit() {
        tcpRetransmits.incrementAndGet()
    }

    internal fun noteTcpOutOfOrder() {
        tcpOutOfOrder.incrementAndGet()
    }

    /** 连接表的键：对端地址 + 对端端口 + 本端端口，压成一个 Long，省掉每包一次对象分配。 */
    private fun tcpKey(localPort: Int, remotePort: Int, peerAddress: Int): Long =
        (peerAddress.toLong() shl 32) or (remotePort.toLong() shl 16) or localPort.toLong()

    // ---------------------------------------------------------------- 发

    internal fun sendUdp(socket: UdpSocket, data: ByteArray, offset: Int, length: Int): Boolean {
        if (closed) return false
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "负载范围非法: offset=$offset length=$length size=${data.size}"
        }
        if (socket.remotePort == 0 || udpByPort[socket.localPort] !== socket) return false
        val maxPayload = mtu - Ipv4.MIN_HEADER_LENGTH - UdpDatagram.HEADER_LENGTH
        if (length > maxPayload) {
            udpDropped.incrementAndGet()
            log("UDP 负载超过 MTU：$length > $maxPayload 字节")
            return false
        }
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val segmentLength = UdpDatagram.HEADER_LENGTH + length
        val packet = ByteArray(segmentAt + segmentLength)
        UdpDatagram.writeHeader(packet, segmentAt, socket.localPort, socket.remotePort, length)
        System.arraycopy(data, offset, packet, segmentAt + UdpDatagram.HEADER_LENGTH, length)
        Ipv4.writeHeader(
            out = packet,
            payloadOffset = segmentAt,
            payloadLength = segmentLength,
            protocol = Ipv4.PROTOCOL_UDP,
            source = local,
            destination = socket.remoteAddress,
            identification = nextIdentification(),
        )
        UdpDatagram.writeChecksum(packet, 0, segmentAt, segmentLength)
        if (!sink.send(packet, packet.size)) {
            udpDropped.incrementAndGet()
            return false
        }
        udpSent.incrementAndGet()
        return true
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 开一个 UDP socket，绑一个临时端口，对端是 [remoteAddress]:[remotePort]。
     * 端口耗尽或参数不合法时返回 null。
     */
    fun openUdp(remoteAddress: ByteArray, remotePort: Int): UdpSocket? {
        if (closed) return null
        if (remoteAddress.size != Ipv4Address.LENGTH) return null
        if (remotePort !in 1..65535) return null
        val port = allocatePort() ?: return null
        val socket = UdpSocket(this, port, remoteAddress, remotePort)
        udpByPort[port] = socket
        return socket
    }

    /** A receive-only UDP endpoint on this USB link. Port zero requests an ephemeral port. */
    fun bindUdp(localPort: Int): UdpSocket? {
        if (closed || localPort !in 0..65535) return null
        val port = if (localPort == 0) allocatePort() ?: return null else localPort
        if (port in udpByPort) return null
        return UdpSocket(this, port, ByteArray(4), 0).also { udpByPort[port] = it }
    }

    internal fun isUdpOpen(socket: UdpSocket): Boolean = udpByPort[socket.localPort] === socket

    internal fun closeUdp(socket: UdpSocket) {
        if (udpByPort[socket.localPort] === socket) udpByPort.remove(socket.localPort)
    }

    fun close() {
        closed = true
        udpByPort.clear()
        for (socket in tcpSockets.toList()) socket.onStackClosed()
        tcpSockets.clear()
        tcpByKey.clear()
        listenersByPort.clear()
    }

    // ---------------------------------------------------------------- 内部

    /** 端口是否被 UDP、监听端口或已建立的 TCP 连接占着。 */
    private fun portOccupied(port: Int): Boolean {
        if (udpByPort.containsKey(port) || listenersByPort.containsKey(port)) return true
        for (socket in tcpSockets) {
            if (socket.localPort == port) return true
        }
        return false
    }

    private fun allocatePort(): Int? {
        val count = LAST_EPHEMERAL_PORT - FIRST_EPHEMERAL_PORT + 1
        var candidate = nextEphemeralPort
        for (i in 0 until count) {
            val port = FIRST_EPHEMERAL_PORT + (candidate - FIRST_EPHEMERAL_PORT + i) % count
            if (!portOccupied(port)) {
                nextEphemeralPort = FIRST_EPHEMERAL_PORT + (port - FIRST_EPHEMERAL_PORT + 1) % count
                return port
            }
        }
        log("临时端口已用完")
        return null
    }

    internal fun nextIdentification(): Int {
        identification = (identification + 1) and 0xFFFF
        return identification
    }

    /** 栈要发出的 IP 包交给它。**必须同步消费**，不要留引用。返回 false 表示链路没写出去。 */
    fun interface Sink {
        fun send(packet: ByteArray, length: Int): Boolean
    }

    /** 收到数据报。**回调期间** [data] 有效，回调返回后不要留引用。 */
    fun interface Listener {
        fun onDatagram(socket: UdpSocket, data: ByteArray, offset: Int, length: Int)
    }

    class Stats(
        val packetsIn: Long,
        val malformed: Long,
        val foreignAddress: Long,
        val udpReceived: Long,
        val udpSent: Long,
        val udpDropped: Long,
        val badChecksum: Long,
        val tcpPackets: Long,
        val otherProtocol: Long,
        val tcpSegmentsIn: Long = 0,
        val tcpSegmentsOut: Long = 0,
        val tcpBytesIn: Long = 0,
        val tcpBytesOut: Long = 0,
        val tcpDropped: Long = 0,
        val tcpResets: Long = 0,
        val tcpRetransmits: Long = 0,
        val tcpOutOfOrder: Long = 0,
        val tcpAccepted: Long = 0,
    ) {
        override fun toString(): String =
            "收 $packetsIn，非法 $malformed，非本机 $foreignAddress，UDP 收 $udpReceived/发 $udpSent" +
                "/丢 $udpDropped，校验错 $badChecksum，TCP 段 收 $tcpSegmentsIn/发 $tcpSegmentsOut" +
                "，TCP 字节 收 $tcpBytesIn/发 $tcpBytesOut，TCP 丢 $tcpDropped，复位 $tcpResets" +
                "，重传 $tcpRetransmits，乱序 $tcpOutOfOrder，建连 $tcpAccepted，其他协议 $otherProtocol"
    }
}
