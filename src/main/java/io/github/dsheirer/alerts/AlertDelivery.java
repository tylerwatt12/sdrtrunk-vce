/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import com.fasterxml.jackson.annotation.JsonProperty;

/** One durable notification destination. The shared dispatcher owns attempts and expiry; accepted means provider acceptance, not human receipt. */
public record AlertDelivery(long id, @JsonProperty("alert_id") String alertId,
                             @JsonProperty("topic_id") String topicId,
                             @JsonProperty("topic_name") String topicName,
                             @JsonProperty("alert_name") String alertName, String title, String body,
                             @JsonProperty("click_action") String clickAction,
                             @JsonProperty("destination_id") String destinationId,
                             String connector, String state,
                             @JsonProperty("created_at_ms") long createdAtMs,
                             @JsonProperty("expires_at_ms") long expiresAtMs, int attempts,
                             @JsonProperty("remote_id") String remoteId, String error)
{
}
