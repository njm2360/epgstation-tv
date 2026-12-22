package com.njm2360.epgstationtv

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Calendar
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.math.absoluteValue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject

class Recorded(
    val id: Int,
    val channelId: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
    val genre1: Int?,
    val ruleId: Int?,
    val isRecording: Boolean,
    val isProtected: Boolean,
    val thumbnailId: Int?,
    val videoFileId: Int?,
    val videoSize: Long,
) {
    val isDeletable get() = !isProtected && !isRecording
    val isFinalEpisode get() = "[終]" in name
}

class Program(
    val id: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
    val genre1: Int?,
    /** 「1080i」の形。無い場合は空 */
    val videoResolution: String,
    /** ARIBの音声のcomponent_type */
    val audioComponentType: Int?,
)

/** [number]は3桁のチャンネル番号。[isTv]はワンセグやデータ放送でないテレビサービス */
class Channel(val name: String, val number: String, val isTv: Boolean)

/** 番組表の1列。[networkId]は同じ局のサービスで共通。[programs]は開始時刻順。[isMain]は局を代表するサービス（ネットワーク内でserviceIdが最小のテレビサービス） */
data class Column(val channelId: Long, val networkId: Int, val name: String, val number: String, val isMain: Boolean, val programs: List<Program>) {
    fun programAt(time: Long) = programs.firstOrNull { time in it.startAt until it.endAt }
}

/** [isConflictRecording]は、[isConflict]の予約がチューナーの空いている間に録画されているか。[isOverlap]は、ルールの設定により録画済みの番組として録画しない予約か */
class Reserve(
    val id: Int,
    val programId: Long?,
    val ruleId: Int?,
    val isSkip: Boolean,
    val isConflict: Boolean,
    val isConflictRecording: Boolean,
    val isOverlap: Boolean,
    val channelId: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
) {
    /** 録画がチューナーを使っているか。EPGStationは開始時刻の15秒前からチューナーを使う */
    fun isRecordingAt(time: Long) = !isSkip && !isOverlap && (!isConflict || isConflictRecording) && time in startAt - RECORDING_LEAD_MS until endAt

    /** 録画が終わった予約はEPGStationが消す。番組が無くなるなどして録画されなかった予約は残る */
    fun isMissedAt(time: Long) = !isSkip && time > endAt + MISSED_AFTER_MS

    private companion object {
        /** 15秒に、サーバーとの時計のずれの分を足す */
        const val RECORDING_LEAD_MS = 20_000L

        /** EPGStationは10分ごとに番組情報を予約に反映するので、延長された番組は録画中でも終了時刻を過ぎる */
        const val MISSED_AFTER_MS = 15 * MINUTE
    }
}

/** 番組の開始時刻の条件。[start]時から[range]時間に始まる番組と一致する。[week]は番組の開始日時の曜日。時刻指定のルールでは録画の開始時刻と長さで、単位は秒 */
data class RuleTime(val week: Int, val start: Int, val range: Int)

// EPGStationのルールの曜日（timesのweek）。日〜土が0x01〜0x40
const val WEEK_MON_FRI = 0x3E
const val WEEK_MON_SAT = 0x7E
const val WEEK_EVERYDAY = 0x7F

/** 暦の曜日なので、月曜深夜1時の番組は火曜になる */
fun dayBit(ms: Long) = 1 shl (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY)

/** 毎週予約が追従する開始時刻の変更の幅 */
private const val FOLLOW_HOURS = 3

/** [hour]時台に始まる番組の毎週予約の時間帯。EPGStationの時間帯は曜日をまたがないので、0時をまたぐ分は隣の曜日の条件に分ける。Web画面は先頭の条件だけを読み書きするので、[week]の条件を先頭にする */
fun repeatTimes(week: Int, hour: Int): List<RuleTime> =
    (hour - FOLLOW_HOURS..hour + FOLLOW_HOURS).groupBy { Math.floorDiv(it, 24) }.entries.sortedBy { it.key.absoluteValue }
        .map { (day, hours) -> RuleTime(shiftWeek(week, day), Math.floorMod(hours.first(), 24), hours.size) }

