#include <jni.h>
#include <stdint.h>

extern uint32_t gallery_append(const int64_t *, size_t, int32_t *, size_t, uint32_t, uint32_t, int32_t, int32_t);
extern uint32_t gallery_index(const int64_t *, size_t, int32_t *, size_t, int64_t *, size_t, int32_t, int32_t);
extern uint32_t gallery_offsets(const int32_t *, size_t, int32_t *, size_t, int32_t, int32_t);
extern uint32_t gallery_budget(int32_t *, size_t);
extern uint32_t gallery_looks(float *, size_t, float);
extern uint32_t gallery_gesture(float *, size_t);
extern int32_t gallery_page(int32_t, int32_t, int32_t, int32_t);
extern uint32_t gallery_previews(int32_t *, size_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
extern uint32_t gallery_fit(int32_t *, size_t);

#define MEDIA(name) Java_dev_bloodnative_tour_MediaPlan_##name

JNIEXPORT jint JNICALL MEDIA(index)(JNIEnv *env, jclass cls, jlongArray data, jint records,
        jintArray order, jlongArray totals, jint mask, jboolean oldest, jint prefix, jint visible) {
    jsize n = (*env)->GetArrayLength(env, order);
    jsize t = (*env)->GetArrayLength(env, totals);
    if (records <= 0 || records > (*env)->GetArrayLength(env, data) / 6) return 0;
    jlong *scan = (*env)->GetLongArrayElements(env, data, NULL);
    if (!scan) return 0;
    jint *out = (*env)->GetIntArrayElements(env, order, NULL);
    jlong dummy = 0;
    jlong *stats = !t ? &dummy : out ? (*env)->GetLongArrayElements(env, totals, NULL) : NULL;
    jint count = 0;
    if (out && stats) {
        if (prefix >= 0) count = gallery_append(scan, (size_t)records * 6, out, n, prefix, visible, mask, oldest);
        else count = gallery_index(scan, (size_t)records * 6, out, n, stats, t, mask, oldest);
    }
    if (t && stats) (*env)->ReleaseLongArrayElements(env, totals, stats, 0);
    if (out) (*env)->ReleaseIntArrayElements(env, order, out, 0);
    (*env)->ReleaseLongArrayElements(env, data, scan, JNI_ABORT);
    return count;
}

JNIEXPORT jint JNICALL MEDIA(offsets)(JNIEnv *env, jclass cls, jintArray days, jintArray offsets,
        jint columns, jboolean headers) {
    jsize n = (*env)->GetArrayLength(env, days);
    jsize capacity = (*env)->GetArrayLength(env, offsets);
    if (!n) return 0;
    jint *in = (*env)->GetIntArrayElements(env, days, NULL);
    if (!in) return 0;
    jint *out = (*env)->GetIntArrayElements(env, offsets, NULL);
    jint count = out ? gallery_offsets(in, n, out, capacity, columns, headers) : 0;
    if (out) (*env)->ReleaseIntArrayElements(env, offsets, out, 0);
    (*env)->ReleaseIntArrayElements(env, days, in, JNI_ABORT);
    return count;
}

JNIEXPORT jboolean JNICALL MEDIA(budget)(JNIEnv *env, jclass cls, jintArray profile) {
    jint p[8];
    jsize count = (*env)->GetArrayLength(env, profile);
    if (count != 7 && count != 8) return JNI_FALSE;
    (*env)->GetIntArrayRegion(env, profile, 0, count, p);
    if (!gallery_budget(p, count)) return JNI_FALSE;
    (*env)->SetIntArrayRegion(env, profile, 0, count, p);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL MEDIA(gesture)(JNIEnv *env, jclass cls, jfloatArray transform) {
    jfloat v[13];
    jsize length=(*env)->GetArrayLength(env, transform);
    if (length!=12 && length!=13) return JNI_FALSE;
    (*env)->GetFloatArrayRegion(env, transform, 0, length, v);
    if (!gallery_gesture(v, length)) return JNI_FALSE;
    (*env)->SetFloatArrayRegion(env, transform, 0, 3, v);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL MEDIA(page)(JNIEnv *env, jclass cls, jint index, jint count, jint delta, jint threshold) {
    return gallery_page(index, count, delta, threshold);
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

// Library state stays in Java-owned primitive arrays across calls.
extern int64_t gallery_changes(int64_t *, size_t, int32_t, int64_t, int64_t);
extern void gallery_stars(int64_t *, size_t, const int64_t *, size_t);
extern int32_t gallery_row(const int32_t *, size_t, int32_t);
extern int32_t gallery_evict(const int64_t *, size_t);
extern uint32_t gallery_folders(const int64_t *, size_t, int32_t *, size_t, int32_t);

JNIEXPORT jlong JNICALL MEDIA(changes)(JNIEnv *env, jclass cls, jlongArray queue, jint op, jlong id, jlong now) {
    jsize n = (*env)->GetArrayLength(env, queue);
    jlong *q = (*env)->GetLongArrayElements(env, queue, NULL);
    if (!q) return 0;
    jlong result = gallery_changes(q, n, op, id, now);
    (*env)->ReleaseLongArrayElements(env, queue, q, op == 1 ? JNI_ABORT : 0);
    return result;
}

JNIEXPORT void JNICALL MEDIA(stars)(JNIEnv *env, jclass cls, jlongArray data, jint first, jint end, jlongArray pairs) {
    jsize n = (*env)->GetArrayLength(env, pairs);
    if (!n || first < 0 || first >= end || end > (*env)->GetArrayLength(env, data)/6) return;
    jlong *prefs = (*env)->GetLongArrayElements(env, pairs, NULL);
    if (!prefs) return;
    jlong *scan = (*env)->GetLongArrayElements(env, data, NULL);
    if (scan) {
        gallery_stars(scan + first*6, (size_t)(end-first)*6, prefs, n);
        (*env)->ReleaseLongArrayElements(env, data, scan, 0);
    }
    (*env)->ReleaseLongArrayElements(env, pairs, prefs, JNI_ABORT);
}

JNIEXPORT jint JNICALL MEDIA(row)(JNIEnv *env, jclass cls, jintArray offsets, jint index) {
    jsize n = (*env)->GetArrayLength(env, offsets);
    // Bounded binary search only. No allocation or JNI calls while pinned.
    jint *rows = (*env)->GetPrimitiveArrayCritical(env, offsets, NULL);
    if (!rows) return -1;
    jint result = gallery_row(rows, n, index);
    (*env)->ReleasePrimitiveArrayCritical(env, offsets, rows, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL MEDIA(evict)(JNIEnv *env, jclass cls, jlongArray sizes) {
    jsize n = (*env)->GetArrayLength(env, sizes);
    jlong *bytes = (*env)->GetLongArrayElements(env, sizes, NULL);
    if (!bytes) return 0;
    jint result = gallery_evict(bytes,n);
    (*env)->ReleaseLongArrayElements(env, sizes, bytes, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL MEDIA(folders)(JNIEnv *env, jclass cls, jlongArray keys, jintArray order, jint sort) {
    jsize n = (*env)->GetArrayLength(env, keys);
    jsize capacity = (*env)->GetArrayLength(env, order);
    if (!capacity) return 0;
    jlong *data = (*env)->GetLongArrayElements(env, keys, NULL);
    if (!data) return 0;
    jint *out = (*env)->GetIntArrayElements(env, order, NULL);
    jint result = out ? gallery_folders(data,n,out,capacity,sort) : 0;
    if (out) (*env)->ReleaseIntArrayElements(env, order, out, 0);
    (*env)->ReleaseLongArrayElements(env, keys, data, JNI_ABORT);
    return result;
}

extern int32_t gallery_patch(const int64_t *, size_t, const int64_t *, size_t,
                             const int64_t *, size_t, int32_t *, size_t);
extern int32_t gallery_star_set(int64_t *, size_t, int64_t, int32_t);

JNIEXPORT jint JNICALL MEDIA(starSet)(JNIEnv *env, jclass cls, jlongArray pairs, jlong id, jboolean value) {
    jsize n = (*env)->GetArrayLength(env, pairs);
    jlong *data = (*env)->GetLongArrayElements(env, pairs, NULL);
    if (!data) return 0;
    jint used = gallery_star_set(data,n,id,value);
    (*env)->ReleaseLongArrayElements(env, pairs,data,0);
    return used;
}

JNIEXPORT jint JNICALL MEDIA(patch)(JNIEnv *env, jclass cls, jlongArray old, jint size,
        jlongArray delta, jint updates, jlongArray ids, jintArray work) {
    jsize n = (*env)->GetArrayLength(env, ids);
    jsize capacity = (*env)->GetArrayLength(env, work);
    if (size < 0 || size > (*env)->GetArrayLength(env, old)/6 ||
        updates < 0 || updates > (*env)->GetArrayLength(env, delta)/6 || !n) return -1;
    jlong dummy = 0;
    jlong *src = size ? (*env)->GetLongArrayElements(env, old, NULL) : &dummy;
    if (!src) return -1;
    jlong *changes = updates ? (*env)->GetLongArrayElements(env, delta, NULL) : &dummy;
    jlong *keys = changes ? (*env)->GetLongArrayElements(env, ids, NULL) : NULL;
    jint *out = keys ? (*env)->GetIntArrayElements(env, work, NULL) : NULL;
    jint count = out ? gallery_patch(src,size*6,changes,updates*6,keys,n,out,capacity) : -1;
    if (out) (*env)->ReleaseIntArrayElements(env, work,out,0);
    if (keys) (*env)->ReleaseLongArrayElements(env,ids,keys,JNI_ABORT);
    if (updates && changes) (*env)->ReleaseLongArrayElements(env,delta,changes,JNI_ABORT);
    if (size) (*env)->ReleaseLongArrayElements(env,old,src,JNI_ABORT);
    return count;
}

extern uint32_t gallery_motion(float *, size_t, int32_t);
JNIEXPORT jboolean JNICALL MEDIA(motion)(JNIEnv *env, jclass cls, jfloatArray state, jint op) {
    jfloat frame[34];
    if ((*env)->GetArrayLength(env,state) != 34) return JNI_FALSE;
    (*env)->GetFloatArrayRegion(env,state,0,34,frame);
    if (!gallery_motion(frame,34,op)) return JNI_FALSE;
    (*env)->SetFloatArrayRegion(env,state,10,24,frame+10);
    return JNI_TRUE;
}

extern uint32_t gallery_viewer_open(uint8_t *, size_t);
JNIEXPORT jlong JNICALL Java_dev_bloodnative_tour_Engine_openViewer(JNIEnv *env, jobject self, jobject out) {
    return gallery_viewer_open((*env)->GetDirectBufferAddress(env,out), (*env)->GetDirectBufferCapacity(env,out));
}

extern int32_t gallery_horizontal(int32_t, float, float);
extern int32_t gallery_destination(int32_t, float, float, float, int32_t);
extern uint32_t gallery_membership(const int64_t *, size_t, const int64_t *, size_t, int32_t *, size_t);

JNIEXPORT jboolean JNICALL MEDIA(horizontal)(JNIEnv *env, jclass cls, jint page, jfloat dx, jfloat dy) {
    return gallery_horizontal(page, dx, dy) != 0;
}

JNIEXPORT jint JNICALL MEDIA(destination)(JNIEnv *env, jclass cls, jint page, jfloat position,
        jfloat velocity, jfloat density, jboolean interrupted) {
    return gallery_destination(page, position, velocity, density, interrupted);
}

JNIEXPORT jboolean JNICALL MEDIA(membership)(JNIEnv *env, jclass cls, jlongArray library,
        jlongArray cards, jint records, jintArray output) {
    jsize capacity = (*env)->GetArrayLength(env, output);
    if (records < 0 || records >= capacity || records > (*env)->GetArrayLength(env, library)/6 ||
        records > (*env)->GetArrayLength(env, cards)/6) return JNI_FALSE;
    size_t length = (size_t)records * 6;
    jlong *a = (*env)->GetLongArrayElements(env, library, NULL);
    if (!a) return JNI_FALSE;
    jlong *b = (*env)->GetLongArrayElements(env, cards, NULL);
    jint *out = b ? (*env)->GetIntArrayElements(env, output, NULL) : NULL;
    jboolean ok = out && gallery_membership(a, length, b, length, out, capacity);
    if (out) (*env)->ReleaseIntArrayElements(env, output, out, ok ? 0 : JNI_ABORT);
    if (b) (*env)->ReleaseLongArrayElements(env, cards, b, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, library, a, JNI_ABORT);
    return ok;
}

extern uint32_t gallery_valid_name(const uint16_t *, size_t);
extern uint32_t gallery_valid_year(int32_t);

JNIEXPORT jboolean JNICALL MEDIA(validName)(JNIEnv *env, jclass cls, jstring name) {
    jsize length = (*env)->GetStringLength(env, name);
    const jchar *units = (*env)->GetStringChars(env, name, NULL);
    if (!units) return JNI_FALSE;
    jboolean ok = gallery_valid_name(units, length) != 0;
    (*env)->ReleaseStringChars(env, name, units);
    return ok;
}

JNIEXPORT jboolean JNICALL MEDIA(validYear)(JNIEnv *env, jclass cls, jint year) {
    return gallery_valid_year(year) != 0;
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

JNIEXPORT jboolean JNICALL MEDIA(looks)(JNIEnv *env, jclass cls, jfloatArray out, jfloat mean) {
    jsize n = (*env)->GetArrayLength(env, out);
    jfloat *v = (*env)->GetFloatArrayElements(env, out, NULL);
    if (!v) return JNI_FALSE;
    uint32_t ok = gallery_looks(v, n, mean);
    (*env)->ReleaseFloatArrayElements(env, out, v, 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}
