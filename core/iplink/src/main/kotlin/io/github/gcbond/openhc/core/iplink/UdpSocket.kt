package io.github.gcbond.openhc.core.iplink

/**
 * 用户态 UDP socket：绑定一个临时本地端口，只跟一个对端收发（connect 语义）。
 * 由 [IpStack.openUdp] 创建，不要自己 new。
 */
class UdpSocket internal constructor(
    private val stack: IpStack,
    /** 本地端口（临时端口，49152 起）。 */
    val localPort: Int,
    remoteAddress: ByteArray,
    /** 对端端口。 */
    val remotePort: Int,
) {
    /** 对端地址（4 字节副本，调用方拿到的是内部数组，不要改）。 */
    internal val remoteAddress: ByteArray = remoteAddress.copyOf()

    val remoteText: String get() = Ipv4Address.format(this.remoteAddress)

    /** socket 还开着（[close] 之后为 false）。 */
    val isOpen: Boolean get() = stack.isUdpOpen(this)

    /**
     * 发一个数据报。负载连同 IP/UDP 头不能超过 MTU。
     * 返回 false 表示没发出去：socket 已关、负载过大或链路写失败。
     */
    fun send(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Boolean =
        stack.sendUdp(this, data, offset, length)

    fun close() {
        stack.closeUdp(this)
    }

    override fun toString(): String = "UdpSocket($localPort → $remoteText:$remotePort)"
}
