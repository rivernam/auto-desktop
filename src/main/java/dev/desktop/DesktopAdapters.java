package dev.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Platform;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.function.IntPredicate;

/** Composition root. Backend selection happens once per CLI session, outside the shared core. */
final class DesktopAdapters {
    static DesktopAdapter open(Path csharpWorker, String backend, IntPredicate trustedMsaa) {
        if (backend != null && csharpWorker != null) throw new IllegalArgumentException("Select one backend.");
        if ("jna".equals(backend)) return new JnaDesktopAdapter();
        // An explicit choice. A Java Access Bridge failure is reported, never answered through UI Automation.
        if ("jab".equals(backend)) return JnaDesktopAdapter.javaAccessBridge();
        if ("msaa".equals(backend)) return JnaDesktopAdapter.activeAccessibility(trustedMsaa);
        if ("powershell".equals(backend)) return new WindowsAdapter();
        if ("x11".equals(backend)) return new LinuxDesktopAdapter();
        return select(System.getProperty("os.name", ""), csharpWorker);
    }

    /**
     * The backends of a multi-backend session, default first. Each has its own thread, native
     * session and fault state.
     */
    static LinkedHashMap<String, Agent.BackendSource> multi(IntPredicate trustedMsaa) {
        var sources = new LinkedHashMap<String, Agent.BackendSource>();
        sources.put("UIA", new Agent.BackendSource(JnaDesktopAdapter::new, true));
        // Not restarted in place: a retired bridge session may have left its library loaded for a silent JVM.
        sources.put("JAB", new Agent.BackendSource(JnaDesktopAdapter::javaAccessBridge, false));
        sources.put("MSAA", new Agent.BackendSource(() -> JnaDesktopAdapter.activeAccessibility(trustedMsaa), true));
        return sources;
    }

    /** A multi-backend session takes no single adapter. It cannot be combined with a worker. */
    static DesktopAdapter none(Path csharpWorker) {
        if (csharpWorker != null) throw new IllegalArgumentException("Select one backend.");
        return null;
    }

    /** The backend name that the rows of a single-backend session carry. */
    static String label(Path csharpWorker, String backend) {
        if ("jab".equals(backend)) return "JAB";
        if ("msaa".equals(backend)) return "MSAA";
        if ("x11".equals(backend) || (backend == null && csharpWorker == null && Platform.isLinux()
                && LinuxX11.configured())) return "ATSPI";
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        return backend != null || csharpWorker != null || windows ? "UIA" : "none";
    }

    static DesktopAdapter select(String os, Path csharpWorker) {
        if (csharpWorker != null) return WindowsAdapter.forCSharpWorker(csharpWorker);
        if (os.toLowerCase(Locale.ROOT).startsWith("windows")) return new WindowsAdapter();
        if ("linux".equalsIgnoreCase(os) && Platform.isLinux() && LinuxX11.configured()) return new LinuxDesktopAdapter();
        String reason = os.equalsIgnoreCase("linux")
                ? "A local X11 user session is not configured."
                : "This build does not include an accessibility adapter for this operating system.";
        return new DesktopAdapter() {
            @Override public JsonNode call(ObjectNode request) {
                if ("getCapabilities".equals(request.path("op").asText())) {
                    return DesktopCapabilities.unavailable("none", reason);
                }
                throw new AgentException("BACKEND_UNAVAILABLE", reason);
            }
            @Override public void close() {}
        };
    }

    private DesktopAdapters() {}
}
