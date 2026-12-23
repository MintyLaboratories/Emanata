// Encoding a page's pixels as a lossy JPEG XL straight from where they are, and decoding
// such a file against them.
#pragma once

#include <stddef.h>
#include <stdint.h>

#include <jxl/decode.h>
#include <jxl/encode.h>

// Every libjxl function called here.
#define JL_FUNCTIONS(X)                                                                                        \
    X(JxlEncoderCreate) X(JxlEncoderDestroy) X(JxlEncoderInitBasicInfo) X(JxlEncoderSetBasicInfo)             \
    X(JxlColorEncodingSetToSRGB) X(JxlEncoderSetColorEncoding) X(JxlEncoderSetOutputProcessor)                \
    X(JxlEncoderFrameSettingsCreate) X(JxlEncoderFrameSettingsSetOption) X(JxlEncoderDistanceFromQuality)     \
    X(JxlEncoderSetFrameDistance) X(JxlEncoderAddChunkedFrame) X(JxlEncoderCloseInput) X(JxlEncoderFlushInput) \
    X(JxlDecoderCreate) X(JxlDecoderDestroy) X(JxlDecoderSubscribeEvents) X(JxlDecoderSetInput)               \
    X(JxlDecoderCloseInput) X(JxlDecoderProcessInput) X(JxlDecoderGetBasicInfo) X(JxlDecoderSetImageOutCallback)

// libjxl's functions, as jxl-coder's libjxl.so exports them.
typedef struct {
#define JL_FIELD(name) __typeof__(&name) name;
    JL_FUNCTIONS(JL_FIELD)
#undef JL_FIELD
} jl_api;

// jxl-coder's libjxl.so, opened once; null when it is missing or lacks a function.
const jl_api * jl_coder(void);

// An opaque sRGB image: `height` rows of `width` RGBA pixels, 8 bits a sample, `stride` bytes
// apart. Its alpha is ignored.
typedef struct {
    const uint8_t * pixels;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
} jl_image;

// `image` as a lossy (XYB) JPEG XL without alpha: one gray channel with `gray` (its green),
// else color; at `quality` (1-99, libjxl's scale), `effort` (1-9) and faster-decoding tier
// `tier` (0-4). Runs on the calling thread, reading the pixels a piece at a time at every
// quality and effort: at 32 megapixels it takes under 400 MB besides the image. The file's
// bytes, `size` of them, for the caller to free; null when it fails.
uint8_t * jl_encode(const jl_api * api, const jl_image * image, int gray, float quality, int effort, int tier, size_t * size);

// Decodes the first frame of `data` whole, keeping none of it: the mean difference of its
// color samples from those of `image`, in levels of 255. Negative when it does not decode
// whole, is another size, or is stored turned.
double jl_difference(const jl_api * api, const uint8_t * data, size_t size, const jl_image * image);
