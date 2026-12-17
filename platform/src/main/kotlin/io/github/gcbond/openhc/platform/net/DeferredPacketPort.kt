package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.core.iplink.IpPacketPort

/**
 * 先建好、后接线的 [IpPacketPort]。
 *
 * 用得着它的原因：执行器要在「开始等手机」之前就建好（会话的第一个动作就是开监听），
 * 而隧道 `IpStackTunnel` 要等手机切成 USB 网卡、USB 授权拿到之后才由 `WiredSession` 建出来
 * （见 `WiredNetwork.packetPort`，它只在那时通过 `onNetworkReady` 交给应用层）。
 *
 * 接上之前 [receive] 一直返回 0（没有包），[send] 直接丢弃——这时链路上本来也还没有包：
 * 手机会在网卡就绪之后才发起第一个连接，而 `onNetworkReady` 在数据面开始收发之前就被调用。
 */
class DeferredPacketPort : IpPacketPort {

    @Volatile
    private var target: IpPacketPort? = null

    @Volatile
    private var closed = false

    /** 真正的隧道已经接上。 */
    val isAttached: Boolean get() = target != null

    val isClosed: Boolean get() = closed

    /**
     * 接上真正的隧道。已经 [close] 时返回 false（不接，免得接上一个马上要被关的端口）。
     * 重复接上同一个端口没有影响。
     */
    fun attach(port: IpPacketPort): Boolean {
        if (closed) return false
        target = port
        return true
    }

    /**
     * 关闭：之后 [receive] 返回负数（执行器据此把全部连接按出错上报，会话才能收尾），[send] 返回 false。
     * 可以在任意线程、重复调用。
     */
    fun close() {
        closed = true
        target = null
    }

    override fun receive(buffer: ByteArray, offset: Int, maxLength: Int): Int {
        if (closed) return -1
        val port = target ?: return 0
        return port.receive(buffer, offset, maxLength)
    }

    override fun send(packet: ByteArray, length: Int): Boolean {
        if (closed) return false
        val port = target ?: return false
        return port.send(packet, length)
    }
}
