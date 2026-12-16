#include <jni.h>

#include "lame.h"

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

struct WavInfo {
  std::uint64_t data_offset;
  std::uint64_t data_size;
  std::uint32_t sample_rate;
  std::uint16_t channels;
  std::uint16_t block_align;
};

void readExact(std::ifstream &input, char *buffer, std::size_t size,
               const char *description) {
  input.read(buffer, static_cast<std::streamsize>(size));
  if (input.gcount() != static_cast<std::streamsize>(size)) {
    throw std::runtime_error(std::string("Truncated WAV ") + description + ".");
  }
}

std::uint16_t readU16(std::ifstream &input) {
  unsigned char bytes[2];
  readExact(input, reinterpret_cast<char *>(bytes), sizeof(bytes),
            "format field");
  return static_cast<std::uint16_t>(bytes[0]) |
         (static_cast<std::uint16_t>(bytes[1]) << 8);
}

std::uint32_t readU32(std::ifstream &input) {
  unsigned char bytes[4];
  readExact(input, reinterpret_cast<char *>(bytes), sizeof(bytes),
            "chunk field");
  return static_cast<std::uint32_t>(bytes[0]) |
         (static_cast<std::uint32_t>(bytes[1]) << 8) |
         (static_cast<std::uint32_t>(bytes[2]) << 16) |
         (static_cast<std::uint32_t>(bytes[3]) << 24);
}

WavInfo readWavInfo(std::ifstream &input) {
  input.seekg(0, std::ios::end);
  const std::streamoff file_size = input.tellg();
  if (file_size < 12) {
    throw std::runtime_error("The vocal WAV header is incomplete.");
  }
  input.seekg(0, std::ios::beg);

  char riff[4];
  char wave[4];
  readExact(input, riff, sizeof(riff), "RIFF header");
  if (std::string(riff, sizeof(riff)) != "RIFF") {
    throw std::runtime_error("The vocal audio is not a RIFF WAV file.");
  }
  const std::uint64_t riff_size = readU32(input);
  readExact(input, wave, sizeof(wave), "WAVE header");
  if (std::string(wave, sizeof(wave)) != "WAVE") {
    throw std::runtime_error("The vocal audio is not a WAVE file.");
  }
  const std::uint64_t riff_end = 8 + riff_size;
  if (riff_end < 12 || riff_end > static_cast<std::uint64_t>(file_size)) {
    throw std::runtime_error("The vocal WAV has an invalid RIFF size.");
  }

  bool have_format = false;
  bool have_data = false;
  std::uint16_t format_code = 0;
  WavInfo info{};
  std::uint64_t chunk_offset = 12;
  while (chunk_offset + 8 <= riff_end) {
    input.seekg(static_cast<std::streamoff>(chunk_offset), std::ios::beg);
    char chunk_id[4];
    readExact(input, chunk_id, sizeof(chunk_id), "chunk header");
    const std::uint64_t chunk_size = readU32(input);
    const std::uint64_t content_offset = chunk_offset + 8;
    if (chunk_size > riff_end - content_offset) {
      throw std::runtime_error("The vocal WAV contains a truncated chunk.");
    }

    const std::string id(chunk_id, sizeof(chunk_id));
    if (id == "fmt ") {
      if (chunk_size < 16) {
        throw std::runtime_error("The vocal WAV format chunk is incomplete.");
      }
      format_code = readU16(input);
      info.channels = readU16(input);
      info.sample_rate = readU32(input);
      readU32(input);
      info.block_align = readU16(input);
      const std::uint16_t bits_per_sample = readU16(input);
      if (format_code != 1 || bits_per_sample != 16) {
        throw std::runtime_error("LAME requires 16-bit PCM WAV audio.");
      }
      have_format = true;
    } else if (id == "data") {
      info.data_offset = content_offset;
      info.data_size = chunk_size;
      have_data = true;
    }

    const std::uint64_t padded_size = chunk_size + (chunk_size & 1);
    if (padded_size > riff_end - content_offset) {
      throw std::runtime_error("The vocal WAV chunk padding is truncated.");
    }
    chunk_offset = content_offset + padded_size;
  }

  if (!have_format) {
    throw std::runtime_error("The vocal WAV has no format chunk.");
  }
  if (!have_data || info.data_size == 0) {
    throw std::runtime_error("The vocal WAV has no audio data.");
  }
  if (info.channels != 2 || info.sample_rate < 8000 ||
      info.sample_rate > 48000 || info.block_align != 4 ||
      info.data_size % info.block_align != 0) {
    throw std::runtime_error(
        "LAME requires 16-bit stereo PCM with a supported sample rate.");
  }
  return info;
}

void checkLameResult(const char *operation, int result) {
  if (result != 0) {
    throw std::runtime_error(std::string(operation) + " failed with code " +
                             std::to_string(result) + ".");
  }
}

void writeEncoded(std::FILE *output, const unsigned char *bytes,
                  std::size_t size) {
  if (size > 0 && std::fwrite(bytes, 1, size, output) != size) {
    throw std::runtime_error("Could not write the encoded MP3 data.");
  }
}

