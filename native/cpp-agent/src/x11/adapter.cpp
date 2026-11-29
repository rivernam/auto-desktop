#include "connection.hpp"

#include <atspi/atspi.h>
#include <cstdlib>
#include <X11/Xatom.h>
#include <cstring>
#include <limits>

namespace desktop::x11 {
namespace {
struct ObjectRelease {
    void operator()(void* value) const { if (value) g_object_unref(value); }
};
struct MemoryRelease {
    void operator()(void* value) const { g_free(value); }
};

template<class T> using Object = std::unique_ptr<T, ObjectRelease>;
template<class T> using NativeMemory = std::unique_ptr<T, MemoryRelease>;

struct AtspiError {
    GError* value = nullptr;
    ~AtspiError() { if (value) g_error_free(value); }
    GError** output() { return &value; }
    explicit operator bool() const { return value != nullptr; }
};

Error unavailable() { return {"BACKEND_UNAVAILABLE", "The local X11 or AT-SPI provider is unavailable."}; }
Error stale() { return {"STALE_REFERENCE", "The AT-SPI object or its X11 window is stale."}; }

std::string publicId(::Window value) { return "x11:" + std::to_string(value); }

std::string nameOf(AtspiAccessible* object) {
    AtspiError error;
    NativeMemory<char> name(atspi_accessible_get_name(object, error.output()));
    return !error && name && std::strlen(name.get()) <= 4096 ? name.get() : "";
}

int pidOf(AtspiAccessible* object) {
    AtspiError error;
    const auto pid = atspi_accessible_get_process_id(object, error.output());
    if (error || pid > static_cast<unsigned>(std::numeric_limits<int>::max())) return 0;
    return static_cast<int>(pid);
}

std::optional<Bounds> boundsOf(AtspiAccessible* object) {
    Object<AtspiComponent> component(atspi_accessible_get_component_iface(object));
    if (!component) return {};
    AtspiError error;
    NativeMemory<AtspiRect> rect(atspi_component_get_extents(component.get(), ATSPI_COORD_TYPE_SCREEN, error.output()));
    if (error || !rect || rect->width <= 0 || rect->height <= 0) return {};
    return Bounds{rect->x, rect->y, rect->width, rect->height};
}

bool rootBoundsEqual(const Bounds& a, const Bounds& b) {
    // GTK providers may include a one-pixel frame edge. Reject approximate or shifted windows.
    return std::abs(a.x - b.x) <= 2 && std::abs(a.y - b.y) <= 2 &&
        std::abs(a.width - b.width) <= 4 && std::abs(a.height - b.height) <= 4;
}

const char* roleName(AtspiRole role) {
    switch (role) {
    case ATSPI_ROLE_FRAME: case ATSPI_ROLE_DIALOG: case ATSPI_ROLE_WINDOW: return "Window";
    case ATSPI_ROLE_PUSH_BUTTON: case ATSPI_ROLE_TOGGLE_BUTTON: return "Button";
    case ATSPI_ROLE_ENTRY: case ATSPI_ROLE_PASSWORD_TEXT: return "Edit";
    case ATSPI_ROLE_LABEL: case ATSPI_ROLE_STATIC: case ATSPI_ROLE_TEXT: return "Text";
    case ATSPI_ROLE_CHECK_BOX: return "CheckBox";
    case ATSPI_ROLE_RADIO_BUTTON: return "RadioButton";
    case ATSPI_ROLE_COMBO_BOX: return "ComboBox";
    case ATSPI_ROLE_LIST: case ATSPI_ROLE_LIST_BOX: return "List";
    case ATSPI_ROLE_LIST_ITEM: return "ListItem";
    case ATSPI_ROLE_MENU: return "Menu";
    case ATSPI_ROLE_MENU_BAR: return "MenuBar";
    case ATSPI_ROLE_MENU_ITEM: case ATSPI_ROLE_CHECK_MENU_ITEM: case ATSPI_ROLE_RADIO_MENU_ITEM: return "MenuItem";
    case ATSPI_ROLE_PAGE_TAB: return "TabItem";
    case ATSPI_ROLE_PAGE_TAB_LIST: return "Tab";
    case ATSPI_ROLE_SLIDER: return "Slider";
    case ATSPI_ROLE_SCROLL_BAR: return "ScrollBar";
    case ATSPI_ROLE_TABLE: return "Table";
    case ATSPI_ROLE_TABLE_CELL: return "DataItem";
    case ATSPI_ROLE_TREE: case ATSPI_ROLE_TREE_TABLE: return "Tree";
    case ATSPI_ROLE_SEPARATOR: return "Separator";
    default: return "Pane";
    }
}

int childCount(AtspiAccessible* object) {
    AtspiError error;
    const int count = atspi_accessible_get_child_count(object, error.output());
    return error ? -1 : count;
}

Object<AtspiAccessible> childAt(AtspiAccessible* object, int index) {
    AtspiError error;
    Object<AtspiAccessible> child(atspi_accessible_get_child_at_index(object, index, error.output()));
    return error ? nullptr : std::move(child);
}

bool actionsOf(AtspiAccessible* object) {
    Object<AtspiAction> action(atspi_accessible_get_action_iface(object));
    if (!action) return false;
    AtspiError error;
    return atspi_action_get_n_actions(action.get(), error.output()) == 1 && !error;
}

bool descendsFrom(AtspiAccessible* node, AtspiAccessible* root) {
    if (!node || !root) return false;
    Object<AtspiAccessible> cursor(static_cast<AtspiAccessible*>(g_object_ref(node)));
    for (int depth = 0; cursor && depth <= 64; ++depth) {
        if (cursor.get() == root) return true;
        AtspiError error;
        cursor.reset(atspi_accessible_get_parent(cursor.get(), error.output()));
        if (error) return false;
    }
    return false;
}

Element describe(AtspiAccessible* object, int pid) {
    Element result;
    result.pid = pid;
    AtspiError roleError;
    const auto role = atspi_accessible_get_role(object, roleError.output());
    Object<AtspiStateSet> states(atspi_accessible_get_state_set(object));
    if (roleError || !states || atspi_state_set_contains(states.get(), ATSPI_STATE_DEFUNCT)) throw stale();
    result.identity.name = nameOf(object);
    result.identity.role = roleName(role);
    AtspiError nativeError;
    const NativeMemory<char> native(atspi_accessible_get_role_name(object, nativeError.output()));
    if (native && !nativeError) result.identity.nativeRole = native.get();
    AtspiError idError;
    const NativeMemory<char> id(atspi_accessible_get_accessible_id(object, idError.output()));
    if (id && !idError && std::strlen(id.get()) <= 4096) result.identity.automationId = id.get();
    result.bounds = boundsOf(object);
    result.enabled = atspi_state_set_contains(states.get(), ATSPI_STATE_ENABLED) &&
        atspi_state_set_contains(states.get(), ATSPI_STATE_SENSITIVE);
    result.offscreen = !atspi_state_set_contains(states.get(), ATSPI_STATE_SHOWING);
    result.invoke = result.defaultAction = actionsOf(object);
    if (atspi_state_set_contains(states.get(), ATSPI_STATE_SELECTABLE))
        result.selected = atspi_state_set_contains(states.get(), ATSPI_STATE_SELECTED);
    return result;
}

class Adapter final : public DesktopAdapter {
public:
    ~Adapter() override {
        clear();
        if (started_) atspi_exit();
    }

