// One tile's vote of the halftone screen search (ScreenFinder in Kotlin, which this matches):
// the Hann-windowed 128 x 128 luma tile's FFT magnitude, each bin over the median of its
// frequency ring, a peak in the 2.2 to 16 px band at 0.3 of the strongest and 8 times its ring
// whose 90 degree rotation is a peak too (0.7 of it); the longest such period wins. A tile whose
// luma deviates under 3/255 (flat ink or paper) does not vote.
// The FFTs run over whole rows at once (one butterfly for every column), so they vectorize; two
// real columns go as one complex, and only half the rows go on to the second FFTs.

#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>

#include "screen_find.h"

#define EXPORT JNIEXPORT __attribute__((visibility("default")))
#define N SCREEN_TILE
#define HALF (N / 2)
#define MIN_PERIOD 2.2
#define MAX_PERIOD 16.0
#define MIN_PROMINENCE 8.0
#define MIN_SHARE 0.3
#define MIN_PARTNER 0.7
#define MIN_CONTRAST (3.0 / 255)

static pthread_once_t tables_once = PTHREAD_ONCE_INIT;
static double window_[N];
static float tw_re[HALF];
static float tw_im[HALF];
static int bit_rev[N];
// Ring of each bin in the band, -1 outside; the band's bins row-major; each ring's bins (CSR).
static int ring_of[N * N];
static double rad[N * N];
static int band[N * N];
static int band_count;
static int ring_start[N + 1];
static int ring_bins[N * N];
static int ring_top;

static double freq(int k) { return (double)(k < HALF ? k : k - N) / N; }

static void tables(void)
{
    for (int n = 0; n < N; n++) window_[n] = 0.5 - 0.5 * cos(2 * M_PI * n / (N - 1));
    for (int k = 0; k < HALF; k++) {
        tw_re[k] = (float)cos(2 * M_PI * k / N);
        tw_im[k] = (float)-sin(2 * M_PI * k / N);
    }
    for (int i = 0; i < N; i++) {
        int r = 0;
        for (int b = 0; b < 7; b++) r |= ((i >> b) & 1) << (6 - b);
        bit_rev[i] = r;
    }
    int in_band[N + 1];
    memset(in_band, 0, sizeof(in_band));
    band_count = 0;
    for (int i = 0; i < N * N; i++) {
        const double r = hypot(freq(i % N), freq(i / N));
        rad[i] = r;
        ring_of[i] = -1;
        if (r >= 1.0 / MAX_PERIOD && r <= 1.0 / MIN_PERIOD) {
            ring_of[i] = (int)rint(r * N);
            in_band[ring_of[i]] = 1;
            band[band_count++] = i;
        }
    }
    // Each ring's median is over all its bins, in the band or not.
    ring_top = 0;
    int count = 0;
    for (int ring = 0; ring <= N; ring++) {
        ring_start[ring] = count;
        if (!in_band[ring]) continue;
        ring_top = ring;
        for (int i = 0; i < N * N; i++) {
            if ((int)rint(rad[i] * N) == ring) ring_bins[count++] = i;
        }
    }
    for (int ring = ring_top + 1; ring <= N; ring++) ring_start[ring] = count;
}

// Lanes of the FFTs along x: rows ky 0 to N / 2, padded.
#define ROWS (HALF + 4)

typedef struct {
    float re[N * HALF];
    float im[N * HALF];
    float tmp[N * N];
    float tmp2[N * ROWS];
    double mag[N * N];
    double sb[N * N];
    double sel[N * N];
    double median[N + 1];
} scratch;

int screen_scratch_bytes(void) { return (int)sizeof(scratch) + 64; }

