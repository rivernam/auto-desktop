package dev.desktop;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Function;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.platform.win32.GDI32;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.*;
import com.sun.jna.platform.win32.WinGDI.BITMAPINFO;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.platform.win32.WinUser.MONITORINFOEX;
import dev.desktop.InputGeometry.Rect;
import java.awt.Rectangle;
import java.awt.geom.Area;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntPredicate;

import static dev.desktop.ScreenCaptureSession.*;
import static dev.desktop.WindowsInputDriver.optional;

/** Acquires unencoded, top-down BGRX desktop pixels in the physical input coordinate space. */
final class WindowsScreenCapture {
    private static final int CAPTURE_BLIT = 0x40CC0020;

    static final class Frame {
        final Rect bounds;
        final byte[] pixels;

        Frame(Rect bounds, byte[] pixels) {
            this.bounds = bounds;
            this.pixels = pixels;
        }
    }

    static final class Target {
        final String scope, monitor;
        final long window;
        final int pid;
        final Rect region;
        final IntPredicate allowed;

        Target(String scope, String monitor, long window, int pid, Rect region, IntPredicate allowed) {
            this.scope = scope;
            this.monitor = monitor;
            this.window = window;
            this.pid = pid;
            this.region = region;
            this.allowed = allowed;
        }
    }

    private static final class Monitor {
        final String id;
        final Rect rect;
        final boolean primary;

        Monitor(MONITORINFOEX info) {
            id = Native.toString(info.szDevice);
            rect = rect(info.rcMonitor);
            primary = (info.dwFlags & 1) != 0;
        }

        ObjectNode json() {
            return bounds(rect).put("monitorId", id).put("primary", primary);
        }

        boolean sameAs(Monitor other) {
            return id.equals(other.id) && primary == other.primary && same(rect, other.rect);
        }
    }

    static ObjectNode listMonitors() {
        boolean singleMonitor = prepare();
        List<Monitor> monitors = monitors(singleMonitor);
        ObjectNode result = object().set("virtualBounds", bounds(virtualBounds(monitors)));
        var entries = result.putArray("monitors");
        monitors.forEach(m -> entries.add(m.json()));
        requireDesktop();
        return result;
    }

    static Frame capture(Target target) {
        if (target.pid != 0 && !target.allowed.test(target.pid))
            throw error("PERMISSION_DENIED", "The window process must be allowed.");
        boolean singleMonitor = prepare();
        List<Monitor> monitors = monitors(singleMonitor);
        Rect virtual = virtualBounds(monitors);
        Rect area;
        switch (target.scope) {
            case "desktop": area = virtual; break;
            case "monitor":
                area = monitors.stream().filter(m -> m.id.equalsIgnoreCase(target.monitor)).findFirst()
                        .orElseThrow(() -> error("MONITOR_NOT_FOUND", "The monitor is no longer available.")).rect;
                break;
            case "window": area = windowBounds(target); break;
            default: area = target.region;
        }
        long width = (long) area.right - area.left;
        long height = (long) area.bottom - area.top;
        if (width <= 0 || height <= 0 || width > MAX_PIXELS || height > MAX_PIXELS || width * height > MAX_PIXELS)
            throw error("CAPTURE_TOO_LARGE", "The capture exceeds its pixel limit.");
        if (!inside(virtual, area)) throw error("CAPTURE_UNAVAILABLE", "The rectangle extends outside the desktop.");
        List<Rect> patches = new ArrayList<>();
        Area uncovered = target.pid != 0 ? new Area(awt(area)) : null;
        for (Monitor monitor : monitors) {
            Rect patch = intersection(monitor.rect, area);
            if (patch != null) {
                patches.add(patch);
                if (uncovered != null) uncovered.subtract(new Area(awt(patch)));
            }
        }
        if (patches.isEmpty() || (uncovered != null && !uncovered.isEmpty()))
            throw error("CAPTURE_UNAVAILABLE", "The target has unavailable display pixels.");
        byte[] pixels = grab(area, patches);
        requireDesktop();
        List<Monitor> after = monitors(singleMonitor);
        if (monitors.size() != after.size()) throw changed();
        for (int i = 0; i < monitors.size(); i++)
            if (!monitors.get(i).sameAs(after.get(i))) throw changed();
        if (target.pid != 0 && !same(area, windowBounds(target))) throw changed();
        boolean nonBlack = false;
        for (int i = 0; i < pixels.length; i += 4) {
            int rgb = pixels[i] | pixels[i + 1] | pixels[i + 2];
            pixels[i + 3] = 0;
            if (rgb != 0) nonBlack = true;
        }
        if (!nonBlack) throw error("CAPTURE_UNAVAILABLE", "GDI returned an entirely black frame.");
        return new Frame(area, pixels);
    }

