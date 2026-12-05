package dev.desktop.supervisor;

import java.io.IOException;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The agent's identity at the server: read at start, obtained by registering, dropped when the
 * server revokes it. identity.json and the journal must name the same agent; otherwise neither is
 * believed and the agent registers anew.
 */
final class Session {
    private static final Logger LOG = Logger.getLogger(Session.class.getName());

    private final AgentCore core;
    private final IdentityStore identities;
    private final ServerClient client;
    private final Config config;
    private final MachineInfoSource machine;
    private final Backoff backoff = new Backoff();
    private volatile Identity identity;

    Session(AgentCore core, IdentityStore identities, ServerClient client, Config config, MachineInfoSource machine)
            throws IOException {
        this.core = core;
        this.identities = identities;
        this.client = client;
        this.config = config;
        this.machine = machine;
        Optional<Identity> file = identities.read();
        Optional<String> recorded = core.agentId();
        if (core.halted()) {
            // Nothing can be recorded, so nothing is reset: the agent only polls as BLOCKED.
            identity = file.orElse(null);
        } else if (file.isPresent() && recorded.isPresent() && file.get().agentId.equals(recorded.get())
                && file.get().machineGuid.equals(machine.read().machineGuid)) {
            identity = file.get();
        } else if (file.isPresent() || recorded.isPresent()) {
            // An identity issued to another machine (a copied disk image) is not this PC's either.
            // With only the journal lost, the old identity would make the server resend every past
            // instruction. The reset is recorded first so that a crash here is finished at the next start.
            LOG.warning("The stored identity does not belong to this state or this machine; registering anew.");
            core.resetIdentity(null);
            identities.delete();
        }
    }

    Identity identityOrNull() {
        return identity;
    }

    /** Returns the identity, registering until that succeeds when there is none. */
    Identity ensureRegistered() throws InterruptedException {
        while (identity == null) {
            if (core.halted()) {
                identity = identities.read().orElse(null);
                if (identity == null) Thread.sleep(backoff.nextDelayMs());
                continue;
            }
            try {
                Identity issued = client.register(config.enrollmentKey(), machine.read(), config.claimedEquipmentId);
                identities.write(issued);
                core.recordIdentity(issued.agentId);
                identity = issued;
                backoff.reset();
                LOG.info("Registered as " + issued.agentId + ".");
            } catch (ServerException | IOException | ConfigException | RuntimeException e) {
                LOG.log(Level.WARNING, "Registration failed: {0}", e.getMessage());
                Thread.sleep(backoff.nextDelayMs());
            }
        }
        return identity;
    }

    /**
     * The server revoked the token. Waiting runs are canceled, the running run goes on to its end,
     * and only then is the identity dropped; reports not yet sent stay in the journal only.
     */
    void onTokenRevoked() throws InterruptedException {
        if (core.halted()) {
            Thread.sleep(backoff.nextDelayMs());
            return;
        }
        LOG.warning("The server revoked the agent token.");
        try {
            core.setBlocked(true);
            while (core.currentRunId().isPresent()) Thread.sleep(250);
            core.resetIdentity(null);
            identities.delete();
            identity = null;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "The identity could not be reset: {0}", e.getMessage());
            Thread.sleep(backoff.nextDelayMs());
        }
    }
}
