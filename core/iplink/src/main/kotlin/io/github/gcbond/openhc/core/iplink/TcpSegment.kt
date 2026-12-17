package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException

/**
 * TCP 段头（RFC 793，大端，最小 20 字节）
 * ```
 * 源端口 2 | 目的端口 2 | 序号 4 | 确认号 4 | 数据偏移 4 位(×4 字节) | 保留 3 位 | 标志 9 位
 * 窗口 2 | 校验和 2 | 紧急指针 2 | 选项 …
 * ```
 * 序号与确认号按 32 位无符号数处理，Java 里用 Int 承载（回绕靠减法比较，见 [seqLess]）。
 * 本栈只用到 MSS 选项，其余选项接收时跳过。
 */
object TcpSegment {
    const val MIN_HEADER_LENGTH = 20
    const val MAX_HEADER_LENGTH = 60

    const val FLAG_FIN = 0x01
    const val FLAG_SYN = 0x02
    const val FLAG_RST = 0x04
    const val FLAG_PSH = 0x08
    const val FLAG_ACK = 0x10

    /** 校验和字段相对段起点的偏移。 */
    const val CHECKSUM_OFFSET = 16

    const val OPTION_END = 0
    const val OPTION_NOP = 1
    const val OPTION_MSS = 2

    class Header(
        val sourcePort: Int,
        val destinationPort: Int,
        /** 32 位无符号序号，用 Int 承载。 */
        val sequence: Int,
        /** 32 位无符号确认号，用 Int 承载。 */
        val acknowledgement: Int,
        /** 段头长度，含选项，20～60。 */
        val dataOffset: Int,
        val flags: Int,
        val window: Int,
    ) {
        val hasSyn: Boolean get() = flags and FLAG_SYN != 0
        val hasAck: Boolean get() = flags and FLAG_ACK != 0
        val hasFin: Boolean get() = flags and FLAG_FIN != 0
        val hasRst: Boolean get() = flags and FLAG_RST != 0
        val hasPsh: Boolean get() = flags and FLAG_PSH != 0

        /** 负载相对段起点的偏移。 */
        val payloadOffset: Int get() = dataOffset
    }

    /** 序号比较：`a` 在 `b` 之前（按 32 位回绕比较，差值小于 2^31 视为「在前」）。 */
    fun seqLess(a: Int, b: Int): Boolean = a - b < 0

    /**
     * 解析段头。段长不够、数据偏移不在 20～60 或超过段长都抛 [MalformedMessageException]。
     * 不校验校验和。
     */
    fun parse(packet: ByteArray, segmentOffset: Int, segmentLength: Int): Header {
        if (segmentLength < MIN_HEADER_LENGTH) throw MalformedMessageException("TCP 段太短: $segmentLength 字节")
        val dataOffset = (packet.u8(segmentOffset + 12) ushr 4) * 4
        if (dataOffset < MIN_HEADER_LENGTH || dataOffset > MAX_HEADER_LENGTH) {
            throw MalformedMessageException("TCP 数据偏移非法: $dataOffset")
        }
        if (dataOffset > segmentLength) {
            throw MalformedMessageException("TCP 段头超过段长: $dataOffset > $segmentLength")
        }
        return Header(
            sourcePort = packet.u16be(segmentOffset),
            destinationPort = packet.u16be(segmentOffset + 2),
            sequence = packet.u32be(segmentOffset + 4).toInt(),
            acknowledgement = packet.u32be(segmentOffset + 8).toInt(),
            dataOffset = dataOffset,
            flags = packet.u8(segmentOffset + 13),
            window = packet.u16be(segmentOffset + 14),
        )
    }

    /** 在 [options] 里找 MSS 选项的值；没有返回 null。选项格式不对时直接放弃（不抛异常：对端选项不合法不该断连接）。 */
    fun findMss(packet: ByteArray, segmentOffset: Int, header: Header): Int? {
        var i = segmentOffset + MIN_HEADER_LENGTH
        val end = segmentOffset + header.dataOffset
        while (i < end) {
            val kind = packet.u8(i)
            if (kind == OPTION_END) return null
            if (kind == OPTION_NOP) {
                i++
                continue
            }
            if (i + 1 >= end) return null
            val length = packet.u8(i + 1)
            if (length < 2 || i + length > end) return null
            if (kind == OPTION_MSS && length == 4) return packet.u16be(i + 2)
            i += length
        }
        return null
    }

    /**
     * 写段头，返回段头长度（含选项，4 字节对齐）。[options] 原样拷入，不足 4 字节的部分补 `END`。
     * 校验和先置 0，负载写好后再调 [writeChecksum]。
     */
    fun writeHeader(
        out: ByteArray,
        segmentOffset: Int,
        sourcePort: Int,
        destinationPort: Int,
        sequence: Int,
        acknowledgement: Int,
        flags: Int,
        window: Int,
        options: ByteArray? = null,
    ): Int {
        val optionsLength = options?.size ?: 0
        val padded = if (optionsLength == 0) 0 else (optionsLength + 3) / 4 * 4
        val dataOffset = MIN_HEADER_LENGTH + padded
        require(dataOffset <= MAX_HEADER_LENGTH) { "TCP 选项太长: $optionsLength" }
        require(segmentOffset + dataOffset <= out.size) { "缓冲区不够放 TCP 头" }

        out.putU16be(segmentOffset, sourcePort)
        out.putU16be(segmentOffset + 2, destinationPort)
        out.putU32be(segmentOffset + 4, sequence.toLong() and 0xFFFF_FFFFL)
        out.putU32be(segmentOffset + 8, acknowledgement.toLong() and 0xFFFF_FFFFL)
        out[segmentOffset + 12] = ((dataOffset / 4) shl 4).toByte()
        out[segmentOffset + 13] = flags.toByte()
        out.putU16be(segmentOffset + 14, window and 0xFFFF)
        out.putU16be(segmentOffset + 16, 0)
        out.putU16be(segmentOffset + 18, 0)
        if (padded > 0) {
            java.util.Arrays.fill(out, segmentOffset + MIN_HEADER_LENGTH, segmentOffset + dataOffset, 0.toByte())
            if (optionsLength > 0) System.arraycopy(options!!, 0, out, segmentOffset + MIN_HEADER_LENGTH, optionsLength)
        }
        return dataOffset
    }

    /** 把 [mss] 编成 MSS 选项（4 字节）。 */
    fun mssOption(mss: Int): ByteArray = byteArrayOf(OPTION_MSS.toByte(), 4, (mss ushr 8).toByte(), mss.toByte())

    fun checksum(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int): Int =
        InternetChecksum.transport(
            packet = packet,
            ipOffset = ipOffset,
            protocol = Ipv4.PROTOCOL_TCP,
            segmentOffset = segmentOffset,
            segmentLength = segmentLength,
            checksumFieldOffset = CHECKSUM_OFFSET,
        )

    fun writeChecksum(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int) {
        packet.putU16be(segmentOffset + CHECKSUM_OFFSET, 0)
        packet.putU16be(segmentOffset + CHECKSUM_OFFSET, checksum(packet, ipOffset, segmentOffset, segmentLength))
    }
}
