package com.njm2360.epgstationtv.data

import java.util.Calendar
import kotlin.math.absoluteValue

class Recorded(
    val id: Int,
    val channelId: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
    val genre1: Int?,
    val ruleId: Int?,
    val isRecording: Boolean,
    val isProtected: Boolean,
    val thumbnailId: Int?,
    val videoFileId: Int?,
    val videoSize: Long,
) {
    val isDeletable get() = !isProtected && !isRecording
    val isFinalEpisode get() = "[終]" in name
}

class Program(
    val id: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
    val genre1: Int?,
    /** 「1080i」の形。無い場合は空 */
    val videoResolution: String,
    /** ARIBの音声のcomponent_type */
    val audioComponentType: Int?,
)

/** [number]は3桁のチャンネル番号。[isTv]はワンセグやデータ放送でないテレビサービス */
class Channel(val name: String, val number: String, val isTv: Boolean)

/** 番組表の1列。[networkId]は同じ局のサービスで共通。[programs]は開始時刻順。[isMain]は局を代表するサービス（ネットワーク内でserviceIdが最小のテレビサービス） */
data class Column(val channelId: Long, val networkId: Int, val name: String, val number: String, val isMain: Boolean, val programs: List<Program>) {
    fun programAt(time: Long) = programs.firstOrNull { time in it.startAt until it.endAt }
}

/** [isConflictRecording]は、[isConflict]の予約がチューナーの空いている間に録画されているか。[isOverlap]は、ルールの設定により録画済みの番組として録画しない予約か */
class Reserve(
    val id: Int,
    val programId: Long?,
    val ruleId: Int?,
    val isSkip: Boolean,
    val isConflict: Boolean,
    val isConflictRecording: Boolean,
    val isOverlap: Boolean,
    val channelId: Long,
    val startAt: Long,
    val endAt: Long,
    val name: String,
    val description: String,
    val extended: String,
) {
    /** 録画がチューナーを使っているか。EPGStationは開始時刻の15秒前からチューナーを使う */
    fun isRecordingAt(time: Long) = !isSkip && !isOverlap && (!isConflict || isConflictRecording) && time in startAt - RECORDING_LEAD_MS until endAt

    /** 録画が終わった予約はEPGStationが消す。番組が無くなるなどして録画されなかった予約は残る */
    fun isMissedAt(time: Long) = !isSkip && time > endAt + MISSED_AFTER_MS

    private companion object {
        /** 15秒に、サーバーとの時計のずれの分を足す */
        const val RECORDING_LEAD_MS = 20_000L

        /** EPGStationは10分ごとに番組情報を予約に反映するので、延長された番組は録画中でも終了時刻を過ぎる */
        const val MISSED_AFTER_MS = 15 * MINUTE
    }
}

/** 番組の開始時刻の条件。[start]時から[range]時間に始まる番組と一致する。[week]は番組の開始日時の曜日。時刻指定のルールでは録画の開始時刻と長さで、単位は秒 */
data class RuleTime(val week: Int, val start: Int, val range: Int)

// EPGStationのルールの曜日（timesのweek）。日〜土が0x01〜0x40
const val WEEK_MON_FRI = 0x3E
const val WEEK_MON_SAT = 0x7E
const val WEEK_EVERYDAY = 0x7F

/** 暦の曜日なので、月曜深夜1時の番組は火曜になる */
fun dayBit(ms: Long) = 1 shl (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY)

/** 毎週予約が追従する開始時刻の変更の幅 */
private const val FOLLOW_HOURS = 3

/** [hour]時台に始まる番組の毎週予約の時間帯。EPGStationの時間帯は曜日をまたがないので、0時をまたぐ分は隣の曜日の条件に分ける。Web画面は先頭の条件だけを読み書きするので、[week]の条件を先頭にする */
fun repeatTimes(week: Int, hour: Int): List<RuleTime> =
    (hour - FOLLOW_HOURS..hour + FOLLOW_HOURS).groupBy { Math.floorDiv(it, 24) }.entries.sortedBy { it.key.absoluteValue }
        .map { (day, hours) -> RuleTime(shiftWeek(week, day), Math.floorMod(hours.first(), 24), hours.size) }

/** [week]の各曜日を[days]日後にずらす */
private fun shiftWeek(week: Int, days: Int): Int {
    val shift = Math.floorMod(days, 7)
    return (week shl shift or (week shr 7 - shift)) and WEEK_EVERYDAY
}

/** [repeatTimes]の逆。[repeatTimes]の形でない場合はnull。Web画面で保存すると先頭の条件だけになるので、先頭だけの形も受け付ける */
private fun repeatHour(times: List<RuleTime>): Int? {
    val first = times.firstOrNull() ?: return null
    val isCutAtMidnight = first.start == 0 && first.range <= FOLLOW_HOURS * 2
    val hour = if (isCutAtMidnight) first.range - 1 - FOLLOW_HOURS else first.start + FOLLOW_HOURS
    if (hour !in 0..23 || first.week == 0) return null
    val expected = repeatTimes(first.week, hour)
    return hour.takeIf { times == expected || times == expected.take(1) }
}

/** 放送局が1つでないルールは[channelId]がnull。時間帯が無いルールは[times]が空。[hasOtherConditions]は、アプリが作る毎週予約に無い検索条件があるか */
class Rule(
    val id: Int,
    val channelId: Long?,
    val times: List<RuleTime>,
    val keyword: String,
    val enable: Boolean,
    isTimeSpecification: Boolean,
    hasOtherConditions: Boolean,
) {
    val week get() = times.firstOrNull()?.week ?: 0

    /** 番組予約から毎週予約として登録した番組の開始時刻の時。アプリが作る毎週予約と形が違うルールはnull */
    val repeatHour = if (isTimeSpecification || channelId == null || keyword.isEmpty() || hasOtherConditions) null else repeatHour(times)

    /** 繰り返しの時間指定予約 */
    val isTimeSlot = isTimeSpecification && channelId != null && times.size == 1 && week != 0
}

/** 時間指定予約の内容。[week]の0は1回だけの予約。毎週予約では[startAt]の日付を使わない */
data class TimeSlot(val channelId: Long, val startAt: Long, val endAt: Long, val week: Int)
