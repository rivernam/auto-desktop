#include "windows/screen_capture.hpp"

#include <Windows.h>
#include <wincrypt.h>
#include <algorithm>
#include <charconv>
#include <climits>
#include <future>
#include <thread>

namespace desktop::windows {
namespace {
// Base64 plus the JSON envelope must fit the shared 64 KiB NDJSON frame limit.
constexpr int chunkBytes = 45 * 1024;
static_assert(chunkBytes / 3 * 4 + 1024 < frameLimit);
constexpr int retentionMs = 60000;
const char* operations[] = {"captureScreen", "readCapture", "listCaptureMonitors"};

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

std::uint32_t windowNumber(const std::string& id) {
    std::uint32_t result = 0;
    const auto end = id.data() + id.size();
    const auto parsed = std::from_chars(id.data(), end, result);
    if (result == 0 || id.front() == '0' || parsed.ec != std::errc{} || parsed.ptr != end) throw invalid();
    return result;
}

std::string base64(const std::uint8_t* bytes, DWORD size) {
    constexpr DWORD flags = CRYPT_STRING_BASE64 | CRYPT_STRING_NOCRLF;
    DWORD length = 0;
    if (!CryptBinaryToStringA(bytes, size, flags, nullptr, &length))
        throw Error{"CAPTURE_FAILED", "Image chunk could not be encoded."};
    std::string result(length, '\0');
    if (!CryptBinaryToStringA(bytes, size, flags, result.data(), &length))
        throw Error{"CAPTURE_FAILED", "Image chunk could not be encoded."};
    result.resize(length);
    return result;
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

ScreenCaptureSession::ScreenCaptureSession(bool desktop, bool window, AllowedProcess allowed)
    : desktop_(desktop), window_(window), allowed_(std::move(allowed)) {}

Json ScreenCaptureSession::capabilities() const {
    Json scopes = Json::array();
    if (desktop_) for (const char* scope : {"desktop", "monitor", "region"}) scopes.push_back(scope);
    if (desktop_ && window_) scopes.push_back("window");
    return {{"backend", "gdi"}, {"maxPixels", screenMaxPixels}, {"maxBytes", screenMaxBytes},
            {"chunkBytes", chunkBytes}, {"retentionMs", retentionMs}, {"allowedScopes", std::move(scopes)},
            {"formats", Json::array({"png", "jpeg", "bgrx"})}};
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
    const auto limit = request.contains("timeoutMs") ? integer(request, "timeoutMs", 1, 10000) : 5000;
    if (op == "listCaptureMonitors") {
        fields(request, {"timeoutMs"});
        if (!desktop_) throw denied();
        return run(limit, [](Clock::time_point) { return captureMonitors(); });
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
        target.window = windowNumber(text(request, "windowId"));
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
    auto image = run(limit, [target = std::move(target), format, quality](Clock::time_point deadline) {
        const auto start = Clock::now();
        auto pixels = capturePixels(target);
        const auto captured = Clock::now();
        if (captured >= deadline) throw timeout();
        const auto bounds = pixels.bounds;
        auto data = encodeScreen(std::move(pixels), format, quality);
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

Json ScreenCaptureSession::read(const Json& request) {
    const auto id = text(request, "captureId");
    const auto offset = static_cast<std::size_t>(integer(request, "offset", 0, static_cast<int>(screenMaxBytes)));
    if (payload_.empty() || id != captureId_) throw Error{"CAPTURE_NOT_FOUND", "Capture is absent or expired."};
    if (offset >= payload_.size()) throw invalid();
    const auto length = std::min<std::size_t>(chunkBytes, payload_.size() - offset);
    const auto end = offset + length;
    return {{"captureId", id}, {"offset", offset}, {"nextOffset", end}, {"eof", end == payload_.size()},
            {"data", base64(payload_.data() + offset, static_cast<DWORD>(length))}};
}

template<class Work>
auto ScreenCaptureSession::run(int timeoutMs, Work work) -> decltype(work(Clock::time_point{})) {
    const auto deadline = Clock::now() + std::chrono::milliseconds(timeoutMs);
    using Result = decltype(work(deadline));
    std::promise<Result> completion;
    auto result = completion.get_future();
    if (busy_->exchange(true)) throw Error{"CAPTURE_BUSY", "The previous capture is still ending."};
    try {
        std::thread([busy = busy_, completion = std::move(completion), work = std::move(work), deadline]() mutable {
            try {
                auto output = work(deadline);
                busy->store(false);
                completion.set_value(std::move(output));
            } catch (...) {
                busy->store(false);
                completion.set_exception(std::current_exception());
            }
        }).detach();
    } catch (...) {
        busy_->store(false);
        throw;
    }
    if (result.wait_until(deadline) != std::future_status::ready || Clock::now() >= deadline) throw timeout();
    return result.get();
}
}
