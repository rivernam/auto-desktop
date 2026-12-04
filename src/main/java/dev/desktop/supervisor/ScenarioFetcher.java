package dev.desktop.supervisor;

import java.io.IOException;
import java.util.Optional;

/** Downloads one scenario version from the server. Empty when the server does not have it. */
interface ScenarioFetcher {
    Optional<byte[]> fetch(String scenarioId, int version) throws IOException;
}
