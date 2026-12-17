package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException

/**
 * IPv4 头（RFC 791，大端）的最小处理：解析时只做合法性检查与取字段，组包时写 20 字节标准头（不带选项）。
 * ```
 * 版本 4 位 | 头长 4 位(×4 字节) | 服务类型 1 | 总长 2 | 标识 2 | 标志与片偏移 2
 * 生存时间 1 | 协议 1 | 头校验和 2 | 源地址 4 | 目的地址 4 | 选项 …
 * ```
 * 本栈不转发、不分片：组包一律置「不分片」，负载超过 MTU 时由上层拒绝发送。
 */
object Ipv4 {
    const val MIN_HEADER_LENGTH = 20

    const val PROTOCOL_ICMP = 1
    const val PROTOCOL_TCP = 6
    const val PROTOCOL_UDP = 17

    const val DEFAULT_TTL = 64

    /** 「不分片」标志（标志与片偏移字段的最高位）。 */
    const val FLAG_DONT_FRAGMENT = 0x4000

    fun version(packet: ByteArray, offset: Int): Int = packet.u8(offset) ushr 4

    fun headerLength(packet: ByteArray, offset: Int): Int = (packet.u8(offset) and 0x0F) * 4

    fun totalLength(packet: ByteArray, offset: Int): Int = packet.u16be(offset + 2)

    fun identification(packet: ByteArray, offset: Int): Int = packet.u16be(offset + 4)

    /** 标志与片偏移字段。 */
    fun flagsAndFragmentOffset(packet: ByteArray, offset: Int): Int = packet.u16be(offset + 6)

    fun ttl(packet: ByteArray, offset: Int): Int = packet.u8(offset + 8)

    fun protocol(packet: ByteArray, offset: Int): Int = packet.u8(offset + 9)

    fun sourceAt(offset: Int): Int = offset + 12

    fun destinationAt(offset: Int): Int = offset + 16

    /** 传输层起点（头长之后）。调用方应先用 [checkedTotalLength] 校验。 */
    fun payloadOffset(packet: ByteArray, offset: Int): Int = offset + headerLength(packet, offset)

    /** 传输层长度。 */
    fun payloadLength(packet: ByteArray, offset: Int): Int = totalLength(packet, offset) - headerLength(packet, offset)

    /**
     * 检查 `packet[offset, offset + available)` 开头是一个完整的 IPv4 包，返回它的总长。
     * 包长以头里的总长为准，[available] 只是上限（链路层可能带补齐字节）。
     * 版本、头长、总长、头校验和任何一项不对都抛 [MalformedMessageException]。
     */
    fun checkedTotalLength(packet: ByteArray, offset: Int, available: Int, verifyChecksum: Boolean = true): Int {
        if (available < MIN_HEADER_LENGTH) throw MalformedMessageException("IPv4 包太短: $available 字节")
        val ipVersion = version(packet, offset)
        if (ipVersion != 4) throw MalformedMessageException("不是 IPv4: 版本 $ipVersion")
        val headerLength = headerLength(packet, offset)
        if (headerLength < MIN_HEADER_LENGTH) throw MalformedMessageException("IPv4 头长非法: $headerLength")
        if (headerLength > available) throw MalformedMessageException("IPv4 头长超过可用字节: $headerLength > $available")
        val total = totalLength(packet, offset)
        if (total < headerLength || total > available) {
            throw MalformedMessageException("IPv4 总长非法: $total（头长 $headerLength，可用 $available）")
        }
        if (verifyChecksum && !InternetChecksum.isValid(packet, offset, headerLength)) {
            throw MalformedMessageException("IPv4 头校验和不对")
        }
        return total
    }

    /** 重算并写入头校验和。 */
    fun writeHeaderChecksum(packet: ByteArray, offset: Int) {
        val headerLength = headerLength(packet, offset)
        packet.putU16be(offset + 10, 0)
        packet.putU16be(offset + 10, InternetChecksum.compute(packet, offset, headerLength))
    }

    /**
     * 写一个 20 字节的 IPv4 头，位置在 [payloadOffset] 之前；负载要由调用方**先**写到 `out[payloadOffset, …)`。
     * [payloadOffset] 必须 ≥ [MIN_HEADER_LENGTH]（头长固定 20 字节，不带选项）。
     * 返回整个 IP 包的总长。
     */
    fun writeHeader(
        out: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
        protocol: Int,
        source: ByteArray,
        destination: ByteArray,
        identification: Int,
        ttl: Int = DEFAULT_TTL,
    ): Int {
        require(payloadOffset >= MIN_HEADER_LENGTH) { "负载偏移太小: $payloadOffset" }
        require(payloadLength >= 0) { "负载长度不能为负: $payloadLength" }
        require(source.size >= Ipv4Address.LENGTH) { "源地址不足 4 字节" }
        require(destination.size >= Ipv4Address.LENGTH) { "目的地址不足 4 字节" }
        val headerAt = payloadOffset - MIN_HEADER_LENGTH
        val total = MIN_HEADER_LENGTH + payloadLength
        require(headerAt + total <= out.size) { "缓冲区不够: 需要 ${headerAt + total} 字节，只有 ${out.size}" }

        out[headerAt] = 0x45                        // 版本 4、头长 5 个 32 位字
        out[headerAt + 1] = 0                       // 服务类型
        out.putU16be(headerAt + 2, total)
        out.putU16be(headerAt + 4, identification and 0xFFFF)
        out.putU16be(headerAt + 6, FLAG_DONT_FRAGMENT)
        out[headerAt + 8] = ttl.toByte()
        out[headerAt + 9] = protocol.toByte()
        out.putU16be(headerAt + 10, 0)
        System.arraycopy(source, 0, out, headerAt + 12, Ipv4Address.LENGTH)
        System.arraycopy(destination, 0, out, headerAt + 16, Ipv4Address.LENGTH)
        writeHeaderChecksum(out, headerAt)
        return headerAt + total
    }
}
