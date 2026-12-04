package dev.desktop.supervisor;

/** Run states of the server-agent contract. */
enum RunState {
    QUEUED, RUNNING, SUCCEEDED, FAILED, STOPPED, UNKNOWN, CANCELED, REJECTED;

    boolean terminal() {
        return this != QUEUED && this != RUNNING;
    }

    /** A null {@code from} means the run was just received. */
    static boolean allowed(RunState from, RunState to) {
        if (from == null) return to == QUEUED || to == REJECTED;
        if (from == QUEUED) return to == CANCELED || to == FAILED || to == RUNNING;
        if (from == RUNNING) return to == SUCCEEDED || to == FAILED || to == STOPPED || to == UNKNOWN;
        return false;
    }
}
