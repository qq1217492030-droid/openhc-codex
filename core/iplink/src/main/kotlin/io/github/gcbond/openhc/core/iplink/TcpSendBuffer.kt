package io.github.gcbond.openhc.core.iplink

/**
 * 待发送数据的环形缓冲：定长、不扩容，写满时 [offer] 只收下一部分并返回实际收下的字节数。
 *
 * 用环形而不是 `ArrayDeque<ByteArray>`，是为了让一次 write 的字节在物理上连续，
 * [take] 出去就是一段可以直接塞进 TCP 段的数组，不必逐块拼接。
 */
internal class TcpSendBuffer(private val capacity: Int) {

    init {
        require(capacity > 0) { "发送缓冲容量必须为正: $capacity" }
    }

    private val data = ByteArray(capacity)
    private var head = 0
    private var count = 0

    val size: Int get() = count

    val isEmpty: Boolean get() = count == 0

    val free: Int get() = capacity - count

    /** 收下至多 [length] 字节，返回实际收下的数量（缓冲满时可能少于请求量，也可能为 0）。 */
    fun offer(source: ByteArray, offset: Int, length: Int): Int {
        val accepted = minOf(length, capacity - count)
        if (accepted <= 0) return 0
        var written = 0
        var tail = (head + count) % capacity
        while (written < accepted) {
            val chunk = minOf(accepted - written, capacity - tail)
            System.arraycopy(source, offset + written, data, tail, chunk)
            written += chunk
            tail = (tail + chunk) % capacity
        }
        count += accepted
        return accepted
    }

    /** 取走开头 [length] 字节写进 [destination]（从下标 0 开始）。调用方保证 `length <= size`。 */
    fun take(destination: ByteArray, length: Int) {
        require(length in 0..count) { "取走长度非法: $length（现有 $count）" }
        var copied = 0
        while (copied < length) {
            val chunk = minOf(length - copied, capacity - head)
            System.arraycopy(data, head, destination, copied, chunk)
            copied += chunk
            head = (head + chunk) % capacity
        }
        count -= length
    }

    /**
     * 把刚取走、但没发出去的数据放回开头（链路写失败时用）。
     * 数据必须先 [take] 出去再 [pushFront] 回来，语义上等于"撤销上一次取走"。
     */
    fun pushFront(source: ByteArray, length: Int) {
        require(length in 0..(capacity - count)) { "放回长度非法: $length（空闲 ${capacity - count}）" }
        if (length == 0) return
        var newHead = head
        var remaining = length
        while (remaining > 0) {
            newHead = (newHead - 1 + capacity) % capacity
            remaining--
        }
        var copied = 0
        var at = newHead
        while (copied < length) {
            val chunk = minOf(length - copied, capacity - at)
            System.arraycopy(source, copied, data, at, chunk)
            copied += chunk
            at = (at + chunk) % capacity
        }
        head = newHead
        count += length
    }

    fun clear() {
        head = 0
        count = 0
    }
}

/**
 * 已发出但还没被确认的段，用于超时重传。按序号顺序排列。
 *
 * [payload] 是段里那段数据的**副本**（调用方的数组随时可能被改），长度就是 [payloadLength]。
 */
internal class TcpSegmentRecord(
    val seq: Int,
    val flags: Int,
    val payload: ByteArray,
    val payloadLength: Int,
    var sentAt: Long,
    var retries: Int = 0,
) {
    /** 这个段消耗掉的序号空间：数据长度 + SYN/FIN 各占一个。 */
    val sequenceEnd: Int
        get() {
            var end = seq + payloadLength
            if (flags and TcpSegment.FLAG_SYN != 0) end += 1
            if (flags and TcpSegment.FLAG_FIN != 0) end += 1
            return end
        }
}
