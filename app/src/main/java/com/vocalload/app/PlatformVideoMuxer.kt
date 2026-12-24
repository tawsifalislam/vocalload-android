package com.vocalload.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Replaces a video's audio track with the separated vocals using only platform
 * codecs (no ffmpeg exec, which is blocked on the target device).
 *
 * v2.0 root-cause fix: v1.9 fed the WAV's native rate/channels straight into a
 * MediaCodec AAC encoder with no channel mask / PCM encoding / max-input-size,
 * skipped the encoder's codec-config output buffer, and handed MediaMuxer a
 * format stripped of csd-0 and the AAC profile. On the Realme C11
 * (MediaTek, armeabi-v7a) that produced an MP4 with no audio samples:
 * "The AAC encoder produced an empty audio file."
 *
 * Now the PCM is normalised to 44.1 kHz stereo (the most widely supported AAC
 * configuration), encoded to an ADTS stream (so no muxer track has to be
 * started before the codec config is known), and only then muxed with the
 * copied video track, synthesising csd-0 if the extractor does not supply
 * one. If that attempt fails, the WAV's native rate/channels and then
 * 48 kHz stereo are tried. There is deliberately no fallback to the
 * original audio with music.
 */
class PlatformVideoMuxer(contextCacheDir: File) {
    private val outputDirectory = File(contextCacheDir, "exports")

    fun replaceAudio(videoFile: File, vocalWav: File): File {
        val outputFile = File(outputDirectory, "Vocalload-vocal-platform.mp4")
        require(videoFile.isFile && videoFile.length() > 0) { "The source video is missing." }
        require(vocalWav.isFile && vocalWav.length() > 44) { "The vocal WAV is missing." }
        val wav = readWavInfo(vocalWav)
        // Software AAC first: the C11 MediaTek hardware encoder reported
        // 914 frames written yet produced no usable ADTS file (2026-12-24).
        val configs = linkedSetOf(
            EncodeConfig(sampleRate = 44_100, channels = 2, software = true),
            EncodeConfig(sampleRate = 44_100, channels = 2, software = false),
            EncodeConfig(sampleRate = 48_000, channels = 2, software = true),
            EncodeConfig(sampleRate = wav.sampleRate, channels = wav.channels, software = true),
            EncodeConfig(sampleRate = 44_100, channels = 1, software = true),
        )
        val failures = mutableListOf<String>()
        for (config in configs) {
            val aacFile = File(
                outputDirectory,
                "vocals-${config.sampleRate}-${config.channels}ch.aac",
            )
            try {
                aacFile.delete()
                outputFile.parentFile?.mkdirs()
                outputFile.delete()
                val rawFrames = encodeAacAdts(vocalWav, wav, config, aacFile)
                try {
                    muxVideoAndAudio(videoFile, aacFile, wav, outputFile)
                } catch (adtsFailure: Exception) {
                    Log.w(TAG, "ADTS mux failed, direct mux fallback", adtsFailure)
                    outputFile.delete()
                    try {
                        muxDirect(videoFile, rawFrames, config, wav, outputFile)
                    } catch (directFailure: Exception) {
                        // AV1/VP9 source the muxer rejects: transcode
                        // video to H.264 once, then mux vocals onto it.
                        Log.w(TAG, "Direct mux failed, transcode fallback", directFailure)
                        outputFile.delete()
                        val avcFile = File(outputDirectory, "transcoded-avc.mp4")
                        try {
                            transcodeVideoToAvc(videoFile, avcFile)
                            muxDirect(avcFile, rawFrames, config, wav, outputFile)
                        } finally { avcFile.delete() }
                    }
                }
                validateOutput(outputFile)
                Log.i(TAG, "Vocal video muxed with AAC ${config.sampleRate}Hz/${config.channels}ch")
                return outputFile
            } catch (e: Exception) {
                Log.w(TAG, "AAC attempt $config failed", e)
                failures += "${config.sampleRate}Hz/${config.channels}ch: " +
                    "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                outputFile.delete()
            } finally {
                aacFile.delete()
            }
        }
        throw IllegalStateException(
            "Save vocal video failed: AAC encoding produced no usable audio on this " +
                "device (vocals.wav is ${wav.sampleRate}Hz/${wav.channels}ch). " +
                "Attempts: ${failures.joinToString(" | ")}",
        )
    }

