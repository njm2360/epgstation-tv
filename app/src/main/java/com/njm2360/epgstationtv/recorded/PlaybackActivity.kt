package com.njm2360.epgstationtv.recorded

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.player.BroadcastTsExtractorsFactory
import com.njm2360.epgstationtv.player.PlayerActivity
import com.njm2360.epgstationtv.ui.*

@OptIn(UnstableApi::class)
class PlaybackActivity : PlayerActivity() {

    override val tag = TAG
    private val worker = Worker(this, TAG)
    private var recordedId = 0
    private var videoId = 0

    /** 読み込みのスレッドからも読む */
    @Volatile private var recording = false

    /** 録画中に再生を始めた場合の、[recordedAt]の時点で録画済みの長さ */
    private var recordedMs = C.TIME_UNSET
    private var recordedAt = 0L
    private var ended = false
    private var started = false

    /** まとめ番組の中から再生した場合に、続けて再生する番組のID。再生する順 */
    private var nextIds = emptyList<Int>()
    private var next: Recorded? = null

    /** 正は早送り、負は早戻しの段。0は通常再生 */
    private var trickLevel = 0
    private var stepAt = 0L

    /** 通常再生の速度。早送り・早戻しの後もこの速度に戻す */
    private var speed = NORMAL_SPEED

    override val submenuAdjust = AdjustRow(
        "再生速度",
        value = ::speedText,
        canMove = { SPEEDS.indexOf(speed) + it in SPEEDS.indices },
        move = { setSpeed(SPEEDS[SPEEDS.indexOf(speed) + it]) }
    )

