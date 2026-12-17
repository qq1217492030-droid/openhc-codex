package io.github.gcbond.openhc.core.iplink

/** 连接结束的原因。 */
enum class CloseReason {
    /** 本端 [TcpSocket.close] 正常关闭，四次挥手走完（或进入 TIME_WAIT 后到期）。 */
    LOCAL_CLOSE,

    /** 对端发了 RST。 */
    RESET,

    /** 重传次数用完：对端一直不回应，主动放弃并复位。 */
    TIMEOUT,

    /** 本端 [TcpSocket.abort] 主动复位。 */
    ABORTED,

    /** 整个 IP 栈关闭（[IpStack.close]）。 */
    STACK_CLOSED,
}

/**
 * TCP 连接的回调。
 *
 * 全部在驱动 [IpStack.onPacket] / [IpStack.tick] 的**同一个线程**里回调，回调里可以直接调
 * [TcpSocket.write] / [TcpSocket.close]。不要在回调里阻塞，也不要在这里面再调 [IpStack.onPacket]。
 *
 * 一个连接的生命周期：`onConnected`（最多一次）→ `onData`（零到多次）→ `onEof`（最多一次）→ `onClosed`（恰好一次）。
 * 握手失败或被复位时只有 `onClosed`。
 */
interface TcpHandler {
    /** 三次握手完成：客户端收到 SYN-ACK，服务端收到第三个 ACK。 */
    fun onConnected(socket: TcpSocket) {}

    /** 收到对端数据。**回调期间** [data] 有效，要留就自己拷。 */
    fun onData(socket: TcpSocket, data: ByteArray, offset: Int, length: Int) {}

    /** 对端发了 FIN：不会再有数据，但本端还能继续 write（半关闭）。 */
    fun onEof(socket: TcpSocket) {}

    /** 连接彻底结束，每个连接最多一次。 */
    fun onClosed(socket: TcpSocket, reason: CloseReason) {}

    companion object {
        /** 不关心任何事件的处理器（默认值）。 */
        val NOOP: TcpHandler = object : TcpHandler {}
    }
}
