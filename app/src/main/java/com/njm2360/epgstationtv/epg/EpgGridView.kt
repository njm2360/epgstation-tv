package com.njm2360.epgstationtv.epg

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.View
import android.view.animation.AnimationUtils
import android.widget.FrameLayout
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 実機はメモリが少ないので、表示範囲の枠だけをCanvasに描く。表示範囲とカーソルを変えた後はupdateを呼ぶ */
class EpgGridView(context: Context) : FrameLayout(context) {

    // 番組表の描き直しは実機で1回30ms以上かかる。カーソルは別のViewに描き、カーソルの移動では番組表を描き直さない
    private val cells = object : View(context) {
        override fun onDraw(canvas: Canvas) = drawGrid(canvas)
    }
    private val cursor = object : View(context) {
        override fun onDraw(canvas: Canvas) = drawCursor(canvas)
    }

    var columns = emptyList<Column>()
        set(value) {
            field = value
            hidden = value.map { hiddenPrograms(it.programs) }
        }

    /** 予約のある番組のマークの色。キーは番組ID */
    var reserveColors = emptyMap<Long, Int>()
        set(value) {
            field = value
            // 番組表を読み直した後にも設定されるので、番組情報が変わった枠もここで計算し直す
            clearLayouts()
            cells.invalidate()
        }

    /** キーは放送局ID */
    var logos = emptyMap<Long, Bitmap>()
        set(value) {
            field = value
            cells.invalidate()
        }

    var mode = MODES[DEFAULT_MODE]
        set(value) {
            field = value
            applyMode()
        }

    var viewTop = 0L

    /** 画面の左端の列に出す局。列は局を環状に並べたもので、表示チャンネル数が局数より多い場合は同じ局が繰り返し並ぶ */
    var offset = 0

    /** 1局表示の局（[columns]の位置）。nullは全局の表示。1局表示では画面の列iに[viewTop]のi日後からの時間帯を出し、[offset]は使わない */
    var channel: Int? = null

    /** カーソルの画面上の列 */
    var cursorSlot = 0
    var cursorIndex = 0
    val cursorColumn get() = channel ?: columnAt(cursorSlot)

    private val scaleWidth = context.dp(34).toFloat()
    private val headerHeight = context.dp(46).toFloat()
    private var logoHeight = 0f
    private val padding = context.dp(2).toFloat()
    private val fill = Paint()
    private val logoPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val logoRect = RectF()

