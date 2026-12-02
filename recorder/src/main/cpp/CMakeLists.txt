cmake_minimum_required(VERSION 3.22.1)
project(recorder_dsp LANGUAGES C CXX)

# Only the snap-ins (tac_dsp): the mixer below is the recorder's own, so the
# core's DspEngine and its USB driver stay out of the build.
set(TAC_BUILD_USB OFF CACHE BOOL "" FORCE)
set(TAC_BUILD_ENGINE OFF CACHE BOOL "" FORCE)
add_subdirectory(tryptify-audio-core)
# The core builds with -ffast-math, which assumes no NaN or infinity and so
# deletes isfinite() checks - including the ones that keep a broken effect
# from feeding NaN onward. Keep fast maths, but not that assumption.
target_compile_options(tac_dsp PRIVATE -fno-finite-math-only)

# On-device lyrics transcription: whisper.cpp v1.9.6 (see whisper.cpp/PROVENANCE.md),
# its CPU backend only, built static into a library of its own that is
# loaded only when a song is transcribed. Not tuned to the build machine's
# CPU (GGML_NATIVE): the code has to run on every phone the app installs on.
# No OpenMP runtime to ship; ggml's own threads are used.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
add_subdirectory(whisper.cpp)

if(ANDROID)
    add_library(recorder_whisper SHARED whisper_jni.cpp whisper_bridge.cpp)
    target_compile_options(recorder_whisper PRIVATE -Wall -Wextra -fvisibility=hidden)
    target_link_libraries(recorder_whisper PRIVATE whisper)
    target_link_options(recorder_whisper PRIVATE "-Wl,--exclude-libs,ALL")

    add_library(recorder_dsp SHARED mixer_jni.cpp)
    target_compile_options(recorder_dsp PRIVATE -Wall -Wextra -fvisibility=hidden)
    target_link_libraries(recorder_dsp PRIVATE tac_dsp)
    # Export only the JNI entry points: without this the static DSP library and
    # libc++ leaked ~2,400 symbols into the .so (two thirds of its size), and
    # kept code alive that nothing calls.
    target_link_options(recorder_dsp PRIVATE "-Wl,--exclude-libs,ALL")
else()
    enable_testing()
    add_executable(recorder_mixer_test tests/recorder_mixer_test.cpp)
    target_include_directories(recorder_mixer_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(recorder_mixer_test PRIVATE -UNDEBUG)
    target_link_libraries(recorder_mixer_test PRIVATE tac_dsp)
    add_test(NAME recorder_mixer COMMAND recorder_mixer_test)

    add_executable(recorder_dsp_test tests/recorder_dsp_test.cpp)
    target_include_directories(recorder_dsp_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(recorder_dsp_test PRIVATE -UNDEBUG)
    target_link_libraries(recorder_dsp_test PRIVATE tac_dsp)
    add_test(NAME recorder_dsp COMMAND recorder_dsp_test)

    # Transcribes a real recording when WHISPER_TEST_MODEL and WHISPER_TEST_WAV
    # name a model and a 16 kHz WAV; passes with a note otherwise.
    add_executable(recorder_whisper_test tests/recorder_whisper_test.cpp whisper_bridge.cpp)
    target_include_directories(recorder_whisper_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(recorder_whisper_test PRIVATE -UNDEBUG)
    target_link_libraries(recorder_whisper_test PRIVATE whisper)
    add_test(NAME recorder_whisper COMMAND recorder_whisper_test)
endif()
