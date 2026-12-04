package io.github.dsheirer.alerts.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.dsheirer.alerts.AlertDelivery;
import io.github.dsheirer.alerts.AlertTopic;
import io.github.dsheirer.alerts.NotificationDestination;
import io.github.dsheirer.alerts.TopicAlertService;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shared durable dispatch, with independent connector workers and browser-owned subscription management. */
public final class NotificationDeliveryService implements AutoCloseable
{
    private static final Logger LOG = LoggerFactory.getLogger(NotificationDeliveryService.class);
    private final TopicAlertService mAlerts;
    private final NotificationConnectorSettings mSettings;
    private final Map<String,NotificationConnector> mConnectors;
    private final ScheduledExecutorService mWorkers;
    private volatile boolean mClosed;

    public NotificationDeliveryService(Path database, TopicAlertService alerts) throws Exception
    {
        mAlerts = alerts; mSettings = new NotificationConnectorSettings(database);
        mConnectors = Map.of("direct", new BrowserNotificationConnector(mSettings, () -> mAlerts.configuration().browserSiteUrl()),
            "smtp", new SmtpNotificationConnector(() -> mSettings.get().smtp()),
            "pushover", new PushoverNotificationConnector(() -> mSettings.get().pushover()));
        mWorkers = workers(mConnectors.size());
        mAlerts.setConnectorEnabled(this::connectorEnabled);
    }

    NotificationDeliveryService(Path database, TopicAlertService alerts, List<NotificationConnector> connectors) throws Exception
    {
        mAlerts = alerts; mSettings = new NotificationConnectorSettings(database);
        Map<String,NotificationConnector> entries = new LinkedHashMap<>();
        for(var connector: connectors) entries.put(connector.id(), connector);
        mConnectors = Map.copyOf(entries); mWorkers = workers(Math.max(1, connectors.size()));
        mAlerts.setConnectorEnabled(this::connectorEnabled);
    }

    private static ScheduledExecutorService workers(int count)
    {
        return Executors.newScheduledThreadPool(count, task -> {
            Thread thread = new Thread(task, "notification delivery"); thread.setDaemon(true); return thread;
        });
    }
    public void start()
    {
        mConnectors.keySet().forEach(id -> mWorkers.scheduleWithFixedDelay(() -> tick(id), 2, 2, TimeUnit.SECONDS));
    }
    public Map<String,Object> settings() { return mSettings.publicView(); }
    public Map<String,Object> updateSettings(JsonNode body) throws Exception
    {
        if(mClosed) throw new IllegalStateException("Notifications are unavailable");
        return mSettings.update(body);
    }
    /** Browser setup alone controls anonymous browser enrollment. Other connectors work without a public site. */
    public boolean ready()
    {
        return !mClosed && mAlerts.configuration().enabled() && mSettings.enabled("direct") && !mAlerts.configuration().browserSiteUrl().isEmpty();
    }
    private boolean connectorEnabled(String connector)
    {
        return !mClosed && mSettings.enabled(connector) && (!"direct".equals(connector) || !mAlerts.configuration().browserSiteUrl().isEmpty());
    }
    public boolean anyConnectorReady()
    {
        return !mClosed && mAlerts.configuration().enabled() && mConnectors.keySet().stream().anyMatch(this::connectorEnabled);
    }
    public static void validateDestination(NotificationDestination destination)
    {
        if(destination.target() instanceof NotificationDestination.Email email) NotificationConnectorSettings.validateEmail(email.address());
        else if(destination.target() instanceof NotificationDestination.Pushover pushover && !pushover.userKey().matches("[A-Za-z0-9]{30}"))
            throw new IllegalArgumentException("Enter a valid Pushover user or group key");
        else if(destination.target() instanceof NotificationDestination.Browser browser)
        {
            DirectWebPushSender.validateEndpoint(browser.endpoint());
            try { WebPushCodec.validateSubscription(browser.p256dh(), browser.auth()); }
            catch(java.security.GeneralSecurityException ignored) { throw new IllegalArgumentException("Choose a valid browser subscription"); }
        }
    }
    public String publicKey() throws Exception { return mSettings.directKeys().publicKey(); }

