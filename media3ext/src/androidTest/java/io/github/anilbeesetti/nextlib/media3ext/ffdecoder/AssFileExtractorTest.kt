package io.github.anilbeesetti.nextlib.media3ext.ffdecoder

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

@UnstableApi
class AssFileExtractorTest {
    @Test fun transformedScriptDeterminesSampleBytesSizeAndDurationAfterASeek() {
        val original = "not an ASS script".encodeToByteArray()
        val replacement = """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Start, End, Text
            Dialogue: 0:00:01.00,0:00:05.00,Да
        """.trimIndent().encodeToByteArray()
        var transformations = 0
        val extractor = AssFileExtractor(format) { bytes ->
            assertArrayEquals(original, bytes)
            transformations++
            replacement
        }
        val output = RecordingOutput()
        extractor.init(output)

        repeat(2) { index ->
            if (index > 0) extractor.seek(0, 0)
            readToEnd(extractor, original)
            assertArrayEquals(replacement, output.sample)
            assertEquals(replacement.size, output.sampleSize)
            assertEquals(5_000_000L, output.durationUs)
        }
        assertEquals(2, transformations)
    }

    @Test fun emptyOrMalformedScriptsHaveNoEvents() {
        listOf(byteArrayOf(), "not an ASS script".encodeToByteArray()).forEach { bytes ->
            val extractor = AssFileExtractor(format)
            val output = RecordingOutput()
            extractor.init(output)

            readToEnd(extractor, bytes)

            assertEquals(0L, output.durationUs)
            assertEquals(bytes.size, output.sampleSize)
        }
    }

    @Test fun rejectsOversizedInputAndTransformedScripts() {
        val extractor = AssFileExtractor(format)
        extractor.init(RecordingOutput())
        val limit = 16 * 1024 * 1024
        val oversized = DefaultExtractorInput({ _, _, _ -> error("Should check length before reading") }, 0, limit + 1L)
        assertThrows(IOException::class.java) { extractor.read(oversized, PositionHolder()) }

        val transformed = AssFileExtractor(format) { ByteArray(limit + 1) }
        transformed.init(RecordingOutput())
        assertThrows(IOException::class.java) { readToEnd(transformed, byteArrayOf(1)) }
    }

    private fun readToEnd(extractor: Extractor, bytes: ByteArray) {
        val input = DefaultExtractorInput(ByteArrayInputStream(bytes)::read, 0, bytes.size.toLong())
        val position = PositionHolder()
        while (extractor.read(input, position) != Extractor.RESULT_END_OF_INPUT) {
            // External ASS consumes a single complete script.
        }
    }

    private val format = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build()

    private class RecordingOutput : ExtractorOutput {
        var sample = byteArrayOf()
        var sampleSize = -1
        var durationUs = -1L

        override fun track(id: Int, type: Int): TrackOutput =
            object : ForwardingTrackOutput(DiscardingTrackOutput()) {
                override fun sampleData(data: ParsableByteArray, length: Int) {
                    sample = ByteArray(length)
                    data.readBytes(sample, 0, length)
                }

                override fun sampleMetadata(
                    timeUs: Long,
                    flags: Int,
                    size: Int,
                    offset: Int,
                    cryptoData: TrackOutput.CryptoData?,
                ) {
                    sampleSize = size
                }
            }

        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { durationUs = seekMap.durationUs }
    }
}
