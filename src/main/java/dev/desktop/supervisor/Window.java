package dev.desktop.supervisor;

/** One row of the worker's window list. */
final class Window {
    final String windowId;
    final int processId;
    final String name;

    Window(String windowId, int processId, String name) {
        this.windowId = windowId;
        this.processId = processId;
        this.name = name;
    }
}
