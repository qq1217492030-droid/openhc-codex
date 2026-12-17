package io.github.gcbond.openhc.core.iplink

import java.util.ArrayDeque

/**
 * 用户态 TCP 连接（RFC 793 的一个最小实现，够跑 HiCar 的控制通道与视频流）。
 *
 * 由 [IpStack.connectTcp] 或 [IpStack.listenTcp] 创建，不要自己 new。
 *
 * ## 刻意的简化（都建立在一个前提上：链路是 USB NCM，可靠且有序）
 * - **不做乱序重组**：序号跳空的段直接丢，回一个重复 ACK，等对端重传。不做 SACK、不做窗口缩放、
 *   不做时间戳、不做拥塞控制（不设慢启动，发送窗口只受对端窗口限制）。
 * - **接收窗口固定**：[RECEIVE_WINDOW] 常量，收到即同步交给 [TcpHandler.onData]，本端不缓存，
 *   所以窗口永远够用；流控完全靠对端通告的窗口。
 * - **重传只有超时一种触发**：单个重传定时器盯着最老的未确认段，RTO 从 [INITIAL_RTO_MS] 指数退避到
 *   [MAX_RTO_MS]，超过 [MAX_RETRIES] 次就复位。
 * - **TIME_WAIT 取 [TIME_WAIT_MS]**，不是 RFC 的 2×MSL（那要 4 分钟，车机场景等不起）。
 *
 * 序号按 32 位无符号处理，用 [Int] 承载，比较一律用 [TcpSegment.seqLess]（回绕安全）。
 */