/** [week]の各曜日を[days]日後にずらす */
private fun shiftWeek(week: Int, days: Int): Int {
    val shift = Math.floorMod(days, 7)
    return (week shl shift or (week shr 7 - shift)) and WEEK_EVERYDAY
}

/** [repeatTimes]の逆。[repeatTimes]の形でない場合はnull。Web画面で保存すると先頭の条件だけになるので、先頭だけの形も受け付ける */
private fun repeatHour(times: List<RuleTime>): Int? {
    val first = times.firstOrNull() ?: return null
    val isCutAtMidnight = first.start == 0 && first.range <= FOLLOW_HOURS * 2
    val hour = if (isCutAtMidnight) first.range - 1 - FOLLOW_HOURS else first.start + FOLLOW_HOURS
    if (hour !in 0..23 || first.week == 0) return null
    val expected = repeatTimes(first.week, hour)
    return hour.takeIf { times == expected || times == expected.take(1) }
}

/** 放送局が1つでないルールは[channelId]がnull。時間帯が無いルールは[times]が空。[hasOtherConditions]は、アプリが作る毎週予約に無い検索条件があるか */
class Rule(
    val id: Int,
    val channelId: Long?,
    val times: List<RuleTime>,
    val keyword: String,
    val enable: Boolean,
    isTimeSpecification: Boolean,
    hasOtherConditions: Boolean,
) {
    val week get() = times.firstOrNull()?.week ?: 0

    /** 番組予約から毎週予約として登録した番組の開始時刻の時。アプリが作る毎週予約と形が違うルールはnull */
    val repeatHour = if (isTimeSpecification || channelId == null || keyword.isEmpty() || hasOtherConditions) null else repeatHour(times)

    /** 繰り返しの時間指定予約 */
    val isTimeSlot = isTimeSpecification && channelId != null && times.size == 1 && week != 0
}

/** 時間指定予約の内容。[week]の0は1回だけの予約。毎週予約では[startAt]の日付を使わない */
data class TimeSlot(val channelId: Long, val startAt: Long, val endAt: Long, val week: Int)

class ReserveConflictException : IOException("reserve conflict")

/** 成功以外の応答。EPGStationは失敗の理由を[body]に入れる */
class HttpException(request: Request, code: Int, val body: String) :
    IOException("${request.method} ${request.url} HTTP $code ${body.take(500)}")

/** 呼び出し元のスレッドで通信する。メインスレッドから呼ばないこと。API仕様はEPGStationの/api/docs（OpenAPI）にある */
object Api {
    private lateinit var prefs: SharedPreferences

    @Volatile private var base = ""

    /** 設定変更時に取り直す */
    @Volatile private var liveMode: Int? = null

    // 再生（OkHttpDataSource）とも接続を共有する。設定変更時に作り直す
    @Volatile var http: OkHttpClient = OkHttpClient()
        private set

    /** 通信より前にAppから呼ぶ */
    fun load(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        apply()
    }

    /** 例 https://host/epgstation。未設定は空 */
    val serverUrl get() = prefs.getString(KEY_SERVER, "")!!

    val hasCa get() = prefs.contains(KEY_CA)

    /** 入力されたURLを保存する形式にする。http・https以外のURLはnull */
    fun normalizeServerUrl(url: String) = url.trim().trimEnd('/').takeIf { it.toHttpUrlOrNull() != null }

    /** [url]は[normalizeServerUrl]の戻り値 */
    fun setServerUrl(url: String) {
        prefs.edit().putString(KEY_SERVER, url).apply()
        apply()
    }

