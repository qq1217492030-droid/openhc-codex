package io.github.gcbond.openhc.core.iplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TcpCloseTest {

    private val h = TcpTestHarness()

    @Test
    fun localCloseSendsFinAfterQueuedData() {
        val socket = h.connectEstablished()
        h.clearSent()

        socket.write("abc".toByteArray(Charsets.UTF_8))
        val data = h.parse(h.sent.single())

        socket.close()
        assertFalse(socket.acceptsWrites)
        assertEquals(0, socket.write("x".toByteArray(Charsets.UTF_8)))

        val fin = h.parse(h.sent.last())
        assertTrue(fin.header.hasFin)
        assertEquals(data.seq + 3, fin.seq, "FIN 要排在这批数据后面")

        // 对端确认 FIN → FIN_WAIT_2。
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = fin.seq + 1))
        assertTrue(socket.isConnected)
        assertTrue(socket.isOpen)

        // 对端也 FIN → TIME_WAIT。
        h.deliver(h.inbound(TcpSegment.FLAG_FIN or TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = fin.seq + 1))
        assertEquals(1, h.eof.size)
        assertTrue(socket.isOpen, "TIME_WAIT 期间还占着四元组")

        h.now += TcpSocket.TIME_WAIT_MS
        h.stack.tick()
        assertFalse(socket.isOpen)
        assertEquals(1, h.closed.size)
        assertEquals(CloseReason.LOCAL_CLOSE, h.closed[0].second)
    }

    @Test
    fun peerFinFirstThenLocalClose() {
        val socket = h.connectEstablished()
        h.clearSent()

        h.deliver(h.inbound(TcpSegment.FLAG_FIN or TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq))
        assertEquals(1, h.eof.size)
        assertTrue(socket.isOpen)
        // 半关闭：对端不发了，本端还能写。
        assertTrue(socket.acceptsWrites)
        assertEquals(2, socket.write("ok".toByteArray(Charsets.UTF_8)))

        h.clearSent()
        socket.close()
        val fin = h.parse(h.sent.single())
        assertTrue(fin.header.hasFin)

        // 对端 ACK 了 FIN → 彻底关闭。
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq + 1, ack = fin.seq + 1))
        assertFalse(socket.isOpen)
        assertEquals(CloseReason.LOCAL_CLOSE, h.closed.last().second)
    }

    @Test
    fun abortSendsResetAndClosesOnce() {
        val socket = h.connectEstablished()
        h.clearSent()

        socket.abort()
        val rst = h.parse(h.sent.single())
        assertTrue(rst.header.hasRst)
        assertFalse(socket.isOpen)
        assertEquals(1, h.closed.size)
        assertEquals(CloseReason.ABORTED, h.closed[0].second)

        // 再 close 不该重复通知。
        socket.close()
        assertEquals(1, h.closed.size)
    }

    @Test
    fun closeBeforeHandshakeFinishesAborts() {
        val socket = h.stack.connectTcp(h.phone, h.peerPort)!!
        h.boundPort = socket.localPort
        h.clearSent()

        socket.close()

        assertTrue(h.lastSent().header.hasRst)
        assertFalse(socket.isOpen)
        assertEquals(CloseReason.ABORTED, h.closed.single().second)
        assertEquals(0, h.connected.size)
    }

    @Test
    fun closingStackNotifiesEverySocket() {
        val socket = h.connectEstablished()
        h.stack.close()

        assertFalse(socket.isOpen)
        assertEquals(1, h.closed.size)
        assertEquals(CloseReason.STACK_CLOSED, h.closed[0].second)
        assertEquals(0, socket.write(ByteArray(1)))
    }

    @Test
    fun dataCarriedTogetherWithFinIsDeliveredFirst() {
        h.connectEstablished()
        h.clearSent()

        val payload = "bye".toByteArray(Charsets.UTF_8)
        h.deliver(h.inbound(TcpSegment.FLAG_FIN or TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, payload = payload))

        assertEquals("bye", h.receivedText())
        assertEquals(1, h.eof.size)
        // ACK 要同时确认数据和 FIN。
        assertEquals(h.peerNextSeq + 4, h.parse(h.sent.last()).ack)
    }

    @Test
    fun duplicateFinIsAckedAgain() {
        h.connectEstablished()
        h.clearSent()

        val fin = h.inbound(TcpSegment.FLAG_FIN or TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq)
        h.deliver(fin)
        h.clearSent()
        h.deliver(fin)

        assertEquals(1, h.eof.size, "重复 FIN 不该再报一次 EOF")
        assertEquals(1, h.sent.size, "但要再回一个 ACK")
        assertTrue(h.lastSent().header.hasAck)
    }
}
