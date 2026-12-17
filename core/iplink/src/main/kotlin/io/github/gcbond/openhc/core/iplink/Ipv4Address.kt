package io.github.gcbond.openhc.core.iplink

/** IPv4 地址（4 字节，网络序）：解析、格式化、比较。无状态，线程安全。 */
object Ipv4Address {
    const val LENGTH = 4

    /** 全零地址的新副本。不共享数组，免得调用方改到别人的地址。 */
    fun zero(): ByteArray = ByteArray(LENGTH)

    /**
     * 严格的点分十进制：正好 4 段、每段 1～3 个 ASCII 数字、值 0～255、除 `0` 本身不带前导 0。
     * 不合法返回 null（不抛异常：调用方多半在处理对端给的数据，用 null 表达「这个地址用不了」更省事）。
     */
    fun parse(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != LENGTH) return null
        val out = ByteArray(LENGTH)
        for (i in 0 until LENGTH) {
            val part = parts[i]
            if (part.length == 0 || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            var value = 0
            for (c in part) {
                if (c !in '0'..'9') return null
                value = value * 10 + (c - '0')
            }
            if (value > 255) return null
            out[i] = value.toByte()
        }
        return out
    }

    fun format(address: ByteArray, offset: Int = 0): String =
        "${address.u8(offset)}.${address.u8(offset + 1)}.${address.u8(offset + 2)}.${address.u8(offset + 3)}"

    /** [a] 从 [aOffset]、[b] 从 [bOffset] 起各 4 字节是否相同。 */
    fun same(a: ByteArray, aOffset: Int, b: ByteArray, bOffset: Int = 0): Boolean =
        a.regionEquals(aOffset, b, bOffset, LENGTH)
}