    /** Explicit setup tests use the same connector attempt and do not alter rules, cooldowns or subscriptions. */
    public Map<String,Object> testDestination(String id) throws Exception
    {
        if(mClosed) throw new IllegalStateException("Notifications are unavailable");
        var destination = mAlerts.destination(id).orElseThrow(() -> new IllegalArgumentException("This notification destination is unavailable"));
        if(!connectorEnabled(destination.connector())) throw new IllegalArgumentException("Enable this delivery mechanism before sending a test");
        if(destination.target() instanceof NotificationDestination.Browser browser && browser.subscriptionExpired())
            throw new IllegalArgumentException("Reconnect this browser before sending a test");
        long now = System.currentTimeMillis();
        NotificationConnector.Message message = new NotificationConnector.Message(UUID.randomUUID().toString(),
            "TEST: " + mAlerts.configuration().senderLabel(), "This is a VCE test notification.",
            mAlerts.configuration().browserSiteUrl(), now, now + 60_000);
        NotificationConnector.Result result;
        try { result = mConnectors.get(destination.connector()).send(message, destination); }
        catch(InterruptedException exception) { Thread.currentThread().interrupt(); throw exception; }
        catch(Exception ignored) { result = NotificationConnector.Result.failed("The test could not be sent. Check the destination and delivery settings, then try again."); }
        return Map.of("status", result.status(), "message", "retry".equals(result.status()) ?
            "The test could not be sent. Check the settings and try again; this test will not retry automatically." : result.message());
    }

    void tick(String connector)
    {
        if(mClosed) return;
        try
        {
            for(AlertDelivery delivery: mAlerts.pendingDeliveries(connector, 20))
            {
                if(mClosed) return;
                deliver(delivery);
            }
        }
        catch(InterruptedException ignored) { Thread.currentThread().interrupt(); }
        catch(Exception exception) { LOG.debug("Notification worker will check again ({})", exception.getClass().getSimpleName()); }
    }

    private void deliver(AlertDelivery delivery) throws Exception
    {
        long now = System.currentTimeMillis();
        var destination = mAlerts.destination(delivery.destinationId()).orElse(null);
        var topic = mAlerts.topics().stream().filter(t -> t.id().equals(delivery.topicId())).findFirst().orElse(null);
        if(destination == null || !destination.enabled() || !destination.connector().equals(delivery.connector()) ||
            !connectorEnabled(delivery.connector()) || !destination.topicIds().contains(delivery.topicId()) || topic == null || !topic.enabled() ||
            destination.target() instanceof NotificationDestination.Browser browser && (browser.subscriptionExpired() || !topic.visible()))
        {
            mAlerts.completeDelivery(delivery.id(), "cancelled", "", "The destination, delivery mechanism or topic is unavailable", 0); return;
        }
        if(now >= delivery.expiresAtMs())
        {
            mAlerts.completeDelivery(delivery.id(), "expired", "", "The alert expired before sending", 0); return;
        }
        String path = "listen".equals(delivery.clickAction()) ? "/?view=live" : "/?view=topics&topic=" +
            URLEncoder.encode(delivery.topicId(), StandardCharsets.UTF_8) + "&alert=" + URLEncoder.encode(delivery.alertId(), StandardCharsets.UTF_8);
        String site = mAlerts.configuration().browserSiteUrl();
        // Private topics have no public alert-detail page. A listening action still uses its normal access checks.
        if(!topic.visible() && !"listen".equals(delivery.clickAction())) site = "";
        var message = new NotificationConnector.Message(delivery.alertId(), delivery.title(), delivery.body(),
            site.isEmpty() ? "" : site + path, delivery.createdAtMs(), delivery.expiresAtMs());
        NotificationConnector.Result result;
        try { result = mConnectors.get(delivery.connector()).send(message, destination); }
        catch(java.io.IOException ignored) { result = NotificationConnector.Result.retry("The delivery service could not be reached. VCE will retry."); }
        catch(java.security.GeneralSecurityException | IllegalArgumentException ignored)
        {
            result = NotificationConnector.Result.failed("The notification could not be sent. Check the destination and delivery settings.");
        }
        if(mClosed) return;
        if("expired".equals(result.status()) && destination.target() instanceof NotificationDestination.Browser browser)
            mAlerts.markBrowserSubscriptionExpired(destination.id(), browser.endpoint(), browser.p256dh(), browser.auth());
        long retryAt = "retry".equals(result.status()) ? Math.max(result.retryAtMs(), System.currentTimeMillis() + Math.min(300_000, 5_000L << Math.min(6, delivery.attempts()))) : 0;
        mAlerts.completeDelivery(delivery.id(), result.status(), "", "accepted".equals(result.status()) ? "" : result.message(), retryAt);
    }

