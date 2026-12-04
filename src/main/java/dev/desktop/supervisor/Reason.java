package dev.desktop.supervisor;

/** Why a run or step ended. The message never carries run values or text read from the screen. */
final class Reason {
    final String code;
    final String message;
    final String stepId;

    Reason(String code, String message, String stepId) {
        this.code = code;
        this.message = message;
        this.stepId = stepId;
    }
}
