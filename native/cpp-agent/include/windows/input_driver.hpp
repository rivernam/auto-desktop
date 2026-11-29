#pragma once

#include "core/input.hpp"

#include <memory>

namespace desktop::windows {
// SendInput with the checks of docs/PHYSICAL-INPUT.md. Low-level hooks are installed only when the
// first input of the session is about to leave. Nothing is installed or sent by construction or status().
std::unique_ptr<InputDriver> makeInputDriver();
void validateInputWindowId(const std::string& window);
// For a dedicated screen capture thread. The physical coordinate context lasts until it exits.
// Returns 0 for unverified, 1 for system DPI, or 2 for per-monitor DPI or a single system DPI.
int prepareCaptureCoordinates();
bool captureOnInputDesktop();
bool captureIntegrityAllowed(int pid);
}
