package dev.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Library;
import com.sun.jna.Pointer;
import com.sun.jna.platform.unix.X11.Window;
import com.sun.jna.ptr.PointerByReference;
import dev.desktop.InputGeometry.Rect;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** EWMH window discovery and independent AT-SPI2 accessibility for one X11 session. */
final class LinuxDesktopAdapter implements TypedDesktopAdapter {
    public interface Atspi extends Library {
        int atspi_init();
        int atspi_exit();
        void atspi_set_timeout(int methodMillis, int startupMillis);
        Pointer atspi_get_desktop(int index);
        int atspi_accessible_get_process_id(Pointer item, PointerByReference error);
        int atspi_accessible_get_child_count(Pointer item, PointerByReference error);
        Pointer atspi_accessible_get_child_at_index(Pointer item, int index, PointerByReference error);
        Pointer atspi_accessible_get_parent(Pointer item, PointerByReference error);
        Pointer atspi_accessible_get_name(Pointer item, PointerByReference error);
        Pointer atspi_accessible_get_role_name(Pointer item, PointerByReference error);
        Pointer atspi_accessible_get_accessible_id(Pointer item, PointerByReference error);
        Pointer atspi_accessible_get_component_iface(Pointer item);
        Pointer atspi_accessible_get_action_iface(Pointer item);
        Pointer atspi_accessible_get_state_set(Pointer item);
        void atspi_accessible_clear_cache(Pointer item);
        int atspi_state_set_contains(Pointer state, int flag);
        Pointer atspi_component_get_extents(Pointer item, int coordinateType, PointerByReference error);
        int atspi_action_get_n_actions(Pointer item, PointerByReference error);
        int atspi_action_do_action(Pointer item, int index, PointerByReference error);
    }

    public interface Glib extends Library {
        void g_free(Pointer pointer);
        void g_error_free(Pointer pointer);
    }

    public interface Gobject extends Library {
        Pointer g_object_ref(Pointer pointer);
        void g_object_unref(Pointer pointer);
    }

    private static final class Bindings {
        static final Atspi API = LinuxX11.optional("atspi", Atspi.class);
        static final Glib GLIB = LinuxX11.optional("glib-2.0", Glib.class);
        static final Gobject OBJECT = LinuxX11.optional("gobject-2.0", Gobject.class);
    }

    private static final int MAX_TOP_LEVELS = 256;
    private static final long BUDGET = TimeUnit.SECONDS.toNanos(8);
    private final Map<String, Element> elements = new LinkedHashMap<>();
    private Atspi api;
    private Window currentWindow;
    private Pointer anchor;
    private Rect currentBounds;
    private int currentPid;

    private boolean ready() {
        if (api != null) return true;
        if (!LinuxX11.configured() || !localBus(System.getenv("DBUS_SESSION_BUS_ADDRESS"))
                || !localBus(System.getenv("AT_SPI_BUS_ADDRESS"))) return false;
        if (Bindings.API == null || Bindings.GLIB == null || Bindings.OBJECT == null) return false;
        Bindings.API.atspi_set_timeout(450, 800);
        int status = Bindings.API.atspi_init();
        if (status != 0 && status != 1) return false;
        api = Bindings.API;
        return true;
    }

