// 用户态 IPv4/TCP/UDP 协议栈：有线连接在没有 VpnService/TUN 的车上（例如 P358，系统里没有 VPN 授权页）
// 用它代替内核网络栈。纯 Kotlin/JVM，不依赖安卓，可在电脑上直接跑测试。
// 通用配置（Java 11 字节码、JUnit、安卓 API 23 签名检查）见根目录 build.gradle.kts。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
    // 复用 MalformedMessageException：收包处统一把「对端数据不合法」当作这一类异常。
    api(project(":core:common"))
}
