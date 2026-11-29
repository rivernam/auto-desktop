#include "connection.hpp"

#include <X11/XKBlib.h>
#include <X11/keysym.h>
#include <X11/extensions/XTest.h>
#include <X11/extensions/scrnsaver.h>

#include <array>
#include <map>
#include <mutex>
#include <set>
#include <thread>

namespace desktop::x11 {
namespace {
using Milliseconds = std::chrono::milliseconds;

Error missing() { return {"WINDOW_NOT_FOUND", "The X11 window is invalid or is owned by another process."}; }
Error unavailable() { return {"INPUT_UNAVAILABLE", "Local X11, XRes 1.2 and XTest are required."}; }
Error inactive() { return {"FOREGROUND_MISMATCH", "The verified X11 target is not the focused window."}; }
Error precondition(const char* message) { return {"PRECONDITION_FAILED", message}; }

struct Event {
    enum class Type { motion, button, key } type;
    int a, b;
    unsigned long delay = 0;
};

KeySym symbol(const std::string& key) {
    if (key.empty()) return NoSymbol;
    static const std::map<std::string, KeySym> names = {
        {"enter", XK_Return}, {"tab", XK_Tab}, {"escape", XK_Escape}, {"esc", XK_Escape}, {"space", XK_space},
        {"backspace", XK_BackSpace}, {"delete", XK_Delete}, {"del", XK_Delete}, {"insert", XK_Insert},
        {"home", XK_Home}, {"end", XK_End}, {"pageup", XK_Page_Up}, {"pagedown", XK_Page_Down},
        {"left", XK_Left}, {"up", XK_Up}, {"right", XK_Right}, {"down", XK_Down}, {"apps", XK_Menu},
        {"shift", XK_Shift_L}, {"ctrl", XK_Control_L}, {"control", XK_Control_L}, {"alt", XK_Alt_L},
        {"multiply", XK_KP_Multiply}, {"add", XK_KP_Add}, {"subtract", XK_KP_Subtract},
        {"decimal", XK_KP_Decimal}, {"divide", XK_KP_Divide}
    };
    const auto found = names.find(key);
    if (found != names.end()) return found->second;
    if (key.size() == 1) return XStringToKeysym(key.c_str());
    if (key.front() == 'f') return XStringToKeysym(("F" + key.substr(1)).c_str());
    if (key.compare(0, 6, "numpad") == 0) return XStringToKeysym(("KP_" + key.substr(6)).c_str());
    return NoSymbol;
}

bool keyDown(const std::array<char, 32>& map, KeyCode key) {
    return (static_cast<unsigned char>(map[key / 8]) & (1u << (key % 8))) != 0;
}

KeyCode keyCode(const Connection& x, const Key& key) {
    const auto code = XKeysymToKeycode(x.get(), symbol(key.name));
    if (!code) throw precondition("The requested key is not in the X11 keyboard map.");
    return code;
}

std::optional<XScreenSaverInfo> saver(const Connection& x) {
    XScreenSaverInfo info{};
    return XScreenSaverQueryInfo(x.get(), x.root(), &info) ? std::optional<XScreenSaverInfo>(info) : std::nullopt;
}

bool available(const Connection& x) {
    if (!x || !x.trustedOwnerAvailable()) return false;
    int events = 0, errors = 0, major = 0, minor = 0;
    return XTestQueryExtension(x.get(), &events, &errors, &major, &minor);
}

void requireSession(const Connection& x, int quietMs) {
    const auto state = saver(x);
    if (!state || state->state != ScreenSaverOff) throw unavailable();
    if (state->idle < static_cast<unsigned long>(quietMs))
        throw Error("USER_INPUT_CONFLICT", "The X11 session is active inside the requested quiet period.");
}

int buttonNumber(Button button) {
    switch (button) {
    case Button::left: return 1;
    case Button::right: return 3;
    case Button::middle: return 2;
    }
    throw precondition("The X11 mouse button is not supported.");
}

int physicalButton(const Connection& x, int logical) {
    std::array<unsigned char, 256> mapping{};
    const auto count = XGetPointerMapping(x.get(), mapping.data(), mapping.size());
    const auto end = mapping.begin() + std::clamp(count, 0, static_cast<int>(mapping.size()));
    const auto found = std::find(mapping.begin(), end, logical);
    if (found == end) throw precondition("The requested mouse button is not mapped on X11.");
    return static_cast<int>(found - mapping.begin()) + 1;
}

void requireButtonsReleased(const Connection& x) {
    ::Window root = None, child = None;
    int xRoot = 0, yRoot = 0, xWindow = 0, yWindow = 0;
    unsigned int state = 0;
    if (!XQueryPointer(x.get(), x.root(), &root, &child, &xRoot, &yRoot, &xWindow, &yWindow, &state))
        throw precondition("The active X11 pointer position is unavailable.");
    if (state & (Button1Mask | Button2Mask | Button3Mask | Button4Mask | Button5Mask))
        throw Error("USER_INPUT_CONFLICT", "A mouse button is held on the X11 server.");
}

bool emit(const Connection& x, const Event& event) {
    switch (event.type) {
    case Event::Type::motion: return XTestFakeMotionEvent(x.get(), DefaultScreen(x.get()), event.a, event.b, event.delay);
    case Event::Type::button: return XTestFakeButtonEvent(x.get(), event.a, event.b, event.delay);
    case Event::Type::key: return XTestFakeKeyEvent(x.get(), event.a, event.b, event.delay);
    }
    return false;
}

ScreenPoint point(const Connection& x, ::Window window, const Bounds& area, const InputPoint& input) {
    auto result = ScreenPoint{input.x, input.y};
    if (input.space != Space::screen) {
        result.x += area.x;
        result.y += area.y;
    }
    if (!contains(area, result) || !contains(x.screen(), result) || !x.hit(window, result))
        throw precondition("The point is outside the unobscured X11 target.");
    return result;
}

void appendClick(std::vector<Event>& events, int button) {
    events.push_back({Event::Type::button, button, True});
    events.push_back({Event::Type::button, button, False});
}

void appendKey(std::vector<Event>& events, KeyCode key, bool down, unsigned long delay = 0) {
    events.push_back({Event::Type::key, key, down ? True : False, delay});
}

void appendMove(std::vector<Event>& events, const ScreenPoint& point, unsigned long delay = 0) {
    events.push_back({Event::Type::motion, static_cast<int>(point.x), static_cast<int>(point.y), delay});
}

std::pair<std::array<std::pair<KeyCode, bool>, 128>, KeyCode> textMap(const Connection& x) {
    const auto shift = XKeysymToKeycode(x.get(), XK_Shift_L);
    if (!shift) throw precondition("The keyboard map has no Shift key.");
    XkbStateRec state{};
    if (XkbGetState(x.get(), XkbUseCoreKbd, &state) != Success || state.mods || state.group >= XkbNumKbdGroups)
        throw precondition("Text needs a verified keyboard group with no modifier or lock active.");
    std::array<std::pair<KeyCode, bool>, 128> map{};
    int first = 0, last = 0;
    XDisplayKeycodes(x.get(), &first, &last);
    for (int keycode = first; keycode <= last && keycode < 256; ++keycode) {
        const auto code = static_cast<KeyCode>(keycode);
        for (int level = 0; level < 2; ++level) {
            auto key = XkbKeycodeToKeysym(x.get(), code, state.group, level);
            if (key == XK_Return) key = '\r';
            if (key == XK_Tab) key = '\t';
            if (key >= map.size() || !(key >= 0x20 || key == '\r' || key == '\t')) continue;
            if (!map[key].first) map[key] = {code, level == 1};
        }
    }
    return {map, shift};
}

class Driver final : public InputDriver {
public:
    ~Driver() override { if (x_) releaseHeld(); }

