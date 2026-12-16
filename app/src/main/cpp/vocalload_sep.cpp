#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <dlfcn.h>
#include <string>
#include <vector>

namespace {

struct SpleeterConfig {
  const char *vocals;
  const char *accompaniment;
};

struct UvrConfig {
  const char *model;
};

struct ModelConfig {
  SpleeterConfig spleeter;
  UvrConfig uvr;
  int32_t num_threads;
  int32_t debug;
  const char *provider;
};

struct SeparationConfig {
  ModelConfig model;
};

struct Stem {
  float **samples;
  int32_t num_channels;
  int32_t sample_count;
};

struct SeparationOutput {
  const Stem *stems;
  int32_t num_stems;
  int32_t sample_rate;
};

using CreateSeparation = const void *(*)(const SeparationConfig *);
using DestroySeparation = void (*)(const void *);
using ProgressCallback = int32_t (*)(int32_t, int32_t, void *);
using ProcessSeparation = const SeparationOutput *(*)(
    const void *, const float *const *, int32_t, int32_t, int32_t,
    ProgressCallback, void *);
using DestroyOutput = void (*)(const SeparationOutput *);

struct CallbackState {
  JNIEnv *env;
  jobject callback;
  jmethodID method;
};

constexpr int32_t kSpleeterWindowSamples = 512 * 1024;
constexpr int32_t kChunkOverlapSamples = 44100;
constexpr int32_t kChunkStepSamples =
    kSpleeterWindowSamples - kChunkOverlapSamples;
constexpr int32_t kBoundaryPaddingSamples = 44100;
constexpr int32_t kMaximumTrimmedSamples = 2048;

void throwState(JNIEnv *env, const char *message) {
  jclass error = env->FindClass("java/lang/IllegalStateException");
  if (error != nullptr) env->ThrowNew(error, message);
}

int32_t reportProgress(int32_t completed, int32_t total, void *opaque) {
  auto *state = static_cast<CallbackState *>(opaque);
  if (state == nullptr || state->callback == nullptr) return 0;
  state->env->CallVoidMethod(state->callback, state->method, completed, total);
  return state->env->ExceptionCheck() ? -1 : 0;
}

}  // namespace

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_vocalload_app_NativeSeparator_separate(
    JNIEnv *env, jobject, jstring vocals_model_path,
    jstring accompaniment_model_path, jfloatArray interleaved_audio,
    jint num_threads, jobject callback) {
  if (vocals_model_path == nullptr || accompaniment_model_path == nullptr ||
      interleaved_audio == nullptr) {
    throwState(env, "The separation models or decoded audio are missing.");
    return nullptr;
  }

  const jsize value_count = env->GetArrayLength(interleaved_audio);
  if (value_count < 2 || value_count % 2 != 0) {
    throwState(env, "Decoded audio must contain stereo samples.");
    return nullptr;
  }

  const char *vocals_utf = env->GetStringUTFChars(vocals_model_path, nullptr);
  if (vocals_utf == nullptr) return nullptr;
  const std::string vocals_model(vocals_utf);
  env->ReleaseStringUTFChars(vocals_model_path, vocals_utf);

  const char *accompaniment_utf =
      env->GetStringUTFChars(accompaniment_model_path, nullptr);
  if (accompaniment_utf == nullptr) return nullptr;
  const std::string accompaniment_model(accompaniment_utf);
  env->ReleaseStringUTFChars(accompaniment_model_path, accompaniment_utf);

  void *library = dlopen("libsherpa-onnx-c-api.so", RTLD_NOW);
  if (library == nullptr) {
    throwState(env, "Could not load sherpa-onnx's Android C API.");
    return nullptr;
  }
  auto create = reinterpret_cast<CreateSeparation>(
      dlsym(library, "SherpaOnnxCreateOfflineSourceSeparation"));
  auto destroy = reinterpret_cast<DestroySeparation>(
      dlsym(library, "SherpaOnnxDestroyOfflineSourceSeparation"));
  auto process = reinterpret_cast<ProcessSeparation>(
      dlsym(library, "SherpaOnnxOfflineSourceSeparationProcessWithCallback"));
  auto destroy_output = reinterpret_cast<DestroyOutput>(
      dlsym(library, "SherpaOnnxDestroySourceSeparationOutput"));
  if (create == nullptr || destroy == nullptr || process == nullptr ||
      destroy_output == nullptr) {
    dlclose(library);
    throwState(env, "The bundled sherpa-onnx library lacks source separation.");
    return nullptr;
  }

  SeparationConfig config{};
  config.model.spleeter.vocals = vocals_model.c_str();
  config.model.spleeter.accompaniment = accompaniment_model.c_str();
  config.model.num_threads =
      std::max(1, std::min(8, static_cast<int32_t>(num_threads)));
  config.model.provider = "cpu";
  const void *engine = create(&config);
  if (engine == nullptr) {
    dlclose(library);
    throwState(env, "sherpa-onnx could not load the downloaded Spleeter models.");
    return nullptr;
  }

  CallbackState callback_state{env, callback, nullptr};
  if (callback != nullptr) {
    jclass callback_class = env->GetObjectClass(callback);
    callback_state.method =
        env->GetMethodID(callback_class, "onProgress", "(II)V");
    env->DeleteLocalRef(callback_class);
    if (callback_state.method == nullptr) {
      destroy(engine);
      dlclose(library);
      return nullptr;
    }
  }

  const int32_t sample_count = value_count / 2;
  const int32_t padded_sample_count =
      sample_count + 2 * kBoundaryPaddingSamples;
  const int64_t additional_samples =
      std::max<int64_t>(0, padded_sample_count - kSpleeterWindowSamples);
  const int32_t total_chunks = static_cast<int32_t>(
      1 + (additional_samples + kChunkStepSamples - 1) / kChunkStepSamples);
  std::vector<float> vocals_left;
  std::vector<float> vocals_right;
  vocals_left.reserve(padded_sample_count);
  vocals_right.reserve(padded_sample_count);

  // sherpa-onnx c-api-examples/source-separation-spleeter-c-api.c names
  // output->stems[0] "vocals" and output->stems[1] "accompaniment".
  for (int32_t chunk_index = 0; chunk_index < total_chunks; ++chunk_index) {
    const int32_t start = chunk_index * kChunkStepSamples;
    const int32_t window_samples =
        std::min(kSpleeterWindowSamples, padded_sample_count - start);
    std::vector<jfloat> interleaved_window(window_samples * 2, 0.0f);

    const int32_t source_start =
        std::max<int32_t>(0, start - kBoundaryPaddingSamples);
    const int32_t source_end = std::min<int32_t>(
        sample_count, start + window_samples - kBoundaryPaddingSamples);
    if (source_end > source_start) {
      const int32_t window_offset =
          source_start + kBoundaryPaddingSamples - start;
      env->GetFloatArrayRegion(
          interleaved_audio, source_start * 2, (source_end - source_start) * 2,
          interleaved_window.data() + window_offset * 2);
      if (env->ExceptionCheck()) {
        destroy(engine);
        dlclose(library);
        return nullptr;
      }
    }

    std::vector<float> left(window_samples);
    std::vector<float> right(window_samples);
    for (int32_t i = 0; i < window_samples; ++i) {
      left[i] = interleaved_window[2 * i];
      right[i] = interleaved_window[2 * i + 1];
    }
    const float *channels[] = {left.data(), right.data()};
    const SeparationOutput *separated = process(
        engine, channels, 2, window_samples, 44100, nullptr, nullptr);
    if (separated == nullptr || separated->stems == nullptr ||
        separated->num_stems < 1 ||
        separated->sample_rate != 44100 ||
        separated->stems[0].num_channels < 2 ||
        separated->stems[0].sample_count <= 0 ||
        separated->stems[0].sample_count > window_samples ||
        separated->stems[0].samples == nullptr ||
        separated->stems[0].samples[0] == nullptr ||
        separated->stems[0].samples[1] == nullptr) {
      if (separated != nullptr) destroy_output(separated);
      destroy(engine);
      dlclose(library);
      if (!env->ExceptionCheck()) {
        throwState(env, "sherpa-onnx returned no valid Spleeter vocal stem.");
      }
      return nullptr;
    }

    const Stem &vocal_stem = separated->stems[0];
    const int32_t missing_samples = window_samples - vocal_stem.sample_count;
    if (missing_samples > kMaximumTrimmedSamples) {
      destroy_output(separated);
      destroy(engine);
      dlclose(library);
      throwState(env, "sherpa-onnx returned an unexpectedly short vocal stem.");
      return nullptr;
    }

    const int32_t overlap_samples =
        chunk_index == 0
            ? 0
            : static_cast<int32_t>(vocals_left.size()) - start;
    if (overlap_samples < 0 || overlap_samples > kChunkOverlapSamples ||
        overlap_samples > window_samples) {
      destroy_output(separated);
      destroy(engine);
      dlclose(library);
      throwState(env, "sherpa-onnx returned misaligned separation chunks.");
      return nullptr;
    }

    for (int32_t i = 0; i < window_samples; ++i) {
      float left_sample = 0.0f;
      float right_sample = 0.0f;
      if (i < vocal_stem.sample_count) {
        left_sample = vocal_stem.samples[0][i];
        right_sample = vocal_stem.samples[1][i];
      } else {
        const float fade =
            1.0f - static_cast<float>(i - vocal_stem.sample_count + 1) /
                       static_cast<float>(missing_samples + 1);
        left_sample = vocal_stem.samples[0][vocal_stem.sample_count - 1] *
                      std::max(0.0f, fade);
        right_sample = vocal_stem.samples[1][vocal_stem.sample_count - 1] *
                       std::max(0.0f, fade);
      }

      if (i < overlap_samples) {
        const float mix =
            static_cast<float>(i + 1) / static_cast<float>(overlap_samples + 1);
        vocals_left[start + i] =
            vocals_left[start + i] * (1.0f - mix) + left_sample * mix;
        vocals_right[start + i] =
            vocals_right[start + i] * (1.0f - mix) + right_sample * mix;
      } else {
        vocals_left.push_back(left_sample);
        vocals_right.push_back(right_sample);
      }
    }
    destroy_output(separated);

    if (reportProgress(chunk_index + 1, total_chunks, &callback_state) != 0) {
      destroy(engine);
      dlclose(library);
      return nullptr;
    }
  }

  destroy(engine);
  dlclose(library);
  if (static_cast<int32_t>(vocals_left.size()) != padded_sample_count ||
      static_cast<int32_t>(vocals_right.size()) != padded_sample_count) {
    throwState(env, "sherpa-onnx returned an incomplete vocal track.");
    return nullptr;
  }

  jfloatArray result = env->NewFloatArray(value_count);
  if (result == nullptr) return nullptr;
  jfloat *output = env->GetFloatArrayElements(result, nullptr);
  if (output == nullptr) return nullptr;
  for (int32_t i = 0; i < sample_count; ++i) {
    const int32_t padded_index = i + kBoundaryPaddingSamples;
    output[2 * i] = vocals_left[padded_index];
    output[2 * i + 1] = vocals_right[padded_index];
  }
  env->ReleaseFloatArrayElements(result, output, 0);
  return result;
}
