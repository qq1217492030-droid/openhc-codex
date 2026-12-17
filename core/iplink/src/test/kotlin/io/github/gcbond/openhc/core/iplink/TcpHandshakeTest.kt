package io.github.gcbond.openhc.core.iplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TcpHandshakeTest {

    private val h = TcpTestHarness()

    @Test
    fun synCarriesMssAndSourcePort() {
        val socket = assertNotNull(h.stack.connectTcp(h.phone, h.peerPort))
        h.boundPort = socket.localPort

        assertEquals(1, h.sent.size)
        val syn = h.lastSent()
        assertTrue(syn.header.hasSyn)
        assertFalse(syn.header.hasAck)
        assertEquals(h.peerPort, syn.header.destinationPort)
        assertEquals(socket.localPort, syn.header.sourcePort)
        assertEquals(TcpSocket.RECEIVE_WINDOW, syn.header.window)
        // MTU 1400 - IP 头 20 - TCP 头 20 = 1360
        assertEquals(1360, syn.mss)

        assertFalse(socket.isConnected)
        assertTrue(socket.isOpen)
        assertEquals("192.168.66.100", socket.remoteText)
        assertEquals(0, h.connected.size)
    }

    @Test
    fun synAckCompletesActiveOpen() {
        val socket = h.connectEstablished()

        assertEquals(1, h.connected.size)
        assertTrue(socket.isConnected)
        // 握手的第三个包：ACK，确认号 = 对端 SYN 序号 + 1。
        val ack = h.lastSent()
        assertTrue(ack.header.hasAck)
        assertFalse(ack.header.hasSyn)
        assertEquals(h.remoteIss + 1, ack.ack)
        assertEquals(h.localIss + 1, ack.seq)
        assertEquals(0, ack.payload.size)
    }

    @Test
    fun rstDuringHandshakeClosesSocket() {
        val socket = assertNotNull(h.stack.connectTcp(h.phone, h.peerPort))
        h.boundPort = socket.localPort

        h.deliver(h.inbound(TcpSegment.FLAG_RST or TcpSegment.FLAG_ACK, seq = h.remoteIss + 1, ack = 0))

        assertFalse(socket.isOpen)
        assertEquals(1, h.closed.size)
        assertEquals(CloseReason.RESET, h.closed[0].second)
        assertEquals(1L, h.stack.stats.tcpResets)
        assertEquals(0, h.connected.size)
    }

    @Test
    fun unknownPortAnswersWithReset() {
        h.boundPort = 40000

        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = 100, ack = 0))

        val rst = h.lastSent()
        assertTrue(rst.header.hasRst)
        // 源/目的对调：从被敲的那个端口回给手机。
        assertEquals(40000, rst.header.sourcePort)
        assertEquals(h.peerPort, rst.header.destinationPort)
        assertEquals(101, rst.ack)
        assertEquals(1L, h.stack.stats.tcpDropped)
    }

    @Test
    fun resetItselfIsNotAnswered() {
        h.boundPort = 40000
        h.deliver(h.inbound(TcpSegment.FLAG_RST, seq = 1, ack = 0))
        assertEquals(0, h.sent.size)
    }

    @Test
    fun badChecksumIsDropped() {
        val socket = assertNotNull(h.stack.connectTcp(h.phone, h.peerPort))
        h.boundPort = socket.localPort
        h.clearSent()

        val packet = h.inbound(TcpSegment.FLAG_SYN or TcpSegment.FLAG_ACK, seq = h.remoteIss, ack = h.localIss + 1)
        packet[Ipv4.MIN_HEADER_LENGTH + TcpSegment.CHECKSUM_OFFSET] =
            (packet[Ipv4.MIN_HEADER_LENGTH + TcpSegment.CHECKSUM_OFFSET].toInt() xor 0xFF).toByte()
        h.deliver(packet)

        assertFalse(socket.isConnected)
        assertEquals(1L, h.stack.stats.badChecksum)
        assertEquals(1L, h.stack.stats.tcpDropped)
    }

    @Test
    fun passiveOpenAcceptsAfterThirdAck() {
        h.boundPort = 32401
        val listener = assertNotNull(h.stack.listenTcp(32401))

        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = h.remoteIss, ack = 0))
        val synAck = h.lastSent()
        assertTrue(synAck.header.hasSyn)
        assertTrue(synAck.header.hasAck)
        assertEquals(h.remoteIss + 1, synAck.ack)
        assertEquals(1360, synAck.mss)

        // SYN 一到就入队，但那时还没握手完成。
        val socket = assertNotNull(listener.accept())
        assertFalse(socket.isConnected)

        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.remoteIss + 1, ack = synAck.seq + 1))
        assertTrue(socket.isConnected)
        assertEquals(1, h.connected.size)
        assertEquals(1L, h.stack.stats.tcpAccepted)

        // 队列已空。
        assertNull(listener.accept())
    }

    @Test
    fun listenRejectsTakenPorts() {
        assertNotNull(h.stack.listenTcp(32401))
        assertNull(h.stack.listenTcp(32401))

        val udp = assertNotNull(h.stack.openUdp(h.phone, 5000))
        assertNull(h.stack.listenTcp(udp.localPort))
    }

    @Test
    fun repeatedSynGetsSynAckAgain() {
        h.boundPort = 32401
        assertNotNull(h.stack.listenTcp(32401))

        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = h.remoteIss, ack = 0))
        val first = h.lastSent()
        h.clearSent()

        // 对端没收到 SYN-ACK，重传 SYN（同一个四元组）。
        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = h.remoteIss, ack = 0))
        val again = h.lastSent()
        assertTrue(again.header.hasSyn)
        assertTrue(again.header.hasAck)
        assertEquals(first.seq, again.seq)
        assertEquals(first.ack, again.ack)
        assertEquals(0, h.connected.size, "握手还没完成")
    }

    @Test
    fun backlogFullResetsNewSyn() {
        h.boundPort = 32401
        val listener = assertNotNull(h.stack.listenTcp(32401, backlog = 1))

        // 第一条占满队列，且故意不完成握手。
        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = 100, ack = 0, sourcePort = 32400))
        assertTrue(listener.isOpen)
        h.clearSent()

        h.deliver(h.inbound(TcpSegment.FLAG_SYN, seq = 200, ack = 0, sourcePort = 32402))
        assertTrue(h.lastSent().header.hasRst)
    }
}
