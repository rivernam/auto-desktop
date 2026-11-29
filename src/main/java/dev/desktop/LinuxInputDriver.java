package dev.desktop;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.NativeLong;
import com.sun.jna.platform.unix.X11;
import com.sun.jna.platform.unix.X11.Display;
import com.sun.jna.platform.unix.X11.Window;
import com.sun.jna.platform.unix.X11.WindowByReference;
import com.sun.jna.ptr.IntByReference;
import dev.desktop.InputGeometry.Rect;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** XTest requests in a trusted local X11 user session. */
final class LinuxInputDriver implements InputDriver {
    public interface Xtst extends Library {
        int XTestQueryExtension(Display display, IntByReference event, IntByReference error,
                                IntByReference major, IntByReference minor);
        int XTestFakeMotionEvent(Display display, int screen, int x, int y, NativeLong delay);
        int XTestFakeButtonEvent(Display display, int button, int pressed, NativeLong delay);
        int XTestFakeKeyEvent(Display display, int key, int pressed, NativeLong delay);
    }

    private static final class Bindings {
        static final Xtst TEST = LinuxX11.optional("Xtst", Xtst.class);
    }

    private static final NativeLong NO_DELAY = new NativeLong(0);
    private LinuxX11 connection;
    private final Set<Integer> held = new LinkedHashSet<>();
    private String heldWindow;
    private int heldPid;

    private LinuxX11 connect() {
        if (connection == null) {
            connection = LinuxX11.open();
            if (connection == null || Bindings.TEST == null || !connection.ewmh() || !connection.trustedOwnerAvailable()
                    || Bindings.TEST.XTestQueryExtension(connection.display, new IntByReference(), new IntByReference(),
                    new IntByReference(), new IntByReference()) == 0) {
                if (connection != null) connection.close();
                connection = null;
                throw refusal("INPUT_UNAVAILABLE", "A local EWMH/XTest desktop is unavailable.");
            }
        }
        return connection;
    }

    @Override public ObjectNode describe() {
        try {
            LinuxX11 x = connect();
            LinuxX11.SaverState saver = x.saverState();
            boolean available = saver != null && !saver.active;
            byte[] mapping = new byte[256];
            int buttons = x.x.XGetPointerMapping(x.display, mapping, mapping.length);
            ObjectNode result = object().put("available", available).put("backend", "xtest").put("dpiAwareness", "physical")
                    .put("inputDesktop", available).put("integrity", "sameUser").put("monitors", 1)
                    .put("buttonsSwapped", buttons >= 3 && mapping[0] == 3 && mapping[2] == 1)
                    .set("virtualScreen", ScreenCaptureSession.bounds(x.screenBounds()));
            result.putArray("textMethods").add("unicode").add("virtualKey");
            return result;
        } catch (InputException unavailable) {
            return object().put("available", false).put("reason", unavailable.getMessage());
        }
    }

    @Override public void validateWindowId(String window) { LinuxX11.window(window); }

    @Override public Rect windowRect(String window, int pid) {
        return owned(connect(), LinuxX11.window(window), pid);
    }

    @Override public Rect clientRect(String window, int pid) { return windowRect(window, pid); }

    private static Rect owned(LinuxX11 x, Window window, int pid) {
        if (!x.windows().contains(window) || x.verifiedPid(window) != pid)
            throw refusal("WINDOW_NOT_FOUND", "The X11 window does not belong to the specified process.");
        Rect bounds = x.visibleBounds(window);
        if (bounds == null) throw refusal("WINDOW_NOT_FOUND", "The X11 window is not visible.");
        return bounds;
    }