// In-place FFT along the rows' index (the first one) of an N-row complex array, lanes values a
// row (stride apart), every lane at once.
static void fft_rows(float * re, float * im, int lanes, int stride)
{
    for (int i = 0; i < N; i++) {
        const int j = bit_rev[i];
        if (j <= i) continue;
        float * a = re + i * stride;
        float * b = re + j * stride;
        float * c = im + i * stride;
        float * d = im + j * stride;
        for (int x = 0; x < lanes; x++) {
            float t = a[x];
            a[x] = b[x];
            b[x] = t;
            t = c[x];
            c[x] = d[x];
            d[x] = t;
        }
    }
    for (int len = 2; len <= N; len *= 2) {
        const int half = len / 2;
        const int step = N / len;
        for (int s = 0; s < N; s += len) {
            for (int k = 0; k < half; k++) {
                const float wr = tw_re[k * step];
                const float wi = tw_im[k * step];
                float * __restrict pr = re + (s + k) * stride;
                float * __restrict pi = im + (s + k) * stride;
                float * __restrict qr = re + (s + k + half) * stride;
                float * __restrict qi = im + (s + k + half) * stride;
                for (int x = 0; x < lanes; x++) {
                    const float tr = qr[x] * wr - qi[x] * wi;
                    const float ti = qr[x] * wi + qi[x] * wr;
                    qr[x] = pr[x] - tr;
                    qi[x] = pi[x] - ti;
                    pr[x] += tr;
                    pi[x] += ti;
                }
            }
        }
    }
}

// The k-th smallest of a's first n values (0-based); a reordered so smaller ones come first (Hoare's selection).
static double select_kth(double * a, int n, int k)
{
    int lo = 0, hi = n - 1;
    while (hi > lo) {
        const double pivot = a[(lo + hi) >> 1];
        int i = lo, j = hi;
        while (i <= j) {
            while (a[i] < pivot) i++;
            while (a[j] > pivot) j--;
            if (i <= j) {
                const double t = a[i];
                a[i] = a[j];
                a[j] = t;
                i++;
                j--;
            }
        }
        if (k <= j) hi = j;
        else if (k >= i) lo = i;
        else return a[k];
    }
    return a[k];
}

static double around(const double * sb, int y, int x)
{
    double m = 0;
    for (int dy = -1; dy <= 1; dy++) {
        const int row = ((y + dy) & (N - 1)) * N;
        for (int dx = -1; dx <= 1; dx++) {
            const double v = sb[row + ((x + dx) & (N - 1))];
            if (v > m) m = v;
        }
    }
    return m;
}

