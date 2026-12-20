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

import java.security.MessageDigest
import kotlin.math.floor

// ARIB STD-B24字幕（8単位符号、地上デジタルのフルセグ = プロファイルA、日本語）のデコーダー。
// libaribcaptionのdecoder_impl.cppを写したもので、AribCaption.textはffmpegのlibaribcaption字幕デコーダーの出力と一致させる。
// libaribcaptionの既定（MSZの英数字・記号を半角に置き換える、DRCSを既知の字形のUnicode文字に置き換える）に合わせる。
// モザイク、内蔵音（PRA）、UTF-8符号化、ラテン文字（ABNT）、ワンセグ（プロファイルC）は扱わない。
// DRCSと字幕管理の状態はPESをまたいで保持する。シークの後はreset()を呼ぶ。
class AribCaptionDecoder {
    private enum class GSet(val bytes: Int) {
        KANJI(2), ALPHANUMERIC(1), HIRAGANA(1), KATAKANA(1), MOSAIC(1),
        JISX0201_KATAKANA(1), ADDITIONAL_SYMBOLS(2), DRCS0(2), DRCS1_15(1), MACRO(1)
    }

    // 図形集合と、DRCSの場合のDRCS番号（0〜15）の組
    private data class Entry(val set: GSet, val drcs: Int = 0)

    private val gx = arrayOfNulls<Entry>(4)
    private var gl = 0
    private var gr = 2
    private val drcsMaps = Array(16) { HashMap<Int, AribDrcs>() }

    private var prevDgiGroup = -1
    private var swf = 7
    private var planeWidth = 960
    private var planeHeight = 540
    private var displayWidth = 960
    private var displayHeight = 540
    private var displayX = 0
    private var displayY = 0
    private var posInited = false
    // 動作位置はsectionの左下+1dot（次の行の上端）を指す
    private var posX = 0
    private var posY = 0
    private var pendingWrap = false
    private var charWidth = 36
    private var charHeight = 36
    private var hSpacing = 4
    private var vSpacing = 24
    private var hScale = 1f
    private var vScale = 1f
    private var underline = false
    private var bold = false
    private var italic = false
    private var stroke = false
    private var strokeColor = 0
    private var enclosure = 0
    private var flashing = false
    private var palette = 0
    private var textColor = 0
    private var backColor = 0

    // 1 PESの解析中の字幕文
    private var text = StringBuilder()
    private var regions = mutableListOf<AribCaptionRegion>()
    private var usedDrcs = HashMap<Int, AribDrcs>()
    private var clearScreen = false
    private var hasWait = false
    private var waitMs = 0L

    init {
        resetInternalState()
    }

    // シークや不連続の後に呼ぶ。libaribcaptionのFlushと同じく、受信済みのDRCSは残す
    fun reset() {
        resetInternalState()
        prevDgiGroup = -1
    }

    // payloadはPESのペイロード（data_identifierから）。字幕文があればAribCaptionを返す
    fun decode(payload: ByteArray, timeUs: Long): AribCaption? {
        val d = payload
        if (d.size < 3) return null
        if (u(d, 0) != 0x80 || u(d, 1) != 0xFF) return null
        val begin = 3 + (u(d, 2) and 0x0F)
        if (begin + 5 > d.size) return null
        val dataGroupId = u(d, begin) shr 2
        val size = (u(d, begin + 3) shl 8) or u(d, begin + 4)
        if (begin + 5 + size > d.size || size == 0) return null
        val dgiId = dataGroupId and 0x0F
        val dgiGroup = (dataGroupId shr 5) and 1

        text = StringBuilder()
        regions = mutableListOf()
        usedDrcs = HashMap()
        clearScreen = false
        hasWait = false
        waitMs = 0

        val ok = if (dgiId == 0) {
            // ARIB TR-B14 4.2.4: 前回と同じ組の字幕管理データは再送なので読み飛ばす
            if (dgiGroup == prevDgiGroup) return null
            parseManagement(d, begin + 5, size).also { if (it) prevDgiGroup = dgiGroup }
        } else {
            // 第1言語だけを表示する
            if (dgiId != 1) return null
            parseStatement(d, begin + 5, size)
        }
        if (!ok) return null
        if (regions.isEmpty() && !clearScreen && !hasWait) return null
        return AribCaption(
            timeUs = timeUs,
            durationUs = if (waitMs == 0L) AribCaption.DURATION_INDEFINITE else waitMs * 1000,
            clearScreen = clearScreen,
            planeWidth = planeWidth,
            planeHeight = planeHeight,
            text = text.toString(),
            regions = regions,
            drcs = usedDrcs,
        )
    }

