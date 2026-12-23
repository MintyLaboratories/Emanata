// Prints what the reference xBRZ makes of small synthetic sprites, one line a sprite: its seed and
// size, the hash of its pixels, then those of its 2x to 6x outputs. XbrzTest makes the same sprites
// and holds Xbrz.kt to these lines (app/src/test/resources/xbrz/golden.txt).
//
// Needs the sources of xBRZ 1.9 (https://sourceforge.net/projects/xbrz/files/xBRZ/xBRZ_1.9.zip,
// SHA-256 b2dff73b3abd24a18a7cde78d5ff5ed8f0922296dce6ed734dce2264cd0a0fc9) unpacked in XBRZ and a
// C++23 compiler; floating point must not be contracted (no fused multiply-add):
//
//     g++ -std=c++23 -O2 -ffp-contract=off -I XBRZ tools/xbrz/golden.cpp XBRZ/xbrz.cpp -o golden && ./golden > golden.txt
//     cl /std:c++latest /EHsc /O2 /fp:precise /I XBRZ tools\xbrz\golden.cpp XBRZ\xbrz.cpp && .\golden > golden.txt
#include <cstdint>
#include <cstdio>
#include <vector>
#include "xbrz.h"

namespace
{
const int SPRITES = 96;

struct Random
{
    uint32_t state;

    uint32_t next()
    {
        state = state * 1664525u + 1013904223u;
        return state >> 16;
    }

    uint32_t color()
    {
        const uint32_t high = next();
        return ((high << 8) ^ next()) & 0xFFFFFF;
    }
};

struct Sprite
{
    int width, height;
    std::vector<uint32_t> pixels;
};

Sprite sprite(int seed)
{
    Random random{static_cast<uint32_t>(seed) * 7919u + 17u};
    Sprite s;
    // The first ones are one, two or three pixels a side.
    s.width = seed < 9 ? 1 + seed % 3 : 4 + static_cast<int>(random.next() % 29);
    s.height = seed < 9 ? 1 + seed / 3 : 4 + static_cast<int>(random.next() % 29);
    uint32_t palette[4];
    for (uint32_t& c : palette) c = random.color();
    const int cx = static_cast<int>(random.next() % s.width), cy = static_cast<int>(random.next() % s.height);
    const int r = 2 + static_cast<int>(random.next() % 12);
    const int a = 1 + static_cast<int>(random.next() % 4), b = 1 + static_cast<int>(random.next() % 4);
    for (int y = 0; y < s.height; ++y)
        for (int x = 0; x < s.width; ++x)
        {
            uint32_t c = 0;
            switch (seed % 4)
            {
                case 0: // Few colors, anywhere.
                    c = palette[random.next() % 4];
                    break;
                case 1: // A disc, a slanted band and a frame.
                    c = palette[0];
                    if ((a * x + b * y) % 17 < 3) c = palette[1];
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) < r * r) c = palette[2];
                    if (x == 1 || y == 1) c = palette[3];
                    break;
                case 2: // Any color.
                    c = random.color();
                    break;
                default: // Two colors, each a little off, as compression leaves them.
                    c = (palette[(x / 3 + y / 2) % 2] & 0xF0F0F0) + (random.color() & 0x0F0F0F);
            }
            s.pixels.push_back(c);
        }
    return s;
}

uint64_t hash(const std::vector<uint32_t>& pixels)
{
    uint64_t h = 0xcbf29ce484222325ull;
    for (const uint32_t p : pixels)
        for (int shift = 16; shift >= 0; shift -= 8) h = (h ^ ((p >> shift) & 0xFF)) * 0x100000001b3ull;
    return h;
}
}

int main()
{
    for (int seed = 0; seed < SPRITES; ++seed)
    {
        const Sprite s = sprite(seed);
        std::printf("%d %d %d %016llx", seed, s.width, s.height, static_cast<unsigned long long>(hash(s.pixels)));
        for (int factor = 2; factor <= xbrz::SCALE_FACTOR_MAX; ++factor)
        {
            std::vector<uint32_t> out(s.pixels.size() * factor * factor);
            xbrz::scale(factor, s.pixels.data(), out.data(), s.width, s.height, xbrz::ColorFormat::rgb);
            std::printf(" %016llx", static_cast<unsigned long long>(hash(out)));
        }
        std::printf("\n");
    }
}
