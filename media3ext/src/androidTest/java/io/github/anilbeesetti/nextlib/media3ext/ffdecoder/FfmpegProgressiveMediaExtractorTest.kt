package io.github.anilbeesetti.nextlib.media3ext.ffdecoder

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegProgressiveMediaExtractorTest {
    @Test
    fun exposesVideoFromIvfAndH263From3gp() {
        for ((name, mime) in listOf(
            "vp9.ivf" to MimeTypes.VIDEO_VP9,
            "av1-8bit.ivf" to MimeTypes.VIDEO_AV1,
            "h263.3gp" to MimeTypes.VIDEO_H263,
        )) {
            lateinit var video: Format
            val timestamps = mutableListOf<Long>()
            val track = object : TrackOutput by DiscardingTrackOutput() {
                override fun format(format: Format) { video = format }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    timestamps += timeUs
                }
            }
            readFixture(name, C.TRACK_TYPE_VIDEO, track) { extractor ->
                assertEquals(name, mime, video.sampleMimeType)
                assertTrue(name, video.width > 0 && video.height > 0)
                val position = PositionHolder()
                repeat(2) { assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position)) }
                assertEquals(name, 2, timestamps.size)
                assertEquals(name, 0L, timestamps.first())
                assertTrue(name, timestamps.last() > timestamps.first())
                extractor.seek(0, 0)
                assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
                assertEquals(name, 0L, timestamps.last())
            }
        }
    }

    @Test
    fun normalizesAuPcmWithoutChangingSampleWidth() {
        val formats = listOf(
            2 to C.ENCODING_PCM_8BIT,
            3 to C.ENCODING_PCM_16BIT,
            4 to C.ENCODING_PCM_24BIT,
            5 to C.ENCODING_PCM_32BIT,
            6 to C.ENCODING_PCM_FLOAT,
        )
        for ((auEncoding, pcmEncoding) in formats) {
            val bytesPerSample = minOf(auEncoding - 1, 4)
            val source = ByteArray(bytesPerSample * 2) { (it + 1).toByte() }
            val expected = if (bytesPerSample == 1) {
                byteArrayOf(-127, -126)
            } else {
                source.take(bytesPerSample).reversed().toByteArray() +
                    source.drop(bytesPerSample).reversed().toByteArray()
            }
            val au = ByteBuffer.allocate(24 + source.size)
                .putInt(0x2e736e64) // .snd
                .putInt(24)
                .putInt(source.size)
                .putInt(auEncoding)
                .putInt(8000)
                .putInt(2)
                .put(source)
                .array()
            lateinit var actual: ByteArray
            val track = object : TrackOutput by DiscardingTrackOutput() {
                override fun format(format: Format) {
                    assertEquals(MimeTypes.AUDIO_RAW, format.sampleMimeType)
                    assertEquals(pcmEncoding, format.pcmEncoding)
                    assertEquals(2, format.channelCount)
                }
                override fun sampleData(data: ParsableByteArray, length: Int) {
                    actual = ByteArray(length)
                    data.readBytes(actual, 0, length)
                }
            }
            readMedia("sample.au", au, C.TRACK_TYPE_AUDIO, track) { extractor ->
                val position = PositionHolder()
                assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
                assertEquals(Extractor.RESULT_END_OF_INPUT, extractor.read(position))
            }
            assertArrayEquals(expected, actual)
        }
    }

    @Test
    fun exposesLimitedRangeHdr10HevcMp4() {
        checkHdr10ColorInfo("hevc-hdr10.mp4", C.COLOR_RANGE_LIMITED)
    }

    @Test
    fun exposesFullRangeHdr10HevcMov() {
        checkHdr10ColorInfo("hevc-hdr10-full-range.mov", C.COLOR_RANGE_FULL)
    }

    private fun checkHdr10ColorInfo(name: String, colorRange: Int) {
        lateinit var video: Format
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }
        }
        readFixture(name, C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_H265, video.sampleMimeType)
            assertTrue(video.initializationData.isNotEmpty())
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
            assertEquals(colorRange, color.colorRange)
            assertEquals(C.COLOR_TRANSFER_ST2084, color.colorTransfer)
            val position = PositionHolder()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
            extractor.seek(0, 0)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
        }
    }

    @Test
    fun seeksToThePrecedingKeyframeInMpegTs() = assertMpegTsSeek(
        "seek-long-gop.ts",
        5_300_000L to 4_000_000L,
        8_850_000L to 8_000_000L,
        1_700_000L to 0L,
    )

    @Test
    fun seeksToPrecedingKeyframesMoreThanFourteenSecondsBack() = assertMpegTsSeek(
        "seek-20-second-gop.ts",
        19_000_000L to 0L,
        39_000_000L to 20_000_000L,
        19_000_000L to 0L,
        0L to 0L,
    )

    private fun assertMpegTsSeek(fixture: String, vararg seeks: Pair<Long, Long>) {
        val samples = mutableListOf<Pair<Long, Int>>()
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                samples += timeUs to flags
            }
        }
        readFixture(fixture, C.TRACK_TYPE_VIDEO, track) { extractor ->
            val position = PositionHolder()
            for ((targetUs, keyframeUs) in seeks) {
                samples.clear()
                extractor.seek(0, targetUs)
                assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
                assertEquals("Seek to ${targetUs}us in $fixture", listOf(keyframeUs to C.BUFFER_FLAG_KEY_FRAME), samples)
            }
        }
    }

    @Test
    fun exposesLegacyDolbyVisionProfile4WithHevcFallback() {
        lateinit var video: Format
        lateinit var sample: ByteArray
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }
            override fun sampleData(data: ParsableByteArray, length: Int) {
                sample = ByteArray(length)
                data.readBytes(sample, 0, length)
            }
        }
        readFixture("dolby-vision-profile4.ts", C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, video.sampleMimeType)
            assertEquals("dvhe.04.06", video.codecs)
            assertEquals(MimeTypes.VIDEO_H265, MediaCodecUtil.getAlternativeCodecMimeType(video))
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_RANGE_LIMITED, color.colorRange)
            assertEquals(Format.NO_VALUE, color.colorTransfer)
            assertNull(color.hdrStaticInfo)
            val position = PositionHolder()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
            assertTrue(sample.toList().windowed(3).any { it == listOf<Byte>(0, 0, 1) })
            extractor.seek(0, 0)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
        }
    }

    @Test
    fun exposesDolbyVisionProfile84WithFullRangeHlgFallback() {
        lateinit var video: Format
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }
        }
        readFixture("dolby-vision-profile84.mov", C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, video.sampleMimeType)
            assertEquals("dvhe.08.06", video.codecs)
            assertEquals(MimeTypes.VIDEO_H265, MediaCodecUtil.getAlternativeCodecMimeType(video))
            assertTrue(video.initializationData.isNotEmpty())
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
            assertEquals(C.COLOR_RANGE_FULL, color.colorRange)
            assertEquals(C.COLOR_TRANSFER_HLG, color.colorTransfer)
            assertNull(color.hdrStaticInfo)
            val position = PositionHolder()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
            extractor.seek(0, 0)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
        }
    }

    @Test
    fun exposesDolbyVisionProfile7BaseLayerWithHdr10Metadata() {
        checkDolbyVisionHdr10BaseLayer("dolby-vision-profile7.mkv")
    }

    @Test
    fun exposesDolbyVisionProfile81BaseLayerWithHdr10Metadata() {
        checkDolbyVisionHdr10BaseLayer("dolby-vision-profile81.mkv")
    }

    @Test
    fun exposesDolbyVisionProfile10AsHdr10Av1OnlyWithCompatibleBaseLayer() {
        val name = "dolby-vision-profile10.mkv"
        lateinit var video: Format
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }
        }
        readFixture(name, C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_AV1, video.sampleMimeType)
            assertTrue(video.initializationData.isNotEmpty())
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
            assertEquals(C.COLOR_TRANSFER_ST2084, color.colorTransfer)
            assertEquals(C.COLOR_RANGE_LIMITED, color.colorRange)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(PositionHolder()))
        }

        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val unsupported = assets.open(name).use { it.readBytes() }
        val config = byteArrayOf(0x64, 0x76, 0x76, 0x43, 0x41, 0xed.toByte(), 0x98.toByte(), 1, 0, 0x14, 0x0d)
        val offset = (0..unsupported.size - config.size - 1).single { start ->
            config.indices.all { unsupported[start + it] == config[it] }
        }
        unsupported[offset + config.size] = 0
        assertThrows(java.io.IOException::class.java) {
            readMedia(name, unsupported, C.TRACK_TYPE_VIDEO, track) {}
        }
    }

    @Test
    fun emitsVp9Hdr10PlusAsSupplementalDataForItsOriginalPacket() {
        lateinit var video: Format
        val parts = mutableListOf<Pair<Int, ByteArray>>()
        val sizes = mutableListOf<Int>()
        val sampleFlags = mutableListOf<Int>()
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }

            override fun sampleData(data: ParsableByteArray, length: Int) {
                sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)
            }

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                val bytes = ByteArray(length)
                data.readBytes(bytes, 0, length)
                parts += sampleDataPart to bytes
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                sampleFlags += flags
                sizes += size
            }
        }
        readFixture("vp9-hdr10-plus.webm", C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_VP9, video.sampleMimeType)
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
            assertEquals(C.COLOR_RANGE_LIMITED, color.colorRange)
            assertEquals(C.COLOR_TRANSFER_ST2084, color.colorTransfer)
            assertEquals(25, color.hdrStaticInfo?.size)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(PositionHolder()))
            assertEquals(C.BUFFER_FLAG_KEY_FRAME or C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA, sampleFlags.single())
            assertEquals(
                listOf(
                    TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL,
                    TrackOutput.SAMPLE_DATA_PART_MAIN,
                    TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL,
                ),
                parts.map { it.first },
            )
            val (length, videoSample, metadata) = parts.map { it.second }
            assertEquals(videoSample.size, ByteBuffer.wrap(length).int)
            assertEquals(length.size + videoSample.size + metadata.size, sizes.single())
            assertArrayEquals(byteArrayOf(0xb5.toByte(), 0, 0x3c, 0, 1, 4, 1), metadata.copyOfRange(0, 7))
            assertTrue(metadata.size > 7)

            parts.clear()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(PositionHolder()))
            assertEquals(0, sampleFlags.last() and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA)
            val (part, bytes) = parts.single()
            assertEquals(TrackOutput.SAMPLE_DATA_PART_MAIN, part)
            assertEquals(bytes.size, sizes.last())
        }
    }

    private fun checkDolbyVisionHdr10BaseLayer(name: String) {
        lateinit var video: Format
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { video = format }
        }
        readFixture(name, C.TRACK_TYPE_VIDEO, track) { extractor ->
            assertEquals(MimeTypes.VIDEO_H265, video.sampleMimeType)
            assertTrue(video.initializationData.isNotEmpty())
            val color = checkNotNull(video.colorInfo)
            assertEquals(C.COLOR_SPACE_BT2020, color.colorSpace)
            assertEquals(C.COLOR_RANGE_LIMITED, color.colorRange)
            assertEquals(C.COLOR_TRANSFER_ST2084, color.colorTransfer)
            val staticInfo = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
            staticInfo.put(0)
            for (value in intArrayOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450, 1000, 50, 1000, 400)) {
                staticInfo.putShort(value.toShort())
            }
            assertArrayEquals(staticInfo.array(), color.hdrStaticInfo)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(PositionHolder()))
        }
    }

    @Test
    fun convertsTransportStreamAdtsToRawAac() {
        lateinit var audio: Format
        lateinit var sample: ByteArray
        val timestamps = mutableListOf<Long>()
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun format(format: Format) { audio = format }
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                sample = ByteArray(length)
                data.readBytes(sample, 0, length)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                timestamps += timeUs
            }
        }
        readFixture("aac-adts.ts", C.TRACK_TYPE_AUDIO, track) { extractor ->
            val position = PositionHolder()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
            assertEquals(MimeTypes.AUDIO_AAC, audio.sampleMimeType)
            assertEquals(48000, audio.sampleRate)
            assertArrayEquals(byteArrayOf(0x11, 0x88.toByte()), audio.initializationData.single())
            assertTrue(sample.size > 2)
            assertTrue((sample[0].toInt() and 0xff) != 0xff || (sample[1].toInt() and 0xf0) != 0xf0)
            assertEquals(listOf(0L), timestamps)
            extractor.seek(0, 0)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position))
            assertEquals(listOf(0L, 0L), timestamps)
        }
    }

    @Test
    fun timestampsEveryTrueHdAccessUnitInLacedMatroskaBlocks() {
        val timesUs = mutableListOf<Long>()
        val track = object : TrackOutput by DiscardingTrackOutput() {
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                timesUs += timeUs
            }
        }
        readFixture("truehd-laced.mka", C.TRACK_TYPE_AUDIO, track) { extractor ->
            val position = PositionHolder()
            repeat(360) { assertEquals(Extractor.RESULT_CONTINUE, extractor.read(position)) }
            assertEquals(Extractor.RESULT_END_OF_INPUT, extractor.read(position))
        }
        assertEquals(360, timesUs.size)
        assertEquals(listOf(0L, 833L, 1667L, 2500L), timesUs.take(4))
        assertEquals(100_000L, timesUs[120])
        assertEquals(299_167L, timesUs.last())
        assertTrue(timesUs.zipWithNext().all { (earlier, later) -> earlier < later })
    }

    private fun readFixture(
        name: String,
        trackType: Int,
        track: TrackOutput,
        check: (FfmpegProgressiveMediaExtractor) -> Unit,
    ) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bytes = assets.open(name).use { it.readBytes() }
        readMedia(name, bytes, trackType, track, check)
    }

    private fun readMedia(
        name: String,
        bytes: ByteArray,
        trackType: Int,
        track: TrackOutput,
        check: (FfmpegProgressiveMediaExtractor) -> Unit,
    ) {
        val source = ReopeningDataSource(ByteArrayDataSource(bytes))
        val extractor = FfmpegProgressiveMediaExtractor(source, SubtitleRenderingMode.FFMPEG)
        val uri = Uri.parse("memory:///$name")
        val output = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                assertEquals(trackType, type)
                return track
            }
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) { assertTrue(seekMap.isSeekable) }
        }
        try {
            source.open(DataSpec(uri))
            extractor.init(source, uri, emptyMap(), 0, bytes.size.toLong(), output)
            check(extractor)
        } finally {
            extractor.release()
            source.close()
        }
    }
}