    @Override public ObjectNode execute(InputRequest request, Runnable gate, long deadline) {
        LinuxX11 x = connect();
        Window window = LinuxX11.window(request.window);
        Dispatch dispatch = new Dispatch(x, window, request, gate, deadline);
        try {
            if (!held.isEmpty() && (!request.window.equals(heldWindow) || request.processId != heldPid))
                throw refusal("PRECONDITION_FAILED", "Release the session's keys before changing windows.");
            switch (request.kind) {
                case ACTIVATE: return dispatch.activate();
                case MOVE: case CLICK: case SCROLL: dispatch.pointer(); break;
                case DRAG: dispatch.drag(); break;
                case KEY_DOWN: case KEY_UP: case KEY_PRESS: dispatch.keys(); break;
                case TYPE_TEXT: dispatch.text(); break;
                default: throw refusal("INPUT_UNAVAILABLE", "The operation is unavailable on X11.");
            }
            ObjectNode result = object().put("performed", true).put("effectVerified", false)
                    .put("inputSent", dispatch.events != 0).put("inputObserved", false).put("events", dispatch.events);
            if (dispatch.from != null) {
                result.putObject("from").put("x", dispatch.from.x).put("y", dispatch.from.y);
                result.putObject("to").put("x", dispatch.to.x).put("y", dispatch.to.y);
            } else if (dispatch.finalPoint != null) {
                result.putObject("point").put("x", dispatch.finalPoint.x).put("y", dispatch.finalPoint.y);
            }
            return result;
        } catch (InputException failure) {
            boolean released = dispatch.cleanup();
            if (dispatch.events != 0)
                throw new InputException("ACTION_OUTCOME_UNKNOWN", "XTest dispatch was interrupted. Inspect the target.",
                                         true, released);
            throw failure.withRelease(false, released);
        } catch (RuntimeException failure) {
            boolean released = dispatch.cleanup();
            throw new InputException(dispatch.events == 0 ? "INPUT_UNAVAILABLE" : "ACTION_OUTCOME_UNKNOWN",
                                     "XTest did not complete the operation.", dispatch.events != 0, released);
        }
    }

    private final class Dispatch {
        final LinuxX11 x;
        final Window window;
        final InputRequest request;
        final Runnable gate;
        final long deadline;
        final Set<Integer> pressedThisRequest = new LinkedHashSet<>();
        int events;
        int buttonHeld;
        int keyboardGroup;
        InputRequest.Point finalPoint;
        InputRequest.Point from, to;

        Dispatch(LinuxX11 x, Window window, InputRequest request, Runnable gate, long deadline) {
            this.x = x;
            this.window = window;
            this.request = request;
            this.gate = gate;
            this.deadline = deadline;
        }

        private void transaction(Guarded step, boolean focus) {
            timeRemaining(deadline);
            x.clearErrors();
            x.x.XGrabServer(x.display);
            try {
                Rect bounds = owned(x, window, request.processId);
                if (focus && !x.foreground(window))
                    throw refusal("FOREGROUND_MISMATCH", "The X11 window is not the foreground focus.");
                if (events == 0) checkIdle();
                gate.run();
                timeRemaining(deadline);
                if (!x.synced()) throw refusal("INPUT_UNAVAILABLE", "X11 could not verify the input target.");
                step.run(bounds);
                if (!x.synced()) throw refusal("INPUT_BLOCKED", "X11 rejected an input request.");
            } finally {
                x.x.XUngrabServer(x.display);
                x.x.XFlush(x.display);
            }
        }

        private void checkIdle() {
            LinuxX11.SaverState saver = x.saverState();
            if (saver == null && request.quietMs > 0)
                throw refusal("INPUT_UNAVAILABLE", "The X11 idle extension is unavailable.");
            if (saver != null && saver.active) throw refusal("INPUT_UNAVAILABLE", "The X11 screen saver is active.");
            if (saver != null && saver.idleMillis < request.quietMs)
                throw refusal("USER_INPUT_CONFLICT", "The X11 session has recent input.");
            byte[] keys = new byte[32];
            x.x.XQueryKeymap(x.display, keys);
            for (int key : held) keys[key / 8] &= ~(1 << (key % 8));
            for (byte value : keys)
                if (value != 0) throw refusal("USER_INPUT_CONFLICT", "A key outside this session is held.");
            IntByReference state = new IntByReference();
            if (!x.x.XQueryPointer(x.display, x.root, new WindowByReference(), new WindowByReference(),
                    new IntByReference(), new IntByReference(), new IntByReference(), new IntByReference(), state))
                throw refusal("INPUT_UNAVAILABLE", "The active pointer is on a different X11 screen.");
            if ((state.getValue() & 0x1f00) != 0)
                throw refusal("USER_INPUT_CONFLICT", "A pointer button outside this session is held.");
        }

