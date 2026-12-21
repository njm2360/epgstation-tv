package com.njm2360.epgstationtv

import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** 番組表とテレビの視聴画面に共通の、予約の状態と操作。[onChange]は予約の一覧が変わった時に呼ぶ。[onLoad]は[load]の最後に[worker]のスレッドで呼ぶ */
class ReserveControl(
    private val activity: AppCompatActivity,
    private val worker: Worker,
    private val onChange: () -> Unit = {},
    private val onLoad: () -> Unit = {},
) {
    var reserves = emptyList<Reserve>()
        private set

    /** キーは番組ID。同じ番組の重複予約（isOverlap）は録画されないので含めない */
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

    /** [conflictsBefore]がある場合は、新たに重複になった予約を知らせる。[worker]で呼ぶ */
    fun load(conflictsBefore: Set<Int>? = null) {
        try {
            val list = Api.reserves()
            val newRules = Api.rules()
            worker.post {
                set(list, newRules)
                val conflict = list.firstOrNull { it.isConflict && conflictsBefore != null && it.id !in conflictsBefore }
                if (conflict != null) showConflict(conflict)
            }
            onLoad()
        } catch (e: Exception) {
            worker.logError("reserves", e)
        }
    }

    private fun update(errorText: String, action: () -> Unit) {
        val conflictsBefore = reserves.filter { it.isConflict }.map { it.id }.toSet()
        worker.update(errorText, action) { load(conflictsBefore) }
    }

    /** [week]はルールの曜日。0は1回だけの予約 */
    fun reserve(p: Program, channelId: Long, week: Int = 0) = update("予約できません") {
        try {
            if (week == 0) Api.addReserve(p.id) else addRepeatRule(channelId, p.name, p.startAt, p.endAt, week)
            worker.post { Toast.makeText(activity, "予約しました", Toast.LENGTH_LONG).show() }
        } catch (e: ReserveConflictException) {
            worker.post { showRejectedConflict(p) }
        }
    }

    private fun showRejectedConflict(p: Program) {
        activity.showMenu(
            "予約重複",
            listOf("はい" to { activity.startActivity(ReserveListActivity.conflictIntent(activity, p)) }, "いいえ" to {}),
            message = "チューナーが空いていないため予約できません。\n予約重複確認画面を表示しますか？",
        )
    }

    fun edit(r: Reserve) = activity.showReserveEdit(r, rules[r.ruleId]) { action ->
        update("予約を変更できません", action)
    }

    private fun showConflict(r: Reserve) {
        activity.showMenu(
            "予約重複",
            listOf("はい" to { activity.startActivity(ReserveListActivity.conflictIntent(activity, r)) }, "いいえ" to {}),
            message = "予約が重複しています。\n予約が実行されない場合があります。\n予約重複確認画面を表示しますか？",
        )
    }

    /** 番組内容を開く。[onWatch]は「今すぐ見る」で番組内容を閉じた後に呼ぶ */
    fun showDetail(p: Program, column: Column, onWatch: () -> Unit) {
        refreshDetail = activity.showProgramDetail(
            p,
            column,
            reserve = { byProgram[p.id] },
            onWatch = onWatch,
            onReserve = { week -> reserve(p, column.channelId, week) },
            onEdit = ::edit,
            onDismiss = { refreshDetail = null },
        )
    }
}
