package io.github.gcbond.openhc.platform.net

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 正式接线的那条链：数据面（[IpStackTunnel] 的 [PacketTunnel] 一侧）↔ 隧道 ↔ [DeferredPacketPort] ↔ 协议栈。
 *
 * 要验证的是**接上之前不丢包**：手机切成 USB 网卡后会立刻发 ARP 和 TCP SYN，那时执行器早已建好、
 * 隧道可能还没接上（`WiredSession.onNetworkReady` 里才接）。这些包必须先攒在隧道队列里，接上之后照样取得到。
 */
class IpStackTunnelWiringTest {

    private val phoneToCar = byteArrayOf(0x45, 0x00, 0x00, 0x28, 0, 1, 0, 0, 64, 6, 0, 0, 10, 0, 0, 2, 10, 0, 0, 1)
    private val carToPhone = byteArrayOf(0x45, 0x00, 0x00, 0x1c, 0, 2, 0, 0, 64, 6, 0, 0, 10, 0, 0, 1, 10, 0, 0, 2)

    @Test
    fun packetsThatArriveBeforeAttachAreStillThere() {
        val tunnel = IpStackTunnel()
        val port = DeferredPacketPort()
        // 数据面把手机的第一个包递进来时，隧道还没接给协议栈。
        assertTrue(tunnel.write(phoneToCar, 0, phoneToCar.size))
        assertEquals(0, port.receive(ByteArray(64), 0, 64), "还没接上：栈读到空，不能当出错")

        assertTrue(port.attach(tunnel))
        val buffer = ByteArray(64)
        val n = port.receive(buffer, 0, buffer.size)
        assertEquals(phoneToCar.size, n, "接上之前进来的包不能丢")
        assertContentEquals(phoneToCar, buffer.copyOf(n))
    }

    @Test
    fun stackOutputReachesTheDataPath() {
        val tunnel = IpStackTunnel()
        val port = DeferredPacketPort()
        port.attach(tunnel)

        assertTrue(port.send(carToPhone, carToPhone.size))
        val buffer = ByteArray(64)
        val n = tunnel.read(buffer, 0, buffer.size)
        assertEquals(carToPhone.size, n)
        assertContentEquals(carToPhone, buffer.copyOf(n))
    }

    @Test
    fun closingTheTunnelLooksLikeALinkDownToTheStack() {
        val tunnel = IpStackTunnel()
        val port = DeferredPacketPort()
        port.attach(tunnel)
        // 数据面停了（手机拔了）会调 wakeup，隧道随之关。
        tunnel.wakeup()
        assertEquals(-1, port.receive(ByteArray(64), 0, 64))
        assertFalse(port.send(carToPhone, carToPhone.size))
    }
}
