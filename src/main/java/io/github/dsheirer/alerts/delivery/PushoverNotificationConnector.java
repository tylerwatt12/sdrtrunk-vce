package io.github.dsheirer.alerts.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.alerts.NotificationDestination;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Normal-priority Pushover messages; radio emergency matching does not enable repeated phone alarms. */
public final class PushoverNotificationConnector implements NotificationConnector
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI mEndpoint;
    private final HttpClient mHttp;
    private final Supplier<NotificationConnectorSettings.Pushover> mSettings;
    public PushoverNotificationConnector(Supplier<NotificationConnectorSettings.Pushover> settings)
    {
        this(settings, URI.create("https://api.pushover.net/1/messages.json"), HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    PushoverNotificationConnector(Supplier<NotificationConnectorSettings.Pushover> settings, URI endpoint, HttpClient http)
    {
        mSettings = settings; mEndpoint = endpoint; mHttp = http;
    }
    @Override public String id() { return "pushover"; }
    @Override public Result send(Message message, NotificationDestination destination) throws Exception
    {
        Map<String,String> values = new LinkedHashMap<>();
        values.put("token", mSettings.get().applicationToken());
        values.put("user", ((NotificationDestination.Pushover)destination.target()).userKey());
        values.put("title", NotificationConnector.bounded(message.title(), 250));
        values.put("message", NotificationConnector.bounded(message.body(), 1024));
        values.put("timestamp", Long.toString(message.createdAtMs() / 1000));
        values.put("ttl", Long.toString(Math.max(1, (message.expiresAtMs() - System.currentTimeMillis()) / 1000)));
        if(!message.url().isEmpty()) { values.put("url", NotificationConnector.bounded(message.url(), 512)); values.put("url_title", "Open VCE"); }
        String form = values.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" +
            URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(mEndpoint).timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try
        {
            HttpResponse<String> response = mHttp.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if(response.statusCode() == 429)
            {
                return Result.failed("The Pushover message quota is exhausted. Check account capacity before sending again.");
            }
            if(response.statusCode() >= 500) return Result.retry("Pushover is temporarily unavailable. VCE will retry.");
            if(response.statusCode() != 200) return Result.failed("Pushover rejected the message. Check the application token and recipient key.");
            if(JSON.readTree(response.body()).path("status").asInt() != 1)
                return Result.failed("Pushover rejected the message. Check the application token and recipient key.");
            return Result.accepted();
        }
        catch(IOException ignored) { return Result.retry("Pushover could not be reached. VCE will retry while the alert is current."); }
    }
    @Override public void close() { mHttp.shutdownNow(); }
}
