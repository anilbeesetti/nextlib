package io.github.anilbeesetti.nextlib.media3ext.renderer

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.CueEncoder
import androidx.media3.extractor.text.CuesWithTiming

/** Keeps consumed Media3 cue samples available when only the subtitle clock moves backward. */
@UnstableApi
internal class ReplayableCueStream(
    val source: SampleStream,
    private var format: Format,
) : SampleStream by source {
    private val history = ArrayDeque<Sample>()
    private val replay = ArrayDeque<Sample>()
    private val decoder = CueDecoder()
    private var historyBytes = 0
    private var renderPositionUs = 0L
    private var sidecarEnded = false
    private var sidecarSnapshot: List<CuesWithTiming>? = null
    private var sidecarSamples: Iterator<CuesWithTiming>? = null
    private var nextSidecarSample: CuesWithTiming? = null
    private val encoder = CueEncoder()

    val hasSidecarTimeline: Boolean get() = format.customData is SidecarCueTimeline

    fun setRenderPosition(positionUs: Long) {
        renderPositionUs = positionUs
    }

    fun endSidecar(): Boolean {
        if (sidecarEnded) return false
        sidecarEnded = true
        return true
    }

    fun seekTo(positionUs: Long) {
        sidecarSamples = null
        if (hasSidecarTimeline) return
        replay.clear()
        val byStartTime = history.sortedBy { it.timeUs }
        if (format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE) {
            for (sample in byStartTime) {
                if (sample.timeUs >= positionUs || sample.endTimeUs() > positionUs) replay.addLast(sample)
            }
        } else {
            // For replacement cues, only the most recent sample at the target can be active.
            byStartTime.lastOrNull { it.timeUs <= positionUs }?.let(replay::addLast)
            byStartTime.filterTo(replay) { it.timeUs > positionUs }
        }
    }

    fun clear() {
        history.clear()
        replay.clear()
        historyBytes = 0
        sidecarSamples = null
        sidecarSnapshot = null
        nextSidecarSample = null
        sidecarEnded = false
    }

    override fun isReady() = replay.isNotEmpty() || sidecarSnapshot != null || source.isReady

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (sidecarEnded && readFlags and SampleStream.FLAG_REQUIRE_FORMAT == 0) {
            buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
            return C.RESULT_BUFFER_READ
        }
        val sidecar = (format.customData as? SidecarCueTimeline)?.cues
        if (sidecar != null) return readSidecar(sidecar, holder, buffer, readFlags)
        val sample = replay.firstOrNull()
        if (sample != null) {
            if (readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                holder.format = format
                return C.RESULT_FORMAT_READ
            }
            buffer.timeUs = sample.timeUs
            buffer.setFlags(C.BUFFER_FLAG_KEY_FRAME)
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                buffer.ensureSpaceForWrite(sample.data.size)
                checkNotNull(buffer.data).put(sample.data)
            }
            if (readFlags and SampleStream.FLAG_PEEK == 0) replay.removeFirst()
            return C.RESULT_BUFFER_READ
        }
        val result = source.readData(holder, buffer, readFlags)
        if (result == C.RESULT_FORMAT_READ) {
            val newFormat = checkNotNull(holder.format)
            if (format != newFormat) clear()
            format = newFormat
        }
        if (!hasSidecarTimeline && result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream &&
            readFlags and (SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0
        ) {
            val data = checkNotNull(buffer.data).duplicate().apply { flip() }
            val size = data.remaining()
            if (size > MAX_HISTORY_BYTES) {
                clear()
            } else {
                while (historyBytes + size > MAX_HISTORY_BYTES) {
                    historyBytes -= history.removeFirst().data.size
                }
                history.addLast(Sample(buffer.timeUs, ByteArray(size).also { data.get(it) }))
                historyBytes += size
            }
        }
        return result
    }

    private fun readSidecar(
        snapshot: List<CuesWithTiming>,
        holder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
    ): Int {
        if (readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
            holder.format = format
            return C.RESULT_FORMAT_READ
        }
        if (sidecarSamples == null || sidecarSnapshot !== snapshot) {
            val positionUs = renderPositionUs
            val candidates = if (format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE) {
                snapshot.asSequence().filter { it.startTimeUs >= positionUs || it.endTimeUs > positionUs }
            } else {
                val next = snapshot.indexOfFirst { it.startTimeUs > positionUs }.let {
                    if (it == -1) snapshot.size else it
                }
                snapshot.subList((next - 1).coerceAtLeast(0), snapshot.size).asSequence()
            }
            sidecarSnapshot = snapshot
            sidecarSamples = candidates.iterator()
            nextSidecarSample = sidecarSamples?.let { if (it.hasNext()) it.next() else null }
        }
        val cues = nextSidecarSample
        if (cues == null) {
            buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
        } else {
            buffer.timeUs = cues.startTimeUs
            buffer.setFlags(C.BUFFER_FLAG_KEY_FRAME)
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                val data = encoder.encode(cues.cues, cues.durationUs)
                buffer.ensureSpaceForWrite(data.size)
                checkNotNull(buffer.data).put(data)
            }
            if (readFlags and SampleStream.FLAG_PEEK == 0) {
                val remaining = checkNotNull(sidecarSamples)
                nextSidecarSample = if (remaining.hasNext()) remaining.next() else null
            }
        }
        return C.RESULT_BUFFER_READ
    }

    private inner class Sample(val timeUs: Long, val data: ByteArray) {
        private var endTimeUs = C.TIME_UNSET

        fun endTimeUs(): Long {
            if (endTimeUs == C.TIME_UNSET) {
                endTimeUs = decoder.decode(timeUs, data, 0, data.size).endTimeUs
            }
            return endTimeUs
        }
    }

    private companion object {
        // Media3 cue tracks can include large bitmap cues.
        const val MAX_HISTORY_BYTES = 16 * 1024 * 1024
    }
}
