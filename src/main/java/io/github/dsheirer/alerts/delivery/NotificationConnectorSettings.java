package io.github.dsheirer.alerts.delivery;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.dsheirer.database.settings.ApplicationSettingsStore;
import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

/** Installation-owned connector settings. Secrets never appear in the public view or diagnostic strings. */
public final class NotificationConnectorSettings
{
    public static final String KEY = "alerts.notification.connectors";
    private final ApplicationSettingsStore mStore;
    private volatile Settings mSettings;

    public NotificationConnectorSettings(Path database) throws Exception
    {
        mStore = new ApplicationSettingsStore(database);
        mSettings = mStore.load(KEY, Settings.class).orElse(Settings.defaults());
    }

    public Settings get() { return mSettings; }
    public boolean enabled(String connector)
    {
        return switch(connector) {
            case "direct" -> mSettings.browser().enabled();
            case "smtp" -> mSettings.smtp().enabled();
            case "pushover" -> mSettings.pushover().enabled();
            default -> false;
        };
    }

    public Map<String,Object> publicView()
    {
        Settings s = mSettings;
        Map<String,Object> smtp = new LinkedHashMap<>();
        smtp.put("enabled", s.smtp().enabled()); smtp.put("host", s.smtp().host());
        smtp.put("port", s.smtp().port()); smtp.put("security", s.smtp().security());
        smtp.put("username", s.smtp().username()); smtp.put("password_saved", !s.smtp().password().isEmpty());
        smtp.put("from_address", s.smtp().fromAddress()); smtp.put("from_name", s.smtp().fromName());
        return Map.of("connectors_revision", s.revision(), "browser", Map.of("enabled", s.browser().enabled()),
            "smtp", smtp, "pushover", Map.of("enabled", s.pushover().enabled(),
                "application_token_saved", !s.pushover().applicationToken().isEmpty()));
    }

    public synchronized Map<String,Object> update(JsonNode body) throws Exception
    {
        Settings old = mSettings;
        if(!body.path("connectors_revision").canConvertToLong() || body.path("connectors_revision").asLong() != old.revision())
            throw new ConcurrentModificationException("Notification settings changed. Reload before saving.");
        Browser browser = old.browser(); Smtp smtp = old.smtp(); Pushover pushover = old.pushover();
        if(body.has("browser"))
        {
            JsonNode b = body.get("browser");
            browser = new Browser(bool(b, "enabled", browser.enabled()), browser.publicKey(), browser.privateKey());
        }
        if(body.has("smtp"))
        {
            JsonNode s = body.get("smtp");
            smtp = new Smtp(bool(s, "enabled", smtp.enabled()), text(s, "host", smtp.host(), 253).strip(),
                integer(s, "port", smtp.port()), text(s, "security", smtp.security(), 16),
                text(s, "username", smtp.username(), 512), text(s, "password", smtp.password(), 4096),
                text(s, "from_address", smtp.fromAddress(), 320).strip(), text(s, "from_name", smtp.fromName(), 100).strip());
        }
        if(body.has("pushover"))
        {
            JsonNode p = body.get("pushover");
            pushover = new Pushover(bool(p, "enabled", pushover.enabled()),
                text(p, "application_token", pushover.applicationToken(), 30).strip());
        }
        Settings next = new Settings(old.revision() + 1, browser, smtp, pushover);
        mStore.save(KEY, next); mSettings = next;
        return publicView();
    }

    public synchronized WebPushCodec.Keys directKeys() throws Exception
    {
        Browser browser = mSettings.browser();
        if(browser.privateKey().isEmpty())
        {
            WebPushCodec.Keys keys = WebPushCodec.generateKeys();
            Settings next = new Settings(mSettings.revision(), new Browser(browser.enabled(), keys.publicKey(), keys.privateKey()),
                mSettings.smtp(), mSettings.pushover());
            mStore.save(KEY, next); mSettings = next; browser = next.browser();
        }
        return new WebPushCodec.Keys(browser.publicKey(), browser.privateKey());
    }

    static boolean bool(JsonNode n, String key, boolean fallback)
    {
        if(!n.has(key)) return fallback;
        if(!n.get(key).isBoolean()) throw new IllegalArgumentException("Choose whether the delivery mechanism is enabled");
        return n.get(key).asBoolean();
    }
    static String text(JsonNode n, String key, String fallback, int maximum)
    {
        if(!n.has(key)) return fallback;
        if(!n.get(key).isTextual() || n.get(key).asText().length() > maximum || n.get(key).asText().indexOf('\0') >= 0)
            throw new IllegalArgumentException("A notification setting is invalid or too long");
        return n.get(key).asText();
    }
    private static int integer(JsonNode n, String key, int fallback)
    {
        if(!n.has(key)) return fallback;
        if(!n.get(key).isIntegralNumber() || !n.get(key).canConvertToInt()) throw new IllegalArgumentException("Enter a valid SMTP port");
        return n.get(key).asInt();
    }

    public static void validateEmail(String value)
    {
        try
        {
            InternetAddress address = new InternetAddress(value, true); address.validate();
            if(address.isGroup() || !value.equals(address.getAddress()) || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)
                throw new AddressException();
        }
        catch(AddressException ignored) { throw new IllegalArgumentException("Enter one valid email address"); }
    }

    public record Settings(long revision, Browser browser, Smtp smtp, Pushover pushover)
    {
        public Settings
        {
            if(revision < 1) throw new IllegalArgumentException("Invalid notification settings revision");
        }
        public static Settings defaults()
        {
            return new Settings(1, new Browser(false, "", ""), new Smtp(false, "", 587, "starttls", "", "", "", ""),
                new Pushover(false, ""));
        }
        @Override public String toString() { return "NotificationSettings[redacted]"; }
    }
    public record Browser(boolean enabled, @JsonProperty("public_key") String publicKey,
                          @JsonProperty("private_key") String privateKey)
    {
        @Override public String toString() { return "BrowserSettings[redacted]"; }
    }
    public record Smtp(boolean enabled, String host, int port, String security, String username, String password,
                       @JsonProperty("from_address") String fromAddress, @JsonProperty("from_name") String fromName)
    {
        public Smtp
        {
            if(!Set.of("starttls", "tls", "none").contains(security)) throw new IllegalArgumentException("Choose SMTP connection security");
            if(port < 1 || port > 65535) throw new IllegalArgumentException("Enter an SMTP port between 1 and 65535");
            if(enabled)
            {
                if(host.isBlank() || !host.matches("[A-Za-z0-9._:-]+")) throw new IllegalArgumentException("Enter an SMTP hostname or IP address");
                validateEmail(fromAddress);
                if(!username.isEmpty() && password.isEmpty()) throw new IllegalArgumentException("Enter the SMTP password or app password");
            }
            if(fromName.indexOf('\r') >= 0 || fromName.indexOf('\n') >= 0) throw new IllegalArgumentException("Enter a sender name on one line");
        }
        @Override public String toString() { return "SmtpSettings[redacted]"; }
    }
    public record Pushover(boolean enabled, @JsonProperty("application_token") String applicationToken)
    {
        public Pushover
        {
            if(enabled && !applicationToken.matches("[A-Za-z0-9]{30}")) throw new IllegalArgumentException("Enter a valid Pushover application API token");
        }
        @Override public String toString() { return "PushoverSettings[redacted]"; }
    }
}
