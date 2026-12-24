package com.capsule.agentkey.lsp;

/**
 * LSP 协议/进程错误。上层统一捕获后显式降级，不得让异常穿透到 ReAct 主循环。
 */
public class LspException extends Exception {

    private final int code;

    public LspException(String message) {
        this(0, message, null);
    }

    public LspException(String message, Throwable cause) {
        this(0, message, cause);
    }

    public LspException(int code, String message) {
        this(code, message, null);
    }

    public LspException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /** JSON-RPC 错误码；0 表示本地进程/超时错误 */
    public int code() {
        return code;
    }
}
