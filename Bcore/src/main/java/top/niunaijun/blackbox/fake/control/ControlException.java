package top.niunaijun.blackbox.fake.control;

/**
 * Error raised by the control API layer. The {@link #code} follows JSON-RPC 2.0 conventions:
 * {@code -32600..-32603} for protocol errors, {@code -32000..-32099} for application errors.
 */
public class ControlException extends Exception {
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    public static final int NOT_FOUND = -32002;
    public static final int READ_ONLY = -32003;
    public static final int GUEST_UNAVAILABLE = -32004;
    public static final int TOO_LARGE = -32005;
    public static final int WRITE_NOT_ALLOWED = -32006;
    public static final int GUEST_ERROR = -32007;

    public final int code;

    public ControlException(int code, String message) {
        super(message);
        this.code = code;
    }

    public ControlException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public static ControlException invalid(String message) {
        return new ControlException(INVALID_PARAMS, message);
    }

    public static ControlException notFound(String message) {
        return new ControlException(NOT_FOUND, message);
    }

    public static ControlException readOnly(String message) {
        return new ControlException(READ_ONLY, message);
    }
}