    private fun resetGraphicSets() {
        gx[0] = Entry(GSet.KANJI)
        gx[1] = Entry(GSet.ALPHANUMERIC)
        gx[2] = Entry(GSet.HIRAGANA)
        gx[3] = Entry(GSet.MACRO)
        gl = 0
        gr = 2
    }

    private fun resetWritingFormat() {
        // SWFの値ごとの字幕プレーンと既定の字間・行間。値はlibaribcaptionのResetWritingFormatと同じ
        when (swf) {
            5 -> setFormat(1920, 1080, 4, 24)
            8 -> setFormat(960, 540, 12, 24)
            9 -> setFormat(720, 480, 4, 16)
            10 -> setFormat(720, 480, 8, 24)
            else -> setFormat(960, 540, 4, 24)
        }
    }

    private fun setFormat(width: Int, height: Int, h: Int, v: Int) {
        planeWidth = width; displayWidth = width
        planeHeight = height; displayHeight = height
        charWidth = 36; charHeight = 36
        hSpacing = h; vSpacing = v
    }

    private fun resetInternalState() {
        resetGraphicSets()
        resetWritingFormat()
        displayX = 0; displayY = 0
        posInited = false
        posX = 0; posY = 0
        pendingWrap = false
        hScale = 1f; vScale = 1f
        underline = false; bold = false; italic = false
        stroke = false; strokeColor = 0
        enclosure = 0
        flashing = false
        palette = 0
        textColor = clut(0, 7)
        backColor = clut(0, 8)
    }

    private fun parseManagement(d: ByteArray, start: Int, length: Int): Boolean {
        if (length < 10) return false
        val end = start + length
        var o = start
        val tmd = u(d, o) shr 6
        o += 1
        if (tmd == 2) o += 5  // OTM
        val numLanguages = u(d, o)
        o += 1
        if (numLanguages == 0 || numLanguages > 2) return false
        repeat(numLanguages) {
            if (o + 6 > end) return false
            val languageTag = u(d, o) shr 5
            val dmf = u(d, o) and 0x0F
            o += 1
            if (dmf == 0b1100 || dmf == 0b1101 || dmf == 0b1110) o += 1
            o += 3  // ISO_639_language_code
            val format = u(d, o) shr 4
            o += 1
            if (languageTag == 0) {
                swf = format - 1
                resetGraphicSets()
                resetWritingFormat()
            }
        }
        if (o + 3 > end) return false
        val loopLength = (u(d, o) shl 16) or (u(d, o + 1) shl 8) or u(d, o + 2)
        o += 3
        if (loopLength == 0) return true
        if (o + loopLength > end) return false
        return parseDataUnits(d, o, loopLength)
    }

    private fun parseStatement(d: ByteArray, start: Int, length: Int): Boolean {
        if (length < 4) return false
        val end = start + length
        var o = start
        val tmd = u(d, o) shr 6
        o += 1
        if (tmd == 1 || tmd == 2) o += 5  // STM
        if (o + 4 > end) return false
        val loopLength = (u(d, o) shl 16) or (u(d, o + 1) shl 8) or u(d, o + 2)
        o += 3
        if (loopLength == 0) return true
        if (o + loopLength > end) return false
        return parseDataUnits(d, o, loopLength)
    }

    private fun parseDataUnits(d: ByteArray, start: Int, length: Int): Boolean {
        var o = start
        val end = start + length
        while (o < end) {
            if (o + 5 > end) return false
            if (u(d, o) != 0x1F) return false
            val parameter = u(d, o + 1)
            val size = (u(d, o + 2) shl 16) or (u(d, o + 3) shl 8) or u(d, o + 4)
            if (size == 0) return true
            if (o + 5 + size > end) return false
            when (parameter) {
                0x20 -> parseStatementBody(d, o + 5, o + 5 + size)
                0x30 -> parseDrcs(d, o + 5, size, 1)
                0x31 -> parseDrcs(d, o + 5, size, 2)
            }
            o += 5 + size
        }
        return true
    }

