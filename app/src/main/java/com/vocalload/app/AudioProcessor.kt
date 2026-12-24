package com.vocalload.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor

data class DecodedAudio(
    val interleavedStereo: FloatArray,
    val waveformPeaks: FloatArray,
)

enum class QualityMode(val nativeMode: Int, val label: String) {
    /** v3.1: mono (mid channel) MRX p3/b2 + spectral subtraction
     *  beta=1.25, 0.5 s chunk overlap. ~2x faster/cooler than v3.0
     *  Fast on desktop test; voice is centred in most songs. */
    FAST(0, "Fast"),

    /** MRX p6/b5 + spectral subtraction beta=1.5: music most removed. */
    HIGH(1, "High"),

    /** Ensemble (MRX+Spleeter) + spectral subtraction beta=1.0:
     *  best balance of voice clarity and music removal, slowest. */
    BALANCED(3, "Balanced"),
    ;

    val isHigh: Boolean get() = this != FAST
    /** v3.5: every mode carries Spleeter for the singing rescue —
     *  MRX alone deletes sung vocals (speech model). One extra
     *  ~19 MiB model download on first use. */
    val needsSpleeter: Boolean get() = true
}

data class DecodedFile(val frameCount: Long, val waveformPeaks: FloatArray)

class AudioProcessor {
    fun decodeToStereo44k(input: File): DecodedAudio {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var codecStarted = false
        try {
            extractor.setDataSource(input.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("The selected file has no audio track.")
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("The selected audio format is not supported.")
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            codecStarted = true

            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val decoded = FloatBuilder()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false

            while (!outputEnded) {
                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val buffer = codec.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("Could not read the audio decoder input.")
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outputIndex >= 0) {
                        if (info.size > 0) {
                            val output = codec.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("Could not read decoded audio.")
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            appendPcm(output.slice().order(ByteOrder.LITTLE_ENDIAN), pcmEncoding, decoded)
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }

            require(
                pcmEncoding == AudioFormat.ENCODING_PCM_16BIT ||
                    pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT ||
                    pcmEncoding == AudioFormat.ENCODING_PCM_8BIT,
            ) { "This audio decoder returned an unsupported PCM format." }
            val samplesPerFrame = channelCount.coerceAtLeast(1)
            val frameCount = decoded.size / samplesPerFrame
            require(frameCount > 0) { "The selected file contains no decoded audio." }
            require(sampleRate > 0) { "The audio sample rate could not be determined." }
            val targetFrames = floor(frameCount.toDouble() * TARGET_RATE / sampleRate).toInt()
            require(targetFrames > 0) { "The decoded audio is too short to process." }
            val stereo = FloatArray(targetFrames * 2)

            for (frame in 0 until targetFrames) {
                val sourcePosition = frame.toDouble() * sampleRate / TARGET_RATE
                val sourceFrame = sourcePosition.toInt().coerceAtMost(frameCount - 1)
                val nextFrame = (sourceFrame + 1).coerceAtMost(frameCount - 1)
                val mix = (sourcePosition - sourceFrame).toFloat()
                val left = interpolatedChannel(decoded, sourceFrame, nextFrame, mix, 0, samplesPerFrame)
                val right = if (samplesPerFrame > 1) {
                    interpolatedChannel(decoded, sourceFrame, nextFrame, mix, 1, samplesPerFrame)
                } else {
                    left
                }
                stereo[frame * 2] = left
                stereo[frame * 2 + 1] = right
            }
            return DecodedAudio(stereo, calculatePeaks(stereo, WAVEFORM_BARS))
        } finally {
            try {
                if (codecStarted) codec?.stop()
            } finally {
                codec?.release()
                extractor.release()
            }
        }
    }

    fun separate(
        model: SeparationModel,
        decoded: DecodedAudio,
        mode: QualityMode = QualityMode.FAST,
        onProgress: (Float, Long?) -> Unit,
    ): FloatArray {
        require(model.vocals.isFile && model.vocals.length() > 0L) {
            "The separation model is missing or empty."
        }
        require(!mode.needsSpleeter || (model.spleeter?.isFile == true && model.spleeter.length() > 0L)) {
            "The singing model is missing or empty."
        }
        val progressTracker = SeparationProgressTracker()
        // ORT intra-op threads per channel (channels run in parallel
        // in native code). 2 was fastest/coolest for Spleeter on the
        // C11; MRX on-device tuning still owed.
        val result = separator.separate(
            model.vocals.absolutePath,
            if (mode.needsSpleeter) model.spleeter?.absolutePath else null,
            decoded.interleavedStereo,
            SEPARATION_THREADS,
            USE_NNAPI,
            mode.nativeMode,
            object : SeparationProgress {
                override fun onProgress(completed: Int, total: Int) {
                    if (total > 0) {
                        val estimate = progressTracker.update(completed, total)
                        onProgress(estimate.progress, estimate.etaSeconds)
                    }
                }
            },
        )
        require(result.isNotEmpty() && result.size % 2 == 0) {
            "The separation model returned an invalid vocal track."
        }
        return result
    }

    /** Cancels an in-progress separation (back button). Native code
     *  checks the flag per block and throws CancellationException. */
    fun cancelSeparation() {
        separator.cancel()
    }

    private val separator = NativeSeparator()


    /**
     * v2.4 long-video path: decode + resample streaming to a raw float
     * file (stereo 44.1 kHz), flushing every ~30 s so a 20-minute video
     * never holds whole audio in RAM.
     */
    fun decodeToRawFile(input: File, rawOut: File): DecodedFile {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var codecStarted = false
        try {
            extractor.setDataSource(input.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("The selected file has no audio track.")
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("The selected audio format is not supported.")
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start(); codecStarted = true
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val decoded = FloatBuilder()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false; var outputEnded = false
            var sourceOffset = 0L          // source frames already flushed
            var targetWritten = 0L         // 44.1k frames written
            val secondPeaks = ArrayList<Float>()
            var peakInSecond = 0f; var framesInSecond = 0
            val out = FileOutputStream(rawOut).buffered()
            val writeBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            fun writeFrame(l: Float, r: Float) {
                if (writeBuf.remaining() < 8) { out.write(writeBuf.array(), 0, writeBuf.position()); writeBuf.clear() }
                writeBuf.putFloat(l); writeBuf.putFloat(r)
                peakInSecond = maxOf(peakInSecond, abs(l), abs(r))
                if (++framesInSecond >= TARGET_RATE) { secondPeaks.add(peakInSecond); peakInSecond = 0f; framesInSecond = 0 }
                targetWritten++
            }
            fun flush(final: Boolean) {
                val channels = channelCount.coerceAtLeast(1)
                val frames = decoded.size / channels
                if (frames == 0) return
                // Produce every target frame whose source position lies in
                // this segment (keep last source frame as carry unless final).
                val usableEnd = if (final) frames else frames - 1
                while (true) {
                    val pos = targetWritten.toDouble() * sampleRate / TARGET_RATE - sourceOffset
                    if (pos >= usableEnd) break
                    val sf = pos.toInt().coerceIn(0, frames - 1)
                    val nf = (sf + 1).coerceAtMost(frames - 1)
                    val mix = (pos - sf).toFloat()
                    val l = interpolatedChannel(decoded, sf, nf, mix, 0, channels)
                    val r = if (channels > 1) interpolatedChannel(decoded, sf, nf, mix, 1, channels) else l
                    writeFrame(l, r)
                }
                if (!final && frames > 1) {
                    // Keep only the last source frame as carry.
                    val keep = FloatArray(channels) { decoded[(frames - 1) * channels + it] }
                    decoded.clear(); keep.forEach { decoded.add(it) }
                    sourceOffset += frames - 1
                }
            }
            while (!outputEnded) {
                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val buffer = codec.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("Could not read the audio decoder input.")
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outputIndex >= 0) {
                        if (info.size > 0) {
                            val output = codec.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("Could not read decoded audio.")
                            output.position(info.offset); output.limit(info.offset + info.size)
                            appendPcm(output.slice().order(ByteOrder.LITTLE_ENDIAN), pcmEncoding, decoded)
                            if (decoded.size > sampleRate * channelCount.coerceAtLeast(1) * 30) flush(false)
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            flush(true)
            if (writeBuf.position() > 0) out.write(writeBuf.array(), 0, writeBuf.position())
            out.close()
            require(targetWritten > 0) { "The selected file contains no decoded audio." }
            if (framesInSecond > 0) secondPeaks.add(peakInSecond)
            val peaks = FloatArray(WAVEFORM_BARS) { bar ->
                val start = bar * secondPeaks.size / WAVEFORM_BARS
                val end = ((bar + 1) * secondPeaks.size / WAVEFORM_BARS).coerceAtLeast(start + 1).coerceAtMost(secondPeaks.size)
                var peak = 0f
                for (i in start until end) peak = maxOf(peak, secondPeaks[i])
                peak
            }
            return DecodedFile(targetWritten, peaks)
        } finally {
            try { if (codecStarted) codec?.stop() } finally { codec?.release(); extractor.release() }
        }
    }

    /**
     * v2.4: separate in 2-minute cores with 2 s context each side
     * (context trimmed after separation, so no seams), streaming WAV
     * out. Constant memory for 20-minute videos. Also writes before.wav.
     */
    fun separateChunked(
        model: SeparationModel,
        raw: File,
        frameCount: Long,
        vocalsOut: File,
        beforeOut: File,
        mode: QualityMode = QualityMode.FAST,
        onProgress: (Float, Long?) -> Unit,
    ) {
        require(model.vocals.isFile && model.vocals.length() > 0L) { "The separation model is missing or empty." }
        require(!mode.needsSpleeter || (model.spleeter?.isFile == true && model.spleeter.length() > 0L)) {
            "The singing model is missing or empty."
        }
        writeWavFromRaw(raw, frameCount, beforeOut)
        val core = CHUNK_SECONDS * TARGET_RATE.toLong()
        val context = CONTEXT_SECONDS * TARGET_RATE.toLong()
        val tracker = SeparationProgressTracker()
        val enhancer = VocalEnhancer(mode)
        FileOutputStream(vocalsOut).buffered().use { stream ->
            stream.write(wavHeader(frameCount))
            var start = 0L
            while (start < frameCount) {
                val end = minOf(start + core, frameCount)
                val segStart = maxOf(0L, start - context)
                val segEnd = minOf(frameCount, end + context)
                val segment = readRawSegment(raw, segStart, segEnd)
                val separated = separator.separate(
                    model.vocals.absolutePath,
                    if (mode.needsSpleeter) model.spleeter?.absolutePath else null,
                    segment, SEPARATION_THREADS, USE_NNAPI,
                    mode.nativeMode,
                    object : SeparationProgress {
                        override fun onProgress(completed: Int, total: Int) {
                            if (total > 0) {
                                val within = completed.toFloat() / total
                                val overall = (start + within * (end - start)) / frameCount.toFloat()
                                val estimate = tracker.update((overall * 1000).toInt(), 1000)
                                onProgress(overall.coerceIn(0f, 1f), estimate.etaSeconds)
                            }
                        }
                    },
                )
                val trimStart = (start - segStart).toInt()
                val trimFrames = (end - start).toInt()
                val trimmed = separated.copyOfRange(trimStart * 2, (trimStart + trimFrames) * 2)
                enhancer.process(trimmed)
                writePcm16(stream, trimmed, 0, trimmed.size)
                start = end
            }
        }
        onProgress(1f, null)
    }

    private fun readRawSegment(raw: File, fromFrame: Long, toFrame: Long): FloatArray {
        val frames = (toFrame - fromFrame).toInt()
        val result = FloatArray(frames * 2)
        RandomAccessFile(raw, "r").use { raf ->
            raf.seek(fromFrame * 8)
            val bytes = ByteArray(frames * 8)
            raf.readFully(bytes)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
        }
        return result
    }

    private fun wavHeader(frameCount: Long): ByteArray {
        val dataSize = frameCount * 4
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt((36 + dataSize).toInt())
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16); putShort(1); putShort(2)
            putInt(TARGET_RATE); putInt(TARGET_RATE * 4); putShort(4); putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(dataSize.toInt())
        }.array()
    }

    private fun writePcm16(stream: java.io.OutputStream, samples: FloatArray, offset: Int, count: Int) {
        val pcm = ByteBuffer.allocate(16 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        for (i in offset until offset + count) {
            if (pcm.remaining() < 2) { stream.write(pcm.array(), 0, pcm.position()); pcm.clear() }
            pcm.putShort((samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        }
        if (pcm.position() > 0) stream.write(pcm.array(), 0, pcm.position())
    }

    private fun writeWavFromRaw(raw: File, frameCount: Long, output: File) {
        FileOutputStream(output).buffered().use { stream ->
            stream.write(wavHeader(frameCount))
            var start = 0L
            val step = 60L * TARGET_RATE
            while (start < frameCount) {
                val end = minOf(start + step, frameCount)
                val segment = readRawSegment(raw, start, end)
                writePcm16(stream, segment, 0, segment.size)
                start = end
            }
        }
    }

    fun writeWav(samples: FloatArray, output: File) {
        require(samples.isNotEmpty() && samples.size % 2 == 0) {
            "The separated vocal track is empty or invalid."
        }
        val dataSize = samples.size * 2
        FileOutputStream(output).use { stream ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataSize)
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(2)
                putInt(TARGET_RATE)
                putInt(TARGET_RATE * 2 * 2)
                putShort(4)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }
            stream.write(header.array())
            val pcm = ByteBuffer.allocate(16 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) {
                if (pcm.remaining() < 2) {
                    stream.write(pcm.array(), 0, pcm.position())
                    pcm.clear()
                }
                val value = (sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
                pcm.putShort(value)
            }
            if (pcm.position() > 0) stream.write(pcm.array(), 0, pcm.position())
        }
    }

    private fun appendPcm(buffer: ByteBuffer, encoding: Int, output: FloatBuilder) {
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> while (buffer.remaining() >= 2) {
                output.add(buffer.short / 32768f)
            }
            AudioFormat.ENCODING_PCM_FLOAT -> while (buffer.remaining() >= 4) {
                output.add(buffer.float.coerceIn(-1f, 1f))
            }
            AudioFormat.ENCODING_PCM_8BIT -> while (buffer.hasRemaining()) {
                output.add(((buffer.get().toInt() and 0xff) - 128) / 128f)
            }
            else -> throw IllegalArgumentException("This audio decoder returned an unsupported PCM format.")
        }
    }

    private fun interpolatedChannel(
        samples: FloatBuilder,
        firstFrame: Int,
        secondFrame: Int,
        fraction: Float,
        channel: Int,
        channels: Int,
    ): Float {
        val first = samples[firstFrame * channels + channel]
        val second = samples[secondFrame * channels + channel]
        return first + (second - first) * fraction
    }

    private fun calculatePeaks(samples: FloatArray, bars: Int): FloatArray {
        val frames = samples.size / 2
        return FloatArray(bars) { bar ->
            val start = bar * frames / bars
            val end = ((bar + 1) * frames / bars).coerceAtLeast(start + 1).coerceAtMost(frames)
            var peak = 0f
            for (frame in start until end) {
                peak = maxOf(peak, abs(samples[frame * 2]), abs(samples[frame * 2 + 1]))
            }
            peak
        }
    }

    private class FloatBuilder {
        private var values = FloatArray(4096)
        var size = 0
            private set

        operator fun get(index: Int): Float = values[index]

        fun clear() { size = 0 }

        fun add(value: Float) {
            if (size == values.size) values = values.copyOf(values.size * 2)
            values[size++] = value
        }
    }

    private companion object {
        const val TARGET_RATE = 44_100
        const val WAVEFORM_BARS = 72
        const val SEPARATION_THREADS = 2
        // NNAPI on Helio G35 is expected to fall back to CPU with copy
        // overhead; keep off unless an on-device A/B proves it faster.
        const val USE_NNAPI = false
        const val CHUNK_SECONDS = 120L
        const val CONTEXT_SECONDS = 2L
    }
}

internal interface SeparationProgress {
    fun onProgress(completed: Int, total: Int)
}

internal data class SeparationProgressEstimate(
    val progress: Float,
    val etaSeconds: Long?,
)

internal class SeparationProgressTracker {
    private val startedAtMs = SystemClock.elapsedRealtime()
    private var lastProgress = 0f
    private var smoothedEtaSeconds: Double? = null

    fun update(completed: Int, total: Int): SeparationProgressEstimate {
        if (total <= 0) return SeparationProgressEstimate(lastProgress, null)
        lastProgress = maxOf(
            lastProgress,
            (completed.toFloat() / total).coerceIn(0f, 1f),
        )
        if (lastProgress >= 1f || completed < 2) {
            return SeparationProgressEstimate(lastProgress, null)
        }

        val elapsedSeconds = (SystemClock.elapsedRealtime() - startedAtMs) / 1_000.0
        if (elapsedSeconds < 3.0 || lastProgress < 0.05f) {
            return SeparationProgressEstimate(lastProgress, null)
        }
        val measuredEta = elapsedSeconds * (1.0 - lastProgress) / lastProgress
        smoothedEtaSeconds = smoothedEtaSeconds?.let { it * 0.7 + measuredEta * 0.3 }
            ?: measuredEta
        return SeparationProgressEstimate(
            lastProgress,
            smoothedEtaSeconds?.toLong()?.coerceAtLeast(0L),
        )
    }
}

private class NativeSeparator {
    external fun separate(
        modelPath: String,
        spleeterPath: String?,
        interleavedStereo: FloatArray,
        numThreads: Int,
        useNnapi: Boolean,
        mode: Int,
        callback: SeparationProgress,
    ): FloatArray

    external fun cancel()

    companion object {
        init {
            // libonnxruntime.so ships inside the sherpa AAR and is loaded
            // by dlopen from native code; no sherpa C API needed anymore.
            System.loadLibrary("vocalload_sep")
        }
    }
}


/**
 * v2.7 enhance + denoise (both modes, stronger in High), kept in
 * v3.0 after MRX separation: 75 Hz high-pass, gap gate/expander
 * (music residue in pauses), presence EQ, de-ess via dynamic HF
 * shelf, soft limiter. Stateful across chunks so no seams.
 */
class VocalEnhancer(private val mode: QualityMode) {
    private class Biquad(private val b0: Float, private val b1: Float, private val b2: Float,
                         private val a1: Float, private val a2: Float) {
        private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f
        fun process(x: Float): Float {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y; return y
        }
    }
    // RBJ coefficients at 44.1 kHz
    private val hp = Array(2) { Biquad(0.99242f, -1.98484f, 0.99242f, -1.98451f, 0.98517f) } // HP 75Hz Q.707
    private val presence = Array(2) { Biquad(1.0456f, -1.8153f, 0.8158f, -1.8153f, 0.8614f) } // peak 3.5k +2dB
    private val hf = Array(2) { Biquad(0.1351f, -0.2702f, 0.1351f, -1.7227f, 0.7823f) } // HP 6k for de-ess sense
    private var envelope = 0f
    private var gateGain = 1f
    private var hfEnvelope = 0f

    fun process(samples: FloatArray) {
        val high = mode.isHigh
        // v2.9 stronger denoise than v2.8: deeper gap floor and higher
        // thresholds (simulation: gap residue at 0.02 envelope now cut
        // -30.5 dB High / -26 dB Fast; quiet voice at 0.05 still passes
        // at -9.3 / -5.6 dB before makeup). Makeup raised to compensate
        // the stronger mask so voice level does not drop.
        val gateFloor = if (high) 0.03f else 0.05f      // -30.5 / -26 dB in gaps
        val lowThresh = if (high) 0.026f else 0.020f
        val highThresh = if (high) 0.10f else 0.08f
        val makeup = if (high) 1.28f else 1.18f
        var i = 0
        while (i + 1 < samples.size) {
            var l = presence[0].process(hp[0].process(samples[i]))
            var r = presence[1].process(hp[1].process(samples[i + 1]))
            val level = maxOf(kotlin.math.abs(l), kotlin.math.abs(r))
            val coeff = if (level > envelope) 0.02f else 0.0004f // fast attack, slow release
            envelope += coeff * (level - envelope)
            val target = when {
                envelope <= lowThresh -> gateFloor
                envelope >= highThresh -> 1f
                else -> gateFloor + (1f - gateFloor) * (envelope - lowThresh) / (highThresh - lowThresh)
            }
            // v2.8: close faster than open so music tails are cut, voice onsets not clipped
            val gateCoeff = if (target < gateGain) 0.004f else 0.0015f
            gateGain += gateCoeff * (target - gateGain)
            // De-ess: duck HF band when sibilance dominates
            val hfLevel = maxOf(kotlin.math.abs(hf[0].process(l)), kotlin.math.abs(hf[1].process(r)))
            hfEnvelope += (if (hfLevel > hfEnvelope) 0.05f else 0.002f) * (hfLevel - hfEnvelope)
            val deess = if (hfEnvelope > 0.22f) 0.78f else 1f
            l *= gateGain * makeup * deess; r *= gateGain * makeup * deess
            samples[i] = softLimit(l); samples[i + 1] = softLimit(r)
            i += 2
        }
    }
    private fun softLimit(x: Float): Float {
        val a = kotlin.math.abs(x)
        return if (a <= 0.89f) x else kotlin.math.sign(x) * (0.89f + 0.11f * (1f - kotlin.math.exp(-(a - 0.89f) / 0.11f)))
    }
}
