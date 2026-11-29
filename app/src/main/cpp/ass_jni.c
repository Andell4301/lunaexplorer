#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "ass.h"

#define ASS_JNI(method) Java_com_lunaexplorer_app_ui_LibassNative_##method

typedef struct {
    ASS_Library *library;
    ASS_Renderer *renderer;
    ASS_Track *track;
    int width;
    int height;
    int video_width;
    int video_height;
    int initialized_fonts;
} RenderSession;

static void ignore_message(int level, const char *format, va_list args, void *context)
{
    (void) level;
    (void) format;
    (void) args;
    (void) context;
}

static void destroy(RenderSession *session)
{
    if (session->track)
        ass_free_track(session->track);
    if (session->renderer)
        ass_renderer_done(session->renderer);
    if (session->library)
        ass_library_done(session->library);
    free(session);
}

JNIEXPORT jlong JNICALL ASS_JNI(create)(JNIEnv *env, jobject object)
{
    (void) env;
    (void) object;
    RenderSession *session = calloc(1, sizeof *session);
    if (!session)
        return 0;
    session->library = ass_library_init();
    if (session->library) {
        ass_set_message_cb(session->library, ignore_message, NULL);
        ass_set_extract_fonts(session->library, 1);
        session->renderer = ass_renderer_init(session->library);
    }
    if (!session->renderer) {
        destroy(session);
        return 0;
    }
    ass_set_cache_limits(session->renderer, 0, 24);
    return (jlong) (intptr_t) session;
}

JNIEXPORT void JNICALL ASS_JNI(close)(JNIEnv *env, jobject object, jlong handle)
{
    (void) env;
    (void) object;
    destroy((RenderSession *) (intptr_t) handle);
}

JNIEXPORT jboolean JNICALL ASS_JNI(setHeader)(JNIEnv *env, jobject object, jlong handle, jbyteArray header)
{
    (void) object;
    RenderSession *session = (RenderSession *) (intptr_t) handle;
    jbyte *bytes = (*env)->GetByteArrayElements(env, header, NULL);
    if (!bytes)
        return JNI_FALSE;
    session->track = ass_new_track(session->library);
    if (session->track)
        ass_process_codec_private(session->track, (char *) bytes, (*env)->GetArrayLength(env, header));
    (*env)->ReleaseByteArrayElements(env, header, bytes, JNI_ABORT);
    return session->track && session->track->track_type != TRACK_TYPE_UNKNOWN;
}

JNIEXPORT jboolean JNICALL ASS_JNI(readScript)(JNIEnv *env, jobject object, jlong handle, jbyteArray script)
{
    (void) object;
    RenderSession *session = (RenderSession *) (intptr_t) handle;
    jbyte *bytes = (*env)->GetByteArrayElements(env, script, NULL);
    if (!bytes)
        return JNI_FALSE;
    session->track = ass_read_memory(session->library, (char *) bytes, (*env)->GetArrayLength(env, script), NULL);
    (*env)->ReleaseByteArrayElements(env, script, bytes, JNI_ABORT);
    return session->track && session->track->track_type != TRACK_TYPE_UNKNOWN;
}

