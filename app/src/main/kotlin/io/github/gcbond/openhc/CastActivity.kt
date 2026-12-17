package io.github.gcbond.openhc

import android.app.Activity
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.view.*
import android.widget.*
import io.github.gcbond.openhc.connection.CastWire
import io.github.gcbond.openhc.connection.RelayTarget
import io.github.gcbond.openhc.connection.connectPinned
import io.github.gcbond.openhc.platform.net.RelayWire
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

/** Screen-only local receiver. No touch forwarding, file storage or microphone. */
class CastActivity : Activity(), SurfaceHolder.Callback {
    private val raw = Socket()
    private val closed = AtomicBoolean()
    private lateinit var label: TextView
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.P358 || savedInstanceState != null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val view = SurfaceView(this)
        root.addView(view, FrameLayout.LayoutParams(16, 9, Gravity.CENTER))
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val unit = min((r - l) / 16, (b - t) / 9).coerceAtLeast(1)
            if (view.width != unit * 16 || view.height != unit * 9)
                view.layoutParams = FrameLayout.LayoutParams(unit * 16, unit * 9, Gravity.CENTER)
        }
        label = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = "正在连接手机热点…"
        }
        root.addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        root.addView(Button(this).apply {
            text = "断开"
            alpha = 0.75f
            setOnClickListener { finish() }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP))
        view.holder.addCallback(this)
        setContentView(root)
    }

    private fun show(message: String) = runOnUiThread {
        if (!isFinishing) {
            label.text = message
            label.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (launched) return
        launched = true
        thread(name = "OpenHC-HarmonyCast") {
            try {
                val target = RelayTarget(RelayWire.address(intent.getStringExtra("ip").orEmpty()),
                    intent.getStringExtra("pin").orEmpty(), intent.getStringExtra("code").orEmpty())
                connectPinned(raw, target, CastWire.PORT).use { socket ->
                    val input = DataInputStream(BufferedInputStream(socket.inputStream))
                    CastWire.authenticate(input, socket.outputStream, target.code)
                    show("连接成功 · 在手机点「开始共享屏幕」并确认系统授权")
                    socket.soTimeout = 120000
                    receive(input, holder.surface)
                }
            } catch (e: Exception) {
                if (!closed.get()) show("直投连接结束 · ${e.javaClass.simpleName}\n${e.message.orEmpty().take(150)}\n请核对地址、指纹和手机上的提示")
            } finally {
                disconnect()
            }
        }
    }

    private fun receive(input: DataInputStream, surface: Surface) {
        val decoder = MediaCodec.createDecoderByType("video/avc")
        val running = AtomicBoolean(true)
        var output: Thread? = null
        try {
            val format = MediaFormat.createVideoFormat("video/avc", 1280, 720)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CastWire.MAX_SIZE)
            decoder.configure(format, surface, null, 0)
            decoder.start()
            output = thread(name = "OpenHC-CastDisplay") {
                val info = MediaCodec.BufferInfo()
                var first = true
                try {
                    while (running.get()) {
                        val slot = decoder.dequeueOutputBuffer(info, 20000)
                        if (slot >= 0) {
                            decoder.releaseOutputBuffer(slot, true)
                            if (first) { show(""); first = false }
                        }
                    }
                } catch (e: Exception) {
                    if (running.get() && !closed.get()) {
                        show("车机解码失败 · ${e.javaClass.simpleName}")
                        disconnect()
                    }
                }
            }
            val frame = CastWire.Frame()
            while (!closed.get()) {
                frame.read(input)
                val size = frame.size
                val slot = decoder.dequeueInputBuffer(2000000)
                check(slot >= 0) { "车机解码器未响应" }
                val buf = checkNotNull(decoder.getInputBuffer(slot))
                buf.clear()
                check(buf.remaining() >= size) { "编码帧超出车机解码器容量" }
                buf.put(frame.data, 0, size)
                decoder.queueInputBuffer(slot, 0, size, System.nanoTime() / 1000,
                    if (frame.config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
            }
        } finally {
            running.set(false)
            output?.join(500)
            decoder.release()
        }
    }

    private fun disconnect() {
        if (closed.compareAndSet(false, true)) runCatching { raw.close() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) { disconnect() }
    override fun onStop() {
        disconnect()
        super.onStop()
        finish()
    }
}