class TcpSocket internal constructor(
    private val stack: IpStack,
    /** 本地端口。监听时是监听端口，主动连接时是临时端口。 */
    val localPort: Int,
    remoteAddress: ByteArray,
    /** 对端端口。 */
    val remotePort: Int,
) {
    companion object {
        /** 本端通告的接收窗口（16 位字段，最大 65535）。 */
        const val RECEIVE_WINDOW = 64240

        /** 待发送 + 未确认数据的上限。超过这个量 [write] 就只收一部分。 */
        const val SEND_BUFFER_CAPACITY = 256 * 1024

        const val INITIAL_RTO_MS = 300L
        const val MAX_RTO_MS = 8_000L

        /** 一个段最多重传几次就放弃。 */
        const val MAX_RETRIES = 6

        const val TIME_WAIT_MS = 10_000L

        private val EMPTY = ByteArray(0)
    }

    internal enum class State {
        SYN_SENT,
        SYN_RECEIVED,
        ESTABLISHED,
        FIN_WAIT_1,
        FIN_WAIT_2,
        CLOSE_WAIT,
        CLOSING,
        LAST_ACK,
        TIME_WAIT,
        CLOSED,
    }

    /** 对端地址（4 字节副本，内部用，调用方不要改）。 */
    internal val remoteAddress: ByteArray = remoteAddress.copyOf()

    /** 对端地址的 32 位整数形式，做连接表的键。 */
    internal val addressKey: Int = this.remoteAddress.addressAt(0)

    internal var state: State = State.CLOSED
        private set

    /** 对端点分十进制，日志用。 */
    val remoteText: String get() = Ipv4Address.format(this.remoteAddress)

    /** 还活着（没进 CLOSED）。 */
    val isOpen: Boolean get() = state != State.CLOSED

    /** 握手已完成（包括正在关闭的连接）。 */
    val isConnected: Boolean
        get() = when (state) {
            State.ESTABLISHED, State.FIN_WAIT_1, State.FIN_WAIT_2,
            State.CLOSE_WAIT, State.CLOSING, State.LAST_ACK, State.TIME_WAIT,
            -> true
            else -> false
        }

    /** 还能收数据吗（对端还没发 FIN）。 */
    val canReceive: Boolean
        get() = when (state) {
            State.ESTABLISHED, State.FIN_WAIT_1, State.FIN_WAIT_2 -> true
            else -> false
        }

    // 发送侧
    private var iss = 0
    private var sndUna = 0
    private var sndNxt = 0
    private var peerWindow = 0
    private val pending = TcpSendBuffer(SEND_BUFFER_CAPACITY)
    private val inFlight = ArrayDeque<TcpSegmentRecord>()

    // 接收侧
    private var rcvNxt = 0

    private var rto = INITIAL_RTO_MS
    private var closeRequested = false
    private var finSent = false
    private var finSeq = 0
    private var eofNotified = false
    private var closedNotified = false
    private var timeWaitUntil = 0L
    private var probeAt = 0L
    private var probeRetries = 0

    /** 链路写失败后，下一次重试的时间点（0 表示没有待重试）。 */
    private var retryAt = 0L

    private val mss: Int get() = stack.maxSegmentSize

    /** 待发字节数（不含未确认）。 */
    val queuedBytes: Int get() = pending.size

    // ---------------------------------------------------------------- 对外操作

    /**
     * 写数据。收下的字节先排队，再按对端窗口尽量发出去。
     *
     * 返回**实际收下的字节数**：缓冲区满、连接没建立或本端已经 close 时为 0（不是 -1，也不是异常）。
     * 调用方拿到 0 时应该稍后重试，不要当断线处理。
     */
    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "负载范围非法: offset=$offset length=$length size=${data.size}"
        }
        if (length == 0) return 0
        if (!acceptsWrites) return 0
        val accepted = pending.offer(data, offset, length)
        if (accepted > 0) flush(stack.now())
        return accepted
    }

    /** 还能往里写（握手完成且本端没关，对端关了也能写——那是半关闭）。 */
    val acceptsWrites: Boolean
        get() = !closeRequested && when (state) {
            State.ESTABLISHED, State.CLOSE_WAIT -> true
            else -> false
        }

    /**
     * 正常关闭：先把排队的数据发完，再发 FIN，然后等对端挥手。
     * 关闭完成后 [TcpHandler.onClosed] 回调一次（[CloseReason.LOCAL_CLOSE]）。
     * 握手还没完成就调 close 会直接复位，不留在半开状态。
     */
    fun close() {
        if (state == State.CLOSED || closeRequested) return
        closeRequested = true
        val now = stack.now()
        when (state) {
            State.SYN_SENT, State.SYN_RECEIVED -> abort()
            State.ESTABLISHED -> {
                state = State.FIN_WAIT_1
                flush(now)
            }
            State.CLOSE_WAIT -> {
                state = State.LAST_ACK
                flush(now)
            }
            else -> Unit
        }
    }

    /** 立即复位（发 RST），不尝试正常挥手。 */
    fun abort() {
        if (state == State.CLOSED) return
        sendReset()
        complete(CloseReason.ABORTED)
    }

    // ---------------------------------------------------------------- 握手

    /** 主动打开：发 SYN。 */
    internal fun openActive(initialSequence: Int, now: Long) {
        iss = initialSequence
        sndUna = iss
        sndNxt = iss
        state = State.SYN_SENT
        emit(
            flags = TcpSegment.FLAG_SYN,
            seq = sndNxt,
            ack = 0,
            window = RECEIVE_WINDOW,
            payload = EMPTY,
            payloadLength = 0,
            now = now,
            options = TcpSegment.mssOption(mss),
        )
        sndNxt += 1
    }

    /** 被动打开：收到 SYN 后回 SYN-ACK。 */
    internal fun openPassive(peerSequence: Int, peerWindow: Int, now: Long, initialSequence: Int) {
        this.peerWindow = peerWindow
        rcvNxt = peerSequence + 1
        iss = initialSequence
        sndUna = iss
        sndNxt = iss
        state = State.SYN_RECEIVED
        emit(
            flags = TcpSegment.FLAG_SYN or TcpSegment.FLAG_ACK,
            seq = sndNxt,
            ack = rcvNxt,
            window = RECEIVE_WINDOW,
            payload = EMPTY,
            payloadLength = 0,
            now = now,
            options = TcpSegment.mssOption(mss),
        )
        sndNxt += 1
    }

    // ---------------------------------------------------------------- 收

    /**
     * 处理一个属于本连接的段。调用方（[IpStack]）已校验过 IPv4 头、端口和 TCP 校验和。
     *
     * [payloadLength] 是段里的数据长度（已扣掉 TCP 头）。
     */
    internal fun onSegment(
        packet: ByteArray,
        segmentAt: Int,
        segmentLength: Int,
        header: TcpSegment.Header,
        payloadLength: Int,
        now: Long,
    ) {
        if (state == State.CLOSED) return
        if (header.hasRst) {
            complete(CloseReason.RESET)
            return
        }

        if (state == State.SYN_SENT) {
            if (!header.hasSyn || !header.hasAck || header.acknowledgement != iss + 1) {
                // 不是我们要的 SYN-ACK。回 ACK 让对端知道现状，别自己乱转状态。
                sendAck(now)
                return
            }
            peerWindow = header.window
            rcvNxt = header.sequence + 1
            sndUna = header.acknowledgement
            dropAcked()
            rto = INITIAL_RTO_MS
            state = State.ESTABLISHED
            sendAck(now)
            stack.notifyConnected(this)
            flush(now)
            return
        }

        if (state == State.SYN_RECEIVED) {
            if (header.hasSyn) {
                // 对端没收到我们的 SYN-ACK，把 SYN 又发了一遍：原样再回一次（不动状态）。
                emit(
                    flags = TcpSegment.FLAG_SYN or TcpSegment.FLAG_ACK,
                    seq = iss,
                    ack = rcvNxt,
                    window = RECEIVE_WINDOW,
                    payload = EMPTY,
                    payloadLength = 0,
                    now = now,
                    options = TcpSegment.mssOption(mss),
                    record = false,
                )
                return
            }
            if (!header.hasAck || header.acknowledgement != iss + 1) {
                sendAck(now)
                return
            }
            peerWindow = header.window
            sndUna = header.acknowledgement
            dropAcked()
            rto = INITIAL_RTO_MS
            state = State.ESTABLISHED
            stack.notifyConnected(this)
        } else if (header.hasAck) {
            processAck(header, now)
        }

        if (payloadLength > 0) processData(packet, segmentAt, header, payloadLength, now)
        if (header.hasFin) processFin(header, payloadLength, now)
        flush(now)
    }

    private fun processAck(header: TcpSegment.Header, now: Long) {
        val ack = header.acknowledgement
        if (TcpSegment.seqLess(ack, sndUna) || TcpSegment.seqLess(sndNxt, ack)) {
            // 确认了已经确认过的、或者还没发过的：回 ACK 纠正，不改状态。
            sendAck(now)
            return
        }
        peerWindow = header.window
        if (peerWindow > 0) {
            probeAt = 0
            probeRetries = 0
        }
        if (ack != sndUna) {
            sndUna = ack
            dropAcked()
            rto = INITIAL_RTO_MS
        }
        if (finSent && !TcpSegment.seqLess(sndUna, finSeq + 1)) {
            when (state) {
                State.FIN_WAIT_1 -> state = State.FIN_WAIT_2
                State.CLOSING -> enterTimeWait(now)
                State.LAST_ACK -> complete(CloseReason.LOCAL_CLOSE)
                else -> Unit
            }
        }
    }

    private fun processData(
        packet: ByteArray,
        segmentAt: Int,
        header: TcpSegment.Header,
        payloadLength: Int,
        now: Long,
    ) {
        when {
            header.sequence == rcvNxt -> {
                rcvNxt += payloadLength
                stack.deliverTcpData(this, packet, segmentAt + header.payloadOffset, payloadLength)
                sendAck(now)
            }
            TcpSegment.seqLess(header.sequence, rcvNxt) -> {
                // 重复段：数据已经交过了，只补 ACK。
                sendAck(now)
            }
            else -> {
                // 中间缺了东西。本栈不做乱序重组，丢掉并回重复 ACK，等对端重传。
                stack.noteTcpOutOfOrder()
                sendAck(now)
            }
        }
    }

    private fun processFin(header: TcpSegment.Header, payloadLength: Int, now: Long) {
        // FIN 消耗的序号排在段内数据之后：seq + 数据长度 才是 FIN 的位置。
        val finSequence = header.sequence + payloadLength
        if (finSequence != rcvNxt) {
            // FIN 前面还有数据没到（或这是重复 FIN）：先 ACK 现状。
            sendAck(now)
            return
        }
        rcvNxt += 1
        sendAck(now)
        if (!eofNotified) {
            eofNotified = true
            stack.notifyEof(this)
        }
        when (state) {
            State.ESTABLISHED -> state = State.CLOSE_WAIT
            State.FIN_WAIT_1 -> state = State.CLOSING
            State.FIN_WAIT_2 -> enterTimeWait(now)
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- 发

    /**
     * 把排队的数据按对端窗口发出去；该发 FIN 的时候发 FIN。
     * 对端窗口为 0 时设置零窗口探测时间点。
     */
    internal fun flush(now: Long) {
        if (state == State.CLOSED) return
        when (state) {
            State.SYN_SENT, State.SYN_RECEIVED,
            State.FIN_WAIT_2, State.CLOSING, State.TIME_WAIT,
            -> return   // FIN 已经发过：只等对端确认 / 等超时，不再发数据
            else -> Unit
        }

        var window = peerWindow - (sndNxt - sndUna)
        if (window < 0) window = 0
        while (pending.size > 0 && window > 0) {
            val chunk = minOf(pending.size, mss, window)
            val payload = ByteArray(chunk)
            pending.take(payload, chunk)
            val sent = emit(
                flags = TcpSegment.FLAG_ACK or TcpSegment.FLAG_PSH,
                seq = sndNxt,
                ack = rcvNxt,
                window = RECEIVE_WINDOW,
                payload = payload,
                payloadLength = chunk,
                now = now,
                options = null,
            )
            if (!sent) {
                // 链路写失败：数据已经出队了，放回去，记一个重试点等 tick 再来。
                pending.pushFront(payload, chunk)
                retryAt = now + rto
                break
            }
            sndNxt += chunk
            window -= chunk
        }

        if (closeRequested && !finSent && pending.isEmpty && (state == State.FIN_WAIT_1 || state == State.LAST_ACK)) {
            finSeq = sndNxt
            val sent = emit(
                flags = TcpSegment.FLAG_FIN or TcpSegment.FLAG_ACK,
                seq = finSeq,
                ack = rcvNxt,
                window = RECEIVE_WINDOW,
                payload = EMPTY,
                payloadLength = 0,
                now = now,
                options = null,
            )
            if (sent) {
                sndNxt += 1
                finSent = true
            }
        }

        if (pending.size > 0 && window == 0 && probeAt == 0L) probeAt = now + rto
    }

    /**
     * 组包并交给链路。成功时（[record] 为真）记进未确认队列供超时重传。
     * 返回 false 表示链路没写出去。
     */
    private fun emit(
        flags: Int,
        seq: Int,
        ack: Int,
        window: Int,
        payload: ByteArray,
        payloadLength: Int,
        now: Long,
        options: ByteArray?,
        record: Boolean = true,
    ): Boolean {
        val optionsLength = options?.size ?: 0
        val headerLength = TcpSegment.MIN_HEADER_LENGTH + (optionsLength + 3) / 4 * 4
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val segmentLength = headerLength + payloadLength
        val packet = ByteArray(segmentAt + segmentLength)

        val written = TcpSegment.writeHeader(
            out = packet,
            segmentOffset = segmentAt,
            sourcePort = localPort,
            destinationPort = remotePort,
            sequence = seq,
            acknowledgement = ack,
            flags = flags,
            window = window,
            options = options,
        )
        check(written == headerLength) { "TCP 头长度算错: $written != $headerLength" }
        if (payloadLength > 0) {
            System.arraycopy(payload, 0, packet, segmentAt + headerLength, payloadLength)
        }
        Ipv4.writeHeader(
            out = packet,
            payloadOffset = segmentAt,
            payloadLength = segmentLength,
            protocol = Ipv4.PROTOCOL_TCP,
            source = stack.localAddressBytes,
            destination = remoteAddress,
            identification = stack.nextIdentification(),
        )
        TcpSegment.writeChecksum(packet, 0, segmentAt, segmentLength)

        if (!stack.transmitTcp(packet, payloadLength)) return false
        if (record) {
            inFlight.addLast(
                TcpSegmentRecord(
                    seq = seq,
                    flags = flags,
                    payload = if (payloadLength == 0) EMPTY else payload.copyOf(payloadLength),
                    payloadLength = payloadLength,
                    sentAt = now,
                ),
            )
        }
        return true
    }

    private fun sendAck(now: Long) {
        emit(
            flags = TcpSegment.FLAG_ACK,
            seq = sndNxt,
            ack = rcvNxt,
            window = RECEIVE_WINDOW,
            payload = EMPTY,
            payloadLength = 0,
            now = now,
            options = null,
            record = false,
        )
    }

    private fun sendReset() {
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val packet = ByteArray(segmentAt + TcpSegment.MIN_HEADER_LENGTH)
        TcpSegment.writeHeader(
            out = packet,
            segmentOffset = segmentAt,
            sourcePort = localPort,
            destinationPort = remotePort,
            sequence = sndNxt,
            acknowledgement = rcvNxt,
            flags = TcpSegment.FLAG_RST or TcpSegment.FLAG_ACK,
            window = 0,
            options = null,
        )
        Ipv4.writeHeader(
            out = packet,
            payloadOffset = segmentAt,
            payloadLength = TcpSegment.MIN_HEADER_LENGTH,
            protocol = Ipv4.PROTOCOL_TCP,
            source = stack.localAddressBytes,
            destination = remoteAddress,
            identification = stack.nextIdentification(),
        )
        TcpSegment.writeChecksum(packet, 0, segmentAt, TcpSegment.MIN_HEADER_LENGTH)
        stack.transmitTcp(packet, 0)
    }

    /** 把已被确认的段从重传队列里摘掉（累计确认）。 */
    private fun dropAcked() {
        while (true) {
            val head = inFlight.peekFirst() ?: return
            if (TcpSegment.seqLess(sndUna, head.sequenceEnd)) return
            inFlight.pollFirst()
        }
    }

    // ---------------------------------------------------------------- 定时

    /** 由 [IpStack.tick] 驱动：重传、零窗口探测、TIME_WAIT 到期。 */
    internal fun onTick(now: Long) {
        when (state) {
            State.CLOSED -> return
            State.TIME_WAIT -> {
                if (now >= timeWaitUntil) complete(CloseReason.LOCAL_CLOSE)
                return
            }
            else -> Unit
        }

        val head = inFlight.peekFirst()
        if (head != null) {
            if (now - head.sentAt < rto) return
            head.retries += 1
            if (head.retries > MAX_RETRIES) {
                sendReset()
                complete(CloseReason.TIMEOUT)
                return
            }
            val resent = emit(
                flags = head.flags,
                seq = head.seq,
                ack = rcvNxt,
                window = RECEIVE_WINDOW,
                payload = head.payload,
                payloadLength = head.payloadLength,
                now = now,
                options = if (head.flags and TcpSegment.FLAG_SYN != 0) TcpSegment.mssOption(mss) else null,
                record = false,
            )
            if (resent) {
                head.sentAt = now
                stack.noteTcpRetransmit()
            }
            rto = minOf(rto * 2, MAX_RTO_MS)
            return
        }

        if (pending.size > 0 && retryAt > 0 && now >= retryAt) {
            retryAt = 0
            flush(now)
        }

        if (pending.size > 0 && probeAt > 0 && now >= probeAt) {
            probeRetries += 1
            if (probeRetries > MAX_RETRIES) {
                sendReset()
                complete(CloseReason.TIMEOUT)
                return
            }
            // 零窗口探测：发一个空 ACK，对端会带回它的当前窗口。
            sendAck(now)
            probeAt = now + rto
            rto = minOf(rto * 2, MAX_RTO_MS)
        }
    }

    /** IP 栈关闭：不再发包，只通知一次。 */
    internal fun onStackClosed() {
        complete(CloseReason.STACK_CLOSED)
    }

    // ---------------------------------------------------------------- 内部

    private fun enterTimeWait(now: Long) {
        state = State.TIME_WAIT
        timeWaitUntil = now + TIME_WAIT_MS
    }

    private fun complete(reason: CloseReason) {
        if (state == State.CLOSED && closedNotified) return
        state = State.CLOSED
        pending.clear()
        inFlight.clear()
        stack.detachTcp(this)
        if (!closedNotified) {
            closedNotified = true
            stack.notifyClosed(this, reason)
        }
    }

    override fun toString(): String = "TcpSocket($localPort → $remoteText:$remotePort, $state)"
}
