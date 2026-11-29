package dev.desktop;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.unix.X11;
import com.sun.jna.platform.unix.X11.Atom;
import com.sun.jna.platform.unix.X11.AtomByReference;
import com.sun.jna.platform.unix.X11.Display;
import com.sun.jna.platform.unix.X11.Window;
import com.sun.jna.platform.unix.X11.WindowByReference;
import com.sun.jna.platform.unix.X11.XWindowAttributes;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.NativeLongByReference;
import com.sun.jna.ptr.PointerByReference;
import dev.desktop.InputGeometry.Rect;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A local X server connection. Its XIDs and physical coordinates are confined to one screen. */
final class LinuxX11 implements AutoCloseable {
    interface Xlib extends X11 {
        int XInitThreads();
        int XGetInputFocus(Display display, WindowByReference focus, IntByReference revert);
        Atom XInternAtom(Display display, String name, int onlyIfExists);
        int XGrabServer(Display display);
        int XUngrabServer(Display display);
        int XGetPointerMapping(Display display, byte[] mapping, int limit);
        XImage XGetImage(Display display, Window window, int x, int y, int width, int height,
                         NativeLong planeMask, int format);
        byte XKeysymToKeycode(Display display, NativeLong keysym);
        NativeLong XkbKeycodeToKeysym(Display display, byte keycode, int group, int level);
        int XkbGetState(Display display, int device, Pointer state);
    }

    public interface Resource extends com.sun.jna.Library {
        int XResQueryVersion(Display display, IntByReference major, IntByReference minor);
        int XResQueryClientIds(Display display, NativeLong count, XResSpec specs,
                               NativeLongByReference ids, PointerByReference values);
        int XResGetClientPid(Pointer value);
        void XResClientIdsDestroy(NativeLong count, Pointer values);
    }

    public interface Xss extends com.sun.jna.Library {
        Pointer XScreenSaverAllocInfo();
        int XScreenSaverQueryInfo(Display display, Window drawable, Pointer info);
    }

    static final class SaverState {
        final boolean active;
        final long idleMillis;

        SaverState(boolean active, long idleMillis) {
            this.active = active;
            this.idleMillis = idleMillis;
        }
    }

    @Structure.FieldOrder({"client", "mask"})
    public static class XResSpec extends Structure {
        public NativeLong client;
        public NativeLong mask;
    }

    private static final NativeLong ZERO = new NativeLong(0);
    private static final Atom CARDINAL = new Atom(6), STRING = new Atom(31), WINDOW = new Atom(33);
    private static final ThreadLocal<Boolean> ERROR = ThreadLocal.withInitial(() -> false);
    private static final X11.XErrorHandler ERROR_HANDLER = (display, event) -> { ERROR.set(true); return 0; };

    private static final class Bindings {
        static final Xlib X = load();
        static final Resource RES = optional("XRes", Resource.class);
        static final Xss SAVER = optional("Xss", Xss.class);

        private static Xlib load() {
            Xlib api = optional("X11", Xlib.class);
            if (api == null || api.XInitThreads() == 0) return null;
            api.XSetErrorHandler(ERROR_HANDLER);
            return api;
        }
    }

    static <T extends com.sun.jna.Library> T optional(String library, Class<T> api) {
        try {
            return Native.load(library, api);
        } catch (LinkageError absent) {
            return null;
        }
    }

    static boolean configured() {
        String display = System.getenv("DISPLAY");
        String session = System.getenv("XDG_SESSION_TYPE");
        return display != null && display.matches("(?:unix/?)?:[0-9]+(?:\\.0)?")
                && !"wayland".equalsIgnoreCase(session)
                && ("x11".equalsIgnoreCase(session) || System.getenv("WAYLAND_DISPLAY") == null);
    }

    static LinuxX11 open() {
        if (!configured() || Bindings.X == null) return null;
        Display display = Bindings.X.XOpenDisplay(null);
        if (display == null) return null;
        if (Bindings.X.XDefaultScreen(display) != 0 || Bindings.X.XQueryExtension(display, "XWAYLAND", new IntByReference(),
                new IntByReference(), new IntByReference())) {
            Bindings.X.XCloseDisplay(display);
            return null;
        }
        return new LinuxX11(display);
    }

    final Xlib x = Bindings.X;
    final Display display;
    final Window root;
    final int screen;

    private LinuxX11(Display display) {
        this.display = display;
        screen = x.XDefaultScreen(display);
        root = x.XDefaultRootWindow(display);
    }

    void clearErrors() { ERROR.set(false); }
    boolean synced() {
        x.XSync(display, false);
        boolean good = !ERROR.get();
        clearErrors();
        return good;
    }

