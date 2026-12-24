// Times png_page.c against libpng and zlib (png_reference.h) on PNG files, on the host: both in
// turns, 1 warm-up round and `rounds` timed ones; the median of each per file, whether the pixels
// are equal, then the median of the ratios. Large buffers are new from the system each time, as a bitmap's pixels are.
// Needs a build configured with -DCMAKE_BUILD_TYPE=Release, or libpng and libdeflate are not optimized.
//
//     png_page_bench ROUNDS file.png...

#include <malloc.h>
#include <stdio.h>
#include <time.h>

#include "png_page.h"
#include "png_reference.h"

static double now(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static int ascending(const void * a, const void * b)
{
    const double x = *(const double *)a, y = *(const double *)b;
    return x < y ? -1 : x > y;
}

static double median(double * v, int n)
{
    qsort(v, (size_t)n, sizeof(*v), ascending);
    return n % 2 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
}

int main(int argc, char ** argv)
{
    if (argc < 3 || atoi(argv[1]) < 1) return 2;
    // Set, it no longer grows as buffers are freed.
    mallopt(M_MMAP_THRESHOLD, 1 << 20);
    const int rounds = atoi(argv[1]);
    double * ratios = malloc((size_t)argc * sizeof(double));
    double * ours = malloc((size_t)rounds * sizeof(double));
    double * theirs = malloc((size_t)rounds * sizeof(double));
    int files = 0;
    printf("%-34s %11s %9s %9s %6s %s\n", "file", "size", "libpng", "png_page", "ratio", "equal");
    for (int i = 2; i < argc; i++) {
        FILE * f = fopen(argv[i], "rb");
        if (f == NULL) return 2;
        fseek(f, 0, SEEK_END);
        const size_t size = (size_t)ftell(f);
        rewind(f);
        uint8_t * data = malloc(size);
        const int whole = fread(data, 1, size, f) == size;
        fclose(f);
        const char * name = strrchr(argv[i], '/') ? strrchr(argv[i], '/') + 1 : argv[i];
        png_page_info info = { 0 };
        int equal = 1, taken = whole;
        for (int r = -1; r < rounds && taken; r++) {
            uint8_t * pixels = NULL;
            size_t room = 0;
            reference_image want = { 0 };
            for (int turn = 0; turn < 2; turn++) {
                const double from = now();
                if ((r & 1) == turn) {
                    png_page * page;
                    taken = png_page_open(data, size, 60000000, &page, &info) == PNG_PAGE_OK;
                    if (!taken) break;
                    room = (size_t)info.width * 4 * info.rows;
                    pixels = malloc(room);
                    taken = png_page_load(page, data, size) == PNG_PAGE_OK && png_page_decode(page, pixels, (size_t)info.width * 4, room, NULL, NULL) == PNG_PAGE_OK;
                    png_page_close(page);
                    if (r >= 0) ours[r] = now() - from;
                } else {
                    reference_decode(data, size, &want);
                    if (r >= 0) theirs[r] = now() - from;
                }
            }
            if (taken && r < 0) equal = want.pixels != NULL && memcmp(want.pixels, pixels, (size_t)info.width * info.height * 4) == 0;
            free(want.pixels);
            free(pixels);
        }
        free(data);
        if (!taken) {
            printf("%-34.34s not taken\n", name);
            continue;
        }
        const double a = median(theirs, rounds), b = median(ours, rounds);
        ratios[files++] = b / a;
        printf("%-34.34s %5ux%-5u %6.1f ms %6.1f ms %6.2f %s\n", name, info.width, info.height, a, b, b / a, equal ? "yes" : "NO");
    }
    if (files > 0) printf("median ratio of %d files: %.2f\n", files, median(ratios, files));
    free(ratios);
    free(ours);
    free(theirs);
    return 0;
}
