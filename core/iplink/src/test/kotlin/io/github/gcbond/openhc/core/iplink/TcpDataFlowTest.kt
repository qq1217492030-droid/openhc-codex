package io.github.gcbond.openhc.core.iplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TcpDataFlowTest {

    private val h = TcpTestHarness()

    @Test
    fun writeSplitsIntoMssSizedSegments() {
        val socket = h.connectEstablished()
        h.clearSent()

        val payload = ByteArray(3000) { 'a'.code.toByte() }
        assertEquals(3000, socket.write(payload))

        assertEquals(3, h.sent.size)
        val segments = h.sent.map { h.parse(it) }
        assertEquals(listOf(1360, 1360, 280), segments.map { it.payload.size })
        assertEquals(segments[0].seq + 1360, segments[1].seq)
        assertEquals(segments[1].seq + 1360, segments[2].seq)
        assertTrue(segments.all { it.header.hasPsh })
        assertTrue(segments.all { it.header.hasAck })
        assertEquals(h.peerNextSeq, segments[0].ack)
        assertEquals(3000L, h.stack.stats.tcpBytesOut)
        assertEquals(0, socket.queuedBytes)
    }

    @Test
    fun cumulativeAckClearsInFlight() {
        val socket = h.connectEstablished()
        h.clearSent()

        socket.write(ByteArray(1000))
        val data = h.parse(h.sent.single())
        assertEquals(1000, data.payload.size)

        // 对端确认到这段末尾。
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = data.seq + 1000))
        h.clearSent()

        h.now += TcpSocket.INITIAL_RTO_MS
        h.stack.tick()
        assertEquals(0, h.sent.size, "已经确认的数据不该重传")
        assertEquals(0L, h.stack.stats.tcpRetransmits)
    }

    @Test
    fun peerWindowLimitsInFlight() {
        val socket = h.connectEstablished()
        // 对端只开 2000 字节窗口。
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, window = 2000))
        h.clearSent()

        assertEquals(5000, socket.write(ByteArray(5000)))
        assertEquals(2000, h.sent.sumOf { h.parse(it).payload.size })
        assertEquals(3000, socket.queuedBytes)

        // 对端腾出空间后，剩下的才继续发。
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, window = 8192))
        assertEquals(3000, h.sent.drop(2).sumOf { h.parse(it).payload.size })
        assertEquals(0, socket.queuedBytes)
    }

    @Test
    fun zeroWindowHoldsDataUntilUpdate() {
        val socket = h.connectEstablished()
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, window = 0))
        h.clearSent()

        assertEquals(500, socket.write(ByteArray(500)))
        assertEquals(0, h.sent.size, "窗口为 0 时一个字节都不该发")
        assertEquals(500, socket.queuedBytes)

        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, window = 4096))
        assertEquals(1, h.sent.size)
        assertEquals(500, h.parse(h.sent.single()).payload.size)
        assertEquals(0, socket.queuedBytes)
    }

    @Test
    fun writeStopsAtBufferCapacity() {
        val socket = h.connectEstablished()
        h.deliver(h.inbound(TcpSegment.FLAG_ACK, seq = h.peerNextSeq, ack = h.ourNextSeq, window = 0))

        val big = ByteArray(TcpSocket.SEND_BUFFER_CAPACITY + 100)
        assertEquals(TcpSocket.SEND_BUFFER_CAPACITY, socket.write(big))
        assertEquals(0, socket.write(big), "缓冲满了应该返回 0，而不是阻塞或抛异常")
        assertEquals(TcpSocket.SEND_BUFFER_CAPACITY, socket.queuedBytes)
    }

    @Test
    fun deliversInOrderDataAndAcks() {
        val socket = h.connectEstablished()
        h.clearSent()

        h.deliverText("hello", seq = h.peerNextSeq)

        assertEquals("hello", h.receivedText())
        assertEquals(5L, h.stack.stats.tcpBytesIn)
        val ack = h.lastSent()
        assertTrue(ack.header.hasAck)
        assertEquals(h.peerNextSeq + 5, ack.ack)
        assertEquals(h.ourNextSeq, ack.seq)
        assertEquals(0, ack.payload.size)
        assertTrue(socket.canReceive)
    }

    @Test
    fun duplicateDataIsAckedButNotDeliveredTwice() {
        h.connectEstablished()
        h.clearSent()

        h.deliverText("abc", seq = h.peerNextSeq)
        h.deliverText("abc", seq = h.peerNextSeq)

        assertEquals(3, h.receivedBytes(), "重复段不能再交给上层")
        assertEquals(2, h.sent.size, "每个段都要回 ACK")
        assertEquals(h.peerNextSeq + 3, h.parse(h.sent.last()).ack)
    }

    @Test
    fun outOfOrderDataIsDroppedAndAcked() {
        h.connectEstablished()
        h.clearSent()

        // 跳过前 5 个字节，直接送后面的。
        h.deliverText("world", seq = h.peerNextSeq + 5)

        assertEquals(0, h.receivedBytes())
        assertEquals(1L, h.stack.stats.tcpOutOfOrder)
        assertEquals(h.peerNextSeq, h.parse(h.sent.last()).ack, "重复 ACK 应该指向还缺的那个序号")
    }

    @Test
    fun linkFailureKeepsDataQueuedAndRetriesOnTick() {
        val socket = h.connectEstablished()
        h.clearSent()
        h.linkUp = false

        assertEquals(1000, socket.write(ByteArray(1000)), "写进缓冲就算收下")
        assertEquals(0, h.sent.size)
        assertEquals(1000, socket.queuedBytes, "链路写失败的数据要留在队列里")

        // 链路恢复后，tick 到重试点就把数据补发出去。
        h.linkUp = true
        h.now += TcpSocket.INITIAL_RTO_MS
        h.stack.tick()
        assertEquals(1, h.sent.size)
        assertEquals(1000, h.parse(h.sent.single()).payload.size)
        assertEquals(0, socket.queuedBytes)
    }

    @Test
    fun retransmitsThenGivesUp() {
        val socket = h.connectEstablished()
        h.clearSent()
        socket.write(ByteArray(100) { 7 })
        val first = h.parse(h.sent.single())
        h.clearSent()

        h.now += TcpSocket.INITIAL_RTO_MS
        h.stack.tick()
        val retransmission = h.parse(h.sent.single())
        assertEquals(first.seq, retransmission.seq)
        assertEquals(100, retransmission.payload.size)
        assertEquals(1L, h.stack.stats.tcpRetransmits)

        // 对端一直不回应：指数退避，超过次数上限后复位。
        repeat(TcpSocket.MAX_RETRIES + 1) {
            h.now += TcpSocket.MAX_RTO_MS
            h.stack.tick()
        }

        assertFalse(socket.isOpen)
        assertEquals(CloseReason.TIMEOUT, h.closed.last().second)
        assertTrue(h.sent.any { h.parse(it).header.hasRst })
    }
}
