package com.hkt.devicehub.infrastructure.thingsboard;

/**
 * Non-401 HTTP failure of a ThingsBoard call, carrying the status code and
 * the raw response body so callers can map by status (TB error bodies are
 * not always JSON: the persistent-RPC device-not-found 404 returns plain
 * text, rpc-not-found 404s return {"status":404,"message":"Rpc with id
 * [...] is not found","errorCode":32,...} — runbook-device-commands.md §5).
 *
 * <p>Extends {@link IllegalStateException} with the same "TB call failed:
 * ..." message format as before, so existing catch sites around TbClient
 * keep working unchanged.</p>
 */
public class TbHttpException extends IllegalStateException {

    private final int statusCode;
    private final String responseBody;

    public TbHttpException(String message, int statusCode, String responseBody, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.responseBody = responseBody;
    }

    public int getStatusCode() {
        return statusCode;
    }

    /** Raw error body as received (may be plain text, may be empty). */
    public String getResponseBody() {
        return responseBody;
    }
}
