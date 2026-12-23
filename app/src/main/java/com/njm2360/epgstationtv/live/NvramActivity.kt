package com.njm2360.epgstationtv.live

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.data.Api
import com.njm2360.epgstationtv.ui.HEADER_TEXT_SP
import com.njm2360.epgstationtv.ui.Key
import com.njm2360.epgstationtv.ui.KeyEntries
import com.njm2360.epgstationtv.ui.LongPressMenu
import com.njm2360.epgstationtv.ui.Worker
import com.njm2360.epgstationtv.ui.header
import com.njm2360.epgstationtv.ui.keyGuide
import com.njm2360.epgstationtv.ui.label
import com.njm2360.epgstationtv.ui.playKeySound
import com.njm2360.epgstationtv.ui.screen
import com.njm2360.epgstationtv.ui.screenTitle
import com.njm2360.epgstationtv.ui.showMenu
import com.njm2360.epgstationtv.ui.submenuKey
import org.json.JSONObject

/** データ放送の保存データ（NVRAM）の編集。localStorageはオリジンごとなので、BmlViewと同じオリジンでassets/bml/nvram.htmlを開く */
class NvramActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val worker = Worker(this, TAG)

    /** 画面の状態ごとのキー */
    private val modeKeys: Map<String, KeyEntries> by lazy {
        mapOf(
            "list" to listOf(Key.UP_DOWN to "項目選択", Key.OK to "決定", submenuKey, Key.BACK to "戻る"),
            "hex" to listOf(Key.UP_DOWN to "行選択", Key.LEFT_RIGHT to "列選択", Key.OK to "編集", submenuKey, Key.BACK to "戻る"),
            "editing" to listOf(Key.UP_DOWN to "値の変更", Key.LEFT_RIGHT to "桁選択", Key.OK to "確定", Key.BACK to "取り消し")
        )
    }
    private val guide by lazy { keyGuide(*modeKeys.getValue("list").toTypedArray()) }
    private val pendingText by lazy { label(HEADER_TEXT_SP) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(Color.TRANSPARENT)
            addJavascriptInterface(Bridge(), "app")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = WebResourceResponse("text/html", "utf-8", assets.open("bml/nvram.html"))
            }
        }
        setContentView(screen(header(screenTitle("NVRAM編集"), pendingText), web, guide))
        web.requestFocus()
        worker.execute {
            // ページはoriginal_network_idを局名に置き換える。取得できない場合は番号のまま出す
            val names = try {
                Api.channels().entries.groupBy { it.key / 100_000 }.mapValues { (_, services) -> services.minBy { it.key }.value.name }
            } catch (e: Exception) {
                Log.w(TAG, "channels failed: $e")
                emptyMap()
            }
            worker.post { web.loadUrl("${BmlView.ORIGIN}/nvram.html#${Uri.encode(JSONObject(names.mapKeys { it.key.toString() }).toString())}") }
        }
    }

    private val longPressMenu = LongPressMenu(this)

    override fun dispatchKeyEvent(keyEvent: KeyEvent): Boolean {
        val event = longPressMenu.translate(keyEvent) ?: return true
        if (event.keyCode != KeyEvent.KEYCODE_MENU) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showSubmenu()
        return true
    }

    private fun showSubmenu() = web.evaluateJavascript("menuState()") { json ->
        // ページの読み込み前はnullが返る
        val state = json.takeIf { it != "null" }?.let(::JSONObject)
        if (state == null || !state.getBoolean("open")) return@evaluateJavascript
        playKeySound(KeyEvent.KEYCODE_MENU)
        val pending = state.getInt("pending") > 0
        showMenu(
            "サブメニュー",
            listOf(
                "書き込み" to (if (pending) ::confirmWrite else null),
                "元に戻す" to (if (pending) ({ web.evaluateJavascript("revert()", null) }) else null),
                (if (state.getBoolean("removed")) "削除取り消し" else "削除") to (if (state.getBoolean("entry")) ({ web.evaluateJavascript("toggleRemove()", null) }) else null)
            )
        )
    }

    private fun confirmWrite() = showMenu("書き込み", listOf("はい" to { web.evaluateJavascript("write()", null) }, "いいえ" to {}), "書き込みますか？", focus = 1)

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("back()") { result ->
            when (result) {
                "0" -> {}

                "2" -> showMenu(
                    "未書き込みの変更",
                    listOf("書き込み" to { web.evaluateJavascript("write()") { finish() } }, "破棄" to ::finish, "キャンセル" to {}),
                    focus = 2
                )

                else -> finish()
            }
        }
    }

    private inner class Bridge {
        /** ページの表示が変わった。[mode]は[modeKeys]のキー。[pending]は書き込んでいないブロックの数 */
        @JavascriptInterface
        fun setState(mode: String, pending: Int) = worker.post {
            modeKeys[mode]?.let { guide.keys = it }
            pendingText.text = if (pending > 0) "未書き込み ${pending}件" else ""
        }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Nvram"
    }
}
