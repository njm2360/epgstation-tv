package com.njm2360.epgstationtv

import android.content.Context
import android.text.TextUtils
import java.util.Calendar

// EPGStationのルールの曜日（timesのweek）。日〜土が0x01〜0x40
const val WEEK_MON_FRI = 0x3E
const val WEEK_MON_SAT = 0x7E
const val WEEK_EVERYDAY = 0x7F

/** [mark]は予約一覧の繰り返しマーク、[phrase]は予約修正の文言 */
enum class ReserveType(val mark: String, val phrase: String) {
    SINGLE("", "1回のみの予約"),
    EVERYDAY("毎日", "毎日予約"),
    MON_FRI("月～金", "月～金の予約"),
    MON_SAT("月～土", "月～土の予約"),
    WEEKLY("毎週", "毎週予約"),
    DAYS("曜日\n指定", "曜日指定の予約"),
    AUTO("", "おまかせ予約");

    /** 毎週予約（毎日・月～金・月～土・曜日指定を含む） */
    val isRepeat get() = this != SINGLE && this != AUTO

    /** 設定変更で毎週予約設定を変えられる。[rule]は予約のルール */
    fun canChange(rule: Rule?) = this == SINGLE || isRepeat && rule != null

    companion object {
        fun of(rule: Rule) = when {
            rule.channelId == null || rule.startHour == null || rule.rangeHours == null || rule.week == 0 -> AUTO
            rule.week == WEEK_EVERYDAY -> EVERYDAY
            rule.week == WEEK_MON_FRI -> MON_FRI
            rule.week == WEEK_MON_SAT -> MON_SAT
            Integer.bitCount(rule.week) == 1 -> WEEKLY
            else -> DAYS
        }

        /** [rule]は予約と取得の間に削除されているとnull */
        fun of(r: Reserve, rule: Rule?) = if (r.ruleId == null) SINGLE else rule?.let { of(it) } ?: WEEKLY
    }
}

/** [run]は選んだ操作を実行して画面を読み直す */
fun Context.showReserveEdit(r: Reserve, rule: Rule?, run: (() -> Unit) -> Unit) {
    val type = ReserveType.of(r, rule)
    val items = mutableListOf<Pair<String, () -> Unit>>("予約を取り消す" to { confirmCancel(r.name) { run { cancelReserve(r, type) } } })
    if (type.canChange(rule)) items += "詳細設定する" to { showReserveChange(r, rule, run) }
    showMenu("予約修正", items, message = reserveSummary(r, type), horizontal = false)
}

/** 予約の取り消しはどの画面でも確認してから[cancel]する */
fun Context.confirmCancel(name: String, cancel: () -> Unit) =
    showMenu("予約取り消し", listOf("はい" to cancel, "いいえ" to {}), message = TextUtils.concat("予約を取り消しますか？\n", programName(name)))

/** 予約修正の見出しの文 */
fun reserveSummary(r: Reserve, type: ReserveType): CharSequence =
    TextUtils.concat("${formatReservePeriod(r.startAt, r.endAt)}の${type.phrase}です。\n", programName(r.name))

/** [r]は予約が0件の毎週予約ではnull、[rule]は手動の予約ではnull。無効化・取り消しの後の操作が失敗すると予約が残らない */
fun Context.showReserveChange(r: Reserve?, rule: Rule?, run: (() -> Unit) -> Unit) {
    val before = rule?.week ?: 0
    // 予約が0件の毎週予約は番組が無いので、ルールの最初の曜日を「毎週同じ曜日」にする
    val sameDay = r?.let { dayBit(it.startAt) } ?: WEEK_ROWS.first { before and it.second != 0 }.second
    showReserveSettings("設定変更", "修正を反映する", before, sameDay) { week ->
        if (week != before) run {
            when {
                rule == null -> {
                    Api.deleteReserve(r!!.id)
                    addRepeatRule(r.channelId, r.name, r.startAt, r.endAt, week)
                }
                week == 0 -> {
                    // EPGStationは有効なルールの予約がある番組へのPOST /reservesを拒否する。先にルールを無効にする
                    Api.disableRule(rule.id)
                    r?.programId?.let { Api.addReserve(it) }
                }
                else -> Api.setRuleWeek(rule.id, week)
            }
        }
    }
}