    // 解析できない符号があると、libaribcaptionと同じくデータユニットの残りを読み飛ばす
    private fun parseStatementBody(d: ByteArray, start: Int, end: Int): Boolean {
        var o = start
        while (o < end) {
            val ch = u(d, o)
            val n = when {
                ch <= 0x20 -> handleC0(d, o, end)
                ch < 0x7F -> handleGlGr(d, o, end, gx[gl]!!)
                ch <= 0xA0 -> handleC1(d, o, end)
                ch < 0xFF -> handleGlGr(d, o, end, gx[gr]!!)
                else -> -1
            }
            if (n < 0) return false
            o += n
        }
        return true
    }

    private fun parseDrcs(d: ByteArray, start: Int, length: Int, byteCount: Int): Boolean {
        if (length == 0) return false
        val end = start + length
        var o = start
        val numberOfCode = u(d, o)
        o += 1
        repeat(numberOfCode) {
            if (o + 3 > end) return false
            val characterCode = (u(d, o) shl 8) or u(d, o + 1)
            val numberOfFont = u(d, o + 2)
            o += 3
            repeat(numberOfFont) {
                if (o + 4 > end) return false
                val mode = u(d, o) and 0x0F
                o += 1
                if (mode == 0 || mode == 1) {
                    val depth = u(d, o) + 2
                    val width = u(d, o + 1)
                    val height = u(d, o + 2)
                    o += 3
                    var depthBits = 0
                    var k = depth - 1
                    while (k != 0) { depthBits++; k = k shr 1 }
                    val bitmapSize = (width * height * depthBits + 7) / 8
                    if (o + bitmapSize > end) return false
                    val drcs = AribDrcs(width, height, depth, depthBits, d.copyOfRange(o, o + bitmapSize))
                    o += bitmapSize
                    drcs.alternativeCodepoint = findReplacement(drcs)
                    if (byteCount == 1) {
                        drcsMaps[(characterCode shr 8) and 0x0F][characterCode and 0x7F] = drcs
                    } else {
                        val code = if (characterCode in 0xEC00..0xF8FF) characterCode else characterCode and 0x7F7F
                        drcsMaps[0][code] = drcs
                    }
                } else {
                    // 幾何図形のDRCSは表示しない
                    if (o + 4 > end) return false
                    o += 4 + ((u(d, o + 2) shl 8) or u(d, o + 3))
                }
            }
        }
        return true
    }

    private fun findReplacement(drcs: AribDrcs): Int {
        val map = AribCaptionTables.DRCS_REPLACEMENT
        map[drcsDigest(drcs, 0)]?.let { return it }
        var variation = 0
        while (true) {
            val md5 = drcsDigest(drcs, ++variation) ?: return 0
            map[md5]?.let { return it }
        }
    }

    // DRCS_REPLACEMENTと照合するMD5。variation 1以降は字形を移動・拡大した変形で、libaribcaptionのGetDRCSDigestと同じ順に照合する
    private fun drcsDigest(drcs: AribDrcs, variation: Int): String? {
        val px = drcs.pixels
        if (variation == 0) return md5(px, px.size)
        if (variation in 1..3 && drcs.depth == 2 && drcs.width == 16 && drcs.height == 18) {
            // ARIB TR-B14のプロファイルCの字形を2倍にして36×36の左・中央・右に置いたもの
            val buffer = ByteArray(36 * 36 / 4)
            for (y in 0 until 18) {
                var i = 36 * y + variation - 1
                for (x in 0 until 16) {
                    val pixel = ((px[2 * y + (x shr 3)].toInt() and 0xFF) shr (7 - (x and 7))) and 1
                    val pos = i shr 1
                    if (i and 1 == 0) buffer[pos] = ((pixel * 15) shl 4).toByte()
                    else buffer[pos] = (buffer[pos].toInt() or (pixel * 15)).toByte()
                    buffer[9 + pos] = buffer[pos]
                    i++
                }
            }
            return md5(buffer, buffer.size)
        }
        if (variation in 1..2 && drcs.depth == 4 && drcs.width in 4..36 && drcs.width % 2 == 0 && drcs.height in 1..36) {
            // ARIB TR-B14のプロファイルAの字形を2画素右（variation 1）または左（variation 2）にずらしたもの
            val w = drcs.width / 2
            val n = w * drcs.height
            val buffer = ByteArray(36 * 36 / 4)
            var j = if (variation == 1) 1 else -1
            for (i in 0 until n) {
                val twoPixels = ((px[i shr 1].toInt() and 0xFF) shr (4 - (i and 1) * 4)) and 15
                var skip = false
                if (variation == 1) {
                    if (j % w == 0) {
                        if (twoPixels != 0) return drcsDigest(drcs, 0)
                        if (j == n) skip = true
                    }
                } else {
                    if (i % w == 0) {
                        if (twoPixels != 0) return null
                        if (i == 0) skip = true
                    }
                }
                if (!skip) {
                    val pos = j shr 1
                    if (j and 1 == 0) buffer[pos] = (twoPixels shl 4).toByte()
                    else buffer[pos] = (buffer[pos].toInt() or twoPixels).toByte()
                }
                j++
            }
            return md5(buffer, (n + 1) / 2)
        }
        return null
    }

