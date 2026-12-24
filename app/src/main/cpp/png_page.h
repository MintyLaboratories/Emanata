// A PNG page decoded into RGBA pixels as Android's own decoder leaves them: premultiplied, in the
// image's own colors, 16-bit gray cut to 8 bits. libdeflate inflates the image whole, libspng makes
// rows of it (png_spng.h). Anything not known to come out the same is refused, for the platform to
// decode: damaged or cut files, chunks of unknown effect, 16-bit color. What a color profile does to
// the pixels only the platform can tell (`profiled`).
#pragma once

#include <stddef.h>
#include <stdint.h>

enum {
    PNG_PAGE_OK = 0,
    PNG_PAGE_CANCELED = 1,
    PNG_PAGE_NO_MEMORY = 2,
    // Not a whole, sound PNG.
    PNG_PAGE_DAMAGED = 3,
    // It holds the chunk `chunk` of its info, which may change how it is shown.
    PNG_PAGE_CHUNK = 4,
    PNG_PAGE_TOO_LARGE = 5,
    // The bitmap is not one its info asks for.
    PNG_PAGE_BITMAP = 6,
    // 16-bit RGB or RGBA, which the platform rounds through color math and half floats.
    PNG_PAGE_DEEP = 7,
};

typedef struct {
    uint32_t width;
    uint32_t height;
    // Rows the bitmap must be made with: some more than `height` where the inflated image, held at
    // the end of the bitmap while its pixels are made from the start, is larger than the pixels.
    uint32_t rows;
    // It has an alpha channel or tRNS.
    int alpha;
    // It has gAMA or cHRM chunks that make it other than sRGB: the platform's color space goes with the pixels.
    int tagged;
    // It has a color profile (iCCP), and is of one channel of up to 8 bits, or 8-bit RGB without a color
    // key; others with one are refused. Decoded as if it had none, unless png_page_colors tells its pixels.
    int profiled;
    int interlaced;
    // What was refused (PNG_PAGE_CHUNK): the chunk's type, big-endian.
    uint32_t chunk;
} png_page_info;

typedef struct png_page png_page;

// Asked between steps; nonzero stops the decode.
typedef int (*png_page_stop)(void * arg);

// Reads the headers of a PNG of `length` bytes, not its pixels: of a page left to the platform this is
// all that is lost. PNG_PAGE_OK gives a page to close with png_page_close; `info` is filled as far as read.
int png_page_open(const uint8_t * data, size_t length, uint64_t most_pixels, png_page ** out, png_page_info * info);

// Makes `colors` the pixels of the sample values 0, 1, ... of a page of one channel of up to 8 bits: RGBA as
// they go into the bitmap, `size` bytes, 4 for each value there can be. 0 when the page or the size is another.
int png_page_colors(png_page * page, const uint8_t * colors, size_t size);

// Copies the compressed pixels from the `data` the page was opened from, which need not outlive the call.
int png_page_load(png_page * page, const uint8_t * data, size_t length);

// Decodes `page`, loaded before, once, into the first `height` rows of `pixels`, `size` bytes of rows `stride` apart.
// After anything but PNG_PAGE_OK the pixels hold garbage.
int png_page_decode(png_page * page, uint8_t * pixels, size_t stride, size_t size, png_page_stop stop, void * arg);

void png_page_close(png_page * page);
