package com.njm2360.epgstationtv.reserve

import android.content.Context
import android.content.Intent
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*

/** チューナーが空いていないため断られた予約。[programId]は予約重複確認で予約し直す番組で、0は予約し直さない */
class RefusedReserveException(val name: String, val startAt: Long, val endAt: Long, val programId: Long = 0) : Exception("reserve refused: $name")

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