    const char* backend() const override { return "ATSPI"; }

    Availability availability() override {
        bool available = false;
        if (x_ && x_.trustedOwnerAvailable() && provider()) {
            const Object<AtspiAccessible> desktop(atspi_get_desktop(0));
            available = desktop && childCount(desktop.get()) >= 0;
        }
        return {available, "Local X11, XRes 1.2 and an AT-SPI session bus are required.", std::nullopt};
    }

    std::vector<desktop::Window> windows() override {
        if (!x_ || !x_.trustedOwnerAvailable()) throw unavailable();
        std::vector<desktop::Window> result;
        for (const auto id : x_.clients()) {
            const auto pid = x_.owner(id);
            const auto title = x_.title(id);
            if (!pid || title.empty() || !x_.bounds(id, false)) continue;
            ::Window ownerId = None;
            std::string owner;
            if (XGetTransientForHint(x_.get(), id, &ownerId) && ownerId && x_.owner(ownerId) == pid)
                owner = publicId(ownerId);
            result.push_back({publicId(id), pid, title, std::move(owner)});
        }
        takeXError();
        return result;
    }

    Capture capture(const std::string& id, std::optional<std::size_t> scope, int depth, int limit) override {
        if (!x_ || !provider()) throw unavailable();
        const auto window = windowId(id);
        const auto pid = x_.owner(window);
        if (!pid || !x_.eligible(window, pid))
            throw Error("WINDOW_NOT_FOUND", "The X11 window is invalid or stale.");
        auto root = findRoot(window, pid);
        auto* start = root.get();
        if (scope) {
            if (window != window_ || pid != pid_ || *scope >= cache_.size()) throw stale();
            start = cache_[*scope].get();
            if (root.get() != anchor_.get() || pidOf(start) != pid || !descendsFrom(start, root.get())) throw stale();
        }
        // Reference the scope before clearing the previous snapshot's native cache.
        Object<AtspiAccessible> pinned(static_cast<AtspiAccessible*>(g_object_ref(start)));
        clear();
        try {
            Capture result;
            visit(std::move(pinned), std::nullopt, 0, depth, limit, pid, result);
            if (!scope) result.elements[0].bounds = verifiedClient(window, result.elements[0].bounds);
            window_ = window;
            pid_ = pid;
            fullRoot_ = !scope;
            anchor_ = std::move(root);
            return result;
        } catch (...) {
            clear();
            throw;
        }
    }

