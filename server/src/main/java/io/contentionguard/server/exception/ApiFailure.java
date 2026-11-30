package io.contentionguard.server.exception;

public final class ApiFailure extends RuntimeException {
    public enum Code {
        INVALID_REQUEST(400),
        INVALID_CREDENTIALS(401), UNAUTHENTICATED(401),
        FORBIDDEN(403), NOT_FOUND(404),
        DUPLICATE_USERNAME(409), DUPLICATE_COURSE(409), COURSE_FULL(409), TIME_CONFLICT(409),
        DUPLICATE_APPLICATION(409), WINDOW_CLOSED(409), CREDIT_LIMIT_EXCEEDED(409),
        INVALID_STATE(409), COURSE_IN_USE(409);

        public final int status;

        Code(int status) {
            this.status = status;
        }
    }

    private final Code code;

    public ApiFailure(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
