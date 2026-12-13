package com.whispercpp.whisper

import android.content.res.AssetManager

/**
 * Thin JNI binding to `libwhisper.so` (vendored whisper.cpp, see
 * `android/app/src/main/jni/whisper/README.md`). The package and class name, and every `external
 * fun` name here, must match the `Java_com_whispercpp_whisper_WhisperLib_00024Companion_...`
 * symbols baked into `jni.c`/`jni_ko.c` at compile time — this file is not free to rename them.
 */
class WhisperLib {
    companion object {
        init {
            System.loadLibrary("whisper")
        }

        external fun initContextFromAsset(assetManager: AssetManager, assetPath: String): Long
        external fun initContext(modelPath: String): Long
        external fun freeContext(contextPtr: Long)
        external fun fullTranscribe(contextPtr: Long, numThreads: Int, audioData: FloatArray)

        /** Not in upstream's jni.c (which hardcodes English): same as [fullTranscribe] but Korean. */
        external fun fullTranscribeKo(contextPtr: Long, numThreads: Int, audioData: FloatArray)

        external fun getTextSegmentCount(contextPtr: Long): Int
        external fun getTextSegment(contextPtr: Long, index: Int): String
        external fun getTextSegmentT0(contextPtr: Long, index: Int): Long
        external fun getTextSegmentT1(contextPtr: Long, index: Int): Long
        external fun getSystemInfo(): String
        external fun benchMemcpy(numThreads: Int): String
        external fun benchGgmlMulMat(numThreads: Int): String
    }
}
