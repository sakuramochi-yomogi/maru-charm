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
    /* 5.0: 公式検出器 (直近5回の平均 > cutoff) と同じ条件を JNI 側でも
     * 持ち、感度「高」だけ少し拾いやすくする。実機ではピーク0.13
     * でも5回平均が公式の境目0.13に届かず起動しなかった。ただし
     * 境目を下げすぎると Hey Muse 以外にも反応しかねないため、
     * 高の主境目は 0.13 -> 0.10 までに留め、それ未満は「平均0.08超え
     * が4回連続 (約120ms) かつ5回中3回が0.05超え」の持続条件を
     * 満たしたときだけ拾う。低・標準は公式どおり変えない。
     * 2秒の不応期も維持する。 */
    float probs[5];
    int head;
    int count;
    float cutoff;
    float mean_score;
    int refractory; /* スコア回数 (30msごと)。67回 ≒ 2秒 */
    int pending_wake;
    int sustain; /* 高のみ: 平均0.08超えが続いた回数 */
} maru_wake_t;

static void on_score(void *ctx, float probability) {
    maru_wake_t *w = (maru_wake_t *)ctx;
    w->last_score = probability;
    if (probability > w->peak_score) w->peak_score = probability;
    w->probs[w->head] = probability;
    w->head = (w->head + 1) % 5;
    if (w->count < 5) w->count++;
    float mean = 0.0f;
    for (int i = 0; i < w->count; i++) mean += w->probs[i];
    w->mean_score = (w->count == 5) ? mean / 5.0f : 0.0f;
    if (w->refractory > 0) {
        w->refractory--;
        w->sustain = 0;
        return;
    }
    int fire = 0;
    if (w->count == 5 && w->mean_score > w->cutoff) {
        fire = 1;
    } else if (w->count == 5 && w->cutoff < 0.11f &&
               w->mean_score > 0.08f) {
        /* 感度「高」だけの持続条件: 一瞬の山では拾わない */
        int above = 0;
        for (int i = 0; i < 5; i++) if (w->probs[i] > 0.05f) above++;
        w->sustain++;
        if (w->sustain >= 4 && above >= 3) fire = 1;
    } else {
        w->sustain = 0;
    }
    if (fire) {
        w->pending_wake = 1;
        w->refractory = 67;
        w->count = 0;
        w->head = 0;
        w->sustain = 0;
    }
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
    /* 5.0: JNI側検出の境目。低・標準は公式どおり、高だけ0.10。 */
    w->cutoff = (sensitivity <= 0) ? 0.26f
              : (sensitivity >= 2) ? 0.10f : 0.22f;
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
    if (w->pending_wake) {
        w->pending_wake = 0;
        return 1; /* WW_EVENT_WAKE */
    }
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
    w->mean_score = 0.0f;
    w->count = 0;
    w->head = 0;
    w->pending_wake = 0;
    w->sustain = 0;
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

JNIEXPORT jfloat JNICALL
Java_jp_maruclaude_charm_WakeWordEngine_nativeMeanScore(JNIEnv *env, jobject thiz,
                                                        jlong handle) {
    (void)env; (void)thiz;
    maru_wake_t *w = (maru_wake_t *)(intptr_t)handle;
    return w ? w->mean_score : 0.0f;
}
