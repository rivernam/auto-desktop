#pragma once

#include "core/screen_capture.hpp"

namespace desktop::windows {
ScreenCaptureDriver makeScreenCaptureDriver();
std::vector<std::uint8_t> encodeScreen(ScreenFrame frame, const std::string& format, int quality);
}