        ObjectNode activate() {
            if (!held.isEmpty()) throw refusal("PRECONDITION_FAILED", "Release held keys before activation.");
            transaction(bounds -> {
                if (x.foreground(window)) return;
                X11.Atom active = x.atom("_NET_ACTIVE_WINDOW");
                if (active == null) throw refusal("INPUT_UNAVAILABLE", "EWMH activation is unavailable.");
                X11.XClientMessageEvent event = new X11.XClientMessageEvent();
                event.type = 33;
                event.display = x.display;
                event.window = window;
                event.message_type = active;
                event.format = 32;
                event.data.setType(NativeLong[].class);
                for (int index = 0; index < 5; index++) event.data.l[index] = new NativeLong(index == 0 ? 1 : 0);
                X11.XEvent raw = new X11.XEvent();
                raw.setType("xclient");
                raw.xclient = event;
                if (x.x.XSendEvent(x.display, x.root, 0, new NativeLong((1 << 19) | (1 << 20)), raw) == 0)
                    throw refusal("INPUT_BLOCKED", "The window manager refused the activation request.");
                events++;
            }, false);
            while (!x.foreground(window)) pause(15);
            return object().put("performed", true).put("effectVerified", true).put("foreground", true)
                    .put("inputSent", events != 0).put("inputObserved", false).put("events", events);
        }

        void pointer() {
            transaction(bounds -> {
                InputRequest.Point point = resolve(bounds, request.point);
                hit(point);
                move(point);
                if (request.kind == InputRequest.Kind.CLICK) {
                    for (int i = 0; i < request.clicks; i++) tap(button(request.button));
                } else if (request.kind == InputRequest.Kind.SCROLL) {
                    int scroll = request.horizontal ? (request.delta > 0 ? 7 : 6) : (request.delta > 0 ? 4 : 5);
                    for (int i = 0; i < Math.abs(request.delta); i++) tap(scroll);
                }
            }, true);
        }

        void drag() {
            transaction(bounds -> {
                from = resolve(bounds, request.from);
                to = resolve(bounds, request.to);
                hit(from);
                hit(to);
                move(from);
                down(button(request.button));
            }, true);
            for (int i = 1; i <= request.steps; i++) {
                final int index = i;
                pause(request.stepDelayMs);
                transaction(bounds -> {
                    int px = (int) Math.round(from.x + ((double) to.x - from.x) * index / request.steps);
                    int py = (int) Math.round(from.y + ((double) to.y - from.y) * index / request.steps);
                    InputRequest.Point next = new InputRequest.Point(px, py, InputRequest.Space.SCREEN);
                    hit(next);
                    move(next);
                    if (index == request.steps) up();
                }, true);
            }
        }

        private InputRequest.Point resolve(Rect bounds, InputRequest.Point point) {
            long px = point.x, py = point.y;
            if (point.space != InputRequest.Space.SCREEN) {
                px += bounds.left;
                py += bounds.top;
            }
            if (px < bounds.left || px >= bounds.right || py < bounds.top || py >= bounds.bottom)
                throw refusal("PRECONDITION_FAILED", "The point is outside the X11 client bounds.");
            return new InputRequest.Point((int) px, (int) py, InputRequest.Space.SCREEN);
        }

        private void hit(InputRequest.Point point) {
            if (!x.screenBounds().contains(point.x, point.y) || !x.hits(window, point.x, point.y))
                throw refusal("PRECONDITION_FAILED", "The point is not on a visible part of the target window.");
        }

        private void move(InputRequest.Point point) {
            sent(Bindings.TEST.XTestFakeMotionEvent(x.display, x.screen, point.x, point.y, NO_DELAY));
            finalPoint = point;
        }

        private void tap(int button) { down(button); up(); }

        private void down(int button) {
            byte[] mapping = new byte[256];
            int size = x.x.XGetPointerMapping(x.display, mapping, mapping.length);
            for (int index = 0; index < Math.min(size, mapping.length); index++) {
                if (Byte.toUnsignedInt(mapping[index]) != button) continue;
                sent(Bindings.TEST.XTestFakeButtonEvent(x.display, index + 1, 1, NO_DELAY));
                buttonHeld = index + 1;
                return;
            }
            throw refusal("PRECONDITION_FAILED", "The X11 pointer does not map the requested button.");
        }

