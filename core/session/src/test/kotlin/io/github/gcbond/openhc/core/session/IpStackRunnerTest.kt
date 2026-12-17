package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.iplink.CloseReason
import io.github.gcbond.openhc.core.iplink.IpPacketPort
import io.github.gcbond.openhc.core.iplink.IpStack
import io.github.gcbond.openhc.core.iplink.Ipv4
import io.github.gcbond.openhc.core.iplink.Ipv4Address
import io.github.gcbond.openhc.core.iplink.TcpHandler
import io.github.gcbond.openhc.core.iplink.TcpSocket
import io.github.gcbond.openhc.core.iplink.UdpDatagram
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 用户态执行器（[IpStackRunner]）的收发、监听、连接、UDP、关闭。
 *
 * 对端是一台用同一套 `IpStack` 搭的"手机"（[PhoneLink]），两个栈之间用一个队列对连，
 * 不经过内核——这样才能在没有 TUN 的机器上把整条链路跑起来。
 */
class IpStackRunnerTest {

    /** 按脚本回应的会话；记下每次调用和调用所在的线程。 */
    private class ScriptedSession : SessionLogic {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val threads: MutableSet<String> = Collections.synchronizedSet(HashSet())
        @Volatile var ended = false
        var onStart: () -> List<SessionOutput> = { emptyList() }
        var onListen: (Int, Int) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onAccept: (Int, String) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onConnect: (Int) -> List<SessionOutput> = { emptyList() }
        var onBytes: (Int, ByteArray) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onPacket: (Int, ByteArray) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onEof: (Int) -> List<SessionOutput> = { emptyList() }
        var onError: (Int, String) -> List<SessionOutput> = { _, _ -> end() }
        var onStop: () -> List<SessionOutput> = { end() }

        fun end(vararg before: SessionOutput): List<SessionOutput> =
            before.toList() + SessionEvent.Ended(EndReason.LocalStop)

        private fun <T : List<SessionOutput>> record(call: String, outputs: () -> T): List<SessionOutput> {
            if (ended) return emptyList()
            calls += call
            threads += Thread.currentThread().name
            val out = outputs()
            if (out.any { it is SessionEvent.Ended }) ended = true
            return out
        }

        override val nextTickAtMillis: Long? get() = null
        override val isEnded: Boolean get() = ended
        override fun start(nowMillis: Long) = record("start") { onStart() }
        override fun onListening(id: Int, port: Int, nowMillis: Long) = record("listening $id") { onListen(id, port) }
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long) =
            record("accepted $id $remoteHost") { onAccept(id, remoteHost) }

        override fun onConnected(id: Int, nowMillis: Long) = record("connected $id") { onConnect(id) }
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
            record("data $id") { onBytes(id, data.copyOfRange(offset, offset + length)) }

        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
            record("datagram $id ${String(data, offset, length, Charsets.UTF_8)}") {
                onPacket(id, data.copyOfRange(offset, offset + length))
            }

