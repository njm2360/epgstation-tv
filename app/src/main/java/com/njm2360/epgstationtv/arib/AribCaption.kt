/*
 * Copyright (C) 2021 magicxqq <xqq@xqq.im>. All rights reserved.
 *
 * This file is part of libaribcaption.
 *
 * Permission to use, copy, modify, and distribute this software for any
 * purpose with or without fee is hereby granted, provided that the above
 * copyright notice and this permission notice appear in all copies.
 *
 * THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
 * WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
 * ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
 * WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
 * ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
 * OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
 */

package com.njm2360.epgstationtv.arib

// ARIB STD-B24字幕の1字幕文。libaribcaptionのcaption.hppのCaptionを写した形。
// 座標は字幕プレーン（planeWidth × planeHeight、通常960×540）のdot単位で、原点は左上。
class AribCaption(
    val timeUs: Long,
    // TIME制御の待ち時間の合計。TIMEが無い字幕文は次の字幕文まで表示する（DURATION_INDEFINITE）
    val durationUs: Long,
    // CS（画面消去）を含む。表示中の字幕を消してからこの字幕文を表示する
    val clearScreen: Boolean,
    val planeWidth: Int,
    val planeHeight: Int,
    // 字幕文の文字列。行はAPRごとに"\n"で区切る。ルビは含まない。未知のDRCSは〓（U+3013）になる
    val text: String,
    val regions: List<AribCaptionRegion>,
    // 字幕文で使ったDRCS。キーはAribCaptionChar.drcsCode
    val drcs: Map<Int, AribDrcs>,
) {
    companion object {
        const val DURATION_INDEFINITE = Long.MAX_VALUE
    }
}

// 同じ行に続けて並ぶ文字の帯。x, yは左上、widthは文字のsection幅の合計、heightはsection高さ
class AribCaptionRegion(val x: Int, val y: Int, val height: Int, val isRuby: Boolean) {
    var width = 0
        internal set
    val chars = mutableListOf<AribCaptionChar>()
}

// 1文字。x, yはsection（文字に字間・行間を足した枠）の左上で、sectionの大きさはsectionWidth × sectionHeight。
// 文字の描画枠はsectionの左上から(charHorizontalSpacing * charHorizontalScale / 2, charVerticalSpacing * charVerticalScale / 2)ずらした
// charWidth * charHorizontalScale × charHeight * charVerticalScaleの矩形。背景色はsection全体を塗る。
class AribCaptionChar(
    val type: Type,
    // TEXTとDRCS_REPLACEDのUnicode符号位置。DRCSでは0
    val codepoint: Int,
    // 追加記号の私用領域の符号位置。codepointの字形がフォントに無い場合に使う。無い場合は0
    val puaCodepoint: Int,
    // DRCSとDRCS_REPLACEDの場合のAribCaption.drcsのキー
    val drcsCode: Int,
    val x: Int,
    val y: Int,
    val charWidth: Int,
    val charHeight: Int,
    val charHorizontalSpacing: Int,
    val charVerticalSpacing: Int,
    val charHorizontalScale: Float,
    val charVerticalScale: Float,
    // 色はARGB
    val textColor: Int,
    val backColor: Int,
    // styleにSTYLE_STROKEがある場合の縁取りの色
    val strokeColor: Int,
    val style: Int,
    // HLCの囲み。ENCLOSURE_* の組み合わせで、線の色はtextColor
    val enclosure: Int,
    // FLCで点滅を指定された文字
    val flashing: Boolean,
) {
    enum class Type { TEXT, DRCS, DRCS_REPLACED }

    val sectionWidth get() = kotlin.math.floor((charWidth + charHorizontalSpacing) * charHorizontalScale).toInt()
    val sectionHeight get() = kotlin.math.floor((charHeight + charVerticalSpacing) * charVerticalScale).toInt()

    companion object {
        const val STYLE_BOLD = 1
        const val STYLE_ITALIC = 2
        const val STYLE_UNDERLINE = 4
        const val STYLE_STROKE = 8

        const val ENCLOSURE_BOTTOM = 1
        const val ENCLOSURE_RIGHT = 2
        const val ENCLOSURE_TOP = 4
        const val ENCLOSURE_LEFT = 8
    }
}

// 外字（DRCS）の字形。pixelsは行優先・MSB先頭で1画素depthBitsビットを詰めたもの。
// 画素値v（0〜depth - 1）は文字色を不透明度v / (depth - 1)で重ねることを表す。
class AribDrcs(val width: Int, val height: Int, val depth: Int, val depthBits: Int, val pixels: ByteArray) {
    // 既知の字形を置き換えるUnicode文字。無い場合は0
    internal var alternativeCodepoint = 0
}
