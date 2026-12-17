package io.github.gcbond.openhc.core.iplink

// 数据面热路径上按下标读写多字节整数，网络包内部一律网络序（大端）。
// 调用方负责先做越界检查；这里不再重复检查，越界抛 IndexOutOfBoundsException。

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF

internal fun ByteArray.u16be(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

internal fun ByteArray.u32be(at: Int): Long =
    (u8(at).toLong() shl 24) or
        (u8(at + 1).toLong() shl 16) or
        (u8(at + 2).toLong() shl 8) or
        u8(at + 3).toLong()

internal fun ByteArray.putU16be(at: Int, value: Int) {
    this[at] = (value ushr 8).toByte()
    this[at + 1] = value.toByte()
}

internal fun ByteArray.putU32be(at: Int, value: Long) {
    this[at] = (value ushr 24).toByte()
    this[at + 1] = (value ushr 16).toByte()
    this[at + 2] = (value ushr 8).toByte()
    this[at + 3] = value.toByte()
}

/** 把从 [offset] 开始的 4 个字节读成一个 Int（做连接表的键、地址比较用）。 */
internal fun ByteArray.addressAt(offset: Int): Int =
    (u8(offset) shl 24) or (u8(offset + 1) shl 16) or (u8(offset + 2) shl 8) or u8(offset + 3)

/** `[offset, offset + length)` 与 `other[otherOffset, …)` 逐字节相等。 */
internal fun ByteArray.regionEquals(offset: Int, other: ByteArray, otherOffset: Int, length: Int): Boolean {
    for (i in 0 until length) {
        if (this[offset + i] != other[otherOffset + i]) return false
    }
    return true
}
