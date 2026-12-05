package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;

/** The execution worker as the step runner sees it: one request, one answer. */
interface WorkerPort {
    /** The worker field of a poll request: UP, DOWN, RESTARTING or STOPPED. */
    default String status() {
        return "STOPPED";
    }

    /** Goes up by one each time a worker process is started. */
    long generation();

    /** A read request (snapshot, findElement). Returns the result node. */
    JsonNode read(ObjectNode request) throws WorkerFailure;

    WindowList listWindows() throws WorkerFailure;

    /** Makes sure actions on these processes are allowed, restarting the worker when they are not. */
    void ensureAllowed(Set<String> processNames, Set<String> actions) throws WorkerFailure;

    /**
     * An action request. Under one lock the implementation checks that the generation is still the
     * expected one, calls beforeSend, and sends. When the generation differs it sends nothing, does
     * not call beforeSend, and throws WORKER_RESTARTED.
     */
    JsonNode act(long expectedGeneration, Runnable beforeSend, ObjectNode request) throws WorkerFailure;
}
