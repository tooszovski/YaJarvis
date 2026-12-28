#include <jni.h>
#include <stddef.h>

extern jint clarify_utf16(const jchar *, size_t, jchar *, size_t);

JNIEXPORT jstring JNICALL Java_local_yajarvis_nativeintegration_NativeClarifier_clarifyNative(
    JNIEnv *jni, jobject self, jstring text) {
    (void)self;
    jchar input[256], output[256];
    if (!text) return NULL;
    jsize len = (*jni)->GetStringLength(jni, text);
    if (len > 256) return NULL;
    (*jni)->GetStringRegion(jni, text, 0, len, input);
    if ((*jni)->ExceptionCheck(jni)) return NULL;
    jint count = clarify_utf16(input, len, output, 256);
    if (count < 0 || count > 256) return NULL;
    return (*jni)->NewString(jni, output, count);
}
