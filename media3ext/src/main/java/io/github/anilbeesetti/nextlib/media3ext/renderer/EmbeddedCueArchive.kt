package io.github.anilbeesetti.nextlib.media3ext.renderer

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueDecoder
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Retains recently extracted cues before the player discards samples of unselected tracks. */
@UnstableApi
internal class EmbeddedCueArchive(
    private val loadEarlierPackets: ((DataSource.Factory) -> EmbeddedCueArchive?)? = null,
) {
    @Volatile private var earlierPackets: EmbeddedCueArchive? = null
    private var lookupRequested = false
    private var truncated = false

    @Synchronized
    private fun requestLookup(factory: DataSource.Factory) {
        val load = loadEarlierPackets ?: return
        if (lookupRequested) return
        lookupRequested = true
        try {
            lookupExecutor.execute {
                earlierPackets = load(factory)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            lookupRequested = false
        }
    }

    @Synchronized
    fun completeOrNull(): EmbeddedCueArchive? = takeUnless { truncated }

    @Synchronized
    private fun markIncomplete() {
        truncated = true
    }

    @Synchronized
    private fun samplesFor(id: Int): List<Sample> = samples.filter { it.track.id == id }

    private val samples = ArrayDeque<Sample>()
    private var bytes = 0

    @Synchronized
    fun onExtractorSeek() {
        // A seek can skip a clear/replacement cue or a PGS palette update.
        samples.removeAll { sample ->
            if (!sample.track.requiresContiguousSamples) return@removeAll false
            bytes -= sample.data.size
            true
        }
    }

    fun wrap(output: ExtractorOutput): ExtractorOutput = object : ExtractorOutput by output {
        override fun track(id: Int, type: Int): TrackOutput {
            val target = output.track(id, type)
            return if (type == C.TRACK_TYPE_TEXT) CueTrackOutput(id, target) else target
        }
    }

    @Synchronized
    private fun add(track: Track, timeUs: Long, data: ByteArray) {
        if (samples.any { it.track === track && it.timeUs == timeUs && it.data.contentEquals(data) }) return
        while (bytes + data.size > MAX_BYTES || samples.size >= MAX_SAMPLES) {
            truncated = true
            bytes -= samples.removeFirst().data.size
        }
        samples.addLast(Sample(track, timeUs, data))
        bytes += data.size
    }

    private inner class CueTrackOutput(private val id: Int, target: TrackOutput) : ForwardingTrackOutput(target) {
        private var format: Format? = null
        private var track: Track? = null
        private val packet = ByteArrayOutputStream()
        private var packetTooLarge = false

        override fun format(format: Format) {
            if (this.format != format) {
                this.format = format
                val supported = format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES ||
                    format.sampleMimeType == MimeTypes.APPLICATION_PGS
                track = if (supported && format.customData == null) {
                    Track(id, requiresContiguousSamples = format.sampleMimeType == MimeTypes.APPLICATION_PGS ||
                        format.cueReplacementBehavior == Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE)
                } else {
                    null
                }
            }
            super.format(track?.let { format.buildUpon().setCustomData(it).build() } ?: format)
        }

        override fun sampleData(data: ParsableByteArray, length: Int) =
            sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (track != null && sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
                append(data.data, data.position, length)
            }
            super.sampleData(data, length, sampleDataPart)
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int =
            sampleData(input, length, allowEndOfInput, TrackOutput.SAMPLE_DATA_PART_MAIN)

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val reader = if (track != null && sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
                DataReader { buffer, offset, size ->
                    input.read(buffer, offset, size).also { if (it > 0) append(buffer, offset, it) }
                }
            } else {
                input
            }
            return super.sampleData(reader, length, allowEndOfInput, sampleDataPart)
        }

        private fun append(data: ByteArray, offset: Int, length: Int) {
            if (packetTooLarge) return
            if (length > MAX_BYTES - packet.size()) {
                packetTooLarge = true
                packet.reset()
            } else {
                packet.write(data, offset, length)
            }
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val currentTrack = track
            if (currentTrack != null && !packetTooLarge && offset <= packet.size()) {
                val data = packet.toByteArray()
                val sampleEnd = data.size - offset
                packet.reset()
                packet.write(data, sampleEnd, offset)
                if (size in 1..sampleEnd && cryptoData == null) {
                    val payload = if (size == data.size) data else data.copyOfRange(sampleEnd - size, sampleEnd)
                    add(currentTrack, timeUs, payload)
                } else {
                    markIncomplete()
                }
            } else {
                packet.reset()
                if (currentTrack != null) markIncomplete()
            }
            packetTooLarge = false
            super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }

    inner class Track internal constructor(
        internal val id: Int,
        internal val requiresContiguousSamples: Boolean,
    ) {
        fun requestLookup(factory: DataSource.Factory) = this@EmbeddedCueArchive.requestLookup(factory)

        fun completeSamples(): List<Sample>? = earlierPackets?.samplesFor(id)

        fun samplesBefore(timeUs: Long): List<Sample> = synchronized(this@EmbeddedCueArchive) {
            samples.filter { it.track === this && it.timeUs < timeUs }
        }
    }

    class Sample internal constructor(val track: Track, val timeUs: Long, val data: ByteArray) {
        @Volatile
        private var endTimeUs = C.TIME_UNSET

        fun endTimeUs(decoder: CueDecoder): Long {
            if (endTimeUs == C.TIME_UNSET) endTimeUs = decoder.decode(timeUs, data, 0, data.size).endTimeUs
            return endTimeUs
        }
    }

    private companion object {
        val lookupExecutor = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(2)) {
            Thread(it, "Nextlib embedded subtitles").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
        const val MAX_BYTES = 16 * 1024 * 1024
        const val MAX_SAMPLES = 4096
    }
}
