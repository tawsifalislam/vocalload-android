// Vocalload v3.0 separation: MRX dialogue/music/effects via direct
// ONNX Runtime, replacing Spleeter (v2.3-v2.9).
//
// Why: background music remained audible behind talking voice with
// Spleeter + masking; stronger masking thinned the voice. Desktop
// bake-off 2026-12-22 (real speech + synthetic music, SNR +4/-2 dB):
//   SCNet      resid -41/-45 dB, SI-SDR 26.8/24.0, but ~1.47 GB RSS
//              desktop -> impossible on the 2-3 GB Realme C11.
//   MRX 3 s    resid -20.5/-24.9, SI-SDR 17.8/14.1, voice gain 0.97,
//              peak RSS 548 MB desktop with graph-opt disabled
//              (native estimate +180-250 MB) -> shippable.
//   Spleeter   resid -23.0/-29.8, SI-SDR 15.5/12.2, gain 0.94.
// MRX preserves voice far better; its residual-music gap is partly
// closed by sum-preserving mask sharpening (below). DeepFilterNet3
// post was measured and dropped: only +0.2-0.3 dB residual gain after
// MRX and it suppresses sustained singing.
//
// Model: MRX (Petermann et al., MERL, MIT) int8 ONNX export by audiojs
// (huggingface.co/audiojs/mrx), 31,287,081 bytes, downloaded on first
// use and SHA-256 verified in ModelCache.kt. Attribution: MRX by
// Darius Petermann, Gordon Wichern, Zhong-Qiu Wang and Jonathan
// Le Roux (MERL); ONNX export and compaction by audiojs.
//
// Pipeline (matches the measured desktop pipeline exactly):
// 3 s chunks, 1 s linear crossfade; per channel: RMS normalize to
// -27 dBFS (approximation of upstream -27 LUFS), magnitude STFTs at
// 1024/2048/8192 (periodic Hann, hop 256, center reflect pad,
// 1/sqrt(n) scale) -> MRX masks [music, speech, sfx] per resolution
// -> sum-preserving sharpening
//      m' = (ms + mm + max(msfx,0)) / (1 + ((bias*mm)/ms)^p)
//    Fast p=3 bias=2.0, High p=6 bias=5.0 (2026-12-23 stronger sweep:
//    High p3/b2 residual -22.0/-26.6 dB SI-SDR 17.9/14.0; p6/b5
//    -23.2/-28.0 dB SI-SDR 17.5/13.5, then spectral subtraction below
//    takes High to -32.3/-40.8 dB at SI-SDR 13.6/9.5, gain 0.90/0.81;
//    raw ratio sharpening without sum preservation destroys output
//    because MRX masks are not a partition of unity)
// -> per-resolution iSTFT of m'*spec, summed. High mode additionally
//    reconstructs the music stem (mm*spec) and applies spectral
//    magnitude subtraction (STFT 2048/hop 512, beta=1.5, floor 0.02:
//    |V|' = max(|V| - 1.5|M|, 0.02|V|), vocal phase) — this is what
//    mutes music under speech; measured trade-off is thinner voice.
//    Phase-invert subtraction, second MRX pass and binary masks were
//    measured 2026-12-23 and rejected (see v30-stronger/NOTES.md).
// -> inverse gain.
// ORT session: graph optimization DISABLED + CPU arena/mem-pattern
// off. This is load-bearing for RAM: it stops ORT folding int8
// Cast+scale into fp32 weights (desktop peak 548 MB vs 696 MB,
// output identical).
//
// Three modes (2026-12-23 user pick from A/B clips):
//   mode 0 Fast     v3.1 mono mid-channel MRX p3/b2 + specsub
//                   beta=1.25, 0.5 s overlap (was stereo, 1 s):
//                   desktop 13.6 s clip 12.5 s -> 6.3 s, corr vs
//                   stereo output 0.993. User C11: v3.0 Fast slow+hot.
//                   (resid -38.3 dB, SI-SDR 10.24, gain 0.835)
//   mode 1 High     MRX p6/b5 + spectralSubtract beta=1.5
//                   (resid -40.8 dB, SI-SDR 9.46, gain 0.811)
//   mode 3 Balanced ensemble (MRX p6/b5 TF-geomean with Spleeter
//                   v2.9-Fast) + spectralSubtract beta=1.0
//                   (resid -38.8 dB, SI-SDR 10.21, gain 0.828)
// Balanced needs the Spleeter vocals.fp16.onnx model (19,681,017 B,
// downloaded on first Balanced use only, ModelCache.kt); Fast/High
// never download it. MRX and Spleeter sessions run sequentially
// (MRX session released before Spleeter loads) to cap peak RAM.
// Spleeter runs in 15 s cores + 2 s context inside the segment so
// its spectrograms stay ~55 MB instead of ~350 MB for a 124 s
// segment; the measured desktop pipeline was whole-file, so core
// boundaries are a (small, desktop-checked) deviation. Switching
// the shipped High variant is one line in ProcessingService.kt
// (HIGH_VARIANT).

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <string>
#include <thread>
#include <vector>

#include "onnxruntime_c_api.h"

