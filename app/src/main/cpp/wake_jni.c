/*
 * まるチャーム 2.4 Hey Muse 試作: 公式 muse-gadget-sdk のウェイクワード
 * ランナー (ww_runner_espnn.cpp + models/hey_muse.pte, Apache-2.0) を
 * Android から呼ぶための JNI ブリッジ。
 *
 * 検出はすべて端末内 (microfrontend + int8 MixedNet)。検出前の音声は
 * どこにも送らない。スコアは診断表示用に直近値とピークだけ保持する。
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "ww_runner.h"

typedef struct {
    ww_runner_t *runner;
    float last_score;
    float peak_score;
} maru_wake_t;

static void on_score(void *ctx, float probability) {
    maru_wake_t *w = (maru_wake_t *)ctx;
    w->last_score = probability;
    if (probability > w->peak_score) w->peak_score = probability;
}

JNIEXPORT jlong JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeCreate(JNIEnv *env, jobject thiz,
                                                     jint sensitivity) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)calloc(1, sizeof(maru_wake_t));
    if (!w) return 0;
    ww_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.model = NULL; /* 埋め込みモデル (hey_muse.pte) */
    cfg.model_len = 0;
    cfg.sample_rate_hz = 16000;
    cfg.sensitivity = (sensitivity < 0) ? WW_SENSITIVITY_LOW
                      : (sensitivity > 2) ? WW_SENSITIVITY_HIGH
                                          : (ww_sensitivity_t)sensitivity;
    cfg.vad = WW_VAD_ENERGY;
    w->runner = ww_runner_create(&cfg);
    if (!w->runner) {
        free(w);
        return 0;
    }
    ww_runner_set_score_hook(w->runner, on_score, w);
    ww_runner_set_listening(w->runner, true);
    return (jlong)(intptr_t)w;
}

JNIEXPORT void JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeDestroy(JNIEnv *env, jobject thiz,
                                                      jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    if (!w) return;
    ww_runner_destroy(w->runner);
    free(w);
}

/* 戻り値: 0=なし, 1=ウェイク検出 (ww_event_t そのまま) */
JNIEXPORT jint JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeFeed(JNIEnv *env, jobject thiz,
                                                   jlong handle, jshortArray pcm,
                                                   jint frames) {
    (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    if (!w || !pcm || frames <= 0) return 0;
    jshort *buf = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (!buf) return 0;
    ww_event_t event = ww_runner_feed(w->runner, (const int16_t *)buf,
                                      (size_t)frames);
    (*env)->ReleaseShortArrayElements(env, pcm, buf, JNI_ABORT);
    return (jint)event;
}

JNIEXPORT void JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeReset(JNIEnv *env, jobject thiz,
                                                    jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    if (!w) return;
    ww_runner_reset(w->runner);
    w->last_score = 0.0f;
    w->peak_score = 0.0f;
}

JNIEXPORT jboolean JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeOk(JNIEnv *env, jobject thiz,
                                                 jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    return (w && ww_runner_ok(w->runner)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeLastScore(JNIEnv *env, jobject thiz,
                                                        jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    return w ? w->last_score : 0.0f;
}

JNIEXPORT jfloat JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativePeakScore(JNIEnv *env, jobject thiz,
                                                        jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    return w ? w->peak_score : 0.0f;
}
