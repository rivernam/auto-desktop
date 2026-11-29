#include "core/multi_session.hpp"
#include "windows/input_driver.hpp"
#include "windows/jab_adapter.hpp"
#include "windows/msaa_adapter.hpp"
#include "windows/screen_capture.hpp"
#include "windows/uia_adapter.hpp"

#include <Windows.h>

#include <charconv>
#include <fcntl.h>
#include <io.h>
#include <iostream>

namespace {
using namespace desktop;

struct Policy {
    std::unordered_map<int, std::uint64_t> started;
    std::set<int> trustedMsaa;
    std::set<Action> actions;
    // An explicit choice. A Java Access Bridge failure is reported, never answered through UI Automation.
    bool jab = false;
    bool msaa = false;
    // UI Automation and Java Access Bridge side by side, each named by the request that uses it.
    bool multi = false;
    bool backendGiven = false;
    bool captureDesktop = false;
    bool captureWindow = false;
    std::wstring jabLibrary;
};

std::wstring widePath(std::string_view text) {
    const int units = MultiByteToWideChar(CP_ACP, MB_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()),
                                          nullptr, 0);
    std::wstring result(static_cast<std::size_t>(units > 0 ? units : 0), L'\0');
    if (units > 0) MultiByteToWideChar(CP_ACP, 0, text.data(), static_cast<int>(text.size()), result.data(), units);
    return result;
}

std::optional<Policy> parsePolicy(int argc, char** argv) {
    if (argc % 2 == 0) return {};
    Policy policy;
    for (int index = 1; index < argc; index += 2) {
        const std::string_view flag = argv[index];
        const std::string_view value = argv[index + 1];
        if (flag == "--allow-pid" || flag == "--trust-msaa-identity") {
            int pid = 0;
            const auto end = value.data() + value.size();
            const auto parsed = std::from_chars(value.data(), end, pid);
            if (parsed.ec != std::errc{} || parsed.ptr != end || pid <= 0) return {};
            if (flag == "--trust-msaa-identity") {
                policy.trustedMsaa.insert(pid);
                continue;
            }
            const auto started = windows::processStart(pid);
            if (!started) return {};
            policy.started[pid] = *started;
        } else if (flag == "--allow-action" && parseActionName(value)) {
            policy.actions.insert(*parseActionName(value));
        } else if (flag == "--allow-capture" && (value == "desktop" || value == "window")) {
            if (value == "desktop") policy.captureDesktop = true;
            else policy.captureWindow = true;
        } else if (flag == "--backend" && !policy.backendGiven
                   && (value == "uia" || value == "jab" || value == "msaa" || value == "multi")) {
            policy.backendGiven = true;
            policy.jab = value == "jab";
            policy.msaa = value == "msaa";
            policy.multi = value == "multi";
        } else if (flag == "--jab-dll" && policy.jabLibrary.empty() && !value.empty()) {
            policy.jabLibrary = widePath(value);
            // A relative path would be resolved against the working directory.
            if (policy.jabLibrary.size() < 3 || policy.jabLibrary[1] != L':'
                || (policy.jabLibrary[2] != L'\\' && policy.jabLibrary[2] != L'/')) return {};
        } else {
            return {};
        }
    }
    if (!policy.jabLibrary.empty() && !policy.jab && !policy.multi) return {};
    if (!policy.trustedMsaa.empty() && !policy.msaa && !policy.multi) return {};
    for (const int pid : policy.trustedMsaa) if (!policy.started.count(pid)) return {};
    return policy;
}
} // namespace

