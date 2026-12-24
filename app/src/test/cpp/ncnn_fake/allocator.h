// A stand-in for ncnn's allocator.h: the fields and calls gpu_buffers.h uses, with a pool that
// counts what it holds and takes no Vulkan. Like ncnn's, it keeps a freed block for the next
// request it is large enough for, and hands every buffer out with its flags cleared.
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

#define FAKE_CHECK(c)                                                   \
    do {                                                                \
        if (!(c)) {                                                     \
            fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #c);     \
            exit(1);                                                    \
        }                                                               \
    } while (0)

// As in vulkan_core.h.
constexpr uint32_t VK_ACCESS_SHADER_READ_BIT = 0x20;
constexpr uint32_t VK_ACCESS_SHADER_WRITE_BIT = 0x40;
constexpr uint32_t VK_ACCESS_TRANSFER_READ_BIT = 0x800;
constexpr uint32_t VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT = 0x1;
constexpr uint32_t VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT = 0x800;
constexpr uint32_t VK_PIPELINE_STAGE_TRANSFER_BIT = 0x1000;

namespace ncnn {

class VulkanDevice {};

struct VkBufferMemory {
    /** The block it lies in. */
    int buffer;
    size_t offset, capacity;
    mutable uint32_t access_flags, stage_flags;
    int refcount;
};

struct VkImageMemory {
    size_t bind_capacity;
};

class VkBlobAllocator {
public:
    explicit VkBlobAllocator(const VulkanDevice*) {}

    virtual ~VkBlobAllocator() { VkBlobAllocator::clear(); }

    virtual void clear() {
        for (const Block& b : blocks) FAKE_CHECK(!b.out);
        blocks.clear();
    }

    virtual VkBufferMemory* fastMalloc(size_t size) {
        size_t i = 0;
        while (i < blocks.size() && (blocks[i].out || blocks[i].size < size)) i++;
        if (i == blocks.size()) {
            if (held() + size > most) return nullptr;
            blocks.push_back({size, next++, false});
        }
        blocks[i].out = true;
        return new VkBufferMemory{blocks[i].id, 0, size, 0, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0};
    }

    virtual void fastFree(VkBufferMemory* m) {
        for (Block& b : blocks) {
            if (b.id != m->buffer) continue;
            FAKE_CHECK(b.out);
            b.out = false;
            delete m;
            return;
        }
        FAKE_CHECK(!"a buffer of the pool");
    }

    virtual VkImageMemory* fastMalloc(int w, int h, int c, size_t elemsize, int) { return new VkImageMemory{(size_t) w * h * c * elemsize}; }

    virtual void fastFree(VkImageMemory* m) { delete m; }

    /** The bytes the pool holds, handed out or kept. */
    size_t held() const {
        size_t sum = 0;
        for (const Block& b : blocks) sum += b.size;
        return sum;
    }

    /** The bytes the GPU has. */
    size_t most = SIZE_MAX;

private:
    struct Block {
        size_t size;
        int id;
        bool out;
    };

    std::vector<Block> blocks;
    int next = 0;
};

}  // namespace ncnn
