package com.njm2360.epgstationtv.ui

import android.content.Context
import android.view.KeyEvent

private var fireTv: Boolean? = null

/** falseの場合は、リモコンにメニューキーが無いものとして扱う */
val Context.isFireTv: Boolean
    get() = fireTv ?: packageManager.hasSystemFeature("amazon.hardware.fire_tv").also { fireTv = it }

/** キーガイドに出す、サブメニューを開くキー */
val Context.submenuKey: Pair<Key, String>
    get() = (if (isFireTv) Key.MENU else Key.OK_HOLD) to "サブメニュー"

/**
 * Fire TV以外で、決定キーの長押しをメニューキーに変える。Fire TVではキーを変えない。
 * 押した時には長押しになるか分からないので、短押しは離した時に決定キーとして渡す
 */
class LongPressMenu(private val context: Context) {
    /** 決定キーを押してから、離すか長押しになるまでtrue。前の画面で押したキーのリピートと離した時のイベントを、この画面の操作にしない */
    private var pressed = false

    /** 画面のdispatchKeyEventの最初に、すべてのキーで呼ぶ。nullを返した場合、画面はキーを捨てる */
    fun translate(event: KeyEvent): KeyEvent? {
        if (context.isFireTv || (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER && event.keyCode != KeyEvent.KEYCODE_ENTER)) return event
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val wasPressed = pressed
        pressed = isDown && (event.repeatCount == 0 || (wasPressed && !event.isLongPress))
        return when {
            pressed || !wasPressed || event.isCanceled -> null
            event.isLongPress -> KeyEvent(event.downTime, event.eventTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, 0)
            else -> KeyEvent.changeAction(event, KeyEvent.ACTION_DOWN)
        }
    }
}
