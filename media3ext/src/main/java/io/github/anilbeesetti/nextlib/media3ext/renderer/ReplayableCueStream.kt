package io.github.anilbeesetti.nextlib.media3ext.renderer

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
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
    private val sourcePeek = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
    private var historyBytes = 0
    private var renderPositionUs = 0L
    private var archiveNeedsIndex = true
    private var lastReadTimeUs = C.TIME_UNSET
    private var endedAtVideoBoundary = false
    private var sidecarSnapshot: List<CuesWithTiming>? = null
    private var sidecarSamples: Iterator<CuesWithTiming>? = null
    private var nextSidecarSample: CuesWithTiming? = null
    private val encoder = CueEncoder()
    private val replaysRawPgs = format.sampleMimeType == MimeTypes.APPLICATION_PGS

    private var completeArchive: List<EmbeddedCueArchive.Sample>? = null

    fun updateArchive(factory: DataSource.Factory?, timingActive: Boolean): Boolean {
        if (completeArchive != null) return false
        val track = format.customData as? EmbeddedCueArchive.Track ?: return false
        if (timingActive && factory != null) track.requestLookup(factory)
        val samples = track.completeSamples() ?: return false
        if (samples.isEmpty()) return false
        completeArchive = samples
        archiveNeedsIndex = true
        return true
    }

    fun canReplayBefore(positionUs: Long): Boolean {
        val firstComplete = completeArchive?.firstOrNull()
        if (firstComplete != null && firstComplete.timeUs <= positionUs) return true
        val track = format.customData as? EmbeddedCueArchive.Track ?: return false
        return track.samplesBefore(positionUs + 1).isNotEmpty()
    }

    val hasSidecarTimeline: Boolean get() = format.customData is SidecarCueTimeline

    fun setRenderPosition(positionUs: Long) {
        renderPositionUs = positionUs
    }

    fun endAtVideoBoundary(): Boolean {
        if (endedAtVideoBoundary) return false
        endedAtVideoBoundary = true
        return true
    }

    fun resetVideoBoundary() {
        endedAtVideoBoundary = false
    }

    fun seekTo(positionUs: Long) {
        sidecarSamples = null
        if (hasSidecarTimeline) return
        archiveNeedsIndex = true
        if (format.customData is EmbeddedCueArchive.Track) replay.clear() else indexHistory(positionUs)
    }

    private fun indexHistory(positionUs: Long, archived: List<EmbeddedCueArchive.Sample> = emptyList()) {
        replay.clear()
        val archivedByTime = archived.groupBy { it.timeUs }
        val historyOutsideArchive = history.filter { sample ->
            archivedByTime[sample.timeUs]?.none { it.data.contentEquals(sample.data) } ?: true
        }
        val byStartTime = (historyOutsideArchive +
            archived.map { Sample(it.timeUs, it.data, it) }).sortedBy { it.timeUs }
        if (replaysRawPgs) {
            // PGS packets can depend on palettes and objects from earlier display sets.
            replay.addAll(byStartTime)
        } else if (format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_MERGE) {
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
        archiveNeedsIndex = true
        lastReadTimeUs = C.TIME_UNSET
        sidecarSamples = null
        sidecarSnapshot = null
        nextSidecarSample = null
        resetVideoBoundary()
    }

    override fun isReady() = replay.isNotEmpty() || completeArchive != null ||
        sidecarSnapshot != null || source.isReady

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (endedAtVideoBoundary && readFlags and SampleStream.FLAG_REQUIRE_FORMAT == 0) {
            buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
            return C.RESULT_BUFFER_READ
        }
        val sidecar = (format.customData as? SidecarCueTimeline)?.cues
        if (sidecar != null) return readSidecar(sidecar, holder, buffer, readFlags)
        val archive = format.customData as? EmbeddedCueArchive.Track
        val complete = completeArchive
        if (archiveNeedsIndex && complete != null) {
            indexHistory(renderPositionUs, complete)
            archiveNeedsIndex = false
        } else if (archiveNeedsIndex && archive != null && readFlags and SampleStream.FLAG_REQUIRE_FORMAT == 0) {
            sourcePeek.clear()
            val result = source.readData(holder, sourcePeek, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)
            if (result == C.RESULT_FORMAT_READ) {
                updateFormat(holder)
                return result
            }
            val beforeUs = when {
                sourcePeek.isEndOfStream -> Long.MAX_VALUE
                result == C.RESULT_BUFFER_READ -> sourcePeek.timeUs
                // While loading, only replay packets known to precede the upstream cursor.
                lastReadTimeUs != C.TIME_UNSET -> lastReadTimeUs
                else -> return result
            }
            indexHistory(renderPositionUs, archive.samplesBefore(beforeUs))
            archiveNeedsIndex = false
        }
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
        if (complete != null && readFlags and SampleStream.FLAG_REQUIRE_FORMAT == 0) {
            buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
            return C.RESULT_BUFFER_READ
        }
        val result = source.readData(holder, buffer, readFlags)
        if (result == C.RESULT_FORMAT_READ) {
            updateFormat(holder)
        }
        if (!hasSidecarTimeline && result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream &&
            readFlags and (SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA) == 0
        ) {
            lastReadTimeUs = buffer.timeUs
            if (replaysRawPgs) return result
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

    private fun updateFormat(holder: FormatHolder) {
        val newFormat = checkNotNull(holder.format)
        if (format != newFormat) {
            completeArchive = null
            clear()
        }
        format = newFormat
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

    private inner class Sample(
        val timeUs: Long,
        val data: ByteArray,
        private val archived: EmbeddedCueArchive.Sample? = null,
    ) {
        private var endTimeUs = C.TIME_UNSET

        fun endTimeUs(): Long {
            archived?.let { return it.endTimeUs(decoder) }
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