    /** PEMかDERを取得して保存する */
    fun importCa(url: String) {
        val bytes = call(Request.Builder().url(url.trim()).build()) { it.bytes() }
        val ca = CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream())
        prefs.edit().putString(KEY_CA, Base64.encodeToString(ca.encoded, Base64.NO_WRAP)).apply()
        apply()
    }

    fun removeCa() {
        prefs.edit().remove(KEY_CA).apply()
        apply()
    }

    private fun apply() {
        base = "$serverUrl/api"
        liveMode = null
        http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .apply { trustManager()?.let { sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(it), null) }.socketFactory, it) } }
            .build()
    }

    /** OSのCAにインポートしたCAを足す。インポートした証明書は中間CAでも信頼の起点になる。CAが無い場合はnull（OkHttpの既定） */
    private fun trustManager(): X509TrustManager? {
        val encoded = prefs.getString(KEY_CA, null) ?: return null
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        // AndroidCAStoreは読み取り専用なので複製してから足す
        val system = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        system.aliases().asSequence().forEach { store.setCertificateEntry(it, system.getCertificate(it)) }
        store.setCertificateEntry("imported", CertificateFactory.getInstance("X.509").generateCertificate(Base64.decode(encoded, Base64.NO_WRAP).inputStream()))
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private const val TAG = "Api"
    private const val KEY_SERVER = "server_url"
    private const val KEY_CA = "ca"

    fun videoUrl(videoFileId: Int) = "$base/videos/$videoFileId"

    /** 無変換のライブ配信。サーバーの設定に無変換が無い場合は例外 */
    fun liveUrl(channelId: Long): String {
        val mode = liveMode ?: loadLiveMode().also { liveMode = it }
        return "$base/streams/live/$channelId/m2ts?mode=$mode"
    }

    /** EPGStationのconfigのstream.live.ts.m2tsの中の、無変換の項目の位置 */
    private fun loadLiveMode(): Int {
        val modes = JSONObject(get("/config")).getJSONObject("streamConfig").getJSONObject("live").getJSONObject("ts").getJSONArray("m2ts")
        return (0 until modes.length()).firstOrNull { modes.getJSONObject(it).getBoolean("isUnconverted") } ?: throw IOException("no unconverted live stream")
    }

    /** キーは放送局ID */
    fun channels(): Map<Long, Channel> {
        val array = JSONArray(get("/channels"))
        return (0 until array.length()).associate {
            val c = array.getJSONObject(it)
            c.getLong("id") to Channel(c.getString("halfWidthName"), channelNumber(c), c.optInt("type") == 1)
        }
    }

    /** 録画中の番組を含む。/recordedは録画中の番組を返さない。2つの取得の間に録画が終わった番組は両方に入るので、後に取得した/recordedの方を使う */
    fun recorded(): List<Recorded> {
        val recording = recordedList("/recording")
        return (recordedList("/recorded") + recording).distinctBy { it.id }
    }

    private fun recordedList(path: String): List<Recorded> {
        val records = JSONObject(get("$path?isHalfWidth=true&limit=10000")).getJSONArray("records")
        return (0 until records.length()).map { parseRecorded(records.getJSONObject(it)) }
    }

    fun recorded(id: Int) = parseRecorded(JSONObject(get("/recorded/$id?isHalfWidth=true")))

    /** ミリ秒。録画中のファイルは今までに録画した長さ */
    fun videoDuration(videoFileId: Int) = (JSONObject(get("/videos/$videoFileId/duration")).getDouble("duration") * 1000).toLong()

    /** 録画用ストレージの空き容量（バイト） */
    fun storageAvailable(): Long {
        val items = JSONObject(get("/storages")).getJSONArray("items")
        return (0 until items.length()).sumOf { items.getJSONObject(it).getLong("available") }
    }

    /** 取得失敗時はnull */
    fun storageAvailableOrNull(): Long? = try {
        storageAvailable()
    } catch (e: Exception) {
        // 画面を閉じて中断した場合は、続く取得もできない
        if (Thread.currentThread().isInterrupted) throw e
        Log.w(TAG, "storages failed: $e")
        null
    }

    fun deleteRecorded(id: Int) {
        change("DELETE", "/recorded/$id")
    }

    fun setProtected(id: Int, protect: Boolean) {
        change("PUT", "/recorded/$id/${if (protect) "protect" else "unprotect"}")
    }

    /** 地上波の番組表。[all]がfalseの場合は1局1列（[Column.isMain]）。3桁番号順。EPGStationは番組の無いサービスを返さない */
    fun schedules(startAt: Long, endAt: Long, all: Boolean): List<Column> {
        val array = JSONArray(get("/schedules?startAt=$startAt&endAt=$endAt&isHalfWidth=true&GR=true&BS=false&CS=false&SKY=false"))
        val tv = (0 until array.length()).map { array.getJSONObject(it) }
            .filter { it.getJSONObject("channel").optInt("type") == 1 }
        val main = tv.groupBy { it.getJSONObject("channel").getInt("networkId") }.values
            .map { schedules -> schedules.minBy { it.getJSONObject("channel").getInt("serviceId") } }
        return (if (all) tv else main).map { s ->
            val channel = s.getJSONObject("channel")
            val programs = s.getJSONArray("programs")
            Column(
                channelId = channel.getLong("id"),
                networkId = channel.getInt("networkId"),
                name = channel.getString("name"),
                number = channelNumber(channel),
                isMain = s in main,
                programs = (0 until programs.length()).map { parseProgram(programs.getJSONObject(it)) }.sortedBy { it.startAt },
            )
        }.sortedBy { it.number }
    }

    // 3桁番号 = リモコンキー番号×10 + サービスIDの下位3ビット + 1（ARIB TR-B14）
    private fun channelNumber(channel: JSONObject) =
        "%03d".format(channel.optInt("remoteControlKeyId") * 10 + (channel.getInt("serviceId") and 7) + 1)

    fun reserves(): List<Reserve> {
        val reserves = JSONObject(get("/reserves?type=all&isHalfWidth=true&limit=10000")).getJSONArray("reserves")
        val list = (0 until reserves.length()).map { reserves.getJSONObject(it) }
        // 予約の一覧では、重複した予約が録画されているか分からない
        val now = System.currentTimeMillis()
        val recording = if (list.any { it.getBoolean("isConflict") && now in it.getLong("startAt") until it.getLong("endAt") }) recordedList("/recording") else emptyList()
        return list.map { parseReserve(it, recording) }
    }

    // チューナーが足りない場合、録画中の番組の末尾と次の番組の冒頭のどちらかが欠ける。末尾が欠ける方にする
    private const val ALLOW_END_LACK = true

    /** チューナーが空いていない番組は[ReserveConflictException] */
    fun addReserve(programId: Long) = addReserve(JSONObject().put("programId", programId))

    /** 1回だけの時間指定予約。[name]は予約一覧に出す名前で、録画の番組名はEPGStationが開始時刻の番組から付ける。チューナーが空いていない場合は[ReserveConflictException] */
    fun addReserve(slot: TimeSlot, name: String) = addReserve(
        JSONObject().put("timeSpecifiedOption", JSONObject().put("name", name).put("channelId", slot.channelId).put("startAt", slot.startAt).put("endAt", slot.endAt)),
    )

    /** EPGStationは500で応答し、本文のerrorsに理由を入れる */
    private fun addReserve(option: JSONObject) {
        try {
            change("POST", "/reserves", option.put("allowEndLack", ALLOW_END_LACK))
        } catch (e: HttpException) {
            throw if ("ReservationManageModelAddReserveConflict" in e.body) ReserveConflictException() else e
        }
    }

    /** 手動の予約は削除、ルール予約は除外になる */
    fun deleteReserve(id: Int) {
        change("DELETE", "/reserves/$id")
    }

    /** 除外を解除する */
    fun unskipReserve(id: Int) {
        change("DELETE", "/reserves/$id/skip")
    }

    /** 条件は[addRepeatRule]で決める */
    fun addRule(channelId: Long, keyword: String, times: List<RuleTime>, minSeconds: Long): Int {
        val search = JSONObject()
            .put("channelIds", JSONArray().put(channelId))
            .put("times", timesJson(times))
            .put("keyword", keyword)
            .put("name", true)
            .put("durationMin", minSeconds)
        return addRule(isTimeSpecification = false, search)
    }

    /** 繰り返しの時間指定予約。[name]は予約一覧に出す名前 */
    fun addRule(slot: TimeSlot, name: String) = addRule(isTimeSpecification = true, slotSearch(slot, name))

    private fun addRule(isTimeSpecification: Boolean, search: JSONObject): Int {
        val body = JSONObject()
            .put("isTimeSpecification", isTimeSpecification)
            .put("searchOption", search)
            .put("reserveOption", JSONObject().put("enable", true).put("allowEndLack", ALLOW_END_LACK).put("avoidDuplicate", false))
        return JSONObject(change("POST", "/rules", body)).getInt("ruleId")
    }

    fun enableRule(id: Int) {
        change("PUT", "/rules/$id/enable")
    }

    /** 無効にしたルールの予約はEPGStationが消す。取り消しに削除を使うと録画済み番組のruleIdが消え、まとめ番組がばらける */
    fun disableRule(id: Int) {
        change("PUT", "/rules/$id/disable")
    }

    /** PUTはルール全体を置き換えるので、取得したルールの時間帯だけ変えて送る */
    fun setRuleTimes(id: Int, times: List<RuleTime>) {
        val rule = JSONObject(get("/rules/$id"))
        rule.getJSONObject("searchOption").put("times", timesJson(times))
        change("PUT", "/rules/$id", rule)
    }

    /** 番組で探すルールも時間指定予約に変わる */
    fun setRuleSlot(id: Int, slot: TimeSlot, name: String) {
        val rule = JSONObject(get("/rules/$id")).put("isTimeSpecification", true).put("searchOption", slotSearch(slot, name))
        change("PUT", "/rules/$id", rule)
    }

    private fun slotSearch(slot: TimeSlot, name: String): JSONObject {
        val time = RuleTime(slot.week, ((slot.startAt - dayStart(slot.startAt)) / 1000).toInt(), ((slot.endAt - slot.startAt) / 1000).toInt())
        return JSONObject().put("keyword", name).put("channelIds", JSONArray().put(slot.channelId)).put("times", timesJson(listOf(time)))
    }

    private fun timesJson(times: List<RuleTime>) =
        JSONArray(times.map { JSONObject().put("week", it.week).put("start", it.start).put("range", it.range) })

    fun rules(): List<Rule> {
        val rules = JSONObject(get("/rules?limit=10000")).getJSONArray("rules")
        return (0 until rules.length()).map { parseRule(rules.getJSONObject(it)) }
    }

    /** EPGStationは録画日時の新しい順に返す */
    fun lastRecorded(ruleId: Int): Recorded? {
        val records = JSONObject(get("/recorded?ruleId=$ruleId&isHalfWidth=true&limit=1")).getJSONArray("records")
        return if (records.length() > 0) parseRecorded(records.getJSONObject(0)) else null
    }

    /** サーバーの状態を変える要求。失敗した場合も含めて、対象と結果をログに残す。戻り値は応答の本文 */
    private fun change(method: String, path: String, json: JSONObject? = null): String {
        val body = json?.toString()?.toRequestBody("application/json".toMediaType()) ?: ByteArray(0).toRequestBody()
        val summary = "$method $path ${json ?: ""}"
        try {
            val response = call(Request.Builder().url(base + path).method(method, body).build()) { it.string() }
            Log.i(TAG, "$summary -> $response")
            return response
        } catch (e: IOException) {
            Log.w(TAG, "$summary failed: $e")
            throw e
        }
    }

    private fun <T> call(request: Request, read: (ResponseBody) -> T): T = http.newCall(request).execute().use {
        if (!it.isSuccessful) throw HttpException(request, it.code, it.body.string())
        read(it.body)
    }

    /** 幅が[targetWidth]px以上を保つ範囲で縮小する */
    fun thumbnail(thumbnailId: Int, targetWidth: Int): Bitmap? {
        val bytes = get("/thumbnails/$thumbnailId") { it.bytes() }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun logo(channelId: Long): Bitmap? {
        val bytes = get("/channels/$channelId/logo") { it.bytes() }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** 取得できない放送局は含めない */
    fun logos(columns: List<Column>): Map<Long, Bitmap> = columns.mapNotNull { column ->
        try {
            logo(column.channelId)?.let { column.channelId to it }
        } catch (e: Exception) {
            // 画面を閉じて中断した場合は、残りの放送局も取得できない
            if (Thread.currentThread().isInterrupted) throw e
            Log.w(TAG, "logo ${column.channelId} failed: $e")
            null
        }
    }.toMap()

    private fun get(path: String) = get(path) { it.string() }

    private fun <T> get(path: String, read: (ResponseBody) -> T) = call(Request.Builder().url(base + path).build(), read)

    private fun parseRecorded(o: JSONObject): Recorded {
        val thumbnails = o.optJSONArray("thumbnails")
        val videoFiles = o.optJSONArray("videoFiles") ?: JSONArray()
        val ts = (0 until videoFiles.length()).map { videoFiles.getJSONObject(it) }
            .firstOrNull { it.getString("type") == "ts" }
        return Recorded(
            id = o.getInt("id"),
            channelId = o.getLong("channelId"),
            startAt = o.getLong("startAt"),
            endAt = o.getLong("endAt"),
            name = o.getString("name"),
            description = o.stringOrEmpty("description"),
            extended = o.stringOrEmpty("extended"),
            genre1 = o.intOrNull("genre1"),
            ruleId = o.intOrNull("ruleId"),
            isRecording = o.getBoolean("isRecording"),
            isProtected = o.getBoolean("isProtected"),
            thumbnailId = if (thumbnails != null && thumbnails.length() > 0) thumbnails.getInt(0) else null,
            videoFileId = ts?.getInt("id"),
            videoSize = ts?.optLong("size") ?: 0,
        )
    }

    private fun parseProgram(o: JSONObject) = Program(
        id = o.getLong("id"),
        startAt = o.getLong("startAt"),
        endAt = o.getLong("endAt"),
        name = o.getString("name"),
        description = o.stringOrEmpty("description"),
        extended = o.stringOrEmpty("extended"),
        genre1 = o.intOrNull("genre1"),
        videoResolution = o.stringOrEmpty("videoResolution"),
        audioComponentType = o.intOrNull("audioComponentType"),
    )

    private fun parseReserve(o: JSONObject, recording: List<Recorded>) = Reserve(
        id = o.getInt("id"),
        programId = if (o.isNull("programId")) null else o.getLong("programId"),
        ruleId = o.intOrNull("ruleId"),
        isSkip = o.getBoolean("isSkip"),
        isConflict = o.getBoolean("isConflict"),
        isConflictRecording = o.getBoolean("isConflict") &&
            recording.any { it.channelId == o.getLong("channelId") && it.startAt < o.getLong("endAt") && it.endAt > o.getLong("startAt") },
        isOverlap = o.getBoolean("isOverlap"),
        channelId = o.getLong("channelId"),
        startAt = o.getLong("startAt"),
        endAt = o.getLong("endAt"),
        name = o.getString("name"),
        description = o.stringOrEmpty("description"),
        extended = o.stringOrEmpty("extended"),
    )

    private fun parseRule(o: JSONObject): Rule {
        val search = o.getJSONObject("searchOption")
        val times = search.optJSONArray("times") ?: JSONArray()
        return Rule(
            id = o.getInt("id"),
            channelId = search.optJSONArray("channelIds")?.takeIf { it.length() == 1 }?.getLong(0),
            times = (0 until times.length()).map { times.getJSONObject(it) }.filter { it.has("start") && it.has("range") }
                .map { RuleTime(it.getInt("week"), it.getInt("start"), it.getInt("range")) },
            keyword = search.stringOrEmpty("keyword"),
            enable = o.getJSONObject("reserveOption").getBoolean("enable"),
            isTimeSpecification = o.getBoolean("isTimeSpecification"),
            hasOtherConditions = listOf("keyRegExp", "description", "extended", "isFree").any { search.optBoolean(it) } ||
                listOf("genres", "searchPeriods").any { (search.optJSONArray(it)?.length() ?: 0) > 0 } ||
                search.stringOrEmpty("ignoreKeyword").isNotEmpty() || !search.isNull("durationMax"),
        )
    }

    // isNullはキーが無い場合もtrue
    private fun JSONObject.intOrNull(key: String) = if (isNull(key)) null else getInt(key)
    private fun JSONObject.stringOrEmpty(key: String) = if (isNull(key)) "" else getString(key)
}
