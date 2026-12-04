package dev.desktop.supervisor;

import java.util.Map;

/** A run as the server ordered it. */
final class QueuedRun {
    final String runId;
    final String scenarioId;
    final int version;
    final String sha256;
    final Map<String, String> params;

    QueuedRun(String runId, String scenarioId, int version, String sha256, Map<String, String> params) {
        this.runId = runId;
        this.scenarioId = scenarioId;
        this.version = version;
        this.sha256 = sha256;
        this.params = Map.copyOf(params);
    }
}
