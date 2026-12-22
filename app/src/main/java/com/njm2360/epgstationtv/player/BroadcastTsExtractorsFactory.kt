package com.njm2360.epgstationtv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueEncoder
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.AdtsReader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import com.njm2360.epgstationtv.arib.AribCaption
import com.njm2360.epgstationtv.arib.AribCaptionDecoder
import com.njm2360.epgstationtv.arib.AribCaptionRenderer
import java.io.ByteArrayOutputStream

/**
 * ISDB-TのTS用。TsExtractorの既定から次の点を変える
 *
 * 1. PCR探索幅: PCRの間隔は約138KBで、既定の探索幅より広い
 *    既定のままだと範囲にPCRが入らないことがあり、二分探索が打ち切られて目標より前から再生される
 *    探索幅はPCR間隔の2倍以上にする
 * 2. AAC: ADTSフレームがPESをまたぎ、続きのPESにPTSが無いことがある
 *    AdtsReaderはPTSの無いPESで時刻を未設定にし、書き出し時にIllegalStateExceptionになる
 *    PTSの無いPESは直前の時刻を引き継ぐ。シーク直後で時刻が無い間は捨てる
 * 3. AACの同期: PESの多くはフレームの途中から始まり、途中から探した同期ワードがフレームの中身のことがある
 *    AdtsReaderは最初のヘッダーで形式を固定するので、中身をヘッダーと読むと6ch・96kHzなどになって再生が止まる
 *    シーク直後は、次のフレーム位置にも同じヘッダーがある同期ワードから渡す
 * 4. 字幕（ARIB STD-B24）: TsExtractorは字幕のESを読まないので、AribCaptionReaderで読む
 * 5. PMT: 録画の先頭は開始前の余白で、前の番組のPMTが入る。副音声や字幕のESが無いことがある
 *    TsExtractorは最初に読んだPMTのESだけを扱い、以後の変更を無視するので、録画の中央のPMTを読ませる
 *    放送中のTSは長さが無いので、最初のPMTを読ませる。以後の変更はLiveDataSourceが扱う
 * 6. 主音声: コンポーネントタグ0x10（ARIB TR-B14）の音声ESを主音声、ほかを副音声として印を付ける。既定のトラック選択は主音声を優先する
 * 7. 録画中: [recording]がtrueの場合は、再生中に伸びた部分へもシークできるようにする（GrowingExtractor参照）
 */
