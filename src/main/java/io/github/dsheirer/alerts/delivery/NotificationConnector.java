package io.github.dsheirer.alerts.delivery;

import io.github.dsheirer.alerts.NotificationDestination;

/** One transport attempt. The dispatcher owns scheduling, persistence, expiry and retries. */
public interface NotificationConnector extends AutoCloseable
{
    String id();
    Result send(Message message, NotificationDestination destination) throws Exception;
    @Override default void close() { }

    record Message(String id, String title, String body, String url, long createdAtMs, long expiresAtMs) { }
    record Result(String status, String message, long retryAtMs)
    {
        public static Result accepted() { return new Result("accepted", "Accepted by the delivery service.", 0); }
        public static Result retry(String message) { return new Result("retry", message, 0); }
        public static Result failed(String message) { return new Result("failed", message, 0); }
        public static Result expired() { return new Result("expired", "The browser subscription expired. Reconnect this browser.", 0); }
    }
    static String bounded(String value, int points)
    {
        return value.codePointCount(0, value.length()) > points ? value.substring(0, value.offsetByCodePoints(0, points - 1)) + "…" : value;
    }
}
