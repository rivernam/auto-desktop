package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Brings the scenario store in line with the server's list, and fetches single versions. */
final class ScenarioSync implements ScenarioFetcher {
    private final ServerClient client;
    private final Supplier<Identity> identity;
    private final ScenarioStore store;
    private final AgentCore core;

    ScenarioSync(ServerClient client, Supplier<Identity> identity, ScenarioStore store, AgentCore core) {
        this.client = client;
        this.identity = identity;
        this.store = store;
        this.core = core;
    }

    /**
     * Downloads what is missing or differs, reports each stored file, and deletes what the server
     * no longer lists. False when anything failed; what was stored stays.
     */
    boolean sync() {
        Identity id = identity.get();
        if (id == null) return false;
        try {
            JsonNode list = client.scenarioList(id).get("scenarios");
            Map<String, String> stored = store.list();
            Set<String> listed = new HashSet<>();
            boolean complete = true;
            for (JsonNode entry : list) {
                String scenarioId = entry.get("scenarioId").asText();
                int version = entry.get("version").asInt();
                String sha256 = entry.get("sha256").asText();
                String key = scenarioId + "@" + version;
                listed.add(key);
                if (sha256.equals(stored.get(key))) continue;
                try {
                    Optional<byte[]> bytes = client.scenario(id, scenarioId, version);
                    if (bytes.isPresent() && store.save(scenarioId, version, bytes.get(), sha256))
                        core.scenarioSynced(scenarioId, version, sha256);
                    else complete = false;
                } catch (ServerException e) {
                    complete = false;
                }
            }
            store.retainOnly(listed);
            return complete;
        } catch (ServerException | IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public Optional<byte[]> fetch(String scenarioId, int version) throws IOException {
        Identity id = identity.get();
        if (id == null) throw new IOException("The agent is not registered.");
        try {
            return client.scenario(id, scenarioId, version);
        } catch (ServerException e) {
            throw new IOException(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }
}
