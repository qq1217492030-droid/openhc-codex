package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.platform.net.RelayWire as Wire
import io.github.gcbond.openhc.platform.usb.WiredState
import java.io.*
import java.net.*
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import kotlin.test.*

class RelayClientTest {
    @Test fun acceptsOnlyPrivateLiteralAddresses() {
        assertEquals("192.168.42.1", Wire.address("192.168.42.1").hostAddress)
        for (bad in listOf("10.0.0.256", "example.org", "8.8.8.8", "127.0.0.1", "10.0.3")) {
            assertFailsWith<IllegalArgumentException> { Wire.address(bad) }
        }
    }

    @Test fun tlsLoopbackExchangesCarInfoAndBothPacketDirections() {
        val temp = Files.createTempDirectory("relay-test").toFile()
        val key = File(temp, "ephemeral.p12")
        try {
            val tool = File(System.getProperty("java.home"), "bin/keytool")
            val proc = ProcessBuilder(tool.path, "-genkeypair", "-keyalg", "RSA", "-keysize", "2048",
                "-alias", "test", "-dname", "CN=loopback", "-storetype", "PKCS12",
                "-keystore", key.path, "-storepass", "testonly", "-validity", "1").redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), log)
            val pass = "testonly".toCharArray()
            val store = KeyStore.getInstance("PKCS12").apply { key.inputStream().use { load(it, pass) } }
            val pin = Wire.fingerprint(store.getCertificate("test") as X509Certificate)
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, pass) }
            val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
            val ip = InetAddress.getByName("127.0.0.1") as Inet4Address
            tls.serverSocketFactory.createServerSocket(0, 1, ip).use { server ->
                server.soTimeout = 5000
                val states = LinkedBlockingQueue<WiredState>()
                val client = RelayClient(RelayTarget(ip, pin, "321654"), server.localPort)
                val info = byteArrayOf(4, 6, 8)
                val worker = client.start(info, {}, { states.add(it) })
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = DataInputStream(socket.inputStream)
                        val output = DataOutputStream(socket.outputStream)
                        assertEquals(Wire.HELLO, input.readInt())
                        assertEquals("321654", input.readUTF())
                        assertEquals(info.size, input.readInt())
                        assertContentEquals(info, ByteArray(info.size).also(input::readFully))
                        output.writeInt(Wire.HELLO)
                        output.writeInt(Wire.READY)
                        assertEquals(WiredState.WaitingForPhone, states.poll(5, TimeUnit.SECONDS))
                        val packet = ByteArray(1400) { it.toByte() }.apply { this[0] = 0x45; this[2] = 5; this[3] = 120 }
                        assertTrue(client.tunnel.send(packet, packet.size))
                        val received = ByteArray(1400)
                        Wire.readPacket(input, input.readInt(), received)
                        assertContentEquals(packet, received)
                        Wire.Writer(output).send(packet, packet.size)
                        output.writeInt(Wire.NETWORK)
                        assertEquals(WiredState.OpeningNetwork, states.poll(5, TimeUnit.SECONDS))
                        received.fill(0)
                        assertEquals(packet.size, client.tunnel.receive(received, 0, received.size))
                        assertContentEquals(packet, received)
                        output.writeInt(Wire.FAILED)
                        output.writeUTF("PHONE_UNPLUGGED")
                        assertTrue((states.poll(5, TimeUnit.SECONDS) as WiredState.Ended).detail!!.contains("PHONE_UNPLUGGED"))
                    }
                } finally {
                    client.stop()
                    worker.join(5000)
                    assertFalse(worker.isAlive)
                }
            }
        } finally {
            key.delete()
            temp.delete()
        }
    }
}
