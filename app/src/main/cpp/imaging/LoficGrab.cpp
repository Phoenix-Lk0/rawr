#include "imaging/LoficGrab.h"

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <map>
#include <mutex>

namespace rawrcam::imaging {
namespace {

struct Frame {
    int64_t timestampNs = 0;
    std::vector<uint8_t> bytes;
    uint32_t width = 0, rows = 0;
};
struct Result {
    int64_t timestampNs = 0;
    int32_t iso = 0;
    int64_t exposureNs = 0;
    std::array<float, 3> neutral{0, 0, 0};
};

std::mutex mutex;
std::condition_variable changed;
bool wanting = false;
bool sessionActive = false;
uint32_t viewfinderRows = 0;
std::deque<Frame> longs, shorts;  // a few recent frames of each while a grab is wanted
std::deque<Result> results;       // recent results, always (they arrive about a frame after the RAWs)

constexpr size_t kFrames = 3;
constexpr size_t kResults = 16;

void keep(std::deque<Frame>& list, int64_t timestampNs, const uint8_t* data, size_t bytes, uint32_t width,
          uint32_t rows) {
    Frame f;
    f.timestampNs = timestampNs;
    f.width = width;
    f.rows = rows;
    f.bytes.assign(data, data + bytes);
    list.push_back(std::move(f));
    while (list.size() > kFrames) list.pop_front();
}

}  // namespace

LoficGrab& LoficGrab::instance() {
    static LoficGrab grab;
    return grab;
}

void LoficGrab::request() {
    std::lock_guard<std::mutex> lock(mutex);
    longs.clear();
    shorts.clear();
    wanting = true;
}

void LoficGrab::setActive(bool active) {
    std::lock_guard<std::mutex> lock(mutex);
    sessionActive = active;
    viewfinderRows = 0;
    if (!active) wanting = false;
}

void LoficGrab::noteRows(uint32_t rows) {
    std::lock_guard<std::mutex> lock(mutex);
    if (sessionActive) viewfinderRows = rows;
}

uint32_t LoficGrab::lastRows() const {
    std::lock_guard<std::mutex> lock(mutex);
    return viewfinderRows;
}

namespace {
std::atomic<float> shortHeadroom{0.0f};
std::atomic<int64_t> shortHeadroomAtNs{0};
}  // namespace

void LoficGrab::noteShortHeadroom(float ev, int64_t nowNs) {
    shortHeadroom.store(ev, std::memory_order_relaxed);
    shortHeadroomAtNs.store(nowNs, std::memory_order_relaxed);
}

std::optional<float> LoficGrab::shortHeadroomEv(int64_t nowNs) const {
    const int64_t at = shortHeadroomAtNs.load(std::memory_order_relaxed);
    if (at <= 0 || nowNs - at > 1'500'000'000LL || !active()) return std::nullopt;
    return shortHeadroom.load(std::memory_order_relaxed);
}

float LoficGrab::sampleShortHeadroomEv(const uint8_t* data, size_t rowBytes, uint32_t rows, uint32_t width) {
    // RAW10: 4 pixels in 5 bytes, bytes 0..3 hold each pixel's top 8 bits. Black 64, clip 1023.
    if (!data || rows == 0 || width < 4) return 0.0f;
    uint32_t histogram[256] = {};
    uint32_t count = 0;
    const size_t groups = width / 4u;
    for (uint32_t y = 1; y < rows; y += 12)
        for (size_t g = 0; g < groups; g += 6) {
            const uint8_t* p = data + size_t(y) * rowBytes + g * 5u;
            for (int k = 0; k < 4; ++k) ++histogram[p[k]];
            count += 4;
        }
    if (count == 0) return 0.0f;
    const uint32_t above = std::max<uint32_t>(1u, count / 1000u);  // 99.9th percentile
    uint32_t seen = 0;
    int msb = 255;
    for (; msb > 0; --msb) {
        seen += histogram[msb];
        if (seen >= above) break;
    }
    const float peak = float(msb) * 4.0f + 2.0f;
    return std::max(0.0f, std::log2((1023.0f - 64.0f) / std::max(1.0f, peak - 64.0f)));
}

bool LoficGrab::active() const {
    std::lock_guard<std::mutex> lock(mutex);
    return sessionActive;
}

bool LoficGrab::wanted() const {
    std::lock_guard<std::mutex> lock(mutex);
    return wanting;
}

void LoficGrab::offerLong(int64_t timestampNs, const uint8_t* data, uint32_t width, uint32_t rows) {
    std::lock_guard<std::mutex> lock(mutex);
    if (!wanting || !data) return;
    keep(longs, timestampNs, data, size_t(rows) * width / 4u * 7u, width, rows);
    changed.notify_all();
}

void LoficGrab::offerShort(int64_t timestampNs, const uint8_t* data, uint32_t width, uint32_t rows) {
    std::lock_guard<std::mutex> lock(mutex);
    if (!wanting || !data) return;
    // The Short arrives straight from its reader, the Long only after the CPU upload unpacks it, which can run
    // several frames behind (the debug build's unoptimised native code: "no Long/Short pair" there, never in the
    // optimised builds). So the first Shorts after the request are kept for their Long to catch up; they are
    // replaced only once a newer Long shows that theirs was dropped.
    if (shorts.size() >= kFrames) {
        if (longs.empty() || longs.back().timestampNs <= shorts.back().timestampNs) return;
        shorts.clear();
    }
    keep(shorts, timestampNs, data, size_t(rows) * width / 4u * 5u, width, rows);
    changed.notify_all();
}

void LoficGrab::offerResult(int64_t timestampNs, int32_t iso, int64_t exposureNs, const std::array<float, 3>& neutral) {
    std::lock_guard<std::mutex> lock(mutex);
    results.push_back({timestampNs, iso, exposureNs, neutral});
    while (results.size() > kResults) results.pop_front();
    changed.notify_all();
}

std::optional<LoficPair> LoficGrab::wait(std::chrono::milliseconds timeout) {
    const auto deadline = std::chrono::steady_clock::now() + timeout;
    std::unique_lock<std::mutex> lock(mutex);
    const auto findPair = [&]() -> std::optional<std::pair<size_t, size_t>> {
        for (size_t l = longs.size(); l-- > 0;)
            for (size_t s = 0; s < shorts.size(); ++s)
                if (shorts[s].timestampNs == longs[l].timestampNs) return std::make_pair(l, s);
        return std::nullopt;
    };
    std::optional<std::pair<size_t, size_t>> found;
    changed.wait_until(lock, deadline, [&] { return (found = findPair()).has_value(); });
    if (!found) {
        __android_log_print(ANDROID_LOG_WARN, "RawrLofic",
                            "LOFIC_NO_PAIR longs=%zu [%lld..%lld] shorts=%zu [%lld..%lld]", longs.size(),
                            longs.empty() ? 0LL : (long long)longs.front().timestampNs,
                            longs.empty() ? 0LL : (long long)longs.back().timestampNs, shorts.size(),
                            shorts.empty() ? 0LL : (long long)shorts.front().timestampNs,
                            shorts.empty() ? 0LL : (long long)shorts.back().timestampNs);
        wanting = false;
        longs.clear();
        shorts.clear();
        return std::nullopt;
    }
    LoficPair pair;
    Frame& l = longs[found->first];
    Frame& s = shorts[found->second];
    pair.timestampNs = l.timestampNs;
    pair.width = l.width;
    pair.rows = std::min(l.rows, s.rows);
    pair.longBytes = std::move(l.bytes);
    pair.shortBytes = std::move(s.bytes);
    wanting = false;
    longs.clear();
    shorts.clear();
    // The frame's result follows its RAWs by about a frame: wait for it, up to 500 ms more.
    const auto resultDeadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(500);
    const auto findResult = [&]() -> const Result* {
        for (const auto& r : results)
            if (r.timestampNs == pair.timestampNs) return &r;
        return nullptr;
    };
    const Result* result = nullptr;
    changed.wait_until(lock, resultDeadline, [&] { return (result = findResult()) != nullptr; });
    if (!result && !results.empty()) result = &results.back();  // nearest in time: the latest
    if (result) {
        pair.iso = result->iso;
        pair.exposureNs = result->exposureNs;
        pair.neutral = result->neutral;
        pair.resultMatched = result->timestampNs == pair.timestampNs;
    }
    return pair;
}

}  // namespace rawrcam::imaging
