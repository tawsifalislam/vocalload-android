package com.vocalload.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

class PlatformVideoMuxer(contextCacheDir: File) {
    private val outputDirectory = File(contextCacheDir, "exports")

    fun replaceAudio(video: File, vocalWav: File): File {
        require(video.isFile && vocalWav.isFile && vocalWav.length() > WAV_HEADER_BYTES) {
            "The source video or separated vocal audio is missing."
        }
        outputDirectory.mkdirs()
        val encodedAudio = File(outputDirectory, "Vocalload-vocal-audio.m4a")
        val output = File(outputDirectory, "Vocalload-vocal-platform.mp4")
        encodeAac(vocalWav, encodedAudio)
        try {
            muxVideoAndAudio(video, encodedAudio, vocalWav, output)
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            encodedAudio.delete()
        }
    }

    private fun encodeAac(input: File, output: File) {
        output.delete()
        val codec = MediaCodec.createEncoderByType(AAC_MIME)
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var codecStarted = false
        var muxerStarted = false
        var success = false
        try {
            val format = MediaFormat.createAudioFormat(AAC_MIME, SAMPLE_RATE, CHANNEL_COUNT).apply {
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
            var carry = ByteArray(0)
            val chunk = ByteArray(PCM_CHUNK_BYTES)
            val info = MediaCodec.BufferInfo()
            BufferedInputStream(FileInputStream(input)).use { stream ->
                skipFully(stream, WAV_HEADER_BYTES)
                while (!outputEnded) {
                    if (!inputEnded) {
                        val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)
                                ?: throw IllegalStateException("Could not read the AAC encoder input.")
                            inputBuffer.clear()
                            val readSize = stream.read(chunk, 0, minOf(chunk.size, inputBuffer.remaining()))
                            if (readSize < 0) {
                                require(carry.isEmpty()) { "The vocal WAV audio data is incomplete." }
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    pcmBytesQueued * 1_000_000L / (SAMPLE_RATE * CHANNEL_COUNT * BYTES_PER_SAMPLE),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else if (readSize > 0) {
                                val combined = carry + chunk.copyOf(readSize)
                                val alignedSize = combined.size - combined.size % PCM_FRAME_BYTES
                                carry = combined.copyOfRange(alignedSize, combined.size)
                                if (alignedSize == 0) {
                                    codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                                } else {
                                    inputBuffer.put(combined, 0, alignedSize)
                                    codec.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        alignedSize,
                                        pcmBytesQueued * 1_000_000L /
                                            (SAMPLE_RATE * CHANNEL_COUNT * BYTES_PER_SAMPLE),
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
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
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
                                muxer.writeSampleData(trackIndex, encoded, info)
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
            if (codecStarted) codec.stop()
            codec.release()
            if (muxerStarted) muxer.stop()
            muxer.release()
            if (!success) output.delete()
        }
    }

    private fun muxVideoAndAudio(
        video: File,
        encodedAudio: File,
        vocalWav: File,
        output: File,
    ) {
        output.delete()
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var success = false
        try {
            videoExtractor.setDataSource(video.absolutePath)
            audioExtractor.setDataSource(encodedAudio.absolutePath)
            val videoTrack = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("The selected video has no video track.")
            val audioTrack = (0 until audioExtractor.trackCount).firstOrNull {
                audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("AAC encoding did not produce an audio track.")

            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val videoOutputTrack = muxer.addTrack(copiedVideoTrackFormat(videoFormat))
            val audioOutputTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = ((videoFormat.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                require(rotation % 90 == 0) { "The source video has an unsupported rotation." }
                muxer.setOrientationHint(rotation)
            }
            muxer.start()
            muxerStarted = true
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)

            val durationUs = (vocalWav.length() - WAV_HEADER_BYTES) * 1_000_000L /
                (SAMPLE_RATE * CHANNEL_COUNT * BYTES_PER_SAMPLE)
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
            while (videoAvailable || audioAvailable) {
                val videoTimeUs = if (videoAvailable) {
                    videoExtractor.sampleTime - presentationOriginUs
                } else {
                    Long.MAX_VALUE
                }
                val audioTimeUs = if (audioAvailable) {
                    audioExtractor.sampleTime - presentationOriginUs
                } else {
                    Long.MAX_VALUE
                }
                if (videoAvailable && videoTimeUs <= audioTimeUs) {
                    if (videoTimeUs > durationUs) {
                        videoAvailable = false
                    } else {
                        writeExtractorSample(videoExtractor, muxer, videoOutputTrack, buffer, info, videoTimeUs)
                        videoAvailable = videoExtractor.advance() && videoExtractor.sampleTime >= 0L
                    }
                } else if (audioAvailable) {
                    if (audioTimeUs > durationUs) {
                        audioAvailable = false
                    } else {
                        writeExtractorSample(audioExtractor, muxer, audioOutputTrack, buffer, info, audioTimeUs)
                        audioAvailable = audioExtractor.advance() && audioExtractor.sampleTime >= 0L
                    }
                }
            }
            success = true
        } finally {
            if (muxerStarted) muxer.stop()
            muxer.release()
            videoExtractor.release()
            audioExtractor.release()
            if (!success) output.delete()
        }
    }

    private fun copiedVideoTrackFormat(extractorFormat: MediaFormat): MediaFormat {
        val mime = extractorFormat.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("The selected video has no valid video format.")
        val format = MediaFormat.createVideoFormat(
            mime,
            extractorFormat.getInteger(MediaFormat.KEY_WIDTH),
            extractorFormat.getInteger(MediaFormat.KEY_HEIGHT),
        )
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_FRAME_RATE)
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_PROFILE)
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_LEVEL)
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_COLOR_STANDARD)
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_COLOR_RANGE)
        copyIntegerKey(extractorFormat, format, MediaFormat.KEY_COLOR_TRANSFER)
        for (index in 0..3) {
            val key = "csd-$index"
            if (extractorFormat.containsKey(key)) {
                val codecSpecificData = extractorFormat.getByteBuffer(key)
                    ?: throw IllegalArgumentException("The source video has invalid codec configuration data.")
                format.setByteBuffer(key, codecSpecificData.duplicate())
            }
        }
        return format
    }

    private fun copyIntegerKey(source: MediaFormat, destination: MediaFormat, key: String) {
        if (source.containsKey(key)) destination.setInteger(key, source.getInteger(key))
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

    private fun MediaFormat.integerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private companion object {
        const val AAC_MIME = "audio/mp4a-latm"
        const val SAMPLE_RATE = 44_100
        const val CHANNEL_COUNT = 2
        const val BYTES_PER_SAMPLE = 2
        const val PCM_FRAME_BYTES = CHANNEL_COUNT * BYTES_PER_SAMPLE
        const val WAV_HEADER_BYTES = 44L
        const val AAC_BIT_RATE = 128_000
        const val PCM_CHUNK_BYTES = 16 * 1024
        const val DEFAULT_SAMPLE_BUFFER_BYTES = 2 * 1024 * 1024
        const val CODEC_TIMEOUT_US = 10_000L
    }
}

