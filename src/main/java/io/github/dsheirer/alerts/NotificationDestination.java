/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;

/** One private delivery destination and its topic routing. Public APIs must return purpose-built summaries. */
public record NotificationDestination(String id, String name, boolean enabled, Target target,
                                      @JsonProperty("topic_ids") List<String> topicIds)
{
    public NotificationDestination
    {
        id = AlertRule.text(id, "Destination ID", 80, false);
        name = AlertRule.text(name, "Destination name", 80, true);
        if(target == null) throw new IllegalArgumentException("Choose a notification destination");
        topicIds = topicIds != null ? List.copyOf(topicIds.stream().distinct().toList()) : List.of();
        if(topicIds.size() > 256) throw new IllegalArgumentException("Too many topic subscriptions");
    }
    public String connector() { return target.connector(); }
    public NotificationDestination withTopicIds(List<String> topics) { return new NotificationDestination(id, name, enabled, target, topics); }
    public NotificationDestination withBrowser(Browser browser) { return new NotificationDestination(id, name, enabled, browser, topicIds); }
    public NotificationDestination withEnabled(boolean value) { return new NotificationDestination(id, name, value, target, topicIds); }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({@JsonSubTypes.Type(value = Browser.class, name = "direct"),
        @JsonSubTypes.Type(value = Email.class, name = "smtp"), @JsonSubTypes.Type(value = Pushover.class, name = "pushover")})
    public sealed interface Target permits Browser, Email, Pushover { String connector(); }

    public record Browser(String endpoint, String p256dh, String auth,
                          @JsonProperty("manage_token_hash") String manageTokenHash,
                          @JsonProperty("subscription_expired") boolean subscriptionExpired) implements Target
    {
        public Browser
        {
            endpoint = AlertRule.text(endpoint, "Push endpoint", 2048, false);
            p256dh = AlertRule.text(p256dh, "Push public key", 160, false);
            auth = AlertRule.text(auth, "Push auth", 160, false);
            manageTokenHash = AlertRule.text(manageTokenHash, "Management token hash", 64, false);
            if(!manageTokenHash.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid management token hash");
        }
        public String connector() { return "direct"; }
        @Override public String toString() { return "Browser[redacted]"; }
    }
    public record Email(String address) implements Target
    {
        public Email { address = AlertRule.text(address, "Email address", 320, false); }
        public String connector() { return "smtp"; }
        @Override public String toString() { return "Email[redacted]"; }
    }
    public record Pushover(@JsonProperty("user_key") String userKey) implements Target
    {
        public Pushover { userKey = AlertRule.text(userKey, "Pushover user or group key", 30, false); }
        public String connector() { return "pushover"; }
        @Override public String toString() { return "Pushover[redacted]"; }
    }
}