    InputStatus status() override {
        const std::lock_guard<std::mutex> lock(mutex_);
        x_.open();
        InputStatus result;
        result.available = available(x_);
        result.reason = "Local X11, XRes 1.2 and XTest are required.";
        result.dpiAwareness = "physical";
        result.integrity = "sameUser";
        if (!x_) return result;
        const auto state = saver(x_);
        result.inputDesktop = state && state->state == ScreenSaverOff;
        result.available = result.available && result.inputDesktop;
        result.layoutText = result.available;
        result.virtualScreen = x_.screen();
        result.monitors = 1;
        std::array<unsigned char, 16> mapping{};
        const auto count = XGetPointerMapping(x_.get(), mapping.data(), mapping.size());
        result.buttonsSwapped = count >= 3 && mapping[0] == 3 && mapping[2] == 1;
        return result;
    }

    void validateWindowId(const std::string& id) override { validateWindow(id); }

    Bounds windowRect(const std::string& id, int pid) override {
        const std::lock_guard<std::mutex> lock(mutex_);
        x_.open();
        return owned(windowId(id), pid);
    }

    std::optional<Bounds> clientRect(const std::string& id, int pid) override {
        return windowRect(id, pid);
    }

    std::vector<Key> held() override {
        const std::lock_guard<std::mutex> lock(mutex_);
        std::vector<Key> result;
        for (const auto& key : held_) result.push_back(key.first);
        return result;
    }