        private void up() {
            sent(Bindings.TEST.XTestFakeButtonEvent(x.display, buttonHeld, 0, NO_DELAY));
            buttonHeld = 0;
        }

        void keys() {
            transaction(bounds -> {
                List<Integer> codes = new ArrayList<>();
                Set<String> names = new LinkedHashSet<>();
                for (InputKeys.Key key : request.keys) {
                    int code = keycode(key.name);
                    codes.add(code);
                    names.add(key.name);
                }
                if (request.kind != InputRequest.Kind.KEY_UP
                        && (names.contains("Alt") || held.contains(keycode("Alt")))
                        && (names.contains("Ctrl") || held.contains(keycode("Ctrl"))
                        || names.stream().anyMatch(name -> name.startsWith("F") && name.length() > 1)))
                    throw refusal("PRECONDITION_FAILED", "The X11 window-manager shortcut is unsupported.");
                if (request.kind != InputRequest.Kind.KEY_UP) InputKeys.refuseShellShortcut(request, heldNames());
                if (request.kind == InputRequest.Kind.KEY_DOWN) {
                    int code = codes.get(0);
                    if (held.contains(code) || held.size() >= InputRequest.HELD_KEY_LIMIT)
                        throw refusal("PRECONDITION_FAILED", "The session key state does not allow this key down.");
                    keyDown(code);
                    pressedThisRequest.remove(code);
                    held.add(code);
                    heldWindow = request.window;
                    heldPid = request.processId;
                } else if (request.kind == InputRequest.Kind.KEY_UP) {
                    int code = codes.get(0);
                    if (!held.contains(code)) throw refusal("PRECONDITION_FAILED", "This session does not hold the key.");
                    keyUp(code);
                    held.remove(code);
                } else {
                    for (int code : codes)
                        if (held.contains(code)) throw refusal("PRECONDITION_FAILED", "A chord key is already held.");
                    for (int code : codes) keyDown(code);
                    for (int i = codes.size() - 1; i >= 0; i--) keyUp(codes.get(i));
                }
            }, true);
        }

        private Set<InputKeys.Key> heldNames() {
            Set<InputKeys.Key> keys = new LinkedHashSet<>();
            for (String name : List.of("Shift", "Ctrl", "Alt"))
                if (held.contains(keycode(name))) keys.add(InputKeys.key(name));
            return keys;
        }

        void text() {
            if ((request.textMethod != InputRequest.TextMethod.UNICODE
                    && request.textMethod != InputRequest.TextMethod.VIRTUAL_KEY) || !held.isEmpty())
                throw refusal("PRECONDITION_FAILED", "X11 text requires mapped characters and no held keys.");
            List<int[]> keys = new ArrayList<>();
            transaction(bounds -> {
                keyboardGroup = keyboardGroup();
                int shift = keycode("Shift");
                for (InputKeys.Unit unit : request.text) {
                    if (unit.key != null) keys.add(new int[] {keycode(unit.key.name), 0});
                    else keys.add(textKey(unit.character, shift));
                }
                if (request.intervalMs == 0)
                    for (int[] item : keys) tapKey(item);
            }, true);
            if (request.intervalMs > 0) {
                for (int i = 0; i < keys.size(); i++) {
                    if (i > 0) pause(request.intervalMs);
                    int[] item = keys.get(i);
                    transaction(bounds -> {
                        if (keyboardGroup() != keyboardGroup)
                            throw refusal("PRECONDITION_FAILED", "The X11 keyboard group changed.");
                        tapKey(item);
                    }, true);
                }
            }
        }

        private int keyboardGroup() {
            try (Memory state = new Memory(32)) {
                state.clear();
                if (x.x.XkbGetState(x.display, 0x0100, state) != 0 || state.getByte(6) != 0)
                    throw refusal("PRECONDITION_FAILED", "The active X11 keyboard modifiers are not clear.");
                return state.getByte(0) & 0xff;
            }
        }