/** [week]の0は1回だけの予約。[sameDay]は「毎週同じ曜日」のビット。[apply]は先頭のボタンで曜日を受け取る */
fun Context.showReserveSettings(title: String, button: String, week: Int, sameDay: Int, apply: (Int) -> Unit) {
    var current = week
    var refresh = {}
    refresh = showSettings(title, button, listOf(SettingRow("毎週予約設定", { weekLabel(current, sameDay) }))) { index ->
        if (index == 0) apply(current) else showWeekSetting(current, sameDay) {
            current = it
            refresh()
        }
        index == 0
    }
}

/** 決定で[done]に曜日を渡す */
private fun Context.showWeekSetting(week: Int, sameDay: Int, done: (Int) -> Unit) {
    var current = week
    val cycle = listOf(0, sameDay, WEEK_MON_FRI, WEEK_MON_SAT, WEEK_EVERYDAY)
    val first = SettingRow("毎週予約", { "◀　${weekLabel(current, sameDay)}　▶" }) { delta ->
        // 曜日指定からは「しない」の位置から切り替える
        current = cycle[Math.floorMod(cycle.indexOf(current).coerceAtLeast(0) + delta, cycle.size)]
    }
    val days = WEEK_ROWS.map { (name, bit) ->
        SettingRow(name, { if (current and bit != 0) "する" else "しない" }, listOf("する", "しない")) { delta ->
            current = if (delta < 0) current or bit else current and bit.inv()
        }
    }
    showSettings("毎週予約設定", null, listOf(first) + days) {
        done(current)
        true
    }
}

/** 月〜日の名前と曜日ビット */
private val WEEK_ROWS = "月火水木金土日".mapIndexed { i, c -> c.toString() to (1 shl (i + 1) % 7) }

/** [sameDay]と一致する1日だけの曜日は「毎週(月)」の形 */
private fun weekLabel(week: Int, sameDay: Int) = when (week) {
    0 -> "しない"
    sameDay -> "毎週(${WEEK_ROWS.first { it.second == sameDay }.first})"
    WEEK_MON_FRI -> "毎週(月)～(金)"
    WEEK_MON_SAT -> "毎週(月)～(土)"
    WEEK_EVERYDAY -> "毎日"
    else -> "曜日指定"
}

/** 予約修正の「予約を取り消す」 */
fun cancelReserve(r: Reserve, type: ReserveType) = if (type.isRepeat) Api.disableRule(r.ruleId!!) else Api.deleteReserve(r.id)

/** 暦の曜日なので、月曜深夜1時の番組は火曜になる */
fun dayBit(ms: Long) = 1 shl (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY)

/** 放送局・曜日・時間帯（開始の正時から終了を含む正時まで）・番組名のキーワードで作る。別スレッドで呼ぶ */
fun addRepeatRule(channelId: Long, name: String, startAt: Long, endAt: Long, week: Int) {
    val startHour = Calendar.getInstance().apply { timeInMillis = startAt }.get(Calendar.HOUR_OF_DAY)
    // EPGStationのrangeは1～23
    val rangeHours = ((endAt - floorHour(startAt) + EpgGridView.HOUR - 1) / EpgGridView.HOUR).toInt().coerceIn(1, 23)
    val keyword = weeklyKeyword(name)
    val ruleId = Api.addRule(channelId, keyword, week, startHour, rangeHours)
    // EPGStationはPOST /rulesの応答後にルールの予約を作る。重複を知らせるため予約ができるまで待つ
    for (i in 1..RULE_WAIT_TRIES) {
        if (Api.reserves().any { it.ruleId == ruleId }) break
        Thread.sleep(RULE_WAIT_MS)
    }
}

// 実測ではPOST /rulesの応答から0.3秒以内に予約ができた。予約が0件のルールは3秒で打ち切る
private const val RULE_WAIT_TRIES = 10
private const val RULE_WAIT_MS = 300L

private val LEADING_MARKS = Regex("^(\\[[^\\]]*\\]|<[^>]*>|【[^】]*】|[#\\s　])+")
private val KEYWORD_END = Regex("[\\s　#(「【\\[▼▽]")

/** 先頭の[]・<>・【】・#を除き、最初の区切り文字の手前まで。例「[終]<水ドラ★イレブン>小麦とバターと復讐と #12[字]」→「小麦とバターと復讐と」。キーワードが無い・短いと同じ時間帯の別番組も録画する */
fun weeklyKeyword(name: String): String {
    val rest = name.replace(LEADING_MARKS, "")
    return rest.substring(0, KEYWORD_END.find(rest)?.range?.first ?: rest.length)
}