    static long id(Window window) { return window == null ? 0 : window.longValue(); }

    static Window window(String wire) {
        if (wire != null && wire.matches("x11:[1-9][0-9]{0,9}")) {
            long id = Long.parseLong(wire.substring(4));
            if (id <= 0xffffffffL) return new Window(id);
        }
        throw new AgentException("INVALID_REQUEST", "Invalid X11 window ID.");
    }

    static String wire(Window window) { return "x11:" + id(window); }

    Atom atom(String name) { return x.XInternAtom(display, name, 1); }

    private static final class Property {
        final long[] words;
        final String text;

        Property(long[] words, String text) {
            this.words = words;
            this.text = text;
        }
    }

    private Property property(Window window, String name, Atom wanted, int format, int max) {
        Atom atom = atom(name);
        if (atom == null || wanted == null) return null;
        AtomByReference actual = new AtomByReference();
        IntByReference bits = new IntByReference();
        NativeLongByReference count = new NativeLongByReference(), bytesLeft = new NativeLongByReference();
        PointerByReference data = new PointerByReference();
        int status = x.XGetWindowProperty(display, window, atom, ZERO, new NativeLong(max), false, wanted,
                                          actual, bits, count, bytesLeft, data);
        Pointer pointer = data.getValue();
        try {
            if (status != 0 || bits.getValue() != format || count.getValue().longValue() > max
                    || bytesLeft.getValue().longValue() != 0 || pointer == null
                    || !wanted.equals(actual.getValue())) return null;
            int length = count.getValue().intValue();
            if (format == 8) return new Property(null, new String(pointer.getByteArray(0, length),
                    STRING.equals(wanted) ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8).replace("\0", ""));
            long[] words = new long[length];
            for (int index = 0; index < length; index++)
                words[index] = pointer.getNativeLong((long) index * NativeLong.SIZE).longValue() & 0xffffffffL;
            return new Property(words, null);
        } finally {
            if (pointer != null) x.XFree(pointer);
        }
    }

    List<Window> windows() {
        Property ids = property(root, "_NET_CLIENT_LIST", WINDOW, 32, 2048);
        if (ids == null) return List.of();
        List<Window> result = new ArrayList<>(ids.words.length);
        for (long id : ids.words) if (id != 0) result.add(new Window(id));
        return result;
    }

    String title(Window window) {
        Property title = property(window, "_NET_WM_NAME", atom("UTF8_STRING"), 8, 512);
        if (title == null) title = property(window, "WM_NAME", STRING, 8, 512);
        return title == null ? "" : title.text;
    }

    boolean ewmh() { return property(root, "_NET_SUPPORTING_WM_CHECK", WINDOW, 32, 1) != null; }

    boolean trustedOwnerAvailable() {
        if (Bindings.RES == null) return false;
        IntByReference major = new IntByReference(), minor = new IntByReference();
        return Bindings.RES.XResQueryVersion(display, major, minor) != 0
                && (major.getValue() > 1 || (major.getValue() == 1 && minor.getValue() >= 2));
    }

    SaverState saverState() {
        if (Bindings.SAVER == null) return null;
        Pointer info = Bindings.SAVER.XScreenSaverAllocInfo();
        if (info == null) return null;
        try {
            if (Bindings.SAVER.XScreenSaverQueryInfo(display, root, info) == 0) return null;
            int state = info.getInt(NativeLong.SIZE);
            long idle = info.getNativeLong(2L * NativeLong.SIZE + 8).longValue() & 0xffffffffL;
            return new SaverState(state == 1, idle); // ScreenSaverOn
        } finally {
            x.XFree(info);
        }
    }

    int verifiedPid(Window window) {
        if (Bindings.RES == null) return 0;
        Property declared = property(window, "_NET_WM_PID", CARDINAL, 32, 1);
        if (declared == null || declared.words.length != 1 || declared.words[0] > Integer.MAX_VALUE) return 0;
        XResSpec spec = new XResSpec();
        spec.client = window;
        spec.mask = new NativeLong(2); // XRES_CLIENT_ID_PID_MASK
        NativeLongByReference count = new NativeLongByReference();
        PointerByReference values = new PointerByReference();
        int status;
        try {
            status = Bindings.RES.XResQueryClientIds(display, new NativeLong(1), spec, count, values);
        } catch (LinkageError oldLibrary) {
            return 0;
        }
        Pointer value = values.getValue();
        try {
            if (status != 0 || count.getValue().longValue() != 1 || value == null) return 0;
            int pid = Bindings.RES.XResGetClientPid(value);
            return pid > 0 && pid == declared.words[0] && sameUid(pid) ? pid : 0;
        } finally {
            if (value != null) Bindings.RES.XResClientIdsDestroy(count.getValue(), value);
        }
    }

