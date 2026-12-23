// Host tests of jxl_lossy.c against a real libjxl: pages decode back close to what they
// were, in color and gray, small and in several pieces, with rows further apart than their
// pixels; files say what they hold; every quality and effort reads the page in pieces;
// wrong arguments, other sizes and cut files give nothing.

#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "jxl_lossy.h"

static int failures;

#define CHECK(c)                                                            \
    do {                                                                    \
        if (!(c)) {                                                         \
            fprintf(stderr, "%s:%d: failed: %s\n", __FILE__, __LINE__, #c); \
            failures++;                                                     \
        }                                                                   \
    } while (0)

// Rows are padded by these many bytes of noise.
#define PADDING 64

// A drawn page: slopes of color, black bars and a grid of dots. Its alpha is noise, to be ignored.
static jl_image drawn(uint32_t w, uint32_t h, int gray)
{
    const uint32_t stride = w * 4 + PADDING;
    uint8_t * px = malloc((size_t)stride * h);
    uint32_t s = 12345;
    for (uint32_t y = 0; y < h; y++) {
        uint8_t * p = px + (size_t)y * stride;
        for (uint32_t x = 0; x < w; x++, p += 4) {
            s = s * 1664525u + 1013904223u;
            const int ink = (x / 7 + y / 11) % 37 == 0 || (x % 24 < 6 && y % 24 < 6);
            p[0] = ink ? 10 : (uint8_t)(x * 255 / w);
            p[1] = ink ? 10 : (uint8_t)(y * 255 / h);
            p[2] = ink ? 10 : (uint8_t)(255 - x * 255 / w);
            if (gray) p[0] = p[2] = p[1];
            p[3] = (uint8_t)(s >> 24);
        }
        memset(p, 0xA5, PADDING);
    }
    const jl_image image = { px, w, h, stride };
    return image;
}

static double seconds(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + (double)t.tv_nsec / 1e9;
}

static JxlBasicInfo info_of(const jl_api * api, const uint8_t * data, size_t size)
{
    JxlBasicInfo info;
    memset(&info, 0, sizeof(info));
    JxlDecoder * dec = api->JxlDecoderCreate(NULL);
    CHECK(api->JxlDecoderSubscribeEvents(dec, JXL_DEC_BASIC_INFO) == JXL_DEC_SUCCESS);
    CHECK(api->JxlDecoderSetInput(dec, data, size) == JXL_DEC_SUCCESS);
    CHECK(api->JxlDecoderProcessInput(dec) == JXL_DEC_BASIC_INFO);
    CHECK(api->JxlDecoderGetBasicInfo(dec, &info) == JXL_DEC_SUCCESS);
    api->JxlDecoderDestroy(dec);
    return info;
}

static void round_trip(const jl_api * api, uint32_t w, uint32_t h, int gray)
{
    const jl_image image = drawn(w, h, gray);
    size_t size = 0;
    const double t = seconds();
    uint8_t * jxl = jl_encode(api, &image, gray, 90, 7, 0, &size);
    const double took = seconds() - t;
    // The process's peak so far, the page among it.
    struct rusage usage;
    getrusage(RUSAGE_SELF, &usage);
    CHECK(jxl != NULL && size > 0);
    if (jxl != NULL) {
        const double difference = jl_difference(api, jxl, size, &image);
        printf("%ux%u %s: %zu bytes in %.2f s, peak %ld MB, mean difference %.3f\n", w, h, gray ? "gray" : "color", size, took, usage.ru_maxrss / 1024, difference);
        CHECK(difference >= 0 && difference < 4);
        const JxlBasicInfo info = info_of(api, jxl, size);
        CHECK(info.xsize == w && info.ysize == h);
        CHECK(info.num_color_channels == (gray ? 1u : 3u));
        CHECK(info.alpha_bits == 0 && info.num_extra_channels == 0);
        CHECK(!info.uses_original_profile);
    }
    free(jxl);
    free((void *)image.pixels);
}

static long peak_mb(void)
{
    struct rusage usage;
    getrusage(RUSAGE_SELF, &usage);
    return usage.ru_maxrss / 1024;
}

// Encodes a color page of its own in a child process: the peak memory above the page, in MB,
// must stay under `limit`. A child, as a process's peak never falls.
static void memory_stays_under(const jl_api * api, uint32_t w, uint32_t h, int quality, int effort, long limit)
{
    fflush(NULL);
    const pid_t child = fork();
    CHECK(child >= 0);
    if (child < 0) return;
    if (child == 0) {
        const jl_image image = drawn(w, h, 0);
        const long before = peak_mb();
        size_t size = 0;
        const double t = seconds();
        uint8_t * jxl = jl_encode(api, &image, 0, (float)quality, effort, 0, &size);
        const double took = seconds() - t;
        const long above = peak_mb() - before;
        printf("%ux%u quality %d effort %d: %zu bytes in %.2f s, %ld MB above the page\n", w, h, quality, effort, size, took, above);
        fflush(NULL);
        _exit(jxl != NULL && above < limit ? 0 : 1);
    }
    int status = 0;
    CHECK(waitpid(child, &status, 0) == child);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

static void quality_and_tier_reach_the_encoder(const jl_api * api)
{
    const jl_image image = drawn(600, 700, 0);
    size_t high = 0, low = 0, fast = 0;
    uint8_t * a = jl_encode(api, &image, 0, 95, 7, 0, &high);
    uint8_t * b = jl_encode(api, &image, 0, 60, 7, 0, &low);
    uint8_t * c = jl_encode(api, &image, 0, 95, 7, 2, &fast);
    CHECK(a != NULL && b != NULL && c != NULL);
    CHECK(low < high);
    CHECK(fast != high);
    CHECK(jl_difference(api, a, high, &image) < jl_difference(api, b, low, &image));
    free(a);
    free(b);
    free(c);
    free((void *)image.pixels);
}

static void what_is_wrong_gives_nothing(const jl_api * api)
{
    const jl_image image = drawn(300, 200, 0);
    size_t size = 0;
    CHECK(jl_encode(NULL, &image, 0, 90, 7, 0, &size) == NULL);
    CHECK(jl_encode(api, &image, 0, 0, 7, 0, &size) == NULL);
    CHECK(jl_encode(api, &image, 0, 100, 7, 0, &size) == NULL);
    CHECK(jl_encode(api, &image, 0, 90, 99, 0, &size) == NULL);
    CHECK(jl_encode(api, &image, 0, 90, 7, 9, &size) == NULL);
    jl_image bad = image;
    bad.stride = 299 * 4;
    CHECK(jl_encode(api, &bad, 0, 90, 7, 0, &size) == NULL);
    bad = image;
    bad.height = 0;
    CHECK(jl_encode(api, &bad, 0, 90, 7, 0, &size) == NULL);

    uint8_t * jxl = jl_encode(api, &image, 0, 90, 7, 0, &size);
    CHECK(jxl != NULL);
    jl_image other = image;
    other.height = 199;
    CHECK(jl_difference(api, jxl, size, &other) < 0);
    CHECK(jl_difference(api, jxl, size / 2, &image) < 0);
    CHECK(jl_difference(api, (const uint8_t *)"not a JPEG XL", 13, &image) < 0);
    free(jxl);
    free((void *)image.pixels);
}

int main(int argc, char ** argv)
{
    const jl_api * api = jl_coder();
    if (api == NULL) {
        fprintf(stderr, "libjxl.so not loaded\n");
        return 1;
    }
    if (argc == 4) {
        // One page of a size, "gray" or "color": its time and memory alone.
        round_trip(api, (uint32_t)atoi(argv[1]), (uint32_t)atoi(argv[2]), strcmp(argv[3], "gray") == 0);
        return failures > 0;
    }
    if (argc == 5) {
        // A color page of a size at a quality and effort: its time and memory alone.
        memory_stays_under(api, (uint32_t)atoi(argv[1]), (uint32_t)atoi(argv[2]), atoi(argv[3]), atoi(argv[4]), LONG_MAX);
        return failures > 0;
    }
    // Encoded whole, these take 780-2,700 MB.
    memory_stays_under(api, 2500, 4100, 90, 7, 500);
    memory_stays_under(api, 2500, 4100, 90, 8, 500);
    memory_stays_under(api, 2500, 4100, 90, 9, 500);
    memory_stays_under(api, 2500, 4100, 60, 7, 500);
    memory_stays_under(api, 4600, 6900, 10, 7, 500);
    round_trip(api, 40, 30, 0);
    round_trip(api, 1, 1, 1);
    // Several pieces of 2048 x 2048, the last of each row and column partial.
    round_trip(api, 2500, 4100, 0);
    round_trip(api, 2500, 2101, 1);
    quality_and_tier_reach_the_encoder(api);
    what_is_wrong_gives_nothing(api);
    if (failures > 0) {
        fprintf(stderr, "%d checks failed\n", failures);
        return 1;
    }
    printf("jxl_lossy: all checks passed\n");
    return 0;
}
