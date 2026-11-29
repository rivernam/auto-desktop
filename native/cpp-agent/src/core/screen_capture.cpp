#include "core/screen_capture.hpp"

#include <algorithm>
#include <condition_variable>
#include <climits>
#include <future>
#include <thread>

namespace desktop {
namespace {
// Base64 plus the JSON envelope must fit the shared 64 KiB NDJSON frame limit.
constexpr int chunkBytes = 45 * 1024;
static_assert(chunkBytes / 3 * 4 + 1024 < frameLimit);
constexpr int retentionMs = 60000;
const char* operations[] = {"captureScreen", "readCapture", "releaseCapture", "listCaptureMonitors"};

Error invalid() { return {"INVALID_REQUEST", "Invalid capture request fields."}; }
Error denied() { return {"PERMISSION_DENIED", "Capture scope was not enabled."}; }
Error timeout() { return {"TIMEOUT", "The capture deadline expired."}; }

std::string text(const Json& request, const char* name) {
    const auto field = request.find(name);
    if (field == request.end() || !field->is_string()) throw invalid();
    const auto& val = field->get_ref<const std::string&>();
    if (val.size() > 128 || val.find('\0') != std::string::npos ||
        val.find_first_not_of(" \t\r\n\v\f") == std::string::npos) throw invalid();
    return val;
}

void fields(const Json& request, std::initializer_list<std::string_view> common,
            std::initializer_list<std::string_view> target = {}) {
    for (auto it = request.begin(); it != request.end(); ++it) {
        const std::string_view name = it.key();
        if (name != "id" && name != "op" && std::find(common.begin(), common.end(), name) == common.end()
            && std::find(target.begin(), target.end(), name) == target.end()) throw invalid();
    }
}

int integer(const Json& request, const char* name, int min, int max) {
    const auto field = request.find(name);
    if (field == request.end() || !field->is_number_integer()) throw invalid();
    if (field->is_number_unsigned() && field->get<std::uint64_t>() > static_cast<std::uint64_t>(max)) throw invalid();
    const auto val = field->get<std::int64_t>();
    if (val < min || val > max) throw invalid();
    return static_cast<int>(val);
}

std::string base64(const std::uint8_t* bytes, std::size_t size) {
    const char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve((size + 2) / 3 * 4);
    for (std::size_t i = 0; i < size; i += 3) {
        const auto left = size - i;
        const unsigned packed = (static_cast<unsigned>(bytes[i]) << 16)
            | (left > 1 ? static_cast<unsigned>(bytes[i + 1]) << 8 : 0)
            | (left > 2 ? bytes[i + 2] : 0);
        out += alphabet[packed >> 18];
        out += alphabet[(packed >> 12) & 63];
        out += left > 1 ? alphabet[(packed >> 6) & 63] : '=';
        out += left > 2 ? alphabet[packed & 63] : '=';
    }
    return out;
}
struct Completed {
    ScreenRect bounds;
    std::vector<std::uint8_t> data;
    Clock::duration capture, encode;
};
}

const char* screenOperation(const Json& request) {
    const auto field = request.find("op");
    if (field == request.end() || !field->is_string()) return nullptr;
    for (const char* name : operations) if (*field == name) return name;
    return nullptr;
}

struct ScreenCaptureSession::Worker {
    std::mutex mutex;
    std::condition_variable ready;
    std::function<void()> work;
    bool active = false;
    bool closing = false;
};

ScreenCaptureSession::ScreenCaptureSession(bool desktop, bool window, AllowedProcess allowed, ScreenCaptureDriver driver)
    : desktop_(desktop), window_(window), allowed_(std::move(allowed)), driver_(std::move(driver)),
      worker_(std::make_shared<Worker>()) {}

ScreenCaptureSession::~ScreenCaptureSession() {
    if (!thread_.joinable()) return;
    bool active;
    {
        const std::lock_guard<std::mutex> lock(worker_->mutex);
        worker_->closing = true;
        if (worker_->work) {
            worker_->work = {};
            worker_->active = false;
        }
        active = worker_->active;
    }
    worker_->ready.notify_one();
    if (active) thread_.detach();
    else thread_.join();
}

void ScreenCaptureSession::submit(std::function<void()> work) {
    const std::lock_guard<std::mutex> lock(worker_->mutex);
    if (worker_->active) throw Error{"CAPTURE_BUSY", "The previous capture is still ending."};
    if (!thread_.joinable()) thread_ = std::thread([worker = worker_] {
        for (;;) {
            std::function<void()> next;
            {
                std::unique_lock<std::mutex> lock(worker->mutex);
                worker->ready.wait(lock, [&] { return worker->closing || worker->work; });
                if (worker->closing) return;
                next = std::move(worker->work);
                worker->work = {};
            }
            next();
        }
    });
    worker_->active = true;
    worker_->work = std::move(work);
    worker_->ready.notify_one();
}

Json ScreenCaptureSession::capabilities() const {
    Json scopes = Json::array();
    if (driver_.available && desktop_) for (const char* scope : {"desktop", "monitor", "region"}) scopes.push_back(scope);
    if (driver_.available && desktop_ && window_) scopes.push_back("window");
    return {{"backend", driver_.backend}, {"available", driver_.available}, {"maxPixels", screenMaxPixels}, {"maxBytes", screenMaxBytes},
            {"chunkBytes", chunkBytes}, {"retentionMs", retentionMs}, {"allowedScopes", std::move(scopes)},
            {"formats", driver_.formats}};
}

Json ScreenCaptureSession::handle(const Json& request, std::string_view op) {
    auto id = requestId(request);
    try {
        if (id.is_null()) throw invalid();
        return {{"id", id}, {"ok", true}, {"result", execute(request, op)}};
    } catch (const Error& error) {
        return failure(id, error);
    } catch (const std::exception&) {
        return failure(id, {"CAPTURE_FAILED", "Screen capture could not complete."});
    }
}

Json ScreenCaptureSession::execute(const Json& request, std::string_view op) {
    if (!payload_.empty() && Clock::now() >= expires_) std::vector<std::uint8_t>().swap(payload_);
    if (op == "readCapture") {
        fields(request, {"captureId", "offset"});
        return read(request);
    }
    if (op == "releaseCapture") {
        fields(request, {"captureId"});
        const auto id = text(request, "captureId");
        requireCapture(id);
        std::vector<std::uint8_t>().swap(payload_);
        return {{"captureId", id}, {"released", true}};
    }
    const auto limit = request.contains("timeoutMs") ? integer(request, "timeoutMs", 1, 10000) : 5000;
    if (op == "listCaptureMonitors") {
        fields(request, {"timeoutMs"});
        if (!desktop_) throw denied();
        if (!driver_.available || !driver_.monitors) throw Error{"CAPTURE_UNAVAILABLE", "Screen capture is unavailable."};
        return run(limit, [monitors = driver_.monitors](Clock::time_point) { return monitors(); });
    }

    ScreenTarget target;
    auto& scope = target.scope;
    scope = text(request, "scope");
    const auto format = request.contains("format") ? text(request, "format") : "png";
    if (format != "bgrx" && format != "png" && format != "jpeg") throw invalid();
    const bool qualityGiven = request.contains("quality");
    const int quality = qualityGiven ? integer(request, "quality", 1, 100) : 90;
    if (qualityGiven && format != "jpeg") throw invalid();
    const std::initializer_list<std::string_view> common{"scope", "format", "quality", "timeoutMs"};
    if (scope == "monitor") {
        fields(request, common, {"monitorId"});
        target.monitor = text(request, "monitorId");
    } else if (scope == "window") {
        fields(request, common, {"processId", "windowId"});
        target.pid = integer(request, "processId", 1, INT_MAX);
        target.window = text(request, "windowId");
        if (driver_.validateWindow) driver_.validateWindow(target.window);
        target.allowed = allowed_;
    } else if (scope == "region") {
        fields(request, common, {"x", "y", "width", "height"});
        const auto x = integer(request, "x", INT_MIN, INT_MAX);
        const auto y = integer(request, "y", INT_MIN, INT_MAX);
        const auto width = integer(request, "width", 1, INT_MAX);
        const auto height = integer(request, "height", 1, INT_MAX);
        if (static_cast<std::uint64_t>(width) * height > screenMaxPixels ||
            static_cast<std::int64_t>(x) + width > INT_MAX || static_cast<std::int64_t>(y) + height > INT_MAX)
            throw Error{"CAPTURE_TOO_LARGE", "The region exceeds capture limits."};
        target.region = {x, y, x + width, y + height};
    } else if (scope != "desktop") {
        throw invalid();
    } else {
        fields(request, common);
    }
    if (!desktop_ || (scope == "window" && !window_)) throw denied();
    if (!driver_.available || !driver_.capture ||
        std::find(driver_.formats.begin(), driver_.formats.end(), format) == driver_.formats.end())
        throw Error{"CAPTURE_UNAVAILABLE", "Screen capture or the requested format is unavailable."};
    auto image = run(limit, [target = std::move(target), format, quality, capture = driver_.capture,
                             encode = driver_.encode](Clock::time_point deadline) {
        const auto start = Clock::now();
        auto pixels = capture(target);
        const auto captured = Clock::now();
        if (captured >= deadline) throw timeout();
        const auto bounds = pixels.bounds;
        auto data = format == "bgrx" ? std::move(pixels.pixels) : encode(std::move(pixels), format, quality);
        return Completed{bounds, std::move(data), captured - start, Clock::now() - captured};
    });
    captureId_ = std::to_string(++generation_);
    payload_ = std::move(image.data);
    expires_ = Clock::now() + std::chrono::milliseconds(retentionMs);
    const auto& rect = image.bounds;
    using Micros = std::chrono::microseconds;
    Json result{{"x", rect.left}, {"y", rect.top}, {"width", rect.width()}, {"height", rect.height()},
                {"format", format}, {"captureId", captureId_}, {"bytes", payload_.size()},
                {"chunkBytes", chunkBytes}, {"captureMicros", std::chrono::duration_cast<Micros>(image.capture).count()},
                {"encodeMicros", std::chrono::duration_cast<Micros>(image.encode).count()}};
    if (format == "bgrx") result["stride"] = rect.width() * 4;
    return result;
}

void ScreenCaptureSession::requireCapture(const std::string& id) const {
    if (payload_.empty() || id != captureId_) throw Error{"CAPTURE_NOT_FOUND", "Capture is absent or expired."};
}

Json ScreenCaptureSession::read(const Json& request) {
    const auto id = text(request, "captureId");
    const auto offset = static_cast<std::size_t>(integer(request, "offset", 0, static_cast<int>(screenMaxBytes)));
    requireCapture(id);
    if (offset >= payload_.size()) throw invalid();
    const auto length = std::min<std::size_t>(chunkBytes, payload_.size() - offset);
    const auto end = offset + length;
    return {{"captureId", id}, {"offset", offset}, {"nextOffset", end}, {"eof", end == payload_.size()},
            {"data", base64(payload_.data() + offset, length)}};
}

template<class Work>
auto ScreenCaptureSession::run(int timeoutMs, Work work) -> decltype(work(Clock::time_point{})) {
    const auto deadline = Clock::now() + std::chrono::milliseconds(timeoutMs);
    using Result = decltype(work(deadline));
    auto completion = std::make_shared<std::promise<Result>>();
    auto result = completion->get_future();
    submit([worker = worker_, completion, work = std::move(work), deadline]() mutable {
        const auto idle = [&] {
            const std::lock_guard<std::mutex> lock(worker->mutex);
            worker->active = false;
        };
        try {
            if (Clock::now() >= deadline) throw timeout();
            auto output = work(deadline);
            idle();
            completion->set_value(std::move(output));
        } catch (...) {
            idle();
            completion->set_exception(std::current_exception());
        }
    });    if (result.wait_until(deadline) != std::future_status::ready || Clock::now() >= deadline) throw timeout();
    return result.get();
}
}