    public synchronized Map<String,Object> enroll(List<String> topics, JsonNode subscription) throws Exception
    {
        if(!ready()) throw new IllegalStateException("Browser notifications are not ready. Ask the administrator to finish setup.");
        requireTopics(topics, List.of());
        String endpoint = subscription.path("endpoint").asText();
        String p256dh = subscription.path("keys").path("p256dh").asText();
        String auth = subscription.path("keys").path("auth").asText();
        DirectWebPushSender.validateEndpoint(endpoint); WebPushCodec.validateSubscription(p256dh, auth);
        var existing = mAlerts.destinations().stream().filter(d -> d.target() instanceof NotificationDestination.Browser b && endpoint.equals(b.endpoint())).findFirst().orElse(null);
        if(existing != null)
        {
            var old = (NotificationDestination.Browser)existing.target();
            if(!p256dh.equals(old.p256dh()) || !auth.equals(old.auth()))
                throw new IllegalArgumentException("This browser subscription is already connected. Reconnect it from Notification settings.");
        }
        String token = token(); String id = existing == null ? UUID.randomUUID().toString() : existing.id();
        boolean expired = existing != null && ((NotificationDestination.Browser)existing.target()).subscriptionExpired();
        mAlerts.saveDestination(new NotificationDestination(id, "This browser", true,
            new NotificationDestination.Browser(endpoint, p256dh, auth, hashToken(token), expired), topics));
        return Map.of("device_id", id, "manage_token", token, "status", expired ? "reconnect_required" : "connected", "mode", "direct");
    }

    public NotificationDestination managedDestination(String token) throws Exception
    {
        if(mClosed) throw new IllegalStateException("Notifications are unavailable");
        return mAlerts.findBrowserByTokenHash(hashToken(token)).orElseThrow(() ->
            new SecurityException("This browser connection is unavailable. Subscribe again."));
    }
    public synchronized void updateBrowser(String token, List<String> topics) throws Exception
    {
        var old = managedDestination(token); requireTopics(topics, old.topicIds());
        mAlerts.saveDestination(old.withTopicIds(topics));
    }
    public synchronized void refreshSubscription(String token, JsonNode subscription) throws Exception
    {
        var old = managedDestination(token); var browser = (NotificationDestination.Browser)old.target();
        String endpoint = subscription.path("endpoint").asText();
        String p256dh = subscription.path("keys").path("p256dh").asText();
        String auth = subscription.path("keys").path("auth").asText();
        DirectWebPushSender.validateEndpoint(endpoint); WebPushCodec.validateSubscription(p256dh, auth);
        if(mAlerts.destinations().stream().anyMatch(d -> !old.id().equals(d.id()) && d.target() instanceof NotificationDestination.Browser b && endpoint.equals(b.endpoint())))
            throw new IllegalArgumentException("This browser subscription is already connected. Disconnect its previous connection first.");
        boolean unchanged = endpoint.equals(browser.endpoint()) && p256dh.equals(browser.p256dh()) && auth.equals(browser.auth());
        mAlerts.saveDestination(old.withBrowser(new NotificationDestination.Browser(endpoint, p256dh, auth,
            browser.manageTokenHash(), browser.subscriptionExpired() && unchanged)));
    }
    public synchronized void disconnect(String token) throws Exception { mAlerts.deleteDestination(managedDestination(token).id()); }
    private void requireTopics(List<String> ids, List<String> existing)
    {
        var visible = mAlerts.topics().stream().filter(t -> t.visible() && t.enabled()).map(AlertTopic::id).toList();
        if(ids.size() > 256 || ids.stream().anyMatch(id -> !visible.contains(id) && !existing.contains(id)))
            throw new IllegalArgumentException("A selected topic is unavailable. Refresh the topic list.");
    }
    public static String normalizeSiteUrl(String value)
    {
        URI uri;
        try { uri = URI.create(value == null ? "" : value.strip()); }
        catch(RuntimeException ignored) { throw new IllegalArgumentException("Enter this VCE site's HTTPS address"); }
        String host = uri.getHost();
        if(!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null || uri.getRawQuery() != null ||
            uri.getRawFragment() != null || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/")) || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException("Enter an HTTPS address without a path or sign-in details");
        return "https://" + host.toLowerCase(Locale.ROOT) + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
    }
    private static String token()
    {
        byte[] value = new byte[32]; new SecureRandom().nextBytes(value); return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
    public static String hashToken(String token)
    {
        if(token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw new SecurityException("This browser connection is unavailable. Subscribe again.");
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII))); }
        catch(java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
    @Override public void close()
    {
        mClosed = true; mWorkers.shutdownNow(); mConnectors.values().forEach(NotificationConnector::close);
        // Interrupting a worker does not finish an in-flight SQLite read. Join before the data owner closes.
        try
        {
            if(!mWorkers.awaitTermination(2, TimeUnit.SECONDS))
                LOG.warn("Notification delivery workers did not finish within the shutdown wait");
        }
        catch(InterruptedException exception) { Thread.currentThread().interrupt(); }
    }
}
