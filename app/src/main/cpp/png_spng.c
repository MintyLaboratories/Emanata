// libspng, compiled here with png_zlib/zlib.h for zlib's header, so that its inflate is the
// function below: a copy from rows libdeflate has inflated.

#include "png_spng.h"

#include <stdlib.h>

// Undoes `filter` on a row of `n` one-byte pixels, called by the patched libspng (PatchLibspng.cmake).
static int defilter_bytes(const unsigned char * restrict above, unsigned char * restrict row, size_t n, unsigned filter)
{
    // The pixels left, above and above left; 0 past the edge.
    int a = 0, b, c = 0;
    switch (filter) {
        case SPNG_FILTER_NONE:
            return 0;
        case SPNG_FILTER_SUB:
            for (size_t i = 0; i < n; i++) row[i] = (unsigned char)(a = (a + row[i]) & 0xFF);
            return 0;
        case SPNG_FILTER_UP:
            for (size_t i = 0; i < n; i++) row[i] = (unsigned char)(row[i] + above[i]);
            return 0;
        case SPNG_FILTER_AVERAGE:
            for (size_t i = 0; i < n; i++) row[i] = (unsigned char)(a = (((a + above[i]) >> 1) + row[i]) & 0xFF);
            return 0;
        case SPNG_FILTER_PAETH:
            for (size_t i = 0; i < n; i++) {
                b = above[i];
                // How far a + b - c is from a, b and c; the nearest wins, ties in that order.
                const int of_a = abs(b - c), of_b = abs(a - c), of_c = abs(a + b - 2 * c);
                int nearest = a, least = of_a;
                if (of_b < least) {
                    least = of_b;
                    nearest = b;
                }
                if (of_c < least) nearest = c;
                c = b;
                row[i] = (unsigned char)(a = (nearest + row[i]) & 0xFF);
            }
            return 0;
        default:
            return SPNG_EFILTER;
    }
}

#include "spng.c"

static int inflate(z_stream * stream, int flush)
{
    (void)flush;
    png_rows * rows = ((spng_ctx *)stream->opaque)->stream_user_ptr;
    if (rows->raw_left == 0) return Z_STREAM_END;
    const size_t n = stream->avail_out < rows->raw_left ? stream->avail_out : rows->raw_left;
    memcpy(stream->next_out, rows->raw, n);
    rows->raw += n;
    rows->raw_left -= n;
    stream->next_out += n;
    stream->avail_out -= (uInt)n;
    return Z_OK;
}

static int read_head(spng_ctx * ctx, void * user, void * out, size_t n)
{
    (void)ctx;
    png_rows * rows = user;
    if (n > rows->head_left) return SPNG_IO_EOF;
    memcpy(out, rows->head, n);
    rows->head += n;
    rows->head_left -= n;
    return 0;
}

spng_ctx * png_rows_begin(png_rows * rows, int format)
{
    spng_ctx * ctx = spng_ctx_new(0);
    if (ctx == NULL) return NULL;
    if (spng_set_png_stream(ctx, read_head, rows) != 0 ||
        spng_decode_image(ctx, NULL, 0, format, SPNG_DECODE_PROGRESSIVE | SPNG_DECODE_TRNS) != 0) {
        spng_ctx_free(ctx);
        return NULL;
    }
    return ctx;
}
