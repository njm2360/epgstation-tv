package com.njm2360.epgstationtv

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class HomeActivity : AppCompatActivity() {

    private val items = listOf(
        "テレビ" to { LiveActivity.start(this) },
        "番組表" to { startActivity(Intent(this, EpgActivity::class.java)) },
        "録画一覧" to { startActivity(Intent(this, RecordedListActivity::class.java)) },
        "予約一覧" to { startActivity(Intent(this, ReserveListActivity::class.java)) },
    )
    private var cursor = 2
    private val tiles = mutableListOf<TextView>()
    private val worker = Worker(this, "Settings")
    private val repeatThrottle = KeyRepeatThrottle()
    private var waitingRelease: Release? = null
    private val store by lazy { ViewingStore(this) }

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
        setContentView(screen(header(screenTitle("ホーム"), version), row, keyGuide(Key.OK to "決定", Key.MENU to "設定", Key.BACK to "終了")))
        render()
        if (Updater.notifyOn(this)) checkUpdate()
    }

    private fun checkUpdate() = worker.execute {
        val release = try {
            Updater.newerRelease()
        } catch (e: Exception) {
            Log.w("Update", "check failed: ${e.message}")
            null
        } ?: return@execute
        Log.i("Update", "found ${release.version}")
        worker.post {
            showMenu("新しいバージョン", listOf("更新" to { update(release) }, "後で" to {}), "Ver ${release.version}\n\n${release.notes}".trim())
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
                    Log.i("Update", "install status=$status $message")
                    // 確認画面で取り消した場合は知らせない
                    if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) toast("更新できません")
                }
            } catch (e: Exception) {
                Log.e("Update", "install failed", e)
                worker.post { toast("更新できません") }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (cursor > 0) cursor--
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (cursor < items.size - 1) cursor++
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                if (Api.serverUrl.isEmpty()) openSettings() else items[cursor].second()
            KeyEvent.KEYCODE_MENU -> openSettings()
            else -> return super.dispatchKeyEvent(event)
        }
        render()
        return true
    }

    private fun render() {
        tiles.forEachIndexed { i, tile ->
            tile.background = rounded(if (i == cursor) CURSOR_COLOR else ROW_COLOR, 6, ROW_LINE_COLOR)
        }
    }

    private fun openSettings() {
        var refresh = {}
        val rows = listOf(
            SettingRow("サーバーURL", { Api.serverUrl.ifEmpty { "未設定" } }),
            SettingRow("CA証明書", { if (Api.hasCa) "取り込み済み" else "なし" }),
            SettingRow("更新の通知", { if (Updater.notifyOn(this)) "する" else "しない" }, listOf("する", "しない")) { Updater.setNotifyOn(this, it < 0) },
            SettingRow("時計表示", { if (store.clockOn()) "する" else "しない" }, listOf("する", "しない")) { store.saveClockOn(it < 0) },
        )
        refresh = showSettings("設定", null, rows) { i ->
            if (i == 2) {
                toggleNotify()
                refresh()
            } else if (i == 3) {
                store.saveClockOn(!store.clockOn())
                refresh()
            } else if (i == 0) showInput("サーバーURL", Api.serverUrl.ifEmpty { "http://" }) {
                if (Api.setServerUrl(it)) refresh() else toast("URLが正しくありません")
            } else showInput("CA証明書URL", "http://") { url ->
                worker.execute {
                    val ok = try {
                        Api.importCa(url)
                        true
                    } catch (e: Exception) {
                        Log.e("Settings", "import ca failed", e)
                        false
                    }
                    worker.post {
                        refresh()
                        toast(if (!ok) "CA証明書を取り込めません" else if (url.isBlank()) "CA証明書を削除しました" else "CA証明書を取り込みました")
                    }
                }
            }
            false
        }
    }

    private fun toggleNotify() = Updater.setNotifyOn(this, !Updater.notifyOn(this))

    // インストールの結果は画面を閉じた後にも届くので、アプリのContextで出す
    private fun toast(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
}
