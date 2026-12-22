package com.njm2360.epgstationtv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.roundToInt

/** 録画一覧とまとめ番組の枠 */
class RecordedListActivity : AppCompatActivity() {

    /** まとめ番組は同じルールの番組を古い順に持ち、最後に録画した番組の内容と位置で出す */
    private class Row(val programs: List<Recorded>, val isGroup: Boolean) : PagedRow {
        val shown get() = programs.last()
        override val key get() = if (isGroup) "rule:${shown.ruleId}" else "recorded:${shown.id}"
        val selectableIds get() = programs.filter { it.isDeletable }.map { it.id }
    }

    /** 通常の行は1行の[compact]、カーソルの行は2行の[expanded]を出す。[marks]は両方に共通で、カーソルの行では2行目に置く */
    private class RowViews(
        override val root: LinearLayout,
        val thumb: View,
        val image: ImageView,
        val noImage: TextView,
        val marks: LinearLayout,
        val compact: View,
        val date: TextView,
        val channel: TextView,
        val name: TextView,
        val expanded: View,
        val expandedDate: TextView,
        val expandedName: TextView,
        val detail: TextView,
    ) : PagedRowViews {
        /** [t]は0（通常の行）～1（カーソルの行）。行を[height]に広げながら、[marks]を2行目へ下ろす。[compact]と[expanded]の文字が重なって見えないように、[compact]を消し終えてから[expanded]を出す */
        fun drawFocus(t: Float, height: Int) {
            val density = root.resources.displayMetrics.density
            root.layoutParams.height = height
            root.setBackgroundColor(blendColor(ROW_COLOR, CURSOR_COLOR, t))
            // サムネイルの大きさが変わっても右の列をそろえる
            (thumb.layoutParams as LinearLayout.LayoutParams).apply {
                width = ((THUMB_WIDTH_DP + (FOCUSED_THUMB_WIDTH_DP - THUMB_WIDTH_DP) * t) * density).roundToInt()
                this.height = height
                rightMargin = ((FOCUSED_THUMB_WIDTH_DP + THUMB_GAP_DP) * density).roundToInt() - width
            }
            compact.alpha = (1 - 2 * t).coerceAtLeast(0f)
            expanded.alpha = (2 * t - 1).coerceAtLeast(0f)
            // 通常の行では、隠れている文字の配置を計算させない
            expanded.visibility = if (t == 0f) View.GONE else View.VISIBLE
            marks.translationY = (height - root.context.dp(ROW_HEIGHT_DP)).toFloat()
            root.requestLayout()
        }
    }

    private lateinit var store: ViewingStore
    private val worker = Worker(this, TAG)

    // サムネイル取得で一覧の読み込みを待たせないよう別スレッドにする
    private val thumbnailWorker = Worker(this, TAG)
    private val thumbnails = LruCache<Int, Bitmap>(64)
    private val loadingThumbnails = mutableSetOf<Int>()

    /** 名前と、古い順の録画からタブに並べる番組を選ぶ関数 */
    private val tabs: List<Pair<String, (List<Recorded>) -> List<Recorded>>> by lazy {
        fun only(match: (Recorded) -> Boolean) = { list: List<Recorded> -> list.filter(match) }
        // ARIBのgenre1
        fun genre(value: Int) = only { it.genre1 == value }
        listOf(
            "すべて" to { it },
            LATEST_TAB to { it.takeLast(LATEST_COUNT).reversed() },
            "未視聴" to only { !store.isWatched(it.id) },
            "ドラマ" to genre(3),
            "アニメ/特撮" to genre(7),
            "バラエティー" to genre(5),
            "映画" to genre(6),
            "スポーツ" to genre(1),
            "ドキュメンタリー" to genre(8),
            "ニュース" to genre(0),
        )
    }

    private var channels = emptyMap<Long, Channel>()
    private var rules = emptyMap<Int, Rule>()

    /** 古い順 */
    private var recorded = emptyList<Recorded>()

