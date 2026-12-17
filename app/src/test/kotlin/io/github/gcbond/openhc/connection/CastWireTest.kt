package io.github.gcbond.openhc.connection

import java.io.*
import kotlin.test.*

class CastWireTest {
    @Test fun partialReadsAndEncoderFlags() {
        val stream = ByteArrayOutputStream()
        val data = DataOutputStream(stream)
        data.writeBytes("OHC1")
        val payload = ByteArray(70001) { it.toByte() }
        for (flags in listOf(8, 2)) {
            data.writeInt(payload.size)
            data.writeInt(flags)
            data.write(payload)
        }
        val input = DataInputStream(object : ByteArrayInputStream(stream.toByteArray()) {
            override fun read(buf: ByteArray, off: Int, len: Int) = super.read(buf, off, minOf(len, 517))
        })
        val request = ByteArrayOutputStream()
        CastWire.authenticate(input, request, "123456")
        assertEquals("OHC1123456", request.toString("US-ASCII"))
        val frame = CastWire.Frame()
        frame.read(input)
        assertTrue(frame.config)
        assertContentEquals(payload, frame.data.copyOf(frame.size))
        frame.read(input)
        assertFalse(frame.config)
        assertEquals(0, input.available())
    }

    @Test fun rejectsMalformedData() {
        val frame = CastWire.Frame()
        for (n in listOf(-1, 0, CastWire.MAX_SIZE + 1)) {
            val buf = ByteArrayOutputStream()
            DataOutputStream(buf).writeInt(n)
            assertFailsWith<IllegalArgumentException> { frame.read(DataInputStream(buf.toByteArray().inputStream())) }
        }
        assertFailsWith<IllegalStateException> {
            CastWire.authenticate(DataInputStream(ByteArray(4).inputStream()), ByteArrayOutputStream(), "123456")
        }
    }
}
