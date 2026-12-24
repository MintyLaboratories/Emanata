// The GPU memory of a model's runs: ncnn's blob allocator, counted, the buffers of its runs
// shared by their lifetimes (buffer_plan.h). Of ncnn it takes only allocator.h, so the host
// tests it with a stand-in for ncnn's pool.
#pragma once

#include <android/log.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <map>
#include <unordered_map>
#include <utility>
#include <vector>

#include "allocator.h"
#include "buffer_plan.h"

/** Bytes a model's allocators hold, and the most they held at once since [take]. */
struct Usage {
    std::atomic<int64_t> held{0};
    std::atomic<int64_t> peak{0};

    void add(int64_t n) {
        const int64_t now = held += n;
        int64_t most = peak.load();
        while (now > most && !peak.compare_exchange_weak(most, now)) {
        }
    }

    void sub(int64_t n) { held -= n; }

    /** The most held since the last call; counting starts again from what is held now. */
    int64_t take() { return peak.exchange(held.load()); }
};

/**
 * ncnn's GPU blob allocator, counting the buffers and images it hands out in [usage], and the
 * largest buffer asked for since [largest] was last reset. Runs ([begin], [end]) take their
 * buffers from ncnn's pool, which grows with its requests and often holds a third more than a
 * run uses at once; an input shape's first run is recorded. Later runs of the shape that are
 * to share take buffers laid out from what it asked for ([BufferPlan]). One that asks for
 * anything else gets the rest from the pool, and its shape is not planned again.
 */
class CountingVkAllocator : public ncnn::VkBlobAllocator {
public:
    CountingVkAllocator(const ncnn::VulkanDevice* vkdev, Usage* usage) : ncnn::VkBlobAllocator(vkdev), usage(usage) {}

    ~CountingVkAllocator() override { release(); }

    std::atomic<uint64_t> largest{0};

    /** A run on a [w] x [h] input starts, taking shared buffers where it may [share] and its shape has a plan; none is under way, and no buffer is out. */
    void begin(int w, int h, bool share) {
        largest = 0;
        if (shapes.size() >= SHAPES && !shapes.count({w, h})) {
            release();
            shapes.clear();
        }
        Shape* s = &shapes[{w, h}];
        sharing = share && s->state == PLANNED;
        if (sharing && placed != s && !place(s)) {
            s->state = POOLED;
            sharing = false;
        }
        // The pool holds nothing while a plan does.
        if (!sharing && placed) clear();
        run = s;
        next = 0;
        if (s->state == NEW) s->plan = BufferPlan();
    }

    /** The run ended, each of its buffers freed; [done] when it ran to its end. */
    void end(bool done) {
        if (run && run->state == NEW && done) run->state = run->plan.solve() ? PLANNED : POOLED;
        run = nullptr;
        sharing = false;
        recorded.clear();
    }

    /** Frees every buffer kept; the plans stay. */
    void clear() override {
        release();
        ncnn::VkBlobAllocator::clear();
    }

    ncnn::VkBufferMemory* fastMalloc(size_t size) override {
        uint64_t most = largest.load();
        while (size > most && !largest.compare_exchange_weak(most, size)) {
        }
        const size_t n = next++;
        if (sharing) {
            const int b = run->plan.bufferFor(n, size);
            if (b >= 0 && !buffers[b].second) {
                buffers[b].second = true;
                // Keeps the state of its last use, as written by a shader: the next to write it waits for the shaders before.
                auto* m = new ncnn::VkBufferMemory(*buffers[b].first);
                m->access_flags |= VK_ACCESS_SHADER_WRITE_BIT;
                m->stage_flags |= VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
                m->refcount = 0;
                shared[m] = {(size_t) b, size};
                usage->add((int64_t) size);
                return m;
            }
            __android_log_print(ANDROID_LOG_WARN, "AiNcnn", "a run asked for other buffers than planned: pooled from now on");
            run->state = POOLED;
            sharing = false;
        }
        ncnn::VkBufferMemory* m = ncnn::VkBlobAllocator::fastMalloc(size);
        if (m) usage->add((int64_t) m->capacity);
        if (m && run && run->state == NEW) recorded[m] = run->plan.requested(size);
        return m;
    }

    void fastFree(ncnn::VkBufferMemory* m) override {
        auto s = shared.find(m);
        if (s != shared.end()) {
            auto& b = buffers[s->second.first];
            b.first->access_flags = m->access_flags;
            b.first->stage_flags = m->stage_flags;
            b.second = false;
            usage->sub((int64_t) s->second.second);
            shared.erase(s);
            delete m;
            return;
        }
        auto r = recorded.find(m);
        if (r != recorded.end()) {
            run->plan.freed(r->second);
            recorded.erase(r);
        }
        if (m) usage->sub((int64_t) m->capacity);
        ncnn::VkBlobAllocator::fastFree(m);
    }

    ncnn::VkImageMemory* fastMalloc(int w, int h, int c, size_t elemsize, int elempack) override {
        ncnn::VkImageMemory* m = ncnn::VkBlobAllocator::fastMalloc(w, h, c, elemsize, elempack);
        if (m) usage->add((int64_t) m->bind_capacity);
        return m;
    }

    void fastFree(ncnn::VkImageMemory* m) override {
        if (m) usage->sub((int64_t) m->bind_capacity);
        ncnn::VkBlobAllocator::fastFree(m);
    }

private:
    /** Input shapes planned at most: a model's tile sizes, or a page's few pieces. */
    static constexpr size_t SHAPES = 8;

    /** Not run yet; run and laid out; or left to the pool for good. */
    enum State { NEW, PLANNED, POOLED };

    struct Shape {
        State state = NEW;
        BufferPlan plan;
    };

    /** Takes the shared buffers of [s]'s plan in place of all kept; false, nothing kept, when the GPU has no memory for them. */
    bool place(Shape* s) {
        clear();
        for (size_t size : s->plan.buffers()) {
            ncnn::VkBufferMemory* m = ncnn::VkBlobAllocator::fastMalloc(size);
            if (!m) {
                clear();
                return false;
            }
            buffers.emplace_back(m, false);
        }
        placed = s;
        return true;
    }

    /** Gives the shared buffers back to the pool. */
    void release() {
        for (auto& b : buffers) ncnn::VkBlobAllocator::fastFree(b.first);
        buffers.clear();
        placed = nullptr;
    }

    Usage* usage;
    std::map<std::pair<int, int>, Shape> shapes;
    /** The shape running, whether it takes its plan's buffers, and the number of its next request. */
    Shape* run = nullptr;
    bool sharing = false;
    size_t next = 0;
    /** The requests of a first run still out, by their number. */
    std::unordered_map<ncnn::VkBufferMemory*, size_t> recorded;
    /** The shape whose shared buffers are held, those, and whether each is in use. */
    Shape* placed = nullptr;
    std::vector<std::pair<ncnn::VkBufferMemory*, bool>> buffers;
    /** The shared buffers handed out: which, and the bytes asked for. */
    std::unordered_map<ncnn::VkBufferMemory*, std::pair<size_t, size_t>> shared;
};

/** Marks a run on a [w] x [h] input for the allocator [vk] (null on the CPU), in shared buffers where it may [share], for the life of this object; [done] once it ran to its end. */
struct GpuRun {
    CountingVkAllocator* vk;
    bool done = false;

    GpuRun(CountingVkAllocator* vk, int w, int h, bool share) : vk(vk) {
        if (vk) vk->begin(w, h, share);
    }

    ~GpuRun() {
        if (vk) vk->end(done);
    }
};
