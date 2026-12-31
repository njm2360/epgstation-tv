package com.njm2360.epgstationtv.data

import android.content.Context

/** 視聴の状態と設定、一度だけ出すお知らせの記録。EPGStationに保存するAPIが無いので本体に持つ */
class ViewingStore(context: Context) {
    private val prefs = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)

    fun position(recordedId: Int) = prefs.getLong("position_$recordedId", 0)

    fun savePosition(recordedId: Int, positionMs: Long) = prefs.edit().putLong("position_$recordedId", positionMs).apply()

    fun clearPosition(recordedId: Int) = prefs.edit().remove("position_$recordedId").apply()

    fun isWatched(recordedId: Int) = prefs.getBoolean("watched_$recordedId", false)

    fun setWatched(recordedId: Int) = prefs.edit().putBoolean("watched_$recordedId", true).apply()

    fun groupCursor(ruleId: Int) = prefs.getInt("group_$ruleId", -1)

    fun saveGroupCursor(ruleId: Int, recordedId: Int) = prefs.edit().putInt("group_$ruleId", recordedId).apply()

    fun lastPlayed() = prefs.getInt("last_played", -1)

    fun saveLastPlayed(recordedId: Int) = prefs.edit().putInt("last_played", recordedId).apply()

    /** 終了を知らせた最終回の録画 */
    fun seriesEndNotified(ruleId: Int) = prefs.getInt("series_end_$ruleId", -1)

    fun saveSeriesEndNotified(ruleId: Int, recordedId: Int) = prefs.edit().putInt("series_end_$ruleId", recordedId).apply()

    fun lastChannel() = prefs.getLong("last_channel", 0)

    fun saveLastChannel(channelId: Long) = prefs.edit().putLong("last_channel", channelId).apply()

    /** [broadcast]で最後に見ていた放送局ID。無い場合は0 */
    fun lastChannel(broadcast: Broadcast) = prefs.getLong("last_channel_${broadcast.name}", 0)

    fun saveLastChannel(broadcast: Broadcast, channelId: Long) = prefs.edit().putLong("last_channel_${broadcast.name}", channelId).apply()

    /** ホームのカーソル。最初は録画一覧 */
    fun homeCursor() = prefs.getInt("home_cursor", 2)

    fun saveHomeCursor(index: Int) = prefs.edit().putInt("home_cursor", index).apply()

    fun captionsOn() = prefs.getBoolean("captions", false)

    fun saveCaptionsOn(on: Boolean) = prefs.edit().putBoolean("captions", on).apply()

    fun zipCode() = prefs.getString("zip_code", null).orEmpty()

    fun saveZipCode(zipCode: String) = prefs.edit().putString("zip_code", zipCode).apply()

    fun clockOn() = prefs.getBoolean("clock", false)

    fun saveClockOn(on: Boolean) = prefs.edit().putBoolean("clock", on).apply()

    fun recordedSort() = prefs.getString("recorded_sort", null)

    fun saveRecordedSort(name: String) = prefs.edit().putString("recorded_sort", name).apply()
}
