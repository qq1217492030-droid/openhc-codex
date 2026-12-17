package io.github.gcbond.openhc.core.iplink

/**
 * TCP 测试夹具：一边是「车机」（被测的 [IpStack]），一边手工扮演「手机」发段。
 *
 * 所有时间由 [now] 控制，测试里直接改它再调 [IpStack.tick] 就能验证重传与超时。
 */
internal class TcpTestHarness(mtu: Int = 1400) {

    val car = Ipv4Address.parse("192.168.66.150")!!
    val phone = Ipv4Address.parse("192.168.66.100")!!

    /** 本端（车机）端口：主动连接时是临时端口，被动监听时是监听端口。 */
    var boundPort = 32401

    /** 对端（手机）端口。 */
    var peerPort = 32400

    var now = 1_000L

    val sent = ArrayList<ByteArray>()
    var linkUp = true

    val connected = ArrayList<TcpSocket>()
    val dataChunks = ArrayList<ByteArray>()
    val eof = ArrayList<TcpSocket>()
    val closed = ArrayList<Pair<TcpSocket, CloseReason>>()

    /** 本端初始序号（SYN 里发的那个）。 */
    var localIss = 0

    /** 对端初始序号。 */
    var remoteIss = 7_777

    /** 握手完成后本端下一个要发的序号。 */
    val ourNextSeq: Int get() = localIss + 1

    /** 握手完成后对端下一个要发的序号。 */
    val peerNextSeq: Int get() = remoteIss + 1

    val stack = IpStack(
        localAddress = car,
        mtu = mtu,
        sink = { packet, length ->
            if (!linkUp) {
                false
            } else {
                sent.add(packet.copyOf(length))
                true
            }
        },
        listener = { _, _, _, _ -> },
        tcpHandler = object : TcpHandler {
            override fun onConnected(socket: TcpSocket) {
                connected.add(socket)
            }

            override fun onData(socket: TcpSocket, data: ByteArray, offset: Int, length: Int) {
                dataChunks.add(data.copyOfRange(offset, offset + length))
            }

            override fun onEof(socket: TcpSocket) {
                eof.add(socket)
            }

            override fun onClosed(socket: TcpSocket, reason: CloseReason) {
                closed.add(socket to reason)
            }
        },
        clockSource = { now },
    )

    /** 收到的数据拼成一个字符串（测试里都是文本）。 */
    fun receivedText(): String {
        val out = StringBuilder()
        for (chunk in dataChunks) out.append(String(chunk, Charsets.UTF_8))
        return out.toString()
    }

    fun receivedBytes(): Int = dataChunks.sumOf { it.size }

    fun clearSent() = sent.clear()

    /** 手动造一个「手机 → 车机」的 TCP 段。 */
    fun inbound(
        flags: Int,
        seq: Int,
        ack: Int,
        window: Int = TcpSocket.RECEIVE_WINDOW,
        payload: ByteArray = ByteArray(0),
        sourcePort: Int = peerPort,
        destinationPort: Int = boundPort,
        destination: ByteArray = car,
    ): ByteArray {
        val options = if (flags and TcpSegment.FLAG_SYN != 0) TcpSegment.mssOption(1360) else null
        val optionsLength = if (options == null) 0 else 4
        val headerLength = TcpSegment.MIN_HEADER_LENGTH + optionsLength
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val segmentLength = headerLength + payload.size
        val packet = ByteArray(segmentAt + segmentLength)
        TcpSegment.writeHeader(
            out = packet,
            segmentOffset = segmentAt,
            sourcePort = sourcePort,
            destinationPort = destinationPort,
            sequence = seq,
            acknowledgement = ack,
            flags = flags,
            window = window,
            options = options,
        )
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, packet, segmentAt + headerLength, payload.size)
        }
        Ipv4.writeHeader(
            out = packet,
            payloadOffset = segmentAt,
            payloadLength = segmentLength,
            protocol = Ipv4.PROTOCOL_TCP,
            source = phone,
            destination = destination,
            identification = 11,
        )
        TcpSegment.writeChecksum(packet, 0, segmentAt, segmentLength)
        return packet
    }

    fun deliver(packet: ByteArray) = stack.onPacket(packet, 0, packet.size)

    fun deliverText(
        text: String,
        seq: Int,
        flags: Int = TcpSegment.FLAG_ACK or TcpSegment.FLAG_PSH,
        window: Int = TcpSocket.RECEIVE_WINDOW,
    ) {
        val payload = text.toByteArray(Charsets.UTF_8)
        deliver(inbound(flags, seq = seq, ack = ourNextSeq, window = window, payload = payload))
    }

    class Segment(val packet: ByteArray, val header: TcpSegment.Header) {
        val flags: Int get() = header.flags
        val seq: Int get() = header.sequence
        val ack: Int get() = header.acknowledgement
        val payload: ByteArray
            get() = packet.copyOfRange(Ipv4.MIN_HEADER_LENGTH + header.dataOffset, packet.size)
        val payloadText: String get() = String(payload, Charsets.UTF_8)
        val mss: Int? get() = TcpSegment.findMss(packet, Ipv4.MIN_HEADER_LENGTH, header)
    }

    fun parse(packet: ByteArray): Segment = Segment(packet, TcpSegment.parse(packet, Ipv4.MIN_HEADER_LENGTH, packet.size - Ipv4.MIN_HEADER_LENGTH))

    fun lastSent(): Segment = parse(sent.last())

    /** 主动连接并走完握手，返回已建立的 socket。 */
    fun connectEstablished(): TcpSocket {
        val socket = checkNotNull(stack.connectTcp(phone, peerPort)) { "connectTcp 返回 null" }
        boundPort = socket.localPort
        val syn = lastSent()
        localIss = syn.seq
        deliver(inbound(TcpSegment.FLAG_SYN or TcpSegment.FLAG_ACK, seq = remoteIss, ack = localIss + 1))
        check(socket.isConnected) { "握手没完成，状态 ${socket.state}" }
        return socket
    }

    /** 监听 + 接受对端连入，走完握手。 */
    fun acceptEstablished(listenPort: Int = 32401): TcpSocket {
        boundPort = listenPort
        val listener = checkNotNull(stack.listenTcp(listenPort)) { "listenTcp 返回 null" }
        deliver(inbound(TcpSegment.FLAG_SYN, seq = remoteIss, ack = 0))
        val synAck = lastSent()
        localIss = synAck.seq
        deliver(inbound(TcpSegment.FLAG_ACK, seq = remoteIss + 1, ack = localIss + 1))
        val accepted = checkNotNull(listener.accept()) { "accept 返回 null" }
        check(accepted.isConnected) { "握手没完成，状态 ${accepted.state}" }
        return accepted
    }
}
