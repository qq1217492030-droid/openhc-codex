package io.github.gcbond.openhc

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import io.github.gcbond.openhc.connection.RelayTarget
import io.github.gcbond.openhc.platform.net.RelayWire

internal fun showRelayDialog(activity: Activity, onConnect: (RelayTarget) -> Unit, mirror: Boolean = false) {
    val prefs = activity.getSharedPreferences(if (mirror) "p358_cast" else "p358_relay", 0)
    val form = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (resources.displayMetrics.density * 20).toInt()
        setPadding(pad, 0, pad, 0)
    }
    fun field(label: String, key: String?, type: Int) = EditText(activity).apply {
        hint = label
        inputType = type
        setSingleLine()
        if (key != null) setText(prefs.getString(key, ""))
        form.addView(this)
    }
    val ip = field(if (mirror) "华为手机的热点 IPv4 地址" else "备用设备显示的热点地址", "ip", InputType.TYPE_CLASS_PHONE)
    val fingerprint = field("20 位设备指纹，首次填写", "fingerprint", InputType.TYPE_CLASS_NUMBER)
    val code = field("6 位连接码", null, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    val dialog = AlertDialog.Builder(activity)
        .setTitle(if (mirror) "鸿蒙直投 · 仅画面" else "连接 OpenHC USB 中继")
        .setView(ScrollView(activity).apply { addView(form) })
        .setNegativeButton("取消", null)
        .setPositiveButton("连接", null)
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val host = runCatching { RelayWire.address(ip.text.toString().trim()) }.getOrNull()
        val pin = fingerprint.text.toString().replace(" ", "")
        val secret = code.text.toString()
        if (host == null || !pin.matches(Regex("[0-9]{20}")) || !secret.matches(Regex("[0-9]{6}"))) {
            Toast.makeText(activity, "请核对局域网地址、20 位指纹和 6 位连接码", Toast.LENGTH_LONG).show()
        } else {
            prefs.edit().putString("ip", host.hostAddress).putString("fingerprint", pin).apply()
            dialog.dismiss()
            onConnect(RelayTarget(host, pin, secret))
        }
    }
}
