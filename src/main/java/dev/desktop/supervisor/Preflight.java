package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Optional;

/** The checks a run must pass, in this order, before its first step. */
final class Preflight {
    private Preflight() { }

    static final class Failed extends Exception {
        private static final long serialVersionUID = 1L;
        final transient Reason reason;

        Failed(String code, String message) {
            super(message);
            this.reason = new Reason(code, message, null);
        }
    }

    static RunPlan check(QueuedRun run, Optional<Assignment> assignment, ScenarioStore store,
            ScreenLockProbe lock, ScenarioFetcher fetcher) throws Failed, IOException {
        if (lock.locked()) throw new Failed("SCREEN_LOCKED", "The screen is locked.");
        byte[] bytes = scenarioBytes(run, store, fetcher);
        try {
            JsonNode scenario = ScenarioValidator.parseAndValidate(bytes);
            // A valid file that names another scenario or version is not what was ordered.
            if (!run.scenarioId.equals(scenario.get("scenarioId").asText())
                    || scenario.get("version").asLong() != run.version)
                throw new Failed("SCENARIO_INVALID",
                        "The scenario file is not the scenario and version the instruction names.");
            if (!assignment.isPresent()
                    || !assignment.get().equipmentModel.equals(scenario.get("equipmentModel").asText()))
                throw new Failed("MODEL_MISMATCH", "The scenario targets another equipment model.");
            if (!assignment.get().pcRole.equals(scenario.get("pcRole").asText()))
                throw new Failed("PC_ROLE_MISMATCH", "The scenario targets another PC role.");
            return ScenarioValidator.plan(bytes, run.params);
        } catch (ScenarioValidator.Invalid e) {
            throw new Failed(e.code, e.getMessage());
        }
    }

    private static byte[] scenarioBytes(QueuedRun run, ScenarioStore store, ScenarioFetcher fetcher)
            throws Failed, IOException {
        Optional<byte[]> stored = store.read(run.scenarioId, run.version);
        if (stored.isPresent() && ScenarioStore.sha256Hex(stored.get()).equals(run.sha256)) return stored.get();
        Optional<byte[]> fetched;
        try {
            fetched = fetcher.fetch(run.scenarioId, run.version);
        } catch (IOException e) {
            fetched = Optional.empty();
        }
        if (!fetched.isPresent())
            throw new Failed("SCENARIO_UNAVAILABLE", "The scenario version could not be obtained from the server.");
        if (!store.save(run.scenarioId, run.version, fetched.get(), run.sha256))
            throw new Failed("SCENARIO_HASH_MISMATCH", "The scenario file does not have the instructed fingerprint.");
        return fetched.get();
    }
}