    private static boolean localBus(String address) {
        return address == null || (address.startsWith("unix:") && !address.contains(";"));
    }

    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }

    @Override public JsonNode capabilities() {
        try (LinuxX11 connection = LinuxX11.open()) {
            if (connection == null)
                return DesktopCapabilities.unavailable("ATSPI", "A local X11 user session is unavailable.");
            if (!connection.ewmh() || !connection.trustedOwnerAvailable())
                return DesktopCapabilities.unavailable("ATSPI", "EWMH and XRes 1.2 are required.");
            boolean available = ready();
            ObjectNode result = object().put("backend", "ATSPI").put("available", available)
                    .put("physicalInput", false).put("screenshot", false).put("windowDiscovery", true);
            ArrayNode ops = result.putArray("operations").add("listWindows");
            if (available) ops.add("snapshot").add("findElement").add("getElementInfo").add("invoke").add("defaultAction");
            else result.put("reason", "The local AT-SPI2 accessibility session is unavailable.");
            return result;
        }
    }

    private static LinuxX11 connect() {
        LinuxX11 result = LinuxX11.open();
        if (result == null) throw problem("BACKEND_UNAVAILABLE", "A local X11 user session is unavailable.");
        if (!result.ewmh() || !result.trustedOwnerAvailable()) {
            result.close();
            throw problem("BACKEND_UNAVAILABLE", "EWMH and XRes 1.2 are required.");
        }
        return result;
    }

    @Override public JsonNode listWindows() {
        try (LinuxX11 connection = connect()) {
            ArrayNode result = JsonNodeFactory.instance.arrayNode();
            for (Window window : connection.windows()) {
                connection.clearErrors();
                String title = connection.title(window);
                int process = connection.verifiedPid(window);
                if (!connection.synced() || process == 0) continue;
                result.add(object().put("windowId", LinuxX11.wire(window)).put("name", clip(title)).put("processId", process));
            }
            return result;
        }
    }

    @Override public JsonNode snapshot(String windowId, int maxDepth, int maxElements) {
        discard();
        if (!ready()) throw problem("BACKEND_UNAVAILABLE", "The local AT-SPI2 session is unavailable.");
        try (LinuxX11 connection = connect()) {
            Window window = LinuxX11.window(windowId);
            int pid = connection.verifiedPid(window);
            String title = connection.title(window);
            Rect bounds = connection.visibleBounds(window);
            Rect frame = connection.frameBounds(window);
            if (pid == 0 || bounds == null || frame == null || title.isBlank() || !connection.windows().contains(window)
                    || !connection.synced())
                throw problem("WINDOW_NOT_FOUND", "The visible X11 target could not be associated with a local process.");
            long deadline = System.nanoTime() + BUDGET;
            Pointer root = findRoot(pid, title, bounds, frame, deadline);
            if (root == null)
                throw problem("BACKEND_UNAVAILABLE", "No unique AT-SPI2 window matched the X11 title, bounds and PID.");
            currentWindow = window;
            currentBounds = bounds;
            currentPid = pid;
            anchor = Bindings.OBJECT.g_object_ref(root);
            return capture(root, maxDepth, maxElements, deadline);
        }
    }

    @Override public JsonNode snapshotSubtree(String windowId, String key, int pid, int maxDepth, int maxElements) {
        if (!LinuxX11.window(windowId).equals(currentWindow)) throw stale();
        Element scope = live(key, pid);
        Pointer pinned = Bindings.OBJECT.g_object_ref(scope.pointer);
        clearElements();
        return capture(pinned, maxDepth, maxElements, System.nanoTime() + BUDGET);
    }

    private ObjectNode capture(Pointer root, int maxDepth, int maxElements, long deadline) {
        ObjectNode result = object().put("truncated", false);
        ArrayNode rows = result.putArray("elements");
        try {
            collect(root, null, 0, maxDepth, maxElements, deadline, rows, result);
            return result;
        } catch (RuntimeException exception) {
            discard();
            throw exception;
        }
    }

    private Pointer findRoot(int pid, String title, Rect client, Rect frame, long deadline) {
        Pointer desktop = api.atspi_get_desktop(0);
        if (desktop == null) return null;
        Pointer match = null;
        int matches = 0;
        boolean success = false;
        try {
            int count = childCount(desktop);
            if (count > MAX_TOP_LEVELS) return null;
            for (int appIndex = 0; appIndex < count; appIndex++) {
                checkDeadline(deadline);
                Pointer app = child(desktop, appIndex);
                if (app == null) continue;
                try {
                    if (process(app) != pid) continue;
                    int topLevelCount = childCount(app);
                    if (topLevelCount > MAX_TOP_LEVELS) return null;
                    for (int index = 0; index < topLevelCount; index++) {
                        checkDeadline(deadline);
                        Pointer root = child(app, index);
                        if (root == null) continue;
                        boolean keep = false;
                        try {
                            String nativeRole = string(api::atspi_accessible_get_role_name, root);
                            if (!role(nativeRole).equals("Window") || !title.equals(string(api::atspi_accessible_get_name, root)))
                                continue;
                            Rect reported = bounds(root);
                            if ((!matches(client, reported) && !matches(frame, reported)) || process(root) != pid)
                                continue;
                            if (++matches == 1) {
                                match = root;
                                keep = true;
                            }
                        } finally {
                            if (!keep) unref(root);
                        }
                    }
                } finally {
                    unref(app);
                }
            }
            success = matches == 1;
            return success ? match : null;
        } finally {
            unref(desktop);
            if (!success) unref(match);
        }
    }

    private void collect(Pointer item, String parent, int depth, int maxDepth, int maxElements,
                         long deadline, ArrayNode rows, ObjectNode result) {
        Element record = null;
        try {
            checkDeadline(deadline);
            String key = Integer.toString(elements.size() + 1);
            ObjectNode row = info(item, key, parent);
            record = new Element(item, row);
            elements.put(key, record);
            rows.add(row);
            int count = childCount(item);
            for (int index = 0; index < count; index++) {
                if (depth == maxDepth || rows.size() >= maxElements) {
                    row.put("partial", true).put("partialReason", depth == maxDepth ? "depth" : "elementLimit");
                    result.put("truncated", true);
                    break;
                }
                Pointer child = child(item, index);
                if (child == null) {
                    row.put("partial", true).put("partialReason", "provider");
                    result.put("truncated", true);
                    continue;
                }
                boolean ownChild = false;
                try {
                    ownChild = belongsToProcess(child);
                } finally {
                    if (!ownChild) unref(child);
                }
                if (!ownChild) {
                    row.put("partial", true).put("partialReason", "provider");
                    result.put("truncated", true);
                    continue;
                }
                collect(child, key, depth + 1, maxDepth, maxElements, deadline, rows, result);
            }
        } finally {
            if (record == null) unref(item);
        }
    }

    private ObjectNode info(Pointer item, String key, String parent) {
        String nativeRole = string(api::atspi_accessible_get_role_name, item);
        String name = string(api::atspi_accessible_get_name, item);
        ObjectNode row = object().put("key", key).put("name", clip(name)).put("role", role(nativeRole))
                .put("nativeRole", clip(nativeRole)).put("processId", currentPid).put("backend", "ATSPI");
        if (parent == null) row.putNull("parentKey");
        else row.put("parentKey", parent);
        String id = string(api::atspi_accessible_get_accessible_id, item);
        if (!id.isEmpty()) row.put("automationId", clip(id));
        Pointer state = api.atspi_accessible_get_state_set(item);
        if (state == null) throw stale();
        try {
            if (api.atspi_state_set_contains(state, 6) != 0) throw stale(); // DEFUNCT
            row.put("enabled", api.atspi_state_set_contains(state, 8) != 0);
            row.put("offscreen", api.atspi_state_set_contains(state, 25) == 0
                    || api.atspi_state_set_contains(state, 30) == 0);
        } finally {
            unref(state);
        }
        Rect bounds = parent == null && item.equals(anchor) ? currentBounds : bounds(item);
        if (bounds != null) row.putObject("bounds").put("x", bounds.left).put("y", bounds.top)
                .put("width", bounds.width()).put("height", bounds.height());
        ArrayNode actions = row.putArray("actions");
        Pointer action = api.atspi_accessible_get_action_iface(item);
        try {
            if (action != null && call(error -> api.atspi_action_get_n_actions(action, error)) == 1)
                actions.add("defaultAction").add("invoke");
        } finally {
            unref(action);
        }
        return row;
    }

    @Override public JsonNode elementInfo(String key, int processId) {
        Element entry = live(key, processId);
        return fresh(entry);
    }

    private Element live(String key, int processId) {
        Element entry = elements.get(key);
        if (entry == null || anchor == null || currentWindow == null || processId != currentPid) throw stale();
        api.atspi_accessible_clear_cache(anchor);
        try (LinuxX11 connection = connect()) {
            if (connection.verifiedPid(currentWindow) != processId || !connection.windows().contains(currentWindow)
                    || !connection.synced()) throw stale();
            Rect bounds = connection.visibleBounds(currentWindow);
            Rect frame = connection.frameBounds(currentWindow);
            Rect provider = bounds(anchor);
            if (bounds == null || frame == null || !connection.title(currentWindow)
                    .equals(string(api::atspi_accessible_get_name, anchor))
                    || (!matches(bounds, provider) && !matches(frame, provider))) throw stale();
            currentBounds = bounds;
        }
        if (!inAnchor(entry.pointer)) throw stale();
        return entry;
    }

    private boolean inAnchor(Pointer item) {
        long deadline = System.nanoTime() + BUDGET;
        Pointer current = item;
        try {
            for (int depth = 0; depth < 64 && current != null; depth++) {
                checkDeadline(deadline);
                if (!belongsToProcess(current)) return false;
                if (current.equals(anchor)) return true;
                Pointer previous = current;
                current = call(error -> api.atspi_accessible_get_parent(previous, error));
                if (previous != item) unref(previous);
            }
            return false;
        } finally {
            if (current != item) unref(current);
        }
    }

    private ObjectNode fresh(Element entry) {
        ObjectNode row = info(entry.pointer, entry.observed.path("key").asText(),
                entry.observed.get("parentKey").textValue());
        for (String property : new String[] {"name", "nativeRole", "automationId"})
            if (!row.path(property).equals(entry.observed.path(property))) throw stale();
        return row;
    }

    @Override public JsonNode perform(DesktopAction action, String key, int processId, String value) {
        return perform(action, key, processId, value, () -> {});
    }

    @Override public JsonNode perform(DesktopAction action, String key, int processId, String value, Runnable gate) {
        Element entry = live(key, processId);
        ObjectNode row = fresh(entry);
        if (!row.path("enabled").asBoolean() || row.path("offscreen").asBoolean())
            throw problem("PRECONDITION_FAILED", "The accessible element is unavailable for actions.");
        if (action != DesktopAction.DEFAULT_ACTION && action != DesktopAction.INVOKE)
            throw problem("PATTERN_UNSUPPORTED", "The AT-SPI2 action is unsupported.");
        Pointer invoke = api.atspi_accessible_get_action_iface(entry.pointer);
        if (invoke == null) throw problem("PATTERN_UNSUPPORTED", "The element has no AT-SPI2 action.");
        try {
            if (call(error -> api.atspi_action_get_n_actions(invoke, error)) != 1)
                throw problem("PATTERN_UNSUPPORTED", "The element does not have a unique AT-SPI2 action.");
            gate.run();
            PtrError error = new PtrError();
            int status = api.atspi_action_do_action(invoke, 0, error.ref);
            if (error.failed()) throw problem("ACTION_OUTCOME_UNKNOWN", "AT-SPI2 did not confirm the action.");
            if (status == 0) throw problem("ACTION_FAILED", "The AT-SPI2 provider refused the action.");
            return object().put("performed", true).put("effectVerified", false);
        } finally {
            unref(invoke);
        }
    }

    private Rect bounds(Pointer item) {
        Pointer component = api.atspi_accessible_get_component_iface(item);
        if (component == null) return null;
        try {
            Pointer result = call(error -> api.atspi_component_get_extents(component, 0, error)); // SCREEN
            if (result == null) return null;
            try {
                int x = result.getInt(0), y = result.getInt(4), w = result.getInt(8), h = result.getInt(12);
                if (w <= 0 || h <= 0 || (long) x + w > Integer.MAX_VALUE || (long) y + h > Integer.MAX_VALUE)
                    return null;
                return new Rect(x, y, x + w, y + h);
            } finally {
                Bindings.GLIB.g_free(result);
            }
        } finally {
            unref(component);
        }
    }

    private static boolean matches(Rect expected, Rect reported) {
        return reported != null && Math.abs((long) expected.left - reported.left) <= 2
                && Math.abs((long) expected.top - reported.top) <= 2
                && Math.abs((long) expected.right - reported.right) <= 2
                && Math.abs((long) expected.bottom - reported.bottom) <= 2;
    }

    private int process(Pointer item) { return call(error -> api.atspi_accessible_get_process_id(item, error)); }
    private boolean belongsToProcess(Pointer item) { return process(item) == currentPid; }
    private int childCount(Pointer item) { return call(error -> api.atspi_accessible_get_child_count(item, error)); }
    private Pointer child(Pointer item, int index) { return call(error -> api.atspi_accessible_get_child_at_index(item, index, error)); }

    private String string(NativeString method, Pointer item) {
        Pointer value = call(error -> method.read(item, error));
        if (value == null) return "";
        try {
            return value.getString(0, "UTF-8");
        } finally {
            Bindings.GLIB.g_free(value);
        }
    }

    private static String role(String name) {
        switch (name) {
            case "frame": case "dialog": case "window": case "alert": return "Window";
            case "push button": case "toggle button": return "Button";
            case "text": case "entry": case "password text": return "Edit";
            case "check box": return "CheckBox";
            case "radio button": return "RadioButton";
            case "combo box": return "ComboBox";
            case "list": case "list box": return "List";
            case "list item": return "ListItem";
            case "page tab": return "TabItem";
            case "menu bar": return "MenuBar";
            case "menu item": return "MenuItem";
            case "label": return "Text";
            case "panel": case "filler": return "Pane";
            default: return name.isEmpty() ? "Custom" : clip(name);
        }
    }

    private static String clip(String value) {
        return value.length() <= 512 ? value : value.substring(0, Character.isHighSurrogate(value.charAt(511)) ? 511 : 512);
    }

    private static void checkDeadline(long deadline) {
        if (System.nanoTime() - deadline >= 0) throw problem("TIMEOUT", "The AT-SPI2 snapshot deadline expired.");
    }

    private static <T> T call(Query<T> query) {
        PtrError error = new PtrError();
        T value = query.read(error.ref);
        if (error.failed()) throw problem("BACKEND_UNAVAILABLE", "The AT-SPI2 provider failed to return data.");
        return value;
    }

    private static final class PtrError {
        final PointerByReference ref = new PointerByReference();

        boolean failed() {
            Pointer pointer = ref.getValue();
            if (pointer == null) return false;
            Bindings.GLIB.g_error_free(pointer);
            return true;
        }
    }

    private interface Query<T> { T read(PointerByReference error); }
    private interface NativeString { Pointer read(Pointer item, PointerByReference error); }

    private static final class Element {
        final Pointer pointer;
        final ObjectNode observed;

        Element(Pointer pointer, ObjectNode observed) {
            this.pointer = pointer;
            this.observed = observed;
        }
    }

    private static void unref(Pointer value) {
        if (value != null) Bindings.OBJECT.g_object_unref(value);
    }

    private void clearElements() {
        elements.values().forEach(element -> unref(element.pointer));
        elements.clear();
    }

    private void discard() {
        clearElements();
        unref(anchor);
        anchor = null;
        currentWindow = null;
    }

    @Override public void close() {
        discard();
        if (api != null) { api.atspi_exit(); api = null; }
    }

    private static AgentException stale() { return problem("STALE_REFERENCE", "The AT-SPI2 element identity changed."); }
    private static AgentException problem(String code, String message) { return new AgentException(code, message); }
}
