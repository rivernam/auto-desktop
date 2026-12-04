package dev.desktop.supervisor;

/** A worker error response, a request deadline that passed, or a worker that exited. */
final class WorkerFailure extends Exception {
    private static final long serialVersionUID = 1L;
    /** The worker's error code; WORKER_TIMEOUT, WORKER_EXITED and WORKER_RESTARTED come from the supervisor. */
    final String code;
    /** The error object's inputSent, or null when it has none. */
    final Boolean inputSent;

    WorkerFailure(String code, Boolean inputSent) {
        super(code);
        this.code = code;
        this.inputSent = inputSent;
    }

    WorkerFailure(String code) {
        this(code, null);
    }
}