    /** 一部が録画されていない番組のID */
    private var partial = emptySet<Int>()
    private var available: Long? = null
    private var tab = 0
    private var grouped = true

    /** 最新録画番組のタブは常に1番組1行で並べる */
    private val isGrouped get() = grouped && tabs[tab].first != LATEST_TAB
    private val tabPrograms get() = tabs[tab].second(recorded)
    private var groupRuleId: Int? = null
    private val selected = mutableSetOf<Int>()

    /** 再生画面を開いてから戻るまでtrue */
    private var playing = false
    private var resumedAt = 0L

    private lateinit var main: PagedList<Row, RowViews>

    /** まとめ番組の枠 */
    private lateinit var group: PagedList<Row, RowViews>
    private lateinit var groupShade: View
    private val active get() = if (groupRuleId != null) group else main
    private lateinit var root: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var remainingText: TextView
    private lateinit var tabBar: LinearLayout
    private lateinit var keys: KeyGuide
    private val repeatThrottle = KeyRepeatThrottle()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ViewingStore(this)
        buildViews()
        onBackPressedDispatcher.addCallback(this) {
            when {
                selected.isNotEmpty() -> selected.clear()
                groupRuleId != null -> groupRuleId = null
                else -> finish()
            }
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        resumedAt = SystemClock.uptimeMillis()
        if (playing) {
            // 続けて次の番組を再生した場合は、最後に再生した番組にカーソルを移す
            playing = false
            rebuild(cursorId = store.lastPlayed())
            // 枠を開かずにまとめ番組を再生した場合も、枠を開いた時に最後に再生した番組にカーソルを置く
            val r = if (groupRuleId != null) group.current!!.shown else recorded.firstOrNull { it.id == store.lastPlayed() }
            r?.ruleId?.let { store.saveGroupCursor(it, r.id) }
        }
        load()
    }

    private fun load() {
        worker.execute {
            val newRecorded: List<Recorded>
            val newRules: Map<Int, Rule>
            try {
                val newChannels = channels.ifEmpty { Api.channels() }
                newRecorded = Api.recorded().sortedBy { it.startAt }
                newRules = Api.rules().associateBy { it.id }
                val available = Api.storageAvailableOrNull()
                worker.post {
                    remainingText.showRemaining(available)
                    this.available = available
                    channels = newChannels
                    rules = newRules
                    recorded = newRecorded
                    partial = findPartial(newRecorded)
                    // 画面を開いて最初の読み込みでは、最後に再生した番組の行（まとめ番組ではまとめの行）にカーソルを置く
                    rebuild(cursorId = store.lastPlayed().takeIf { main.rows.isEmpty() })
                }
            } catch (e: Exception) {
                worker.logError("load", e)
                worker.post { main.showMessage("録画一覧を取得できません") }
                return@execute
            }
            try {
                val (rule, last) = findEndedSeries(newRecorded, newRules.values) ?: return@execute
                worker.post { notifySeriesEnd(rule, last) }
            } catch (e: Exception) {
                worker.logWarning("series end", e)
            }
        }
    }

    /**
     * EPGStationは録画が途中で止まっても番組の開始・終了時刻を変えないので、番組の長さとファイルの大きさから求めたビットレートで判断する。
     * 放送のTSのビットレートは番組による差が小さいので、一覧の中央値の半分に満たない番組とする。大きさが0の番組は、録画の終了直後でEPGStationがまだ大きさを記録していない
     */
    private fun findPartial(recorded: List<Recorded>): Set<Int> {
        val rates = recorded.filter { !it.isRecording && it.videoSize > 0 && it.endAt > it.startAt }
            .associate { it.id to it.videoSize / (it.endAt - it.startAt) }
        val median = rates.values.sorted().getOrNull(rates.size / 2) ?: return emptySet()
        return rates.filterValues { it < median / 2 }.keys
    }

