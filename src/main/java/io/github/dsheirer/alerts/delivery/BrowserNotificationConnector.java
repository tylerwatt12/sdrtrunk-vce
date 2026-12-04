package io.github.dsheirer.alerts.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.alerts.NotificationDestination;
import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;

/** Existing Direct Web Push wire format and encryption, behind the shared delivery boundary. */
public final class BrowserNotificationConnector implements NotificationConnector
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DirectWebPushSender mSender = new DirectWebPushSender();
    private final NotificationConnectorSettings mSettings;
    private final Supplier<String> mSiteUrl;
    public BrowserNotificationConnector(NotificationConnectorSettings settings, Supplier<String> siteUrl)
    {
        mSettings = settings; mSiteUrl = siteUrl;
    }
    @Override public String id() { return "direct"; }
    @Override public Result send(Message message, NotificationDestination destination) throws Exception
    {
        var browser = (NotificationDestination.Browser)destination.target();
        byte[] payload = JSON.writeValueAsBytes(Map.of("title", message.title(), "body", NotificationConnector.bounded(message.body(), 500),
            "url", message.url().isEmpty() ? "/?view=topics" : message.url(), "tag", "vce-" + message.id()));
        try
        {
            int status = mSender.send(browser.endpoint(), browser.p256dh(), browser.auth(), mSettings.directKeys(), mSiteUrl.get(),
                payload, (message.expiresAtMs() - System.currentTimeMillis()) / 1000);
            if(status == 404 || status == 410) return Result.expired();
            if(status >= 200 && status < 300) return Result.accepted();
            if(status == 429 || status >= 500) return Result.retry("The browser push provider is temporarily unavailable. VCE will retry.");
            return Result.failed("The browser push provider rejected the message. Reconnect this browser.");
        }
        catch(IOException ignored) { return Result.retry("The browser notification could not be sent. VCE will retry."); }
    }
    @Override public void close() { mSender.close(); }
}
