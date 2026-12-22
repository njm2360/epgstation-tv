package com.njm2360.epgstationtv

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.epg.EpgActivity
import com.njm2360.epgstationtv.live.LiveActivity
import com.njm2360.epgstationtv.live.NvramActivity
import com.njm2360.epgstationtv.recorded.RecordedListActivity
import com.njm2360.epgstationtv.reserve.ReserveListActivity
import com.njm2360.epgstationtv.ui.*

class HomeActivity : AppCompatActivity() {

    private val items = listOf(
        "テレビ" to { LiveActivity.start(this) },
        "番組表" to { startActivity(Intent(this, EpgActivity::class.java)) },
        "録画一覧" to { startActivity(Intent(this, RecordedListActivity::class.java)) },
        "予約一覧" to { startActivity(Intent(this, ReserveListActivity::class.java)) }
    )
    private var cursor = 2
    private val tiles = mutableListOf<TextView>()

    /** Fire TV以外で、メニューキーの代わりに出す。項目から下キーで移り、上キーで元の項目に戻る */
    private var settingsButton: TextView? = null
    private var onSettings = false
    private val worker = Worker(this, TAG)
    private val repeatThrottle = KeyRepeatThrottle()
    private var waitingRelease: Release? = null
    private val store by lazy { ViewingStore(this) }

