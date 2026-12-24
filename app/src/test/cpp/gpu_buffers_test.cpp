// CountingVkAllocator (gpu_buffers.h) over a stand-in for ncnn's pool (ncnn_fake): a shape's first
// run is pooled and recorded, its next ones that share take buffers that never hold two requests
// at once and keep the state of their last use, and whatever does not fit the plan is pooled.
#include <set>

#include "gpu_buffers.h"

#define CHECK FAKE_CHECK

namespace {

using Memory = ncnn::VkBufferMemory;

/** Four layers that widen: each request lives until the next one's output is made. */
const std::vector<size_t> LAYERS = {100, 200, 400, 800};

struct Fixture {
    ncnn::VulkanDevice device;
    Usage usage;
    CountingVkAllocator vk{&device, &usage};

    /** A run on a [w] px wide input that asks for [sizes]; its buffers in order, as they were when handed out. */
    std::vector<Memory> run(int w, const std::vector<size_t>& sizes, bool done = true, bool share = true) {
        std::vector<Memory> got;
        GpuRun r(&vk, w, w, share);
        Memory* in = nullptr;
        for (size_t size : sizes) {
            Memory* out = vk.fastMalloc(size);
            CHECK(out && out->capacity >= size && out->refcount == 0);
            CHECK(!in || in->buffer != out->buffer);
            got.push_back(*out);
            // A shader reads the last output and writes this one.
            out->access_flags = VK_ACCESS_SHADER_READ_BIT;
            out->stage_flags = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
            if (in) vk.fastFree(in);
            in = out;
        }
        if (in) vk.fastFree(in);
        CHECK(usage.held == 0);
        r.done = done;
        return got;
    }
};

std::set<int> blocksOf(const std::vector<Memory>& run) {
    std::set<int> ids;
    for (const Memory& m : run) ids.insert(m.buffer);
    return ids;
}

void runsAfterAShapesFirstShareBuffers() {
    Fixture f;
    f.run(64, LAYERS);
    // Too small for the layers after them, the pool's first blocks stay behind.
    CHECK(f.vk.held() == 1500);
    CHECK(f.vk.largest == 800);
    f.usage.take();
    for (int i = 0; i < 3; i++) {
        CHECK(blocksOf(f.run(64, LAYERS)).size() == 2);
        CHECK(f.vk.held() == 1200);
        CHECK(f.vk.largest == 800);
    }
    CHECK(f.usage.take() == 1200);
}

void aSharedBufferKeepsTheStateOfItsLastUse() {
    Fixture f;
    f.run(64, LAYERS);
    f.run(64, LAYERS);
    const std::vector<Memory> next = f.run(64, LAYERS);
    for (const Memory& m : next) {
        // The next command waits for the read of the last run and for its write.
        CHECK(m.access_flags == (VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT));
        CHECK(m.stage_flags & VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    }
    // Within one run too: the third request takes the first one's buffer, last copied from.
    GpuRun r(&f.vk, 64, 64, true);
    Memory* a = f.vk.fastMalloc(100);
    Memory* b = f.vk.fastMalloc(200);
    const int first = a->buffer;
    a->access_flags = VK_ACCESS_TRANSFER_READ_BIT;
    a->stage_flags = VK_PIPELINE_STAGE_TRANSFER_BIT;
    f.vk.fastFree(a);
    Memory* c = f.vk.fastMalloc(400);
    CHECK(c->buffer == first);
    CHECK(c->access_flags == (VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT));
    CHECK(c->stage_flags == (VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT));
    f.vk.fastFree(b);
    f.vk.fastFree(c);
}

void aRunUnlikeTheFirstIsPooledAndSoIsItsShapeFromThenOn() {
    Fixture f;
    f.run(64, LAYERS);
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1200);
    f.run(64, {100, 200, 500, 800, 50});
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1500);
    // Another shape is planned still.
    f.run(32, LAYERS);
    f.run(32, LAYERS);
    CHECK(f.vk.held() == 1200);
}

void aRunCutShortIsNotPlannedFrom() {
    Fixture f;
    f.run(64, {100, 200}, false);
    f.run(64, LAYERS);
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1200);
}

void aPlanTheGpuHasNoMemoryForIsPooled() {
    Fixture f;
    f.run(64, LAYERS);
    f.vk.most = 1000;
    {
        GpuRun r(&f.vk, 64, 64, true);
        CHECK(f.vk.held() == 0);
        Memory* m = f.vk.fastMalloc(100);
        CHECK(m);
        f.vk.fastFree(m);
    }
    f.vk.most = SIZE_MAX;
    f.run(64, LAYERS);
    CHECK(blocksOf(f.run(64, LAYERS)).size() > 2);
}

void onlyTheShapeRunningHoldsSharedBuffersAndTheyGoWhenCleared() {
    Fixture f;
    f.run(64, LAYERS);
    f.run(32, {10, 20});
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1200);
    f.run(32, {10, 20});
    CHECK(f.vk.held() == 30);
    f.vk.clear();
    CHECK(f.vk.held() == 0);
    // The plans stay: no run is recorded again.
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1200);
}

void runsThatDoNotShareArePooledAndTheirShapeStaysPlanned() {
    Fixture f;
    // Recorded though pooled.
    for (int i = 0; i < 3; i++) {
        for (const Memory& m : f.run(64, LAYERS, true, false)) CHECK(m.access_flags == 0 && m.stage_flags == VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT);
        CHECK(f.vk.held() == 1500);
    }
    // The first to share finds the plan; the pool's blocks go, and the shared ones once a run is pooled again.
    CHECK(blocksOf(f.run(64, LAYERS)).size() == 2);
    CHECK(f.vk.held() == 1200);
    f.run(64, LAYERS, true, false);
    CHECK(f.vk.held() == 1500);
    // A pooled run unlike the first leaves the plan as it is.
    f.run(64, {100, 200, 500, 800, 50}, true, false);
    f.run(64, LAYERS);
    CHECK(f.vk.held() == 1200);
}

void shapesPastTheMostKeptAreForgotten() {
    Fixture f;
    for (int w = 1; w <= 20; w++) {
        f.run(w, LAYERS);
        f.run(w, LAYERS);
        CHECK(f.vk.held() == 1200);
    }
}

}  // namespace

int main() {
    runsAfterAShapesFirstShareBuffers();
    aSharedBufferKeepsTheStateOfItsLastUse();
    aRunUnlikeTheFirstIsPooledAndSoIsItsShapeFromThenOn();
    aRunCutShortIsNotPlannedFrom();
    aPlanTheGpuHasNoMemoryForIsPooled();
    onlyTheShapeRunningHoldsSharedBuffersAndTheyGoWhenCleared();
    runsThatDoNotShareArePooledAndTheirShapeStaysPlanned();
    shapesPastTheMostKeptAreForgotten();
    puts("ok");
    return 0;
}
