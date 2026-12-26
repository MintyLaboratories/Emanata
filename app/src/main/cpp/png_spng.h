// libspng reading rows from data already inflated (png_spng.c).
#pragma once

#include <stddef.h>
#include <stdint.h>

#include "spng.h"

typedef struct {
    // A PNG file made for libspng: its headers and an IDAT chunk that says nothing.
    const uint8_t * head;
    size_t head_left;
    // The image's filtered rows, inflated.
    const uint8_t * raw;
    size_t raw_left;
} png_rows;

// A libspng context about to decode its first row in `format` from `rows`, which must outlive it;
// NULL when memory ran out or the headers or the first filter are not valid. Then
// spng_decode_scanline gives each row, and spng_ctx_free frees it.
spng_ctx * png_rows_begin(png_rows * rows, int format);
