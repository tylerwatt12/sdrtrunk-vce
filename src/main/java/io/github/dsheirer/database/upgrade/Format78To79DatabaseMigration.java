/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.alerts.TopicAlertSchema;
import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.ConfigurationHistorySchema;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

/** Replaces the bounded hosted/browser delivery model without visiting retained receiver Activity. */
final class Format78To79DatabaseMigration implements DatabaseMigrationStep
{
    public String id() { return "notification-connectors-v1"; }
    public String description() { return "Replace hosted push with local notification connectors"; }
    public int sourceVersion() { return 78; }
    public int targetVersion() { return 79; }
    public List<DatabaseMigrationEffect> declaredEffects()
    {
        return List.of(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.PRESERVE,
                "topics, rules, Direct subscriptions, credentials and history", 0,
                "Preserve Direct destination IDs, management tokens, VAPID keys and alert history; receiver Activity and recordings are unchanged"),
            new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.TRANSFORM,
                "notification destinations and delivery", 0,
                "Replace only bounded notification destination and delivery tables; retain pending Direct deliveries"),
            new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.DROP,
                "hosted push registration, subscriptions and pairing", 0,
                "Remove hosted setup and temporary enrollments; cancel unsent hosted work locally without an external request or resending through another connector"));
    }
    public List<DatabaseMigrationEffect> inspectSource(Connection connection) { return declaredEffects(); }

    @Override public List<DatabaseMigrationEffect> migrateSourceAndReport(Connection connection) throws SQLException
    {
        String schema = ConfigurationHistoryDatabase.isPairedConfiguration(connection) ? "main" : "configuration";
        long subscriptions, pairings, unsent;
        // These are the capped configuration/notification tables being retired, never retained Activity.
        try(var query = connection.createStatement(); var rows = query.executeQuery(
            "SELECT (SELECT count(*) FROM " + schema + ".topic_alert_device WHERE method='proxy')," +
            "(SELECT count(*) FROM " + schema + ".topic_alert_enrollment)," +
            "(SELECT count(*) FROM " + schema + ".topic_alert_delivery WHERE method='proxy' AND state IN ('pending','retry','queued'))"))
        {
            rows.next(); subscriptions = rows.getLong(1); pairings = rows.getLong(2); unsent = rows.getLong(3);
        }
        migrateSource(connection);
        var effects = new java.util.ArrayList<>(declaredEffects().subList(0, 2));
        effects.add(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.DROP, "hosted subscriptions", subscriptions,
            "Remove retired hosted destinations without changing Direct browser subscriptions"));
        effects.add(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.DROP, "temporary hosted pairings", pairings,
            "Remove retired enrollment sessions and their topic choices"));
        effects.add(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.TRANSFORM, "unsent hosted notifications", unsent,
            "Cancel local work without sending requests or replaying messages through a new connector"));
        return List.copyOf(effects);
    }

    public void migrateSource(Connection connection) throws SQLException
    {
        ApplicationMigrationTransaction.requireActive(connection);
        boolean configurationOwner = ConfigurationHistoryDatabase.isPairedConfiguration(connection);
        String schema = configurationOwner ? "main" : "configuration";
        String companion = configurationOwner ? "activity" : "configuration";
        if(!configurationOwner && !ConfigurationHistorySchema.HISTORY_ROLE.equals(
            ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.ROLE_KEY)))
            throw new SQLException("Notification migration requires a recognized database role");
        if(!"78".equals(ConfigurationHistorySchema.metadata(connection, companion, DatabaseFormatCatalog.FORMAT_VERSION_KEY)) ||
            !Objects.equals(ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.PAIR_ID_KEY),
                ConfigurationHistorySchema.metadata(connection, companion, ConfigurationHistorySchema.PAIR_ID_KEY)))
            throw new SQLException("Notification migration requires the matching format-78 companion");

        convertNotifications(connection, schema);
        try(var update = connection.prepareStatement("UPDATE " + companion +
            ".database_metadata SET value='79',updated_at_ms=? WHERE key=? AND value='78'"))
        {
            update.setLong(1, System.currentTimeMillis()); update.setString(2, DatabaseFormatCatalog.FORMAT_VERSION_KEY);
            if(update.executeUpdate() != 1) throw new SQLException("The companion format changed during notification migration");
        }
    }

    static void convertNotifications(Connection connection, String schema) throws SQLException
    {
        if(!List.of("main", "configuration").contains(schema)) throw new SQLException("Unknown notification schema");
        Long allocator = null;
        try(var query = connection.createStatement(); var rows = query.executeQuery(
            "SELECT seq FROM " + schema + ".sqlite_sequence WHERE name='topic_alert_delivery'"))
        { if(rows.next()) allocator = rows.getLong(1); }
        try(Statement statement = connection.createStatement())
        {
            statement.execute("ALTER TABLE " + schema + ".topic_alert_delivery RENAME TO previous_notification_delivery");
            statement.execute("DROP INDEX " + schema + ".idx_topic_alert_delivery_pending");
            statement.execute("DROP INDEX " + schema + ".idx_topic_alert_delivery_device");
            statement.execute("DROP INDEX " + schema + ".idx_topic_alert_delivery_remote");
        }
        TopicAlertSchema.createDeliveryTables(connection, schema);
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("INSERT INTO " + schema + ".notification_destination(id,name,enabled,connector,settings_json) " +
                "SELECT id,name,1,'direct',json_object('type','direct','endpoint',endpoint,'p256dh',p256dh,'auth',auth," +
                "'manage_token_hash',manage_token_hash,'subscription_expired',json(CASE WHEN subscription_expired=1 THEN 'true' ELSE 'false' END)) " +
                "FROM " + schema + ".topic_alert_device WHERE method='direct'");
            statement.executeUpdate("INSERT INTO " + schema + ".notification_membership(destination_id,topic_id) " +
                "SELECT membership.device_id,membership.topic_id FROM " + schema + ".topic_alert_membership membership " +
                "JOIN " + schema + ".notification_destination destination ON destination.id=membership.device_id");
            statement.executeUpdate("INSERT INTO " + schema + ".topic_alert_delivery(id,alert_id,destination_id,connector,state,attempts,next_at_ms,remote_id,error,updated_at_ms) " +
                "SELECT id,alert_id,CASE WHEN method='direct' THEN device_id ELSE NULL END," +
                "CASE WHEN method='proxy' THEN 'retired-cloud' ELSE method END," +
                "CASE WHEN method='proxy' AND state IN ('pending','retry','queued') THEN 'cancelled' " +
                "WHEN state='push_accepted' THEN 'accepted' WHEN state='queued' THEN 'pending' ELSE state END," +
                "attempts,next_at_ms,remote_id,CASE WHEN method='proxy' AND state IN ('pending','retry','queued') " +
                "THEN 'Hosted push delivery was retired' ELSE error END,CASE WHEN method='proxy' AND state IN ('pending','retry','queued') THEN " + System.currentTimeMillis() + " ELSE updated_at_ms END FROM " + schema + ".previous_notification_delivery");
            statement.execute("DROP TABLE " + schema + ".previous_notification_delivery");
            statement.execute("DROP TABLE " + schema + ".topic_alert_enrollment_topic");
            statement.execute("DROP TABLE " + schema + ".topic_alert_enrollment");
            statement.execute("DROP TABLE " + schema + ".topic_alert_membership");
            statement.execute("DROP TABLE " + schema + ".topic_alert_device");
            statement.executeUpdate("INSERT INTO " + schema + ".application_settings(key,settings_json,updated_at_ms) " +
                "SELECT 'alerts.notification.connectors',json_object('revision',1," +
                "'browser',json_object('enabled',json(CASE WHEN json_extract(settings_json,'$.push.enabled')=1 " +
                "AND json_extract(settings_json,'$.push.mode')='direct' THEN 'true' ELSE 'false' END)," +
                "'public_key',coalesce((SELECT json_extract(settings_json,'$.directPublicKey') FROM " + schema + ".application_settings WHERE key='alerts.push.credentials'),'')," +
                "'private_key',coalesce((SELECT json_extract(settings_json,'$.directPrivateKey') FROM " + schema + ".application_settings WHERE key='alerts.push.credentials'),''))," +
                "'smtp',json_object('enabled',json('false'),'host','','port',587,'security','starttls','username','','password','','from_address','','from_name','')," +
                "'pushover',json_object('enabled',json('false'),'application_token','')),updated_at_ms " +
                "FROM " + schema + ".application_settings WHERE key='alert.configuration'");
            statement.executeUpdate("UPDATE " + schema + ".application_settings SET settings_json=json_object(" +
                "'revision',json_extract(settings_json,'$.revision'),'enabled',json(CASE WHEN json_extract(settings_json,'$.push.enabled')=1 THEN 'true' ELSE 'false' END)," +
                "'sender_label',json_extract(settings_json,'$.push.sender_label'),'site_url',json_extract(settings_json,'$.push.site_url')," +
                "'builtin_action_button_enabled',json(CASE WHEN json_extract(settings_json,'$.builtin_action_button_enabled')=1 THEN 'true' ELSE 'false' END)) " +
                "WHERE key='alert.configuration'");
            statement.executeUpdate("DELETE FROM " + schema + ".application_settings WHERE key='alerts.push.credentials'");
        }
        if(allocator != null)
        {
            try(var insert = connection.prepareStatement("INSERT INTO " + schema + ".sqlite_sequence(name,seq) SELECT 'topic_alert_delivery',? WHERE NOT EXISTS(SELECT 1 FROM " + schema + ".sqlite_sequence WHERE name='topic_alert_delivery')"))
            { insert.setLong(1, allocator); insert.executeUpdate(); }
            try(var update = connection.prepareStatement("UPDATE " + schema + ".sqlite_sequence SET seq=max(seq,?) WHERE name='topic_alert_delivery'"))
            { update.setLong(1, allocator); update.executeUpdate(); }
        }
        else
            try(Statement statement = connection.createStatement())
            { statement.executeUpdate("DELETE FROM " + schema + ".sqlite_sequence WHERE name='topic_alert_delivery' AND seq=0"); }
    }
}
