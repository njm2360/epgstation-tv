package com.njm2360.epgstationtv

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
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
import kotlin.math.roundToInt
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity

/** 録画一覧とまとめ番組の枠 */
class RecordedListActivity : AppCompatActivity() {

    /** まとめ番組は同じルールの番組を新しい順に持つ */
    private class Row(val programs: List<Recorded>, val isGroup: Boolean) {
        val head get() = programs[0]
        val key get() = if (isGroup) "rule:${head.ruleId}" else "recorded:${head.id}"
        val selectableIds get() = programs.filter { it.isDeletable }.map { it.id }
    }

    private class RowViews(
        val root: LinearLayout,
        val thumb: ImageView,
        val marks: LinearLayout,
        val date: TextView,
        val channel: TextView,
        val name: TextView,
        val detail: TextView,
    ) {
        /** [t]は0（通常の行）～1（カーソルの行）。行を[height]に広げ、隠れていた2行目を下から出す */
        fun drawFocus(t: Float, height: Int) {
            val density = root.resources.displayMetrics.density
            root.layoutParams.height = height
            root.setBackgroundColor(blendColor(ROW_COLOR, CURSOR_COLOR, t))
            // サムネイルの大きさが変わっても右の列をそろえる
            (thumb.layoutParams as LinearLayout.LayoutParams).apply {
                width = ((66 + (130 - 66) * t) * density).roundToInt()
                this.height = height
                rightMargin = ((8 + 130) * density).roundToInt() - width
            }
            detail.alpha = t
            root.requestLayout()
        }
    }