void encodeWav(const char *input_path, const char *output_path) {
  std::ifstream input(input_path, std::ios::binary);
  if (!input) {
    throw std::runtime_error("Could not open the vocal WAV input.");
  }
  const WavInfo wav = readWavInfo(input);

  std::unique_ptr<lame_global_flags, decltype(&lame_close)> encoder(lame_init(),
                                                                    &lame_close);
  if (!encoder) {
    throw std::runtime_error("LAME could not initialize its MP3 encoder.");
  }
  checkLameResult("lame_set_in_samplerate",
                  lame_set_in_samplerate(encoder.get(), wav.sample_rate));
  checkLameResult("lame_set_out_samplerate",
                  lame_set_out_samplerate(encoder.get(), wav.sample_rate));
  checkLameResult("lame_set_num_channels",
                  lame_set_num_channels(encoder.get(), wav.channels));
  checkLameResult("lame_set_brate", lame_set_brate(encoder.get(), 128));
  checkLameResult("lame_set_VBR", lame_set_VBR(encoder.get(), vbr_off));
  checkLameResult("lame_set_mode",
                  lame_set_mode(encoder.get(), JOINT_STEREO));
  checkLameResult("lame_set_quality", lame_set_quality(encoder.get(), 2));
  const int init_result = lame_init_params(encoder.get());
  if (init_result < 0) {
    throw std::runtime_error("lame_init_params failed with code " +
                             std::to_string(init_result) + ".");
  }

  std::FILE *output = std::fopen(output_path, "wb");
  if (output == nullptr) {
    throw std::runtime_error("Could not create the MP3 output file.");
  }
  try {
    input.clear();
    input.seekg(static_cast<std::streamoff>(wav.data_offset), std::ios::beg);
    if (!input) {
      throw std::runtime_error("Could not seek to the vocal WAV audio data.");
    }

    constexpr int kFramesPerChunk = 8192;
    std::vector<unsigned char> pcm_bytes(kFramesPerChunk * wav.block_align);
    std::vector<short int> pcm_samples(kFramesPerChunk * wav.channels);
    std::vector<unsigned char> mp3_bytes(1.25 * kFramesPerChunk + 7200);
    std::uint64_t remaining = wav.data_size;

    while (remaining > 0) {
      const std::size_t requested = static_cast<std::size_t>(
          std::min<std::uint64_t>(remaining, pcm_bytes.size()));
      input.read(reinterpret_cast<char *>(pcm_bytes.data()),
                 static_cast<std::streamsize>(requested));
      const std::streamsize read = input.gcount();
      if (read != static_cast<std::streamsize>(requested)) {
        throw std::runtime_error("The vocal WAV audio data is truncated.");
      }
      const std::size_t frame_count = requested / wav.block_align;
      for (std::size_t i = 0; i < frame_count * wav.channels; ++i) {
        const std::uint16_t value =
            static_cast<std::uint16_t>(pcm_bytes[2 * i]) |
            (static_cast<std::uint16_t>(pcm_bytes[2 * i + 1]) << 8);
        pcm_samples[i] = static_cast<short int>(static_cast<std::int16_t>(value));
      }
      const int encoded = lame_encode_buffer_interleaved(
          encoder.get(), pcm_samples.data(), static_cast<int>(frame_count),
          mp3_bytes.data(), static_cast<int>(mp3_bytes.size()));
      if (encoded < 0) {
        throw std::runtime_error("LAME failed to encode PCM data with code " +
                                 std::to_string(encoded) + ".");
      }
      writeEncoded(output, mp3_bytes.data(), static_cast<std::size_t>(encoded));
      remaining -= requested;
    }

    const int flushed = lame_encode_flush(
        encoder.get(), mp3_bytes.data(), static_cast<int>(mp3_bytes.size()));
    if (flushed < 0) {
      throw std::runtime_error("LAME failed to flush MP3 frames with code " +
                               std::to_string(flushed) + ".");
    }
    writeEncoded(output, mp3_bytes.data(), static_cast<std::size_t>(flushed));
    if (std::fclose(output) != 0) {
      output = nullptr;
      throw std::runtime_error("Could not finalize the MP3 output file.");
    }
    output = nullptr;
  } catch (...) {
    if (output != nullptr) std::fclose(output);
    std::remove(output_path);
    throw;
  }
}

void throwIoException(JNIEnv *env, const std::string &message) {
  jclass exception = env->FindClass("java/io/IOException");
  if (exception != nullptr) {
    env->ThrowNew(exception, message.c_str());
    env->DeleteLocalRef(exception);
  }
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_vocalload_app_Mp3Encoder_encodeWavToMp3Native(
    JNIEnv *env, jobject, jstring input_path, jstring output_path) {
  if (input_path == nullptr || output_path == nullptr) {
    throwIoException(env, "The vocal WAV input or MP3 output path is missing.");
    return;
  }

  const char *input_utf = env->GetStringUTFChars(input_path, nullptr);
  if (input_utf == nullptr) return;
  const char *output_utf = env->GetStringUTFChars(output_path, nullptr);
  if (output_utf == nullptr) {
    env->ReleaseStringUTFChars(input_path, input_utf);
    return;
  }

  try {
    encodeWav(input_utf, output_utf);
  } catch (const std::exception &error) {
    std::remove(output_utf);
    throwIoException(env, error.what());
  }

  env->ReleaseStringUTFChars(input_path, input_utf);
  env->ReleaseStringUTFChars(output_path, output_utf);
}
