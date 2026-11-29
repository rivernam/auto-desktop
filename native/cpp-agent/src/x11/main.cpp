#include "core/session_worker.hpp"
#include "x11/platform.hpp"

#include <charconv>
#include <iostream>
#include <random>
#include <sstream>

namespace {
using namespace desktop;

struct Policy {
    std::unordered_map<int, std::uint64_t> started;
    std::set<Action> actions;
    bool captureDesktop = false;
    bool captureWindow = false;
};

std::optional<Policy> policy(int argc, char** argv) {
    if (argc % 2 == 0) return {};
    Policy result;
    bool backend = false;
    for (int i = 1; i < argc; i += 2) {
        const std::string_view flag(argv[i]), value(argv[i + 1]);
        if (flag == "--allow-pid") {
            int pid = 0;
            const auto end = value.data() + value.size();
            const auto parsed = std::from_chars(value.data(), end, pid);
            if (parsed.ptr != end || parsed.ec != std::errc{}) return {};
            const auto started = x11::processStart(pid);
            if (!started) return {};
            result.started[pid] = *started;
        } else if (flag == "--allow-action") {
            const auto action = parseActionName(value);
            if (!action) return {};
            result.actions.insert(*action);
        } else if (flag == "--allow-capture" && value == "desktop") {
            result.captureDesktop = true;
        } else if (flag == "--allow-capture" && value == "window") {
            result.captureWindow = true;
        } else if (flag == "--backend" && !backend && value == "x11") {
            backend = true;
        } else {
            return {};
        }
    }
    return result;
}

std::string sessionToken() {
    std::random_device entropy;
    std::ostringstream value;
    value << std::hex << entropy() << '-' << entropy() << '-' << entropy();
    return value.str();
}

void capabilities(Json& values, ScreenCaptureSession& capture) {
    auto screen = capture.capabilities();
    values["screenshot"] = !screen["allowedScopes"].empty();
    values["screenCapture"] = std::move(screen);
    values["platform"] = "linux";
    values["sessionType"] = "x11";
    auto& operations = values["operations"];
    const auto setValue = std::find(operations.begin(), operations.end(), "setValue");
    if (setValue != operations.end()) operations.erase(setValue);
    if (values["available"] == true) operations.push_back("defaultAction");
    if (values.contains("input") && values["input"].contains("textMethods")) {
        auto& text = values["input"]["textMethods"];
        const auto scan = std::find(text.begin(), text.end(), "scanCode");
        if (scan != text.end()) text.erase(scan);
    }
}
}

int main(int argc, char** argv) {
    try {
        x11::initialize();
        auto options = policy(argc, argv);
        if (!options) {
            std::cerr << "Usage: cpp-agent [--backend x11] [--allow-pid PID] "
                         "[--allow-action NAME] [--allow-capture desktop|window]\n";
            return 2;
        }
        std::ios::sync_with_stdio(false);
        std::cin.tie(nullptr);
        const AllowedProcess allowed = [started = std::move(options->started)](int pid) {
            const auto known = started.find(pid);
            return known != started.end() && x11::processStart(pid) == known->second;
        };
        ScreenCaptureSession capture(options->captureDesktop, options->captureWindow, allowed, x11::makeCaptureDriver());
        auto input = allowsInput(options->actions) ? x11::makeInputDriver() : nullptr;
        SessionWorker worker(x11::makeAdapter, sessionToken(), allowed, std::move(options->actions),
                             requestBudget, "ATSPI", nullptr, InputSupport{input.get(), true, x11::validateWindow});
        std::string frame;
        std::uint64_t sequence = 0;
        while (readFrame(std::cin, frame)) {
            const auto start = Clock::now();
            auto request = parseFrame(frame);
            const auto* captureOp = screenOperation(request);
            const auto* op = captureOp ? captureOp : operation(request);
            auto reply = captureOp ? capture.handle(request, captureOp) : worker.handle(std::move(request));
            if (std::string_view(op) == "getCapabilities" && reply.at("ok").get<bool>())
                capabilities(reply["result"], capture);
            const auto code = reply.at("ok").get<bool>() ? "OK" : reply.at("error").at("code").get<std::string>();
            std::cerr << "seq=" << ++sequence << " op=" << op << " status=" << code << " elapsedMs="
                      << std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count() << '\n';
            std::cout << reply.dump(-1, ' ', false, Json::error_handler_t::replace) << '\n' << std::flush;
            if (!std::cout) return 1;
        }
        return std::cin.bad() ? 1 : 0;
    } catch (const std::exception&) {
        std::cerr << "The native agent could not run the session.\n";
        return 1;
    }
}