    private fun md5(data: ByteArray, length: Int): String =
        MessageDigest.getInstance("MD5").apply { update(data, 0, length) }.digest().joinToString("") { "%02x".format(it) }

    // 戻り値は処理したバイト数。解析できない場合は-1
    private fun handleC0(d: ByteArray, o: Int, end: Int): Int {
        val remain = end - o
        when (u(d, o)) {
            0x08 -> moveRelative(-1, 0)  // APB
            0x09 -> moveRelative(1, 0)  // APF
            0x0A -> moveRelative(0, 1)  // APD
            0x0B -> moveRelative(0, -1)  // APU
            0x0C -> {  // CS
                resetInternalState()
                clearScreen = true
            }
            0x0D -> {  // APR
                text.append('\n')
                moveToNewline()
            }
            0x0E -> gl = 1  // LS1
            0x0F -> gl = 0  // LS0
            0x16 -> {  // PAPF
                if (remain < 2) return -1
                moveRelative(u(d, o + 1) and 0x3F, 0)
                return 2
            }
            0x19, 0x1D -> {  // SS2, SS3
                if (remain < 2) return -1
                val n = handleGlGr(d, o + 1, end, gx[if (u(d, o) == 0x19) 2 else 3]!!)
                return if (n < 0) -1 else 1 + n
            }
            0x1B -> {  // ESC
                if (remain < 2) return -1
                val n = handleEsc(d, o + 1, end)
                return if (n < 0) -1 else 1 + n
            }
            0x1C -> {  // APS
                if (remain < 3) return -1
                setAbsolutePos(u(d, o + 2) and 0x3F, u(d, o + 1) and 0x3F)
                return 3
            }
            0x20 -> {  // SP
                pushCharacter(if (isMiddleSize()) 0x0020 else 0x3000)
                moveRelative(1, 0)
            }
        }
        return 1
    }

    private fun handleEsc(d: ByteArray, o: Int, end: Int): Int {
        val remain = end - o
        when (u(d, o)) {
            0x6E -> gl = 2  // LS2
            0x6F -> gl = 3  // LS3
            0x7E -> gr = 1  // LS1R
            0x7D -> gr = 2  // LS2R
            0x7C -> gr = 3  // LS3R
            0x24 -> {  // 2バイトのG集合またはDRCSの指示
                if (remain < 2) return -1
                val p1 = u(d, o + 1)
                if (p1 in 0x28..0x2B) {
                    if (remain < 3) return -1
                    if (u(d, o + 2) == 0x20) {
                        if (remain < 4) return -1
                        drcsEntry(u(d, o + 3))?.let { gx[p1 - 0x28] = it }
                        return 4
                    }
                    gEntry(u(d, o + 2))?.let { gx[p1 - 0x28] = it }
                    return 3
                }
                gEntry(p1)?.let { gx[0] = it }
                return 2
            }
            in 0x28..0x2B -> {  // 1バイトのG集合またはDRCSの指示
                if (remain < 2) return -1
                val index = u(d, o) - 0x28
                if (u(d, o + 1) == 0x20) {
                    if (remain < 3) return -1
                    drcsEntry(u(d, o + 2))?.let { gx[index] = it }
                    return 3
                }
                gEntry(u(d, o + 1))?.let { gx[index] = it }
                return 2
            }
            else -> return 0
        }
        return 1
    }

