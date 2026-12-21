package com.njm2360.epgstationtv

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** GitHubのリリース。[notes]は今の版より新しい全リリースのノート。[apkUrl]はリリースワークフローが添付したAPK */
class Release(val version: String, val notes: String, val apkUrl: String)

/** GitHubの最新リリースを確認し、APKをPackageInstallerでインストールする。通信は呼び出し元のスレッドで行う */
object Updater {
    private const val RELEASES_URL = "https://api.github.com/repos/njm2360/epgstation-tv/releases?per_page=100"
    private const val ACTION_STATUS = "com.njm2360.epgstationtv.INSTALL_STATUS"
    private const val KEY_NOTIFY = "update_notify"

    // GitHubにはインポートしたCAが要らないので、Api.httpとは別に持つ
    private val http = OkHttpClient()

    fun notifyOn(context: Context) = prefs(context).getBoolean(KEY_NOTIFY, true)

    fun setNotifyOn(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_NOTIFY, on).apply()

    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 今の版より新しいリリースが無い場合はnull。ローカルビルド（dev）はデバッグ鍵で署名していてリリースを上書きできないので確認しない */
    fun newerRelease(): Release? {
        val current = versionParts(BuildConfig.VERSION_NAME) ?: return null
        val list = http.newCall(Request.Builder().url(RELEASES_URL).build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            JSONArray(it.body.string())
        }
        val newer = (0 until list.length()).map { list.getJSONObject(it) }.filter { !it.getBoolean("prerelease") }
            .mapNotNull { o ->
                val version = o.getString("tag_name").removePrefix("v")
                val parts = versionParts(version) ?: return@mapNotNull null
                val apkUrl = apkUrl(o) ?: return@mapNotNull null
                parts to Release(version, "Ver $version\n${notes(if (o.isNull("body")) "" else o.getString("body"))}".trim(), apkUrl)
            }
            .filter { (parts, _) -> VERSION_ORDER.compare(parts, current) > 0 }
            .sortedWith(compareByDescending(VERSION_ORDER) { it.first })
            .map { it.second }
        val latest = newer.firstOrNull() ?: return null
        return Release(latest.version, newer.joinToString("\n\n") { it.notes }, latest.apkUrl)
    }

    private fun apkUrl(release: JSONObject): String? {
        val assets = release.getJSONArray("assets")
        return (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") }?.getString("browser_download_url")
    }

    // リリースノートは「- 」の箇条書きで書く。それ以外の行（自動生成のFull Changelogなど）は出さない
    private fun notes(body: String) =
        body.lines().filter { it.startsWith("- ") }.joinToString("\n") { "・" + it.removePrefix("- ").trim() }

    private val VERSION_ORDER = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] })

    private fun versionParts(version: String) =
        Regex("""(\d+)\.(\d+)\.(\d+)""").matchEntire(version)?.groupValues?.drop(1)?.map { it.toInt() }

    /** APKをセッションに書き込んで確定する。結果は[onStatus]にPackageInstallerのSTATUS_*とメッセージで届く。成功した場合は、結果が届く前にシステムがプロセスを終了する */
    fun install(activity: Context, release: Release, onStatus: (Int, String?) -> Unit) {
        // 確認画面の表示中にHomeActivityが終了しても結果を受け取れるよう、アプリのContextで待つ
        val context = activity.applicationContext
        val installer = context.packageManager.packageInstaller
        // 確定の前に中断したセッションはダウンロードしたAPKを持ったまま残る
        installer.mySessions.forEach { installer.abandonSession(it.sessionId) }
        val sessionId = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        installer.openSession(sessionId).use { session ->
            http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                session.openWrite("app.apk", 0, response.body.contentLength()).use { out ->
                    response.body.byteStream().copyTo(out)
                    session.fsync(out)
                }
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    // インストールの確認画面は利用者の操作を待つ。確認後に同じレシーバーへ結果がもう一度届く
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return
                    }
                    context.unregisterReceiver(this)
                    onStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED)
            // システムが結果をIntentに書き込むので、PendingIntentは変更可能にする
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, sessionId, Intent(ACTION_STATUS).setPackage(context.packageName), flags)
            session.commit(pending.intentSender)
        }
    }
}
