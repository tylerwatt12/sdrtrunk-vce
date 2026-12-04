/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.HashSet;
import java.util.List;

/** Bounded administrator configuration. Connector settings and credentials have a separate private persistence owner. */
public record TopicAlertConfiguration(long revision, boolean enabled, @JsonProperty("sender_label") String senderLabel,
                                     @JsonProperty("site_url") String browserSiteUrl, List<AlertTopic> topics, List<AlertRule> rules,
                                     @JsonProperty("builtin_action_button_enabled") boolean builtinActionButtonEnabled)
{
    public TopicAlertConfiguration
    {
        if(revision < 1) throw new IllegalArgumentException("Alert revision must be positive");
        senderLabel = AlertRule.text(senderLabel != null ? senderLabel : "VCE installation", "Sender label", 80, false);
        browserSiteUrl = AlertRule.text(browserSiteUrl, "Site URL", 2048, true);
        topics = topics != null ? List.copyOf(topics) : List.of(AlertTopic.administratorAlerts());
        rules = rules != null ? List.copyOf(rules) : List.of();
        if(topics.size() > 256 || rules.size() > 512) throw new IllegalArgumentException("Too many topics or rules");
        HashSet<String> ids = new HashSet<>();
        for(AlertTopic topic: topics) if(!ids.add(topic.id())) throw new IllegalArgumentException("Duplicate topic ID");
        if(topics.stream().noneMatch(t -> t.builtIn() && AlertTopic.ADMINISTRATOR_TOPIC_ID.equals(t.id())))
            throw new IllegalArgumentException("The built-in Administrator alerts topic is required");
        HashSet<String> ruleIds = new HashSet<>();
        for(AlertRule rule: rules)
        {
            if(!ruleIds.add(rule.id())) throw new IllegalArgumentException("Duplicate rule ID");
            if(!ids.contains(rule.topicId())) throw new IllegalArgumentException("Rule topic does not exist");
        }
    }

    public TopicAlertConfiguration(long revision, boolean enabled, String senderLabel, String browserSiteUrl,
                                   List<AlertTopic> topics, List<AlertRule> rules)
    {
        this(revision, enabled, senderLabel, browserSiteUrl, topics, rules, false);
    }

    public static TopicAlertConfiguration defaults()
    {
        return new TopicAlertConfiguration(1, false, "VCE installation", "", List.of(AlertTopic.administratorAlerts()), List.of(), false);
    }
}
