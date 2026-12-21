package com.njm2360.epgstationtv

import android.content.Context
import android.content.Intent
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

    private fun register(action: () -> Unit) = update("予約できません") {
        action()
        worker.post { Toast.makeText(activity, "予約しました", Toast.LENGTH_LONG).show() }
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

/** [Worker.update]と同じ。断られた予約は予約重複確認へ案内する */
fun Worker.updateReserves(context: Context, errorText: String, action: () -> Unit, reload: () -> Unit) = update(errorText, {
    try {
        action()
    } catch (e: RefusedReserveException) {
        post { context.showConflict("チューナーが空いていないため$errorText。", ReserveListActivity.conflictIntent(context, e)) }
    }
}, reload)

/** 予約の変更で新たに重複になった予約を知らせる */
fun Context.showNewConflict(before: List<Reserve>, after: List<Reserve>) {
    val known = before.filter { it.isConflict }.map { it.id }.toSet()
    val r = after.firstOrNull { it.isConflict && it.id !in known } ?: return
    showConflict("予約が重複しています。\n予約が実行されない場合があります。", ReserveListActivity.conflictIntent(this, r))
}

private fun Context.showConflict(message: String, conflictScreen: Intent) = showMenu(
    "予約重複確認", listOf("はい" to { startActivity(conflictScreen) }, "いいえ" to {}),
    message = "$message\n予約重複確認画面を表示しますか？",
)
