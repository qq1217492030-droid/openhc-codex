package io.github.gcbond.openhc.core.iplink

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UdpAndTcpHeaderTest {

    private val car = Ipv4Address.parse("192.168.66.150")!!
    private val carPort = 40000
    private val phone = Ipv4Address.parse("192.168.66.100")!!
    private val phonePort = 32400

    private fun udpPacket(payload: ByteArray): ByteArray {
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val segmentLength = UdpDatagram.HEADER_LENGTH + payload.size
        val packet = ByteArray(segmentAt + segmentLength)
        UdpDatagram.writeHeader(packet, segmentAt, carPort, phonePort, payload.size)
        System.arraycopy(payload, 0, packet, segmentAt + UdpDatagram.HEADER_LENGTH, payload.size)
        Ipv4.writeHeader(packet, segmentAt, segmentLength, Ipv4.PROTOCOL_UDP, car, phone, 7)
        UdpDatagram.writeChecksum(packet, 0, segmentAt, segmentLength)
        return packet
    }

    @Test
    fun udpHeaderRoundTrip() {
        val packet = udpPacket("keepalive".toByteArray())
        val total = Ipv4.checkedTotalLength(packet, 0, packet.size)
        val header = UdpDatagram.parse(packet, 20, total - 20)

        assertEquals(carPort, header.sourcePort)
        assertEquals(phonePort, header.destinationPort)
        assertEquals(UdpDatagram.HEADER_LENGTH + 9, header.length)
        assertEquals(9, header.payloadLength)
        assertEquals("keepalive", String(packet, 28, 9, Charsets.UTF_8))

        // 校验和字段就是重算出来的值（传输层校验和把该字段当 0）。
        assertEquals(packet.u16be(26), UdpDatagram.checksum(packet, 0, 20, header.length))
    }

    @Test
    fun udpRejectsBrokenLength() {
        val packet = udpPacket("x".toByteArray())
        // 长度字段小于头长。
        packet.putU16be(24, 4)
        assertFailsWith<MalformedMessageException> { UdpDatagram.parse(packet, 20, packet.size - 20) }
        // 长度字段超过可用字节。
        packet.putU16be(24, 0xFFFF)
        assertFailsWith<MalformedMessageException> { UdpDatagram.parse(packet, 20, packet.size - 20) }
    }

    @Test
    fun tcpHeaderRoundTripWithMssOption() {
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val options = TcpSegment.mssOption(1400)
        val payload = byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte())
        val packet = ByteArray(segmentAt + TcpSegment.MIN_HEADER_LENGTH + options.size + payload.size)

        val dataOffset = TcpSegment.writeHeader(
            out = packet,
            segmentOffset = segmentAt,
            sourcePort = phonePort,
            destinationPort = carPort,
            sequence = 0x1234_5678,
            acknowledgement = 0,
            flags = TcpSegment.FLAG_SYN,
            window = 65535,
            options = options,
        )
        assertEquals(24, dataOffset)
        System.arraycopy(payload, 0, packet, segmentAt + dataOffset, payload.size)
        Ipv4.writeHeader(packet, segmentAt, dataOffset + payload.size, Ipv4.PROTOCOL_TCP, phone, car, 11)
        TcpSegment.writeChecksum(packet, 0, segmentAt, dataOffset + payload.size)

        val header = TcpSegment.parse(packet, segmentAt, dataOffset + payload.size)
        assertEquals(phonePort, header.sourcePort)
        assertEquals(carPort, header.destinationPort)
        assertEquals(0x1234_5678, header.sequence)
        assertEquals(0, header.acknowledgement)
        assertEquals(24, header.dataOffset)
        assertTrue(header.hasSyn)
        assertTrue(!header.hasAck)
        assertEquals(65535, header.window)
        assertEquals(1400, TcpSegment.findMss(packet, segmentAt, header))
        assertEquals(packet.u16be(segmentAt + 16), TcpSegment.checksum(packet, 0, segmentAt, dataOffset + payload.size))
    }

    @Test
    fun tcpWithoutOptionsHasNoMss() {
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val packet = ByteArray(segmentAt + TcpSegment.MIN_HEADER_LENGTH)
        TcpSegment.writeHeader(
            out = packet,
            segmentOffset = segmentAt,
            sourcePort = 1,
            destinationPort = 2,
            sequence = 0,
            acknowledgement = 0,
            flags = TcpSegment.FLAG_ACK,
            window = 1024,
        )
        val header = TcpSegment.parse(packet, segmentAt, TcpSegment.MIN_HEADER_LENGTH)
        assertEquals(TcpSegment.MIN_HEADER_LENGTH, header.dataOffset)
        assertNull(TcpSegment.findMss(packet, segmentAt, header))
    }

    @Test
    fun tcpRejectsBadDataOffset() {
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val packet = ByteArray(segmentAt + TcpSegment.MIN_HEADER_LENGTH)
        TcpSegment.writeHeader(packet, segmentAt, 1, 2, 0, 0, TcpSegment.FLAG_ACK, 1024)
        packet[segmentAt + 12] = (4 shl 4).toByte() // 数据偏移 16 字节，小于最小值 20
        assertFailsWith<MalformedMessageException> {
            TcpSegment.parse(packet, segmentAt, TcpSegment.MIN_HEADER_LENGTH)
        }
    }

    @Test
    fun seqComparisonWrapsAround() {
        // 0xFFFFFFFE 在 1 之前（回绕后 0xFFFFFFFE + 3 = 1）。
        assertTrue(TcpSegment.seqLess(0xFFFF_FFFE.toInt(), 1))
        assertTrue(!TcpSegment.seqLess(1, 0xFFFF_FFFE.toInt()))
        assertTrue(!TcpSegment.seqLess(5, 5))
    }
}
