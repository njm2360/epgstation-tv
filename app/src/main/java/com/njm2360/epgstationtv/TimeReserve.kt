package com.njm2360.epgstationtv

import android.content.Context
import android.text.TextUtils
import android.widget.Toast

private const val MINUTE = 60_000L
private const val QUARTER = 15 * MINUTE
private const val DAY = 24 * 60 * MINUTE

/** 修正する予約の内容。[rule]は手動の予約ではnull */
fun timeSlot(r: Reserve, rule: Rule?) = TimeSlot(r.channelId, r.startAt, r.endAt, rule?.week ?: 0)

/** 時間指定予約の画面を開く。[r]と[rule]は修正する予約で、新しい予約ではどちらもnull。[onApply]は登録する時に呼ぶ */
fun Context.showTimeReserve(initial: TimeSlot, r: Reserve?, rule: Rule?, worker: Worker, run: (() -> Unit) -> Unit, onApply: () -> Unit = {}) = worker.execute {
    try {
        val channels = Api.channels().filterValues { it.isTv }.toList().sortedBy { it.second.number }
        worker.post {
            showTimeSettings(initial, channels, if (r == null) "予約を登録する" else "修正を反映する") { slot, channelName ->
                onApply()
                // 時間指定予約を変えずに登録すると、EPGStationは同じ内容の予約として拒否する
                if (slot != initial || r?.programId != null || r == null) run { applyTimeSlot(slot, channelName, r, rule) }
            }
        }
    } catch (e: Exception) {
        worker.logError("channels", e)
        worker.post { Toast.makeText(this, "放送局を取得できません", Toast.LENGTH_LONG).show() }
    }
}

/** [apply]は内容と放送局名を受け取る */
private fun Context.showTimeSettings(initial: TimeSlot, channels: List<Pair<Long, Channel>>, button: String, apply: (TimeSlot, String) -> Unit) {
    var slot = initial
    var refresh = {}
    fun channel() = channels.firstOrNull { it.first == slot.channelId }?.second

    /** 長さを変えずに移す */
    fun setStart(startAt: Long) {
        slot = slot.copy(startAt = startAt, endAt = slot.endAt + startAt - slot.startAt)
    }

    /** 開始時刻より前の場合は、翌日の時刻にする */
    fun setEnd(endAt: Long) {
        slot = slot.copy(endAt = slot.startAt + Math.floorMod(endAt - slot.startAt, DAY))
    }

    fun moveDay(delta: Int) {
        val shift = delta * DAY
        if (slot.week == 0 && (delta > 0 || slot.endAt + shift > System.currentTimeMillis())) setStart(slot.startAt + shift)
    }

    fun moveChannel(delta: Int) {
        val index = channels.indexOfFirst { it.first == slot.channelId }
        if (channels.isNotEmpty()) slot = slot.copy(channelId = channels[Math.floorMod(index + delta, channels.size)].first)
    }

    fun sameDay() = if (Integer.bitCount(slot.week) == 1) slot.week else dayBit(slot.startAt)
    val rows = listOf(
        // 毎週予約の日は曜日で決まる
        SettingRow("録画日", { if (slot.week == 0) TextUtils.concat("◀　", formatDateColored(slot.startAt, "M月d日(E)"), "　▶") else "ー　ー" }, side = ::moveDay),
        SettingRow("毎週予約設定", { weekLabel(slot.week, sameDay()) }),
        SettingRow("放送種別／チャンネル", { "◀　地上D ${channel()?.let { "${it.number} ${it.name}" }.orEmpty()}　▶" }, side = ::moveChannel),
        SettingRow(
            "開始時刻", { "◀　${formatTime(slot.startAt)}　▶" },
            repeatSide = { setStart(stepQuarter(slot.startAt, it)) }, side = { setStart(slot.startAt + it * MINUTE) },
        ),
        SettingRow(
            "終了時刻", { "◀　${if (dayStart(slot.startAt) == dayStart(slot.endAt)) "" else "翌日 "}${formatTime(slot.endAt)}　▶" },
            repeatSide = { setEnd(stepQuarter(slot.endAt, it)) }, side = { setEnd(slot.endAt + it * MINUTE) },
        ),
    )
    fun error(): String? = when {
        slot.startAt == slot.endAt -> "開始時刻と終了時刻が同じです"
        slot.week == 0 && slot.endAt <= System.currentTimeMillis() -> "終了時刻が過ぎています"
        else -> null
    }
    refresh = showSettings("時間指定予約", button, rows, buttonLast = true, valueDp = 320) { index ->
        if (index == 1) showWeekSetting(slot.week, sameDay()) {
            slot = slot.copy(week = it)
            refresh()
        }
        if (index != rows.size) return@showSettings false
        val error = error()
        if (error == null) apply(slot, channel()?.name.orEmpty()) else Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        error == null
    }
}

