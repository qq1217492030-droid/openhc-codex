package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.platform.net.IpStackTunnel
import io.github.gcbond.openhc.platform.net.RelayWire as Wire
import io.github.gcbond.openhc.platform.usb.*
import java.io.*
import java.net.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*
import kotlin.concurrent.thread

internal class RelayTarget(val ip: Inet4Address, val fingerprint: String, val code: String)

internal class RelayClient(private val target: RelayTarget, private val port: Int = Wire.PORT) {
    private val raw = Socket()
    val tunnel = IpStackTunnel()
    @Volatile private var stopped = false

    fun stop() {
        stopped = true
        tunnel.close()
        runCatching { raw.close() }
    }

    fun start(info: ByteArray, status: (String) -> Unit, state: (WiredState) -> Unit) =
        thread(name = "OpenHC-RelayClient") {
            var error = "中继已断开"
            var phase = "连接热点地址"
            try {
                status("正在连接中继 ${target.ip.hostAddress}")
                connectPinned(raw, target, port).use { socket ->
                    phase = "验证中继连接码"
                    val input = DataInputStream(BufferedInputStream(socket.inputStream))
                    val output = DataOutputStream(socket.outputStream)
                    output.writeInt(Wire.HELLO)
                    output.writeUTF(target.code)
                    output.writeInt(info.size)
                    output.write(info)
                    check(input.readInt() == Wire.HELLO)
                    phase = "转发 USB 数据"
                    thread(name = "OpenHC-RelaySend") {
                        val packet = ByteArray(Wire.MAX_PACKET)
                        val writer = Wire.Writer(output)
                        var last = System.nanoTime()
                        try {
                            while (!stopped) {
                                val n = tunnel.read(packet, 0, packet.size)
                                if (n < 0) break
                                if (n > 0) {
                                    writer.send(packet, n)
                                    last = System.nanoTime()
                                } else if (System.nanoTime() - last > 3000000000L) {
                                    output.writeInt(Wire.HEARTBEAT)
                                    last = System.nanoTime()
                                }
                            }
                        } catch (_: Exception) {
                            runCatching { raw.close() }
                        }
                    }
                    val packet = ByteArray(Wire.MAX_PACKET)
                    while (!stopped) {
                        when (val n = input.readInt()) {
                            Wire.HEARTBEAT -> continue
                            Wire.READY -> {
                                status("中继已连接 · 请把华为手机接到备用设备的 OTG 口")
                                state(WiredState.WaitingForPhone)
                            }
                            Wire.DEBUGGING -> state(WiredState.UsbDebuggingOn)
                            Wire.USB_PERMISSION, Wire.NCM_PERMISSION -> {
                                status("在备用设备上允许 USB 访问")
                                state(WiredState.WaitingForUsbPermission(
                                    if (n == Wire.USB_PERMISSION) UsbStage.PHONE else UsbStage.USB_NETWORK))
                            }
                            Wire.SWITCHING -> {
                                status("中继已发送连接信息 · 请在华为手机上确认")
                                state(WiredState.WaitingForPhoneSwitch(false))
                            }
                            Wire.NETWORK -> state(WiredState.OpeningNetwork)
                            Wire.FAILED -> throw IOException("备用设备 USB · ${input.readUTF().take(100)}")
                            else -> {
                                Wire.readPacket(input, n, packet)
                                tunnel.write(packet, 0, n)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                error = "中继$phase · ${e.javaClass.simpleName} ${e.message.orEmpty().take(130)}"
            } finally {
                val wasStopped = stopped
                state(WiredState.Ended(if (wasStopped) WiredEndReason.STOPPED else WiredEndReason.ERROR, false, error))
                stop()
            }
        }
}

internal fun connectPinned(raw: Socket, target: RelayTarget, port: Int): SSLSocket {
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            throw CertificateException()
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (chain.isEmpty() || Wire.fingerprint(chain[0]) != target.fingerprint)
                throw CertificateException("设备指纹不匹配")
        }
    }
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    raw.connect(InetSocketAddress(target.ip, port), 6500)
    raw.tcpNoDelay = true
    return (context.socketFactory.createSocket(raw, target.ip.hostAddress, port, true) as SSLSocket).apply {
        enabledProtocols = arrayOf("TLSv1.2")
        soTimeout = 15000
        startHandshake()
    }
}
