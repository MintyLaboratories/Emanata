// A PNG decoded by libpng and zlib as Android's decoder has them do it, to compare png_page.c with:
// the same libpng transforms, then its pixel formats, a row at a time.
#pragma once

#include <png.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    const uint8_t * data;
    size_t left;
} reference_input;

static void reference_read(png_structp png, png_bytep out, size_t n)
{
    reference_input * in = png_get_io_ptr(png);
    if (n > in->left) png_error(png, "cut");
    memcpy(out, in->data, n);
    in->data += n;
    in->left -= n;
}

static void reference_error(png_structp png, png_const_charp text)
{
    (void)text;
    longjmp(png_jmpbuf(png), 1);
}

static void reference_warning(png_structp png, png_const_charp text)
{
    (void)text;
    ++*(int *)png_get_error_ptr(png);
}

static uint8_t reference_mul(int v, int a)
{
    return (uint8_t)((v * a + 127) / 255);
}

typedef struct {
    uint32_t width;
    uint32_t height;
    uint8_t * pixels;
    int warnings;
} reference_image;

// A row of `n` pixels as libpng gives it, as Android's pixels.
static void reference_row(const uint8_t * restrict p, uint8_t * restrict o, size_t n, int channels, const uint8_t * table)
{
    if (table != NULL) {
        for (size_t x = 0; x < n; x++) memcpy(o + 4 * x, table + 4 * p[x], 4);
    } else if (channels == 1) {
        for (size_t x = 0; x < n; x++) {
            const uint8_t px[4] = { p[x], p[x], p[x], 255 };
            memcpy(o + 4 * x, px, 4);
        }
    } else if (channels == 3) {
        for (size_t x = 0; x < n; x++) {
            const uint8_t px[4] = { p[3 * x], p[3 * x + 1], p[3 * x + 2], 255 };
            memcpy(o + 4 * x, px, 4);
        }
    } else {
        for (size_t x = 0; x < n; x++, p += channels, o += 4) {
            const int a = p[channels - 1];
            for (int c = 0; c < 3; c++) o[c] = reference_mul(p[channels == 2 ? 0 : c], a);
            o[3] = (uint8_t)a;
        }
    }
}

// 1 and `out`, to free, when all of the PNG decodes; else 0.
static int reference_decode(const uint8_t * data, size_t length, reference_image * out)
{
    memset(out, 0, sizeof(*out));
    reference_input in = { data, length };
    png_structp png = png_create_read_struct(PNG_LIBPNG_VER_STRING, &out->warnings, reference_error, reference_warning);
    png_infop info = png_create_info_struct(png);
    uint8_t * volatile stored = NULL;
    png_bytep * volatile rows = NULL;
    if (setjmp(png_jmpbuf(png))) {
        png_destroy_read_struct(&png, &info, NULL);
        free(stored);
        free((void *)rows);
        free(out->pixels);
        out->pixels = NULL;
        return 0;
    }
    png_set_read_fn(png, &in, reference_read);
    png_read_info(png, info);
    png_uint_32 w, h;
    int depth, color, interlace;
    png_get_IHDR(png, info, &w, &h, &depth, &color, &interlace, NULL, NULL);
    if ((uint64_t)w * h > 60000000) png_error(png, "large");
    const int trns = png_get_valid(png, info, PNG_INFO_tRNS) != 0;
    if (depth == 16 && (color == PNG_COLOR_TYPE_GRAY || color == PNG_COLOR_TYPE_GRAY_ALPHA)) png_set_strip_16(png);
    if (color == PNG_COLOR_TYPE_PALETTE && depth < 8) png_set_packing(png);
    if (color == PNG_COLOR_TYPE_GRAY && depth < 8) png_set_expand_gray_1_2_4_to_8(png);
    if (color != PNG_COLOR_TYPE_PALETTE && trns) png_set_tRNS_to_alpha(png);
    png_set_interlace_handling(png);
    uint8_t table[256 * 4] = { 0 };
    if (color == PNG_COLOR_TYPE_PALETTE) {
        png_colorp palette = NULL;
        int count = 0, transparent = 0;
        png_bytep alphas = NULL;
        png_get_PLTE(png, info, &palette, &count);
        png_get_tRNS(png, info, &alphas, &transparent, NULL);
        for (int i = 0; i < 256; i++) {
            const int from = i < count ? i : count - 1;
            const int a = trns && from < transparent ? alphas[from] : 255;
            table[4 * i] = reference_mul(palette[from].red, a);
            table[4 * i + 1] = reference_mul(palette[from].green, a);
            table[4 * i + 2] = reference_mul(palette[from].blue, a);
            table[4 * i + 3] = (uint8_t)a;
        }
    }
    png_read_update_info(png, info);
    const size_t line = png_get_rowbytes(png, info);
    const int channels = png_get_channels(png, info);
    if (png_get_bit_depth(png, info) > 8) png_error(png, "16-bit color");
    out->width = w;
    out->height = h;
    out->pixels = malloc((size_t)w * h * 4);
    if (interlace) {
        stored = malloc(line * h);
        rows = malloc(h * sizeof(png_bytep));
        for (png_uint_32 y = 0; y < h; y++) rows[y] = stored + line * y;
        png_read_image(png, (png_bytepp)rows);
    } else {
        stored = malloc(line);
    }
    for (png_uint_32 y = 0; y < h; y++) {
        const uint8_t * p = interlace ? stored + line * y : stored;
        if (!interlace) png_read_row(png, stored, NULL);
        uint8_t * o = out->pixels + (size_t)y * w * 4;
        reference_row(p, o, w, channels, color == PNG_COLOR_TYPE_PALETTE ? table : NULL);
    }
    png_read_end(png, NULL);
    png_destroy_read_struct(&png, &info, NULL);
    free(stored);
    free((void *)rows);
    return 1;
}