    private fun gEntry(f: Int): Entry? = when (f) {
        0x42 -> Entry(GSet.KANJI)
        0x4A, 0x36 -> Entry(GSet.ALPHANUMERIC)  // 英数、プロポーショナル英数
        0x30, 0x37 -> Entry(GSet.HIRAGANA)
        0x31, 0x38 -> Entry(GSet.KATAKANA)
        0x32, 0x33, 0x34, 0x35 -> Entry(GSet.MOSAIC)
        0x49 -> Entry(GSet.JISX0201_KATAKANA)
        0x39, 0x3A -> Entry(GSet.KANJI)  // JIS互換漢字1面・2面
        0x3B -> Entry(GSet.ADDITIONAL_SYMBOLS)
        else -> null
    }

    private fun drcsEntry(f: Int): Entry? = when (f) {
        0x40 -> Entry(GSet.DRCS0, 0)
        in 0x41..0x4F -> Entry(GSet.DRCS1_15, f - 0x40)
        0x70 -> Entry(GSet.MACRO)
        else -> null
    }

    private fun handleC1(d: ByteArray, o: Int, end: Int): Int {
        val remain = end - o
        when (val c = u(d, o)) {
            in 0x80..0x87 -> textColor = clut(palette, c - 0x80)  // BKF〜WHF
            0x88 -> { hScale = 0.5f; vScale = 0.5f }  // SSZ
            0x89 -> { hScale = 0.5f; vScale = 1f }  // MSZ
            0x8A -> { hScale = 1f; vScale = 1f }  // NSZ
            0x8B -> {  // SZX
                if (remain < 2) return -1
                when (u(d, o + 1)) {
                    0x41 -> vScale = 2f
                    0x44 -> hScale = 2f
                    0x45 -> { hScale = 2f; vScale = 2f }
                }
                return 2
            }
            0x90 -> {  // COL
                if (remain < 2) return -1
                val p1 = u(d, o + 1)
                if (p1 == 0x20) {
                    if (remain < 3) return -1
                    palette = u(d, o + 2) and 0x07
                    return 3
                }
                if (p1 !in 0x48..0x7F) return -1
                when (p1 and 0xF0) {
                    0x40 -> textColor = clut(palette, p1 and 0x0F)
                    0x50 -> backColor = clut(palette, p1 and 0x0F)
                }
                return 2
            }
            0x91 -> {  // FLC
                if (remain < 2) return -1
                flashing = u(d, o + 1) == 0x40 || u(d, o + 1) == 0x47
                return 2
            }
            0x92 -> {  // CDC
                if (remain < 2) return -1
                if (u(d, o + 1) == 0x20) return if (remain < 3) -1 else 3
                return 2
            }
            0x93, 0x94 -> return 2  // POL, WMM
            0x9D -> {  // TIME
                if (remain < 3) return -1
                when (u(d, o + 1)) {
                    0x20 -> {
                        waitMs += (u(d, o + 2) and 0x3F) * 100L
                        hasWait = true
                    }
                    0x28 -> {}
                    else -> return -1
                }
                return 3
            }
            0x95 -> return -1  // MACRO（ARIB TR-B14で不使用）
            0x98 -> return if (remain < 2) -1 else 2  // RPC
            0x99 -> underline = false  // SPL
            0x9A -> underline = true  // STL
            0x97 -> {  // HLC
                if (remain < 2) return -1
                enclosure = u(d, o + 1) and 0x0F
                return 2
            }
            0x9B -> {  // CSI
                val n = handleCsi(d, o + 1, end)
                return if (n < 0) -1 else 1 + n
            }
        }
        return 1
    }

