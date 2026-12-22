package com.njm2360.epgstationtv.reserve

import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*

/** 番組表とテレビの視聴画面に共通の、予約の状態と操作。[onChange]は予約の一覧が変わった時に呼ぶ。[onLoad]は[load]の最後に[worker]のスレッドで呼ぶ */
class ReserveControl(
    private val activity: AppCompatActivity,
    private val worker: Worker,
    private val onChange: () -> Unit = {},
    private val onLoad: () -> Unit = {},
) {
    var reserves = emptyList<Reserve>()
        private set

    /** キーは番組ID。[Reserve.isOverlap]の予約は含めない */
    var byProgram = emptyMap<Long, Reserve>()
        private set
    private var rules = emptyMap<Int, Rule>()

    /** 開いている番組内容のボタンを予約状態と現在時刻に合わせる */
    var refreshDetail: (() -> Unit)? = null
        private set

    /** [ruleList]がnullの場合は前回のルールを使う */
    fun set(list: List<Reserve>, ruleList: List<Rule>? = null) {
        reserves = list
        byProgram = list.filter { it.programId != null && !it.isOverlap }.associateBy { it.programId!! }
        if (ruleList != null) rules = ruleList.associateBy { it.id }
        onChange()
        refreshDetail?.invoke()
    }

    /** 番組表の予約マークの色。緑はおまかせ予約 */
    fun markColor(r: Reserve): Int {
        val isAuto = ReserveType.of(r, rules[r.ruleId]) == ReserveType.AUTO
        return when {
            r.isSkip || isAuto && r.isConflict -> MARK_GREY
            isAuto -> MARK_GREEN
            else -> MARK_RED
        }
    }

    /** [before]は予約を変える前の一覧で、ある場合は新たに重複になった予約を知らせる。[worker]で呼ぶ */
    fun load(before: List<Reserve>? = null) {
        try {
            val list = Api.reserves()
            val newRules = Api.rules()
            worker.post {
                set(list, newRules)
                if (before != null) activity.showNewConflict(before, list)
            }
            onLoad()
        } catch (e: Exception) {
            worker.logError("reserves", e)
        }
    }

    private fun update(errorText: String, action: () -> Unit) {
        val before = reserves
        worker.updateReserves(activity, errorText, action) { load(before) }
    }

    /** [week]はルールの曜日。0は1回だけの予約 */
    fun reserve(p: Program, channelId: Long, week: Int = 0) = register {
        try {
            if (week == 0) Api.addReserve(p.id) else addRepeatRule(channelId, p.name, p.startAt, p.endAt, week)
        } catch (e: ReserveConflictException) {
            throw RefusedReserveException(p.name, p.startAt, p.endAt, p.id)
        }
    }

    fun register(action: () -> Unit) = update("予約できません") {
        action()
        worker.post { activity.toast("予約しました") }
    }

    fun edit(r: Reserve) = activity.showReserveEdit(r, rules[r.ruleId], worker) { action ->
        update("予約を変更できません", action)
    }

    /** 録画中の[r]を、確認してから止める */
    fun stop(r: Reserve) = activity.confirmStop(r) { action -> update("録画を停止できません", action) }

    /** 番組内容を開く。[onWatch]は「今すぐ見る」で番組内容を閉じた後に呼ぶ */
    fun showDetail(p: Program, column: Column, onWatch: () -> Unit) {
        refreshDetail = activity.showProgramDetail(
            p,
            column,
            reserve = { byProgram[p.id] },
            onWatch = onWatch,
            onReserve = { week -> reserve(p, column.channelId, week) },
            onTimeReserve = { done -> activity.showTimeReserve(TimeSlot(column.channelId, p.startAt, p.endAt, 0), null, null, worker, ::register, done) },
            onEdit = ::edit,
            onDismiss = { refreshDetail = null },
        )
    }
}
