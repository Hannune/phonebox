# whisper.cpp (vendored)

Source: https://github.com/ggml-org/whisper.cpp
Commit: `c331e9ca30b539cb5104150cabd654b6d6cd011c` (2026-12-11)
License: MIT (see `LICENSE` in this folder, copied unchanged from that commit).

What was copied, unchanged, from the upstream repository:
- `whisper.cpp/ggml/` — the ggml submodule (CMake subproject), whole directory.
- `whisper.cpp/include/whisper.h`
- `whisper.cpp/src/whisper.cpp`, `whisper-arch.h`, `whisper-logging.h`
- `whisper.cpp/src/aneforge/whisper-aneforge.cpp`, `whisper-aneforge.h`
- `jni.c` — from `examples/whisper.android/lib/src/main/jni/whisper/jni.c`, byte-for-byte, so its
  `Java_com_whispercpp_whisper_WhisperLib_00024Companion_...` function names keep matching
  `com.whispercpp.whisper.WhisperLib` on the Kotlin side without any renaming.

What is new here (not from upstream):
- `jni_ko.c` — one additional native function, `fullTranscribeKo`, identical to `jni.c`'s
  `fullTranscribe` except `params.language = "ko"` (that file hardcodes `"en"` and is not touched).
- `CMakeLists.txt` — written for this app's layout; not a copy of upstream's example CMakeLists
  (which builds three duplicate targets for different CPU features). This one builds a single
  `whisper` target for every ABI Gradle asks for.
