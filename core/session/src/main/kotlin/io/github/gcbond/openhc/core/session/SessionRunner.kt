package io.github.gcbond.openhc.core.session

import java.io.Closeable

/**
 * 跑 [SessionLogic] 的执行器。两种底座实现它：
 *
 * - [SocketRunner]：内核 TCP/UDP（`java.net`）。车机能拿到 VPN 授权、有 TUN 网卡时用。
 * - [IpStackRunner]：用户态协议栈（`core:iplink`），IP 包从 NCM 链路进出，不碰 VPN。拿不到 TUN 时用。
 *
 * 应用层只认这个接口，按「这次连接用哪个底座」挑实现，其余接线（协议层、编解码、界面）一行不用改。
 *
 * 线程：实现各自在内部线程上串行执行会话，本接口的方法都可以从任意线程调用。
 */
interface SessionRunner : Closeable {

    /** 协议线程因意外异常结束时的异常（会话自己的错误不算，那些以 [SessionEvent.Ended] 结束）。 */
    val failure: Throwable?

    /** 执行器已经完全停下（全部资源已关闭、全部线程已退出）。 */
    val isTerminated: Boolean

    /** 启动协议线程；会话的 [SessionLogic.start] 在协议线程上调用。只能调用一次。 */
    fun start()

    /** 请求本机结束会话（会话按协议收尾）。不阻塞，可以从任何线程调用、重复调用。 */
    fun stop()

    /** 在协议线程上执行 [task]（例如 `session.sendInput(…)`），执行它返回的动作。参数是当前单调时钟毫秒。 */
    fun submit(task: (Long) -> List<SessionOutput>)

    /** 等协议线程结束（全部资源已关闭、全部线程已退出）。 */
    fun awaitTermination(timeoutMillis: Long): Boolean
}
