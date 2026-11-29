#include "core/input.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <climits>
#include <cmath>
#include <utility>

namespace desktop {
namespace {
Error invalid() { return {"INVALID_REQUEST", "Invalid request fields."}; }

constexpr std::array<std::pair<const char*, InputOp>, 10> inputOps{{
    {"activateWindow", InputOp::activateWindow}, {"pointerMove", InputOp::pointerMove},
    {"pointerClick", InputOp::pointerClick}, {"pointerDrag", InputOp::pointerDrag},
    {"pointerScroll", InputOp::pointerScroll}, {"clickElement", InputOp::clickElement},
    {"keyPress", InputOp::keyPress}, {"keyDown", InputOp::keyDown}, {"keyUp", InputOp::keyUp},
    {"typeText", InputOp::typeText}}};

constexpr std::array<std::pair<const char*, Action>, 8> actionNames{{
    {"invoke", Action::invoke}, {"setValue", Action::setValue}, {"defaultAction", Action::defaultAction},
    {"select", Action::select}, {"pointer", Action::pointer}, {"keyboard", Action::keyboard},
    {"activate", Action::activate}, {"clipboard", Action::clipboard}}};

constexpr std::pair<std::string_view, std::string_view> aliases[] = {
    {"return", "enter"}, {"esc", "escape"}, {"del", "delete"}, {"ins", "insert"}, {"control", "ctrl"}
};
constexpr std::string_view namedKeys[] = {
    "enter", "tab", "escape", "space", "backspace", "delete", "insert", "home", "end", "pageup", "pagedown",
    "left", "up", "right", "down", "apps", "multiply", "add", "subtract", "decimal", "divide", "shift", "ctrl", "alt"
};

std::string lower(std::string_view text) {
    std::string result(text);
    for (auto& c : result) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return result;
}

bool digits(std::string_view text) {
    return !text.empty() && std::all_of(text.begin(), text.end(), [](char c) { return c >= '0' && c <= '9'; });
}

int number(std::string_view text) {
    int value = 0;
    for (char c : text) value = value * 10 + (c - '0');
    return value;
}

long long integer(const Json& request, const char* key, std::optional<long long> fallback, long long min,
                  long long max) {
    const auto value = request.find(key);
    if (value == request.end()) {
        if (!fallback) throw invalid();
        return *fallback;
    }
    if (!value->is_number_integer()) throw invalid();
    if (value->is_number_unsigned()) {
        const auto unsignedValue = value->get<std::uint64_t>();
        if (unsignedValue > static_cast<std::uint64_t>(max)) throw invalid();
        return static_cast<long long>(unsignedValue);
    }
    const auto result = value->get<std::int64_t>();
    if (result < min || result > max) throw invalid();
    return result;
}

const std::string& string(const Json& request, const char* key, std::size_t limit) {
    const auto value = request.find(key);
    if (value == request.end() || !value->is_string()) throw invalid();
    const auto& text = value->get_ref<const std::string&>();
    if (utf16Length(text) > limit || isBlank(text)) throw invalid();
    return text;
}

template <typename T, std::size_t N>
T choice(const Json& request, const char* key, T fallback, const std::array<std::pair<const char*, T>, N>& names) {
    const auto value = request.find(key);
    if (value == request.end()) return fallback;
    if (!value->is_string()) throw invalid();
    for (const auto& [name, result] : names) {
        if (value->get_ref<const std::string&>() == name) return result;
    }
    throw invalid();
}

InputPoint point(const Json& request, const char* key) {
    const auto value = request.find(key);
    if (value == request.end() || !value->is_object()) throw invalid();
    InputPoint result;
    result.x = static_cast<long>(integer(*value, "x", std::nullopt, INT_MIN, INT_MAX));
    result.y = static_cast<long>(integer(*value, "y", std::nullopt, INT_MIN, INT_MAX));
    if (!value->contains("space")) throw invalid();
    result.space = choice<Space, 3>(*value, "space", Space::screen,
                                    {{{"screen", Space::screen}, {"window", Space::window}, {"client", Space::client}}});
    return result;
}

double fraction(const Json& position, const char* key) {
    const auto value = position.find(key);
    if (value == position.end() || !value->is_number()) throw invalid();
    const auto result = value->get<double>();
    if (!(result >= 0.0 && result <= 1.0)) throw invalid();
    return result;
}

long rounded(double value) { return static_cast<long>(roundHalfUp(value)); }
} // namespace

std::optional<InputOp> parseInputOp(std::string_view op) {
    for (const auto& [name, value] : inputOps) {
        if (op == name) return value;
    }
    return {};
}

const char* inputOpName(InputOp op) {
    for (const auto& [name, value] : inputOps) {
        if (op == value) return name;
    }
    return "invalid";
}

Action inputAction(InputOp op) {
    if (op == InputOp::activateWindow) return Action::activate;
    return isKeyboard(op) ? Action::keyboard : Action::pointer;
}

bool isKeyboard(InputOp op) {
    return op == InputOp::keyPress || op == InputOp::keyDown || op == InputOp::keyUp || op == InputOp::typeText;
}

bool isInputOperation(std::string_view op) { return parseInputOp(op).has_value(); }

bool isInputAction(Action action) {
    return action == Action::pointer || action == Action::keyboard || action == Action::activate || action == Action::clipboard;
}

bool allowsInput(const std::set<Action>& actions) {
    return std::any_of(actions.begin(), actions.end(), isInputAction);
}

std::optional<Action> parseActionName(std::string_view name) {
    for (const auto& [text, action] : actionNames) {
        if (name == text) return action;
    }
    return {};
}

const char* actionName(Action action) {
    for (const auto& [text, value] : actionNames) {
        if (action == value) return text;
    }
    return "invalid";
}

bool isModifier(std::string_view name) { return name == "shift" || name == "ctrl" || name == "alt"; }

std::optional<Key> parseKeyName(std::string_view name) {
    const auto key = lower(name);
    if (key.size() == 1 && ((key[0] >= 'a' && key[0] <= 'z') || (key[0] >= '0' && key[0] <= '9')))
        return Key{key};
    if (key.size() >= 2 && key.size() <= 3 && key[0] == 'f' && digits(key.substr(1)) && key[1] != '0') {
        const int index = number(key.substr(1));
        if (index >= 1 && index <= 24) return Key{key};
    }
    if (key.size() == 7 && key.compare(0, 6, "numpad") == 0 && digits(key.substr(6))) return Key{key};
    for (const auto& alias : aliases)
        if (key == alias.first) return Key{std::string(alias.second)};
    for (const auto named : namedKeys)
        if (key == named) return Key{key};
    return {};
}

bool shellShortcut(const std::set<std::string>& modifiers, std::string_view key) {
    const bool alt = modifiers.count("alt") || key == "alt";
    const bool control = modifiers.count("ctrl") || key == "ctrl";
    return (alt && key == "tab") || (key == "escape" && (alt || control));
}
Chord parseChord(std::string_view text) {
    std::vector<Key> parts;
    std::size_t start = 0;
    for (;;) {
        const auto end = text.find('+', start);
        const auto part = text.substr(start, end == std::string_view::npos ? std::string_view::npos : end - start);
        const auto key = parseKeyName(part);
        if (part.empty() || !key) throw invalid();
        parts.push_back(*key);
        if (end == std::string_view::npos) break;
        start = end + 1;
    }
    Chord chord;
    chord.key = parts.back();
    parts.pop_back();
    std::set<std::string> modifiers;
    for (const auto& part : parts) {
        // Only modifiers precede the key, each once.
        if (!isModifier(part.name) || !modifiers.insert(part.name).second) throw invalid();
        chord.modifiers.push_back(part);
    }
    if (isModifier(chord.key.name) && modifiers.count(chord.key.name)) throw invalid();
    if (shellShortcut(modifiers, chord.key.name)) throw invalid();
    return chord;
}


std::u16string typedText(std::string_view utf8) {
    std::u16string result;
    std::size_t i = 0;
    while (i < utf8.size()) {
        const auto lead = static_cast<unsigned char>(utf8[i]);
        const int extra = lead < 0x80 ? 0 : lead >= 0xF0 ? 3 : lead >= 0xE0 ? 2 : 1;
        if (i + static_cast<std::size_t>(extra) >= utf8.size()) throw invalid();
        std::uint32_t point = extra ? (lead & (0x3F >> extra)) : lead;
        for (int k = 1; k <= extra; ++k) point = (point << 6) | (static_cast<unsigned char>(utf8[i + k]) & 0x3F);
        i += static_cast<std::size_t>(extra) + 1;
        if (point == '\r') {
            if (i < utf8.size() && utf8[i] == '\n') ++i;
            result.push_back(u'\r');
        } else if (point == '\n') {
            result.push_back(u'\r');
        } else if (point == '\t') {
            result.push_back(u'\t');
        } else if (point < 0x20 || point == 0x7F || (point >= 0xD800 && point <= 0xDFFF) || point > 0x10FFFF) {
            throw invalid();
        } else if (point > 0xFFFF) {
            point -= 0x10000;
            result.push_back(static_cast<char16_t>(0xD800 + (point >> 10)));
            result.push_back(static_cast<char16_t>(0xDC00 + (point & 0x3FF)));
        } else {
            result.push_back(static_cast<char16_t>(point));
        }
    }
    return result;
}

InputCommand parseInputCommand(const Json& request, InputOp op) {
    InputCommand command;
    command.op = op;
    command.quietMs = static_cast<int>(integer(request, "quietMs", 500, 0, 10000));
    if (op == InputOp::clickElement) {
        command.ref = string(request, "ref", 128);
    } else {
        command.window = string(request, "windowId", 256);
        if (command.window.find('\0') != std::string::npos) throw invalid();
        command.processId = static_cast<int>(integer(request, "processId", std::nullopt, 1, INT_MAX));
    }
    const auto button = [&] {
        command.button = choice<Button, 3>(request, "button", Button::left,
            {{{"left", Button::left}, {"right", Button::right}, {"middle", Button::middle}}});
    };
    switch (op) {
    case InputOp::activateWindow:
        break;
    case InputOp::pointerMove:
        command.point = point(request, "point");
        break;
    case InputOp::pointerClick:
        command.point = point(request, "point");
        button();
        command.clicks = static_cast<int>(integer(request, "clicks", 1, 1, 2));
        break;
    case InputOp::pointerDrag:
        command.from = point(request, "from");
        command.to = point(request, "to");
        button();
        command.steps = static_cast<int>(integer(request, "steps", 10, 1, 100));
        command.stepDelayMs = static_cast<int>(integer(request, "stepDelayMs", 10, 0, 100));
        // Keeps a drag well inside the 10-second request budget.
        if (command.steps * command.stepDelayMs > 5000) throw invalid();
        break;
    case InputOp::pointerScroll:
        command.point = point(request, "point");
        command.delta = static_cast<int>(integer(request, "delta", std::nullopt, -20, 20));
        if (command.delta == 0) throw invalid();
        command.horizontal = choice<bool, 2>(request, "axis", false, {{{"vertical", false}, {"horizontal", true}}});
        break;
    case InputOp::keyPress:
        command.keys = parseChord(string(request, "keys", 64));
        break;
    case InputOp::keyDown:
    case InputOp::keyUp: {
        const auto key = parseKeyName(string(request, "key", 64));
        if (!key) throw invalid();
        command.keys.key = *key;
        break;
    }
    case InputOp::typeText: {
        const auto text = request.find("text");
        if (text == request.end() || !text->is_string()) throw invalid();
        const auto& raw = text->get_ref<const std::string&>();
        const auto units = utf16Length(raw);
        if (units < 1 || units > 1024) throw invalid();
        command.text = typedText(raw);
        command.textMethod = choice<TextMethod, 4>(request, "method", TextMethod::unicode,
                {{{"unicode", TextMethod::unicode}, {"virtualKey", TextMethod::virtualKey},
                  {"scanCode", TextMethod::scanCode}, {"clipboard", TextMethod::clipboard}}});
        command.intervalMs = static_cast<int>(integer(request, "intervalMs", 0, 0, 50));
        if (command.textMethod == TextMethod::clipboard) {
            if (command.intervalMs || command.text.find_first_of(u"\r\t") != std::u16string::npos) throw invalid();
            command.clipboardTimeoutMs = static_cast<int>(integer(request, "clipboardTimeoutMs", 1000, 50, 5000));
        }
        break;
    }
    case InputOp::clickElement: {
        button();
        command.clicks = static_cast<int>(integer(request, "clicks", 1, 1, 2));
        const auto position = request.find("position");
        if (position != request.end()) {
            if (!position->is_object()) throw invalid();
            command.fx = fraction(*position, "x");
            command.fy = fraction(*position, "y");
        }
        const auto weak = request.find("acceptWeakReference");
        if (weak != request.end()) {
            if (!weak->is_boolean()) throw invalid();
            command.acceptWeakReference = weak->get<bool>();
        }
        break;
    }
    }
    return command;
}

const char* textMethodName(TextMethod method) {
    switch (method) {
    case TextMethod::virtualKey: return "virtualKey";
    case TextMethod::scanCode: return "scanCode";
    case TextMethod::clipboard: return "clipboard";
    default: return "unicode";
    }
}

long long roundHalfUp(double value) { return static_cast<long long>(std::floor(value + 0.5)); }

std::int32_t normalizeAbsolute(long long p, long long origin, long long size) {
    if (size <= 0) return 0;
    const long long scaled = (p - origin) * 65536;
    long long result = scaled / size;
    if (scaled > 0 && scaled % size != 0) ++result;
    return static_cast<std::int32_t>(result);
}

bool contains(const Bounds& area, const ScreenPoint& point) {
    return point.x >= area.x && point.y >= area.y && point.x - static_cast<long long>(area.x) < area.width
        && point.y - static_cast<long long>(area.y) < area.height;
}

const char* mappingName(BoundsMapping mapping) {
    switch (mapping) {
    case BoundsMapping::physical: return "physical";
    case BoundsMapping::scaled: return "scaled";
    case BoundsMapping::assumedPhysical: return "assumedPhysical";
    }
    return "physical";
}

bool physicalBoundsMatch(const Bounds& physical, const Bounds& backend) {
    return physical.width > 0 && physical.height > 0 && backend.width > 0 && backend.height > 0
        && std::abs(static_cast<double>(physical.width) - static_cast<double>(backend.width)) <= static_cast<double>(backend.width) * 0.01
        && std::abs(static_cast<double>(physical.height) - static_cast<double>(backend.height)) <= static_cast<double>(backend.height) * 0.01
        && std::abs(backend.x - physical.x) <= 2 && std::abs(backend.y - physical.y) <= 2;
}

ElementPoint elementPoint(const Bounds& window, const std::optional<Bounds>& root, const Bounds& element,
                          bool scoped, std::string_view backend, double fx, double fy) {
    const Error unverified{"BOUNDS_UNVERIFIED", "The element bounds could not be matched to the window."};
    const auto inside = [&](const Bounds& rect, BoundsMapping mapping) {
        if (rect.width < 1 || rect.height < 1)
            throw Error("PRECONDITION_FAILED", "The element has no area on the screen.");
        return ElementPoint{{rect.x + rounded(fx * static_cast<double>(rect.width - 1)),
                             rect.y + rounded(fy * static_cast<double>(rect.height - 1))}, mapping};
    };
    if (scoped) {
        // A scoped capture has no window root to compare. Only the bridge is known to report logical pixels.
        if (backend == "JAB") throw unverified;
        return inside(element, BoundsMapping::assumedPhysical);
    }
    if (!root || window.width <= 0 || window.height <= 0 || root->width <= 0 || root->height <= 0) throw unverified;
    if (physicalBoundsMatch(window, *root))
        return inside(element, BoundsMapping::physical);
    const double sx = static_cast<double>(window.width) / static_cast<double>(root->width);
    const double sy = static_cast<double>(window.height) / static_cast<double>(root->height);
    if (std::abs(sx / sy - 1.0) > 0.02 || sx < 0.5 || sx > 4.0 || sy < 0.5 || sy > 4.0) throw unverified;
    const Bounds mapped{rounded(window.x + static_cast<double>(element.x - root->x) * sx),
                        rounded(window.y + static_cast<double>(element.y - root->y) * sy),
                        roundHalfUp(static_cast<double>(element.width) * sx),
                        roundHalfUp(static_cast<double>(element.height) * sy)};
    return inside(mapped, BoundsMapping::scaled);
}

void attachInput(Json& capabilities, InputDriver* driver, const std::set<Action>& actions) {
    if (!allowsInput(actions)) return;
    const auto status = driver ? driver->status() : InputStatus{};
    auto allowed = Json::array();
    std::vector<std::string> names;
    for (const auto action : actions) {
        if (isInputAction(action)) names.emplace_back(actionName(action));
    }
    std::sort(names.begin(), names.end());
    for (const auto& name : names) allowed.push_back(name);
    Json input{{"available", status.available}, {"allowedActions", std::move(allowed)},
               {"dpiAwareness", status.dpiAwareness}, {"integrity", status.integrity},
               {"inputDesktop", status.inputDesktop},
               {"virtualScreen", {{"x", status.virtualScreen.x}, {"y", status.virtualScreen.y},
                                  {"width", status.virtualScreen.width}, {"height", status.virtualScreen.height}}},
               {"monitors", status.monitors}, {"buttonsSwapped", status.buttonsSwapped}};
    if (!status.available) input["reason"] = status.reason;
    if (status.available && actions.count(Action::keyboard)) {
        input["textMethods"] = Json::array({textMethodName(TextMethod::unicode)});
        if (status.layoutText) {
            input["textMethods"].push_back(textMethodName(TextMethod::virtualKey));
            input["textMethods"].push_back(textMethodName(TextMethod::scanCode));
        }
        if (status.clipboardText && actions.count(Action::clipboard))
            input["textMethods"].push_back(textMethodName(TextMethod::clipboard));
    }
    capabilities["physicalInput"] = status.available;
    capabilities["input"] = std::move(input);
    if (!status.available) return;
    auto& operations = capabilities["operations"];
    for (const auto& [name, op] : inputOps) {
        if (actions.count(inputAction(op))) operations.push_back(name);
    }
}
} // namespace desktop
