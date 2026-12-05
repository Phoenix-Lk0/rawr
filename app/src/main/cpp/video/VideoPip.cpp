#include "video/VideoPip.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <stdexcept>

#include "video_pip_nv12.h"
#include "video_pip_p010.h"
#include "vulkan/HostMemory.h"

namespace rawrcam::video {
namespace {
constexpr const char* kTag = "RawrNativeVideo";
constexpr int kMaxSide = 1280;  // front frames are 640x480; anything larger is refused

void check(VkResult r, const char* what) {
    if (r != VK_SUCCESS) throw std::runtime_error(std::string("pip ") + what + " failed: " + std::to_string(r));
}

struct Store {
    std::mutex mutex;
    std::vector<uint32_t> pixels;  // RGBA8, sensor orientation
    int width = 0, height = 0;
    int recordingRotation = 90, frontRotation = 270;
    bool mirror = true;
    int layout = 0;
};
Store& store() {
    static Store s;
    return s;
}
std::atomic<bool> gEnabled{false};

uint8_t clamp8(int v) { return static_cast<uint8_t>(v < 0 ? 0 : v > 255 ? 255 : v); }
}  // namespace

namespace pip {
void setEnabled(bool enabled) noexcept {
    gEnabled.store(enabled, std::memory_order_relaxed);
    if (!enabled) {
        std::lock_guard<std::mutex> lock(store().mutex);
        store().width = store().height = 0;
    }
}
bool enabled() noexcept { return gEnabled.load(std::memory_order_relaxed); }

void setFrame(const uint8_t* y, const uint8_t* u, const uint8_t* v, int width, int height, int yRowStride,
              int uvRowStride, int uvPixelStride) noexcept {
    if (!enabled() || !y || !u || !v || width <= 1 || height <= 1 || width > kMaxSide || height > kMaxSide) return;
    // JFIF (BT.601 full range) to sRGB, fixed point; done outside the lock.
    thread_local std::vector<uint32_t> rgba;
    rgba.resize(size_t(width) * size_t(height));
    for (int row = 0; row < height; ++row) {
        const uint8_t* yr = y + size_t(row) * size_t(yRowStride);
        const uint8_t* ur = u + size_t(row / 2) * size_t(uvRowStride);
        const uint8_t* vr = v + size_t(row / 2) * size_t(uvRowStride);
        uint32_t* out = rgba.data() + size_t(row) * size_t(width);
        for (int col = 0; col < width; ++col) {
            const int yy = yr[col];
            const int cb = ur[size_t(col / 2) * size_t(uvPixelStride)] - 128;
            const int cr = vr[size_t(col / 2) * size_t(uvPixelStride)] - 128;
            const uint8_t r = clamp8(yy + ((91881 * cr) >> 16));
            const uint8_t g = clamp8(yy - ((22554 * cb + 46802 * cr) >> 16));
            const uint8_t b = clamp8(yy + ((116130 * cb) >> 16));
            out[col] = uint32_t(r) | (uint32_t(g) << 8) | (uint32_t(b) << 16) | 0xFF000000u;
        }
    }
    std::lock_guard<std::mutex> lock(store().mutex);
    store().pixels.swap(rgba);
    store().width = width;
    store().height = height;
}

void setGeometry(int recordingRotation, int frontRotation, bool mirror) noexcept {
    std::lock_guard<std::mutex> lock(store().mutex);
    store().recordingRotation = ((recordingRotation % 360) + 360) % 360;
    store().frontRotation = ((frontRotation % 360) + 360) % 360;
    store().mirror = mirror;
}
void setLayout(int layout) noexcept {
    std::lock_guard<std::mutex> lock(store().mutex);
    store().layout = layout == 1 ? 1 : 0;
}
}  // namespace pip

VideoPip::VideoPip(VkPhysicalDevice physical, VkDevice device, bool tenBit, uint32_t images)
    : physical_(physical), device_(device) {
    try {
        std::array<VkDescriptorSetLayoutBinding, 2> bindings{};
        bindings[0] = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};  // encoder
        bindings[1] = {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};  // front
        VkDescriptorSetLayoutCreateInfo setInfo{};
        setInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        setInfo.bindingCount = uint32_t(bindings.size());
        setInfo.pBindings = bindings.data();
        check(vkCreateDescriptorSetLayout(device_, &setInfo, nullptr, &setLayout_), "set layout");
        VkPushConstantRange push{VK_SHADER_STAGE_COMPUTE_BIT, 0, 28 * sizeof(uint32_t)};
        VkPipelineLayoutCreateInfo layoutInfo{};
        layoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        layoutInfo.setLayoutCount = 1;
        layoutInfo.pSetLayouts = &setLayout_;
        layoutInfo.pushConstantRangeCount = 1;
        layoutInfo.pPushConstantRanges = &push;
        check(vkCreatePipelineLayout(device_, &layoutInfo, nullptr, &layout_), "pipeline layout");
        VkShaderModuleCreateInfo shaderInfo{};
        shaderInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        shaderInfo.codeSize = tenBit ? video_pip_p010_spv_size : video_pip_nv12_spv_size;
        shaderInfo.pCode = reinterpret_cast<const uint32_t*>(tenBit ? video_pip_p010_spv : video_pip_nv12_spv);
        VkShaderModule module = VK_NULL_HANDLE;
        check(vkCreateShaderModule(device_, &shaderInfo, nullptr, &module), "shader");
        VkComputePipelineCreateInfo pipelineInfo{};
        pipelineInfo.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        pipelineInfo.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        pipelineInfo.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        pipelineInfo.stage.module = module;
        pipelineInfo.stage.pName = "main";
        pipelineInfo.layout = layout_;
        const VkResult made = vkCreateComputePipelines(device_, VK_NULL_HANDLE, 1, &pipelineInfo, nullptr, &pipeline_);
        vkDestroyShaderModule(device_, module, nullptr);
        check(made, "pipeline");
        std::array<VkDescriptorPoolSize, 1> sizes{{{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 2 * images}}};
        VkDescriptorPoolCreateInfo poolInfo{};
        poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        poolInfo.maxSets = images;
        poolInfo.poolSizeCount = uint32_t(sizes.size());
        poolInfo.pPoolSizes = sizes.data();
        check(vkCreateDescriptorPool(device_, &poolInfo, nullptr, &pool_), "pool");
        std::vector<VkDescriptorSetLayout> layouts(images, setLayout_);
        sets_.resize(images);
        VkDescriptorSetAllocateInfo allocInfo{};
        allocInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        allocInfo.descriptorPool = pool_;
        allocInfo.descriptorSetCount = images;
        allocInfo.pSetLayouts = layouts.data();
        check(vkAllocateDescriptorSets(device_, &allocInfo, sets_.data()), "sets");
        frames_.resize(images);
        for (auto& frame : frames_) {
            VkBufferCreateInfo info{};
            info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
            info.size = VkDeviceSize(kMaxSide) * kMaxSide * 4u;
            info.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
            info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            check(vkCreateBuffer(device_, &info, nullptr, &frame.buffer), "frame buffer");
            VkMemoryRequirements req{};
            vkGetBufferMemoryRequirements(device_, frame.buffer, &req);
            VkMemoryAllocateInfo alloc{};
            alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
            alloc.allocationSize = req.size;
            alloc.memoryTypeIndex = rawrcam::vulkan::findCoherentHostMemoryType(physical_, req.memoryTypeBits);
            check(vkAllocateMemory(device_, &alloc, nullptr, &frame.memory), "frame memory");
            check(vkBindBufferMemory(device_, frame.buffer, frame.memory, 0), "frame bind");
            check(vkMapMemory(device_, frame.memory, 0, VK_WHOLE_SIZE, 0, &frame.mapped), "frame map");
        }
    } catch (...) {
        destroy();
        throw;
    }
}