    InputOutcome perform(const InputCommand& command, const InputGate& gate) override {
        const std::lock_guard<std::mutex> lock(mutex_);
        x_.open();
        int sent = 0;
        bool recovered = false;
        try {
            if (!available(x_)) throw unavailable();
            const auto window = windowId(command.window);
            if (!held_.empty() && (window != heldWindow_ || command.processId != heldPid_ ||
                                    command.op == InputOp::activateWindow))
                throw precondition("Release the session's keys before changing windows or activation.");
            if (command.op == InputOp::activateWindow) return activate(command, window, gate);
            // Drop foreign desktop transitions and X11 client reconfiguration during verification and dispatch.
            const ServerGrab grab(x_);
            const auto area = owned(window, command.processId);
            if (!x_.focused(window)) throw inactive();
            requireSession(x_, command.quietMs);
            if (!isKeyboard(command.op)) requireButtonsReleased(x_);
            std::vector<Event> events;
            InputOutcome outcome;
            std::array<bool, 256> pendingKeys{}, pendingButtons{};
            plan(command, window, area, events, outcome);
            if (events.empty()) return outcome;
            unsigned long duration = 0;
            for (const auto& event : events) duration += event.delay;
            if (events.size() > 512 || duration > 300 || Clock::now() + Milliseconds(duration) >= command.expires)
                throw precondition("The X11 input batch cannot fit its guarded dispatch interval.");
            if (command.op == InputOp::keyDown) held_.reserve(held_.size() + 1);
            gate();
            takeXError();
            for (const auto& event : events) {
                if (!emit(x_, event)) break;
                ++sent;
                if (event.type == Event::Type::key) pendingKeys[static_cast<KeyCode>(event.a)] = event.b;
                if (event.type == Event::Type::button) pendingButtons[static_cast<KeyCode>(event.a)] = event.b;
            }
            x_.sync();
            const int error = takeXError();
            if (sent != static_cast<int>(events.size()) || error) {
                for (unsigned code = 0; code < pendingKeys.size(); ++code) {
                    if (pendingKeys[code]) recovered |= XTestFakeKeyEvent(x_.get(), code, False, 0) != 0;
                    if (pendingButtons[code]) recovered |= XTestFakeButtonEvent(x_.get(), code, False, 0) != 0;
                }
                x_.sync();
                throw Error("ACTION_OUTCOME_UNKNOWN", "XTest did not confirm the whole input batch.");
            }
            if (command.op == InputOp::keyDown) {
                held_.push_back({command.keys.key, static_cast<KeyCode>(events[0].a)});
                heldWindow_ = window;
                heldPid_ = command.processId;
            }
            if (command.op == InputOp::keyUp) {
                held_.erase(std::remove_if(held_.begin(), held_.end(), [&](const auto& key) {
                    return key.first == command.keys.key;
                }), held_.end());
            }
            outcome.events = sent;
            return outcome;
        } catch (Error& error) {
            error.inputSent = sent != 0;
            error.released = releaseHeld() || recovered;
            throw;
        }
    }

private:
    Bounds owned(::Window window, int pid) const {
        if (!x_ || !x_.eligible(window, pid)) throw missing();
        const auto rect = x_.bounds(window, true);
        if (!rect) throw precondition("The X11 target is not viewable.");
        return *rect;
    }

