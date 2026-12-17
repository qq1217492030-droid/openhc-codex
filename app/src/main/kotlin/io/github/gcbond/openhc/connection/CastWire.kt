package io.github.gcbond.openhc.connection

import java.io.DataInputStream
import java.io.OutputStream

/** Wire format shared with the HarmonyOS sender. One frame may span many TLS records. */
internal object CastWire {
    const val PORT = 39862
    const val MAX_SIZE = 2097152
    const val CODEC_DATA = 8

    fun authenticate(input: DataInputStream, output: OutputStream, code: String) {
        require(code.matches(Regex("[0-9]{6}")))
        output.write(("OHC1" + code).toByteArray(Charsets.US_ASCII))
        output.flush()
        check(input.readInt() == 0x4f484331) { "手机验证失败" }
    }

    class Frame {
        val data = ByteArray(MAX_SIZE)
        var size = 0
            private set
        var config = false
            private set

        fun read(input: DataInputStream) {
            size = input.readInt()
            require(size in 1..data.size) { "无效的视频数据长度" }
            config = input.readInt() and CODEC_DATA != 0
            input.readFully(data, 0, size)
        }
    }
}
