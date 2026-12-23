package com.njm2360.epgstationtv.live

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.TabStopSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.player.BroadcastTsExtractorsFactory
import com.njm2360.epgstationtv.player.PlayerActivity
import com.njm2360.epgstationtv.reserve.ReserveControl
import com.njm2360.epgstationtv.ui.*
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * テレビの視聴画面
 *
 * 接続している間、サーバーのチューナーを1つ使う。画面を離れた時は接続を切ってチューナーを空ける
 * 同じ放送局の録画や視聴とはチューナーを共用する。ほかの放送局でチューナーが埋まっている場合は選局できない
 * 録画は視聴より優先され、チューナーが足りない場合は録画開始の少し前に視聴の接続が切られる
 */
@OptIn(UnstableApi::class)
class LiveActivity : PlayerActivity() {

    override val tag = TAG
    private val worker = Worker(this, TAG)

    // 番組情報の取得で選局を待たせないよう別スレッドにする
    private val scheduleWorker = Worker(this, TAG)
    private val reserveControl = ReserveControl(this, scheduleWorker)

    /** 0は未定。前回の放送局も指定も無い場合は、番組情報を取得した後に先頭の放送局にする */
    private var channelId = 0L
    private var columns = emptyList<Column>()
    private var logos = emptyMap<Long, Bitmap>()

    private lateinit var logoView: ImageView
    private lateinit var keyText: TextView
    private lateinit var titleText: TextView
    private lateinit var channelText: TextView
    private lateinit var periodText: TextView
    private lateinit var recordingMark: View
    private lateinit var stateText: TextView

    /** 選局の後、最初のコマが出たか */
    private var playing = false

    /** 映らない理由。選局中と視聴中はnull */
    private var failure: String? = null

