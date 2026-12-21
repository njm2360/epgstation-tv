package com.njm2360.epgstationtv

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** 画面ごとの通信を1スレッドで順に実行する。画面を閉じたら止め、結果も反映しない */
class Worker(private val activity: AppCompatActivity, private val tag: String) {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    init {
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                executor.shutdownNow()
                handler.removeCallbacksAndMessages(null)
            }
        })
    }

    /** 画面を閉じた後は実行しない */
    fun execute(task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            // 閉じた時に実行中だった処理が次の処理を出した場合。捨てる
        }
    }

    /** メインスレッドで実行する。閉じた画面では実行しない */
    fun post(block: () -> Unit) {
        handler.post { if (!activity.isFinishing && !activity.isDestroyed) block() }
    }

    /** 利用者の操作か画面の表示の失敗 */
    fun logError(what: String, e: Exception) {
        // Log.eはUnknownHostExceptionのスタックトレースを出さないので、例外をメッセージにも入れる
        if (!isClosed) Log.e(tag, "$what failed: $e", e)
    }

    /** 補助的な取得の失敗、自動で再試行する処理の失敗、呼び出し元が続けてエラーを記録する失敗 */
    fun logWarning(what: String, e: Exception) {
        if (!isClosed) Log.w(tag, "$what failed: $e")
    }

    /** 画面を閉じると実行中の通信は例外で中断する。中断は失敗として記録しない */
    private val isClosed get() = executor.isShutdown

    /** [action]の後、同じスレッドで[reload]する。[action]が失敗した場合は[errorText]を表示 */
    fun update(errorText: String, action: () -> Unit, reload: () -> Unit) = execute {
        try {
            action()
        } catch (e: Exception) {
            logError("update", e)
            post { Toast.makeText(activity, errorText, Toast.LENGTH_LONG).show() }
        }
        reload()
    }
}