    /** 直前に押したキー。[NVRAM_COMMAND]と比べる */
    private val typed = ArrayDeque<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        items.forEach { (name, _) ->
            val tile = label(30f).apply {
                text = name
                gravity = Gravity.CENTER
            }
            tiles += tile
            row.addView(tile, LinearLayout.LayoutParams(dp(200), dp(130)).apply { setMargins(dp(10), 0, dp(10), 0) })
        }
        val version = label(HEADER_TEXT_SP, MARK_GREY).apply { text = "Ver ${BuildConfig.VERSION_NAME}" }
        val content = FrameLayout(this).apply { addView(row, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        if (!isFireTv) {
            settingsButton = label(18f).apply {
                text = "設定"
                setPadding(dp(20), dp(8), dp(20), dp(8))
                // 右端を項目の並びの右端にそろえる
                content.addView(this, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(18), dp(10)) })
            }
        }
        val keys = listOfNotNull(Key.OK to "決定", (Key.MENU to "設定").takeIf { isFireTv }, Key.BACK to "終了")
        setContentView(screen(header(screenTitle("ホーム"), version), content, KeyGuide(this, keys)))
        render()
        if (Updater.notifyOn(this)) checkUpdate()
    }

    private fun checkUpdate() = worker.execute {
        val release = try {
            Updater.newerRelease()
        } catch (e: Exception) {
            Log.w("Update", "check failed: $e")
            null
        } ?: return@execute
        Log.i("Update", "found ${release.version}")
        worker.post {
            showMenu("新しいバージョン", listOf("更新" to { update(release) }, "後で" to {}), release.notes)
        }
    }

    override fun onResume() {
        super.onResume()
        // 提供元不明アプリの設定から戻った時に更新を続ける
        val release = waitingRelease ?: return
        if (!packageManager.canRequestPackageInstalls()) return
        waitingRelease = null
        update(release)
    }

    private fun update(release: Release) {
        // 許可の無いままインストールすると、Fire OSは許可の設定に案内するが、戻った後にインストールを続けない。許可を先に求める
        if (!packageManager.canRequestPackageInstalls()) {
            waitingRelease = release
            toast("開発者オプションの「未知のアプリをインストール」でEPGStation TVをオンにしてください")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        toast("ダウンロードしています")
        worker.execute {
            try {
                Updater.install(this, release) { status, message ->
                    // 確認画面で取り消した場合は知らせない
                    val failed = status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED
                    Log.println(if (failed) Log.ERROR else Log.INFO, "Update", "install status=$status $message")
                    if (failed) toast("更新できません")
                }
            } catch (e: Exception) {
                Log.e("Update", "install failed: $e", e)
                worker.post { toast("更新できません") }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        typed.addLast(if (event.keyCode == KeyEvent.KEYCODE_ENTER) KeyEvent.KEYCODE_DPAD_CENTER else event.keyCode)
        if (typed.size > NVRAM_COMMAND.size) typed.removeFirst()
        if (typed == NVRAM_COMMAND) {
            typed.clear()
            startActivity(Intent(this, NvramActivity::class.java))
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!onSettings && cursor > 0) cursor-- else return true

            KeyEvent.KEYCODE_DPAD_RIGHT -> if (!onSettings && cursor < items.size - 1) cursor++ else return true

            KeyEvent.KEYCODE_DPAD_DOWN -> if (settingsButton != null && !onSettings) onSettings = true else return true

            KeyEvent.KEYCODE_DPAD_UP -> if (onSettings) onSettings = false else return true

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> when {
                onSettings -> openSettings()
                Api.serverUrl.isEmpty() -> openConnectionSettings()
                else -> items[cursor].second()
            }

            KeyEvent.KEYCODE_MENU -> openSettings()

            KeyEvent.KEYCODE_BACK -> {
                playKeySound(event.keyCode)
                return super.dispatchKeyEvent(event)
            }

            else -> return super.dispatchKeyEvent(event)
        }
        playKeySound(event.keyCode)
        render()
        return true
    }

    private fun render() {
        tiles.forEachIndexed { i, tile ->
            tile.background = rounded(if (i == cursor && !onSettings) CURSOR_COLOR else ROW_COLOR, 6, ROW_LINE_COLOR)
        }
        settingsButton?.background = rounded(if (onSettings) CURSOR_COLOR else ROW_COLOR, 6, ROW_LINE_COLOR)
    }

    private fun openSettings() {
        var refresh = {}
        val rows = listOf(
            SettingRow("更新の通知", { if (Updater.notifyOn(this)) "入" else "切" }, listOf("入", "切")) { Updater.setNotifyOn(this, it < 0) },
            SettingRow("時計表示", { if (store.clockOn()) "入" else "切" }, listOf("入", "切")) { store.saveClockOn(it < 0) },
            SettingRow("郵便番号", { store.zipCode().ifEmpty { "未設定" } }),
            SettingRow("接続設定", { "" })
        )
        refresh = showSettings("設定", null, rows) { i ->
            when (i) {
                0 -> toggleNotify()
                1 -> store.saveClockOn(!store.clockOn())
                2 -> editZipCode(refresh)
                else -> openConnectionSettings()
            }
            refresh()
            false
        }
    }

    /** 空にすると未設定に戻す */
    private fun editZipCode(refresh: () -> Unit) = showInput("郵便番号（7桁の数字）", store.zipCode(), InputType.TYPE_CLASS_NUMBER) { input ->
        val zipCode = input.replace("-", "").trim()
        if (zipCode.isNotEmpty() && !Regex("[0-9]{7}").matches(zipCode)) return@showInput toast("郵便番号が正しくありません")
        store.saveZipCode(zipCode)
        refresh()
    }

    private fun openConnectionSettings() {
        var refresh = {}
        val rows = listOf(
            SettingRow("サーバーURL", { Api.serverUrl.ifEmpty { "未設定" } }),
            SettingRow("CA証明書", { if (Api.hasCa) "インポート済み" else "なし" })
        )
        refresh = showSettings("接続設定", null, rows) { i ->
            if (i == 0) {
                editServerUrl(refresh)
            } else if (Api.hasCa) {
                showCaMenu(refresh)
            } else {
                importCa(refresh)
            }
            false
        }
    }

    private fun editServerUrl(refresh: () -> Unit) = showInput("サーバーURL", Api.serverUrl.ifEmpty { "http://" }) { input ->
        val url = Api.normalizeServerUrl(input) ?: return@showInput toast("URLが正しくありません")
        val save = {
            Api.setServerUrl(url)
            Log.i(TAG, "server url=$url")
            refresh()
        }
        when (Api.serverUrl) {
            url -> {}
            "" -> save()
            else -> showMenu("サーバーURL", listOf("変更" to save, "キャンセル" to {}), "サーバーURLを変更しますか？\n$url", focus = 1)
        }
    }

    private fun showCaMenu(refresh: () -> Unit) = showMenu(
        "CA証明書",
        listOf(
            "別の証明書をインポート" to { importCa(refresh) },
            "削除" to { confirmRemoveCa(refresh) }
        )
    )

    private fun confirmRemoveCa(refresh: () -> Unit) = showMenu(
        "CA証明書",
        listOf(
            "削除" to {
                Api.removeCa()
                Log.i(TAG, "ca removed")
                refresh()
                toast("CA証明書を削除しました")
            },
            "キャンセル" to {}
        ),
        "CA証明書を削除しますか？",
        focus = 1
    )

    private fun importCa(refresh: () -> Unit) = showInput("CA証明書URL", "http://") { url ->
        worker.execute {
            val ok = try {
                Api.importCa(url)
                Log.i(TAG, "ca imported")
                true
            } catch (e: Exception) {
                worker.logError("import ca", e)
                false
            }
            worker.post {
                refresh()
                toast(if (ok) "CA証明書をインポートしました" else "CA証明書をインポートできません")
            }
        }
    }

    private fun toggleNotify() = Updater.setNotifyOn(this, !Updater.notifyOn(this))

    // インストールの結果は画面を閉じた後にも届くので、アプリのContextで出す
    private fun toast(text: String) = applicationContext.toast(text)

    private companion object {
        const val TAG = "Settings"

        /** NVRAM編集を開く隠しコマンド */
        val NVRAM_COMMAND = listOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER
        )
    }
}