    /** 隠れた番組がある境界の青い線の太さ */
    private val hiddenLine = context.dp(2).toFloat()
    private val stripPath = Path()
    private val stripBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = LINE_COLOR
    }
    private val headerPaint = textPaint(Color.WHITE)
    private val keyPaint = textPaint().apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val scalePaint = textPaint(Color.WHITE).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val datePaint = textPaint(Color.WHITE)
    private val dateFormat = SimpleDateFormat("dE", Locale.JAPAN)
    private val cellPaint = textPaint()
    private val minutePaint = textPaint().apply { typeface = Typeface.DEFAULT_BOLD }
    private val markPaint = textPaint(Color.WHITE)

    /** 隠れた番組の帯の高さ */
    private var lineHeight = 0f

    /** 列ごと。trueは枠を描かない番組 */
    private var hidden = emptyList<BooleanArray>()

    /** 開始の分の列幅 */
    private var minuteWidth = 0f

    /** 時刻の文字の大きさの上限と、行の送りの倍率 */
    private var scaleTextSize = 0f
    private var scaleSpacing = 0f
    private val calendar = Calendar.getInstance()

    // 実機では1枠の配置計算に1ms以上かかり、時間帯を移すと70枠ほどになる。前後の時間帯は別スレッドで先に計算しておく
    private val layouts = LruCache<Long, StaticLayout>(512)

    /** 番組名の前に「予」を書く枠の配置。キーは番組ID */
    private val inlineMarkLayouts = HashMap<Long, StaticLayout>()
    private val prefetcher = Executors.newSingleThreadExecutor()

    // 別スレッドで使うので、文字の大きさを変える時は作り直す
    private var prefetchPaint = TextPaint(cellPaint)

    // 予約更新と表示モードの変更で進める。古い番組情報・文字の大きさで計算した配置をキャッシュに入れないため
    @Volatile private var generation = 0

    private val columnWidth get() = (width - 2 * scaleWidth) / mode.channels
    private val hourHeight get() = (height - headerHeight) / mode.hours

    // カーソルの枠。番組の枠の色に重ねて暗い方の色を残すので、文字は黒のまま見える
    private val cursorPaint = Paint().apply {
        color = CURSOR_COLOR
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
    }

    /** 描いているカーソルの枠と、動かし始めた位置・時刻。cursorFromがnullの場合は動かさない */
    private val shownCursor = RectF()
    private var cursorFrom: RectF? = null
    private var cursorStart = 0L

    // updateで描いた表示範囲
    private var shownTop = 0L
    private var shownOffset = 0
    private var shownMode: Mode? = null
    private var shownColumns: List<Column>? = null
    private var shownChannel: Int? = null

    init {
        addView(cells)
        addView(cursor)
        applyMode()
    }

    private fun columnAt(slot: Int) = channel ?: Math.floorMod(offset + slot, columns.size)

    /** 画面の列[slot]の表示範囲の上端 */
    fun slotTop(slot: Int) = if (channel == null) viewTop else viewTop + slot * DAY

    /** 列が狭く時間が長いほど、文字を小さくして枠に収める */
    private fun applyMode() {
        fun sp(size: Float, scale: Float = mode.textScale) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size * scale, resources.displayMetrics)
        // 局名の行の高さと時刻の列の幅は固定なので、局名・番号・ロゴ・時刻は7チャンネルより大きくしない
        val headerScale = minOf(mode.textScale, 1f)
        headerPaint.textSize = sp(16f, headerScale)
        keyPaint.textSize = sp(13f, headerScale)
        datePaint.textSize = sp(20f, 1f)
        scaleTextSize = sp(15f, headerScale)
        scalePaint.textSize = scaleTextSize
        scaleSpacing = scalePaint.fontSpacing / scaleTextSize
        cellPaint.textSize = sp(11f)
        minutePaint.textSize = sp(11f)
        markPaint.textSize = sp(11f)
        logoHeight = context.dp(20) * headerScale
        lineHeight = cellPaint.fontSpacing + 2 * padding
        minuteWidth = minutePaint.measureText("00") + 2 * padding
        prefetchPaint = TextPaint(cellPaint)
        clearLayouts()
        cells.invalidate()
    }

    private fun clearLayouts() {
        synchronized(layouts) {
            generation++
            layouts.evictAll()
        }
        inlineMarkLayouts.clear()
    }

    /** 表示範囲が変わった場合は番組表を描き直す。カーソルは1時間・1列・1ページの送りまでは前の位置から動かし、日付の移動と表示の切り替えではすぐに移す */
    fun update() {
        val same = mode === shownMode && columns === shownColumns && channel == shownChannel
        val step = Math.floorMod(offset - shownOffset, columns.size.coerceAtLeast(1))
        val near = same && Math.abs(viewTop - shownTop) <= mode.hours * HOUR && (step <= 1 || step >= columns.size - 1)
        if (!same || viewTop != shownTop || offset != shownOffset) cells.invalidate()
        shownTop = viewTop
        shownOffset = offset
        shownMode = mode
        shownColumns = columns
        shownChannel = channel
        cursorFrom = if (near && cursorRect() != null && !shownCursor.isEmpty) RectF(shownCursor) else null
        cursorStart = WAITING
        cursor.invalidate()
    }

    /** [index]の次に枠を描く番組の位置。無い場合は番組数 */
    private fun nextCell(hidden: BooleanArray, index: Int): Int {
        var next = index + 1
        while (next < hidden.size && hidden[next]) next++
        return next
    }

    /** 枠の下端。次に枠を描く番組[next]の30分の行の上端。最後の番組は放送終了まで */
    private fun cellBottom(programs: List<Program>, next: Int) = programs.getOrNull(next)?.let { halfHourFloor(it.startAt) } ?: programs[next - 1].endAt

    /**
     * カーソルの番組の枠。隠れた番組と、枠が表示範囲の上端より上で終わる番組はnull。
     * 放送中の番組は、次の番組が表示範囲の上端の行から描かれる場合、枠が表示範囲の上端より上で終わる
     */
    private fun cursorRect(): RectF? {
        val programs = columns.getOrNull(cursorColumn)?.programs ?: return null
        val hidden = hidden.getOrNull(cursorColumn) ?: return null
        if (hidden.getOrNull(cursorIndex) != false) return null
        val next = nextCell(hidden, cursorIndex)
        val bottom = cellBottom(programs, next)
        val top = slotTop(cursorSlot)
        if (bottom <= top) return null
        val x = scaleWidth + cursorSlot * columnWidth
        // 青い線にカーソルの色を重ねない
        val bottomY = if (hidden[next - 1]) hiddenLineTop(timeY(bottom, top)) else timeY(bottom, top)
        return RectF(x + 1, timeY(halfHourFloor(programs[cursorIndex].startAt), top) + 1, x + columnWidth, bottomY)
    }

    /** カーソルが隠れた番組にあり、次の枠との境界が表示範囲の上端にある。帯を境界の上に置けず、次の番組名に重なる */
    fun isStripAtTop(): Boolean {
        val programs = columns.getOrNull(cursorColumn)?.programs ?: return false
        val hidden = hidden.getOrNull(cursorColumn) ?: return false
        return hidden.getOrNull(cursorIndex) == true && cellBottom(programs, nextCell(hidden, cursorIndex)) <= slotTop(cursorSlot)
    }

    /** [top]は列の表示範囲の上端 */
    private fun timeY(time: Long, top: Long) = headerHeight + (time - top) * hourHeight / HOUR

    /** 青い線の上端。線は境界[y]の上に引き、境界が表示範囲の上端の場合は下に引く */
    private fun hiddenLineTop(y: Float) = maxOf(y + 1 - hiddenLine, headerHeight)

    private fun drawCursor(canvas: Canvas) {
        if (columns.isEmpty()) return
        canvas.clipRect(scaleWidth, headerHeight, width - scaleWidth, height.toFloat())
        val target = cursorRect()
        if (target == null) {
            shownCursor.setEmpty()
            drawHiddenCursor(canvas, columnWidth)
            return
        }
        val from = cursorFrom
        // キーを受けたフレームは情報欄の書き換えで遅れる。そのフレームはカーソルを前の位置に描き、動く時間は次のフレームから数える
        when (cursorStart) {
            WAITING -> cursorStart = NEXT_FRAME
            NEXT_FRAME -> cursorStart = AnimationUtils.currentAnimationTimeMillis()
        }
        val t = if (cursorStart == NEXT_FRAME) 0f else (AnimationUtils.currentAnimationTimeMillis() - cursorStart).toFloat() / MOVE_MS
        if (from == null || t >= 1) {
            shownCursor.set(target)
        } else {
            val f = ENTER_INTERPOLATOR.getInterpolation(t)
            shownCursor.set(from.left + (target.left - from.left) * f, from.top + (target.top - from.top) * f,
                from.right + (target.right - from.right) * f, from.bottom + (target.bottom - from.bottom) * f)
            cursor.postInvalidateOnAnimation()
        }
        canvas.drawRect(shownCursor, cursorPaint)
    }

    private fun drawGrid(canvas: Canvas) {
        if (columns.isEmpty()) return
        val columnWidth = columnWidth
        val hourHeight = hourHeight
        val right = width - scaleWidth

        fill.color = HEADER_COLOR
        canvas.drawRect(scaleWidth, 0f, right, headerHeight, fill)
        val keySize = keyPaint.textSize + padding
        for (slot in 0 until mode.channels) {
            val column = columns[columnAt(slot)]
            val x = scaleWidth + slot * columnWidth
            fill.color = LINE_COLOR
            canvas.drawRect(x, 0f, x + 1, headerHeight, fill)
            if (channel != null) {
                drawDate(canvas, column, slotTop(slot), x + columnWidth / 2)
                continue
            }
            logos[column.channelId]?.let { logo ->
                logoRect.set(x + padding, padding, x + padding + logoHeight * logo.width / logo.height, padding + logoHeight)
                canvas.drawBitmap(logo, null, logoRect, logoPaint)
            }
            // 狭い列ではロゴの右端を3桁番号で隠す
            val keyWidth = keyPaint.measureText(column.number) + 2 * padding
            fill.color = Color.WHITE
            canvas.drawRect(x + columnWidth - padding - keyWidth, padding, x + columnWidth - padding, padding + keySize, fill)
            canvas.drawText(column.number, x + columnWidth - padding - keyWidth / 2, padding + (keySize - keyPaint.ascent() - keyPaint.descent()) / 2, keyPaint)
            val name = TextUtils.ellipsize(column.name, headerPaint, columnWidth - 2 * padding, TextUtils.TruncateAt.END)
            canvas.drawText(name, 0, name.length, x + padding, headerHeight - padding - headerPaint.descent(), headerPaint)
        }

        // 1時間の高さが2行に足りない表示モードでは、時刻の文字を小さくして「時」を枠に収める
        scalePaint.textSize = minOf(scaleTextSize, (hourHeight - 2 * padding) / 2 / scaleSpacing)
        val scaleLine = scalePaint.fontSpacing
        for (h in 0 until mode.hours) {
            calendar.timeInMillis = viewTop + h * HOUR
            val hour = calendar.get(Calendar.HOUR_OF_DAY).toString()
            val y = headerHeight + h * hourHeight
            for (x in listOf(0f, right)) {
                fill.color = HEADER_COLOR
                canvas.drawRect(x, y + 1, x + scaleWidth, y + hourHeight, fill)
                canvas.drawText(hour, x + scaleWidth / 2, y + padding + scaleLine, scalePaint)
                canvas.drawText("時", x + scaleWidth / 2, y + padding + 2 * scaleLine, scalePaint)
            }
        }

        // 枠線は枠の隙間から見える背景色
        fill.color = LINE_COLOR
        canvas.drawRect(scaleWidth, headerHeight, right, height.toFloat(), fill)
        canvas.save()
        canvas.clipRect(scaleWidth, headerHeight, right, height.toFloat())
        for (slot in 0 until mode.channels) {
            val col = columnAt(slot)
            val x = scaleWidth + slot * columnWidth
            val top = slotTop(slot)
            val bottomTime = top + mode.hours * HOUR
            fill.color = EMPTY_COLOR
            canvas.drawRect(x + 1, headerHeight, x + columnWidth, height.toFloat(), fill)
            val programs = columns[col].programs
            val hidden = hidden[col]
            var i = firstEndingAfter(programs, top)
            // 隠れた番組は前の枠に含まれるので、枠を描く番組まで戻る
            while (i > 0 && i < programs.size && hidden[i]) i--
            while (i < programs.size && hidden[i]) i++
            while (i < programs.size && halfHourFloor(programs[i].startAt) < bottomTime) {
                val next = nextCell(hidden, i)
                val startAt = halfHourFloor(programs[i].startAt)
                val endAt = cellBottom(programs, next)
                drawCell(canvas, programs[i], startAt, endAt, top, x, columnWidth, hourHeight)
                // 表示範囲の両端の境界にも線を引くため、枠の上端と下端の両方を調べる
                if (i > 0 && hidden[i - 1] && startAt >= top) drawHiddenLine(canvas, timeY(startAt, top), x, columnWidth)
                if (hidden[next - 1] && endAt >= top) drawHiddenLine(canvas, timeY(endAt, top), x, columnWidth)
                i = next
            }
        }
        canvas.restore()
        prefetch()
    }

    override fun onDetachedFromWindow() {
        prefetcher.shutdownNow()
        super.onDetachedFromWindow()
    }

    /** 30分の行ごとに最も長い番組（同じ長さは先の番組）だけ枠を描き、残りは隠す */
    private fun hiddenPrograms(programs: List<Program>): BooleanArray {
        val hidden = BooleanArray(programs.size) { true }
        programs.indices.groupBy { halfHourFloor(programs[it].startAt) }.values.forEach { row ->
            hidden[row.maxBy { programs[it].endAt - programs[it].startAt }] = false
        }
        return hidden
    }

    /** 隠れた番組がある境界[y]の青い線 */
    private fun drawHiddenLine(canvas: Canvas, y: Float, x: Float, width: Float) {
        val top = hiddenLineTop(y)
        fill.color = MARK_BLUE
        canvas.drawRect(x + 1, top, x + width, top + hiddenLine, fill)
    }

    /** 1局表示の列見出し。番組の無い列は日付を書かない */
    private fun drawDate(canvas: Canvas, column: Column, top: Long, centerX: Float) {
        if (top >= (column.programs.lastOrNull()?.endAt ?: 0)) return
        val text = dateFormat.format(Date(top))
        val weekday = text.length - 1
        var x = centerX - datePaint.measureText(text) / 2
        val baseline = (headerHeight - datePaint.ascent() - datePaint.descent()) / 2
        datePaint.color = Color.WHITE
        canvas.drawText(text, 0, weekday, x, baseline, datePaint)
        x += datePaint.measureText(text, 0, weekday)
        datePaint.color = weekdayColor(top, HEADER_SATURDAY_COLOR, HEADER_SUNDAY_COLOR) ?: Color.WHITE
        canvas.drawText(text, weekday, text.length, x, baseline, datePaint)
    }

    /** [startAt]・[endAt]は30分単位にそろえた値で、放送時間とはずれる。[columnTop]は列の表示範囲の上端 */
    private fun drawCell(canvas: Canvas, p: Program, startAt: Long, endAt: Long, columnTop: Long, x: Float, width: Float, hourHeight: Float) {
        val top = headerHeight + (startAt - columnTop) * hourHeight / HOUR
        val bottom = headerHeight + (endAt - columnTop) * hourHeight / HOUR
        val genre = GENRE_COLORS[p.genre1]
        fill.color = genre?.second ?: Color.WHITE
        canvas.drawRect(x + 1, top + 1, x + width, bottom, fill)
        if (genre != null) {
            fill.color = genre.first
            canvas.drawRect(x + 1, top + 1, x + 1 + minuteWidth, bottom, fill)
        }

        // 放送中の番組も名前が見えるように、表示範囲の上端から書く
        val textTop = maxOf(top, headerHeight) + padding
        val available = minOf(bottom, height.toFloat()) - textTop
        val mark = reserveColors[p.id]
        // 「予」は開始の分の下に書く。2行目が収まらない枠では番組名の前に書く
        val inlineMark = mark != null && 2 * cellPaint.fontSpacing > available
        val layout = if (inlineMark) inlineMarkLayouts.getOrPut(p.id) { buildLayout(p, cellPaint, mark) }
        else layouts.get(p.id) ?: buildLayout(p, cellPaint).also { layouts.put(p.id, it) }
        var line = layout.getLineForVertical(available.toInt())
        if (line > 0 && layout.getLineBottom(line) > available) line--
        val minute = (p.startAt / MINUTE % 60).toInt()
        // 文字を小さくした表示モードでは30分の枠に1行が収まらないことがある。1行目は枠の下端で切って描く
        canvas.save()
        canvas.clipRect(x, textTop, x + width, minOf(textTop + layout.getLineBottom(line), bottom))
        // 表示範囲の上端より前に始まった番組は、分を書かない
        if (p.startAt >= columnTop) canvas.drawText(MINUTES[minute], x + 1 + padding, textTop + layout.getLineBaseline(0), minutePaint)
        canvas.translate(x + 1 + minuteWidth + padding, textTop)
        if (line == layout.lineCount - 1) layout.draw(canvas) else drawEllipsized(canvas, layout, line)
        canvas.restore()
        if (mark != null && !inlineMark) {
            val markTop = textTop + cellPaint.fontSpacing
            fill.color = mark
            canvas.drawRect(x + 1 + padding, markTop, x + 1 + padding + markPaint.measureText(MARK), markTop + markPaint.fontSpacing, fill)
            canvas.drawText(MARK, x + 1 + padding, markTop - markPaint.ascent(), markPaint)
        }
    }

    /** 続きがある場合は、[line]（収まる最後の行）の末尾を「…」に替える */
    private fun drawEllipsized(canvas: Canvas, layout: StaticLayout, line: Int) {
        val text = layout.text as Spanned
        val lineTop = layout.getLineTop(line).toFloat()
        canvas.save()
        canvas.clipRect(0f, 0f, layout.width.toFloat(), lineTop)
        layout.draw(canvas)
        canvas.restore()
        val limit = layout.width - cellPaint.measureText(ELLIPSIS)
        val start = layout.getLineStart(line)
        var end: Int
        val cut: Float
        // 改行で終わる短い行（番組名の最後の行）は文字の直後に置く
        if (layout.getLineMax(line) <= limit) {
            end = layout.getLineEnd(line)
            cut = layout.getLineMax(line)
        } else {
            end = layout.getOffsetForHorizontal(line, limit)
            if (end > start && layout.getPrimaryHorizontal(end) > limit) end--
            // 囲み文字（[字]など）の途中では切らない
            text.getSpans(end, end, ReplacementSpan::class.java).forEach { if (text.getSpanEnd(it) > end) end = minOf(end, text.getSpanStart(it)) }
            cut = layout.getPrimaryHorizontal(end)
        }
        canvas.save()
        canvas.clipRect(0f, lineTop, cut, layout.getLineBottom(line).toFloat())
        layout.draw(canvas)
        canvas.restore()
        // 「…」は直前の文字の色（番組名は黒、説明は灰色）
        val last = maxOf(start, end - 1)
        val color = text.getSpans(last, last + 1, ForegroundColorSpan::class.java).lastOrNull()?.foregroundColor ?: TEXT_COLOR
        val textColor = cellPaint.color
        cellPaint.color = color
        canvas.drawText(ELLIPSIS, cut, layout.getLineBaseline(line).toFloat(), cellPaint)
        cellPaint.color = textColor
    }

    /** カーソルが[cursorRect]がnullの番組にある場合、次の枠との境界の上（境界の上に収まらない場合は表示範囲の上端）に開始の分と番組名の帯を重ねる */
    private fun drawHiddenCursor(canvas: Canvas, columnWidth: Float) {
        val programs = columns.getOrNull(cursorColumn)?.programs ?: return
        val hidden = hidden.getOrNull(cursorColumn) ?: return
        val p = programs.getOrNull(cursorIndex) ?: return
        val boundary = cellBottom(programs, nextCell(hidden, cursorIndex))
        val x = scaleWidth + cursorSlot * columnWidth
        val top = (hiddenLineTop(timeY(boundary, slotTop(cursorSlot))) - lineHeight).coerceIn(headerHeight, height - lineHeight)
        val cut = lineHeight / 2
        stripPath.reset()
        stripPath.moveTo(x + 1 + cut, top)
        stripPath.lineTo(x + columnWidth, top)
        stripPath.lineTo(x + columnWidth, top + lineHeight)
        stripPath.lineTo(x + 1, top + lineHeight)
        stripPath.close()
        fill.color = CURSOR_COLOR
        canvas.drawPath(stripPath, fill)
        canvas.drawPath(stripPath, stripBorder)
        val baseline = top + padding - cellPaint.ascent()
        // 枠と同じく、表示範囲の上端より前に始まった番組は分を書かない
        if (p.startAt >= slotTop(cursorSlot)) canvas.drawText(MINUTES[(p.startAt / MINUTE % 60).toInt()], x + 1 + cut + padding, baseline, minutePaint)
        // 囲み文字を描くため、Canvas.drawTextでなくLayoutで描く。上下の余白が無いので、1行目の基準線は上端から-ascent
        val name = programName(p.name)
        val layout = StaticLayout.Builder.obtain(name, 0, name.length, cellPaint, (columnWidth - cut - minuteWidth - 2 * padding).toInt())
            .setIncludePad(false)
            .setMaxLines(1)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate(x + 1 + cut + minuteWidth + padding, top + padding)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun prefetch() {
        val span = mode.hours * HOUR
        val ranges = channel?.let { c -> List(mode.channels) { columns[c] to slotTop(it) } } ?: columns.map { it to viewTop }
        val generation = generation
        val paint = prefetchPaint
        prefetcher.execute {
            for ((column, top) in ranges) {
                val start = top - span
                val end = top + 2 * span
                var i = firstEndingAfter(column.programs, start)
                while (i < column.programs.size && column.programs[i].startAt < end) {
                    val p = column.programs[i++]
                    if (layouts.get(p.id) != null) continue
                    val layout = buildLayout(p, paint)
                    // 世代の確認とputの間にevictAllが入らないように
                    synchronized(layouts) { if (generation == this.generation) layouts.put(p.id, layout) }
                }
            }
        }
    }

    /** 説明が長いので、枠に入る文字数で切ってから計算する。[paint]はスレッドごとに別のものを渡す。[mark]は番組名の前に書く「予」の色で、nullの場合は書かない */
    private fun buildLayout(p: Program, paint: TextPaint, mark: Int? = null): StaticLayout {
        val width = (columnWidth - minuteWidth - 2 * padding).toInt()
        val maxHeight = minOf((p.endAt - p.startAt) * hourHeight / HOUR, height - headerHeight)
        val text = SpannableStringBuilder()
        if (mark != null) {
            text.append(MARK)
            text.setSpan(BackgroundColorSpan(mark), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(ForegroundColorSpan(Color.WHITE), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text.append(programName(p.name))
        if (p.description.isNotBlank()) {
            text.append("\n").append(p.description, ForegroundColorSpan(DESCRIPTION_COLOR), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // 1行の文字数は半角換算で多めに見積もる
        val maxChars = ((maxHeight / paint.fontSpacing).toInt() + 1) * (width / (paint.textSize / 2)).toInt()
        if (text.length > maxChars) text.delete(maxChars, text.length).append(ELLIPSIS)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            // 上下の余白を足さない。7チャンネル（5時間）の30分の枠に2行を収めるため
            .setIncludePad(false)
            .build()
    }

    private fun textPaint(color: Int = TEXT_COLOR) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    /** 表示チャンネル数と縦の時間数の組。[textScale]は7チャンネルに対する文字の大きさの倍率。1局表示では[channels]は表示日数 */
    class Mode(val channels: Int, val hours: Int, val textScale: Float)

    companion object {
        // 3・5チャンネルの文字の大きさは、1枠の1行の文字数と1時間の行数を優先した値。7チャンネル以上は、文字数より離れた位置からの読みやすさを優先した値
        val MODES = listOf(
            Mode(3, 3, 1.64f), Mode(5, 4, 1.3f), Mode(7, 5, 1.15f), Mode(9, 7, 1.05f),
            Mode(11, 8, 1f), Mode(15, 10, 0.9f), Mode(19, 12, 0.79f),
        )
        private const val DEFAULT_MODE = 2

        /** 番組概要の文字 */
        const val DESCRIPTION_COLOR = 0xFF4A4E52.toInt()

        /** 1局表示の表示日数。時間数と文字の大きさは3・5・7・9チャンネルと同じ */
        val DAY_MODES = listOf(3, 5, 7, 8).zip(MODES) { days, m -> Mode(days, m.hours, m.textScale) }

        // cursorStartの値。動き始める前
        private const val WAITING = -1L
        private const val NEXT_FRAME = -2L
        private const val HALF_HOUR = HOUR / 2
        private const val ELLIPSIS = "…"
        private const val MARK = "予"

        /** JSTは時間単位の時差なので、UTCのまま30分で切り捨ててよい */
        private fun halfHourFloor(time: Long) = time / HALF_HOUR * HALF_HOUR
        private const val HEADER_COLOR = 0xFF46494D.toInt()

        /** 見出しに書く土曜・日曜の文字色。[HEADER_COLOR]とのコントラスト比を4.5以上にする */
        private const val HEADER_SATURDAY_COLOR = 0xFF8FBAFF.toInt()
        private const val HEADER_SUNDAY_COLOR = 0xFFFF9E94.toInt()
        private const val LINE_COLOR = 0xFF8E9399.toInt()
        private const val EMPTY_COLOR = 0xFFD6D9DC.toInt()
        private val MINUTES = Array(60) { it.toString().padStart(2, '0') }

        // キーはARIBのgenre1（6映画、1スポーツ、4音楽、3ドラマ、7アニメ/特撮）。値は（分の列の色、枠の色）
        private val GENRE_COLORS = mapOf(
            6 to (0xFFEE9CB0.toInt() to 0xFFFBE7EC.toInt()),
            1 to (0xFFB99BDB.toInt() to 0xFFF0E8F8.toInt()),
            4 to (0xFF8FCB8A.toInt() to 0xFFE6F4E4.toInt()),
            3 to (0xFFD9AE7E.toInt() to 0xFFF6EBDD.toInt()),
            7 to (0xFF86BDE8.toInt() to 0xFFE3F0FA.toInt()),
        )

        /** 終了が[time]より後の最初の番組。programsは重ならず開始時刻順の前提 */
        fun firstEndingAfter(programs: List<Program>, time: Long): Int {
            var low = 0
            var high = programs.size
            while (low < high) {
                val mid = (low + high) / 2
                if (programs[mid].endAt <= time) low = mid + 1 else high = mid
            }
            return low
        }
    }
}