    Element info(std::size_t index) override {
        auto* value = live(index);
        auto row = describe(value, pid_);
        if (index == 0 && fullRoot_) row.bounds = verifiedClient(window_, row.bounds);
        return row;
    }

    void perform(Action action, std::size_t index, const std::string&, const BeforeMutation& before) override {
        auto* object = live(index);
        const auto element = describe(object, pid_);
        if (!element.enabled) throw Error("PRECONDITION_FAILED", "The AT-SPI object is disabled.");
        AtspiError error;
        if ((action != Action::invoke && action != Action::defaultAction) || !element.defaultAction)
            throw Error("PATTERN_UNSUPPORTED", "The AT-SPI object does not support the requested action.");
        Object<AtspiAction> pattern(atspi_accessible_get_action_iface(object));
        if (!pattern) throw stale();
        (void)live(index);
        before();
        const auto accepted = atspi_action_do_action(pattern.get(), 0, error.output());
        if (error) throw Error("ACTION_OUTCOME_UNKNOWN", "AT-SPI did not confirm the action.");
        if (!accepted) throw Error("ACTION_FAILED", "AT-SPI rejected the action.");
    }

    void clear() noexcept override {
        cache_.clear();
        anchor_.reset();
        window_ = None;
        pid_ = 0;
        fullRoot_ = false;
    }

private:
    bool provider() {
        if (started_) return true;
        const auto localBus = [](const char* address) {
            if (!address) return true;
            const std::string_view value(address);
            return value.substr(0, 5) == "unix:" && value.find(';') == std::string_view::npos;
        };
        // XRes reports a local PID. An accessibility bus in a different process domain cannot prove it.
        if (!localBus(std::getenv("DBUS_SESSION_BUS_ADDRESS")) || !localBus(std::getenv("AT_SPI_BUS_ADDRESS")))
            return false;
        if (atspi_init() != 0) return false;
        started_ = true;
        atspi_set_timeout(1400, 1400);
        return true;
    }

