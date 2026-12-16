package com.vocalload.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class PlatformVideoMuxer(contextCacheDir: File) {
    private val outputDirectory = File(contextCacheDir, "exports")

    fun replaceAudio(video: File, vocalWav: File): File {
        require(video.isFile && vocalWav.isFile) {
            "The source video or separated vocal audio is missing."
        }
        val wavInfo = readWavInfo(vocalWav)
        outputDirectory.mkdirs()
        val encodedAudio = File(outputDirectory, "Vocalload-vocal-audio.m4a")
        val output = File(outputDirectory, "Vocalload-vocal-platform.mp4")
        encodeAac(vocalWav, wavInfo, encodedAudio)
        try {
            muxVideoAndAudio(video, encodedAudio, wavInfo, output)
            validateOutput(output)
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            encodedAudio.delete()
        }
    }

    private fun encodeAac(input: File, wav: WavInfo, output: File) {
        output.delete()
        val codec = MediaCodec.createEncoderByType(AAC_MIME)
        var muxer: MediaMuxer? = null
        var codecStarted = false
        var muxerStarted = false
        var success = false
        try {
            val activeMuxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            val format = MediaFormat.createAudioFormat(AAC_MIME, wav.sampleRate, wav.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_BYTES)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            codecStarted = true

            var trackIndex = -1
            var inputEnded = false
            var outputEnded = false
            var pcmBytesQueued = 0L
            var pcmBytesRead = 0L
            var carry = ByteArray(0)
            val chunk = ByteArray(PCM_CHUNK_BYTES)
            val info = MediaCodec.BufferInfo()
            BufferedInputStream(FileInputStream(input)).use { stream ->
                skipFully(stream, wav.dataOffset)
                while (!outputEnded) {
                    if (!inputEnded) {
                        val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)
                                ?: throw IllegalStateException("Could not read the AAC encoder input.")
                            inputBuffer.clear()
                            val bytesLeft = wav.dataSize - pcmBytesRead
                            val readSize = if (bytesLeft == 0L) -1 else stream.read(
                                chunk,
                                0,
                                minOf(chunk.size.toLong(), inputBuffer.remaining().toLong(), bytesLeft).toInt(),
                            )
                            if (readSize < 0) {
                                require(carry.isEmpty()) { "The vocal WAV audio data is incomplete." }
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    pcmBytesQueued * 1_000_000L / (wav.sampleRate * wav.blockAlign),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else if (readSize > 0) {
                                pcmBytesRead += readSize
                                val combined = carry + chunk.copyOf(readSize)
                                val alignedSize = combined.size - combined.size % wav.blockAlign
                                carry = combined.copyOfRange(alignedSize, combined.size)
                                if (alignedSize == 0) {
                                    codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                                } else {
                                    inputBuffer.put(combined, 0, alignedSize)
                                    codec.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        alignedSize,
                                        pcmBytesQueued * 1_000_000L / (wav.sampleRate * wav.blockAlign),
                                        0,
                                    )
                                    pcmBytesQueued += alignedSize
                                }
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                            }
                        }
                    }

                    when (val outputIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(trackIndex < 0) { "AAC encoder output format changed more than once." }
                            trackIndex = activeMuxer.addTrack(codec.outputFormat)
                            activeMuxer.start()
                            muxerStarted = true
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outputIndex >= 0) {
                            val encoded = codec.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("Could not read encoded vocal audio.")
                            if (info.size > 0) {
                                check(muxerStarted) { "AAC encoder produced data before its output format." }
                                encoded.position(info.offset)
                                encoded.limit(info.offset + info.size)
                                activeMuxer.writeSampleData(trackIndex, encoded, info)
                            }
                            outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
            check(muxerStarted) { "The AAC encoder did not produce an audio track." }
            success = true
        } finally {
            try {
                if (codecStarted) codec.stop()
            } finally {
                try {
                    codec.release()
                } finally {
                    try {
                        if (muxerStarted) muxer?.stop()
                    } finally {
                        muxer?.release()
                        if (!success) output.delete()
                    }
                }
            }
        }
    }

    private fun muxVideoAndAudio(
        video: File,
        encodedAudio: File,
        wav: WavInfo,
        output: File,
    ) {
        output.delete()
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var success = false
        try {
            val activeMuxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            videoExtractor.setDataSource(video.absolutePath)
            audioExtractor.setDataSource(encodedAudio.absolutePath)
            val videoTrack = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("The selected video has no video track.")
            val audioTrack = (0 until audioExtractor.trackCount).firstOrNull {
                audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("AAC encoding did not produce an audio track.")

            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val videoOutputTrack = activeMuxer.addTrack(videoFormat)
            val audioOutputTrack = activeMuxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = ((videoFormat.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                require(rotation % 90 == 0) { "The source video has an unsupported rotation." }
                activeMuxer.setOrientationHint(rotation)
            }
            activeMuxer.start()
            muxerStarted = true
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)

            val durationUs = wav.dataSize * 1_000_000L / (wav.sampleRate * wav.blockAlign)
            val videoStartUs = videoExtractor.sampleTime.coerceAtLeast(0L)
            val audioStartUs = audioExtractor.sampleTime.coerceAtLeast(0L)
            val presentationOriginUs = minOf(videoStartUs, audioStartUs)
            val bufferSize = maxOf(
                DEFAULT_SAMPLE_BUFFER_BYTES,
                videoFormat.integerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 0),
                audioExtractor.getTrackFormat(audioTrack)
                    .integerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 0),
            )
            val buffer = ByteBuffer.allocateDirect(bufferSize)
            val info = MediaCodec.BufferInfo()
            var videoAvailable = videoExtractor.sampleTime >= 0L
            var audioAvailable = audioExtractor.sampleTime >= 0L
            var previousVideoTimeUs = -1L
            var previousAudioTimeUs = -1L
            while (videoAvailable || audioAvailable) {
                val videoTimeUs = if (videoAvailable) {
                    maxOf(videoExtractor.sampleTime - presentationOriginUs, previousVideoTimeUs + 1L)
                } else {
                    Long.MAX_VALUE
                }
                val audioTimeUs = if (audioAvailable) {
                    maxOf(audioExtractor.sampleTime - presentationOriginUs, previousAudioTimeUs + 1L)
                } else {
                    Long.MAX_VALUE
                }
                if (videoAvailable && videoTimeUs <= audioTimeUs) {
                    if (videoTimeUs > durationUs) {
                        videoAvailable = false
                    } else {
                        writeExtractorSample(videoExtractor, activeMuxer, videoOutputTrack, buffer, info, videoTimeUs)
                        previousVideoTimeUs = videoTimeUs
                        videoAvailable = videoExtractor.advance() && videoExtractor.sampleTime >= 0L
                    }
                } else if (audioAvailable) {
                    if (audioTimeUs > durationUs) {
                        audioAvailable = false
                    } else {
                        writeExtractorSample(audioExtractor, activeMuxer, audioOutputTrack, buffer, info, audioTimeUs)
                        previousAudioTimeUs = audioTimeUs
                        audioAvailable = audioExtractor.advance() && audioExtractor.sampleTime >= 0L
                    }
                }
            }
            success = true
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } finally {
                try {
                    muxer?.release()
                } finally {
                    try {
                        videoExtractor.release()
                    } finally {
                        audioExtractor.release()
                        if (!success) output.delete()
                    }
                }
            }
        }
    }

    private fun writeExtractorSample(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        outputTrack: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        presentationTimeUs: Long,
    ) {
        val sampleFlags = extractor.sampleFlags
        check(sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) {
            "Encrypted source video samples cannot be copied."
        }
        check(sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME == 0) {
            "The source video contains incomplete media samples."
        }
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        check(size > 0) { "Could not read a source media sample." }
        val codecFlags = if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
        info.set(0, size, presentationTimeUs, codecFlags)
        buffer.position(0)
        buffer.limit(size)
        muxer.writeSampleData(outputTrack, buffer, info)
    }

    private fun skipFully(stream: BufferedInputStream, byteCount: Long) {
        var remaining = byteCount
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped <= 0L) {
                if (stream.read() < 0) throw IllegalArgumentException("The vocal WAV header is incomplete.")
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private fun readWavInfo(file: File): WavInfo {
        RandomAccessFile(file, "r").use { input ->
            require(input.length() >= 12L) { "The vocal WAV header is incomplete." }
            require(readAscii(input, 4) == "RIFF") { "The vocal audio is not a supported WAV file." }
            input.readInt()
            require(readAscii(input, 4) == "WAVE") { "The vocal audio is not a supported WAV file." }
            var formatCode: Int? = null
            var channels: Int? = null
            var sampleRate: Int? = null
            var blockAlign: Int? = null
            var bitsPerSample: Int? = null
            var dataOffset: Long? = null
            var dataSize: Long? = null
            while (input.filePointer + 8L <= input.length()) {
                val chunkId = readAscii(input, 4)
                val chunkSize = Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()))
                val chunkStart = input.filePointer
                require(chunkSize <= input.length() - chunkStart) { "The vocal WAV contains a truncated chunk." }
                when (chunkId) {
                    "fmt " -> {
                        require(chunkSize >= 16L) { "The vocal WAV format header is incomplete." }
                        formatCode = readLittleEndianShort(input)
                        channels = readLittleEndianShort(input)
                        sampleRate = Integer.reverseBytes(input.readInt())
                        input.readInt()
                        blockAlign = readLittleEndianShort(input)
                        bitsPerSample = readLittleEndianShort(input)
                    }
                    "data" -> {
                        dataOffset = chunkStart
                        dataSize = chunkSize
                    }
                }
                input.seek(chunkStart + chunkSize + (chunkSize and 1L))
            }
            val wavChannels = channels ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
            val wavRate = sampleRate ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
            val wavBlockAlign = blockAlign ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
            val wavDataOffset = dataOffset ?: throw IllegalArgumentException("The vocal WAV has no audio data.")
            val wavDataSize = dataSize ?: throw IllegalArgumentException("The vocal WAV has no audio data.")
            require(formatCode == 1 && bitsPerSample == 16 &&
                wavChannels in 1..2 && wavRate > 0 &&
                wavBlockAlign == wavChannels * BYTES_PER_SAMPLE &&
                wavDataSize > 0L && wavDataSize % wavBlockAlign == 0L
            ) {
                "The WAV format is unsupported by the platform AAC encoder; use FFmpeg instead."
            }
            return WavInfo(wavDataOffset, wavDataSize, wavRate, wavChannels, wavBlockAlign)
        }
    }

    private fun readAscii(input: RandomAccessFile, length: Int): String =
        ByteArray(length).let { bytes ->
            input.readFully(bytes)
            bytes.toString(Charsets.US_ASCII)
        }

    private fun readLittleEndianShort(input: RandomAccessFile): Int {
        val low = input.readUnsignedByte()
        val high = input.readUnsignedByte()
        return low or (high shl 8)
    }

    private fun validateOutput(output: File) {
        check(output.isFile && output.length() > 0L) { "The muxer produced an empty video file." }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(output.absolutePath)
            val videoTracks = (0 until extractor.trackCount).count {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            val audioTracks = (0 until extractor.trackCount).count {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            check(videoTracks == 1 && audioTracks == 1) {
                "The output MP4 must contain exactly one video track and one audio track."
            }
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.integerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private data class WavInfo(
        val dataOffset: Long,
        val dataSize: Long,
        val sampleRate: Int,
        val channels: Int,
        val blockAlign: Int,
    )

    private companion object {
        const val AAC_MIME = "audio/mp4a-latm"
        const val BYTES_PER_SAMPLE = 2
        const val AAC_BIT_RATE = 128_000
        const val PCM_CHUNK_BYTES = 16 * 1024
        const val DEFAULT_SAMPLE_BUFFER_BYTES = 2 * 1024 * 1024
        const val CODEC_TIMEOUT_US = 10_000L
    }
}

