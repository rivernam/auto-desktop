package dev.desktop.supervisor;

import java.util.List;

/** The worker's window list, with the error codes of backends that could not list their windows. */
final class WindowList {
    final List<Window> windows;
    final List<String> failedBackendCodes;

    WindowList(List<Window> windows, List<String> failedBackendCodes) {
        this.windows = List.copyOf(windows);
        this.failedBackendCodes = List.copyOf(failedBackendCodes);
    }
}
