/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.database.SdrTrunkDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Bounded, explicit configuration, guest membership, history, and durable delivery storage. Never used on decode threads. */
public final class TopicAlertStore
{
    public static final int MAXIMUM_DEVICES = 1000;
    public static final int MAXIMUM_MESSAGES = 2000;
    public static final int MAXIMUM_PENDING_DELIVERIES = 2000;
    public static final int MAXIMUM_DELIVERIES = 20000;
    private final Path mPath;
    private final ObjectMapper mMapper = new ObjectMapper();

    public TopicAlertStore(Path path) { mPath = path.toAbsolutePath().normalize(); }

    public TopicAlertConfiguration configuration() throws IOException, SQLException
    {
        try(Connection connection = openRead()) { return configuration(connection); }
    }

    private TopicAlertConfiguration configuration(Connection connection) throws IOException, SQLException
    {
        Settings settings;
        try(PreparedStatement query = connection.prepareStatement("SELECT settings_json FROM application_settings WHERE key='alert.configuration'"); ResultSet rows = query.executeQuery())
        {
            if(!rows.next()) throw new SQLException("Alert configuration is missing; run the Application Migrator");
            settings = mMapper.readValue(rows.getString(1), Settings.class);
        }
        List<AlertTopic> topics = new ArrayList<>();
        try(Statement query = connection.createStatement(); ResultSet rows = query.executeQuery("SELECT id,name,description,visible,enabled,built_in FROM topic_alert_topic ORDER BY built_in DESC,name,id LIMIT 257"))
        {
            while(rows.next()) topics.add(new AlertTopic(rows.getString(1), rows.getString(2), rows.getString(3), rows.getBoolean(4), rows.getBoolean(5), rows.getBoolean(6)));
        }
        List<AlertRule> rules = new ArrayList<>();
        try(Statement query = connection.createStatement(); ResultSet rows = query.executeQuery("SELECT id,topic_id,rule_json FROM topic_alert_rule ORDER BY id LIMIT 513"))
        {
            while(rows.next())
            {
                AlertRule rule = mMapper.readValue(rows.getString(3), AlertRule.class);
                if(!rule.id().equals(rows.getString(1)) || !rule.topicId().equals(rows.getString(2)))
                    throw new SQLException("Alert rule ownership does not match its stored document");
                rules.add(rule);
            }
        }
        return new TopicAlertConfiguration(settings.revision(), settings.enabled(), settings.senderLabel(), settings.siteUrl(), topics, rules, settings.builtinActionButtonEnabled());
    }