    bool releaseHeld() {
        if (held_.empty() || !x_) return false;
        for (auto key = held_.rbegin(); key != held_.rend(); ++key)
            XTestFakeKeyEvent(x_.get(), key->second, False, 0);
        x_.sync();
        held_.clear();
        return true;
    }

    InputOutcome activate(const InputCommand& command, ::Window window, const InputGate& gate) {
        if (!held_.empty()) throw precondition("Release held keys before X11 activation.");
        {
            const ServerGrab grab(x_);
            owned(window, command.processId);
            requireSession(x_, command.quietMs);
            if (x_.focused(window)) return {};
            const auto active = x_.atom("_NET_ACTIVE_WINDOW");
            if (active == None) throw precondition("The X11 window manager does not expose EWMH activation.");
            XEvent event{};
            event.xclient.type = ClientMessage;
            event.xclient.window = window;
            event.xclient.message_type = active;
            event.xclient.format = 32;
            event.xclient.data.l[0] = 1; // Apply the window manager's application activation policy.
            gate();
            if (!XSendEvent(x_.get(), x_.root(), False, SubstructureRedirectMask | SubstructureNotifyMask, &event))
                throw precondition("The X11 window manager did not accept the activation request.");
        }
        const auto deadline = std::min(command.expires, Clock::now() + Milliseconds(500));
        do {
            if (x_.eligible(window, command.processId) && x_.focused(window)) return {};
            std::this_thread::sleep_for(Milliseconds(10));
        } while (Clock::now() < deadline);
        throw Error("ACTION_OUTCOME_UNKNOWN", "The window manager did not confirm foreground activation.");
    }

    void plan(const InputCommand& c, ::Window window, const Bounds& area, std::vector<Event>& events,
              InputOutcome& output) const {
        switch (c.op) {
        case InputOp::pointerMove:
        case InputOp::pointerClick:
        case InputOp::pointerScroll:
            output.point = point(x_, window, area, c.point);
            appendMove(events, *output.point);
            if (c.op == InputOp::pointerClick) {
                const auto button = physicalButton(x_, buttonNumber(c.button));
                for (int click = 0; click < c.clicks; ++click) appendClick(events, button);
            } else if (c.op == InputOp::pointerScroll) {
                const int button = c.horizontal ? (c.delta > 0 ? 7 : 6) : (c.delta > 0 ? 4 : 5);
                const auto physical = physicalButton(x_, button);
                for (int notch = 0; notch < std::abs(c.delta); ++notch) appendClick(events, physical);
            }
            return;
        case InputOp::pointerDrag: {
            output.from = point(x_, window, area, c.from);
            output.to = point(x_, window, area, c.to);
            appendMove(events, *output.from);
            const auto button = physicalButton(x_, buttonNumber(c.button));
            events.push_back({Event::Type::button, button, True});
            for (int step = 1; step <= c.steps; ++step) {
                const auto fraction = static_cast<double>(step) / c.steps;
                const auto ix = static_cast<long>(roundHalfUp(output.from->x + fraction * (output.to->x - output.from->x)));
                const auto iy = static_cast<long>(roundHalfUp(output.from->y + fraction * (output.to->y - output.from->y)));
                appendMove(events, point(x_, window, area, {ix, iy, Space::screen}), c.stepDelayMs);
            }
            events.push_back({Event::Type::button, button, False});
            return;
        }
        case InputOp::keyDown:
        case InputOp::keyUp:
        case InputOp::keyPress:
        case InputOp::typeText:
            planKeys(c, events);
            return;
        default:
            throw precondition("This is not an X11 input device operation.");
        }
    }