    /** データ放送。dボタンを押してから選局するまで動かす。TSを読むスレッドからも読む */
    @Volatile private var bml: BmlView? = null
    private lateinit var receivingText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        channelId = intent.getLongExtra(EXTRA_CHANNEL_ID, store.lastChannel())
        player.playWhenReady = true
        receivingText = stateLabel(16f).apply {
            text = "データ取得中"
            visibility = View.GONE
        }
        root.addView(receivingText, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED) return
                Log.w(TAG, "stream ended")
                onDisconnected("視聴できません")
            }

            override fun onRenderedFirstFrame() {
                if (playing) return
                Log.i(TAG, "playing channel=$channelId")
                playing = true
                if (timeBar.isOpen) showTimeBar()
            }

            override fun onPlayerError(error: PlaybackException) {
                val body = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseBody?.decodeToString().orEmpty()
                Log.w(TAG, "player error ${error.errorCodeName}: ${error.cause} $body")
                // EPGStationは500で応答し、本文にMirakurunのエラーを入れる
                onDisconnected(if ("Tuner Resource Unavailable" in body) NO_TUNER else "視聴できません")
            }
        })
    }

    // EPGStationは配信の開始を1つずつ処理する。ほかの選局がチューナーを待つ時間（約12秒）と、この選局の待ち時間の合計より長く待つ
    private val http by lazy { Api.http.newBuilder().readTimeout(30, TimeUnit.SECONDS).build() }

    override fun mediaSourceFactory(): MediaSource.Factory = DefaultMediaSourceFactory(
        LiveDataSource.Factory(
            OkHttpDataSource.Factory(http),
            onStreamsChanged = { uri -> worker.post { reconnect(uri) } },
            onDataPacket = { packet -> bml?.feed(packet) }
        ),
        BroadcastTsExtractorsFactory(recording = false)
    ).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
        // 選局の失敗は、サーバーが十数秒待った後の結果なので再試行しない
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
    })

    // ----選局----

    private fun select(id: Long, delayMs: Long = 0) {
        Log.i(TAG, "select channel=$id")
        channelId = id
        store.saveLastChannel(id)
        playing = false
        failure = null
        closeBml()
        player.stop()
        playerView.setKeepContentOnPlayerReset(false)
        player.clearMediaItems()
        // 音声の選択は放送局を替えると主音声に戻す
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
        showTimeBar()
        handler.removeCallbacks(connect)
        handler.postDelayed(connect, delayMs)
    }

    private val connect = Runnable {
        val id = channelId
        worker.execute {
            val url = try {
                Api.liveUrl(id)
            } catch (e: Exception) {
                worker.logWarning("live url", e)
                null
            }
            worker.post {
                if (id != channelId || !isStarted) return@post
                if (url == null) return@post fail("視聴できません")
                player.setMediaItem(MediaItem.fromUri(url))
                player.prepare()
            }
        }
    }

    /** 音声・字幕の構成が変わった放送を読み直す。つなぎ直す間は最後のコマを残す */
    private fun reconnect(uri: Uri) {
        if (!isStarted || uri != player.currentMediaItem?.localConfiguration?.uri) return
        Log.i(TAG, "streams changed channel=$channelId")
        playing = false
        playerView.setKeepContentOnPlayerReset(true)
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
    }

    /** 一覧と上下キーで選べる放送局か。サブチャンネルは番組を放送している間だけ選べる */
    private fun Column.isSelectable(now: Long) = isMain || programAt(now) != null

    /** 前後の放送局。放送局は環状に並ぶ */
    private fun selectNext(delta: Int) {
        val now = System.currentTimeMillis()
        val index = columns.indexOfFirst { it.channelId == channelId }
        val next = (1..columns.size).map { columns[Math.floorMod(index + it * delta, columns.size)] }.firstOrNull { it.isSelectable(now) } ?: return
        // 続けて押した場合に、通り過ぎる放送局へ接続しない
        select(next.channelId, SELECT_DELAY_MS)
    }

    override fun submenuItems() = bmlItems() + listOf(
        "番組内容" to detailAction(),
        recordItem()
    ) + super.submenuItems() + listOf(
        "3桁入力選局" to if (columns.isEmpty()) null else ::showNumberInput,
        "サブチャンネル選局" to columns.firstOrNull { it.channelId == channelId }?.let { { showSubchannels(it.networkId) } }
    )

    /** 視聴中の局のチャンネルの一覧。サブチャンネルが番組を放送していない場合も、1項目の一覧を出す */
    private fun showSubchannels(networkId: Int) = showStations("サブチャンネル選局") { it.networkId == networkId }

    /** 番組を放送していないサブチャンネルも選べる */
    private fun showNumberInput() = showInput("3桁入力選局", "", InputType.TYPE_CLASS_NUMBER) { number ->
        val column = columns.firstOrNull { it.number == number.trim().padStart(3, '0') }
        if (column == null) toast("放送局がありません") else select(column.channelId)
    }

    /** 視聴中に切れた場合は、録画がチューナーを使ったかを確かめて選局し直す。選局の失敗は[reason]を表示する */
    private fun onDisconnected(reason: String) {
        if (!playing) return fail(reason)
        Log.i(TAG, "disconnected channel=$channelId")
        playing = false
        showTimeBar()
        val id = channelId
        worker.execute {
            val list = try {
                Api.reserves()
            } catch (e: Exception) {
                worker.logWarning("reserves", e)
                null
            }
            worker.post {
                if (id != channelId || !isStarted) return@post
                if (list == null) return@post fail(reason)
                reserveControl.set(list)
                val now = System.currentTimeMillis()
                val recording = recordingReserves(now)
                val started = recording.firstOrNull()?.takeIf { now < it.startAt + RECORDING_START_MS }
                if (started == null || recording.any { it.channelId == id }) return@post select(id)
                toast("録画が始まるため、録画する放送局に切り替えました")
                select(started.channelId)
            }
        }
    }

    private fun fail(reason: String) {
        // チューナー不足はサーバーの正常な応答
        Log.println(if (reason == NO_TUNER) Log.WARN else Log.ERROR, TAG, "failed channel=$channelId $reason")
        failure = reason
        showTimeBar()
        if (reason == NO_TUNER) showPrograms()
    }

    /** 録画中の予約。開始時刻の新しい順 */
    private fun recordingReserves(now: Long) = reserveControl.reserves.filter { it.isRecordingAt(now) }.sortedByDescending { it.startAt }

    /** 視聴中の放送局の録画中の予約。前後の番組の予約が重なる間は、先に始まった予約 */
    private fun recordingReserve(now: Long) = recordingReserves(now).lastOrNull { it.channelId == channelId }

    // ----データ放送----

    /** リモコンに無いdボタン・色ボタン・数字ボタンの代わり */
    private fun bmlItems(): List<Pair<CharSequence, (() -> Unit)?>> {
        val dButton = "dボタン" to if (playing) ::pressDButton else null
        val view = bml?.takeIf { it.isShowing } ?: return listOf(dButton)

        fun color(name: String, color: Int, key: Int) = SpannableStringBuilder().append("■ ", ForegroundColorSpan(color), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE).append(name) to { view.press(key) }
        return listOf(
            dButton,
            color("青", 0xFF0072D6.toInt(), BmlView.KEY_BLUE),
            color("赤", 0xFFC90000.toInt(), BmlView.KEY_RED),
            color("緑", 0xFF1B8700.toInt(), BmlView.KEY_GREEN),
            color("黄", 0xFFE3B200.toInt(), BmlView.KEY_YELLOW),
            "数字入力" to {
                showInput("数字入力", "", InputType.TYPE_CLASS_NUMBER) { digits ->
                    digits.filter { it in '0'..'9' }.forEach { view.press(BmlView.KEY_DIGIT_0 + (it - '0')) }
                }
            }
        )
    }

    /** 画面を消した後も選局するまで動かし続けるので、次はすぐに出る */
    private fun pressDButton() {
        bml?.let { return it.press(BmlView.KEY_DATA) }
        Log.i(TAG, "open data broadcasting")
        receivingText.visibility = View.VISIBLE
        bml = BmlView(this, store.zipCode(), bmlListener).also { root.addView(it, root.indexOfChild(playerView) + 1, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
    }

    private fun closeBml() {
        val view = bml ?: return
        bml = null
        root.removeView(view)
        view.destroy()
        receivingText.visibility = View.GONE
        bmlListener.onVideoRect(null)
    }

    private val bmlListener = object : BmlView.Listener {
        /** 映像をデータ放送の画面の中の位置に置く */
        override fun onVideoRect(rect: BmlView.VideoRect?) {
            clock?.visibility = if (rect == null) View.VISIBLE else View.GONE
            playerView.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                if (rect == null) return@apply
                width = ((rect.right - rect.left) * root.width).roundToInt()
                height = ((rect.bottom - rect.top) * root.height).roundToInt()
                leftMargin = (rect.left * root.width).roundToInt()
                topMargin = (rect.top * root.height).roundToInt()
            }
        }

        override fun onReceiving(receiving: Boolean) {
            receivingText.visibility = if (receiving) View.VISIBLE else View.GONE
        }

        override fun onInput(number: Boolean, value: String) = showInput("文字入力", value, if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT) { bml?.submitInput(it) }

        override fun onError(message: String) = toast(message)

        override fun onTune(networkId: Int, serviceId: Int) {
            // MirakurunのサービスIDの付け方
            val id = networkId * 100_000L + serviceId
            if (columns.any { it.channelId == id }) select(id)
        }

        override fun onUnavailable() {
            closeBml()
            toast("データ放送を表示できません")
        }
    }

    /** データ放送の画面が出ている間に、データ放送に渡すキー */
    private fun bmlKey(keyCode: Int) = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> BmlView.KEY_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> BmlView.KEY_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> BmlView.KEY_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> BmlView.KEY_RIGHT
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> BmlView.KEY_ENTER
        KeyEvent.KEYCODE_BACK -> BmlView.KEY_BACK
        else -> null
    }

    // ----番組情報----

    private val refresh = object : Runnable {
        override fun run() {
            loadSchedule()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private fun loadSchedule() = scheduleWorker.execute {
        try {
            val now = System.currentTimeMillis()
            val newColumns = Api.schedules(now, now + SCHEDULE_SPAN_MS, all = true)
            val newReserves = Api.reserves()
            val newRules = Api.rules()
            scheduleWorker.post {
                columns = newColumns
                reserveControl.set(newReserves, newRules)
                if (channelId == 0L && isStarted) columns.firstOrNull { it.isMain }?.let { select(it.channelId) }
            }
            if (logos.isEmpty()) {
                val newLogos = Api.logos(newColumns)
                scheduleWorker.post { logos = newLogos }
            }
        } catch (e: Exception) {
            scheduleWorker.logWarning("schedule", e)
            scheduleWorker.post { if (channelId == 0L) fail("番組情報を取得できません") }
        }
    }

    /** 放送中の番組の一覧。録画中の放送局は、チューナーの空きが無くても選局できる */
    private fun showPrograms() = showStations("放送中の番組") { true }

    private fun showStations(title: String, filter: (Column) -> Boolean) {
        val now = System.currentTimeMillis()
        val stations = columns.filter { it.isSelectable(now) && filter(it) }
        if (stations.isEmpty()) return
        val recording = recordingReserves(now).map { it.channelId }
        val paint = label(17f).paint
        showMenu(
            title,
            stations.map { column ->
                val text = SpannableStringBuilder("${column.number} ${column.name}\t")
                if (column.channelId in recording) text.append("● ", ForegroundColorSpan(MARK_RED), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.append(column.programAt(now)?.let { programName(it.name) } ?: "")
                text.setSpan(TabStopSpan.Standard(dp(LIST_NAME_DP)), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                // タブのある行はTextViewが末尾を省略しない
                val tab = text.indexOf("\t") + 1
                text.replace(tab, text.length, TextUtils.ellipsize(text.subSequence(tab, text.length), paint, dp(LIST_PROGRAM_DP).toFloat(), TextUtils.TruncateAt.END))
                // 視聴中の放送局は選局し直さない。選局に失敗して映っていない場合は、同じ放送局でも選局し直す
                text to { if (column.channelId != channelId || failure != null) select(column.channelId) }
            },
            focus = stations.indexOfFirst { it.channelId == channelId }.coerceAtLeast(0),
            widthDp = LIST_NAME_DP + LIST_PROGRAM_DP + 60,
            loop = true,
            itemGravity = Gravity.START
        )
    }

    /** 視聴中の番組の番組内容を開く。視聴は続ける。番組情報が無い場合はnull */
    private fun detailAction(): (() -> Unit)? {
        val column = columns.firstOrNull { it.channelId == channelId } ?: return null
        val program = column.programAt(System.currentTimeMillis()) ?: return null
        return { reserveControl.showDetail(program, column, onWatch = {}) }
    }

    // ----視聴中の番組の録画----

    /** 視聴中の番組を録画する項目。録画中の場合は停止する項目。番組情報が無い場合は選べない */
    private fun recordItem(): Pair<CharSequence, (() -> Unit)?> {
        val now = System.currentTimeMillis()
        recordingReserve(now)?.let { return "録画を停止" to { reserveControl.stop(it) } }
        val id = channelId
        val program = columns.firstOrNull { it.channelId == id }?.programAt(now) ?: return "録画する" to null
        val r = reserveControl.byProgram[program.id]
        return "録画する" to {
            when {
                r == null -> confirmRecord(program) { reserveControl.reserve(program, id) }

                // 停止した毎週予約の回など。EPGStationは除外した予約がある番組へのPOST /reservesにエラーを返すので、除外を解除する
                r.isSkip -> confirmRecord(program) { reserveControl.register { Api.unskipReserve(r.id) } }

                else -> reserveControl.edit(r)
            }
        }
    }

    private fun confirmRecord(p: Program, record: () -> Unit) = showMenu("録画", listOf("はい" to record, "いいえ" to {}), message = TextUtils.concat("放送中の番組を録画しますか？\n", programName(p.name)))

    // ----録画開始のお知らせ----

    /** 知らせた予約の、予約IDと開始時刻。開始時刻が変わった予約は知らせ直す */
    private val noticed = mutableSetOf<Pair<Int, Long>>()

    override fun onTick() {
        val now = System.currentTimeMillis()
        // 重複している予約も、EPGStationは録画を試みて視聴のチューナーを使うことがあるので知らせる
        val starting = reserveControl.reserves.filter {
            !it.isSkip && !it.isOverlap && it.startAt in now..now + NOTICE_LEAD_MS && noticed.add(it.id to it.startAt)
        }
        if (starting.isEmpty()) return
        val lines = mutableListOf<CharSequence>("まもなく録画が始まります")
        starting.forEach { r ->
            val station = columns.firstOrNull { it.channelId == r.channelId }?.name.orEmpty()
            lines += TextUtils.concat("${formatTime(r.startAt)} $station ", programName(r.name))
        }
        // EPGStationのAPIではチューナーの空きが分からない。視聴中の局を録画する場合だけ、チューナーを共用するので放送局が切り替わらない
        val networkId = columns.firstOrNull { it.channelId == channelId }?.networkId
        val shared = columns.filter { it.networkId == networkId }.map { it.channelId }
        if (reserveControl.reserves.none { it.channelId in shared && it.isRecordingAt(starting.first().startAt) }) {
            lines += "チューナーが足りない場合は録画する放送局に切り替わります"
        }
        toast(lines.reduce { text, line -> TextUtils.concat(text, "\n", line) })
    }

    // ----番組情報の表示とキー----

    /** 左に放送局のロゴとリモコンの数字ボタン、その下に3桁番号。右に番組名、その下に放送時間と録画中の印 */
    override fun buildTimeBarContent(): View {
        logoView = ImageView(this)
        keyText = label(18f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = rounded(BAND_COLOR, 2, ROW_LINE_COLOR)
        }
        // 番組名の文字によって高さが変わると、選局のたびに表示がずれる
        titleText = titleLabel().apply { isFallbackLineSpacing = false }
        channelText = timeBarLabel(16f)
        periodText = timeBarLabel(16f)
        // MARK_REDは暗い帯の上では見えにくい
        recordingMark = label(16f, 0xFFFF5A4D.toInt()).apply { text = "●" }
        stateText = stateLabel(16f)
        val station = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(logoView, LinearLayout.LayoutParams(dp(48), dp(27)))
            addView(keyText, LinearLayout.LayoutParams(dp(30), dp(27)).apply { leftMargin = dp(6) })
        }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(station, LinearLayout.LayoutParams(dp(STATION_DP), WRAP_CONTENT))
            addView(titleText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(channelText, LinearLayout.LayoutParams(dp(STATION_DP), WRAP_CONTENT))
            addView(periodText)
            addView(recordingMark, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(12) })
            addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
            addView(stateText)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(top)
            addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
    }

    /** 映るまでは消さない */
    override fun isTimeBarPinned() = !playing

    override fun updateTimeBar() {
        val now = System.currentTimeMillis()
        val column = columns.firstOrNull { it.channelId == channelId }
        val program = column?.programAt(now)
        logoView.setImageBitmap(logos[channelId])
        // 3桁番号の上2桁がリモコンの数字ボタンの番号
        keyText.text = column?.number?.dropLast(1)?.trimStart('0')
        keyText.visibility = if (column == null) View.INVISIBLE else View.VISIBLE
        channelText.text = column?.let { "$BROADCAST_LABEL ${it.number}" }
        titleText.text = program?.let { programName(it.name) }
        periodText.text = program?.let { "${formatTime(it.startAt)}～${formatTime(it.endAt)}" }
        recordingMark.visibility = if (recordingReserve(now) != null) View.VISIBLE else View.GONE
        stateText.text = failure ?: "選局中"
        stateText.visibility = if (playing) View.INVISIBLE else View.VISIBLE
    }

    private val repeatThrottle = KeyRepeatThrottle()

    override fun dispatchKeyEvent(keyEvent: KeyEvent): Boolean {
        val event = longPressMenu.translate(keyEvent) ?: return true
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        bml?.takeIf { it.isShowing }?.let { view ->
            bmlKey(event.keyCode)?.let { key ->
                view.press(key)
                return true
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> selectNext(1)

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> selectNext(-1)

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (event.repeatCount == 0) toggleTimeBar()

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (columns.isNotEmpty()) {
                playKeySound(event.keyCode)
                showPrograms()
            }

            KeyEvent.KEYCODE_MENU -> showSubmenu()

            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    override fun onStart() {
        super.onStart()
        refresh.run()
        if (channelId != 0L) select(channelId) else showTimeBar()
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(connect)
        closeBml()
        player.stop()
        super.onStop()
    }

    companion object {
        private const val TAG = "Live"
        private const val EXTRA_CHANNEL_ID = "channel_id"
        private const val NO_TUNER = "チューナーが空いていません"

        // 放送中の番組の一覧の、放送局と番組名の欄の幅
        private const val LIST_NAME_DP = 210
        private const val LIST_PROGRAM_DP = 530

        /** 番組情報の、放送局の欄の幅 */
        private const val STATION_DP = 100

        /** キーを続けて押す間隔より長くする。短いと途中の放送局の配信開始がEPGStationにたまり、最後の選局が時間切れになる */
        private const val SELECT_DELAY_MS = 800L

        /** 視聴が切れた原因を録画とみなす、録画の開始時刻からの時間 */
        private const val RECORDING_START_MS = MINUTE

        /** 録画の開始を知らせる時間。EPGStationが録画のためにチューナーを使い始める、開始時刻の15秒前より長くする */
        private const val NOTICE_LEAD_MS = 30_000L

        /** 番組の延長や変更を反映する間隔 */
        private const val REFRESH_INTERVAL_MS = 5 * MINUTE

        /** 放送を休止している放送局も並べられるように、次の番組が入る長さにする */
        private const val SCHEDULE_SPAN_MS = 12 * HOUR

        /** [channelId]がnullの場合は前回の放送局 */
        fun start(activity: Activity, channelId: Long? = null) = start(
            activity,
            Intent(activity, LiveActivity::class.java).apply {
                channelId?.let { putExtra(EXTRA_CHANNEL_ID, it) }
            }
        )
    }
}
