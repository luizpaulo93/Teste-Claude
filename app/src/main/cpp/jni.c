#include <jni.h>
#include <stdint.h>
#include <string.h>
#ifdef HAVE_RNNOISE
#include "rnnoise.h"
#endif

JNIEXPORT jlong JNICALL
Java_com_luizpaulo_estudiolive_engine_NativeDenoise_nativeCreate(JNIEnv *env, jobject thiz) {
#ifdef HAVE_RNNOISE
    return (jlong) (intptr_t) rnnoise_create(NULL);
#else
    return 0;
#endif
}

JNIEXPORT void JNICALL
Java_com_luizpaulo_estudiolive_engine_NativeDenoise_nativeProcess(JNIEnv *env, jobject thiz, jlong h, jfloatArray buf) {
#ifdef HAVE_RNNOISE
    if (!h) return;
    jfloat *p = (*env)->GetFloatArrayElements(env, buf, NULL);
    float out[480];
    rnnoise_process_frame((DenoiseState *) (intptr_t) h, out, p);
    memcpy(p, out, sizeof(out));
    (*env)->ReleaseFloatArrayElements(env, buf, p, 0);
#endif
}

JNIEXPORT void JNICALL
Java_com_luizpaulo_estudiolive_engine_NativeDenoise_nativeDestroy(JNIEnv *env, jobject thiz, jlong h) {
#ifdef HAVE_RNNOISE
    if (h) rnnoise_destroy((DenoiseState *) (intptr_t) h);
#endif
}