/** [time]の次か前の、15分単位の時刻。日本時間は時間単位の時差なので、UTCのまま計算してよい */
private fun stepQuarter(time: Long, delta: Int) =
    if (delta > 0) (Math.floorDiv(time, QUARTER) + 1) * QUARTER else Math.floorDiv(time - 1, QUARTER) * QUARTER

/** 予約を登録するか、[r]と[rule]の予約を[slot]に変える。別スレッドで呼ぶ */
private fun applyTimeSlot(slot: TimeSlot, channelName: String, r: Reserve?, rule: Rule?) {
    val name = slotName(slot, channelName)
    try {
        when {
            slot.week != 0 && rule != null -> {
                val before = ruleReserveIds(rule.id)
                Api.setRuleSlot(rule.id, slot, name)
                settleRule(rule.id, before)
            }
            slot.week != 0 -> {
                settleRule(Api.addRule(slot, name), emptySet())
                r?.let { Api.deleteReserve(it.id) }
            }
            rule != null -> replaceRule(rule) { Api.addReserve(slot, name) }
            r != null -> replaceReserve(r) { Api.addReserve(slot, name) }
            else -> Api.addReserve(slot, name)
        }
    } catch (e: ReserveConflictException) {
        throw RefusedReserveException(name, slot.startAt, slot.endAt)
    }
}

/** 1回だけの予約[r]を、[add]で登録する予約に置き換える。EPGStationは予約の時刻と放送局を変えられない */
private fun replaceReserve(r: Reserve, add: () -> Unit) {
    try {
        add()
    } catch (e: ReserveConflictException) {
        // 変更前の予約がチューナーを使っている場合がある
        Api.deleteReserve(r.id)
        try {
            add()
        } catch (e: Exception) {
            // 画面を閉じて中断した場合も予約を戻せるように、割り込みを解除する
            Thread.interrupted()
            if (r.programId != null) Api.addReserve(r.programId) else Api.addReserve(timeSlot(r, null), r.name)
            throw e
        }
        return
    }
    Api.deleteReserve(r.id)
}

/** 予約一覧に出す名前。開始時刻に放送する番組の名前で、番組情報が無い場合は放送局と日時 */
private fun slotName(slot: TimeSlot, channelName: String): String {
    val startAt = if (slot.week == 0) slot.startAt else (0 until 7).map { slot.startAt + it * DAY }.first { dayBit(it) and slot.week != 0 }
    val program = Api.schedules(startAt, startAt + MINUTE, all = true).firstOrNull { it.channelId == slot.channelId }?.programAt(startAt)?.name
    return when {
        slot.week == 0 -> program ?: "$channelName ${formatReservePeriod(slot.startAt, slot.endAt)}"
        // 毎週予約の名前は、すべての回に合うよう回ごとの見出しを除く
        else -> program?.let { weeklyKeyword(it).ifEmpty { it } } ?: "$channelName ${formatTime(slot.startAt)}～${formatTime(slot.endAt)}"
    }
}
