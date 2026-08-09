// =============================================================================
// Purpose-built speech-to-text via whisper.cpp.
//
// WHY a second speech path when mtmd/Ultravox already transcribes: Ultravox is a
// speech-LLM. Its audio projector is 1.37 GB of f16 weights — larger than the LLM it
// feeds — and every encode sweeps all of it over a fixed 30-second window. On a
// mid-range phone that thrashes: measured >960 s for a single short utterance, which
// is not a tuning problem, it's the wrong tool for transcription.
//
// whisper base.en at q5_1 is ~57 MB — 24x smaller — and does exactly one job.
// Ultravox stays for spoken Q&A, where hearing delivery is the point; whisper takes
// over verbatim transcription and live captions, where it never was.
// =============================================================================
#pragma once

#include <cstdint>
#include <string>

namespace edgelm {

struct WhisperModel;

/** Load a ggml whisper model (.bin). Returns null on failure. */
WhisperModel* load_whisper_model(const char* model_path);

/**
 * Transcribe 16 kHz mono signed-16-bit PCM (no container — the caller strips any WAV
 * header). [lang] is an ISO code or "auto"; English-only models ignore it.
 * Returns the transcript, or "" on failure.
 */
std::string whisper_transcribe(WhisperModel* m, const int16_t* pcm, int n_samples,
                               const char* lang);

void unload_whisper_model(WhisperModel* m);

} // namespace edgelm
