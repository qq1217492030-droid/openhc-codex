package io.github.gcbond.openhc.platform.net

import java.io.DataInputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate

/** Only carries the isolated USB link, never forwards to the host's network. */
object RelayWire {
    const val PORT = 39861
    const val HELLO = 0x48435231 // HCR1
    const val MAX_PACKET = 4096
    const val READY = 0
    const val USB_PERMISSION = -1
    const val SWITCHING = -2
    const val NETWORK = -3
    const val FAILED = -4
    const val DEBUGGING = -5
    const val NCM_PERMISSION = -6
    const val HEARTBEAT = -7

    fun address(text: String): Inet4Address {
        val parts = text.split('.')
        require(parts.size == 4)
        val bytes = parts.map {
            require(it.length in 1..3 && it.all { c -> c in '0'..'9' } && it.toInt() in 0..255)
            it.toInt().toByte()
        }.toByteArray()
        return (InetAddress.getByAddress(bytes) as Inet4Address).also { require(it.isSiteLocalAddress) }
    }

    fun fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return BigInteger(1, digest).mod(BigInteger.TEN.pow(20)).toString().padStart(20, '0')
    }

    fun readPacket(input: DataInputStream, size: Int, buffer: ByteArray) {
        require(size in 20..MAX_PACKET)
        input.readFully(buffer, 0, size)
        validate(buffer, size)
    }

    private fun validate(buffer: ByteArray, size: Int) {
        require(size in 20..MAX_PACKET && size <= buffer.size)
        require(buffer[0].toInt() ushr 4 == 4)
        require((buffer[2].toInt() and 255) * 256 + (buffer[3].toInt() and 255) == size)
    }

    /** One write per framed packet to avoid a separate TLS record for the header. */
    class Writer(private val output: OutputStream) {
        private val frame = ByteArray(MAX_PACKET + 4)
        fun send(buffer: ByteArray, size: Int) {
            validate(buffer, size)
            frame[2] = (size ushr 8).toByte()
            frame[3] = size.toByte()
            System.arraycopy(buffer, 0, frame, 4, size)
            output.write(frame, 0, size + 4)
        }
    }
}
