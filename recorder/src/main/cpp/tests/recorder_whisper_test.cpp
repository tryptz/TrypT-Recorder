// Host test of the transcription bridge, with a real model and recording:
//
//   WHISPER_TEST_MODEL=ggml-tiny-q5_1.bin WHISPER_TEST_WAV=jfk.wav recorder_whisper_test
//
// Without both it says so and passes, so a build without the model still
// tests everything else. The recording is a 16 kHz mono 16-bit WAV.
#include <algorithm>
#include <cassert>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include "whisper.h"
#include "whisper_bridge.h"

namespace {

std::vector<float> read_wav(const char* path) {
    std::ifstream in(path, std::ios::binary);
    std::vector<char> bytes((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    assert(bytes.size() > 44 && std::memcmp(bytes.data(), "RIFF", 4) == 0);
    // Find the "data" chunk rather than assume a 44-byte header.
    size_t at = 12;
    while (at + 8 <= bytes.size()) {
        uint32_t size;
        std::memcpy(&size, &bytes[at + 4], 4);
        if (std::memcmp(&bytes[at], "data", 4) == 0) {
            std::vector<float> out(size / 2);
            for (size_t i = 0; i < out.size(); ++i) {
                int16_t s;
                std::memcpy(&s, &bytes[at + 8 + 2 * i], 2);
                out[i] = s / 32768.0f;
            }
            return out;
        }
        at += 8 + size;
    }
    assert(false && "no data chunk");
    return {};
}

std::string lower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) { return std::tolower(c); });
    return s;
}

}  // namespace

int main() {
    const char* model = std::getenv("WHISPER_TEST_MODEL");
    const char* wav = std::getenv("WHISPER_TEST_WAV");
    if (!model || !wav) {
        std::printf("recorder_whisper_test: WHISPER_TEST_MODEL and WHISPER_TEST_WAV not set; skipped\n");
        return 0;
    }
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context* ctx = whisper_init_from_file_with_params(model, cp);
    assert(ctx && "model did not load");
    const std::vector<float> pcm = read_wav(wav);

    // A whole transcription: segments, then their words, times in order.
    recorder::WhisperJob job;
    const std::string out = recorder::transcribe(ctx, pcm.data(), static_cast<int>(pcm.size()), "en", 4, job);
    std::printf("%s", out.c_str());
    assert(job.status.load() == 0);
    assert(job.progress.load() == 100);
    assert(lower(out).find("ask not what your country can do") != std::string::npos);
    std::istringstream lines(out);
    std::string line;
    int segments = 0;
    int words = 0;
    long long last_word = -1;
    while (std::getline(lines, line)) {
        if (line.rfind("S\t", 0) == 0) {
            ++segments;
        } else if (line.rfind("W\t", 0) == 0) {
            ++words;
            const long long t = std::stoll(line.substr(2, line.find('\t', 2) - 2));
            assert(t >= last_word && "words out of order");
            last_word = t;
        } else {
            assert(false && "unknown record");
        }
    }
    assert(segments >= 1 && words >= 10);
    // The recording is 11 seconds: the last word starts inside it.
    assert(last_word > 5000000 && last_word < 11500000);

    // Cancelled before it starts: nothing is heard, and it says so.
    recorder::WhisperJob cancelled;
    cancelled.cancel.store(true);
    const std::string none = recorder::transcribe(ctx, pcm.data(), static_cast<int>(pcm.size()), "en", 4, cancelled);
    assert(none.empty() && cancelled.status.load() == 1);

    whisper_free(ctx);
    std::printf("recorder_whisper_test: %d segments, %d words, ok\n", segments, words);
    return 0;
}