    Object<AtspiAccessible> findRoot(::Window window, int pid) {
        const auto name = x_.title(window);
        const auto box = x_.bounds(window, true);
        const auto frame = x_.frameBounds(window);
        if (name.empty() || !box) throw stale();
        Object<AtspiAccessible> desktop(atspi_get_desktop(0));
        if (!desktop) throw unavailable();
        Object<AtspiAccessible> chosen;
        const int apps = childCount(desktop.get());
        if (apps < 0 || apps > 1024) throw unavailable();
        for (int i = 0; i < apps; ++i) {
            auto app = childAt(desktop.get(), i);
            if (!app || pidOf(app.get()) != pid) continue;
            // Parent membership gates actions even if the toolkit did not emit reparent events.
            atspi_accessible_set_cache_mask(app.get(),
                static_cast<AtspiCache>(ATSPI_CACHE_ALL & ~ATSPI_CACHE_PARENT));
            const int tops = childCount(app.get());
            if (tops < 0 || tops > 256) throw unavailable();
            for (int j = 0; j < tops; ++j) {
                auto candidate = childAt(app.get(), j);
                if (!candidate || pidOf(candidate.get()) != pid || nameOf(candidate.get()) != name) continue;
                AtspiError roleError;
                const auto role = atspi_accessible_get_role(candidate.get(), roleError.output());
                if (roleError || std::string_view(roleName(role)) != "Window") continue;
                const auto rect = boundsOf(candidate.get());
                if (!rect || (!rootBoundsEqual(*box, *rect) && !(frame && rootBoundsEqual(*frame, *rect)))) continue;
                if (chosen) throw Error("AMBIGUOUS_ELEMENT", "More than one AT-SPI top-level object matches the X11 window.");
                chosen = std::move(candidate);
            }
        }
        if (!chosen) throw Error("WINDOW_NOT_FOUND", "No AT-SPI top-level object could be bound to the X11 window.");
        return chosen;
    }

    Bounds verifiedClient(::Window window, const std::optional<Bounds>& provider) const {
        const auto client = x_.bounds(window, true);
        const auto frame = x_.frameBounds(window);
        if (!provider || !client ||
            (!rootBoundsEqual(*client, *provider) && !(frame && rootBoundsEqual(*frame, *provider))))
            throw stale();
        // Child coordinates are already root pixels. Keep the comparison root and InputDriver in
        // the same client rectangle so WM decorations never cause accidental re-scaling.
        return *client;
    }

    AtspiAccessible* live(std::size_t index) {
        if (!anchor_ || index >= cache_.size() || !x_.eligible(window_, pid_)) throw stale();
        auto* target = cache_[index].get();
        if (pidOf(target) != pid_ || !descendsFrom(target, anchor_.get())) throw stale();
        (void)verifiedClient(window_, boundsOf(anchor_.get()));
        return target;
    }

    void visit(Object<AtspiAccessible> node, std::optional<std::size_t> parent, int level, int depth,
               int limit, int pid, Capture& result) {
        const auto index = cache_.size();
        auto row = describe(node.get(), pid);
        row.parent = parent;
        const int count = childCount(node.get());
        cache_.push_back(std::move(node));
        result.elements.push_back(std::move(row));
        const auto markPartial = [&](const char* reason) {
            result.elements[index].partial = true;
            result.elements[index].partialReason = reason;
            result.truncated = true;
        };
        if (count < 0) {
            markPartial("provider");
            return;
        }
        if (count && (level == depth || static_cast<int>(cache_.size()) >= limit)) {
            markPartial("limit");
            return;
        }
        for (int item = 0; item < count; ++item) {
            if (static_cast<int>(cache_.size()) >= limit) {
                markPartial("limit");
                return;
            }
            auto child = childAt(cache_[index].get(), item);
            if (!child || pidOf(child.get()) != pid) {
                markPartial("provider");
                continue;
            }
            visit(std::move(child), index, level + 1, depth, limit, pid, result);
        }
    }

    Connection x_;
    bool started_ = false;
    bool fullRoot_ = false;
    ::Window window_ = None;
    int pid_ = 0;
    Object<AtspiAccessible> anchor_;
    std::vector<Object<AtspiAccessible>> cache_;
};
}

std::unique_ptr<DesktopAdapter> makeAdapter() { return std::make_unique<Adapter>(); }
}
