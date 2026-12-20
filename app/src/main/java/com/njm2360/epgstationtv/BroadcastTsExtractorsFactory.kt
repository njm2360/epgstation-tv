package com.njm2360.epgstationtv

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.AdtsReader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * 地デジ録画TS用。TsExtractorの既定から3点を変える
 *
 * 1. PCR探索幅: PCRは別PID（0x1FF）で約66msごと、約16.7Mbpsなので間隔は約138KB
 *    既定の112,800バイト（600パケット）だと範囲にPCRが入らないことがあり、二分探索が打ち切られて目標の最大数分前から再生される
 *    探索幅はPCR間隔の2倍以上にする
 * 2. AAC: ADTSフレームがPESをまたぎ、続きのPESにPTSが無いことがある
 *    AdtsReaderはPTSの無いPESで時刻を未設定にし、書き出し時にIllegalStateExceptionになる
 *    PTSの無いPESは直前の時刻を引き継ぐ。シーク直後で時刻が無い間は捨てる
 * 3. AACの同期: PESの多くはフレームの途中から始まり、途中から探した同期語がフレームの中身のことがある
 *    AdtsReaderは最初のヘッダーで形式を固定するので、中身をヘッダーと読むと6ch・96kHzなどになって再生が止まる
 *    シーク直後は、次のフレーム位置にも同じヘッダーがある同期語から渡す
 */
@OptIn(UnstableApi::class)
class BroadcastTsExtractorsFactory : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> = arrayOf(
        TsExtractor(
            TsExtractor.MODE_SINGLE_PMT,
            TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
            SubtitleParser.Factory.UNSUPPORTED,
            TimestampAdjuster(0),
            PayloadReaderFactory(),
            TIMESTAMP_SEARCH_BYTES,
        ),
    )

    private class PayloadReaderFactory : TsPayloadReader.Factory {
        private val default =
            DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)

        override fun createInitialPayloadReaders() = default.createInitialPayloadReaders()

        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
            if (streamType == TsExtractor.TS_STREAM_TYPE_AAC_ADTS) {
                PesReader(PtsCarryingReader(AdtsReader(false, esInfo.language, esInfo.getRoleFlags(), MimeTypes.VIDEO_MP2T)))
            } else {
                default.createPayloadReader(streamType, esInfo)
            }
    }

    /** クラス説明の2と3 */
    private class PtsCarryingReader(private val reader: ElementaryStreamReader) :
        ElementaryStreamReader by reader {
        private var synced = false
        private var hasTime = false

        // 同期語が見つかるまでのPESデータと、各PESの開始位置・時刻
        private val pending = java.io.ByteArrayOutputStream()
        private val pesStarts = ArrayList<Int>()
        private val pesTimes = ArrayList<Long>()
        private val pesFlags = ArrayList<Int>()

        override fun seek() {
            synced = false
            hasTime = false
            clearPending()
            reader.seek()
        }

        override fun packetStarted(pesTimeUs: Long, flags: Int) {
            if (synced) {
                if (pesTimeUs != C.TIME_UNSET) reader.packetStarted(pesTimeUs, flags)
                return
            }
            if (pesTimeUs == C.TIME_UNSET) {
                if (!hasTime) return
            } else {
                hasTime = true
            }
            pesStarts.add(pending.size())
            pesTimes.add(pesTimeUs)
            pesFlags.add(flags)
        }

        override fun consume(data: ParsableByteArray) {
            if (synced) {
                reader.consume(data)
                return
            }
            if (!hasTime || pesStarts.isEmpty()) {
                data.skipBytes(data.bytesLeft())
                return
            }
            val bytes = ByteArray(data.bytesLeft())
            data.readBytes(bytes, 0, bytes.size)
            pending.write(bytes)
            trySync()
        }

        private fun trySync() {
            val buf = pending.toByteArray()
            val start = findFrame(buf) ?: run {
                if (buf.size > MAX_PENDING_BYTES) clearPending()
                return
            }
            if (start < 0) return
            // PESの時刻はそのPESで始まる最初のフレームのもの
            val first = pesStarts.indexOfLast { it <= start }
            if (pesTimes[first] == C.TIME_UNSET) {
                dropBefore(pesStarts.getOrNull(first + 1) ?: buf.size)
                return
            }
            synced = true
            for (i in first until pesStarts.size) {
                val from = if (i == first) start else pesStarts[i]
                val to = pesStarts.getOrNull(i + 1) ?: buf.size
                if (pesTimes[i] != C.TIME_UNSET) reader.packetStarted(pesTimes[i], pesFlags[i])
                if (to > from) reader.consume(ParsableByteArray(buf.copyOfRange(from, to)))
            }
            clearPending()
        }

        /** 次のフレーム位置にも同じ固定ヘッダーがある同期語の位置。データ不足は-1、見つからない場合はnull */
        private fun findFrame(buf: ByteArray): Int? {
            var i = 0
            while (i + ADTS_HEADER_BYTES <= buf.size) {
                if (isSync(buf, i)) {
                    val length = (buf[i + 3].toInt() and 0x03 shl 11) or
                        (buf[i + 4].toInt() and 0xFF shl 3) or (buf[i + 5].toInt() and 0xFF ushr 5)
                    val next = i + length
                    if (length >= ADTS_HEADER_BYTES) {
                        if (next + 4 > buf.size) return -1
                        if (isSync(buf, next) && sameFixedHeader(buf, i, next)) return i
                    }
                }
                i++
            }
            return null
        }

        private fun isSync(b: ByteArray, i: Int) =
            b[i].toInt() and 0xFF == 0xFF && b[i + 1].toInt() and 0xF6 == 0xF0

        // ID・プロファイル・サンプリング周波数・チャンネル構成を比べる
        private fun sameFixedHeader(b: ByteArray, i: Int, j: Int) =
            b[i + 1] == b[j + 1] && b[i + 2] == b[j + 2] && (b[i + 3].toInt() and 0xC0) == (b[j + 3].toInt() and 0xC0)

        private fun dropBefore(offset: Int) {
            val buf = pending.toByteArray()
            val keep = pesStarts.indices.filter { pesStarts[it] >= offset }
            val starts = keep.map { pesStarts[it] - offset }
            val times = keep.map { pesTimes[it] }
            val flags = keep.map { pesFlags[it] }
            clearPending()
            pending.write(buf, offset, buf.size - offset)
            pesStarts.addAll(starts); pesTimes.addAll(times); pesFlags.addAll(flags)
        }

        private fun clearPending() {
            pending.reset()
            pesStarts.clear()
            pesTimes.clear()
            pesFlags.clear()
        }
    }

    companion object {
        /** PCR間隔（約138KB）の2倍超 */
        const val TIMESTAMP_SEARCH_BYTES = 1500 * TsExtractor.TS_PACKET_SIZE

        private const val ADTS_HEADER_BYTES = 7

        // ADTSフレーム最大長（8191バイト）の2倍
        private const val MAX_PENDING_BYTES = 16 * 1024
    }
}
