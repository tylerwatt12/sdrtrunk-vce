/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import io.github.dsheirer.database.SourceCallSchema;
import io.github.dsheirer.stats.activity.ActivityMessageSchemaMigration;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/** Fresh creation and the adjacent Application Migrator are the only callers allowed to create these tables. */
public final class TopicAlertSchema
{
    private TopicAlertSchema() {}

    private static final String ACTION_KIND_DEFINITION = "action_kind TEXT NOT NULL DEFAULT 'none' " +
        "CHECK(action_kind IN ('none','live','channel','radio','talkgroup','patch_group','radio_system'))";
    private static final String ACTION_CONTEXT_DEFINITION = """
        action_entity_ref_json TEXT CHECK(action_entity_ref_json IS NULL OR CASE WHEN json_valid(action_entity_ref_json)
            THEN json_type(action_entity_ref_json)='object' AND length(action_entity_ref_json)<=2048 ELSE 0 END)
        """.strip();

    public static void create(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.execute("""
                CREATE TABLE topic_alert_topic (
                    id TEXT PRIMARY KEY NOT NULL CHECK(length(id) BETWEEN 1 AND 80),
                    name TEXT NOT NULL COLLATE NOCASE UNIQUE CHECK(length(name) BETWEEN 1 AND 80),
                    description TEXT NOT NULL CHECK(length(description)<=240),
                    visible INTEGER NOT NULL CHECK(visible IN (0,1)),
                    enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
                    built_in INTEGER NOT NULL CHECK(built_in IN (0,1)),
                    CHECK(built_in=0 OR (id='administrator-alerts' AND name='Administrator alerts'))
                )
                """);
            statement.execute("""
                CREATE TABLE topic_alert_rule (
                    id TEXT PRIMARY KEY NOT NULL CHECK(length(id) BETWEEN 1 AND 80),
                    topic_id TEXT NOT NULL REFERENCES topic_alert_topic(id) ON DELETE RESTRICT,
                    rule_json TEXT NOT NULL CHECK(json_valid(rule_json) AND length(rule_json)<=65536)
                )
                """);
            statement.execute("CREATE INDEX idx_topic_alert_rule_topic ON topic_alert_rule(topic_id)");
            statement.execute(messageSql(true, true));
            statement.execute("CREATE INDEX idx_topic_alert_message_topic_time ON topic_alert_message(topic_id,created_at_ms DESC,id)");
            statement.execute("CREATE INDEX idx_topic_alert_message_time ON topic_alert_message(created_at_ms DESC,id)");
            createSourceCallIndex(statement);
            createDeliveryTables(connection, "main");
            statement.execute("INSERT INTO topic_alert_topic VALUES('administrator-alerts','Administrator alerts','Tuner, USB, channel, computer, recording, and streaming issues and recovery updates.',0,1,1)");
            statement.execute("""
                INSERT INTO application_settings(key,settings_json,updated_at_ms)
                VALUES('alert.configuration','{"revision":1,"enabled":false,"sender_label":"VCE installation","site_url":"","builtin_action_button_enabled":false}',1)
                """);
        }
    }

    /** Only fresh creation and the adjacent migrator call this shared authoritative delivery DDL. */
    public static void createDeliveryTables(Connection connection, String schema) throws SQLException
    {
        if(!List.of("main", "configuration").contains(schema)) throw new SQLException("Unknown notification schema");
        try(Statement statement = connection.createStatement())
        {
            statement.execute("CREATE TABLE " + schema + ".notification_destination (" +
                "id TEXT PRIMARY KEY NOT NULL CHECK(length(id) BETWEEN 1 AND 80)," +
                "name TEXT NOT NULL CHECK(length(name)<=80),enabled INTEGER NOT NULL CHECK(enabled IN (0,1))," +
                "connector TEXT NOT NULL CHECK(length(connector) BETWEEN 1 AND 40)," +
                "settings_json TEXT NOT NULL CHECK(json_valid(settings_json) AND length(settings_json)<=8192 AND json_type(settings_json)='object' AND json_extract(settings_json,'$.type')=connector))");
            statement.execute("CREATE UNIQUE INDEX " + schema + ".idx_notification_browser_token ON notification_destination(json_extract(settings_json,'$.manage_token_hash')) WHERE connector='direct'");
            statement.execute("CREATE TABLE " + schema + ".notification_membership (" +
                "destination_id TEXT NOT NULL REFERENCES notification_destination(id) ON DELETE CASCADE," +
                "topic_id TEXT NOT NULL REFERENCES topic_alert_topic(id) ON DELETE CASCADE," +
                "PRIMARY KEY(destination_id,topic_id)) WITHOUT ROWID");
            statement.execute("CREATE INDEX " + schema + ".idx_notification_membership_topic ON notification_membership(topic_id,destination_id)");
            statement.execute("CREATE TABLE " + schema + ".topic_alert_delivery (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "alert_id TEXT NOT NULL REFERENCES topic_alert_message(id) ON DELETE CASCADE," +
                "destination_id TEXT REFERENCES notification_destination(id) ON DELETE SET NULL," +
                "connector TEXT NOT NULL CHECK(length(connector) BETWEEN 1 AND 40)," +
                "state TEXT NOT NULL CHECK(state IN ('pending','retry','accepted','failed','expired','cancelled','opened'))," +
                "attempts INTEGER NOT NULL CHECK(attempts BETWEEN 0 AND 100),next_at_ms INTEGER NOT NULL CHECK(next_at_ms>=0)," +
                "remote_id TEXT NOT NULL CHECK(length(remote_id)<=240),error TEXT NOT NULL CHECK(length(error)<=512)," +
                "updated_at_ms INTEGER NOT NULL CHECK(updated_at_ms>0),UNIQUE(alert_id,destination_id))");
            statement.execute("CREATE INDEX " + schema + ".idx_topic_alert_delivery_pending ON topic_alert_delivery(connector,next_at_ms,id) WHERE state IN ('pending','retry')");
            statement.execute("CREATE INDEX " + schema + ".idx_topic_alert_delivery_destination ON topic_alert_delivery(destination_id,id)");
        }
    }

    /** The adjacent migration preserves old messages with no inferred call identity. */
    public static void addSourceCallReference(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "topic_alert_message",
            messageSql(true, false), messageSql(true, true), List.of(SourceCallSchema.COLUMN_DEFINITION),
            List.of("source_call_uuid TEXT"));
        try(Statement statement = connection.createStatement())
        {
            // The new sparse lookup still needs native index construction over retained messages.
            createSourceCallIndex(statement);
        }
    }

    /** The format-48-to-49 additions retain known historical defaults without scanning every message. */
    public static void addActionContext(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "topic_alert_message",
            messageSql(false, false), messageSql(true, false),
            List.of(ACTION_KIND_DEFINITION, ACTION_CONTEXT_DEFINITION),
            List.of("action_kind TEXT NOT NULL DEFAULT 'none'", "action_entity_ref_json TEXT"));
    }

    /** Frozen format-48 base, format-49 action context and format-58 source reference definitions. */
    private static String messageSql(boolean actionContext, boolean sourceCallReference)
    {
        String additions = actionContext ? ",\n    " + ACTION_KIND_DEFINITION + ",\n    " + ACTION_CONTEXT_DEFINITION : "";
        if(sourceCallReference) additions += ",\n    " + SourceCallSchema.COLUMN_DEFINITION;
        return """
            CREATE TABLE topic_alert_message (
                id TEXT PRIMARY KEY NOT NULL CHECK(length(id) BETWEEN 1 AND 80),
                rule_id TEXT NOT NULL CHECK(length(rule_id)<=80),
                topic_id TEXT NOT NULL REFERENCES topic_alert_topic(id) ON DELETE CASCADE,
                topic_name TEXT NOT NULL CHECK(length(topic_name)<=80),
                alert_name TEXT NOT NULL CHECK(length(alert_name) BETWEEN 1 AND 100),
                title TEXT NOT NULL CHECK(length(title) BETWEEN 1 AND 128),
                body TEXT NOT NULL CHECK(length(body) BETWEEN 1 AND 2048),
                click_action TEXT NOT NULL CHECK(click_action IN ('details','listen')),
                event_type TEXT NOT NULL CHECK(length(event_type)<=80),
                created_at_ms INTEGER NOT NULL CHECK(created_at_ms>0),
                expires_at_ms INTEGER NOT NULL CHECK(expires_at_ms>created_at_ms)%s
            )
            """.formatted(additions);
    }

    private static void createSourceCallIndex(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX idx_topic_alert_message_source_call
            ON topic_alert_message(source_call_uuid) WHERE source_call_uuid IS NOT NULL
            """);
    }

    public static void validate(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement(); var rows = statement.executeQuery("SELECT name,built_in FROM topic_alert_topic WHERE id='administrator-alerts'"))
        {
            if(!rows.next() || !"Administrator alerts".equals(rows.getString(1)) || rows.getInt(2) != 1)
                throw new SQLException("Missing or invalid built-in alert topic");
        }
        try(Statement statement = connection.createStatement(); var rows = statement.executeQuery("SELECT json_extract(settings_json,'$.revision'),json_type(settings_json,'$.builtin_action_button_enabled'),json_type(settings_json,'$.enabled') FROM application_settings WHERE key='alert.configuration'"))
        {
            if(!rows.next() || rows.getLong(1) < 1 || !("true".equals(rows.getString(2)) || "false".equals(rows.getString(2))) || !("true".equals(rows.getString(3)) || "false".equals(rows.getString(3))))
                throw new SQLException("Missing or invalid alert configuration action-button setting");
        }
        try(Statement statement = connection.createStatement(); var rows = statement.executeQuery(
            "SELECT 1 FROM topic_alert_rule WHERE json_type(rule_json,'$.action_button_enabled') IS NULL OR json_type(rule_json,'$.action_button_enabled') NOT IN ('true','false') LIMIT 1"))
        {
            if(rows.next()) throw new SQLException("Missing or invalid alert rule action-button setting");
        }

    }
}
