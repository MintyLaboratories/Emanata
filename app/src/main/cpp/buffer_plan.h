// Which of a model's GPU buffers may share memory: a run's buffer requests are recorded once
// for each input shape, then laid out over as few and as small shared buffers as their lifetimes
// allow ("greedy by size" for shared objects, Pisarchyk and Lee 2020). No Vulkan here, so it is
// tested on the host.
#pragma once

#include <algorithm>
#include <cstddef>
#include <numeric>
#include <vector>

class BufferPlan {
public:
    /** Notes a request of [size] bytes; returns its number in the run. */
    size_t requested(size_t size) {
        uses.push_back({size, now++, OPEN, 0});
        return uses.size() - 1;
    }

    /** Notes request [n] freed. */
    void freed(size_t n) { uses[n].to = now++; }

    /** Lays the run recorded out over shared buffers; false when it asked for none or one was never freed. */
    bool solve() {
        shared.clear();
        if (uses.empty() || std::any_of(uses.begin(), uses.end(), [](const Use& u) { return u.to == OPEN; })) return false;
        std::vector<size_t> order(uses.size());
        std::iota(order.begin(), order.end(), size_t{0});
        std::stable_sort(order.begin(), order.end(), [this](size_t a, size_t b) { return uses[a].size > uses[b].size; });
        // Largest first: each request takes the smallest shared buffer free all its life, or a new one of its own size.
        std::vector<std::vector<size_t>> held;
        for (size_t n : order) {
            size_t best = shared.size();
            for (size_t s = 0; s < shared.size(); s++) {
                const bool free = std::none_of(held[s].begin(), held[s].end(), [&](size_t o) { return uses[n].from < uses[o].to && uses[o].from < uses[n].to; });
                if (free && (best == shared.size() || shared[s] < shared[best])) best = s;
            }
            if (best == shared.size()) {
                shared.push_back(uses[n].size);
                held.emplace_back();
            }
            held[best].push_back(n);
            uses[n].buffer = best;
        }
        return true;
    }

    /** The shared buffers' sizes, once [solve]d. */
    const std::vector<size_t>& buffers() const { return shared; }

    /** Which of [buffers] request [n] takes; -1 when it is not of [size] as recorded, or past the run's last. */
    int bufferFor(size_t n, size_t size) const { return n < uses.size() && uses[n].size == size ? (int) uses[n].buffer : -1; }

private:
    static constexpr size_t OPEN = ~size_t{0};

    /** One request: its size, the steps it lived from and to, and the shared buffer it takes. */
    struct Use {
        size_t size, from, to, buffer;
    };

    std::vector<Use> uses;
    std::vector<size_t> shared;
    size_t now = 0;
};
