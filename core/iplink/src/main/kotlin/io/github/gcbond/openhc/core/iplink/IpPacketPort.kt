package io.github.gcbond.openhc.core.iplink

/**
 * 用户态栈与「链路」之间的包管道：一次一个完整 IPv4 包。
 *
 * 这一层存在的理由是两侧各在一个线程上，而 [IpStack] 不是线程安全的：
 * - 链路线程（NCM 数据面的收包线程）把包放进管道，[IpStack] 的驱动线程（会话协议线程）再用 [receive] 取出来
 *   喂给 [IpStack.onPacket]，栈永远只被一个线程碰；
 * - 栈要发的包经 [IpStack.Sink] 调 [send] 进管道，由链路线程取走。
 *
 * 实现负责跨线程同步与有界队列。[platform] 模块的 `IpStackTunnel` 是正式实现（接 NCM 链路），
 * 测试里有内存实现。
 */
interface IpPacketPort {

    /**
     * 取一个从链路上收到的包到 `buffer[offset, offset + maxLength)`，返回字节数。
     * 返回 0 表示这段时间没有包（不是出错）；返回负数表示管道已关，不要再来取。
     */
    fun receive(buffer: ByteArray, offset: Int, maxLength: Int): Int

    /**
     * 把一个要发到链路的包交出去，只认 `packet[0, length)`。
     * 返回 false 表示没接住（队列满、已关闭），包被丢弃——TCP 会重传，UDP 丢一个数据报也能忍。
     * 实现可以在返回后继续持有 `packet`，但不要改它的内容。
     */
    fun send(packet: ByteArray, length: Int): Boolean
}
