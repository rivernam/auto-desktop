package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;

/** Stands where the worker manager will be: there is no worker, and every request says so. */
final class NoWorker implements WorkerPort {
    private static WorkerFailure unavailable() {
        return new WorkerFailure("WORKER_UNAVAILABLE", false);
    }

    @Override
    public long generation() {
        return 0;
    }

    @Override
    public JsonNode read(ObjectNode request) throws WorkerFailure {
        throw unavailable();
    }

    @Override
    public WindowList listWindows() throws WorkerFailure {
        throw unavailable();
    }

    @Override
    public void ensureAllowed(Set<String> processNames, Set<String> actions) throws WorkerFailure {
        throw unavailable();
    }

    @Override
    public JsonNode act(long expectedGeneration, Runnable beforeSend, ObjectNode request) throws WorkerFailure {
        throw unavailable();
    }
}
