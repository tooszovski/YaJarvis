#include <jni.h>
#include <stddef.h>

/* The limit and the codes match src/lib.rs and NativeClarifier. */
enum { LIMIT = 256, ARGUMENT = -1, JNI_FAILURE = -5 };

extern jint clarify_utf16(const jchar *, size_t, jchar *, size_t);

/* Returns the reply length written into output, 0 for no clarification, or a negative failure code. */
JNIEXPORT jint JNICALL Java_local_yajarvis_nativeintegration_NativeClarifier_clarifyNative(
    JNIEnv *jni, jobject self, jstring text, jcharArray output) {
    (void)self;
    jchar input[LIMIT], reply[LIMIT];
    if (!text || !output) return JNI_FAILURE;
    jsize len = (*jni)->GetStringLength(jni, text);
    if (len < 0 || len > LIMIT) return ARGUMENT;
    jsize capacity = (*jni)->GetArrayLength(jni, output);
    if (capacity > LIMIT) capacity = LIMIT;
    (*jni)->GetStringRegion(jni, text, 0, len, input);
    if ((*jni)->ExceptionCheck(jni)) {
        (*jni)->ExceptionClear(jni);
        return JNI_FAILURE;
    }
    jint count = clarify_utf16(input, (size_t)len, reply, (size_t)capacity);
    if (count <= 0) return count;
    if (count > capacity) return JNI_FAILURE;
    (*jni)->SetCharArrayRegion(jni, output, 0, count, reply);
    if ((*jni)->ExceptionCheck(jni)) {
        (*jni)->ExceptionClear(jni);
        return JNI_FAILURE;
    }
    return count;
}
