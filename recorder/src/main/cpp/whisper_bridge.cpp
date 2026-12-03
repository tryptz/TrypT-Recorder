#include "whisper_bridge.h"

#include <cstdint>

#include "whisper.h"

namespace recorder {
namespace {

// whisper.cpp times are in hundredths of a second.
int64_t to_us(int64_t centiseconds) { return centiseconds * 10000; }

void append_text(std::string& out, const char* text) {
    for (const char* c = text; *c; ++c) out += (*c == '\t' || *c == '\n' || *c == '\r') ? ' ' : *c;
}

void flush_word(std::string& out, std::string& word, int64_t start_us) {
    if (word.find_first_not_of(' ') == std::string::npos) {
        word.clear();
        return;
    }
    out += "W\t" + std::to_string(start_us) + "\t";
    append_text(out, word.c_str());
    out += '\n';
    word.clear();
}

}  // namespace

std::string transcribe(whisper_context* ctx, const float* samples, int count,
                       const char* language, int threads, WhisperJob& job) {
    job.progress.store(0);
    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads = threads > 0 ? threads : 1;
    p.language = language;
    p.detect_language = false;
    p.translate = false;
    // Each stretch heard on its own (OpenAI's condition_on_previous_text off).
    // A song repeats itself; fed the lines before as a prompt, a model loops
    // on them through a part it cannot hear. `no_context` alone only keeps out
    // an earlier run's text: within a run, n_max_text_ctx 0 is what stops it.
    p.no_context = true;
    p.n_max_text_ctx = 0;
    p.single_segment = false;
    p.print_special = false;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    // A time for every token: karaoke words.
    p.token_timestamps = true;
    p.split_on_word = true;
    p.max_len = 0;
    p.suppress_blank = true;
    p.suppress_nst = true;
    p.progress_callback = [](whisper_context*, whisper_state*, int progress, void* user) {
        static_cast<WhisperJob*>(user)->progress.store(progress);
    };
    p.progress_callback_user_data = &job;
    p.abort_callback = [](void* user) { return static_cast<WhisperJob*>(user)->cancel.load(); };
    p.abort_callback_user_data = &job;

    std::string out;
    if (job.cancel.load()) {
        job.status.store(1);
        return out;
    }
    if (whisper_full(ctx, p, samples, count) != 0) {
        job.status.store(job.cancel.load() ? 1 : -1);
        return out;
    }
    if (job.cancel.load()) {
        job.status.store(1);
        return out;
    }

    const whisper_token eot = whisper_token_eot(ctx);
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        out += "S\t" + std::to_string(to_us(whisper_full_get_segment_t0(ctx, i))) + "\t" +
               std::to_string(to_us(whisper_full_get_segment_t1(ctx, i))) + "\t";
        append_text(out, whisper_full_get_segment_text(ctx, i));
        out += '\n';

        std::string word;
        int64_t word_start = to_us(whisper_full_get_segment_t0(ctx, i));
        const int tokens = whisper_full_n_tokens(ctx, i);
        for (int j = 0; j < tokens; ++j) {
            // Above end-of-text are the special and timestamp tokens: not words.
            if (whisper_full_get_token_id(ctx, i, j) >= eot) continue;
            const char* text = whisper_full_get_token_text(ctx, i, j);
            if (!text || !*text) continue;
            if (text[0] == ' ' && !word.empty()) flush_word(out, word, word_start);
            if (word.empty()) word_start = to_us(whisper_full_get_token_data(ctx, i, j).t0);
            word += text;
        }
        flush_word(out, word, word_start);
    }
    job.progress.store(100);
    job.status.store(0);
    return out;
}

}  // namespace recorder
