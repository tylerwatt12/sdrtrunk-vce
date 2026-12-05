/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * ****************************************************************************
 */

package io.github.dsheirer.stats.activity;

import io.github.dsheirer.channel.metadata.activity.ChannelTag;
import io.github.dsheirer.database.SdrTrunkDatabaseSchema;
import io.github.dsheirer.database.SdrTrunkDatabaseStartup;
import io.github.dsheirer.database.SqliteSchemaValidator;
import io.github.dsheirer.database.SourceCallSchema;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.metadata.site.SiteMetadataEvent;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.p25.P25SiteIdentity;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationSnapshot;
import io.github.dsheirer.module.decode.traffic.RadioSystemKey;
import io.github.dsheirer.module.decode.traffic.TrunkedIdentityDomain;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.stats.site.TrunkedSiteSchema;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * SQLite schema and writes for SDRTrunk receiver activity history.
 *
 * Canonical saved-channel identities own receiver observations. Trunked P25, DMR and NXDN share one
 * protocol-neutral radio-system projection. Detailed event rows are optional, while compact identity and hourly
 * summaries are always updated when statistics logging is enabled.
 */
public class ReceiverActivitySchema
{
    public static final String CONVENTIONAL_CALL_OUTPUT_METRICS_STARTED_AT_KEY =
        "conventional_call_output_metrics_started_at_ms";
    public static final String RADIO_SYSTEM_METRICS_STARTED_AT_KEY =
        "radio_system_metrics_started_at_ms";
    public static final String TRUNKED_LOGICAL_CALL_METRICS_STARTED_AT_KEY =
        "trunked_logical_call_metrics_started_at_ms";
    public static final int IDENTITY_ROLE_DESTINATION = 1;
    public static final int IDENTITY_ROLE_SOURCE = 2;
    public static final int IDENTITY_KIND_CHANNEL_OR_UNKNOWN = 0;
    public static final int IDENTITY_KIND_TALKGROUP = 1;
    public static final int IDENTITY_KIND_RADIO = 2;
    public static final int IDENTITY_KIND_PATCH_GROUP = 3;

    /** Migration-only repair; all ownership changes commit or roll back with the caller's migration transaction. */
    public static HomeRadioConsolidation consolidateP25HomeRadioIdentities(Connection connection) throws SQLException
    {
        return P25HomeRadioIdentityConsolidation.consolidate(connection);
    }

    public record HomeRadioConsolidation(long promotedIdentities, long mergedIdentities,
                                         long skippedAmbiguousIdentities)
    {
    }

    private static final long HOUR_MILLISECONDS = 3_600_000L;
    private static final long QUALITY_BUCKET_MILLISECONDS = 10_000L;
    private static final int NULL_TIMESLOT = -1;
    private static final int MAXIMUM_OBSERVED_SITE = 4095;
    private static final int FORMAT_17_MAXIMUM_OBSERVED_SITE = 255;

    private static final int RECEIVER_TRUNKED_SITE = 1;
    private static final int RECEIVER_CONVENTIONAL_P25 = 2;
    private static final int RECEIVER_CONVENTIONAL_DMR = 3;
    private static final int RECEIVER_CONVENTIONAL_NXDN = 4;
    private static final int RECEIVER_CONVENTIONAL_ANALOG = 10;

    private static final int PROTOCOL_UNKNOWN = 0;
    private static final int PROTOCOL_APCO25 = 1;
    private static final int PROTOCOL_APCO25_PHASE2 = 2;
    private static final int PROTOCOL_DMR = 3;
    private static final int PROTOCOL_NXDN = 4;
    private static final int PROTOCOL_NBFM = 10;
    private static final int PROTOCOL_AM = 11;

    private static final int TARGET_TALKGROUP = 1;
    private static final int TARGET_RADIO = 2;
    private static final int TARGET_PATCH_GROUP = 3;
    private static final int P25_EVERYONE_TALKGROUP = 0xFFFF;

    private static final int FORMAT_25_MAXIMUM_EVENT_TYPE_CODE = 57;
    //Frozen through format 49: adding a current category must not rewrite an
    //older supported creator, summary columns or resolved-view signature.
    private static final List<ReceiverActivityRecords.Action> ACTIONS = ReceiverActivityCodes.actionCodes().stream()
        .filter(action -> action.code() <= 23).toList();
    private static final List<ReceiverActivityCodes.EventTypeCode> EVENT_TYPES = ReceiverActivityCodes.eventTypeCodes().stream()
        .filter(type -> type.code() <= 61).toList();
    private static final List<ReceiverActivityCodes.EventTypeCode> PRE_FORMAT_26_EVENT_TYPES = EVENT_TYPES.stream()
        .filter(eventType -> eventType.code() <= FORMAT_25_MAXIMUM_EVENT_TYPE_CODE)
        .toList();
    /** Frozen format-45 code/name mapping; future catalog additions or enum renames cannot change its signature. */
    private static final String FORMAT_45_DECODE_EVENT_TYPE_CASE = """
        CASE a.event_type_code
        WHEN 1 THEN 'AFFILIATE'
        WHEN 2 THEN 'ANNOUNCEMENT'
        WHEN 3 THEN 'ACKNOWLEDGE'
        WHEN 4 THEN 'AUTOMATIC_REGISTRATION_SERVICE'
        WHEN 5 THEN 'CALL'
        WHEN 6 THEN 'CALL_ENCRYPTED'
        WHEN 7 THEN 'CALL_GROUP'
        WHEN 8 THEN 'CALL_GROUP_ENCRYPTED'
        WHEN 9 THEN 'CALL_PATCH_GROUP'
        WHEN 10 THEN 'CALL_PATCH_GROUP_ENCRYPTED'
        WHEN 11 THEN 'CALL_ALERT'
        WHEN 12 THEN 'CALL_DETECT'
        WHEN 13 THEN 'CALL_IN_PROGRESS'
        WHEN 14 THEN 'CALL_DO_NOT_MONITOR'
        WHEN 15 THEN 'CALL_END'
        WHEN 16 THEN 'CALL_INTERCONNECT'
        WHEN 17 THEN 'CALL_INTERCONNECT_ENCRYPTED'
        WHEN 18 THEN 'CALL_UNIQUE_ID'
        WHEN 19 THEN 'CALL_UNIT_TO_UNIT'
        WHEN 20 THEN 'CALL_UNIT_TO_UNIT_ENCRYPTED'
        WHEN 21 THEN 'CALL_NO_TUNER'
        WHEN 22 THEN 'CALL_TIMEOUT'
        WHEN 23 THEN 'CELLOCATOR'
        WHEN 24 THEN 'COMMAND'
        WHEN 25 THEN 'DATA_CALL'
        WHEN 26 THEN 'DATA_CALL_ENCRYPTED'
        WHEN 27 THEN 'DATA_PACKET'
        WHEN 28 THEN 'DEREGISTER'
        WHEN 29 THEN 'DYNAMIC_REGROUP'
        WHEN 30 THEN 'EMERGENCY'
        WHEN 31 THEN 'FUNCTION'
        WHEN 32 THEN 'GPS'
        WHEN 33 THEN 'ICMP_PACKET'
        WHEN 34 THEN 'ID_ANI'
        WHEN 35 THEN 'ID_UNIQUE'
        WHEN 36 THEN 'IP_PACKET'
        WHEN 37 THEN 'LRRP'
        WHEN 38 THEN 'NOTIFICATION'
        WHEN 39 THEN 'PAGE'
        WHEN 40 THEN 'QUERY'
        WHEN 41 THEN 'RADIO_CHECK'
        WHEN 42 THEN 'RADIO_REGISTRATION_SERVICE'
        WHEN 43 THEN 'REGISTER'
        WHEN 44 THEN 'REGISTER_ESN'
        WHEN 45 THEN 'REQUEST'
        WHEN 46 THEN 'RESPONSE'
        WHEN 47 THEN 'RESPONSE_PACKET'
        WHEN 48 THEN 'SDM'
        WHEN 49 THEN 'SMS'
        WHEN 50 THEN 'STATION_ID'
        WHEN 51 THEN 'STATUS'
        WHEN 52 THEN 'TEXT_MESSAGE'
        WHEN 53 THEN 'UDP_PACKET'
        WHEN 54 THEN 'UNKNOWN_PACKET'
        WHEN 55 THEN 'XCMP'
        WHEN 56 THEN 'UNKNOWN'
        WHEN 57 THEN 'DENIAL'
        WHEN 58 THEN 'RADIO_UNINHIBIT'
        WHEN 59 THEN 'RADIO_INHIBIT'
        WHEN 60 THEN 'RADIO_UNINHIBIT_ACK'
        WHEN 61 THEN 'RADIO_INHIBIT_ACK'
        ELSE NULL END
        """.strip().replace('\n', ' ');
    private static final String ACTION_CODES = ACTIONS.stream()
        .map(action -> Integer.toString(action.code()))
        .collect(Collectors.joining(", "));
    private static final List<ReceiverActivityRecords.Action> TRUNKED_SIGNALING_ACTIONS = ACTIONS.stream()
        .filter(action -> action != ReceiverActivityRecords.Action.CALL).toList();
    private static final List<String> ACTION_COUNT_COLUMNS = ACTIONS.stream()
        .map(action -> action.name().toLowerCase(Locale.ROOT) + "_count")
        .toList();
    private static final String ACTION_COUNT_DEFINITIONS = ACTION_COUNT_COLUMNS.stream()
        .map(column -> column + " INTEGER NOT NULL DEFAULT 0 CHECK(typeof(" + column +
            ") = 'integer' AND " + column + " >= 0)")
        .collect(Collectors.joining(",\n                    "));
    private static final List<String> TRUNKED_SIGNALING_ACTION_COUNT_COLUMNS = TRUNKED_SIGNALING_ACTIONS.stream()
        .map(action -> action.name().toLowerCase(Locale.ROOT) + "_count")
        .toList();
    private static final String TRUNKED_SIGNALING_ACTION_COUNT_DEFINITIONS =
        TRUNKED_SIGNALING_ACTION_COUNT_COLUMNS.stream()
            .map(column -> column + " INTEGER NOT NULL DEFAULT 0 CHECK(typeof(" + column +
                ") = 'integer' AND " + column + " >= 0)")
            .collect(Collectors.joining(",\n                    "));
    private static final List<ReceiverActivityRecords.Action> CURRENT_ACTIONS = ReceiverActivityCodes.actionCodes().stream()
        .filter(action -> action != ReceiverActivityRecords.Action.TONE).toList();
    private static final List<ReceiverActivityRecords.Action> NEW_ACTIONS = CURRENT_ACTIONS.stream()
        .filter(action -> action.code() > 24).toList();
    private static final List<String> NEW_ACTION_COUNT_COLUMNS = NEW_ACTIONS.stream()
        .map(action -> action.name().toLowerCase(Locale.ROOT) + "_count").toList();
    private static final List<String> CURRENT_ACTION_COUNT_COLUMNS = CURRENT_ACTIONS.stream()
        .map(action -> action.name().toLowerCase(Locale.ROOT) + "_count").toList();
    private static final List<ReceiverActivityRecords.Action> CURRENT_SIGNALING_ACTIONS = CURRENT_ACTIONS.stream()
        .filter(action -> action != ReceiverActivityRecords.Action.CALL).toList();
    private static final List<String> CURRENT_SIGNALING_COLUMNS = CURRENT_SIGNALING_ACTIONS.stream()
        .map(action -> action.name().toLowerCase(Locale.ROOT) + "_count").toList();
    private static final String CURRENT_ACTION_INSERT_COLUMNS = String.join(", ", CURRENT_ACTION_COUNT_COLUMNS);
    private static final String CURRENT_ACTION_INSERT_PLACEHOLDERS = CURRENT_ACTIONS.stream()
        .map(action -> "?").collect(Collectors.joining(", "));

    private ReceiverActivitySchema()
    {
    }

    public static void create(Connection connection) throws SQLException
    {
        createFormat48(connection);
        ToneActivitySchema.createCurrent(connection);
        addSourceCallReference(connection);
        addCallDuration(connection);
        upgradeFrom59(connection);
        ActivityMessageCatalog.addEmergencyAcknowledgment(connection, "main");
        ActivityMessageSchemaMigration.rebuild(connection, "conventional_activity_summary", emergencySummarySql(true));
        createFreshEncryptionState(connection);
        createBsiTable(connection, "main");
        addPatchRegroupType(connection, "main");
        try(var statement = connection.createStatement())
        {
            statement.executeUpdate("ALTER TABLE p25_site_channel DROP COLUMN callsign");
            statement.executeUpdate("ALTER TABLE p25_site_channel_summary DROP COLUMN callsign");
        }
    }

    private static final String PATCH_GROUP_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS p25_site_patch_group (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                version INTEGER CHECK(version IS NULL OR
                    (typeof(version) = 'integer' AND version BETWEEN 0 AND 31)),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, local_patch_group_id),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """;

    private static final String PATCH_GROUP_SUMMARY_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS p25_site_patch_group_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                version INTEGER CHECK(version IS NULL OR
                    (typeof(version) = 'integer' AND version BETWEEN 0 AND 31)),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, local_patch_group_id),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """;

    /** Authoritative regroup field definition for fresh creation and the adjacent Application Migrator. */
    public static void addPatchRegroupType(Connection connection, String schema) throws SQLException
    {
        if(!Set.of("main", "activity").contains(schema)) throw new SQLException("Invalid patch Activity store");
        String plainColumn = "regroup_type INTEGER NOT NULL DEFAULT 0";
        String checkedColumn = plainColumn + " CHECK(typeof(regroup_type) = 'integer' AND regroup_type IN (0, 1, 2))";
        try(var statement = connection.createStatement())
        {
            for(String table: List.of("p25_site_patch_group", "p25_site_patch_group_summary"))
            {
                if(!ActivityMessageSchemaMigration.requirePopulatedBoundary(connection, schema + "." + table))
                {
                    statement.executeUpdate("ALTER TABLE " + schema + "." + table + " ADD COLUMN " + checkedColumn);
                    continue;
                }
                String previous = (table.equals("p25_site_patch_group") ? PATCH_GROUP_TABLE_SQL :
                    PATCH_GROUP_SUMMARY_TABLE_SQL).replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE");
                // Normalize the stored CREATE header before SQLite calculates its native ADD COLUMN offset.
                ActivityMessageSchemaMigration.replaceTableDefinition(connection, schema, table, previous, previous);
                // Every old record reads the valid Unknown default. Native CHECK addition would still run a
                // whole-table quick_check; append the same physical field, then install its exact constraint.
                statement.executeUpdate("ALTER TABLE " + schema + "." + table + " ADD COLUMN " + plainColumn);
                String current = previous.replace("    PRIMARY KEY(channel_id, local_patch_group_id),",
                    "    " + checkedColumn + ",\n    PRIMARY KEY(channel_id, local_patch_group_id),");
                ActivityMessageSchemaMigration.replaceTableDefinition(connection, schema, table,
                    current.replace(checkedColumn, plainColumn), current);
            }
        }
    }

    /** Authoritative BSI definition, shared by fresh creation and the adjacent Application Migrator. */
    public static void createBsiTable(Connection connection, String schema) throws SQLException
    {
        if(!Set.of("main", "activity").contains(schema)) throw new SQLException("Invalid BSI store");
        try(var statement = connection.createStatement())
        {
            statement.executeUpdate("CREATE TABLE " + schema + """
                .p25_site_bsi (
                    channel_id INTEGER NOT NULL CHECK(typeof(channel_id)='integer' AND channel_id>0) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE,
                    frequency_hz INTEGER NOT NULL CHECK(typeof(frequency_hz)='integer' AND frequency_hz > 0),
                    source INTEGER NOT NULL CHECK(typeof(source)='integer' AND source IN (0,1)),
                    callsign TEXT NOT NULL CHECK(typeof(callsign)='text' AND length(callsign) BETWEEN 1 AND 8 AND length(trim(callsign))>0),
                    last_heard_ms INTEGER CHECK(last_heard_ms IS NULL OR (typeof(last_heard_ms)='integer' AND last_heard_ms > 0)),
                    PRIMARY KEY(channel_id, frequency_hz, source)
                ) WITHOUT ROWID
                """);
        }
    }

    private static void upsertBsi(Connection connection, long channelId,
                                  ReceiverActivityRecords.SiteSnapshot snapshot) throws SQLException
    {
        try(var statement = connection.prepareStatement("""
            INSERT INTO p25_site_bsi(channel_id,frequency_hz,source,callsign,last_heard_ms) VALUES(?,?,?,?,?)
            ON CONFLICT(channel_id,frequency_hz,source) DO UPDATE SET
                callsign=excluded.callsign,last_heard_ms=excluded.last_heard_ms
            WHERE p25_site_bsi.last_heard_ms IS NULL OR excluded.last_heard_ms > p25_site_bsi.last_heard_ms
            """))
        {
            for(var channel: list(snapshot.channels()))
            {
                if(channel == null || channel.downlink() == null || channel.callsign() == null ||
                    channel.callsign().isBlank() || channel.observedAtMs() == null ||
                    !("base_station".equals(channel.role()) || "base_station_voice".equals(channel.role()))) continue;
                statement.setLong(1, channelId);
                statement.setLong(2, channel.downlink());
                statement.setInt(3, "base_station_voice".equals(channel.role()) ? 1 : 0);
                statement.setString(4, channel.callsign());
                statement.setLong(5, channel.observedAtMs());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    /** Adds shared message definitions and prospective command counters without reclassifying retained history. */
    public static void upgradeFrom59(Connection connection) throws SQLException
    {
        for(String table: List.of("receiver_activity_event", "radio_system_identity_summary",
            "trunked_radio_group_summary", "conventional_activity_summary", "trunked_signaling_activity_bucket",
            "conventional_activity_bucket"))
            ActivityMessageSchemaMigration.requirePopulatedBoundary(connection, table);
        ActivityMessageCatalog.create(connection);
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
        }
        for(var definition: RadioSystemSchema.definitions())
        {
            if(definition.name().equals("radio_system_identity_summary") ||
                definition.name().equals("trunked_radio_group_summary"))
                // Frozen format 60 inserts counters before old tail fields in these two layouts.
                // They require a physical rewrite; the other three tables have append-only targets below.
                ActivityMessageSchemaMigration.rebuild(connection, definition.name(), definition.sql());
        }
        ActivityMessageSchemaMigration.relaxEventConstraints(connection, format59ReceiverActivityEventSql(),
            format60ReceiverActivityEventSql());
        List<String> appendedCounters = NEW_ACTION_COUNT_COLUMNS.stream().map(column -> column +
            " INTEGER NOT NULL DEFAULT 0 CHECK(typeof(" + column + ") = 'integer' AND " + column + " >= 0)").toList();
        appendFormat60ActionCounters(connection, "conventional_activity_summary",
            createConventionalActivitySummarySql(EVENT_TYPES),
            createConventionalActivitySummarySql(ReceiverActivityCodes.eventTypeCodes().stream().filter(t -> t.code() <= 78).toList()), appendedCounters);
        appendFormat60ActionCounters(connection, "trunked_signaling_activity_bucket",
            createTrunkedSignalingActivityBucketSql(), createTrunkedSignalingActivityBucketSql(), appendedCounters);
        appendFormat60ActionCounters(connection, "conventional_activity_bucket",
            createConventionalActivityBucketSql(), createConventionalActivityBucketSql(), appendedCounters);
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate(createFormat60ResolvedViewSql());
        }
    }

    /** Frozen format-60 counters follow every old physical field and read the valid literal zero default. */
    private static void appendFormat60ActionCounters(Connection connection, String table, String previous,
                                                    String base, List<String> checkedColumns) throws SQLException
    {
        if(!previous.equals(base))
        {
            if(!ActivityMessageSchemaMigration.requirePopulatedBoundary(connection, table))
            {
                // Fresh empty creation keeps its existing native target construction without a migrator lock.
                ActivityMessageSchemaMigration.rebuild(connection, table, base, checkedColumns);
                return;
            }
            // Only conventional summary's last-event domain widens; its old physical fields stay identical.
            ActivityMessageSchemaMigration.replaceTableDefinition(connection, "main", table, previous, base);
        }
        String current = base.replace("    PRIMARY KEY(", "    " + String.join(",\n    ", checkedColumns) +
            ",\n    PRIMARY KEY(");
        List<String> plainColumns = NEW_ACTION_COUNT_COLUMNS.stream()
            .map(column -> column + " INTEGER NOT NULL DEFAULT 0").toList();
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, table, base, current,
            checkedColumns, plainColumns);
    }

