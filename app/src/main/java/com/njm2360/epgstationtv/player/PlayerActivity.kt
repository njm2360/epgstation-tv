package com.njm2360.epgstationtv.player

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Region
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
import android.widget.TextClock
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView
import com.njm2360.epgstationtv.R
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*
import kotlin.math.roundToInt

/** 録画の再生画面とテレビの視聴画面に共通の、映像・再生バー・音声と字幕の切り替え */
@OptIn(UnstableApi::class)
abstract class PlayerActivity : AppCompatActivity() {

    /** ログのタグ */
    protected abstract val tag: String

    protected lateinit var player: ExoPlayer
        private set
    protected lateinit var playerView: PlayerView
        private set
    protected lateinit var store: ViewingStore
        private set
    protected lateinit var root: FrameLayout
        private set
    protected val handler = Handler(Looper.getMainLooper())
    protected val isStarted get() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    private var captionsOn = true
    protected var clock: View? = null
        private set

    /** 録画の再生画面では再生バー、テレビの視聴画面では番組情報 */
    protected lateinit var timeBar: View
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = ViewingStore(this)
        playerView = PlayerView(this).apply { useController = false }
        root = FrameLayout(this)
        root.addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (store.clockOn()) clock = buildClock().also { root.addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)) }
        timeBar = buildTimeBar()
        root.addView(timeBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        setContentView(root)

        // 放送のMPEG-2はインターレースで、ハードウェアデコーダがインターレース解除する
        player = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory()).build()
        player.addListener(StallLogger())
        playerView.player = player
        setCaptionsOn(store.captionsOn())
    }

    /** onCreateの中で1回呼ぶ */
    protected abstract fun mediaSourceFactory(): MediaSource.Factory

    /** 字幕は画面の下端から30dpより上に出るので、字幕と重ならないように高さを約30dpにして左下の角に付ける */
    private fun buildClock() = TextClock(this).apply {
        format12Hour = "H:mm"
        format24Hour = "H:mm"
        textSize = 24f
        // 白い映像の上でもコントラスト比4.5以上になる濃さ
        setTextColor(OVERLAY_TEXT_COLOR)
        setBackgroundColor(0x99000000.toInt())
        includeFontPadding = false
        setPadding(dp(8), dp(1), dp(8), dp(1))
    }

    /**
     * ウィンドウのうちSurfaceViewの映像だけを表示する範囲（transparent region）は、レイアウト時のViewの位置で決まり、アニメーションでは更新されない。
     * 範囲が上にずらして出し始めた位置で決まると、下端が次のレイアウトまで表示されないので、ずらす前の位置を範囲から除く
     */
    private inner class TimeBar : FrameLayout(this@PlayerActivity) {
        override fun gatherTransparentRegion(region: Region?): Boolean {
            val opaque = super.gatherTransparentRegion(region)
            val location = IntArray(2).also { getLocationInWindow(it) }
            val top = location[1] - translationY.roundToInt()
            region?.op(location[0], top, location[0] + width, top + height, Region.Op.DIFFERENCE)
            return opaque
        }
    }

    /** 下端に向けて透明になる黒の帯。上から2/3までに文字を置く。2/3までは、白い映像の上でも白い文字のコントラスト比が4.5以上になる濃さにする */
    private fun buildTimeBar() = TimeBar().apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xE6000000.toInt(), 0xCC000000.toInt(), 0xB3000000.toInt(), Color.TRANSPARENT))
        setPadding(dp(32), dp(16), dp(32), dp(40))
        addView(buildTimeBarContent())
        visibility = View.GONE
    }

    /** onCreateの中で1回呼ぶ */
    protected abstract fun buildTimeBarContent(): View

    protected fun timeBarLabel(sizeSp: Float) = label(sizeSp, Color.WHITE)

    protected fun titleLabel() = timeBarLabel(22f).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    /** 再生や選局の状態の青い欄 */
    protected fun stateLabel(sizeSp: Float) = label(sizeSp, Color.WHITE).apply {
        background = rounded(MARK_BLUE, 3)
        setPadding(dp(12), dp(3), dp(12), dp(3))
    }

    // ----再生バー----

    /** 画面の上端から出す */
    private val timeBarSlide get() = -dp(TIME_BAR_SLIDE_DP).toFloat()

    /** trueの間は再生バーを自動で消さない */
    protected abstract fun isTimeBarPinned(): Boolean

    protected abstract fun updateTimeBar()

    protected fun showTimeBar(durationMs: Long = TIME_BAR_MS) {
        timeBar.setOpen(true, slideFrom = timeBarSlide)
        updateTimeBar()
        handler.removeCallbacks(hideTimeBar)
        if (!isTimeBarPinned()) handler.postDelayed(hideTimeBar, durationMs)
    }

    protected fun toggleTimeBar() = if (timeBar.isOpen) hideTimeBar.run() else showTimeBar(TIME_BAR_KEY_MS)

    private val hideTimeBar: Runnable = Runnable {
        handler.removeCallbacks(hideTimeBar)
        timeBar.setOpen(false, slideFrom = timeBarSlide, closeMs = TIME_BAR_CLOSE_MS)
    }

    /** 画面の表示中、再生バーの更新と同じ間隔で呼ぶ */
    protected open fun onTick() {}

    private val ticker = object : Runnable {
        override fun run() {
            onTick()
            if (timeBar.visibility == View.VISIBLE) updateTimeBar()
            handler.postDelayed(this, TIME_TEXT_INTERVAL_MS)
        }
    }

    // ----音声と字幕----

    protected val longPressMenu = LongPressMenu(this)

    /** 操作音は番組の音に重なるので、メニューを開くキーだけで鳴らす。メニューの中の音はPopup.ktが鳴らす */
    protected fun showSubmenu() {
        playKeySound(KeyEvent.KEYCODE_MENU)
        showMenu("サブメニュー", submenuItems(), adjust = submenuAdjust)
    }

    protected open val submenuAdjust: AdjustRow? = null

    protected open fun submenuItems(): List<Pair<CharSequence, (() -> Unit)?>> {
        val audio = audioTracks()
        return listOf(
            "音声" to if (audio.size > 1) ({ showAudioChoices(audio) }) else null,
            "字幕" to { showCaptionChoices() }
        )
    }

    /** 主音声を先頭にする */
    private fun audioTracks() = player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_AUDIO }
        .sortedByDescending { it.getTrackFormat(0).roleFlags and C.ROLE_FLAG_MAIN != 0 }

    /** 早送り・早戻し中は音声トラックが止まっていて選択状態を持たないので、現在の音声は指定から求める。指定が無い場合は主音声 */
    private fun showAudioChoices(tracks: List<Tracks.Group>) {
        val current = tracks.indexOfFirst { it.mediaTrackGroup in player.trackSelectionParameters.overrides }
        showMenu(
            "音声",
            tracks.mapIndexed { i, track ->
                val name = if (i == 0) {
                    "主音声"
                } else if (tracks.size == 2) {
                    "副音声"
                } else {
                    "副音声$i"
                }
                name to {
                    Log.i(tag, "audio $name")
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(track.mediaTrackGroup, 0)).build()
                }
            },
            focus = current.coerceAtLeast(0)
        )
    }

    private fun showCaptionChoices() {
        val choices = listOf(true to "入", false to "切")
        showMenu(
            "字幕",
            choices.map { (on, text) ->
                text to {
                    Log.i(tag, "captions $on")
                    setCaptionsOn(on)
                    store.saveCaptionsOn(on)
                }
            },
            focus = choices.indexOfFirst { it.first == captionsOn }
        )
    }

    /** 字幕のトラックは選んだまま、表示だけを切り替える */
    private fun setCaptionsOn(on: Boolean) {
        captionsOn = on
        playerView.subtitleView?.visibility = if (on) View.VISIBLE else View.INVISIBLE
    }

    /** 再生中に読み込みが追いつかずに止まったことと、止まっていた時間を記録する。選局・シークの読み込み待ちと、音声トラックの切り替えで起きる短い停止は記録しない */
    private inner class StallLogger : Player.Listener {
        private var ready = false
        private var stalledAt = 0L
        private val logStall = Runnable { Log.w(tag, "stalled") }

        /** シークでは、シークによる状態の変化より先に呼ばれる */
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            ready = false
            reset()
        }

        private fun reset() {
            handler.removeCallbacks(logStall)
            stalledAt = 0
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING && ready) {
                stalledAt = SystemClock.elapsedRealtime()
                handler.postDelayed(logStall, STALL_MS)
            }
            if (state == Player.STATE_READY && stalledAt != 0L) {
                val stalledMs = SystemClock.elapsedRealtime() - stalledAt
                if (stalledMs >= STALL_MS) Log.i(tag, "resumed after ${stalledMs}ms")
            }
            ready = state == Player.STATE_READY
            if (state != Player.STATE_BUFFERING) reset()
        }
    }

    // ----画面の出入り----

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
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
        private const val STALL_MS = 500L
        private const val TIME_BAR_MS = 5_000L

        /** キーで再生バーを出した場合の表示時間 */
        private const val TIME_BAR_KEY_MS = 20_000L
        private const val TIME_BAR_CLOSE_MS = 250L
        private const val TIME_BAR_SLIDE_DP = 40

        /** 短くすると早送り中に数字が読めない */
        private const val TIME_TEXT_INTERVAL_MS = 500L

        /** 前の画面を黒まで消してから出す。戻る時も同じ（finish） */
        fun start(activity: Activity, intent: Intent) {
            activity.startActivity(intent)
            activity.overridePendingTransition(R.anim.black_in, R.anim.black_out)
        }
    }
}