    /** 録画一覧とまとめ番組の枠に1つずつ */
    private inner class Pane {
        var rows = emptyList<Row>()
        var cursor = 0
        val message = label(20f).apply { setPadding(dp(8), dp(24), 0, 0) }
        val pageText = label(17f).apply { gravity = Gravity.END }
        val rowViews = List(PAGE_SIZE) { buildRow() }

        // 行の高さは上から積み上げた度合いを丸めて決める。度合いの合計は1なので、一覧全体の高さは動く途中も変わらない
        val focus = RowFocus(PAGE_SIZE) { values ->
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
        val list = LinearLayout(this@RecordedListActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(message)
            rowViews.forEach { addView(it.root) }
        }
        val view = LinearLayout(this@RecordedListActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(pageText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        /** [cursorKey]の行が無くなった場合は同じ位置に置く */
        fun setRows(newRows: List<Row>, cursorKey: String? = rows.getOrNull(cursor)?.key) {
            rows = newRows
            val index = rows.indexOfFirst { it.key == cursorKey }
            cursor = if (index >= 0) index else cursor.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
        }
    }

    private lateinit var store: ViewingStore
    private val worker = Worker(this, TAG)

    // サムネイル取得で一覧の読み込みを待たせないよう別スレッドにする
    private val thumbnailWorker = Worker(this, TAG)
    private val thumbnails = LruCache<Int, Bitmap>(64)
    private val loadingThumbnails = mutableSetOf<Int>()

    private val tabs: List<Pair<String, (Recorded) -> Boolean>> by lazy {
        // ARIBのgenre1
        fun genre(vararg values: Int) = { r: Recorded -> r.genre1 in values.toList() }
        listOf(
            "すべて" to { _: Recorded -> true },
            "未視聴" to { r: Recorded -> !store.isWatched(r.id) },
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
    private var recorded = emptyList<Recorded>()
    private var available: Long? = null
    private var tab = 0
    private var grouped = true
    private var groupRuleId: Int? = null
    private val selected = mutableSetOf<Int>()

    private lateinit var main: Pane
    private lateinit var group: Pane
    private lateinit var groupShade: View
    private val active get() = if (groupRuleId != null) group else main
    private lateinit var root: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var remainingText: TextView
    private lateinit var tabBar: LinearLayout
    private var keyGuideSelecting = false
    private var keyRepeating = false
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
        load()
    }

    private fun load() {
        worker.execute {
            try {
                val newChannels = channels.ifEmpty { Api.channels() }
                val newRecorded = Api.recorded().sortedByDescending { it.startAt }
                val available = Api.storageAvailableOrNull()
                worker.post {
                    remainingText.showRemaining(available)
                    this.available = available
                    channels = newChannels
                    recorded = newRecorded
                    // 画面を開いて最初の読み込みでは、最後に再生した番組の行（まとめ番組ではまとめの行）にカーソルを置く
                    rebuild(cursorId = store.lastPlayed().takeIf { main.rows.isEmpty() })
                }
            } catch (e: Exception) {
                Log.e(TAG, "load failed", e)
                worker.post { main.message.showMessage("録画一覧を取得できません") }
            }
        }
    }

    /** [cursorId]の番組を含む行がある場合は、[mainCursorKey]より優先してカーソルを置く。まとめ番組の枠の番組が無くなった場合は枠を閉じる */
    private fun rebuild(mainCursorKey: String? = main.rows.getOrNull(main.cursor)?.key, cursorId: Int? = null) {
        val programs = recorded.filter(tabs[tab].second)
        selected.retainAll(recorded.map { it.id }.toSet())
        val rows = if (!grouped) {
            programs.map { Row(listOf(it), false) }
        } else {
            val byRule = programs.filter { it.ruleId != null }.groupBy { it.ruleId }
            programs.mapNotNull { r ->
                val group = byRule[r.ruleId]
                when {
                    group == null || group.size < 2 -> Row(listOf(r), false)
                    group[0] === r -> Row(group, true)
                    else -> null
                }
            }
        }
        main.setRows(rows, rows.firstOrNull { row -> row.programs.any { it.id == cursorId } }?.key ?: mainCursorKey)
        groupRuleId?.let { ruleId ->
            val rows = groupRows(ruleId)
            if (rows.isEmpty()) groupRuleId = null else group.setRows(rows)
        }
        render()
    }

    /** 古い順 */
    private fun groupRows(ruleId: Int) =
        recorded.filter(tabs[tab].second).filter { it.ruleId == ruleId }.reversed().map { Row(listOf(it), false) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        keyRepeating = event.repeatCount > 0
        val pane = active
        val page = pane.cursor / PAGE_SIZE
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveCursor(pane.cursor - 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveCursor(pane.cursor + 1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> moveCursor((page - 1) * PAGE_SIZE)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> moveCursor((page + 1) * PAGE_SIZE)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (pane === main && tab > 0) selectTab(tab - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (pane === main && tab < tabs.size - 1) selectTab(tab + 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                pane.rows.getOrNull(pane.cursor)?.let { if (selected.isEmpty()) open(it) else toggleSelection(it) }
            KeyEvent.KEYCODE_MENU -> showSubmenu()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun moveCursor(index: Int) {
        val pane = active
        if (index !in pane.rows.indices) return
        if (index / PAGE_SIZE != pane.cursor / PAGE_SIZE) pane.list.fadeSwap()
        pane.cursor = index
        groupRuleId?.let { store.saveGroupCursor(it, pane.rows[index].head.id) }
        render()
    }

    private fun selectTab(index: Int) {
        tab = index
        main.cursor = 0
        main.list.fadeSwap()
        rebuild(mainCursorKey = null)
    }

    private fun open(row: Row) {
        if (!row.isGroup) {
            play(row.head, fromStart = false)
            return
        }
        val ruleId = row.head.ruleId ?: return
        val rows = groupRows(ruleId)
        val saved = rows.indexOfFirst { it.head.id == store.groupCursor(ruleId) }
        val unwatched = rows.indexOfFirst { !store.isWatched(it.head.id) }
        group.rows = rows
        group.cursor = when {
            saved >= 0 -> saved
            unwatched >= 0 -> unwatched
            else -> rows.size - 1
        }
        groupRuleId = ruleId
        render()
    }

    private fun play(r: Recorded, fromStart: Boolean) {
        if (r.videoFileId == null) return
        store.saveLastPlayed(r.id)
        PlaybackActivity.start(this, r, fromStart)
    }

    private fun toggleSelection(row: Row) {
        val ids = row.selectableIds
        if (ids.isEmpty()) return
        if (selected.containsAll(ids)) selected.removeAll(ids.toSet()) else selected.addAll(ids)
        render()
    }

    /** 項目は常に同じ並びにして、使えない項目は灰色にする */
    private fun showSubmenu() {
        val row = active.rows.getOrNull(active.cursor) ?: return
        val r = row.head
        val selecting = selected.isNotEmpty()
        val single = !selecting && !row.isGroup
        val deleteTargets = when {
            selecting -> recorded.filter { it.id in selected }
            single && r.isDeletable -> listOf(r)
            else -> null
        }
        fun (() -> Unit).enabledIf(enabled: Boolean) = if (enabled) this else null
        showMenu("サブメニュー", listOf(
            "先頭から再生" to { play(r, fromStart = true) }.enabledIf(single),
            "つづきから再生" to { play(r, fromStart = false) }.enabledIf(single),
            "番組消去" to deleteTargets?.let { { confirmDelete(it) } },
            "内容確認" to {
                showDescription(r.name, "${formatDate(r.startAt)} ${formatTime(r.startAt)}  ${formatLength(r)}  ${channels[r.channelId]?.name.orEmpty()}", r.description, r.extended)
            }.enabledIf(single),
            (if (r.isProtected) "プロテクト解除" else "プロテクト設定") to { setProtected(r, !r.isProtected) }.enabledIf(single),
            (if (grouped) "全番組表示へ" else "まとめ表示へ") to {
                grouped = !grouped
                rebuild(mainCursorKey = if (row.isGroup) null else row.key)
            }.enabledIf(!selecting && groupRuleId == null),
            if (selecting) "選択を取り消す" to {
                selected.clear()
                render()
            } else "複数選択" to { toggleSelection(row) }.enabledIf(row.selectableIds.isNotEmpty()),
        ))
    }

    /** 複数の場合は番組の欄を空にする */
    private fun confirmDelete(programs: List<Recorded>) {
        val r = programs.singleOrNull()
        fun text(value: CharSequence?, sizeSp: Float = 20f) = label(sizeSp).apply {
            text = value ?: ""
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        fun box(vararg lines: View) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFFFFFF.toInt(), 2, ROW_LINE_COLOR)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            lines.forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) }) }
        }
        fun field(name: String, value: CharSequence?) = LinearLayout(this).apply {
            addView(text(if (value == null) null else name, 18f), LinearLayout.LayoutParams(dp(100), WRAP_CONTENT))
            addView(text(value))
        }
        val info = LinearLayout(this).apply {
            addView(box(
                field("録画日", r?.let { formatDateColored(it.startAt, "yyyy/MM/dd(E)") }),
                field("チャンネル", r?.let { channelText(it) }),
            ), LinearLayout.LayoutParams(0, WRAP_CONTENT, 3f).apply { rightMargin = dp(4) })
            addView(box(field("開始時刻", r?.let { formatTime(it.startAt) })), LinearLayout.LayoutParams(0, MATCH_PARENT, 2f))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(box(text(r?.let { programName(it.name) })), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(4) })
            addView(info)
            available?.let { bytes ->
                addView(LinearLayout(this@RecordedListActivity).apply {
                    gravity = Gravity.CENTER
                    addView(text("消去後のディスクの空き時間"))
                    addView(box(text(formatRecordable(bytes + programs.sumOf { it.videoSize }))), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(20) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            }
            addView(label(20f).apply {
                text = (if (r == null) "${programs.size}個の番組が選択されています。\n" else "") + "消去してもよろしいですか？"
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.2f)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(12), 0, dp(4)) })
        }
        showMenu("番組消去", listOf("消去" to { delete(programs) }, "キャンセル" to {}), focus = 1, horizontal = true, widthDp = 560, content = content)
    }

    private fun delete(programs: List<Recorded>) {
        selected.clear()
        update("消去できません") {
            programs.forEach {
                Api.deleteRecorded(it.id)
                Log.i(TAG, "deleted recorded=${it.id}")
            }
        }
    }

    private fun setProtected(r: Recorded, protect: Boolean) = update("プロテクトを変更できません") {
        Api.setProtected(r.id, protect)
        Log.i(TAG, "protect recorded=${r.id} $protect")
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
        main = Pane()
        group = Pane()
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
        root = screen(header(titleText, remainingText), content, keyGuide()).apply { clipChildren = false }
        setContentView(root)
        renderHeader()
        main.message.showMessage("読み込み中")
    }

    private fun keyGuide() = if (selected.isEmpty()) keyGuide(
        Key.OK to "再生", Key.REWIND to "前ページ", Key.FAST_FORWARD to "次ページ",
        Key.MENU to "サブメニュー", Key.BACK to "戻る",
    ) else keyGuide(
        Key.OK to "選択/取消", Key.REWIND to "前ページ", Key.FAST_FORWARD to "次ページ",
        Key.MENU to "サブメニュー", Key.BACK to "選択を取り消す",
    )

    private fun buildRow(): RowViews {
        fun divider() = View(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF3A3E42.toInt())
        }
        val marks = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val date = label(17f)
        val channel = label(17f).apply { maxLines = 1 }
        val name = label(17f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val line = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(marks, LinearLayout.LayoutParams(dp(120), MATCH_PARENT))
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(date, LinearLayout.LayoutParams(dp(120), WRAP_CONTENT).apply { leftMargin = dp(10) })
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(channel, LinearLayout.LayoutParams(dp(150), WRAP_CONTENT).apply { leftMargin = dp(10) })
            addView(divider(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(10), 0, dp(10), 0) })
        }
        val detail = label(17f).apply {
            // 2行目は放送局の欄にそろえる
            setPadding(dp(120 + 1 + 10 + 120 + 1 + 10), 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        // 2行目は常に1行目の下に置き、行の高さで切って隠す。行を広げる途中で1行目の文字が動かないように
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(line, LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)))
            addView(detail, LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)))
        }
        val root = LinearLayout(this).apply {
            gravity = Gravity.TOP
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(ROW_HEIGHT_DP)).apply { bottomMargin = dp(2) }
            addView(thumb, LinearLayout.LayoutParams(dp(66), dp(ROW_HEIGHT_DP)))
            addView(column, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        return RowViews(root, thumb, marks, date, channel, name, detail)
    }

