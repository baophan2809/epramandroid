/* JNI bindings for com.baophan.epram.Native. */
#include <jni.h>

#include "ramfill.h"

#define RF_STATS_FIELDS 12

JNIEXPORT void JNICALL Java_com_baophan_epram_Native_init(JNIEnv *env, jobject thiz, jstring state_dir) {
    (void)thiz;
    const char *dir = (*env)->GetStringUTFChars(env, state_dir, NULL);
    if (!dir) return;
    rf_init(dir);
    (*env)->ReleaseStringUTFChars(env, state_dir, dir);
}

JNIEXPORT jint JNICALL Java_com_baophan_epram_Native_start(JNIEnv *env, jobject thiz, jlong add_bytes, jint speed_mode,
                                                           jlong manual_bps, jint data_mode, jint threads) {
    (void)env;
    (void)thiz;
    return rf_start((int64_t)add_bytes, (int)speed_mode, (int64_t)manual_bps, (int)data_mode, (int)threads);
}

JNIEXPORT void JNICALL Java_com_baophan_epram_Native_stop(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    rf_stop();
}

JNIEXPORT void JNICALL Java_com_baophan_epram_Native_freeAll(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    rf_free_all();
}

JNIEXPORT void JNICALL Java_com_baophan_epram_Native_stats(JNIEnv *env, jobject thiz, jlongArray out) {
    (void)thiz;
    if (!out || (*env)->GetArrayLength(env, out) < RF_STATS_FIELDS) return;
    rf_stats s;
    rf_get_stats(&s);
    jlong v[RF_STATS_FIELDS] = {
        s.filled_bytes, s.running,   s.limit_bps, s.mem_total,    s.mem_available,
        s.swap_total,   s.swap_free, s.active_ms, s.alloc_failed, s.target_bytes,
        s.self_rss,     s.self_swap,
    };
    (*env)->SetLongArrayRegion(env, out, 0, RF_STATS_FIELDS, v);
}

JNIEXPORT void JNICALL Java_com_baophan_epram_Native_setAvailHint(JNIEnv *env, jobject thiz, jlong avail, jlong total) {
    (void)env;
    (void)thiz;
    rf_set_avail_hint((int64_t)avail, (int64_t)total);
}
