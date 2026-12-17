package io.github.gcbond.openhc.relay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.gcbond.openhc.core.iplink.IpPacketPort
import io.github.gcbond.openhc.platform.net.RelayWire as Wire
import io.github.gcbond.openhc.platform.usb.*
import java.io.*
import java.net.*
import java.security.*
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*
import kotlin.concurrent.thread

internal class RelayServer(private val app: Context, private val address: Inet4Address) : Closeable {
    @Volatile private var closed = false
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var peer: Socket? = null
    @Volatile private var session: WiredSession? = null

    override fun close() {
        closed = true
        runCatching { listener?.close() }
        runCatching { peer?.close() }
        session?.stop()
    }

    private fun keys(): KeyStore {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .build()
            KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        return store
    }

    fun start(show: (String, String?, Boolean) -> Unit) = thread(name = "OpenHC-Relay") {
        var result = "连接已结束"
        try {
            val store = keys()
            val fingerprint = Wire.fingerprint(store.getCertificate(ALIAS) as X509Certificate)
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(store, null) }.keyManagers
            val tls = SSLContext.getInstance("TLS").apply { init(managers, null, null) }
            val code = (100000 + SecureRandom().nextInt(900000)).toString()
            val server = tls.serverSocketFactory.createServerSocket() as SSLServerSocket
            listener = server
            check(!closed)
            server.reuseAddress = true
            server.enabledProtocols = arrayOf("TLSv1.2")
            server.bind(InetSocketAddress(address, Wire.PORT), 1)
            server.soTimeout = 180000
            show("等待车机连接，3 分钟内有效",
                "地址  ${address.hostAddress}\n指纹  ${fingerprint.chunked(4).joinToString(" ")}\n连接码  $code", false)
            val socket = server.accept() as SSLSocket
            peer = socket
            server.close()
            check(!closed && socket.inetAddress.isSiteLocalAddress)
            socket.soTimeout = 15000
            socket.tcpNoDelay = true
            socket.startHandshake()
            val input = DataInputStream(BufferedInputStream(socket.inputStream))
            val output = DataOutputStream(socket.outputStream)
            check(input.readInt() == Wire.HELLO && input.readUTF() == code) { "连接码不匹配，重新开始中继" }
            val size = input.readInt()
            require(size in 1..4096)
            val info = ByteArray(size).also(input::readFully)
            output.writeInt(Wire.HELLO)
            show("局域网已连通。现在用 OTG 接入华为手机，允许 USB 访问。", "", false)
            result = pump(info, input, output) { show(it, null, false) }
        } catch (e: Exception) {
            result = "连接结束 · ${e.javaClass.simpleName} ${e.message.orEmpty()}"
        } finally {
            close()
            show(result, "", true)
        }
    }

    private fun pump(info: ByteArray, input: DataInputStream, output: DataOutputStream, show: (String) -> Unit): String {
        val events = LinkedBlockingQueue<WiredState>()
        val link = AtomicReference<IpPacketPort>()
        val config = WiredSessionConfig(info, InetAddress.getByName("192.168.66.150") as Inet4Address,
            tunnelMode = TunnelMode.USER_STACK)
        val usb = WiredSession(app, config, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) { events.offer(state) }
            override fun onNetworkReady(network: WiredNetwork) { link.set(checkNotNull(network.packetPort)) }
        })
        session = usb
        check(!closed)
        usb.start()
        thread(name = "OpenHC-CarToUsb") {
            val packet = ByteArray(Wire.MAX_PACKET)
            try {
                while (!closed) {
                    val n = input.readInt()
                    if (n == Wire.HEARTBEAT) continue
                    Wire.readPacket(input, n, packet)
                    checkNotNull(link.get()).send(packet.copyOf(n), n)
                }
            } catch (_: Exception) {
                close()
            }
        }
        val packet = ByteArray(Wire.MAX_PACKET)
        val writer = Wire.Writer(output)
        var network: WiredNetwork? = null
        var lastStats = 0L
        var last = System.nanoTime()
        while (!closed) {
            val state = events.poll()
            if (state != null) {
                val tag = when (state) {
                    WiredState.Idle -> continue
                    WiredState.WaitingForPhone -> Wire.READY
                    WiredState.UsbDebuggingOn -> Wire.DEBUGGING
                    is WiredState.WaitingForUsbPermission ->
                        if (state.stage == UsbStage.PHONE) Wire.USB_PERMISSION else Wire.NCM_PERMISSION
                    WiredState.SendingCarInfo, is WiredState.WaitingForPhoneSwitch -> Wire.SWITCHING
                    WiredState.OpeningNetwork -> {
                        show("正在打开华为手机的 NCM 网卡")
                        continue
                    }
                    is WiredState.Connected -> {
                        network = state.network
                        Wire.NETWORK
                    }
                    is WiredState.Ended -> {
                        output.writeInt(Wire.FAILED)
                        output.writeUTF(state.reason.name)
                        return "USB 已结束 · ${state.reason} ${state.detail.orEmpty()}"
                    }
                }
                output.writeInt(tag)
                show(when (tag) {
                    Wire.READY -> "已连车机，等待 OTG 接入华为手机"
                    Wire.DEBUGGING -> "请关闭华为手机的 USB 调试"
                    Wire.USB_PERMISSION, Wire.NCM_PERMISSION -> "请在本机允许 USB 访问"
                    Wire.SWITCHING -> "请在华为手机上确认 HiCar 连接"
                    else -> "USB 网卡已识别，正在转发。请查看车机屏幕"
                })
                continue
            }
            if (network != null && System.nanoTime() - lastStats >= 2000000000L) {
                val stats = network.stats()
                show("NCM 已连接 · 收到手机 ${stats.packetsToTunnel} 包 · 发往手机 ${stats.packetsToPhone} 包")
                lastStats = System.nanoTime()
            }
            val n = link.get()?.receive(packet, 0, packet.size) ?: 0
            if (n > 0) {
                writer.send(packet, n)
                last = System.nanoTime()
            } else {
                if (System.nanoTime() - last > 3000000000L) {
                    output.writeInt(Wire.HEARTBEAT)
                    last = System.nanoTime()
                }
                Thread.sleep(if (link.get() == null) 40L else 2L)
            }
        }
        return "车机已断开，请拔线后重新开始"
    }

    private companion object { const val ALIAS = "openhc-relay" }
}
