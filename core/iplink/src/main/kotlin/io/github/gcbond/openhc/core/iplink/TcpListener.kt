package io.github.gcbond.openhc.core.iplink

/**
 * 监听端口。由 [IpStack.listenTcp] 创建。
 *
 * 收到 SYN 就建连接并放进等待队列，握手完成后 [TcpHandler.onConnected] 通知一次。
 * 队列超过 backlog 时对新来的 SYN 回 RST（跟真实内核一样，不无限排队）。
 */
class TcpListener internal constructor(
    private val stack: IpStack,
    /** 监听端口。 */
    val localPort: Int,
    private val backlog: Int,
) {
    private val pending = ArrayDeque<TcpSocket>()

    val isOpen: Boolean get() = stack.isListening(this)

    /** 还没被 [accept] 取走的连接数。 */
    val pendingCount: Int get() = pending.size

    internal val isFull: Boolean get() = pending.size >= backlog

    internal fun enqueue(socket: TcpSocket) {
        pending.addLast(socket)
    }

    /**
     * 取一个已经建立（或被对端复位/超时）的连接，没有就返回 null。
     * 已关闭的连接会被跳过，不会返回。
     */
    fun accept(): TcpSocket? {
        while (pending.isNotEmpty()) {
            val socket = pending.removeFirst()
            if (socket.isOpen) return socket
        }
        return null
    }

    fun close() {
        stack.closeListener(this)
        pending.clear()
    }

    override fun toString(): String = "TcpListener(:$localPort, 待取 ${pending.size})"
}
