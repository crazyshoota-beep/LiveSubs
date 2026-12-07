package com.livesubs.app

/** Thin wrapper around the native whisper.cpp bridge (livesubs_jni.c). */
object Whisper {
    init {
        System.loadLibrary("livesubs")
    }

    @JvmStatic external fun nativeInit(modelPath: String): Long
    @JvmStatic external fun nativeFree(ctx: Long)
    @JvmStatic external fun nativeRun(
        ctx: Long,
        samples: FloatArray,
        nThreads: Int,
        translate: Boolean,
        audioCtx: Int,
        language: String,
        careful: Boolean
    ): String
    @JvmStatic external fun nativeSystemInfo(): String

    data class Result(val lang: String, val text: String)

    fun run(ctx: Long, samples: FloatArray, nThreads: Int, translate: Boolean, audioCtx: Int,
            language: String = "auto", careful: Boolean = false): Result {
        val raw = nativeRun(ctx, samples, nThreads, translate, audioCtx, language, careful)
        val tab = raw.indexOf('\t')
        return if (tab < 0) Result("", raw.trim())
        else Result(raw.substring(0, tab), raw.substring(tab + 1).trim())
    }
}
