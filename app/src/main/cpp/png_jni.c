// JNI binding of png_page.h for minty.emanata.reader.LibPng: open a PNG held in a byte array,
// decode it into an ARGB_8888 bitmap, close it.

#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>

#include "png_page.h"

#define EXPORT JNIEXPORT __attribute__((visibility("default")))

typedef struct {
    JNIEnv * env;
    jobject stop;
    jmethodID method;
} asker;

// A question that throws counts as yes.
static int asked(void * arg)
{
    const asker * a = arg;
    const jboolean stop = (*a->env)->CallBooleanMethod(a->env, a->stop, a->method);
    return stop || (*a->env)->ExceptionCheck(a->env);
}

// A handle, or 0; `out` gets the result and what the headers tell (PngPages.kt, PngHead).
EXPORT jlong JNICALL Java_minty_emanata_reader_LibPng_nOpen(JNIEnv * env, jclass type, jbyteArray data, jlong most_pixels, jintArray out)
{
    (void)type;
    png_page * page = NULL;
    png_page_info info = { 0 };
    int result = PNG_PAGE_NO_MEMORY;
    const jsize length = (*env)->GetArrayLength(env, data);
    void * bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (bytes != NULL) {
        result = png_page_open(bytes, (size_t)length, (uint64_t)most_pixels, &page, &info);
        (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, JNI_ABORT);
    }
    const jint values[] = {
        result, (jint)info.width, (jint)info.height, (jint)info.rows, info.alpha, info.tagged, info.profiled, (jint)info.chunk,
    };
    (*env)->SetIntArrayRegion(env, out, 0, (jsize)(sizeof(values) / sizeof(values[0])), values);
    return (jlong)(intptr_t)page;
}

EXPORT jint JNICALL Java_minty_emanata_reader_LibPng_nDecode(JNIEnv * env, jclass type, jlong handle, jbyteArray data, jobject bitmap, jbyteArray colors, jobject stop)
{
    (void)type;
    png_page * page = (png_page *)(intptr_t)handle;
    if (colors != NULL) {
        uint8_t rgba[4 * 256];
        const jsize size = (*env)->GetArrayLength(env, colors);
        if ((size_t)size > sizeof(rgba)) return PNG_PAGE_BITMAP;
        (*env)->GetByteArrayRegion(env, colors, 0, size, (jbyte *)rgba);
        if (!png_page_colors(page, rgba, (size_t)size)) return PNG_PAGE_BITMAP;
    }
    const jsize length = (*env)->GetArrayLength(env, data);
    void * bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (bytes == NULL) return PNG_PAGE_NO_MEMORY;
    const int loaded = png_page_load(page, bytes, (size_t)length);
    (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, JNI_ABORT);
    if (loaded != PNG_PAGE_OK) return loaded;
    AndroidBitmapInfo info;
    void * pixels = NULL;
    asker a = { env, stop, (*env)->GetMethodID(env, (*env)->GetObjectClass(env, stop), "stop", "()Z") };
    if (a.method == NULL || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return PNG_PAGE_BITMAP;
    }
    const int result = png_page_decode(page, pixels, info.stride, (size_t)info.stride * info.height, asked, &a);
    AndroidBitmap_unlockPixels(env, bitmap);
    return result;
}

EXPORT void JNICALL Java_minty_emanata_reader_LibPng_nClose(JNIEnv * env, jclass type, jlong handle)
{
    (void)env;
    (void)type;
    png_page_close((png_page *)(intptr_t)handle);
}
