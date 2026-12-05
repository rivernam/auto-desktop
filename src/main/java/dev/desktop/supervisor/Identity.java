package dev.desktop.supervisor;

/** What the server issued at registration. */
final class Identity {
    final String agentId;
    final String token;
    /** The MachineGuid at registration time. */
    final String machineGuid;

    Identity(String agentId, String token, String machineGuid) {
        this.agentId = agentId;
        this.token = token;
        this.machineGuid = machineGuid;
    }

    @Override
    public String toString() {
        return "Identity[" + agentId + "]";
    }
}
