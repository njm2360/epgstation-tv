package com.njm2360.epgstationtv.recorded

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.min

/**
 * 終端なしの読み出しを、終端付きRange要求の連続に分ける
 *
 * TSのシークはPCRの二分探索で1回に3〜5回接続し直す
 * 終端なしのRange要求を途中で閉じると接続を再利用できず、毎回TCPとTLSの接続からやり直しになる
 * 最初の要求を探索幅より少し大きく区切れば、読み終えた接続を次の要求に使い回せる。以降は2倍ずつ広げる
 *
 * upstreamは接続を再利用するもの（OkHttpDataSource）を渡す
 * Content-Rangeから全長が取れない場合は区切らずに素通しする
 *
 * [isRecording]がtrueの間は、終端に達しても読み出しを終えず、ファイルが伸びるのを待って続きを読む
 */
@OptIn(UnstableApi::class)
class ChunkedRangeDataSource(private val upstream: HttpDataSource, private val isRecording: () -> Boolean) : DataSource {

    class Factory(private val upstream: HttpDataSource.Factory, private val isRecording: () -> Boolean) : DataSource.Factory {
        override fun createDataSource() = ChunkedRangeDataSource(upstream.createDataSource(), isRecording)
    }

    private var spec: DataSpec? = null
    private var passthrough = false
    private var position = 0L
    private var end = 0L

    /** [end]が録画の終わった後の全長か */
    private var complete = false
    private var chunkRemaining = 0L
    private var nextChunkSize = FIRST_CHUNK_BYTES

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        passthrough = dataSpec.length != C.LENGTH_UNSET.toLong()
        if (passthrough) return upstream.open(dataSpec)
        spec = dataSpec
        position = dataSpec.position
        nextChunkSize = FIRST_CHUNK_BYTES
        end = Long.MAX_VALUE
        complete = !isRecording()
        try {
            openChunk()
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            // EPGStationは末尾を越えるRangeに416を返す。末尾近くは、録画中の場合は全長を取り直し、録画済みの場合は区切らずに読む
            if (e.responseCode != 416) throw e
            if (!complete) {
                refreshEnd()
                return end - position
            }
            passthrough = true
            return upstream.open(dataSpec)
        }
        val total = totalLength()
        if (total == null) {
            upstream.close()
            passthrough = true
            return upstream.open(dataSpec)
        }
        end = total
        chunkRemaining = min(chunkRemaining, end - position)
        return end - position
    }

    private fun openChunk() {
        val dataSpec = spec!!
        val length = min(nextChunkSize, end - position)
        upstream.open(dataSpec.subrange(position - dataSpec.position, length))
        chunkRemaining = length
        nextChunkSize = min(nextChunkSize * 2, MAX_CHUNK_BYTES)
    }

    /** 今の全長を取り直す。[complete]を先に決めるので、録画の終わりに書かれた分を読み落とさない */
    private fun refreshEnd() {
        complete = !isRecording()
        upstream.close()
        // EPGStation v2は1バイトのRangeに空の本文を返すので2バイトにする
        upstream.open(spec!!.buildUpon().setPosition(0).setLength(2).build())
        end = totalLength() ?: throw IOException("no Content-Range")
        chunkRemaining = 0
    }

    /** Content-Range: bytes <first>-<last>/<total>のtotal */
    private fun totalLength(): Long? = upstream.responseHeaders.entries
        .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
        ?.value?.firstOrNull()?.substringAfterLast('/')?.trim()?.toLongOrNull()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (passthrough) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        while (position >= end) {
            if (complete) return C.RESULT_END_OF_INPUT
            try {
                Thread.sleep(GROWTH_INTERVAL_MS)
            } catch (e: InterruptedException) {
                // シークや終了でLoaderが読み込みを取り消した
                throw InterruptedIOException()
            }
            refreshEnd()
        }
        if (chunkRemaining == 0L) {
            upstream.close()
            openChunk()
        }
        val read = upstream.read(buffer, offset, min(length.toLong(), chunkRemaining).toInt())
        if (read == C.RESULT_END_OF_INPUT) return read
        position += read
        chunkRemaining -= read
        return read
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    companion object {
        /** PCR探索幅（[BroadcastTsExtractorsFactory.TIMESTAMP_SEARCH_BYTES]）より少し大きく */
        const val FIRST_CHUNK_BYTES = 384L * 1024
        const val MAX_CHUNK_BYTES = 16L * 1024 * 1024
        private const val GROWTH_INTERVAL_MS = 500L
    }
}
