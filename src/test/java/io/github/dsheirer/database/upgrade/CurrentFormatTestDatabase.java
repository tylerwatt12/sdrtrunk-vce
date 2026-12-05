/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.util.List;

/** Populated current fixture selected by the catalog, leaving every historical factory frozen. */
public final class CurrentFormatTestDatabase
{
    private CurrentFormatTestDatabase() {}

    public static String lastMigrationStepId()
    {
        return DatabaseMigrationChain.steps().getLast().id();
    }

    public static List<String> migrationStepIdsFrom(int sourceVersion)
    {
        return DatabaseMigrationChain.steps().stream().filter(step -> step.sourceVersion() >= sourceVersion)
            .map(DatabaseMigrationChain.StepDescriptor::id).toList();
    }

    /** Use the migrator's offline transaction boundary; preserve a transaction already owned by the test. */
    static DatabaseMigrationChain.MigrationReport migrateToCurrent(Connection connection) throws SQLException
    {
        if(!connection.getAutoCommit()) return DatabaseMigrationChain.migrate(connection);
        boolean foreignKeys;
        try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA foreign_keys"))
        {
            foreignKeys = rows.next() && rows.getInt(1) != 0;
        }
        try(var statement = connection.createStatement()) { statement.execute("PRAGMA foreign_keys=OFF"); }
        connection.setAutoCommit(false);
        try
        {
            var report = DatabaseMigrationChain.migrate(connection);
            connection.commit();
            return report;
        }
        catch(SQLException | RuntimeException failure)
        {
            connection.rollback();
            throw failure;
        }
        finally
        {
            connection.setAutoCommit(true);
            try(var statement = connection.createStatement())
            {
                statement.execute("PRAGMA foreign_keys=" + (foreignKeys ? "ON" : "OFF"));
            }
        }
    }

    /**
     * Exercise a frozen, single-file segment of the adjacent chain. Cross-file activation belongs to the
     * Application Migrator after the test closes this connection, rather than to a caller's rollback test.
     */
    static DatabaseMigrationChain.MigrationReport migrateToVersion(Connection connection, int targetVersion)
        throws SQLException
    {
        if(targetVersion >= 63) throw new IllegalArgumentException("Use the Application Migrator for paired targets");
        boolean ownsTransaction = connection.getAutoCommit();
        boolean foreignKeys;
        try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA foreign_keys"))
        {
            foreignKeys = rows.next() && rows.getInt(1) != 0;
        }
        if(ownsTransaction)
        {
            try(var statement = connection.createStatement()) { statement.execute("PRAGMA foreign_keys=OFF"); }
            connection.setAutoCommit(false);
        }
        try
        {
            var report = DatabaseMigrationChain.migrate(connection,
                DatabaseFormatCatalog.inspectForMigration(connection), true, ignored -> {}, ignored -> {}, targetVersion);
            if(ownsTransaction) connection.commit();
            return report;
        }
        catch(SQLException | RuntimeException failure)
        {
            if(ownsTransaction) connection.rollback();
            throw failure;
        }
        finally
        {
            if(ownsTransaction)
            {
                connection.setAutoCommit(true);
                try(var statement = connection.createStatement())
                {
                    statement.execute("PRAGMA foreign_keys=" + (foreignKeys ? "ON" : "OFF"));
                }
            }
        }
    }

