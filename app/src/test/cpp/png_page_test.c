// Host tests of png_page.c against libpng and zlib (png_reference.h): every color type, depth,
// interlacing and size; color keys, palettes, colors given, chunk order and what is refused; files cut and
// damaged at every byte, which must be refused or decode as libpng decodes them; stopping.
// With folders named, every PNG in them too (PngSuite, say). Built with the address and undefined
// behavior sanitizers; every buffer has exactly the size asked for.

#include <dirent.h>
#include <stdio.h>
#include <zlib.h>

#include "png_page.h"
#include "png_reference.h"

static int failures;

#define CHECK(c, ...)                                                        \
    do {                                                                     \
        if (!(c)) {                                                          \
            if (failures++ < 40) {                                           \
                fprintf(stderr, "%s:%d: failed: %s: ", __FILE__, __LINE__, #c); \
                fprintf(stderr, __VA_ARGS__);                                \
                fprintf(stderr, "\n");                                       \
            }                                                                \
        }                                                                    \
    } while (0)

static uint32_t seed = 1;

static uint32_t next(void)
{
    seed ^= seed << 13;
    seed ^= seed >> 17;
    seed ^= seed << 5;
    return seed;
}

// ---------------------------------------------------------------- PNG files

typedef struct {
    uint8_t * data;
    size_t size;
    size_t room;
} file;

static void append(file * f, const void * data, size_t n)
{
    if (f->size + n > f->room) {
        f->room = (f->size + n) * 2;
        f->data = realloc(f->data, f->room);
    }
    if (n > 0) memcpy(f->data + f->size, data, n);
    f->size += n;
}

static void put32(uint8_t * p, uint32_t v)
{
    for (int i = 0; i < 4; i++) p[i] = (uint8_t)(v >> (24 - 8 * i));
}

static void chunk(file * f, const char * type, const void * data, size_t n)
{
    uint8_t word[4];
    put32(word, (uint32_t)n);
    append(f, word, 4);
    const size_t at = f->size;
    append(f, type, 4);
    append(f, data, n);
    put32(word, (uint32_t)crc32(0, f->data + at, (uInt)(n + 4)));
    append(f, word, 4);
}

typedef struct {
    uint32_t width;
    uint32_t height;
    int depth;
    int color;
    int interlaced;
    // Palette entries, and those with alpha; a color key when the color is gray or RGB.
    int colors;
    int alphas;
    // Bytes per IDAT chunk; 0: one chunk.
    size_t split;
    // Chunks before the palette, before the pixels, after them.
    const file * early;
    const file * late;
    const file * after;
} spec;

static const int DX[7] = { 8, 8, 4, 4, 2, 2, 1 }, DY[7] = { 8, 8, 8, 4, 4, 2, 2 };
static const int X0[7] = { 0, 4, 0, 2, 0, 1, 0 }, Y0[7] = { 0, 0, 4, 0, 2, 0, 1 };

// Filtered rows are written as they come out, so any bytes make an image: small steps now and
// then a jump, each row under a filter of its own.
static void rows(file * raw, uint32_t w, uint32_t h, int bits)
{
    const size_t n = ((size_t)w * bits + 7) / 8;
    for (uint32_t y = 0; y < h; y++) {
        const uint8_t filter = (uint8_t)(next() % 5);
        append(raw, &filter, 1);
        for (size_t x = 0; x < n; x++) {
            const uint32_t r = next();
            const uint8_t v = (uint8_t)(r % 4 != 0 ? 0 : r % 32 == 0 ? r >> 8 : (r >> 8) % 7 - 3);
            append(raw, &v, 1);
        }
    }
}

static file make(const spec * s)
{
    static const int CHANNELS[7] = { 1, 0, 3, 1, 2, 0, 4 };
    const int bits = CHANNELS[s->color] * s->depth;
    file f = { 0 }, raw = { 0 };
    append(&f, "\x89PNG\r\n\x1a\n", 8);
    uint8_t ihdr[13] = { 0 };
    put32(ihdr, s->width);
    put32(ihdr + 4, s->height);
    ihdr[8] = (uint8_t)s->depth;
    ihdr[9] = (uint8_t)s->color;
    ihdr[12] = (uint8_t)s->interlaced;
    chunk(&f, "IHDR", ihdr, 13);
    if (s->early) append(&f, s->early->data, s->early->size);
    uint8_t some[768];
    for (int i = 0; i < 768; i++) some[i] = (uint8_t)next();
    if (s->color == 3) {
        chunk(&f, "PLTE", some, 3 * (size_t)s->colors);
        if (s->alphas) chunk(&f, "tRNS", some + 100, (size_t)s->alphas);
    } else if (s->alphas) {
        // A key the pixels have here and there: 0, or one near it.
        uint8_t key[6] = { 0 };
        for (int i = 0; i < 3; i++) key[2 * i + 1] = (uint8_t)(next() % (s->depth == 1 ? 2 : 3));
        chunk(&f, "tRNS", key, s->color == 0 ? 2 : 6);
    }
    if (s->late) append(&f, s->late->data, s->late->size);
    if (!s->interlaced) {
        rows(&raw, s->width, s->height, bits);
    } else {
        for (int p = 0; p < 7; p++) {
            const uint32_t w = (s->width + DX[p] - 1 - X0[p]) / DX[p], h = (s->height + DY[p] - 1 - Y0[p]) / DY[p];
            if (w > 0) rows(&raw, w, h, bits);
        }
    }
    uLongf n = compressBound(raw.size);
    uint8_t * packed = malloc(n);
    compress2(packed, &n, raw.data, raw.size, 6);
    const size_t split = s->split ? s->split : n;
    for (size_t at = 0; at < n; at += split) chunk(&f, "IDAT", packed + at, n - at < split ? n - at : split);
    if (s->after) append(&f, s->after->data, s->after->size);
    chunk(&f, "IEND", NULL, 0);
    free(packed);
    free(raw.data);
    return f;
}

// ---------------------------------------------------------------- checks

typedef struct {
    int result;
    png_page_info info;
    uint8_t * pixels;
} page;

static int stops_after;
// The colors each page decoded is given, `colors_size` bytes, when not NULL.
static const uint8_t * colors;
static size_t colors_size;

static int stop(void * arg)
{
    ++*(int *)arg;
    return stops_after > 0 && *(int *)arg >= stops_after;
}

// Decodes a copy of `data` of its exact size, `pad` bytes past each row when not 0; the pixels are to be freed.
static page decode(const uint8_t * data, size_t size, size_t pad)
{
    page out = { 0 };
    png_page * p = NULL;
    uint8_t * copy = malloc(size > 0 ? size : 1);
    memcpy(copy, data, size);
    out.result = png_page_open(copy, size, 60000000, &p, &out.info);
    if (out.result == PNG_PAGE_OK) {
        out.result = png_page_load(p, copy, size);
        if (out.result != PNG_PAGE_OK) {
            uint8_t px[4];
            CHECK(png_page_decode(p, px, 4, 4, NULL, NULL) == PNG_PAGE_BITMAP, "decoded though not loaded");
            png_page_close(p);
        }
    } else {
        CHECK(p == NULL, "a page refused");
    }
    free(copy);
    if (out.result != PNG_PAGE_OK) return out;
    const size_t line = (size_t)out.info.width * 4, stride = line + pad, room = stride * out.info.rows;
    uint8_t * pixels = malloc(room);
    int asked = 0;
    if (colors != NULL) CHECK(png_page_colors(p, colors, colors_size), "colors refused");
    out.result = png_page_decode(p, pixels, stride, room, stop, &asked);
    if (out.result == PNG_PAGE_OK) {
        out.pixels = malloc(line * out.info.height);
        for (uint32_t y = 0; y < out.info.height; y++) memcpy(out.pixels + y * line, pixels + y * stride, line);
    }
    CHECK(png_page_decode(p, pixels, stride, room, NULL, NULL) == PNG_PAGE_BITMAP || out.result == PNG_PAGE_CANCELED, "decoded twice");
    free(pixels);
    png_page_close(p);
    return out;
}

// 1 when decoded, the same as the reference.
static int same(const char * name, const uint8_t * data, size_t size, size_t pad)
{
    page got = decode(data, size, pad);
    if (got.result == PNG_PAGE_OK) {
        reference_image want;
        const int whole = reference_decode(data, size, &want);
        CHECK(whole, "%s: libpng refuses it", name);
        if (whole) {
            CHECK(want.width == got.info.width && want.height == got.info.height, "%s: size", name);
            const size_t n = (size_t)want.width * want.height * 4;
            size_t at = 0;
            while (at < n && want.pixels[at] == got.pixels[at]) at++;
            CHECK(at == n, "%s: pixel %zu channel %zu is %d, not %d", name, at / 4, at % 4, got.pixels[at < n ? at : 0], want.pixels[at < n ? at : 0]);
            free(want.pixels);
        }
        free(got.pixels);
    }
    return got.result == PNG_PAGE_OK;
}

static const int KINDS[15][2] = {
    { 0, 1 }, { 0, 2 }, { 0, 4 }, { 0, 8 }, { 0, 16 }, { 2, 8 }, { 2, 16 }, { 3, 1 },
    { 3, 2 }, { 3, 4 }, { 3, 8 }, { 4, 8 }, { 4, 16 }, { 6, 8 }, { 6, 16 },
};

static void every_kind(void)
{
    static const uint32_t SIDES[][2] = {
        { 1, 1 }, { 1, 9 }, { 2, 3 }, { 3, 2 }, { 4, 40 }, { 5, 5 }, { 7, 8 }, { 9, 1 }, { 13, 11 }, { 16, 16 }, { 17, 33 }, { 31, 70 }, { 97, 130 }, { 300, 129 },
    };
    for (int k = 0; k < 15; k++) {
        for (size_t s = 0; s < sizeof(SIDES) / sizeof(SIDES[0]); s++) {
            for (int variant = 0; variant < 8; variant++) {
                const int color = KINDS[k][0], depth = KINDS[k][1];
                spec sp = { SIDES[s][0], SIDES[s][1], depth, color, variant & 1, 1 << (depth < 8 ? depth : 8), 0, variant & 4 ? 7 : 0, NULL, NULL, NULL };
                if (variant & 4 && color == 3) sp.colors = 1 + (int)(next() % (uint32_t)sp.colors);
                if (variant & 2) {
                    if (color == 4 || color == 6) continue;
                    sp.alphas = color == 3 ? 1 + (int)(next() % (uint32_t)sp.colors) : 1;
                }
                file f = make(&sp);
                char name[99];
                snprintf(name, sizeof(name), "color %d depth %d %ux%u variant %d", color, depth, sp.width, sp.height, variant);
                if (color & 2 && depth == 16) CHECK(decode(f.data, f.size, 0).result == PNG_PAGE_DEEP, "%s: taken", name);
                else CHECK(same(name, f.data, f.size, variant & 4 ? 12 : 0), "%s: refused", name);
                free(f.data);
            }
        }
    }
}

// Pages of one channel with a color for each sample value, against those colors at the values libpng reads.
static void colored(void)
{
    static const uint32_t SIDES[][2] = { { 1, 1 }, { 7, 8 }, { 17, 33 }, { 300, 129 } };
    uint8_t own[1024], values[1024], grays[1024];
    for (int i = 0; i < 1024; i++) {
        own[i] = (uint8_t)next();
        values[i] = (uint8_t)(i / 4);
        grays[i] = i % 4 == 3 ? 255 : (uint8_t)(i / 4);
    }
    for (int k = 0; k < 15; k++) {
        const int color = KINDS[k][0], depth = KINDS[k][1];
        if ((color != 0 && color != 3) || depth == 16) continue;
        for (int variant = 0; variant < 16; variant++) {
            const uint32_t * side = SIDES[variant >> 2];
            spec sp = { side[0], side[1], depth, color, variant & 1, 1 << depth, variant >> 1 & 1, 0, NULL, NULL, NULL };
            file f = make(&sp);
            reference_image want;
            CHECK(reference_decode(f.data, f.size, &want), "libpng refuses it");
            colors_size = (size_t)4 << depth;
            colors = values;
            page v = decode(f.data, f.size, 12);
            colors = own;
            page o = decode(f.data, f.size, 0);
            colors = NULL;
            CHECK(v.result == PNG_PAGE_OK && o.result == PNG_PAGE_OK, "color %d depth %d variant %d: %d %d", color, depth, variant, v.result, o.result);
            int seen[256];
            memset(seen, -1, sizeof(seen));
            int bad = 0;
            for (size_t at = 0; at < (size_t)side[0] * side[1] && v.pixels && o.pixels; at++) {
                const int value = v.pixels[4 * at];
                // Gray says its own value unless it is the key's; a palette's always is the same color.
                if (color == 0 && want.pixels[4 * at + 3] != 0) bad += value * 255 / ((1 << depth) - 1) != want.pixels[4 * at];
                if (seen[value] < 0) seen[value] = (int)at;
                bad += memcmp(want.pixels + 4 * at, want.pixels + 4 * (size_t)seen[value], 4) != 0;
                bad += memcmp(o.pixels + 4 * at, own + 4 * value, 4) != 0;
            }
            CHECK(bad == 0, "color %d depth %d variant %d: %d wrong", color, depth, variant, bad);
            free(v.pixels);
            free(o.pixels);
            if (color == 0 && depth == 8 && !sp.alphas) {
                colors = grays;
                CHECK(same("grays as they are", f.data, f.size, 0), "refused");
                colors = NULL;
            }
            free(want.pixels);
            free(f.data);
        }
    }
    // Of another size, or for pages of more channels or bits.
    static const int OTHERS[4][3] = { { 0, 8, 1020 }, { 3, 4, 1024 }, { 2, 8, 1024 }, { 0, 16, 1024 } };
    for (int i = 0; i < 4; i++) {
        spec sp = { 4, 4, OTHERS[i][1], OTHERS[i][0], 0, 4, 0, 0, NULL, NULL, NULL };
        file f = make(&sp);
        png_page * p;
        png_page_info info;
        CHECK(png_page_open(f.data, f.size, 60000000, &p, &info) == PNG_PAGE_OK && !png_page_colors(p, own, (size_t)OTHERS[i][2]), "colors taken %d", i);
        png_page_close(p);
        free(f.data);
    }
}

// Which pages may have a color profile.
static void profiles(void)
{
    file icc = { 0 };
    chunk(&icc, "iCCP", "abcd", 4);
    for (int k = 0; k < 15; k++) {
        for (int keyed = 0; keyed < 2; keyed++) {
            const int color = KINDS[k][0], depth = KINDS[k][1];
            if (color >= 4 && keyed) continue;
            spec sp = { 9, 7, depth, color, 0, 2, keyed, 0, &icc, NULL, NULL };
            file f = make(&sp);
            page p = decode(f.data, f.size, 0);
            const int taken = depth <= 8 && (color == 0 || color == 3 || (color == 2 && !keyed));
            if (taken) CHECK(p.result == PNG_PAGE_OK && p.info.profiled && same("profiled", f.data, f.size, 0), "color %d depth %d", color, depth);
            else CHECK(p.result == PNG_PAGE_DEEP || (p.result == PNG_PAGE_CHUNK && p.info.chunk == 0x69434350), "color %d depth %d: %d", color, depth, p.result);
            free(p.pixels);
            free(f.data);
        }
    }
    free(icc.data);
}

static void cut_and_damaged(void)
{
    int kept = 0, tried = 0;
    for (int k = 0; k < 15; k++) {
        spec sp = { 9, 7, KINDS[k][1], KINDS[k][0], k & 1, 1 << (KINDS[k][1] < 8 ? KINDS[k][1] : 5), 0, 40, NULL, NULL, NULL };
        if (sp.color == 3 || sp.color == 0) sp.alphas = 1;
        file f = make(&sp);
        for (size_t n = 0; n < f.size; n++) CHECK(!same("cut", f.data, n, 0), "color %d depth %d cut to %zu of %zu decoded", sp.color, sp.depth, n, f.size);
        for (size_t at = 0; at < f.size; at++) {
            for (int bit = 0; bit < 8; bit++) {
                f.data[at] ^= (uint8_t)(1 << bit);
                kept += same("damaged", f.data, f.size, 0);
                tried++;
                f.data[at] ^= (uint8_t)(1 << bit);
            }
        }
        // Damaged under sound chunk checksums, as a faulty encoder would write it.
        for (int round = 0; round < 3000; round++) {
            file g = { 0 };
            append(&g, f.data, f.size);
            for (int i = 0; i < 1 + round % 3; i++) g.data[8 + next() % (g.size - 8)] = (uint8_t)next();
            for (size_t at = 8; at + 12 <= g.size;) {
                const size_t n = (size_t)g.data[at] << 24 | (size_t)g.data[at + 1] << 16 | (size_t)g.data[at + 2] << 8 | g.data[at + 3];
                if (n > g.size - at - 12) break;
                put32(g.data + at + 8 + n, (uint32_t)crc32(0, g.data + at + 4, (uInt)(n + 4)));
                at += n + 12;
            }
            kept += same("damaged, sound checksums", g.data, g.size, 0);
            tried++;
            free(g.data);
        }
        free(f.data);
    }
    printf("damaged: %d of %d decoded, as libpng does\n", kept, tried);
}

static page with(const char * early, const void * data, size_t n, const char * late, const void * more, size_t m)
{
    file e = { 0 }, l = { 0 };
    if (early) chunk(&e, early, data, n);
    if (late) chunk(&l, late, more, m);
    spec sp = { 8, 8, 8, 2, 0, 0, 0, 0, &e, &l, NULL };
    file f = make(&sp);
    page p = decode(f.data, f.size, 0);
    free(p.pixels);
    p.pixels = NULL;
    free(f.data);
    free(e.data);
    free(l.data);
    return p;
}

static void chunks(void)
{
    static const uint8_t GAMMA[4] = { 0, 0, 0xB1, 0x8F }, OTHER_GAMMA[4] = { 0, 1, 0x86, 0xA0 };
    static const uint32_t CHRM[8] = { 31270, 32900, 64000, 33000, 30000, 60000, 15000, 6000 };
    uint8_t chrm[32];
    for (int i = 0; i < 8; i++) put32(chrm + 4 * i, CHRM[i]);
    page p = with(NULL, NULL, 0, NULL, NULL, 0);
    CHECK(p.result == PNG_PAGE_OK && !p.info.tagged && !p.info.alpha && !p.info.profiled, "plain");
    p = with("sRGB", "", 1, "gAMA", GAMMA, 4);
    CHECK(p.result == PNG_PAGE_OK && !p.info.tagged, "sRGB with its gamma");
    p = with("sRGB", "", 1, "cHRM", chrm, 32);
    CHECK(p.result == PNG_PAGE_OK && !p.info.tagged, "sRGB with its primaries");
    p = with("gAMA", GAMMA, 4, NULL, NULL, 0);
    CHECK(p.result == PNG_PAGE_OK && p.info.tagged, "a gamma alone");
    p = with("cHRM", chrm, 32, NULL, NULL, 0);
    CHECK(p.result == PNG_PAGE_OK && p.info.tagged, "primaries alone");
    p = with("sRGB", "", 1, "gAMA", OTHER_GAMMA, 4);
    CHECK(p.result == PNG_PAGE_OK && p.info.tagged, "sRGB with another gamma");
    chrm[3]++;
    p = with("sRGB", "", 1, "cHRM", chrm, 32);
    CHECK(p.result == PNG_PAGE_OK && p.info.tagged, "sRGB with other primaries");
    static const char * REFUSED[] = { "cICP", "mDCV", "cLLI", "eXIf", "acTL", "fcTL", "npTc", "gmAP", "zzZz", "CgBI" };
    for (size_t i = 0; i < sizeof(REFUSED) / sizeof(REFUSED[0]); i++) {
        p = with(REFUSED[i], "abcd", 4, NULL, NULL, 0);
        const char * t = REFUSED[i];
        CHECK(p.result == PNG_PAGE_CHUNK && p.info.chunk == ((uint32_t)t[0] << 24 | (uint32_t)t[1] << 16 | (uint32_t)t[2] << 8 | (uint32_t)t[3]), "%s", t);
    }
    static const char * TAKEN[] = { "tEXt", "zTXt", "iTXt", "pHYs", "tIME", "bKGD", "sBIT" };
    for (size_t i = 0; i < sizeof(TAKEN) / sizeof(TAKEN[0]); i++) CHECK(with(TAKEN[i], "\1\1\1", 3, NULL, NULL, 0).result == PNG_PAGE_OK, "%s", TAKEN[i]);
    CHECK(with("sRGB", "", 1, "sRGB", "", 1).result == PNG_PAGE_DAMAGED, "two sRGB chunks");
    CHECK(with("iCCP", "a", 1, "iCCP", "a", 1).result == PNG_PAGE_DAMAGED, "two profiles");
    CHECK(with("gAMA", "\0\0\0\0", 4, NULL, NULL, 0).result == PNG_PAGE_DAMAGED, "gamma 0");
    CHECK(with("tRNS", "\1\0\0\0\0\0", 6, NULL, NULL, 0).result == PNG_PAGE_DAMAGED, "a key past the depth");

    // Those that must come before the pixels, after them.
    static const uint8_t ZEROS[32] = { 0 };
    static const struct {
        const char * type;
        const void * data;
        size_t size;
    } LATE[] = { { "tRNS", ZEROS, 6 }, { "PLTE", ZEROS, 6 }, { "sRGB", ZEROS, 1 }, { "iCCP", ZEROS, 4 }, { "gAMA", GAMMA, 4 }, { "cHRM", ZEROS, 32 } };
    for (size_t i = 0; i < sizeof(LATE) / sizeof(LATE[0]); i++) {
        file late = { 0 };
        chunk(&late, LATE[i].type, LATE[i].data, LATE[i].size);
        spec sp = { 8, 8, 8, 2, 0, 0, 0, 0, NULL, NULL, &late };
        file f = make(&sp);
        CHECK(decode(f.data, f.size, 0).result == PNG_PAGE_DAMAGED, "%s after the pixels", LATE[i].type);
        free(f.data);
        free(late.data);
    }

    // Another chunk between two of IDAT.
    spec sp = { 64, 64, 8, 0, 0, 0, 0, 100, NULL, NULL, NULL };
    file f = make(&sp), g = { 0 };
    const size_t second = 8 + 25 + 112;
    append(&g, f.data, second);
    chunk(&g, "tEXt", "a", 1);
    append(&g, f.data + second, f.size - second);
    CHECK(decode(g.data, g.size, 0).result == PNG_PAGE_DAMAGED, "split pixels");
    // A window named smaller than the image, its header's check bits mended.
    f.data[8 + 25 + 8] = 0x18;
    f.data[8 + 25 + 9] = 0x19;
    put32(f.data + 8 + 25 + 108, (uint32_t)crc32(0, f.data + 8 + 25 + 4, 104));
    CHECK(decode(f.data, f.size, 0).result == PNG_PAGE_DAMAGED, "a small window");
    free(f.data);
    free(g.data);
}

static void limits(void)
{
    spec sp = { 100, 80, 8, 6, 0, 0, 0, 0, NULL, NULL, NULL };
    file f = make(&sp);
    png_page * p;
    png_page_info info;
    CHECK(png_page_open(f.data, f.size, 7999, &p, &info) == PNG_PAGE_TOO_LARGE && p == NULL && info.width == 100, "too large");
    CHECK(png_page_open(f.data, f.size, 8000, &p, &info) == PNG_PAGE_OK, "just within");
    // 80 filter bytes take one row more of 400 bytes.
    CHECK(info.rows == 81 && info.alpha, "%u rows", info.rows);
    uint8_t * pixels = malloc(400 * 81);
    CHECK(png_page_decode(p, pixels, 400, 400 * 81, NULL, NULL) == PNG_PAGE_BITMAP, "decoded before it is loaded");
    // Data other than it was opened from: cut, or its first IDAT chunk (after the header) longer.
    for (size_t n = 0; n < f.size - 12; n += 7) {
        uint8_t * cut = malloc(n > 0 ? n : 1);
        memcpy(cut, f.data, n);
        CHECK(png_page_load(p, cut, n) == PNG_PAGE_DAMAGED, "loaded from %zu bytes", n);
        free(cut);
    }
    f.data[33]++;
    CHECK(png_page_load(p, f.data, f.size) == PNG_PAGE_DAMAGED, "loaded a longer chunk");
    f.data[33]--;
    CHECK(png_page_load(p, f.data, f.size) == PNG_PAGE_OK && png_page_load(p, f.data, f.size) == PNG_PAGE_OK, "loaded twice");
    CHECK(png_page_decode(p, pixels, 400, 400 * 80, NULL, NULL) == PNG_PAGE_BITMAP, "a bitmap too small");
    CHECK(png_page_decode(p, pixels, 399, 400 * 81, NULL, NULL) == PNG_PAGE_BITMAP, "a bitmap too narrow");
    CHECK(png_page_decode(p, pixels, 400, 400 * 81, NULL, NULL) == PNG_PAGE_OK, "no stop asked");
    free(pixels);
    png_page_close(p);
    // Asked before inflating, then as rows are made: at the first and the 65th.
    for (stops_after = 1; stops_after <= 4; stops_after++) {
        page got = decode(f.data, f.size, 0);
        CHECK(got.result == (stops_after <= 3 ? PNG_PAGE_CANCELED : PNG_PAGE_OK), "stop %d: %d", stops_after, got.result);
        free(got.pixels);
    }
    stops_after = 0;
    free(f.data);
}

static uint8_t * read_file(const char * path, size_t * size)
{
    FILE * f = fopen(path, "rb");
    if (f == NULL) return NULL;
    fseek(f, 0, SEEK_END);
    *size = (size_t)ftell(f);
    rewind(f);
    uint8_t * data = malloc(*size + 1);
    if (fread(data, 1, *size, f) != *size) *size = 0;
    fclose(f);
    return data;
}

static void folder(const char * dir)
{
    int decoded = 0, refused = 0, tagged = 0;
    DIR * d = opendir(dir);
    CHECK(d != NULL, "no folder %s", dir);
    if (d == NULL) return;
    for (struct dirent * e; (e = readdir(d)) != NULL;) {
        const size_t n = strlen(e->d_name);
        if (n < 4 || strcmp(e->d_name + n - 4, ".png") != 0) continue;
        char path[4096];
        snprintf(path, sizeof(path), "%s/%s", dir, e->d_name);
        size_t size = 0;
        uint8_t * data = read_file(path, &size);
        page p = decode(data, size, 0);
        free(p.pixels);
        if (same(e->d_name, data, size, 0)) {
            decoded++;
            tagged += p.info.tagged;
        } else {
            refused++;
            const uint32_t c = p.info.chunk;
            printf("  refused %s: %d %c%c%c%c\n", e->d_name, p.result, c ? (int)(c >> 24) : '-', c ? (int)(c >> 16 & 255) : '-', c ? (int)(c >> 8 & 255) : '-', c ? (int)(c & 255) : '-');
        }
        free(data);
    }
    closedir(d);
    printf("%s: %d decoded as libpng does (%d with a color space of their own), %d refused\n", dir, decoded, tagged, refused);
}

int main(int argc, char ** argv)
{
    every_kind();
    colored();
    profiles();
    chunks();
    limits();
    cut_and_damaged();
    for (int i = 1; i < argc; i++) folder(argv[i]);
    if (failures > 0) {
        fprintf(stderr, "%d failures\n", failures);
        return 1;
    }
    printf("png_page: ok\n");
    return 0;
}