    private static boolean sameUid(int pid) {
        try {
            return Files.getAttribute(Path.of("/proc/self"), "unix:uid").equals(
                    Files.getAttribute(Path.of("/proc", Integer.toString(pid)), "unix:uid"));
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    Rect screenBounds() {
        return new Rect(0, 0, x.XDisplayWidth(display, screen), x.XDisplayHeight(display, screen));
    }

    Rect visibleBounds(Window window) {
        return visibleBounds(window, false);
    }

    private Rect visibleBounds(Window window, boolean includeBorder) {
        XWindowAttributes attributes = new XWindowAttributes();
        if (x.XGetWindowAttributes(display, window, attributes) == 0 || attributes.map_state != 2
                || attributes.width <= 0 || attributes.height <= 0 || id(attributes.root) != id(root)) return null;
        IntByReference left = new IntByReference(), top = new IntByReference();
        if (!x.XTranslateCoordinates(display, window, root, 0, 0, left, top, new WindowByReference()))
            return null;
        int border = includeBorder ? attributes.border_width : 0;
        return new Rect(left.getValue() - border, top.getValue() - border,
                left.getValue() + attributes.width + border, top.getValue() + attributes.height + border);
    }

    Rect frameBounds(Window window) {
        Window current = window;
        for (int depth = 0; depth < 64 && id(current) > 1; depth++) {
            Window parent = parent(current);
            if (id(parent) == id(root)) return visibleBounds(current);
            current = parent;
        }
        return null;
    }

    private Window parent(Window window) {
        WindowByReference parent = new WindowByReference();
        PointerByReference children = new PointerByReference();
        int ok = x.XQueryTree(display, window, new WindowByReference(), parent, children, new IntByReference());
        if (children.getValue() != null) x.XFree(children.getValue());
        return ok == 0 ? null : parent.getValue();
    }

    private List<Window> children(Window window) {
        IntByReference count = new IntByReference();
        PointerByReference children = new PointerByReference();
        int ok = x.XQueryTree(display, window, new WindowByReference(), new WindowByReference(), children, count);
        Pointer data = children.getValue();
        try {
            if (ok == 0 || count.getValue() < 0 || count.getValue() > 4096) return null;
            if (count.getValue() == 0) return List.of();
            if (data == null) return null;
            List<Window> result = new ArrayList<>(count.getValue());
            for (int i = 0; i < count.getValue(); i++)
                result.add(new Window(data.getNativeLong((long) i * NativeLong.SIZE).longValue()));
            return result;
        } finally {
            if (data != null) x.XFree(data);
        }
    }

    /** Walk each reparenting level in server stacking order, including override-redirect siblings. */
    boolean uncovered(Window window, Rect area) {
        Window current = window;
        for (int depth = 0; depth < 64 && id(current) != 0; depth++) {
            if (id(current) == id(root)) return true;
            Window parent = parent(current);
            if (parent == null) return false;
            List<Window> siblings = children(parent);
            if (siblings == null) return false;
            int position = siblings.indexOf(current);
            if (position < 0) return false;
            for (int i = position + 1; i < siblings.size(); i++) {
                Rect box = visibleBounds(siblings.get(i), true);
                if (box != null && area.left < box.right && area.right > box.left
                        && area.top < box.bottom && area.bottom > box.top) return false;
            }
            current = parent;
        }
        return false;
    }

    boolean foreground(Window window) {
        Property active = property(root, "_NET_ACTIVE_WINDOW", WINDOW, 32, 1);
        if (active == null || active.words.length != 1 || active.words[0] != id(window)) return false;
        WindowByReference focused = new WindowByReference();
        x.XGetInputFocus(display, focused, new IntByReference());
        Window current = focused.getValue();
        for (int depth = 0; depth < 64 && id(current) > 1 && id(current) != id(root); depth++) {
            if (id(current) == id(window)) return true;
            current = parent(current);
        }
        return false;
    }

    boolean hits(Window window, int xPos, int yPos) {
        Window current = root;
        for (int depth = 0; depth < 64; depth++) {
            if (id(current) == id(window)) return true;
            WindowByReference child = new WindowByReference();
            if (!x.XTranslateCoordinates(display, root, current, xPos, yPos,
                    new IntByReference(), new IntByReference(), child)) return false;
            current = child.getValue();
            if (id(current) == 0) return false;
        }
        return false;
    }

    @Override public void close() { x.XCloseDisplay(display); }
}
