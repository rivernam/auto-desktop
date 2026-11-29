#pragma once

#include "core/desktop_adapter.hpp"
#include "core/input.hpp"
#include "core/screen_capture.hpp"

#include <memory>

namespace desktop::x11 {
void initialize();
bool displayConfigured();
std::optional<std::uint64_t> processStart(int pid);
std::unique_ptr<DesktopAdapter> makeAdapter();
std::unique_ptr<InputDriver> makeInputDriver();
ScreenCaptureDriver makeCaptureDriver();
void validateWindow(const std::string& id);
}