        override fun onClosed(id: Int, nowMillis: Long) = record("closed $id") { onEof(id) }
        override fun onIoError(id: Int, message: String, nowMillis: Long) = record("error $id") { onError(id, message) }
        override fun onTick(nowMillis: Long) = record("tick") { emptyList() }
        override fun stop(nowMillis: Long) = record("stop") { onStop() }
    }

    /**
     * 站在手机那一侧的链路：一个 [IpPacketPort]（车机执行器从这里收发）+ 一个对打的 [IpStack]。
     *
     * 手机栈只在泵线程上碰（它和车机栈一样不是线程安全的），测试线程要操作它一律经 [submit]。
     * TCP 包进手机栈；不是 TCP 的包（UDP 等）放进 [udpIn]，由测试自己检查——省得给手机也配一套 UDP 端点。
     */
    private class PhoneLink {
        val car = Ipv4Address.parse("192.168.66.150")!!
        val phone = Ipv4Address.parse("192.168.66.100")!!

        /** 手机 → 车机：手机栈发出的包，等车机执行器来取。 */
        private val toCar = LinkedBlockingQueue<ByteArray>()

        /** 车机 → 手机：车机栈发出的包，等泵线程交给手机栈。 */
        private val toPhone = LinkedBlockingQueue<ByteArray>()

        private val tasks = LinkedBlockingQueue<() -> Unit>()

        /** 车机发出的、不是 TCP 的包，测试用。 */
        val udpIn = LinkedBlockingQueue<ByteArray>()

        private val listeners = ArrayList<io.github.gcbond.openhc.core.iplink.TcpListener>()

        /** 手机还没交给栈的待发数据（只在泵线程上动）：栈的发送缓冲满了就排着，下一轮再试。 */
        private class Pending(val socket: TcpSocket, val data: ByteArray) {
            var offset = 0
        }

        private val pending = ArrayList<Pending>()

        @Volatile
        private var running = true

        @Volatile
        var connected = 0

        @Volatile
        var eofCount = 0

        @Volatile
        var closedCount = 0

        private val text = StringBuilder()
        private val textLock = Any()

        private var pump: Thread? = null

        val stack = IpStack(
            localAddress = phone,
            mtu = 1400,
            sink = { packet, length ->
                toCar.offer(packet.copyOf(length))
                true
            },
            listener = { _, _, _, _ -> },
            tcpHandler = object : TcpHandler {
                override fun onConnected(socket: TcpSocket) {
                    connected++
                }

                override fun onData(socket: TcpSocket, data: ByteArray, offset: Int, length: Int) {
                    synchronized(textLock) { text.append(String(data, offset, length, Charsets.UTF_8)) }
                }

                override fun onEof(socket: TcpSocket) {
                    eofCount++
                }

                override fun onClosed(socket: TcpSocket, reason: CloseReason) {
                    closedCount++
                }
            },
            clockSource = { System.nanoTime() / 1_000_000 },
        )

        /** 车机执行器用的那一头。 */
        val port = object : IpPacketPort {
            override fun receive(buffer: ByteArray, offset: Int, maxLength: Int): Int {
                if (portClosed) return -1
                val packet = toCar.poll() ?: return 0
                if (packet.size > maxLength) return 0
                System.arraycopy(packet, 0, buffer, offset, packet.size)
                return packet.size
            }

            override fun send(packet: ByteArray, length: Int): Boolean = toPhone.offer(packet.copyOf(length))
        }

        /** 模拟链路断开（NCM 拔掉）：之后 [port] 的 receive 返回负数。 */
        @Volatile
        private var portClosed = false

        fun closePort() {
            portClosed = true
        }

        fun start() {
            val thread = Thread({ loop() }, "test-phone")
            thread.isDaemon = true
            pump = thread
            thread.start()
        }

        fun stop() {
            running = false
            pump?.join(2_000)
        }

        private fun loop() {
            while (running) {
                var busy = false
                while (true) {
                    val packet = toPhone.poll() ?: break
                    busy = true
                    if (Ipv4.protocol(packet, 0) == Ipv4.PROTOCOL_TCP) {
                        stack.onPacket(packet, 0, packet.size)
                    } else {
                        udpIn.offer(packet)
                    }
                }
                stack.tick()
                if (pending.isNotEmpty()) {
                    busy = true
                    val iterator = pending.iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        val accepted = entry.socket.write(entry.data, entry.offset, entry.data.size - entry.offset)
                        if (accepted > 0) entry.offset += accepted
                        if (entry.offset >= entry.data.size) iterator.remove()
                    }
                }
                while (true) {
                    val task = tasks.poll() ?: break
                    busy = true
                    task()
                }
                for (listener in listeners) {
                    while (true) {
                        listener.accept() ?: break
                    }
                }
                if (!busy) Thread.sleep(1)
            }
        }

        /** 在泵线程上执行。 */
        fun submit(task: () -> Unit) {
            tasks.offer(task)
        }

        /** 在泵线程上开监听，等到真的开好才返回（否则车机连过来会吃 RST）。 */
        fun listen(port: Int) {
            val latch = CountDownLatch(1)
            submit {
                stack.listenTcp(port, 4)?.let { listeners += it }
                latch.countDown()
            }
            assertTrue(latch.await(3, TimeUnit.SECONDS), "手机侧监听没开起来")
        }

        fun connect(port: Int): TcpSocket {
            var socket: TcpSocket? = null
            val latch = CountDownLatch(1)
            submit {
                socket = stack.connectTcp(car, port)
                latch.countDown()
            }
            assertTrue(latch.await(3, TimeUnit.SECONDS), "手机侧发起连接超时")
            return socket!!
        }

        fun write(socket: TcpSocket, data: ByteArray) = submit { pending += Pending(socket, data) }

        fun close(socket: TcpSocket) = submit { socket.close() }

        fun receivedText(): String = synchronized(textLock) { text.toString() }

        fun awaitText(expected: String) = awaitTrue("收到 \"$expected\"") { receivedText() == expected }

        fun awaitTrue(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!condition()) {
                if (System.nanoTime() > deadline) throw AssertionError("等不到：$what")
                Thread.sleep(5)
            }
        }

        /** 自己往车机塞一个包（测试手工造 UDP 报文用）。 */
        fun injectToCar(packet: ByteArray) = toCar.offer(packet)

        /** 做一个「手机 → 车机」的 UDP 报文。 */
        fun udpPacket(sourcePort: Int, destinationPort: Int, payload: ByteArray): ByteArray {
            val segmentAt = Ipv4.MIN_HEADER_LENGTH
            val segmentLength = UdpDatagram.HEADER_LENGTH + payload.size
            val packet = ByteArray(segmentAt + segmentLength)
            UdpDatagram.writeHeader(packet, segmentAt, sourcePort, destinationPort, payload.size)
            System.arraycopy(payload, 0, packet, segmentAt + UdpDatagram.HEADER_LENGTH, payload.size)
            Ipv4.writeHeader(
                out = packet,
                payloadOffset = segmentAt,
                payloadLength = segmentLength,
                protocol = Ipv4.PROTOCOL_UDP,
                source = phone,
                destination = car,
                identification = 7,
            )
            UdpDatagram.writeChecksum(packet, 0, segmentAt, segmentLength)
            return packet
        }
    }

    private val prefix = "ipstack-test-${COUNTER.incrementAndGet()}"
    private val runners = ArrayList<IpStackRunner>()
    private val phones = ArrayList<PhoneLink>()
    private val events: MutableList<SessionEvent> = Collections.synchronizedList(ArrayList())

    private fun phone(): PhoneLink = PhoneLink().also {
        phones += it
        it.start()
    }

    private fun runner(session: SessionLogic, link: PhoneLink, options: IpStackRunner.Options = IpStackRunner.Options(threadName = prefix)) =
        IpStackRunner(session, link.port, link.car, { events += it }, options).also {
            runners += it
            it.start()
        }

    @AfterTest
    fun cleanUp() {
        for (r in runners) r.close()
        for (p in phones) p.stop()
        assertTrue(runners.all { it.isTerminated })
        assertNoThreadsLeft()
    }

    private fun assertNoThreadsLeft() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            val alive = Thread.getAllStackTraces().keys.filter { it.name.startsWith(prefix) && it.isAlive }
            if (alive.isEmpty()) return
            if (System.nanoTime() > deadline) throw AssertionError("线程没有退出: ${alive.map { it.name }}")
            Thread.sleep(20)
        }
    }

    private fun ByteArray.text(): String = String(this, Charsets.UTF_8)

    @Test
    fun listensAcceptsEchoesAndEndsOnPeerClose() {
        val link = phone()
        val session = ScriptedSession()
        val port = AtomicInteger()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "192.168.66.150", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            listOf(SessionEvent.ControlListening(p))
        }
        session.onAccept = { id, _ -> listOf(SessionAction.Write(id, "hello".toByteArray())) }
        session.onBytes = { id, data -> listOf(SessionAction.Write(id, data)) }
        session.onEof = { id -> session.end(SessionAction.Close(id), SessionAction.Close(1)) }
        val runner = runner(session, link)

        link.awaitTrue("监听开好") { port.get() != 0 }
        val client = link.connect(port.get())
        link.awaitText("hello")
        link.write(client, "ping".toByteArray())
        link.awaitText("helloping")
        // 在协议线程上执行的任务：动作照样执行。
        runner.submit { listOf(SessionAction.Write(2, "task".toByteArray())) }
        link.awaitText("hellopingtask")
        link.close(client)
        assertTrue(runner.awaitTermination(5_000))
        assertNull(runner.failure)
        assertEquals(listOf("start", "listening 1", "accepted 2 192.168.66.100", "data 2", "closed 2"), session.calls)
        assertEquals(setOf(prefix), session.threads, "会话的方法都在协议线程上调用")
        assertTrue(events.first() is SessionEvent.ControlListening)
        assertTrue(events.last() is SessionEvent.Ended)
    }

    @Test
    fun connectsWritesAndClosesOnLocalStop() {
        val link = phone()
        link.listen(PHONE_PORT)
        val session = ScriptedSession()
        session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "192.168.66.100", PHONE_PORT)) }
        session.onConnect = { id -> listOf(SessionAction.Write(id, "hi".toByteArray())) }
        session.onStop = { session.end(SessionAction.Write(1, "bye".toByteArray()), SessionAction.Close(1)) }
        val runner = runner(session, link)

        link.awaitTrue("手机接受连接") { link.connected == 1 }
        link.awaitText("hi")
        runner.close()
        assertTrue(runner.isTerminated)
        link.awaitText("hibye")
        link.awaitTrue("车机关了连接") { link.eofCount == 1 }
        assertEquals(listOf("start", "connected 1", "stop"), session.calls)
    }

    @Test
    fun udpSendsAndReceivesDatagrams() {
        val link = phone()
        val session = ScriptedSession()
        session.onStart = {
            listOf(
                SessionAction.OpenUdp(1, SessionChannel.KEEPALIVE, "192.168.66.150", "192.168.66.100", PHONE_UDP_PORT),
                SessionAction.SendDatagram(1, "ka".toByteArray()),
            )
        }
        session.onPacket = { id, _ -> session.end(SessionAction.Close(id)) }
        val runner = runner(session, link)

        // 车机发出的数据报：目的端口是手机端口，源端口是栈自己挑的临时端口。
        val sent = link.udpIn.poll(5, TimeUnit.SECONDS)
        assertTrue(sent != null, "等不到车机发的 UDP")
        val segmentAt = Ipv4.MIN_HEADER_LENGTH
        val sourcePort = ((sent!![segmentAt].toInt() and 0xFF) shl 8) or (sent[segmentAt + 1].toInt() and 0xFF)
        val destinationPort = ((sent[segmentAt + 2].toInt() and 0xFF) shl 8) or (sent[segmentAt + 3].toInt() and 0xFF)
        assertEquals(PHONE_UDP_PORT, destinationPort)
        assertEquals("ka", sent.copyOfRange(segmentAt + UdpDatagram.HEADER_LENGTH, sent.size).text())

        link.injectToCar(link.udpPacket(PHONE_UDP_PORT, sourcePort, "pong".toByteArray()))
        assertTrue(runner.awaitTermination(5_000))
        assertEquals(listOf("start", "datagram 1 pong"), session.calls)
    }

    @Test
    fun connectFailureIsReportedToTheSession() {
        val link = phone()
        val session = ScriptedSession()
        val error = java.util.concurrent.atomic.AtomicReference<String>()
        session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.HISIGHT_CONTROL, "192.168.66.100", NOBODY_PORT)) }
        session.onError = { _, message ->
            error.set(message)
            session.end()
        }
        val runner = runner(session, link)
        assertTrue(runner.awaitTermination(5_000))
        assertEquals(listOf("start", "error 1"), session.calls)
        assertTrue(error.get()!!.contains("复位"), error.get()!!)
    }

    @Test
    fun listenFailureIsReportedToTheSession() {
        val link = phone()
        val session = ScriptedSession()
        session.onStart = {
            listOf(
                SessionAction.Listen(1, SessionChannel.CONTROL, "192.168.66.150", TAKEN_PORT, 2),
                SessionAction.Listen(3, SessionChannel.AUTH, "192.168.66.150", TAKEN_PORT, 4),
            )
        }
        session.onError = { _, _ -> session.end() }
        runner(session, link).let { assertTrue(it.awaitTermination(5_000)) }
        assertEquals(listOf("start", "listening 1", "error 3"), session.calls)
    }

    /** 链路断了（收包返回负数）：已经建立的连接要按出错上报，不能让执行器空转。 */
    @Test
    fun linkClosedIsReportedAndEndsTheSession() {
        val link = phone()
        val session = ScriptedSession()
        val port = AtomicInteger()
        val error = java.util.concurrent.atomic.AtomicReference<String>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "192.168.66.150", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onError = { _, message ->
            error.set(message)
            session.end()
        }
        val runner = runner(session, link)
        link.awaitTrue("监听开好") { port.get() != 0 }
        link.connect(port.get())
        link.awaitTrue("手机连上") { link.connected == 1 }
        link.awaitTrue("车机这边也建好连接") { session.calls.any { it.startsWith("accepted") } }
        link.closePort()
        assertTrue(runner.awaitTermination(5_000))
        assertTrue(error.get()!!.contains("链路已关闭"), error.get()!!)
    }

    /** 大块数据传输：验证按序、不丢、不被发送缓冲卡死。 */
    @Test
    fun largeTransferArrivesInOrder() {
        val link = phone()
        val total = 512 * 1024
        val session = ScriptedSession()
        val port = AtomicInteger()
        var received = 0
        var mismatch = -1
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.VIDEO, "192.168.66.150", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onBytes = { _, data ->
            for (b in data) {
                if (mismatch < 0 && b != (received % 251).toByte()) mismatch = received
                received++
            }
            emptyList()
        }
        session.onEof = { session.end() }
        val runner = runner(session, link)

        link.awaitTrue("监听开好") { port.get() != 0 }
        val client = link.connect(port.get())
        var sent = 0
        while (sent < total) {
            val chunk = ByteArray(minOf(10_000, total - sent))
            for (i in chunk.indices) chunk[i] = ((sent + i) % 251).toByte()
            link.write(client, chunk)
            sent += chunk.size
        }
        link.awaitTrue("车机收完 $total 字节", timeoutMs = 15_000) { received >= total }
        link.close(client)
        assertTrue(runner.awaitTermination(10_000))
        assertEquals(total, received)
        assertEquals(-1, mismatch, "第 $mismatch 字节内容不对")
    }

    private companion object {
        val COUNTER = AtomicInteger()
        const val PHONE_PORT = 45000
        const val NOBODY_PORT = 45001
        const val TAKEN_PORT = 45002
        const val PHONE_UDP_PORT = 9500
    }
}
