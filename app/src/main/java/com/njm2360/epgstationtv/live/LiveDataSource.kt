package com.njm2360.epgstationtv.live

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ts.SectionPayloadReader
import androidx.media3.extractor.ts.SectionReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import com.njm2360.epgstationtv.player.BroadcastTsExtractorsFactory
import java.io.InterruptedIOException
import java.util.concurrent.Semaphore

/**
 * 放送中のTSを読みながらPMTを監視し、映像・音声・字幕のESの構成が変わった時に[onStreamsChanged]を1回呼ぶ
 *
 * TsExtractorは最初に読んだPMTのESだけを扱い、以後の変更を無視する
 * 番組の変わり目で増えた副音声や字幕を再生するには、接続し直してPMTを読ませる必要がある
 *
 * 映像と音声以外のパケットは[onDataPacket]に渡す。渡す配列は使い回すので、受け取る側でコピーする
 *
 * 同じFactoryの接続は同時に1つにし、前の接続を閉じ終えてから次を開く
 * EPGStationは配信の開始と停止を1つずつ順に処理し、開始はチューナーが空くまで十数秒待つ
 * 次の接続が先に届くと、前の接続の停止が開始の後に回り、自分の使っていたチューナーが空かずに選局が失敗する
 */
@OptIn(UnstableApi::class)
class LiveDataSource private constructor(
    private val upstream: DataSource,
    private val slot: Slot,
    private val onStreamsChanged: (Uri) -> Unit,
    private val onDataPacket: (ByteArray) -> Unit,
) : DataSource by upstream {

    class Factory(
        private val upstream: DataSource.Factory,
        private val onStreamsChanged: (Uri) -> Unit,
        private val onDataPacket: (ByteArray) -> Unit,
    ) : DataSource.Factory {
        private val slot = Slot()

        override fun createDataSource() = LiveDataSource(upstream.createDataSource(), slot, onStreamsChanged, onDataPacket)
    }

    /** 1つだけの接続の枠 */
    private class Slot {
        private val semaphore = Semaphore(1)
        @Volatile private var releasedAt = 0L

        /** 選局の取り消しで中断される */
        fun acquire() {
            try {
                semaphore.acquire()
            } catch (e: InterruptedException) {
                throw InterruptedIOException()
            }
            try {
                Thread.sleep((releasedAt + SETTLE_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            } catch (e: InterruptedException) {
                semaphore.release()
                throw InterruptedIOException()
            }
        }

        fun release() {
            releasedAt = SystemClock.elapsedRealtime()
            semaphore.release()
        }

        private companion object {
            /** 切断がリバースプロキシを経てEPGStationに届くまでの時間 */
            const val SETTLE_MS = 200L
        }
    }

    private var holdsSlot = false
    private var watcher: PmtWatcher? = null

    override fun open(dataSpec: DataSpec): Long {
        slot.acquire()
        holdsSlot = true
        watcher = PmtWatcher(onDataPacket) {
            watcher = null
            onStreamsChanged(dataSpec.uri)
        }
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = upstream.read(buffer, offset, length)
        if (read > 0) watcher?.feed(buffer, offset, read)
        return read
    }

    /** 開けなかった場合にも呼ばれる */
    override fun close() {
        try {
            upstream.close()
        } finally {
            if (holdsSlot) slot.release()
            holdsSlot = false
        }
    }

    // DataSourceの既定の実装があるメソッドは委譲されない
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    /** TSはパケットの先頭から始まり、番組（サービス）は1つだけ入っている */
    private class PmtWatcher(private val onDataPacket: (ByteArray) -> Unit, private val onChanged: () -> Unit) {
        private val packet = ByteArray(TsExtractor.TS_PACKET_SIZE)
        private var filled = 0
        private var pmtPid = -1
        private var streams: Set<Int>? = null
        private var avPids = emptySet<Int>()
        private val pat = sectionReader(::readPat)
        private val pmt = sectionReader(::readPmt)

        fun feed(data: ByteArray, offset: Int, length: Int) {
            var position = offset
            val end = offset + length
            while (position < end) {
                // 同期がずれた場合は、次の同期バイトまで読み飛ばす
                if (filled == 0 && data[position].toInt() != TsExtractor.TS_SYNC_BYTE) {
                    position++
                    continue
                }
                val count = minOf(end - position, packet.size - filled)
                data.copyInto(packet, filled, position, position + count)
                position += count
                filled += count
                if (filled == packet.size) {
                    filled = 0
                    readPacket()
                }
            }
        }

        private fun readPacket() {
            val pid = u16(packet, 1) and 0x1FFF
            // PMTを読むまでは映像のPIDが分からない
            if (pid == 0 || streams != null && pid !in avPids) onDataPacket(packet)
            val reader = when (pid) {
                0 -> pat
                pmtPid -> pmt
                else -> return
            }
            val broken = packet[1].toInt() and 0x80 != 0
            val hasPayload = packet[3].toInt() and 0x10 != 0
            val hasAdaptation = packet[3].toInt() and 0x20 != 0
            val start = if (hasAdaptation) 5 + (packet[4].toInt() and 0xFF) else 4
            if (broken || !hasPayload || start >= packet.size) return
            val unitStart = packet[1].toInt() and 0x40 != 0
            // SectionReaderは区切りをまたいで読むので、パケットの配列を使い回さずに渡す
            reader.consume(ParsableByteArray(packet.copyOfRange(start, packet.size)), if (unitStart) TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR else 0)
        }

        /** プログラム番号0はNITなので除く */
        private fun readPat(section: ByteArray) {
            if (section[0].toInt() != 0x00) return
            pmtPid = (8..section.size - 4 step 4).firstOrNull { u16(section, it) != 0 }?.let { u16(section, it + 2) and 0x1FFF } ?: return
        }

        private fun readPmt(section: ByteArray) {
            // current_next_indicatorが0のPMTは、まだ有効でない次の構成
            if (section[0].toInt() != 0x02 || section[5].toInt() and 1 == 0) return
            val found = mutableSetOf<Int>()
            val av = mutableSetOf<Int>()
            var i = 12 + (u16(section, 10) and 0x0FFF)
            while (i + 5 <= section.size) {
                val type = section[i].toInt() and 0xFF
                val length = u16(section, i + 3) and 0x0FFF
                val descriptors = section.copyOfRange(i + 5, minOf(i + 5 + length, section.size))
                if (BroadcastTsExtractorsFactory.isPlayed(type, descriptors)) found += type shl 16 or (u16(section, i + 1) and 0x1FFF)
                if (type != 0x06 && BroadcastTsExtractorsFactory.isPlayed(type, descriptors)) av += u16(section, i + 1) and 0x1FFF
                i += 5 + length
            }
            val before = streams
            streams = found
            avPids = av
            if (before != null && before != found) onChanged()
        }

        private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF shl 8) or (b[i + 1].toInt() and 0xFF)

        /** [onSection]はCRCの正しいセクションを、CRCを除いて受け取る */
        private fun sectionReader(onSection: (ByteArray) -> Unit) = SectionReader(object : SectionPayloadReader {
            override fun init(adjuster: TimestampAdjuster, output: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {}

            override fun consume(sectionData: ParsableByteArray) {
                val section = ByteArray(sectionData.bytesLeft())
                sectionData.readBytes(section, 0, section.size)
                if (section.size >= 12) onSection(section)
            }
        })
    }
}