    public synchronized TopicAlertConfiguration updateConfiguration(TopicAlertConfiguration next, long expectedRevision) throws IOException, SQLException
    {
        if(expectedRevision < 1 || expectedRevision == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid alert revision");
        try(Connection connection = open())
        {
            connection.setAutoCommit(false);
            try
            {
                TopicAlertConfiguration saved = new TopicAlertConfiguration(expectedRevision + 1, next.enabled(), next.senderLabel(), next.browserSiteUrl(), next.topics(), next.rules(), next.builtinActionButtonEnabled());
                try(PreparedStatement update = connection.prepareStatement("UPDATE application_settings SET settings_json=?,updated_at_ms=? WHERE key='alert.configuration' AND json_extract(settings_json,'$.revision')=?"))
                {
                    update.setString(1, mMapper.writeValueAsString(new Settings(saved.revision(), saved.enabled(), saved.senderLabel(), saved.browserSiteUrl(), saved.builtinActionButtonEnabled())));
                    update.setLong(2, System.currentTimeMillis()); update.setLong(3, expectedRevision);
                    if(update.executeUpdate() != 1) throw new RevisionConflictException();
                }
                try(PreparedStatement update = connection.prepareStatement("INSERT INTO topic_alert_topic(id,name,description,visible,enabled,built_in) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,description=excluded.description,visible=excluded.visible,enabled=excluded.enabled,built_in=excluded.built_in"))
                {
                    for(AlertTopic topic: saved.topics())
                    {
                        update.setString(1, topic.id()); update.setString(2, topic.name()); update.setString(3, topic.description());
                        update.setBoolean(4, topic.visible()); update.setBoolean(5, topic.enabled()); update.setBoolean(6, topic.builtIn()); update.addBatch();
                    }
                    update.executeBatch();
                }
                removeAbsent(connection, "topic_alert_rule", saved.rules().stream().map(AlertRule::id).toList());
                try(PreparedStatement update = connection.prepareStatement("INSERT INTO topic_alert_rule(id,topic_id,rule_json) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET topic_id=excluded.topic_id,rule_json=excluded.rule_json"))
                {
                    for(AlertRule rule: saved.rules())
                    {
                        update.setString(1, rule.id()); update.setString(2, rule.topicId()); update.setString(3, mMapper.writeValueAsString(rule)); update.addBatch();
                    }
                    update.executeBatch();
                }
                removeAbsent(connection, "topic_alert_topic", saved.topics().stream().map(AlertTopic::id).toList());
                connection.commit(); return saved;
            }
            catch(IOException | SQLException | RuntimeException exception) { connection.rollback(); throw exception; }
        }
    }

    private static void removeAbsent(Connection connection, String table, List<String> ids) throws SQLException
    {
        if("topic_alert_topic".equals(table))
        {
            String filter = ids.isEmpty() ? "" : " AND m.topic_id NOT IN (" + placeholders(ids.size()) + ")";
            try(PreparedStatement query = connection.prepareStatement("SELECT 1 FROM topic_alert_message m JOIN topic_alert_delivery d ON d.alert_id=m.id WHERE d.state IN ('pending','retry')" + filter + " LIMIT 1"))
            {
                for(int i = 0; i < ids.size(); i++) query.setString(i + 1, ids.get(i));
                try(ResultSet rows = query.executeQuery())
                {
                    if(rows.next()) throw new IllegalArgumentException("Disable this topic and wait for pending notifications to finish before deleting it.");
                }
            }
        }
        String sql = "DELETE FROM " + table + (ids.isEmpty() ? "" : " WHERE id NOT IN (" + placeholders(ids.size()) + ")");
        try(PreparedStatement delete = connection.prepareStatement(sql))
        {
            for(int i = 0; i < ids.size(); i++) delete.setString(i + 1, ids.get(i));
            delete.executeUpdate();
        }
    }

    public List<NotificationDestination> destinations() throws SQLException
    {
        try(Connection connection = openRead(); Statement query = connection.createStatement();
            ResultSet rows = query.executeQuery("SELECT * FROM notification_destination ORDER BY name,id LIMIT " + (MAXIMUM_DEVICES + 1)))
        {
            List<NotificationDestination> result = new ArrayList<>();
            while(rows.next()) result.add(destination(connection, rows));
            if(result.size() > MAXIMUM_DEVICES) throw new SQLException("Notification destination capacity exceeded");
            return List.copyOf(result);
        }
    }

    /** Indexed topic routing; hidden topics remain usable by administrator-owned destinations. */
    List<NotificationDestination> destinationsForTopic(String topicId) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(
            "SELECT v.* FROM notification_membership membership JOIN notification_destination v ON v.id=membership.destination_id WHERE membership.topic_id=? AND v.enabled=1 ORDER BY membership.destination_id LIMIT " + (MAXIMUM_DEVICES + 1)))
        {
            query.setString(1, topicId); List<NotificationDestination> result = new ArrayList<>();
            try(ResultSet rows = query.executeQuery())
            {
                while(rows.next()) result.add(destination(rows, List.of(topicId)));
            }
            if(result.size() > MAXIMUM_DEVICES) throw new SQLException("Notification destination capacity exceeded");
            return List.copyOf(result);
        }
    }

    /** Latest receiver assignments; no retained-event scan and no lookup on decoder callbacks. */
    public Map<String,SystemFact> currentSystemFacts() throws SQLException
    {
        try(Connection connection = openHistory(); Statement query = connection.createStatement(); ResultSet rows = query.executeQuery("""
            SELECT receiver.configuration_id,system.system_key,receiver.last_seen_ms
            FROM receiver_channel receiver JOIN radio_system system ON system.id=receiver.radio_system_id
            JOIN configuration.configuration_channel channel ON channel.configuration_id=receiver.configuration_id
            WHERE channel.channel_kind='TRUNKED'
            ORDER BY receiver.configuration_id LIMIT 4096
            """))
        {
            Map<String,SystemFact> result = new HashMap<>();
            while(rows.next()) result.put(rows.getString(1), new SystemFact(rows.getString(2), rows.getLong(3)));
            return Map.copyOf(result);
        }
    }
    public record SystemFact(String systemKey, long lastSeenMs) {}

    public Optional<NotificationDestination> destination(String id) throws SQLException
    {
        return findDestination("id=?", id);
    }
    public Optional<NotificationDestination> findBrowserByTokenHash(String hash) throws SQLException
    {
        return findDestination("connector='direct' AND json_extract(settings_json,'$.manage_token_hash')=?", hash);
    }
    private Optional<NotificationDestination> findDestination(String filter, String value) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(
            "SELECT * FROM notification_destination WHERE " + filter))
        {
            query.setString(1, value);
            try(ResultSet rows = query.executeQuery()) { return rows.next() ? Optional.of(destination(connection, rows)) : Optional.empty(); }
        }
    }
    private NotificationDestination destination(Connection connection, ResultSet row) throws SQLException
    {
        return destination(row, memberships(connection, "notification_membership", "destination_id", row.getString("id")));
    }
    private NotificationDestination destination(ResultSet row, List<String> topicIds) throws SQLException
    {
        try
        {
            var target = mMapper.readValue(row.getString("settings_json"), NotificationDestination.Target.class);
            if(!target.connector().equals(row.getString("connector"))) throw new SQLException("Notification destination connector differs from its settings");
            return new NotificationDestination(row.getString("id"), row.getString("name"), row.getBoolean("enabled"), target, topicIds);
        }
        catch(IOException | IllegalArgumentException exception) { throw new SQLException("Notification destination settings are invalid", exception); }
    }
    public synchronized void saveDestination(NotificationDestination destination) throws SQLException
    {
        saveDestination(destination, null);
    }
    public synchronized TopicAlertConfiguration saveDestination(NotificationDestination destination, long expectedRevision) throws SQLException
    {
        return saveDestination(destination, Long.valueOf(expectedRevision));
    }
    private TopicAlertConfiguration saveDestination(NotificationDestination destination, Long expectedRevision) throws SQLException
    {
        String json;
        try { json = mMapper.writerFor(NotificationDestination.Target.class).writeValueAsString(destination.target()); }
        catch(IOException exception) { throw new SQLException("Notification destination could not be saved", exception); }
        try(Connection connection = open())
        {
            connection.setAutoCommit(false);
            try
            {
                if(expectedRevision != null) advanceRevision(connection, expectedRevision);
                requireCapacity(connection, "notification_destination", destination.id(), MAXIMUM_DEVICES);
                Set<String> retained = new java.util.HashSet<>(memberships(connection, "notification_membership", "destination_id", destination.id()));
                if(destination.target() instanceof NotificationDestination.Browser) requireTopics(connection, destination.topicIds(), retained);
                else requireExistingTopics(connection, destination.topicIds());
                if(!(destination.target() instanceof NotificationDestination.Browser))
                    try(PreparedStatement cancel = connection.prepareStatement("UPDATE topic_alert_delivery SET state='cancelled',updated_at_ms=? WHERE destination_id=? AND state IN ('pending','retry') AND EXISTS(SELECT 1 FROM notification_destination WHERE id=? AND (connector<>? OR settings_json<>?))"))
                    {
                        cancel.setLong(1, System.currentTimeMillis()); cancel.setString(2, destination.id()); cancel.setString(3, destination.id());
                        cancel.setString(4, destination.connector()); cancel.setString(5, json); cancel.executeUpdate();
                    }
                try(PreparedStatement update = connection.prepareStatement(
                    "INSERT INTO notification_destination(id,name,enabled,connector,settings_json) VALUES(?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,enabled=excluded.enabled,connector=excluded.connector,settings_json=excluded.settings_json"))
                {
                    update.setString(1, destination.id()); update.setString(2, destination.name()); update.setBoolean(3, destination.enabled());
                    update.setString(4, destination.connector()); update.setString(5, json); update.executeUpdate();
                }
                replaceMemberships(connection, "notification_membership", "destination_id", destination.id(), destination.topicIds());
                try(PreparedStatement cancel = connection.prepareStatement(
                    "UPDATE topic_alert_delivery SET state='cancelled',updated_at_ms=? WHERE destination_id=? AND state IN ('pending','retry') AND (?=0 OR alert_id IN (SELECT id FROM topic_alert_message WHERE topic_id NOT IN (SELECT topic_id FROM notification_membership WHERE destination_id=?)))"))
                {
                    cancel.setLong(1, System.currentTimeMillis()); cancel.setString(2, destination.id()); cancel.setBoolean(3, destination.enabled());
                    cancel.setString(4, destination.id()); cancel.executeUpdate();
                }
                TopicAlertConfiguration saved = expectedRevision != null ? configurationChecked(connection) : null;
                connection.commit(); return saved;
            }
            catch(SQLException | RuntimeException exception) { connection.rollback(); throw exception; }
        }
    }
    private static void requireExistingTopics(Connection connection, List<String> topics) throws SQLException
    {
        try(PreparedStatement query = connection.prepareStatement("SELECT 1 FROM topic_alert_topic WHERE id=?"))
        {
            for(String topic: topics)
            {
                query.setString(1, topic);
                try(ResultSet rows = query.executeQuery()) { if(!rows.next()) throw new IllegalArgumentException("Alert topic does not exist"); }
            }
        }
    }
    public synchronized boolean markBrowserSubscriptionExpired(String id, String endpoint, String p256dh, String auth) throws SQLException
    {
        try(Connection connection = open())
        {
            connection.setAutoCommit(false);
            try
            {
                boolean matched;
                try(PreparedStatement update = connection.prepareStatement(
                    "UPDATE notification_destination SET settings_json=json_set(settings_json,'$.subscription_expired',json('true')) WHERE id=? AND connector='direct' AND json_extract(settings_json,'$.endpoint')=? AND json_extract(settings_json,'$.p256dh')=? AND json_extract(settings_json,'$.auth')=?"))
                {
                    update.setString(1, id); update.setString(2, endpoint); update.setString(3, p256dh); update.setString(4, auth);
                    matched = update.executeUpdate() != 0;
                }
                if(matched)
                    try(PreparedStatement update = connection.prepareStatement("UPDATE topic_alert_delivery SET state='expired',updated_at_ms=? WHERE destination_id=? AND state IN ('pending','retry')"))
                    { update.setLong(1, System.currentTimeMillis()); update.setString(2, id); update.executeUpdate(); }
                connection.commit(); return matched;
            }
            catch(SQLException | RuntimeException exception) { connection.rollback(); throw exception; }
        }
    }
    public synchronized void deleteDestination(String id) throws SQLException
    {
        deleteDestination(id, null);
    }
    public synchronized TopicAlertConfiguration deleteDestination(String id, long expectedRevision) throws SQLException
    {
        return deleteDestination(id, Long.valueOf(expectedRevision));
    }
    private TopicAlertConfiguration deleteDestination(String id, Long expectedRevision) throws SQLException
    {
        try(Connection connection = open())
        {
            connection.setAutoCommit(false);
            try
            {
                if(expectedRevision != null) advanceRevision(connection, expectedRevision);
                try(PreparedStatement update = connection.prepareStatement("UPDATE topic_alert_delivery SET state='cancelled',updated_at_ms=? WHERE destination_id=? AND state IN ('pending','retry')"))
                { update.setLong(1, System.currentTimeMillis()); update.setString(2, id); update.executeUpdate(); }
                try(PreparedStatement delete = connection.prepareStatement("DELETE FROM notification_destination WHERE id=?"))
                { delete.setString(1, id); delete.executeUpdate(); }
                TopicAlertConfiguration saved = expectedRevision != null ? configurationChecked(connection) : null;
                connection.commit(); return saved;
            }
            catch(SQLException | RuntimeException exception) { connection.rollback(); throw exception; }
        }
    }

    private TopicAlertConfiguration configurationChecked(Connection connection) throws SQLException
    {
        try { return configuration(connection); }
        catch(IOException exception) { throw new SQLException("Alert configuration is invalid", exception); }
    }
    private static void advanceRevision(Connection connection, long expectedRevision) throws SQLException
    {
        if(expectedRevision < 1 || expectedRevision == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid alert revision");
        try(PreparedStatement update = connection.prepareStatement("UPDATE application_settings SET settings_json=json_set(settings_json,'$.revision',?),updated_at_ms=? WHERE key='alert.configuration' AND json_extract(settings_json,'$.revision')=?"))
        {
            update.setLong(1, expectedRevision + 1); update.setLong(2, System.currentTimeMillis()); update.setLong(3, expectedRevision);
            if(update.executeUpdate() != 1) throw new RevisionConflictException();
        }
    }

    private static List<String> memberships(Connection connection, String table, String owner, String id) throws SQLException
    {
        try(PreparedStatement query = connection.prepareStatement("SELECT topic_id FROM " + table + " WHERE " + owner + "=? ORDER BY topic_id LIMIT 257"))
        {
            query.setString(1, id); List<String> result = new ArrayList<>(); try(ResultSet rows = query.executeQuery()) { while(rows.next()) result.add(rows.getString(1)); }
            if(result.size() > 256) throw new SQLException("Topic subscription capacity exceeded"); return List.copyOf(result);
        }
    }

    private static void replaceMemberships(Connection connection, String table, String owner, String id, List<String> topics) throws SQLException
    {
        try(PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table + " WHERE " + owner + "=?")) { delete.setString(1, id); delete.executeUpdate(); }
        try(PreparedStatement update = connection.prepareStatement("INSERT INTO " + table + "(" + owner + ",topic_id) VALUES(?,?)"))
        {
            for(String topic: topics) { update.setString(1, id); update.setString(2, topic); update.addBatch(); } update.executeBatch();
        }
    }

    private static void requireTopics(Connection connection, List<String> topics, Set<String> retained) throws SQLException
    {
        try(PreparedStatement query = connection.prepareStatement("SELECT visible,enabled FROM topic_alert_topic WHERE id=?"))
        {
            for(String topic: topics)
            {
                query.setString(1, topic); try(ResultSet rows = query.executeQuery())
                {
                    if(!rows.next() || (!rows.getBoolean(1) || !rows.getBoolean(2)) && !retained.contains(topic))
                        throw new IllegalArgumentException("Topic is not available for subscription");
                }
            }
        }
    }

    private static void requireCapacity(Connection connection, String table, String id, int maximum) throws SQLException
    {
        try(PreparedStatement query = connection.prepareStatement("SELECT (SELECT count(*) FROM " + table + "),(SELECT count(*) FROM " + table + " WHERE id=?)"))
        {
            query.setString(1, id); try(ResultSet rows = query.executeQuery())
            {
                if(rows.next() && rows.getInt(1) >= maximum && rows.getInt(2) == 0)
                    throw new IllegalArgumentException("Maximum of " + maximum + " notification destinations" + " reached");
            }
        }
    }

    /** Returns false on durable-outbox saturation. The observer drops this alert rather than blocking receiving. */
    public synchronized boolean publish(AlertTopic topic, String ruleId, String alertName, AlertEvent event, String title, String body,
                                         String clickAction, List<NotificationDestination> destinations, long now) throws SQLException
    {
        return publish(topic, ruleId, alertName, event, title, body, clickAction, AlertAction.NONE, destinations, now);
    }

    public synchronized boolean publish(AlertTopic topic, String ruleId, String alertName, AlertEvent event, String title, String body,
                                         String clickAction, AlertAction action, List<NotificationDestination> destinations, long now) throws SQLException
    {
        return publish(topic, ruleId, alertName, event, title, body, clickAction, action, destinations, now, now);
    }

    /** The delivery eligibility deadline is independent of when matching and durable history were recorded. */
    synchronized boolean publish(AlertTopic topic, String ruleId, String alertName, AlertEvent event, String title, String body,
                                 String clickAction, AlertAction action, List<NotificationDestination> destinations, long now,
                                 long nextAttemptAtMs) throws SQLException
    {
        if(action == null) action = AlertAction.NONE;
        String actionJson;
        try { actionJson = action.entityRef() != null ? mMapper.writeValueAsString(action.entityRef()) : null; }
        catch(IOException exception) { throw new SQLException("The alert action could not be saved", exception); }
        if(actionJson != null && actionJson.length() > 2048) throw new IllegalArgumentException("Alert action exceeds its limit");
        if(destinations.size() > MAXIMUM_DEVICES) throw new IllegalArgumentException("Maximum of " + MAXIMUM_DEVICES + " notification recipients exceeded");
        if(destinations.stream().map(NotificationDestination::id).distinct().count() != destinations.size())
            throw new IllegalArgumentException("Notification recipients must be unique");
        try(Connection connection = open())
        {
            connection.setAutoCommit(false);
            try
            {
                try(PreparedStatement query = connection.prepareStatement("SELECT (SELECT count(*) FROM notification_membership membership JOIN notification_destination device ON device.id=membership.destination_id WHERE membership.topic_id=? AND device.enabled=1),(SELECT count(*) FROM topic_alert_delivery WHERE state IN ('pending','retry')),(SELECT count(*) FROM topic_alert_delivery WHERE alert_id IN (SELECT alert_id FROM topic_alert_delivery WHERE state IN ('pending','retry')))"))
                {
                    query.setString(1, topic.id());
                    try(ResultSet rows = query.executeQuery())
                    {
                        rows.next();
                        if(rows.getInt(1) > MAXIMUM_DEVICES) throw new IllegalArgumentException("Maximum of " + MAXIMUM_DEVICES + " notification recipients exceeded");
                        if(rows.getInt(2) + destinations.size() > MAXIMUM_PENDING_DELIVERIES || rows.getInt(3) + destinations.size() > MAXIMUM_DELIVERIES) { connection.rollback(); return false; }
                    }
                }
                String alertId = UUID.randomUUID().toString(); long expiresAt = now + 3_600_000;
                try(PreparedStatement update = connection.prepareStatement("INSERT INTO topic_alert_message(id,rule_id,topic_id,topic_name,alert_name,title,body,click_action,event_type,created_at_ms,expires_at_ms,action_kind,action_entity_ref_json,source_call_uuid) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)"))
                {
                    update.setString(1, alertId); update.setString(2, ruleId); update.setString(3, topic.id()); update.setString(4, topic.name());
                    update.setString(5, alertName); update.setString(6, title); update.setString(7, body); update.setString(8, clickAction); update.setString(9, event.trigger());
                    update.setLong(10, now); update.setLong(11, expiresAt); update.setString(12, action.kind());
                    update.setString(13, actionJson); update.setString(14, event.sourceCallUuid()); update.executeUpdate();
                }
                try(PreparedStatement update = connection.prepareStatement("INSERT INTO topic_alert_delivery(alert_id,destination_id,connector,state,attempts,next_at_ms,remote_id,error,updated_at_ms) SELECT ?,?,?,'pending',0,?,'','',? FROM notification_destination WHERE id=? AND enabled=1"))
                {
                    for(NotificationDestination destination: destinations)
                    {
                        update.setString(1, alertId); update.setString(2, destination.id());
                        update.setString(3, destination.connector());
                        update.setLong(4, Math.max(now, nextAttemptAtMs)); update.setLong(5, now); update.setString(6, destination.id()); update.addBatch();
                    }
                    update.executeBatch();
                }
                prune(connection, now); connection.commit(); return true;
            }
            catch(SQLException | RuntimeException exception) { connection.rollback(); throw exception; }
        }
    }

    /** Exact committed recording provenance can release only a not-yet-attempted initial delivery. */
    synchronized void releaseRecordingReady(List<String> sourceReferences, long now) throws SQLException
    {
        if(sourceReferences.isEmpty()) return;
        if(sourceReferences.size() > 128) throw new IllegalArgumentException("Recording source reference limit exceeded");
        try(Connection connection = open(); PreparedStatement update = connection.prepareStatement(
            "UPDATE topic_alert_delivery SET next_at_ms=?,updated_at_ms=? WHERE state='pending' AND attempts=0 AND next_at_ms>?" +
            " AND alert_id IN (SELECT id FROM topic_alert_message WHERE event_type IN ('call','tone') AND source_call_uuid IN (" +
            placeholders(sourceReferences.size()) + "))"))
        {
            update.setLong(1, now); update.setLong(2, now); update.setLong(3, now);
            for(int index = 0; index < sourceReferences.size(); index++) update.setString(index + 4, sourceReferences.get(index));
            update.executeUpdate();
        }
    }

    public List<AlertDelivery> pendingDeliveries(int limit) throws SQLException
    {
        return pendingDeliveries(limit, System.currentTimeMillis());
    }

    List<AlertDelivery> pendingDeliveries(int limit, long now) throws SQLException { return pendingDeliveries(null, limit, now); }
    List<AlertDelivery> pendingDeliveries(String connector, int limit, long now) throws SQLException
    {
        String filter = connector != null ? " AND d.connector=?" : "";
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(deliverySelect() +
            " WHERE d.state IN ('pending','retry') AND d.next_at_ms<=? AND m.expires_at_ms>? AND t.enabled=1 AND (d.connector<>'direct' OR t.visible=1)" + filter + " ORDER BY d.next_at_ms,d.id LIMIT ?"))
        {
            query.setLong(1, now); query.setLong(2, now); int index = 3;
            if(connector != null) query.setString(index++, connector);
            query.setInt(index, Math.clamp(limit, 1, 100));
            List<AlertDelivery> result = new ArrayList<>();
            try(ResultSet rows = query.executeQuery()) { while(rows.next()) result.add(delivery(rows)); }
            return List.copyOf(result);
        }
    }

    /** Latest operator-visible outcome per destination, bounded by the retained notification queue. */
    public Map<String,Map<String,Object>> lastDeliveryStatuses() throws SQLException
    {
        try(Connection connection = openRead(); Statement query = connection.createStatement(); ResultSet rows = query.executeQuery(
            "SELECT destination_id,state,error,updated_at_ms,next_at_ms FROM topic_alert_delivery WHERE id IN (SELECT max(id) FROM topic_alert_delivery WHERE destination_id IS NOT NULL GROUP BY destination_id)"))
        {
            Map<String,Map<String,Object>> result = new LinkedHashMap<>();
            while(rows.next()) result.put(rows.getString(1), Map.of("state", rows.getString(2), "error", rows.getString(3),
                "updated_at_ms", rows.getLong(4), "next_at_ms", rows.getLong(5)));
            return Map.copyOf(result);
        }
    }

    public Optional<AlertDelivery> delivery(long id) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(deliverySelect() + " WHERE d.id=?"))
        {
            query.setLong(1, id); try(ResultSet rows = query.executeQuery()) { return rows.next() ? Optional.of(delivery(rows)) : Optional.empty(); }
        }
    }

    public List<AlertDelivery> deliveriesForAlert(String alertId) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(deliverySelect() + " WHERE d.alert_id=? ORDER BY d.id LIMIT " + (MAXIMUM_DEVICES + 1)))
        {
            query.setString(1, alertId); List<AlertDelivery> result = new ArrayList<>();
            try(ResultSet rows = query.executeQuery()) { while(rows.next()) result.add(delivery(rows)); }
            if(result.size() > MAXIMUM_DEVICES) throw new SQLException("Alert recipient capacity exceeded");
            return List.copyOf(result);
        }
    }

    private static String deliverySelect()
    {
        return "SELECT d.id,m.id,m.topic_id,m.topic_name,m.alert_name,m.title,m.body,m.click_action,d.destination_id,d.connector,d.state,m.created_at_ms,m.expires_at_ms,d.attempts,d.remote_id,d.error FROM topic_alert_delivery d JOIN topic_alert_message m ON m.id=d.alert_id JOIN topic_alert_topic t ON t.id=m.topic_id";
    }
    private static AlertDelivery delivery(ResultSet rows) throws SQLException
    {
        return new AlertDelivery(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6),
            rows.getString(7), rows.getString(8), rows.getString(9), rows.getString(10), rows.getString(11), rows.getLong(12), rows.getLong(13), rows.getInt(14), rows.getString(15), rows.getString(16));
    }

    public synchronized void completeDelivery(long id, String state, String remoteId, String error, long retryAtMs) throws SQLException
    {
        if(!Set.of("pending", "retry", "accepted", "failed", "expired", "cancelled", "opened").contains(state))
            throw new IllegalArgumentException("Unknown delivery status");
        if(retryAtMs > 0) state = "retry";
        try(Connection connection = open(); PreparedStatement update = connection.prepareStatement("UPDATE topic_alert_delivery SET state=?,remote_id=?,error=?,attempts=min(attempts+1,100),next_at_ms=?,updated_at_ms=? WHERE id=? AND state<>'opened' AND (state<>'accepted' OR ?='opened') AND (state NOT IN ('failed','expired','cancelled') OR ? IN ('accepted','opened'))"))
        {
            update.setString(1, state); update.setString(2, AlertRule.text(remoteId, "Remote alert ID", 240, true));
            update.setString(3, bounded(error, 512)); update.setLong(4, Math.max(0, retryAtMs)); update.setLong(5, System.currentTimeMillis()); update.setLong(6, id);
            update.setString(7, state); update.setString(8, state); update.executeUpdate();
        }
    }

    public Map<String,Object> history(List<String> topicIds, int limit, int offset) throws SQLException
    {
        limit = Math.clamp(limit, 1, 100); offset = Math.clamp(offset, 0, MAXIMUM_MESSAGES);
        if(topicIds != null && topicIds.isEmpty()) return Map.of("items", List.of(), "total", 0, "limit", limit, "offset", offset);
        String filter = topicIds == null ? "" : " WHERE m.topic_id IN (" + placeholders(topicIds.size()) + ") AND t.visible=1";
        try(Connection connection = openRead())
        {
            List<Map<String,Object>> items = new ArrayList<>(); int total;
            try(PreparedStatement query = connection.prepareStatement("SELECT count(*) FROM topic_alert_message m JOIN topic_alert_topic t ON t.id=m.topic_id" + filter))
            {
                setTopics(query, topicIds); try(ResultSet rows = query.executeQuery()) { rows.next(); total = rows.getInt(1); }
            }
            try(PreparedStatement query = connection.prepareStatement(historySelect() + filter + " ORDER BY m.created_at_ms DESC,m.id LIMIT ? OFFSET ?"))
            {
                int index = setTopics(query, topicIds); query.setInt(index++, limit); query.setInt(index, offset);
                try(ResultSet rows = query.executeQuery())
                {
                    while(rows.next()) items.add(historyItem(rows));
                }
            }
            return Map.of("items", List.copyOf(items), "total", total, "limit", limit, "offset", offset);
        }
    }

    /** Public detail lookup uses the opaque message primary key and current topic visibility. */
    public Optional<Map<String,Object>> historyItem(String id) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(historySelect() + " WHERE m.id=? AND t.visible=1"))
        {
            query.setString(1, id);
            try(ResultSet rows = query.executeQuery()) { return rows.next() ? Optional.of(historyItem(rows)) : Optional.empty(); }
        }
    }

    /** Private exact-call reference; deliberately excluded from public history and every delivery payload. */
    public Optional<String> sourceCallUuid(String alertId) throws SQLException
    {
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement("SELECT m.source_call_uuid FROM topic_alert_message m JOIN topic_alert_topic t ON t.id=m.topic_id WHERE m.id=? AND t.visible=1"))
        {
            query.setString(1, alertId);
            try(ResultSet rows = query.executeQuery())
            {
                return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
            }
        }
    }

    /** Bounded exact-source lookup. Hidden and removed topics never become related-alert destinations. */
    public List<Map<String,Object>> historyBySourceCallReferences(List<String> sources) throws SQLException
    {
        if(sources == null || sources.isEmpty()) return List.of();
        if(sources.size() > 128) throw new IllegalArgumentException("Too many source call references");
        List<String> references = sources.stream().map(io.github.dsheirer.audio.call.SourceCallReference::canonical).distinct().toList();
        if(references.contains(null)) throw new IllegalArgumentException("A source call reference is required");
        try(Connection connection = openRead(); PreparedStatement query = connection.prepareStatement(historySelect() +
            " WHERE m.source_call_uuid IN (" + placeholders(references.size()) + ") AND t.visible=1 ORDER BY m.created_at_ms DESC,m.id LIMIT 100"))
        {
            for(int index = 0; index < references.size(); index++) query.setString(index + 1, references.get(index));
            List<Map<String,Object>> items = new ArrayList<>();
            try(ResultSet rows = query.executeQuery()) { while(rows.next()) items.add(historyItem(rows)); }
            return List.copyOf(items);
        }
    }

    private static String historySelect()
    {
        return "SELECT m.id,m.rule_id,m.topic_id,m.topic_name,m.alert_name,m.title,m.body,m.click_action,m.event_type,m.created_at_ms,m.expires_at_ms,m.action_kind,m.action_entity_ref_json FROM topic_alert_message m JOIN topic_alert_topic t ON t.id=m.topic_id";
    }
    private Map<String,Object> historyItem(ResultSet row) throws SQLException
    {
        Map<String,Object> item = new LinkedHashMap<>();
        String[] keys = {"id","rule_id","topic_id","topic_name","alert_name","title","body","click_action","event_type"};
        for(int i = 0; i < keys.length; i++) item.put(keys[i], row.getString(i + 1));
        item.put("created_at_ms", row.getLong(10)); item.put("expires_at_ms", row.getLong(11));
        AlertAction action = AlertAction.NONE;
        try
        {
            String json = row.getString(13);
            Map<String,Object> reference = json != null ? mMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {}) : null;
            action = new AlertAction(row.getString(12), reference);
        }
        catch(IOException | IllegalArgumentException ignored) { }
        item.put("action", action); return Map.copyOf(item);
    }

    private static int setTopics(PreparedStatement query, List<String> topics) throws SQLException
    {
        int index = 1; if(topics != null) for(String topic: topics) query.setString(index++, topic); return index;
    }
    private static String placeholders(int count) { return String.join(",", java.util.Collections.nCopies(count, "?")); }
    private static String bounded(String value, int length) { return value == null ? "" : value.substring(0, Math.min(length, value.length())); }

    public synchronized void prune(long now) throws SQLException
    {
        try(Connection connection = open()) { prune(connection, now); }
    }
    private static void prune(Connection connection, long now) throws SQLException
    {
        try(PreparedStatement expire = connection.prepareStatement("UPDATE topic_alert_delivery SET state='expired',updated_at_ms=? WHERE state IN ('pending','retry') AND alert_id IN (SELECT id FROM topic_alert_message WHERE expires_at_ms<=?)"))
        {
            expire.setLong(1, now); expire.setLong(2, now); expire.executeUpdate();
        }
        try(Statement prune = connection.createStatement())
        {
            prune.executeUpdate("DELETE FROM topic_alert_message WHERE NOT EXISTS (SELECT 1 FROM topic_alert_delivery retained WHERE retained.alert_id=topic_alert_message.id AND retained.state IN ('pending','retry')) AND id IN (SELECT id FROM topic_alert_message ORDER BY created_at_ms DESC,id LIMIT -1 OFFSET " + MAXIMUM_MESSAGES + ")");
            prune.executeUpdate("DELETE FROM topic_alert_delivery WHERE state NOT IN ('pending','retry') AND NOT EXISTS (SELECT 1 FROM topic_alert_delivery retained WHERE retained.alert_id=topic_alert_delivery.alert_id AND retained.state IN ('pending','retry')) AND id IN (SELECT id FROM topic_alert_delivery ORDER BY id DESC LIMIT -1 OFFSET " + MAXIMUM_DELIVERIES + ")");
            prune.executeUpdate("UPDATE topic_alert_delivery SET state='cancelled' WHERE destination_id IS NULL AND state IN ('pending','retry')");
        }
    }

    private Connection openHistory() throws SQLException
    {
        try { return SdrTrunkDatabase.openHistoryRead(mPath); }
        catch(IOException exception) { throw new SQLException("Receiver observations are unavailable",exception); }
    }

    /** Pure reads use their own snapshot and never wait for the serialized mutation monitor. */
    private Connection openRead() throws SQLException
    {
        Connection connection = open();
        try
        {
            try(Statement statement = connection.createStatement())
            {
                statement.execute("PRAGMA busy_timeout=250");
                statement.execute("PRAGMA query_only=ON");
            }
            connection.setAutoCommit(false);
            return connection;
        }
        catch(SQLException failure)
        {
            try { connection.close(); } catch(SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private Connection open() throws SQLException
    {
        try { return SdrTrunkDatabase.open(mPath); }
        catch(IOException exception) { throw new SQLException("Alert database is unavailable", exception); }
    }
    private record Settings(long revision, boolean enabled,
                            @com.fasterxml.jackson.annotation.JsonProperty("sender_label") String senderLabel,
                            @com.fasterxml.jackson.annotation.JsonProperty("site_url") String siteUrl,
                            @com.fasterxml.jackson.annotation.JsonProperty("builtin_action_button_enabled") boolean builtinActionButtonEnabled) {}
    public static final class RevisionConflictException extends SQLException
    {
        public RevisionConflictException() { super("Alert configuration changed; reload before saving"); }
    }
}
