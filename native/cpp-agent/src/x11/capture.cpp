#include "connection.hpp"

#include <X11/Xutil.h>
#include <X11/extensions/scrnsaver.h>

#include <limits>

namespace desktop::x11 {
namespace {
constexpr const char* monitorId = "x11:screen-0";

bool same(const Bounds& a, const Bounds& b) {
    return a.x == b.x && a.y == b.y && a.width == b.width && a.height == b.height;
}

Error unavailable() { return {"CAPTURE_UNAVAILABLE", "The requested X11 screen surface is unavailable."}; }

void checkSession(const Connection& x) {
    if (!x) throw unavailable();
    XScreenSaverInfo screenSaver{};
    if (!XScreenSaverQueryInfo(x.get(), x.root(), &screenSaver) || screenSaver.state != ScreenSaverOff)
        throw unavailable();
}

Json jsonBounds(const Bounds& box) {
    return {{"x", box.x}, {"y", box.y}, {"width", box.width}, {"height", box.height}};
}

Json list() {
    const Connection x;
    if (!x) throw unavailable();
    const ServerGrab grab(x);
    checkSession(x);
    const auto screen = x.screen();
    auto info = jsonBounds(screen);
    info["monitorId"] = monitorId;
    info["primary"] = true;
    return {{"virtualBounds", jsonBounds(screen)}, {"monitors", Json::array({std::move(info)})}};
}

struct DestroyImage {
    void operator()(XImage* source) const { if (source) XDestroyImage(source); }
};

class Channel {
public:
    explicit Channel(unsigned long mask) : mask_(mask) {
        while (mask && (mask & 1u) == 0) {
            mask >>= 1;
            ++shift_;
        }
        maximum_ = mask;
    }

    std::uint8_t get(unsigned long pixel) const {
        return static_cast<std::uint8_t>((((pixel & mask_) >> shift_) * 255ULL + maximum_ / 2) / maximum_);
    }

private:
    unsigned long mask_, maximum_ = 0;
    unsigned shift_ = 0;
};

std::unique_ptr<XImage, DestroyImage> read(const Connection& x, const ScreenTarget& target, Bounds& bounds) {
    const auto screen = x.screen();
    bounds = screen;
    ::Window window = None;
    if (target.scope == "monitor") {
        if (target.monitor != monitorId) throw Error("MONITOR_NOT_FOUND", "No X11 screen matches the ID.");
    } else if (target.scope == "region") {
        bounds = {target.region.left, target.region.top, target.region.width(), target.region.height()};
    } else if (target.scope == "window") {
        window = windowId(target.window);
        if (!target.allowed(target.pid))
            throw Error("PERMISSION_DENIED", "The X11 window process is not authorized.");
        if (!x.eligible(window, target.pid)) throw Error("WINDOW_NOT_FOUND", "The X11 window is stale.");
        const auto rect = x.bounds(window, true);
        if (!rect || !x.focused(window) || !x.uncovered(window, *rect)) throw unavailable();
        bounds = *rect;
    }
    if (bounds.width <= 0 || bounds.height <= 0 || !encloses(screen, bounds)) throw unavailable();
    if (static_cast<unsigned long long>(bounds.width) * bounds.height > screenMaxPixels)
        throw Error("CAPTURE_TOO_LARGE", "The X11 image exceeds the pixel limit.");
    takeXError();
    std::unique_ptr<XImage, DestroyImage> image(XGetImage(x.get(), x.root(), static_cast<int>(bounds.x),
        static_cast<int>(bounds.y), static_cast<unsigned>(bounds.width), static_cast<unsigned>(bounds.height),
        AllPlanes, ZPixmap));
    x.sync();
    if (!image || takeXError()) throw Error("CAPTURE_FAILED", "XGetImage could not read the requested pixels.");
    if (!same(screen, x.screen())) throw Error("CAPTURE_CHANGED", "The X11 screen resized during capture.");
    checkSession(x);
    if (window && (!target.allowed(target.pid) || x.owner(window) != target.pid))
        throw Error("CAPTURE_CHANGED", "The X11 window changed owner during capture.");
    return image;
}

ScreenFrame capture(const ScreenTarget& target) {
    const Connection x;
    if (!x) throw unavailable();
    Bounds bounds{};
    std::unique_ptr<XImage, DestroyImage> image;
    {
        // Capture the compositor's root, using a short server grab to keep the verified target visible.
        const ServerGrab grab(x);
        checkSession(x);
        image = read(x, target, bounds);
    }
    if (!image->red_mask || !image->green_mask || !image->blue_mask)
        throw unavailable(); // Indexed visual conversion is outside the PoC.
    ScreenFrame frame{
        {static_cast<int>(bounds.x), static_cast<int>(bounds.y), static_cast<int>(bounds.x + bounds.width),
         static_cast<int>(bounds.y + bounds.height)},
        std::vector<std::uint8_t>(static_cast<std::size_t>(bounds.width * bounds.height * 4))
    };
    const Channel red(image->red_mask), green(image->green_mask), blue(image->blue_mask);
    const int pixelBytes = image->bits_per_pixel / 8;
    const bool direct = image->xoffset == 0 && image->bits_per_pixel % 8 == 0 &&
        pixelBytes >= 2 && pixelBytes <= 4 && image->bytes_per_line >= image->width * pixelBytes;
    auto* dest = frame.pixels.data();
    for (int y = 0; y < image->height; ++y) {
        const auto* row = reinterpret_cast<const unsigned char*>(image->data) + y * image->bytes_per_line;
        for (int px = 0; px < image->width; ++px) {
            unsigned long source = 0;
            if (direct) {
                for (int byte = 0; byte < pixelBytes; ++byte) {
                    const int shift = image->byte_order == LSBFirst ? byte : pixelBytes - 1 - byte;
                    source |= static_cast<unsigned long>(row[px * pixelBytes + byte]) << (shift * 8);
                }
            } else source = XGetPixel(image.get(), px, y);
            *dest++ = blue.get(source);
            *dest++ = green.get(source);
            *dest++ = red.get(source);
            *dest++ = 0;
        }
    }
    return frame;
}
}

ScreenCaptureDriver makeCaptureDriver() {
    return {"x11", displayConfigured(), {"png", "jpeg", "bgrx"}, list, capture, encodeScreen, validateWindow};
}
}
