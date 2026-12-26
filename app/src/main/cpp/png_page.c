#include "png_page.h"

#include <stdlib.h>
#include <string.h>

#include "libdeflate.h"
#include "png_spng.h"

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

enum { GRAY = 0, RGB = 2, PALETTE = 3, GRAY_ALPHA = 4, RGBA = 6 };

// libpng refuses longer sides.
#define MAX_SIDE 1000000u
// Rows between two questions whether to stop.
#define STOP_ROWS 64

#define CHUNK(a, b, c, d) ((uint32_t)(a) << 24 | (uint32_t)(b) << 16 | (uint32_t)(c) << 8 | (uint32_t)(d))

struct png_page {
    png_page_info info;
    uint8_t depth;
    uint8_t color;
    // It has a color key, its samples as stored.
    int keyed;
    uint16_t key[3];
    // The pixel of each sample value: below 8 bits, and of 8 bits where `colored`.
    uint8_t shades[256][4];
    int colored;
    // Where the first IDAT chunk is in the file.
    size_t first;
    // The zlib stream: the IDAT chunks' data in a row; NULL until loaded.
    uint8_t * packed;
    size_t packed_size;
    // Its size inflated: each row after its filter byte.
    size_t raw_size;
    // The headers libspng is given: signature, IHDR, PLTE, tRNS, IDAT, IEND.
    uint8_t head[8 + (12 + 13) + (12 + 768) + (12 + 256) + (12 + 2) + 12];
    size_t head_size;
};

static uint32_t be32(const uint8_t * p)
{
    return CHUNK(p[0], p[1], p[2], p[3]);
}

