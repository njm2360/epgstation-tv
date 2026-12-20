package com.njm2360.epgstationtv

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

@OptIn(UnstableApi::class)
class PlaybackActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var store: ViewingStore
    private val handler = Handler(Looper.getMainLooper())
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
    private var captionsOn = true

    /** 正は早送り、負は早戻しの段。0は通常再生 */
    private var trickLevel = 0
    private var stepAt = 0L

    private lateinit var timeBar: View
    private lateinit var stateText: TextView
    private lateinit var elapsedText: TextView
    private lateinit var durationText: TextView
    private lateinit var progress: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = ViewingStore(this)
        recordedId = intent.getIntExtra(EXTRA_RECORDED_ID, 0)
        videoId = intent.getIntExtra(EXTRA_VIDEO_ID, 0)
        recording = intent.getBooleanExtra(EXTRA_RECORDING, false)

        playerView = PlayerView(this).apply { useController = false }
        val root = FrameLayout(this)
        root.addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        timeBar = buildTimeBar(intent.getStringExtra(EXTRA_NAME).orEmpty())
        root.addView(timeBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)

        // 録画のMPEG-2はインターレースで、Fire TVのハードウェアデコーダがインターレース解除する
        // OkHttpを使う理由とRangeの区切り方はChunkedRangeDataSourceを参照
        val http = ChunkedRangeDataSource.Factory(OkHttpDataSource.Factory(Api.http)) { recording }
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http, BroadcastTsExtractorsFactory(recording)))
            .build()
        playerView.player = player
        setCaptionsOn(store.captionsOn())
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                // 映像が出る前に消えないように、最初のSTATE_READYから5秒表示する
                if (state == Player.STATE_READY && !started) {
                    started = true
                    showTimeBar()
                }
                if (state == Player.STATE_ENDED) {
                    Log.i(TAG, "ended")
                    ended = true
                    store.clearPosition(recordedId)
                    store.setWatched(recordedId)
                    finish()
                }
            }

            override fun onRenderedFirstFrame() {
                // シーク後の最初のコマが出てから次のシークを出す。一定間隔だとコマが出る前に次のシークで上書きされ、画面が止まる
                if (isStepping()) {
                    handler.removeCallbacks(step)
                    handler.postDelayed(step, (FRAME_INTERVAL_MS - (SystemClock.elapsedRealtime() - stepAt)).coerceAtLeast(0))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "player error", error)
                stateText.text = "再生できません"
                showTimeBar()
            }
        })

        val start = if (intent.getBooleanExtra(EXTRA_FROM_START, false)) 0 else store.position(recordedId)
        Log.i(TAG, "play recorded=$recordedId start=${formatDuration(start)} recording=$recording")
        player.setMediaItem(MediaItem.fromUri(Api.videoUrl(videoId)), start)
        player.prepare()
        player.playWhenReady = true
        showTimeBar()
    }

    private fun buildTimeBar(name: String): View {
        val title = label(22f).apply {
            this.text = programName(name)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        stateText = label(20f).apply {
            setTextColor(Color.WHITE)
            background = rounded(MARK_BLUE, 3)
            setPadding(dp(12), dp(3), dp(12), dp(3))
        }
        elapsedText = label(20f)
        durationText = label(20f)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(MARK_BLUE)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF8E9399.toInt())
        }

        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(stateText)
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(16) })
        }
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsedText)
            addView(progress, LinearLayout.LayoutParams(0, dp(8), 1f).apply { setMargins(dp(16), 0, dp(16), 0) })
            addView(durationText)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xF2F4F5F6.toInt(), 0xF2C9CDD1.toInt()))
            setPadding(dp(32), dp(16), dp(32), dp(20))
            addView(top)
            addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            visibility = View.GONE
        }
    }

    private val repeatThrottle = KeyRepeatThrottle()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        // 長押しで繰り返すのはスキップだけ。早送り・早戻しの段階と、再生・一時停止や再生バーの切り替えは単押しのみ
        val skip = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (if (skip) !repeatThrottle.accept(event) else event.repeatCount > 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                if (trickLevel != 0) setTrickLevel(0) else {
                    player.playWhenReady = !player.playWhenReady
                    showTimeBar()
                }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> setTrickLevel(if (trickLevel > 0) minOf(trickLevel + 1, RATES.size) else 1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> setTrickLevel(if (trickLevel < 0) maxOf(trickLevel - 1, -RATES.size) else -1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> seekBy(30_000)
            KeyEvent.KEYCODE_DPAD_LEFT -> seekBy(-10_000)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                if (timeBar.isOpen) hideTimeBar.run() else showTimeBar()
            KeyEvent.KEYCODE_MENU -> {
                val audio = audioTracks()
                showMenu("サブメニュー", listOf(
                    "音声" to if (audio.size > 1) ({ showAudioChoices(audio) }) else null,
                    "字幕" to { showCaptionChoices() },
                ))
            }
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** 主音声を先頭にする */
    private fun audioTracks() = player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_AUDIO }
        .sortedByDescending { it.getTrackFormat(0).roleFlags and C.ROLE_FLAG_MAIN != 0 }

    /** 早送り・早戻し中は音声トラックが止まっていて選択状態を持たないので、現在の音声は指定から求める。指定が無い場合は主音声 */
    private fun showAudioChoices(tracks: List<Tracks.Group>) {
        val current = tracks.indexOfFirst { it.mediaTrackGroup in player.trackSelectionParameters.overrides }
        showMenu("音声", tracks.mapIndexed { i, track ->
            val name = if (i == 0) "主音声" else if (tracks.size == 2) "副音声" else "副音声$i"
            name to {
                Log.i(TAG, "audio $name")
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(track.mediaTrackGroup, 0)).build()
            }
        }, focus = current.coerceAtLeast(0))
    }

    private fun showCaptionChoices() {
        val choices = listOf(true to "入", false to "切")
        showMenu("字幕", choices.map { (on, text) ->
            text to {
                setCaptionsOn(on)
                store.saveCaptionsOn(on)
            }
        }, focus = choices.indexOfFirst { it.first == captionsOn })
    }

    /** 字幕のトラックは選んだまま、表示だけを切り替える */
    private fun setCaptionsOn(on: Boolean) {
        Log.i(TAG, "captions $on")
        captionsOn = on
        playerView.subtitleView?.visibility = if (on) View.VISIBLE else View.INVISIBLE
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
                val stillRecording = Api.isRecording(recordedId)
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
                Log.w(TAG, "poll failed: ${e.message}")
            }
            worker.post {
                handler.removeCallbacks(pollRecording)
                if (recording && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) handler.postDelayed(pollRecording, POLL_INTERVAL_MS)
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

    /** 早戻しは負 */
    private fun trickRate() = when {
        trickLevel > 0 -> RATES[trickLevel - 1]
        trickLevel < 0 -> -RATES[-trickLevel - 1]
        else -> 1f
    }

    /** 速度指定は8〜10倍を超えると読み込みが追いつかずに止まり、逆再生もできない。範囲外の段は一時停止のままシークを繰り返す（一時停止中もシーク後の1コマは出る） */
    private fun isStepping() = trickRate() !in 1f..MAX_SPEED

    private fun setTrickLevel(level: Int) {
        Log.i(TAG, "trick level $trickLevel -> $level")
        trickLevel = level
        handler.removeCallbacks(step)
        // 音声トラックを止める。音量0だけだとAACデコーダが再生クロックを進めてしまい、速度が上がらない
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, level != 0).build()
        if (isStepping()) {
            player.playbackParameters = PlaybackParameters.DEFAULT
            player.playWhenReady = false
            stepAt = SystemClock.elapsedRealtime() - FRAME_INTERVAL_MS
            step.run()
        } else {
            player.playbackParameters = PlaybackParameters(trickRate())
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

    /** 最初のSTATE_READYまでと、一時停止中・早送り/早戻し中・エラー後は消さない */
    private fun showTimeBar() {
        timeBar.setOpen(true, slideFrom = dp(TIME_BAR_SLIDE_DP).toFloat())
        updateTimeBar()
        handler.removeCallbacks(hideTimeBar)
        if (started && player.playerError == null && player.playWhenReady && trickLevel == 0) handler.postDelayed(hideTimeBar, TIME_BAR_MS)
    }

    private val hideTimeBar: Runnable = Runnable {
        handler.removeCallbacks(hideTimeBar)
        timeBar.setOpen(false, slideFrom = dp(TIME_BAR_SLIDE_DP).toFloat(), closeMs = TIME_BAR_CLOSE_MS)
    }

    private fun updateTimeBar() {
        if (player.playerError == null) stateText.text = when {
            // 段の位置を塗る。早送り4段目は▷▷▷▶▷
            trickLevel > 0 -> (1..RATES.size).joinToString("") { if (it == trickLevel) "▶" else "▷" }
            trickLevel < 0 -> (RATES.size downTo 1).joinToString("") { if (it == -trickLevel) "◀" else "◁" }
            player.playWhenReady -> "▶"
            else -> "❚❚"
        }
        val position = player.currentPosition
        val duration = durationMs()
        elapsedText.text = formatDuration(position)
        durationText.text = if (duration == C.TIME_UNSET) "--:--" else formatDuration(duration)
        progress.progress = if (duration > 0) (position * 1000 / duration).toInt() else 0
    }

    private val ticker = object : Runnable {
        override fun run() {
            // シークを繰り返さない段の早送りは、最新の位置に追いついたら通常再生に戻す
            if (recording && trickLevel > 0 && !isStepping() && player.currentPosition >= seekLimit()) setTrickLevel(0)
            if (timeBar.visibility == View.VISIBLE) updateTimeBar()
            handler.postDelayed(this, TIME_TEXT_INTERVAL_MS)
        }
    }

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
        if (recording) handler.post(pollRecording)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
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

    override fun finish() {
        super.finish()
        overridePendingTransition(R.anim.black_in, R.anim.black_out)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Playback"
        private const val EXTRA_RECORDED_ID = "recorded_id"
        private const val EXTRA_VIDEO_ID = "video_id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_FROM_START = "from_start"
        private const val EXTRA_RECORDING = "recording"
        private const val TIME_BAR_MS = 5_000L
        private const val TIME_BAR_CLOSE_MS = 250L
        private const val TIME_BAR_SLIDE_DP = 40
        /** 短くすると早送り中に数字が読めない */
        private const val TIME_TEXT_INTERVAL_MS = 500L
        private const val WATCHED_MS = 30_000L

        /** 段ごとの倍速 */
        private val RATES = listOf(2f, 10f, 30f, 60f, 120f)
        private const val MAX_SPEED = 8f
        /** シークを繰り返す段でのコマ更新の最短間隔 */
        private const val FRAME_INTERVAL_MS = 400L
        private const val STEP_TIMEOUT_MS = 1_500L
        private const val POLL_INTERVAL_MS = 5_000L
        private const val LATEST_MARGIN_MS = 5_000L

        /** 前の画面を黒まで消してから出す。戻る時も同じ（finish） */
        fun start(activity: Activity, recorded: Recorded, fromStart: Boolean) {
            activity.startActivity(Intent(activity, PlaybackActivity::class.java)
                .putExtra(EXTRA_RECORDED_ID, recorded.id)
                .putExtra(EXTRA_VIDEO_ID, recorded.videoFileId)
                .putExtra(EXTRA_NAME, recorded.name)
                .putExtra(EXTRA_FROM_START, fromStart)
                .putExtra(EXTRA_RECORDING, recorded.isRecording))
            activity.overridePendingTransition(R.anim.black_in, R.anim.black_out)
        }

        fun formatDuration(ms: Long): String {
            val s = ms / 1000
            return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        }
    }
}
