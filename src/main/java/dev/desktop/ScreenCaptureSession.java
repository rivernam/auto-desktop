package dev.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.InputGeometry.Rect;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;

/** One bounded, in-memory image transfer per local agent session. */
final class ScreenCaptureSession implements AutoCloseable {
    static final int MAX_PIXELS = 16 * 1024 * 1024;
    private static final int MAX_BYTES = MAX_PIXELS * 4;
    // Base64 plus the JSON envelope must fit the shared 64 KiB NDJSON frame limit.
    private static final int CHUNK_BYTES = 45 * 1024;
    private static final long TTL = TimeUnit.SECONDS.toNanos(60);
    private final Set<String> permissions;
    private final IntPredicate allowedProcess;
    private final ScreenCaptureDriver driver;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "screen-capture");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean inFlight = new AtomicBoolean();
    private byte[] payload;
    private String captureId;
    private long expires;

    ScreenCaptureSession(Set<String> permissions, IntPredicate allowedProcess, ScreenCaptureDriver driver) {
        this.permissions = Set.copyOf(permissions);
        this.allowedProcess = allowedProcess;
        this.driver = driver;
    }

    ObjectNode capabilities() {
        boolean available = driver.available();
        ObjectNode result = object().put("backend", driver.backend()).put("available", available).put("maxPixels", MAX_PIXELS)
                .put("maxBytes", MAX_BYTES).put("chunkBytes", CHUNK_BYTES).put("retentionMs", 60000);
        ArrayNode scopes = result.putArray("allowedScopes");
        if (available && permissions.contains("desktop")) {
            scopes.add("desktop").add("monitor").add("region");
            if (permissions.contains("window")) scopes.add("window");
        }
        result.putArray("formats").add("png").add("jpeg").add("bgrx");
        return result;
    }

    ObjectNode handle(String op, ObjectNode request) {
        if (payload != null && System.nanoTime() - expires >= 0) payload = null;
        if (op.equals("readCapture")) {
            fields(request, Set.of("captureId", "offset"), Set.of());
            return read(request);
        }
        if (op.equals("releaseCapture")) {
            fields(request, Set.of("captureId"), Set.of());
            String id = text(request, "captureId");
            requireCapture(id);
            payload = null;
            return object().put("captureId", id).put("released", true);
        }
        if (op.equals("listCaptureMonitors")) {
            fields(request, Set.of("timeoutMs"), Set.of());
            int timeout = timeout(request);
            requirePermission("desktop");
            return run(timeout, deadline -> driver.listMonitors());
        }

        String scope = text(request, "scope");
        String format = request.has("format") ? text(request, "format") : "png";
        if (!Set.of("png", "jpeg", "bgrx").contains(format)) throw invalid("Unknown image format.");
        int timeout = timeout(request);
        int quality = request.has("quality") ? integer(request, "quality", 1, 100) : 90;
        if (request.has("quality") && !format.equals("jpeg")) throw invalid("quality requires jpeg.");
        Rect region = null;
        String monitor = null;
        String window = null;
        int pid = 0;
        Set<String> targetFields;
        switch (scope) {
            case "desktop":
                targetFields = Set.of();
                break;
            case "monitor":
                targetFields = Set.of("monitorId");
                monitor = text(request, "monitorId");
                break;
            case "window":
                targetFields = Set.of("processId", "windowId");
                pid = integer(request, "processId", 1, Integer.MAX_VALUE);
                window = text(request, "windowId");
                driver.validateWindowId(window);
                break;
            case "region":
                targetFields = Set.of("x", "y", "width", "height");
                int x = integer(request, "x", Integer.MIN_VALUE, Integer.MAX_VALUE);
                int y = integer(request, "y", Integer.MIN_VALUE, Integer.MAX_VALUE);
                int width = integer(request, "width", 1, Integer.MAX_VALUE);
                int height = integer(request, "height", 1, Integer.MAX_VALUE);
                if ((long) width * height > MAX_PIXELS || (long) x + width > Integer.MAX_VALUE
                        || (long) y + height > Integer.MAX_VALUE)
                    throw error("CAPTURE_TOO_LARGE", "The region exceeds capture limits.");
                region = new Rect(x, y, x + width, y + height);
                break;
            default: throw invalid("Unknown capture scope.");
        }
        fields(request, Set.of("scope", "format", "quality", "timeoutMs"), targetFields);
        requirePermission("desktop");
        if (scope.equals("window")) requirePermission("window");
        final var target = new ScreenCaptureDriver.Target(scope, monitor, window, pid, region, allowedProcess);
        Completed image = run(timeout, deadline -> {
            long start = System.nanoTime();
            ScreenCaptureDriver.Frame frame = driver.capture(target);
            long captured = System.nanoTime();
            if (captured - deadline >= 0) throw timeout();
            byte[] data = ScreenImageEncoder.encode(frame, format, quality, MAX_BYTES);
            return new Completed(frame.bounds, data, (captured - start) / 1000,
                    (System.nanoTime() - captured) / 1000);
        });
        captureId = UUID.randomUUID().toString();
        payload = image.data;
        expires = System.nanoTime() + TTL;
        ObjectNode result = bounds(image.bounds).put("captureId", captureId).put("format", format)
                .put("bytes", payload.length).put("captureMicros", image.captureMicros)
                .put("encodeMicros", image.encodeMicros).put("chunkBytes", CHUNK_BYTES);
        if (format.equals("bgrx")) result.put("stride", image.bounds.width() * 4);
        return result;
    }

    private ObjectNode read(ObjectNode request) {
        String id = text(request, "captureId");
        int offset = integer(request, "offset", 0, MAX_BYTES);
        requireCapture(id);
        if (offset >= payload.length) throw invalid("Offset must be inside the capture.");
        int end = Math.min(offset + CHUNK_BYTES, payload.length);
        ObjectNode result = object().put("captureId", id).put("offset", offset).put("nextOffset", end)
                .put("eof", end == payload.length);
        return result.put("data", Arrays.copyOfRange(payload, offset, end));
    }

    private void requireCapture(String id) {
        if (payload == null || !id.equals(captureId)) throw error("CAPTURE_NOT_FOUND", "Capture is absent or expired.");
    }

    private <T> T run(int timeout, Work<T> body) {
        if (!inFlight.compareAndSet(false, true)) throw error("CAPTURE_BUSY", "The previous capture is still ending.");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        Future<T> task = worker.submit(() -> {
            try {
                if (System.nanoTime() - deadline >= 0) throw timeout();
                return body.run(deadline);
            } finally {
                inFlight.set(false);
            }
        });
        try {
            T result = task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (System.nanoTime() - deadline >= 0) throw new TimeoutException();
            return result;
        } catch (TimeoutException ex) {
            throw timeout();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw error("TIMEOUT", "The capture wait was interrupted.");
        } catch (ExecutionException ex) {
            if (System.nanoTime() - deadline >= 0) throw timeout();
            if (ex.getCause() instanceof AgentException) throw (AgentException) ex.getCause();
            throw error("CAPTURE_FAILED", "Screen capture could not complete.");
        }
    }

    @Override public void close() {
        payload = null;
        worker.shutdown();
    }

    private interface Work<T> {
        T run(long deadline) throws Exception;
    }

    private static AgentException timeout() {
        return error("TIMEOUT", "The capture deadline expired.");
    }

    private void requirePermission(String permission) {
        if (!permissions.contains(permission)) throw error("PERMISSION_DENIED", "Capture scope was not enabled.");
    }

    private static int timeout(ObjectNode request) {
        return request.has("timeoutMs") ? integer(request, "timeoutMs", 1, 10000) : 5000;
    }

    private static int integer(ObjectNode request, String name, int min, int max) {
        JsonNode value = request.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max)
            throw invalid("Invalid " + name + ".");
        return value.intValue();
    }

    private static String text(ObjectNode request, String name) {
        JsonNode value = request.path(name);
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > 128
                || value.textValue().indexOf(0) >= 0)
            throw invalid("Invalid " + name + ".");
        return value.textValue();
    }

    private static void fields(ObjectNode request, Set<String> common, Set<String> target) {
        request.fieldNames().forEachRemaining(name -> {
            if (!name.equals("id") && !name.equals("op") && !common.contains(name) && !target.contains(name))
                throw invalid("Unexpected capture request field.");
        });
    }

    static ObjectNode bounds(Rect r) {
        return object().put("x", r.left).put("y", r.top).put("width", r.width()).put("height", r.height());
    }

    static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }

    static AgentException invalid(String message) { return error("INVALID_REQUEST", message); }

    static AgentException error(String code, String message) { return new AgentException(code, message); }

    private static final class Completed {
        final Rect bounds;
        final byte[] data;
        final long captureMicros, encodeMicros;

        Completed(Rect bounds, byte[] data, long captureMicros, long encodeMicros) {
            this.bounds = bounds;
            this.data = data;
            this.captureMicros = captureMicros;
            this.encodeMicros = encodeMicros;
        }
    }
}
