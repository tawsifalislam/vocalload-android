// Vocalload v2.3 separation: Spleeter vocals-only via direct ONNX Runtime.
//
// Why not sherpa-onnx: sherpa 2.0.4's Spleeter post-processing returns
// garbage-scale spikes (max >70) for both fp16 and int8 models, while the
// same models through ORT with our own STFT/mask/iSTFT are clean. Sherpa's
// UVR route is ~44x slower than this on a desktop VM and unusable on the
// Realme C11 (33% after 1:53:56 in v2.2). See ../plan.md for benchmarks.
//
// Pipeline: STFT 4096/1024 periodic Hann -> magnitude bins 0..1023 ->
// vocals.fp16.onnx in 512-frame blocks (step 384) -> Wiener mask with
// accompaniment estimated as max(mix - vocals, 0) -> masked complex
// overlap-add -> iSTFT. Bins above 1023 (11.025 kHz) are zeroed, matching
// Spleeter's design.

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <string>
#include <vector>

#include "onnxruntime_c_api.h"

namespace {

constexpr int kFft = 4096;
constexpr int kHop = 1024;
constexpr int kBins = kFft / 2 + 1;   // 2049
constexpr int kModelBins = 1024;      // bins fed to / returned by model
constexpr int kBlockFrames = 512;
constexpr int kStepFast = 448;        // v2.4 speed
constexpr int kStepHigh = 256;        // v2.7 High: 50% overlap, cleaner mask
constexpr float kPi = 3.14159265358979323846f;

std::atomic<bool> g_cancelled{false};

void throwState(JNIEnv *env, const char *message) {
  jclass error = env->FindClass("java/lang/IllegalStateException");
  if (error != nullptr) env->ThrowNew(error, message);
}

struct CallbackState {
  JNIEnv *env;
  jobject callback;
  jmethodID method;
};

void reportProgress(CallbackState *state, int completed, int total) {
  if (state == nullptr || state->callback == nullptr) return;
  state->env->CallVoidMethod(state->callback, state->method, completed,
                             total);
}

// Iterative radix-2 FFT. inverse=true applies conjugate + 1/N scaling.
void fft(std::vector<std::complex<float>> &a, bool inverse) {
  const int n = static_cast<int>(a.size());
  for (int i = 1, j = 0; i < n; ++i) {
    int bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) std::swap(a[i], a[j]);
  }
  // Precomputed twiddles per stage (v2.4 micro-opt, no w*=wlen drift).
  static std::complex<float> twiddles[12][2048];
  static bool twiddles_ready = false;
  if (!twiddles_ready) {
    for (int stage = 0, len = 2; len <= 4096; len <<= 1, ++stage) {
      for (int j = 0; j < len / 2; ++j) {
        float ang = -2 * kPi * j / len;
        twiddles[stage][j] = {std::cos(ang), std::sin(ang)};
      }
    }
    twiddles_ready = true;
  }
  for (int stage = 0, len = 2; len <= n; len <<= 1, ++stage) {
    for (int i = 0; i < n; i += len) {
      for (int j = 0; j < len / 2; ++j) {
        std::complex<float> w = twiddles[stage][j];
        if (inverse) w = std::conj(w);
        std::complex<float> u = a[i + j];
        std::complex<float> v = a[i + j + len / 2] * w;
        a[i + j] = u + v;
        a[i + j + len / 2] = u - v;
      }
    }
  }
  if (inverse) {
    for (auto &x : a) x /= static_cast<float>(n);
  }
}

struct OrtApiHolder {
  const OrtApi *api = nullptr;
  void *library = nullptr;
  OrtEnv *env = nullptr;
  OrtSession *session = nullptr;
  OrtMemoryInfo *memory_info = nullptr;

  ~OrtApiHolder() {
    if (api != nullptr) {
      if (session != nullptr) api->ReleaseSession(session);
      if (memory_info != nullptr) api->ReleaseMemoryInfo(memory_info);
      if (env != nullptr) api->ReleaseEnv(env);
    }
    if (library != nullptr) dlclose(library);
  }

  bool check(OrtStatus *status, std::string *error) {
    if (status == nullptr) return true;
    *error = api->GetErrorMessage(status);
    api->ReleaseStatus(status);
    return false;
  }
};

