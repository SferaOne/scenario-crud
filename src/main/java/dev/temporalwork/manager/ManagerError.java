package dev.temporalwork.manager;

final class ManagerError extends RuntimeException {
    final int status;

    ManagerError(int status, String message) {
        super(message);
        this.status = status;
    }
}