    private fun handleCsi(d: ByteArray, start: Int, end: Int): Int {
        val remain = end - start
        var o = 0
        var param1 = 0
        var param2 = 0
        var paramCount = 0
        while (o < remain) {
            val c = u(d, start + o)
            if (c in 0x30..0x39) {
                if (paramCount <= 1) param2 = (param2 * 10 + (c and 0x0F)) and 0xFFFF
            } else if (c == 0x20) {
                if (paramCount == 0) param1 = param2
                paramCount++
                break
            } else if (c == 0x3B) {
                if (paramCount == 0) {
                    param1 = param2
                    param2 = 0
                }
                paramCount++
            }
            o++
        }
        if (++o >= remain) return -1
        when (u(d, start + o)) {
            0x53 -> {  // SWF
                if (paramCount == 1) swf = param1 and 0xFF
                resetWritingFormat()
            }
            0x56 -> { displayWidth = param1; displayHeight = param2 }  // SDF
            0x57 -> { charWidth = param1; charHeight = param2 }  // SSM
            0x58 -> hSpacing = param1  // SHS
            0x59 -> vSpacing = param1  // SVS
            0x5F -> {  // SDP
                displayX = param1
                if (paramCount >= 2) displayY = param2
                if (!posInited) setAbsolutePos(0, 0)
            }
            0x61 -> setAbsoluteCoordinate(param1, param2)  // ACPS
            0x63 -> {  // ORN
                if (param1 == 0) stroke = false
                else if (param1 == 1 && paramCount >= 2) {
                    val p2 = param2 / 100
                    val p3 = param2 % 100
                    if (p2 >= 8 || p3 >= 16) return -1
                    stroke = true
                    strokeColor = clut(p2, p3)
                }
            }
            0x64 -> when (param1) {  // MDF
                0 -> { bold = false; italic = false }
                1 -> bold = true
                2 -> italic = true
                3 -> { bold = true; italic = true }
            }
        }
        return o + 1
    }

    private fun handleGlGr(d: ByteArray, o: Int, end: Int, entry: Entry): Int {
        val ch = u(d, o) and 0x7F
        if (ch < 0x21 || ch >= 0x7F) return -1
        var ch2 = 0
        if (entry.set.bytes == 2) {
            if (end - o < 2) return -1
            ch2 = u(d, o + 1) and 0x7F
            if (ch2 < 0x21 || ch2 >= 0x7F) return -1
        }
        val t = AribCaptionTables
        val index = ch - 0x21
        when (entry.set) {
            GSet.HIRAGANA, GSet.KATAKANA -> {
                val table = if (entry.set == GSet.HIRAGANA) t.HIRAGANA else t.KATAKANA
                pushCharacter(if (ch >= 0x79 && isMiddleSize()) t.KANA_SYMBOLS_HALF[ch - 0x79] else table[index])
                moveRelative(1, 0)
            }
            GSet.JISX0201_KATAKANA -> {
                pushCharacter(if (isMiddleSize()) t.JISX0201_KATAKANA_HALF[index] else t.JISX0201_KATAKANA[index])
                moveRelative(1, 0)
            }
            GSet.KANJI, GSet.ADDITIONAL_SYMBOLS -> {
                // 84区以降はARIBの追加漢字・追加記号
                val ku = index
                val ten = ch2 - 0x21
                if (ku < 84) {
                    val i = ku * 94 + ten
                    var c = t.KANJI[i]
                    if (isMiddleSize()) {
                        if (ku < 2) c = t.KANJI_SYMBOLS_HALF[i]
                        if (c == 0x3000 || c in 0xFF01..0xFF5E) c = (c and 0xFF) + 0x20
                    }
                    pushCharacter(c)
                } else {
                    val i = (ku - 84) * 94 + ten
                    val c = t.ADDITIONAL_SYMBOLS[i]
                    val pua = t.ADDITIONAL_SYMBOLS_PUA[i]
                    pushCharacter(c, if (pua == c || pua < 0xE000 || pua > 0xF8FF) 0 else pua)
                }
                moveRelative(1, 0)
            }
            GSet.ALPHANUMERIC -> {
                pushCharacter(if (isMiddleSize()) t.ALNUM_HALF[index] else t.ALNUM_FULL[index])
                moveRelative(1, 0)
            }
            GSet.MACRO -> {
                if (ch in 0x60..0x6F) {
                    val macro = t.MACROS[ch and 0x0F]
                    if (!parseStatementBody(macro, 0, macro.size)) return -1
                }
            }
            GSet.DRCS0, GSet.DRCS1_15 -> {
                val key = if (entry.set.bytes == 2) (ch shl 8) or ch2 else ch
                val drcs = drcsMaps[entry.drcs][key]
                if (drcs == null) pushCharacter(0x3013)  // 未受信のDRCSは〓にする
                else pushDrcs((entry.drcs shl 16) or key, drcs)
                moveRelative(1, 0)
            }
            GSet.MOSAIC -> {}
        }
        return entry.set.bytes
    }

    private fun pushCharacter(codepoint: Int, pua: Int = 0) {
        applyPendingWrap()
        if (!isRubyMode()) text.appendCodePoint(codepoint)
        pushChar(AribCaptionChar.Type.TEXT, codepoint, pua, 0)
    }

