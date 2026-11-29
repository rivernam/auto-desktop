#pragma once

#include "core/agent.hpp"
#include <memory>

namespace desktop::windows {
struct ScreenRect {
    int left, top, right, bottom;
    int width() const { return right - left; }
    int height() const { return bottom - top; }
    bool operator==(const ScreenRect& other) const {
        return left == other.left && top == other.top && right == other.right && bottom == other.bottom;
    }
};

struct ScreenTarget {
    std::string scope, monitor;
    std::uint32_t window = 0;
    int pid = 0;
    ScreenRect region{};
    AllowedProcess allowed;
};

struct ScreenFrame {
    ScreenRect bounds;
    std::vector<std::uint8_t> pixels;
};

inline constexpr std::size_t screenMaxPixels = 16 * 1024 * 1024;
inline constexpr std::size_t screenMaxBytes = 4 * screenMaxPixels;

Json captureMonitors();
ScreenFrame capturePixels(const ScreenTarget& target);
std::vector<std::uint8_t> encodeScreen(ScreenFrame frame, const std::string& format, int quality);
const char* screenOperation(const Json& request);

class ScreenCaptureSession {
public:
    ScreenCaptureSession(bool desktop, bool window, AllowedProcess allowed);
    Json capabilities() const;
    Json handle(const Json& request, std::string_view op);

private:
    Json execute(const Json& request, std::string_view op);
    Json read(const Json& request);
    template<class Work> auto run(int timeoutMs, Work work) -> decltype(work(Clock::time_point{}));

    bool desktop_;
    bool window_;
    AllowedProcess allowed_;
    std::shared_ptr<std::atomic<bool>> busy_ = std::make_shared<std::atomic<bool>>(false);
    std::vector<std::uint8_t> payload_;
    std::string captureId_;
    std::uint64_t generation_ = 0;
    Clock::time_point expires_{};
};
}