    /** 最終回を録画し、予約が残っていない毎週予約のうち、まだ知らせていないものと、最終回の録画。workerで呼ぶ */
    private fun findEndedSeries(recorded: List<Recorded>, rules: Collection<Rule>): Pair<Rule, Recorded>? {
        // recordedは古い順なので、associateByにはルールごとの最新の番組が残る
        val ended = recorded.filter { !it.isRecording && it.ruleId != null }.associateBy { it.ruleId!! }
            .filter { (ruleId, last) -> "[終]" in last.name && last.id > store.seriesEndNotified(ruleId) }
        if (ended.isEmpty()) return null
        // isOverlapは、ルールの設定により録画済みの番組として録画しない予約
        val reserved = Api.reserves().filter { !it.isOverlap }.map { it.ruleId }.toSet()
        return rules.firstOrNull { it.id in ended && it.id !in reserved && it.enable && ReserveType.of(it).isRepeat }?.let { it to ended.getValue(it.id) }
    }

    /** 最終回ごとに一度だけ出す。どちらの項目でも読み直し、ほかに終了した毎週予約があれば続けて出す */
    private fun notifySeriesEnd(rule: Rule, last: Recorded) {
        // ポップアップの操作中と、ほかの画面へ移った後は出さない。次の読み込みで出す
        if (!hasWindowFocus()) return
        store.saveSeriesEndNotified(rule.id, last.id)
        showMenu("シリーズ終了", listOf(
            "予約を取り消す" to { update("予約を取り消せません") { Api.disableRule(rule.id) } },
            "あとで" to { load() },
        ), message = "「${rule.keyword}」の最終回を録画しました。\n${ReserveType.of(rule).phrase}を取り消しますか？", focus = 1)
    }

    /** [cursorId]の番組を含む行がある場合は、[mainCursorKey]より優先してカーソルを置く。まとめ番組の枠の番組が無くなった場合は枠を閉じる */
    private fun rebuild(mainCursorKey: String? = main.current?.key, cursorId: Int? = null) {
        val programs = tabPrograms
        selected.retainAll(recorded.map { it.id }.toSet())
        val rows = if (!isGrouped) {
            programs.map { Row(listOf(it), false) }
        } else {
            val byRule = programs.filter { it.ruleId != null }.groupBy { it.ruleId }
            programs.mapNotNull { r ->
                val group = byRule[r.ruleId]
                when {
                    group == null || group.size < 2 -> Row(listOf(r), false)
                    group.last() === r -> Row(group, true)
                    else -> null
                }
            }
        }
        main.setRows(rows, rows.firstOrNull { row -> row.programs.any { it.id == cursorId } }?.key ?: mainCursorKey)
        groupRuleId?.let { ruleId ->
            val rows = groupRows(ruleId)
            if (rows.isEmpty()) groupRuleId = null
            else group.setRows(rows, rows.firstOrNull { it.shown.id == cursorId }?.key ?: group.current?.key)
        }
        render()
    }

