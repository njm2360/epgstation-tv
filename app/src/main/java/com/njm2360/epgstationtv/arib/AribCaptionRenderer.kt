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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 字幕文を1枚のビットマップに描き、映像の枠に重ねるCueにする
 *
 * 描き方はlibaribcaptionのregion_renderer.cpp・text_renderer_freetype.cpp・drcs_renderer.cppに合わせる。太字・斜体・点滅はlibaribcaptionと同じく描き分けない
 * 地デジの映像は16:9で表示するので、Fire TVの画面と同じ1920×1080の枠に描く。SubtitleViewは映像の枠に合わせてCueを拡大縮小する
 */
@OptIn(UnstableApi::class)
class AribCaptionRenderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TYPEFACE
        textLocale = Locale.JAPAN
    }
    // FreeTypeの縁取り（外側だけに太らせる）の代わりに、2倍の太さの線を描いてから中を塗る
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TYPEFACE
        textLocale = Locale.JAPAN
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    // 背景と囲みは下の画素を置き換える（libaribcaptionのClearRect）
    private val replace = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    // DRCSは最近傍で拡大する
    private val drcsPaint = Paint()
    private val baselines = HashMap<Int, Int>()
    private val bounds = Rect()

    fun render(caption: AribCaption): Cue? {
        // libaribcaptionのAdjustCaptionArea。字幕プレーンの縦横比を保って枠の中央に置く
        val magnification = min(FRAME_WIDTH.toFloat() / caption.planeWidth, FRAME_HEIGHT.toFloat() / caption.planeHeight)
        val areaWidth = floor(caption.planeWidth * magnification).toInt()
        val areaHeight = floor(caption.planeHeight * magnification).toInt()
        val area = Area(
            (FRAME_WIDTH - areaWidth) / 2, (FRAME_HEIGHT - areaHeight) / 2,
            areaWidth.toFloat() / caption.planeWidth, areaHeight.toFloat() / caption.planeHeight,
        )
        val regions = caption.regions.filter { area.width(it.width, it.x) >= 3 && area.height(it.height, it.y) >= 3 }
        if (regions.isEmpty()) return null
        val left = regions.minOf { area.x(it.x) }
        val top = regions.minOf { area.y(it.y) }
        val right = regions.maxOf { area.x(it.x + it.width) }
        val bottom = regions.maxOf { area.y(it.y + it.height) }
        val bitmap = Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(-left.toFloat(), -top.toFloat())
        for (region in regions) {
            canvas.save()
            canvas.clipRect(area.x(region.x), area.y(region.y), area.x(region.x + region.width), area.y(region.y + region.height))
            for (ch in region.chars) drawChar(canvas, area, region, ch, caption.drcs)
            canvas.restore()
        }
        return Cue.Builder()
            .setBitmap(bitmap)
            .setPosition((area.left + left).toFloat() / FRAME_WIDTH)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine((area.top + top).toFloat() / FRAME_HEIGHT, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(bitmap.width.toFloat() / FRAME_WIDTH)
            .setBitmapHeight(bitmap.height.toFloat() / FRAME_HEIGHT)
            .build()
    }

    /** 字幕プレーンの座標を枠の画素に変える。libaribcaptionのScaleX・ScaleWidthと同じく切り捨てる */
    private class Area(val left: Int, val top: Int, val xMagnification: Float, val yMagnification: Float) {
        fun x(v: Float) = floor(v * xMagnification).toInt()
        fun y(v: Float) = floor(v * yMagnification).toInt()
        fun x(v: Int) = x(v.toFloat())
        fun y(v: Int) = y(v.toFloat())
        fun width(w: Int, x: Int) = x(x + w) - x(x)
        fun height(h: Int, y: Int) = y(y + h) - y(y)
    }

    private fun drawChar(canvas: Canvas, area: Area, region: AribCaptionRegion, ch: AribCaptionChar, drcs: Map<Int, AribDrcs>) {
        val sectionX = area.x(ch.x)
        val sectionY = area.y(ch.y)
        val section = Rect(sectionX, sectionY, sectionX + area.width(ch.sectionWidth, ch.x), sectionY + area.height(ch.sectionHeight, ch.y))
        if (section.width() < 3 || section.height() < 3) return
        replace.color = ch.backColor
        canvas.drawRect(section, replace)
        if (ch.enclosure != 0) drawEnclosure(canvas, area, section, ch)

        val charX = area.x(region.x) + area.x((ch.x - region.x) + ch.charHorizontalSpacing * ch.charHorizontalScale / 2)
        val charY = area.y(region.y) + area.y((ch.y - region.y) + ch.charVerticalSpacing * ch.charVerticalScale / 2)
        val charWidth = area.x(ch.charWidth * ch.charHorizontalScale)
        val charHeight = area.y(ch.charHeight * ch.charVerticalScale)
        if (charWidth < 2 || charHeight < 2) return
        val aspectRatio = ch.charWidth * ch.charHorizontalScale / (ch.charHeight * ch.charVerticalScale)
        val strokeWidth = if (ch.style and AribCaptionChar.STYLE_STROKE != 0) STROKE_DOTS * area.xMagnification else 0f

        when (ch.type) {
            AribCaptionChar.Type.TEXT -> {
                // 追加記号はUnicodeの字形が無い場合に私用領域の字形を使う
                val codepoint = if (ch.puaCodepoint != 0 && !hasGlyph(ch.codepoint) && hasGlyph(ch.puaCodepoint)) ch.puaCodepoint else ch.codepoint
                drawText(canvas, codepoint, charX, charY, charWidth, charHeight, aspectRatio, ch, strokeWidth, section)
            }
            // 置き換え先の文字はカラー絵文字（📱など）のことがあり、文字色で描けない。放送の字形をそのまま描く
            AribCaptionChar.Type.DRCS, AribCaptionChar.Type.DRCS_REPLACED ->
                drcs[ch.drcsCode]?.let { drawDrcs(canvas, it, ch, strokeWidth.toInt(), Rect(charX, charY, charX + charWidth, charY + charHeight)) }
        }
    }

    private fun drawEnclosure(canvas: Canvas, area: Area, s: Rect, ch: AribCaptionChar) {
        replace.color = ch.textColor
        val w = max(area.x(1), 1)
        val h = max(area.y(1), 1)
        if (ch.enclosure and AribCaptionChar.ENCLOSURE_TOP != 0) canvas.drawRect(Rect(s.left, s.top, s.right, s.top + h), replace)
        if (ch.enclosure and AribCaptionChar.ENCLOSURE_BOTTOM != 0) canvas.drawRect(Rect(s.left, s.bottom - h, s.right, s.bottom), replace)
        if (ch.enclosure and AribCaptionChar.ENCLOSURE_LEFT != 0) canvas.drawRect(Rect(s.left, s.top, s.left + w, s.bottom), replace)
        if (ch.enclosure and AribCaptionChar.ENCLOSURE_RIGHT != 0) canvas.drawRect(Rect(s.right - w, s.top, s.right, s.bottom), replace)
    }

    /** システムフォントと、Androidの代替フォントのどれかに字形があるか */
    private fun hasGlyph(codepoint: Int) = fill.hasGlyph(String(Character.toChars(codepoint)))

    private fun drawText(
        canvas: Canvas, codepoint: Int, x: Int, y: Int, width: Int, height: Int, aspectRatio: Float,
        ch: AribCaptionChar, strokeWidth: Float, section: Rect,
    ) {
        if (isSpace(codepoint)) return
        // MSZ（縦横比1:2）で半角の文字は、字形が半角なので横に縮めない
        val glyphWidth = if (abs(aspectRatio - 0.5f) <= 0.05f && isHalfwidth(codepoint)) height else width
        val text = String(Character.toChars(codepoint))
        fill.textSize = height.toFloat()
        fill.textScaleX = glyphWidth.toFloat() / height
        val baseline = y + baselines.getOrPut(height) { baseline(height) }
        if (strokeWidth > 0) {
            stroke.textSize = fill.textSize
            stroke.textScaleX = fill.textScaleX
            stroke.strokeWidth = strokeWidth * 2
            stroke.color = ch.strokeColor
            canvas.drawText(text, x.toFloat(), baseline.toFloat(), stroke)
        }
        fill.color = ch.textColor
        canvas.drawText(text, x.toFloat(), baseline.toFloat(), fill)
        if (ch.style and AribCaptionChar.STYLE_UNDERLINE != 0) {
            // API 28のPaintは下線の位置と太さを返さない。Noto Sans CJKのpostテーブルの値（位置-0.125em、太さ0.05em）を使う
            val thickness = max(1, Math.round(height * 0.05f))
            val underlineTop = baseline + Math.round(height * 0.125f) - thickness / 2
            replace.color = ch.textColor
            canvas.drawRect(Rect(section.left, underlineTop, section.right, underlineTop + thickness), replace)
        }
    }

    /** 文字枠の上端からベースラインまで。「永」の墨の範囲を文字枠の上下中央に置く（libaribcaptionのCalculateIdeographicCharacterFaceBaseline） */
    private fun baseline(height: Int): Int {
        fill.getTextBounds("永", 0, 1, bounds)
        return (height - bounds.height()) / 2 - bounds.top
    }

    private fun drawDrcs(canvas: Canvas, drcs: AribDrcs, ch: AribCaptionChar, strokeWidth: Int, dst: Rect) {
        if (drcs.width <= 0 || drcs.height <= 0 || drcs.depth < 2) return
        if (strokeWidth > 0) {
            val bitmap = drcsBitmap(drcs, ch.strokeColor)
            for ((dx, dy) in listOf(-strokeWidth to 0, strokeWidth to 0, 0 to -strokeWidth, 0 to strokeWidth)) {
                canvas.drawBitmap(bitmap, null, Rect(dst).apply { offset(dx, dy) }, drcsPaint)
            }
        }
        canvas.drawBitmap(drcsBitmap(drcs, ch.textColor), null, dst, drcsPaint)
    }

    /** 画素値vを、色colorの不透明度をv / (depth - 1)倍にした画素にする */
    private fun drcsBitmap(drcs: AribDrcs, color: Int): Bitmap {
        val mask = (1 shl drcs.depthBits) - 1
        val alpha = color ushr 24
        val rgb = color and 0xFFFFFF
        val pixels = IntArray(drcs.width * drcs.height) { i ->
            val bit = i * drcs.depthBits
            val byte = bit shr 3
            if (byte >= drcs.pixels.size) return@IntArray 0
            val next = if (byte + 1 < drcs.pixels.size) drcs.pixels[byte + 1].toInt() and 0xFF else 0
            val word = (drcs.pixels[byte].toInt() and 0xFF shl 8) or next
            val v = word ushr (16 - (bit and 7) - drcs.depthBits) and mask
            (min(v, drcs.depth - 1) * alpha / (drcs.depth - 1) shl 24) or rgb
        }
        return Bitmap.createBitmap(pixels, drcs.width, drcs.height, Bitmap.Config.ARGB_8888)
    }

    private fun isSpace(c: Int) =
        c == 0x09 || c == 0x20 || c == 0xA0 || c == 0x1680 || c == 0x3000 || c == 0x202F || c == 0x205F || c in 0x2000..0x200A

    private fun isHalfwidth(c: Int) = c in 1..0xFF || c in 0xFF61..0xFF9F || c in 0xFFE8..0xFFEE

    companion object {
        // 既定の書体（Roboto）にもある記号（…や“”）は欧文の字形になる。fonts.xmlで日本語に割り当てられたNoto Sans CJKの0番を先に使う
        // ファイルから作った書体でも、字形の無い文字はシステムの代替フォントで描かれる
        private val TYPEFACE = File("/system/fonts/NotoSansCJK-Regular.ttc").takeIf { it.exists() }
            ?.let { Typeface.Builder(it).setTtcIndex(0).build() } ?: Typeface.DEFAULT

        private const val FRAME_WIDTH = 1920
        private const val FRAME_HEIGHT = 1080

        // 縁取りの太さ（字幕プレーンのdot）。libaribcaptionとffmpegの既定
        private const val STROKE_DOTS = 1.5f
    }
}