    /** Fresh creation replaces only the still-empty historical event definition with its clean current contract. */
    private static void createFreshEncryptionState(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT 1 FROM receiver_activity_event LIMIT 1"))
        {
            if(rows.next()) throw new SQLException("Fresh Activity schema requires an empty event table");
        }
        List<String> indexes = eventIndexSql(connection, "main");
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
            statement.executeUpdate("DROP TABLE receiver_activity_event");
            statement.executeUpdate(currentReceiverActivityEventSql());
            for(String index: indexes) statement.executeUpdate(encryptionStateSql(index));
            statement.executeUpdate(createCurrentResolvedViewSql());
        }
    }

    /** Application Migrator only: preserve event and unaffected index b-trees while converting the binary flag. */
    public static long migrateFormat68EncryptionState(Connection connection, String schema) throws SQLException
    {
        if(!List.of("main", "activity").contains(schema)) throw new SQLException("Unknown Activity migration schema");
        io.github.dsheirer.database.upgrade.ApplicationMigrationTransaction.requireActive(connection);
        io.github.dsheirer.database.SqliteSchemaValidator.validateDefinitions(connection, List.of(
            new io.github.dsheirer.database.SqliteSchemaValidator.Definition("table", "receiver_activity_event",
                format60ReceiverActivityEventSql())), schema);
        List<String> encryptedIndexes = List.of("idx_receiver_activity_event_encryption",
            "idx_receiver_activity_event_system_encrypted_time", "idx_receiver_activity_event_channel_encrypted_time");
        Map<String,String> indexes = new LinkedHashMap<>();
        String view;
        long converted;
        try(Statement statement = connection.createStatement())
        {
            try(ResultSet row = statement.executeQuery("PRAGMA foreign_keys"))
            {
                if(!row.next() || row.getInt(1) != 0)
                    throw new SQLException("Activity encryption migration requires disabled foreign-key enforcement");
            }
            try(ResultSet rows = statement.executeQuery("SELECT name,sql FROM " + schema +
                ".sqlite_schema WHERE type='index' AND tbl_name='receiver_activity_event' AND sql IS NOT NULL"))
            {
                while(rows.next()) if(encryptedIndexes.contains(rows.getString("name")))
                    indexes.put(rows.getString("name"), rows.getString("sql"));
            }
            if(indexes.size() != encryptedIndexes.size())
                throw new SQLException("Activity encryption migration requires its three existing encrypted indexes");
            try(ResultSet row = statement.executeQuery("SELECT sql FROM " + schema +
                ".sqlite_schema WHERE type='view' AND name='receiver_activity_event_resolved'"))
            {
                if(!row.next()) throw new SQLException("Activity event projection is missing");
                view = row.getString(1);
            }
            String table = schema + ".receiver_activity_event";
            statement.executeUpdate("ALTER TABLE " + table + " RENAME COLUMN encrypted TO encryption_state");
            ActivityMessageSchemaMigration.replaceEventDefinition(connection, schema,
                format60ReceiverActivityEventSql().replaceAll("\\bencrypted\\b", "encryption_state"),
                format69ReceiverActivityEventSql());
            for(String index: encryptedIndexes) statement.executeUpdate("DROP INDEX " + schema + "." + index);
            // These fixed subtype codes are the explicit encrypted signaling retained by format 68. Other zero
            // flags cannot distinguish clear reception from missing or conflicting evidence and remain unknown.
            String value = "CASE WHEN encryption_state=1 OR event_type_code IN (6,8,10,17,20,26) THEN 2 ELSE 0 END";
            statement.executeUpdate("UPDATE " + table + " SET encryption_state=" + value +
                " WHERE encryption_state IS NOT (" + value + ") OR typeof(encryption_state)<>'integer'");
            try(ResultSet row = statement.executeQuery("SELECT changes()")) { row.next(); converted = row.getLong(1); }
            statement.executeUpdate("DROP VIEW " + schema + ".receiver_activity_event_resolved");
            for(String index: indexes.values())
                statement.executeUpdate(qualifySchemaObject(encryptionStateSql(index), schema, "INDEX"));
            statement.executeUpdate(qualifySchemaObject(encryptionStateSql(view), schema, "VIEW"));
            long analysisLimit;
            try(ResultSet row = statement.executeQuery("PRAGMA analysis_limit"))
            { row.next(); analysisLimit = row.getLong(1); }
            try
            {
                statement.execute("PRAGMA analysis_limit=" +
                    (analysisLimit > 0 ? Math.min(analysisLimit, 1000) : 1000));
                for(String index: encryptedIndexes) statement.execute("ANALYZE " + schema + "." + index);
            }
            finally { statement.execute("PRAGMA analysis_limit=" + analysisLimit); }
        }
        return converted;
    }

    private static List<String> eventIndexSql(Connection connection, String schema) throws SQLException
    {
        List<String> indexes = new ArrayList<>();
        try(Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
            "SELECT sql FROM " + schema + ".sqlite_schema WHERE type='index' AND tbl_name='receiver_activity_event' " +
                "AND sql IS NOT NULL ORDER BY name"))
        { while(rows.next()) indexes.add(rows.getString(1)); }
        return indexes;
    }

    private static String encryptionStateSql(String sql)
    {
        return sql.replaceAll("\\bencrypted\\b", "encryption_state")
            .replace("encryption_state = 1", "encryption_state = 2");
    }

    private static String qualifySchemaObject(String sql, String schema, String type)
    {
        return sql.replaceFirst("(?i)(CREATE(?: UNIQUE)? " + type + "(?: IF NOT EXISTS)? )", "$1" + schema + ".");
    }

    private static final String CALL_DURATION_DEFINITION = "duration_ms INTEGER CHECK(duration_ms IS NULL OR " +
        "(typeof(duration_ms) = 'integer' AND duration_ms >= 0 AND action_code = 4))";

    /** Fresh creation and the adjacent format-58-to-59 migration retain no guessed historical timing. */
    public static void addCallDuration(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "receiver_activity_event",
            format58ReceiverActivityEventSql(), format59ReceiverActivityEventSql(),
            List.of(CALL_DURATION_DEFINITION), List.of("duration_ms INTEGER"));
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
            statement.executeUpdate(createFormat59ResolvedViewSql());
        }
    }

    private static String createFormat59ResolvedViewSql()
    {
        return createFormat50ResolvedViewSql().replace("a.observed_at_ms,", "a.observed_at_ms, a.duration_ms,");
    }

    private static String createCurrentResolvedViewSql()
    {
        return encryptionStateSql(createFormat60ResolvedViewSql()).replace("a.duration_ms,",
            "a.duration_ms, a.denial_reason_code, a.denial_reason_vendor_specific,");
    }

    /** Frozen format-60 through format-68 resolved event projection. */
    private static String createFormat60ResolvedViewSql()
    {
        return createResolvedViewSql(true, true, "message_event.name")
            .replace(actionCase("a.action_code") + " AS action", "message_action.name AS action")
            .replace("a.observed_at_ms,", "a.observed_at_ms, a.duration_ms,")
            .replace("FROM receiver_activity_event a", "FROM receiver_activity_event a\n" +
                "LEFT JOIN activity_message_type message_action ON message_action.definition_kind='ACTION' AND message_action.code=a.action_code\n" +
                "LEFT JOIN activity_message_type message_event ON message_event.definition_kind='EVENT' AND message_event.code=a.event_type_code");
    }

    /**
     * A connection-local read view can combine current configuration names with retained owner context across
     * databases. The persistent view remains independently readable without configuration attached.
     */
    public static void installConfigurationReadView(Connection connection) throws SQLException
    {
        try(Statement statement=connection.createStatement())
        {
            statement.execute(createCurrentResolvedViewSql()
                .replace("CREATE VIEW IF NOT EXISTS receiver_activity_event_resolved",
                    "CREATE TEMP VIEW IF NOT EXISTS receiver_activity_event_resolved")
                .replace("configured_alias.name AS resolved_alias_list_name",
                    "coalesce(configured_alias.name,rc.alias_list_name) AS resolved_alias_list_name"));
        }
    }

    /** Fresh creation and the format-57-to-58 migrator add only an optional exact source reference. */
    public static void addSourceCallReference(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "receiver_activity_event",
            receiverActivityEventSql(), format58ReceiverActivityEventSql(),
            List.of(SourceCallSchema.COLUMN_DEFINITION), List.of("source_call_uuid TEXT"));
        try(Statement statement = connection.createStatement())
        {
            // Unlike the nullable CHECK installation, building this new lookup still visits retained events.
            statement.executeUpdate("""
                CREATE INDEX idx_receiver_activity_event_source_call
                ON receiver_activity_event(source_call_uuid) WHERE source_call_uuid IS NOT NULL
                """);
        }
    }

    /** Exact historical current creator retained for the adjacent migration. */
    public static void createFormat48(Connection connection) throws SQLException
    {
        createFormat42(connection);
        rebuildP25HomeIdentityKeyView(connection);
    }

    /** Admit prospective tone categories without rewriting retained format-49 events or indexes. */
    public static void upgradeToneEventConstraints(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.relaxEventConstraints(connection,
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, EVENT_TYPES, true),
            receiverActivityEventSql().replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"));
    }

    public static void createFormat50ResolvedView(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement()) { statement.executeUpdate(createFormat50ResolvedViewSql()); }
    }

    private static String createFormat50ResolvedViewSql()
    {
        return createFormat45ResolvedViewSql().replace("CASE a.action_code", "CASE a.action_code WHEN 24 THEN 'TONE'")
            .replace("CASE a.event_type_code", "CASE a.event_type_code WHEN 62 THEN 'TONE'");
    }

    /** Creates the frozen format-42 activity schema before receiving-home radio keys in format 45. */
    public static void createFormat42(Connection connection) throws SQLException
    {
        createFormat41(connection);
        rebuildTargetIdentityForeignKeyIndex(connection);
    }

    /** Uses stored home keys for new native owners while retaining exact x/x keys for uncertain old local history. */
    public static void rebuildP25HomeIdentityKeyView(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
            statement.executeUpdate(createFormat45ResolvedViewSql());
        }
    }

    /** Creates the exact format-41 activity schema before the target foreign-key covering replacement. */
    public static void createFormat41(Connection connection) throws SQLException
    {
        createFormat40(connection);
        createRemainingQueryLookupIndexes(connection);
    }

    /** Covers the complete target identity foreign key without changing the existing time/ID ordering. */
    public static void rebuildTargetIdentityForeignKeyIndex(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP INDEX idx_receiver_activity_event_target_time");
            statement.executeUpdate("""
                CREATE INDEX idx_receiver_activity_event_target_time
                ON receiver_activity_event(target_identity_summary_id, observed_at_ms, id, channel_id,
                    target_observed_local_id, target_observed_working_id, target_kind_code, radio_system_id)
                WHERE target_identity_summary_id IS NOT NULL
                """);
        }
    }

    /** Creates the exact main format-37 activity schema before later performance changes. */
    public static void createFormat37(Connection connection) throws SQLException
    {
        create(connection, MAXIMUM_OBSERVED_SITE, true, true, EVENT_TYPES, true, false);
        createEncryptedActivityFilterIndexes(connection);
        createSourceWorkingEvidenceIndex(connection);
        createIdentityRetentionIndexes(connection);
    }

    /** Creates the exact format-38 covering-index schema without later stored-channel evidence. */
    public static void createFormat38(Connection connection) throws SQLException
    {
        createFormat37(connection);
        rebuildCoveringActivityIndexes(connection);
        rebuildHistoricalMemberEvidenceIndexes(connection);
    }

    /** Creates the exact format-40 activity schema without the later event-type and frequency covers. */
    public static void createFormat40(Connection connection) throws SQLException
    {
        create(connection, MAXIMUM_OBSERVED_SITE, true, true, EVENT_TYPES, true, true);
        createEncryptedActivityFilterIndexes(connection);
        createSourceWorkingEvidenceIndex(connection);
        createIdentityRetentionIndexes(connection);
        createIdentityLocalAddressEvidenceIndexes(connection);
    }

    /** Adds bounded lookup covers only for fresh current creation and the format-40-to-41 migration. */
    public static void createRemainingQueryLookupIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_target_event_type_time
                ON receiver_activity_event(target_identity_summary_id, event_type_code,
                    observed_at_ms DESC, id DESC, radio_system_id, action_code)
                WHERE target_identity_summary_id IS NOT NULL
                """);
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_frequency_time
                ON receiver_activity_event(channel_id, frequency_hz, observed_at_ms DESC, id DESC,
                    lcn_band, lcn_number, timeslot, radio_system_id, action_code)
                WHERE frequency_hz IS NOT NULL
                """);
        }
    }

    /** Adds positive local-address covers only to fresh current databases and the adjacent format-39-to-40 step. */
    public static void createIdentityLocalAddressEvidenceIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_source_identity_address
                ON receiver_activity_event(source_identity_summary_id, source_observed_local_id, channel_id)
                WHERE source_identity_summary_id IS NOT NULL AND source_observed_local_id > 0
                """);
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_target_identity_address
                ON receiver_activity_event(target_identity_summary_id, target_observed_local_id, channel_id)
                WHERE target_identity_summary_id IS NOT NULL AND target_observed_local_id > 0
                """);
        }
    }

    /** Supports identity retention and foreign-key checks without scanning a system's logical-call history. */
    public static void createIdentityRetentionIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_trunked_logical_identity_identity
                ON trunked_logical_call_identity_bucket(identity_summary_id, radio_system_id, identity_kind_code)
                """);
            //Implicit foreign-key checks cannot force an index. Compare the new lookup with the existing table
            //indexes using their actual populated selectivity, rather than stale or default estimates.
            statement.execute("ANALYZE trunked_logical_call_identity_bucket");
        }
    }

    /** Indexes only qualified source Working-ID evidence without expanding the general event indexes. */
    public static void createSourceWorkingEvidenceIndex(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_source_working_evidence
                ON receiver_activity_event(source_identity_summary_id, channel_id, source_observed_working_id)
                WHERE source_identity_summary_id IS NOT NULL AND source_observed_working_id > 0
                """);
        }
    }

    /** Creates the frozen format-17 activity schema for the historical format-14-to-15 migration. */
    public static void createFormat17(Connection connection) throws SQLException
    {
        create(connection, FORMAT_17_MAXIMUM_OBSERVED_SITE, false, false, PRE_FORMAT_26_EVENT_TYPES, false, false);
    }

    /** Creates canonical P25 subscribers and best-effort WUID observations for the format-31-to-32 migration. */
    public static void createFormat32P25SubscriberIdentityTables(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            RadioSystemSchema.createP25SubscriberIdentityTables(statement);
        }
    }

    /** Adds the nullable canonical-subscriber reference without disturbing retained identity descendants. */
    public static void addFormat32P25SubscriberIdentityReference(Connection connection) throws SQLException
    {
        RadioSystemSchema.addFormat32P25SubscriberIdentityReference(connection);
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
            statement.executeUpdate(createResolvedViewSql(true));
        }
    }

    /** Adds nullable protocol provenance columns. Existing local-ID observations are deliberately not inferred. */
    public static void addFormat32ExplicitWorkingAddressProvenance(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "receiver_activity_event",
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, EVENT_TYPES, false),
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, EVENT_TYPES, true),
            List.of(workingAddressColumn("source_observed_working_id", true),
                workingAddressColumn("target_observed_working_id", true)),
            List.of("source_observed_working_id INTEGER", "target_observed_working_id INTEGER"));
        ActivityMessageSchemaMigration.appendCompatibleColumns(connection, "p25_site_call_identity_bucket",
            createP25SiteCallIdentityBucketSql(false), createP25SiteCallIdentityBucketSql(true),
            List.of(workingAddressColumn("observed_working_id", true)), List.of("observed_working_id INTEGER"));
        RadioSystemSchema.addFormat32ExplicitWorkingAddressProvenance(connection);
    }

    private static void create(Connection connection, int maximumObservedSite, boolean allowNxdnNullGroup,
                               boolean includeActivityFilterIndexes,
                               List<ReceiverActivityCodes.EventTypeCode> eventTypes, boolean canonicalP25Subscribers,
                               boolean currentEvidenceIndexes) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate(receiverChannelSql());
            statement.executeUpdate(receiverActivityEventSql(maximumObservedSite, eventTypes, canonicalP25Subscribers));
            statement.executeUpdate(createActivityEventIdentityMemberSql(currentEvidenceIndexes));
            createTrunkedCallTables(statement, canonicalP25Subscribers);
            if(canonicalP25Subscribers) RadioSystemSchema.createFormat59(statement);
            else RadioSystemSchema.createFormat31(statement);
            createConventionalTables(statement, eventTypes);
            createConventionalCallIdentityTable(statement, allowNxdnNullGroup);
            createP25SiteTables(statement);
            createControlChannelQualityTable(statement);
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS statistics_status (
                    key TEXT PRIMARY KEY CHECK(typeof(key) = 'text' AND length(trim(key)) > 0),
                    value TEXT CHECK(value IS NULL OR typeof(value) = 'text'),
                    updated_at_ms INTEGER NOT NULL CHECK(typeof(updated_at_ms) = 'integer' AND updated_at_ms > 0)
                )
                """);
            createIndexesAndViews(statement, includeActivityFilterIndexes, eventTypes, canonicalP25Subscribers,
                currentEvidenceIndexes);
        }

        SdrTrunkDatabaseStartup.setMetadata(connection, CONVENTIONAL_CALL_OUTPUT_METRICS_STARTED_AT_KEY,
            Long.toString(System.currentTimeMillis()));
        SdrTrunkDatabaseStartup.setMetadata(connection, RADIO_SYSTEM_METRICS_STARTED_AT_KEY,
            Long.toString(System.currentTimeMillis()));
        SdrTrunkDatabaseStartup.setMetadata(connection, TRUNKED_LOGICAL_CALL_METRICS_STARTED_AT_KEY,
            Long.toString(System.currentTimeMillis()));
    }

    /**
     * Explicit import qualification checks retained evidence against its captured owner classification.
     * Saved P25 bindings and live configuration are validated independently in the configuration file.
     * This scans history and must not run on normal receiver startup.
     */
    public static void validateRetainedHistoryData(Connection connection) throws SQLException
    {
        validateRetainedHistoryData(connection, "main");
    }

    /** Validates the private attached history while its explicit migration transaction is still uncommitted. */
    public static void validateRetainedHistoryData(Connection connection, String schema) throws SQLException
    {
        RadioSystemSchema.validateRetainedHistoryData(connection, schema);
    }

    public static void validate(Connection connection) throws SQLException
    {
        SqliteSchemaValidator.validate(connection, TABLES, INDEXES, VIEWS, List.of());
        RadioSystemSchema.validate(connection);
        List<SqliteSchemaValidator.Definition> exactDefinitions =
            new ArrayList<>(RadioSystemSchema.definitions());
        exactDefinitions.addAll(List.of(
            new SqliteSchemaValidator.Definition("table", "receiver_channel", receiverChannelSql()),
            new SqliteSchemaValidator.Definition("table", "receiver_activity_event",
                currentReceiverActivityEventSql()),
            new SqliteSchemaValidator.Definition("table", "activity_event_identity_member",
                createActivityEventIdentityMemberSql()),
            new SqliteSchemaValidator.Definition("table", "conventional_call_identity_bucket",
                createConventionalCallIdentityBucketSql()),
            new SqliteSchemaValidator.Definition("table", "trunked_logical_call_bucket",
                createTrunkedLogicalCallBucketSql()),
            new SqliteSchemaValidator.Definition("table", "trunked_logical_call_identity_bucket",
                createTrunkedLogicalCallIdentityBucketSql()),
            new SqliteSchemaValidator.Definition("table", "p25_site_call_bucket",
                createP25SiteCallBucketSql()),
            new SqliteSchemaValidator.Definition("table", "p25_site_call_identity_bucket",
                createP25SiteCallIdentityBucketSql()),
            new SqliteSchemaValidator.Definition("view", "receiver_activity_event_resolved",
                createCurrentResolvedViewSql())));
        SqliteSchemaValidator.validateDefinitions(connection, exactDefinitions);
        ToneActivitySchema.validate(connection);
        ActivityMessageCatalog.validate(connection);
        validateRequiredForeignKeys(connection);
        validatePositiveMetadataTimestamp(connection, CONVENTIONAL_CALL_OUTPUT_METRICS_STARTED_AT_KEY);
        validatePositiveMetadataTimestamp(connection, RADIO_SYSTEM_METRICS_STARTED_AT_KEY);
        validatePositiveMetadataTimestamp(connection, TRUNKED_LOGICAL_CALL_METRICS_STARTED_AT_KEY);
        validateIndexColumns(connection, "idx_trunked_control_quality_retention",
            List.of("observed_at_ms", "channel_id", "frequency_hz", "bucket_start_ms"));
        validateIndexColumns(connection, "idx_conventional_bucket_dashboard_time",
            List.of("bucket_start_ms", "channel_id"));
        validateIndexColumns(connection, "idx_conventional_call_identity_dashboard_time",
            List.of("bucket_start_ms", "identity_role_code", "identity_kind_code", "channel_id", "identity_id"));
        validateIndexColumns(connection, "idx_trunked_logical_call_bucket_time",
            List.of("bucket_start_ms", "radio_system_id"));
        validateIndexColumns(connection, "idx_trunked_logical_identity_dashboard_time",
            List.of("bucket_start_ms", "identity_role_code", "radio_system_id", "identity_summary_id"));
        validateIndexColumns(connection, "idx_trunked_logical_identity_identity",
            List.of("identity_summary_id", "radio_system_id", "identity_kind_code"));
        validateIndexColumns(connection, "idx_p25_site_call_bucket_time",
            List.of("bucket_start_ms", "radio_system_id", "learned_site_id"));
        validateIndexColumns(connection, "idx_p25_site_call_identity_time",
            List.of("learned_site_id", "radio_system_id", "bucket_start_ms", "channel_id",
                "identity_role_code", "identity_summary_id"));
        validateIndexColumns(connection, "idx_p25_site_call_identity_retention",
            List.of("bucket_start_ms", "radio_system_id", "learned_site_id", "channel_id",
                "identity_role_code", "identity_summary_id"));
        validateIndexColumns(connection, "idx_p25_site_call_identity_identity",
            List.of("identity_summary_id", "radio_system_id", "channel_id", "bucket_start_ms",
                "identity_role_code"));
        validateIndexColumns(connection, "idx_p25_site_call_identity_channel_time",
            List.of("channel_id", "bucket_start_ms", "radio_system_id", "identity_role_code",
                "identity_summary_id"));
        validateIndexColumns(connection, "idx_activity_event_member_identity_event",
            List.of("identity_summary_id", "event_id", "observed_local_id"));
        validateIndexColumns(connection, "idx_activity_event_member_identity_channel_local",
            List.of("identity_summary_id", "channel_id", "observed_local_id"));
        validateIndexColumns(connection, "idx_p25_site_call_identity_identity_address",
            List.of("identity_summary_id", "observed_local_id", "channel_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_id_channel", List.of("id", "channel_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_source_identity_address",
            List.of("source_identity_summary_id", "source_observed_local_id", "channel_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_target_identity_address",
            List.of("target_identity_summary_id", "target_observed_local_id", "channel_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_target_event_type_time",
            List.of("target_identity_summary_id", "event_type_code", "observed_at_ms", "id",
                "radio_system_id", "action_code"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_frequency_time",
            List.of("channel_id", "frequency_hz", "observed_at_ms", "id", "lcn_band", "lcn_number",
                "timeslot", "radio_system_id", "action_code"));
        validateIndexColumns(connection, "idx_receiver_activity_event_retention",
            List.of("observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_source_call", List.of("source_call_uuid"));
        validateIndexColumns(connection, "idx_receiver_activity_event_system_time",
            List.of("radio_system_id", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_source_time",
            List.of("source_identity_summary_id", "observed_at_ms", "id", "channel_id",
                "source_observed_local_id", "source_observed_working_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_target_time",
            List.of("target_identity_summary_id", "observed_at_ms", "id", "channel_id",
                "target_observed_local_id", "target_observed_working_id", "target_kind_code", "radio_system_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_source_working_evidence",
            List.of("source_identity_summary_id", "channel_id", "source_observed_working_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_system_action_time",
            List.of("radio_system_id", "action_code", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_action_time",
            List.of("channel_id", "action_code", "observed_at_ms", "id", "radio_system_id",
                "source_identity_summary_id", "source_observed_local_id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_system_event_type_time",
            List.of("radio_system_id", "event_type_code", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_event_type_time",
            List.of("channel_id", "event_type_code", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_source_id_time",
            List.of("channel_id", "source_observed_local_id", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_target_id_time",
            List.of("channel_id", "target_observed_local_id", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_system_encrypted_time",
            List.of("radio_system_id", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_receiver_activity_event_channel_encrypted_time",
            List.of("channel_id", "observed_at_ms", "id"));
        validateIndexColumns(connection, "idx_trunked_signaling_activity_system",
            List.of("radio_system_id", "channel_id", "bucket_start_ms"));
        validateIndexColumns(connection, "idx_p25_site_snapshot_retention", List.of("last_seen_ms", "channel_id"));
        validateIndexColumns(connection, "idx_p25_learned_site_retention",
            List.of("last_seen_ms", "radio_system_id", "learned_site_id"));
        for(String index: List.of("idx_p25_site_channel_retention", "idx_p25_site_channel_tag_retention",
            "idx_p25_site_frequency_band_retention", "idx_p25_foreign_system_band_retention",
            "idx_p25_site_neighbor_retention", "idx_p25_site_patch_group_retention",
            "idx_p25_site_patch_group_talkgroup_retention", "idx_p25_site_patch_group_radio_retention"))
        {
            validateIndexColumns(connection, index, List.of("confirmed_at_ms"));
        }
        for(String index: List.of("idx_p25_site_channel_summary_retention",
            "idx_p25_site_channel_tag_summary_retention", "idx_p25_site_frequency_band_summary_retention",
            "idx_p25_foreign_system_band_summary_retention", "idx_p25_site_neighbor_summary_retention",
            "idx_p25_site_patch_group_summary_retention",
            "idx_p25_site_patch_group_talkgroup_summary_retention",
            "idx_p25_site_patch_group_radio_summary_retention"))
        {
            validateIndexColumns(connection, index, List.of("last_seen_ms"));
        }
    }

    /** Upserts one receiver-health occurrence and keeps the complete diagnostic history count-bounded. */
    static void recordReceiverHealthIncident(Connection connection, ReceiverHealthIncidentRecord incident)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO receiver_health_incident (
                process_started_at_ms, occurrence_id, code, severity, title, scope, opened_at_ms,
                last_seen_at_ms, resolved_at_ms, count, observed, likely_cause, impact, check_next
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(process_started_at_ms, occurrence_id) DO UPDATE SET
                code=excluded.code,
                severity=excluded.severity,
                title=excluded.title,
                scope=excluded.scope,
                opened_at_ms=excluded.opened_at_ms,
                last_seen_at_ms=excluded.last_seen_at_ms,
                resolved_at_ms=excluded.resolved_at_ms,
                count=excluded.count,
                observed=excluded.observed,
                likely_cause=excluded.likely_cause,
                impact=excluded.impact,
                check_next=excluded.check_next
            """))
        {
            statement.setLong(1, incident.processStartedAtMs());
            statement.setLong(2, incident.occurrenceId());
            statement.setString(3, incident.code());
            statement.setString(4, incident.severity());
            statement.setString(5, incident.title());
            statement.setString(6, incident.scope());
            statement.setLong(7, incident.openedAtMs());
            statement.setLong(8, incident.lastSeenAtMs());
            statement.setLong(9, incident.resolvedAtMs());
            statement.setLong(10, incident.count());
            statement.setString(11, incident.observed());
            statement.setString(12, incident.likelyCause());
            statement.setString(13, incident.impact());
            statement.setString(14, incident.checkNext());
            statement.executeUpdate();
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            DELETE FROM receiver_health_incident
            WHERE id NOT IN (
                SELECT id
                FROM receiver_health_incident
                ORDER BY id DESC
                LIMIT ?
            )
            """))
        {
            statement.setInt(1, SdrTrunkDatabaseSchema.MAXIMUM_RECEIVER_HEALTH_INCIDENTS);
            statement.executeUpdate();
        }
    }

    /** No summary, signaling, presence or call credit is created by audio/codec tone evidence. */
    static Long insertDetailedToneEvent(Connection connection, ReceiverActivityRecords.ActivityEvent activity) throws SQLException
    {
        if(!configurationAccepts(connection, activity.configurationId(), receiverKindCode(activity.receiverKind()), protocolCode(activity.protocol()), activity.identityDomain())) return null;
        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(activity), activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE);
        if(channelId <= 0) return null;
        if(TrunkedIdentityPolicy.protocolFamilyCode(protocolCode(activity.protocol())) == TrunkedIdentityPolicy.PROTOCOL_P25 &&
            !matchesCurrentP25Generation(selectReceiverChannelIdentity(connection, activity.configurationId()), activity)) return null;
        RadioSystemSchema.RadioSystem system = activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE ?
            RadioSystemSchema.ensureReceiverRadioSystem(connection, channelId, activity.observedAtEpochMilliseconds(), activity.identityDomain(),
                activity.wacn(), activity.systemId(), activity.radioSystemKey()) : null;
        RadioSystemSchema.retainDetailedIdentities(connection,system,activity);
        return insertReceiverActivityEvent(connection, activity, channelId, system);
    }

    static Long recordActivity(Connection connection, ReceiverActivityRecords.ActivityEvent activity,
                               boolean detailedEventHistoryEnabled) throws SQLException
    {
        int activityProtocolCode = protocolCode(activity.protocol());

        if(!configurationAccepts(connection, activity.configurationId(), receiverKindCode(activity.receiverKind()),
            activityProtocolCode, activity.identityDomain()) ||
            !AnalogAliasActivityProjection.acceptsObservation(connection, activity))
        {
            return null;
        }

        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(activity),
            activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE);
        if(channelId <= 0)
        {
            return null;
        }
        return recordAcceptedActivity(connection, activity, detailedEventHistoryEnabled, channelId, null);
    }

    static void recordActivityBatch(Connection connection, List<ReceiverActivityRecords.ActivityEvent> activities,
                                    boolean detailedEventHistoryEnabled) throws SQLException
    {
        if(activities.isEmpty())
        {
            return;
        }

        List<ReceiverActivityRecords.ActivityEvent> accepted = new ArrayList<>(activities.size());
        Map<String,ReceiverChannelMetadata> channels = new LinkedHashMap<>();
        Map<String,Boolean> trunked = new LinkedHashMap<>();

        for(ReceiverActivityRecords.ActivityEvent activity: activities)
        {
            int protocol = protocolCode(activity.protocol());
            if(configurationAccepts(connection, activity.configurationId(), receiverKindCode(activity.receiverKind()),
                protocol, activity.identityDomain()) &&
                AnalogAliasActivityProjection.acceptsObservation(connection, activity))
            {
                accepted.add(activity);
                ReceiverChannelMetadata metadata = ReceiverChannelMetadata.from(activity);
                channels.merge(activity.configurationId(), metadata, (first, next) ->
                    new ReceiverChannelMetadata(first.configurationId(),
                        Math.min(first.firstSeenEpochMilliseconds(), next.firstSeenEpochMilliseconds()),
                        Math.max(first.lastSeenEpochMilliseconds(), next.lastSeenEpochMilliseconds())));
                trunked.put(activity.configurationId(),
                    activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE);
            }
        }

        Map<String,Long> channelIds = new LinkedHashMap<>();
        //Channel assignment timestamps are constrained by last_seen_ms, so extend each run's bounds first.
        for(Map.Entry<String,ReceiverChannelMetadata> entry: channels.entrySet())
        {
            channelIds.put(entry.getKey(), upsertReceiverChannel(connection, entry.getValue(),
                trunked.get(entry.getKey())));
        }

        RadioSystemSchema.ActivityBatch batch = new RadioSystemSchema.ActivityBatch();
        for(ReceiverActivityRecords.ActivityEvent activity: accepted)
        {
            long channelId = channelIds.getOrDefault(activity.configurationId(), 0L);
            if(channelId > 0)
            {
                recordAcceptedActivity(connection, activity, detailedEventHistoryEnabled, channelId, batch);
            }
        }
        batch.flush(connection);
    }

    private static Long recordAcceptedActivity(Connection connection, ReceiverActivityRecords.ActivityEvent activity,
                                               boolean detailedEventHistoryEnabled, long channelId,
                                               RadioSystemSchema.ActivityBatch batch) throws SQLException
    {
        Long activityId = null;
        int activityProtocol = TrunkedIdentityPolicy.protocolFamilyCode(protocolCode(activity.protocol()));
        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, activity.configurationId());

        if(activityProtocol == TrunkedIdentityPolicy.PROTOCOL_P25 &&
            !matchesCurrentP25Generation(channel, activity))
        {
            return null;
        }

        if(activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE)
        {
            RadioSystemSchema.RadioSystem radioSystem =
                RadioSystemSchema.recordActivity(connection, activity, channelId, batch);

            if(radioSystem == null)
            {
                //Before P25 broadcasts a complete WACN + System ID, retain optional detail against the saved
                //channel without inventing a provisional Radio System or canonical system identities.
                if(activityProtocol == TrunkedIdentityPolicy.PROTOCOL_P25 && detailedEventHistoryEnabled &&
                    activity.action() != ReceiverActivityRecords.Action.CONTINUE)
                {
                    activityId = insertReceiverActivityEvent(connection, activity, channelId, null);
                }
                return activityId;
            }

            if(detailedEventHistoryEnabled && activity.action() != ReceiverActivityRecords.Action.CONTINUE)
            {
                activityId = insertReceiverActivityEvent(connection, activity, channelId, radioSystem);
            }

            upsertTrunkedSignalingMetrics(connection, activity, channelId, radioSystem.radioSystemId());

        }
        else if(isConventional(activity.receiverKind()))
        {
            if(detailedEventHistoryEnabled && activity.action() != ReceiverActivityRecords.Action.CONTINUE)
            {
                activityId = insertReceiverActivityEvent(connection, activity, channelId, null);
            }

            upsertConventionalSummary(connection, activity, channelId);
        }

        if(activity.countedCall() && isConventional(activity.receiverKind()))
        {
            upsertCallIdentityBuckets(connection, activity, channelId);
        }

        AliasActivityProjection.recordActivity(connection, activity);

        return activityId;
    }

    private static String receiverChannelSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS receiver_channel (
                id INTEGER PRIMARY KEY AUTOINCREMENT
                    CHECK(typeof(id) = 'integer' AND id > 0),
                configuration_id TEXT NOT NULL UNIQUE
                    REFERENCES configuration_channel(configuration_id) ON DELETE CASCADE
                    CHECK(
                        typeof(configuration_id) = 'text'
                        AND length(configuration_id) = 36 AND configuration_id = lower(configuration_id)
                        AND substr(configuration_id, 9, 1) = '-'
                        AND substr(configuration_id, 14, 1) = '-'
                        AND substr(configuration_id, 19, 1) = '-'
                        AND substr(configuration_id, 24, 1) = '-'
                        AND length(replace(configuration_id, '-', '')) = 32
                        AND replace(configuration_id, '-', '') NOT GLOB '*[^0-9a-f]*'
                    ),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                radio_system_id INTEGER REFERENCES radio_system(id) ON DELETE SET NULL
                    CHECK(radio_system_id IS NULL OR
                        (typeof(radio_system_id) = 'integer' AND radio_system_id > 0)),
                radio_system_assigned_at_ms INTEGER
                    CHECK(radio_system_assigned_at_ms IS NULL OR
                        (typeof(radio_system_assigned_at_ms) = 'integer'
                            AND radio_system_assigned_at_ms > 0
                            AND radio_system_assigned_at_ms <= last_seen_ms)),
                CHECK(radio_system_id IS NULL OR radio_system_assigned_at_ms IS NOT NULL),
                UNIQUE(id, radio_system_id)
            )
            """;
    }

    private static final String DENIAL_REASON_DEFINITION = "denial_reason_code INTEGER CHECK(denial_reason_code IS NULL OR " +
        "(typeof(denial_reason_code) = 'integer' AND denial_reason_code BETWEEN 0 AND 255 AND action_code = 9))";
    private static final String DENIAL_VENDOR_DEFINITION = "denial_reason_vendor_specific INTEGER CHECK(" +
        "(denial_reason_code IS NULL AND denial_reason_vendor_specific IS NULL) OR " +
        "(denial_reason_code IS NOT NULL AND denial_reason_vendor_specific IS NOT NULL AND " +
        "typeof(denial_reason_vendor_specific) = 'integer' AND denial_reason_vendor_specific IN (0, 1)))";

    private static String currentReceiverActivityEventSql()
    {
        return format80ReceiverActivityEventSql().replace("event_type_code IN (" +
            eventTypeCodes(ReceiverActivityCodes.eventTypeCodes().stream().filter(t -> t.code() <= 78).toList()) + ")",
            "event_type_code IN (" + eventTypeCodes(ReceiverActivityCodes.eventTypeCodes()) + ")");
    }

    private static String format80ReceiverActivityEventSql()
    {
        return format69ReceiverActivityEventSql().replace("    UNIQUE(id, radio_system_id)",
            "    " + DENIAL_REASON_DEFINITION + ",\n    " + DENIAL_VENDOR_DEFINITION +
                ",\n    UNIQUE(id, radio_system_id)");
    }

    /** Widen only the event domain and bounded catalogue; every existing row and index stays in place. */
    public static void addEmergencyAcknowledgment(Connection connection, String schema) throws SQLException
    {
        ActivityMessageSchemaMigration.replaceEventDefinition(connection, schema,
            format80ReceiverActivityEventSql(), currentReceiverActivityEventSql());
        ActivityMessageSchemaMigration.replaceTableDefinition(connection, schema, "conventional_activity_summary",
            emergencySummarySql(false), emergencySummarySql(true));
        ActivityMessageCatalog.addEmergencyAcknowledgment(connection, schema);
        // A native schema change also invalidates SQLite's attached-name cache on caller rollback.
        // Without it, a rolled-back pre-split database can resolve web_user in the private companion.
        // Retain this exact admitted view: rebuilding from a pre-split template would restore retired joins.
        String view;
        try(var statement = connection.createStatement(); var row = statement.executeQuery(
            "SELECT sql FROM " + schema + ".sqlite_schema WHERE type='view' AND name='receiver_activity_event_resolved'"))
        {
            if(!row.next()) throw new SQLException("Activity event projection is missing");
            view = row.getString(1);
        }
        try(var statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW " + schema + ".receiver_activity_event_resolved");
            statement.executeUpdate(qualifySchemaObject(view, schema, "VIEW"));
        }
    }

    private static String emergencySummarySql(boolean current)
    {
        var types = ReceiverActivityCodes.eventTypeCodes().stream().filter(t -> current || t.code() <= 78).toList();
        String columns = NEW_ACTION_COUNT_COLUMNS.stream().map(column -> column +
            " INTEGER NOT NULL DEFAULT 0 CHECK(typeof(" + column + ") = 'integer' AND " + column + " >= 0)")
            .collect(Collectors.joining(",\n    "));
        return createConventionalActivitySummarySql(types).replace("    PRIMARY KEY(",
            "    " + columns + ",\n    PRIMARY KEY(");
    }

    /** Application Migrator only: add optional denial evidence without rewriting event or index pages. */
    public static void addDenialReasons(Connection connection, String schema) throws SQLException
    {
        if(!Set.of("main", "activity").contains(schema)) throw new SQLException("Invalid denial Activity store");
        io.github.dsheirer.database.upgrade.ApplicationMigrationTransaction.requireActive(connection);
        String previous = format69ReceiverActivityEventSql();
        // Earlier guarded CHECK updates retained IF NOT EXISTS in sqlite_schema. SQLite's native ADD COLUMN
        // offset calculation requires the stored CREATE header without that creation-only clause. Normalize it
        // through the existing validated, layout-preserving helper before appending optional physical fields.
        ActivityMessageSchemaMigration.replaceEventDefinition(connection, schema, previous,
            previous.replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"));
        String view;
        try(var statement = connection.createStatement(); var row = statement.executeQuery(
            "SELECT sql FROM " + schema + ".sqlite_schema WHERE type='view' AND name='receiver_activity_event_resolved'"))
        {
            if(!row.next()) throw new SQLException("Activity event projection is missing");
            view = row.getString(1);
        }
        if(!view.contains("a.duration_ms,")) throw new SQLException("Activity duration projection is missing");
        try(var statement = connection.createStatement())
        {
            // Native ADD COLUMN with CHECK runs a full retained-event quick_check for each field. Both new
            // nullable fields read NULL on every old record, which satisfies their exact target CHECKs.
            // Append their physical columns natively, then install the checks through the existing guarded
            // same-layout update within this migrator transaction; no unchecked shape can be committed.
            statement.executeUpdate("ALTER TABLE " + schema + ".receiver_activity_event ADD COLUMN denial_reason_code INTEGER");
            statement.executeUpdate("ALTER TABLE " + schema + ".receiver_activity_event ADD COLUMN denial_reason_vendor_specific INTEGER");
            String current = format80ReceiverActivityEventSql();
            String unchecked = current.replace(DENIAL_REASON_DEFINITION, "denial_reason_code INTEGER")
                .replace(DENIAL_VENDOR_DEFINITION, "denial_reason_vendor_specific INTEGER");
            ActivityMessageSchemaMigration.replaceEventDefinition(connection, schema, unchecked, current);
            statement.executeUpdate("DROP VIEW " + schema + ".receiver_activity_event_resolved");
            // Retain the already-separated historical owner projection instead of reintroducing configuration joins.
            statement.executeUpdate(qualifySchemaObject(view.replace("a.duration_ms,",
                "a.duration_ms, a.denial_reason_code, a.denial_reason_vendor_specific,"), schema, "VIEW"));
        }
    }

    /** Frozen format-69 event definition retained by its adjacent migration. */
    private static String format69ReceiverActivityEventSql()
    {
        return format60ReceiverActivityEventSql().replace(
            "encrypted INTEGER NOT NULL DEFAULT 0\n        CHECK(typeof(encrypted) = 'integer' AND encrypted IN (0, 1))",
            "encryption_state INTEGER NOT NULL DEFAULT 0\n        CHECK(typeof(encryption_state) = 'integer' AND encryption_state IN (0, 1, 2))");
    }

    /** Frozen format-60 through format-68 event table. */
    private static String format60ReceiverActivityEventSql()
    {
        return format59ReceiverActivityEventSql()
            .replace("action_code IN (" + ACTION_CODES + ",24)", "action_code IN (" +
                ReceiverActivityCodes.actionCodes().stream().map(action -> Integer.toString(action.code()))
                    .collect(Collectors.joining(", ")) + ")")
            .replace("event_type_code IN (" + eventTypeCodes(EVENT_TYPES) + ",62)",
                "event_type_code IN (" + eventTypeCodes(ReceiverActivityCodes.eventTypeCodes().stream().filter(t -> t.code() <= 78).toList()) + ")");
    }

    private static String format59ReceiverActivityEventSql()
    {
        return format58ReceiverActivityEventSql().replace("    UNIQUE(id, radio_system_id)",
            "    " + CALL_DURATION_DEFINITION + ",\n    UNIQUE(id, radio_system_id)");
    }

    /** Frozen format-58 event definition before accepted-call duration was retained. */
    private static String format58ReceiverActivityEventSql()
    {
        return receiverActivityEventSql().replace("    UNIQUE(id, radio_system_id)",
            "    " + SourceCallSchema.COLUMN_DEFINITION + ",\n    UNIQUE(id, radio_system_id)");
    }

    /** Frozen format-50 through format-57 event definition. */
    private static String receiverActivityEventSql()
    {
        return receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, EVENT_TYPES, true)
            .replace("action_code IN (" + ACTION_CODES + ")", "action_code IN (" + ACTION_CODES + ",24)")
            .replace("event_type_code IN (" + eventTypeCodes(EVENT_TYPES) + ")", "event_type_code IN (" + eventTypeCodes(EVENT_TYPES) + ",62)");
    }

    private static String receiverActivityEventSql(int maximumObservedSite,
        List<ReceiverActivityCodes.EventTypeCode> eventTypes)
    {
        return receiverActivityEventSql(maximumObservedSite, eventTypes, false);
    }

    private static String receiverActivityEventSql(int maximumObservedSite,
                                                   List<ReceiverActivityCodes.EventTypeCode> eventTypes, boolean explicitWorkingAddresses)
    {
        return """
            CREATE TABLE IF NOT EXISTS receiver_activity_event (
                id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(typeof(id) = 'integer' AND id > 0),
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                radio_system_id INTEGER REFERENCES radio_system(id) ON DELETE CASCADE
                    CHECK(radio_system_id IS NULL OR
                        (typeof(radio_system_id) = 'integer' AND radio_system_id > 0)),
                observed_at_ms INTEGER NOT NULL
                    CHECK(typeof(observed_at_ms) = 'integer' AND observed_at_ms > 0),
                action_code INTEGER NOT NULL
                    CHECK(typeof(action_code) = 'integer' AND action_code IN (%s)),
                event_type_code INTEGER CHECK(event_type_code IS NULL OR
                    (typeof(event_type_code) = 'integer' AND event_type_code IN (%s))),
                source_observed_local_id INTEGER CHECK(source_observed_local_id IS NULL OR
                    (typeof(source_observed_local_id) = 'integer'
                        AND source_observed_local_id BETWEEN 0 AND 16777215)),
                target_observed_local_id INTEGER CHECK(target_observed_local_id IS NULL OR
                    (typeof(target_observed_local_id) = 'integer'
                        AND target_observed_local_id BETWEEN 0 AND 16777215)),
                target_kind_code INTEGER CHECK(target_kind_code IS NULL OR
                    (typeof(target_kind_code) = 'integer' AND target_kind_code IN (1, 2, 3))),
                source_identity_summary_id INTEGER CHECK(source_identity_summary_id IS NULL OR
                    (typeof(source_identity_summary_id) = 'integer' AND source_identity_summary_id > 0)),
                source_identity_kind_code INTEGER NOT NULL DEFAULT 2
                    CHECK(typeof(source_identity_kind_code) = 'integer' AND source_identity_kind_code = 2),
                target_identity_summary_id INTEGER CHECK(target_identity_summary_id IS NULL OR
                    (typeof(target_identity_summary_id) = 'integer' AND target_identity_summary_id > 0)),
                frequency_hz INTEGER CHECK(frequency_hz IS NULL OR
                    (typeof(frequency_hz) = 'integer' AND frequency_hz > 0)),
                lcn_band INTEGER CHECK(lcn_band IS NULL OR
                    (typeof(lcn_band) = 'integer' AND lcn_band >= 0)),
                lcn_number INTEGER CHECK(lcn_number IS NULL OR
                    (typeof(lcn_number) = 'integer' AND lcn_number >= 0)),
                timeslot INTEGER CHECK(timeslot IS NULL OR
                    (typeof(timeslot) = 'integer' AND timeslot IN (1, 2))),
                encrypted INTEGER NOT NULL DEFAULT 0
                    CHECK(typeof(encrypted) = 'integer' AND encrypted IN (0, 1)),
                encryption_algorithm_id INTEGER CHECK(encryption_algorithm_id IS NULL OR
                    (typeof(encryption_algorithm_id) = 'integer' AND encryption_algorithm_id >= 0)),
                encryption_key_id INTEGER CHECK(encryption_key_id IS NULL OR
                    (typeof(encryption_key_id) = 'integer' AND encryption_key_id >= 0)),
                observed_nac INTEGER CHECK(observed_nac IS NULL OR
                    (typeof(observed_nac) = 'integer' AND observed_nac BETWEEN 0 AND 4095)),
                observed_rfss INTEGER CHECK(observed_rfss IS NULL OR
                    (typeof(observed_rfss) = 'integer' AND observed_rfss BETWEEN 0 AND 255)),
                observed_site INTEGER CHECK(observed_site IS NULL OR
                    (typeof(observed_site) = 'integer' AND observed_site BETWEEN 0 AND %d)),%s
                UNIQUE(id, radio_system_id),
                CHECK((lcn_band IS NULL) = (lcn_number IS NULL)),
                CHECK(target_observed_local_id IS NOT NULL OR target_kind_code IS NULL),
                CHECK(target_identity_summary_id IS NULL OR target_kind_code IS NOT NULL),
                CHECK((source_identity_summary_id IS NULL AND target_identity_summary_id IS NULL)
                    OR radio_system_id IS NOT NULL),
                FOREIGN KEY(source_identity_summary_id, radio_system_id, source_identity_kind_code)
                    REFERENCES radio_system_identity_summary(
                        id, radio_system_id, identity_kind_code) ON DELETE CASCADE,
                FOREIGN KEY(target_identity_summary_id, radio_system_id, target_kind_code)
                    REFERENCES radio_system_identity_summary(
                        id, radio_system_id, identity_kind_code) ON DELETE CASCADE
            )
            """.formatted(ACTION_CODES, eventTypeCodes(eventTypes), maximumObservedSite,
                explicitWorkingAddresses ? "\n                " +
                    workingAddressColumn("source_observed_working_id", true) + ",\n                " +
                    workingAddressColumn("target_observed_working_id", true) + "," : "");
    }

    /** Widen only the frozen format-17 site CHECK; records, allocators and indexes stay intact. */
    public static void upgradeConstraintDomainsFrom17(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.replaceEventDefinition(connection, "main",
            receiverActivityEventSql(FORMAT_17_MAXIMUM_OBSERVED_SITE, PRE_FORMAT_26_EVENT_TYPES),
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, PRE_FORMAT_26_EVENT_TYPES)
                .replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"));
    }

    /** Widen only the two frozen event-type CHECKs and update their resolved names. */
    public static void upgradeConstraintDomainsFrom25(Connection connection) throws SQLException
    {
        ActivityMessageSchemaMigration.replaceEventDefinition(connection, "main",
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, PRE_FORMAT_26_EVENT_TYPES),
            receiverActivityEventSql(MAXIMUM_OBSERVED_SITE, EVENT_TYPES)
                .replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"));
        ActivityMessageSchemaMigration.replaceTableDefinition(connection, "main", "conventional_activity_summary",
            createConventionalActivitySummarySql(PRE_FORMAT_26_EVENT_TYPES),
            createConventionalActivitySummarySql(EVENT_TYPES).replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"));
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP VIEW receiver_activity_event_resolved");
            statement.executeUpdate(createResolvedViewSql(EVENT_TYPES));
        }
    }

    /** Admit NXDN Null Group identities while preserving every retained counter and index. */
    public static void upgradeConstraintDomainsFrom21(Connection connection) throws SQLException
    {
        // Formatting this frozen CHECK leaves leading whitespace; match SQLite's stored CREATE spelling.
        ActivityMessageSchemaMigration.replaceTableDefinition(connection, "main", "conventional_call_identity_bucket",
            createConventionalCallIdentityBucketSql(false),
            createConventionalCallIdentityBucketSql(true).replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE").strip());
    }

    /** Worker-only receipt for credits that will be retained only after their transaction commits. */
    record P25CallCredit(long channelId, Long detailedEventId, Integer sourceRadioId,
                                  String targetId, String targetKind, List<Integer> patchMemberTalkgroupIds,
                                  ReceiverActivityRecords.P25Identity sourceIdentity,
                                  ReceiverActivityRecords.P25Identity targetIdentity,
                                  Integer sourceWorkingId, Integer targetWorkingId,
                                  Long durationMilliseconds,
                                  ReceiverActivityRecords.ActivityEvent facts, long factsObservedAt)
    {
    }

    static P25CallCredit recordP25Call(Connection connection,
        ReceiverActivityRecords.ActivityEvent activity, boolean detailedEventHistoryEnabled) throws SQLException
    {
        return recordP25Call(connection, activity, detailedEventHistoryEnabled, activity.observedAtEpochMilliseconds());
    }

    static P25CallCredit recordP25Call(Connection connection,
        ReceiverActivityRecords.ActivityEvent activity, boolean detailedEventHistoryEnabled, long factsObservedAt)
        throws SQLException
    {
        if((activity.receiverKind() != ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_P25 &&
                activity.receiverKind() != ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE) ||
            !configurationAccepts(connection, activity.configurationId(), receiverKindCode(activity.receiverKind()),
                protocolCode(activity.protocol()), activity.identityDomain()))
        {
            return null;
        }
        var channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(activity),
            activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE);
        if(channelId <= 0 || !matchesCurrentP25Generation(
            selectReceiverChannelIdentity(connection, activity.configurationId()), activity))
        {
            return null;
        }
        Long detailId = recordAcceptedActivity(connection, activity, detailedEventHistoryEnabled, channelId, null);
        projectP25CallFacts(connection, activity, channelId, factsObservedAt);
        return new P25CallCredit(channelId, detailId, positiveInteger(activity.sourceRadioId()),
            p25DestinationId(activity), activity.targetKind(),
            activity.patchMemberTalkgroupIds(), activity.p25SourceIdentity(), activity.p25TargetIdentity(),
            activity.sourceObservedWorkingId(), activity.targetObservedWorkingId(), activity.durationMilliseconds(),
            activity, factsObservedAt);
    }

    static P25CallCredit enrichP25Call(Connection connection,
        ReceiverActivityRecords.ActivityEvent original, ReceiverActivityRecords.ActivityEvent observation,
        P25CallCredit credit) throws SQLException
    {
        return enrichP25Call(connection, original, observation, credit, observation.observedAtEpochMilliseconds());
    }

    static P25CallCredit enrichP25Call(Connection connection,
        ReceiverActivityRecords.ActivityEvent original, ReceiverActivityRecords.ActivityEvent observation,
        P25CallCredit credit, long factsObservedAt) throws SQLException
    {
        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, original.configurationId());
        if(channel == null || channel.channelId() != credit.channelId() ||
            !original.configurationId().equals(observation.configurationId()) ||
            original.observedAtEpochMilliseconds() != observation.observedAtEpochMilliseconds() ||
            original.observedAtEpochMilliseconds() < channel.firstSeenEpochMilliseconds() ||
            !configurationAccepts(connection, original.configurationId(), receiverKindCode(original.receiverKind()),
                protocolCode(original.protocol()), original.identityDomain()) ||
            !matchesCurrentP25Generation(channel, original))
        {
            return null;
        }

        if(!compatibleCallResource(credit.facts(), observation)) return credit;
        if(factsObservedAt < credit.factsObservedAt())
        {
            // Newer full snapshots own current facts; a delayed completion can still fill final timing.
            if(credit.durationMilliseconds() != null || observation.durationMilliseconds() == null) return credit;
            observation = credit.facts().withDurationMilliseconds(observation.durationMilliseconds());
            factsObservedAt = credit.factsObservedAt();
        }
        if(conflictingQualifiedIdentity(credit.sourceIdentity(), observation.p25SourceIdentity()) ||
            conflictingQualifiedIdentity(credit.targetIdentity(), observation.p25TargetIdentity())) return credit;
        Integer source = positiveInteger(observation.sourceRadioId());
        boolean sameCanonicalSource = sameQualifiedIdentity(credit.sourceIdentity(), observation.p25SourceIdentity());
        boolean newSource = credit.sourceRadioId() == null && source != null;
        boolean sameSource = newSource || sameCanonicalSource || java.util.Objects.equals(credit.sourceRadioId(), source);
        boolean sourceEvidenceKnown = observation.p25SourceIdentity().isStableFullyQualified() &&
            !credit.sourceIdentity().isStableFullyQualified() &&
            sameSource;
        boolean newTarget = credit.targetId() == null && p25DestinationId(observation) != null;
        boolean sameTarget = newTarget ||
            (java.util.Objects.equals(credit.targetId(), observation.targetId()) ||
                sameQualifiedIdentity(credit.targetIdentity(), observation.p25TargetIdentity())) &&
            java.util.Objects.equals(credit.targetKind(), observation.targetKind());
        boolean targetEvidenceKnown = sameTarget && observation.p25TargetIdentity().isStableFullyQualified() &&
            !credit.targetIdentity().isStableFullyQualified();
        List<Integer> newMembers = sameTarget && "PATCH_GROUP".equals(observation.targetKind()) ?
            observation.patchMemberTalkgroupIds().stream()
                .filter(member -> !credit.patchMemberTalkgroupIds().contains(member)).toList() : List.of();
        boolean conventional = original.receiverKind() == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_P25;
        Long duration = observation.durationMilliseconds() != null ? observation.durationMilliseconds() :
            credit.durationMilliseconds();
        long bucket = bucketStart(original.observedAtEpochMilliseconds());
        int encrypted = original.encryptionState().isEncrypted() ? 1 : 0;
        if(conventional && newSource)
        {
            upsertCallIdentityBucket(connection, credit.channelId(), bucket, IDENTITY_ROLE_SOURCE,
                IDENTITY_KIND_RADIO, source, 1, encrypted, 0, 0);
        }
        if(conventional && (newTarget || !newMembers.isEmpty()))
        {
            for(CallIdentity destination: destinationIdentities(newTarget ? observation.targetId() : null,
                observation.targetKind(), newMembers, TrunkedIdentityPolicy.protocolFamilyCode(original.protocol()),
                original.identityDomain()))
            {
                if(destination.kindCode() == IDENTITY_KIND_CHANNEL_OR_UNKNOWN)
                {
                    continue;
                }
                upsertCallIdentityBucket(connection, credit.channelId(), bucket, IDENTITY_ROLE_DESTINATION,
                    destination.kindCode(), destination.identityId(), 1, encrypted, 0, 0);
            }
            if(newTarget)
            {
                //The initial unknown destination already received the call; move that role's credit to its identity.
                try(PreparedStatement statement = connection.prepareStatement("""
                    UPDATE conventional_call_identity_bucket SET
                        call_count = call_count - 1, encrypted_count = encrypted_count - ?
                    WHERE channel_id = ? AND bucket_start_ms = ? AND identity_role_code = ?
                      AND identity_kind_code = ? AND identity_id = 0 AND call_count > 0 AND encrypted_count >= ?
                    """))
                {
                    statement.setInt(1, encrypted);
                    statement.setLong(2, credit.channelId());
                    statement.setLong(3, bucket);
                    statement.setInt(4, IDENTITY_ROLE_DESTINATION);
                    statement.setInt(5, IDENTITY_KIND_CHANNEL_OR_UNKNOWN);
                    statement.setInt(6, encrypted);
                    statement.executeUpdate();
                }
            }
        }
        List<Integer> members = new ArrayList<>(credit.patchMemberTalkgroupIds());
        members.addAll(newMembers);
        var sourceIdentity = sourceEvidenceKnown || newSource && !credit.sourceIdentity().isStableFullyQualified() ?
            observation.p25SourceIdentity() : credit.sourceIdentity();
        var targetIdentity = newTarget || targetEvidenceKnown ? observation.p25TargetIdentity() : credit.targetIdentity();
        Integer sourceWorking = credit.sourceWorkingId() != null ? credit.sourceWorkingId() :
            sameSource ? observation.sourceObservedWorkingId() : null;
        Integer targetWorking = credit.targetWorkingId() != null ? credit.targetWorkingId() :
            sameTarget ? observation.targetObservedWorkingId() : null;
        ReceiverActivityRecords.ActivityEvent effective = mergeP25CallFacts(credit.facts(), observation,
            newSource ? source : credit.sourceRadioId(), newTarget ? observation.targetId() : credit.targetId(),
            newTarget ? observation.targetKind() : credit.targetKind(), List.copyOf(members),
            sourceIdentity, targetIdentity, sourceWorking, targetWorking, duration, sameTarget);
        P25CallCredit updated = new P25CallCredit(credit.channelId(), credit.detailedEventId(),
            newSource ? source : credit.sourceRadioId(), newTarget ? observation.targetId() : credit.targetId(),
            newTarget ? observation.targetKind() : credit.targetKind(), List.copyOf(members),
            sourceIdentity, targetIdentity, sourceWorking, targetWorking, duration, effective,
            Math.max(credit.factsObservedAt(), factsObservedAt));
        if(conventional)
        {
            AliasActivityProjection.recordConventionalCallAttribution(connection, effective, newSource,
                newTarget, newMembers, original.encryptionState().isEncrypted(), credit.sourceRadioId() != null);
        }
        projectP25CallFacts(connection, effective, credit.channelId(), updated.factsObservedAt());
        // Each snapshot owns this exact physical call's status and independently validated encryption details.
        enrichDetailedP25Call(connection, credit, effective);
        return updated;
    }

    private static boolean conflictingQualifiedIdentity(ReceiverActivityRecords.P25Identity first,
        ReceiverActivityRecords.P25Identity second)
    {
        return first.isStableFullyQualified() && second.isStableFullyQualified() && !first.equals(second);
    }

    private static boolean sameQualifiedIdentity(ReceiverActivityRecords.P25Identity first,
        ReceiverActivityRecords.P25Identity second)
    {
        return first.isStableFullyQualified() && second.isStableFullyQualified() && first.equals(second);
    }

    private static boolean compatibleCallResource(ReceiverActivityRecords.ActivityEvent first,
        ReceiverActivityRecords.ActivityEvent second)
    {
        return compatibleCallValue(first.frequencyHertz(), second.frequencyHertz()) &&
            compatibleCallValue(first.timeslot(), second.timeslot()) &&
            compatibleCallValue(first.radioSystemKey(), second.radioSystemKey()) &&
            compatibleCallValue(first.wacn(), second.wacn()) &&
            compatibleCallValue(first.systemId(), second.systemId());
    }

    private static boolean compatibleCallValue(Object first, Object second)
    {
        return first == null || second == null || first.equals(second);
    }

    private static <T> T firstCallFact(T existing, T learned)
    {
        return existing != null ? existing : learned;
    }

    private static ReceiverActivityRecords.ActivityEvent mergeP25CallFacts(
        ReceiverActivityRecords.ActivityEvent previous, ReceiverActivityRecords.ActivityEvent observation,
        Integer source, String target, String kind, List<Integer> members,
        ReceiverActivityRecords.P25Identity sourceIdentity, ReceiverActivityRecords.P25Identity targetIdentity,
        Integer sourceWorking, Integer targetWorking, Long duration, boolean sameTarget)
    {
        List<ReceiverActivityRecords.P25PatchMemberIdentity> qualifiedMembers =
            new ArrayList<>(previous.p25PatchMemberIdentities());
        if(sameTarget)
            for(var member: observation.p25PatchMemberIdentities())
                if(!qualifiedMembers.contains(member)) qualifiedMembers.add(member);
        return new ReceiverActivityRecords.ActivityEvent(previous.observedAtEpochMilliseconds(),
            previous.configurationId(), previous.receiverKind(), previous.protocol(), previous.action(),
            firstCallFact(observation.eventType(), previous.eventType()), source != null ? source.toString() : null,
            target, kind, members, firstCallFact(previous.frequencyHertz(), observation.frequencyHertz()),
            Lcn.parse(previous.lcn()).isValid() ? previous.lcn() : observation.lcn(),
            firstCallFact(previous.timeslot(), observation.timeslot()),
            observation.encryptionState(), observation.encryptionAlgorithmId(), observation.encryptionKeyId(),
            firstCallFact(previous.wacn(), observation.wacn()), firstCallFact(previous.systemId(), observation.systemId()),
            firstCallFact(previous.nac(), observation.nac()), firstCallFact(previous.rfss(), observation.rfss()),
            firstCallFact(previous.site(), observation.site()), firstCallFact(observation.talkerAlias(), previous.talkerAlias()),
            previous.countedCall(), null, null, previous.identityDomain(), targetIdentity, sourceIdentity,
            List.copyOf(qualifiedMembers), firstCallFact(previous.radioSystemKey(), observation.radioSystemKey()),
            sourceWorking, targetWorking, null, previous.analogCallAttribution(), previous.activityCallToken(), duration);
    }

    /** Keep learned directory freshness without counting another call or signaling observation. */
    private static void projectP25CallFacts(Connection connection, ReceiverActivityRecords.ActivityEvent activity,
        long channelId, long factsObservedAt) throws SQLException
    {
        upsertReceiverChannel(connection, new ReceiverChannelMetadata(activity.configurationId(),
            activity.observedAtEpochMilliseconds(), factsObservedAt),
            activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE);
        if(activity.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE)
        {
            var system = RadioSystemSchema.ensureReceiverRadioSystem(connection, channelId, factsObservedAt,
                activity.identityDomain(), activity.wacn(), activity.systemId(), activity.radioSystemKey());
            RadioSystemSchema.enrichP25CallMetadata(connection, system, activity, factsObservedAt);
            AliasActivityProjection.recordP25CallMetadata(connection, activity, factsObservedAt);
        }
    }

    private static String p25DestinationId(ReceiverActivityRecords.ActivityEvent activity)
    {
        Integer target = positiveInteger(activity.targetId());
        Integer kind = TrunkedIdentityPolicy.identityKindCode(activity.targetKind());
        return target != null && kind != null && TrunkedIdentityPolicy.isDirectoryIdentity(
            TrunkedIdentityPolicy.protocolFamilyCode(activity.protocol()), activity.identityDomain(), kind, target) ?
            activity.targetId() : null;
    }

    private static void enrichDetailedP25Call(Connection connection, P25CallCredit credit,
        ReceiverActivityRecords.ActivityEvent observation) throws SQLException
    {
        RadioSystemSchema.RadioSystem system = observation.receiverKind() == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE ?
            RadioSystemSchema.ensureReceiverRadioSystem(connection, credit.channelId(),
                observation.observedAtEpochMilliseconds(), observation.identityDomain(), observation.wacn(),
                observation.systemId(), observation.radioSystemKey()) : null;
        RadioSystemSchema.retainDetailedIdentities(connection, system, observation);
        if(credit.detailedEventId() == null) return;
        RadioSystemSchema.IdentityReference source = system != null ? RadioSystemSchema.identityReference(connection,
            system, IDENTITY_KIND_RADIO, positiveInteger(observation.sourceRadioId()), observation.p25SourceIdentity(),
            observation.observedAtEpochMilliseconds()) : null;
        List<RadioSystemSchema.IdentityReference> destinations = system != null ?
            RadioSystemSchema.destinationIdentityReferences(connection, system, observation.targetId(),
                observation.targetKind(), observation.patchMemberTalkgroupIds(), observation.p25TargetIdentity(),
                observation.p25PatchMemberIdentities(), observation.observedAtEpochMilliseconds()) : List.of();
        RadioSystemSchema.IdentityReference target = destinations.isEmpty() ? null : destinations.getFirst();
        try(PreparedStatement statement = connection.prepareStatement("""
            UPDATE receiver_activity_event SET
                source_observed_local_id = coalesce(source_observed_local_id, ?),
                source_observed_working_id = coalesce(source_observed_working_id, ?),
                target_observed_local_id = CASE WHEN ? = 1 THEN ? ELSE target_observed_local_id END,
                target_kind_code = CASE WHEN ? = 1 THEN ? ELSE target_kind_code END,
                target_observed_working_id = CASE WHEN ? = 1 THEN ?
                    ELSE coalesce(target_observed_working_id, ?) END,
                radio_system_id = coalesce(radio_system_id, ?),
                source_identity_summary_id = coalesce(?, source_identity_summary_id),
                target_identity_summary_id = coalesce(?, target_identity_summary_id),
                frequency_hz = coalesce(frequency_hz, ?),
                lcn_band = coalesce(lcn_band, ?),
                lcn_number = coalesce(lcn_number, ?),
                timeslot = coalesce(timeslot, ?),
                observed_nac = coalesce(observed_nac, ?),
                observed_rfss = coalesce(observed_rfss, ?),
                observed_site = coalesce(observed_site, ?),
                event_type_code = coalesce(?, event_type_code),
                encryption_state = ?,
                encryption_algorithm_id = ?,
                encryption_key_id = ?,
                duration_ms = coalesce(?, duration_ms)
            WHERE id = ? AND channel_id = ? AND observed_at_ms = ?
              AND (radio_system_id IS NULL OR radio_system_id = ?)
            """))
        {
            Lcn lcn = Lcn.parse(observation.lcn());
            boolean targetBecameKnown = credit.targetId() == null && p25DestinationId(observation) != null;
            int index = 1;
            setInteger(statement, index++, positiveInteger(observation.sourceRadioId()));
            setInteger(statement, index++, observation.sourceObservedWorkingId());
            statement.setInt(index++, targetBecameKnown ? 1 : 0);
            setInteger(statement, index++, positiveInteger(observation.targetId()));
            statement.setInt(index++, targetBecameKnown ? 1 : 0);
            setInteger(statement, index++, targetKindCode(observation.targetKind()));
            statement.setInt(index++, targetBecameKnown ? 1 : 0);
            setInteger(statement, index++, observation.targetObservedWorkingId());
            setInteger(statement, index++, observation.targetObservedWorkingId());
            setLong(statement, index++, system != null ? system.radioSystemId() : null);
            setLong(statement, index++, source != null ? source.summaryId() : null);
            setLong(statement, index++, target != null ? target.summaryId() : null);
            setLong(statement, index++, observation.frequencyHertz());
            setInteger(statement, index++, lcn.band());
            setInteger(statement, index++, lcn.number());
            setInteger(statement, index++, observation.timeslot());
            setInteger(statement, index++, observation.nac());
            setInteger(statement, index++, observation.rfss());
            setInteger(statement, index++, observation.site());
            setInteger(statement, index++, eventTypeCode(observation.eventType()));
            statement.setInt(index++, observation.encryptionState().code());
            setInteger(statement, index++, observation.encryptionAlgorithmId());
            setInteger(statement, index++, observation.encryptionKeyId());
            setLong(statement, index++, observation.durationMilliseconds());
            statement.setLong(index++, credit.detailedEventId());
            statement.setLong(index++, credit.channelId());
            statement.setLong(index++, observation.observedAtEpochMilliseconds());
            setLong(statement, index, system != null ? system.radioSystemId() : null);
            //Retention can remove detail while the bounded call receipt is still alive.
            if(statement.executeUpdate() == 0) return;
        }
        insertActivityEventIdentityMembers(connection, credit.detailedEventId(), credit.channelId(), system,
            destinations, target != null ? target.summaryId() : null);
    }

    static boolean applyConventionalCallOutput(Connection connection,
                                               ReceiverActivityRecords.ConventionalCallOutput conventionalOutput)
        throws SQLException
    {
        if(conventionalOutput == null || conventionalOutput.callStartEpochMilliseconds() <= 0 ||
            conventionalOutput.output() == null ||
            conventionalOutput.configurationId() == null || conventionalOutput.configurationId().isBlank())
        {
            return false;
        }

        boolean analogCredited = conventionalOutput.receiverKind() ==
            ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_ANALOG &&
            AnalogAliasActivityProjection.recordOutput(connection, conventionalOutput.analogCallAttribution(),
                conventionalOutput.output());

        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection,
            conventionalOutput.configurationId());

        int protocolCode = protocolCode(conventionalOutput.protocol());
        int protocol = TrunkedIdentityPolicy.protocolFamilyCode(protocolCode);
        if(!configurationAccepts(connection, conventionalOutput.configurationId(),
            receiverKindCode(conventionalOutput.receiverKind()), protocolCode, conventionalOutput.identityDomain()) ||
            channel == null ||
            conventionalOutput.callStartEpochMilliseconds() < channel.firstSeenEpochMilliseconds())
        {
            return analogCredited;
        }

        int recorded = conventionalOutput.output() == ReceiverActivityRecords.CallOutput.RECORDED ? 1 : 0;
        int streamed = conventionalOutput.output() == ReceiverActivityRecords.CallOutput.STREAMED ? 1 : 0;
        long callStart = conventionalOutput.callStartEpochMilliseconds();
        long bucket = bucketStart(callStart);

        if(channel.kindCode() != RECEIVER_TRUNKED_SITE)
        {
            long frequency = conventionalOutput.frequencyHertz() != null &&
                conventionalOutput.frequencyHertz() > 0 ? conventionalOutput.frequencyHertz() :
                channel.primaryFrequencyHertz() != null ? channel.primaryFrequencyHertz() : 0;

            if(frequency <= 0)
            {
                return analogCredited;
            }

            int timeslot = summaryTimeslot(conventionalOutput.timeslot());

            try(PreparedStatement summary = connection.prepareStatement("""
                    INSERT INTO conventional_activity_summary (
                        channel_id, frequency_hz, timeslot, first_seen_ms, last_seen_ms,
                        recorded_count, streamed_count
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(channel_id, frequency_hz, timeslot) DO UPDATE SET
                        first_seen_ms = min(conventional_activity_summary.first_seen_ms, excluded.first_seen_ms),
                        last_seen_ms = max(conventional_activity_summary.last_seen_ms, excluded.last_seen_ms),
                        recorded_count = conventional_activity_summary.recorded_count + excluded.recorded_count,
                        streamed_count = conventional_activity_summary.streamed_count + excluded.streamed_count
                    """);
                PreparedStatement hourly = connection.prepareStatement("""
                    INSERT INTO conventional_activity_bucket (
                        channel_id, frequency_hz, timeslot, bucket_start_ms, recorded_count, streamed_count
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT(channel_id, frequency_hz, timeslot, bucket_start_ms) DO UPDATE SET
                        recorded_count = conventional_activity_bucket.recorded_count + excluded.recorded_count,
                        streamed_count = conventional_activity_bucket.streamed_count + excluded.streamed_count
                    """))
            {
                summary.setLong(1, channel.channelId());
                summary.setLong(2, frequency);
                summary.setInt(3, timeslot);
                summary.setLong(4, callStart);
                summary.setLong(5, callStart);
                summary.setInt(6, recorded);
                summary.setInt(7, streamed);
                summary.executeUpdate();

                hourly.setLong(1, channel.channelId());
                hourly.setLong(2, frequency);
                hourly.setInt(3, timeslot);
                hourly.setLong(4, bucket);
                hourly.setInt(5, recorded);
                hourly.setInt(6, streamed);
                hourly.executeUpdate();
            }

            upsertConventionalCallOutputIdentityBuckets(connection, conventionalOutput, channel.channelId(),
                protocol, recorded, streamed);
            AliasActivityProjection.recordConventionalCallOutput(connection, conventionalOutput);
            return true;
        }

        //Trunked outputs are owned by the resolved logical-call path. A receiver-leg completion cannot mutate them.
        return false;
    }

    /**
     * Stores one coordinator-resolved trunked call. P25 additionally records one observation for each distinct
     * learned site. The process-local logical id is intentionally not persisted.
     */
    static boolean recordResolvedLogicalCall(Connection connection, ReceiverActivityRecords.ResolvedLogicalCall call)
        throws SQLException
    {
        if(call == null)
        {
            return false;
        }

        int protocol = TrunkedIdentityPolicy.protocolFamilyCode(call.protocol());
        RadioSystemSchema.RadioSystem radioSystem = resolveLogicalCallRadioSystem(connection, call, protocol);
        if(radioSystem == null)
        {
            return false;
        }

        long bucket = bucketStart(call.callStartEpochMilliseconds());
        int encrypted = call.encrypted() ? 1 : 0;
        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, call.configurationId());
        if(channel == null)
        {
            return false;
        }
        RadioSystemSchema.recordResolvedLogicalCall(connection, radioSystem, call);
        upsertLogicalCallBucket(connection, radioSystem.radioSystemId(), bucket, 1, encrypted, 0, 0);
        upsertLogicalCallIdentities(connection, radioSystem, channel.channelId(), bucket, call, 1, encrypted, 0, 0,
            false, null);

        if(protocol == TrunkedIdentityPolicy.PROTOCOL_P25 && call.wacn() != null && call.systemId() != null)
        {
            java.util.Set<Long> countedSites = new java.util.LinkedHashSet<>();
            for(ReceiverActivityRecords.P25SiteCallObservation observation: call.p25SiteObservations())
            {
                io.github.dsheirer.module.decode.p25.P25SiteIdentity site = observation.site();
                if(site.wacn() != call.wacn() || site.system() != call.systemId())
                {
                    continue;
                }

                ReceiverChannelIdentity observingChannel =
                    selectReceiverChannelIdentity(connection, observation.configurationId());
                if(!matchesReceiverChannel(observingChannel, RECEIVER_TRUNKED_SITE,
                    TrunkedIdentityPolicy.PROTOCOL_P25))
                {
                    continue;
                }

                long learnedSiteId = upsertLearnedP25Site(connection, radioSystem.radioSystemId(), site,
                    call.callStartEpochMilliseconds());
                if(countedSites.add(learnedSiteId))
                {
                    upsertP25SiteCallBucket(connection, radioSystem.radioSystemId(), learnedSiteId, bucket, 1,
                        encrypted);
                }
                upsertP25SiteCallIdentities(connection, radioSystem, observingChannel.channelId(), learnedSiteId,
                    bucket, call.callStartEpochMilliseconds(), observation, 1, encrypted);
            }
        }

        enrichResolvedCall(connection, radioSystem, call);
        AliasActivityProjection.recordResolvedLogicalCall(connection, call);

        return true;
    }

    /** Shared call identity enriches only exact receiver calls; their observed RF addresses remain evidence. */
    private static void enrichResolvedCall(Connection connection, RadioSystemSchema.RadioSystem system,
        ReceiverActivityRecords.ResolvedLogicalCall call) throws SQLException
    {
        RadioSystemSchema.IdentityReference source = RadioSystemSchema.identityReference(connection, system,
            IDENTITY_KIND_RADIO, call.sourceRadioId(), call.p25SourceIdentity(), call.callStartEpochMilliseconds());
        if((source == null && call.durationMilliseconds() == null) || call.sourceCallReferences().isEmpty()) return;
        try(PreparedStatement statement = connection.prepareStatement("""
            UPDATE receiver_activity_event SET radio_system_id = ?,
                source_identity_summary_id = coalesce(?, source_identity_summary_id),
                duration_ms = coalesce(?, duration_ms)
            WHERE source_call_uuid = ? AND action_code = ?
              AND (radio_system_id IS NULL OR radio_system_id = ?)
              AND (radio_system_id IS NULL OR (? IS NOT NULL AND source_identity_summary_id IS NOT ?)
                OR (? IS NOT NULL AND duration_ms IS NOT ?))
            """))
        {
            for(String reference: call.sourceCallReferences())
            {
                statement.setLong(1, system.radioSystemId());
                setLong(statement, 2, source != null ? source.summaryId() : null);
                setLong(statement, 3, call.durationMilliseconds());
                statement.setString(4, reference);
                statement.setInt(5, actionCode(ReceiverActivityRecords.Action.CALL));
                statement.setLong(6, system.radioSystemId());
                setLong(statement, 7, source != null ? source.summaryId() : null);
                setLong(statement, 8, source != null ? source.summaryId() : null);
                setLong(statement, 9, call.durationMilliseconds());
                setLong(statement, 10, call.durationMilliseconds());
                statement.executeUpdate();
            }
        }
    }

    /** Completion annotates only its exact retained call and never creates or recounts Activity. */
    static boolean applyActivityCallTiming(Connection connection, ReceiverActivityRecords.ActivityCallTiming timing)
        throws SQLException
    {
        String reference = io.github.dsheirer.audio.call.SourceCallReference.fromToken(timing.activityCallToken());
        if(reference == null || timing.durationMilliseconds() == null) return false;
        try(PreparedStatement statement = connection.prepareStatement("""
            UPDATE receiver_activity_event SET duration_ms = ?
            WHERE source_call_uuid = ? AND action_code = ?
              AND channel_id = (SELECT id FROM receiver_channel WHERE configuration_id = ?)
              AND duration_ms IS NOT ?
            """))
        {
            statement.setLong(1, timing.durationMilliseconds());
            statement.setString(2, reference);
            statement.setInt(3, actionCode(ReceiverActivityRecords.Action.CALL));
            statement.setString(4, timing.configurationId());
            statement.setLong(5, timing.durationMilliseconds());
            return statement.executeUpdate() > 0;
        }
    }

    static boolean applyLogicalCallOutput(Connection connection, ReceiverActivityRecords.LogicalCallOutput output)
        throws SQLException
    {
        if(output == null)
        {
            return false;
        }

        ReceiverActivityRecords.ResolvedLogicalCall call = output.call();
        int protocol = TrunkedIdentityPolicy.protocolFamilyCode(call.protocol());
        RadioSystemSchema.RadioSystem radioSystem = resolveLogicalCallRadioSystem(connection, call, protocol);
        if(radioSystem == null)
        {
            return false;
        }

        int recorded = output.output() == ReceiverActivityRecords.CallOutput.RECORDED ? 1 : 0;
        int streamed = output.output() == ReceiverActivityRecords.CallOutput.STREAMED ? 1 : 0;
        long bucket = bucketStart(call.callStartEpochMilliseconds());
        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, call.configurationId());
        if(channel == null)
        {
            return false;
        }
        RadioSystemSchema.applyLogicalCallOutput(connection, radioSystem, output, recorded, streamed);
        upsertLogicalCallBucket(connection, radioSystem.radioSystemId(), bucket, 0, 0, recorded, streamed);
        upsertLogicalCallIdentities(connection, radioSystem, channel.channelId(), bucket, call, 0, 0, recorded,
            streamed, false, null);
        AliasActivityProjection.recordLogicalCallOutput(connection, output);
        return true;
    }

    private static RadioSystemSchema.RadioSystem resolveLogicalCallRadioSystem(
        Connection connection, ReceiverActivityRecords.ResolvedLogicalCall call, int protocol) throws SQLException
    {
        if(!TrunkedIdentityPolicy.isSupportedProtocol(protocol) ||
            call.configurationId() == null || call.configurationId().isBlank() ||
            !configurationAccepts(connection, call.configurationId(), RECEIVER_TRUNKED_SITE,
                protocolCode(call.protocol()), call.identityDomain()))
        {
            return null;
        }

        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(call), true);
        if(channelId <= 0)
        {
            return null;
        }
        return RadioSystemSchema.ensureReceiverRadioSystem(connection, channelId,
            call.callStartEpochMilliseconds(), call.identityDomain(), call.wacn(), call.systemId(),
            call.radioSystemKey());
    }

    private static void upsertLogicalCallBucket(Connection connection, long radioSystemId, long bucket, int calls,
                                                int encrypted, int recorded, int streamed) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO trunked_logical_call_bucket(
                radio_system_id, bucket_start_ms, logical_call_count, encrypted_logical_call_count,
                recorded_output_count, streamed_output_count
            ) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(radio_system_id, bucket_start_ms) DO UPDATE SET
                logical_call_count = trunked_logical_call_bucket.logical_call_count + excluded.logical_call_count,
                encrypted_logical_call_count = trunked_logical_call_bucket.encrypted_logical_call_count +
                    excluded.encrypted_logical_call_count,
                recorded_output_count = trunked_logical_call_bucket.recorded_output_count + excluded.recorded_output_count,
                streamed_output_count = trunked_logical_call_bucket.streamed_output_count + excluded.streamed_output_count
            """))
        {
            statement.setLong(1, radioSystemId);
            statement.setLong(2, bucket);
            statement.setInt(3, calls);
            statement.setInt(4, encrypted);
            statement.setInt(5, recorded);
            statement.setInt(6, streamed);
            statement.executeUpdate();
        }
    }

    private static void upsertLogicalCallIdentities(Connection connection,
                                                     RadioSystemSchema.RadioSystem radioSystem, long channelId,
                                                     long bucket,
                                                     ReceiverActivityRecords.ResolvedLogicalCall call, int calls,
                                                     int encrypted, int recorded, int streamed, boolean site,
                                                     Long learnedSiteId) throws SQLException
    {
        for(RadioSystemSchema.IdentityReference destination: RadioSystemSchema.destinationIdentityReferences(
            connection, radioSystem, call.destinationId() >= 0 ? Integer.toString(call.destinationId()) : null,
            call.destinationKind(), call.patchMemberTalkgroupIds(), call.p25TargetIdentity(),
            call.p25PatchMemberIdentities(), call.callStartEpochMilliseconds()))
        {
            upsertLogicalCallIdentity(connection, radioSystem.radioSystemId(), learnedSiteId, channelId, bucket,
                call.callStartEpochMilliseconds(), IDENTITY_ROLE_DESTINATION, destination, calls, encrypted,
                recorded, streamed, site, call.targetObservedWorkingId());
        }

        RadioSystemSchema.IdentityReference source = RadioSystemSchema.identityReference(connection, radioSystem,
            IDENTITY_KIND_RADIO, call.sourceRadioId(), call.p25SourceIdentity(),
            call.callStartEpochMilliseconds());
        if(source != null)
        {
            upsertLogicalCallIdentity(connection, radioSystem.radioSystemId(), learnedSiteId, channelId, bucket,
                call.callStartEpochMilliseconds(), IDENTITY_ROLE_SOURCE, source, calls, encrypted, recorded,
                streamed, site, call.sourceObservedWorkingId());
        }
    }

    private static void upsertP25SiteCallIdentities(Connection connection,
                                                    RadioSystemSchema.RadioSystem radioSystem, long channelId,
                                                    long learnedSiteId, long bucket, long observedAt,
                                                    ReceiverActivityRecords.P25SiteCallObservation observation,
                                                    int calls, int encrypted) throws SQLException
    {
        for(RadioSystemSchema.IdentityReference destination: RadioSystemSchema.destinationIdentityReferences(
            connection, radioSystem,
            observation.targetObservedLocalId() != null ? observation.targetObservedLocalId().toString() : null,
            observation.targetKind(), observation.patchMemberTalkgroupIds(), observation.p25TargetIdentity(),
            observation.p25PatchMemberIdentities(), observedAt))
        {
            upsertLogicalCallIdentity(connection, radioSystem.radioSystemId(), learnedSiteId, channelId, bucket,
                observedAt, IDENTITY_ROLE_DESTINATION, destination, calls, encrypted, 0, 0, true,
                observation.targetObservedWorkingId());
        }

        RadioSystemSchema.IdentityReference source = RadioSystemSchema.identityReference(connection, radioSystem,
            IDENTITY_KIND_RADIO, observation.sourceObservedLocalId(), observation.p25SourceIdentity(), observedAt);
        if(source != null)
        {
            upsertLogicalCallIdentity(connection, radioSystem.radioSystemId(), learnedSiteId, channelId, bucket,
                observedAt, IDENTITY_ROLE_SOURCE, source, calls, encrypted, 0, 0, true,
                observation.sourceObservedWorkingId());
        }
    }

    private static void upsertLogicalCallIdentity(Connection connection, long radioSystemId, Long learnedSiteId,
                                                   long channelId, long bucket, long observedAt, int role,
                                                   RadioSystemSchema.IdentityReference identity, int calls,
                                                   int encrypted, int recorded, int streamed, boolean site,
                                                   Integer observedWorkingId)
        throws SQLException
    {
        String sql = site ? """
            INSERT INTO p25_site_call_identity_bucket(
                radio_system_id, learned_site_id, channel_id, bucket_start_ms, identity_role_code,
                identity_kind_code, identity_summary_id, observed_local_id, observed_working_id, last_observed_at_ms,
                observed_call_count, encrypted_observed_call_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(radio_system_id, learned_site_id, bucket_start_ms, channel_id,
                identity_role_code, identity_summary_id)
            DO UPDATE SET
                observed_local_id = CASE
                    WHEN excluded.last_observed_at_ms > p25_site_call_identity_bucket.last_observed_at_ms OR
                         excluded.last_observed_at_ms = p25_site_call_identity_bucket.last_observed_at_ms AND
                         (excluded.observed_working_id IS NOT NULL AND
                              p25_site_call_identity_bucket.observed_working_id IS NULL OR
                          (excluded.observed_working_id IS NULL) =
                              (p25_site_call_identity_bucket.observed_working_id IS NULL) AND
                          excluded.observed_local_id < coalesce(
                              p25_site_call_identity_bucket.observed_local_id, 2147483647))
                    THEN excluded.observed_local_id
                    ELSE p25_site_call_identity_bucket.observed_local_id
                END,
                observed_working_id = CASE
                    WHEN excluded.last_observed_at_ms > p25_site_call_identity_bucket.last_observed_at_ms OR
                         excluded.last_observed_at_ms = p25_site_call_identity_bucket.last_observed_at_ms AND
                         (excluded.observed_working_id IS NOT NULL AND
                              p25_site_call_identity_bucket.observed_working_id IS NULL OR
                          (excluded.observed_working_id IS NULL) =
                              (p25_site_call_identity_bucket.observed_working_id IS NULL) AND
                          excluded.observed_local_id < coalesce(
                              p25_site_call_identity_bucket.observed_local_id, 2147483647))
                    THEN excluded.observed_working_id
                    ELSE p25_site_call_identity_bucket.observed_working_id
                END,
                last_observed_at_ms = max(p25_site_call_identity_bucket.last_observed_at_ms,
                    excluded.last_observed_at_ms),
                observed_call_count = p25_site_call_identity_bucket.observed_call_count + excluded.observed_call_count,
                encrypted_observed_call_count = p25_site_call_identity_bucket.encrypted_observed_call_count +
                    excluded.encrypted_observed_call_count
            """ : """
            INSERT INTO trunked_logical_call_identity_bucket(
                radio_system_id, bucket_start_ms, identity_role_code, identity_kind_code, identity_summary_id,
                logical_call_count, encrypted_logical_call_count, recorded_output_count, streamed_output_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(radio_system_id, bucket_start_ms, identity_role_code, identity_summary_id)
            DO UPDATE SET
                logical_call_count = trunked_logical_call_identity_bucket.logical_call_count + excluded.logical_call_count,
                encrypted_logical_call_count = trunked_logical_call_identity_bucket.encrypted_logical_call_count +
                    excluded.encrypted_logical_call_count,
                recorded_output_count = trunked_logical_call_identity_bucket.recorded_output_count + excluded.recorded_output_count,
                streamed_output_count = trunked_logical_call_identity_bucket.streamed_output_count + excluded.streamed_output_count
            """;
        try(PreparedStatement statement = connection.prepareStatement(sql))
        {
            int index = 1;
            statement.setLong(index++, radioSystemId);
            if(site)
            {
                statement.setLong(index++, learnedSiteId);
                statement.setLong(index++, channelId);
            }
            statement.setLong(index++, bucket);
            statement.setInt(index++, role);
            statement.setInt(index++, identity.kindCode());
            statement.setLong(index++, identity.summaryId());
            if(site)
            {
                setInteger(statement, index++, identity.observedLocalId());
                setInteger(statement, index++, observedWorkingId);
                statement.setLong(index++, observedAt);
            }
            statement.setInt(index++, calls);
            statement.setInt(index++, encrypted);
            if(!site)
            {
                statement.setInt(index++, recorded);
                statement.setInt(index, streamed);
            }
            statement.executeUpdate();
        }
    }

    private static long upsertLearnedP25Site(Connection connection, long radioSystemId,
                                             io.github.dsheirer.module.decode.p25.P25SiteIdentity site,
                                             long observedAt) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_learned_site(radio_system_id, rfss, site, first_seen_ms, last_seen_ms)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(radio_system_id, rfss, site) DO UPDATE SET
                first_seen_ms = min(p25_learned_site.first_seen_ms, excluded.first_seen_ms),
                last_seen_ms = max(p25_learned_site.last_seen_ms, excluded.last_seen_ms)
            RETURNING learned_site_id
            """))
        {
            statement.setLong(1, radioSystemId);
            statement.setInt(2, site.rfss());
            statement.setInt(3, site.site());
            statement.setLong(4, observedAt);
            statement.setLong(5, observedAt);
            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    return resultSet.getLong(1);
                }
            }
        }
        throw new SQLException("SQLite did not return a learned P25 site id");
    }

    private static void upsertP25SiteCallBucket(Connection connection, long radioSystemId, long learnedSiteId, long bucket,
                                                 int calls, int encrypted) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_call_bucket(
                radio_system_id, learned_site_id, bucket_start_ms, observed_call_count, encrypted_observed_call_count
            ) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(radio_system_id, learned_site_id, bucket_start_ms) DO UPDATE SET
                observed_call_count = p25_site_call_bucket.observed_call_count + excluded.observed_call_count,
                encrypted_observed_call_count = p25_site_call_bucket.encrypted_observed_call_count +
                    excluded.encrypted_observed_call_count
            """))
        {
            statement.setLong(1, radioSystemId);
            statement.setLong(2, learnedSiteId);
            statement.setLong(3, bucket);
            statement.setInt(4, calls);
            statement.setInt(5, encrypted);
            statement.executeUpdate();
        }
    }

    /**
     * Atomically enriches an already-counted DMR/NXDN trunked call without changing physical or action counts.
     */
    static boolean applyTrunkedCallAttribution(
        Connection connection, ReceiverActivityRecords.TrunkedCallAttribution attribution) throws SQLException
    {
        if(attribution == null || attribution.callStartEpochMilliseconds() <= 0 ||
            (!attribution.destinationBecameKnown() && !attribution.sourceBecameKnown() &&
                !attribution.encryptionStateChanged() && !attribution.hasEncryptionDetails()))
        {
            return false;
        }

        int attributedProtocol = protocolCode(attribution.protocol());
        boolean supportsLateAttribution = attributedProtocol == TrunkedIdentityPolicy.PROTOCOL_DMR ||
            attributedProtocol == TrunkedIdentityPolicy.PROTOCOL_NXDN;
        if(!supportsLateAttribution ||
            !configurationAccepts(connection, attribution.configurationId(), RECEIVER_TRUNKED_SITE,
            attributedProtocol, attribution.identityDomain()))
        {
            return false;
        }

        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, attribution.configurationId());

        if(channel == null || channel.kindCode() != RECEIVER_TRUNKED_SITE)
        {
            return false;
        }

        boolean hasCapturedSystem = attribution.radioSystemKey() != null;
        if(!hasCapturedSystem &&
            attribution.callStartEpochMilliseconds() < channel.firstSeenEpochMilliseconds())
        {
            return false;
        }

        int protocol = TrunkedIdentityPolicy.protocolFamilyCode(channel.protocolCode());

        if(!TrunkedIdentityPolicy.isSupportedProtocol(protocol))
        {
            return false;
        }

        //Late receiver-leg attribution may enrich retained detail and directory metadata, but the final global
        //logical call owns every call, encryption and output counter.
        if(!hasCapturedSystem &&
            !RadioSystemSchema.isAttributionCompatible(connection, channel.channelId(), attribution))
        {
            return false;
        }

        RadioSystemSchema.RadioSystem radioSystem = RadioSystemSchema.ensureRadioSystem(connection,
            channel.channelId(), attribution.callStartEpochMilliseconds(), attribution.identityDomain(), null, null,
            attribution.radioSystemKey());
        if(radioSystem != null && attribution.callStartEpochMilliseconds() >= radioSystem.firstSeenEpochMilliseconds())
        {
            RadioSystemSchema.applyAttribution(connection, radioSystem, attribution);
            enrichDetailedTrunkedCall(connection, channel.channelId(), radioSystem, attribution);
            AliasActivityProjection.recordTrunkedAttribution(connection, attribution);
        }
        return true;
    }

    /**
     * Updates the optional detailed row for the already-counted call.  The physical call and every compact summary
     * remain unchanged; this only fills facts that were not present on the first grant.
     */
    private static void enrichDetailedTrunkedCall(Connection connection, long channelId,
                                                   RadioSystemSchema.RadioSystem radioSystem,
                                                   ReceiverActivityRecords.TrunkedCallAttribution attribution)
        throws SQLException
    {
        Long activityId = findDetailedTrunkedCallId(connection, channelId, attribution);

        if(activityId == null)
        {
            return;
        }

        RadioSystemSchema.IdentityReference source = RadioSystemSchema.identityReference(connection, radioSystem,
            IDENTITY_KIND_RADIO, attribution.sourceRadioId(), ReceiverActivityRecords.P25Identity.UNKNOWN,
            attribution.callStartEpochMilliseconds());
        List<RadioSystemSchema.IdentityReference> destinations = RadioSystemSchema.destinationIdentityReferences(
            connection, radioSystem, attribution.destinationId() >= 0 ? Integer.toString(attribution.destinationId()) : null,
            attribution.destinationKind(), attribution.patchMemberTalkgroupIds(),
            ReceiverActivityRecords.P25Identity.UNKNOWN, List.of(), attribution.callStartEpochMilliseconds());
        RadioSystemSchema.IdentityReference target = destinations.isEmpty() ? null : destinations.get(0);
        boolean sourceKnown = source != null && attribution.sourceBecameKnown();
        boolean destinationKnown = target != null && attribution.destinationBecameKnown();

        try(PreparedStatement statement = connection.prepareStatement("""
            UPDATE receiver_activity_event
            SET radio_system_id = coalesce(radio_system_id, ?),
                source_observed_local_id = CASE
                    WHEN ? = 1 THEN ?
                    ELSE source_observed_local_id
                END,
                target_observed_local_id = CASE
                    WHEN ? = 1 THEN ?
                    ELSE target_observed_local_id
                END,
                target_kind_code = CASE
                    WHEN ? = 1 AND target_kind_code IS NULL THEN ?
                    ELSE target_kind_code
                END,
                source_identity_summary_id = CASE WHEN ? = 1 THEN ? ELSE source_identity_summary_id END,
                target_identity_summary_id = CASE WHEN ? = 1 THEN ? ELSE target_identity_summary_id END,
                encryption_state = ?,
                encryption_algorithm_id = ?,
                encryption_key_id = ?
            WHERE id = ? AND (radio_system_id IS NULL OR radio_system_id = ?)
            """))
        {
            statement.setLong(1, radioSystem.radioSystemId());
            statement.setInt(2, sourceKnown ? 1 : 0);
            setInteger(statement, 3, sourceKnown ? source.observedLocalId() : null);
            statement.setInt(4, destinationKnown ? 1 : 0);
            setInteger(statement, 5, destinationKnown ? target.observedLocalId() : null);
            statement.setInt(6, destinationKnown ? 1 : 0);
            setInteger(statement, 7, destinationKnown ? targetKindCode(attribution.destinationKind()) : null);
            statement.setInt(8, sourceKnown ? 1 : 0);
            setLong(statement, 9, sourceKnown ? source.summaryId() : null);
            statement.setInt(10, destinationKnown ? 1 : 0);
            setLong(statement, 11, destinationKnown ? target.summaryId() : null);
            statement.setInt(12, attribution.encryptionState().code());
            setInteger(statement, 13, attribution.encryptionAlgorithmId());
            setInteger(statement, 14, attribution.encryptionKeyId());
            statement.setLong(15, activityId);
            statement.setLong(16, radioSystem.radioSystemId());
            int updated = statement.executeUpdate();
            if(updated == 0)
            {
                return;
            }
        }

        insertActivityEventIdentityMembers(connection, activityId, channelId, radioSystem, destinations,
            target != null ? target.summaryId() : null);
    }

    /**
     * Finds the retained detail row for a one-time trunked call observation.  Frequency is used when the attribution
     * contains it, and timeslot is matched null-safely so simultaneous DMR slots cannot update each other.
     */
    private static Long findDetailedTrunkedCallId(Connection connection, long channelId,
                                                   ReceiverActivityRecords.TrunkedCallAttribution attribution)
        throws SQLException
    {
        if(attribution.frequencyHertz() != null && attribution.frequencyHertz() > 0)
        {
            Long exactMatch = findDetailedTrunkedCallId(connection, channelId, attribution, """
                frequency_hz = ?
                """, attribution.frequencyHertz(), 1, false);

            if(exactMatch != null)
            {
                return exactMatch;
            }

            return findDetailedTrunkedCallId(connection, channelId, attribution, """
                (frequency_hz IS NULL OR frequency_hz <= 0)
                """, null, 0, true);
        }

        return findDetailedTrunkedCallId(connection, channelId, attribution, """
            (? IS NULL OR frequency_hz = ?)
            """, attribution.frequencyHertz(), 2, false);
    }

    private static Long findDetailedTrunkedCallId(
        Connection connection, long channelId, ReceiverActivityRecords.TrunkedCallAttribution attribution,
        String frequencyPredicate, Long frequency, int frequencyParameterCount, boolean requireUnique)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT id
            FROM receiver_activity_event
            WHERE channel_id = ? AND observed_at_ms = ? AND action_code = ?
              AND %s
              AND ((? IS NULL AND timeslot IS NULL) OR timeslot = ?)
            ORDER BY id DESC
            LIMIT %d
            """.formatted(frequencyPredicate.strip(), requireUnique ? 2 : 1)))
        {
            int index = 1;
            statement.setLong(index++, channelId);
            statement.setLong(index++, attribution.callStartEpochMilliseconds());
            statement.setInt(index++, actionCode(ReceiverActivityRecords.Action.CALL));

            for(int x = 0; x < frequencyParameterCount; x++)
            {
                setLong(statement, index++, frequency);
            }

            setInteger(statement, index++, attribution.timeslot());
            setInteger(statement, index, attribution.timeslot());

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(!resultSet.next())
                {
                    return null;
                }

                long activityId = resultSet.getLong(1);
                return requireUnique && resultSet.next() ? null : activityId;
            }
        }
    }

    /**
     * Aggregates one exactly-once completed DMR conventional call without retaining optional detailed event history.
     */
    static Long recordDmrConventionalCall(Connection connection, ReceiverActivityRecords.DmrConventionalCall call)
        throws SQLException
    {
        return recordDmrConventionalCall(connection, call, false);
    }

    /**
     * Aggregates one exactly-once completed DMR conventional call into the shared conventional channel totals and
     * compact DMR identity summaries, and optionally retains one detailed event row. The event row is inserted
     * directly so the summaries are not counted a second time through {@link #recordActivity}.
     */
    static Long recordDmrConventionalCall(Connection connection, ReceiverActivityRecords.DmrConventionalCall call,
                                          boolean detailedEventHistoryEnabled) throws SQLException
    {
        if(call == null)
        {
            return null;
        }

        DmrActivitySchema.validateCompletedCall(call);
        if(!configurationAccepts(connection, call.configurationId(), RECEIVER_CONVENTIONAL_DMR,
            PROTOCOL_DMR, TrunkedIdentityDomain.STANDARD))
        {
            return null;
        }
        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(call), false);

        if(!matchesReceiverChannel(selectReceiverChannelIdentity(connection, call.configurationId()),
            RECEIVER_CONVENTIONAL_DMR, TrunkedIdentityPolicy.PROTOCOL_DMR))
        {
            return null;
        }

        String targetId = call.targetKind() == ReceiverActivityRecords.DmrTargetKind.GROUP &&
            call.talkgroupId() != null ? call.talkgroupId().toString() :
            call.targetKind() == ReceiverActivityRecords.DmrTargetKind.PRIVATE &&
                call.targetRadioId() != null ? call.targetRadioId().toString() : null;
        String targetKind = call.targetKind() == ReceiverActivityRecords.DmrTargetKind.GROUP ? Form.TALKGROUP.name() :
            call.targetKind() == ReceiverActivityRecords.DmrTargetKind.PRIVATE ? Form.RADIO.name() : null;
        String eventType = call.targetKind() == ReceiverActivityRecords.DmrTargetKind.GROUP ?
            (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_GROUP_ENCRYPTED.name() : DecodeEventType.CALL_GROUP.name()) :
            call.targetKind() == ReceiverActivityRecords.DmrTargetKind.PRIVATE ?
                (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED.name() :
                    DecodeEventType.CALL_UNIT_TO_UNIT.name()) :
                (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_ENCRYPTED.name() : DecodeEventType.CALL.name());
        ReceiverActivityRecords.ActivityEvent activity = new ReceiverActivityRecords.ActivityEvent(
            call.callStartEpochMilliseconds(), call.configurationId(),
            ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_DMR, "DMR", ReceiverActivityRecords.Action.CALL,
            eventType, call.sourceRadioId() != null ? call.sourceRadioId().toString() : null, targetId, targetKind,
            List.of(), call.frequencyHertz(), null, call.timeslot(), call.encryptionState(), null, null, null, null, null,
            null, null, null, true, null, null, TrunkedIdentityDomain.STANDARD,
            ReceiverActivityRecords.P25Identity.UNKNOWN, ReceiverActivityRecords.P25Identity.UNKNOWN, List.of(),
            null, null, null, null, null, call.activityCallToken())
                .withDurationMilliseconds(call.callEndEpochMilliseconds() - call.callStartEpochMilliseconds());
        upsertConventionalSummary(connection, activity, channelId);
        upsertCallIdentityBuckets(connection, activity, channelId);
        DmrActivitySchema.recordCompletedCall(connection, channelId, call);
        AliasActivityProjection.recordDmrConventionalCall(connection, call);
        return detailedEventHistoryEnabled ? insertReceiverActivityEvent(connection, activity, channelId, null) : null;
    }

    static Long recordNxdnConventionalCall(Connection connection,
                                           ReceiverActivityRecords.NxdnConventionalCall call,
                                           boolean detailedEventHistoryEnabled) throws SQLException
    {
        if(call == null)
        {
            return null;
        }

        validateNxdnConventionalCall(call);
        if(!configurationAccepts(connection, call.configurationId(), RECEIVER_CONVENTIONAL_NXDN,
            PROTOCOL_NXDN, call.identityDomain()))
        {
            return null;
        }
        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(call), false);

        if(!matchesReceiverChannel(selectReceiverChannelIdentity(connection, call.configurationId()),
            RECEIVER_CONVENTIONAL_NXDN, TrunkedIdentityPolicy.PROTOCOL_NXDN))
        {
            return null;
        }

        boolean groupTarget = call.targetKind() == ReceiverActivityRecords.NxdnTargetKind.GROUP &&
            call.talkgroupId() != null;
        boolean privateTarget = call.targetKind() == ReceiverActivityRecords.NxdnTargetKind.PRIVATE &&
            call.targetRadioId() != null;
        String targetId = groupTarget ? value(call.talkgroupId()) : privateTarget ? value(call.targetRadioId()) : null;
        String targetKind = groupTarget ? Form.TALKGROUP.name() : privateTarget ? Form.RADIO.name() : null;
        String eventType = groupTarget ?
            (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_GROUP_ENCRYPTED.name() : DecodeEventType.CALL_GROUP.name()) :
            privateTarget ?
                (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED.name() :
                    DecodeEventType.CALL_UNIT_TO_UNIT.name()) :
                (call.encryptionState().isEncrypted() ? DecodeEventType.CALL_ENCRYPTED.name() : DecodeEventType.CALL.name());
        ReceiverActivityRecords.ActivityEvent activity = new ReceiverActivityRecords.ActivityEvent(
            call.callStartEpochMilliseconds(), call.configurationId(),
            ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_NXDN, "NXDN", ReceiverActivityRecords.Action.CALL,
            eventType, value(call.sourceRadioId()), targetId, targetKind, List.of(), call.frequencyHertz(), null, null,
            call.encryptionState(), null, null, null, null, null, null, null, null, true, null, null,
            call.identityDomain(), ReceiverActivityRecords.P25Identity.UNKNOWN,
            ReceiverActivityRecords.P25Identity.UNKNOWN, List.of(), null, null, null, null, null, call.activityCallToken())
                .withDurationMilliseconds(call.callEndEpochMilliseconds() - call.callStartEpochMilliseconds());
        upsertConventionalSummary(connection, activity, channelId);
        upsertCallIdentityBuckets(connection, activity, channelId);
        AliasActivityProjection.recordNxdnConventionalCall(connection, call);
        return detailedEventHistoryEnabled ? insertReceiverActivityEvent(connection, activity, channelId, null) : null;
    }

    private static void validateNxdnConventionalCall(ReceiverActivityRecords.NxdnConventionalCall call)
        throws SQLException
    {
        if(call.callStartEpochMilliseconds() <= 0 ||
            call.callEndEpochMilliseconds() < call.callStartEpochMilliseconds() ||
            call.configurationId() == null || call.configurationId().isBlank() || call.frequencyHertz() <= 0 ||
            call.targetKind() == null || !validNxdnId(call.sourceRadioId()) ||
            !validNxdnTalkgroupId(call.talkgroupId()) || !validNxdnId(call.targetRadioId()))
        {
            throw new SQLException("Invalid completed conventional NXDN call");
        }

        if(call.targetKind() == ReceiverActivityRecords.NxdnTargetKind.GROUP && call.targetRadioId() != null ||
            call.targetKind() == ReceiverActivityRecords.NxdnTargetKind.PRIVATE && call.talkgroupId() != null ||
            call.targetKind() == ReceiverActivityRecords.NxdnTargetKind.UNKNOWN &&
                (call.talkgroupId() != null || call.targetRadioId() != null))
        {
            throw new SQLException("NXDN target identity does not match the call type");
        }
    }

    private static boolean validNxdnId(Integer identifier)
    {
        return identifier == null || identifier > 0 && identifier <= 0xFFFF;
    }

    private static boolean validNxdnTalkgroupId(Integer identifier)
    {
        return identifier == null || identifier >= 0 && identifier <= 0xFFFF;
    }

    private static String value(Integer identifier)
    {
        return identifier != null ? identifier.toString() : null;
    }

    static void updateTalkerAlias(Connection connection, ReceiverActivityRecords.TalkerAliasUpdate update)
        throws SQLException
    {
        if(update == null || !configurationAccepts(connection, update.configurationId(), RECEIVER_TRUNKED_SITE,
            protocolCode(update.protocol()), update.identityDomain()))
        {
            return;
        }

        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, update.configurationId());

        if(channel != null && channel.kindCode() == RECEIVER_TRUNKED_SITE &&
            update.callStartEpochMilliseconds() >= channel.firstSeenEpochMilliseconds())
        {
            RadioSystemSchema.updateTalkerAlias(connection, channel.channelId(), update.radioId(),
                update.p25RadioIdentity(), update.talkerAlias(), update.observedAtEpochMilliseconds(),
                update.callStartEpochMilliseconds(), update.identityDomain(), update.wacn(), update.systemId(),
                update.radioSystemKey());
        }
    }

    static void insertSite(Connection connection, ReceiverActivityRecords.SiteSnapshot snapshot) throws SQLException
    {
        if(snapshot == null || snapshot.configurationId() == null || snapshot.configurationId().isBlank())
        {
            return;
        }

        if(!configurationAccepts(connection, snapshot.configurationId(), RECEIVER_TRUNKED_SITE,
            protocolCode(snapshot.protocol()), TrunkedIdentityDomain.STANDARD))
        {
            return;
        }

        boolean incomingCompleteIdentity = snapshot.wacn() != null && snapshot.systemId() != null &&
            snapshot.rfss() != null && snapshot.site() != null;
        boolean incomingVerifiedIdentity = incomingCompleteIdentity &&
            SiteMetadataEvent.isAdvertisedControlChannel(snapshot.channels(), snapshot.sourceFrequencyHertz());
        P25SiteIdentity verifiedIdentity = null;

        if(incomingCompleteIdentity && !incomingVerifiedIdentity)
        {
            //A complete tuple without proof that this receiver is tuned to one of that site's advertised control
            //channels can be a stale snapshot from a prior tuning epoch. Do not let it create any derived state.
            return;
        }

        if(incomingVerifiedIdentity)
        {
            try
            {
                verifiedIdentity = new P25SiteIdentity(snapshot.wacn(), snapshot.systemId(), snapshot.rfss(),
                    snapshot.site());
            }
            catch(IllegalArgumentException exception)
            {
                return;
            }
        }

        P25SiteIdentity configuredIdentity = configuredP25SiteIdentity(connection, snapshot.configurationId());
        if(configuredIdentity != null &&
            (knownComponentChanged(configuredIdentity.wacn(), snapshot.wacn()) ||
                knownComponentChanged(configuredIdentity.system(), snapshot.systemId()) ||
                knownComponentChanged(configuredIdentity.rfss(), snapshot.rfss()) ||
                knownComponentChanged(configuredIdentity.site(), snapshot.site())))
        {
            return;
        }

        ReceiverChannelState previousChannel = receiverChannelState(connection, snapshot.configurationId());
        SiteSnapshotState previous = previousChannel != null ?
            siteSnapshotState(connection, previousChannel.channelId()) : null;
        if(previous != null && snapshot.observedAtEpochMilliseconds() < previous.lastSeenEpochMilliseconds())
        {
            return;
        }

        boolean previousCompleteIdentity = hasCompleteP25SiteIdentity(previousChannel, previous);
        boolean configuredBindingChanged = configuredIdentity != null && previousCompleteIdentity &&
            !sameP25SiteIdentity(configuredIdentity, previousChannel, previous);

        if(configuredBindingChanged && !incomingVerifiedIdentity)
        {
            //A saved binding can deliberately replace a learned binding, but only the next complete, verified
            //snapshot for the configured site may perform that reset.
            return;
        }

        //Without a complete configured override, a saved P25 receiver remains bound to the first complete site it
        //verified. Later partial or complete observations that contradict a known component belong elsewhere.
        if(previousCompleteIdentity && !configuredBindingChanged &&
            (knownComponentChanged(previousChannel.p25Wacn(), snapshot.wacn()) ||
                knownComponentChanged(previousChannel.p25SystemId(), snapshot.systemId()) ||
                knownComponentChanged(previous.rfss(), snapshot.rfss()) ||
                knownComponentChanged(previous.site(), snapshot.site())))
        {
            return;
        }

        boolean nativeComponentChanged = previousChannel != null &&
            (previousChannel.p25Wacn() != null && snapshot.wacn() != null &&
                !previousChannel.p25Wacn().equals(snapshot.wacn()) ||
             previousChannel.p25SystemId() != null && snapshot.systemId() != null &&
                !previousChannel.p25SystemId().equals(snapshot.systemId()));
        if(nativeComponentChanged && previousChannel.radioSystemAssignedAtEpochMilliseconds() != null &&
            snapshot.observedAtEpochMilliseconds() <= previousChannel.radioSystemAssignedAtEpochMilliseconds())
        {
            return;
        }
        boolean generationChanged = configuredBindingChanged || previousChannel != null &&
            (previousChannel.kindCode() != RECEIVER_TRUNKED_SITE ||
             TrunkedIdentityPolicy.protocolFamilyCode(previousChannel.protocolCode()) !=
                 TrunkedIdentityPolicy.PROTOCOL_P25 || nativeComponentChanged);
        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(snapshot), true);
        if(channelId <= 0)
        {
            return;
        }
        previous = siteSnapshotState(connection, channelId);
        boolean siteChanged = previous != null &&
            (knownComponentChanged(previous.rfss(), snapshot.rfss()) ||
                knownComponentChanged(previous.site(), snapshot.site()));
        generationChanged |= siteChanged;

        if(generationChanged)
        {
            clearP25SiteProjection(connection, channelId);
            RadioSystemSchema.clearReceiverChannelPresence(connection, channelId);
            if(siteChanged && !nativeComponentChanged && previousChannel != null &&
                previousChannel.radioSystemId() != null)
            {
                RadioSystemSchema.advanceReceiverChannelGeneration(connection, channelId,
                    snapshot.observedAtEpochMilliseconds());
            }
            previous = null;

            if(snapshot.wacn() == null || snapshot.systemId() == null)
            {
                //A newer site generation without a complete native identity must not borrow the old system.
                //Detach it now; later detailed events remain channel-owned until a complete WACN + System ID arrives.
                RadioSystemSchema.clearReceiverChannelGeneration(connection, channelId,
                    snapshot.observedAtEpochMilliseconds());
                return;
            }
        }

        if((snapshot.wacn() == null || snapshot.systemId() == null) &&
            (previousChannel == null || previousChannel.radioSystemId() == null))
        {
            //Keep advancing the detached generation watermark on each newer partial snapshot. Otherwise a delayed
            //complete observation from the old system could fall between two partial snapshots and reattach it.
            RadioSystemSchema.clearReceiverChannelGeneration(connection, channelId,
                snapshot.observedAtEpochMilliseconds());
            return;
        }

        Map<String,SiteChannelEvidence> channels = mergeSiteChannels(snapshot);
        boolean changed = previous == null || generationChanged ||
            !java.util.Objects.equals(snapshot.snapshotHash(), previous.snapshotHash());

        TrunkedSiteSchema.clearChannelStats(connection, snapshot.configurationId());
        RadioSystemSchema.RadioSystem radioSystem = verifiedIdentity != null ?
            RadioSystemSchema.ensureVerifiedP25SiteRadioSystem(connection, channelId,
                snapshot.observedAtEpochMilliseconds(), verifiedIdentity) :
            RadioSystemSchema.ensureRadioSystem(connection, channelId, snapshot.observedAtEpochMilliseconds(),
                TrunkedIdentityDomain.STANDARD, snapshot.wacn(), snapshot.systemId());
        if(radioSystem == null)
        {
            return;
        }
        if(!RadioSystemSchema.isCurrentRadioSystem(connection, channelId, radioSystem.radioSystemId(),
            snapshot.observedAtEpochMilliseconds()))
        {
            //ensureRadioSystem deliberately returns the historical native system for delayed completed calls.
            //A site snapshot is current-state evidence and must never reuse that historical-only result.
            return;
        }
        upsertSiteSnapshot(connection, snapshot, channelId, previousCompleteIdentity || incomingVerifiedIdentity);
        upsertBsi(connection, channelId, snapshot);

        if(changed)
        {
            upsertSiteChannelSummaries(connection, snapshot, channelId, channels);
            upsertSiteFrequencyBandSummaries(connection, snapshot, channelId);
            upsertForeignSystemBandSummaries(connection, snapshot, channelId);
            upsertSiteNeighborSummaries(connection, snapshot, channelId);
            upsertSitePatchSummaries(connection, snapshot, channelId);
            replaceCurrentSiteFacts(connection, snapshot, channelId, channels);
        }
        else
        {
            confirmCurrentSiteFacts(connection, snapshot, channelId);
        }
    }

    /** Missing site components are ordinary partial evidence; only contradictory known values start a generation. */
    private static boolean knownComponentChanged(Integer previous, Integer observed)
    {
        return previous != null && observed != null && !previous.equals(observed);
    }

    private static boolean hasCompleteP25SiteIdentity(ReceiverChannelState channel, SiteSnapshotState site)
    {
        return channel != null && site != null && channel.p25Wacn() != null && channel.p25SystemId() != null &&
            site.rfss() != null && site.site() != null;
    }

    private static boolean sameP25SiteIdentity(P25SiteIdentity configured, ReceiverChannelState channel,
                                               SiteSnapshotState site)
    {
        return configured != null && hasCompleteP25SiteIdentity(channel, site) &&
            configured.wacn() == channel.p25Wacn() && configured.system() == channel.p25SystemId() &&
            configured.rfss() == site.rfss() && configured.site() == site.site();
    }

    /** Reads the JSON-authoritative P25 binding without adding a second persisted representation. */
    private static P25SiteIdentity configuredP25SiteIdentity(Connection connection, String configurationId)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT
                CASE WHEN json_type(config_json, '$.p25SiteIdentity.wacn')='integer'
                     THEN json_extract(config_json, '$.p25SiteIdentity.wacn') END AS wacn,
                CASE WHEN json_type(config_json, '$.p25SiteIdentity.system')='integer'
                     THEN json_extract(config_json, '$.p25SiteIdentity.system') END AS system_id,
                CASE WHEN json_type(config_json, '$.p25SiteIdentity.rfss')='integer'
                     THEN json_extract(config_json, '$.p25SiteIdentity.rfss') END AS rfss,
                CASE WHEN json_type(config_json, '$.p25SiteIdentity.site')='integer'
                     THEN json_extract(config_json, '$.p25SiteIdentity.site') END AS site
            FROM configuration_channel
            WHERE configuration_id=? AND channel_kind='TRUNKED'
              AND decoder_type IN ('P25_PHASE1', 'P25_PHASE2')
            """))
        {
            statement.setString(1, configurationId);
            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    Integer wacn = nullableInteger(resultSet, "wacn");
                    Integer system = nullableInteger(resultSet, "system_id");
                    Integer rfss = nullableInteger(resultSet, "rfss");
                    Integer site = nullableInteger(resultSet, "site");

                    if(wacn != null && system != null && rfss != null && site != null)
                    {
                        try
                        {
                            return new P25SiteIdentity(wacn, system, rfss, site);
                        }
                        catch(IllegalArgumentException ignored)
                        {
                            return null;
                        }
                    }
                }
            }
        }

        return null;
    }

    /**
     * Rejects a delayed DMR/NXDN site snapshot when a newer observation already established the receiver's current
     * classification.
     */
    static boolean isAuthoritativeTrunkedSiteSnapshot(Connection connection, TrunkedSiteSchema.Snapshot snapshot)
        throws SQLException
    {
        if(snapshot == null || snapshot.configurationId() == null || snapshot.configurationId().isBlank())
        {
            return false;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT site.last_seen_ms, system.system_key
            FROM receiver_channel channel
            LEFT JOIN trunked_site_snapshot site ON site.channel_id = channel.id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            WHERE channel.configuration_id = ?
            """))
        {
            statement.setString(1, snapshot.configurationId());
            try(ResultSet resultSet = statement.executeQuery())
            {
                if(!resultSet.next() || resultSet.getObject(1) == null)
                {
                    return true;
                }

                long currentTimestamp = resultSet.getLong(1);
                if(snapshot.observedAtEpochMilliseconds() != currentTimestamp)
                {
                    return snapshot.observedAtEpochMilliseconds() > currentTimestamp;
                }

                String currentSystemKey = resultSet.getString(2);
                if(TrunkedSiteSchema.isGenerationChange(connection, snapshot))
                {
                    return false;
                }
                TrunkedIdentityDomain identityDomain = trunkedSiteIdentityDomain(snapshot);
                String nativeSystemKey = RadioSystemSchema.nativeTrunkedSiteSystemKey(snapshot.protocolCode(),
                    identityDomain, snapshot.variantCode(), snapshot.modelCode(), snapshot.networkId(),
                    snapshot.locationCategoryCode(), snapshot.systemId());
                String proposedSystemKey = nativeSystemKey;
                if(proposedSystemKey == null && !RadioSystemSchema.supportsNativeTrunkedSiteIdentity(
                    snapshot.protocolCode(), identityDomain, snapshot.variantCode()))
                {
                    proposedSystemKey = RadioSystemKey.channelScoped(
                        snapshot.protocolCode() == TrunkedSiteSchema.PROTOCOL_DMR ? Protocol.DMR : Protocol.NXDN,
                        identityDomain, snapshot.configurationId());
                }

                //Equal-time evidence may enrich one generation, but it cannot choose a different system. This gate
                //runs before both assignment and site upsert so the two projections cannot disagree.
                return currentSystemKey == null || proposedSystemKey != null &&
                    proposedSystemKey.equals(currentSystemKey);
            }
        }
    }

    /**
     * Establishes the receiver-owned radio system for a decoded DMR/NXDN site even before its first call.
     */
    static boolean ensureTrunkedSiteRadioSystem(Connection connection, TrunkedSiteSchema.Snapshot snapshot)
        throws SQLException
    {
        if(snapshot == null || snapshot.configurationId() == null || snapshot.configurationId().isBlank() ||
            (snapshot.protocolCode() != TrunkedSiteSchema.PROTOCOL_DMR &&
                snapshot.protocolCode() != TrunkedSiteSchema.PROTOCOL_NXDN))
        {
            return false;
        }

        if(!isAuthoritativeTrunkedSiteSnapshot(connection, snapshot))
        {
            return false;
        }

        TrunkedIdentityDomain identityDomain = trunkedSiteIdentityDomain(snapshot);
        if(!configurationAccepts(connection, snapshot.configurationId(), RECEIVER_TRUNKED_SITE,
            snapshot.protocolCode(), identityDomain))
        {
            return false;
        }

        long channelId = upsertReceiverChannel(connection, ReceiverChannelMetadata.from(snapshot), true);
        if(channelId <= 0)
        {
            return false;
        }

        boolean generationChanged = TrunkedSiteSchema.isGenerationChange(connection, snapshot);
        if(generationChanged)
        {
            RadioSystemSchema.clearReceiverChannelPresence(connection, channelId);

            if(RadioSystemSchema.supportsNativeTrunkedSiteIdentity(snapshot.protocolCode(), identityDomain,
                snapshot.variantCode()) && RadioSystemSchema.nativeTrunkedSiteSystemKey(snapshot.protocolCode(),
                identityDomain, snapshot.variantCode(), snapshot.modelCode(), snapshot.networkId(),
                snapshot.locationCategoryCode(), snapshot.systemId()) == null)
            {
                //A positively new native generation cannot borrow the old system while its identity tuple is
                //incomplete. Keep advancing a detached watermark until a complete tuple arrives.
                RadioSystemSchema.clearReceiverChannelGeneration(connection, channelId,
                    snapshot.observedAtEpochMilliseconds());
                return false;
            }
        }

        ReceiverChannelIdentity channel = selectReceiverChannelIdentity(connection, snapshot.configurationId());

        if(!matchesReceiverChannel(channel, RECEIVER_TRUNKED_SITE,
            TrunkedIdentityPolicy.protocolFamilyCode(snapshot.protocolCode())))
        {
            return false;
        }

        boolean supportedNativeVariant = RadioSystemSchema.supportsNativeTrunkedSiteIdentity(
            snapshot.protocolCode(), identityDomain, snapshot.variantCode());
        boolean completeNativeIdentity = RadioSystemSchema.nativeTrunkedSiteSystemKey(snapshot.protocolCode(),
            identityDomain, snapshot.variantCode(), snapshot.modelCode(), snapshot.networkId(),
            snapshot.locationCategoryCode(), snapshot.systemId()) != null;
        if(supportedNativeVariant && !completeNativeIdentity && channel.radioSystemId() == null &&
            channel.radioSystemAssignedAtEpochMilliseconds() != null)
        {
            //Once a newer native generation has detached this receiver, repeated partial evidence must not create
            //and attach a channel fallback. Advance the monotonic watermark until the complete tuple arrives.
            RadioSystemSchema.clearReceiverChannelGeneration(connection, channelId,
                snapshot.observedAtEpochMilliseconds());
            return false;
        }

        clearP25SiteProjection(connection, channelId);

        RadioSystemSchema.RadioSystem radioSystem = RadioSystemSchema.ensureTrunkedSiteRadioSystem(connection, channelId,
            snapshot.observedAtEpochMilliseconds(), identityDomain, snapshot.variantCode(), snapshot.modelCode(),
            snapshot.networkId(), snapshot.locationCategoryCode(), snapshot.systemId());

        if(radioSystem == null || !RadioSystemSchema.isCurrentRadioSystem(connection, channelId,
            radioSystem.radioSystemId(), snapshot.observedAtEpochMilliseconds()))
        {
            //A delayed complete snapshot may resolve its historical native system for aggregate attribution, but it
            //must not repopulate the saved channel's current site projection.
            return false;
        }

        if(generationChanged)
        {
            RadioSystemSchema.advanceReceiverChannelGeneration(connection, channelId,
                snapshot.observedAtEpochMilliseconds());
        }

        return true;
    }

    private static TrunkedIdentityDomain trunkedSiteIdentityDomain(TrunkedSiteSchema.Snapshot snapshot)
    {
        return snapshot.protocolCode() == TrunkedSiteSchema.PROTOCOL_NXDN &&
            (snapshot.variantCode() == 2 || snapshot.locationCategoryCode() == 4) ?
            TrunkedIdentityDomain.NXDN_TYPE_D :
            snapshot.protocolCode() == TrunkedSiteSchema.PROTOCOL_NXDN ?
                TrunkedIdentityDomain.NXDN_TYPE_C : TrunkedIdentityDomain.STANDARD;
    }

    static void insertControlChannelQuality(Connection connection,
                                            ReceiverActivityRecords.ControlChannelQuality quality) throws SQLException
    {
        if(quality == null || !configurationAccepts(connection, quality.configurationId(), RECEIVER_TRUNKED_SITE,
            protocolCode(quality.protocol()), quality.identityDomain()))
        {
            return;
        }
        long channelId = ensureControlChannelQualityChannel(connection, quality);
        if(channelId <= 0)
        {
            return;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO trunked_control_channel_quality (
                channel_id, frequency_hz, bucket_start_ms, observed_at_ms, signal_dbfs, average_signal_dbfs,
                minimum_signal_dbfs, maximum_signal_dbfs, decode_health_pct, valid_frames, invalid_frames,
                corrected_bits, sync_loss_bits, dropped_bits, last_valid_decode_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(channel_id, frequency_hz, bucket_start_ms) DO UPDATE SET
                observed_at_ms = excluded.observed_at_ms,
                signal_dbfs = excluded.signal_dbfs,
                average_signal_dbfs = excluded.average_signal_dbfs,
                minimum_signal_dbfs = excluded.minimum_signal_dbfs,
                maximum_signal_dbfs = excluded.maximum_signal_dbfs,
                decode_health_pct = excluded.decode_health_pct,
                valid_frames = excluded.valid_frames,
                invalid_frames = excluded.invalid_frames,
                corrected_bits = excluded.corrected_bits,
                sync_loss_bits = excluded.sync_loss_bits,
                dropped_bits = excluded.dropped_bits,
                last_valid_decode_ms = excluded.last_valid_decode_ms
            WHERE excluded.observed_at_ms >= trunked_control_channel_quality.observed_at_ms
            """))
        {
            statement.setLong(1, channelId);
            statement.setLong(2, quality.frequencyHertz());
            statement.setLong(3, qualityBucketStart(quality.observedAtEpochMilliseconds()));
            statement.setLong(4, quality.observedAtEpochMilliseconds());
            setDouble(statement, 5, quality.signalDbfs());
            setDouble(statement, 6, quality.averageSignalDbfs());
            setDouble(statement, 7, quality.minimumSignalDbfs());
            setDouble(statement, 8, quality.maximumSignalDbfs());
            setDouble(statement, 9, quality.decodeHealthPercent());
            statement.setLong(10, quality.validFrames());
            statement.setLong(11, quality.invalidFrames());
            statement.setLong(12, quality.correctedBits());
            statement.setLong(13, quality.syncLossBits());
            statement.setLong(14, quality.droppedBits());
            statement.setLong(15, quality.lastValidDecodeMs());
            statement.executeUpdate();
        }
    }

    /**
     * Quality samples can arrive before the first decoded site snapshot.  Establish a minimal shared receiver owner
     * so the quality table can use a real cascading foreign key without changing a known protocol classification.
     */
    private static long ensureControlChannelQualityChannel(Connection connection,
                                                          ReceiverActivityRecords.ControlChannelQuality quality)
        throws SQLException
    {
        return upsertReceiverChannel(connection, new ReceiverChannelMetadata(quality.configurationId(),
            quality.observedAtEpochMilliseconds(), quality.observedAtEpochMilliseconds()), true);
    }

    /** Runs one globally bounded retention pass across every activity subsystem on an idle auto-commit connection. */
    public static int runRetentionPass(Connection connection, long cutoffEpochMilliseconds) throws SQLException
    {
        return ReceiverActivityRetention.runPass(connection, cutoffEpochMilliseconds).deletedRows();
    }

    static void updateStatus(Connection connection, String key, String value) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO statistics_status (key, value, updated_at_ms)
            VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                value = excluded.value,
                updated_at_ms = excluded.updated_at_ms
            """))
        {
            statement.setString(1, key);
            statement.setString(2, value);
            statement.setLong(3, System.currentTimeMillis());
            statement.executeUpdate();
        }
    }

    static long readStatusLong(Connection connection, String key) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(
            "SELECT value FROM statistics_status WHERE key = ?"))
        {
            statement.setString(1, key);

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    try
                    {
                        return Long.parseLong(resultSet.getString(1));
                    }
                    catch(NumberFormatException e)
                    {
                        return 0;
                    }
                }
            }
        }

        return 0;
    }

    private static void createTrunkedCallTables(Statement statement, boolean explicitWorkingAddresses)
        throws SQLException
    {
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_learned_site (
                learned_site_id INTEGER PRIMARY KEY CHECK(typeof(learned_site_id) = 'integer' AND learned_site_id > 0),
                radio_system_id INTEGER NOT NULL REFERENCES radio_system(id) ON DELETE CASCADE
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                rfss INTEGER NOT NULL CHECK(typeof(rfss) = 'integer' AND rfss BETWEEN 0 AND 255),
                site INTEGER NOT NULL CHECK(typeof(site) = 'integer' AND site BETWEEN 0 AND 255),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                UNIQUE(radio_system_id, rfss, site),
                UNIQUE(learned_site_id, radio_system_id)
            )
            """);
        statement.executeUpdate(createTrunkedLogicalCallBucketSql());
        statement.executeUpdate(createTrunkedLogicalCallIdentityBucketSql());
        statement.executeUpdate(createP25SiteCallBucketSql());
        statement.executeUpdate(createP25SiteCallIdentityBucketSql(explicitWorkingAddresses));
        statement.executeUpdate(createTrunkedSignalingActivityBucketSql());
    }

    private static String createTrunkedSignalingActivityBucketSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS trunked_signaling_activity_bucket (
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                radio_system_id INTEGER NOT NULL REFERENCES radio_system(id) ON DELETE CASCADE
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                %s,
                PRIMARY KEY(channel_id, radio_system_id, bucket_start_ms)
            ) WITHOUT ROWID
            """.formatted(TRUNKED_SIGNALING_ACTION_COUNT_DEFINITIONS);
    }

    private static String createTrunkedLogicalCallBucketSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS trunked_logical_call_bucket (
                radio_system_id INTEGER NOT NULL REFERENCES radio_system(id) ON DELETE CASCADE
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                logical_call_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(logical_call_count) = 'integer' AND logical_call_count >= 0),
                encrypted_logical_call_count INTEGER NOT NULL DEFAULT 0
                    CHECK(typeof(encrypted_logical_call_count) = 'integer' AND encrypted_logical_call_count >= 0),
                recorded_output_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(recorded_output_count) = 'integer' AND recorded_output_count >= 0),
                streamed_output_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(streamed_output_count) = 'integer' AND streamed_output_count >= 0),
                PRIMARY KEY(radio_system_id, bucket_start_ms)
            ) WITHOUT ROWID
            """;
    }

    private static String createTrunkedLogicalCallIdentityBucketSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS trunked_logical_call_identity_bucket (
                radio_system_id INTEGER NOT NULL REFERENCES radio_system(id) ON DELETE CASCADE
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                identity_role_code INTEGER NOT NULL CHECK(typeof(identity_role_code) = 'integer' AND identity_role_code IN (1, 2)),
                identity_kind_code INTEGER NOT NULL
                    CHECK(typeof(identity_kind_code) = 'integer' AND identity_kind_code IN (1, 2, 3)),
                identity_summary_id INTEGER NOT NULL
                    CHECK(typeof(identity_summary_id) = 'integer' AND identity_summary_id > 0),
                logical_call_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(logical_call_count) = 'integer' AND logical_call_count >= 0),
                encrypted_logical_call_count INTEGER NOT NULL DEFAULT 0
                    CHECK(typeof(encrypted_logical_call_count) = 'integer' AND encrypted_logical_call_count >= 0),
                recorded_output_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(recorded_output_count) = 'integer' AND recorded_output_count >= 0),
                streamed_output_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(streamed_output_count) = 'integer' AND streamed_output_count >= 0),
                PRIMARY KEY(
                    radio_system_id, bucket_start_ms, identity_role_code, identity_summary_id
                ),
                CHECK(identity_role_code = 1 OR identity_kind_code = 2),
                FOREIGN KEY(identity_summary_id, radio_system_id, identity_kind_code)
                    REFERENCES radio_system_identity_summary(
                        id, radio_system_id, identity_kind_code) ON DELETE CASCADE
            ) WITHOUT ROWID
            """;
    }

    private static String createP25SiteCallBucketSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS p25_site_call_bucket (
                radio_system_id INTEGER NOT NULL
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                learned_site_id INTEGER NOT NULL
                    CHECK(typeof(learned_site_id) = 'integer' AND learned_site_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                observed_call_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(observed_call_count) = 'integer' AND observed_call_count >= 0),
                encrypted_observed_call_count INTEGER NOT NULL DEFAULT 0
                    CHECK(typeof(encrypted_observed_call_count) = 'integer' AND encrypted_observed_call_count >= 0),
                PRIMARY KEY(radio_system_id, learned_site_id, bucket_start_ms),
                FOREIGN KEY(learned_site_id, radio_system_id)
                    REFERENCES p25_learned_site(learned_site_id, radio_system_id) ON DELETE CASCADE
            ) WITHOUT ROWID
            """;
    }

    private static String createP25SiteCallIdentityBucketSql()
    {
        return createP25SiteCallIdentityBucketSql(true);
    }

    private static String createP25SiteCallIdentityBucketSql(boolean explicitWorkingAddresses)
    {
        return """
            CREATE TABLE IF NOT EXISTS p25_site_call_identity_bucket (
                radio_system_id INTEGER NOT NULL
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                learned_site_id INTEGER NOT NULL
                    CHECK(typeof(learned_site_id) = 'integer' AND learned_site_id > 0),
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                identity_role_code INTEGER NOT NULL CHECK(typeof(identity_role_code) = 'integer' AND identity_role_code IN (1, 2)),
                identity_kind_code INTEGER NOT NULL
                    CHECK(typeof(identity_kind_code) = 'integer' AND identity_kind_code IN (1, 2, 3)),
                identity_summary_id INTEGER NOT NULL
                    CHECK(typeof(identity_summary_id) = 'integer' AND identity_summary_id > 0),
                observed_local_id INTEGER CHECK(observed_local_id IS NULL OR
                    (typeof(observed_local_id) = 'integer' AND observed_local_id BETWEEN 0 AND 16777212)),
                last_observed_at_ms INTEGER NOT NULL
                    CHECK(typeof(last_observed_at_ms) = 'integer' AND last_observed_at_ms > 0),
                observed_call_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(observed_call_count) = 'integer' AND observed_call_count >= 0),
                encrypted_observed_call_count INTEGER NOT NULL DEFAULT 0
                    CHECK(typeof(encrypted_observed_call_count) = 'integer' AND encrypted_observed_call_count >= 0),%s
                PRIMARY KEY(
                    radio_system_id, learned_site_id, bucket_start_ms,
                    channel_id, identity_role_code, identity_summary_id
                ),
                FOREIGN KEY(learned_site_id, radio_system_id)
                    REFERENCES p25_learned_site(learned_site_id, radio_system_id) ON DELETE CASCADE,
                CHECK(identity_role_code = 1 OR identity_kind_code = 2),
                FOREIGN KEY(identity_summary_id, radio_system_id, identity_kind_code)
                    REFERENCES radio_system_identity_summary(
                        id, radio_system_id, identity_kind_code) ON DELETE CASCADE
            ) WITHOUT ROWID
            """.formatted(explicitWorkingAddresses ?
                "\n                " + workingAddressColumn("observed_working_id", true) + "," : "");
    }

    private static String workingAddressColumn(String name, boolean nullable)
    {
        return name + " INTEGER CHECK(" + name + " IS NULL OR " +
            "(typeof(" + name + ") = 'integer' AND " + name + " BETWEEN 1 AND 16777212))";
    }

    private static void createConventionalTables(Statement statement,
                                                 List<ReceiverActivityCodes.EventTypeCode> eventTypes)
        throws SQLException
    {
        statement.executeUpdate(createConventionalActivitySummarySql(eventTypes));
        statement.executeUpdate(createConventionalActivityBucketSql());
    }

    private static String createConventionalActivityBucketSql()
    {
        return """
            CREATE TABLE IF NOT EXISTS conventional_activity_bucket (
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                frequency_hz INTEGER NOT NULL CHECK(typeof(frequency_hz) = 'integer' AND frequency_hz >= 0),
                timeslot INTEGER NOT NULL DEFAULT -1
                    CHECK(typeof(timeslot) = 'integer' AND timeslot IN (-1, 1, 2)),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                %s,
                encrypted_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(encrypted_count) = 'integer' AND encrypted_count >= 0),
                recorded_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(recorded_count) = 'integer' AND recorded_count >= 0),
                streamed_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(streamed_count) = 'integer' AND streamed_count >= 0),
                PRIMARY KEY(channel_id, frequency_hz, timeslot, bucket_start_ms)
            )
            """.formatted(ACTION_COUNT_DEFINITIONS);
    }

    private static String createConventionalActivitySummarySql(
        List<ReceiverActivityCodes.EventTypeCode> eventTypes)
    {
        return """
            CREATE TABLE IF NOT EXISTS conventional_activity_summary (
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                frequency_hz INTEGER NOT NULL CHECK(typeof(frequency_hz) = 'integer' AND frequency_hz > 0),
                timeslot INTEGER NOT NULL DEFAULT -1
                    CHECK(typeof(timeslot) = 'integer' AND timeslot IN (-1, 1, 2)),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                %s,
                last_event_type_code INTEGER CHECK(last_event_type_code IS NULL OR
                    (typeof(last_event_type_code) = 'integer' AND last_event_type_code IN (%s))),
                encrypted_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(encrypted_count) = 'integer' AND encrypted_count >= 0),
                recorded_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(recorded_count) = 'integer' AND recorded_count >= 0),
                streamed_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(streamed_count) = 'integer' AND streamed_count >= 0),
                PRIMARY KEY(channel_id, frequency_hz, timeslot)
            )
            """.formatted(ACTION_COUNT_DEFINITIONS, eventTypeCodes(eventTypes));
    }

    /**
     * Creates the compact, protocol-neutral identity projection used by the website's bounded top-destination and
     * top-source queries, grouped by protocol and trunked/conventional topology. A physical call is represented only
     * by counter increments: one destination (or channel fallback), an optional source, and additional destination
     * rows for patch members. Row growth is one upserted row per distinct channel/hour/identity combination rather
     * than one row per call, and {@link #runRetentionPass(Connection, long)} applies the configured activity
     * retention. Existing site and conventional hourly buckets cannot serve this query because they contain physical
     * totals but no protocol-neutral source identity, destination kind, or patch-member dimensions.
     */
    private static void createConventionalCallIdentityTable(Statement statement, boolean allowNxdnNullGroup)
        throws SQLException
    {
        statement.executeUpdate(createConventionalCallIdentityBucketSql(allowNxdnNullGroup));
    }

    /**
     * Keeps the optional detailed Activity row physically singular while allowing each valid member talkgroup of a
     * patch call to retrieve that same event. Rows exist only when detailed event history is enabled and are removed
     * by the parent event's retention/clear cascade.
     */
    private static String createActivityEventIdentityMemberSql()
    {
        return createActivityEventIdentityMemberSql(true);
    }

    /** Historical creators retain the exact pre-format-39 member table. */
    private static String createActivityEventIdentityMemberSql(boolean storedChannel)
    {
        return """
            CREATE TABLE IF NOT EXISTS activity_event_identity_member (
                event_id INTEGER NOT NULL
                    CHECK(typeof(event_id) = 'integer' AND event_id > 0),
                radio_system_id INTEGER NOT NULL
                    CHECK(typeof(radio_system_id) = 'integer' AND radio_system_id > 0),
                identity_summary_id INTEGER NOT NULL
                    CHECK(typeof(identity_summary_id) = 'integer' AND identity_summary_id > 0),
                identity_kind_code INTEGER NOT NULL DEFAULT 1
                    CHECK(typeof(identity_kind_code) = 'integer' AND identity_kind_code = 1),
                observed_local_id INTEGER CHECK(observed_local_id IS NULL OR
                    (typeof(observed_local_id) = 'integer' AND observed_local_id BETWEEN 0 AND 65534)),%s
                PRIMARY KEY(event_id, identity_summary_id),
                FOREIGN KEY(event_id, radio_system_id)
                    REFERENCES receiver_activity_event(id, radio_system_id) ON DELETE CASCADE,%s
                FOREIGN KEY(identity_summary_id, radio_system_id, identity_kind_code)
                    REFERENCES radio_system_identity_summary(
                        id, radio_system_id, identity_kind_code) ON DELETE CASCADE
            ) WITHOUT ROWID
            """.formatted(storedChannel ? "\n                channel_id INTEGER NOT NULL\n" +
                "                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0)," : "",
                storedChannel ? "\n                FOREIGN KEY(event_id, channel_id)\n" +
                    "                    REFERENCES receiver_activity_event(id, channel_id) ON DELETE CASCADE," : "");
    }

    private static String createConventionalCallIdentityBucketSql()
    {
        return createConventionalCallIdentityBucketSql(true);
    }

    private static String createConventionalCallIdentityBucketSql(boolean allowNxdnNullGroup)
    {
        String identityConstraint = allowNxdnNullGroup ? """
                    (identity_kind_code = 0 AND identity_id = 0)
                    OR (identity_kind_code = 1 AND identity_id >= 0)
                    OR (identity_kind_code IN (2, 3) AND identity_id > 0)
            """.stripTrailing() : """
                    (identity_kind_code = 0 AND identity_id = 0)
                    OR (identity_kind_code IN (1, 2, 3) AND identity_id > 0)
            """.stripTrailing();
        return """
            CREATE TABLE IF NOT EXISTS conventional_call_identity_bucket (
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                identity_role_code INTEGER NOT NULL CHECK(typeof(identity_role_code) = 'integer' AND identity_role_code IN (1, 2)),
                identity_kind_code INTEGER NOT NULL CHECK(typeof(identity_kind_code) = 'integer' AND identity_kind_code IN (0, 1, 2, 3)),
                identity_id INTEGER NOT NULL CHECK(typeof(identity_id) = 'integer' AND identity_id >= 0),
                call_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(call_count) = 'integer' AND call_count >= 0),
                encrypted_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(encrypted_count) = 'integer' AND encrypted_count >= 0),
                recorded_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(recorded_count) = 'integer' AND recorded_count >= 0),
                streamed_count INTEGER NOT NULL DEFAULT 0 CHECK(typeof(streamed_count) = 'integer' AND streamed_count >= 0),
                PRIMARY KEY (
                    channel_id, bucket_start_ms, identity_role_code, identity_kind_code, identity_id
                ),
                CHECK (
%s
                ),
                CHECK (
                    identity_role_code = 1
                    OR (identity_role_code = 2 AND identity_kind_code = 2 AND identity_id > 0)
                )
            ) WITHOUT ROWID
            """.formatted(identityConstraint);
    }

    private static void createP25SiteTables(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_snapshot (
                channel_id INTEGER PRIMARY KEY REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                snapshot_hash TEXT CHECK(snapshot_hash IS NULL OR (
                    typeof(snapshot_hash) = 'text'
                    AND length(snapshot_hash) = 64 AND snapshot_hash = lower(snapshot_hash)
                    AND snapshot_hash NOT GLOB '*[^0-9a-f]*'
                )),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                protocol TEXT CHECK(protocol IS NULL OR
                    (typeof(protocol) = 'text' AND protocol = 'APCO25')),
                nac INTEGER CHECK(nac IS NULL OR
                    (typeof(nac) = 'integer' AND nac BETWEEN 0 AND 4095)),
                rfss INTEGER CHECK(rfss IS NULL OR
                    (typeof(rfss) = 'integer' AND rfss BETWEEN 0 AND 255)),
                site INTEGER CHECK(site IS NULL OR
                    (typeof(site) = 'integer' AND site BETWEEN 0 AND 255)),
                lra INTEGER CHECK(lra IS NULL OR
                    (typeof(lra) = 'integer' AND lra BETWEEN 0 AND 255)),
                mfid INTEGER CHECK(mfid IS NULL OR
                    (typeof(mfid) = 'integer' AND mfid BETWEEN 0 AND 255)),
                broadcast_clock_ms INTEGER CHECK(broadcast_clock_ms IS NULL OR
                    (typeof(broadcast_clock_ms) = 'integer' AND broadcast_clock_ms >= 0)),
                micro_slots INTEGER CHECK(micro_slots IS NULL OR
                    (typeof(micro_slots) = 'integer' AND micro_slots BETWEEN 0 AND 7999)),
                data_service INTEGER CHECK(data_service IS NULL OR
                    (typeof(data_service) = 'integer' AND data_service IN (0, 1))),
                data_access TEXT CHECK(data_access IS NULL OR
                    (typeof(data_access) = 'text' AND data_access IN
                        ('Autonomous', 'Request Only', 'Autonomous and by Request'))),
                wuid_lease_minutes INTEGER CHECK(wuid_lease_minutes IS NULL OR
                    (typeof(wuid_lease_minutes) = 'integer'
                        AND wuid_lease_minutes BETWEEN 270 AND 7890
                        AND wuid_lease_minutes % 30 = 0)),
                registration_service INTEGER CHECK(registration_service IS NULL OR
                    (typeof(registration_service) = 'integer' AND registration_service IN (0, 1))),
                tdma INTEGER CHECK(tdma IS NULL OR (typeof(tdma) = 'integer' AND tdma IN (0, 1))),
                voice_service INTEGER CHECK(voice_service IS NULL OR
                    (typeof(voice_service) = 'integer' AND voice_service IN (0, 1))),
                primary_frequency_hz INTEGER CHECK(primary_frequency_hz IS NULL OR
                    (typeof(primary_frequency_hz) = 'integer' AND primary_frequency_hz > 0)),
                current_control_hz INTEGER CHECK(current_control_hz IS NULL OR
                    (typeof(current_control_hz) = 'integer' AND current_control_hz > 0)),
                active_rfss_network_connection INTEGER
                    CHECK(active_rfss_network_connection IS NULL OR
                        (typeof(active_rfss_network_connection) = 'integer'
                            AND active_rfss_network_connection IN (0, 1)))
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_channel (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                channel_key TEXT NOT NULL CHECK(
                    typeof(channel_key) = 'text' AND length(trim(channel_key)) > 0),
                descriptor TEXT CHECK(descriptor IS NULL OR typeof(descriptor) = 'text'),
                downlink_hz INTEGER CHECK(downlink_hz IS NULL OR
                    (typeof(downlink_hz) = 'integer' AND downlink_hz > 0)),
                uplink_hz INTEGER CHECK(uplink_hz IS NULL OR
                    (typeof(uplink_hz) = 'integer' AND uplink_hz > 0)),
                tdma INTEGER CHECK(tdma IS NULL OR
                    (typeof(tdma) = 'integer' AND tdma IN (0, 1))),
                timeslots INTEGER CHECK(timeslots IS NULL OR
                    (typeof(timeslots) = 'integer' AND timeslots IN (1, 2, 4))),
                callsign TEXT CHECK(callsign IS NULL OR typeof(callsign) = 'text'),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, channel_key),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_channel_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                channel_key TEXT NOT NULL CHECK(
                    typeof(channel_key) = 'text' AND length(trim(channel_key)) > 0),
                descriptor TEXT CHECK(descriptor IS NULL OR typeof(descriptor) = 'text'),
                downlink_hz INTEGER CHECK(downlink_hz IS NULL OR
                    (typeof(downlink_hz) = 'integer' AND downlink_hz > 0)),
                uplink_hz INTEGER CHECK(uplink_hz IS NULL OR
                    (typeof(uplink_hz) = 'integer' AND uplink_hz > 0)),
                tdma INTEGER CHECK(tdma IS NULL OR
                    (typeof(tdma) = 'integer' AND tdma IN (0, 1))),
                timeslots INTEGER CHECK(timeslots IS NULL OR
                    (typeof(timeslots) = 'integer' AND timeslots IN (1, 2, 4))),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                callsign TEXT CHECK(callsign IS NULL OR typeof(callsign) = 'text'),
                PRIMARY KEY(channel_id, channel_key),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_channel_tag (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                channel_key TEXT NOT NULL CHECK(
                    typeof(channel_key) = 'text' AND length(trim(channel_key)) > 0),
                tag TEXT NOT NULL CHECK(typeof(tag) = 'text' AND length(trim(tag)) > 0),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, channel_key, tag),
                FOREIGN KEY(channel_id, channel_key) REFERENCES p25_site_channel(channel_id, channel_key) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_channel_tag_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                channel_key TEXT NOT NULL CHECK(
                    typeof(channel_key) = 'text' AND length(trim(channel_key)) > 0),
                tag TEXT NOT NULL CHECK(typeof(tag) = 'text' AND length(trim(tag)) > 0),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, channel_key, tag),
                FOREIGN KEY(channel_id, channel_key) REFERENCES p25_site_channel_summary(channel_id, channel_key)
                    ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_frequency_band (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                band INTEGER NOT NULL CHECK(typeof(band) = 'integer' AND band BETWEEN 0 AND 15),
                tdma INTEGER CHECK(tdma IS NULL OR
                    (typeof(tdma) = 'integer' AND tdma IN (0, 1))),
                base_hz INTEGER CHECK(base_hz IS NULL OR
                    (typeof(base_hz) = 'integer' AND base_hz > 0)),
                bandwidth INTEGER CHECK(bandwidth IS NULL OR
                    (typeof(bandwidth) = 'integer' AND bandwidth > 0)),
                spacing_hz INTEGER CHECK(spacing_hz IS NULL OR
                    (typeof(spacing_hz) = 'integer' AND spacing_hz > 0)),
                transmit_offset_hz INTEGER CHECK(transmit_offset_hz IS NULL OR
                    typeof(transmit_offset_hz) = 'integer'),
                timeslots INTEGER CHECK(timeslots IS NULL OR
                    (typeof(timeslots) = 'integer' AND timeslots IN (1, 2, 4))),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, band),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_frequency_band_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                band INTEGER NOT NULL CHECK(typeof(band) = 'integer' AND band BETWEEN 0 AND 15),
                tdma INTEGER CHECK(tdma IS NULL OR
                    (typeof(tdma) = 'integer' AND tdma IN (0, 1))),
                base_hz INTEGER CHECK(base_hz IS NULL OR
                    (typeof(base_hz) = 'integer' AND base_hz > 0)),
                bandwidth INTEGER CHECK(bandwidth IS NULL OR
                    (typeof(bandwidth) = 'integer' AND bandwidth > 0)),
                spacing_hz INTEGER CHECK(spacing_hz IS NULL OR
                    (typeof(spacing_hz) = 'integer' AND spacing_hz > 0)),
                transmit_offset_hz INTEGER CHECK(transmit_offset_hz IS NULL OR
                    typeof(transmit_offset_hz) = 'integer'),
                timeslots INTEGER CHECK(timeslots IS NULL OR
                    (typeof(timeslots) = 'integer' AND timeslots IN (1, 2, 4))),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, band),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        createForeignSystemBandTables(statement);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_neighbor (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                neighbor_key TEXT NOT NULL CHECK(
                    typeof(neighbor_key) = 'text' AND length(trim(neighbor_key)) > 0),
                system_id INTEGER CHECK(system_id IS NULL OR
                    (typeof(system_id) = 'integer' AND system_id BETWEEN 0 AND 4095)),
                rfss INTEGER CHECK(rfss IS NULL OR
                    (typeof(rfss) = 'integer' AND rfss BETWEEN 0 AND 255)),
                site INTEGER CHECK(site IS NULL OR
                    (typeof(site) = 'integer' AND site BETWEEN 0 AND 255)),
                lra INTEGER CHECK(lra IS NULL OR
                    (typeof(lra) = 'integer' AND lra BETWEEN 0 AND 255)),
                channel_descriptor TEXT CHECK(
                    channel_descriptor IS NULL OR typeof(channel_descriptor) = 'text'),
                downlink_hz INTEGER CHECK(downlink_hz IS NULL OR
                    (typeof(downlink_hz) = 'integer' AND downlink_hz > 0)),
                uplink_hz INTEGER CHECK(uplink_hz IS NULL OR
                    (typeof(uplink_hz) = 'integer' AND uplink_hz > 0)),
                status TEXT CHECK(status IS NULL OR typeof(status) = 'text'),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, neighbor_key),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_neighbor_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                neighbor_key TEXT NOT NULL CHECK(
                    typeof(neighbor_key) = 'text' AND length(trim(neighbor_key)) > 0),
                system_id INTEGER CHECK(system_id IS NULL OR
                    (typeof(system_id) = 'integer' AND system_id BETWEEN 0 AND 4095)),
                rfss INTEGER CHECK(rfss IS NULL OR
                    (typeof(rfss) = 'integer' AND rfss BETWEEN 0 AND 255)),
                site INTEGER CHECK(site IS NULL OR
                    (typeof(site) = 'integer' AND site BETWEEN 0 AND 255)),
                lra INTEGER CHECK(lra IS NULL OR
                    (typeof(lra) = 'integer' AND lra BETWEEN 0 AND 255)),
                channel_descriptor TEXT CHECK(
                    channel_descriptor IS NULL OR typeof(channel_descriptor) = 'text'),
                downlink_hz INTEGER CHECK(downlink_hz IS NULL OR
                    (typeof(downlink_hz) = 'integer' AND downlink_hz > 0)),
                uplink_hz INTEGER CHECK(uplink_hz IS NULL OR
                    (typeof(uplink_hz) = 'integer' AND uplink_hz > 0)),
                status TEXT CHECK(status IS NULL OR typeof(status) = 'text'),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, neighbor_key),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate(PATCH_GROUP_TABLE_SQL);
        statement.executeUpdate(PATCH_GROUP_SUMMARY_TABLE_SQL);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_patch_group_talkgroup (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                local_talkgroup_id INTEGER NOT NULL
                    CHECK(typeof(local_talkgroup_id) = 'integer' AND local_talkgroup_id BETWEEN 1 AND 65534),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, local_patch_group_id, local_talkgroup_id),
                FOREIGN KEY(channel_id, local_patch_group_id)
                    REFERENCES p25_site_patch_group(channel_id, local_patch_group_id)
                    ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_patch_group_talkgroup_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                local_talkgroup_id INTEGER NOT NULL
                    CHECK(typeof(local_talkgroup_id) = 'integer' AND local_talkgroup_id BETWEEN 1 AND 65534),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, local_patch_group_id, local_talkgroup_id),
                FOREIGN KEY(channel_id, local_patch_group_id)
                    REFERENCES p25_site_patch_group_summary(channel_id, local_patch_group_id) ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_patch_group_radio (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                local_radio_id INTEGER NOT NULL
                    CHECK(typeof(local_radio_id) = 'integer' AND local_radio_id BETWEEN 1 AND 16777212),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, local_patch_group_id, local_radio_id),
                FOREIGN KEY(channel_id, local_patch_group_id)
                    REFERENCES p25_site_patch_group(channel_id, local_patch_group_id)
                    ON DELETE CASCADE
            )
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_site_patch_group_radio_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                local_patch_group_id INTEGER NOT NULL
                    CHECK(typeof(local_patch_group_id) = 'integer' AND local_patch_group_id BETWEEN 1 AND 65534),
                local_radio_id INTEGER NOT NULL
                    CHECK(typeof(local_radio_id) = 'integer' AND local_radio_id BETWEEN 1 AND 16777212),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, local_patch_group_id, local_radio_id),
                FOREIGN KEY(channel_id, local_patch_group_id)
                    REFERENCES p25_site_patch_group_summary(channel_id, local_patch_group_id) ON DELETE CASCADE
            )
            """);
    }

    private static void createControlChannelQualityTable(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS trunked_control_channel_quality (
                channel_id INTEGER NOT NULL REFERENCES receiver_channel(id) ON DELETE CASCADE
                    CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                frequency_hz INTEGER NOT NULL CHECK(typeof(frequency_hz) = 'integer' AND frequency_hz > 0),
                bucket_start_ms INTEGER NOT NULL CHECK(typeof(bucket_start_ms) = 'integer' AND bucket_start_ms >= 0),
                observed_at_ms INTEGER NOT NULL CHECK(
                    typeof(observed_at_ms) = 'integer' AND
                    observed_at_ms >= bucket_start_ms AND observed_at_ms < bucket_start_ms + 10000
                ),
                signal_dbfs REAL CHECK(signal_dbfs IS NULL OR typeof(signal_dbfs) IN ('real', 'integer')),
                average_signal_dbfs REAL CHECK(average_signal_dbfs IS NULL OR
                    typeof(average_signal_dbfs) IN ('real', 'integer')),
                minimum_signal_dbfs REAL CHECK(minimum_signal_dbfs IS NULL OR
                    typeof(minimum_signal_dbfs) IN ('real', 'integer')),
                maximum_signal_dbfs REAL CHECK(maximum_signal_dbfs IS NULL OR
                    typeof(maximum_signal_dbfs) IN ('real', 'integer')),
                decode_health_pct REAL CHECK(
                    decode_health_pct IS NULL OR
                    (typeof(decode_health_pct) IN ('real', 'integer')
                        AND decode_health_pct BETWEEN 0.0 AND 100.0)
                ),
                valid_frames INTEGER NOT NULL DEFAULT 0 CHECK(typeof(valid_frames) = 'integer' AND valid_frames >= 0),
                invalid_frames INTEGER NOT NULL DEFAULT 0 CHECK(typeof(invalid_frames) = 'integer' AND invalid_frames >= 0),
                corrected_bits INTEGER NOT NULL DEFAULT 0 CHECK(typeof(corrected_bits) = 'integer' AND corrected_bits >= 0),
                sync_loss_bits INTEGER NOT NULL DEFAULT 0 CHECK(typeof(sync_loss_bits) = 'integer' AND sync_loss_bits >= 0),
                dropped_bits INTEGER NOT NULL DEFAULT 0 CHECK(typeof(dropped_bits) = 'integer' AND dropped_bits >= 0),
                last_valid_decode_ms INTEGER NOT NULL DEFAULT 0 CHECK(
                    typeof(last_valid_decode_ms) = 'integer' AND last_valid_decode_ms >= 0
                    AND last_valid_decode_ms <= observed_at_ms
                ),
                PRIMARY KEY(channel_id, frequency_hz, bucket_start_ms)
            ) WITHOUT ROWID
            """);
    }

    /** Creates the current foreign-system band tables as part of fresh current-schema creation. */
    private static void createForeignSystemBandTables(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_foreign_system_band (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                foreign_wacn INTEGER NOT NULL CHECK(typeof(foreign_wacn) = 'integer' AND foreign_wacn BETWEEN 0 AND 1048575),
                foreign_system_id INTEGER NOT NULL CHECK(typeof(foreign_system_id) = 'integer' AND foreign_system_id BETWEEN 0 AND 4095),
                band INTEGER NOT NULL CHECK(typeof(band) = 'integer' AND band BETWEEN 0 AND 15),
                channel_type INTEGER NOT NULL
                    CHECK(typeof(channel_type) = 'integer' AND channel_type BETWEEN 0 AND 5),
                base_hz INTEGER CHECK(base_hz IS NULL OR
                    (typeof(base_hz) = 'integer' AND base_hz > 0)),
                spacing_hz INTEGER CHECK(spacing_hz IS NULL OR
                    (typeof(spacing_hz) = 'integer' AND spacing_hz > 0)),
                transmit_offset_hz INTEGER CHECK(transmit_offset_hz IS NULL OR
                    typeof(transmit_offset_hz) = 'integer'),
                confirmed_at_ms INTEGER NOT NULL CHECK(typeof(confirmed_at_ms) = 'integer' AND confirmed_at_ms > 0),
                PRIMARY KEY(channel_id, foreign_wacn, foreign_system_id, band),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            ) WITHOUT ROWID
            """);
        statement.executeUpdate("""
            CREATE TABLE IF NOT EXISTS p25_foreign_system_band_summary (
                channel_id INTEGER NOT NULL CHECK(typeof(channel_id) = 'integer' AND channel_id > 0),
                foreign_wacn INTEGER NOT NULL CHECK(typeof(foreign_wacn) = 'integer' AND foreign_wacn BETWEEN 0 AND 1048575),
                foreign_system_id INTEGER NOT NULL CHECK(typeof(foreign_system_id) = 'integer' AND foreign_system_id BETWEEN 0 AND 4095),
                band INTEGER NOT NULL CHECK(typeof(band) = 'integer' AND band BETWEEN 0 AND 15),
                channel_type INTEGER NOT NULL
                    CHECK(typeof(channel_type) = 'integer' AND channel_type BETWEEN 0 AND 5),
                base_hz INTEGER CHECK(base_hz IS NULL OR
                    (typeof(base_hz) = 'integer' AND base_hz > 0)),
                spacing_hz INTEGER CHECK(spacing_hz IS NULL OR
                    (typeof(spacing_hz) = 'integer' AND spacing_hz > 0)),
                transmit_offset_hz INTEGER CHECK(transmit_offset_hz IS NULL OR
                    typeof(transmit_offset_hz) = 'integer'),
                first_seen_ms INTEGER NOT NULL CHECK(typeof(first_seen_ms) = 'integer' AND first_seen_ms > 0),
                last_seen_ms INTEGER NOT NULL CHECK(typeof(last_seen_ms) = 'integer' AND last_seen_ms >= first_seen_ms),
                observation_count INTEGER NOT NULL DEFAULT 1 CHECK(typeof(observation_count) = 'integer' AND observation_count > 0),
                PRIMARY KEY(channel_id, foreign_wacn, foreign_system_id, band),
                FOREIGN KEY(channel_id) REFERENCES p25_site_snapshot(channel_id) ON DELETE CASCADE
            ) WITHOUT ROWID
            """);
    }

    /** Creates the current retention-first shared control-channel-quality index. */
    private static void createControlChannelQualityRetentionIndex(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_trunked_control_quality_retention
            ON trunked_control_channel_quality(observed_at_ms, channel_id, frequency_hz, bucket_start_ms)
            """);
    }

    private static void createIndexesAndViews(Statement statement, boolean includeActivityFilterIndexes,
        List<ReceiverActivityCodes.EventTypeCode> eventTypes) throws SQLException
    {
        createIndexesAndViews(statement, includeActivityFilterIndexes, eventTypes, false, false);
    }

    private static void createIndexesAndViews(Statement statement, boolean includeActivityFilterIndexes,
                                              List<ReceiverActivityCodes.EventTypeCode> eventTypes, boolean canonicalP25Subscribers,
                                              boolean currentEvidenceIndexes) throws SQLException
    {
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_channel_radio_system ON receiver_channel(radio_system_id, id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_retention ON receiver_activity_event(observed_at_ms, id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_system_time ON receiver_activity_event(radio_system_id, observed_at_ms, id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_time ON receiver_activity_event(channel_id, observed_at_ms)");
        if(currentEvidenceIndexes)
        {
            createCoveringIdentityEvidenceIndexes(statement);
        }
        else
        {
            //Historical table rebuilds keep their exact source/target lookup definitions.
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_target_time ON receiver_activity_event(target_identity_summary_id, observed_at_ms) WHERE target_identity_summary_id IS NOT NULL");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_source_time ON receiver_activity_event(source_identity_summary_id, observed_at_ms) WHERE source_identity_summary_id IS NOT NULL");
        }
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_frequency_time ON receiver_activity_event(frequency_hz, observed_at_ms) WHERE frequency_hz IS NOT NULL");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_encryption ON receiver_activity_event(encryption_algorithm_id, encryption_key_id, observed_at_ms) WHERE encrypted = 1");
        if(includeActivityFilterIndexes)
        {
            createActivityFilterIndexes(statement, currentEvidenceIndexes);
        }
        if(currentEvidenceIndexes)
        {
            createStoredMemberEvidenceIndexes(statement);
            createP25IdentityAddressIndex(statement);
        }
        else
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_activity_event_member_identity_event
                ON activity_event_identity_member(identity_summary_id, event_id)
                """);
        }
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_trunked_signaling_activity_time ON trunked_signaling_activity_bucket(bucket_start_ms, radio_system_id, channel_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_trunked_signaling_activity_system ON trunked_signaling_activity_bucket(radio_system_id, channel_id, bucket_start_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_trunked_logical_call_bucket_time ON trunked_logical_call_bucket(bucket_start_ms, radio_system_id)");
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_trunked_logical_identity_dashboard_time
            ON trunked_logical_call_identity_bucket(
                bucket_start_ms, identity_role_code, radio_system_id, identity_summary_id
            )
            """);
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_call_bucket_time ON p25_site_call_bucket(bucket_start_ms, radio_system_id, learned_site_id)");
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_p25_site_call_identity_time
            ON p25_site_call_identity_bucket(
                learned_site_id, radio_system_id, bucket_start_ms, channel_id,
                identity_role_code, identity_summary_id
            )
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_p25_site_call_identity_retention
            ON p25_site_call_identity_bucket(
                bucket_start_ms, radio_system_id, learned_site_id, channel_id,
                identity_role_code, identity_summary_id
            )
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_p25_site_call_identity_identity
            ON p25_site_call_identity_bucket(
                identity_summary_id, radio_system_id, channel_id, bucket_start_ms,
                identity_role_code
            )
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_p25_site_call_identity_channel_time
            ON p25_site_call_identity_bucket(
                channel_id, bucket_start_ms, radio_system_id, identity_role_code,
                identity_summary_id
            )
            """);
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_conventional_bucket_time ON conventional_activity_bucket(channel_id, bucket_start_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_conventional_bucket_dashboard_time ON conventional_activity_bucket(bucket_start_ms, channel_id)");
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_conventional_call_identity_dashboard_time
            ON conventional_call_identity_bucket(
                bucket_start_ms, identity_role_code, identity_kind_code, channel_id, identity_id
            )
            """);
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_snapshot_identity ON p25_site_snapshot(rfss, site, channel_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_snapshot_retention ON p25_site_snapshot(last_seen_ms, channel_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_learned_site_retention ON p25_learned_site(last_seen_ms, radio_system_id, learned_site_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_retention ON p25_site_channel(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_summary_retention ON p25_site_channel_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_tag_retention ON p25_site_channel_tag(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_tag_summary_retention ON p25_site_channel_tag_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_frequency_band_retention ON p25_site_frequency_band(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_frequency_band_summary_retention ON p25_site_frequency_band_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_foreign_system_band_retention ON p25_foreign_system_band(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_foreign_system_band_summary_retention ON p25_foreign_system_band_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_neighbor_retention ON p25_site_neighbor(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_neighbor_summary_retention ON p25_site_neighbor_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_retention ON p25_site_patch_group(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_summary_retention ON p25_site_patch_group_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_talkgroup_retention ON p25_site_patch_group_talkgroup(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_talkgroup_summary_retention ON p25_site_patch_group_talkgroup_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_radio_retention ON p25_site_patch_group_radio(confirmed_at_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_group_radio_summary_retention ON p25_site_patch_group_radio_summary(last_seen_ms)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_frequency ON p25_site_channel(channel_id, downlink_hz)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_tag_summary_channel_tag ON p25_site_channel_tag_summary(channel_id, tag, last_seen_ms DESC)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_neighbor_channel_site ON p25_site_neighbor(channel_id, system_id, rfss, site)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_talkgroup ON p25_site_patch_group_talkgroup(local_talkgroup_id, channel_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_patch_radio ON p25_site_patch_group_radio(local_radio_id, channel_id)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_channel_summary_frequency ON p25_site_channel_summary(channel_id, downlink_hz)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_p25_site_neighbor_summary_channel_site ON p25_site_neighbor_summary(channel_id, system_id, rfss, site)");
        statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_trunked_control_quality_channel_time ON trunked_control_channel_quality(channel_id, observed_at_ms DESC)");
        createControlChannelQualityRetentionIndex(statement);
        statement.executeUpdate(createResolvedViewSql(eventTypes, canonicalP25Subscribers));
    }

    /**
     * Creates the Activity page owner/filter/time indexes for fresh databases and the adjacent staged migrator.
     */
    public static void createActivityFilterIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            createActivityFilterIndexes(statement);
        }
    }

    /**
     * Creates the sparse encrypted-only Activity indexes for fresh databases and the adjacent staged migrator.
     */
    public static void createEncryptedActivityFilterIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_system_encrypted_time
                ON receiver_activity_event(radio_system_id, observed_at_ms DESC, id DESC)
                WHERE encrypted = 1 AND radio_system_id IS NOT NULL
                """);
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_encrypted_time
                ON receiver_activity_event(channel_id, observed_at_ms DESC, id DESC)
                WHERE encrypted = 1
                """);
        }
    }

    private static void createActivityFilterIndexes(Statement statement) throws SQLException
    {
        createActivityFilterIndexes(statement, false);
    }

    private static void createActivityFilterIndexes(Statement statement, boolean coveringChannelAction)
        throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_system_action_time
            ON receiver_activity_event(radio_system_id, action_code, observed_at_ms DESC, id DESC)
            WHERE radio_system_id IS NOT NULL
            """);
        createChannelActionTimeIndex(statement, coveringChannelAction);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_system_event_type_time
            ON receiver_activity_event(radio_system_id, event_type_code, observed_at_ms DESC, id DESC)
            WHERE radio_system_id IS NOT NULL AND event_type_code IS NOT NULL
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_event_type_time
            ON receiver_activity_event(channel_id, event_type_code, observed_at_ms DESC, id DESC)
            WHERE event_type_code IS NOT NULL
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_source_id_time
            ON receiver_activity_event(channel_id, source_observed_local_id, observed_at_ms DESC, id DESC)
            WHERE source_observed_local_id IS NOT NULL
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_target_id_time
            ON receiver_activity_event(channel_id, target_observed_local_id, observed_at_ms DESC, id DESC)
            WHERE target_observed_local_id IS NOT NULL
            """);
    }

    /** Replaces only three reproducible indexes in the adjacent format-37-to-38 migration. */
    public static void rebuildCoveringActivityIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP INDEX idx_receiver_activity_event_source_time");
            statement.executeUpdate("DROP INDEX idx_receiver_activity_event_target_time");
            statement.executeUpdate("DROP INDEX idx_receiver_activity_event_channel_action_time");
            createCoveringIdentityEvidenceIndexes(statement);
            createChannelActionTimeIndex(statement, true);
        }
    }

    /** Replaces one member lookup and adds one narrow event projection in the format-37-to-38 migrator. */
    public static void rebuildHistoricalMemberEvidenceIndexes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP INDEX idx_activity_event_member_identity_event");
            createHistoricalMemberEvidenceIndexes(statement);
        }
    }

    private static void createHistoricalMemberEvidenceIndexes(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_activity_event_member_identity_event
            ON activity_event_identity_member(identity_summary_id, event_id, observed_local_id)
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_id_channel
            ON receiver_activity_event(id, channel_id)
            """);
    }

    /** Copies the immutable observation channel into members for the adjacent format-38-to-39 migration. */
    public static void rebuildStoredMemberChannelEvidence(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DROP INDEX idx_receiver_activity_event_id_channel");
            createUniqueEventChannelIndex(statement);
            statement.executeUpdate("DROP INDEX idx_activity_event_member_identity_event");
            statement.executeUpdate("ALTER TABLE activity_event_identity_member " +
                "RENAME TO activity_event_identity_member_format38");
            statement.executeUpdate(createActivityEventIdentityMemberSql());
            statement.executeUpdate("""
                INSERT INTO activity_event_identity_member(
                    event_id, radio_system_id, identity_summary_id, identity_kind_code, observed_local_id, channel_id)
                SELECT member.event_id, member.radio_system_id, member.identity_summary_id,
                    member.identity_kind_code, member.observed_local_id, event.channel_id
                FROM activity_event_identity_member_format38 member
                CROSS JOIN receiver_activity_event event INDEXED BY idx_receiver_activity_event_id_channel
                  ON event.id = member.event_id
                """);
            statement.executeUpdate("DROP TABLE activity_event_identity_member_format38");
            createStoredMemberEvidenceIndexes(statement);
            createP25IdentityAddressIndex(statement);
        }
    }

    private static void createStoredMemberEvidenceIndexes(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_activity_event_member_identity_event
            ON activity_event_identity_member(identity_summary_id, event_id, observed_local_id)
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_activity_event_member_identity_channel_local
            ON activity_event_identity_member(identity_summary_id, channel_id, observed_local_id)
            """);
        createUniqueEventChannelIndex(statement);
    }

    private static void createUniqueEventChannelIndex(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE UNIQUE INDEX IF NOT EXISTS idx_receiver_activity_event_id_channel
            ON receiver_activity_event(id, channel_id)
            """);
    }

    private static void createP25IdentityAddressIndex(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_p25_site_call_identity_identity_address
            ON p25_site_call_identity_bucket(identity_summary_id, observed_local_id, channel_id)
            WHERE observed_local_id > 0
            """);
    }

    private static void createCoveringIdentityEvidenceIndexes(Statement statement) throws SQLException
    {
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_source_time
            ON receiver_activity_event(source_identity_summary_id, observed_at_ms, id, channel_id,
                source_observed_local_id, source_observed_working_id)
            WHERE source_identity_summary_id IS NOT NULL
            """);
        statement.executeUpdate("""
            CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_target_time
            ON receiver_activity_event(target_identity_summary_id, observed_at_ms, id, channel_id,
                target_observed_local_id, target_observed_working_id, target_kind_code)
            WHERE target_identity_summary_id IS NOT NULL
            """);
    }

    private static void createChannelActionTimeIndex(Statement statement, boolean covering) throws SQLException
    {
        if(covering)
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_action_time
                ON receiver_activity_event(channel_id, action_code, observed_at_ms DESC, id DESC,
                    radio_system_id, source_identity_summary_id, source_observed_local_id)
                """);
        }
        else
        {
            statement.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_receiver_activity_event_channel_action_time
                ON receiver_activity_event(channel_id, action_code, observed_at_ms DESC, id DESC)
                """);
        }
    }

    private static final List<SqliteSchemaValidator.Table> TABLES = java.util.stream.Stream.concat(List.of(
        table("receiver_activity_tone_sequence", "event_id", "source_code", "method_code", "phase", "call_started_at_ms", "first_voice_sample_at_ms", "completed_at_ms", "tone_count"),
        table("receiver_activity_tone", "event_id", "ordinal", "frequency_1_millihz", "frequency_2_millihz", "codec_symbol", "offset_ms", "duration_ms", "confidence_ppm"),
        table("receiver_channel", "id", "configuration_id", "first_seen_ms",
            "last_seen_ms", "radio_system_id", "radio_system_assigned_at_ms"),
        table("receiver_activity_event", "id", "channel_id", "radio_system_id", "observed_at_ms", "action_code",
            "event_type_code", "source_observed_local_id", "target_observed_local_id", "target_kind_code",
            "source_identity_summary_id", "source_identity_kind_code", "target_identity_summary_id", "frequency_hz",
            "lcn_band", "lcn_number", "timeslot", "encryption_state", "encryption_algorithm_id", "encryption_key_id",
            "observed_nac", "observed_rfss", "observed_site", "source_observed_working_id",
            "target_observed_working_id", "source_call_uuid", "duration_ms",
            "denial_reason_code", "denial_reason_vendor_specific"),
        table("activity_event_identity_member", "event_id", "radio_system_id", "identity_summary_id",
            "identity_kind_code", "observed_local_id", "channel_id"),
        table("p25_learned_site", "learned_site_id", "radio_system_id", "rfss", "site", "first_seen_ms",
            "last_seen_ms"),
        table("trunked_logical_call_bucket", "radio_system_id", "bucket_start_ms", "logical_call_count",
            "encrypted_logical_call_count", "recorded_output_count", "streamed_output_count"),
        table("trunked_logical_call_identity_bucket", "radio_system_id", "bucket_start_ms", "identity_role_code",
            "identity_kind_code", "identity_summary_id", "logical_call_count", "encrypted_logical_call_count",
            "recorded_output_count", "streamed_output_count"),
        table("p25_site_call_bucket", "radio_system_id", "learned_site_id", "bucket_start_ms",
            "observed_call_count", "encrypted_observed_call_count"),
        table("p25_site_call_identity_bucket", "radio_system_id", "learned_site_id", "channel_id", "bucket_start_ms",
            "identity_role_code", "identity_kind_code", "identity_summary_id", "observed_local_id",
            "last_observed_at_ms", "observed_call_count", "encrypted_observed_call_count",
            "observed_working_id"),
        tableWithTrunkedSignalingActions("trunked_signaling_activity_bucket", "channel_id", "radio_system_id",
            "bucket_start_ms"),
        tableWithActionsBeforeLastEvent("conventional_activity_summary", "channel_id", "frequency_hz", "timeslot",
            "first_seen_ms", "last_seen_ms", "last_event_type_code", "encrypted_count", "recorded_count",
            "streamed_count"),
        tableWithActions("conventional_activity_bucket", "channel_id", "frequency_hz", "timeslot",
            "bucket_start_ms", "encrypted_count", "recorded_count", "streamed_count"),
        table("conventional_call_identity_bucket", "channel_id", "bucket_start_ms", "identity_role_code",
            "identity_kind_code", "identity_id", "call_count", "encrypted_count", "recorded_count",
            "streamed_count"),
        table("p25_site_snapshot", "channel_id", "snapshot_hash", "first_seen_ms", "last_seen_ms", "observation_count",
            "protocol", "nac", "rfss", "site",
            "lra", "mfid", "broadcast_clock_ms", "micro_slots", "data_service", "data_access",
            "wuid_lease_minutes", "registration_service", "tdma", "voice_service", "primary_frequency_hz",
            "current_control_hz", "active_rfss_network_connection"),
        table("p25_site_bsi", "channel_id", "frequency_hz", "source", "callsign", "last_heard_ms"),
        table("p25_site_channel", "channel_id", "channel_key", "descriptor", "downlink_hz", "uplink_hz",
            "tdma", "timeslots", "confirmed_at_ms"),
        table("p25_site_channel_summary", "channel_id", "channel_key", "descriptor", "downlink_hz", "uplink_hz",
            "tdma", "timeslots", "first_seen_ms", "last_seen_ms", "observation_count"),
        table("p25_site_channel_tag", "channel_id", "channel_key", "tag", "confirmed_at_ms"),
        table("p25_site_channel_tag_summary", "channel_id", "channel_key", "tag", "first_seen_ms", "last_seen_ms",
            "observation_count"),
        table("p25_site_frequency_band", "channel_id", "band", "tdma", "base_hz", "bandwidth", "spacing_hz",
            "transmit_offset_hz", "timeslots", "confirmed_at_ms"),
        table("p25_site_frequency_band_summary", "channel_id", "band", "tdma", "base_hz", "bandwidth",
            "spacing_hz", "transmit_offset_hz", "timeslots", "first_seen_ms", "last_seen_ms",
            "observation_count"),
        table("p25_foreign_system_band", "channel_id", "foreign_wacn", "foreign_system_id", "band",
            "channel_type", "base_hz", "spacing_hz", "transmit_offset_hz", "confirmed_at_ms"),
        table("p25_foreign_system_band_summary", "channel_id", "foreign_wacn", "foreign_system_id", "band",
            "channel_type", "base_hz", "spacing_hz", "transmit_offset_hz", "first_seen_ms", "last_seen_ms",
            "observation_count"),
        table("p25_site_neighbor", "channel_id", "neighbor_key", "system_id", "rfss", "site", "lra",
            "channel_descriptor", "downlink_hz", "uplink_hz", "status", "confirmed_at_ms"),
        table("p25_site_neighbor_summary", "channel_id", "neighbor_key", "system_id", "rfss", "site", "lra",
            "channel_descriptor", "downlink_hz", "uplink_hz", "status", "first_seen_ms", "last_seen_ms",
            "observation_count"),
        table("p25_site_patch_group", "channel_id", "local_patch_group_id", "version", "confirmed_at_ms", "regroup_type"),
        table("p25_site_patch_group_summary", "channel_id", "local_patch_group_id", "version", "first_seen_ms", "last_seen_ms",
            "observation_count", "regroup_type"),
        table("p25_site_patch_group_talkgroup", "channel_id", "local_patch_group_id", "local_talkgroup_id", "confirmed_at_ms"),
        table("p25_site_patch_group_talkgroup_summary", "channel_id", "local_patch_group_id", "local_talkgroup_id", "first_seen_ms",
            "last_seen_ms", "observation_count"),
        table("p25_site_patch_group_radio", "channel_id", "local_patch_group_id", "local_radio_id", "confirmed_at_ms"),
        table("p25_site_patch_group_radio_summary", "channel_id", "local_patch_group_id", "local_radio_id", "first_seen_ms",
            "last_seen_ms", "observation_count"),
        table("trunked_control_channel_quality", "channel_id", "frequency_hz", "bucket_start_ms", "observed_at_ms",
            "signal_dbfs", "average_signal_dbfs", "minimum_signal_dbfs", "maximum_signal_dbfs",
            "decode_health_pct", "valid_frames", "invalid_frames", "corrected_bits", "sync_loss_bits",
            "dropped_bits", "last_valid_decode_ms"),
        table("statistics_status", "key", "value", "updated_at_ms")
    ).stream(), RadioSystemSchema.tables().stream()).toList();
    private static final List<String> INDEXES = java.util.stream.Stream.concat(List.of(
        "idx_receiver_channel_radio_system",
        "idx_receiver_activity_event_retention",
        "idx_receiver_activity_event_source_call",
        "idx_receiver_activity_event_system_time",
        "idx_receiver_activity_event_channel_time",
        "idx_receiver_activity_event_target_time",
        "idx_receiver_activity_event_source_time",
        "idx_receiver_activity_event_source_working_evidence",
        "idx_receiver_activity_event_frequency_time",
        "idx_receiver_activity_event_encryption",
        "idx_receiver_activity_event_system_action_time",
        "idx_receiver_activity_event_channel_action_time",
        "idx_receiver_activity_event_system_event_type_time",
        "idx_receiver_activity_event_channel_event_type_time",
        "idx_receiver_activity_event_channel_source_id_time",
        "idx_receiver_activity_event_channel_target_id_time",
        "idx_receiver_activity_event_system_encrypted_time",
        "idx_receiver_activity_event_channel_encrypted_time",
        "idx_activity_event_member_identity_event",
        "idx_activity_event_member_identity_channel_local",
        "idx_p25_site_call_identity_identity_address",
        "idx_receiver_activity_event_id_channel",
        "idx_receiver_activity_event_source_identity_address",
        "idx_receiver_activity_event_target_identity_address",
        "idx_receiver_activity_event_target_event_type_time",
        "idx_receiver_activity_event_channel_frequency_time",
        "idx_trunked_signaling_activity_time",
        "idx_trunked_signaling_activity_system",
        "idx_trunked_logical_call_bucket_time",
        "idx_trunked_logical_identity_dashboard_time",
        "idx_trunked_logical_identity_identity",
        "idx_p25_site_call_bucket_time",
        "idx_p25_site_call_identity_time",
        "idx_p25_site_call_identity_retention",
        "idx_p25_site_call_identity_identity",
        "idx_p25_site_call_identity_channel_time",
        "idx_conventional_bucket_time",
        "idx_conventional_bucket_dashboard_time",
        "idx_conventional_call_identity_dashboard_time",
        "idx_p25_site_snapshot_identity",
        "idx_p25_site_snapshot_retention",
        "idx_p25_learned_site_retention",
        "idx_p25_site_channel_retention",
        "idx_p25_site_channel_summary_retention",
        "idx_p25_site_channel_tag_retention",
        "idx_p25_site_channel_tag_summary_retention",
        "idx_p25_site_frequency_band_retention",
        "idx_p25_site_frequency_band_summary_retention",
        "idx_p25_foreign_system_band_retention",
        "idx_p25_foreign_system_band_summary_retention",
        "idx_p25_site_neighbor_retention",
        "idx_p25_site_neighbor_summary_retention",
        "idx_p25_site_patch_group_retention",
        "idx_p25_site_patch_group_summary_retention",
        "idx_p25_site_patch_group_talkgroup_retention",
        "idx_p25_site_patch_group_talkgroup_summary_retention",
        "idx_p25_site_patch_group_radio_retention",
        "idx_p25_site_patch_group_radio_summary_retention",
        "idx_p25_site_channel_frequency",
        "idx_p25_site_channel_tag_summary_channel_tag",
        "idx_p25_site_neighbor_channel_site",
        "idx_p25_site_patch_talkgroup",
        "idx_p25_site_patch_radio",
        "idx_p25_site_channel_summary_frequency",
        "idx_p25_site_neighbor_summary_channel_site",
        "idx_trunked_control_quality_channel_time",
        "idx_trunked_control_quality_retention"
    ).stream(), RadioSystemSchema.indexes().stream()).toList();

    private static final List<String> VIEWS = List.of("receiver_activity_event_resolved");
    private static final List<ForeignKeyDefinition> REQUIRED_FOREIGN_KEYS = List.of(
        foreignKey("receiver_channel", List.of("configuration_id"), "configuration_channel",
            List.of("configuration_id"), "CASCADE"),
        foreignKey("receiver_channel", List.of("radio_system_id"), "radio_system", List.of("id"), "SET NULL"),
        foreignKey("receiver_activity_event", List.of("channel_id"), "receiver_channel", List.of("id"), "CASCADE"),
        foreignKey("receiver_activity_event", List.of("radio_system_id"), "radio_system", List.of("id"), "CASCADE"),
        foreignKey("receiver_activity_event",
            List.of("source_identity_summary_id", "radio_system_id", "source_identity_kind_code"),
            "radio_system_identity_summary", List.of("id", "radio_system_id", "identity_kind_code"), "CASCADE"),
        foreignKey("receiver_activity_event",
            List.of("target_identity_summary_id", "radio_system_id", "target_kind_code"),
            "radio_system_identity_summary", List.of("id", "radio_system_id", "identity_kind_code"), "CASCADE"),
        foreignKey("activity_event_identity_member", List.of("event_id", "radio_system_id"),
            "receiver_activity_event", List.of("id", "radio_system_id"), "CASCADE"),
        foreignKey("activity_event_identity_member", List.of("event_id", "channel_id"),
            "receiver_activity_event", List.of("id", "channel_id"), "CASCADE"),
        foreignKey("activity_event_identity_member",
            List.of("identity_summary_id", "radio_system_id", "identity_kind_code"),
            "radio_system_identity_summary", List.of("id", "radio_system_id", "identity_kind_code"), "CASCADE"),
        foreignKey("conventional_activity_summary", List.of("channel_id"), "receiver_channel", List.of("id"),
            "CASCADE"),
        foreignKey("conventional_activity_bucket", List.of("channel_id"), "receiver_channel", List.of("id"),
            "CASCADE"),
        foreignKey("p25_learned_site", List.of("radio_system_id"), "radio_system", List.of("id"), "CASCADE"),
        foreignKey("p25_site_call_bucket", List.of("learned_site_id", "radio_system_id"), "p25_learned_site",
            List.of("learned_site_id", "radio_system_id"), "CASCADE"),
        foreignKey("p25_site_call_identity_bucket", List.of("learned_site_id", "radio_system_id"),
            "p25_learned_site", List.of("learned_site_id", "radio_system_id"), "CASCADE"),
        foreignKey("p25_site_call_identity_bucket", List.of("channel_id"), "receiver_channel",
            List.of("id"), "CASCADE"),
        foreignKey("p25_site_call_identity_bucket",
            List.of("identity_summary_id", "radio_system_id", "identity_kind_code"),
            "radio_system_identity_summary", List.of("id", "radio_system_id", "identity_kind_code"), "CASCADE"),
        foreignKey("trunked_logical_call_identity_bucket", List.of("radio_system_id"), "radio_system",
            List.of("id"), "CASCADE"),
        foreignKey("trunked_logical_call_identity_bucket",
            List.of("identity_summary_id", "radio_system_id", "identity_kind_code"),
            "radio_system_identity_summary", List.of("id", "radio_system_id", "identity_kind_code"), "CASCADE"),
        foreignKey("trunked_signaling_activity_bucket", List.of("channel_id"), "receiver_channel",
            List.of("id"), "CASCADE"),
        foreignKey("trunked_signaling_activity_bucket", List.of("radio_system_id"), "radio_system",
            List.of("id"), "CASCADE"),
        foreignKey("p25_site_snapshot", List.of("channel_id"), "receiver_channel", List.of("id"), "CASCADE"),
        foreignKey("p25_site_bsi", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_channel", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_channel_summary", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_channel_tag", List.of("channel_id", "channel_key"), "p25_site_channel",
            List.of("channel_id", "channel_key"), "CASCADE"),
        foreignKey("p25_site_channel_tag_summary", List.of("channel_id", "channel_key"), "p25_site_channel_summary",
            List.of("channel_id", "channel_key"), "CASCADE"),
        foreignKey("p25_site_frequency_band", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_frequency_band_summary", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"),
            "CASCADE"),
        foreignKey("p25_foreign_system_band", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_foreign_system_band_summary", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"),
            "CASCADE"),
        foreignKey("p25_site_neighbor", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_neighbor_summary", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_patch_group", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"), "CASCADE"),
        foreignKey("p25_site_patch_group_summary", List.of("channel_id"), "p25_site_snapshot", List.of("channel_id"),
            "CASCADE"),
        foreignKey("p25_site_patch_group_talkgroup", List.of("channel_id", "local_patch_group_id"), "p25_site_patch_group",
            List.of("channel_id", "local_patch_group_id"), "CASCADE"),
        foreignKey("p25_site_patch_group_talkgroup_summary", List.of("channel_id", "local_patch_group_id"),
            "p25_site_patch_group_summary", List.of("channel_id", "local_patch_group_id"), "CASCADE"),
        foreignKey("p25_site_patch_group_radio", List.of("channel_id", "local_patch_group_id"), "p25_site_patch_group",
            List.of("channel_id", "local_patch_group_id"), "CASCADE"),
        foreignKey("p25_site_patch_group_radio_summary", List.of("channel_id", "local_patch_group_id"),
            "p25_site_patch_group_summary", List.of("channel_id", "local_patch_group_id"), "CASCADE"),
        foreignKey("trunked_control_channel_quality", List.of("channel_id"), "receiver_channel", List.of("id"),
            "CASCADE")
    );

    private static void upsertTrunkedSignalingMetrics(Connection connection,
                                                      ReceiverActivityRecords.ActivityEvent activity,
                                                      long channelId, long radioSystemId) throws SQLException
    {
        if(activity.action() == null || activity.action() == ReceiverActivityRecords.Action.UNKNOWN ||
            activity.action() == ReceiverActivityRecords.Action.CALL ||
            activity.action() == ReceiverActivityRecords.Action.CONTINUE)
        {
            return;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO trunked_signaling_activity_bucket(
                channel_id, radio_system_id, bucket_start_ms, %s
            ) VALUES (?, ?, ?, %s)
            ON CONFLICT(channel_id, radio_system_id, bucket_start_ms) DO UPDATE SET
                %s
            """.formatted(String.join(", ", CURRENT_SIGNALING_COLUMNS),
            CURRENT_SIGNALING_ACTIONS.stream().map(action -> "?").collect(Collectors.joining(", ")),
            actionUpdateSql("trunked_signaling_activity_bucket", CURRENT_SIGNALING_COLUMNS))))
        {
            int index = 1;
            statement.setLong(index++, channelId);
            statement.setLong(index++, radioSystemId);
            statement.setLong(index++, bucketStart(activity.observedAtEpochMilliseconds()));
            for(ReceiverActivityRecords.Action action: CURRENT_SIGNALING_ACTIONS)
            {
                statement.setInt(index++, activity.action() == action ? 1 : 0);
            }
            statement.executeUpdate();
        }
    }

    private static void upsertCallIdentityBuckets(Connection connection,
                                                  ReceiverActivityRecords.ActivityEvent activity,
                                                  long channelId) throws SQLException
    {
        long bucket = bucketStart(activity.observedAtEpochMilliseconds());
        int encrypted = activity.encryptionState().isEncrypted() ? 1 : 0;
        int protocol = TrunkedIdentityPolicy.protocolFamilyCode(activity.protocol());

        for(CallIdentity destination: destinationIdentities(activity.targetId(), activity.targetKind(),
            activity.patchMemberTalkgroupIds(), protocol, activity.identityDomain()))
        {
            upsertCallIdentityBucket(connection, channelId, bucket, IDENTITY_ROLE_DESTINATION,
                destination.kindCode(), destination.identityId(), 1, encrypted, 0, 0);
        }

        Integer source = positiveInteger(activity.sourceRadioId());

        if(source != null && (activity.receiverKind() != ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE ||
            TrunkedIdentityPolicy.isDirectoryRadio(protocol, activity.identityDomain(), source)))
        {
            upsertCallIdentityBucket(connection, channelId, bucket, IDENTITY_ROLE_SOURCE, IDENTITY_KIND_RADIO,
                source, 1, encrypted, 0, 0);
        }
    }

    private static void upsertConventionalCallOutputIdentityBuckets(
        Connection connection, ReceiverActivityRecords.ConventionalCallOutput output, long channelId,
        int protocol, int recorded, int streamed) throws SQLException
    {
        long bucket = bucketStart(output.callStartEpochMilliseconds());

        String destinationId = output.destinationId() > 0 || isNxdnNullGroup(protocol, output.targetKind(),
            output.destinationId()) ? Integer.toString(output.destinationId()) : null;
        for(CallIdentity destination: destinationIdentities(
            destinationId,
            output.targetKind(), output.patchMemberTalkgroupIds(), protocol, output.identityDomain()))
        {
            upsertCallIdentityBucket(connection, channelId, bucket, IDENTITY_ROLE_DESTINATION,
                destination.kindCode(), destination.identityId(), 0, 0, recorded, streamed);
        }

        if(output.sourceRadioId() != null && output.sourceRadioId() > 0 &&
            TrunkedIdentityPolicy.isDirectoryRadio(protocol, output.identityDomain(), output.sourceRadioId()))
        {
            upsertCallIdentityBucket(connection, channelId, bucket, IDENTITY_ROLE_SOURCE, IDENTITY_KIND_RADIO,
                output.sourceRadioId(), 0, 0, recorded, streamed);
        }
    }

    private static void upsertCallIdentityBucket(Connection connection, long channelId, long bucketStart,
                                                 int roleCode, int kindCode, int identityId, int calls,
                                                 int encrypted, int recorded, int streamed) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO conventional_call_identity_bucket (
                channel_id, bucket_start_ms, identity_role_code, identity_kind_code, identity_id,
                call_count, encrypted_count, recorded_count, streamed_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(
                channel_id, bucket_start_ms, identity_role_code, identity_kind_code, identity_id
            ) DO UPDATE SET
                call_count = conventional_call_identity_bucket.call_count + excluded.call_count,
                encrypted_count = conventional_call_identity_bucket.encrypted_count + excluded.encrypted_count,
                recorded_count = conventional_call_identity_bucket.recorded_count + excluded.recorded_count,
                streamed_count = conventional_call_identity_bucket.streamed_count + excluded.streamed_count
            """))
        {
            statement.setLong(1, channelId);
            statement.setLong(2, bucketStart);
            statement.setInt(3, roleCode);
            statement.setInt(4, kindCode);
            statement.setInt(5, identityId);
            statement.setInt(6, calls);
            statement.setInt(7, encrypted);
            statement.setInt(8, recorded);
            statement.setInt(9, streamed);
            statement.executeUpdate();
        }
    }

    private static List<CallIdentity> destinationIdentities(String targetId, String targetKind,
                                                             List<Integer> patchMembers, int protocol,
                                                             TrunkedIdentityDomain identityDomain)
    {
        Integer target = positiveInteger(targetId);
        List<CallIdentity> identities = new ArrayList<>();
        Integer kind = TrunkedIdentityPolicy.identityKindCode(targetKind);
        boolean nxdnNullGroup = isNxdnNullGroup(protocol, targetKind, parseInteger(targetId));
        boolean validTarget = target != null && kind != null &&
            TrunkedIdentityPolicy.isDirectoryIdentity(protocol, identityDomain, kind, target);

        if(nxdnNullGroup)
        {
            identities.add(new CallIdentity(IDENTITY_KIND_TALKGROUP, 0));
        }
        else if(validTarget && kind == IDENTITY_KIND_PATCH_GROUP)
        {
            identities.add(new CallIdentity(IDENTITY_KIND_PATCH_GROUP, target));
        }
        else if(validTarget && kind == IDENTITY_KIND_TALKGROUP)
        {
            identities.add(new CallIdentity(IDENTITY_KIND_TALKGROUP, target));
        }
        else if(validTarget && kind == IDENTITY_KIND_RADIO)
        {
            identities.add(new CallIdentity(IDENTITY_KIND_RADIO, target));
        }
        else
        {
            identities.add(new CallIdentity(IDENTITY_KIND_CHANNEL_OR_UNKNOWN, 0));
        }

        if(protocol == TrunkedIdentityPolicy.PROTOCOL_P25 &&
            Form.PATCH_GROUP.name().equals(targetKind) && patchMembers != null)
        {
            patchMembers.stream()
                .filter(member -> member != null && member > 0)
                .filter(member -> TrunkedIdentityPolicy.isDirectoryTalkgroup(protocol, identityDomain, member))
                .filter(member -> target == null || !member.equals(target))
                .distinct()
                .sorted()
                .map(member -> new CallIdentity(IDENTITY_KIND_TALKGROUP, member))
                .forEach(identities::add);
        }

        return identities;
    }

    private static boolean isNxdnNullGroup(int protocol, String targetKind, Integer targetId)
    {
        return protocol == PROTOCOL_NXDN && Form.TALKGROUP.name().equals(targetKind) &&
            targetId != null && targetId == 0;
    }

    private static long insertReceiverActivityEvent(Connection connection,
                                                    ReceiverActivityRecords.ActivityEvent activity,
                                                    long channelId,
                                                    RadioSystemSchema.RadioSystem radioSystem) throws SQLException
    {
        Lcn lcn = Lcn.parse(activity.lcn());
        Long activityId = null;
        RadioSystemSchema.IdentityReference sourceIdentity = radioSystem != null ?
            RadioSystemSchema.identityReference(connection, radioSystem, IDENTITY_KIND_RADIO,
                parseInteger(activity.sourceRadioId()), activity.p25SourceIdentity(),
                activity.observedAtEpochMilliseconds()) : null;
        List<RadioSystemSchema.IdentityReference> destinations = radioSystem != null ?
            RadioSystemSchema.destinationIdentityReferences(connection, radioSystem, activity.targetId(),
                activity.targetKind(), activity.patchMemberTalkgroupIds(), activity.p25TargetIdentity(),
                activity.p25PatchMemberIdentities(), activity.observedAtEpochMilliseconds()) : List.of();
        RadioSystemSchema.IdentityReference targetIdentity = destinations.isEmpty() ? null : destinations.get(0);

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO receiver_activity_event (
                channel_id, radio_system_id, observed_at_ms, action_code, event_type_code,
                source_observed_local_id, target_observed_local_id, target_kind_code,
                source_identity_summary_id, source_identity_kind_code, target_identity_summary_id,
                frequency_hz, lcn_band, lcn_number, timeslot, encryption_state, encryption_algorithm_id, encryption_key_id,
                observed_nac, observed_rfss, observed_site, source_observed_working_id,
                target_observed_working_id, source_call_uuid, duration_ms, denial_reason_code, denial_reason_vendor_specific
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING id
            """))
        {
            statement.setLong(1, channelId);
            setLong(statement, 2, radioSystem != null ? radioSystem.radioSystemId() : null);
            statement.setLong(3, activity.observedAtEpochMilliseconds());
            statement.setInt(4, actionCode(activity.action()));
            setInteger(statement, 5, eventTypeCode(activity.eventType()));
            setInteger(statement, 6, parseInteger(activity.sourceRadioId()));
            setInteger(statement, 7, parseInteger(activity.targetId()));
            setInteger(statement, 8, targetKindCode(activity.targetKind()));
            setLong(statement, 9, sourceIdentity != null ? sourceIdentity.summaryId() : null);
            statement.setInt(10, IDENTITY_KIND_RADIO);
            setLong(statement, 11, targetIdentity != null ? targetIdentity.summaryId() : null);
            setLong(statement, 12, activity.frequencyHertz());
            setInteger(statement, 13, lcn.band());
            setInteger(statement, 14, lcn.number());
            setInteger(statement, 15, activity.timeslot());
            statement.setInt(16, activity.encryptionState().code());
            setInteger(statement, 17, activity.encryptionAlgorithmId());
            setInteger(statement, 18, activity.encryptionKeyId());
            setInteger(statement, 19, activity.nac());
            setInteger(statement, 20, activity.rfss());
            setInteger(statement, 21, activity.site());
            setInteger(statement, 22, activity.sourceObservedWorkingId());
            setInteger(statement, 23, activity.targetObservedWorkingId());
            statement.setString(24, activity.action() == ReceiverActivityRecords.Action.CALL ?
                io.github.dsheirer.audio.call.SourceCallReference.fromToken(activity.activityCallToken()) : null);
            setLong(statement, 25, activity.durationMilliseconds());
            setInteger(statement, 26, activity.denialReasonCode());
            setInteger(statement, 27, activity.denialReasonVendorSpecific() == null ? null :
                activity.denialReasonVendorSpecific() ? 1 : 0);
            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    activityId = resultSet.getLong(1);
                }
            }
        }

        if(activityId == null)
        {
            throw new SQLException("SQLite did not return an activity row identifier");
        }

        insertActivityEventIdentityMembers(connection, activityId, channelId, radioSystem, destinations,
            targetIdentity != null ? targetIdentity.summaryId() : null);
        return activityId;
    }

    private static void insertActivityEventIdentityMembers(Connection connection, long activityId, long channelId,
                                                            RadioSystemSchema.RadioSystem radioSystem,
                                                            List<RadioSystemSchema.IdentityReference> destinations,
                                                            Long targetIdentityId)
        throws SQLException
    {
        if(radioSystem == null)
        {
            return;
        }
        List<RadioSystemSchema.IdentityReference> members = destinations.stream()
            .filter(identity -> identity.kindCode() == IDENTITY_KIND_TALKGROUP)
            .filter(identity -> targetIdentityId == null || identity.summaryId() != targetIdentityId)
            .toList();

        if(members.isEmpty())
        {
            return;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT OR IGNORE INTO activity_event_identity_member(
                event_id, radio_system_id, identity_summary_id, identity_kind_code, observed_local_id, channel_id)
            VALUES (?, ?, ?, ?, ?, ?)
            """))
        {
            for(RadioSystemSchema.IdentityReference member: members)
            {
                statement.setLong(1, activityId);
                statement.setLong(2, radioSystem.radioSystemId());
                statement.setLong(3, member.summaryId());
                statement.setInt(4, IDENTITY_KIND_TALKGROUP);
                setInteger(statement, 5, member.observedLocalId());
                statement.setLong(6, channelId);
                statement.addBatch();
            }

            statement.executeBatch();
        }
    }

    private static void upsertConventionalSummary(Connection connection, ReceiverActivityRecords.ActivityEvent activity,
                                                  long channelId) throws SQLException
    {
        long frequencyHertz = activity.frequencyHertz() != null && activity.frequencyHertz() > 0 ?
            activity.frequencyHertz() : 0;
        int timeslot = summaryTimeslot(activity.timeslot());

        // A decoder event can identify its saved conventional channel before it can project a frequency.
        // Keep that event out of the lifetime per-frequency directory, but count it in the compact hourly bucket so
        // dashboard action totals stay complete. Frequency zero is reserved for this aggregate-only fallback.
        if(frequencyHertz > 0)
        {
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO conventional_activity_summary (
                    channel_id, frequency_hz, timeslot, first_seen_ms, last_seen_ms, %s, encrypted_count,
                    last_event_type_code
                ) VALUES (?, ?, ?, ?, ?, %s, ?, ?)
                ON CONFLICT(channel_id, frequency_hz, timeslot) DO UPDATE SET
                    last_seen_ms = max(conventional_activity_summary.last_seen_ms, excluded.last_seen_ms),
                    %s,
                    encrypted_count = conventional_activity_summary.encrypted_count + excluded.encrypted_count,
                    last_event_type_code = coalesce(excluded.last_event_type_code, conventional_activity_summary.last_event_type_code)
                """.formatted(CURRENT_ACTION_INSERT_COLUMNS, CURRENT_ACTION_INSERT_PLACEHOLDERS,
                actionUpdateSql("conventional_activity_summary"))))
            {
                int index = 1;
                statement.setLong(index++, channelId);
                statement.setLong(index++, frequencyHertz);
                statement.setInt(index++, timeslot);
                statement.setLong(index++, activity.observedAtEpochMilliseconds());
                statement.setLong(index++, activity.observedAtEpochMilliseconds());
                index = setActionCounts(statement, index, activity);
                statement.setInt(index++, activity.encryptionState().isEncrypted() ? 1 : 0);
                setInteger(statement, index, eventTypeCode(activity.eventType()));
                statement.executeUpdate();
            }
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO conventional_activity_bucket (
                channel_id, frequency_hz, timeslot, bucket_start_ms, %s, encrypted_count
            ) VALUES (?, ?, ?, ?, %s, ?)
            ON CONFLICT(channel_id, frequency_hz, timeslot, bucket_start_ms) DO UPDATE SET
                %s,
                encrypted_count = conventional_activity_bucket.encrypted_count + excluded.encrypted_count
            """.formatted(CURRENT_ACTION_INSERT_COLUMNS, CURRENT_ACTION_INSERT_PLACEHOLDERS,
            actionUpdateSql("conventional_activity_bucket"))))
        {
            int index = 1;
            statement.setLong(index++, channelId);
            statement.setLong(index++, frequencyHertz);
            statement.setInt(index++, timeslot);
            statement.setLong(index++, bucketStart(activity.observedAtEpochMilliseconds()));
            index = setActionCounts(statement, index, activity);
            statement.setInt(index, activity.encryptionState().isEncrypted() ? 1 : 0);
            statement.executeUpdate();
        }
    }

    private static long upsertReceiverChannel(Connection connection, ReceiverChannelMetadata metadata,
                                             boolean trunked)
        throws SQLException
    {
        if(metadata == null) return 0;
        // Capture descriptive context in the same owner upsert; unchanged batches do not issue a second write.
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO receiver_channel(configuration_id,first_seen_ms,last_seen_ms,name,system_name,site_name,
                channel_kind,decoder_type,address_domain_code,alias_list_id,alias_list_name,primary_frequency_hz,
                assigned_talkgroup)
            SELECT configured.configuration_id,?,?,configured.name,configured.system_name,configured.site_name,
                configured.channel_kind,configured.decoder_type,configured.address_domain_code,
                configured.alias_list_id,coalesce(list.name,''),configured.primary_frequency_hz,
                CASE WHEN configured.decoder_type IN ('AM','NBFM') THEN
                    coalesce(json_extract(configured.config_json,'$.decodeConfiguration.talkgroup'),1) END
            FROM configuration_channel configured LEFT JOIN alias_list list ON list.id=configured.alias_list_id
            WHERE configured.configuration_id=?
            ON CONFLICT(configuration_id) DO UPDATE SET
                first_seen_ms=min(receiver_channel.first_seen_ms,excluded.first_seen_ms),
                last_seen_ms=max(receiver_channel.last_seen_ms,excluded.last_seen_ms),
                radio_system_id=CASE WHEN ? THEN receiver_channel.radio_system_id END,
                radio_system_assigned_at_ms=CASE WHEN ? THEN receiver_channel.radio_system_assigned_at_ms END,
                name=excluded.name,system_name=excluded.system_name,site_name=excluded.site_name,
                channel_kind=excluded.channel_kind,decoder_type=excluded.decoder_type,
                address_domain_code=excluded.address_domain_code,alias_list_id=excluded.alias_list_id,
                alias_list_name=excluded.alias_list_name,primary_frequency_hz=excluded.primary_frequency_hz,
                assigned_talkgroup=excluded.assigned_talkgroup
            RETURNING id
            """))
        {
            statement.setLong(1, metadata.firstSeenEpochMilliseconds());
            statement.setLong(2, metadata.lastSeenEpochMilliseconds());
            statement.setString(3, metadata.configurationId());
            statement.setBoolean(4, trunked);
            statement.setBoolean(5, trunked);
            try(ResultSet result=statement.executeQuery()) { return result.next() ? result.getLong(1) : 0; }
        }
    }

    /**
     * Rejects queued observations from a deleted or semantically replaced saved channel before any derived row is
     * created. The persisted configuration projection is the authority for topology, air-interface family and NXDN
     * address domain; decoded identifiers may never reclassify it. A P25 trunked channel's saved decoder describes
     * its control-channel receiver, not the phase of every traffic channel belonging to that system.
     */
    private static boolean configurationAccepts(Connection connection, String configurationId, int expectedKind,
                                                int expectedProtocolCode, TrunkedIdentityDomain expectedDomain)
        throws SQLException
    {
        if(configurationId == null || configurationId.isBlank())
        {
            return false;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT channel_kind, decoder_type, address_domain_code
            FROM configuration_channel
            WHERE configuration_id = ?
            """))
        {
            statement.setString(1, configurationId);
            try(ResultSet resultSet = statement.executeQuery())
            {
                if(!resultSet.next())
                {
                    return false;
                }

                int configuredKind = receiverKindCode(resultSet.getString("channel_kind"),
                    resultSet.getString("decoder_type"));
                int configuredProtocol = protocolCodeForDecoder(resultSet.getString("decoder_type"));
                int configuredDomain = resultSet.getInt("address_domain_code");
                TrunkedIdentityDomain domain = expectedDomain != null ? expectedDomain :
                    TrunkedIdentityDomain.STANDARD;
                int expectedDomainCode = switch(domain)
                {
                    case STANDARD -> 0;
                    case NXDN_TYPE_C -> 1;
                    case NXDN_TYPE_D -> 2;
                };

                return configuredKind == expectedKind &&
                    configurationProtocolOwnsObservation(configuredKind, expectedKind, configuredProtocol,
                        expectedProtocolCode) && configuredDomain == expectedDomainCode;
            }
        }
    }

    /**
     * P25 Phase 1 control channels routinely grant both Phase 1 and Phase 2 traffic. Treat those decoder values as
     * one ownership family only for a trunked site; the observation itself retains its decoded protocol/phase.
     * Conventional P25 and every other protocol remain exact matches.
     */
    private static boolean configurationProtocolOwnsObservation(int configuredKind, int expectedKind,
                                                                 int configuredProtocol, int expectedProtocol)
    {
        if(configuredProtocol == expectedProtocol)
        {
            return true;
        }

        return configuredKind == RECEIVER_TRUNKED_SITE && expectedKind == RECEIVER_TRUNKED_SITE &&
            TrunkedIdentityPolicy.protocolFamilyCode(configuredProtocol) == TrunkedIdentityPolicy.PROTOCOL_P25 &&
            TrunkedIdentityPolicy.protocolFamilyCode(expectedProtocol) == TrunkedIdentityPolicy.PROTOCOL_P25;
    }

    private static void upsertSiteSnapshot(Connection connection, ReceiverActivityRecords.SiteSnapshot snapshot,
                                           long channelId, boolean retainSiteIdentity) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_snapshot (
                channel_id, snapshot_hash, first_seen_ms, last_seen_ms, observation_count, protocol,
                nac, rfss, site, lra, active_rfss_network_connection, mfid,
                broadcast_clock_ms, micro_slots, data_service, data_access, wuid_lease_minutes, registration_service,
                tdma, voice_service, primary_frequency_hz, current_control_hz
            ) VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(channel_id) DO UPDATE SET
                snapshot_hash = coalesce(excluded.snapshot_hash, p25_site_snapshot.snapshot_hash),
                first_seen_ms = p25_site_snapshot.first_seen_ms,
                last_seen_ms = excluded.last_seen_ms,
                observation_count = p25_site_snapshot.observation_count + 1,
                protocol = coalesce(excluded.protocol, p25_site_snapshot.protocol),
                nac = coalesce(excluded.nac, p25_site_snapshot.nac),
                rfss = coalesce(excluded.rfss, p25_site_snapshot.rfss),
                site = coalesce(excluded.site, p25_site_snapshot.site),
                lra = coalesce(excluded.lra, p25_site_snapshot.lra),
                active_rfss_network_connection = coalesce(excluded.active_rfss_network_connection,
                    p25_site_snapshot.active_rfss_network_connection),
                mfid = coalesce(excluded.mfid, p25_site_snapshot.mfid),
                broadcast_clock_ms = CASE WHEN excluded.micro_slots IS NOT NULL
                    THEN excluded.broadcast_clock_ms
                    ELSE coalesce(excluded.broadcast_clock_ms, p25_site_snapshot.broadcast_clock_ms) END,
                micro_slots = coalesce(excluded.micro_slots, p25_site_snapshot.micro_slots),
                data_service = coalesce(excluded.data_service, p25_site_snapshot.data_service),
                data_access = coalesce(excluded.data_access, p25_site_snapshot.data_access),
                wuid_lease_minutes = coalesce(excluded.wuid_lease_minutes, p25_site_snapshot.wuid_lease_minutes),
                registration_service = coalesce(excluded.registration_service,
                    p25_site_snapshot.registration_service),
                tdma = coalesce(excluded.tdma, p25_site_snapshot.tdma),
                voice_service = coalesce(excluded.voice_service, p25_site_snapshot.voice_service),
                primary_frequency_hz = coalesce(excluded.primary_frequency_hz, p25_site_snapshot.primary_frequency_hz),
                current_control_hz = excluded.current_control_hz
            """))
        {
            statement.setLong(1, channelId);
            statement.setString(2, snapshot.snapshotHash());
            statement.setLong(3, snapshot.observedAtEpochMilliseconds());
            statement.setLong(4, snapshot.observedAtEpochMilliseconds());
            statement.setString(5, snapshot.protocol());
            setInteger(statement, 6, snapshot.nac());
            setInteger(statement, 7, retainSiteIdentity ? snapshot.rfss() : null);
            setInteger(statement, 8, retainSiteIdentity ? snapshot.site() : null);
            setInteger(statement, 9, snapshot.lra());
            setBoolean(statement, 10, snapshot.activeRfssNetworkConnection());
            P25NetworkConfigurationSnapshot.SiteStatus status = snapshot.siteStatus();
            setInteger(statement, 11, status != null ? status.mfid() : null);
            setLong(statement, 12, status != null ? status.broadcastClockEpochMilliseconds() : null);
            setInteger(statement, 13, status != null ? status.microSlots() : null);
            setBoolean(statement, 14, status != null ? status.dataService() : null);
            statement.setString(15, status != null ? status.dataAccess() : null);
            Integer wuidLeaseMinutes = status != null ? status.wuidLeaseMinutes() : null;
            setInteger(statement, 16, wuidLeaseMinutes != null && wuidLeaseMinutes > 0 ? wuidLeaseMinutes : null);
            setBoolean(statement, 17, status != null ? status.registrationService() : null);
            setBoolean(statement, 18, snapshot.tdma());
            setBoolean(statement, 19, status != null ? status.voiceService() : null);
            setLong(statement, 20, snapshot.primaryFrequencyHertz());
            setLong(statement, 21, snapshot.currentControlHertz());
            statement.executeUpdate();
        }
    }

    private static void upsertSiteChannelSummaries(Connection connection, ReceiverActivityRecords.SiteSnapshot snapshot,
                                                   long channelId, Map<String,SiteChannelEvidence> channels)
        throws SQLException
    {
        for(Map.Entry<String,SiteChannelEvidence> entry: channels.entrySet())
        {
            String key = entry.getKey();
            SiteChannelEvidence channel = entry.getValue();

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_channel_summary (
                    channel_id, channel_key, descriptor, downlink_hz, uplink_hz, tdma, timeslots,
                    first_seen_ms, last_seen_ms, observation_count
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(channel_id, channel_key) DO UPDATE SET
                    descriptor = coalesce(excluded.descriptor, p25_site_channel_summary.descriptor),
                    downlink_hz = coalesce(excluded.downlink_hz, p25_site_channel_summary.downlink_hz),
                    uplink_hz = coalesce(excluded.uplink_hz, p25_site_channel_summary.uplink_hz),
                    tdma = coalesce(excluded.tdma, p25_site_channel_summary.tdma),
                    timeslots = coalesce(excluded.timeslots, p25_site_channel_summary.timeslots),
                    last_seen_ms = max(p25_site_channel_summary.last_seen_ms, excluded.last_seen_ms),
                    observation_count = p25_site_channel_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_site_channel_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setString(2, key);
                statement.setString(3, channel.descriptor());
                setLong(statement, 4, channel.downlink());
                setLong(statement, 5, channel.uplink());
                setBoolean(statement, 6, channel.tdma());
                setInteger(statement, 7, channel.timeslots());
                statement.setLong(8, siteFactTimestamp(channel.observedAtMs(), snapshot));
                statement.setLong(9, siteFactTimestamp(channel.observedAtMs(), snapshot));
                statement.executeUpdate();
            }

            for(ChannelTag tag: channel.summaryTags())
            {
                upsertSiteChannelTagSummary(connection, channelId, key, tag,
                    siteFactTimestamp(channel.tagObservedAtMs().get(tag), snapshot));
            }
        }
    }

    /**
     * Adds voice and data service evidence learned from control-channel grants to the site's durable channel inventory.
     * RF/site snapshots intentionally contain only stable network facts, so grant observations are projected here
     * without feeding dynamic traffic back into the network stabilizer.
     */
    static void upsertGrantedChannelSummary(Connection connection,
                                            ReceiverActivityRecords.ChannelFact fact) throws SQLException
    {
        Lcn lcn = Lcn.parse(fact.lcn());
        ChannelTag serviceTag = fact.serviceTag();

        if(fact.configurationId() == null || fact.configurationId().isBlank() || fact.frequencyHertz() <= 0 ||
            lcn.band() == null || lcn.number() == null || serviceTag == null)
        {
            return;
        }

        if(!isCurrentP25SiteGeneration(connection, fact))
        {
            return;
        }

        long channelId = selectReceiverChannelId(connection, fact.configurationId());
        String channelKey = lcn.channelKey();
        boolean tdma = fact.tdma();

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_channel_summary (
                channel_id, channel_key, descriptor, downlink_hz, uplink_hz, tdma, timeslots,
                first_seen_ms, last_seen_ms, observation_count
            ) VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, 1)
            ON CONFLICT(channel_id, channel_key) DO UPDATE SET
                descriptor = coalesce(p25_site_channel_summary.descriptor, excluded.descriptor),
                downlink_hz = coalesce(excluded.downlink_hz, p25_site_channel_summary.downlink_hz),
                tdma = max(coalesce(p25_site_channel_summary.tdma, 0), excluded.tdma),
                timeslots = max(coalesce(p25_site_channel_summary.timeslots, 1), excluded.timeslots),
                last_seen_ms = max(p25_site_channel_summary.last_seen_ms, excluded.last_seen_ms),
                observation_count = p25_site_channel_summary.observation_count + 1
            """))
        {
            statement.setLong(1, channelId);
            statement.setString(2, channelKey);
            statement.setString(3, channelKey);
            statement.setLong(4, fact.frequencyHertz());
            statement.setInt(5, tdma ? 1 : 0);
            statement.setInt(6, Math.max(1, fact.timeslots()));
            statement.setLong(7, fact.observedAtEpochMilliseconds());
            statement.setLong(8, fact.observedAtEpochMilliseconds());
            statement.executeUpdate();
        }

        upsertChannelTagSummary(connection, channelId, channelKey, serviceTag,
            fact.observedAtEpochMilliseconds(), 1);
    }

    private static void upsertChannelTagSummary(Connection connection, long channelId, String channelKey,
                                                ChannelTag tag, long timestamp, int observations)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_channel_tag_summary
                (channel_id, channel_key, tag, first_seen_ms, last_seen_ms, observation_count)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(channel_id, channel_key, tag) DO UPDATE SET
                last_seen_ms = max(p25_site_channel_tag_summary.last_seen_ms, excluded.last_seen_ms),
                observation_count = p25_site_channel_tag_summary.observation_count + excluded.observation_count
            """))
        {
            statement.setLong(1, channelId);
            statement.setString(2, channelKey);
            statement.setString(3, tag.name());
            statement.setLong(4, timestamp);
            statement.setLong(5, timestamp);
            statement.setInt(6, Math.max(1, observations));
            statement.executeUpdate();
        }
    }

    private static long siteFactTimestamp(Long observedAt, ReceiverActivityRecords.SiteSnapshot snapshot)
    {
        return observedAt != null && observedAt > 0 ? observedAt : snapshot.observedAtEpochMilliseconds();
    }

    private static void upsertSiteChannelTagSummary(Connection connection, long channelId, String key,
                                                   ChannelTag tag, long timestamp) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_channel_tag_summary
                (channel_id, channel_key, tag, first_seen_ms, last_seen_ms, observation_count)
            VALUES (?, ?, ?, ?, ?, 1)
            ON CONFLICT(channel_id, channel_key, tag) DO UPDATE SET
                last_seen_ms = excluded.last_seen_ms,
                observation_count = p25_site_channel_tag_summary.observation_count + 1
            WHERE excluded.last_seen_ms > p25_site_channel_tag_summary.last_seen_ms
            """))
        {
            statement.setLong(1, channelId);
            statement.setString(2, key);
            statement.setString(3, tag.name());
            statement.setLong(4, timestamp);
            statement.setLong(5, timestamp);
            statement.executeUpdate();
        }
    }

    private static void upsertSiteFrequencyBandSummaries(Connection connection,
                                                         ReceiverActivityRecords.SiteSnapshot snapshot,
                                                         long channelId)
        throws SQLException
    {
        if(snapshot.frequencyBands() == null)
        {
            return;
        }

        for(P25NetworkConfigurationSnapshot.FrequencyBand band: snapshot.frequencyBands())
        {
            if(band == null || band.band() == null)
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_frequency_band_summary (
                    channel_id, band, first_seen_ms, last_seen_ms, observation_count, tdma, base_hz, bandwidth,
                    spacing_hz, transmit_offset_hz, timeslots
                ) VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(channel_id, band) DO UPDATE SET
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_site_frequency_band_summary.observation_count + 1,
                    tdma = coalesce(excluded.tdma, p25_site_frequency_band_summary.tdma),
                    base_hz = coalesce(excluded.base_hz, p25_site_frequency_band_summary.base_hz),
                    bandwidth = coalesce(excluded.bandwidth, p25_site_frequency_band_summary.bandwidth),
                    spacing_hz = coalesce(excluded.spacing_hz, p25_site_frequency_band_summary.spacing_hz),
                    transmit_offset_hz = coalesce(excluded.transmit_offset_hz, p25_site_frequency_band_summary.transmit_offset_hz),
                    timeslots = coalesce(excluded.timeslots, p25_site_frequency_band_summary.timeslots)
                WHERE excluded.last_seen_ms > p25_site_frequency_band_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setInt(2, band.band());
                statement.setLong(3, siteFactTimestamp(band.observedAtMs(), snapshot));
                statement.setLong(4, siteFactTimestamp(band.observedAtMs(), snapshot));
                setBoolean(statement, 5, band.tdma());
                setLong(statement, 6, band.base());
                setInteger(statement, 7, band.bandwidth());
                setLong(statement, 8, band.spacing());
                setLong(statement, 9, band.transmitOffset());
                setInteger(statement, 10, band.timeslots());
                statement.executeUpdate();
            }
        }
    }

    private static void upsertSiteNeighborSummaries(Connection connection,
                                                    ReceiverActivityRecords.SiteSnapshot snapshot, long channelId)
        throws SQLException
    {
        if(snapshot.neighborSites() == null)
        {
            return;
        }

        for(P25NetworkConfigurationSnapshot.NeighborSite neighbor: snapshot.neighborSites())
        {
            String key = neighborKey(neighbor);

            if(key == null)
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_neighbor_summary (
                    channel_id, neighbor_key, system_id, rfss, site, lra, channel_descriptor, downlink_hz,
                    uplink_hz, status, first_seen_ms, last_seen_ms, observation_count
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(channel_id, neighbor_key) DO UPDATE SET
                    system_id = coalesce(excluded.system_id, p25_site_neighbor_summary.system_id),
                    rfss = coalesce(excluded.rfss, p25_site_neighbor_summary.rfss),
                    site = coalesce(excluded.site, p25_site_neighbor_summary.site),
                    lra = coalesce(excluded.lra, p25_site_neighbor_summary.lra),
                    channel_descriptor = coalesce(excluded.channel_descriptor, p25_site_neighbor_summary.channel_descriptor),
                    downlink_hz = coalesce(excluded.downlink_hz, p25_site_neighbor_summary.downlink_hz),
                    uplink_hz = coalesce(excluded.uplink_hz, p25_site_neighbor_summary.uplink_hz),
                    status = coalesce(excluded.status, p25_site_neighbor_summary.status),
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_site_neighbor_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_site_neighbor_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setString(2, key);
                setInteger(statement, 3, neighbor.system());
                setInteger(statement, 4, neighbor.rfss());
                setInteger(statement, 5, neighbor.site());
                setInteger(statement, 6, neighbor.lra());
                statement.setString(7, neighbor.channel());
                setLong(statement, 8, neighbor.downlink());
                setLong(statement, 9, neighbor.uplink());
                statement.setString(10, neighbor.status());
                statement.setLong(11, siteFactTimestamp(neighbor.observedAtMs(), snapshot));
                statement.setLong(12, siteFactTimestamp(neighbor.observedAtMs(), snapshot));
                statement.executeUpdate();
            }
        }
    }

    private static void upsertForeignSystemBandSummaries(Connection connection,
                                                         ReceiverActivityRecords.SiteSnapshot snapshot,
                                                         long channelId)
        throws SQLException
    {
        for(P25NetworkConfigurationSnapshot.ForeignSystemBand band: list(snapshot.foreignSystemBands()))
        {
            if(!isValidForeignSystemBand(band))
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_foreign_system_band_summary (
                    channel_id, foreign_wacn, foreign_system_id, band, channel_type, base_hz, spacing_hz,
                    transmit_offset_hz, first_seen_ms, last_seen_ms, observation_count
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(channel_id, foreign_wacn, foreign_system_id, band) DO UPDATE SET
                    channel_type = excluded.channel_type,
                    base_hz = coalesce(excluded.base_hz, p25_foreign_system_band_summary.base_hz),
                    spacing_hz = coalesce(excluded.spacing_hz, p25_foreign_system_band_summary.spacing_hz),
                    transmit_offset_hz = coalesce(excluded.transmit_offset_hz,
                        p25_foreign_system_band_summary.transmit_offset_hz),
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_foreign_system_band_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_foreign_system_band_summary.last_seen_ms
                """))
            {
                setForeignSystemBand(statement, channelId, band);
                statement.setLong(9, siteFactTimestamp(band.observedAtMs(), snapshot));
                statement.setLong(10, siteFactTimestamp(band.observedAtMs(), snapshot));
                statement.executeUpdate();
            }
        }
    }

    private static void upsertSitePatchSummaries(Connection connection,
                                                 ReceiverActivityRecords.SiteSnapshot snapshot, long channelId)
        throws SQLException
    {
        if(snapshot.patchGroups() == null)
        {
            return;
        }

        for(P25NetworkConfigurationSnapshot.PatchGroup patchGroup: snapshot.patchGroups())
        {
            if(patchGroup == null || patchGroup.localPatchGroupId() == null)
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group_summary (
                    channel_id, local_patch_group_id, version, first_seen_ms, last_seen_ms, observation_count, regroup_type
                ) VALUES (?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT(channel_id, local_patch_group_id) DO UPDATE SET
                    version = coalesce(excluded.version, p25_site_patch_group_summary.version),
                    regroup_type = excluded.regroup_type,
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_site_patch_group_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_site_patch_group_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setInt(2, patchGroup.localPatchGroupId());
                setInteger(statement, 3, patchGroup.version());
                statement.setLong(4, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.setLong(5, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.setInt(6, patchGroup.regroupType());
                statement.executeUpdate();
            }

            upsertSitePatchTalkgroupSummaries(connection, snapshot, channelId, patchGroup);
            upsertSitePatchRadioSummaries(connection, snapshot, channelId, patchGroup);
        }
    }

    private static void upsertSitePatchTalkgroupSummaries(Connection connection,
        ReceiverActivityRecords.SiteSnapshot snapshot, long channelId,
        P25NetworkConfigurationSnapshot.PatchGroup patchGroup)
        throws SQLException
    {
        if(patchGroup.localTalkgroupIds() == null)
        {
            return;
        }

        for(Integer talkgroup: patchGroup.localTalkgroupIds())
        {
            if(talkgroup == null)
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group_talkgroup_summary (
                    channel_id, local_patch_group_id, local_talkgroup_id,
                    first_seen_ms, last_seen_ms, observation_count
                ) VALUES (?, ?, ?, ?, ?, 1)
                ON CONFLICT(channel_id, local_patch_group_id, local_talkgroup_id) DO UPDATE SET
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_site_patch_group_talkgroup_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_site_patch_group_talkgroup_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setInt(2, patchGroup.localPatchGroupId());
                statement.setInt(3, talkgroup);
                statement.setLong(4, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.setLong(5, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.executeUpdate();
            }
        }
    }

    private static void upsertSitePatchRadioSummaries(Connection connection,
        ReceiverActivityRecords.SiteSnapshot snapshot, long channelId,
        P25NetworkConfigurationSnapshot.PatchGroup patchGroup)
        throws SQLException
    {
        if(patchGroup.localRadioIds() == null)
        {
            return;
        }

        for(Integer radio: patchGroup.localRadioIds())
        {
            if(radio == null)
            {
                continue;
            }

            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group_radio_summary (
                    channel_id, local_patch_group_id, local_radio_id,
                    first_seen_ms, last_seen_ms, observation_count
                ) VALUES (?, ?, ?, ?, ?, 1)
                ON CONFLICT(channel_id, local_patch_group_id, local_radio_id) DO UPDATE SET
                    last_seen_ms = excluded.last_seen_ms,
                    observation_count = p25_site_patch_group_radio_summary.observation_count + 1
                WHERE excluded.last_seen_ms > p25_site_patch_group_radio_summary.last_seen_ms
                """))
            {
                statement.setLong(1, channelId);
                statement.setInt(2, patchGroup.localPatchGroupId());
                statement.setInt(3, radio);
                statement.setLong(4, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.setLong(5, siteFactTimestamp(patchGroup.observedAtMs(), snapshot));
                statement.executeUpdate();
            }
        }
    }

    private static SiteSnapshotState siteSnapshotState(Connection connection, long channelId)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(
            """
            SELECT site.snapshot_hash, site.last_seen_ms, site.rfss, site.site
            FROM p25_site_snapshot site
            WHERE site.channel_id = ?
            """))
        {
            statement.setLong(1, channelId);

            try(ResultSet resultSet = statement.executeQuery())
            {
                return resultSet.next() ? new SiteSnapshotState(resultSet.getString("snapshot_hash"),
                    resultSet.getLong("last_seen_ms"), nullableInteger(resultSet, "rfss"),
                    nullableInteger(resultSet, "site")) : null;
            }
        }
    }

    private static boolean isCurrentP25SiteGeneration(Connection connection,
                                                       ReceiverActivityRecords.ChannelFact fact)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT 1
            FROM receiver_channel channel
            JOIN configuration_channel configured
              ON configured.configuration_id = channel.configuration_id
            JOIN p25_site_snapshot site ON site.channel_id = channel.id
            WHERE channel.configuration_id = ?
              AND configured.channel_kind = 'TRUNKED'
              AND configured.decoder_type IN ('P25_PHASE1', 'P25_PHASE2')
              AND ? >= channel.first_seen_ms
            LIMIT 1
            """))
        {
            statement.setString(1, fact.configurationId());
            statement.setLong(2, fact.observedAtEpochMilliseconds());

            try(ResultSet resultSet = statement.executeQuery())
            {
                return resultSet.next();
            }
        }
    }

    private static void replaceCurrentSiteFacts(Connection connection, ReceiverActivityRecords.SiteSnapshot snapshot,
                                                long channelId, Map<String,SiteChannelEvidence> channels)
        throws SQLException
    {
        clearCurrentSiteFacts(connection, channelId);

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_channel
                (channel_id, channel_key, descriptor, downlink_hz, uplink_hz, tdma, timeslots, confirmed_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(channel_id, channel_key) DO UPDATE SET
                descriptor = coalesce(excluded.descriptor, p25_site_channel.descriptor),
                downlink_hz = coalesce(excluded.downlink_hz, p25_site_channel.downlink_hz),
                uplink_hz = coalesce(excluded.uplink_hz, p25_site_channel.uplink_hz),
                tdma = coalesce(excluded.tdma, p25_site_channel.tdma),
                timeslots = coalesce(excluded.timeslots, p25_site_channel.timeslots),
                confirmed_at_ms = max(excluded.confirmed_at_ms, p25_site_channel.confirmed_at_ms)
            """))
        {
            for(Map.Entry<String,SiteChannelEvidence> entry: channels.entrySet())
            {
                SiteChannelEvidence channel = entry.getValue();
                statement.setLong(1, channelId);
                statement.setString(2, entry.getKey());
                statement.setString(3, channel.descriptor());
                setLong(statement, 4, channel.downlink());
                setLong(statement, 5, channel.uplink());
                setBoolean(statement, 6, channel.tdma());
                setInteger(statement, 7, channel.timeslots());
                statement.setLong(8, siteFactTimestamp(channel.observedAtMs(), snapshot));
                statement.addBatch();
            }

            statement.executeBatch();
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_channel_tag (channel_id, channel_key, tag, confirmed_at_ms)
            VALUES (?, ?, ?, ?)
            """))
        {
            for(Map.Entry<String,SiteChannelEvidence> entry: channels.entrySet())
            {
                for(ChannelTag tag: entry.getValue().currentTags())
                {
                    statement.setLong(1, channelId);
                    statement.setString(2, entry.getKey());
                    statement.setString(3, tag.name());
                    statement.setLong(4, siteFactTimestamp(entry.getValue().tagObservedAtMs().get(tag.asHistoricalEvidence()), snapshot));
                    statement.addBatch();
                }
            }

            statement.executeBatch();
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_frequency_band
                (channel_id, band, tdma, base_hz, bandwidth, spacing_hz, transmit_offset_hz, timeslots, confirmed_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """))
        {
            for(P25NetworkConfigurationSnapshot.FrequencyBand band: list(snapshot.frequencyBands()))
            {
                if(band != null && band.band() != null)
                {
                    statement.setLong(1, channelId);
                    statement.setInt(2, band.band());
                    setBoolean(statement, 3, band.tdma());
                    setLong(statement, 4, band.base());
                    setInteger(statement, 5, band.bandwidth());
                    setLong(statement, 6, band.spacing());
                    setLong(statement, 7, band.transmitOffset());
                    setInteger(statement, 8, band.timeslots());
                    statement.setLong(9, siteFactTimestamp(band.observedAtMs(), snapshot));
                    statement.addBatch();
                }
            }

            statement.executeBatch();
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_site_neighbor
                (channel_id, neighbor_key, system_id, rfss, site, lra, channel_descriptor, downlink_hz, uplink_hz,
                 status, confirmed_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """))
        {
            for(P25NetworkConfigurationSnapshot.NeighborSite neighbor: list(snapshot.neighborSites()))
            {
                String key = neighborKey(neighbor);

                if(key != null)
                {
                    statement.setLong(1, channelId);
                    statement.setString(2, key);
                    setInteger(statement, 3, neighbor.system());
                    setInteger(statement, 4, neighbor.rfss());
                    setInteger(statement, 5, neighbor.site());
                    setInteger(statement, 6, neighbor.lra());
                    statement.setString(7, neighbor.channel());
                    setLong(statement, 8, neighbor.downlink());
                    setLong(statement, 9, neighbor.uplink());
                    statement.setString(10, neighbor.status());
                    statement.setLong(11, siteFactTimestamp(neighbor.observedAtMs(), snapshot));
                    statement.addBatch();
                }
            }

            statement.executeBatch();
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO p25_foreign_system_band
                (channel_id, foreign_wacn, foreign_system_id, band, channel_type, base_hz, spacing_hz,
                 transmit_offset_hz, confirmed_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """))
        {
            for(P25NetworkConfigurationSnapshot.ForeignSystemBand band: list(snapshot.foreignSystemBands()))
            {
                if(isValidForeignSystemBand(band))
                {
                    setForeignSystemBand(statement, channelId, band);
                    statement.setLong(9, siteFactTimestamp(band.observedAtMs(), snapshot));
                    statement.addBatch();
                }
            }

            statement.executeBatch();
        }

        try(PreparedStatement group = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group
                    (channel_id, local_patch_group_id, version, confirmed_at_ms, regroup_type) VALUES (?, ?, ?, ?, ?)
                """);
            PreparedStatement talkgroup = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group_talkgroup
                    (channel_id, local_patch_group_id, local_talkgroup_id, confirmed_at_ms) VALUES (?, ?, ?, ?)
                """);
            PreparedStatement radio = connection.prepareStatement("""
                INSERT INTO p25_site_patch_group_radio
                    (channel_id, local_patch_group_id, local_radio_id, confirmed_at_ms) VALUES (?, ?, ?, ?)
                """))
        {
            for(P25NetworkConfigurationSnapshot.PatchGroup patch: list(snapshot.patchGroups()))
            {
                if(patch == null || patch.localPatchGroupId() == null)
                {
                    continue;
                }

                group.setLong(1, channelId);
                group.setInt(2, patch.localPatchGroupId());
                setInteger(group, 3, patch.version());
                group.setLong(4, siteFactTimestamp(patch.observedAtMs(), snapshot));
                group.setInt(5, patch.regroupType());
                group.addBatch();

                for(Integer member: list(patch.localTalkgroupIds()))
                {
                    if(member != null)
                    {
                        talkgroup.setLong(1, channelId);
                        talkgroup.setInt(2, patch.localPatchGroupId());
                        talkgroup.setInt(3, member);
                        talkgroup.setLong(4, siteFactTimestamp(patch.observedAtMs(), snapshot));
                        talkgroup.addBatch();
                    }
                }

                for(Integer member: list(patch.localRadioIds()))
                {
                    if(member != null)
                    {
                        radio.setLong(1, channelId);
                        radio.setInt(2, patch.localPatchGroupId());
                        radio.setInt(3, member);
                        radio.setLong(4, siteFactTimestamp(patch.observedAtMs(), snapshot));
                        radio.addBatch();
                    }
                }
            }

            group.executeBatch();
            talkgroup.executeBatch();
            radio.executeBatch();
        }
    }

    private static void clearCurrentSiteFacts(Connection connection, long channelId) throws SQLException
    {
        for(String table: List.of("p25_site_patch_group_radio", "p25_site_patch_group_talkgroup",
            "p25_site_patch_group", "p25_site_neighbor", "p25_foreign_system_band", "p25_site_frequency_band",
            "p25_site_channel_tag", "p25_site_channel"))
        {
            try(PreparedStatement statement = connection.prepareStatement("DELETE FROM " + table + " WHERE channel_id = ?"))
            {
                statement.setLong(1, channelId);
                statement.executeUpdate();
            }
        }
    }

    private static void confirmCurrentSiteFacts(Connection connection, ReceiverActivityRecords.SiteSnapshot snapshot,
                                                long channelId)
        throws SQLException
    {
        replaceCurrentSiteFacts(connection, snapshot, channelId, mergeSiteChannels(snapshot));
    }

    private static <T> List<T> list(List<T> values)
    {
        return values != null ? values : List.of();
    }

    private static boolean isValidForeignSystemBand(P25NetworkConfigurationSnapshot.ForeignSystemBand band)
    {
        return band != null && band.wacn() != null && band.wacn() >= 0 && band.wacn() <= 0xFFFFF &&
            band.system() != null && band.system() >= 0 && band.system() <= 0xFFF &&
            band.band() != null && band.band() >= 0 && band.band() <= 0xF &&
            band.channelType() != null && band.channelType() >= 0 && band.channelType() <= 5;
    }

    private static void setForeignSystemBand(PreparedStatement statement, long channelId,
                                             P25NetworkConfigurationSnapshot.ForeignSystemBand band)
        throws SQLException
    {
        statement.setLong(1, channelId);
        statement.setInt(2, band.wacn());
        statement.setInt(3, band.system());
        statement.setInt(4, band.band());
        statement.setInt(5, band.channelType());
        setLong(statement, 6, band.base());
        setLong(statement, 7, band.spacing());
        setLong(statement, 8, band.transmitOffset());
    }

    private static long selectReceiverChannelId(Connection connection, String configurationId) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(
            "SELECT id FROM receiver_channel WHERE configuration_id = ?"))
        {
            statement.setString(1, configurationId);

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    return resultSet.getLong(1);
                }
            }
        }

        throw new SQLException("Missing receiver_channel row for saved channel [" + configurationId + "]");
    }

    private static ReceiverChannelState receiverChannelState(Connection connection, String configurationId)
        throws SQLException
    {
        if(configurationId == null || configurationId.isBlank())
        {
            return null;
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT channel.id, channel.radio_system_id, channel.radio_system_assigned_at_ms,
                system.p25_wacn, system.p25_system_id,
                channel.first_seen_ms, channel.last_seen_ms, configured.channel_kind,
                configured.decoder_type
            FROM receiver_channel channel
            JOIN configuration_channel configured
              ON configured.configuration_id = channel.configuration_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            WHERE channel.configuration_id = ?
            """))
        {
            statement.setString(1, configurationId);

            try(ResultSet resultSet = statement.executeQuery())
            {
                return resultSet.next() ?
                    new ReceiverChannelState(resultSet.getLong("id"),
                        receiverKindCode(resultSet.getString("channel_kind"),
                            resultSet.getString("decoder_type")),
                        protocolCodeForDecoder(resultSet.getString("decoder_type")),
                        nullableLong(resultSet, "radio_system_id"),
                        nullableInteger(resultSet, "p25_wacn"), nullableInteger(resultSet, "p25_system_id"),
                        resultSet.getLong("first_seen_ms"),
                        resultSet.getLong("last_seen_ms"),
                        nullableLong(resultSet, "radio_system_assigned_at_ms")) : null;
            }
        }
    }

    private static int clearP25SiteProjection(Connection connection, long channelId) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(
            "DELETE FROM p25_site_snapshot WHERE channel_id = ?"))
        {
            statement.setLong(1, channelId);
            return statement.executeUpdate();
        }
    }

    private static ReceiverChannelIdentity selectReceiverChannelIdentity(Connection connection,
                                                                          String configurationId)
        throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT channel.id, channel.radio_system_id, channel.first_seen_ms,
                channel.radio_system_assigned_at_ms,
                system.p25_wacn, system.p25_system_id, configured.channel_kind,
                configured.decoder_type, configured.primary_frequency_hz
            FROM receiver_channel channel
            JOIN configuration_channel configured
              ON configured.configuration_id = channel.configuration_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            WHERE channel.configuration_id = ?
            """))
        {
            statement.setString(1, configurationId);

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next())
                {
                    long primaryFrequency = resultSet.getLong("primary_frequency_hz");
                    Long nullablePrimaryFrequency = resultSet.wasNull() ? null : primaryFrequency;
                    return new ReceiverChannelIdentity(resultSet.getLong("id"),
                        nullableLong(resultSet, "radio_system_id"),
                        receiverKindCode(resultSet.getString("channel_kind"),
                            resultSet.getString("decoder_type")),
                        protocolCodeForDecoder(resultSet.getString("decoder_type")),
                        nullablePrimaryFrequency, resultSet.getLong("first_seen_ms"),
                        nullableLong(resultSet, "radio_system_assigned_at_ms"),
                        nullableInteger(resultSet, "p25_wacn"), nullableInteger(resultSet, "p25_system_id"));
                }

                return null;
            }
        }
    }

    private static boolean matchesReceiverChannel(ReceiverChannelIdentity channel, int kindCode,
                                                  int protocolFamilyCode)
    {
        return channel != null && channel.kindCode() == kindCode &&
            TrunkedIdentityPolicy.protocolFamilyCode(channel.protocolCode()) == protocolFamilyCode;
    }

    private static boolean matchesCurrentP25Generation(ReceiverChannelIdentity channel,
                                                       ReceiverActivityRecords.ActivityEvent activity)
    {
        if(channel == null || channel.p25Wacn() == null)
        {
            return true;
        }

        //A complete native identity owns its historical attribution. RadioSystemSchema applies the monotonic guard
        //that prevents an older native system from becoming this channel's current assignment again.
        if(activity.wacn() != null && activity.systemId() != null)
        {
            return true;
        }

        if((activity.wacn() != null && !activity.wacn().equals(channel.p25Wacn())) ||
            (activity.systemId() != null && !activity.systemId().equals(channel.p25SystemId())))
        {
            return false;
        }

        boolean exactIdentity = activity.wacn() != null && activity.wacn().equals(channel.p25Wacn()) &&
            activity.systemId() != null && activity.systemId().equals(channel.p25SystemId());
        return exactIdentity || channel.radioSystemAssignedAtEpochMilliseconds() == null ||
            activity.observedAtEpochMilliseconds() >= channel.radioSystemAssignedAtEpochMilliseconds();
    }

    private static ForeignKeyDefinition foreignKey(String table, List<String> columns, String parentTable,
                                                    List<String> parentColumns, String onDelete)
    {
        return new ForeignKeyDefinition(table, columns, parentTable, parentColumns, onDelete);
    }

    private static void validateRequiredForeignKeys(Connection connection) throws SQLException
    {
        for(ForeignKeyDefinition expected: REQUIRED_FOREIGN_KEYS)
        {
            List<ObservedForeignKey> observed = observedForeignKeys(connection, expected.table());

            if(observed.stream().noneMatch(expected::matches))
            {
                throw new SQLException("SQLite schema is missing required foreign key for table [" +
                    expected.table() + "]: " + expected.columns() + " -> " + expected.parentTable() +
                    expected.parentColumns() + " ON DELETE " + expected.onDelete());
            }
        }
    }

    private static List<ObservedForeignKey> observedForeignKeys(Connection connection, String table)
        throws SQLException
    {
        Map<Integer,ObservedForeignKeyBuilder> builders = new LinkedHashMap<>();
        String escapedTable = table.replace("'", "''");

        try(Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery("""
                SELECT id, seq, "table", "from", "to", on_delete
                FROM pragma_foreign_key_list('%s')
                ORDER BY id, seq
                """.formatted(escapedTable)))
        {
            while(resultSet.next())
            {
                int id = resultSet.getInt("id");
                ObservedForeignKeyBuilder builder = builders.computeIfAbsent(id,
                    ignored -> new ObservedForeignKeyBuilder(resultSetString(resultSet, "table"),
                        resultSetString(resultSet, "on_delete")));
                builder.add(resultSet.getInt("seq"), resultSetString(resultSet, "from"),
                    resultSetString(resultSet, "to"));
            }
        }

        return builders.values().stream().map(ObservedForeignKeyBuilder::build).toList();
    }

    private static String resultSetString(ResultSet resultSet, String column)
    {
        try
        {
            return resultSet.getString(column);
        }
        catch(SQLException e)
        {
            throw new IllegalStateException("Unable to inspect SQLite foreign key column " + column, e);
        }
    }

    private static void validateIndexColumns(Connection connection, String index, List<String> expected)
        throws SQLException
    {
        List<String> actual = new ArrayList<>();

        try(Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery("PRAGMA index_info(" + index + ")"))
        {
            while(resultSet.next())
            {
                actual.add(resultSet.getString("name"));
            }
        }

        if(!actual.equals(expected))
        {
            throw new SQLException("SQLite schema has incorrect columns for index [" + index + "]: " + actual);
        }
    }

    private static void validatePositiveMetadataTimestamp(Connection connection, String key) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT CAST(value AS INTEGER) FROM database_metadata WHERE key = ?
            """))
        {
            statement.setString(1, key);

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(resultSet.next() && resultSet.getLong(1) > 0)
                {
                    return;
                }
            }
        }

        throw new SQLException("SQLite schema metadata [" + key + "] is missing or not a positive timestamp");
    }

    private record ForeignKeyDefinition(String table, List<String> columns, String parentTable,
                                        List<String> parentColumns, String onDelete)
    {
        private ForeignKeyDefinition
        {
            columns = List.copyOf(columns);
            parentColumns = List.copyOf(parentColumns);

            if(columns.isEmpty() || columns.size() != parentColumns.size())
            {
                throw new IllegalArgumentException("Foreign-key columns must have matching non-empty shapes");
            }
        }

        private boolean matches(ObservedForeignKey observed)
        {
            return parentTable.equals(observed.parentTable()) && onDelete.equals(observed.onDelete()) &&
                columns.equals(observed.columns()) && parentColumns.equals(observed.parentColumns());
        }
    }

    private record ObservedForeignKey(String parentTable, String onDelete, List<String> columns,
                                      List<String> parentColumns)
    {
    }

    private static final class ObservedForeignKeyBuilder
    {
        private final String mParentTable;
        private final String mOnDelete;
        private final List<String> mColumns = new ArrayList<>();
        private final List<String> mParentColumns = new ArrayList<>();

        private ObservedForeignKeyBuilder(String parentTable, String onDelete)
        {
            mParentTable = parentTable;
            mOnDelete = onDelete;
        }

        private void add(int sequence, String column, String parentColumn)
        {
            if(sequence != mColumns.size())
            {
                throw new IllegalStateException("Unexpected SQLite foreign-key column sequence " + sequence);
            }

            mColumns.add(column);
            mParentColumns.add(parentColumn);
        }

        private ObservedForeignKey build()
        {
            return new ObservedForeignKey(mParentTable, mOnDelete, List.copyOf(mColumns),
                List.copyOf(mParentColumns));
        }
    }

    private static SqliteSchemaValidator.Table table(String name, String... columns)
    {
        return new SqliteSchemaValidator.Table(name, columns);
    }

    private static SqliteSchemaValidator.Table tableWithActions(String name, String... columns)
    {
        List<String> list = new ArrayList<>(List.of(columns));
        int insertionPoint = list.indexOf("encrypted_count");

        if(insertionPoint < 0)
        {
            insertionPoint = list.indexOf("recorded_count");
        }

        if(insertionPoint < 0)
        {
            insertionPoint = list.indexOf("last_event_type_code");
        }

        if(insertionPoint < 0)
        {
            insertionPoint = list.size();
        }

        list.addAll(insertionPoint, ACTION_COUNT_COLUMNS);
        list.addAll(NEW_ACTION_COUNT_COLUMNS);
        return new SqliteSchemaValidator.Table(name, list);
    }

    private static SqliteSchemaValidator.Table tableWithTrunkedSignalingActions(String name, String... columns)
    {
        List<String> list = new ArrayList<>(List.of(columns));
        list.addAll(TRUNKED_SIGNALING_ACTION_COUNT_COLUMNS);
        list.addAll(NEW_ACTION_COUNT_COLUMNS);
        return new SqliteSchemaValidator.Table(name, list);
    }

    private static SqliteSchemaValidator.Table tableWithActionsBeforeLastEvent(String name, String... columns)
    {
        List<String> list = new ArrayList<>(List.of(columns));
        int insertionPoint = list.indexOf("last_event_type_code");

        if(insertionPoint < 0)
        {
            throw new IllegalArgumentException("Expected last_event_type_code column for table " + name);
        }

        list.addAll(insertionPoint, ACTION_COUNT_COLUMNS);
        list.addAll(NEW_ACTION_COUNT_COLUMNS);
        return new SqliteSchemaValidator.Table(name, list);
    }

    private static String actionUpdateSql(String table)
    {
        return actionUpdateSql(table, CURRENT_ACTION_COUNT_COLUMNS);
    }

    private static String actionUpdateSql(String table, List<String> columns)
    {
        return columns.stream()
            .map(column -> column + " = " + table + "." + column + " + excluded." + column)
            .collect(Collectors.joining(",\n                "));
    }

    private static int setActionCounts(PreparedStatement statement, int index,
                                       ReceiverActivityRecords.ActivityEvent activity) throws SQLException
    {
        for(ReceiverActivityRecords.Action action: CURRENT_ACTIONS)
        {
            boolean counted = activity.action() == action;

            if(action == ReceiverActivityRecords.Action.CALL)
            {
                counted = activity.countedCall();
            }

            statement.setInt(index++, counted ? 1 : 0);
        }

        return index;
    }

    private static boolean isConventional(ReceiverActivityRecords.ReceiverKind receiverKind)
    {
        return receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_P25 ||
            receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_DMR ||
            receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_NXDN ||
            receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_ANALOG;
    }

    /** Zero and the P25 all-call value remain visible in detail but are not projected into the talkgroup directory. */
    private static boolean isDirectoryTalkgroup(Integer talkgroup)
    {
        return talkgroup != null && talkgroup > 0 && talkgroup < P25_EVERYONE_TALKGROUP;
    }

    private static int summaryTimeslot(Integer timeslot)
    {
        return timeslot != null ? timeslot : NULL_TIMESLOT;
    }

    private static long bucketStart(long observedAtEpochMilliseconds)
    {
        return observedAtEpochMilliseconds - Math.floorMod(observedAtEpochMilliseconds, HOUR_MILLISECONDS);
    }

    private static long qualityBucketStart(long observedAtEpochMilliseconds)
    {
        return observedAtEpochMilliseconds - Math.floorMod(observedAtEpochMilliseconds, QUALITY_BUCKET_MILLISECONDS);
    }

    private static int actionCode(ReceiverActivityRecords.Action action)
    {
        return action != null ? action.code() : ReceiverActivityRecords.Action.UNKNOWN.code();
    }

    private static Integer eventTypeCode(String eventType)
    {
        if(eventType == null || eventType.isBlank())
        {
            return null;
        }

        try
        {
            return ReceiverActivityCodes.eventTypeCode(DecodeEventType.valueOf(eventType));
        }
        catch(IllegalArgumentException e)
        {
            return null;
        }
    }

    private static int receiverKindCode(ReceiverActivityRecords.ReceiverKind receiverKind)
    {
        if(receiverKind == ReceiverActivityRecords.ReceiverKind.TRUNKED_SITE)
        {
            return RECEIVER_TRUNKED_SITE;
        }

        if(receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_ANALOG)
        {
            return RECEIVER_CONVENTIONAL_ANALOG;
        }

        if(receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_DMR)
        {
            return RECEIVER_CONVENTIONAL_DMR;
        }

        if(receiverKind == ReceiverActivityRecords.ReceiverKind.CONVENTIONAL_NXDN)
        {
            return RECEIVER_CONVENTIONAL_NXDN;
        }

        return RECEIVER_CONVENTIONAL_P25;
    }

    private static int receiverKindCode(String channelKind, String decoderType)
    {
        if("TRUNKED".equals(channelKind))
        {
            return RECEIVER_TRUNKED_SITE;
        }

        return switch(decoderType != null ? decoderType : "")
        {
            case "DMR" -> RECEIVER_CONVENTIONAL_DMR;
            case "NXDN" -> RECEIVER_CONVENTIONAL_NXDN;
            case "AM", "NBFM" -> RECEIVER_CONVENTIONAL_ANALOG;
            default -> RECEIVER_CONVENTIONAL_P25;
        };
    }

    static int protocolCodeForDecoder(String decoderType)
    {
        return switch(decoderType != null ? decoderType : "")
        {
            case "P25_PHASE1", "P25_CONVENTIONAL" -> PROTOCOL_APCO25;
            case "P25_PHASE2" -> PROTOCOL_APCO25_PHASE2;
            case "DMR" -> PROTOCOL_DMR;
            case "NXDN" -> PROTOCOL_NXDN;
            case "NBFM" -> PROTOCOL_NBFM;
            case "AM" -> PROTOCOL_AM;
            default -> PROTOCOL_UNKNOWN;
        };
    }

    private static Integer protocolCode(String protocol)
    {
        if(protocol == null)
        {
            return PROTOCOL_UNKNOWN;
        }

        return switch(protocol)
        {
            case "APCO25" -> PROTOCOL_APCO25;
            case "APCO25_PHASE2" -> PROTOCOL_APCO25_PHASE2;
            case "DMR" -> PROTOCOL_DMR;
            case "NXDN" -> PROTOCOL_NXDN;
            case "NBFM" -> PROTOCOL_NBFM;
            case "AM" -> PROTOCOL_AM;
            default -> PROTOCOL_UNKNOWN;
        };
    }

    private static Integer targetKindCode(String targetKind)
    {
        if("TALKGROUP".equals(targetKind))
        {
            return TARGET_TALKGROUP;
        }

        if("RADIO".equals(targetKind))
        {
            return TARGET_RADIO;
        }

        if("PATCH_GROUP".equals(targetKind))
        {
            return TARGET_PATCH_GROUP;
        }

        return null;
    }

    private static Integer parseInteger(String value)
    {
        if(value == null || value.isBlank())
        {
            return null;
        }

        String candidate = value.strip();

        try
        {
            return Integer.parseInt(candidate);
        }
        catch(NumberFormatException e)
        {
            return null;
        }
    }

    private static Integer positiveInteger(String value)
    {
        Integer parsed = parseInteger(value);
        return parsed != null && parsed > 0 ? parsed : null;
    }

    private static Integer nullableInteger(ResultSet resultSet, String column) throws SQLException
    {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet resultSet, String column) throws SQLException
    {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private static String channelKey(P25NetworkConfigurationSnapshot.Channel channel)
    {
        if(channel == null)
        {
            return null;
        }

        if(channel.descriptor() != null && !channel.descriptor().isBlank())
        {
            Lcn lcn = Lcn.parse(channel.descriptor());
            return lcn.isValid() ? lcn.channelKey() : channel.descriptor();
        }

        if(channel.downlink() != null && channel.downlink() > 0)
        {
            return Long.toString(channel.downlink());
        }

        return null;
    }

    private static Map<String,SiteChannelEvidence> mergeSiteChannels(ReceiverActivityRecords.SiteSnapshot snapshot)
    {
        Map<String,SiteChannelEvidence> merged = new LinkedHashMap<>();

        for(P25NetworkConfigurationSnapshot.Channel channel: list(snapshot.channels()))
        {
            String key = channelKey(channel);

            if(key != null)
            {
                SiteChannelEvidence incoming = SiteChannelEvidence.from(channel);
                SiteChannelEvidence existing = merged.putIfAbsent(key, incoming);

                if(existing != null)
                {
                    List<String> conflicts = existing.conflictsWith(incoming);
                    merged.put(key, existing.merge(incoming));

                    if(!conflicts.isEmpty())
                    {
                        warnSiteChannelConflict(snapshot.configurationId(), key, conflicts);
                    }
                }
            }
        }

        return merged;
    }

    private record ReceiverChannelIdentity(long channelId, Long radioSystemId, int kindCode, int protocolCode,
                                           Long primaryFrequencyHertz, long firstSeenEpochMilliseconds,
                                           Long radioSystemAssignedAtEpochMilliseconds,
                                           Integer p25Wacn, Integer p25SystemId)
    {
    }

    private record ReceiverChannelState(long channelId, int kindCode, int protocolCode, Long radioSystemId,
                                        Integer p25Wacn, Integer p25SystemId,
                                        long firstSeenEpochMilliseconds, long lastSeenEpochMilliseconds,
                                        Long radioSystemAssignedAtEpochMilliseconds)
    {
    }

    private record SiteSnapshotState(String snapshotHash, long lastSeenEpochMilliseconds, Integer rfss, Integer site)
    {
    }

    private record SiteChannelEvidence(String descriptor, Long downlink, Long uplink, Boolean tdma, Integer timeslots,
                                       Set<ChannelTag> tags, Long observedAtMs, Map<ChannelTag,Long> tagObservedAtMs)
    {
        private SiteChannelEvidence
        {
            tags = tags != null && !tags.isEmpty() ? Set.copyOf(tags) : Set.of();
        }

        private static SiteChannelEvidence from(P25NetworkConfigurationSnapshot.Channel channel)
        {
            EnumSet<ChannelTag> tags = EnumSet.noneOf(ChannelTag.class);
            ChannelTag tag = ChannelTag.fromNetworkRole(channel != null ? channel.role() : null);

            if(tag != null)
            {
                tags.add(tag);
            }

            return new SiteChannelEvidence(channel != null ? channel.descriptor() : null,
                channel != null ? channel.downlink() : null, channel != null ? channel.uplink() : null,
                channel != null ? channel.tdma() : null, channel != null ? channel.timeslots() : null,
                tags,
                channel != null ? channel.observedAtMs() : null,
                tag != null ? Map.of(tag.asHistoricalEvidence(),
                    channel.observedAtMs() != null ? channel.observedAtMs() : 0L) : Map.of());
        }

        private SiteChannelEvidence merge(SiteChannelEvidence other)
        {
            EnumSet<ChannelTag> mergedTags = EnumSet.noneOf(ChannelTag.class);
            mergedTags.addAll(tags);
            mergedTags.addAll(other.tags);
            Boolean mergedTdma = Boolean.TRUE.equals(tdma) || Boolean.TRUE.equals(other.tdma) ? Boolean.TRUE :
                firstNonNull(tdma, other.tdma);
            Integer mergedTimeslots = timeslots != null && other.timeslots != null ?
                Math.max(timeslots, other.timeslots) : firstNonNull(timeslots, other.timeslots);
            Map<ChannelTag,Long> mergedTimes = new LinkedHashMap<>(tagObservedAtMs);
            other.tagObservedAtMs.forEach((tag, time) -> mergedTimes.merge(tag, time, Math::max));
            Long newest = observedAtMs == null ? other.observedAtMs : other.observedAtMs == null ? observedAtMs :
                Math.max(observedAtMs, other.observedAtMs);
            return new SiteChannelEvidence(firstNonBlank(descriptor, other.descriptor),
                firstNonNull(downlink, other.downlink), firstNonNull(uplink, other.uplink), mergedTdma,
                mergedTimeslots, mergedTags, newest, Map.copyOf(mergedTimes));
        }

        private List<String> conflictsWith(SiteChannelEvidence other)
        {
            List<String> conflicts = new ArrayList<>();

            if(downlink != null && downlink > 0 && other.downlink != null && other.downlink > 0)
            {
                addConflict(conflicts, "downlink_hz", downlink, other.downlink);
            }

            if(uplink != null && uplink > 0 && other.uplink != null && other.uplink > 0)
            {
                addConflict(conflicts, "uplink_hz", uplink, other.uplink);
            }

            addConflict(conflicts, "tdma", tdma, other.tdma);
            addConflict(conflicts, "timeslots", timeslots, other.timeslots);

            return conflicts;
        }

        private Set<ChannelTag> currentTags()
        {
            return tags;
        }

        private Set<ChannelTag> summaryTags()
        {
            EnumSet<ChannelTag> summary = EnumSet.noneOf(ChannelTag.class);

            for(ChannelTag tag: tags)
            {
                summary.add(tag.asHistoricalEvidence());
            }

            return summary;
        }
    }

    private static <T> T firstNonNull(T preferred, T fallback)
    {
        return preferred != null ? preferred : fallback;
    }

    private static String firstNonBlank(String preferred, String fallback)
    {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private static void addConflict(List<String> conflicts, String field, Object existing, Object incoming)
    {
        if(existing != null && incoming != null && !existing.equals(incoming))
        {
            conflicts.add(field + " [" + existing + "] vs [" + incoming + "]");
        }
    }

    private static final org.slf4j.Logger mLog =
        org.slf4j.LoggerFactory.getLogger(ReceiverActivitySchema.class);
    private static final java.util.concurrent.ConcurrentMap<String,Long> mSiteChannelConflictWarnings =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static void warnSiteChannelConflict(String configurationId, String key, List<String> conflicts)
    {
        String warningKey = configurationId + ':' + key;
        long now = System.currentTimeMillis();
        Long previous = mSiteChannelConflictWarnings.get(warningKey);

        if(previous == null || now - previous >= 300_000L)
        {
            mSiteChannelConflictWarnings.put(warningKey, now);
            mLog.warn("Merging conflicting P25 site channel [{}] for site [{}]: {}",
                key, configurationId, String.join(", ", conflicts));
        }
    }

    private static String neighborKey(P25NetworkConfigurationSnapshot.NeighborSite neighbor)
    {
        if(neighbor == null)
        {
            return null;
        }

        String key = String.join(":", safe(neighbor.system()), safe(neighbor.rfss()), safe(neighbor.site()),
            safe(neighbor.channel()));

        if(!":::".equals(key))
        {
            return key;
        }

        return neighbor.downlink() != null && neighbor.downlink() > 0 ? Long.toString(neighbor.downlink()) : null;
    }

    private static String createResolvedViewSql(boolean canonicalP25Subscribers)
    {
        return createResolvedViewSql(EVENT_TYPES, canonicalP25Subscribers);
    }

    private static String createResolvedViewSql(List<ReceiverActivityCodes.EventTypeCode> eventTypes)
    {
        return createResolvedViewSql(eventTypes, false);
    }

    private static String createResolvedViewSql(List<ReceiverActivityCodes.EventTypeCode> eventTypes,
        boolean canonicalP25Subscribers)
    {
        return createResolvedViewSql(eventTypes, canonicalP25Subscribers, false);
    }

    private static String createResolvedViewSql(List<ReceiverActivityCodes.EventTypeCode> eventTypes,
        boolean canonicalP25Subscribers, boolean storedHomeKeys)
    {
        return createResolvedViewSql(canonicalP25Subscribers, storedHomeKeys,
            decodeEventTypeCase("a.event_type_code", eventTypes));
    }

    private static String createFormat45ResolvedViewSql()
    {
        return createResolvedViewSql(true, true, FORMAT_45_DECODE_EVENT_TYPE_CASE);
    }

    private static String createResolvedViewSql(boolean canonicalP25Subscribers, boolean storedHomeKeys,
                                                String eventTypeCase)
    {
        return """
            CREATE VIEW IF NOT EXISTS receiver_activity_event_resolved AS
            SELECT
                a.id,
                a.radio_system_id,
                a.source_identity_summary_id,
                a.target_identity_summary_id,
                rc.configuration_id,
                rc.id AS channel_id,
                %s AS channel_kind,
                a.observed_at_ms,
                %s AS protocol,
                %s AS action,
                %s AS event_type,
                a.source_observed_local_id,
                a.target_observed_local_id,%s
                %s AS source_identity_key,
                %s AS target_identity_key,
                source_identity.identity_kind_code AS source_identity_kind_code,
                source_identity.home_wacn AS source_home_wacn,
                source_identity.home_system_id AS source_home_system_id,
                source_identity.identity_id AS source_identity_id,
                target_identity.identity_kind_code AS target_identity_kind_code,
                target_identity.home_wacn AS target_home_wacn,
                target_identity.home_system_id AS target_home_system_id,
                target_identity.identity_id AS target_identity_id,
                %s AS target_kind,
                a.frequency_hz,
                CASE
                    WHEN a.lcn_band IS NOT NULL AND a.lcn_number IS NOT NULL
                    THEN a.lcn_band || '-' || a.lcn_number
                    ELSE NULL
                END AS lcn,
                a.timeslot,
                a.encrypted,
                a.encryption_algorithm_id,
                a.encryption_key_id,
                %s AS channel_kind_code,
                %s AS protocol_code,
                a.action_code,
                a.event_type_code,
                a.target_kind_code,
                configured.name AS resolved_channel_name,
                configured_alias.name AS resolved_alias_list_name,
                configured.decoder_type AS resolved_decoder,
                system.system_key AS resolved_system_key,
                system.p25_wacn AS resolved_wacn,
                system.p25_system_id AS resolved_system_id,
                a.observed_nac AS resolved_nac,
                a.observed_rfss AS resolved_rfss,
                a.observed_site AS resolved_site
            FROM receiver_activity_event a
            LEFT JOIN receiver_channel rc ON rc.id = a.channel_id
            LEFT JOIN configuration_channel configured ON configured.configuration_id = rc.configuration_id
            LEFT JOIN alias_list configured_alias ON configured_alias.id = configured.alias_list_id
            LEFT JOIN radio_system system ON system.id = a.radio_system_id
            LEFT JOIN radio_system_identity_summary source_identity
                ON source_identity.id = a.source_identity_summary_id
               AND source_identity.radio_system_id = a.radio_system_id
               AND source_identity.identity_kind_code = a.source_identity_kind_code
            LEFT JOIN radio_system_identity_summary target_identity
                ON target_identity.id = a.target_identity_summary_id
               AND target_identity.radio_system_id = a.radio_system_id
               AND target_identity.identity_kind_code = a.target_kind_code
            """.formatted(
            receiverKindCase(receiverKindSql("configured.channel_kind", "configured.decoder_type")),
            protocolCase(protocolSql("configured.decoder_type")),
            actionCase("a.action_code"), eventTypeCase,
            canonicalP25Subscribers ? "\n                a.source_observed_working_id," +
                "\n                a.target_observed_working_id," : "",
            radioSystemIdentityKeySql("source_identity", canonicalP25Subscribers && !storedHomeKeys),
            radioSystemIdentityKeySql("target_identity", canonicalP25Subscribers && !storedHomeKeys),
            targetKindCase("a.target_kind_code"),
            receiverKindSql("configured.channel_kind", "configured.decoder_type"),
            protocolSql("configured.decoder_type"));
    }

    private static String radioSystemIdentityKeySql(String alias, boolean canonicalP25Subscribers)
    {
        String unqualifiedP25 = canonicalP25Subscribers ? " OR (" + alias +
            ".identity_kind_code=2 AND " + alias + ".p25_subscriber_identity_id IS NULL)" : "";
        String noHomeWacn = alias + ".home_wacn=-1" + unqualifiedP25;
        String noHomeSystem = alias + ".home_system_id=-1" + unqualifiedP25;
        return "CASE WHEN " + alias + ".id IS NULL THEN NULL ELSE 'v1-' || " +
            "CASE " + alias + ".identity_kind_code WHEN 1 THEN 'g' WHEN 2 THEN 'r' ELSE 'p' END || '-' || " +
            "CASE WHEN " + noHomeWacn + " THEN 'x' ELSE printf('%05x', " + alias +
            ".home_wacn) END || '-' || CASE WHEN " + noHomeSystem + " THEN 'x' ELSE printf('%03x', " + alias +
            ".home_system_id) END || '-' || " + alias + ".identity_id END";
    }

    private static String receiverKindSql(String channelKind, String decoderType)
    {
        return "CASE WHEN " + channelKind + " = 'TRUNKED' THEN " + RECEIVER_TRUNKED_SITE +
            " WHEN " + decoderType + " = 'DMR' THEN " + RECEIVER_CONVENTIONAL_DMR +
            " WHEN " + decoderType + " = 'NXDN' THEN " + RECEIVER_CONVENTIONAL_NXDN +
            " WHEN " + decoderType + " IN ('AM', 'NBFM') THEN " + RECEIVER_CONVENTIONAL_ANALOG +
            " ELSE " + RECEIVER_CONVENTIONAL_P25 + " END";
    }

    private static String protocolSql(String decoderType)
    {
        return "CASE " + decoderType +
            " WHEN 'P25_PHASE1' THEN " + PROTOCOL_APCO25 +
            " WHEN 'P25_CONVENTIONAL' THEN " + PROTOCOL_APCO25 +
            " WHEN 'P25_PHASE2' THEN " + PROTOCOL_APCO25_PHASE2 +
            " WHEN 'DMR' THEN " + PROTOCOL_DMR +
            " WHEN 'NXDN' THEN " + PROTOCOL_NXDN +
            " WHEN 'NBFM' THEN " + PROTOCOL_NBFM +
            " WHEN 'AM' THEN " + PROTOCOL_AM +
            " ELSE " + PROTOCOL_UNKNOWN + " END";
    }

    private static String receiverKindCase(String expression)
    {
        return "CASE " + expression + " WHEN " + RECEIVER_TRUNKED_SITE + " THEN 'TRUNKED_SITE' WHEN " +
            RECEIVER_CONVENTIONAL_P25 + " THEN 'CONVENTIONAL_P25' WHEN " + RECEIVER_CONVENTIONAL_DMR +
            " THEN 'CONVENTIONAL_DMR' WHEN " + RECEIVER_CONVENTIONAL_NXDN +
            " THEN 'CONVENTIONAL_NXDN' WHEN " + RECEIVER_CONVENTIONAL_ANALOG +
            " THEN 'CONVENTIONAL_ANALOG' ELSE NULL END";
    }

    private static String protocolCase(String expression)
    {
        return "CASE " + expression + " WHEN " + PROTOCOL_APCO25 + " THEN 'APCO25' WHEN " +
            PROTOCOL_APCO25_PHASE2 + " THEN 'APCO25_PHASE2' WHEN " + PROTOCOL_DMR + " THEN 'DMR' WHEN " +
            PROTOCOL_NXDN + " THEN 'NXDN' WHEN " + PROTOCOL_NBFM + " THEN 'NBFM' WHEN " + PROTOCOL_AM +
            " THEN 'AM' ELSE 'UNKNOWN' END";
    }

    private static String targetKindCase(String expression)
    {
        return "CASE " + expression + " WHEN " + TARGET_TALKGROUP + " THEN 'TALKGROUP' WHEN " +
            TARGET_RADIO + " THEN 'RADIO' WHEN " + TARGET_PATCH_GROUP + " THEN 'PATCH_GROUP' ELSE NULL END";
    }

    private static String actionCase(String expression)
    {
        StringBuilder sb = new StringBuilder("CASE ").append(expression);

        for(ReceiverActivityRecords.Action value: ACTIONS)
        {
            sb.append(" WHEN ").append(actionCode(value)).append(" THEN '").append(value.name()).append("'");
        }

        return sb.append(" ELSE 'UNKNOWN' END").toString();
    }

    private static String decodeEventTypeCase(String expression,
                                              List<ReceiverActivityCodes.EventTypeCode> eventTypes)
    {
        StringBuilder sb = new StringBuilder("CASE ").append(expression);

        for(ReceiverActivityCodes.EventTypeCode value: eventTypes)
        {
            sb.append(" WHEN ").append(value.code()).append(" THEN '").append(value.eventType().name()).append("'");
        }

        return sb.append(" ELSE NULL END").toString();
    }

    private static String eventTypeCodes(List<ReceiverActivityCodes.EventTypeCode> eventTypes)
    {
        return eventTypes.stream().map(eventType -> Integer.toString(eventType.code()))
            .collect(Collectors.joining(", "));
    }

    private static String safe(Object value)
    {
        return value != null ? value.toString() : "";
    }

    private record Lcn(Integer band, Integer number)
    {
        boolean isValid()
        {
            return band != null && number != null;
        }

        String channelKey()
        {
            return isValid() ? band + "-" + number : null;
        }

        static Lcn parse(String value)
        {
            if(value == null)
            {
                return new Lcn(null, null);
            }

            String candidate = value.strip();
            int separator = candidate.indexOf('-');

            if(separator <= 0 || separator >= candidate.length() - 1)
            {
                return new Lcn(null, null);
            }

            Integer band = parseLeadingInteger(candidate.substring(0, separator));
            Integer number = parseLeadingInteger(candidate.substring(separator + 1));
            return new Lcn(band, number);
        }

        private static Integer parseLeadingInteger(String value)
        {
            if(value == null)
            {
                return null;
            }

            String candidate = value.strip();
            int end = 0;

            while(end < candidate.length() && Character.isDigit(candidate.charAt(end)))
            {
                end++;
            }

            if(end == 0)
            {
                return null;
            }

            try
            {
                return Integer.parseInt(candidate.substring(0, end));
            }
            catch(NumberFormatException e)
            {
                return null;
            }
        }
    }

    private record CallIdentity(int kindCode, int identityId)
    {
    }

    private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException
    {
        if(value != null)
        {
            statement.setInt(index, value);
        }
        else
        {
            statement.setNull(index, java.sql.Types.INTEGER);
        }
    }

    private static void setLong(PreparedStatement statement, int index, Long value) throws SQLException
    {
        if(value != null)
        {
            statement.setLong(index, value);
        }
        else
        {
            statement.setNull(index, java.sql.Types.INTEGER);
        }
    }

    private static void setBoolean(PreparedStatement statement, int index, Boolean value) throws SQLException
    {
        if(value != null)
        {
            statement.setInt(index, value ? 1 : 0);
        }
        else
        {
            statement.setNull(index, java.sql.Types.INTEGER);
        }
    }

    private static void setDouble(PreparedStatement statement, int index, Double value) throws SQLException
    {
        if(value != null && Double.isFinite(value))
        {
            statement.setDouble(index, value);
        }
        else
        {
            statement.setNull(index, java.sql.Types.REAL);
        }
    }
}
