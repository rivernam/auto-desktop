#include "windows/screen_capture.hpp"
#include "windows/input_driver.hpp"

#include <Windows.h>
#include <dwmapi.h>
#include <wtsapi32.h>
#include <algorithm>
#include <charconv>
#include <cstring>
#include <optional>

namespace desktop::windows {
namespace {
Error unavailableDesktop() { return {"CAPTURE_UNAVAILABLE", "The interactive input desktop is unavailable."}; }
Error failed() { return {"CAPTURE_FAILED", "A GDI operation failed."}; }
Error changed() { return {"CAPTURE_CHANGED", "Window or display geometry changed during capture."}; }

std::uint32_t windowNumber(const std::string& id) {
    std::uint32_t result = 0;
    const auto end = id.data() + id.size();
    const auto parsed = std::from_chars(id.data(), end, result);
    if (result == 0 || id.front() == '0' || parsed.ec != std::errc{} || parsed.ptr != end)
        throw Error{"INVALID_REQUEST", "Invalid windowId."};
    return result;
}

struct Monitor {
    std::wstring id;
    ScreenRect rect;
    bool primary;
    bool operator==(const Monitor& other) const {
        return id == other.id && rect == other.rect && primary == other.primary;
    }
};

ScreenRect bounds(const RECT& rect) { return {rect.left, rect.top, rect.right, rect.bottom}; }

Json rectJson(const ScreenRect& rect) {
    return {{"x", rect.left}, {"y", rect.top}, {"width", rect.width()}, {"height", rect.height()}};
}

bool inside(const ScreenRect& outer, const ScreenRect& inner) {
    return outer.left <= inner.left && outer.top <= inner.top &&
        outer.right >= inner.right && outer.bottom >= inner.bottom;
}

std::optional<ScreenRect> intersect(const ScreenRect& a, const ScreenRect& b) {
    ScreenRect rect{std::max(a.left, b.left), std::max(a.top, b.top),
                    std::min(a.right, b.right), std::min(a.bottom, b.bottom)};
    if (rect.left >= rect.right || rect.top >= rect.bottom) return {};
    return rect;
}

void requireDesktop() {
    LPWSTR state = nullptr;
    DWORD size = 0;
    if (!WTSQuerySessionInformationW(WTS_CURRENT_SERVER_HANDLE, WTS_CURRENT_SESSION, WTSConnectState, &state, &size))
        throw unavailableDesktop();
    const bool active = state && size >= sizeof(WTS_CONNECTSTATE_CLASS)
        && *reinterpret_cast<WTS_CONNECTSTATE_CLASS*>(state) == WTSActive;
    if (state) WTSFreeMemory(state);
    if (!active || !captureOnInputDesktop()) throw unavailableDesktop();
}

bool prepare() {
    requireDesktop();
    const int awareness = prepareCaptureCoordinates();
    if (!awareness)
        throw Error{"CAPTURE_UNAVAILABLE", "Physical display coordinates could not be ensured."};
    return awareness == 1;
}

BOOL CALLBACK collectMonitor(HMONITOR handle, HDC, LPRECT, LPARAM data) {
    MONITORINFOEXW info{};
    info.cbSize = sizeof(info);
    if (!GetMonitorInfoW(handle, &info)) return FALSE;
    const auto rect = bounds(info.rcMonitor);
    if (rect.left >= rect.right || rect.top >= rect.bottom) return TRUE;
    try {
        auto& monitors = *reinterpret_cast<std::vector<Monitor>*>(data);
        monitors.push_back({info.szDevice, rect, (info.dwFlags & MONITORINFOF_PRIMARY) != 0});
        return TRUE;
    } catch (...) {
        return FALSE;
    }
}

std::vector<Monitor> monitors(bool singleMonitor) {
    std::vector<Monitor> result;
    if (!EnumDisplayMonitors(nullptr, nullptr, collectMonitor, reinterpret_cast<LPARAM>(&result)) || result.empty())
        throw Error{"CAPTURE_UNAVAILABLE", "No active display topology could be read."};
    if (result.size() != static_cast<std::size_t>(GetSystemMetrics(SM_CMONITORS)))
        throw Error{"CAPTURE_UNAVAILABLE", "The display topology includes unverified or mirrored outputs."};
    if (singleMonitor && result.size() != 1)
        throw Error{"CAPTURE_UNAVAILABLE", "Per-monitor DPI awareness is required for this display topology."};
    std::sort(result.begin(), result.end(), [](const auto& a, const auto& b) { return a.id < b.id; });
    return result;
}

ScreenRect virtualBounds(const std::vector<Monitor>& entries) {
    auto result = entries.front().rect;
    for (const auto& monitor : entries) {
        const auto& area = monitor.rect;
        result = {std::min(result.left, area.left), std::min(result.top, area.top),
                  std::max(result.right, area.right), std::max(result.bottom, area.bottom)};
    }
    return result;
}

bool cloaked(HWND window) {
    DWORD value = 0;
    return SUCCEEDED(DwmGetWindowAttribute(window, 14, &value, sizeof(value))) && value != 0;
}

std::optional<ScreenRect> visibleBounds(HWND window) {
    RECT out{};
    if (SUCCEEDED(DwmGetWindowAttribute(window, DWMWA_EXTENDED_FRAME_BOUNDS, &out, sizeof(out))) ||
        GetWindowRect(window, &out)) return bounds(out);
    return {};
}

ScreenRect windowBounds(const ScreenTarget& target) {
    const auto window = reinterpret_cast<HWND>(static_cast<std::uintptr_t>(windowNumber(target.window)));
    DWORD pid = 0;
    if (!GetWindowThreadProcessId(window, &pid) || pid != static_cast<DWORD>(target.pid) ||
        GetAncestor(window, GA_ROOT) != window)
        throw Error{"WINDOW_NOT_FOUND", "No top-level window with that process and handle exists."};
    if (!target.allowed(target.pid) || !captureIntegrityAllowed(target.pid))
        throw Error{"PERMISSION_DENIED", "The target process is not authorized at this integrity level."};
    DWORD affinity = 0;
    if ((GetWindowDisplayAffinity(window, &affinity) && affinity != WDA_NONE) || !IsWindowVisible(window) ||
        IsIconic(window) || cloaked(window) || (GetWindowLongW(window, GWL_EXSTYLE) & WS_EX_LAYERED))
        throw Error{"CAPTURE_UNAVAILABLE", "The window is hidden, minimized, layered or protected."};
    const auto rect = visibleBounds(window);
    if (!rect) throw changed();
    int count = 0;
    for (HWND above = GetWindow(window, GW_HWNDPREV); above; above = GetWindow(above, GW_HWNDPREV)) {
        if (++count > 4096) throw changed();
        if (!IsWindowVisible(above) || IsIconic(above) || cloaked(above)) continue;
        const auto candidate = visibleBounds(above);
        if (!candidate || intersect(*candidate, *rect))
            throw Error{"CAPTURE_UNAVAILABLE", "The window is obscured or its visibility could not be verified."};
    }
    return *rect;
}

struct DeleteGdi {
    void operator()(HGDIOBJ value) const { DeleteObject(value); }
};

bool covered(const ScreenRect& area, const std::vector<ScreenRect>& patches) {
    const std::unique_ptr<std::remove_pointer_t<HRGN>, DeleteGdi> remaining(
        CreateRectRgn(area.left, area.top, area.right, area.bottom));
    const std::unique_ptr<std::remove_pointer_t<HRGN>, DeleteGdi> monitor(CreateRectRgn(0, 0, 0, 0));
    if (!remaining || !monitor) throw failed();
    for (const auto& patch : patches) {
        if (!SetRectRgn(monitor.get(), patch.left, patch.top, patch.right, patch.bottom)) throw failed();
        const auto result = CombineRgn(remaining.get(), remaining.get(), monitor.get(), RGN_DIFF);
        if (result == ERROR) throw failed();
        if (result == NULLREGION) return true;
    }
    return false;
}

struct CaptureDc {
    HDC screen = GetDC(nullptr);
    HDC memory = screen ? CreateCompatibleDC(screen) : nullptr;
    HBITMAP dib = nullptr;
    HGDIOBJ old = nullptr;

