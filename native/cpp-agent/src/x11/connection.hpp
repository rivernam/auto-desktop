#pragma once

#include "x11/platform.hpp"

#include <X11/Xlib.h>
#include <algorithm>
#include <memory>
#include <string>
#include <vector>

namespace desktop::x11 {
class Connection {
public:
    explicit Connection(bool defer = false);
    ~Connection();
    Connection(const Connection&) = delete;
    Connection& operator=(const Connection&) = delete;

    void open();
    explicit operator bool() const { return display_ != nullptr; }
    Display* get() const { return display_; }
    ::Window root() const { return DefaultRootWindow(display_); }
    Atom atom(const char* name) const { return XInternAtom(display_, name, True); }
    bool trustedOwnerAvailable() const;
    int owner(::Window window) const;
    std::vector<::Window> clients() const;
    std::vector<::Window> children(::Window window, ::Window* parent = nullptr) const;
    bool eligible(::Window window, int pid) const;
    std::string title(::Window window) const;
    std::optional<Bounds> bounds(::Window window, bool visible, bool border = false) const;
    std::optional<Bounds> frameBounds(::Window window) const;
    Bounds screen() const;
    bool focused(::Window window) const;
    bool hit(::Window window, const ScreenPoint& point) const;
    bool uncovered(::Window window, const Bounds& area) const;
    void sync() const;

private:
    Display* display_ = nullptr;
};

class ServerGrab {
public:
    explicit ServerGrab(const Connection& connection) : display_(connection.get()) { XGrabServer(display_); }
    ~ServerGrab() { XUngrabServer(display_); XFlush(display_); }
    ServerGrab(const ServerGrab&) = delete;
    ServerGrab& operator=(const ServerGrab&) = delete;
private:
    Display* display_;
};

::Window windowId(std::string_view id);
bool intersects(const Bounds& a, const Bounds& b);
bool encloses(const Bounds& outer, const Bounds& inner);
int takeXError();
std::vector<std::uint8_t> encodeScreen(ScreenFrame frame, const std::string& format, int quality);
}