    private static byte[] grab(Rect area, List<Rect> patches) {
        GDI32 gdi = GDI32.INSTANCE;
        HDC display = User32.INSTANCE.GetDC(null);
        if (display == null) throw failed();
        HDC memory = null;
        HBITMAP dib = null;
        HANDLE old = null;
        try {
            memory = gdi.CreateCompatibleDC(display);
            if (memory == null) throw failed();
            BITMAPINFO info = new BITMAPINFO();
            info.bmiHeader.biWidth = area.width();
            info.bmiHeader.biHeight = -area.height();
            info.bmiHeader.biPlanes = 1;
            info.bmiHeader.biBitCount = 32;
            PointerByReference bits = new PointerByReference();
            dib = gdi.CreateDIBSection(display, info, 0, bits, null, 0);
            Pointer pixels = bits.getValue();
            if (dib == null || pixels == null) throw failed();
            old = gdi.SelectObject(memory, dib);
            if (old == null) throw failed();
            int bytes = area.width() * area.height() * 4;
            pixels.clear(bytes);
            for (Rect patch : patches)
                if (!gdi.BitBlt(memory, patch.left - area.left, patch.top - area.top, patch.width(),
                        patch.height(), display, patch.left, patch.top, CAPTURE_BLIT)) throw failed();
            if (optional("gdi32", "GdiFlush").invokeInt(new Object[0]) == 0) throw failed();
            return pixels.getByteArray(0, bytes);
        } finally {
            if (old != null) gdi.SelectObject(memory, old);
            if (memory != null) gdi.DeleteDC(memory);
            if (dib != null) gdi.DeleteObject(dib);
            User32.INSTANCE.ReleaseDC(null, display);
        }
    }

    private static Rect windowBounds(Target target) {
        User32 user = User32.INSTANCE;
        HWND window = new HWND(new Pointer(target.window));
        if (!user.IsWindow(window) || WindowsInputDriver.processOf(window) != target.pid
                || !window.equals(user.GetAncestor(window, 2)))
            throw error("WINDOW_NOT_FOUND", "No top-level window with that process and handle exists.");
        int own = WindowsInputDriver.integrity(Kernel32.INSTANCE.GetCurrentProcess());
        int other = WindowsInputDriver.integrityOf(target.pid);
        if (!target.allowed.test(target.pid) || own < 0 || other < 0 || other > own)
            throw error("PERMISSION_DENIED", "The target process is not authorized at this integrity level.");
        IntByReference affinity = new IntByReference();
        Function protection = optional("user32", "GetWindowDisplayAffinity");
        boolean protectedWindow = protection != null
                && protection.invokeInt(new Object[]{window, affinity}) != 0 && affinity.getValue() != 0;
        if (protectedWindow || !user.IsWindowVisible(window) || iconic(window) || cloaked(window)
                || (user.GetWindowLong(window, -20) & 0x80000) != 0)
            throw error("CAPTURE_UNAVAILABLE", "The window is hidden, minimized, layered or protected.");
        Rect rect = visibleBounds(window);
        if (rect == null) throw changed();
        DWORD previous = new DWORD(3); // GW_HWNDPREV
        int count = 0;
        for (HWND above = user.GetWindow(window, previous); above != null; above = user.GetWindow(above, previous)) {
            if (++count > 4096) throw changed();
            if (!user.IsWindowVisible(above) || iconic(above) || cloaked(above)) continue;
            Rect candidate = visibleBounds(above);
            if (candidate == null || intersection(candidate, rect) != null)
                throw error("CAPTURE_UNAVAILABLE", "The window is obscured or its visibility could not be verified.");
        }
        return rect;
    }

    private static boolean iconic(HWND window) {
        return optional("user32", "IsIconic").invokeInt(new Object[]{window}) != 0;
    }

    private static boolean cloaked(HWND window) {
        Function dwm = optional("dwmapi", "DwmGetWindowAttribute");
        IntByReference value = new IntByReference();
        return dwm != null && dwm.invokeInt(new Object[]{window, 14, value, 4}) == 0 && value.getValue() != 0;
    }