    ~CaptureDc() {
        if (old && old != HGDI_ERROR) SelectObject(memory, old);
        if (memory) DeleteDC(memory);
        if (dib) DeleteObject(dib);
        if (screen) ReleaseDC(nullptr, screen);
    }
};

std::vector<std::uint8_t> grab(const ScreenRect& area, const std::vector<ScreenRect>& patches) {
    CaptureDc dc;
    if (!dc.memory) throw failed();
    BITMAPINFO info{};
    info.bmiHeader.biSize = sizeof(info.bmiHeader);
    info.bmiHeader.biWidth = area.width();
    info.bmiHeader.biHeight = -area.height();
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    void* data = nullptr;
    dc.dib = CreateDIBSection(dc.screen, &info, DIB_RGB_COLORS, &data, nullptr, 0);
    if (!dc.dib || !data) throw failed();
    dc.old = SelectObject(dc.memory, dc.dib);
    if (!dc.old || dc.old == HGDI_ERROR) throw failed();
    const auto length = static_cast<std::size_t>(area.width()) * area.height() * 4;
    std::memset(data, 0, length);
    for (const auto& patch : patches)
        if (!BitBlt(dc.memory, patch.left - area.left, patch.top - area.top, patch.width(), patch.height(),
                    dc.screen, patch.left, patch.top, SRCCOPY | CAPTUREBLT)) throw failed();
    if (!GdiFlush()) throw failed();
    const auto bytes = static_cast<const std::uint8_t*>(data);
    return {bytes, bytes + length};
}
}

Json captureMonitors() {
    const auto entries = monitors(prepare());
    Json result{{"virtualBounds", rectJson(virtualBounds(entries))}, {"monitors", Json::array()}};
    for (const auto& entry : entries) {
        auto row = rectJson(entry.rect);
        const auto length = static_cast<int>(entry.id.size());
        const int bytes = WideCharToMultiByte(CP_UTF8, 0, entry.id.data(), length, nullptr, 0, nullptr, nullptr);
        if (bytes == 0) throw failed();
        std::string id(bytes, '\0');
        if (WideCharToMultiByte(CP_UTF8, 0, entry.id.data(), length, id.data(), bytes, nullptr, nullptr) != bytes)
            throw failed();
        row["monitorId"] = std::move(id);
        row["primary"] = entry.primary;
        result["monitors"].push_back(std::move(row));
    }
    requireDesktop();
    return result;
}

ScreenFrame capturePixels(const ScreenTarget& target) {
    if (target.pid && !target.allowed(target.pid))
        throw Error{"PERMISSION_DENIED", "The window process must be allowed."};
    const bool singleMonitor = prepare();
    const auto entries = monitors(singleMonitor);
    const auto full = virtualBounds(entries);
    auto area = full;
    if (target.scope == "monitor") {
        const auto size = static_cast<int>(target.monitor.size());
        const int units = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, target.monitor.data(), size, nullptr, 0);
        if (units == 0 || target.monitor.find('\0') != std::string::npos)
            throw Error{"INVALID_REQUEST", "Invalid monitorId."};
        std::wstring id(units, L'\0');
        if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, target.monitor.data(), size, id.data(), units) != units)
            throw failed();
        const auto monitor = std::find_if(entries.begin(), entries.end(), [&id](const auto& entry) {
            return _wcsicmp(entry.id.c_str(), id.c_str()) == 0;
        });
        if (monitor == entries.end()) throw Error{"MONITOR_NOT_FOUND", "The monitor is no longer available."};
        area = monitor->rect;
    } else if (target.pid) {
        area = windowBounds(target);
    } else if (target.scope == "region") {
        area = target.region;
    }
    const auto width = static_cast<std::int64_t>(area.right) - area.left;
    const auto height = static_cast<std::int64_t>(area.bottom) - area.top;
    const auto limit = static_cast<std::int64_t>(screenMaxPixels);
    if (width <= 0 || height <= 0 || width > limit || height > limit || width * height > limit)
        throw Error{"CAPTURE_TOO_LARGE", "The capture exceeds its pixel limit."};
    if (!inside(full, area)) throw Error{"CAPTURE_UNAVAILABLE", "The rectangle extends outside the desktop."};
    std::vector<ScreenRect> patches;
    for (const auto& monitor : entries)
        if (const auto patch = intersect(area, monitor.rect)) patches.push_back(*patch);
    if (patches.empty() || (target.pid && !covered(area, patches)))
        throw Error{"CAPTURE_UNAVAILABLE", "The target has unavailable display pixels."};
    auto pixels = grab(area, patches);
    requireDesktop();
    if (entries != monitors(singleMonitor) || (target.pid && !(area == windowBounds(target)))) throw changed();
    for (std::size_t i = 3; i < pixels.size(); i += 4) pixels[i] = 0;
    return {area, std::move(pixels)};
}

ScreenCaptureDriver makeScreenCaptureDriver() {
    return {"gdi", true, {"png", "jpeg", "bgrx"}, captureMonitors, capturePixels, encodeScreen,
            [](const std::string& id) { windowNumber(id); }};
}
}