    /** Run one admitted paired segment through the actual owned chain, without advancing to current. */
    static DatabaseMigrationChain.MigrationReport migratePairToVersion(Path configuration, int targetVersion)
        throws Exception
    {
        io.github.dsheirer.database.ConfigurationHistoryDatabase.validatePairIdentity(configuration);
        DatabaseMigrationChain.MigrationReport report;
        try(Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + configuration);
            var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity");
            var statement = connection.createStatement())
        {
            attach.setString(1, io.github.dsheirer.database.ActivityDatabasePath.forConfiguration(configuration).toString());
            attach.execute();
            var source = DatabaseFormatCatalog.inspectForMigration(connection);
            if(source.version() < 63 || targetVersion < source.version())
                throw new IllegalArgumentException("A forward paired migration segment is required");
            String priorHistory = io.github.dsheirer.database.ConfigurationHistorySchema.metadata(connection,
                "activity", DatabaseFormatCatalog.FORMAT_VERSION_KEY);
            statement.execute("PRAGMA foreign_keys=OFF");
            statement.execute("PRAGMA ignore_check_constraints=ON");
            connection.setAutoCommit(false);
            try
            {
                report = DatabaseMigrationChain.migrate(connection, source, false, ignored -> {}, ignored -> {}, targetVersion);
                org.junit.jupiter.api.Assertions.assertEquals(targetVersion, DatabaseFormatCatalog.inspectForMigration(connection).version());
                org.junit.jupiter.api.Assertions.assertEquals(DatabaseFormatCatalog.requireVersion(targetVersion).fingerprint(),
                    io.github.dsheirer.database.SqliteSchemaValidator.fingerprint(connection));
                org.junit.jupiter.api.Assertions.assertEquals(
                    io.github.dsheirer.database.ConfigurationHistoryDatabase.historyFingerprint(targetVersion),
                    io.github.dsheirer.database.SqliteSchemaValidator.fingerprint(connection, "activity"));
                org.junit.jupiter.api.Assertions.assertEquals(targetVersion >= 69 ? Integer.toString(targetVersion) : priorHistory,
                    io.github.dsheirer.database.ConfigurationHistorySchema.metadata(connection, "activity", DatabaseFormatCatalog.FORMAT_VERSION_KEY));
                statement.execute("PRAGMA ignore_check_constraints=OFF");
                connection.commit();
            }
            catch(SQLException | RuntimeException | Error failure)
            {
                connection.rollback();
                throw failure;
            }
        }
        io.github.dsheirer.database.ConfigurationHistoryDatabase.validatePairIdentity(configuration);
        return report;
    }

    static List<String> migrationStepIdsBetween(int sourceVersion, int targetVersion)
    {
        return DatabaseMigrationChain.steps().stream().filter(step -> step.sourceVersion() >= sourceVersion &&
            step.targetVersion() <= targetVersion).map(DatabaseMigrationChain.StepDescriptor::id).toList();
    }

    /** Complete the actual current route with its owned activation boundary and validate both database roles. */
    static void validateCurrentPair(Path database) throws Exception
    {
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        io.github.dsheirer.database.ConfigurationHistoryDatabase.validatePair(database);
        io.github.dsheirer.database.SdrTrunkDatabaseStartup.validateGlobalDatabase(database);
    }

    /** Read both actual format-63 roles as the original format-62 table projection for preservation assertions. */
    static List<String> retainedMonolithTables(Connection connection) throws SQLException
    {
        boolean paired = attachRetainedHistory(connection);
        var result = new java.util.ArrayList<String>();
        String query = "SELECT name FROM main.sqlite_schema WHERE type='table'";
        if(paired) query += " UNION SELECT name FROM activity.sqlite_schema WHERE type='table' " +
            "AND name<>'receiver_channel_statistics_reset'";
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(query + " ORDER BY name"))
        {
            while(rows.next()) result.add(rows.getString(1));
        }
        return result;
    }

    /**
     * Preserve every pre-split field, including the explicit reset value moved to its own table. Newly captured
     * context and independent Alias identities are verified by pair validation, rather than invented in the source.
     */
    static String retainedMonolithQuery(Connection connection, String table) throws SQLException
    {
        return retainedMonolithQuery(connection, table, false);
    }

    static String retainedMonolithQuery(Connection connection, String table, boolean omitRebuiltPlannerStatistics)
        throws SQLException
    {
        boolean paired = attachRetainedHistory(connection);
        String quoted = "\"" + table.replace("\"", "\"\"") + "\"";
        String query;
        if(!paired) query = "SELECT * FROM " + quoted;
        else if(table.equals("database_metadata")) query = "SELECT * FROM (SELECT * FROM main.database_metadata " +
            "UNION SELECT * FROM activity.database_metadata) WHERE key NOT IN " +
            "('database_role','configuration_history_pair_id')";
        else if(table.equals("sqlite_sequence") || table.startsWith("sqlite_stat"))
        {
            var roles = new java.util.ArrayList<String>();
            for(String role: List.of("main", "activity"))
            {
                try(var statement = connection.prepareStatement("SELECT 1 FROM " + role +
                    ".sqlite_schema WHERE type='table' AND name=?"))
                {
                    statement.setString(1, table);
                    try(var row = statement.executeQuery())
                    {
                        if(row.next()) roles.add("SELECT * FROM " + role + "." + quoted);
                    }
                }
            }
            query = String.join(" UNION ALL ", roles);
        }
        else if(table.equals("configuration_channel"))
        {
            var columns = new java.util.ArrayList<String>();
            try(var statement = connection.createStatement();
                var rows = statement.executeQuery("PRAGMA main.table_info(configuration_channel)"))
            {
                while(rows.next())
                {
                    String name = rows.getString("name");
                    if(name.equals("use_auto_start_order_for_audio"))
                    {
                        try(var check = connection.createStatement(); var values = check.executeQuery(
                            "SELECT use_auto_start_order_for_audio FROM main.configuration_channel"))
                        { while(values.next()) addedAudioOrderPreference(table, values, 1); }
                    }
                    else columns.add("c.\"" + name.replace("\"", "\"\"") + "\"");
                }
            }
            query = "SELECT " + String.join(",", columns) + ", (SELECT reset_at_ms FROM " +
                "activity.receiver_channel_statistics_reset r WHERE r.configuration_id=c.configuration_id) " +
                "AS analog_activity_reset_ms FROM main.configuration_channel c";
        }
        else
        {
            boolean configuration = io.github.dsheirer.database.ConfigurationHistorySchema.CONFIGURATION_TABLES.contains(table)
                && !table.equals("p25_subscriber_identity");
            String role = configuration ? "main" : "activity";
            java.util.Set<String> added = switch(table)
            {
                case "alias" -> java.util.Set.of("activity_identity", "activity_reset_ms");
                case "receiver_channel" -> java.util.Set.of("name", "system_name", "site_name", "decoder_type",
                    "channel_kind", "address_domain_code", "alias_list_id", "alias_list_name", "primary_frequency_hz",
                    "assigned_talkgroup");
                case "alias_activity_summary" -> java.util.Set.of("activity_identity", "alias_name", "alias_list_name");
                case "alias_list_analog_activity_summary" -> java.util.Set.of("alias_list_name");
                default -> java.util.Set.of();
            };
            var columns = new java.util.ArrayList<String>();
            try(var statement = connection.createStatement();
                var rows = statement.executeQuery("PRAGMA " + role + ".table_info(" + quoted + ")"))
            {
                while(rows.next())
                {
                    String name = rows.getString("name");
                    if(isAddedHistoryColumn(table, name))
                    {
                        try(var check = connection.createStatement(); var values = check.executeQuery(
                            "SELECT \"" + name + "\" FROM " + role + "." + quoted))
                        { while(values.next()) addedHistoryColumn(table, values, 1); }
                        continue;
                    }
                    if(!added.contains(name)) columns.add("\"" + name.replace("\"", "\"\"") + "\"");
                }
            }
            query = "SELECT " + String.join(",", columns) + " FROM " + role + "." + quoted;
        }
        if(omitRebuiltPlannerStatistics && table.startsWith("sqlite_stat"))
        {
            var rebuilt = new java.util.TreeSet<>(io.github.dsheirer.database.ConfigurationHistorySchema.CONFIGURATION_TABLES);
            // The complete original subscriber dictionary stays in history; only its configured subset is copied.
            rebuilt.remove("p25_subscriber_identity");
            rebuilt.addAll(List.of("receiver_channel", "radio_system", "alias_activity_summary", "alias_list_analog_activity_summary"));
            query = "SELECT * FROM (" + query + ") WHERE tbl NOT IN (" + rebuilt.stream()
                .map(name -> "'" + name + "'").collect(java.util.stream.Collectors.joining(",")) + ")";
        }
        return "(" + query + ")";
    }

    private static boolean attachRetainedHistory(Connection connection) throws SQLException
    {
        if(!io.github.dsheirer.database.ConfigurationHistoryDatabase.isPairedConfiguration(connection)) return false;
        Path database = null;
        boolean attached = false;
        try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA database_list"))
        {
            while(rows.next())
            {
                if(rows.getString("name").equals("main")) database = Path.of(rows.getString("file"));
                if(rows.getString("name").equals("activity")) attached = true;
            }
        }
        if(!attached)
        {
            try
            {
                io.github.dsheirer.database.ConfigurationHistoryDatabase.validatePair(database);
            }
            catch(java.io.IOException failure)
            {
                throw new SQLException("The migrated preservation fixture is not a complete pair", failure);
            }
            try(var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
            {
                attach.setString(1, io.github.dsheirer.database.ConfigurationHistoryDatabase.companionPath(database)
                    .toUri() + "?mode=ro");
                attach.execute();
            }
        }
        return true;
    }

    static void retainedPairIntegrity(Connection connection) throws SQLException
    {
        List<String> roles = attachRetainedHistory(connection) ? List.of("main", "activity") : List.of("main");
        for(String role: roles)
        {
            try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA " + role + ".foreign_key_check"))
            {
                org.junit.jupiter.api.Assertions.assertFalse(rows.next(), role);
            }
            try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA " + role + ".integrity_check"))
            {
                org.junit.jupiter.api.Assertions.assertTrue(rows.next(), role);
                org.junit.jupiter.api.Assertions.assertEquals("ok", rows.getString(1), role);
            }
        }
    }

    /** A later opt-in field is checked for its declared default before comparing every original channel value. */
    static boolean addedAudioOrderPreference(String table, ResultSet rows, int column) throws SQLException
    {
        if(!table.equals("configuration_channel") ||
            !rows.getMetaData().getColumnName(column).equals("use_auto_start_order_for_audio")) return false;
        Object value = rows.getObject(column);
        org.junit.jupiter.api.Assertions.assertTrue(value instanceof Integer || value instanceof Long,
            "Historical audio-order preference must be a non-null integer");
        org.junit.jupiter.api.Assertions.assertEquals(0L, ((Number)value).longValue(),
            "Existing channels must remain opted out of audio-order preference");
        return true;
    }

    /** New recording choices have safe defaults; keep every older alias field in the preservation comparison. */
    static boolean addedAliasRecordingOption(String table, ResultSet rows, int column) throws SQLException
    {
        if(!table.equals("alias")) return false;
        String name = rows.getMetaData().getColumnName(column);
        if(!name.equals("record_mbe") && !name.equals("transcribe_recordings")) return false;
        Object value = rows.getObject(column);
        org.junit.jupiter.api.Assertions.assertTrue(value instanceof Integer || value instanceof Long,
            "Alias recording choices must be non-null integers");
        org.junit.jupiter.api.Assertions.assertEquals(name.equals("record_mbe") ? 0L : 1L,
            ((Number)value).longValue(), "Existing alias recording defaults: " + name);
        return true;
    }

    /** One prospective format-81 definition is not an old received event or an inferred subtype. */
    static boolean addedMessageDefinition(String table, ResultSet rows) throws SQLException
    {
        if(!table.equals("activity_message_type") || !rows.getString("definition_kind").equals("EVENT") || rows.getInt("code") != 79)
            return false;
        org.junit.jupiter.api.Assertions.assertEquals("EMERGENCY_ALARM_ACKNOWLEDGED", rows.getString("name"));
        org.junit.jupiter.api.Assertions.assertEquals(1, rows.getInt("p25"));
        org.junit.jupiter.api.Assertions.assertEquals(0, rows.getInt("dmr"));
        org.junit.jupiter.api.Assertions.assertEquals(0, rows.getInt("nxdn"));
        return true;
    }

    /** Later declared additions are checked independently, rather than compared as historical columns. */
    static boolean addedHistoryColumn(String table, ResultSet rows, int column) throws SQLException
    {
        String name = rows.getMetaData().getColumnName(column);
        if(!isAddedHistoryColumn(table, name)) return false;
        Object value = rows.getObject(column);
        if(name.equals("regroup_type"))
        {
            org.junit.jupiter.api.Assertions.assertTrue(value instanceof Integer || value instanceof Long,
                "Historical regroup type must be a non-null integer");
            org.junit.jupiter.api.Assertions.assertEquals(0L, ((Number)value).longValue(),
                "Historical regroup type remains Unknown");
        }
        else org.junit.jupiter.api.Assertions.assertNull(value, "Historical denial evidence remains unknown: " + name);
        return true;
    }

    private static boolean isAddedHistoryColumn(String table, String column)
    {
        return table.equals("receiver_activity_event") && List.of("denial_reason_code", "denial_reason_vendor_specific").contains(column) ||
            List.of("p25_site_patch_group", "p25_site_patch_group_summary").contains(table) && column.equals("regroup_type");
    }

    /** Later declared additions are checked independently, rather than compared as historical columns. */
    static boolean addedMessageCounter(ResultSet rows, int column) throws SQLException
    {
        if(!List.of("stun_count", "revive_count", "kill_count", "radio_inhibit_count", "radio_uninhibit_count",
            "remote_monitor_count", "authenticate_count", "cancel_call_count", "radio_detach_count",
            "protect_count", "vote_now_count").contains(rows.getMetaData().getColumnName(column))) return false;
        org.junit.jupiter.api.Assertions.assertEquals(0, rows.getLong(column));
        return true;
    }

    static boolean addedCurrentTable(Connection connection, String table) throws SQLException
    {
        if(table.equals("activity_message_type"))
        {
            io.github.dsheirer.stats.activity.ActivityMessageCatalog.validate(connection,
                attachRetainedHistory(connection) ? "activity" : "main");
            return true;
        }
        if(table.equals("web_user_tour_dismissal"))
        {
            try(var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT count(*) FROM web_user_tour_dismissal"))
            {
                org.junit.jupiter.api.Assertions.assertTrue(rows.next());
                org.junit.jupiter.api.Assertions.assertEquals(0, rows.getInt(1));
            }
            return true;
        }
        return false;
    }

    /** Format 79 explicitly replaces these bounded notification tables; its populated fixture verifies the conversion. */
    static boolean replacedNotificationTable(String table)
    {
        return List.of("topic_alert_device", "topic_alert_membership", "topic_alert_enrollment", "topic_alert_enrollment_topic",
            "topic_alert_delivery", "notification_destination", "notification_membership").contains(table);
    }

    static boolean replacedNotificationIndex(String name)
    {
        return name.startsWith("idx_topic_alert_delivery_") || name.startsWith("idx_topic_alert_device_") ||
            name.startsWith("idx_topic_alert_membership_") || name.startsWith("idx_topic_alert_enrollment_") || name.startsWith("idx_notification_");
    }

    /** Only the retired credential owner, new connector owner and replaced-index samples are excluded. */
    static boolean retiredNotificationRow(String table, ResultSet rows) throws SQLException
    {
        return table.equals("application_settings") && List.of("alerts.push.credentials", "alerts.notification.connectors").contains(rows.getString("key")) ||
            table.startsWith("sqlite_stat") && replacedNotificationTable(rows.getString("tbl"));
    }

    /** Format 69 refreshes samples for these indexes only; frozen earlier segments retain all samples. */
    static boolean changedEncryptionStatistic(String table, ResultSet rows) throws SQLException
    {
        return table.equals("sqlite_stat1") && rows.getString("idx") != null &&
            List.of("idx_receiver_activity_event_encryption", "idx_receiver_activity_event_system_encrypted_time",
                "idx_receiver_activity_event_channel_encrypted_time").contains(rows.getString("idx"));
    }

    /** Compare the exact declared preference conversion while preserving every other account field. */
    static Object retainedValue(String table, ResultSet rows, int column) throws Exception
    {
        return retainedValue(table, rows, column, 62);
    }

    /** Frozen single-file comparisons stop at 62; full-current comparisons include later declared upgrades. */
    static Object retainedValue(String table, ResultSet rows, int column, int targetFormat) throws Exception
    {
        if(targetFormat >= 79 && table.equals("application_settings") && rows.getString("key").equals("alert.configuration") &&
            rows.getMetaData().getColumnName(column).equals("settings_json"))
        {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var root = mapper.readTree(rows.getString(column));
            var delivery = root.has("push") ? root.path("push") : root;
            var value = mapper.createObjectNode();
            value.put("revision", root.path("revision").asLong()); value.put("enabled", delivery.path("enabled").asBoolean());
            value.put("sender_label", delivery.path("sender_label").asText()); value.put("site_url", delivery.path("site_url").asText());
            value.put("builtin_action_button_enabled", root.path("builtin_action_button_enabled").asBoolean());
            return mapper.writeValueAsString(value);
        }
        if(targetFormat >= 69 && table.equals("receiver_activity_event") &&
            rows.getMetaData().getColumnName(column).equals("encrypted"))
            return rows.getInt(column) == 1 || List.of(6,8,10,17,20,26).contains(rows.getInt("event_type_code")) ? 2 : 0;
        if(targetFormat >= 71 && table.equals("application_settings") &&
            rows.getString(1).equals("portable_java_preferences_v1") &&
            rows.getMetaData().getColumnName(column).equals("settings_json"))
        {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var root = mapper.readTree(rows.getString(column));
            String node = "user/io/github/dsheirer/preference/mp3";
            if(root.get(node) instanceof com.fasterxml.jackson.databind.node.ObjectNode mp3 &&
                mp3.has("audio.mp3.normalize.before.encode"))
            {
                mp3.remove("audio.mp3.normalize.before.encode");
                if(mp3.isEmpty()) ((com.fasterxml.jackson.databind.node.ObjectNode)root).remove(node);
            }
            return mapper.writeValueAsString(root);
        }
        if(targetFormat >= 68 && table.equals("application_settings") &&
            rows.getString(1).equals("remote.links") && rows.getMetaData().getColumnName(column).equals("settings_json"))
        {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            String source = rows.getString(column);
            return mapper.readTree(source).has("outbound") ?
                mapper.writeValueAsString(Format67ReceiverSettingsSchema.readRemote(source)) : source;
        }
        if(table.equals("web_user"))
        {
            String name = rows.getMetaData().getColumnName(column);
            if(!name.equals("preferences_json") && !name.equals("preferences_revision"))
                return rows.getObject(column);
            String preferences = rows.getString("preferences_json");
            int version = new com.fasterxml.jackson.databind.ObjectMapper().readTree(preferences).path("version").asInt();
            int revisions = 0;
            if(version == 11)
            {
                preferences = Format62WebUserPreferencesCodec.migrateFromFormat61(preferences).json();
                version = 12;
                revisions++;
            }
            if(targetFormat >= 65 && version == 12)
            {
                preferences = Format65WebUserPreferencesCodec.migrateFromFormat64(preferences).json();
                version = 13;
                revisions++;
            }
            if(targetFormat >= 66 && version == 13)
            {
                preferences = Format66WebUserPreferencesCodec.migrateFromFormat65(preferences).json();
                version = 14; revisions++;
            }
            if(targetFormat >= 67 && version == 14)
            {
                preferences = Format67WebUserPreferencesCodec.migrateFromFormat66(preferences).json();
                version = 15; revisions++;
            }
            if(targetFormat >= 72 && version == 15)
            {
                preferences = Format72WebUserPreferencesCodec.migrateFromFormat71(preferences);
                revisions++;
            }
            if(name.equals("preferences_json")) return preferences;
            if(name.equals("preferences_revision")) return rows.getLong(column) + revisions;
        }
        return rows.getObject(column);
    }

    public static Path create(Path database) throws Exception
    {
        String factory = Path.of(DatabaseFormatCatalog.current().fixtureResource()).getFileName().toString()
            .replace(".java", "");
        return (Path)Class.forName(CurrentFormatTestDatabase.class.getPackageName() + "." + factory)
            .getMethod("create", Path.class).invoke(null, database);
    }
}
