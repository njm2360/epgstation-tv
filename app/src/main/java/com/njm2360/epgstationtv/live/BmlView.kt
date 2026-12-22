package com.njm2360.epgstationtv.live

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue

/**
 * データ放送の表示。web-bmlを使うassets/bmlのページ（ソースはbml/main.ts）を動かす
 *
 * ページは映像の位置を透明にするので、映像の上に重ね、[Listener.onVideoRect]の位置に映像を置く
 * 放送のTSは、映像と音声のパケットを除いて[feed]で受け取り、ページのfetchへの応答として流す
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class BmlView(context: Context, zipCode: String, private val listener: Listener) : WebView(context) {

    /** メインスレッドで呼ばれる */
    interface Listener {
        /** nullはデータ放送の画面が出ていないことを表し、映像を全画面にする */
        fun onVideoRect(rect: VideoRect?)
        fun onReceiving(receiving: Boolean)
        fun onInput(number: Boolean, value: String)
        fun onError(message: String)
        fun onTune(networkId: Int, serviceId: Int)

        /** データ放送が無いか、WebViewのプロセスが終了した。このViewは使えない */
        fun onUnavailable()
    }

    /** 画面に対する割合 */
    class VideoRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private val packets = PacketStream()
    private val startedAt = SystemClock.elapsedRealtime()
    private var destroyed = false

    /** データ放送の画面が出ているか */
    var isShowing = false
        private set

    init {
        // キーはpressで渡す
        isFocusable = false
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        // 郵便番号など、放送局が受信機に保存させる値はlocalStorageに入る
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        addJavascriptInterface(Bridge(), "app")
        webViewClient = Client()
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Log.println(if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) Log.WARN else Log.DEBUG, TAG, message.message())
                return true
            }
        }
        loadUrl("$ORIGIN/index.html?zip=$zipCode")
    }

    /** TSのパケット1つを受け取る。どのスレッドからも呼べる */
    fun feed(packet: ByteArray) = packets.write(packet)

    /** [key]はweb-bmlのAribKeyCode */
    fun press(key: Int) = evaluateJavascript("press($key)", null)

    fun submitInput(value: String) = evaluateJavascript("submitInput(${JSONObject.quote(value)})", null)

    override fun destroy() {
        destroyed = true
        packets.close()
        super.destroy()
    }

    private inner class Bridge {
        private fun notify(action: () -> Unit) = post { if (!destroyed) action() }

        @JavascriptInterface
        fun onVideo(left: Float, top: Float, right: Float, bottom: Float) = notify {
            val showing = right - left < 1 || bottom - top < 1
            if (showing != isShowing) Log.i(TAG, "showing=$showing after ${SystemClock.elapsedRealtime() - startedAt}ms")
            isShowing = showing
            listener.onVideoRect(if (showing) VideoRect(left, top, right, bottom) else null)
        }

        @JavascriptInterface
        fun onReceiving(receiving: Boolean) = notify { listener.onReceiving(receiving) }

        @JavascriptInterface
        fun onInput(number: Boolean, value: String) = notify { listener.onInput(number, value) }

        @JavascriptInterface
        fun onError(message: String) = notify { listener.onError(message) }

        @JavascriptInterface
        fun onUnavailable() = notify { listener.onUnavailable() }

        @JavascriptInterface
        fun tune(networkId: Int, serviceId: Int) = notify { listener.onTune(networkId, serviceId) }
    }

    private inner class Client : WebViewClient() {
        /** 外部には接続させない */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val name = request.url.path.orEmpty().removePrefix("/")
            if (name == "ts") return WebResourceResponse("application/octet-stream", null, packets)
            val type = when (name.substringAfterLast('.')) {
                "html" -> "text/html"
                "js" -> "text/javascript"
                else -> "font/woff2"
            }
            return try {
                WebResourceResponse(type, "utf-8", context.assets.open("bml/$name"))
            } catch (e: FileNotFoundException) {
                WebResourceResponse("text/plain", null, 404, "Not Found", null, null)
            }
        }

        /** falseを返すとアプリも終了する */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "render process gone crashed=${detail.didCrash()}")
            if (!destroyed) listener.onUnavailable()
            return true
        }
    }

    /** 書き込み側を待たせないよう、読み出しが追いつかない分は捨てる。カルーセルは繰り返し送られるので、捨てた分は後で届く */
    private class PacketStream : InputStream() {
        private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_BATCHES)
        private var batch = ByteArray(BATCH_BYTES)
        private var filled = 0
        private var current = END
        private var position = 0
        @Volatile private var closed = false

        fun write(packet: ByteArray) {
            packet.copyInto(batch, filled)
            filled += packet.size
            if (filled < BATCH_BYTES) return
            if (!queue.offer(batch) && !closed) Log.w(TAG, "packets dropped")
            batch = ByteArray(BATCH_BYTES)
            filled = 0
        }

        override fun read() = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == current.size) {
                if (closed) return -1
                current = queue.take()
                position = 0
                if (current === END) return -1
            }
            val count = minOf(length, current.size - position)
            current.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun close() {
            closed = true
            queue.clear()
            queue.offer(END)
        }
    }

    companion object {
        private const val TAG = "Bml"
        private const val ORIGIN = "https://bml.invalid"
        private const val BATCH_BYTES = 188 * 32
        private const val QUEUE_BATCHES = 512
        private val END = ByteArray(0)

        // web-bmlのAribKeyCode
        const val KEY_UP = 1
        const val KEY_DOWN = 2
        const val KEY_LEFT = 3
        const val KEY_RIGHT = 4
        const val KEY_DIGIT_0 = 5
        const val KEY_ENTER = 18
        const val KEY_BACK = 19
        const val KEY_DATA = 20
        const val KEY_BLUE = 21
        const val KEY_RED = 22
        const val KEY_GREEN = 23
        const val KEY_YELLOW = 24
    }
}
