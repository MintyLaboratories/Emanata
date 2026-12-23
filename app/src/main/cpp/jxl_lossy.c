#include "jxl_lossy.h"

#include <dlfcn.h>
#include <pthread.h>
#include <stdlib.h>

static pthread_once_t coder_once = PTHREAD_ONCE_INIT;
static jl_api coder_api;
static const jl_api * coder_ready;

static void load_coder(void)
{
    void * lib = dlopen("libjxl.so", RTLD_NOW | RTLD_LOCAL);
    if (lib == NULL) return;
#define JL_RESOLVE(name)                                            \
    coder_api.name = (__typeof__(&name))dlsym(lib, #name);          \
    if (coder_api.name == NULL) return;
    JL_FUNCTIONS(JL_RESOLVE)
#undef JL_RESOLVE
    coder_ready = &coder_api;
}

const jl_api * jl_coder(void)
{
    pthread_once(&coder_once, load_coder);
    return coder_ready;
}

static int valid(const jl_image * image)
{
    return image->pixels != NULL && image->width > 0 && image->height > 0 && image->stride / 4 >= image->width;
}

// The pixels the encoder reads, and how.
typedef struct {
    const jl_image * image;
    int channels;
} Source;

static void color_format(void * opaque, JxlPixelFormat * format)
{
    const Source * s = opaque;
    const JxlPixelFormat packed = { (uint32_t)s->channels, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0 };
    *format = packed;
}

// A rectangle of the image without its alpha (libjxl takes none for an image that has none).
static const void * color_at(void * opaque, size_t left, size_t top, size_t width, size_t height, size_t * row_offset)
{
    const Source * s = opaque;
    const size_t row = width * (size_t)s->channels;
    uint8_t * out = malloc(row * height);
    if (out == NULL) return NULL;
    *row_offset = row;
    uint8_t * d = out;
    for (size_t y = 0; y < height; y++) {
        const uint8_t * p = s->image->pixels + (top + y) * s->image->stride + left * 4;
        if (s->channels == 1) {
            for (size_t x = 0; x < width; x++, p += 4) *d++ = p[1];
        } else {
            for (size_t x = 0; x < width; x++, p += 4, d += 3) {
                d[0] = p[0];
                d[1] = p[1];
                d[2] = p[2];
            }
        }
    }
    return out;
}

// No extra channels: never asked for.
static void extra_format(void * opaque, size_t index, JxlPixelFormat * format)
{
    (void)index;
    color_format(opaque, format);
    format->num_channels = 1;
}

static const void * extra_at(void * opaque, size_t index, size_t left, size_t top, size_t width, size_t height, size_t * row_offset)
{
    (void)opaque, (void)index, (void)left, (void)top, (void)width, (void)height;
    *row_offset = 0;
    return NULL;
}

static void release_pixels(void * opaque, const void * pixels)
{
    (void)opaque;
    free((void *)pixels);
}

// The file as the encoder writes it.
typedef struct {
    uint8_t * data;
    size_t size;
    size_t capacity;
} Output;

static void * output_buffer(void * opaque, size_t * size)
{
    Output * o = opaque;
    if (o->capacity - o->size < *size) {
        const size_t twice = o->capacity * 2;
        const size_t needed = o->size + *size;
        const size_t capacity = twice > needed ? twice : needed;
        uint8_t * grown = realloc(o->data, capacity);
        if (grown == NULL) {
            // Stops the encoder.
            *size = 0;
            return NULL;
        }
        o->data = grown;
        o->capacity = capacity;
    }
    *size = o->capacity - o->size;
    return o->data + o->size;
}

static void output_written(void * opaque, size_t written)
{
    Output * o = opaque;
    o->size += written;
}

// The output never seeks back, so nothing needs a final position.
static void output_final(void * opaque, uint64_t position)
{
    (void)opaque, (void)position;
}

uint8_t * jl_encode(const jl_api * api, const jl_image * image, int gray, float quality, int effort, int tier, size_t * size)
{
    if (api == NULL || !valid(image) || !(quality >= 1 && quality <= 99)) return NULL;
    JxlEncoder * enc = api->JxlEncoderCreate(NULL);
    if (enc == NULL) return NULL;
    Source source = { image, gray ? 1 : 3 };
    Output out = { NULL, 0, 0 };
    const struct JxlEncoderOutputProcessor processor = { &out, output_buffer, output_written, NULL, output_final };
    const struct JxlChunkedFrameInputSource input = { &source, color_format, color_at, extra_format, extra_at, release_pixels };

    JxlBasicInfo info;
    api->JxlEncoderInitBasicInfo(&info);
    info.xsize = image->width;
    info.ysize = image->height;
    info.bits_per_sample = 8;
    info.num_color_channels = (uint32_t)source.channels;
    // XYB, libjxl's color space for lossy images.
    info.uses_original_profile = JXL_FALSE;
    JxlColorEncoding srgb;
    api->JxlColorEncodingSetToSRGB(&srgb, gray ? JXL_TRUE : JXL_FALSE);

    // With an output processor the frame is encoded as it is added, its pixels read piece by piece.
    int ok = api->JxlEncoderSetOutputProcessor(enc, processor) == JXL_ENC_SUCCESS && api->JxlEncoderSetBasicInfo(enc, &info) == JXL_ENC_SUCCESS &&
             api->JxlEncoderSetColorEncoding(enc, &srgb) == JXL_ENC_SUCCESS;
    if (ok) {
        JxlEncoderFrameSettings * settings = api->JxlEncoderFrameSettingsCreate(enc, NULL);
        ok = settings != NULL && api->JxlEncoderFrameSettingsSetOption(settings, JXL_ENC_FRAME_SETTING_EFFORT, effort) == JXL_ENC_SUCCESS &&
             api->JxlEncoderFrameSettingsSetOption(settings, JXL_ENC_FRAME_SETTING_DECODING_SPEED, tier) == JXL_ENC_SUCCESS &&
             // Pieces at every quality and effort. libjxl's defaults encode the page whole at effort 8 and up,
             // or a distance of 3 and up, and halve it at a distance of 10 and up.
             api->JxlEncoderFrameSettingsSetOption(settings, JXL_ENC_FRAME_SETTING_BUFFERING, 2) == JXL_ENC_SUCCESS &&
             api->JxlEncoderFrameSettingsSetOption(settings, JXL_ENC_FRAME_SETTING_RESAMPLING, 1) == JXL_ENC_SUCCESS &&
             api->JxlEncoderSetFrameDistance(settings, api->JxlEncoderDistanceFromQuality(quality)) == JXL_ENC_SUCCESS &&
             api->JxlEncoderAddChunkedFrame(settings, JXL_TRUE, input) == JXL_ENC_SUCCESS;
    }
    if (ok) {
        api->JxlEncoderCloseInput(enc);
        ok = api->JxlEncoderFlushInput(enc) == JXL_ENC_SUCCESS && out.size > 0;
    }
    api->JxlEncoderDestroy(enc);
    if (!ok) {
        free(out.data);
        return NULL;
    }
    *size = out.size;
    return out.data;
}

// Sums the differences of decoded pixels from an image's.
typedef struct {
    const jl_image * image;
    uint64_t pixels;
    uint64_t difference;
} Compare;

static void compare_run(void * opaque, size_t x, size_t y, size_t n, const void * pixels)
{
    Compare * c = opaque;
    const uint8_t * a = pixels;
    const uint8_t * b = c->image->pixels + y * c->image->stride + x * 4;
    uint64_t sum = 0;
    for (size_t i = 0; i < n; i++, a += 3, b += 4) {
        for (int k = 0; k < 3; k++) sum += (uint64_t)(a[k] > b[k] ? a[k] - b[k] : b[k] - a[k]);
    }
    c->pixels += n;
    c->difference += sum;
}

double jl_difference(const jl_api * api, const uint8_t * data, size_t size, const jl_image * image)
{
    if (api == NULL || !valid(image)) return -1;
    JxlDecoder * dec = api->JxlDecoderCreate(NULL);
    if (dec == NULL) return -1;
    // Without a parallel runner every run of pixels comes on this thread.
    Compare compare = { image, 0, 0 };
    const JxlPixelFormat format = { 3, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0 };
    int ok = 0;
    int going = api->JxlDecoderSubscribeEvents(dec, JXL_DEC_BASIC_INFO | JXL_DEC_FULL_IMAGE) == JXL_DEC_SUCCESS &&
                api->JxlDecoderSetInput(dec, data, size) == JXL_DEC_SUCCESS;
    if (going) api->JxlDecoderCloseInput(dec);
    while (going) {
        const JxlDecoderStatus status = api->JxlDecoderProcessInput(dec);
        if (status == JXL_DEC_BASIC_INFO) {
            JxlBasicInfo info;
            going = api->JxlDecoderGetBasicInfo(dec, &info) == JXL_DEC_SUCCESS && info.xsize == image->width && info.ysize == image->height &&
                    info.orientation == JXL_ORIENT_IDENTITY;
        } else if (status == JXL_DEC_NEED_IMAGE_OUT_BUFFER) {
            going = api->JxlDecoderSetImageOutCallback(dec, &format, compare_run, &compare) == JXL_DEC_SUCCESS;
        } else {
            // The first frame only; anything else is an error or an early end.
            ok = status == JXL_DEC_FULL_IMAGE;
            going = 0;
        }
    }
    api->JxlDecoderDestroy(dec);
    const uint64_t pixels = (uint64_t)image->width * image->height;
    return ok && compare.pixels == pixels ? (double)compare.difference / (double)(pixels * 3) : -1;
}
