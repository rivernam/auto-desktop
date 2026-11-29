#include "connection.hpp"

#include <X11/Xatom.h>
#include <X11/extensions/XRes.h>
#include <sys/stat.h>
#include <strings.h>
#include <unistd.h>

#include <charconv>
#include <cstdlib>
#include <fstream>
#include <limits>
#include <mutex>
#include <sstream>

namespace desktop::x11 {
namespace {
thread_local int xerror = 0;
int saveError(Display*, XErrorEvent* error) {
    xerror = error->error_code;
    return 0;
}

bool localDisplay() {
    const char* display = std::getenv("DISPLAY");
    const char* type = std::getenv("XDG_SESSION_TYPE");
    if (!display || (type && strcasecmp(type, "wayland") == 0)) return false;
    if (std::getenv("WAYLAND_DISPLAY") && (!type || strcasecmp(type, "x11") != 0)) return false;
    std::string_view address(display);
    if (address.compare(0, 5, "unix/") == 0) address.remove_prefix(5);
    else if (address.compare(0, 5, "unix:") == 0) address.remove_prefix(4);
    if (address.empty() || address.front() != ':') return false;
    address.remove_prefix(1);
    const auto dot = address.find('.');
    if (dot != std::string_view::npos && address.substr(dot + 1) != "0") return false;
    const auto number = address.substr(0, dot);
    return !number.empty() && number.find_first_not_of("0123456789") == std::string_view::npos;
}

struct FreeX {
    void operator()(void* pointer) const { if (pointer) XFree(pointer); }
};

struct Property {
    Property(const Connection& c, ::Window window, Atom property, Atom type, long maximum) {
        if (property == None || type == None) return;
        unsigned char* bytes = nullptr;
        unsigned long remaining = 0;
        const int status = XGetWindowProperty(c.get(), window, property, 0, maximum, False, type,
                                             &actual, &format, &count, &remaining, &bytes);
        data.reset(bytes);
        if (status != Success || actual != type || remaining || !data) count = 0;
    }

    std::vector<unsigned long> longs() const {
        if (format != 32 || !count) return {};
        const auto* values = reinterpret_cast<const unsigned long*>(data.get());
        return {values, values + count};
    }

