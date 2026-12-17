package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException

/**
 * UDP 头（RFC 768，大端，8 字节）：源端口 2 | 目的端口 2 | 长度 2 | 校验和 2。
 * 长度字段含头，所以负载长度 = 长度 - 8。
 */
object UdpDatagram {
    const val HEADER_LENGTH = 8

    /** 校验和字段相对段起点的偏移。 */
    const val CHECKSUM_OFFSET = 6

    class Header(val sourcePort: Int, val destinationPort: Int, val length: Int) {
        val payloadLength: Int get() = length - HEADER_LENGTH
    }

    /**
     * 解析段头。段长不够、长度字段小于 8 或大于可用字节都抛 [MalformedMessageException]。
     * 不校验校验和——是否校验由调用方决定（IPv4 上 UDP 校验和 0 表示「没算」）。
     */
    fun parse(packet: ByteArray, segmentOffset: Int, segmentLength: Int): Header {
        if (segmentLength < HEADER_LENGTH) throw MalformedMessageException("UDP 段太短: $segmentLength 字节")
        val length = packet.u16be(segmentOffset + 4)
        if (length < HEADER_LENGTH || length > segmentLength) {
            throw MalformedMessageException("UDP 长度非法: $length（可用 $segmentLength）")
        }
        return Header(packet.u16be(segmentOffset), packet.u16be(segmentOffset + 2), length)
    }

    /** 算校验和（含伪首部，地址从 [ipOffset] 处的 IP 头取）。返回 0 表示「算出来是 0」，按 RFC 768 应该写 0xFFFF。 */
    fun checksum(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int): Int =
        InternetChecksum.transport(
            packet = packet,
            ipOffset = ipOffset,
            protocol = Ipv4.PROTOCOL_UDP,
            segmentOffset = segmentOffset,
            segmentLength = segmentLength,
            checksumFieldOffset = CHECKSUM_OFFSET,
        )

    /** 写 8 字节头。校验和先置 0，等负载写好后再调 [writeChecksum]。 */
    fun writeHeader(out: ByteArray, segmentOffset: Int, sourcePort: Int, destinationPort: Int, payloadLength: Int) {
        out.putU16be(segmentOffset, sourcePort)
        out.putU16be(segmentOffset + 2, destinationPort)
        out.putU16be(segmentOffset + 4, HEADER_LENGTH + payloadLength)
        out.putU16be(segmentOffset + CHECKSUM_OFFSET, 0)
    }

    /** 写入校验和。算出来是 0 时按 RFC 768 写 0xFFFF（0 在这个字段里表示「没算校验和」）。 */
    fun writeChecksum(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int) {
        packet.putU16be(segmentOffset + CHECKSUM_OFFSET, 0)
        val value = checksum(packet, ipOffset, segmentOffset, segmentLength)
        packet.putU16be(segmentOffset + CHECKSUM_OFFSET, if (value == 0) 0xFFFF else value)
    }
}