VideoPip::~VideoPip() { destroy(); }

void VideoPip::destroy() noexcept {
    for (auto& frame : frames_) {
        if (frame.mapped) vkUnmapMemory(device_, frame.memory);
        if (frame.buffer) vkDestroyBuffer(device_, frame.buffer, nullptr);
        if (frame.memory) vkFreeMemory(device_, frame.memory, nullptr);
        frame = {};
    }
    frames_.clear();
    if (pipeline_) vkDestroyPipeline(device_, pipeline_, nullptr);
    if (layout_) vkDestroyPipelineLayout(device_, layout_, nullptr);
    if (pool_) vkDestroyDescriptorPool(device_, pool_, nullptr);
    if (setLayout_) vkDestroyDescriptorSetLayout(device_, setLayout_, nullptr);
    pipeline_ = VK_NULL_HANDLE;
    layout_ = VK_NULL_HANDLE;
    pool_ = VK_NULL_HANDLE;
    setLayout_ = VK_NULL_HANDLE;
    sets_.clear();
}

bool VideoPip::record(VkCommandBuffer command, uint32_t imageIndex, uint32_t width, uint32_t height,
                      const Target& target, uint32_t outputGamut, uint32_t outputTransfer) {
    if (!pip::enabled() || imageIndex >= frames_.size() || !target.buffer || width < 8 || height < 8) return false;
    int frontW = 0, frontH = 0, rotation = 90, frontRotation = 270, layout = 0;
    bool mirror = true;
    {
        std::lock_guard<std::mutex> lock(store().mutex);
        frontW = store().width;
        frontH = store().height;
        if (frontW <= 1 || frontH <= 1 || store().pixels.size() < size_t(frontW) * size_t(frontH)) return false;
        std::memcpy(frames_[imageIndex].mapped, store().pixels.data(), size_t(frontW) * size_t(frontH) * 4u);
        rotation = store().recordingRotation;
        frontRotation = store().frontRotation;
        mirror = store().mirror;
        layout = store().layout;
    }
    const float W = float(width), H = float(height);
    const bool turned = rotation == 90 || rotation == 270;
    const float Wd = turned ? H : W, Hd = turned ? W : H;  // the picture as it plays
    const bool frontTurned = frontRotation == 90 || frontRotation == 270;
    const float Wfd = float(frontTurned ? frontH : frontW), Hfd = float(frontTurned ? frontW : frontH);
    const float shortSide = std::min(Wd, Hd);
    float px0 = 0, py0 = 0, pw = 0, ph = 0, radius = 0;
    if (layout == 1) {
        // Dual: the second half along the longer side, edge to edge (FrontPipOverlay places the live view the same).
        if (Hd >= Wd) {
            py0 = std::round(Hd * 0.5f);
            pw = Wd;
            ph = Hd - py0;
        } else {
            px0 = std::round(Wd * 0.5f);
            pw = Wd - px0;
            ph = Hd;
        }
    } else {
        // The box: its longer side 40% of the picture's shorter one, top right (the scopes step aside in PIP/DUAL).
        const float longest = std::round(0.40f * shortSide);
        pw = Wfd >= Hfd ? longest : std::round(longest * Wfd / Hfd);
        ph = Wfd >= Hfd ? std::round(longest * Hfd / Wfd) : longest;
        py0 = std::round(0.035f * shortSide);
        px0 = Wd - py0 - pw;
        radius = std::round(0.08f * std::min(pw, ph));
    }
    // The front frame fills the area: cropped about its centre where the shapes differ (dual).
    float cropX = 1.0f, cropY = 1.0f;
    if (pw / ph > Wfd / Hfd) cropY = (Wfd / Hfd) / (pw / ph);
    else cropX = (pw / ph) / (Wfd / Hfd);
    // The box's corners in the stored (sensor-turned) frame: inverse of the shader's stored->played mapping.
    auto stored = [&](float dx, float dy) -> std::array<float, 2> {
        switch (rotation) {
            case 90: return {dy, H - dx};
            case 180: return {W - dx, H - dy};
            case 270: return {W - dy, dx};
            default: return {dx, dy};
        }
    };
    float minX = W, minY = H, maxX = 0, maxY = 0;
    for (float dx : {px0, px0 + pw})
        for (float dy : {py0, py0 + ph}) {
            const auto p = stored(dx, dy);
            minX = std::min(minX, p[0]);
            maxX = std::max(maxX, p[0]);
            minY = std::min(minY, p[1]);
            maxY = std::max(maxY, p[1]);
        }
    const uint32_t ox = uint32_t(std::clamp(std::floor(minX), 0.0f, W)) & ~3u;
    const uint32_t oy = uint32_t(std::clamp(std::floor(minY), 0.0f, H)) & ~1u;
    const uint32_t ex = std::min(width, (uint32_t(std::ceil(std::min(maxX, W))) + 3u) & ~3u);
    const uint32_t ey = std::min(height, (uint32_t(std::ceil(std::min(maxY, H))) + 1u) & ~1u);
    if (ex <= ox || ey <= oy) return false;
    const uint32_t blocksX = (ex - ox) / 4u, blocksY = (ey - oy) / 2u;

    VkDescriptorBufferInfo encoderInfo{target.buffer, 0, VK_WHOLE_SIZE};
    VkDescriptorBufferInfo frameInfo{frames_[imageIndex].buffer, 0, VK_WHOLE_SIZE};
    std::array<VkWriteDescriptorSet, 2> writes{};
    for (uint32_t i = 0; i < 2; ++i) {
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = sets_[imageIndex];
        writes[i].dstBinding = i;
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[i].pBufferInfo = i == 0 ? &encoderInfo : &frameInfo;
    }
    vkUpdateDescriptorSets(device_, uint32_t(writes.size()), writes.data(), 0, nullptr);

    // The main frame's Y'CbCr is in the buffer: read and rewrite the box.
    VkBufferMemoryBarrier written{};
    written.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
    written.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    written.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    written.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    written.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    written.buffer = target.buffer;
    written.size = VK_WHOLE_SIZE;
    VkBufferMemoryBarrier uploaded{};
    uploaded.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
    uploaded.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
    uploaded.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    uploaded.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    uploaded.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    uploaded.buffer = frames_[imageIndex].buffer;
    uploaded.size = VK_WHOLE_SIZE;
    const std::array<VkBufferMemoryBarrier, 2> barriers{written, uploaded};
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
                         VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, uint32_t(barriers.size()),
                         barriers.data(), 0, nullptr);

    struct Push {
        uint32_t width, height, originX, originY, blocksX, blocksY, rotation, frontRotation;
        uint32_t frontW, frontH, mirror, outGamut, outTransfer, yOffsetWords, yStrideWords, cOffsetWords;
        uint32_t cStrideWords, swapUV, pad0, pad1;
        float boxX, boxY, boxW, boxH, radius, pad2, pad3, pad4;
    } push{width, height, ox, oy, blocksX, blocksY, uint32_t(rotation), uint32_t(frontRotation),
           uint32_t(frontW), uint32_t(frontH), mirror ? 1u : 0u, outputGamut, outputTransfer, target.yOffsetWords,
           target.yStrideWords, target.cOffsetWords, target.cStrideWords, target.swapUV, 0, 0,
           px0, py0, pw, ph, radius, cropX, cropY, 0};
    static_assert(sizeof(Push) == 28 * sizeof(uint32_t), "pip push constants");
    vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline_);
    vkCmdBindDescriptorSets(command, VK_PIPELINE_BIND_POINT_COMPUTE, layout_, 0, 1, &sets_[imageIndex], 0, nullptr);
    vkCmdPushConstants(command, layout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(push), &push);
    vkCmdDispatch(command, (blocksX + 7u) / 8u, (blocksY + 7u) / 8u, 1);
    if (!logged_) {
        logged_ = true;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "VIDEO_PIP first layout=%d frame=%dx%d rotation=%d front=%d mirror=%d box=%.0f,%.0f %.0fx%.0f "
                            "stored=%u,%u..%u,%u out=%u/%u",
                            layout, frontW, frontH, rotation, frontRotation, mirror ? 1 : 0, double(px0), double(py0),
                            double(pw), double(ph), ox, oy, ex, ey, outputGamut, outputTransfer);
    }
    return true;
}

}  // namespace rawrcam::video
