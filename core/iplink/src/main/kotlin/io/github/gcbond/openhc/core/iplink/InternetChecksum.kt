package io.github.gcbond.openhc.core.iplink

/**
 * 互联网校验和（RFC 1071）：按大端 16 位字做一补数累加再取反；奇数长度时末字节当高 8 位、低位补 0。
 * IPv4 头、TCP、UDP 都用它；TCP/UDP 还要把伪首部（源地址、目的地址、协议号、传输层长度）算进去。
 *
 * 无状态，线程安全。
 */
object InternetChecksum {

    /** 一补数累加，不取反。用 Long 累加，长数据也不会溢出；结果交给 [fold]。 */
    fun sum(data: ByteArray, offset: Int, length: Int, initial: Long = 0): Long {
        var sum = initial
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += data.u16be(i)
            i += 2
        }
        if (i < end) sum += data.u8(i) shl 8
        return sum
    }

    /** 把累加和折回 16 位。 */
    fun fold(sum: Long): Int {
        var s = sum
        while (s ushr 16 != 0L) s = (s and 0xFFFF) + (s ushr 16)
        return s.toInt()
    }

    /** 校验和本身（累加、折叠、取反）。 */
    fun compute(data: ByteArray, offset: Int, length: Int): Int = fold(sum(data, offset, length)).inv() and 0xFFFF

    /** 含校验和字段一起累加，结果为 0xFFFF 即正确。 */
    fun isValid(data: ByteArray, offset: Int, length: Int): Boolean = fold(sum(data, offset, length)) == 0xFFFF

    /**
     * TCP/UDP 校验和（含伪首部），地址直接从同一条 IP 包里取，免得每个包都拷一份地址。
     *
     * [ipOffset] 指向 IPv4 头，[segmentOffset] 指向传输层头，[segmentLength] 是**传输层长度**（不含 IP 头）。
     * [checksumFieldOffset] 是校验和字段相对段起点的位置（TCP 16、UDP 6）；计算时这一字段当 0。
     */
    fun transport(
        packet: ByteArray,
        ipOffset: Int,
        protocol: Int,
        segmentOffset: Int,
        segmentLength: Int,
        checksumFieldOffset: Int,
    ): Int {
        require(checksumFieldOffset >= 0 && checksumFieldOffset + 2 <= segmentLength) {
            "校验和字段越界: $checksumFieldOffset + 2 > $segmentLength"
        }
        // 伪首部：源地址 4 + 目的地址 4 + 协议 1（按 16 位字补 0）+ 传输层长度 2。
        var s = sum(packet, ipOffset + 12, 2 * Ipv4Address.LENGTH)
        s += protocol.toLong()
        s += segmentLength.toLong()
        s = sum(packet, segmentOffset, checksumFieldOffset, s)
        s = sum(packet, segmentOffset + checksumFieldOffset + 2, segmentLength - checksumFieldOffset - 2, s)
        return fold(s).inv() and 0xFFFF
    }
}