        private int[] textKey(char character, int shift) {
            if (character < 32 || character > 126)
                throw refusal("PRECONDITION_FAILED", "X11 text is limited to mapped ASCII.");
            // XKB types beyond the first two levels need a selector this PoC does not synthesize.
            for (int code = 8; code <= 255; code++)
                for (int level = 0; level < 2; level++) {
                    NativeLong symbol = x.x.XkbKeycodeToKeysym(x.display, (byte) code, keyboardGroup, level);
                    if (symbol.longValue() == character) return new int[] {code, level == 0 ? 0 : shift};
                }
            throw refusal("PRECONDITION_FAILED", "The X11 keyboard cannot type this character.");
        }

        private void tapKey(int[] key) {
            if (key[1] != 0) keyDown(key[1]);
            keyDown(key[0]);
            keyUp(key[0]);
            if (key[1] != 0) keyUp(key[1]);
        }

        private int keycode(String name) {
            NativeLong symbol = x.x.XStringToKeysym(keysym(name));
            int code = Byte.toUnsignedInt(x.x.XKeysymToKeycode(x.display, symbol));
            if (code == 0) throw refusal("PRECONDITION_FAILED", "The X11 keyboard does not map the requested key.");
            return code;
        }

        private void keyDown(int code) {
            sent(Bindings.TEST.XTestFakeKeyEvent(x.display, code, 1, NO_DELAY));
            pressedThisRequest.add(code);
        }

        private void keyUp(int code) {
            sent(Bindings.TEST.XTestFakeKeyEvent(x.display, code, 0, NO_DELAY));
            pressedThisRequest.remove(code);
        }

        private void sent(int result) {
            if (result == 0) throw refusal("INPUT_BLOCKED", "XTest rejected an event.");
            events++;
        }

        private void pause(int millis) {
            timeRemaining(deadline);
            try {
                TimeUnit.MILLISECONDS.sleep(Math.min(millis, Math.max(0,
                        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw refusal("TIMEOUT", "The X11 input operation was interrupted.");
            }
            timeRemaining(deadline);
        }

        private boolean cleanup() {
            boolean needed = buttonHeld != 0 || !pressedThisRequest.isEmpty() || !held.isEmpty();
            if (!needed) return false;
            boolean success = true;
            if (buttonHeld != 0) success = Bindings.TEST.XTestFakeButtonEvent(x.display, buttonHeld, 0, NO_DELAY) != 0;
            Set<Integer> keys = new LinkedHashSet<>(pressedThisRequest);
            keys.addAll(held);
            for (int key : keys) success &= Bindings.TEST.XTestFakeKeyEvent(x.display, key, 0, NO_DELAY) != 0;
            held.clear();
            return x.synced() && success;
        }
    }

    private interface Guarded { void run(Rect bounds); }

    private static String keysym(String name) {
        switch (name) {
            case "Enter": return "Return";
            case "Ctrl": return "Control_L";
            case "Shift": return "Shift_L";
            case "Alt": return "Alt_L";
            case "Space": return "space";
            case "Backspace": return "BackSpace";
            case "PageUp": return "Page_Up";
            case "PageDown": return "Page_Down";
            case "Apps": return "Menu";
            case "Add": case "Subtract": case "Multiply": case "Divide": case "Decimal": return "KP_" + name;
            default:
                if (name.startsWith("NumPad")) return "KP_" + name.substring(6);
                return name.length() == 1 ? name.toLowerCase(Locale.ROOT) : name;
        }
    }

    private static int button(InputRequest.Button button) {
        switch (button) {
            case RIGHT: return 3;
            case MIDDLE: return 2;
            default: return 1;
        }
    }

    private static void timeRemaining(long deadline) {
        if (System.nanoTime() - deadline >= 0) throw refusal("TIMEOUT", "X11 input deadline expired.");
    }

    @Override public void close() {
        if (connection == null) return;
        try {
            for (int key : held) Bindings.TEST.XTestFakeKeyEvent(connection.display, key, 0, NO_DELAY);
            if (!held.isEmpty()) connection.synced();
        } finally {
            held.clear();
            connection.close();
            connection = null;
        }
    }

    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    private static InputException refusal(String code, String message) { return InputException.refused(code, message); }
}
