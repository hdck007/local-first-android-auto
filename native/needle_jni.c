// JNI bridge: Kotlin <-> the official Cactus engine (libcactus.a, android-arm64),
// running Needle 3 natively. No WebView, no JS engine in between.
//
// The engine owns one process-global model and conversation (per cactus.h docs),
// so every entry point is serialised by the Kotlin side.
#include <jni.h>
#include <stdio.h>
#include <sys/mman.h>
#include <stdlib.h>
#include <string.h>
#include "cactus/cactus.h"

#define OUT_CAPACITY (32 * 1024)

// cactus_load may keep pointers into the archive, so the bytes live for the
// whole process (the Python reference keeps them alive the same way). One
// engine holds Needle (text) and Mirage (vision) side by side.
#define MAX_MODELS 4
static unsigned char *g_weights[MAX_MODELS];
static int g_loaded = 0;
static char g_out[OUT_CAPACITY];
#define VISION_CAPACITY (256 * 1024)
static char g_vision_out[VISION_CAPACITY];

static jstring last_error(JNIEnv *env) {
    const char *e = cactus_last_error();
    return (*env)->NewStringUTF(env, e ? e : "");
}

JNIEXPORT jint JNICALL
Java_com_needle_launcher_engine_NeedleNative_load(JNIEnv *env, jclass cls, jstring jpath, jint threads) {
    if (g_loaded >= MAX_MODELS) return -1004;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    FILE *f = fopen(path, "rb");
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (!f) return -1001;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    if (n <= 0) { fclose(f); return -1005; }
    /* Map the weights from the file instead of copying them onto the heap:
       clean file pages the kernel can drop and re-read under memory pressure,
       rather than private memory that can only be freed by killing the app.
       Private + writable = copy-on-write, in case the engine touches them. */
    unsigned char *buf = (unsigned char *) mmap(NULL, (size_t) n, PROT_READ | PROT_WRITE, MAP_PRIVATE, fileno(f), 0);
    fclose(f);
    if (buf == MAP_FAILED) return -1002;
    if (threads > 0) cactus_set_threads(threads);
    int rc = cactus_load(buf, (unsigned long long) n);
    if (rc < 0) { munmap(buf, (size_t) n); return rc; }
    g_weights[g_loaded++] = buf;
    return cactus_models();
}

JNIEXPORT jint JNICALL
Java_com_needle_launcher_engine_NeedleNative_init(JNIEnv *env, jclass cls, jstring jsystem, jstring jtools) {
    const char *sys = (*env)->GetStringUTFChars(env, jsystem, NULL);
    const char *tools = (*env)->GetStringUTFChars(env, jtools, NULL);
    int rc = cactus_init(sys, tools, NULL);
    (*env)->ReleaseStringUTFChars(env, jsystem, sys);
    (*env)->ReleaseStringUTFChars(env, jtools, tools);
    return rc;
}

JNIEXPORT jstring JNICALL
Java_com_needle_launcher_engine_NeedleNative_complete(JNIEnv *env, jclass cls, jstring jinput, jint max_new_tokens) {
    const char *input = (*env)->GetStringUTFChars(env, jinput, NULL);
    cactus_reset();
    g_out[0] = 0;
    int rc = cactus_complete(input, NULL, 0, max_new_tokens, g_out, OUT_CAPACITY);
    (*env)->ReleaseStringUTFChars(env, jinput, input);
    if (rc < 0) return NULL;
    return (*env)->NewStringUTF(env, g_out);
}

JNIEXPORT jstring JNICALL
Java_com_needle_launcher_engine_NeedleNative_lastError(JNIEnv *env, jclass cls) {
    return last_error(env);
}

// Mirage: packed RGB (w*h*3) + JSON options -> structured JSON (objects, text, boxes 0..1000).
JNIEXPORT jstring JNICALL
Java_com_needle_launcher_engine_NeedleNative_describe(JNIEnv *env, jclass cls, jbyteArray jrgb, jint w, jint h, jstring joptions) {
    jsize n = (*env)->GetArrayLength(env, jrgb);
    if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || n != w * h * 3) return NULL;
    jbyte *rgb = (*env)->GetByteArrayElements(env, jrgb, NULL);
    const char *opts = (*env)->GetStringUTFChars(env, joptions, NULL);
    g_vision_out[0] = 0;
    int rc = cactus_describe((const unsigned char *) rgb, w, h, opts, NULL, NULL, g_vision_out, VISION_CAPACITY);
    (*env)->ReleaseStringUTFChars(env, joptions, opts);
    (*env)->ReleaseByteArrayElements(env, jrgb, rgb, JNI_ABORT);
    if (rc < 0) return NULL;
    return (*env)->NewStringUTF(env, g_vision_out);
}

JNIEXPORT jint JNICALL
Java_com_needle_launcher_engine_NeedleNative_models(JNIEnv *env, jclass cls) {
    return cactus_models();
}

// Whistle: 16 kHz mono float PCM -> JSON transcript. language/keywords may be empty.
JNIEXPORT jstring JNICALL
Java_com_needle_launcher_engine_NeedleNative_transcribe(JNIEnv *env, jclass cls, jfloatArray jpcm, jint samples, jstring jlang, jstring jkeywords) {
    if (samples < 0 || samples > (*env)->GetArrayLength(env, jpcm)) return NULL; // never read past the array
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jpcm, NULL);
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    const char *kw = (*env)->GetStringUTFChars(env, jkeywords, NULL);
    g_out[0] = 0;
    int rc = cactus_transcribe(pcm, samples, lang[0] ? lang : NULL, kw[0] ? kw : NULL, 0, g_out, OUT_CAPACITY);
    (*env)->ReleaseStringUTFChars(env, jkeywords, kw);
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    (*env)->ReleaseFloatArrayElements(env, jpcm, pcm, JNI_ABORT);
    if (rc < 0) return NULL;
    return (*env)->NewStringUTF(env, g_out);
}

JNIEXPORT void JNICALL
Java_com_needle_launcher_engine_NeedleNative_setThreads(JNIEnv *env, jclass cls, jint threads) {
    if (threads > 0) cactus_set_threads(threads);
}
