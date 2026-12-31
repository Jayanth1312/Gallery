#include <jni.h>
#include <stdint.h>

extern uint32_t gallery_budget(int32_t *, size_t);
extern uint32_t gallery_previews(int32_t *, size_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern uint32_t gallery_fit(int32_t *, size_t);

#define MEDIA(name) Java_dev_bloodnative_tour_MediaPlan_##name

JNIEXPORT jboolean JNICALL MEDIA(budget)(JNIEnv *env, jclass cls, jintArray profile) {
    jint p[8];
    jsize count = (*env)->GetArrayLength(env, profile);
    if (count != 7 && count != 8) return JNI_FALSE;
    (*env)->GetIntArrayRegion(env, profile, 0, count, p);
    if (!gallery_budget(p, count)) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, profile, 0, count, p);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL MEDIA(previews)(JNIEnv *env, jclass cls, jintArray order,
        jint first, jint count, jint total, jboolean forward, jint ahead, jboolean flinging) {
    jsize length = (*env)->GetArrayLength(env, order);
    jint *data = (*env)->GetIntArrayElements(env, order, NULL);
    if (!data) return 0;
    jint used = gallery_previews(data, length, first, count, total, forward, ahead, flinging);
    (*env)->ReleaseIntArrayElements(env, order, data, 0);
    return used;
}

JNIEXPORT jboolean JNICALL MEDIA(fit)(JNIEnv *env, jclass cls, jintArray size) {
    if ((*env)->GetArrayLength(env, size) != 4) return JNI_FALSE;
    jint data[4];
    (*env)->GetIntArrayRegion(env, size, 0, 4, data);
    if (!gallery_fit(data, 4)) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, size, 0, 2, data);
    return JNI_TRUE;
}

extern int32_t gallery_retention(int32_t);
JNIEXPORT jint JNICALL MEDIA(retention)(JNIEnv *env, jclass cls, jint level) {
    return gallery_retention(level);
}

extern int32_t gallery_preview_side(int32_t, int32_t);
extern uint32_t gallery_crop_size(int32_t *, size_t);

JNIEXPORT jint JNICALL MEDIA(previewSide)(JNIEnv *env, jclass cls, jint width, jint columns) {
    return gallery_preview_side(width, columns);
}

JNIEXPORT jboolean JNICALL MEDIA(cropSize)(JNIEnv *env, jclass cls, jintArray size) {
    jint data[3];
    if ((*env)->GetArrayLength(env, size) != 3) return JNI_FALSE;
    (*env)->GetIntArrayRegion(env, size, 0, 3, data);
    if (!gallery_crop_size(data, 3)) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, size, 0, 2, data);
    return JNI_TRUE;
}
