package io.github.gcbond.openhc.core.iplink

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IpStackUdpTest {

    private val car = Ipv4Address.parse("192.168.66.150")!!
    private val carText = "192.168.66.150"
    private val phone = Ipv4Address.parse("192.168.66.100")!!
    private val phonePort = 32400

    private val sent = ArrayList<ByteArray>()
    private val received = ArrayList<Pair<Int, String>>()

    private lateinit var stack: IpStack

    @BeforeTest
    fun setUp() {
        sent.clear()
        received.clear()
        stack = IpStack(
            localAddress = car,
            mtu = 1400,
            sink = { packet, length ->
                sent.add(packet.copyOf(length))
                true
            },
            listener = { socket, data, offset, length ->
                received.add(socket.localPort to String(data, offset, length, Charsets.UTF_8))
            },
        )
    }

    /** 造一个「手机 → 车机」的 UDP 包。 */
    private fun inbound(
        payload: String,
        sourcePort: Int,
        destinationPort: Int,
        destination: ByteArray = car,
    ): ByteArray {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val segmentLength = UdpDatagram.HEADER_LENGTH + bytes.size
        val packet = ByteArray(segmentAt + segmentLength)
        UdpDatagram.writeHeader(packet, segmentAt, sourcePort, destinationPort, bytes.size)
        System.arraycopy(bytes, 0, packet, segmentAt + UdpDatagram.HEADER_LENGTH, bytes.size)
        Ipv4.writeHeader(packet, segmentAt, segmentLength, Ipv4.PROTOCOL_UDP, phone, destination, 9)
        UdpDatagram.writeChecksum(packet, 0, segmentAt, segmentLength)
        return packet
    }

    @Test
    fun receiveOnlyUdpBindsAndReleasesPort() {
        val socket = assertNotNull(stack.bindUdp(31000))
        assertNull(stack.bindUdp(31000))
        assertFalse(socket.send(byteArrayOf(1)))
        val packet = inbound("audio", phonePort, socket.localPort)
        stack.onPacket(packet, 0, packet.size)
        assertEquals(listOf(31000 to "audio"), received)
        socket.close()
        assertNotNull(stack.bindUdp(31000))
        assertTrue(assertNotNull(stack.bindUdp(0)).localPort in 49152..65535)
    }

    @Test
    fun opensEphemeralPortInRange() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))
        assertTrue(socket.localPort in 49152..65535, "临时端口 ${socket.localPort} 不在范围内")
        assertEquals("192.168.66.100", socket.remoteText)
        assertTrue(socket.isOpen)

        // 再开一个不冲突。
        val second = assertNotNull(stack.openUdp(phone, phonePort))
        assertTrue(second.localPort != socket.localPort)
    }

    @Test
    fun sendsDatagramAddressedToPeer() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))

        assertTrue(socket.send("ping".toByteArray(Charsets.UTF_8)))
        assertEquals(1, sent.size)

        val packet = sent[0]
        assertEquals(packet.size, Ipv4.checkedTotalLength(packet, 0, packet.size))
        assertEquals(carText, Ipv4Address.format(packet, Ipv4.sourceAt(0)))
        assertEquals("192.168.66.100", Ipv4Address.format(packet, Ipv4.destinationAt(0)))

        val header = UdpDatagram.parse(packet, 20, packet.size - 20)
        assertEquals(socket.localPort, header.sourcePort)
        assertEquals(phonePort, header.destinationPort)
        assertEquals("ping", String(packet, 28, 4, Charsets.UTF_8))
        // 校验和能自校验通过。
        assertEquals(packet.u16be(26), UdpDatagram.checksum(packet, 0, 20, header.length))

        assertEquals(1L, stack.stats.udpSent)
        assertEquals(0L, stack.stats.udpDropped)
    }

    @Test
    fun deliversDatagramToOpenedSocket() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))

        val packet = inbound("ka", phonePort, socket.localPort)
        stack.onPacket(packet, 0, packet.size)

        assertEquals(1, received.size)
        assertEquals(socket.localPort, received[0].first)
        assertEquals("ka", received[0].second)
        assertEquals(1L, stack.stats.udpReceived)
    }

    @Test
    fun dropsPacketForAnotherAddress() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))
        val otherCar = Ipv4Address.parse("192.168.66.151")!!

        val packet = inbound("ka", phonePort, socket.localPort, destination = otherCar)
        stack.onPacket(packet, 0, packet.size)

        assertEquals(0, received.size)
        assertEquals(1L, stack.stats.foreignAddress)
    }

    @Test
    fun dropsPacketFromAnotherPeer() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))

        // 同一端口，但源端口不是建 socket 时约定的那个。
        val packet = inbound("ka", 1234, socket.localPort)
        stack.onPacket(packet, 0, packet.size)

        assertEquals(0, received.size)
        assertEquals(1L, stack.stats.udpDropped)
    }

    @Test
    fun dropsPacketWithBadChecksum() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))

        val packet = inbound("ka", phonePort, socket.localPort)
        packet[28] = (packet[28].toInt() xor 0xFF).toByte()
        stack.onPacket(packet, 0, packet.size)

        assertEquals(0, received.size)
        assertEquals(1L, stack.stats.badChecksum)
    }

    @Test
    fun dropsPacketWithoutSocket() {
        val packet = inbound("ka", phonePort, 30000)
        stack.onPacket(packet, 0, packet.size)

        assertEquals(0, received.size)
        assertEquals(1L, stack.stats.udpDropped)
    }

    @Test
    fun rejectsPayloadOverMtu() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))
        assertFalse(socket.send(ByteArray(1400)))
        assertEquals(0, sent.size)
        assertEquals(1L, stack.stats.udpDropped)
    }

    @Test
    fun countedTcpPacketsInsteadOfSilentlyDropping() {
        // 只改协议号：包本身还是合法的 IPv4，应该落到「TCP 未接入」的计数里。
        val bytes = "x".toByteArray(Charsets.UTF_8)
        val packet = ByteArray(28)
        System.arraycopy(bytes, 0, packet, 28 - bytes.size, bytes.size)
        Ipv4.writeHeader(packet, 20, 8, Ipv4.PROTOCOL_TCP, phone, car, 3)

        stack.onPacket(packet, 0, packet.size)
        assertEquals(1L, stack.stats.tcpPackets)
    }

    @Test
    fun closedSocketStopsSending() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))
        socket.close()

        assertFalse(socket.isOpen)
        assertFalse(socket.send("x".toByteArray(Charsets.UTF_8)))
        assertEquals(0, sent.size)
    }

    @Test
    fun closingStackStopsSending() {
        val socket = assertNotNull(stack.openUdp(phone, phonePort))
        stack.close()

        assertFalse(socket.isOpen)
        assertFalse(socket.send("x".toByteArray(Charsets.UTF_8)))
        assertNull(stack.openUdp(phone, phonePort))
    }
}
