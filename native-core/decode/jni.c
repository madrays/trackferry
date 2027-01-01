// SPDX-License-Identifier: MIT
#include "decode.h"
#include <jni.h>
#include <stdlib.h>

#define METHOD(name) Java_com_trackferry_audio_TrackDecoder_##name
typedef struct {
    Audio *audio;
    JNIEnv *env;
    jobject owner;
    jmethodID read;
    int stride;
} Loader;

// Only local JNI references are needed. Media3 may reopen on another loader thread.
static int read_source(void *opaque, int64_t offset, uint8_t *dst, int count) {
    Loader *l = opaque;
    JNIEnv *env = l->env;
    if ((*env)->ExceptionCheck(env)) return -1;
    jobject data = (*env)->NewDirectByteBuffer(env, dst, count);
    if (!data) return -1;
    int n = (*env)->CallIntMethod(env, l->owner, l->read, (jlong)offset, data);
    (*env)->DeleteLocalRef(env, data);
    return (*env)->ExceptionCheck(env) || n > count ? -1 : n;
}

JNIEXPORT jlong JNICALL METHOD(open)(JNIEnv *env, jobject owner, jlong size, jlongArray result) {
    Loader *l = calloc(1, sizeof(*l));
    if (!l) return 0;
    l->env = env;
    l->owner = owner;
    l->read = (*env)->GetMethodID(env, (*env)->GetObjectClass(env, owner), "readAt", "(JLjava/nio/ByteBuffer;)I");
    int64_t info[4] = {0};
    if (l->read) l->audio = tf_open(read_source, l, size, 1, info);
    if (!l->audio || (*env)->ExceptionCheck(env)) {
        if (info[0] == TF_IO && !(*env)->ExceptionCheck(env))
            (*env)->ThrowNew(env, (*env)->FindClass(env, "java/io/IOException"), "Incomplete audio");
        tf_close(l->audio);
        free(l);
        return 0;
    }
    l->stride = (int)info[1] * 2;
    jlong values[] = { info[0], info[1], info[2], info[3] };
    (*env)->SetLongArrayRegion(env, result, 0, 4, values);
    return (jlong)(intptr_t)l;
}

JNIEXPORT jint JNICALL METHOD(decode)(JNIEnv *env, jobject owner, jlong ptr, jobject buffer) {
    Loader *l = (Loader *)(intptr_t)ptr;
    l->env = env;
    l->owner = owner;
    int size = (*env)->GetDirectBufferCapacity(env, buffer);
    if (size <= 0) return -1;
    return tf_read(l->audio, (*env)->GetDirectBufferAddress(env, buffer), size / l->stride);
}

JNIEXPORT jint JNICALL METHOD(seek)(JNIEnv *env, jobject owner, jlong ptr, jlong frame) {
    Loader *l = (Loader *)(intptr_t)ptr;
    l->env = env;
    l->owner = owner;
    return tf_seek(l->audio, frame);
}

JNIEXPORT void JNICALL METHOD(close)(JNIEnv *env, jobject owner, jlong ptr) {
    Loader *l = (Loader *)(intptr_t)ptr;
    if (l) {
        tf_close(l->audio);
        free(l);
    }
}