    private data class EncodeConfig(val sampleRate: Int, val channels: Int, val software: Boolean = false)

    private fun encodeAacAdts(wavFile: File, wav: WavInfo, config: EncodeConfig, output: File): List<RawFrame> {
        val samplingIndex = AAC_SAMPLING_RATES.indexOf(config.sampleRate)
        require(samplingIndex >= 0) { "Unsupported AAC sample rate ${config.sampleRate}." }
        val format = MediaFormat.createAudioFormat(AAC_MIME, config.sampleRate, config.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, if (config.channels == 1) 96_000 else 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
            setInteger(
                MediaFormat.KEY_CHANNEL_MASK,
                if (config.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO,
            )
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        val codec = if (config.software) {
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(AAC_MIME, true) } &&
                        (info.name.contains("google", true) || info.name.contains("android", true) ||
                            info.name.startsWith("c2.", true))
                }?.name
            if (name != null) MediaCodec.createByCodecName(name)
            else MediaCodec.createEncoderByType(AAC_MIME)
        } else MediaCodec.createEncoderByType(AAC_MIME)
        val resampler = PcmResampler(wavFile, wav, config.sampleRate, config.channels)
        var framesWritten = 0L
        var bytesWritten = 0L
        val rawFrames = mutableListOf<RawFrame>()
        var pcmFramesQueued = 0L
        var codecConfigBytes = 0L
        var outputFormatDescription = "never reported"
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            BufferedOutputStream(FileOutputStream(output)).use { stream ->
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var lastProgressMs = System.currentTimeMillis()
                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)
                                ?: throw IllegalStateException("AAC encoder returned no input buffer.")
                            inputBuffer.clear()
                            inputBuffer.order(ByteOrder.nativeOrder())
                            val frameBytes = config.channels * 2
                            val maxFrames = min(INPUT_FRAMES, inputBuffer.remaining() / frameBytes)
                            val frames = if (maxFrames > 0) {
                                resampler.readInto(inputBuffer, maxFrames)
                            } else {
                                0
                            }
                            if (frames == 0) {
                                codec.queueInputBuffer(
                                    inputIndex, 0, 0,
                                    pcmFramesQueued * 1_000_000L / config.sampleRate,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inputIndex, 0, frames * frameBytes,
                                    pcmFramesQueued * 1_000_000L / config.sampleRate, 0,
                                )
                                pcmFramesQueued += frames
                            }
                            lastProgressMs = System.currentTimeMillis()
                        }
                    }
                    var timeoutUs = DEQUEUE_TIMEOUT_US
                    while (true) {
                        val outputIndex = codec.dequeueOutputBuffer(info, timeoutUs)
                        timeoutUs = 0L
                        when {
                            outputIndex >= 0 -> {
                                val outputBuffer = codec.getOutputBuffer(outputIndex)
                                if (outputBuffer != null && info.size > 0) {
                                    outputBuffer.position(info.offset)
                                    outputBuffer.limit(info.offset + info.size)
                                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                        codecConfigBytes += info.size
                                    } else {
                                        val payload = ByteArray(outputBuffer.remaining())
                                        outputBuffer.duplicate().get(payload)
                                        // Strip ADTS header if encoder already added one.
                                        val raw = if (payload.size >= 7 && payload[0] == 0xFF.toByte() &&
                                            (payload[1].toInt() and 0xF6) == 0xF0
                                        ) payload.copyOfRange(7, payload.size) else payload
                                        if (raw.isNotEmpty()) {
                                            rawFrames += RawFrame(raw, info.presentationTimeUs)
                                        }
                                        bytesWritten += writeAdtsFrame(stream, outputBuffer, samplingIndex, config.channels)
                                        framesWritten++
                                    }
                                }
                                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                    outputDone = true
                                }
                                codec.releaseOutputBuffer(outputIndex, false)
                                lastProgressMs = System.currentTimeMillis()
                            }
                            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                outputFormatDescription = codec.outputFormat.toString()
                            }
                            else -> break
                        }
                        if (outputDone) break
                    }
                    if (!outputDone && System.currentTimeMillis() - lastProgressMs > STALL_TIMEOUT_MS) {
                        throw IllegalStateException(
                            "AAC encoder stalled (pcmFramesQueued=$pcmFramesQueued, " +
                                "framesWritten=$framesWritten, codecConfigBytes=$codecConfigBytes, " +
                                "outputFormat=$outputFormatDescription).",
                        )
                    }
                }
            }
        } finally {
            resampler.close()
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        check(framesWritten > 0 && bytesWritten > MIN_AAC_BYTES && rawFrames.isNotEmpty()) {
            "AAC encoder produced no audio frames (vocals.wav " +
                "${wav.sampleRate}Hz/${wav.channels}ch, encode " +
                "${config.sampleRate}Hz/${config.channels}ch, " +
                "pcmFramesQueued=$pcmFramesQueued, framesWritten=$framesWritten, " +
                "codecConfigBytes=$codecConfigBytes, outputFormat=$outputFormatDescription, " +
                "bytesWritten=$bytesWritten, fileBytes=${output.length()})."
        }
        Log.i(
            TAG,
            "AAC ADTS encoded: frames=$framesWritten bytes=$bytesWritten " +
                "pcmFrames=$pcmFramesQueued codecConfigBytes=$codecConfigBytes",
        )
        return rawFrames
    }

    private data class RawFrame(val data: ByteArray, val ptsUs: Long)

    /** Direct MediaMuxer path: no ADTS file / extractor round-trip. */
    private fun muxDirect(
        videoFile: File, frames: List<RawFrame>, config: EncodeConfig,
        wav: WavInfo, outputFile: File,
    ) {
        check(frames.isNotEmpty()) { "No AAC frames for direct mux." }
        val videoExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var success = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoTrack = (0 until videoExtractor.trackCount).firstOrNull { index ->
                videoExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("The source video has no video track.")
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            videoExtractor.selectTrack(videoTrack)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxerVideo = muxer.addTrack(formatForMuxer(videoFormat, isVideo = true))
            val audioFormat = MediaFormat.createAudioFormat(AAC_MIME, config.sampleRate, config.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (config.channels == 1) 96_000 else 128_000)
                setByteBuffer("csd-0", ByteBuffer.wrap(audioSpecificConfig(config.sampleRate, config.channels)))
            }
            val muxerAudio = muxer.addTrack(audioFormat)
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val r = videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                if (r == 0 || r == 90 || r == 180 || r == 270) muxer.setOrientationHint(r)
            }
            muxer.start(); started = true
            val videoCopier = TrackCopier(videoExtractor, muxer, muxerVideo, wav.durationUs)
            var ai = 0
            var prevPts = -1L
            val info = MediaCodec.BufferInfo()
            while (videoCopier.hasNext || ai < frames.size) {
                val audioPts = if (ai < frames.size) {
                    maxOf(frames[ai].ptsUs, prevPts + 1)
                } else Long.MAX_VALUE
                if (ai < frames.size && (!videoCopier.hasNext || audioPts <= videoCopier.nextPtsUs)) {
                    val frame = frames[ai]
                    val pts = maxOf(frame.ptsUs, prevPts + 1)
                    prevPts = pts
                    info.set(0, frame.data.size, pts, 0)
                    muxer.writeSampleData(muxerAudio, ByteBuffer.wrap(frame.data), info)
                    ai++
                } else {
                    videoCopier.writeNext()
                }
            }
            check(ai > 0 && videoCopier.samples > 0) { "Direct mux wrote no samples." }
            muxer.stop(); started = false; success = true
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            videoExtractor.release()
            if (!success) outputFile.delete()
        }
    }


    /**
     * v3.3 AV1/VP9 fallback: decode source video to the H.264 encoder's
     * input surface and write a silent AVC MP4 (<=720p, even dimensions).
     * Throws with a clear message if this device has no decoder for the
     * source codec (then Save vocal MP3 still works).
     */
    private fun transcodeVideoToAvc(source: File, output: File) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var success = false
        try {
            extractor.setDataSource(source.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("The source video has no video track.")
            val inFormat = extractor.getTrackFormat(track)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: "video/?"
            extractor.selectTrack(track)
            var width = inFormat.getInteger(MediaFormat.KEY_WIDTH)
            var height = inFormat.getInteger(MediaFormat.KEY_HEIGHT)
            if (height > 720) { width = width * 720 / height; height = 720 }
            width = (width / 2) * 2; height = (height / 2) * 2
            val fps = if (inFormat.containsKey(MediaFormat.KEY_FRAME_RATE))
                inFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 60) else 30
            val encFormat = MediaFormat.createVideoFormat("video/avc", width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createEncoderByType("video/avc")
            encoder!!.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder!!.createInputSurface()
            encoder!!.start()
            decoder = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "This phone cannot decode $mime video, so vocal video " +
                        "cannot be saved for this file. Save vocal MP3 instead.", e)
            }
            decoder!!.configure(inFormat, surface, null, 0)
            decoder!!.start()
            output.parentFile?.mkdirs(); output.delete()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxTrack = -1
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var frames = 0L
            while (!outputDone) {
                if (!inputDone) {
                    val idx = decoder!!.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = decoder!!.getInputBuffer(idx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder!!.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder!!.queueInputBuffer(idx, 0, size,
                                extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                var decIdx = decoder!!.dequeueOutputBuffer(info, 10_000)
                while (decIdx >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    decoder!!.releaseOutputBuffer(decIdx, info.size > 0)
                    if (eos) encoder!!.signalEndOfInputStream()
                    decIdx = decoder!!.dequeueOutputBuffer(info, 0)
                }
                var encIdx = encoder!!.dequeueOutputBuffer(info, 10_000)
                while (encIdx >= 0) {
                    val buf = encoder!!.getOutputBuffer(encIdx)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }
                    if (info.size > 0 && muxerStarted) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        muxer!!.writeSampleData(muxTrack, buf, info)
                        frames++
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    encoder!!.releaseOutputBuffer(encIdx, false)
                    if (eos) outputDone = true
                    encIdx = if (outputDone) -1 else encoder!!.dequeueOutputBuffer(info, 0)
                }
                if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && !muxerStarted) {
                    muxTrack = muxer!!.addTrack(encoder!!.outputFormat)
                    muxer!!.start(); muxerStarted = true
                }
            }
            check(frames > 0) { "Transcoding produced no H.264 frames." }
            muxer!!.stop(); muxerStarted = false; success = true
            Log.i(TAG, "Transcoded $mime to AVC ${width}x$height frames=$frames")
        } finally {
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }
            runCatching { encoder?.stop() }; runCatching { encoder?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            extractor.release()
            if (!success) output.delete()
        }
    }

    private fun writeAdtsFrame(
        stream: BufferedOutputStream,
        payload: ByteBuffer,
        samplingIndex: Int,
        channels: Int,
    ): Long {
        val size = payload.remaining()
        val bytes = ByteArray(size)
        payload.get(bytes)
        val alreadyAdts = size >= 2 && bytes[0] == 0xFF.toByte() &&
            (bytes[1].toInt() and 0xF0) == 0xF0
        if (!alreadyAdts) {
            val packetLength = size + ADTS_HEADER_BYTES
            val profile = 1 // AAC-LC (object type 2) minus one, as stored in ADTS.
            val header = byteArrayOf(
                0xFF.toByte(),
                0xF1.toByte(),
                ((profile shl 6) or (samplingIndex shl 2) or (channels shr 2)).toByte(),
                (((channels and 3) shl 6) or (packetLength shr 11)).toByte(),
                (packetLength shr 3).toByte(),
                (((packetLength and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte(),
            )
            stream.write(header)
            stream.write(bytes)
            return (bytes.size + ADTS_HEADER_BYTES).toLong()
        }
        stream.write(bytes)
        return bytes.size.toLong()
    }

    private fun muxVideoAndAudio(videoFile: File, aacFile: File, wav: WavInfo, outputFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var success = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoTrack = (0 until videoExtractor.trackCount).firstOrNull { index ->
                videoExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("The source video has no video track.")
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            audioExtractor.setDataSource(aacFile.absolutePath)
            val audioTrack = (0 until audioExtractor.trackCount).firstOrNull { index ->
                audioExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == AAC_MIME
            } ?: throw IllegalStateException("The encoded vocal AAC has no audio track.")
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)
            val durationUs = wav.durationUs
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxerVideoTrack = muxer.addTrack(formatForMuxer(videoFormat, isVideo = true))
            val muxerAudioTrack = muxer.addTrack(formatForMuxer(audioFormat, isVideo = false))
            // Rotation lives in the MP4 header, not the track format:
            // without the orientation hint portrait videos save sideways.
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                if (rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) {
                    muxer.setOrientationHint(rotation)
                }
            }
            muxer.start()
            muxerStarted = true
            // Interleave by PTS. Writing one whole track first makes
            // MediaMuxer buffer it in memory (OOM risk on 2 GB devices)
            // and can produce files some players reject.
            val videoCopier = TrackCopier(videoExtractor, muxer, muxerVideoTrack, durationUs)
            val audioCopier = TrackCopier(audioExtractor, muxer, muxerAudioTrack, durationUs)
            while (videoCopier.hasNext || audioCopier.hasNext) {
                val next = when {
                    !audioCopier.hasNext -> videoCopier
                    !videoCopier.hasNext -> audioCopier
                    videoCopier.nextPtsUs <= audioCopier.nextPtsUs -> videoCopier
                    else -> audioCopier
                }
                next.writeNext()
            }
            val videoSamples = videoCopier.samples
            val audioSamples = audioCopier.samples
            check(videoSamples > 0) { "No video samples were copied into the vocal video." }
            check(audioSamples > 0) { "No vocal audio samples were copied into the vocal video." }
            muxer.stop()
            muxerStarted = false
            success = true
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            videoExtractor.release()
            audioExtractor.release()
            if (!success) outputFile.delete()
        }
    }

    /** Peeks one sample ahead so video/audio can be written interleaved. */
    private inner class TrackCopier(
        private val extractor: MediaExtractor,
        private val muxer: MediaMuxer,
        private val muxerTrack: Int,
        private val durationUs: Long,
    ) {
        private var buffer: ByteBuffer = ByteBuffer.allocateDirect(SAMPLE_BUFFER_BYTES)
        private val info = MediaCodec.BufferInfo()
        private var firstPtsUs: Long? = null
        private var previousPtsUs = -1L
        private var pendingSize = -1
        var nextPtsUs = Long.MAX_VALUE
            private set
        var samples = 0L
            private set
        val hasNext: Boolean get() = pendingSize >= 0

        init {
            peek()
        }

        private fun peek() {
            pendingSize = -1
            nextPtsUs = Long.MAX_VALUE
            while (true) {
                val sampleSize = extractor.sampleSize
                if (sampleSize < 0) return
                if (sampleSize > buffer.capacity()) {
                    // Large keyframes (1080p+) exceed the default buffer;
                    // readSampleData would fail instead of truncating.
                    buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0) {
                    if (!extractor.advance()) return
                    continue
                }
                val first = firstPtsUs ?: sampleTimeUs.also { firstPtsUs = it }
                var ptsUs = sampleTimeUs - first
                if (durationUs > 0 && ptsUs > durationUs) return
                if (ptsUs <= previousPtsUs) ptsUs = previousPtsUs + 1
                previousPtsUs = ptsUs
                info.set(0, size, ptsUs, extractor.sampleFlags)
                pendingSize = size
                nextPtsUs = ptsUs
                return
            }
        }

        fun writeNext() {
            check(hasNext) { "No pending sample to write." }
            muxer.writeSampleData(muxerTrack, buffer, info)
            samples++
            if (extractor.advance()) peek() else {
                pendingSize = -1
                nextPtsUs = Long.MAX_VALUE
            }
        }
    }

    private fun formatForMuxer(source: MediaFormat, isVideo: Boolean): MediaFormat {
        val mime = source.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("A media track has no MIME type.")
        if (isVideo) {
            // v3.3: try AV1/VP9 passthrough too (newer Android muxers
            // accept it); if the muxer rejects it, replaceAudio falls
            // back to transcoding the video to H.264.
            require(mime in setOf("video/avc", "video/hevc", "video/av01", "video/x-vnd.on2.vp9")) {
                "Saving a vocal video does not support source video codec $mime."
            }
            return MediaFormat.createVideoFormat(
                mime,
                source.getInteger(MediaFormat.KEY_WIDTH),
                source.getInteger(MediaFormat.KEY_HEIGHT),
            ).apply {
                copyByteBuffer(source, this, "csd-0")
                copyByteBuffer(source, this, "csd-1")
                copyByteBuffer(source, this, "csd-2")
                copyByteBuffer(source, this, "csd-3")
                if (source.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    setInteger(MediaFormat.KEY_FRAME_RATE, source.getInteger(MediaFormat.KEY_FRAME_RATE))
                }
            }
        }
        require(mime == AAC_MIME) { "The vocal audio track is not AAC: $mime." }
        val sampleRate = source.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = source.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        return MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            if (source.containsKey(MediaFormat.KEY_BIT_RATE)) {
                setInteger(MediaFormat.KEY_BIT_RATE, source.getInteger(MediaFormat.KEY_BIT_RATE))
            }
            if (!copyByteBuffer(source, this, "csd-0")) {
                // Some extractors/encoders omit csd-0; MediaMuxer then writes an
                // empty/invalid MP4. Synthesise the AudioSpecificConfig for
                // AAC-LC so the track is always fully described.
                setByteBuffer("csd-0", ByteBuffer.wrap(audioSpecificConfig(sampleRate, channels)))
            }
        }
    }

    private fun copyByteBuffer(source: MediaFormat, target: MediaFormat, key: String): Boolean {
        if (!source.containsKey(key)) return false
        val value = source.getByteBuffer(key) ?: return false
        val copy = ByteBuffer.allocate(value.remaining())
        copy.put(value.duplicate())
        copy.flip()
        target.setByteBuffer(key, copy)
        return true
    }

    private fun audioSpecificConfig(sampleRate: Int, channels: Int): ByteArray {
        val samplingIndex = AAC_SAMPLING_RATES.indexOf(sampleRate)
        require(samplingIndex >= 0) { "Unsupported AAC sample rate $sampleRate." }
        val objectType = 2 // AAC-LC
        return byteArrayOf(
            ((objectType shl 3) or (samplingIndex shr 1)).toByte(),
            (((samplingIndex and 1) shl 7) or (channels shl 3)).toByte(),
        )
    }

    private fun validateOutput(outputFile: File) {
        check(outputFile.isFile && outputFile.length() > MIN_OUTPUT_BYTES) {
            "The vocal video encoder produced an empty file (${outputFile.length()} bytes)."
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(outputFile.absolutePath)
            var hasVideo = false
            var audioTrack = -1
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) hasVideo = true
                if (mime == AAC_MIME) audioTrack = index
            }
            check(hasVideo && audioTrack >= 0) {
                "The vocal video is missing its video or vocal AAC track."
            }
            extractor.selectTrack(audioTrack)
            check(extractor.sampleTime >= 0) { "The vocal video contains no vocal audio samples." }
        } finally {
            extractor.release()
        }
    }

    /** Streaming linear resampler + channel converter for 16-bit PCM WAV data. */
    private class PcmResampler(
        wavFile: File,
        private val wav: WavInfo,
        private val outputRate: Int,
        private val outputChannels: Int,
    ) {
        private val input: InputStream = BufferedInputStream(FileInputStream(wavFile), 65_536)
        private val totalFrames: Long = if (wav.blockAlign > 0) wav.dataBytes / wav.blockAlign else 0L
        private var outputFrameIndex = 0L
        private var currentIndex = -1L
        private var previousFrame: ShortArray? = null
        private var currentFrame: ShortArray? = null

        init {
            var remaining = wav.dataOffset
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped <= 0) {
                    if (input.read() < 0) break
                    remaining--
                } else {
                    remaining -= skipped
                }
            }
        }

        fun readInto(buffer: ByteBuffer, maxFrames: Int): Int {
            var written = 0
            while (written < maxFrames) {
                val position = outputFrameIndex.toDouble() * wav.sampleRate / outputRate
                if (position >= totalFrames) break
                val firstIndex = floor(position).toLong()
                val fraction = (position - firstIndex).toFloat()
                val first = frameAt(firstIndex)
                val second = frameAt(min(firstIndex + 1, totalFrames - 1))
                for (channel in 0 until outputChannels) {
                    val a = channelSample(first, channel).toFloat()
                    val b = channelSample(second, channel).toFloat()
                    val sample = (a + (b - a) * fraction).roundToInt().coerceIn(-32_768, 32_767)
                    buffer.putShort(sample.toShort())
                }
                outputFrameIndex++
                written++
            }
            return written
        }

        private fun channelSample(frame: ShortArray, outputChannel: Int): Int = when {
            wav.channels == outputChannels -> frame[outputChannel].toInt()
            wav.channels == 1 -> frame[0].toInt()
            outputChannels == 1 -> frame.sumOf { it.toInt() } / frame.size
            else -> frame[min(outputChannel, frame.size - 1)].toInt()
        }

        private fun frameAt(index: Long): ShortArray {
            val target = index.coerceIn(0L, maxOf(0L, totalFrames - 1))
            while (currentIndex < target) {
                previousFrame = currentFrame
                currentFrame = readNextFrame() ?: currentFrame ?: ShortArray(wav.channels)
                currentIndex++
            }
            return if (target == currentIndex) {
                currentFrame ?: ShortArray(wav.channels)
            } else {
                previousFrame ?: currentFrame ?: ShortArray(wav.channels)
            }
        }

        private fun readNextFrame(): ShortArray? {
            val bytes = ByteArray(wav.blockAlign)
            var read = 0
            while (read < bytes.size) {
                val count = input.read(bytes, read, bytes.size - read)
                if (count < 0) return if (read == 0) null else ShortArray(wav.channels)
                read += count
            }
            return ShortArray(wav.channels) { channel ->
                val offset = channel * 2
                ((bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)).toShort()
            }
        }

        fun close() {
            runCatching { input.close() }
        }
    }

    private data class WavInfo(
        val sampleRate: Int,
        val channels: Int,
        val blockAlign: Int,
        val dataOffset: Long,
        val dataBytes: Long,
    ) {
        val durationUs: Long
            get() = if (sampleRate > 0 && blockAlign > 0) {
                dataBytes / blockAlign * 1_000_000L / sampleRate
            } else {
                0L
            }
    }

    private fun readWavInfo(file: File): WavInfo {
        BufferedInputStream(FileInputStream(file)).use { input ->
            val riff = readExactly(input, 12)
            require(riff.copyOfRange(0, 4).contentEquals("RIFF".toByteArray())) {
                "The vocal file is not a WAV file."
            }
            require(riff.copyOfRange(8, 12).contentEquals("WAVE".toByteArray())) {
                "The vocal file is not a WAV file."
            }
            var channels: Int? = null
            var sampleRate: Int? = null
            var blockAlign: Int? = null
            var bitsPerSample: Int? = null
            var formatCode: Int? = null
            var offset = 12L
            while (true) {
                val header = ByteArray(8)
                if (!readFullyOrEof(input, header)) break
                offset += 8
                val chunkId = String(header, 0, 4, Charsets.US_ASCII)
                val chunkSize = readLittleEndianInt(header, 4).toLong() and 0xFFFF_FFFFL
                when (chunkId) {
                    "fmt " -> {
                        require(chunkSize >= 16L) { "The vocal WAV format header is incomplete." }
                        val format = readExactly(input, chunkSize.toInt())
                        formatCode = readLittleEndianShort(format, 0)
                        channels = readLittleEndianShort(format, 2)
                        sampleRate = readLittleEndianInt(format, 4)
                        blockAlign = readLittleEndianShort(format, 12)
                        bitsPerSample = readLittleEndianShort(format, 14)
                        offset += chunkSize
                        if (chunkSize % 2L == 1L) {
                            input.read()
                            offset++
                        }
                    }
                    "data" -> {
                        val wavChannels = channels ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
                        val wavRate = sampleRate ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
                        val wavBlockAlign = blockAlign ?: throw IllegalArgumentException("The vocal WAV has no format chunk.")
                        require(formatCode == 1 && bitsPerSample == 16 && wavChannels in 1..2) {
                            "The WAV format is unsupported; the vocal AAC encoder requires 16-bit mono or stereo PCM."
                        }
                        require(wavRate > 0 && wavBlockAlign >= wavChannels * 2) {
                            "The vocal WAV header is invalid."
                        }
                        return WavInfo(wavRate, wavChannels, wavBlockAlign, offset, chunkSize)
                    }
                    else -> {
                        skipFully(input, chunkSize + (chunkSize % 2L))
                        offset += chunkSize + (chunkSize % 2L)
                    }
                }
            }
        }
        throw IllegalArgumentException("The vocal WAV has no audio data chunk.")
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var read = 0
        while (read < size) {
            val count = input.read(bytes, read, size - read)
            if (count < 0) throw IOException("Unexpected end of vocal WAV file.")
            read += count
        }
        return bytes
    }

    private fun readFullyOrEof(input: InputStream, bytes: ByteArray): Boolean {
        var read = 0
        while (read < bytes.size) {
            val count = input.read(bytes, read, bytes.size - read)
            if (count < 0) return false
            read += count
        }
        return true
    }

    private fun skipFully(input: InputStream, size: Long) {
        var remaining = size
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) {
                if (input.read() < 0) return
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private fun readLittleEndianShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private companion object {
        const val TAG = "PlatformVideoMuxer"
        const val AAC_MIME = "audio/mp4a-latm"
        const val ADTS_HEADER_BYTES = 7
        const val INPUT_FRAMES = 4_096
        const val MAX_INPUT_BYTES = 16_384
        const val SAMPLE_BUFFER_BYTES = 1_048_576
        const val DEQUEUE_TIMEOUT_US = 10_000L
        const val STALL_TIMEOUT_MS = 20_000L
        const val MIN_AAC_BYTES = 1_024L
        const val MIN_OUTPUT_BYTES = 1_024L
        val AAC_SAMPLING_RATES = listOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000,
            22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
        )
    }
}
