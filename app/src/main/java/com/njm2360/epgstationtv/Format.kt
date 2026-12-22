package com.njm2360.epgstationtv

import android.text.Spannable
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 放送種別。チャンネル番号の前に出す */
const val BROADCAST_LABEL = "地上D"

private const val SATURDAY_COLOR = 0xFF1E5BC6.toInt()
private const val SUNDAY_COLOR = 0xFFD0281E.toInt()

/** 土曜は青、日曜は赤。色を付けるのは「(E)」 */
fun formatDateColored(ms: Long, pattern: String = "M/d(E)"): CharSequence {
    val text = SpannableString(SimpleDateFormat(pattern, Locale.JAPAN).format(Date(ms)))
    val color = weekdayColor(ms) ?: return text
    text.setSpan(ForegroundColorSpan(color), text.indexOf('('), text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    return text
}

/** 土曜は青、日曜は赤。平日はnull */
fun weekdayColor(ms: Long) = when (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK)) {
    Calendar.SATURDAY -> SATURDAY_COLOR
    Calendar.SUNDAY -> SUNDAY_COLOR
    else -> null
}

fun formatDate(ms: Long, pattern: String = "M/d(E)"): String = SimpleDateFormat(pattern, Locale.JAPAN).format(Date(ms))

fun formatTime(ms: Long): String = SimpleDateFormat("H:mm", Locale.JAPAN).format(Date(ms))

fun formatPeriod(startAt: Long, endAt: Long) = "${formatDate(startAt)} ${formatTime(startAt)}～${formatTime(endAt)}"

/** 予約の文の日時。「12月21日(月) 8:00～8:15」 */
fun formatReservePeriod(startAt: Long, endAt: Long) =
    "${formatDate(startAt, "M月d日(E)")} ${formatTime(startAt)}～${formatTime(endAt)}"

/** 日付と時間帯の2行 */
fun formatPeriodLines(startAt: Long, endAt: Long): CharSequence =
    TextUtils.concat(formatDateColored(startAt, "M月d日(E)"), "\n${formatTime(startAt)}～${formatTime(endAt)}")

/** h:mm */
fun formatHourMinute(minutes: Long) = "%d:%02d".format(minutes / 60, minutes % 60)

const val MINUTE = 60_000L
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR

/** 正時に切り捨てる */
fun floorHour(ms: Long) = Calendar.getInstance().apply {
    timeInMillis = ms
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** その日の0時に切り捨てる */
fun dayStart(ms: Long) = Calendar.getInstance().apply {
    timeInMillis = floorHour(ms)
    set(Calendar.HOUR_OF_DAY, 0)
}.timeInMillis

/** nullの場合は消す。10時間未満は赤 */
fun TextView.showRemaining(bytes: Long?) {
    if (bytes == null) {
        text = ""
        return
    }
    text = "HDD残量 ${formatRecordable(bytes)}"
    // 明るい背景で読めるようMARK_REDより暗い赤
    setTextColor(if (recordableMinutes(bytes) < 10 * 60) 0xFFB00000.toInt() else TEXT_COLOR)
}

// 地上波録画TSの実測レート16.0～16.6Mbpsの上限で割る
private fun recordableMinutes(bytes: Long) = bytes * 8 / 16_600_000 / 60

/** 録画できる時間（h:mm） */
fun formatRecordable(bytes: Long) = formatHourMinute(recordableMinutes(bytes))
