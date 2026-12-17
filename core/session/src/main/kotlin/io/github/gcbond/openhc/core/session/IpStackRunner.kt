package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.iplink.CloseReason
import io.github.gcbond.openhc.core.iplink.IpPacketPort
import io.github.gcbond.openhc.core.iplink.IpStack
import io.github.gcbond.openhc.core.iplink.Ipv4Address
import io.github.gcbond.openhc.core.iplink.TcpHandler
import io.github.gcbond.openhc.core.iplink.TcpListener
import io.github.gcbond.openhc.core.iplink.TcpSocket
import io.github.gcbond.openhc.core.iplink.UdpSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 用用户态协议栈（`core:iplink`）执行 [SessionLogic] 给出的动作，[SocketRunner] 的替换品。
 *
 * 什么时候用它：车机上拿不到 TUN（没有 VPN 授权页、`CONTROL_VPN` 拿不到，见 `docs/openhc-notun.md`）。
 * 协议层与会话编排一行都不用改——它执行的是同一套 [SessionAction]。
 *
 * 与 [SocketRunner] 的区别只在底座：
 *
 * | | [SocketRunner] | 本类 |
 * |---|---|---|
 * | TCP/UDP | 内核（`java.net`） | `core:iplink` 的 [TcpSocket] / [UdpSocket] |
 * | IP 包从哪来 | TUN 网卡 | [IpPacketPort]（正式实现是 NCM 数据面上的 `IpStackTunnel`） |
 * | 线程 | 协议线程 + 每条连接一个读线程 | **只有一个协议线程** |
 *
 * 线程：会话的所有方法、全部 I/O 动作、事件回调都在一个协议线程上串行执行。链路来的包由 [IpPacketPort]
 * 交给这个线程，由它喂给 [IpStack]（栈本身不是线程安全的，正好只被这一个线程碰）。
 *
 * 写操作的"阻塞"：内核的 `OutputStream.write` 写不进去会把线程挡住，由 TCP 做流控；这里没有别的线程能推进栈，
 * 所以改成**边推进栈边等**：数据进每条连接自己的待发队列，队列积压超过 [Options.writeBacklogBytes] 时在
 * 原地转圈（收包 → 推进栈 → 重试写），直到对端腾出窗口，或超过 [Options.writeStallMillis] 按出错处理。
 * 对会话来说语义不变：写调用返回时数据已经交给栈（或已经出错）。
 *
 * 用法与 [SocketRunner] 相同：`start()` 之后用 [stop] 请求结束、[awaitTermination] 等结束，或者直接 [close]。
 */
