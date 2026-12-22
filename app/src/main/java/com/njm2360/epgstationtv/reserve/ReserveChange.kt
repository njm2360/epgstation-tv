package com.njm2360.epgstationtv.reserve

import com.njm2360.epgstationtv.data.*
import java.util.Calendar

/** [week]の0は1回だけの予約。別スレッドで呼ぶ */
fun changeReserve(r: Reserve?, rule: Rule?, week: Int) {
    when {
        rule == null -> addRepeatRule(r!!.channelId, r.name, r.startAt, r.endAt, week)
        week == 0 -> try {
            replaceRule(rule) { r?.programId?.let { Api.addReserve(it) } }
        } catch (e: ReserveConflictException) {
            throw RefusedReserveException(r!!.name, r.startAt, r.endAt)
        }
        else -> {
            val before = ruleReserveIds(rule.id)
            Api.setRuleTimes(rule.id, repeatTimes(week, rule.repeatHour!!))
            settleRule(rule.id, before)
        }
    }
}

/** ルールを無効にして1回だけの予約を[add]する。EPGStationは有効なルールの予約がある番組へのPOST /reservesを拒否するので、ルールを先に無効にする */
fun replaceRule(rule: Rule, add: () -> Unit) {
    Api.disableRule(rule.id)
    try {
        add()
    } catch (e: Exception) {
        // 無効にして空いたチューナーをほかのルールの重複していた予約が使うと、[add]は断られる。画面を閉じて中断した場合もルールを戻せるように、割り込みを解除する
        Thread.interrupted()
        Api.enableRule(rule.id)
        settleRule(rule.id, emptySet())
        throw e
    }
}

/** 予約修正の「予約を取り消す」 */
fun cancelReserve(r: Reserve, type: ReserveType) = if (type.isRepeat) Api.disableRule(r.ruleId!!) else Api.deleteReserve(r.id)

/** 放送局・曜日・時間帯・番組名のキーワードで作る。[name]は[weeklyKeyword]が空にならない番組名。別スレッドで呼ぶ */
fun addRepeatRule(channelId: Long, name: String, startAt: Long, endAt: Long, week: Int) {
    val startHour = Calendar.getInstance().apply { timeInMillis = startAt }.get(Calendar.HOUR_OF_DAY)
    // 時間帯が広いので、番組名が同じ数分の番組宣伝を長さで除く
    val minSeconds = minOf((endAt - startAt) / 2, MAX_MIN_DURATION_MS) / 1000
    settleRule(Api.addRule(channelId, weeklyKeyword(name), repeatTimes(week, startHour), minSeconds), emptySet())
}

fun ruleReserveIds(ruleId: Int) = Api.reserves().filter { it.ruleId == ruleId }.map { it.id }.toSet()

/**
 * ルールの予約が揃うまで待ち、同じ番組の1回だけの予約を消す。[before]はルールを変える前の予約のID。別スレッドで呼ぶ。
 * EPGStationはルールを変える要求の応答後にルールの予約を作り直す。1回だけの予約とルールの予約が同じ番組にあると二重に録画する
 */
fun settleRule(ruleId: Int, before: Set<Int>) {
    for (i in 1..RULE_WAIT_TRIES) {
        val reserves = Api.reserves()
        val added = reserves.filter { it.ruleId == ruleId }
        if (added.map { it.id }.toSet() != before) {
            val programIds = added.filter { !it.isConflict && !it.isSkip }.map { it.programId }.toSet()
            reserves.filter { it.ruleId == null && it.programId != null && it.programId in programIds }.forEach { Api.deleteReserve(it.id) }
            break
        }
        Thread.sleep(RULE_WAIT_MS)
    }
}

/** 長時間の特番から登録しても通常の回を除かない長さ */
private const val MAX_MIN_DURATION_MS = 10 * 60 * 1000L

// 実測ではPOST /rulesの応答から0.3秒以内に予約ができた。予約が変わらないルールは3秒で打ち切る
private const val RULE_WAIT_TRIES = 10
private const val RULE_WAIT_MS = 300L

private val BRACKETED = Regex("\\[[^\\]]*\\]")
private val LEADING_MARKS = Regex("^(<[^>]*>|【[^】]*】|\\([^)]*\\)|[#\\s　「『(▼▽])+")

/** 記号の後には回ごとに変わる見出しが続く。「★」「!」などは番組名の一部の場合もあるので、4文字以上の語の後だけで区切る */
private val KEYWORD_END = Regex("(?:[\\s　#(「」『』【\\[▼▽]|(?<=[^\\s　#(「」『』【\\[▼▽!?！？★☆◆…]{4})[!?！？★☆◆…])+")

/** 同じ時間帯の別番組にも付くので、次の語も条件に入れる語。英字は大文字 */
private val COMMON_WORDS = setOf("アニメ", "TVアニメ", "テレビアニメ", "映画", "ドラマ", "特撮", "ニュース", "NEWS", "THE")

/** []と、先頭の<>・【】・()・記号を除き、最初の区切り文字の手前まで。例「[終]<水ドラ★イレブン>小麦とバターと復讐と #12[字]」→「小麦とバターと復讐と」、「ヒルナンデス!冬の横浜中華街で…」→「ヒルナンデス」。空白で区切った語は、EPGStationがすべて含む番組を探す。作れない場合は空 */
fun weeklyKeyword(name: String): String {
    val words = name.replace(BRACKETED, " ").replace(LEADING_MARKS, "").split(KEYWORD_END).filter { it.isNotEmpty() }
    return words.take(if (words.firstOrNull()?.uppercase() in COMMON_WORDS) 2 else 1).joinToString(" ")
}
