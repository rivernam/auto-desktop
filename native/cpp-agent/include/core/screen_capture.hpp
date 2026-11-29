#pragma once

#include "core/agent.hpp"
#include <memory>
#include <thread>

namespace desktop {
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
    std::string window;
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

struct ScreenCaptureDriver {
    std::string backend;
    bool available = false;
    std::vector<std::string> formats;
    std::function<Json()> monitors;
    std::function<ScreenFrame(const ScreenTarget&)> capture;
    std::function<std::vector<std::uint8_t>(ScreenFrame, const std::string&, int)> encode;
    std::function<void(const std::string&)> validateWindow;
};
const char* screenOperation(const Json& request);

class ScreenCaptureSession {
public:
    ScreenCaptureSession(bool desktop, bool window, AllowedProcess allowed, ScreenCaptureDriver driver);
    ~ScreenCaptureSession();
    Json capabilities() const;
    Json handle(const Json& request, std::string_view op);

private:
    Json execute(const Json& request, std::string_view op);
    Json read(const Json& request);
    void requireCapture(const std::string& id) const;
    void submit(std::function<void()> work);
    struct Worker;
    template<class Work> auto run(int timeoutMs, Work work) -> decltype(work(Clock::time_point{}));

    bool desktop_;
    bool window_;
    AllowedProcess allowed_;
    ScreenCaptureDriver driver_;
    std::shared_ptr<Worker> worker_;
    std::thread thread_;
    std::vector<std::uint8_t> payload_;
    std::string captureId_;
    std::uint64_t generation_ = 0;
    Clock::time_point expires_{};
};
}
