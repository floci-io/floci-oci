package io.floci.oci.services.nosql.driver;

/**
 * A driver protocol failure: answered as HTTP 200 with an NSON body of {@code e} (the error code)
 * and {@code x} (the message), which the driver maps to an exception in
 * {@code oracle.nosql.driver.ops.serde.BinaryProtocol.mapException}.
 */
class DriverException extends RuntimeException {

    private final int errorCode;

    DriverException(int errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    DriverException(int errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    int errorCode() {
        return errorCode;
    }
}
