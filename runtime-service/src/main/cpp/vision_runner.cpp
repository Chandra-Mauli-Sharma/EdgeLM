// =============================================================================
// Vision / multimodal runner using llama.cpp mtmd. UNBUILT (-DEDGELM_VISION=ON).
// =============================================================================
#include "vision_runner.h"
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#include <android/log.h>
#include <vector>
#include <chrono>
#include <map>
#include <thread>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "edgelm-vision", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "edgelm-vision", __VA_ARGS__)

namespace edgelm {

static int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

/**
 * The encoder and the decoder want DIFFERENT thread counts, and using one number for both
 * was leaving the encoder on half the machine.
 *
 * **Decode** (the LLM half) is memory-bandwidth-bound: every token streams the whole weight
 * set, and extra threads just contend for the same bus. Worse, on big.LITTLE the little
 * cores finish late and the batch waits on them. So: performance cluster only.
 *
 * **Encode** (the audio/vision tower) is compute-bound — a fixed 30-second window through a
 * ~685M-parameter transformer, arithmetic-heavy and cache-friendly. Here the little cores
 * genuinely contribute, and leaving four of eight idle costs real time.
 */
static int decode_thread_count() {
    unsigned hc = std::thread::hardware_concurrency();
    if (hc == 0) return 4;
    int n = (int) (hc / 2);            // ≈ the big cluster on 4+4, 1+3+4 and 2+6 layouts
    if (n < 4) n = 4;
    if (n > 8) n = 8;
    return n;
}

static int encode_thread_count() {
    unsigned hc = std::thread::hardware_concurrency();
    if (hc == 0) return 4;
    int n = (int) hc;                  // all of it — this half is compute-bound
    if (n < 4) n = 4;
    if (n > 12) n = 12;                // beyond this, scheduling overhead wins
    return n;
}

struct VisionModel {
    llama_model*   model = nullptr;
    llama_context* ctx   = nullptr;
    mtmd_context*  mctx  = nullptr;   // the mmproj vision encoder/projector
    int            n_threads = 4;
};

VisionModel* load_vision_model(const char* model_path, const char* mmproj_path) {
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0; mp.use_mmap = true;   // small VLMs on CPU
    llama_model* lm = llama_model_load_from_file(model_path, mp);
    if (!lm) { LOGE("vision: LLM load failed: %s", model_path); return nullptr; }

    const int nt = decode_thread_count();
    const int nt_enc = encode_thread_count();
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = 4096; cp.n_threads = nt; cp.n_threads_batch = nt;
    // A media chunk is evaluated as ONE non-causal unit — the encoder's output embeddings
    // can't be split across ubatches the way text tokens can. So n_ubatch must be at least
    // as large as the biggest chunk we'll submit, and the default 512 is too small for a
    // high-res VLM image (1000+ tokens).
    //
    // But bigger is NOT free: the prefill compute buffer scales with n_ubatch, and on a
    // phone already holding ~2 GB of mmap'd weights, over-allocating here pushes the process
    // into eviction — where the encoder re-reads projector weights from flash on every pass.
    // 1024 clears Ultravox's 392 audio tokens and typical VLM images with far less headroom
    // burned. If a chunk ever exceeds it, the check below says so explicitly.
    cp.n_batch = 1024;
    cp.n_ubatch = 1024;
    llama_context* ctx = llama_init_from_model(lm, cp);
    if (!ctx) { LOGE("vision: ctx init failed"); llama_model_free(lm); return nullptr; }

    // Report what the projector will actually cost BEFORE committing to it. clip.cpp does
    // not mmap the mmproj — it reads every tensor into a backend buffer — so this is real
    // anonymous RAM, and on a phone that's the difference between working and swapping to
    // zram. Logging it makes "why is this slow" answerable from one line.
    {
        mtmd_context_params probe = mtmd_context_params_default();
        probe.use_gpu = false; probe.n_threads = nt_enc;
        size_t total = 0;
        for (const auto& kv : mtmd_get_memory_usage(mmproj_path, probe)) total += kv.second;
        if (total > 0) LOGI("vision: projector needs %.0f MB resident (not mmap'd)", total / 1048576.0);
    }

    mtmd_context_params mparams = mtmd_context_params_default();
    // print_timings on: the encoder is the slow half for audio, and its own breakdown is
    // far more useful than guessing from the outside.
    mparams.use_gpu = false; mparams.n_threads = nt_enc; mparams.print_timings = true;
    // Flash attention in the ENCODER. The audio tower is a transformer over ~1500 frames,
    // and standard attention materialises the full score matrix — memory traffic this
    // workload cannot afford, since it's memory-bound rather than compute-bound. AUTO lets
    // ggml fall back on its own if a backend can't provide it, rather than failing to load.
    mparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    const int64_t t_mm = now_ms();
    mtmd_context* mctx = mtmd_init_from_file(mmproj_path, lm, mparams);
    if (!mctx) { LOGE("vision: mtmd_init failed: %s", mmproj_path); llama_free(ctx); llama_model_free(lm); return nullptr; }
    // Includes the warmup encode mtmd runs on init, which is why this can be many seconds
    // even though "loading" sounds like pure I/O.
    LOGI("vision: projector loaded + warmed in %lldms", (long long)(now_ms() - t_mm));

    LOGI("vision model up: vision=%d audio=%d threads=%d encode / %d decode (of %u cores)",
         (int) mtmd_support_vision(mctx), (int) mtmd_support_audio(mctx),
         nt_enc, nt, std::thread::hardware_concurrency());
    return new VisionModel{ lm, ctx, mctx, nt };
}

int vision_generate(VisionModel* m, const std::string& prompt,
                    const uint8_t* image, int image_len, const Sink& sink) {
    if (!m || !m->mctx) return 0;
    const llama_vocab* vocab = llama_model_get_vocab(m->model);

    // Wipe the KV cache before every call. We always evaluate starting at n_past = 0, so
    // without this the second and later calls try to write positions that the previous
    // call's prompt and its 256 generated tokens still occupy — llama_decode then fails to
    // find a slot and eval_chunks returns non-zero. This is one-shot captioning, not a
    // conversation, so there is nothing worth keeping between calls. It bit live captions
    // hardest: one utterance per call, so everything after the first would fail.
    llama_memory_clear(llama_get_memory(m->ctx), true);

    // Decode the image FILE bytes (jpg/png/...) into an mtmd bitmap (stb_image under the hood).
    auto wrap = mtmd_helper_bitmap_init_from_buf(m->mctx, image, (size_t)image_len, /*placeholder=*/false);
    if (!wrap.bitmap) { LOGE("vision: image decode failed"); return 0; }

    // Build the prompt with the MODEL'S OWN chat template, so each model gets the right wrapper:
    // Qwen vision → ChatML, Llama-3.2/Ultravox audio → the llama3 header format. The media
    // marker lives inside the user message content. Falls back to ChatML if the model carries
    // no built-in template (preserves the previous behaviour for template-less GGUFs).
    const std::string user_content = std::string(mtmd_default_marker()) + "\n" + prompt;
    std::string full;
    const char* tmpl = llama_model_chat_template(m->model, nullptr);
    if (tmpl) {
        llama_chat_message msg{ "user", user_content.c_str() };
        std::vector<char> buf(user_content.size() * 2 + 256);
        int32_t n = llama_chat_apply_template(tmpl, &msg, 1, /*add_ass=*/true, buf.data(), (int32_t)buf.size());
        if (n > (int32_t)buf.size()) {           // buffer too small → grow and retry (per API contract)
            buf.resize(n);
            n = llama_chat_apply_template(tmpl, &msg, 1, /*add_ass=*/true, buf.data(), n);
        }
        if (n > 0) full.assign(buf.data(), (size_t)n);
    }
    if (full.empty()) {   // no built-in template (or apply failed) → ChatML fallback (Qwen-style)
        full = std::string("<|im_start|>user\n") + user_content + "<|im_end|>\n<|im_start|>assistant\n";
    }
    LOGI("vision: chat template=%s", tmpl ? "model-builtin" : "chatml-fallback");
    mtmd_input_text itext{ full.c_str(), /*add_special=*/true, /*parse_special=*/true };

    mtmd_input_chunks* chunks = mtmd_input_chunks_init();
    const mtmd_bitmap* bmps[1] = { wrap.bitmap };
    if (mtmd_tokenize(m->mctx, chunks, &itext, bmps, 1) != 0) {
        LOGE("vision: tokenize failed");
        mtmd_input_chunks_free(chunks); mtmd_bitmap_free(wrap.bitmap); return 0;
    }

    // Prefill prompt + encoded media into the context (helper runs encode + decode).
    // Report the sizes up front: "eval_chunks failed" on its own is undiagnosable, and the
    // two things that actually cause it — chunk bigger than the ubatch, or bigger than the
    // context — are both visible right here.
    const size_t n_tok = mtmd_helper_get_n_tokens(chunks);
    const uint32_t n_ctx = llama_n_ctx(m->ctx);
    const uint32_t n_ubatch = llama_n_ubatch(m->ctx);
    LOGI("vision: chunks=%zu tokens, n_ctx=%u n_batch=%u n_ubatch=%u",
         n_tok, n_ctx, llama_n_batch(m->ctx), n_ubatch);
    if (n_tok > n_ubatch) {
        LOGE("vision: media is %zu tokens but n_ubatch is only %u — a media chunk cannot be "
             "split across ubatches; raise n_ubatch or use a lower-resolution input",
             n_tok, n_ubatch);
    }
    if (n_tok + 64 > n_ctx) {
        LOGE("vision: media is %zu tokens and n_ctx is %u — no room left to generate; "
             "raise n_ctx or shorten the input", n_tok, n_ctx);
    }

    // Split encode from decode in the log. They fail and stall for completely different
    // reasons — a slow encode means the projector is too heavy for this CPU, a slow decode
    // means the LLM is. Without the split, "it's stuck" is unactionable.
    const int64_t t_eval0 = now_ms();
    llama_pos new_past = 0;
    if (mtmd_helper_eval_chunks(m->mctx, m->ctx, chunks, /*n_past=*/0, /*seq_id=*/0,
                                /*n_batch=*/(int32_t) llama_n_batch(m->ctx),
                                /*logits_last=*/true, &new_past) != 0) {
        LOGE("vision: eval_chunks failed after %lldms (tokens=%zu n_ctx=%u n_ubatch=%u)",
             (long long)(now_ms() - t_eval0), n_tok, n_ctx, n_ubatch);
        mtmd_input_chunks_free(chunks); mtmd_bitmap_free(wrap.bitmap); return 0;
    }
    const int64_t eval_ms = now_ms() - t_eval0;
    LOGI("vision: encode+prefill done in %lldms (%zu tokens, %.1f tok/s)",
         (long long) eval_ms, n_tok, eval_ms > 0 ? n_tok * 1000.0 / eval_ms : 0.0);

    // Standard decode loop for the text response.
    llama_sampler* smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    llama_token im_end = -1;
    { llama_token t[4]; if (llama_tokenize(vocab, "<|im_end|>", 10, t, 4, false, true) == 1) im_end = t[0]; }

    int produced = 0; char piece[256];
    const int max_tokens = 256;
    for (int i = 0; i < max_tokens; ++i) {
        if (sink.is_cancelled && sink.is_cancelled()) break;
        llama_token tok = llama_sampler_sample(smpl, m->ctx, -1);
        if (llama_vocab_is_eog(vocab, tok) || tok == im_end) break;
        int n = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, false);
        if (n > 0 && sink.emit_chunk) sink.emit_chunk(std::string(piece, (size_t)n));
        ++produced;
        llama_batch b = llama_batch_get_one(&tok, 1);
        if (llama_decode(m->ctx, b)) { LOGE("vision: decode failed"); break; }
    }

    llama_sampler_free(smpl);
    mtmd_input_chunks_free(chunks);
    mtmd_bitmap_free(wrap.bitmap);
    const int64_t dec_ms = now_ms() - t_eval0 - eval_ms;
    LOGI("vision: produced %d tokens — encode %lldms + decode %lldms = %lldms total (%.1f tok/s decode)",
         produced, (long long) eval_ms, (long long) dec_ms, (long long)(eval_ms + dec_ms),
         dec_ms > 0 ? produced * 1000.0 / dec_ms : 0.0);
    return produced;
}

void unload_vision_model(VisionModel* m) {
    if (!m) return;
    if (m->mctx)  mtmd_free(m->mctx);
    if (m->ctx)   llama_free(m->ctx);
    if (m->model) llama_model_free(m->model);
    delete m;
}

} // namespace edgelm
