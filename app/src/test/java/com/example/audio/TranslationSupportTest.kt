package com.example.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TranslationSupportTest {

    @Test
    fun `supported languages have unique codes and non-blank labels`() {
        val codes = TranslationLanguages.supported.map { it.code.lowercase() }
        assertEquals(codes.size, codes.toSet().size)
        TranslationLanguages.supported.forEach { lang ->
            assertTrue(lang.shortBadge.isNotBlank())
            assertTrue(lang.englishName.isNotBlank())
            assertTrue(lang.nativeName.isNotBlank())
        }
    }

    @Test
    fun `findByCode resolves exact case-insensitive and fallback defaults`() {
        assertEquals("es-ES", TranslationLanguages.findByCode("es-ES").code)
        assertEquals("fr-FR", TranslationLanguages.findByCode("FR-fr").code)
        assertEquals(TranslationLanguages.DEFAULT_CODE, TranslationLanguages.findByCode("xx-ZZ").code)
    }

    @Test
    fun `isTranslationActive only enables when input and output differ`() {
        assertFalse(TranslationLanguages.isTranslationActive("en-US", "en-US"))
        assertFalse(TranslationLanguages.isTranslationActive("es-ES", "ES-es"))
        assertTrue(TranslationLanguages.isTranslationActive("en-US", "es-ES"))
    }

    @Test
    fun `buildPrompt contains language names codes and trimmed phrase`() {
        val prompt = TranslationTextHelper.buildPrompt(
            text = "  Hello world  ",
            sourceLanguage = TranslationLanguages.findByCode("en-US"),
            targetLanguage = TranslationLanguages.findByCode("es-ES")
        )
        assertTrue(prompt.contains("English (en-US)"))
        assertTrue(prompt.contains("Spanish (es-ES)"))
        assertTrue(prompt.endsWith("Hello world"))
    }

    @Test
    fun `sanitizeTranslationOutput strips quotes and collapses whitespace`() {
        assertEquals("", TranslationTextHelper.sanitizeTranslationOutput("   "))
        assertEquals("Hola mundo", TranslationTextHelper.sanitizeTranslationOutput("\"Hola\n  mundo\""))
        assertEquals("Bonjour tout le monde", TranslationTextHelper.sanitizeTranslationOutput("\u201CBonjour\t tout le monde\u201D"))
        assertEquals("Guten Tag", TranslationTextHelper.sanitizeTranslationOutput("  Guten   Tag  "))
    }

    @Test
    fun `wav parser decodes 16-bit mono pcm16 exactly`() {
        val expected = shortArrayOf(0, 1200, -1200, 32767, -32768, 512)
        val wav = buildWav(sampleRate = 16000, channels = 1, bitsPerSample = 16, audioFormat = 1, pcmSamples = expected)

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertEquals(16000, parsed!!.sampleRateHz)
        assertArrayEquals(expected, parsed.monoSamples)
    }

    @Test
    fun `wav parser downmixes stereo pcm16 to mono average`() {
        val interleaved = shortArrayOf(1000, 3000, -2000, -4000, 100, -100)
        val wav = buildWav(sampleRate = 24000, channels = 2, bitsPerSample = 16, audioFormat = 1, pcmSamples = interleaved)

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertEquals(24000, parsed!!.sampleRateHz)
        assertArrayEquals(shortArrayOf(2000, -3000, 0), parsed.monoSamples)
    }

    @Test
    fun `wav parser skips odd-sized extra metadata chunks before data`() {
        val expected = shortArrayOf(400, 800, -400, -800)
        val wav = buildWav(
            sampleRate = 22050,
            channels = 1,
            bitsPerSample = 16,
            audioFormat = 1,
            pcmSamples = expected,
            extraChunkBytes = byteArrayOf(0x01, 0x02, 0x03) // odd size -> padded to 4 bytes
        )

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertEquals(22050, parsed!!.sampleRateHz)
        assertArrayEquals(expected, parsed.monoSamples)
    }

    @Test
    fun `wav parser rejects invalid truncated and non-pcm payloads`() {
        assertNull(WavPcmParser.parse(ByteArray(0)))
        assertNull(WavPcmParser.parse("NOT_A_WAV_FILE_HEADER_DATA".toByteArray()))
        assertNull(WavPcmParser.parse(buildWav(16000, 1, 8, audioFormat = 7, pcmSamples = shortArrayOf(1, 2)))) // mu-law unsupported
        assertNull(WavPcmParser.parse(buildWav(16000, 1, 24, audioFormat = 1, pcmSamples = shortArrayOf(1, 2, 3)))) // 24-bit unsupported
        assertNull(WavPcmParser.parse(buildWav(16000, 1, 16, audioFormat = 3, pcmSamples = shortArrayOf(1, 2)))) // float must be 32-bit
        val truncated = buildWav(16000, 1, 16, 1, shortArrayOf(10, 20, 30, 40)).copyOf(20)
        assertNull(WavPcmParser.parse(truncated))
    }

    @Test
    fun `wav parser decodes 8-bit pcm and 32-bit ieee float wav payloads`() {
        val pcm8Bytes = byteArrayOf(0, 128.toByte(), 255.toByte())
        val wav8 = buildRawWav(sampleRate = 16000, channels = 1, bitsPerSample = 8, audioFormat = 1, dataBytes = pcm8Bytes)
        val parsed8 = WavPcmParser.parse(wav8)
        assertNotNull(parsed8)
        assertEquals(16000, parsed8!!.sampleRateHz)
        assertArrayEquals(shortArrayOf(-32768, 0, 32512), parsed8.monoSamples)

        val floatBytes = ByteBuffer.allocate(4 * 4).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(-1.0f)
            .putFloat(0.0f)
            .putFloat(0.5f)
            .putFloat(1.5f) // clamped to 1.0f
            .array()
        val wavFloat = buildRawWav(sampleRate = 24000, channels = 1, bitsPerSample = 32, audioFormat = 3, dataBytes = floatBytes)
        val parsedFloat = WavPcmParser.parse(wavFloat)
        assertNotNull(parsedFloat)
        assertEquals(24000, parsedFloat!!.sampleRateHz)
        assertArrayEquals(shortArrayOf(-32767, 0, 16384, 32767), parsedFloat.monoSamples)
    }

    @Test
    fun `wav parser decodes WAVE_FORMAT_EXTENSIBLE for pcm16 and ieee float`() {
        val expected = shortArrayOf(100, -200, 3000, -4000)
        val pcmBytes = ByteBuffer.allocate(expected.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { expected.forEach { putShort(it) } }
            .array()
        val extPcmWav = buildExtensibleWav(
            sampleRate = 22050,
            channels = 1,
            bitsPerSample = 16,
            subFormatTag = 1,
            dataBytes = pcmBytes
        )
        val parsedPcm = WavPcmParser.parse(extPcmWav)
        assertNotNull(parsedPcm)
        assertEquals(22050, parsedPcm!!.sampleRateHz)
        assertArrayEquals(expected, parsedPcm.monoSamples)

        val floatBytes = ByteBuffer.allocate(8 * 4).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(0.5f).putFloat(-0.5f) // frame 0 -> 0.0
            .putFloat(1.0f).putFloat(1.0f)  // frame 1 -> 1.0
            .array()
        val extFloatWav = buildExtensibleWav(
            sampleRate = 48000,
            channels = 2,
            bitsPerSample = 32,
            subFormatTag = 3,
            dataBytes = floatBytes.copyOf(16)
        )
        val parsedFloat = WavPcmParser.parse(extFloatWav)
        assertNotNull(parsedFloat)
        assertEquals(48000, parsedFloat!!.sampleRateHz)
        assertArrayEquals(shortArrayOf(0, 32767), parsedFloat.monoSamples)
    }

    @Test
    fun `wav parser handles streaming placeholder data chunk sizes`() {
        val expected = shortArrayOf(500, -500, 1000, -1000)
        val dataBytes = ByteBuffer.allocate(expected.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { expected.forEach { putShort(it) } }
            .array()

        val zeroSizeWav = buildRawWav(16000, 1, 16, 1, dataBytes, dataSizeOverride = 0)
        val parsedZero = WavPcmParser.parse(zeroSizeWav)
        assertNotNull(parsedZero)
        assertArrayEquals(expected, parsedZero!!.monoSamples)

        val maxSizeWav = buildRawWav(16000, 1, 16, 1, dataBytes, dataSizeOverride = -1) // 0xFFFFFFFF unsigned
        val parsedMax = WavPcmParser.parse(maxSizeWav)
        assertNotNull(parsedMax)
        assertArrayEquals(expected, parsedMax!!.monoSamples)
    }

    @Test
    fun `wav parser describeHeader formats diagnostic info cleanly`() {
        assertEquals("size=5", WavPcmParser.describeHeader(ByteArray(5)))
        val nonRiff = "NOT_A_WAV_FILE_HEADER_DATA".toByteArray()
        assertTrue(WavPcmParser.describeHeader(nonRiff).startsWith("non-RIFF"))
        val valid = buildWav(22050, 2, 16, 1, shortArrayOf(10, 20, 30, 40))
        val desc = WavPcmParser.describeHeader(valid)
        assertTrue(desc.contains("fmt=1"))
        assertTrue(desc.contains("ch=2"))
        assertTrue(desc.contains("rate=22050"))
        assertTrue(desc.contains("bits=16"))
        assertTrue(desc.contains("data=8"))
    }

    @Test
    fun `tts audio decoder decodes pcm16 pcm8 and float32 mono and stereo streams`() {
        val pcm16Stereo = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1000).putShort(3000)
            .putShort(-2000).putShort(-4000)
            .array()
        val decoded16 = TtsAudioDecoder.decodeRawStream(pcm16Stereo, 16000, TtsAudioDecoder.ENCODING_PCM_16BIT, 2)
        assertNotNull(decoded16)
        assertArrayEquals(shortArrayOf(2000, -3000), decoded16!!.monoSamples)

        val pcm8Stereo = byteArrayOf(0, 255.toByte(), 128.toByte(), 128.toByte())
        val decoded8 = TtsAudioDecoder.decodeRawStream(pcm8Stereo, 16000, TtsAudioDecoder.ENCODING_PCM_8BIT, 2)
        assertNotNull(decoded8)
        assertArrayEquals(shortArrayOf(-128, 0), decoded8!!.monoSamples)

        val floatBytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(Float.NaN)
            .putFloat(Float.POSITIVE_INFINITY)
            .putFloat(-2.0f)
            .putFloat(0.25f)
            .array()
        val decodedFloat = TtsAudioDecoder.decodeRawStream(floatBytes, 24000, TtsAudioDecoder.ENCODING_PCM_FLOAT, 1)
        assertNotNull(decodedFloat)
        assertArrayEquals(shortArrayOf(0, 0, -32767, 8192), decodedFloat!!.monoSamples)

        // Reject invalid parameters / unsupported encodings
        assertNull(TtsAudioDecoder.decodeRawStream(ByteArray(0), 16000, TtsAudioDecoder.ENCODING_PCM_16BIT, 1))
        assertNull(TtsAudioDecoder.decodeRawStream(pcm16Stereo, 4000, TtsAudioDecoder.ENCODING_PCM_16BIT, 1))
        assertNull(TtsAudioDecoder.decodeRawStream(pcm16Stereo, 16000, TtsAudioDecoder.ENCODING_PCM_16BIT, 0))
        assertNull(TtsAudioDecoder.decodeRawStream(pcm16Stereo, 16000, 99, 1))
    }

    @Test
    fun `tts audio decoder parses RIFF-wrapped stream bytes and detects silence`() {
        val samples = shortArrayOf(0, 800, -800, 1600)
        val wav = buildWav(22050, 1, 16, 1, samples)
        val parsed = TtsAudioDecoder.decodeCapturedBytes(
            bytes = wav,
            sampleRateHz = 0,
            encoding = 0,
            channelCount = 0
        )
        assertNotNull(parsed)
        assertEquals(22050, parsed!!.sampleRateHz)
        assertArrayEquals(samples, parsed.monoSamples)

        assertFalse(TtsAudioDecoder.hasAudibleAudio(shortArrayOf(0, 0, 2, -3)))
        assertTrue(TtsAudioDecoder.hasAudibleAudio(shortArrayOf(0, 0, 120, 0)))
    }

    @Test
    fun `translated 24kHz wav flows cleanly through downsampler and peer protocol`() {
        val sourceSamples = ShortArray(480) { i -> ((i * 50) % 10000 - 5000).toShort() } // 20ms @ 24kHz
        val wav = buildWav(24000, 1, 16, 1, sourceSamples)

        val parsed = WavPcmParser.parse(wav)!!
        val downsampler = PcmDownsampler(parsed.sampleRateHz, MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ)
        val downsampled = ShortArray(parsed.monoSamples.size)
        val dsCount = downsampler.process(parsed.monoSamples, parsed.monoSamples.size, downsampled)
        assertTrue("Expected ~320 samples at 16kHz, got $dsCount", dsCount in 318..322)

        val packetBytes = ByteArray(MegaphonePeerProtocol.HEADER_SIZE + dsCount * 2)
        val encodedLen = MegaphonePeerProtocol.encodePcm16Into(
            dest = packetBytes,
            samples = downsampled,
            sampleCount = dsCount,
            sequence = 7,
            isMuted = false
        )
        assertEquals(packetBytes.size, encodedLen)

        val decodedPacket = MegaphonePeerProtocol.readNextPacket(ByteArrayInputStream(packetBytes))
        assertNotNull(decodedPacket)
        assertEquals(MegaphonePeerProtocol.TYPE_AUDIO_PCM16, decodedPacket!!.type)
        assertEquals(7, decodedPacket.sequence)
        assertFalse(decodedPacket.isMuted)

        val recovered = ShortArray(dsCount)
        val recoveredCount = MegaphonePeerProtocol.decodePcm16(
            decodedPacket.payload,
            decodedPacket.payloadLength,
            recovered
        )
        assertEquals(dsCount, recoveredCount)
        assertArrayEquals(downsampled.copyOf(dsCount), recovered)
    }

    @Test
    fun `fake translator propagates errors and cancellation cleanly`() = runTest {
        val source = TranslationLanguages.findByCode("en-US")
        val target = TranslationLanguages.findByCode("es-ES")

        val failingTranslator = object : VoiceTranslator {
            override suspend fun translate(
                text: String,
                sourceLanguage: VoiceLanguage,
                targetLanguage: VoiceLanguage
            ): String = throw IllegalStateException("HTTP 403 App Check failed")
        }

        var caughtMessage: String? = null
        try {
            failingTranslator.translate("Hello", source, target)
        } catch (e: IllegalStateException) {
            caughtMessage = e.message
        }
        assertEquals("HTTP 403 App Check failed", caughtMessage)

        val cancellingTranslator = object : VoiceTranslator {
            override suspend fun translate(
                text: String,
                sourceLanguage: VoiceLanguage,
                targetLanguage: VoiceLanguage
            ): String = throw CancellationException("Cancelled")
        }

        var cancelled = false
        try {
            cancellingTranslator.translate("Hello", source, target)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `pcm bytes converter round-trips little-endian pcm16 samples accurately`() {
        val original = shortArrayOf(0, 1, -1, 12345, -12345, Short.MAX_VALUE, Short.MIN_VALUE)
        val encoded = PcmBytesConverter.shortsToLittleEndianBytes(original)
        assertEquals(original.size * 2, encoded.size)
        val decoded = PcmBytesConverter.littleEndianBytesToShorts(encoded)
        assertArrayEquals(original, decoded)
    }

    @Test
    fun `pcm bytes converter handles empty and odd-length trailing byte safely`() {
        assertEquals(0, PcmBytesConverter.littleEndianBytesToShorts(ByteArray(0)).size)
        val decoded = PcmBytesConverter.littleEndianBytesToShorts(byteArrayOf(0x34, 0x12, 0x7F))
        assertArrayEquals(shortArrayOf(0x1234), decoded)
    }

    @Test
    fun `pcm sample rate parser extracts rate from mime type with fallback`() {
        assertEquals(24000, PcmSampleRateParser.parseSampleRate("audio/pcm;rate=24000"))
        assertEquals(16000, PcmSampleRateParser.parseSampleRate("audio/pcm; rate=16000"))
        assertEquals(24000, PcmSampleRateParser.parseSampleRate("audio/pcm"))
        assertEquals(24000, PcmSampleRateParser.parseSampleRate(null))
        assertEquals(24000, PcmSampleRateParser.parseSampleRate("audio/pcm;rate=999999"))
    }

    @Test
    fun `simultaneous system prompt instructs continuous spoken translation only`() {
        val prompt = TranslationTextHelper.buildSimultaneousSystemPrompt(
            sourceLanguage = TranslationLanguages.findByCode("en-US"),
            targetLanguage = TranslationLanguages.findByCode("es-ES")
        )
        assertTrue(prompt.contains("simultaneous", ignoreCase = true))
        assertTrue(prompt.contains("English (en-US)"))
        assertTrue(prompt.contains("Spanish (es-ES)"))
        assertTrue(prompt.contains("ONLY", ignoreCase = false))
    }

    @Test
    fun `wav pcm encoder round-trips cleanly through wav pcm parser`() {
        val samples = ShortArray(1600) { i -> ((kotlin.math.sin(i * 0.1) * 12000.0).toInt()).toShort() }
        val encoded = WavPcmEncoder.encodeMono16Bit(samples, sampleRateHz = 16000)
        assertEquals(44 + samples.size * 2, encoded.size)

        val parsed = WavPcmParser.parse(encoded)
        assertNotNull(parsed)
        assertEquals(16000, parsed!!.sampleRateHz)
        assertArrayEquals(samples, parsed.monoSamples)
    }

    @Test
    fun `vad chunker ignores silence and emits speech phrase after pause`() {
        val chunker = StreamingVadChunker(
            sampleRateHz = 16000,
            speechRmsThreshold = 0.02f,
            silenceBreakMs = 300,
            minSpeechMs = 200,
            maxPhraseMs = 2000,
            preRollMs = 100
        )
        val silenceFrame = ShortArray(800) { 0 } // 50ms
        val speechFrame = ShortArray(800) { 5000 } // 50ms (~0.15 RMS)

        // Pure silence emits nothing
        repeat(10) {
            assertTrue(chunker.feed(silenceFrame).isEmpty())
        }

        // 300ms speech emits nothing yet (still speaking)
        repeat(6) {
            assertTrue(chunker.feed(speechFrame).isEmpty())
        }

        // 300ms trailing silence triggers emission (includes pre-roll + speech + trailing silence)
        var emitted = emptyList<ShortArray>()
        repeat(6) {
            val out = chunker.feed(silenceFrame)
            if (out.isNotEmpty()) emitted = out
        }
        assertEquals(1, emitted.size)
        assertTrue("Expected >= 10000 samples including pre-roll", emitted[0].size >= 10000)
    }

    @Test
    fun `vad chunker slices continuous nonstop speech at maxPhraseMs`() {
        val chunker = StreamingVadChunker(
            sampleRateHz = 16000,
            speechRmsThreshold = 0.02f,
            silenceBreakMs = 300,
            minSpeechMs = 200,
            maxPhraseMs = 1000,
            preRollMs = 0
        )
        val speechFrame = ShortArray(800) { 5000 } // 50ms
        val emitted = mutableListOf<ShortArray>()
        repeat(25) { // 1.25s continuous speech
            emitted.addAll(chunker.feed(speechFrame))
        }
        assertEquals(1, emitted.size)
        assertEquals(16000, emitted[0].size)
    }

    @Test
    fun `mlkit language mapper supports every language in TranslationLanguages`() {
        TranslationLanguages.supported.forEach { lang ->
            val mapped = MlKitLanguageMapper.toMlKitCode(lang.code)
            assertNotNull("Expected ML Kit code for ${lang.code} (${lang.englishName})", mapped)
            assertTrue("Expected non-blank ML Kit code for ${lang.code}", mapped!!.isNotBlank())
        }
    }

    @Test
    fun `clause segmenter emits on punctuation without duplicating on later partials`() {
        val segmenter = IncrementalClauseSegmenter()
        assertTrue(segmenter.onPartial("Hola", "es-ES").isEmpty())
        assertTrue(segmenter.onPartial("Hola cómo estás", "es-ES").isEmpty())

        val firstEmit = segmenter.onPartial("Hola cómo estás hoy?", "es-ES")
        assertEquals(listOf("Hola cómo estás hoy?"), firstEmit)

        // Subsequent partial repeats earlier words (with minor accent revision) and continues
        val secondPartial = segmenter.onPartial("Hola como estás hoy estoy muy bien", "es-ES")
        assertTrue(secondPartial.isEmpty())

        val finalEmit = segmenter.onFinal("Hola como estás hoy estoy muy bien gracias", "es-ES")
        assertEquals(listOf("estoy muy bien gracias"), finalEmit)
    }

    @Test
    fun `clause segmenter splits long nonstop speech with lookahead word`() {
        val segmenter = IncrementalClauseSegmenter(minWordsForBreak = 5)
        val emitted = segmenter.onPartial("one two three four five six seven", "en-US")
        assertEquals(listOf("one two three four five"), emitted)

        val tail = segmenter.onFinal("one two three four five six seven eight", "en-US")
        assertEquals(listOf("six seven eight"), tail)
    }

    @Test
    fun `clause segmenter falls back to last partial when final text is blank`() {
        val segmenter = IncrementalClauseSegmenter()
        segmenter.onPartial("Good morning everyone", "en-US")
        val tail = segmenter.onFinal("", "en-US")
        assertEquals(listOf("Good morning everyone"), tail)
    }

    @Test
    fun `clause segmenter handles CJK punctuation and nonstop character count`() {
        val segmenter = IncrementalClauseSegmenter(minCharsForCjkBreak = 6, minCharsForCjkPunctuation = 2)
        val first = segmenter.onPartial("こんにちは。", "ja-JP")
        assertEquals(listOf("こんにちは。"), first)

        val second = segmenter.onPartial("こんにちは。今日はとてもいい天気ですね本当に", "ja-JP")
        assertEquals(listOf("今日はとても", "いい天気です"), second)

        val tail = segmenter.onFinal("こんにちは。今日はとてもいい天気ですね本当に", "ja-JP")
        assertEquals(listOf("ね本当に"), tail)
    }

    @Test
    fun `clause segmenter ignores lone punctuation and shorter ASR resets`() {
        val segmenter = IncrementalClauseSegmenter()
        assertEquals(listOf("Hello there,"), segmenter.onPartial("Hello there,", "en-US"))
        // Sudden shorter reset should not duplicate already emitted words
        assertTrue(segmenter.onPartial("Hello", "en-US").isEmpty())
        assertTrue(segmenter.onFinal("...", "en-US").isEmpty())
    }

    private fun buildWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        pcmSamples: ShortArray,
        extraChunkBytes: ByteArray? = null
    ): ByteArray {
        val dataBytes = ByteBuffer.allocate(pcmSamples.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { pcmSamples.forEach { putShort(it) } }
            .array()

        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)

        val out = ByteArrayOutputStream()
        fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) = out.write(
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        )
        fun writeShortLE(v: Int) = out.write(
            ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        )

        val extraPaddedLen = if (extraChunkBytes != null) {
            8 + extraChunkBytes.size + (extraChunkBytes.size and 1)
        } else {
            0
        }
        val riffChunkSize = 4 + (8 + 16) + extraPaddedLen + (8 + dataBytes.size)

        writeAscii("RIFF")
        writeIntLE(riffChunkSize)
        writeAscii("WAVE")

        writeAscii("fmt ")
        writeIntLE(16)
        writeShortLE(audioFormat)
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(blockAlign)
        writeShortLE(bitsPerSample)

        if (extraChunkBytes != null) {
            writeAscii("JUNK")
            writeIntLE(extraChunkBytes.size)
            out.write(extraChunkBytes)
            if ((extraChunkBytes.size and 1) == 1) out.write(0)
        }

        writeAscii("data")
        writeIntLE(dataBytes.size)
        out.write(dataBytes)

        return out.toByteArray()
    }

    private fun buildRawWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        dataBytes: ByteArray,
        dataSizeOverride: Int? = null
    ): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val out = ByteArrayOutputStream()
        fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) = out.write(
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        )
        fun writeShortLE(v: Int) = out.write(
            ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        )

        val riffChunkSize = 4 + (8 + 16) + (8 + dataBytes.size)
        writeAscii("RIFF")
        writeIntLE(riffChunkSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(16)
        writeShortLE(audioFormat)
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(blockAlign)
        writeShortLE(bitsPerSample)
        writeAscii("data")
        writeIntLE(dataSizeOverride ?: dataBytes.size)
        out.write(dataBytes)
        return out.toByteArray()
    }

    private fun buildExtensibleWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        subFormatTag: Int,
        dataBytes: ByteArray
    ): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val out = ByteArrayOutputStream()
        fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) = out.write(
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        )
        fun writeShortLE(v: Int) = out.write(
            ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        )

        val fmtChunkSize = 40
        val riffChunkSize = 4 + (8 + fmtChunkSize) + (8 + dataBytes.size)
        writeAscii("RIFF")
        writeIntLE(riffChunkSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(fmtChunkSize)
        writeShortLE(0xFFFE) // WAVE_FORMAT_EXTENSIBLE
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(blockAlign)
        writeShortLE(bitsPerSample)
        writeShortLE(22) // cbSize
        writeShortLE(bitsPerSample) // wValidBitsPerSample
        writeIntLE(0) // dwChannelMask
        // SubFormat GUID (first 2 bytes little-endian = subFormatTag)
        writeShortLE(subFormatTag)
        out.write(ByteArray(14))
        writeAscii("data")
        writeIntLE(dataBytes.size)
        out.write(dataBytes)
        return out.toByteArray()
    }
}