int main(int argc, char** argv) {
    try {
        auto policy = parsePolicy(argc, argv);
        if (!policy) {
            std::cerr << "Usage: cpp-agent.exe [--allow-pid PID] "
                         "[--allow-action invoke|setValue|defaultAction|select|pointer|keyboard|activate|clipboard] "
                         "[--allow-capture desktop|window] "
                         "[--backend uia|jab|msaa|multi] [--jab-dll ABSOLUTE_DLL_PATH] [--trust-msaa-identity PID]\n"
                         "Each allowed PID must identify a running process with a readable start time.\n";
            return 2;
        }
        if (_setmode(_fileno(stdin), _O_BINARY) == -1 || _setmode(_fileno(stdout), _O_BINARY) == -1)
            return 1;
        std::ios::sync_with_stdio(false);
        std::cin.tie(nullptr);
        const bool jab = policy->jab;
        int status = 0;
        {
            // Physical input exists only in a session that allows it. It outlives the workers that use it,
            // so its destructor releases held keys after the last request.
            std::unique_ptr<InputDriver> input;
            if (allowsInput(policy->actions)) input = windows::makeInputDriver();
            const SessionWorker::AdapterFactory bridge = [library = policy->jabLibrary] {
                return windows::makeJabAdapter(library);
            };
            AllowedProcess allowed = [started = std::move(policy->started)](int pid) {
                const auto known = started.find(pid);
                return known != started.end() && windows::processStart(pid) == known->second;
            };
            ScreenCaptureSession capture(policy->captureDesktop, policy->captureWindow, allowed,
                                         windows::makeScreenCaptureDriver());
            const SessionWorker::AdapterFactory msaa = [trusted = std::move(policy->trustedMsaa), allowed] {
                return windows::makeMsaaAdapter([trusted, allowed](int pid) {
                    return trusted.count(pid) != 0 && allowed(pid);
                });
            };
            // Unloading Java Access Bridge sends untimed messages to every JVM, so library detach is skipped.
            const auto endWithoutDetach = [] { TerminateProcess(GetCurrentProcess(), 1); };
            std::optional<SessionWorker> single;
            std::optional<MultiSession> several;
            std::function<Json(Json)> handle;
            if (policy->multi) {
                // The bridge is not restarted in place: a retired bridge session may have left its
                // library loaded for a silent JVM.
                several.emplace(std::vector<MultiSession::Backend>{{"UIA", windows::makeAdapter, true},
                                                                   {"JAB", bridge, false},
                                                                   {"MSAA", msaa, true}},
                                windows::sessionToken(), std::move(allowed), std::move(policy->actions), requestBudget,
                                input.get(), windows::validateInputWindowId);
                several->onAbandon(endWithoutDetach);
                handle = [&several](Json request) { return several->handle(std::move(request)); };
            } else {
                single.emplace(jab ? bridge : policy->msaa ? msaa : SessionWorker::AdapterFactory(windows::makeAdapter),
                               windows::sessionToken(), std::move(allowed), std::move(policy->actions),
                               requestBudget, jab ? "JAB" : policy->msaa ? "MSAA" : "UIA", nullptr,
                               InputSupport{input.get(), true, windows::validateInputWindowId});
                if (jab) single->onAbandon(endWithoutDetach);
                handle = [&single](Json request) { return single->handle(std::move(request)); };
            }
            std::string frame;
            std::uint64_t sequence = 0;
            while (status == 0 && readFrame(std::cin, frame)) {
                const auto start = Clock::now();
                auto request = parseFrame(frame);
                const auto* captureOp = screenOperation(request);
                const auto* op = captureOp ? captureOp : operation(request);
                auto reply = captureOp ? capture.handle(request, captureOp) : handle(std::move(request));
                if (std::string_view(op) == "getCapabilities" && reply.at("ok").get<bool>()) {
                    auto captureCaps = capture.capabilities();
                    reply["result"]["screenshot"] = !captureCaps["allowedScopes"].empty();
                    reply["result"]["screenCapture"] = std::move(captureCaps);
                }
                const auto code = reply.at("ok").get<bool>() ? "OK" : reply.at("error").at("code").get<std::string>();
                std::cerr << "seq=" << ++sequence << " op=" << op << " status=" << code << " elapsedMs="
                          << std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count() << '\n';
                std::cout << reply.dump() << '\n' << std::flush;
                if (!std::cout) status = 1;
            }
            if (status == 0 && std::cin.bad()) status = 1;
        }
        if (windows::jabDetachWouldBlock()) {
            std::cout.flush();
            std::cerr.flush();
            TerminateProcess(GetCurrentProcess(), static_cast<UINT>(status));
        }
        return status;
    } catch (const std::exception&) {
        std::cerr << "The native agent could not run the session.\n";
        return 1;
    }
}
