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
    JNIEnv *env, jobject, jstring model_path, jfloatArray interleaved_audio,
    jint num_threads,
    jobject callback) {
  if (model_path == nullptr || interleaved_audio == nullptr) {
    throwState(env, "The model or decoded audio is missing.");
    return nullptr;
  }

  const jsize value_count = env->GetArrayLength(interleaved_audio);
  if (value_count < 2 || value_count % 2 != 0) {
    throwState(env, "Decoded audio must contain stereo samples.");
    return nullptr;
  }

  const char *model_utf = env->GetStringUTFChars(model_path, nullptr);
  if (model_utf == nullptr) return nullptr;
  const std::string model(model_utf);
  env->ReleaseStringUTFChars(model_path, model_utf);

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
  config.model.uvr.model = model.c_str();
  config.model.num_threads = std::max(1, std::min(4, static_cast<int32_t>(num_threads)));
  config.model.provider = "cpu";
  const void *engine = create(&config);
  if (engine == nullptr) {
    dlclose(library);
    throwState(env, "sherpa-onnx could not load the downloaded UVR model.");
    return nullptr;
  }

  std::vector<float> interleaved(value_count);
  env->GetFloatArrayRegion(interleaved_audio, 0, value_count, interleaved.data());
  if (env->ExceptionCheck()) {
    destroy(engine);
    dlclose(library);
    return nullptr;
  }
  const int32_t sample_count = value_count / 2;
  std::vector<float> left(sample_count);
  std::vector<float> right(sample_count);
  for (int32_t i = 0; i < sample_count; ++i) {
    left[i] = interleaved[2 * i];
    right[i] = interleaved[2 * i + 1];
  }
  const float *channels[] = {left.data(), right.data()};

  CallbackState callback_state{env, callback, nullptr};
  if (callback != nullptr) {
    jclass callback_class = env->GetObjectClass(callback);
    callback_state.method = env->GetMethodID(callback_class, "onProgress", "(II)V");
    env->DeleteLocalRef(callback_class);
    if (callback_state.method == nullptr) {
      destroy(engine);
      dlclose(library);
      return nullptr;
    }
  }

  const SeparationOutput *separated = process(
      engine, channels, 2, sample_count, 44100,
      callback == nullptr ? nullptr : reportProgress, &callback_state);
  if (separated == nullptr || separated->num_stems < 2 ||
      separated->stems[1].num_channels < 1 ||
      separated->stems[1].sample_count != sample_count) {
    if (separated != nullptr) destroy_output(separated);
    destroy(engine);
    dlclose(library);
    if (!env->ExceptionCheck()) {
      throwState(env, "sherpa-onnx source separation returned no instrumental stem.");
    }
    return nullptr;
  }

  const Stem &instrumental_stem = separated->stems[1];
  const int32_t output_samples = instrumental_stem.sample_count;
  const int32_t output_channels = instrumental_stem.num_channels;
  jfloatArray result = env->NewFloatArray(output_samples * 2);
  if (result != nullptr) {
    std::vector<float> output(output_samples * 2);
    for (int32_t i = 0; i < output_samples; ++i) {
      output[2 * i] = left[i] - instrumental_stem.samples[0][i];
      output[2 * i + 1] =
          right[i] - (output_channels > 1 ? instrumental_stem.samples[1][i]
                                          : instrumental_stem.samples[0][i]);
    }
    env->SetFloatArrayRegion(result, 0, output_samples * 2, output.data());
  }

  destroy_output(separated);
  destroy(engine);
  dlclose(library);
  return result;
}
