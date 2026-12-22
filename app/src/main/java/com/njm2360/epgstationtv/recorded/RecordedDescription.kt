package com.njm2360.epgstationtv.recorded

import android.content.Context
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*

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

fun formatLength(r: Recorded) = formatHourMinute((r.endAt - r.startAt) / MINUTE)
