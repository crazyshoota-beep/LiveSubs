// JNI bridge between the Kotlin app and whisper.cpp.
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include "whisper.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LiveSubsJNI", __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

#define OUT_MAX 4096

JNIEXPORT jlong JNICALL
Java_com_livesubs_app_Whisper_nativeInit(JNIEnv *env, jclass clazz, jstring modelPath) {
    (void) clazz;
    const char *path = (*env)->GetStringUTFChars(env, modelPath, NULL);
    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    struct whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    LOGI("Loaded model %s -> %p", path, (void *) ctx);
    (*env)->ReleaseStringUTFChars(env, modelPath, path);
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_com_livesubs_app_Whisper_nativeFree(JNIEnv *env, jclass clazz, jlong ptr) {
    (void) env; (void) clazz;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) ptr;
    if (ctx) whisper_free(ctx);
}

/*
 * Runs whisper on 16 kHz mono float samples.
 * Returns "<lang>\t<text>" (text may be empty if nothing useful was heard).
 *   translate: true  -> any language to English
 *   audioCtx:  0 = full 30 s encoder window, otherwise a reduced window (faster for short clips)
 */
JNIEXPORT jstring JNICALL
Java_com_livesubs_app_Whisper_nativeRun(JNIEnv *env, jclass clazz, jlong ptr,
                                         jfloatArray samples, jint nThreads,
                                         jboolean translate, jint audioCtx,
                                         jstring language, jboolean careful) {
    (void) clazz;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) ptr;
    if (!ctx) return (*env)->NewStringUTF(env, "\t");

    const char *lang = (*env)->GetStringUTFChars(env, language, NULL);

    struct whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads        = nThreads;
    p.translate        = translate ? true : false;
    p.language         = lang;            // "auto" = detect
    p.detect_language  = false;
    p.no_context       = true;
    p.no_timestamps    = true;
    p.single_segment   = true;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_special    = false;
    p.print_timestamps = false;
    p.suppress_blank   = true;
    p.suppress_nst     = true;
    p.temperature      = 0.0f;
    // "careful" (finished sentences): let whisper re-decode when it detects a repetition loop
    // or a very unsure result. Live previews skip this to stay fast.
    p.temperature_inc  = careful ? 0.2f : 0.0f;
    p.entropy_thold    = 2.4f;
    p.logprob_thold    = -1.0f;
    p.audio_ctx        = audioCtx;

    jsize n = (*env)->GetArrayLength(env, samples);
    jfloat *data = (*env)->GetFloatArrayElements(env, samples, NULL);

    int rc = whisper_full(ctx, p, data, n);

    (*env)->ReleaseFloatArrayElements(env, samples, data, JNI_ABORT);

    char out[OUT_MAX];
    out[0] = '\0';
    size_t len = 0;

    const char *lang_code = "";
    if (rc == 0) {
        int lid = whisper_full_lang_id(ctx);
        if (lid >= 0) {
            const char *s = whisper_lang_str(lid);
            if (s) lang_code = s;
        }
        int nseg = whisper_full_n_segments(ctx);
        whisper_token eot = whisper_token_eot(ctx);
        for (int i = 0; i < nseg; i++) {
            float nsp = whisper_full_get_segment_no_speech_prob(ctx, i);
            if (nsp > 0.5f) continue; // probably music / silence

            // Average confidence of the real (non-special) tokens: low = guesswork on noise/music.
            int nt = whisper_full_n_tokens(ctx, i);
            float psum = 0.0f; int pn = 0;
            for (int j = 0; j < nt; j++) {
                if (whisper_full_get_token_id(ctx, i, j) >= eot) continue;
                psum += whisper_full_get_token_p(ctx, i, j);
                pn++;
            }
            if (pn > 0 && psum / pn < 0.35f) {
                LOGI("dropped low-confidence segment (p=%.2f): %s", psum / pn, whisper_full_get_segment_text(ctx, i));
                continue;
            }
            const char *t = whisper_full_get_segment_text(ctx, i);
            if (!t) continue;
            size_t tl = strlen(t);
            if (len + tl + 1 >= OUT_MAX) break;
            memcpy(out + len, t, tl);
            len += tl;
            out[len] = '\0';
        }
    } else {
        LOGI("whisper_full failed: %d", rc);
    }

    (*env)->ReleaseStringUTFChars(env, language, lang);

    char result[OUT_MAX + 16];
    snprintf(result, sizeof(result), "%s\t%s", lang_code, out);
    return (*env)->NewStringUTF(env, result);
}

JNIEXPORT jstring JNICALL
Java_com_livesubs_app_Whisper_nativeSystemInfo(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return (*env)->NewStringUTF(env, whisper_print_system_info());
}