@OptIn(UnstableApi::class)
class BroadcastTsExtractorsFactory(private val recording: Boolean) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> {
        val adjuster = TimestampAdjuster(0)
        return arrayOf(if (recording) GrowingExtractor { createExtractor(adjuster) } else createExtractor(adjuster))
    }

    private fun createExtractor(adjuster: TimestampAdjuster) = MiddlePmtExtractor(
        TsExtractor(
            TsExtractor.MODE_SINGLE_PMT,
            TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
            SubtitleParser.Factory.UNSUPPORTED,
            adjuster,
            PayloadReaderFactory(),
            TIMESTAMP_SEARCH_BYTES,
        ),
    )

    /**
     * TsExtractorは最初に読んだ時の長さの範囲でしかシークできない
     * 範囲より後ろへのシークでは、TsExtractorを作り直して今の長さを読ませてから目標へ移動する
     * トラックのIDはPIDから決まるので、作り直してもサンプルは同じトラックに続く
     *
     * 長さはプレーヤーに渡さない。渡した長さより後ろへのシークは、ExoPlayerが長さの位置に丸める
     */
    private class GrowingExtractor(private val create: () -> Extractor) : Extractor {
        private var ts = create()
        private lateinit var output: ExtractorOutput

        /** [ts]がシークできる範囲。[ts]が長さを読むまではnull */
        private var seekMap: SeekMap? = null

        /** [ts]が長さを読んだ後に移動する時刻。0は移動しない */
        private var pendingSeekUs = 0L

        override fun sniff(input: ExtractorInput) = ts.sniff(input)

        override fun init(output: ExtractorOutput) {
            this.output = object : ExtractorOutput by output {
                override fun seekMap(seekMap: SeekMap) {
                    this@GrowingExtractor.seekMap = seekMap
                    output.seekMap(object : SeekMap by seekMap {
                        override fun getDurationUs() = C.TIME_UNSET
                    })
                }
            }
            ts.init(this.output)
        }

        override fun seek(position: Long, timeUs: Long) {
            if (seekMap.let { it != null && timeUs > it.durationUs }) {
                seekMap = null
                ts = create()
                ts.init(output)
            }
            pendingSeekUs = if (seekMap == null) timeUs else 0
            ts.seek(position, timeUs)
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val result = ts.read(input, seekPosition)
            val map = seekMap
            if (pendingSeekUs == 0L || map == null) return result
            seekPosition.position = map.getSeekPoints(pendingSeekUs).first.position
            ts.seek(seekPosition.position, pendingSeekUs)
            pendingSeekUs = 0
            return Extractor.RESULT_SEEK
        }

        override fun release() = ts.release()
    }

    /** クラス説明の5。TsExtractorはPMTを読むまでESを読まず、読んだ後は自分で先頭に戻るので、最初の位置だけを変える */
    private class MiddlePmtExtractor(private val ts: TsExtractor) : Extractor by ts {
        private var started = false

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            if (started || input.length == C.LENGTH_UNSET.toLong()) return ts.read(input, seekPosition)
            started = true
            seekPosition.position = input.length / 2 / TsExtractor.TS_PACKET_SIZE * TsExtractor.TS_PACKET_SIZE
            return Extractor.RESULT_SEEK
        }
    }

    private class PayloadReaderFactory : TsPayloadReader.Factory {
        private val default =
            DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)

        override fun createInitialPayloadReaders() = default.createInitialPayloadReaders()

        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = when {
            streamType == TsExtractor.TS_STREAM_TYPE_AAC_ADTS ->
                PesReader(PtsCarryingReader(AdtsReader(false, esInfo.language, audioRole(esInfo.descriptorBytes), MimeTypes.VIDEO_MP2T)))
            // TsExtractorはstream_type 0x06で既知の記述子が無いESを-1にして渡す
            streamType == -1 && isCaption(esInfo.descriptorBytes) -> PesReader(AribCaptionReader())
            else -> default.createPayloadReader(streamType, esInfo)
        }

        /** タグが無い場合は主音声とみなす */
        private fun audioRole(descriptors: ByteArray) =
            if ((componentTag(descriptors) ?: 0x10) == 0x10) C.ROLE_FLAG_MAIN else C.ROLE_FLAG_ALTERNATE
    }

    /**
     * 字幕のPESを1つずつデコードして描き、Cueのサンプルとして書き出す
     * 描いたCueは次のサンプルで置き換わるので、終わりの無い字幕文は次の字幕文まで表示される
     * TsExtractorは字幕のパーサー（SubtitleParser）をシークで初期化しないので、シークで初期化できるESリーダーでデコードする
     */
    private class AribCaptionReader : ElementaryStreamReader {
        private val decoder = AribCaptionDecoder()
        private val renderer = AribCaptionRenderer()
        private val encoder = CueEncoder()
        private val pes = ByteArrayOutputStream()
        private var timeUs = C.TIME_UNSET
        private lateinit var output: TrackOutput

        override fun seek() {
            decoder.reset()
            pes.reset()
            timeUs = C.TIME_UNSET
        }

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            idGenerator.generateNewId()
            output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_TEXT)
            // 既定のトラック選択は、言語の設定が無くてもSELECTION_FLAG_DEFAULTの字幕を選ぶ
            output.format(
                Format.Builder()
                    .setId(idGenerator.formatId)
                    .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                    .setLanguage("jpn")
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE)
                    .build(),
            )
        }

        override fun packetStarted(pesTimeUs: Long, flags: Int) {
            pes.reset()
            timeUs = pesTimeUs
        }

        override fun consume(data: ParsableByteArray) {
            pes.write(data.data, data.position, data.bytesLeft())
            data.skipBytes(data.bytesLeft())
        }

        override fun packetFinished() {
            if (timeUs == C.TIME_UNSET) return
            val caption = decoder.decode(pes.toByteArray(), timeUs) ?: return
            val cues = listOfNotNull(renderer.render(caption))
            val durationUs = if (caption.durationUs == AribCaption.DURATION_INDEFINITE) C.TIME_UNSET else caption.durationUs
            val bytes = encoder.encode(cues, durationUs)
            output.sampleData(ParsableByteArray(bytes), bytes.size)
            output.sampleMetadata(caption.timeUs, C.BUFFER_FLAG_KEY_FRAME, bytes.size, 0, null)
        }
    }

    /** クラス説明の2と3 */
    private class PtsCarryingReader(private val reader: ElementaryStreamReader) :
        ElementaryStreamReader by reader {
        private var synced = false
        private var hasTime = false

        // 同期ワードが見つかるまでのPESデータと、各PESの開始位置・時刻
        private val pending = ByteArrayOutputStream()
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

        /** 次のフレーム位置にも同じ固定ヘッダーがある同期ワードの位置。データ不足は-1、見つからない場合はnull */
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
            pesStarts.addAll(starts)
            pesTimes.addAll(times)
            pesFlags.addAll(flags)
        }

        private fun clearPending() {
            pending.reset()
            pesStarts.clear()
            pesTimes.clear()
            pesFlags.clear()
        }
    }

    companion object {
        /** 再生に使う映像・音声・字幕のESか。[streamType]と[descriptors]はPMTの値 */
        fun isPlayed(streamType: Int, descriptors: ByteArray) = when (streamType) {
            TsExtractor.TS_STREAM_TYPE_H262, TsExtractor.TS_STREAM_TYPE_H264, TsExtractor.TS_STREAM_TYPE_AAC_ADTS -> true
            0x06 -> isCaption(descriptors)
            else -> false
        }

        /** 字幕のES。タグの割り当てはARIB TR-B14による。0x38以降の文字スーパーは扱わない */
        private fun isCaption(descriptors: ByteArray) = componentTag(descriptors) in 0x30..0x37

        /** ストリーム識別記述子（ARIB STD-B10）のコンポーネントタグ */
        private fun componentTag(descriptors: ByteArray): Int? {
            var i = 0
            while (i + 2 < descriptors.size) {
                val tag = descriptors[i].toInt() and 0xFF
                val length = descriptors[i + 1].toInt() and 0xFF
                if (tag == 0x52 && length >= 1) return descriptors[i + 2].toInt() and 0xFF
                i += 2 + length
            }
            return null
        }

        /** PCR間隔（約138KB）の2倍超 */
        const val TIMESTAMP_SEARCH_BYTES = 1500 * TsExtractor.TS_PACKET_SIZE

        private const val ADTS_HEADER_BYTES = 7

        // ADTSフレーム最大長（8191バイト）の2倍
        private const val MAX_PENDING_BYTES = 16 * 1024
    }
}
