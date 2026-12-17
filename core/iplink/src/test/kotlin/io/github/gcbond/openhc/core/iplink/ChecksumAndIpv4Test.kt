package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.hexToBytes
import io.github.gcbond.openhc.core.common.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChecksumAndIpv4Test {

    /** RFC 1071 第 3 节的数值例子：0001 f203 f4f5 f6f7 的一补数和是 ddf2。 */
    @Test
    fun rfc1071Example() {
        val data = "0001f203f4f5f6f7".hexToBytes()
        assertEquals(0xDDF2, InternetChecksum.fold(InternetChecksum.sum(data, 0, data.size)))
        assertEquals(0x220D, InternetChecksum.compute(data, 0, data.size))
    }

    /** 奇数长度时末字节当高 8 位、低位补 0。 */
    @Test
    fun oddLengthPadsLowByteWithZero() {
        val odd = byteArrayOf(0x12, 0x34, 0x56)
        assertEquals(0x1234 + 0x5600, InternetChecksum.fold(InternetChecksum.sum(odd, 0, odd.size)))
    }

    /**
     * 拿常见的 IPv4 头做外部对照：192.168.0.1 → 192.168.0.199、总长 0x73、不分片、TTL 64、UDP。
     * 文献里的写法 `4500 0073 0000 4000 4011 0000 c0a8 0001 c0a8 00c7` 是**填校验和之前**的样子
     * （校验和字段占位 0），写完校验和之后该字段是 b861，也就是实际发出的字节。
     */
    @Test
    fun ipv4HeaderMatchesKnownVector() {
        val source = Ipv4Address.parse("192.168.0.1")!!
        val destination = Ipv4Address.parse("192.168.0.199")!!
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + 95)

        val total = Ipv4.writeHeader(packet, Ipv4.MIN_HEADER_LENGTH, 95, Ipv4.PROTOCOL_UDP, source, destination, 0)

        assertEquals(115, total)
        assertEquals("45000073000040004011b861c0a80001c0a800c7", packet.copyOf(Ipv4.MIN_HEADER_LENGTH).toHex())
        assertEquals(0xB861, packet.u16be(10))
        assertTrue(InternetChecksum.isValid(packet, 0, Ipv4.MIN_HEADER_LENGTH))

        // 解析回来字段一致。
        assertEquals(4, Ipv4.version(packet, 0))
        assertEquals(Ipv4.MIN_HEADER_LENGTH, Ipv4.headerLength(packet, 0))
        assertEquals(115, Ipv4.totalLength(packet, 0))
        assertEquals(Ipv4.PROTOCOL_UDP, Ipv4.protocol(packet, 0))
        assertEquals(Ipv4.DEFAULT_TTL, Ipv4.ttl(packet, 0))
        assertEquals("192.168.0.1", Ipv4Address.format(packet, Ipv4.sourceAt(0)))
        assertEquals("192.168.0.199", Ipv4Address.format(packet, Ipv4.destinationAt(0)))
    }

    @Test
    fun rejectsBrokenHeaders() {
        val source = Ipv4Address.parse("10.0.0.1")!!
        val destination = Ipv4Address.parse("10.0.0.2")!!
        val good = ByteArray(28)
        Ipv4.writeHeader(good, Ipv4.MIN_HEADER_LENGTH, 8, Ipv4.PROTOCOL_UDP, source, destination, 1)

        // 版本不对。
        val badVersion = good.copyOf().also { it[0] = 0x65 }
        assertFailsWith<MalformedMessageException> { Ipv4.checkedTotalLength(badVersion, 0, badVersion.size) }

        // 可用字节少于头里的总长（被截断）。
        assertFailsWith<MalformedMessageException> { Ipv4.checkedTotalLength(good, 0, 20) }

        // 头校验和不对。
        val badChecksum = good.copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertFailsWith<MalformedMessageException> { Ipv4.checkedTotalLength(badChecksum, 0, badChecksum.size) }
        // 明确要求不校验时可以通过——链路上偶尔会有只做过部分校验的实现。
        assertEquals(good.size, Ipv4.checkedTotalLength(badChecksum, 0, badChecksum.size, verifyChecksum = false))
    }

    @Test
    fun addressParseAndFormat() {
        assertEquals("192.168.66.150", Ipv4Address.format(Ipv4Address.parse("192.168.66.150")!!))
        assertEquals("0.0.0.0", Ipv4Address.format(Ipv4Address.parse("0.0.0.0")!!))
        assertNull(Ipv4Address.parse("192.168.066.150"), "前导 0 不是规范写法")
        assertNull(Ipv4Address.parse("1.2.3"))
        assertNull(Ipv4Address.parse("1.2.3.4.5"))
        assertNull(Ipv4Address.parse("256.1.1.1"))
        assertNull(Ipv4Address.parse("1.2.3.-1"))
        assertNull(Ipv4Address.parse("１.1.1.1"), "全角数字不是 ASCII")
        assertNull(Ipv4Address.parse(""))

        assertTrue(Ipv4Address.same(Ipv4Address.parse("10.0.0.1")!!, 0, Ipv4Address.parse("10.0.0.1")!!))
        assertTrue(!Ipv4Address.same(Ipv4Address.parse("10.0.0.1")!!, 0, Ipv4Address.parse("10.0.0.2")!!))
    }
}