    private fun pushDrcs(code: Int, drcs: AribDrcs) {
        applyPendingWrap()
        val alternative = drcs.alternativeCodepoint
        if (alternative == 0) text.append('\u3013')
        else if (!isRubyMode()) text.appendCodePoint(alternative)
        usedDrcs.putIfAbsent(code, drcs)
        pushChar(if (alternative == 0) AribCaptionChar.Type.DRCS else AribCaptionChar.Type.DRCS_REPLACED, alternative, 0, code)
    }

    private fun pushChar(type: AribCaptionChar.Type, codepoint: Int, pua: Int, drcsCode: Int) {
        var style = 0
        if (bold) style = style or AribCaptionChar.STYLE_BOLD
        if (italic) style = style or AribCaptionChar.STYLE_ITALIC
        if (underline) style = style or AribCaptionChar.STYLE_UNDERLINE
        if (stroke) style = style or AribCaptionChar.STYLE_STROKE
        val c = AribCaptionChar(
            type, codepoint, pua, drcsCode, posX, posY - sectionHeight(),
            charWidth, charHeight, hSpacing, vSpacing, hScale, vScale,
            textColor, backColor, if (stroke) strokeColor else 0, style, enclosure, flashing,
        )
        if (needNewRegion()) {
            regions += AribCaptionRegion(posX, posY - sectionHeight(), sectionHeight(), isRubyMode())
        }
        val region = regions.last()
        region.width += c.sectionWidth
        region.chars += c
    }

    // 前の文字の右に続かない文字、行や文字の高さが変わった文字から新しい領域にする
    private fun needNewRegion(): Boolean {
        val prev = regions.lastOrNull()?.chars?.lastOrNull() ?: return true
        return posX != prev.x + prev.sectionWidth ||
            posY - sectionHeight() != prev.y ||
            sectionHeight() != prev.sectionHeight
    }

    // SSZ、またはルビ用の18×18の文字はルビとしてAribCaption.textから除く
    private fun isRubyMode() = (hScale == 0.5f && vScale == 0.5f) || (charWidth == 18 && charHeight == 18)

    private fun isMiddleSize() = hScale * 2 == vScale

    private fun sectionWidth() = floor((charWidth + hSpacing) * hScale).toInt()

    private fun sectionHeight() = floor((charHeight + vSpacing) * vScale).toInt()

    private fun setAbsolutePos(x: Int, y: Int) {
        posInited = true
        pendingWrap = false
        posX = displayX + x * sectionWidth()
        posY = displayY + (y + 1) * sectionHeight()
    }

    private fun setAbsoluteCoordinate(x: Int, y: Int) {
        posInited = true
        pendingWrap = false
        posX = x
        posY = y
    }

    private fun moveRelative(dx: Int, dy: Int) {
        var x = dx
        var y = dy
        if (posX < 0 || posY < 0) setAbsolutePos(0, 0)
        posInited = true
        applyPendingWrap()
        while (x < 0) {
            posX -= sectionWidth()
            x++
            if (posX < displayX) {
                posX = displayX + displayWidth - sectionWidth()
                y--
            }
        }
        while (x > 0) {
            posX += sectionWidth()
            x--
            if (posX >= displayX + displayWidth) {
                // 行末に達した場合は、次の文字か移動まで折り返しを遅らせる
                if (x == 0) {
                    pendingWrap = true
                    break
                }
                posX = displayX
                y++
            }
        }
        while (y < 0) {
            posY -= sectionHeight()
            y++
            if (posY < displayY) posY = displayY + displayHeight
        }
        while (y > 0) {
            posY += sectionHeight()
            y--
            if (posY > displayY + displayHeight) posY = displayY + sectionHeight()
        }
    }

    private fun moveToNewline() {
        if (posX < 0 || posY < 0) setAbsolutePos(0, 0)
        posInited = true
        // 行末で保留した折り返しはAPRで消費する。行を埋めた直後のAPRで2行下がらないようにするため
        pendingWrap = false
        posX = displayX
        moveRelative(0, 1)
    }

    private fun applyPendingWrap() {
        if (!pendingWrap) return
        pendingWrap = false
        posX = displayX
        moveRelative(0, 1)
    }

    private fun clut(palette: Int, index: Int) = AribCaptionTables.CLUT[palette * 16 + index]

    private fun u(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
}