class IpStackRunner(
    private val session: SessionLogic,
    /** 与链路之间的包管道。 */
    private val port: IpPacketPort,
    /** 车机在本链路（NCM 网卡）上的地址，必须与 carInfo 里写的一致。 */
    localAddress: ByteArray,
    /** 会话事件，在协议线程上回调；回调里不要阻塞太久，抛出的异常只记日志。 */
    private val events: (SessionEvent) -> Unit,
    private val options: Options = Options(),
) : SessionRunner {

    class Options(
        /** 栈的 MTU。比链路的 1500 小一点，免得自己发出的包在链路上分片。 */
        val mtu: Int = DEFAULT_MTU,
        /** 主动连接的超时（毫秒）。[SocketRunner] 用 `Socket.connect(timeout)`，这里自己计时。 */
        val connectTimeoutMillis: Int = 3_000,
        /** 一条连接允许多少字节还没交给栈；超过就按"写阻塞"处理，见类注释。 */
        val writeBacklogBytes: Int = 1024 * 1024,
        /** 写阻塞最多等多久（毫秒），超时按写失败上报。 */
        val writeStallMillis: Long = 15_000,
        /** 协议线程一轮最多睡多久（毫秒）。也是链路包被处理的最长延迟。 */
        val idleWaitMillis: Long = 20,
        /** 多久推进一次栈的定时器（重传、TIME_WAIT）。 */
        val tickIntervalMillis: Long = 20,
        /** 监听队列长度（[SessionAction.Listen] 没有单独的 backlog 参数）。 */
        val listenBacklog: Int = 4,
        /** [close] 等会话收尾、以及收尾后等协议线程退出的时间（毫秒）。 */
        val stopGraceMillis: Long = 3_000,
        /** 线程名。 */
        val threadName: String = "openhc-ipstack",
        /** 执行器自己的诊断日志（不含收发的内容）。 */
        val log: (String) -> Unit = {},
    ) {
        init {
            require(connectTimeoutMillis > 0) { "connectTimeoutMillis 必须为正" }
            require(writeBacklogBytes >= 1024) { "writeBacklogBytes 至少 1024" }
            require(writeStallMillis > 0) { "writeStallMillis 必须为正" }
            require(idleWaitMillis in 1..1_000) { "idleWaitMillis 必须在 1..1000" }
            require(tickIntervalMillis in 1..1_000) { "tickIntervalMillis 必须在 1..1000" }
            require(listenBacklog >= 1) { "listenBacklog 至少 1" }
            require(stopGraceMillis > 0) { "stopGraceMillis 必须为正" }
        }
    }

    init {
        require(localAddress.size == Ipv4Address.LENGTH) { "本机地址必须是 4 字节: ${localAddress.size}" }
    }

    private val local: ByteArray = localAddress.copyOf()

    private sealed class Input {
        class Accepted(val id: Int, val remoteHost: String) : Input()
        class Connected(val id: Int) : Input()
        class Data(val id: Int, val bytes: ByteArray) : Input()
        class Datagram(val id: Int, val bytes: ByteArray) : Input()
        class Closed(val id: Int) : Input()
        class Failed(val id: Int, val message: String) : Input()
        class Task(val block: (Long) -> List<SessionOutput>) : Input()
        object Stop : Input()
    }

    /** 一条 TCP 连接在这一次会话里的状态（连接本身在栈里）。 */
    private class Conn(
        val id: Int,
        val socket: TcpSocket,
        val channel: SessionChannel,
        /** 被动接受（来自监听）还是主动连接。 */
        val passive: Boolean,
    ) {
        /** 还没交给栈的字节，按顺序排队。 */
        val pending = ArrayDeque<ByteArray>()
        var offset = 0
        var pendingBytes = 0

        /** 会话要求关闭，之后这个 id 的事件都不用再上报。 */
        var closeRequested = false

        /** 队列排空后再发 FIN（[closeRequested] 时数据还没发完）。 */
        var closeAfterDrain = false
        var eofReported = false
        var connectDeadline = 0L

        fun append(bytes: ByteArray) {
            pending.addLast(bytes)
            pendingBytes += bytes.size
        }
    }

    private class ListenerEntry(val action: SessionAction.Listen, val listener: TcpListener)

    private val queue = LinkedBlockingQueue<Input>()

    /** 同步动作的结果（监听开好、写失败等），在这一批动作执行完后、处理下一个外部输入之前交给会话。只在协议线程上用。 */
    private val immediate = java.util.ArrayDeque<() -> List<SessionOutput>>()

    /** 只在这个线程上访问的会话状态。 */
    private val conns = LinkedHashMap<Int, Conn>()
    private val bySocket = HashMap<TcpSocket, Conn>()
    private val listeners = LinkedHashMap<Int, ListenerEntry>()
    private val listenerByPort = HashMap<Int, ListenerEntry>()
    private val udps = LinkedHashMap<Int, UdpSocket>()
    private val udpIdBySocket = HashMap<UdpSocket, Int>()

    /** accept 队列里取出来、握手还没完成的连接：留着，等它连上或死掉。 */
    private val deferred = ArrayList<TcpSocket>()

    private lateinit var stack: IpStack
    private var inboundBuffer = ByteArray(0)
    private var lastTickAt = 0L
    private var linkClosed = false
    private var localHostWarningLogged = false
    private var closingAll = false
    private var started = false

    @Volatile
    private var loopThread: Thread? = null

    @Volatile
    private var abandoned = false

    private val terminated = CountDownLatch(1)

    /** 协议线程因意外异常结束时的异常（会话自己的错误不算，那些以 [SessionEvent.Ended] 结束）。 */
    @Volatile
    override var failure: Throwable? = null
        private set

    override val isTerminated: Boolean get() = terminated.count == 0L

    // ---------------------------------------------------------------- 生命周期

    /** 启动协议线程；会话的 [SessionLogic.start] 在协议线程上调用。只能调用一次。 */
    override fun start() {
        synchronized(this) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val thread = Thread({ runLoop() }, options.threadName)
        thread.isDaemon = true
        loopThread = thread
        thread.start()
    }

    /** 请求本机结束会话（会话按协议收尾）。不阻塞，可以从任何线程调用、重复调用。 */
    override fun stop() {
        queue.add(Input.Stop)
    }

    /** 在协议线程上执行 [task]（例如 `session.sendInput(…)`），执行它返回的动作。参数是当前单调时钟毫秒。 */
    override fun submit(task: (Long) -> List<SessionOutput>) {
        queue.add(Input.Task(task))
    }

    /** 等协议线程结束（全部连接已关闭）。 */
    override fun awaitTermination(timeoutMillis: Long): Boolean = terminated.await(timeoutMillis, TimeUnit.MILLISECONDS)

    /** 协议栈的计数快照，排查用；协议线程还没建栈时为 null。可以在任意线程读。 */
    fun stats(): IpStack.Stats? = if (::stack.isInitialized) stack.stats else null

    /**
     * 结束并等待：先 [stop] 请会话正常收尾；[Options.stopGraceMillis] 内没结束，就不再等会话，
     * 直接关掉全部连接、让协议线程退出。在协议线程上（例如事件回调里）调用时只请求结束、不等待。
     */
    override fun close() {
        synchronized(this) {
            if (!started) {
                started = true
                terminated.countDown()
                return
            }
        }
        stop()
        if (Thread.currentThread() === loopThread) return
        if (awaitTermination(options.stopGraceMillis)) return
        options.log("会话没有按时结束，强制关闭全部连接")
        abandoned = true
        queue.add(Input.Stop)
        // 协议线程可能正卡在写等待里：它自己会看 abandoned，最多睡一个 idleWaitMillis。
        if (!awaitTermination(options.stopGraceMillis)) options.log("强制关闭后协议线程仍未结束")
    }

    // ---------------------------------------------------------------- 协议线程

    private fun runLoop() {
        try {
            inboundBuffer = ByteArray(options.mtu + 4096)
            stack = IpStack(
                localAddress = local,
                mtu = options.mtu,
                sink = { packet, length -> port.send(packet, length) },
                listener = datagramListener,
                tcpHandler = tcpHandler,
                log = { options.log("栈：$it") },
                clockSource = { now() },
            )
            lastTickAt = now()
            execute(session.start(now()))
            drainImmediate()
            while (!session.isEnded && !abandoned) {
                pumpLink()
                if (session.isEnded || abandoned) break
                drainAcceptQueues()
                flushAll()
                tickIfDue()
                val due = session.nextTickAtMillis
                if (!session.isEnded && due != null && now() >= due) {
                    execute(session.onTick(now()))
                    drainImmediate()
                    continue
                }
                val input = queue.poll(waitMillis(), TimeUnit.MILLISECONDS)
                if (abandoned) break
                if (input != null) {
                    dispatch(input)
                    drainImmediate()
                }
            }
        } catch (t: Throwable) {
            failure = t
            options.log("协议线程意外结束：${describe(t)}")
        } finally {
            closeEverything()
            terminated.countDown()
        }
    }

    private fun waitMillis(): Long {
        val due = session.nextTickAtMillis ?: return options.idleWaitMillis
        val left = due - now()
        return left.coerceIn(0, options.idleWaitMillis)
    }

    private fun dispatch(input: Input) {
        when (input) {
            is Input.Accepted -> execute(session.onAccepted(input.id, input.remoteHost, now()))
            is Input.Connected -> execute(session.onConnected(input.id, now()))
            is Input.Data -> execute(session.onData(input.id, input.bytes, 0, input.bytes.size, now()))
            is Input.Datagram -> execute(session.onDatagram(input.id, input.bytes, 0, input.bytes.size, now()))
            is Input.Closed -> execute(session.onClosed(input.id, now()))
            is Input.Failed -> execute(session.onIoError(input.id, input.message, now()))
            is Input.Task -> execute(input.block(now()))
            Input.Stop -> execute(session.stop(now()))
        }
    }

    private fun drainImmediate() {
        while (immediate.isNotEmpty() && !session.isEnded && !abandoned) {
            execute(immediate.removeFirst().invoke())
        }
        immediate.clear()
    }

    private fun execute(outputs: List<SessionOutput>) {
        for (output in outputs) {
            when (output) {
                is SessionAction.Listen -> listen(output)
                is SessionAction.Connect -> connect(output)
                is SessionAction.Write -> write(output)
                is SessionAction.Close -> closeEndpoint(output.id)
                is SessionAction.BindUdp -> {
                    val socket = stack.bindUdp(output.localPort)
                    if (socket == null) {
                        immediate.add { session.onIoError(output.id, "UDP bind failed on port ${output.localPort}", now()) }
                    } else {
                        udps[output.id] = socket
                        udpIdBySocket[socket] = output.id
                        immediate.add { session.onListening(output.id, socket.localPort, now()) }
                    }
                }
                is SessionAction.OpenUdp -> openUdp(output)
                is SessionAction.SendDatagram -> sendDatagram(output)
                is SessionEvent -> deliver(output)
            }
        }
    }

    private fun deliver(event: SessionEvent) {
        try {
            events(event)
        } catch (e: Exception) {
            options.log("事件回调抛出异常（${describe(e)}），已忽略")
        }
    }

    // ---------------------------------------------------------------- 动作

    private fun listen(action: SessionAction.Listen) {
        if (closingAll) return
        if (action.requireLocalHost != null && !localHostWarningLogged) {
            // 包本来就只按本机地址收（目的地址不对的包栈直接丢），这个过滤条件在这里天然成立。
            localHostWarningLogged = true
            options.log("${action.channel.label}：用户态栈只有一个本机地址，忽略 requireLocalHost=${action.requireLocalHost}")
        }
        // 端口 0 表示由系统分配：栈没有这个概念，自己从 40000 起找一个没被占的。
        var listener = if (action.port != 0) stack.listenTcp(action.port, options.listenBacklog) else null
        if (action.port == 0) {
            var attempts = EPHEMERAL_LISTEN_PORTS
            while (listener == null && attempts-- > 0) {
                val candidate = FIRST_LISTEN_PORT + ((nextListenPort.incrementAndGet() and 0x7FFFFFFF) % EPHEMERAL_LISTEN_PORTS)
                listener = stack.listenTcp(candidate, options.listenBacklog)
            }
        }
        if (listener == null) {
            val why = if (action.port == 0) "没有空闲端口" else "端口 ${action.port} 已被占用"
            immediate.add { session.onIoError(action.id, "${action.channel.label}监听开不了：$why", now()) }
            return
        }
        val entry = ListenerEntry(action, listener)
        listeners[action.id] = entry
        listenerByPort[listener.localPort] = entry
        immediate.add { session.onListening(action.id, listener.localPort, now()) }
    }

    private fun connect(action: SessionAction.Connect) {
        if (closingAll) return
        val remote = Ipv4Address.parse(action.host)
        if (remote == null) {
            immediate.add {
                session.onIoError(action.id, "${action.channel.label}连接失败：${action.host} 不是 IPv4 地址", now())
            }
            return
        }
        val socket = stack.connectTcp(remote, action.port)
        if (socket == null) {
            immediate.add {
                session.onIoError(action.id, "连接 ${action.host}:${action.port} 失败：临时端口用完或参数非法", now())
            }
            return
        }
        val conn = Conn(action.id, socket, action.channel, passive = false)
        conn.connectDeadline = now() + options.connectTimeoutMillis
        conns[conn.id] = conn
        bySocket[socket] = conn
    }

    private fun write(action: SessionAction.Write) {
        val conn = conns[action.id] ?: return
        if (conn.closeRequested || !conn.socket.acceptsWrites) return
        conn.append(action.bytes)
        flush(conn)
        if (conn.pendingBytes <= options.writeBacklogBytes) return
        // 栈的发送缓冲也满了：边推进栈边等，别把协议线程真的挡死（挡住就没人收 ACK 了）。
        val deadline = now() + options.writeStallMillis
        while (conn.pendingBytes > options.writeBacklogBytes && !abandoned && !session.isEnded) {
            if (!conn.socket.isOpen || conn.closeRequested) return
            if (now() > deadline) {
                val stuck = conn.pendingBytes
                options.log("${conn.channel.label}写不出去（还积压 $stuck 字节），按出错处理")
                fail(conn, "${conn.channel.label}写 ${action.bytes.size} 字节超时（对端不再收数据）")
                return
            }
            pumpOnce()
        }
    }

    private fun openUdp(action: SessionAction.OpenUdp) {
        if (closingAll) return
        val remote = Ipv4Address.parse(action.remoteHost)
        if (remote == null) {
            immediate.add {
                session.onIoError(action.id, "${action.channel.label}开不了：${action.remoteHost} 不是 IPv4 地址", now())
            }
            return
        }
        val socket = stack.openUdp(remote, action.remotePort)
        if (socket == null) {
            immediate.add {
                session.onIoError(action.id, "开 UDP（→ ${action.remoteHost}:${action.remotePort}）失败：临时端口用完", now())
            }
            return
        }
        udps[action.id] = socket
        udpIdBySocket[socket] = action.id
    }

    private fun sendDatagram(action: SessionAction.SendDatagram) {
        val socket = udps[action.id] ?: return
        if (!socket.send(action.bytes)) {
            options.log("发 UDP 数据报失败（${action.bytes.size} 字节），已丢弃")
        }
    }

    private fun closeEndpoint(id: Int) {
        listeners.remove(id)?.let {
            listenerByPort.remove(it.listener.localPort)
            it.listener.close()
            return
        }
        udps.remove(id)?.let { socket ->
            udpIdBySocket.remove(socket)
            socket.close()
            return
        }
        val conn = conns[id] ?: return
        conn.closeRequested = true
        if (conn.pendingBytes > 0) {
            // 还有没交给栈的数据：先发完再 FIN，否则会话最后那几帧会丢。
            conn.closeAfterDrain = true
            flush(conn)
        } else {
            finishConn(conn)
        }
    }

    // ---------------------------------------------------------------- 收发推进

    /** 把链路来的包喂给栈，直到取空或到达本轮上限。 */
    private fun pumpLink() {
        if (linkClosed) return
        var handled = 0
        while (handled < MAX_PACKETS_PER_PUMP) {
            val n = port.receive(inboundBuffer, 0, inboundBuffer.size)
            if (n < 0) {
                linkClosed = true
                options.log("链路已关闭，不再收包")
                reportLinkClosed()
                return
            }
            if (n == 0) return
            stack.onPacket(inboundBuffer, 0, n)
            handled++
        }
    }

    /**
     * 链路没了（NCM 拔掉、USB 掉线、隧道被关）：跟 TUN 被撤销时一样，把每一处还在用的端点都按出错上报，
     * 让会话按协议收尾。**必须报**，否则执行器会一直空转到调用方来 [stop]。
     */
    private fun reportLinkClosed() {
        if (conns.isEmpty() && listeners.isEmpty() && udps.isEmpty()) {
            options.log("链路关闭时没有任何端点，等调用方 stop")
            return
        }
        for (conn in conns.values.toList()) fail(conn, "${conn.channel.label}所在链路已关闭")
        for (entry in listeners.values.toList()) {
            post(Input.Failed(entry.action.id, "${entry.action.channel.label}所在链路已关闭，监听不可用"))
        }
        for (id in udps.keys.toList()) post(Input.Failed(id, "UDP 保活所在链路已关闭"))
    }

    /** 把每条连接里还没交给栈的数据尽量推进去。 */
    private fun flushAll() {
        if (conns.isEmpty()) return
        for (conn in conns.values.toList()) flush(conn)
    }

    private fun flush(conn: Conn) {
        while (true) {
            val chunk = conn.pending.firstOrNull() ?: break
            val accepted = conn.socket.write(chunk, conn.offset, chunk.size - conn.offset)
            if (accepted <= 0) return
            conn.offset += accepted
            conn.pendingBytes -= accepted
            if (conn.offset >= chunk.size) {
                conn.pending.removeFirst()
                conn.offset = 0
            }
        }
        if (conn.closeAfterDrain && conn.pendingBytes == 0) finishConn(conn)
    }

    private fun tickIfDue() {
        val now = now()
        if (now - lastTickAt < options.tickIntervalMillis) return
        lastTickAt = now
        stack.tick()
        if (conns.isEmpty()) return
        for (conn in conns.values.toList()) {
            if (conn.passive || conn.closeRequested || conn.socket.isConnected) continue
            if (now >= conn.connectDeadline) fail(conn, "连接 ${conn.socket.remoteText}:${conn.socket.remotePort} 超时")
        }
    }

    /** 客户端场景下推进一次栈（写阻塞时用）。 */
    private fun pumpOnce() {
        pumpLink()
        drainAcceptQueues()
        flushAll()
        tickIfDue()
        try {
            Thread.sleep(PUMP_SLEEP_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun drainAcceptQueues() {
        if (listeners.isEmpty()) return
        for (entry in listeners.values.toList()) {
            while (true) {
                val socket = entry.listener.accept() ?: break
                if (bySocket.containsKey(socket)) continue
                if (!socket.isOpen) continue
                if (socket.isConnected) {
                    adopt(entry, socket)
                } else {
                    // 握手还没完成：先留住（不让监听队列卡住），下一轮再看。
                    deferred.add(socket)
                }
            }
        }
        if (deferred.isEmpty()) return
        val iterator = deferred.iterator()
        while (iterator.hasNext()) {
            val socket = iterator.next()
            if (bySocket.containsKey(socket)) {
                iterator.remove()
                continue
            }
            val entry = listenerByPort[socket.localPort]
            when {
                !socket.isOpen || entry == null -> iterator.remove()
                socket.isConnected -> {
                    adopt(entry, socket)
                    iterator.remove()
                }
            }
        }
    }

    /** 登记一条被动连接并告诉会话。 */
    private fun adopt(entry: ListenerEntry, socket: TcpSocket) {
        val conn = Conn(entry.action.acceptId, socket, entry.action.channel, passive = true)
        conns[conn.id] = conn
        bySocket[socket] = conn
        post(Input.Accepted(conn.id, socket.remoteText))
    }

    /** 上报写/连接失败并关闭连接。 */
    private fun fail(conn: Conn, message: String) {
        if (conn.closeRequested) return
        conn.closeRequested = true
        conns.remove(conn.id)
        bySocket.remove(conn.socket)
        conn.socket.abort()
        post(Input.Failed(conn.id, message))
    }

    private fun finishConn(conn: Conn) {
        conn.closeRequested = true
        conns.remove(conn.id)
        bySocket.remove(conn.socket)
        conn.socket.close()
    }

    private fun post(input: Input) {
        if (abandoned || session.isEnded) return
        queue.add(input)
    }

    // ---------------------------------------------------------------- 栈的回调（都在协议线程上）

    private val tcpHandler = object : TcpHandler {
        override fun onConnected(socket: TcpSocket) {
            val existing = bySocket[socket]
            if (existing != null) {
                if (!existing.passive) {
                    existing.connectDeadline = 0
                    post(Input.Connected(existing.id))
                }
                return
            }
            // 被动连接：第三个 ACK 到了，accept 队列里可能还没被取走。先登记，紧接着的数据才不会丢。
            val entry = listenerByPort[socket.localPort] ?: run {
                options.log("端口 ${socket.localPort} 上没有监听，忽略连进来的连接")
                return
            }
            adopt(entry, socket)
        }

        override fun onData(socket: TcpSocket, data: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            val conn = bySocket[socket] ?: return
            if (conn.closeRequested) return
            post(Input.Data(conn.id, data.copyOfRange(offset, offset + length)))
        }

        override fun onEof(socket: TcpSocket) {
            val conn = bySocket[socket] ?: return
            if (conn.closeRequested || conn.eofReported) return
            conn.eofReported = true
            post(Input.Closed(conn.id))
        }

        override fun onClosed(socket: TcpSocket, reason: CloseReason) {
            val conn = bySocket.remove(socket) ?: return
            conns.remove(conn.id)
            if (conn.closeRequested) return
            if (conn.eofReported) return
            when (reason) {
                CloseReason.LOCAL_CLOSE, CloseReason.STACK_CLOSED -> post(Input.Closed(conn.id))
                CloseReason.RESET -> post(Input.Failed(conn.id, "${conn.channel.label}被对端复位"))
                CloseReason.TIMEOUT -> post(Input.Failed(conn.id, "${conn.channel.label}超时：对端一直不回应"))
                CloseReason.ABORTED -> post(Input.Failed(conn.id, "${conn.channel.label}已复位"))
            }
        }
    }

    private val datagramListener = IpStack.Listener { socket, data, offset, length ->
        val id = udpIdBySocket[socket] ?: return@Listener
        if (length <= 0) return@Listener
        post(Input.Datagram(id, data.copyOfRange(offset, offset + length)))
    }

    // ---------------------------------------------------------------- 收尾

    private fun closeEverything() {
        closingAll = true
        for (entry in listeners.values) {
            listenerByPort.remove(entry.listener.localPort)
            entry.listener.close()
        }
        listeners.clear()
        for (conn in conns.values) {
            conn.closeRequested = true
            conn.socket.close()
        }
        conns.clear()
        bySocket.clear()
        deferred.clear()
        for (socket in udps.values) socket.close()
        udps.clear()
        udpIdBySocket.clear()
        if (::stack.isInitialized) stack.close()
    }

    // ---------------------------------------------------------------- 工具

    private fun now(): Long = System.nanoTime() / 1_000_000L

    private fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")

    private companion object {
        const val DEFAULT_MTU = 1400

        /** 一轮最多处理多少个链路包，免得一直有包收、会话动作排不上。 */
        const val MAX_PACKETS_PER_PUMP = 64

        /** 写阻塞时每次推进之间歇多久（毫秒）：让出 CPU，同时保持 ACK 处理及时。 */
        const val PUMP_SLEEP_MS = 2L

        /** 端口 0 的监听从这里开始挑，避开栈自己的临时端口段（49152 起）。 */
        const val FIRST_LISTEN_PORT = 40000
        const val LAST_LISTEN_PORT = 48999
        const val EPHEMERAL_LISTEN_PORTS = LAST_LISTEN_PORT - FIRST_LISTEN_PORT + 1

        val nextListenPort = AtomicInteger()
    }
}
