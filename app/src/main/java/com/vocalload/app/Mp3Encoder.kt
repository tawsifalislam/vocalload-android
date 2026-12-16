package com.vocalload.app

import java.io.File

class Mp3Encoder(contextCacheDir: File) {
    private val outputDirectory = File(contextCacheDir, "exports")

    fun encode(vocalWav: File): File {
        require(vocalWav.isFile && vocalWav.length() > 0L) {
            "The separated vocal WAV is missing or empty."
        }
        check(outputDirectory.isDirectory || outputDirectory.mkdirs()) {
            "Could not create the MP3 export directory."
        }
        val output = File(outputDirectory, "Vocalload-vocal.mp3")
        output.delete()
        try {
            encodeWavToMp3Native(vocalWav.absolutePath, output.absolutePath)
            check(output.isFile && output.length() > MIN_MP3_BYTES) {
                "LAME did not produce a complete MP3 file."
            }
            check(hasMp3Header(output)) {
                "LAME output does not contain a valid MP3 frame header."
            }
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    private external fun encodeWavToMp3Native(inputPath: String, outputPath: String)

    private fun hasMp3Header(file: File): Boolean {
        val header = ByteArray(3)
        file.inputStream().use { input ->
            if (input.read(header) != header.size) return false
        }
        if (header.contentEquals(ID3_HEADER)) return true
        return (header[0].toInt() and 0xff) == 0xff &&
            (header[1].toInt() and 0xe0) == 0xe0
    }

    private companion object {
        const val MIN_MP3_BYTES = 128L
        val ID3_HEADER = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())

        init {
            System.loadLibrary("mp3lame")
            System.loadLibrary("vocalload_mp3")
        }
    }
}