    /** 読み込み前から同じ形で出す */
    private fun renderHeader() {
        titleText.text = if (grouped) "録画一覧（まとめ表示）" else "録画一覧（全番組表示）"
        for (i in 0 until tabBar.childCount) {
            val view = tabBar.getChildAt(i) as TextView
            val selected = i == tab
            view.text = if (selected) "‹ ${tabs[i].first} ›" else tabs[i].first
            view.textSize = if (selected) 21f else 16f
            view.background = if (selected) rounded(0xFFFFFFFF.toInt(), 6, ROW_LINE_COLOR)
            else GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFEEEFF1.toInt(), 0xFFC4C8CC.toInt())).apply {
                cornerRadius = dp(4).toFloat()
                setStroke(dp(1), ROW_LINE_COLOR)
            }
            // 最長の「ドキュメンタリー」を選んでもタブが画面幅に収まる余白
            view.setPadding(dp(if (selected) 12 else 10), dp(if (selected) 9 else 5), dp(if (selected) 12 else 10), dp(if (selected) 9 else 5))
        }
    }

    private fun render() {
        renderHeader()
        if (keyGuideSelecting != selected.isNotEmpty()) {
            keyGuideSelecting = selected.isNotEmpty()
            root.removeViewAt(root.childCount - 1)
            root.addView(keyGuide(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        renderPane(main)
        groupShade.setOpen(groupRuleId != null)
        group.view.setOpen(groupRuleId != null, scaleFrom = POPUP_SCALE_FROM)
        if (groupRuleId != null) renderPane(group)
    }

    private fun renderPane(pane: Pane) {
        val page = pane.cursor / PAGE_SIZE
        pane.pageText.text = formatPage(pane.cursor, pane.rows.size, PAGE_SIZE)
        if (pane.rows.isEmpty()) pane.message.showMessage("録画がありません") else pane.message.visibility = View.GONE
        pane.focus.set(pane.cursor - page * PAGE_SIZE, List(PAGE_SIZE) { pane.rows.getOrNull(page * PAGE_SIZE + it)?.key }, animate = !keyRepeating)
        pane.rowViews.forEachIndexed { i, views ->
            val index = page * PAGE_SIZE + i
            val row = pane.rows.getOrNull(index)
            if (row == null) {
                views.root.visibility = View.GONE
            } else {
                bindRow(views, row)
            }
        }
    }

    private fun bindRow(views: RowViews, row: Row) {
        val r = row.head
        views.root.visibility = View.VISIBLE

        val ids = row.selectableIds
        val marks = listOfNotNull(
            ("✓" to MARK_BLUE).takeIf { ids.isNotEmpty() && selected.containsAll(ids) },
            ("未" to MARK_BLUE).takeIf { row.programs.any { !store.isWatched(it.id) } },
            ("録画中" to MARK_RED).takeIf { row.programs.any { it.isRecording } },
            ("まとめ" to MARK_GREEN).takeIf { row.isGroup },
            ("プロテクト" to MARK_GREY).takeIf { !row.isGroup && r.isProtected },
        )
        // 内容の変わらない行は作り直さない。作り直すとキーを受けたフレームが遅れる（RowFocus参照）
        val content = listOf(row.key, marks, row.programs.size, r.name, r.startAt, r.endAt, channelText(r), r.thumbnailId)
        if (views.root.tag == content) return
        views.root.tag = content
        views.marks.removeAllViews()
        marks.forEach { (text, color) -> views.marks.addView(mark(text, color)) }

        views.date.text = formatDateColored(r.startAt)
        views.channel.text = channelText(r)
        views.name.text = programName(r.name)
        views.detail.text = "開始時刻 ${formatTime(r.startAt)}    録画時間 ${formatLength(r)}" + if (row.isGroup) "    番組数 ${row.programs.size}" else ""
        bindThumbnail(views.thumb, r.thumbnailId)
    }

    private fun bindThumbnail(view: ImageView, thumbnailId: Int?) {
        view.tag = thumbnailId
        view.setImageBitmap(thumbnailId?.let { thumbnails.get(it) })
        if (thumbnailId == null || thumbnails.get(thumbnailId) != null || !loadingThumbnails.add(thumbnailId)) return
        thumbnailWorker.execute {
            val bitmap = try {
                Api.thumbnail(thumbnailId, dp(130))
            } catch (e: Exception) {
                Log.w(TAG, "thumbnail $thumbnailId: ${e.message}")
                null
            }
            thumbnailWorker.post {
                loadingThumbnails.remove(thumbnailId)
                if (bitmap == null) return@post
                thumbnails.put(thumbnailId, bitmap)
                (main.rowViews + group.rowViews).filter { it.thumb.tag == thumbnailId }.forEach { it.thumb.setImageBitmap(bitmap) }
            }
        }
    }

    private fun channelText(r: Recorded) = "地上D ${channels[r.channelId]?.number.orEmpty()}"

    private fun formatLength(r: Recorded): String {
        val minutes = (r.endAt - r.startAt) / 60_000
        return "%d:%02d".format(minutes / 60, minutes % 60)
    }

    companion object {
        private const val TAG = "RecordedList"
        private const val PAGE_SIZE = 8

        /** カーソルの無い行の高さ。カーソルの行は2行分 */
        private const val ROW_HEIGHT_DP = 37
    }
}
