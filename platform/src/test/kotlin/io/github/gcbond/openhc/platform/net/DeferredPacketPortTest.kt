package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.core.iplink.IpPacketPort
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [DeferredPacketPort]：执行器先建好、隧道后接上，中间这段不能把包丢掉或者把会话卡死。
 */
class DeferredPacketPortTest {

    /** 冒充隧道：收到的包按顺序交出，发出的包记下来。 */
    private class FakePort : IpPacketPort {
        val inbound = ArrayDeque<ByteArray>()
        val sent = ArrayList<ByteArray>()

        override fun receive(buffer: ByteArray, offset: Int, maxLength: Int): Int {
            val packet = inbound.removeFirstOrNull() ?: return 0
            System.arraycopy(packet, 0, buffer, offset, packet.size)
            return packet.size
        }

        override fun send(packet: ByteArray, length: Int): Boolean {
            sent.add(packet.copyOf(length))
            return true
        }
    }

    @Test
    fun beforeAttachItIsSimplyIdle() {
        val port = DeferredPacketPort()
        assertFalse(port.isAttached)
        // 车机会话先开监听，这时链路上还没有包：读空、写丢弃，都不能当作出错。
        assertEquals(0, port.receive(ByteArray(64), 0, 64))
        assertFalse(port.send(ByteArray(20), 20))
    }

    @Test
    fun afterAttachItDelegatesBothWays() {
        val port = DeferredPacketPort()
        val tunnel = FakePort()
        tunnel.inbound.addLast(byteArrayOf(1, 2, 3, 4))
        assertTrue(port.attach(tunnel))
        assertTrue(port.isAttached)

        val buffer = ByteArray(8)
        val n = port.receive(buffer, 0, buffer.size)
        assertEquals(4, n)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), buffer.copyOf(n))
        // 取空了就是「暂时没有」。
        assertEquals(0, port.receive(buffer, 0, buffer.size))

        assertTrue(port.send(byteArrayOf(9, 8, 7), 3))
        assertEquals(1, tunnel.sent.size)
        assertContentEquals(byteArrayOf(9, 8, 7), tunnel.sent[0])
    }

    @Test
    fun closeReportsTheLinkAsClosed() {
        val port = DeferredPacketPort()
        assertTrue(port.attach(FakePort()))
        port.close()
        assertTrue(port.isClosed)
        // 负数 = 链路已关：执行器据此把全部连接按出错上报，会话才会收尾而不是一直空转。
        assertEquals(-1, port.receive(ByteArray(64), 0, 64))
        assertFalse(port.send(ByteArray(20), 20))
        // 关了之后再有隧道接上来也不接，免得接上一个马上要被丢掉的端口。
        assertFalse(port.attach(FakePort()))
        assertFalse(port.isAttached)
    }

    @Test
    fun attachingTheSameTunnelTwiceIsHarmless() {
        val port = DeferredPacketPort()
        val tunnel = FakePort()
        assertTrue(port.attach(tunnel))
        assertTrue(port.attach(tunnel))
        assertTrue(port.isAttached)
    }
}