JNIEXPORT void JNICALL ASS_JNI(addEvent)(JNIEnv *env, jobject object, jlong handle, jbyteArray event,
                                        jlong start, jlong duration)
{
    (void) object;
    if (start < LLONG_MIN / 4 || start > LLONG_MAX / 4 || duration <= 0 || duration > LLONG_MAX / 4)
        return;
    RenderSession *session = (RenderSession *) (intptr_t) handle;
    jbyte *bytes = (*env)->GetByteArrayElements(env, event, NULL);
    if (!bytes)
        return;
    ass_process_chunk(session->track, (const char *) bytes, (*env)->GetArrayLength(env, event), start, duration);
    (*env)->ReleaseByteArrayElements(env, event, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL ASS_JNI(addFont)(JNIEnv *env, jobject object, jlong handle, jstring name, jbyteArray font)
{
    (void) object;
    RenderSession *session = (RenderSession *) (intptr_t) handle;
    const char *filename = (*env)->GetStringUTFChars(env, name, NULL);
    if (!filename)
        return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, font, NULL);
    if (bytes) {
        ass_add_font(session->library, filename, (const char *) bytes, (*env)->GetArrayLength(env, font));
        (*env)->ReleaseByteArrayElements(env, font, bytes, JNI_ABORT);
    }
    (*env)->ReleaseStringUTFChars(env, name, filename);
}

static int minimum(int a, int b) { return a < b ? a : b; }
static int maximum(int a, int b) { return a > b ? a : b; }

static unsigned blend(unsigned source, unsigned destination, unsigned alpha, unsigned retained, unsigned output)
{
    return (source * alpha + destination * retained + output / 2) / output;
}

static void blend_image(jint *pixels, int width, int height, ASS_Image *image)
{
    const int left = maximum(0, image->dst_x);
    const int top = maximum(0, image->dst_y);
    const int right = minimum(width, image->dst_x + image->w);
    const int bottom = minimum(height, image->dst_y + image->h);
    if (right <= left || bottom <= top)
        return;
    const unsigned red = image->color >> 24;
    const unsigned green = image->color >> 16 & 255;
    const unsigned blue = image->color >> 8 & 255;
    const unsigned opacity = 255 - (image->color & 255);
    if (!opacity)
        return;
    for (int y = top; y < bottom; y++) {
        const uint8_t *mask = image->bitmap + (size_t) (y - image->dst_y) * image->stride + left - image->dst_x;
        jint *row = pixels + (size_t) y * width + left;
        for (int x = left; x < right; x++) {
            const unsigned alpha = (*mask++ * opacity + 127) / 255;
            if (alpha) {
                const uint32_t dest = (uint32_t) *row;
                const unsigned retained = ((dest >> 24) * (255 - alpha) + 127) / 255;
                const unsigned output = alpha + retained;
                const unsigned r = blend(red, dest >> 16 & 255, alpha, retained, output);
                const unsigned g = blend(green, dest >> 8 & 255, alpha, retained, output);
                const unsigned b = blend(blue, dest & 255, alpha, retained, output);
                *row = (jint) (output << 24 | r << 16 | g << 8 | b);
            }
            row++;
        }
    }
}

JNIEXPORT jboolean JNICALL ASS_JNI(render)(JNIEnv *env, jobject object, jlong handle, jint width, jint height,
                                          jint video_width, jint video_height, jlong time, jboolean force, jintArray output)
{
    (void) object;
    if (width <= 0 || height <= 0 || (jlong) width * height > (*env)->GetArrayLength(env, output))
        return JNI_FALSE;
    RenderSession *session = (RenderSession *) (intptr_t) handle;
    if (!session->initialized_fonts) {
        ass_set_fonts(session->renderer, NULL, "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 0);
        session->initialized_fonts = 1;
    }
    if (session->width != width || session->height != height) {
        ass_set_frame_size(session->renderer, width, height);
        session->width = width;
        session->height = height;
        force = JNI_TRUE;
    }
    if (session->video_width != video_width || session->video_height != video_height) {
        ass_set_storage_size(session->renderer, video_width > 0 ? video_width : width, video_height > 0 ? video_height : height);
        session->video_width = video_width;
        session->video_height = video_height;
    }
    int changed = 0;
    ASS_Image *images = ass_render_frame(session->renderer, session->track, time, &changed);
    if (!changed && !force)
        return JNI_FALSE;
    jint *pixels = (*env)->GetPrimitiveArrayCritical(env, output, NULL);
    if (!pixels)
        return JNI_FALSE;
    memset(pixels, 0, (size_t) width * height * sizeof *pixels);
    for (ASS_Image *image = images; image; image = image->next)
        blend_image(pixels, width, height, image);
    (*env)->ReleasePrimitiveArrayCritical(env, output, pixels, 0);
    return JNI_TRUE;
}