    Atom actual = None;
    int format = 0;
    unsigned long count = 0;
    std::unique_ptr<unsigned char, FreeX> data;
};

bool descendant(const Connection& c, ::Window child, ::Window ancestor) {
    for (int count = 0; count < 64 && child && child != c.root(); ++count) {
        if (child == ancestor) return true;
        ::Window parent = None;
        c.children(child, &parent);
        child = parent;
    }
    return child == ancestor;
}
}

void initialize() {
    static std::once_flag once;
    std::call_once(once, [] {
        XInitThreads();
        XSetErrorHandler(saveError);
    });
}

int takeXError() {
    const int code = xerror;
    xerror = 0;
    return code;
}

std::optional<std::uint64_t> processStart(int pid) {
    if (pid <= 0) return {};
    const auto folder = "/proc/" + std::to_string(pid);
    struct stat info{};
    if (stat(folder.c_str(), &info) != 0 || info.st_uid != geteuid()) return {};
    std::ifstream proc(folder + "/stat");
    std::string line;
    std::getline(proc, line);
    const auto close = line.rfind(')');
    if (close == std::string::npos || close + 2 >= line.size()) return {};
    std::istringstream fields(line.substr(close + 2));
    std::string field;
    for (int index = 3; index < 22; ++index) {
        if (!(fields >> field) || (index == 3 && (field == "Z" || field == "X"))) return {};
    }
    std::uint64_t ticks = 0;
    if (!(fields >> ticks)) return {};
    return ticks;
}

Connection::Connection(bool defer) {
    if (!defer) open();
}

void Connection::open() {
    if (display_) return;
    initialize();
    if (!localDisplay()) return;
    display_ = XOpenDisplay(nullptr);
    if (!display_) return;
    int opcode = 0, events = 0, errors = 0;
    if (XQueryExtension(display_, "XWAYLAND", &opcode, &events, &errors)) {
        XCloseDisplay(display_);
        display_ = nullptr;
    }
}

Connection::~Connection() { if (display_) XCloseDisplay(display_); }

bool displayConfigured() { return localDisplay(); }

void Connection::sync() const { XSync(display_, False); }

bool Connection::trustedOwnerAvailable() const {
    int first = 0, second = 0;
    return XResQueryExtension(display_, &first, &second) && XResQueryVersion(display_, &first, &second)
        && (first > 1 || (first == 1 && second >= 2));
}

int Connection::owner(::Window window) const {
    if (!trustedOwnerAvailable()) return 0;
    XResClientIdSpec spec{window, XRES_CLIENT_ID_PID_MASK};
    long count = 0;
    XResClientIdValue* ids = nullptr;
    // XResQueryClientIds returns a protocol Status (Success == 0).
    const auto status = XResQueryClientIds(display_, 1, &spec, &count, &ids);
    const auto release = [count](XResClientIdValue* data) { if (data) XResClientIdsDestroy(count, data); };
    std::unique_ptr<XResClientIdValue, decltype(release)> owned(ids, release);
    if (status != Success) return 0;
    for (long i = 0; i < count; ++i) {
        if (XResGetClientIdType(&ids[i]) != XRES_CLIENT_ID_PID) continue;
        const auto pid = XResGetClientPid(&ids[i]);
        if (pid > 0 && processStart(pid)) {
            const auto advertised = Property(*this, window, atom("_NET_WM_PID"), XA_CARDINAL, 1).longs();
            if (advertised.size() == 1 && advertised.front() == static_cast<unsigned long>(pid)) return pid;
        }
    }
    return 0;
}

std::vector<::Window> Connection::children(::Window window, ::Window* parent) const {
    ::Window rootWindow = None, parentWindow = None;
    ::Window* handles = nullptr;
    unsigned int count = 0;
    const auto ok = XQueryTree(display_, window, &rootWindow, &parentWindow, &handles, &count);
    std::unique_ptr<::Window, FreeX> storage(handles);
    if (!ok) return {};
    if (parent) *parent = parentWindow;
    return count ? std::vector<::Window>(handles, handles + count) : std::vector<::Window>{};
}

std::vector<::Window> Connection::clients() const {
    const auto list = atom("_NET_CLIENT_LIST");
    if (list != None) {
        auto managed = Property(*this, root(), list, XA_WINDOW, 16384);
        if (managed.actual == XA_WINDOW) return managed.longs();
    }
    return children(root());
}

bool Connection::eligible(::Window window, int pid) const {
    const auto list = clients();
    return window && std::find(list.begin(), list.end(), window) != list.end() && owner(window) == pid;
}

std::string Connection::title(::Window window) const {
    const auto name = Property(*this, window, atom("_NET_WM_NAME"), atom("UTF8_STRING"), 1024);
    if (name.format == 8 && name.count) {
        std::string result(reinterpret_cast<const char*>(name.data.get()), name.count);
        if (result.find('\0') == std::string::npos && Json(result).dump(-1, ' ', false, Json::error_handler_t::ignore) ==
            Json(result).dump(-1, ' ', false, Json::error_handler_t::replace)) return result;
    }
    // XA_STRING is ISO-8859-1, not the current locale.
    const auto old = Property(*this, window, XA_WM_NAME, XA_STRING, 1024);
    std::string result;
    if (old.format == 8) {
        for (unsigned long i = 0; i < old.count && old.data.get()[i]; ++i) {
            const auto byte = old.data.get()[i];
            if (byte >= 0x80) result.push_back(static_cast<char>(0xc0 | (byte >> 6)));
            result.push_back(static_cast<char>(byte < 0x80 ? byte : 0x80 | (byte & 0x3f)));
        }
    }
    return result;
}

std::optional<Bounds> Connection::bounds(::Window window, bool visible, bool border) const {
    XWindowAttributes attr{};
    if (!XGetWindowAttributes(display_, window, &attr) || attr.c_class != InputOutput ||
        (visible && attr.map_state != IsViewable) || attr.width <= 0 || attr.height <= 0) return {};
    ::Window child = None;
    int x = 0, y = 0;
    if (!XTranslateCoordinates(display_, window, root(), 0, 0, &x, &y, &child)) return {};
    const int padding = border ? attr.border_width : 0;
    return Bounds{x - padding, y - padding, attr.width + 2LL * padding, attr.height + 2LL * padding};
}

std::optional<Bounds> Connection::frameBounds(::Window window) const {
    for (int count = 0; count < 64 && window && window != root(); ++count) {
        ::Window parent = None;
        children(window, &parent);
        if (parent == root()) return bounds(window, true, true);
        window = parent;
    }
    return {};
}

Bounds Connection::screen() const {
    const auto rect = bounds(root(), true);
    if (!rect) throw Error("CAPTURE_UNAVAILABLE", "The X11 root screen is unavailable.");
    return *rect;
}

bool Connection::focused(::Window window) const {
    const auto active = Property(*this, root(), atom("_NET_ACTIVE_WINDOW"), XA_WINDOW, 1).longs();
    if (!active.empty() && active.front() != window) return false;
    ::Window focus = None;
    int revert = 0;
    XGetInputFocus(display_, &focus, &revert);
    return focus != None && focus != PointerRoot && descendant(*this, focus, window);
}

bool Connection::hit(::Window window, const ScreenPoint& point) const {
    auto parent = root();
    for (int depth = 0; depth < 64; ++depth) {
        ::Window child = None;
        int x = 0, y = 0;
        if (!XTranslateCoordinates(display_, root(), parent, static_cast<int>(point.x),
                                   static_cast<int>(point.y), &x, &y, &child) || !child) return false;
        if (child == window) return true;
        parent = child;
    }
    return false;
}

bool Connection::uncovered(::Window window, const Bounds& area) const {
    for (int count = 0; count < 64 && window != root(); ++count) {
        ::Window parent = None;
        children(window, &parent);
        if (!parent) return false;
        const auto siblings = children(parent);
        const auto found = std::find(siblings.begin(), siblings.end(), window);
        if (found == siblings.end()) return false;
        for (auto above = found + 1; above != siblings.end(); ++above) {
            const auto rect = bounds(*above, true, true);
            if (rect && intersects(*rect, area)) return false;
        }
        window = parent;
    }
    return window == root();
}

::Window windowId(std::string_view id) {
    if (id.compare(0, 4, "x11:") != 0) throw Error("WINDOW_NOT_FOUND", "The X11 window ID is invalid.");
    id.remove_prefix(4);
    std::uint32_t number = 0;
    const auto end = id.data() + id.size();
    const auto parsed = std::from_chars(id.data(), end, number);
    if (id.empty() || id.front() == '0' || parsed.ec != std::errc{} || parsed.ptr != end || !number)
        throw Error("WINDOW_NOT_FOUND", "The X11 window ID is invalid or stale.");
    return number;
}

void validateWindow(const std::string& id) {
    try {
        (void)windowId(id);
    } catch (const Error&) {
        throw Error("INVALID_REQUEST", "Expected an x11: window ID.");
    }
}

bool intersects(const Bounds& a, const Bounds& b) {
    return a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height;
}

bool encloses(const Bounds& outer, const Bounds& inner) {
    return inner.x >= outer.x && inner.y >= outer.y && inner.x + inner.width <= outer.x + outer.width
        && inner.y + inner.height <= outer.y + outer.height;
}
}