    private fun groupRows(ruleId: Int) =
        tabPrograms.filter { it.ruleId == ruleId }.map { Row(listOf(it), false) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        // 早送りのキーを押したまま最後まで再生して戻ると、押している間のリピートがこの画面に届く
        if (event.repeatCount > 0 && event.downTime < resumedAt) return true
        if (!repeatThrottle.accept(event)) return true
        val pane = active
        if (pane.handleKey(event, ::onCursorMoved)) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (pane === main && tab > 0) selectTab(tab - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (pane === main && tab < tabs.size - 1) selectTab(tab + 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> pane.current?.let {
                when {
                    selected.isNotEmpty() -> toggleSelection(it)
                    !it.isGroup -> play(it.shown, fromStart = false)
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> playGroup(it)
                    else -> openGroup(it)
                }
            }
            KeyEvent.KEYCODE_MENU -> showSubmenu()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun onCursorMoved() {
        groupRuleId?.let { store.saveGroupCursor(it, group.current!!.shown.id) }
        render()
    }

    private fun selectTab(index: Int) {
        tab = index
        main.moveToTop()
        rebuild(mainCursorKey = null)
    }

    private fun openGroup(row: Row) {
        val ruleId = row.shown.ruleId ?: return
        val rows = groupRows(ruleId)
        val saved = rows.indexOfFirst { it.shown.id == store.groupCursor(ruleId) }
        val unwatched = rows.indexOfFirst { !store.isWatched(it.shown.id) }
        val index = when {
            saved >= 0 -> saved
            unwatched >= 0 -> unwatched
            else -> rows.size - 1
        }
        group.setRows(rows, rows[index].key)
        groupRuleId = ruleId
        render()
    }

    /** 未視聴の最初の番組から続けて再生する。すべて視聴済みの場合は先頭の番組から再生する */
    private fun playGroup(row: Row) {
        val playable = row.programs.filter { it.videoFileId != null }
        val first = playable.firstOrNull { !store.isWatched(it.id) } ?: playable.firstOrNull() ?: return
        play(first, fromStart = false, playable)
    }

    /** [series]は続けて再生する番組の並び */
    private fun play(r: Recorded, fromStart: Boolean, series: List<Recorded> = if (groupRuleId == null) emptyList() else group.rows.map { it.shown }) {
        if (r.videoFileId == null) return
        val nextIds = series.dropWhile { it.id != r.id }.drop(1).filter { it.videoFileId != null }.map { it.id }
        playing = true
        PlaybackActivity.start(this, r, fromStart, nextIds)
    }

    private fun toggleSelection(row: Row) {
        val ids = row.selectableIds
        if (ids.isEmpty()) return
        if (selected.containsAll(ids)) selected.removeAll(ids.toSet()) else selected.addAll(ids)
        render()
    }

    /** 項目は常に同じ並びにして、使えない項目は灰色にする */
    private fun showSubmenu() {
        val row = active.current ?: return
        val r = row.shown
        val selecting = selected.isNotEmpty()
        val single = !selecting && !row.isGroup
        val deleteTargets = when {
            selecting -> recorded.filter { it.id in selected }
            else -> row.programs.filter { it.isDeletable }
        }
        fun (() -> Unit).enabledIf(enabled: Boolean) = if (enabled) this else null
        showMenu("サブメニュー", listOf(
            "先頭から再生" to { play(r, fromStart = true) }.enabledIf(single),
            "番組消去" to { confirmDelete(deleteTargets, isPartial = !selecting && deleteTargets.size < row.programs.size) }.enabledIf(deleteTargets.isNotEmpty()),
            "番組内容" to { showRecordedDescription(r, channels[r.channelId]) }.enabledIf(single),
            (if (r.isProtected) "プロテクト解除" else "プロテクト設定") to { setProtected(r, !r.isProtected) }.enabledIf(single),
            (if (grouped) "全番組表示へ" else "まとめ表示へ") to {
                grouped = !grouped
                rebuild(mainCursorKey = if (row.isGroup) null else row.key)
            }.enabledIf(!selecting && groupRuleId == null && tabs[tab].first != LATEST_TAB),
            if (selecting) "選択を取り消す" to {
                selected.clear()
                render()
            } else "複数選択" to { toggleSelection(row) }.enabledIf(row.selectableIds.isNotEmpty()),
        ))
    }

    /** 複数の場合は番組の欄を出さない。[isPartial]はまとめ番組に消去しない番組があるか */
    private fun confirmDelete(programs: List<Recorded>, isPartial: Boolean) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(4))
        }
        fun add(view: TextView, topDp: Int) =
            content.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(topDp) })
        val r = programs.singleOrNull()
        if (r != null) {
            add(label(16f).apply { text = TextUtils.concat(formatDateColored(r.startAt), " ${formatTime(r.startAt)}  ${channelText(r)}") }, 0)
            add(label(20f).apply {
                text = programName(r.name)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, 6)
        }
        add(label(17f).apply { text = if (r == null) "${programs.size}個の番組を消去しますか？" else "消去してもよろしいですか？" }, if (r == null) 0 else 18)
        if (isPartial) add(label(16f, BAND_COLOR).apply { text = "プロテクト中と録画中の番組は消去しません" }, 6)
        available?.let { bytes ->
            add(label(16f, BAND_COLOR).apply { text = "消去後の空き時間 ${formatRecordable(bytes + programs.sumOf { it.videoSize })}" }, 6)
        }
        showMenu("番組消去", listOf("消去" to { delete(programs) }, "キャンセル" to {}), focus = 1, horizontal = true, widthDp = 560, content = content)
    }

    private fun delete(programs: List<Recorded>) {
        selected.clear()
        update("消去できません") {
            programs.forEach { Api.deleteRecorded(it.id) }
        }
    }

    private fun setProtected(r: Recorded, protect: Boolean) = update("プロテクトを変更できません") {
        Api.setProtected(r.id, protect)
    }

    private fun update(errorText: String, action: () -> Unit) = worker.update(errorText, action, ::load)

    // ----表示----

    private fun buildViews() {
        titleText = screenTitle()
        remainingText = label(HEADER_TEXT_SP)
        tabBar = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        tabs.forEach { (name, _) ->
            tabBar.addView(label(16f).apply {
                this.text = name
                gravity = Gravity.CENTER
                maxLines = 1
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(3) })
        }
        main = buildList(inGroup = false)
        group = buildList(inGroup = true)
        group.view.visibility = View.GONE
        group.view.background = frameBackground(8, 3)
        group.view.setPadding(dp(16), dp(12), dp(16), dp(6))
        groupShade = View(this).apply {
            setBackgroundColor(DIM_COLOR)
            visibility = View.GONE
        }
        // 枠はタブの下半分に重ねる。重ねた分で1ページの行が枠に収まる
        val lists = FrameLayout(this).apply {
            clipChildren = false
            addView(main.view)
            // キーガイドを除く画面全体に広げる。余白はscreenのcontentの余白を打ち消す値。上は画面の外まで出す
            addView(groupShade, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(-dp(32), -dp(200), -dp(32), -dp(6)) })
            addView(group.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { topMargin = -dp(28) })
        }
        val content = LinearLayout(this).apply {
            clipChildren = false
            orientation = LinearLayout.VERTICAL
            addView(tabBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
            addView(lists, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        keys = KeyGuide(this, keyEntries())
        root = screen(header(titleText, remainingText), content, keys).apply { clipChildren = false }
        setContentView(root)
        renderHeader()
        main.showMessage("読み込み中")
    }

    /** 決定キーと再生キーの動作は、複数選択中とまとめ番組の行で変わる */
    private fun keyEntries(): KeyEntries {
        val paging = listOf(Key.REWIND to "前ページ", Key.FAST_FORWARD to "次ページ", Key.MENU to "サブメニュー")
        return when {
            selected.isNotEmpty() -> listOf(Key.OK to "選択/取消") + paging + (Key.BACK to "選択を取り消す")
            active.current?.isGroup == true -> listOf(Key.OK to "一覧表示", Key.PLAY_PAUSE to "まとめ再生") + paging + (Key.BACK to "戻る")
            else -> listOf(Key.OK to "再生") + paging + (Key.BACK to "戻る")
        }
    }

    private fun buildList(inGroup: Boolean) =
        PagedList(this, PAGE_SIZE, "録画がありません", ::buildRow, ::drawFocus, { views: RowViews, row: Row -> bindRow(views, row, inGroup) })

    /** 行の高さは上から積み上げた度合いを丸めて決める。度合いの合計は1なので、一覧全体の高さは動く途中も変わらない */
    private fun drawFocus(rowViews: List<RowViews>, values: FloatArray) {
        val base = dp(ROW_HEIGHT_DP)
        var total = 0f
        var shown = 0
        rowViews.forEachIndexed { i, views ->
            total += values[i]
            val extra = (total * base).roundToInt()
            views.drawFocus(values[i], base + extra - shown)
            shown = extra
        }
    }

    private fun buildRow(): RowViews {
        fun divider() = View(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val noImage = label(14f, Color.WHITE).apply {
            background = rounded(Color.TRANSPARENT, 1, Color.WHITE)
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }
        val thumb = FrameLayout(this).apply {
            setBackgroundColor(0xFF3A3E42.toInt())
            addView(image)
            addView(noImage, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        fun nameLabel() = label(17f).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val marks = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val date = label(17f)
        val channel = label(17f).apply { maxLines = 1 }
        val name = nameLabel()
        val compact = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(MARKS_WIDTH_DP), 0, 0, 0)
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(date, LinearLayout.LayoutParams(dp(98), WRAP_CONTENT).apply { leftMargin = dp(10) })
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(channel, LinearLayout.LayoutParams(dp(150), WRAP_CONTENT).apply { leftMargin = dp(10) })
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(10), 0, dp(10), 0) })
        }
        val expandedDate = label(17f).apply { gravity = Gravity.CENTER_VERTICAL }
        val expandedName = nameLabel()
        val detail = nameLabel()
        val expanded = LinearLayout(this).apply {
            addView(expandedDate, LinearLayout.LayoutParams(dp(MARKS_WIDTH_DP), dp(ROW_HEIGHT_DP)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(expandedName, LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)))
                addView(detail, LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(10), 0, dp(10), 0) })
        }
        // 中の文字は重ならない。まとめて別のバッファに描かずに、文字ごとに透明度を掛けて描かせる
        listOf(compact, expanded).forEach { it.forceHasOverlappingRendering(false) }
        // 行の高さが変わっても、中の寸法は変えずに行の下端で切る
        val column = FrameLayout(this).apply {
            addView(compact, FrameLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)))
            addView(expanded, FrameLayout.LayoutParams(MATCH_PARENT, dp(2 * ROW_HEIGHT_DP)))
            addView(marks, FrameLayout.LayoutParams(dp(MARKS_WIDTH_DP), dp(ROW_HEIGHT_DP)))
        }
        val root = LinearLayout(this).apply {
            gravity = Gravity.TOP
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)).apply { bottomMargin = dp(2) }
            addView(thumb, LinearLayout.LayoutParams(dp(THUMB_WIDTH_DP), dp(ROW_HEIGHT_DP)))
            addView(column, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        return RowViews(root, thumb, image, noImage, marks, compact, date, channel, name, expanded, expandedDate, expandedName, detail)
    }

    /** 読み込み前から同じ形で出す */
    private fun renderHeader() {
        titleText.text = if (isGrouped) "録画一覧（まとめ表示）" else "録画一覧（全番組表示）"
        for (i in 0 until tabBar.childCount) {
            val view = tabBar.getChildAt(i) as TextView
            val selected = i == tab
            view.text = if (selected) "‹ ${tabs[i].first} ›" else tabs[i].first
            view.textSize = if (selected) 21f else 15f
            view.background = if (selected) rounded(0xFFFFFFFF.toInt(), 6, ROW_LINE_COLOR)
            else GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFEEEFF1.toInt(), 0xFFC4C8CC.toInt())).apply {
                cornerRadius = dp(4).toFloat()
                setStroke(dp(1), ROW_LINE_COLOR)
            }
            // 最長の「ドキュメンタリー」を選んでもタブが画面幅に収まる余白
            view.setPadding(dp(if (selected) 10 else 5), dp(if (selected) 9 else 5), dp(if (selected) 10 else 5), dp(if (selected) 9 else 5))
        }
    }

    private fun render() {
        renderHeader()
        keyEntries().let { if (it != keys.keys) keys.keys = it }
        main.render()
        groupShade.setOpen(groupRuleId != null)
        group.view.setOpen(groupRuleId != null, scaleFrom = POPUP_SCALE_FROM)
        if (groupRuleId != null) group.render()
    }

    /** [inGroup]はまとめ番組の枠の中の行か */
    private fun bindRow(views: RowViews, row: Row, inGroup: Boolean) {
        val r = row.shown
        val ids = row.selectableIds
        val isAuto = rules[r.ruleId]?.let { ReserveType.of(it) } == ReserveType.AUTO
        val isLocked = !row.isGroup && r.isProtected
        // 文字のマークは1つの位置を共用する
        val textMark = when {
            row.isGroup -> (if (isAuto) "おまかせ" else "まとめ") to MARK_GREEN
            r.id in partial -> "一部\n未実行" to MARK_GREY
            !inGroup && isAuto -> "おま\nかせ" to MARK_GREEN
            else -> null
        }
        val isSelected = ids.isNotEmpty() && selected.containsAll(ids)
        val isUnwatched = row.programs.any { !store.isWatched(it.id) }
        val isRecording = row.programs.any { it.isRecording }
        // 内容の変わらない行は作り直さない。作り直すとキーを受けたフレームが遅れる（RowFocus参照）
        val content = listOf(row.key, isSelected, isUnwatched, isRecording, textMark, isLocked, row.programs.size, r.name, r.startAt, r.endAt, channelText(r), r.thumbnailId, r.isRecording)
        if (views.root.tag == content) return
        views.root.tag = content
        views.marks.removeAllViews()
        // マークは種類ごとに決まった位置に同じ高さで置く。無いマークの位置は空ける
        val slots = listOf(
            mark("✓", MARK_BLUE).apply { typeface = Typeface.DEFAULT_BOLD }.takeIf { isSelected },
            mark("未", MARK_BLUE).takeIf { isUnwatched },
            mark("●", Color.TRANSPARENT).apply {
                setTextColor(MARK_RED)
                // 「●」の字形は行の中央より上に寄っているので、上の余白で下げる
                setPadding(0, dp(2), 0, 0)
            }.takeIf { isRecording },
            textMark?.let { (text, color) -> textMark(text, color, isSheets = row.isGroup) },
            PadlockView(this).takeIf { isLocked },
        )
        MARK_SLOTS_DP.zip(slots) { widthDp, view ->
            views.marks.addView(view ?: View(this), LinearLayout.LayoutParams(dp(widthDp), dp(MARK_HEIGHT_DP)).apply { rightMargin = dp(MARK_GAP_DP) })
        }

        val date = formatDateColored(r.startAt)
        views.date.text = date
        views.expandedDate.text = date
        views.channel.text = channelText(r)
        val name = programName(r.name)
        views.name.text = name
        views.expandedName.text = name
        views.detail.text = "${channelText(r)}    開始時刻 ${formatTime(r.startAt)}    録画時間 ${formatLength(r)}" + if (row.isGroup) "    番組数 ${row.programs.size}" else ""
        views.noImage.text = if (r.isRecording) "録画中" else "録画済"
        views.noImage.visibility = if (r.thumbnailId == null) View.VISIBLE else View.GONE
        bindThumbnail(views.image, r.thumbnailId)
    }

    private fun bindThumbnail(view: ImageView, thumbnailId: Int?) {
        view.tag = thumbnailId
        view.setImageBitmap(thumbnailId?.let { thumbnails.get(it) })
        if (thumbnailId == null || thumbnails.get(thumbnailId) != null || !loadingThumbnails.add(thumbnailId)) return
        thumbnailWorker.execute {
            val bitmap = try {
                Api.thumbnail(thumbnailId, dp(FOCUSED_THUMB_WIDTH_DP))
            } catch (e: Exception) {
                thumbnailWorker.logWarning("thumbnail $thumbnailId", e)
                null
            }
            thumbnailWorker.post {
                loadingThumbnails.remove(thumbnailId)
                if (bitmap == null) return@post
                thumbnails.put(thumbnailId, bitmap)
                (main.rowViews + group.rowViews).filter { it.image.tag == thumbnailId }.forEach { it.image.setImageBitmap(bitmap) }
            }
        }
    }

    private fun channelText(r: Recorded) = "$BROADCAST_LABEL ${channels[r.channelId]?.number.orEmpty()}"

    companion object {
        private const val TAG = "RecordedList"
        private const val PAGE_SIZE = 8
        private const val LATEST_TAB = "最新録画番組"

        /** 最新録画番組のタブに並べる番組数 */
        private const val LATEST_COUNT = 24

        /** カーソルの無い行の高さ。カーソルの行は2行分 */
        private const val ROW_HEIGHT_DP = 37

        /** カーソルの無い行とカーソルの行のサムネイルの幅 */
        private const val THUMB_WIDTH_DP = 66
        private const val FOCUSED_THUMB_WIDTH_DP = 130

        /** カーソルの行のサムネイルと右の列の間 */
        private const val THUMB_GAP_DP = 8

        /** 「✓」「未」「●」、文字のマーク、錠前の位置の幅 */
        private val MARK_SLOTS_DP = listOf(24, 24, 16, TEXT_MARK_WIDTH_DP, 18)
        private const val MARK_GAP_DP = 4

        /** マークの欄の幅 */
        private val MARKS_WIDTH_DP = MARK_SLOTS_DP.sumOf { it + MARK_GAP_DP }
    }
}