static void put32(uint8_t * p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static void put_chunk(png_page * page, uint32_t type, const uint8_t * data, uint32_t length)
{
    uint8_t * at = page->head + page->head_size;
    put32(at, length);
    put32(at + 4, type);
    if (length > 0) memcpy(at + 8, data, length);
    put32(at + 8 + length, libdeflate_crc32(0, at + 4, 4 + (size_t)length));
    page->head_size += 12 + (size_t)length;
}

static int channels(int color)
{
    return color == RGB ? 3 : color == RGBA ? 4 : color == GRAY_ALPHA ? 2 : 1;
}

static size_t row_bytes(const png_page * page, uint32_t width)
{
    return ((size_t)width * (size_t)(channels(page->color) * page->depth) + 7) / 8;
}

// Adam7: where each pass starts and how far apart its pixels are.
static const uint8_t PASS_X[7] = { 0, 4, 0, 2, 0, 1, 0 }, PASS_DX[7] = { 8, 8, 4, 4, 2, 2, 1 };
static const uint8_t PASS_Y[7] = { 0, 0, 4, 0, 2, 0, 1 }, PASS_DY[7] = { 8, 8, 8, 4, 4, 2, 2 };

static uint32_t pass_size(uint32_t side, int start, int step)
{
    return (side + (uint32_t)(step - 1 - start)) / (uint32_t)step;
}

static size_t raw_size(const png_page * page)
{
    const uint32_t w = page->info.width, h = page->info.height;
    if (!page->info.interlaced) return (row_bytes(page, w) + 1) * h;
    size_t sum = 0;
    for (int pass = 0; pass < 7; pass++) {
        const uint32_t pw = pass_size(w, PASS_X[pass], PASS_DX[pass]);
        const uint32_t ph = pass_size(h, PASS_Y[pass], PASS_DY[pass]);
        if (pw > 0) sum += (row_bytes(page, pw) + 1) * ph;
    }
    return sum;
}

// ---------------------------------------------------------------- headers

static int read_ihdr(png_page * page, const uint8_t * d)
{
    png_page_info * info = &page->info;
    info->width = be32(d);
    info->height = be32(d + 4);
    page->depth = d[8];
    page->color = d[9];
    info->interlaced = d[12];
    if (info->width == 0 || info->height == 0 || info->width > MAX_SIDE || info->height > MAX_SIDE) return 0;
    if (d[10] != 0 || d[11] != 0 || d[12] > 1) return 0;
    const int depth = page->depth;
    const int small = depth == 1 || depth == 2 || depth == 4;
    switch (page->color) {
        case GRAY:
            if (!small && depth != 8 && depth != 16) return 0;
            break;
        case PALETTE:
            if (!small && depth != 8) return 0;
            break;
        case RGB:
        case GRAY_ALPHA:
        case RGBA:
            if (depth != 8 && depth != 16) return 0;
            break;
        default:
            return 0;
    }
    info->alpha = page->color == GRAY_ALPHA || page->color == RGBA;
    return 1;
}

static int read_trns(png_page * page, const uint8_t * d, uint32_t length, uint32_t colors, uint8_t * alphas)
{
    if (page->color == PALETTE) {
        if (length == 0 || length > colors) return 0;
        memcpy(alphas, d, length);
    } else if ((page->color == GRAY && length == 2) || (page->color == RGB && length == 6)) {
        for (uint32_t i = 0; i < length / 2; i++) {
            page->key[i] = (uint16_t)(d[2 * i] << 8 | d[2 * i + 1]);
            if (page->key[i] >> page->depth != 0) return 0;
        }
        page->keyed = 1;
    } else {
        return 0;
    }
    page->info.alpha = 1;
    return 1;
}

static uint8_t mul255(uint32_t v, uint32_t a)
{
    const uint32_t p = v * a + 128;
    return (uint8_t)((p + (p >> 8)) >> 8);
}

// The palette as the platform reads it: premultiplied, indices past its end the last color.
static void put_palette(png_page * page, const uint8_t * colors, uint32_t count, const uint8_t * alphas)
{
    const uint32_t entries = 1u << page->depth;
    uint8_t plte[768], trns[256];
    for (uint32_t i = 0; i < entries; i++) {
        const uint32_t from = i < count ? i : count - 1;
        trns[i] = alphas[from];
        for (int c = 0; c < 3; c++) plte[3 * i + c] = mul255(colors[3 * from + c], alphas[from]);
        if (page->depth < 8) {
            memcpy(page->shades[i], plte + 3 * i, 3);
            page->shades[i][3] = trns[i];
        }
    }
    put_chunk(page, CHUNK('P', 'L', 'T', 'E'), plte, 3 * entries);
    if (page->info.alpha) put_chunk(page, CHUNK('t', 'R', 'N', 'S'), trns, entries);
}

// The grays below 8 bits; the key color is transparent.
static void put_grays(png_page * page)
{
    const uint32_t most = (1u << page->depth) - 1;
    for (uint32_t i = 0; i <= most; i++) {
        if (page->keyed && i == page->key[0]) continue;
        memset(page->shades[i], (int)(i * 255 / most), 3);
        page->shades[i][3] = 255;
    }
}

// Chunks that leave the decoded pixels and their colors as they are.
static int harmless(uint32_t type)
{
    switch (type) {
        case CHUNK('t', 'E', 'X', 't'):
        case CHUNK('z', 'T', 'X', 't'):
        case CHUNK('i', 'T', 'X', 't'):
        case CHUNK('t', 'I', 'M', 'E'):
        case CHUNK('p', 'H', 'Y', 's'):
        case CHUNK('b', 'K', 'G', 'D'):
        case CHUNK('h', 'I', 'S', 'T'):
        case CHUNK('s', 'P', 'L', 'T'):
        case CHUNK('o', 'F', 'F', 's'):
        case CHUNK('p', 'C', 'A', 'L'):
        case CHUNK('s', 'C', 'A', 'L'):
        case CHUNK('s', 'T', 'E', 'R'):
        case CHUNK('v', 'p', 'A', 'g'):
        case CHUNK('c', 'a', 'N', 'v'):
        case CHUNK('o', 'r', 'N', 'T'):
        case CHUNK('i', 'D', 'O', 'T'):
        case CHUNK('p', 'r', 'V', 'W'):
        case CHUNK('m', 'k', 'B', 'F'):
        case CHUNK('m', 'k', 'B', 'S'):
        case CHUNK('m', 'k', 'B', 'T'):
        case CHUNK('m', 'k', 'T', 'S'):
            return 1;
        default:
            return 0;
    }
}

static int letters(uint32_t type)
{
    for (int s = 0; s < 32; s += 8) {
        const uint32_t c = (type >> s & 0xFF) | 0x20;
        if (c < 'a' || c > 'z') return 0;
    }
    return 1;
}

static int srgb_chrm(const uint8_t * d)
{
    // White, red, green and blue, x and y.
    static const uint32_t SRGB[8] = { 31270, 32900, 64000, 33000, 30000, 60000, 15000, 6000 };
    for (int i = 0; i < 8; i++) {
        if (be32(d + 4 * i) != SRGB[i]) return 0;
    }
    return 1;
}

// Copies the IDAT chunks to `packed`, page->packed_size bytes in all; 0 when one's CRC is wrong or its
// length no longer the one counted.
static int gather(const png_page * page, const uint8_t * data, size_t length, uint8_t * packed)
{
    size_t at = page->first, left = page->packed_size;
    while (left > 0) {
        if (at > length || length - at < 12) return 0;
        const uint32_t n = be32(data + at);
        const uint8_t * d = data + at + 8;
        if (n > left || n > length - at - 12 || libdeflate_crc32(0, d - 4, (size_t)n + 4) != be32(d + n)) return 0;
        memcpy(packed, d, n);
        packed += n;
        left -= n;
        at += 12 + (size_t)n;
    }
    return 1;
}

static int read_chunks(png_page * page, const uint8_t * data, size_t length, uint64_t most_pixels)
{
    static const uint8_t SIGNATURE[8] = { 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A };
    if (length < 8 || memcmp(data, SIGNATURE, 8) != 0) return PNG_PAGE_DAMAGED;
    png_page_info * info = &page->info;
    const uint8_t * ihdr = NULL;
    const uint8_t * plte = NULL;
    uint32_t colors = 0;
    uint8_t alphas[256];
    memset(alphas, 255, sizeof(alphas));
    int trns = 0, srgb = 0, gama = 0, chrm = 0, iccp = 0, bits = 0, foreign = 0;
    // Where the first IDAT chunk is (0: none yet), the bytes in all, and whether another chunk came after.
    size_t first = 0, packed = 0;
    int past = 0;
    size_t at = 8;
    for (int ended = 0; !ended;) {
        if (length - at < 12) return PNG_PAGE_DAMAGED;
        const uint32_t size = be32(data + at);
        const uint32_t type = be32(data + at + 4);
        const uint8_t * d = data + at + 8;
        if (size > INT32_MAX || size > length - at - 12 || !letters(type)) return PNG_PAGE_DAMAGED;
        if ((ihdr == NULL) != (type == CHUNK('I', 'H', 'D', 'R'))) return PNG_PAGE_DAMAGED;
        const int idat = type == CHUNK('I', 'D', 'A', 'T');
        if (first != 0 && !idat) past = 1;
        // Those of IDAT are checked as it is loaded; text is not read.
        if (!idat && !harmless(type) && libdeflate_crc32(0, d - 4, (size_t)size + 4) != be32(d + size)) return PNG_PAGE_DAMAGED;
        const int before_palette = first == 0 && plte == NULL;
        switch (type) {
            case CHUNK('I', 'H', 'D', 'R'):
                if (size != 13 || !read_ihdr(page, d)) return PNG_PAGE_DAMAGED;
                if ((uint64_t)info->width * info->height > most_pixels) return PNG_PAGE_TOO_LARGE;
                if (page->depth == 16 && (page->color == RGB || page->color == RGBA)) return PNG_PAGE_DEEP;
                ihdr = d;
                break;
            case CHUNK('P', 'L', 'T', 'E'):
                if (!before_palette || trns || size == 0 || size % 3 != 0 || size > 768) return PNG_PAGE_DAMAGED;
                if (page->color == GRAY || page->color == GRAY_ALPHA) return PNG_PAGE_DAMAGED;
                plte = d;
                colors = size / 3;
                if (page->color == PALETTE && colors > 1u << page->depth) return PNG_PAGE_DAMAGED;
                break;
            case CHUNK('t', 'R', 'N', 'S'):
                if (first != 0 || trns++ || !read_trns(page, d, size, colors, alphas)) return PNG_PAGE_DAMAGED;
                break;
            case CHUNK('s', 'R', 'G', 'B'):
                if (!before_palette || srgb++ || size != 1 || d[0] > 3) return PNG_PAGE_DAMAGED;
                break;
            case CHUNK('g', 'A', 'M', 'A'):
                if (!before_palette || gama++ || size != 4 || be32(d) == 0 || be32(d) > INT32_MAX) return PNG_PAGE_DAMAGED;
                if (be32(d) != 45455) foreign = 1;
                break;
            case CHUNK('c', 'H', 'R', 'M'):
                if (!before_palette || chrm++ || size != 32) return PNG_PAGE_DAMAGED;
                if (!srgb_chrm(d)) foreign = 1;
                break;
            case CHUNK('i', 'C', 'C', 'P'):
                if (!before_palette || iccp++) return PNG_PAGE_DAMAGED;
                break;
            case CHUNK('s', 'B', 'I', 'T'):
                // On gray with alpha it may say that only the alpha counts.
                if (page->color == GRAY_ALPHA) {
                    info->chunk = type;
                    return PNG_PAGE_CHUNK;
                }
                if (bits++) return PNG_PAGE_DAMAGED;
                break;
            case CHUNK('I', 'D', 'A', 'T'):
                if (past || (page->color == PALETTE && plte == NULL)) return PNG_PAGE_DAMAGED;
                if (first == 0) first = at;
                packed += size;
                break;
            case CHUNK('I', 'E', 'N', 'D'):
                ended = 1;
                break;
            default:
                if (!harmless(type)) {
                    info->chunk = type;
                    return PNG_PAGE_CHUNK;
                }
        }
        at += 12 + (size_t)size;
    }
    // zlib's header and checksum alone.
    if (packed < 6) return PNG_PAGE_DAMAGED;
    // The platform may convert alpha and color together, which no table of a sample's values holds.
    if (iccp && (page->color == RGB ? page->keyed : channels(page->color) != 1 || page->depth > 8)) {
        info->chunk = CHUNK('i', 'C', 'C', 'P');
        return PNG_PAGE_CHUNK;
    }
    info->profiled = iccp;
    // Beside an sRGB chunk, sRGB's own gAMA and cHRM say nothing new; alone, gAMA is a plain power curve.
    info->tagged = foreign || (!srgb && (gama || chrm));

    page->first = first;
    page->packed_size = packed;
    page->raw_size = raw_size(page);
    const size_t line = (size_t)info->width * 4;
    info->rows = info->height;
    if (!info->interlaced && row_bytes(page, info->width) <= line && page->raw_size > line * info->height) {
        info->rows = (uint32_t)((page->raw_size + line - 1) / line);
    }

    memcpy(page->head, SIGNATURE, 8);
    page->head_size = 8;
    put_chunk(page, CHUNK('I', 'H', 'D', 'R'), ihdr, 13);
    if (page->color == PALETTE) put_palette(page, plte, colors, alphas);
    else if (page->depth < 8) put_grays(page);
    static const uint8_t EMPTY[2] = { 0x78, 0x01 };
    put_chunk(page, CHUNK('I', 'D', 'A', 'T'), EMPTY, 2);
    put_chunk(page, CHUNK('I', 'E', 'N', 'D'), NULL, 0);
    return PNG_PAGE_OK;
}

int png_page_open(const uint8_t * data, size_t length, uint64_t most_pixels, png_page ** out, png_page_info * info)
{
    *out = NULL;
    memset(info, 0, sizeof(*info));
    png_page * page = calloc(1, sizeof(*page));
    if (page == NULL) return PNG_PAGE_NO_MEMORY;
    const int result = read_chunks(page, data, length, most_pixels);
    *info = page->info;
    if (result == PNG_PAGE_OK) *out = page;
    else png_page_close(page);
    return result;
}

void png_page_close(png_page * page)
{
    if (page == NULL) return;
    free(page->packed);
    free(page);
}

int png_page_load(png_page * page, const uint8_t * data, size_t length)
{
    free(page->packed);
    page->packed = NULL;
    uint8_t * packed = malloc(page->packed_size);
    if (packed == NULL) return PNG_PAGE_NO_MEMORY;
    // zlib refuses to look back past the window its header names; libdeflate does not check.
    if (!gather(page, data, length, packed) || (packed[0] >> 4 < 7 && page->raw_size > (size_t)256 << (packed[0] >> 4))) {
        free(packed);
        return PNG_PAGE_DAMAGED;
    }
    page->packed = packed;
    return PNG_PAGE_OK;
}

int png_page_colors(png_page * page, const uint8_t * colors, size_t size)
{
    if (channels(page->color) != 1 || page->depth > 8 || size != (size_t)4 << page->depth) return 0;
    memcpy(page->shades, colors, size);
    if (page->depth < 8) return 1;
    // Grays as they are take the faster way of any gray page.
    int plain = page->color == GRAY && !page->keyed;
    for (uint32_t i = 0; plain && i < 256; i++) {
        const uint8_t gray[4] = { (uint8_t)i, (uint8_t)i, (uint8_t)i, 255 };
        plain = memcmp(page->shades[i], gray, 4) == 0;
    }
    page->colored = !plain;
    return 1;
}

// ---------------------------------------------------------------- pixels

static inline void put_pixel(uint8_t * out, uint32_t at, uint8_t r, uint8_t g, uint8_t b, uint8_t a)
{
    const uint8_t px[4] = { r, g, b, a };
    memcpy(out + 4 * (size_t)at, px, 4);
}

static void premultiply(uint8_t * px, uint32_t n)
{
    uint32_t i = 0;
#if defined(__aarch64__)
    for (; i + 16 <= n; i += 16) {
        uint8x16x4_t v = vld4q_u8(px + 4 * (size_t)i);
        if (vminvq_u8(v.val[3]) == 255) continue;
        for (int c = 0; c < 3; c++) {
            const uint16x8_t lo = vmull_u8(vget_low_u8(v.val[c]), vget_low_u8(v.val[3]));
            const uint16x8_t hi = vmull_high_u8(v.val[c], v.val[3]);
            v.val[c] = vraddhn_high_u16(vraddhn_u16(lo, vrshrq_n_u16(lo, 8)), hi, vrshrq_n_u16(hi, 8));
        }
        vst4q_u8(px + 4 * (size_t)i, v);
    }
#endif
    for (; i < n; i++) {
        const uint8_t * p = px + 4 * (size_t)i;
        put_pixel(px, i, mul255(p[0], p[3]), mul255(p[1], p[3]), mul255(p[2], p[3]), p[3]);
    }
}

static void gray_row(const uint8_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    uint32_t i = 0;
#if defined(__aarch64__)
    for (; i + 16 <= n; i += 16) {
        const uint8x16_t g = vld1q_u8(in + i);
        const uint8x16x4_t v = { { g, g, g, vdupq_n_u8(255) } };
        vst4q_u8(out + 4 * (size_t)i, v);
    }
#endif
    for (; i < n; i++) put_pixel(out, i, in[i], in[i], in[i], 255);
}

static void gray_alpha_row(const uint8_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    for (uint32_t i = 0; i < n; i++) {
        const uint8_t a = in[2 * (size_t)i + 1], v = mul255(in[2 * (size_t)i], a);
        put_pixel(out, i, v, v, v, a);
    }
}

static void rgb_row(const uint8_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    uint32_t i = 0;
#if defined(__aarch64__)
    for (; i + 16 <= n; i += 16) {
        const uint8x16x3_t c = vld3q_u8(in + 3 * (size_t)i);
        const uint8x16x4_t v = { { c.val[0], c.val[1], c.val[2], vdupq_n_u8(255) } };
        vst4q_u8(out + 4 * (size_t)i, v);
    }
#endif
    for (; i < n; i++) {
        const uint8_t * p = in + 3 * (size_t)i;
        put_pixel(out, i, p[0], p[1], p[2], 255);
    }
}

// Pixels of the key color become transparent.
static void key_out(uint8_t * out, uint32_t n, uint16_t r, uint16_t g, uint16_t b)
{
    for (uint32_t i = 0; i < n; i++) {
        uint8_t * p = out + 4 * (size_t)i;
        if (p[0] == r && p[1] == g && p[2] == b) memset(p, 0, 4);
    }
}

// 16-bit gray keeps its high byte.
static void gray16_row(const uint16_t * restrict in, uint8_t * restrict out, uint32_t n, int keyed, uint16_t key)
{
    for (uint32_t i = 0; i < n; i++) {
        const int clear = keyed && in[i] == key;
        const uint8_t v = clear ? 0 : (uint8_t)(in[i] >> 8);
        put_pixel(out, i, v, v, v, clear ? 0 : 255);
    }
}

static void gray_alpha16_row(const uint16_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    for (uint32_t i = 0; i < n; i++) {
        const uint8_t a = (uint8_t)(in[2 * (size_t)i + 1] >> 8), v = mul255(in[2 * (size_t)i] >> 8, a);
        put_pixel(out, i, v, v, v, a);
    }
}

// Below 8 bits: `table` gets, 32 bytes for each byte of a row, the 8, 4 or 2 pixels it holds.
static void fill_bytes(const png_page * page, uint8_t * table)
{
    const uint32_t depth = page->depth, most = (1u << depth) - 1;
    for (uint32_t byte = 0; byte < 256; byte++) {
        for (uint32_t i = 0; i < 8 / depth; i++) memcpy(table + 32 * byte + 4 * i, page->shades[byte >> (8 - depth * (i + 1)) & most], 4);
    }
}

static inline void put_bytes(const uint8_t * restrict table, const uint8_t * restrict in, uint8_t * restrict out, uint32_t bytes, size_t size)
{
    for (uint32_t i = 0; i < bytes; i++) memcpy(out + size * i, table + 32 * in[i], size);
}

static void packed_row(const uint8_t * restrict table, uint32_t depth, const uint8_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    const uint32_t each = 8 / depth, bytes = n / each, rest = n % each;
    // Copies of a size the compiler knows.
    if (depth == 1) put_bytes(table, in, out, bytes, 32);
    else if (depth == 2) put_bytes(table, in, out, bytes, 16);
    else put_bytes(table, in, out, bytes, 8);
    if (rest > 0) memcpy(out + 4 * (size_t)(n - rest), table + 32 * in[bytes], 4 * (size_t)rest);
}

static void colored_row(const png_page * page, const uint8_t * restrict in, uint8_t * restrict out, uint32_t n)
{
    for (uint32_t i = 0; i < n; i++) memcpy(out + 4 * (size_t)i, page->shades[in[i]], 4);
}

// How libspng gives this page's rows: palettes of 8 bits as RGBA, others and colored pages as stored, 16 bits in the
// CPU's byte order.
static int row_format(const png_page * page)
{
    return page->color == PALETTE && page->depth == 8 && !page->colored ? SPNG_FMT_RGBA8 : SPNG_FMT_PNG;
}

// True when libspng's row already is RGBA, so it needs no buffer of its own.
static int direct(const png_page * page)
{
    return row_format(page) == SPNG_FMT_RGBA8 || page->color == RGBA;
}

// A row of `n` pixels as libspng gave it, in `in` (`out` itself when direct), as the platform's pixels in `out`.
static void to_pixels(const png_page * page, const uint8_t * table, const void * in, uint8_t * out, uint32_t n)
{
    if (page->depth < 8) {
        packed_row(table, page->depth, in, out, n);
        return;
    }
    if (page->colored) {
        colored_row(page, in, out, n);
        return;
    }
    const int deep = page->depth == 16;
    const uint16_t * key = page->key;
    switch (page->color) {
        case GRAY:
            if (deep) {
                gray16_row(in, out, n, page->keyed, key[0]);
            } else {
                gray_row(in, out, n);
                if (page->keyed) key_out(out, n, key[0], key[0], key[0]);
            }
            break;
        case RGB:
            rgb_row(in, out, n);
            if (page->keyed) key_out(out, n, key[0], key[1], key[2]);
            break;
        case GRAY_ALPHA:
            if (deep) gray_alpha16_row(in, out, n);
            else gray_alpha_row(in, out, n);
            break;
        case RGBA:
            premultiply(out, n);
            break;
        default:
            break;
    }
}

static int make_rows(const png_page * page, const uint8_t * raw, uint8_t * pixels, size_t stride, png_page_stop stop, void * arg)
{
    const uint32_t w = page->info.width;
    const size_t line = (size_t)w * 4;
    const size_t stored = direct(page) ? line : row_bytes(page, w);
    const size_t aligned = (stored + 15) & ~(size_t)15;
    // A row as libspng gives it, then a pass' row as pixels.
    uint8_t * buffer = malloc(aligned + line);
    if (buffer == NULL) return PNG_PAGE_NO_MEMORY;
    uint8_t * pass = buffer + aligned;
    uint8_t table[256 * 32];
    if (page->depth < 8) fill_bytes(page, table);
    png_rows rows = { page->head, page->head_size, raw, page->raw_size };
    spng_ctx * ctx = png_rows_begin(&rows, row_format(page));
    int result = ctx == NULL ? PNG_PAGE_DAMAGED : PNG_PAGE_OK;
    int ended = 0;
    for (uint32_t n = 0; result == PNG_PAGE_OK && !ended; n++) {
        if (n % STOP_ROWS == 0 && stop != NULL && stop(arg)) {
            result = PNG_PAGE_CANCELED;
            break;
        }
        struct spng_row_info row;
        if (spng_get_row_info(ctx, &row) != 0) {
            result = PNG_PAGE_DAMAGED;
            break;
        }
        uint8_t * to = pixels + (size_t)row.row_num * stride;
        uint8_t * out = page->info.interlaced ? pass : to;
        uint8_t * in = direct(page) ? out : buffer;
        const int r = spng_decode_scanline(ctx, in, stored);
        if (r != 0 && r != SPNG_EOI) {
            result = PNG_PAGE_DAMAGED;
            break;
        }
        ended = r == SPNG_EOI;
        if (!page->info.interlaced) {
            to_pixels(page, table, in, out, w);
            continue;
        }
        const uint32_t dx = PASS_DX[row.pass], count = pass_size(w, PASS_X[row.pass], PASS_DX[row.pass]);
        to_pixels(page, table, in, out, count);
        for (uint32_t x = 0; x < count; x++) memcpy(to + 4 * (PASS_X[row.pass] + (size_t)dx * x), out + 4 * (size_t)x, 4);
    }
    spng_ctx_free(ctx);
    free(buffer);
    return result;
}

int png_page_decode(png_page * page, uint8_t * pixels, size_t stride, size_t size, png_page_stop stop, void * arg)
{
    const size_t line = (size_t)page->info.width * 4;
    if (page->packed == NULL || stride < line || size / stride < page->info.rows) return PNG_PAGE_BITMAP;
    if (stop != NULL && stop(arg)) return PNG_PAGE_CANCELED;
    // Inflated to the end of the bitmap: a row takes no more bytes stored than as pixels, but for its
    // filter byte, so pixels made from the start never reach a row not read yet.
    const int within = !page->info.interlaced && stride == line && row_bytes(page, page->info.width) <= line && page->raw_size <= size;
    uint8_t * apart = within ? NULL : malloc(page->raw_size);
    uint8_t * raw = within ? pixels + (size - page->raw_size) : apart;
    struct libdeflate_decompressor * inflater = libdeflate_alloc_decompressor();
    int result = PNG_PAGE_NO_MEMORY;
    if (raw != NULL && inflater != NULL) {
        const enum libdeflate_result r = libdeflate_zlib_decompress(inflater, page->packed, page->packed_size, raw, page->raw_size, NULL);
        result = r == LIBDEFLATE_SUCCESS ? PNG_PAGE_OK : PNG_PAGE_DAMAGED;
    }
    libdeflate_free_decompressor(inflater);
    free(page->packed);
    page->packed = NULL;
    if (result == PNG_PAGE_OK) result = make_rows(page, raw, pixels, stride, stop, arg);
    free(apart);
    return result;
}
