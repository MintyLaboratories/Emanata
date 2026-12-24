// BufferPlan (buffer_plan.h): shared buffers never hold two requests at once, and a 7-layer
// convolution model's tile takes about what it uses at once, where a first-fit pool that grows
// with its requests holds a third more.
#include <cstdio>
#include <cstdlib>
#include <utility>
#include <vector>

#include "buffer_plan.h"

#define CHECK(c)                                            \
    do {                                                    \
        if (!(c)) {                                         \
            fprintf(stderr, "line %d: %s\n", __LINE__, #c); \
            exit(1);                                        \
        }                                                   \
    } while (0)

namespace {

constexpr size_t MB = 1 << 20;

/** One step of a run: a request of [size] bytes, or with [size] 0 the end of request [n]. */
struct Step {
    size_t size, n;
};

struct Run {
    std::vector<Step> steps;
    size_t count = 0;

    size_t request(size_t size) {
        steps.push_back({size, count});
        return count++;
    }

    void free(size_t n) { steps.push_back({0, n}); }

    /** The most bytes in use at once. */
    size_t live() const {
        std::vector<size_t> sizes;
        size_t now = 0, most = 0;
        for (const Step& s : steps) {
            if (s.size) {
                sizes.push_back(s.size);
                now += s.size;
            } else {
                now -= sizes[s.n];
            }
            most = std::max(most, now);
        }
        return most;
    }

    /** What a pool holds that gives each request the first free range large enough, else a new block of at least 16 MB. */
    size_t pooled() const {
        struct Block {
            size_t size;
            std::vector<std::pair<size_t, size_t>> used;  // From, to.
        };
        std::vector<Block> blocks;
        std::vector<std::pair<size_t, size_t>> at;  // Block, offset.
        for (const Step& s : steps) {
            if (!s.size) {
                auto& used = blocks[at[s.n].first].used;
                used.erase(std::find_if(used.begin(), used.end(), [&](const auto& u) { return u.first == at[s.n].second; }));
                continue;
            }
            bool found = false;
            for (size_t b = 0; b < blocks.size() && !found; b++) {
                auto& used = blocks[b].used;
                std::sort(used.begin(), used.end());
                size_t from = 0;
                for (size_t i = 0; i <= used.size() && !found; i++) {
                    const size_t to = i < used.size() ? used[i].first : blocks[b].size;
                    if (to - from >= s.size) {
                        at.push_back({b, from});
                        used.push_back({from, from + s.size});
                        found = true;
                    } else if (i < used.size()) {
                        from = used[i].second;
                    }
                }
            }
            if (!found) {
                at.push_back({blocks.size(), 0});
                blocks.push_back({std::max(16 * MB, s.size), {{0, s.size}}});
            }
        }
        size_t sum = 0;
        for (const Block& b : blocks) sum += b.size;
        return sum;
    }

    BufferPlan plan() const {
        BufferPlan p;
        for (const Step& s : steps) {
            if (s.size) p.requested(s.size);
            else p.freed(s.n);
        }
        return p;
    }
};

size_t map(size_t side, size_t channels, size_t bytes) { return side * side * channels * bytes; }

/** Seven unpadded 3 x 3 convolutions of a [side] px tile in fp16, those from 16 channels on through a 6 x 6 transform of each 4 x 4 block. */
Run convolutions(size_t side) {
    Run r;
    const size_t upload = r.request(map(side, 3, 4));
    size_t in = r.request(map(side, 3, 2));
    r.free(upload);
    size_t from = 3;
    for (size_t to : {32, 32, 64, 64, 128, 128, 3}) {
        side -= 2;
        size_t out;
        if (from >= 16 && to >= 16) {
            const size_t blocks = (side + 3) / 4;
            const size_t a = r.request(map(blocks, from, 72));
            const size_t b = r.request(map(blocks, to, 72));
            out = r.request(map(side, to, 2));
            r.free(b);
            r.free(a);
        } else {
            out = r.request(map(side, to, 2));
        }
        r.free(in);
        in = out;
        from = to;
    }
    const size_t download = r.request(map(side, 3, 4));
    r.free(in);
    r.free(download);
    return r;
}

size_t total(const BufferPlan& p) {
    size_t sum = 0;
    for (size_t b : p.buffers()) sum += b;
    return sum;
}

void aTileTakesAboutWhatItUsesAtOnce() {
    for (size_t side : {512, 384, 256, 192}) {
        const Run r = convolutions(side);
        BufferPlan p = r.plan();
        CHECK(p.solve());
        printf("%zu px: %zu MB in use at once, %zu MB planned, %zu MB in a first-fit pool\n", side, r.live() / MB, total(p) / MB, r.pooled() / MB);
        CHECK(total(p) >= r.live());
        CHECK(total(p) * 100 <= r.live() * 103);
        CHECK(r.pooled() * 100 >= r.live() * 130);
    }
}

void noTwoRequestsShareABufferAtOnce() {
    srand(7);
    for (int round = 0; round < 200; round++) {
        Run r;
        std::vector<size_t> open;
        for (int i = 0; i < 60; i++) {
            if (open.empty() || rand() % 2) {
                open.push_back(r.request(1 + rand() % 1000));
            } else {
                const size_t k = rand() % open.size();
                r.free(open[k]);
                open.erase(open.begin() + (long) k);
            }
        }
        for (size_t n : open) r.free(n);
        BufferPlan p = r.plan();
        CHECK(p.solve());
        std::vector<int> holder(p.buffers().size(), -1), taken;
        for (const Step& s : r.steps) {
            if (s.size) {
                const int b = p.bufferFor(s.n, s.size);
                CHECK(b >= 0 && p.buffers()[(size_t) b] >= s.size && holder[(size_t) b] == -1);
                holder[(size_t) b] = (int) s.n;
                taken.push_back(b);
            } else {
                holder[(size_t) taken[s.n]] = -1;
            }
        }
    }
}

void aRunUnlikeTheOneRecordedGetsNone() {
    BufferPlan p;
    CHECK(!p.solve());
    const size_t a = p.requested(100);
    CHECK(!p.solve());
    p.freed(a);
    CHECK(p.solve());
    CHECK(p.bufferFor(0, 100) == 0);
    CHECK(p.bufferFor(0, 99) == -1);
    CHECK(p.bufferFor(1, 100) == -1);
}

}  // namespace

int main() {
    aTileTakesAboutWhatItUsesAtOnce();
    noTwoRequestsShareABufferAtOnce();
    aRunUnlikeTheOneRecordedGetsNone();
    puts("ok");
    return 0;
}
