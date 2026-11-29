package dev.desktop;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.unix.X11.Window;
import com.sun.jna.platform.unix.X11.XImage;
import dev.desktop.InputGeometry.Rect;

import static dev.desktop.ScreenCaptureSession.bounds;
import static dev.desktop.ScreenCaptureSession.error;
import static dev.desktop.ScreenCaptureSession.object;

/** Reads X11 root drawable pixels. A black native image is valid if XGetImage succeeded. */
final class LinuxScreenCapture implements ScreenCaptureDriver {
    @Structure.FieldOrder({"width", "height", "offset", "format", "data", "byteOrder",
            "bitmapUnit", "bitmapBitOrder", "bitmapPad", "depth", "stride", "bitsPerPixel",
            "redMask", "greenMask", "blueMask"})
    public static class ImageHeader extends Structure {
        public int width, height, offset, format;
        public Pointer data;
        public int byteOrder, bitmapUnit, bitmapBitOrder, bitmapPad, depth, stride, bitsPerPixel;
        public NativeLong redMask, greenMask, blueMask;

        ImageHeader(Pointer address) { super(address); read(); }
    }

    @Override public String backend() { return "x11"; }

    @Override public boolean available() { return LinuxX11.configured(); }

    @Override public void validateWindowId(String window) { LinuxX11.window(window); }

    @Override public ObjectNode listMonitors() {
        try (LinuxX11 connection = open()) {
            Rect region = connection.screenBounds();
            ObjectNode result = object().set("virtualBounds", bounds(region));
            result.putArray("monitors").add(bounds(region)
                    .put("monitorId", monitorId(connection)).put("primary", true));
            return result;
        }
    }

    @Override public Frame capture(Target target) {
        if (target.pid != 0 && !target.allowed.test(target.pid)) throw denied();
        try (LinuxX11 connection = open()) {
            connection.clearErrors();
            XImage image = null;
            try {
                Rect region;
                connection.x.XGrabServer(connection.display);
                try {
                    checkSaver(connection);
                    Rect full = connection.screenBounds();
                    region = requestedRegion(connection, target, full);
                    if (region.width() <= 0 || region.height() <= 0
                            || (long) region.width() * region.height() > ScreenCaptureSession.MAX_PIXELS)
                        throw error("CAPTURE_TOO_LARGE", "The capture exceeds its pixel limit.");
                    if (!full.contains(region.left, region.top) || !full.contains(region.right - 1, region.bottom - 1))
                        throw unavailable();
                    image = connection.x.XGetImage(connection.display, connection.root,
                            region.left, region.top, region.width(), region.height(), new NativeLong(-1), 2); // ZPixmap
                    if (!connection.synced() || image == null || image.getPointer() == null)
                        throw error("CAPTURE_FAILED", "XGetImage could not read the requested pixels.");
                    checkSaver(connection);
                    if (target.pid != 0 && !target.allowed.test(target.pid))
                        throw error("CAPTURE_CHANGED", "The X11 window process is no longer authorized.");
                } finally {
                    connection.x.XUngrabServer(connection.display);
                    connection.x.XFlush(connection.display);
                }
                return new Frame(region, pixels(new ImageHeader(image.getPointer()), region.width(), region.height()));
            } finally {
                if (image != null && image.getPointer() != null) connection.x.XDestroyImage(image);
            }
        }
    }

    private static Rect requestedRegion(LinuxX11 connection, Target target, Rect full) {
        switch (target.scope) {
            case "monitor":
                if (!monitorId(connection).equals(target.monitor))
                    throw error("MONITOR_NOT_FOUND", "The Linux X11 screen ID is unavailable.");
                return full;
            case "window": return windowRegion(connection, target);
            case "region": return target.region;
            default: return full;
        }
    }

    private static String monitorId(LinuxX11 connection) { return "x11:screen-" + connection.screen; }

    private static LinuxX11 open() {
        LinuxX11 result = LinuxX11.open();
        if (result == null) throw error("CAPTURE_UNAVAILABLE", "A local X11 user session is unavailable.");
        try {
            checkSaver(result);
            return result;
        } catch (RuntimeException failure) {
            result.close();
            throw failure;
        }
    }

    private static void checkSaver(LinuxX11 x) {
        LinuxX11.SaverState saver = x.saverState();
        if (saver != null && saver.active) throw unavailable();
    }

    private static Rect windowRegion(LinuxX11 x, Target target) {
        Window window = LinuxX11.window(target.window);
        if (x.verifiedPid(window) != target.pid || !x.windows().contains(window))
            throw error("WINDOW_NOT_FOUND", "The X11 window and process identity do not match.");
        if (!target.allowed.test(target.pid)) throw denied();
        Rect region = x.visibleBounds(window);
        if (region == null || !x.foreground(window) || !x.uncovered(window, region)) throw unavailable();
        return region;
    }

    private static byte[] pixels(ImageHeader header, int width, int height) {
        int bytesPerPixel = header.bitsPerPixel / 8;
        if ((header.bitsPerPixel != 16 && header.bitsPerPixel != 24 && header.bitsPerPixel != 32)
                || header.width != width || header.height != height || header.offset != 0 || header.format != 2
                || header.data == null || header.stride < width * bytesPerPixel
                || (long) header.stride * height > (long) ScreenCaptureSession.MAX_PIXELS * 4 + 3L * height
                || (header.byteOrder != 0 && header.byteOrder != 1))
            throw unavailable();
        Channel red = new Channel(header.redMask), green = new Channel(header.greenMask), blue = new Channel(header.blueMask);
        byte[] output = new byte[width * height * 4];
        if (bytesPerPixel == 4 && header.byteOrder == 0 && header.stride == width * 4
                && blue.mask == 0xff && green.mask == 0xff00 && red.mask == 0xff0000) {
            header.data.read(0, output, 0, output.length);
            for (int i = 3; i < output.length; i += 4) output[i] = 0;
            return output;
        }
        byte[] row = new byte[width * bytesPerPixel];
        int out = 0;
        for (int y = 0; y < height; y++) {
            header.data.read((long) y * header.stride, row, 0, row.length);
            for (int x = 0; x < row.length; x += bytesPerPixel) {
                long value = 0;
                for (int i = 0; i < bytesPerPixel; i++) {
                    int address = header.byteOrder == 0 ? x + i : x + bytesPerPixel - 1 - i;
                    value |= (long) (row[address] & 0xff) << (i * 8);
                }
                output[out++] = blue.read(value);
                output[out++] = green.read(value);
                output[out++] = red.read(value);
                out++;
            }
        }
        return output;
    }

    private static final class Channel {
        final long mask, max;
        final int shift;

        Channel(NativeLong field) {
            mask = field.longValue() & 0xffffffffL;
            if (mask == 0) throw unavailable();
            shift = Long.numberOfTrailingZeros(mask);
            max = mask >>> shift;
            if ((max & (max + 1)) != 0) throw unavailable();
        }

        byte read(long value) { return (byte) ((((value & mask) >>> shift) * 255 + max / 2) / max); }
    }

    private static AgentException denied() {
        return error("PERMISSION_DENIED", "The X11 target process is not allowed.");
    }

    private static AgentException unavailable() {
        return error("CAPTURE_UNAVAILABLE", "The X11 pixels or window visibility could not be verified.");
    }
}