    private static Rect visibleBounds(HWND window) {
        RECT out = new RECT();
        Function dwm = optional("dwmapi", "DwmGetWindowAttribute");
        if (dwm != null && dwm.invokeInt(new Object[]{window, 9, out, out.size()}) == 0) return rect(out);
        return User32.INSTANCE.GetWindowRect(window, out) ? rect(out) : null;
    }

    private static List<Monitor> monitors(boolean singleMonitor) {
        List<Monitor> result = new ArrayList<>();
        boolean ok = User32.INSTANCE.EnumDisplayMonitors(null, null, (handle, dc, box, data) -> {
            MONITORINFOEX info = new MONITORINFOEX();
            if (!User32.INSTANCE.GetMonitorInfo(handle, info).booleanValue()) return 0;
            if (info.rcMonitor.right > info.rcMonitor.left && info.rcMonitor.bottom > info.rcMonitor.top)
                result.add(new Monitor(info));
            return 1;
        }, null).booleanValue();
        if (!ok || result.isEmpty()) throw error("CAPTURE_UNAVAILABLE", "No active display topology could be read.");
        if (result.size() != User32.INSTANCE.GetSystemMetrics(80)) // SM_CMONITORS excludes mirroring drivers.
            throw error("CAPTURE_UNAVAILABLE", "The display topology includes unverified or mirrored outputs.");
        if (singleMonitor && result.size() != 1)
            throw error("CAPTURE_UNAVAILABLE", "Per-monitor DPI awareness is required for this display topology.");
        result.sort(Comparator.comparing(m -> m.id));
        return result;
    }

    private static Rect virtualBounds(List<Monitor> monitors) {
        Rect result = monitors.get(0).rect;
        for (Monitor m : monitors)
            result = new Rect(Math.min(result.left, m.rect.left), Math.min(result.top, m.rect.top),
                    Math.max(result.right, m.rect.right), Math.max(result.bottom, m.rect.bottom));
        return result;
    }

    private static boolean prepare() {
        if (!Platform.isWindows()) throw error("CAPTURE_UNAVAILABLE", "GDI requires Windows.");
        requireDesktop();
        String awareness = WindowsInputDriver.preparePhysicalCoordinates();
        if (awareness.equals("unaware"))
            throw error("CAPTURE_UNAVAILABLE", "Physical display coordinates could not be ensured.");
        return awareness.equals("system") && optional("shcore", "GetProcessDpiAwareness") != null;
    }

    private static void requireDesktop() {
        Function query = optional("wtsapi32", "WTSQuerySessionInformationW");
        Function free = optional("wtsapi32", "WTSFreeMemory");
        PointerByReference result = new PointerByReference();
        IntByReference size = new IntByReference();
        if (query == null || free == null
                || query.invokeInt(new Object[]{null, -1, 8, result, size}) == 0)
            throw unavailableDesktop();
        Pointer state = result.getValue();
        try {
            if (state == null || size.getValue() < 4 || state.getInt(0) != 0
                    || !WindowsInputDriver.inputDesktopMatches()) throw unavailableDesktop();
        } finally {
            if (state != null) free.invokeVoid(new Object[]{state});
        }
    }

    private static Rect intersection(Rect a, Rect b) {
        Rect r = new Rect(Math.max(a.left, b.left), Math.max(a.top, b.top),
                Math.min(a.right, b.right), Math.min(a.bottom, b.bottom));
        return r.left < r.right && r.top < r.bottom ? r : null;
    }

    private static boolean inside(Rect a, Rect b) {
        return a.left <= b.left && a.top <= b.top && a.right >= b.right && a.bottom >= b.bottom;
    }

    private static boolean same(Rect a, Rect b) { return inside(a, b) && inside(b, a); }
    private static Rect rect(RECT r) { return new Rect(r.left, r.top, r.right, r.bottom); }
    private static Rectangle awt(Rect r) { return new Rectangle(r.left, r.top, r.width(), r.height()); }

    private static AgentException changed() {
        return error("CAPTURE_CHANGED", "Window or display geometry changed during capture.");
    }

    private static AgentException unavailableDesktop() {
        return error("CAPTURE_UNAVAILABLE", "The interactive input desktop is unavailable.");
    }

    private static AgentException failed() { return error("CAPTURE_FAILED", "A GDI operation failed."); }

    private WindowsScreenCapture() {}
}