/** 録画一覧と再生画面に共通の番組内容 */
fun Context.showRecordedDescription(r: Recorded, channel: Channel?) {
    val header = listOf(
        "$BROADCAST_LABEL ${channel?.let { "${it.number} ${it.name}" }.orEmpty()}",
        formatDate(r.startAt, "yyyy/M/d(E)"),
        "録画開始${formatTime(r.startAt)}",
        "録画時間${formatLength(r)}",
    )
    showDescription(r.name, header.joinToString("　"), r.description, r.extended)
}

private fun formatLength(r: Recorded) = formatHourMinute((r.endAt - r.startAt) / MINUTE)

/** 四角に文字を入れたマーク。大きさは置く側で決める */
private fun Context.mark(text: String, color: Int) = label(14f, Color.WHITE).apply {
    this.text = text
    gravity = Gravity.CENTER
    background = rounded(color, 2)
    setPadding(dp(4), dp(2), dp(4), dp(2))
}

/** 文字のマーク。文字を横に縮めて、決まった大きさの枠に入れる。[isSheets]はまとめ番組のマークで、重ねた紙の形にする */
private fun Context.textMark(text: String, color: Int, isSheets: Boolean) = mark(text, color).apply {
    // 2行のマークも1行のマークと同じ高さにする
    if (text.lines().size > 1) {
        textSize = 11f
        linePitch(11)
    }
    val step = if (isSheets) dp(2) else 0
    if (isSheets) {
        textSize = 13f
        background = SheetsDrawable(color, step.toFloat())
    }
    // 左右の余白は文字を縮めて空ける。paddingにすると、文字幅の端数で最後の文字が折り返す
    setPadding(0, 0, 2 * step, 2 * step)
    fitTextWidth(dp(TEXT_MARK_WIDTH_DP) - dp(4) - 2 * step)
}

