package com.njm2360.epgstationtv.reserve

import com.njm2360.epgstationtv.data.*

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

    companion object {
        fun of(rule: Rule) = when {
            rule.repeatHour == null && !rule.isTimeSlot -> AUTO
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