    void planKeys(const InputCommand& c, std::vector<Event>& events) const {
        std::array<char, 32> map{};
        XQueryKeymap(x_.get(), map.data());
        const auto sessionOwns = [&](KeyCode code) {
            return std::any_of(held_.begin(), held_.end(), [&](const auto& key) { return key.second == code; });
        };
        for (int code = 8; code < 256; ++code) {
            if (keyDown(map, static_cast<KeyCode>(code)) && !sessionOwns(static_cast<KeyCode>(code)))
                throw Error("USER_INPUT_CONFLICT", "A physical key is held by another X11 client.");
        }
        if (c.op == InputOp::typeText) {
            if (c.textMethod == TextMethod::clipboard || c.textMethod == TextMethod::scanCode || !held_.empty())
                throw precondition("The requested text method or held keys are unsupported on X11.");
            const auto [mapped, shift] = textMap(x_);
            for (const auto character : c.text) {
                if (character >= mapped.size() || !mapped[character].first)
                    throw precondition("At least one character cannot be typed in the active X11 keyboard map.");
                const auto [code, shifted] = mapped[character];
                if (shifted) appendKey(events, shift, true);
                appendKey(events, code, true);
                appendKey(events, code, false, c.intervalMs);
                if (shifted) appendKey(events, shift, false);
            }
            return;
        }
        if (c.op == InputOp::keyUp) {
            for (const auto& [key, heldCode] : held_) {
                if (key == c.keys.key) {
                    appendKey(events, heldCode, false);
                    return;
                }
            }
            throw precondition("The X11 key is not held by this session.");
        }
        const auto hasName = [&](std::string_view name) {
            return c.keys.key.name == name ||
                std::any_of(c.keys.modifiers.begin(), c.keys.modifiers.end(),
                    [name](const Key& key) { return key.name == name; }) ||
                std::any_of(held_.begin(), held_.end(),
                    [name](const auto& key) { return key.first.name == name; });
        };
        const auto& name = c.keys.key.name;
        if (hasName("alt") && (hasName("ctrl") || (name.size() > 1 && name.front() == 'f')))
            throw precondition("The X11 window-manager shortcut is unsupported.");
        if (c.op == InputOp::keyDown && held_.size() >= 8)
            throw precondition("The session already holds the most keys allowed.");
        const auto code = keyCode(x_, c.keys.key);
        if (sessionOwns(code)) throw precondition("The X11 key is already held by this session.");
        std::vector<KeyCode> modifiers;
        for (const auto& key : c.keys.modifiers) {
            const auto modifier = keyCode(x_, key);
            if (sessionOwns(modifier)) throw precondition("A chord modifier is already held by this session.");
            modifiers.push_back(modifier);
            appendKey(events, modifier, true);
        }
        appendKey(events, code, true);
        if (c.op == InputOp::keyDown) return;
        appendKey(events, code, false);
        for (auto it = modifiers.rbegin(); it != modifiers.rend(); ++it) appendKey(events, *it, false);
    }

    Connection x_{true};
    std::mutex mutex_;
    std::vector<std::pair<Key, KeyCode>> held_;
    ::Window heldWindow_ = None;
    int heldPid_ = 0;
};
}

std::unique_ptr<InputDriver> makeInputDriver() { return std::make_unique<Driver>(); }
}
