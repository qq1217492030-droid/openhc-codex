package io.github.gcbond.openhc.relay

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import io.github.gcbond.openhc.platform.net.RelayWire
import java.net.Inet4Address
import java.net.NetworkInterface

class RelayActivity : Activity() {
    private var active: RelayServer? = null
    private lateinit var status: TextView
    private lateinit var credentials: TextView
    private lateinit var start: Button
    private lateinit var address: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val unit = (resources.displayMetrics.density * 24).toInt()
            setPadding(unit, unit * 2, unit, unit * 2)
        }
        fun label(value: String, size: Float = 17f) = TextView(this).also {
            it.text = value
            it.textSize = size
            it.setPadding(0, 12, 0, 12)
            box.addView(it)
        }
        label("OpenHC  ·  USB 中继", 26f)
        label("先开本机个人热点，让车机加入。选择热点的本机地址，保持本页打开。车机连接成功后再用 OTG 接华为手机。")
        address = EditText(this).apply {
            hint = "热点 IPv4 地址"
            inputType = InputType.TYPE_CLASS_PHONE
            box.addView(this)
        }
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(choices)
        fun button(text: String, action: () -> Unit) = Button(this).also {
            it.text = text
            it.setOnClickListener { action() }
            box.addView(it)
        }
        fun refresh() {
            choices.removeAllViews()
            val available = runCatching {
                NetworkInterface.getNetworkInterfaces().toList().flatMap { nic ->
                    nic.inetAddresses.toList().filterIsInstance<Inet4Address>()
                        .filter { it.isSiteLocalAddress }.map { nic.name to it.hostAddress.orEmpty() }
                }
            }.getOrDefault(emptyList())
            address.setText(available.singleOrNull()?.second.orEmpty())
            for ((name, ip) in available) {
                choices.addView(Button(this).apply {
                    text = "$name   $ip"
                    setOnClickListener { if (active == null) address.setText(ip) }
                })
            }
        }
        button("刷新本机地址") { if (active == null) refresh() }
        start = button("开始中继") {
            val ip = runCatching { RelayWire.address(address.text.toString().trim()) }.getOrNull()
            if (ip == null) {
                status.text = "请选择本机热点地址，或手填局域网 IPv4 地址"
                return@button
            }
            start.isEnabled = false
            address.isEnabled = false
            status.text = "准备加密连接…"
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val server = RelayServer(applicationContext, ip)
            active = server
            server.start { message, code, done ->
                runOnUiThread {
                    if (active === server) {
                        if (code != null) credentials.text = code
                        status.text = message
                        if (done) reset()
                    }
                }
            }
        }
        button("停止并断开") {
            active?.close()
            reset()
            status.text = "已停止"
        }
        credentials = label("", 21f)
        status = label("等待开始")
        label("只在自己的热点上使用。每次开始会生成新的 6 位连接码，设备指纹首次连接时填写。", 14f)
        setContentView(ScrollView(this).apply { addView(box) })
        refresh()
    }

    private fun reset() {
        active = null
        credentials.text = ""
        address.isEnabled = true
        start.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        active?.close()
        active = null
        super.onDestroy()
    }
}
