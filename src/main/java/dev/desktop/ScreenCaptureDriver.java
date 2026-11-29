package dev.desktop;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.InputGeometry.Rect;
import java.util.function.IntPredicate;

/** Native acquisition supplies physical coordinates and packed top-down BGRX pixels. */
interface ScreenCaptureDriver {
    String backend();
    boolean available();
    default void validateWindowId(String window) {}
    ObjectNode listMonitors();
    Frame capture(Target target);

    final class Frame {
        final Rect bounds;
        final byte[] pixels;

        Frame(Rect bounds, byte[] pixels) {
            this.bounds = bounds;
            this.pixels = pixels;
        }
    }

    final class Target {
        final String scope, monitor, window;
        final int pid;
        final Rect region;
        final IntPredicate allowed;

        Target(String scope, String monitor, String window, int pid, Rect region, IntPredicate allowed) {
            this.scope = scope;
            this.monitor = monitor;
            this.window = window;
            this.pid = pid;
            this.region = region;
            this.allowed = allowed;
        }
    }
}