private const val TEXT_MARK_WIDTH_DP = 40
private const val MARK_HEIGHT_DP = 24

/** 3枚の紙を右下へ[step]ずつずらして重ねた形。手前の紙が左上 */
private class SheetsDrawable(color: Int, private val step: Float) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = 0xFFE8EAEC.toInt()
        style = Paint.Style.STROKE
        strokeWidth = step / 2
    }

    override fun draw(canvas: Canvas) {
        for (i in 2 downTo 0) {
            val sheet = RectF(bounds.left + i * step, bounds.top + i * step, bounds.right - (2 - i) * step, bounds.bottom - (2 - i) * step)
            canvas.drawRoundRect(sheet, step, step, fill)
            canvas.drawRoundRect(sheet, step, step, edge)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** プロテクトの錠前のマーク */
private class PadlockView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF33373B.toInt() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = w / 18
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(RectF(u, h * 0.45f, w - u, h - u), 2 * u, 2 * u, paint)
        // 掛け金は半円と、本体までの縦線
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * u
        val shackle = RectF(4.5f * u, 2 * u, w - 4.5f * u, 11 * u)
        canvas.drawArc(shackle, 180f, 180f, false, paint)
        for (x in listOf(shackle.left, shackle.right)) canvas.drawLine(x, shackle.centerY(), x, h / 2, paint)
    }
}
