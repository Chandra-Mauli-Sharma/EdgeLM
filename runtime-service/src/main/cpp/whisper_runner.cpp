// =============================================================================
// whisper.cpp speech-to-text runner. Built only under -DEDGELM_WHISPER=ON, which
// additionally requires the whisper.cpp source tree at cpp/whisper.cpp (see
// CMakeLists.txt — the option auto-disables if it's absent).
// =============================================================================
#include "whisper_runner.h"

#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <thread>
#include <vector>

#include "whisper.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "edgelm-asr", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "edgelm-asr", __VA_ARGS__)

namespace edgelm {

static int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// Same reasoning as the llama path: on big.LITTLE, using every core is slower than
// using the performance cluster, because the batch waits on the little cores.
static int good_thread_count() {
    unsigned hc = std::thread::hardware_concurrency();
    if (hc == 0) return 4;
    int n = (int) (hc / 2);
    return std::min(8, std::max(2, n));
}

struct WhisperModel {
    whisper_context* ctx = nullptr;
    int n_threads = 4;
};

WhisperModel* load_whisper_model(const char* model_path) {
    whisper_context_params cp = whisper_context_default_params();
    // No GPU: this build has no Vulkan/OpenCL ggml backend, and whisper on CPU is the
    // whole point — it's small enough not to need one.
    cp.use_gpu = false;

    const int64_t t0 = now_ms();
    whisper_context* ctx = whisper_init_from_file_with_params(model_path, cp);
    if (!ctx) { LOGE("asr: load failed: %s", model_path); return nullptr; }

    const int nt = good_thread_count();
    LOGI("asr: model up in %lldms (multilingual=%d, threads=%d of %u cores)",
         (long long)(now_ms() - t0), whisper_is_multilingual(ctx), nt,
         std::thread::hardware_concurrency());
    return new WhisperModel{ ctx, nt };
}

std::string whisper_transcribe(WhisperModel* m, const int16_t* pcm, int n_samples,
                               const char* lang) {
    if (!m || !m->ctx || !pcm || n_samples <= 0) return "";

    // whisper wants normalised f32. Converting here rather than making callers do it
    // keeps the Kotlin side dealing in the same s16 PCM the recorder already produces.
    std::vector<float> f32((size_t) n_samples);
    for (int i = 0; i < n_samples; ++i) f32[i] = (float) pcm[i] / 32768.0f;

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads        = m->n_threads;
    p.translate        = false;
    p.language         = (lang && *lang) ? lang : "en";
    p.detect_language  = false;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_timestamps = false;
    p.print_special    = false;
    p.no_context       = true;   // each utterance stands alone; no carry-over prompt
    p.single_segment   = false;
    // Suppress the "(blank_audio)"-style artefacts whisper emits when handed near-silence,
    // which our VAD can still produce at the edges of an utterance.
    p.suppress_blank   = true;
    p.no_timestamps    = true;

    const int64_t t0 = now_ms();
    if (whisper_full(m->ctx, p, f32.data(), (int) f32.size()) != 0) {
        LOGE("asr: whisper_full failed (%d samples)", n_samples);
        return "";
    }
    const int64_t ms = now_ms() - t0;

    std::string out;
    const int n_seg = whisper_full_n_segments(m->ctx);
    for (int i = 0; i < n_seg; ++i) {
        const char* t = whisper_full_get_segment_text(m->ctx, i);
        if (t) out += t;
    }
    // Trim: whisper prefixes segments with a space.
    const auto first = out.find_first_not_of(" \t\n");
    const auto last  = out.find_last_not_of(" \t\n");
    out = (first == std::string::npos) ? "" : out.substr(first, last - first + 1);

    // Realtime factor is the number that matters for live captions: < 1.0 means the model
    // transcribes faster than people speak, which is the difference between usable and not.
    const double audio_s = n_samples / 16000.0;
    LOGI("asr: %.1fs audio in %lldms (%.2fx realtime), %d segments, %zu chars",
         audio_s, (long long) ms, ms > 0 ? (ms / 1000.0) / audio_s : 0.0, n_seg, out.size());
    return out;
}

void unload_whisper_model(WhisperModel* m) {
    if (!m) return;
    if (m->ctx) whisper_free(m->ctx);
    delete m;
}

} // namespace edgelm