namespace {

constexpr int kSampleRate = 44100;
constexpr int kChunkSamples = 3 * kSampleRate;    // 132300
constexpr int kOverlapSamples = kSampleRate;      // 1 s crossfade (High/Balanced)
constexpr int kFastOverlapSamples = kSampleRate / 2;  // Fast: 0.5 s
constexpr int kHop = 256;
constexpr int kResolutions[3] = {1024, 2048, 8192};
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

// Iterative radix-2 FFT (n up to 8192). inverse=true: conjugate + 1/N.
void fft(std::vector<std::complex<float>> &a, bool inverse) {
  const int n = static_cast<int>(a.size());
  for (int i = 1, j = 0; i < n; ++i) {
    int bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) std::swap(a[i], a[j]);
  }
  static std::complex<float> twiddles[13][4096];
  static bool twiddles_ready = false;
  if (!twiddles_ready) {
    for (int stage = 0, len = 2; len <= 8192; len <<= 1, ++stage) {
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


// Real FFT via half-size complex FFT (STFT/iSTFT dominate DSP cost;
// this halves it vs full complex FFT of real input).
// in: n real samples; out: n/2+1 complex bins, unnormalized.
void rfft(const float *in, int n, std::complex<float> *out,
          std::vector<std::complex<float>> &scratch) {
  const int m = n / 2;
  scratch.resize(m);
  for (int j = 0; j < m; ++j) scratch[j] = {in[2 * j], in[2 * j + 1]};
  fft(scratch, false);
  for (int k = 0; k < m; ++k) {
    const std::complex<float> zk = scratch[k];
    const std::complex<float> zmk = std::conj(scratch[(m - k) % m]);
    const std::complex<float> even = 0.5f * (zk + zmk);
    const std::complex<float> odd =
        std::complex<float>(0.0f, -0.5f) * (zk - zmk);
    const float ang = -2 * kPi * k / n;
    const std::complex<float> w(std::cos(ang), std::sin(ang));
    out[k] = even + w * odd;
  }
  out[m] = {scratch[0].real() - scratch[0].imag(), 0.0f};
}

// Inverse of rfft with 1/n scaling (matches fft(inverse) convention):
// in: n/2+1 bins; out: n real samples.
void irfft(const std::complex<float> *in, int n, float *out,
           std::vector<std::complex<float>> &scratch) {
  const int m = n / 2;
  scratch.resize(m);
  for (int k = 0; k < m; ++k) {
    const std::complex<float> xk = in[k];
    const std::complex<float> xmk = std::conj(in[m - k]);
    const std::complex<float> even = 0.5f * (xk + xmk);
    const float ang = 2 * kPi * k / n;
    const std::complex<float> wconj(std::cos(ang), std::sin(ang));
    const std::complex<float> odd = wconj * 0.5f * (xk - xmk);
    scratch[k] = even + std::complex<float>(0.0f, 1.0f) * odd;
  }
  fft(scratch, true);  // 1/m scaling; E/O reconstruction absorbs the rest
  for (int j = 0; j < m; ++j) {
    out[2 * j] = scratch[j].real();
    out[2 * j + 1] = scratch[j].imag();
  }
}

// numpy 'reflect' index mapping for a signal of the given length.
int reflectIndex(int index, int length) {
  if (length <= 1) return 0;
  const int period = 2 * (length - 1);
  int pos = index % period;
  if (pos < 0) pos += period;
  if (pos >= length) pos = period - pos;
  return pos;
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
             int num_threads, std::string *error,
             bool graph_opt_all = false) {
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
  (void)api->SetIntraOpNumThreads(options, std::max(1, std::min(4, num_threads)));
  (void)api->SetInterOpNumThreads(options, 1);
  // MRX: load-bearing for RAM on the C11 (see header): do not fold
  // the int8 weights into fp32, do not keep an arena. Spleeter fp16
  // keeps the v2.9 shipping config (graph opt ALL, arena on).
  (void)api->SetSessionGraphOptimizationLevel(
      options, graph_opt_all ? ORT_ENABLE_ALL : ORT_DISABLE_ALL);
  // Arena/mem-pattern off for both models: desktop peak RSS on a
  // 122 s segment was 744 MB (ensemble) / 824 MB (combo) with the
  // v2.9 arena-on Spleeter config vs 593 MB specsub; arena-off is
  // the cheap cut (see option-costs.md). Spleeter keeps graph-opt
  // ALL as in v2.9.
  OrtStatus *status = api->DisableCpuMemArena(options);
  if (status != nullptr) api->ReleaseStatus(status);
  status = api->DisableMemPattern(options);
  if (status != nullptr) api->ReleaseStatus(status);
  status =
      api->CreateSession(holder->env, model_path.c_str(), options,
                         &holder->session);
  api->ReleaseSessionOptions(options);
  if (!holder->check(status, error)) return false;
  return holder->check(
      api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault,
                               &holder->memory_info),
      error);
}

// Spectral magnitude subtraction: |V|' = max(|V| - beta|M|, floor|V|),
// vocal phase kept. STFT 2048 / hop 512, periodic Hann, reflect pad,
// 1/sqrt(n) scale — matches the measured desktop pipeline
// (v30-stronger/stronger2.py spec_sub). In-place on speech.
void spectralSubtract(std::vector<float> &speech,
                      const std::vector<float> &music, int seg_len,
                      float beta, float floor_gain) {
  constexpr int n = 2048;
  constexpr int hop = 512;
  const int bins = n / 2 + 1;
  const int frames = 1 + seg_len / hop;
  const float scale = 1.0f / std::sqrt(static_cast<float>(n));
  std::vector<float> window(n);
  for (int i = 0; i < n; ++i) {
    window[i] = 0.5f - 0.5f * std::cos(2 * kPi * i / n);
  }
  const int out_len = (frames - 1) * hop + n;
  std::vector<float> ola(out_len, 0.0f);
  std::vector<float> env(out_len, 0.0f);
  std::vector<float> frame_in(n);
  std::vector<std::complex<float>> spec_v(bins), spec_m(bins), scratch;
  std::vector<float> frame_out(n);
  for (int f = 0; f < frames; ++f) {
    for (int i = 0; i < n; ++i) {
      const int pos = reflectIndex(f * hop + i - n / 2, seg_len);
      frame_in[i] = speech[pos] * window[i];
    }
    rfft(frame_in.data(), n, spec_v.data(), scratch);
    for (int i = 0; i < n; ++i) {
      const int pos = reflectIndex(f * hop + i - n / 2, seg_len);
      frame_in[i] = music[pos] * window[i];
    }
    rfft(frame_in.data(), n, spec_m.data(), scratch);
    for (int b = 0; b < bins; ++b) {
      const float mag_v = std::abs(spec_v[b]) * scale;
      const float mag_m = std::abs(spec_m[b]) * scale;
      const float mag = std::max(mag_v - beta * mag_m, floor_gain * mag_v);
      const float gain = mag_v > 0.0f ? mag / mag_v : 0.0f;
      spec_v[b] *= gain;  // unscaled rfft, as in mask reconstruction
    }
    irfft(spec_v.data(), n, frame_out.data(), scratch);
    for (int i = 0; i < n; ++i) {
      const float w = window[i];
      ola[f * hop + i] += frame_out[i] * w;
      env[f * hop + i] += w * w;
    }
  }
  const int pad = n / 2;
  for (int i = 0; i < seg_len; ++i) {
    const int pos = pad + i;
    const float denom = env[pos] > 1e-10f ? env[pos] : 1.0f;
    speech[i] = ola[pos] / denom;
  }
}

// TF geomean ensemble: |out| = sqrt(|a| * |b|), phase of a (MRX).
// STFT 2048 / hop 512 framing identical to spectralSubtract; matches
// v30-stronger/stronger2.py tf_combine(mode="geomean"). In-place on a.
void tfCombineGeomean(std::vector<float> &a, const std::vector<float> &b,
                      int seg_len) {
  constexpr int n = 2048;
  constexpr int hop = 512;
  const int bins = n / 2 + 1;
  const int frames = 1 + seg_len / hop;
  std::vector<float> window(n);
  for (int i = 0; i < n; ++i) {
    window[i] = 0.5f - 0.5f * std::cos(2 * kPi * i / n);
  }
  const int out_len = (frames - 1) * hop + n;
  std::vector<float> ola(out_len, 0.0f);
  std::vector<float> env(out_len, 0.0f);
  std::vector<float> frame_in(n);
  std::vector<std::complex<float>> spec_a(bins), spec_b(bins), scratch;
  std::vector<float> frame_out(n);
  for (int f = 0; f < frames; ++f) {
    for (int i = 0; i < n; ++i) {
      const int pos = reflectIndex(f * hop + i - n / 2, seg_len);
      frame_in[i] = a[pos] * window[i];
    }
    rfft(frame_in.data(), n, spec_a.data(), scratch);
    for (int i = 0; i < n; ++i) {
      const int pos = reflectIndex(f * hop + i - n / 2, seg_len);
      frame_in[i] = b[pos] * window[i];
    }
    rfft(frame_in.data(), n, spec_b.data(), scratch);
    for (int bin = 0; bin < bins; ++bin) {
      const float mag_a = std::abs(spec_a[bin]);
      const float gain =
          mag_a > 0.0f ? std::sqrt(std::abs(spec_b[bin]) / mag_a) : 0.0f;
      spec_a[bin] *= gain;
    }
    irfft(spec_a.data(), n, frame_out.data(), scratch);
    for (int i = 0; i < n; ++i) {
      const float w = window[i];
      ola[f * hop + i] += frame_out[i] * w;
      env[f * hop + i] += w * w;
    }
  }
  const int pad = n / 2;
  for (int i = 0; i < seg_len; ++i) {
    const int pos = pad + i;
    const float denom = env[pos] > 1e-10f ? env[pos] : 1.0f;
    a[i] = ola[pos] / denom;
  }
}

// Spleeter v2.9-Fast pipeline (exact port of v29-push
// vocalload_sep.cpp Fast mode, which produced the ensemble A/B
// segment): STFT 4096/1024 periodic Hann, unscaled magnitudes, bins
// 0..1023, blocks of 512 frames step 448, Wiener exp 3.4 / bias 1.4
// with frequency-weighted bias, gamma 1.5, crush 0.25, residual
// subtraction 0.15, stereo coherence 0.35, HF restore 0.15*mask^2,
// asymmetric smoothing 0.88/0.55, accomp = max(mix - vocals, 0).
// One core (<= ~19 s) at a time; see spleeterSeparate for chunking.
constexpr int kSpleeterFft = 4096;
constexpr int kSpleeterHop = 1024;
constexpr int kSpleeterBins = kSpleeterFft / 2 + 1;  // 2049
constexpr int kSpleeterModelBins = 1024;
constexpr int kSpleeterBlockFrames = 512;
constexpr int kSpleeterStep = 448;

bool spleeterCore(OrtApiHolder *holder, const float *in_left,
                  const float *in_right, int sample_count, float *out_left,
                  float *out_right, CallbackState *callback_state,
                  int progress_base, int progress_span, int blocks_before,
                  int blocks_total, std::string *error) {
  const OrtApi *api = holder->api;
  const float *channels[2] = {in_left, in_right};
  float *outputs[2] = {out_left, out_right};
  std::vector<float> window(kSpleeterFft);
  for (int i = 0; i < kSpleeterFft; ++i) {
    window[i] = 0.5f - 0.5f * std::cos(2 * kPi * i / kSpleeterFft);
  }
  const int padded = sample_count + kSpleeterFft;
  const int frames = 1 + (padded - kSpleeterFft) / kSpleeterHop;
  auto padded_sample = [&](const float *channel, int index) {
    int pos = index - kSpleeterFft / 2;
    if (pos < 0) pos = -pos;
    if (pos >= sample_count) pos = 2 * (sample_count - 1) - pos;
    pos = std::max(0, std::min(sample_count - 1, pos));
    return channel[pos];
  };
  std::vector<std::complex<float>> spec[2];
  for (int ch = 0; ch < 2; ++ch) {
    spec[ch].assign(static_cast<size_t>(frames) * kSpleeterBins, {0, 0});
    std::vector<std::complex<float>> buffer(kSpleeterFft);
    for (int f = 0; f < frames; ++f) {
      for (int i = 0; i < kSpleeterFft; ++i) {
        buffer[i] = padded_sample(channels[ch], f * kSpleeterHop + i) *
                    window[i];
      }
      fft(buffer, false);
      std::copy(buffer.begin(), buffer.begin() + kSpleeterBins,
                spec[ch].begin() + static_cast<size_t>(f) * kSpleeterBins);
    }
  }
  std::vector<std::complex<float>> masked[2];
  masked[0].assign(spec[0].size(), {0, 0});
  masked[1].assign(spec[1].size(), {0, 0});
  std::vector<float> frame_weight(frames, 0.0f);
  std::vector<float> prev_mask[2] = {
      std::vector<float>(kSpleeterModelBins, 0.0f),
      std::vector<float>(kSpleeterModelBins, 0.0f)};
  std::vector<float> input(2 * kSpleeterBlockFrames * kSpleeterModelBins);
  const int64_t input_shape[4] = {2, 1, kSpleeterBlockFrames,
                                  kSpleeterModelBins};
  const int total_blocks = (frames + kSpleeterStep - 1) / kSpleeterStep;
  for (int block = 0; block < total_blocks; ++block) {
    if (g_cancelled.load()) {
      *error = "cancelled";
      return false;
    }
    const int start = block * kSpleeterStep;
    const int length = std::min(kSpleeterBlockFrames, frames - start);
    std::fill(input.begin(), input.end(), 0.0f);
    for (int ch = 0; ch < 2; ++ch) {
      for (int f = 0; f < length; ++f) {
        const std::complex<float> *row =
            &spec[ch][static_cast<size_t>(start + f) * kSpleeterBins];
        float *dst = &input[(ch * kSpleeterBlockFrames + f) *
                            kSpleeterModelBins];
        for (int b = 0; b < kSpleeterModelBins; ++b) dst[b] = std::abs(row[b]);
      }
    }
    OrtValue *input_value = nullptr;
    OrtStatus *status = api->CreateTensorWithDataAsOrtValue(
        holder->memory_info, input.data(), input.size() * sizeof(float),
        input_shape, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &input_value);
    if (!holder->check(status, error)) return false;
    const char *input_names[] = {"x"};
    const char *output_names[] = {"y"};
    OrtValue *output_value = nullptr;
    status = api->Run(holder->session, nullptr, input_names, &input_value, 1,
                      output_names, 1, &output_value);
    api->ReleaseValue(input_value);
    if (!holder->check(status, error)) return false;
    float *output = nullptr;
    status = api->GetTensorMutableData(
        output_value, reinterpret_cast<void **>(&output));
    if (!holder->check(status, error) || output == nullptr) {
      api->ReleaseValue(output_value);
      *error = "Spleeter model returned no output.";
      return false;
    }
    for (int ch = 0; ch < 2; ++ch) {
      for (int f = 0; f < length; ++f) {
        const std::complex<float> *row =
            &spec[ch][static_cast<size_t>(start + f) * kSpleeterBins];
        std::complex<float> *dst =
            &masked[ch][static_cast<size_t>(start + f) * kSpleeterBins];
        const float *estimate =
            &output[(ch * kSpleeterBlockFrames + f) * kSpleeterModelBins];
        const std::complex<float> *other_row =
            &spec[1 - ch][static_cast<size_t>(start + f) * kSpleeterBins];
        for (int b = 0; b < kSpleeterModelBins; ++b) {
          const float mix_mag =
              input[(ch * kSpleeterBlockFrames + f) * kSpleeterModelBins + b];
          const float vocal_mag = std::max(0.0f, estimate[b]);
          float freq_bias = 1.0f;
          if (b < 28) {
            const float t = std::max(0.0f, (28.0f - b) / 20.0f);
            freq_bias = 1.0f + 0.30f * std::min(1.0f, t);
          } else if (b > 450) {
            const float t = std::min(1.0f, (b - 450.0f) / 200.0f);
            freq_bias = 1.0f + 0.20f * t;
          }
          const float accomp_mag =
              1.40f * freq_bias * std::max(0.0f, mix_mag - vocal_mag);
          const float vp = std::pow(vocal_mag, 3.4f);
          float mask = vp / (vp + std::pow(accomp_mag, 3.4f) + 1e-10f);
          mask = std::pow(mask, 1.5f);
          if (mask < 0.25f) mask *= mask / 0.25f;
          mask = std::max(0.0f, mask - 0.15f * (1.0f - mask));
          const float other_mag = std::abs(other_row[b]);
          const float denom = mix_mag * other_mag + 1e-10f;
          const float cos_phase =
              (row[b] * std::conj(other_row[b])).real() / denom;
          const float incoh = 1.0f - std::max(0.0f, cos_phase);
          mask *= 1.0f - 0.35f * incoh * std::sqrt(1.0f - mask);
          const float follow = mask < prev_mask[ch][b] ? 0.88f : 0.55f;
          mask = follow * mask + (1.0f - follow) * prev_mask[ch][b];
          prev_mask[ch][b] = mask;
          dst[b] += row[b] * mask;
          if (b == kSpleeterModelBins - 1) {
            for (int hb = kSpleeterModelBins; hb < kSpleeterBins; ++hb) {
              const float decay = std::exp(-(hb - kSpleeterModelBins) / 600.0f);
              dst[hb] += row[hb] * mask * mask * 0.15f * decay;
            }
          }
        }
      }
    }
    api->ReleaseValue(output_value);
    for (int f = 0; f < length; ++f) frame_weight[start + f] += 1.0f;
    if (blocks_total > 0) {
      reportProgress(callback_state,
                     progress_base + progress_span * (blocks_before + block + 1) /
                                         blocks_total,
                     progress_base + progress_span);
    }
  }
  for (int ch = 0; ch < 2; ++ch) {
    std::vector<float> signal(padded, 0.0f);
    std::vector<float> norm(padded, 0.0f);
    std::vector<std::complex<float>> buffer(kSpleeterFft);
    for (int f = 0; f < frames; ++f) {
      const float weight = std::max(1.0f, frame_weight[f]);
      const std::complex<float> *row =
          &masked[ch][static_cast<size_t>(f) * kSpleeterBins];
      buffer[0] = row[0] / weight;
      for (int b = 1; b < kSpleeterBins; ++b) {
        buffer[b] = row[b] / weight;
        buffer[kSpleeterFft - b] = std::conj(row[b]) / weight;
      }
      fft(buffer, true);
      for (int i = 0; i < kSpleeterFft; ++i) {
        signal[f * kSpleeterHop + i] += buffer[i].real() * window[i];
        norm[f * kSpleeterHop + i] += window[i] * window[i];
      }
    }
    for (int i = 0; i < sample_count; ++i) {
      const int pos = i + kSpleeterFft / 2;
      outputs[ch][i] = signal[pos] / std::max(norm[pos], 1e-10f);
    }
  }
  return true;
}

// Spleeter over a whole app segment in 15 s cores + 2 s context
// (context trimmed, mask smoothing warms up inside it). A segment
// of <= 19 s is a single core = the measured whole-file pipeline.
bool spleeterSeparate(OrtApiHolder *holder,
                      const std::vector<float> channels[2],
                      std::vector<float> outputs[2],
                      CallbackState *callback_state, int progress_base,
                      int progress_span, std::string *error) {
  const int sample_count = static_cast<int>(channels[0].size());
  constexpr int kCore = 15 * kSampleRate;
  constexpr int kContext = 2 * kSampleRate;
  struct Core { int start, end, seg_start, seg_end, blocks; };
  std::vector<Core> cores;
  int blocks_total = 0;
  for (int start = 0; start < sample_count; start += kCore) {
    Core core;
    core.start = start;
    core.end = std::min(start + kCore, sample_count);
    core.seg_start = std::max(0, start - kContext);
    core.seg_end = std::min(sample_count, core.end + kContext);
    const int frames = 1 + (core.seg_end - core.seg_start) / kSpleeterHop;
    core.blocks = (frames + kSpleeterStep - 1) / kSpleeterStep;
    blocks_total += core.blocks;
    cores.push_back(core);
    if (core.end >= sample_count) break;
  }
  int blocks_before = 0;
  std::vector<float> core_out[2];
  for (const Core &core : cores) {
    const int seg_len = core.seg_end - core.seg_start;
    core_out[0].assign(seg_len, 0.0f);
    core_out[1].assign(seg_len, 0.0f);
    if (!spleeterCore(holder, channels[0].data() + core.seg_start,
                      channels[1].data() + core.seg_start, seg_len,
                      core_out[0].data(), core_out[1].data(),
                      callback_state, progress_base, progress_span,
                      blocks_before, blocks_total, error)) {
      return false;
    }
    blocks_before += core.blocks;
    for (int ch = 0; ch < 2; ++ch) {
      std::copy(core_out[ch].begin() + (core.start - core.seg_start),
                core_out[ch].begin() + (core.end - core.seg_start),
                outputs[ch].begin() + core.start);
    }
  }
  return true;
}

// One MRX chunk, one channel. input/output: seg_len mono samples.
// Returns false with error set on failure; cancelled flag checked by
// caller between chunks.
// specsub_beta > 0: spectral subtraction inside the chunk (mode 1).
// music_output != nullptr: also return the music stem (mode 3,
// subtraction happens after the ensemble combine instead).
bool mrxChannel(OrtApiHolder *holder, const float *input, int seg_len,
                bool high, float specsub_beta, float *music_output,
                float *output, std::string *error) {
  const OrtApi *api = holder->api;
  // RMS normalize to -27 dBFS (approximation of upstream -27 LUFS).
  double sum_sq = 0.0;
  for (int i = 0; i < seg_len; ++i) sum_sq += double(input[i]) * input[i];
  const double rms = std::sqrt(sum_sq / std::max(1, seg_len)) + 1e-12;
  const float gain = static_cast<float>(std::pow(10.0, -27.0 / 20.0) / rms);
  std::vector<float> xn(seg_len);
  for (int i = 0; i < seg_len; ++i) xn[i] = input[i] * gain;

  const int frames = 1 + seg_len / kHop;
  struct Resolution {
    int n;
    int bins;
    std::vector<float> window;
    std::vector<std::complex<float>> spec;  // [bin * frames + frame]
    std::vector<float> mag;                 // [bin * frames + frame]
  };
  Resolution res[3];
  for (int r = 0; r < 3; ++r) {
    const int n = kResolutions[r];
    res[r].n = n;
    res[r].bins = n / 2 + 1;
    res[r].window.resize(n);
    for (int i = 0; i < n; ++i) {
      res[r].window[i] = 0.5f - 0.5f * std::cos(2 * kPi * i / n);
    }
    res[r].spec.assign(static_cast<size_t>(res[r].bins) * frames, {0, 0});
    res[r].mag.assign(static_cast<size_t>(res[r].bins) * frames, 0.0f);
    const float scale = 1.0f / std::sqrt(static_cast<float>(n));
    std::vector<float> frame_in(n);
    std::vector<std::complex<float>> frame_out(res[r].bins);
    std::vector<std::complex<float>> scratch;
    for (int f = 0; f < frames; ++f) {
      for (int i = 0; i < n; ++i) {
        const int pos = reflectIndex(f * kHop + i - n / 2, seg_len);
        frame_in[i] = xn[pos] * res[r].window[i];
      }
      rfft(frame_in.data(), n, frame_out.data(), scratch);
      for (int b = 0; b < res[r].bins; ++b) {
        const std::complex<float> value = frame_out[b] * scale;
        res[r].spec[static_cast<size_t>(b) * frames + f] = value;
        res[r].mag[static_cast<size_t>(b) * frames + f] = std::abs(value);
      }
    }
  }

  OrtValue *input_values[3] = {nullptr, nullptr, nullptr};
  const char *input_names[3] = {"mag_1024", "mag_2048", "mag_8192"};
  const char *output_names[3] = {"mask_1024", "mask_2048", "mask_8192"};
  for (int r = 0; r < 3; ++r) {
    const int64_t shape[3] = {1, res[r].bins, frames};
    OrtStatus *status = api->CreateTensorWithDataAsOrtValue(
        holder->memory_info, res[r].mag.data(),
        res[r].mag.size() * sizeof(float), shape, 3,
        ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &input_values[r]);
    if (!holder->check(status, error)) {
      for (auto *value : input_values) {
        if (value != nullptr) api->ReleaseValue(value);
      }
      return false;
    }
  }
  OrtValue *output_values[3] = {nullptr, nullptr, nullptr};
  OrtStatus *status = api->Run(holder->session, nullptr, input_names,
                               input_values, 3, output_names, 3,
                               output_values);
  for (auto *value : input_values) api->ReleaseValue(value);
  if (!holder->check(status, error)) return false;

  const float sharp_p = high ? 6.0f : 3.0f;
  const float sharp_bias = high ? 5.0f : 2.0f;
  const bool want_music = specsub_beta > 0.0f || music_output != nullptr;
  std::vector<float> speech(seg_len, 0.0f);
  std::vector<float> music(seg_len, 0.0f);  // for spectral subtraction
  for (int r = 0; r < 3; ++r) {
    float *masks = nullptr;
    status = api->GetTensorMutableData(
        output_values[r], reinterpret_cast<void **>(&masks));
    if (!holder->check(status, error) || masks == nullptr) {
      for (auto *value : output_values) {
        if (value != nullptr) api->ReleaseValue(value);
      }
      *error = "Separation model returned no output.";
      return false;
    }
    const int n = res[r].n;
    const int bins = res[r].bins;
    const float scale = std::sqrt(static_cast<float>(n));
    const int out_len = (frames - 1) * kHop + n;
    std::vector<float> ola(out_len, 0.0f);
    std::vector<float> ola_music(out_len, 0.0f);
    std::vector<float> env(out_len, 0.0f);
    std::vector<std::complex<float>> buffer(bins);
    std::vector<std::complex<float>> buffer_music(bins);
    std::vector<float> frame_out(n);
    std::vector<std::complex<float>> scratch;
    // Mask layout [1, 3, bins, frames]: music=0, speech=1, sfx=2.
    const size_t source_stride = static_cast<size_t>(bins) * frames;
    for (int f = 0; f < frames; ++f) {
      for (int b = 0; b < bins; ++b) {
        const size_t idx = static_cast<size_t>(b) * frames + f;
        const float mm = std::max(0.0f, masks[idx]);
        const float ms = std::max(0.0f, masks[source_stride + idx]);
        const float msfx = std::max(0.0f, masks[2 * source_stride + idx]);
        float mask = 0.0f;
        if (ms > 0.0f) {
          const float ratio = sharp_bias * mm / ms;
          const float r2 = ratio * ratio;
          const float denom =
              sharp_p >= 6.0f ? 1.0f + r2 * r2 * r2 : 1.0f + r2 * ratio;
          mask = (ms + mm + msfx) / denom;
        }
        buffer[b] = res[r].spec[idx] * mask * scale;
        if (want_music) buffer_music[b] = res[r].spec[idx] * mm * scale;
      }
      irfft(buffer.data(), n, frame_out.data(), scratch);
      for (int i = 0; i < n; ++i) {
        const float w = res[r].window[i];
        ola[f * kHop + i] += frame_out[i] * w;
        env[f * kHop + i] += w * w;
      }
      if (want_music) {
        irfft(buffer_music.data(), n, frame_out.data(), scratch);
        for (int i = 0; i < n; ++i) {
          ola_music[f * kHop + i] += frame_out[i] * res[r].window[i];
        }
      }
    }
    const int pad = n / 2;
    for (int i = 0; i < seg_len; ++i) {
      const int pos = pad + i;
      const float denom = env[pos] > 1e-10f ? env[pos] : 1.0f;
      speech[i] += ola[pos] / denom;
      if (want_music) music[i] += ola_music[pos] / denom;
    }
  }
  for (auto *value : output_values) api->ReleaseValue(value);
  if (specsub_beta > 0.0f) {
    spectralSubtract(speech, music, seg_len, specsub_beta, 0.02f);
  }

  const float inverse_gain = 1.0f / gain;
  for (int i = 0; i < seg_len; ++i) output[i] = speech[i] * inverse_gain;
  if (music_output != nullptr) {
    for (int i = 0; i < seg_len; ++i) {
      music_output[i] = music[i] * inverse_gain;
    }
  }
  return true;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_vocalload_app_NativeSeparator_cancel(JNIEnv *, jobject) {
  g_cancelled.store(true);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_vocalload_app_NativeSeparator_separate(
    JNIEnv *env, jobject, jstring model_path, jstring spleeter_path,
    jfloatArray interleaved_audio, jint num_threads,
    jboolean /*use_nnapi*/, jint mode, jobject callback) {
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
  // mode: 0 Fast (MRX p3/b2 + specsub beta=1.25), 1 High (p6/b5 +
  // specsub beta=1.5), 3 Balanced (ensemble + specsub beta=1.0).
  const bool high = mode >= 1;
  const bool ensemble = mode == 2 || mode == 3;
  const float chunk_specsub_beta = mode == 1 ? 1.5f : (mode == 0 ? 1.25f : 0.0f);
  const bool want_music_stem = mode == 3;

  const char *model_utf = env->GetStringUTFChars(model_path, nullptr);
  if (model_utf == nullptr) return nullptr;
  const std::string model(model_utf);
  env->ReleaseStringUTFChars(model_path, model_utf);
  std::string spleeter_model;
  if (spleeter_path != nullptr) {
    const char *spleeter_utf = env->GetStringUTFChars(spleeter_path, nullptr);
    if (spleeter_utf == nullptr) return nullptr;
    spleeter_model = spleeter_utf;
    env->ReleaseStringUTFChars(spleeter_path, spleeter_utf);
  }
  if (ensemble && spleeter_model.empty()) {
    throwState(env, "The Balanced-mode model is missing. Please try again.");
    return nullptr;
  }

  CallbackState callback_state{env, callback, nullptr};
  if (callback != nullptr) {
    jclass cls = env->GetObjectClass(callback);
    callback_state.method = env->GetMethodID(cls, "onProgress", "(II)V");
    env->DeleteLocalRef(cls);
    if (callback_state.method == nullptr) return nullptr;
  }

  std::vector<float> channels[2];
  channels[0].resize(sample_count);
  channels[1].resize(sample_count);
  {
    std::vector<jfloat> interleaved(value_count);
    env->GetFloatArrayRegion(interleaved_audio, 0, value_count,
                             interleaved.data());
    if (env->ExceptionCheck()) return nullptr;
    for (int i = 0; i < sample_count; ++i) {
      channels[0][i] = interleaved[2 * i];
      channels[1][i] = interleaved[2 * i + 1];
    }
  }

  const bool mono_fast = mode == 0;
  if (mono_fast) {
    for (int i = 0; i < sample_count; ++i)
      channels[0][i] = 0.5f * (channels[0][i] + channels[1][i]);
  }
  std::vector<float> result[2] = {std::vector<float>(sample_count, 0.0f),
                                  std::vector<float>(sample_count, 0.0f)};
  std::vector<float> music_result[2];
  if (want_music_stem) {
    music_result[0].assign(sample_count, 0.0f);
    music_result[1].assign(sample_count, 0.0f);
  }
  std::vector<float> counter(sample_count, 0.0f);

  const int overlap = mode == 0 ? kFastOverlapSamples : kOverlapSamples;
  std::vector<int> starts;
  for (int start = 0;; start += kChunkSamples - overlap) {
    starts.push_back(start);
    if (start + kChunkSamples >= sample_count) break;
  }
  const int total_chunks = static_cast<int>(starts.size());
  // Ensemble progress: MRX is ~90% of the time, Spleeter ~10%
  // (desktop RTF MRX ~0.53 vs Spleeter ~0.06), so weight 9:1.
  const int progress_total = ensemble ? total_chunks * 10 : total_chunks;
  const int progress_per_chunk = ensemble ? 9 : 1;

  {
    // MRX session scoped: released before the Spleeter session loads
    // so both models' weights/activations are never resident at once.
    OrtApiHolder holder;
    std::string error;
    if (!loadOrt(&holder, model, num_threads, &error)) {
      throwState(env,
                 ("Could not load the separation model: " + error).c_str());
      return nullptr;
    }
    std::vector<float> chunk_out(kChunkSamples);
    std::vector<float> chunk_music(kChunkSamples);
    for (int idx = 0; idx < total_chunks; ++idx) {
      if (g_cancelled.load()) {
        jclass cancelled =
            env->FindClass("java/util/concurrent/CancellationException");
        if (cancelled != nullptr) {
          env->ThrowNew(cancelled, "Separation cancelled.");
        }
        return nullptr;
      }
      const int start = starts[idx];
      const int seg_len = std::min(kChunkSamples, sample_count - start);
      // Channels in parallel (ORT Run is thread-safe on one session);
      // DSP is single-threaded per channel.
      std::vector<float> chunk_out_ch[2] = {std::vector<float>(seg_len),
                                            std::vector<float>(seg_len)};
      std::vector<float> chunk_music_ch[2];
      if (want_music_stem) {
        chunk_music_ch[0].assign(seg_len, 0.0f);
        chunk_music_ch[1].assign(seg_len, 0.0f);
      }
      std::string channel_error[2];
      bool channel_ok[2] = {false, false};
      {
        std::thread workers[2];
        for (int ch = 0; ch < (mono_fast ? 1 : 2); ++ch) {
          workers[ch] = std::thread([&, ch]() {
            channel_ok[ch] = mrxChannel(
                &holder, channels[ch].data() + start, seg_len, high,
                chunk_specsub_beta,
                want_music_stem ? chunk_music_ch[ch].data() : nullptr,
                chunk_out_ch[ch].data(), &channel_error[ch]);
          });
        }
        workers[0].join();
        if (!mono_fast) workers[1].join();
      }
      for (int ch = 0; ch < (mono_fast ? 1 : 2); ++ch) {
        if (!channel_ok[ch]) {
          throwState(env,
                     ("Separation failed: " + channel_error[ch]).c_str());
          return nullptr;
        }
        chunk_out = chunk_out_ch[ch];
        if (want_music_stem) chunk_music = chunk_music_ch[ch];
        for (int i = 0; i < seg_len; ++i) {
          float weight = 1.0f;
          if (idx > 0 && i < overlap) {
            weight = static_cast<float>(i) / overlap;
          }
          if (idx < total_chunks - 1 && seg_len > overlap &&
              i >= seg_len - overlap) {
            weight = 1.0f - static_cast<float>(i - (seg_len - overlap)) /
                                overlap;
          }
          result[ch][start + i] += chunk_out[i] * weight;
          if (want_music_stem) {
            music_result[ch][start + i] += chunk_music[i] * weight;
          }
          if (ch == 0) counter[start + i] += weight;
        }
      }
      reportProgress(&callback_state, (idx + 1) * progress_per_chunk,
                     progress_total);
      if (env->ExceptionCheck()) return nullptr;
    }
  }  // MRX session released here.

  for (int ch = 0; ch < 2; ++ch) {
    for (int i = 0; i < sample_count; ++i) {
      const float denom = std::max(counter[i], 1e-9f);
      result[ch][i] /= denom;
      if (want_music_stem) music_result[ch][i] /= denom;
    }
  }
  counter.clear();
  counter.shrink_to_fit();
  if (mono_fast) result[1] = result[0];

  // v3.5 singing rescue: MRX is a speech/music/effects model, so a
  // sung vocal is classified as music and Fast/High/Balanced return
  // near-silence (measured on a real FB song reel: input -16.1 dB
  // RMS, Fast -29.6, High -33.8, Balanced -32.3; speech mix Fast
  // only -5 dB below input). If MRX dropped the level by >10 dB,
  // run Spleeter (singing-aware vocal stem) and keep it when it is
  // >6 dB stronger than the MRX result. Speech keeps the MRX path.
  bool singing_rescue = false;
  if (!spleeter_model.empty()) {
    double in_sq = 0.0, out_sq = 0.0;
    for (int i = 0; i < sample_count; ++i) {
      in_sq += double(channels[0][i]) * channels[0][i];
      out_sq += double(result[0][i]) * result[0][i];
    }
    const double in_rms = std::sqrt(in_sq / std::max(1, sample_count));
    const double out_rms = std::sqrt(out_sq / std::max(1, sample_count));
    singing_rescue = in_rms > 1e-4 && out_rms < in_rms * 0.316;  // -10 dB
    if (singing_rescue) {
      std::vector<float> spleeter_out[2] = {
          std::vector<float>(sample_count, 0.0f),
          std::vector<float>(sample_count, 0.0f)};
      OrtApiHolder holder;
      std::string error;
      if (!loadOrt(&holder, spleeter_model, num_threads, &error,
                   /*graph_opt_all=*/true)) {
        throwState(env,
                   ("Could not load the singing model: " + error).c_str());
        return nullptr;
      }
      if (!spleeterSeparate(&holder, channels, spleeter_out,
                            &callback_state, total_chunks * 9, total_chunks,
                            &error)) {
        if (g_cancelled.load()) {
          jclass cancelled =
              env->FindClass("java/util/concurrent/CancellationException");
          if (cancelled != nullptr) {
            env->ThrowNew(cancelled, "Separation cancelled.");
          }
        } else {
          throwState(env, ("Separation failed: " + error).c_str());
        }
        return nullptr;
      }
      double sp_sq = 0.0;
      for (int i = 0; i < sample_count; ++i) {
        sp_sq += double(spleeter_out[0][i]) * spleeter_out[0][i];
      }
      const double sp_rms = std::sqrt(sp_sq / std::max(1, sample_count));
      if (sp_rms > out_rms * 2.0) {  // +6 dB stronger: singing found
        result[0] = spleeter_out[0];
        result[1] = spleeter_out[1];
      } else {
        singing_rescue = false;  // no singing; keep MRX result
      }
    }
  }

  if (ensemble && !singing_rescue) {
    std::vector<float> spleeter_out[2] = {
        std::vector<float>(sample_count, 0.0f),
        std::vector<float>(sample_count, 0.0f)};
    {
      OrtApiHolder holder;
      std::string error;
      if (!loadOrt(&holder, spleeter_model, num_threads, &error,
                   /*graph_opt_all=*/true)) {
        throwState(env,
                   ("Could not load the High-mode model: " + error).c_str());
        return nullptr;
      }
      if (!spleeterSeparate(&holder, channels, spleeter_out,
                            &callback_state, total_chunks * 9, total_chunks,
                            &error)) {
        if (g_cancelled.load()) {
          jclass cancelled =
              env->FindClass("java/util/concurrent/CancellationException");
          if (cancelled != nullptr) {
            env->ThrowNew(cancelled, "Separation cancelled.");
          }
        } else {
          throwState(env, ("Separation failed: " + error).c_str());
        }
        return nullptr;
      }
    }  // Spleeter session released here.
    channels[0].clear();
    channels[1].clear();
    channels[0].shrink_to_fit();
    channels[1].shrink_to_fit();
    for (int ch = 0; ch < 2; ++ch) {
      tfCombineGeomean(result[ch], spleeter_out[ch], sample_count);
    }
    spleeter_out[0].clear();
    spleeter_out[1].clear();
    if (mode == 3) {
      // Combo: spectral subtraction beta=1.0 (measured; beta=1.5 is
      // the specsub-only setting) against the MRX music stem.
      for (int ch = 0; ch < 2; ++ch) {
        spectralSubtract(result[ch], music_result[ch], sample_count, 1.0f,
                         0.02f);
      }
    }
    reportProgress(&callback_state, progress_total, progress_total);
    if (env->ExceptionCheck()) return nullptr;
  }

  std::vector<float> interleaved_out(value_count);
  for (int i = 0; i < sample_count; ++i) {
    for (int ch = 0; ch < 2; ++ch) {
      const float sample = result[ch][i];
      // Guard: a broken model must fail loudly, never save the
      // original music or clipped garbage as the vocal track.
      if (!(std::fabs(sample) <= 4.0f)) {
        throwState(env,
                   "The separation model returned invalid samples. "
                   "Please try again.");
        return nullptr;
      }
      interleaved_out[2 * i + ch] = sample;
    }
  }

  jfloatArray out = env->NewFloatArray(value_count);
  if (out == nullptr) return nullptr;
  env->SetFloatArrayRegion(out, 0, value_count, interleaved_out.data());
  return out;
}
