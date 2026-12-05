package dev.desktop.supervisor;

/** A server request that did not produce a usable response. The text never holds a token or key. */
final class ServerException extends Exception {
    private static final long serialVersionUID = 1L;
    /** HTTP status; 0 when no response arrived. */
    final int status;
    /** The error response's code, a local code such as TOO_LARGE, or null. */
    final String code;

    ServerException(int status, String code, String message) {
        super(message + " (status " + status + (code == null ? "" : ", " + code) + ")");
        this.status = status;
        this.code = code;
    }

    boolean tokenRevoked() {
        return status == 401 && "TOKEN_REVOKED".equals(code);
    }

    boolean machineMismatch() {
        return status == 409 && "MACHINE_MISMATCH".equals(code);
    }
}
