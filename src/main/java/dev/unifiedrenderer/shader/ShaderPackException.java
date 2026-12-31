package dev.unifiedrenderer.shader;

import java.io.IOException;

/** A deterministic, user-actionable pack rejection. No shader source is executed by this reader. */
public final class ShaderPackException extends IOException {
    private static final long serialVersionUID = 1L;
    public enum Code {
        INVALID_PATH, UNSAFE_LINK, LIMIT_EXCEEDED, INVALID_ARCHIVE, AMBIGUOUS_ROOT,
        MISSING_RESOURCE, INVALID_TEXT, INVALID_PROPERTIES, INVALID_INCLUDE, INCLUDE_CYCLE,
        SOURCE_CHANGED, CLOSED
    }

    private final Code code;

    public ShaderPackException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public ShaderPackException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code code() { return code; }
}
