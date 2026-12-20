package com.vocalload.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor

data class DecodedAudio(
    val interleavedStereo: FloatArray,
    val waveformPeaks: FloatArray,
)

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
        onProgress: (Float, Long?) -> Unit,
    ): FloatArray {
        require(model.vocals.isFile && model.vocals.length() > 0L) {
            "The separation model is missing or empty."
        }
        val progressTracker = SeparationProgressTracker()
        // 2 threads measured fastest and coolest; 4 caused contention on
        // the C11's Cortex-A53 cores (see v23-fix/plan.md).
        val result = separator.separate(
            model.vocals.absolutePath,
            decoded.interleavedStereo,
            SEPARATION_THREADS,
            USE_NNAPI,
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
        interleavedStereo: FloatArray,
        numThreads: Int,
        useNnapi: Boolean,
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