bool loadOrt(OrtApiHolder *holder, const std::string &model_path,
             int num_threads, bool use_nnapi, std::string *error) {
  holder->library = dlopen("libonnxruntime.so", RTLD_NOW);
  if (holder->library == nullptr) {
    *error = "Could not load the bundled ONNX Runtime library.";
    return false;
  }
  using GetApiBase = const OrtApiBase *(*)();
  auto get_base = reinterpret_cast<GetApiBase>(
      dlsym(holder->library, "OrtGetApiBase"));
  if (get_base == nullptr) {
    *error = "Bundled ONNX Runtime has no OrtGetApiBase.";
    return false;
  }
  holder->api = get_base()->GetApi(ORT_API_VERSION);
  if (holder->api == nullptr) {
    *error = "Bundled ONNX Runtime is too old for this app.";
    return false;
  }
  const OrtApi *api = holder->api;
  if (!holder->check(api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "vocalload",
                                    &holder->env),
                     error)) {
    return false;
  }
  OrtSessionOptions *options = nullptr;
  if (!holder->check(api->CreateSessionOptions(&options), error)) {
    return false;
  }
  api->SetIntraOpNumThreads(options, std::max(1, std::min(4, num_threads)));
  api->SetInterOpNumThreads(options, 1);
  api->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL);
  if (use_nnapi) {
    // Optional A/B only; failure to append must not break CPU fallback.
    OrtStatus *status = api->SessionOptionsAppendExecutionProvider(
        options, "NNAPI", nullptr, nullptr, 0);
    if (status != nullptr) api->ReleaseStatus(status);
  }
  OrtStatus *status =
      api->CreateSession(holder->env, model_path.c_str(), options,
                         &holder->session);
  api->ReleaseSessionOptions(options);
  if (!holder->check(status, error)) return false;
  return holder->check(
      api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault,
                               &holder->memory_info),
      error);
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_vocalload_app_NativeSeparator_cancel(JNIEnv *, jobject) {
  g_cancelled.store(true);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_vocalload_app_NativeSeparator_separate(
    JNIEnv *env, jobject, jstring model_path, jfloatArray interleaved_audio,
    jint num_threads, jboolean use_nnapi, jint mode, jobject callback) {
  g_cancelled.store(false);
  if (model_path == nullptr || interleaved_audio == nullptr) {
    throwState(env, "The separation model or decoded audio is missing.");
    return nullptr;
  }
  const jsize value_count = env->GetArrayLength(interleaved_audio);
  if (value_count < 2 || value_count % 2 != 0) {
    throwState(env, "Decoded audio must contain stereo samples.");
    return nullptr;
  }
  const int sample_count = value_count / 2;

  const char *model_utf = env->GetStringUTFChars(model_path, nullptr);
  if (model_utf == nullptr) return nullptr;
  const std::string model(model_utf);
  env->ReleaseStringUTFChars(model_path, model_utf);

  OrtApiHolder holder;
  std::string error;
  if (!loadOrt(&holder, model, num_threads, use_nnapi == JNI_TRUE, &error)) {
    throwState(env, ("Could not load the separation model: " + error).c_str());
    return nullptr;
  }
  const OrtApi *api = holder.api;

  CallbackState callback_state{env, callback, nullptr};
  if (callback != nullptr) {
    jclass cls = env->GetObjectClass(callback);
    callback_state.method = env->GetMethodID(cls, "onProgress", "(II)V");
    env->DeleteLocalRef(cls);
    if (callback_state.method == nullptr) return nullptr;
  }

  // Deinterleave.
  std::vector<float> left(sample_count), right(sample_count);
  {
    std::vector<jfloat> interleaved(value_count);
    env->GetFloatArrayRegion(interleaved_audio, 0, value_count,
                             interleaved.data());
    if (env->ExceptionCheck()) return nullptr;
    for (int i = 0; i < sample_count; ++i) {
      left[i] = interleaved[2 * i];
      right[i] = interleaved[2 * i + 1];
    }
  }

  // Periodic Hann window + reflect padding of kFft/2 on both sides.
  std::vector<float> window(kFft);
  for (int i = 0; i < kFft; ++i) {
    window[i] = 0.5f - 0.5f * std::cos(2 * kPi * i / kFft);
  }
  const int padded = sample_count + kFft;
  const int frames = 1 + (padded - kFft) / kHop;
  auto padded_sample = [&](const std::vector<float> &channel, int index) {
    int pos = index - kFft / 2;
    if (pos < 0) pos = -pos;
    if (pos >= sample_count) pos = 2 * (sample_count - 1) - pos;
    pos = std::max(0, std::min(sample_count - 1, pos));
    return channel[pos];
  };

  // Spectrograms: [channel][frame][bin]
  std::vector<std::complex<float>> spec[2];
  for (int ch = 0; ch < 2; ++ch) {
    spec[ch].assign(static_cast<size_t>(frames) * kBins, {0, 0});
    const std::vector<float> &channel = ch == 0 ? left : right;
    std::vector<std::complex<float>> buffer(kFft);
    for (int f = 0; f < frames; ++f) {
      for (int i = 0; i < kFft; ++i) {
        buffer[i] = padded_sample(channel, f * kHop + i) * window[i];
      }
      fft(buffer, false);
      std::copy(buffer.begin(), buffer.begin() + kBins,
                spec[ch].begin() + static_cast<size_t>(f) * kBins);
    }
  }
  left.clear();
  right.clear();
  left.shrink_to_fit();
  right.shrink_to_fit();

  // Masked spectrogram accumulator + per-frame weight.
  std::vector<std::complex<float>> masked[2];
  masked[0].assign(spec[0].size(), {0, 0});
  masked[1].assign(spec[1].size(), {0, 0});
  std::vector<float> frame_weight(frames, 0.0f);

  const bool high = mode == 1;
  const int step_frames = high ? kStepHigh : kStepFast;
  // v2.8: music was still audible BEHIND speech in High (user C11 test).
  // The gap gate cannot fix that; the mask itself must reject music while
  // voice is present: higher Wiener exponent, accompaniment over-estimate
  // (bias against music), mask power-sharpening, low-mask floor crush.
  const float wiener_exp = high ? 3.5f : 3.0f;
  const float accomp_bias = high ? 1.4f : 1.25f;
  const float mask_gamma = high ? 1.5f : 1.3f;
  const float hf_restore = high ? 0.30f : 0.20f;
  const int total_blocks = (frames + step_frames - 1) / step_frames;
  // v2.7 mask smoothing state (temporal, per channel/bin)
  std::vector<float> prev_mask[2] = {std::vector<float>(kModelBins, 0.0f),
                                     std::vector<float>(kModelBins, 0.0f)};
  std::vector<float> input(2 * kBlockFrames * kModelBins);
  const int64_t input_shape[4] = {2, 1, kBlockFrames, kModelBins};

  for (int block = 0; block < total_blocks; ++block) {
    if (g_cancelled.load()) {
      jclass cancelled =
          env->FindClass("java/util/concurrent/CancellationException");
      if (cancelled != nullptr) {
        env->ThrowNew(cancelled, "Separation cancelled.");
      }
      return nullptr;
    }
    const int start = block * step_frames;
    const int length = std::min(kBlockFrames, frames - start);
    std::fill(input.begin(), input.end(), 0.0f);
    for (int ch = 0; ch < 2; ++ch) {
      for (int f = 0; f < length; ++f) {
        const std::complex<float> *row =
            &spec[ch][static_cast<size_t>(start + f) * kBins];
        float *dst = &input[(ch * kBlockFrames + f) * kModelBins];
        for (int b = 0; b < kModelBins; ++b) dst[b] = std::abs(row[b]);
      }
    }

    OrtValue *input_value = nullptr;
    OrtStatus *status = api->CreateTensorWithDataAsOrtValue(
        holder.memory_info, input.data(), input.size() * sizeof(float),
        input_shape, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &input_value);
    if (!holder.check(status, &error)) {
      throwState(env, ("Separation input failed: " + error).c_str());
      return nullptr;
    }
    const char *input_names[] = {"x"};
    const char *output_names[] = {"y"};
    OrtValue *output_value = nullptr;
    status = api->Run(holder.session, nullptr, input_names, &input_value, 1,
                      output_names, 1, &output_value);
    api->ReleaseValue(input_value);
    if (!holder.check(status, &error)) {
      throwState(env, ("Separation failed: " + error).c_str());
      return nullptr;
    }
    float *output = nullptr;
    status = api->GetTensorMutableData(
        output_value, reinterpret_cast<void **>(&output));
    if (!holder.check(status, &error) || output == nullptr) {
      api->ReleaseValue(output_value);
      throwState(env, "Separation model returned no output.");
      return nullptr;
    }

    for (int ch = 0; ch < 2; ++ch) {
      for (int f = 0; f < length; ++f) {
        const std::complex<float> *row =
            &spec[ch][static_cast<size_t>(start + f) * kBins];
        std::complex<float> *dst =
            &masked[ch][static_cast<size_t>(start + f) * kBins];
        const float *estimate =
            &output[(ch * kBlockFrames + f) * kModelBins];
        for (int b = 0; b < kModelBins; ++b) {
          const float mix_mag = input[(ch * kBlockFrames + f) * kModelBins + b];  // reuse magnitude
          const float vocal_mag = std::max(0.0f, estimate[b]);
          const float accomp_mag =
              accomp_bias * std::max(0.0f, mix_mag - vocal_mag);
          const float vp = std::pow(vocal_mag, wiener_exp);
          float mask = vp / (vp + std::pow(accomp_mag, wiener_exp) + 1e-10f);
          // Sharpen: mid masks (voice+music mixed bins) pushed down hard,
          // confident voice bins stay near 1.
          mask = std::pow(mask, mask_gamma);
          // Crush low masks (mostly-music bins) toward silence.
          if (mask < 0.20f) mask *= mask / 0.20f;
          // Asymmetric smoothing: fall fast (cut music onset/offset bleed),
          // rise slower (avoid musical-noise glitch).
          const float follow = mask < prev_mask[ch][b] ? 0.85f : 0.60f;
          mask = follow * mask + (1.0f - follow) * prev_mask[ch][b];
          prev_mask[ch][b] = mask;
          dst[b] += row[b] * mask;
          if (b == kModelBins - 1) {
            // Restore >11 kHz from mix, gated by vocal mask (decaying).
            for (int hb = kModelBins; hb < kBins; ++hb) {
              const float decay = std::exp(-(hb - kModelBins) / 600.0f);
              dst[hb] += row[hb] * mask * mask * hf_restore * decay;  // v2.8: mask^2, less cymbal/music
            }
          }
        }
        // Bins >= kModelBins: v2.7 HF restore above.
      }
    }
    api->ReleaseValue(output_value);
    for (int f = 0; f < length; ++f) frame_weight[start + f] += 1.0f;
    reportProgress(&callback_state, block + 1, total_blocks);
    if (env->ExceptionCheck()) return nullptr;
  }

  // iSTFT with window-sum normalization, then strip padding.
  std::vector<float> result(value_count);
  for (int ch = 0; ch < 2; ++ch) {
    std::vector<float> signal(padded, 0.0f);
    std::vector<float> norm(padded, 0.0f);
    std::vector<std::complex<float>> buffer(kFft);
    for (int f = 0; f < frames; ++f) {
      const float weight = std::max(1.0f, frame_weight[f]);
      const std::complex<float> *row =
          &masked[ch][static_cast<size_t>(f) * kBins];
      buffer[0] = row[0] / weight;
      for (int b = 1; b < kBins; ++b) {
        buffer[b] = row[b] / weight;
        buffer[kFft - b] = std::conj(row[b]) / weight;
      }
      fft(buffer, true);
      for (int i = 0; i < kFft; ++i) {
        signal[f * kHop + i] += buffer[i].real() * window[i];
        norm[f * kHop + i] += window[i] * window[i];
      }
    }
    for (int i = 0; i < sample_count; ++i) {
      const int pos = i + kFft / 2;
      float sample = signal[pos] / std::max(norm[pos], 1e-10f);
      // Guard: a broken model must fail loudly, never save clipped garbage.
      if (!(std::fabs(sample) <= 4.0f)) {
        throwState(env,
                   "The separation model returned invalid samples. "
                   "Please try again.");
        return nullptr;
      }
      result[2 * i + ch] = sample;
    }
  }

  jfloatArray out = env->NewFloatArray(value_count);
  if (out == nullptr) return nullptr;
  env->SetFloatArrayRegion(out, 0, value_count, result.data());
  return out;
}