int screen_vote(const uint8_t * rgba, int width, int tx, int ty, void * memory, double out[2])
{
    pthread_once(&tables_once, tables);
    scratch * s = (scratch *)(((uintptr_t)memory + 63) & ~(uintptr_t)63);
    // Columns 2j and 2j + 1 of the windowed tile as the real and imaginary parts of one: half the first FFTs.
    float * zr = s->re;
    float * zi = s->im;
    double sum = 0;
    double squares = 0;
    for (int y = 0; y < N; y++) {
        const uint8_t * p = rgba + ((size_t)(ty + y) * width + tx) * 4;
        for (int x = 0; x < N; x++) {
            const float v = (p[4 * x] * 0.299f + p[4 * x + 1] * 0.587f + p[4 * x + 2] * 0.114f) / 255.0f;
            s->tmp[y * N + x] = v;
            sum += v;
            squares += (double)v * v;
        }
    }
    const double m = sum / (N * N);
    if (squares / (N * N) - m * m < MIN_CONTRAST * MIN_CONTRAST) return 0;
    const float mean = (float)m;
    for (int y = 0; y < N; y++) {
        for (int j = 0; j < HALF; j++) {
            zr[y * HALF + j] = (s->tmp[y * N + 2 * j] - mean) * (float)(window_[y] * window_[2 * j]);
            zi[y * HALF + j] = (s->tmp[y * N + 2 * j + 1] - mean) * (float)(window_[y] * window_[2 * j + 1]);
        }
    }
    fft_rows(zr, zi, HALF, HALF);
    // Unpacked: F(ky, 2j) = (Z(ky) + conj Z(-ky)) / 2, F(ky, 2j + 1) = (Z(ky) - conj Z(-ky)) / 2i, for ky 0 to N / 2 (a real
    // input's spectrum mirrors through the origin), laid out x by x for the FFTs along x: g[x][ky].
    float * gr = s->tmp;
    float * gi = s->tmp2;
    for (int ky = 0; ky <= HALF; ky++) {
        const int my = (N - ky) & (N - 1);
        for (int j = 0; j < HALF; j++) {
            const float ar = zr[ky * HALF + j], ai = zi[ky * HALF + j];
            const float br = zr[my * HALF + j], bi = -zi[my * HALF + j];
            gr[(2 * j) * ROWS + ky] = (ar + br) / 2;
            gi[(2 * j) * ROWS + ky] = (ai + bi) / 2;
            gr[(2 * j + 1) * ROWS + ky] = (ai - bi) / 2;
            gi[(2 * j + 1) * ROWS + ky] = -(ar - br) / 2;
        }
    }
    fft_rows(gr, gi, HALF + 1, ROWS);
    double * mag = s->mag;
    for (int kx = 0; kx < N; kx++) {
        for (int ky = 0; ky <= HALF; ky++) {
            const double a = gr[kx * ROWS + ky];
            const double b = gi[kx * ROWS + ky];
            mag[ky * N + kx] = sqrt(a * a + b * b);
        }
    }
    for (int ky = HALF + 1; ky < N; ky++) {
        for (int kx = 0; kx < N; kx++) mag[ky * N + kx] = mag[(N - ky) * N + ((N - kx) & (N - 1))];
    }
    for (int ring = 0; ring <= ring_top; ring++) {
        const int n = ring_start[ring + 1] - ring_start[ring];
        if (n == 0) continue;
        const int * bins = ring_bins + ring_start[ring];
        for (int j = 0; j < n; j++) s->sel[j] = mag[bins[j]];
        const int m = n / 2;
        const double upper = select_kth(s->sel, n, m);
        double median = upper;
        if (n % 2 == 0) {
            double lower = s->sel[0];
            for (int j = 1; j < m; j++) if (s->sel[j] > lower) lower = s->sel[j];
            median = (upper + lower) / 2;
        }
        s->median[ring] = median + 1e-9;
    }
    double * sb = s->sb;
    memset(sb, 0, sizeof(double) * N * N);
    double top = 0;
    for (int b = 0; b < band_count; b++) {
        const int i = band[b];
        const double v = mag[i] / s->median[ring_of[i]];
        sb[i] = v;
        if (v > top) top = v;
    }
    const double floor_ = fmax(MIN_SHARE * top, MIN_PROMINENCE);
    int found = 0;
    for (int b = 0; b < band_count; b++) {
        const int i = band[b];
        const double v = sb[i];
        if (v < floor_) continue;
        const int iy = i / N;
        const int ix = i % N;
        if (v < around(sb, iy, ix)) continue;
        const double part = around(sb, (N - ix) & (N - 1), iy) / v;
        const double per = 1 / rad[i];
        if (part >= MIN_PARTNER && (!found || per > out[0] + 0.3)) {
            double deg = fmod(atan2(freq(iy), freq(ix)) * 180.0 / M_PI, 180.0);
            if (deg < 0) deg += 180;
            out[0] = per;
            out[1] = deg;
            found = 1;
        }
    }
    return found;
}

EXPORT jint JNICALL Java_minty_emanata_reader_LibPixels_nScreenScratchBytes(JNIEnv * env, jclass clazz)
{
    (void)env;
    (void)clazz;
    return screen_scratch_bytes();
}

EXPORT jboolean JNICALL Java_minty_emanata_reader_LibPixels_nScreenVote(
    JNIEnv * env, jclass clazz, jobject rgba, jint width, jint tx, jint ty, jobject memory, jdoubleArray out)
{
    (void)clazz;
    const uint8_t * px = (*env)->GetDirectBufferAddress(env, rgba);
    void * mem = (*env)->GetDirectBufferAddress(env, memory);
    if (px == NULL || mem == NULL || (*env)->GetDirectBufferCapacity(env, memory) < screen_scratch_bytes()) return JNI_FALSE;
    const jlong need = (((jlong)ty + N - 1) * width + tx + N) * 4;
    if (tx < 0 || ty < 0 || tx + N > width || (*env)->GetDirectBufferCapacity(env, rgba) < need) return JNI_FALSE;
    double v[2] = { 0, 0 };
    const int found = screen_vote(px, width, tx, ty, mem, v);
    if (found) (*env)->SetDoubleArrayRegion(env, out, 0, 2, v);
    return found ? JNI_TRUE : JNI_FALSE;
}