    private lateinit var stateMark: StateMarkView
    private lateinit var speedLabel: TextView
    private lateinit var errorText: TextView
    private lateinit var titleText: TextView
    private lateinit var startText: TextView
    private lateinit var endText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var nextBanner: View
    private lateinit var nextTitle: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        recordedId = intent.getIntExtra(EXTRA_RECORDED_ID, 0)
        videoId = intent.getIntExtra(EXTRA_VIDEO_ID, 0)
        recording = intent.getBooleanExtra(EXTRA_RECORDING, false)
        nextIds = intent.getIntArrayExtra(EXTRA_NEXT_IDS)!!.toList()
        super.onCreate(savedInstanceState)
        store.saveLastPlayed(recordedId)
        nextBanner = buildNextBanner()
        addContentView(nextBanner, FrameLayout.LayoutParams(dp(640), dp(30), Gravity.BOTTOM or Gravity.END))
        titleText.text = programName(intent.getStringExtra(EXTRA_NAME).orEmpty())
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                // 映像が出る前に消えないように、最初のSTATE_READYから5秒表示する
                if (state == Player.STATE_READY && !started) {
                    Log.i(TAG, "ready")
                    started = true
                    showTimeBar()
                }
                if (state == Player.STATE_ENDED) end()
            }

            override fun onRenderedFirstFrame() {
                // シーク後の最初のコマが出てから次のシークを出す。一定間隔だとコマが出る前に次のシークで上書きされ、画面が止まる
                if (isStepping()) {
                    handler.removeCallbacks(step)
                    handler.postDelayed(step, (FRAME_INTERVAL_MS - (SystemClock.elapsedRealtime() - stepAt)).coerceAtLeast(0))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "player error ${error.errorCodeName}: ${error.cause}", error)
                stateMark.visibility = View.GONE
                errorText.visibility = View.VISIBLE
                showTimeBar()
            }
        })

        val start = if (intent.getBooleanExtra(EXTRA_FROM_START, false)) 0 else store.position(recordedId)
        Log.i(TAG, "play recorded=$recordedId start=${formatDuration(start)} recording=$recording")
        player.setMediaItem(MediaItem.fromUri(Api.videoUrl(videoId)), start)
        player.prepare()
        player.playWhenReady = true
        showTimeBar()
        loadNext()
    }

    override fun submenuItems() = listOf("番組内容" to ::showInfo) + super.submenuItems()

    private fun showInfo() = worker.execute {
        try {
            val recorded = Api.recorded(recordedId)
            val channel = Api.channels()[recorded.channelId]
            worker.post { showRecordedDescription(recorded, channel) }
        } catch (e: Exception) {
            worker.logError("info", e)
            worker.post { toast("番組内容を取得できません") }
        }
    }

    private fun loadNext() {
        val id = nextIds.firstOrNull() ?: return
        worker.execute {
            try {
                val recorded = Api.recorded(id)
                worker.post {
                    next = recorded
                    nextTitle.text = programName(recorded.name)
                }
            } catch (e: Exception) {
                worker.logWarning("next", e)
            }
        }
    }

    /** 最後まで再生したことにして閉じる。次の番組がある場合は続けて再生する */
    private fun end() {
        if (ended) return
        Log.i(TAG, "ended next=${next?.id}")
        ended = true
        store.clearPosition(recordedId)
        store.setWatched(recordedId)
        next?.let {
            // この画面のonDestroyは次の画面が再生を始めた後になるので、デコーダを先に解放する
            player.stop()
            start(this, it, fromStart = false, nextIds.drop(1))
        }
        finish()
    }

    // OkHttpを使う理由とRangeの区切り方はChunkedRangeDataSourceを参照
    override fun mediaSourceFactory() = DefaultMediaSourceFactory(
        ChunkedRangeDataSource.Factory(OkHttpDataSource.Factory(Api.http)) { recording },
        BroadcastTsExtractorsFactory(recording)
    )

    private val repeatThrottle = KeyRepeatThrottle()

    /** 早送り・早戻しのキーを最後に受け付けた時刻 */
    private var trickKeyAt = 0L

    /** 長押しで繰り返すのはスキップと早送り・早戻しだけ。再生・一時停止や再生バーの切り替えは単押しのみ */
    private fun accept(event: KeyEvent) = when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> repeatThrottle.accept(event)

        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
            // 端に着いて通常再生に戻った後と、次の番組の再生を始めた後は、押し続けていても早送り・早戻しを始めない
            val accepted = event.repeatCount == 0 || (trickLevel != 0 && event.eventTime - trickKeyAt >= TRICK_REPEAT_MS)
            if (accepted) trickKeyAt = event.eventTime
            accepted
        }

        else -> event.repeatCount == 0
    }

    override fun dispatchKeyEvent(keyEvent: KeyEvent): Boolean {
        val event = longPressMenu.translate(keyEvent) ?: return true
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!accept(event)) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                if (trickLevel != 0) {
                    setTrickLevel(0)
                } else {
                    player.playWhenReady = !player.playWhenReady
                    Log.i(TAG, if (player.playWhenReady) "resume" else "pause")
                    showTimeBar()
                }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> setTrickLevel(if (trickLevel > 0) minOf(trickLevel + 1, RATES.size) else 1)

            KeyEvent.KEYCODE_MEDIA_REWIND -> setTrickLevel(if (trickLevel < 0) maxOf(trickLevel - 1, -RATES.size) else -1)

            KeyEvent.KEYCODE_DPAD_RIGHT -> seekBy(30_000)

            KeyEvent.KEYCODE_DPAD_LEFT -> seekBy(-10_000)

            KeyEvent.KEYCODE_DPAD_UP -> toggleTimeBar()

            KeyEvent.KEYCODE_DPAD_DOWN -> if (nextBanner.visibility == View.VISIBLE) end() else toggleTimeBar()

            KeyEvent.KEYCODE_MENU -> showSubmenu()

            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** 録画中に再生を始めた場合、プレーヤーの長さは使えない（BroadcastTsExtractorsFactory.GrowingExtractor参照） */
    private fun durationMs() = when {
        recordedMs == C.TIME_UNSET -> player.duration
        recording -> recordedMs + SystemClock.elapsedRealtime() - recordedAt
        else -> recordedMs
    }

    /** スキップと早送りで進める位置の上限。録画中は、続きを読み込みながら再生できるように最新の位置より手前にする */
    private fun seekLimit(): Long {
        val duration = durationMs()
        return when {
            duration == C.TIME_UNSET -> Long.MAX_VALUE
            recording -> maxOf(duration - LATEST_MARGIN_MS, player.currentPosition)
            else -> duration
        }
    }

    /** EPGStationは長さの取得のたびにffprobeを実行するので、長さは最初と録画の終了時だけ取得する */
    private val pollRecording: Runnable = Runnable {
        val hasLength = recordedMs != C.TIME_UNSET
        worker.execute {
            try {
                val stillRecording = Api.recorded(recordedId).isRecording
                if (!hasLength || !stillRecording) {
                    val length = Api.videoDuration(videoId)
                    val now = SystemClock.elapsedRealtime()
                    worker.post {
                        recordedMs = length
                        recordedAt = now
                        recording = stillRecording
                        if (!stillRecording) Log.i(TAG, "recording ended at ${formatDuration(length)}")
                    }
                }
            } catch (e: Exception) {
                worker.logWarning("poll", e)
            }
            worker.post {
                handler.removeCallbacks(pollRecording)
                if (recording && isStarted) handler.postDelayed(pollRecording, POLL_INTERVAL_MS)
            }
        }
    }

    private fun seekBy(deltaMs: Long) {
        if (trickLevel != 0) setTrickLevel(0)
        val target = (player.currentPosition + deltaMs).coerceIn(0, seekLimit())
        Log.i(TAG, "seek ${formatDuration(player.currentPosition)} -> ${formatDuration(target)}")
        player.seekTo(target)
        showTimeBar()
    }

    private fun speedText() = "${speed}倍"

    private fun setSpeed(value: Float) {
        Log.i(TAG, "speed $speed -> $value")
        speed = value
        if (trickLevel == 0) player.playbackParameters = PlaybackParameters(speed)
        submenuAdjust.refresh()
        updateTimeBar()
    }

    /** 早戻しは負 */
    private fun trickRate() = when {
        trickLevel > 0 -> RATES[trickLevel - 1]
        trickLevel < 0 -> -RATES[-trickLevel - 1]
        else -> 1f
    }

    /** 速度指定は8〜10倍を超えると読み込みが追いつかずに止まり、逆再生もできない。範囲外の段は一時停止のままシークを繰り返す（一時停止中もシーク後の1コマは出る） */
    private fun isStepping() = trickRate() !in 1f..MAX_SPEED

    private fun setTrickLevel(level: Int) {
        if (level == trickLevel) return
        Log.i(TAG, "trick level $trickLevel -> $level")
        trickLevel = level
        handler.removeCallbacks(step)
        // 音声トラックを止める。音量0だけだとAACデコーダが再生クロックを進めるので、速度が上がらない
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, level != 0).build()
        if (isStepping()) {
            player.playbackParameters = PlaybackParameters.DEFAULT
            player.playWhenReady = false
            stepAt = SystemClock.elapsedRealtime() - FRAME_INTERVAL_MS
            step.run()
        } else {
            player.playbackParameters = PlaybackParameters(if (level == 0) speed else trickRate())
            player.playWhenReady = true
        }
        showTimeBar()
    }

    /** 前回のシークからの経過時間×段の速さだけ進める。端に着いたら通常再生に戻す */
    private val step: Runnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        val limit = seekLimit()
        val target = (player.currentPosition + (trickRate() * (now - stepAt)).toLong()).coerceIn(0, limit)
        stepAt = now
        player.seekTo(target)
        // 最初のコマが出ない場合に止まらないよう、一定時間で次のシークを出す
        handler.postDelayed(step, STEP_TIMEOUT_MS)
        if (target == 0L || target == limit) setTrickLevel(0)
    }

    /** 上に番組名、その下に左から再生状態・経過時間・再生位置・総再生時間 */
    override fun buildTimeBarContent(): View {
        stateMark = StateMarkView(this, RATES.size)
        speedLabel = timeBarLabel(20f)
        errorText = stateLabel(20f).apply {
            text = "再生できません"
            visibility = View.GONE
        }
        titleText = titleLabel()
        startText = timeBarLabel(20f)
        endText = timeBarLabel(20f)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x66FFFFFF)
        }
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(stateMark, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(speedLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
            addView(errorText)
            addView(startText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(16) })
            addView(progress, LinearLayout.LayoutParams(0, dp(8), 1f).apply { setMargins(dp(16), 0, dp(16), 0) })
            addView(endText)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleText)
            addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
    }

    /** 次の番組名と、すぐに再生するキー。字幕と重ならないように、左下の時計と同じ高さにして右下の角に付ける */
    private fun buildNextBanner() = LinearLayout(this).apply {
        fun text(sizeSp: Float) = label(sizeSp, OVERLAY_TEXT_COLOR).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0xCC000000.toInt())
        setPadding(dp(12), 0, dp(12), 0)
        visibility = View.GONE
        nextTitle = text(17f)
        addView(nextTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(text(15f).apply { text = "▼ で次を再生" }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(16) })
    }

    /** 最初のSTATE_READYまでと、一時停止中・早送り/早戻し中・エラー後は消さない */
    override fun isTimeBarPinned() = !started || player.playerError != null || !player.playWhenReady || trickLevel != 0

    override fun updateTimeBar() {
        stateMark.show(trickLevel, paused = !player.playWhenReady)
        speedLabel.text = speedText()
        speedLabel.visibility = if (speed == NORMAL_SPEED || trickLevel != 0 || player.playerError != null) View.GONE else View.VISIBLE
        val position = player.currentPosition
        val duration = durationMs()
        startText.text = formatDuration(position)
        endText.text = if (duration == C.TIME_UNSET) "--:--" else formatDuration(duration)
        progress.progress = if (duration > 0) (position * 1000 / duration).toInt() else 0
    }

    override fun onTick() {
        val nearEnd = !recording && seekLimit() - player.currentPosition <= NEXT_BANNER_MS
        nextBanner.visibility = if (next != null && nearEnd) View.VISIBLE else View.GONE
        // シークを繰り返さない段の早送りと、等速より速い再生は、最新の位置に追いついたら等速の通常再生に戻す
        if (recording && trickLevel > 0 && !isStepping() && player.currentPosition >= seekLimit()) setTrickLevel(0)
        if (recording && trickLevel == 0 && speed > NORMAL_SPEED && player.currentPosition >= seekLimit()) setSpeed(NORMAL_SPEED)
    }

    override fun onStart() {
        super.onStart()
        if (recording) handler.post(pollRecording)
    }

    override fun onStop() {
        handler.removeCallbacks(pollRecording)
        // 早送り・早戻しを止めて音声と速度を戻す。復帰時は一時停止にしておく
        if (trickLevel != 0) setTrickLevel(0)
        player.playWhenReady = false
        if (!ended) {
            val position = player.currentPosition
            Log.i(TAG, "stop at ${formatDuration(position)}")
            store.savePosition(recordedId, position)
            if (position >= WATCHED_MS) store.setWatched(recordedId)
        }
        super.onStop()
    }

    companion object {
        private const val TAG = "Playback"
        private const val EXTRA_RECORDED_ID = "recorded_id"
        private const val EXTRA_VIDEO_ID = "video_id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_FROM_START = "from_start"
        private const val EXTRA_RECORDING = "recording"
        private const val EXTRA_NEXT_IDS = "next_ids"
        private const val WATCHED_MS = 30_000L

        /** 終わりのこの時間だけ次の番組名を出す */
        private const val NEXT_BANNER_MS = 30_000L

        private const val NORMAL_SPEED = 1f

        /** 2倍では、実機で表示されるコマが毎秒10程度に減る */
        private val SPEEDS = listOf(0.8f, NORMAL_SPEED, 1.3f, 1.6f)

        /** 段ごとの倍速 */
        private val RATES = listOf(2f, 10f, 30f, 60f, 120f)
        private const val MAX_SPEED = 8f

        /** シークを繰り返す段でのコマ更新の最短間隔 */
        private const val FRAME_INTERVAL_MS = 400L
        private const val STEP_TIMEOUT_MS = 1_500L

        /** 早送り・早戻しのキーを押し続けた場合に段を上げる間隔 */
        private const val TRICK_REPEAT_MS = 500L
        private const val POLL_INTERVAL_MS = 5_000L
        private const val LATEST_MARGIN_MS = 5_000L

        /** [nextIds]は続けて再生する番組のID */
        fun start(activity: Activity, recorded: Recorded, fromStart: Boolean, nextIds: List<Int>) = start(
            activity,
            Intent(activity, PlaybackActivity::class.java)
                .putExtra(EXTRA_RECORDED_ID, recorded.id)
                .putExtra(EXTRA_VIDEO_ID, recorded.videoFileId)
                .putExtra(EXTRA_NAME, recorded.name)
                .putExtra(EXTRA_FROM_START, fromStart)
                .putExtra(EXTRA_RECORDING, recorded.isRecording)
                .putExtra(EXTRA_NEXT_IDS, nextIds.toIntArray())
        )

        private fun formatDuration(ms: Long): String {
            val s = ms / 1000
            return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        }
    }
}
