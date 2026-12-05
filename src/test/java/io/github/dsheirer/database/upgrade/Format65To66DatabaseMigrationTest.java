/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.dsheirer.database.ActivityDatabasePath;
import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.SdrTrunkDatabaseStartup;
import io.github.dsheirer.database.SqliteSchemaValidator;
import io.github.dsheirer.web.settings.WebUserPreferences;
import io.github.dsheirer.web.settings.WebUserPreferencesCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Format65To66DatabaseMigrationTest
{
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test void preservesPersonalChoicesAccountRowsAndActivityAcrossRollbackAndRetry() throws Exception
    {
        Path database = Format65TestDatabase.create(directory.resolve("prior.sqlite"));
        byte[] activity = Files.readAllBytes(ActivityDatabasePath.forConfiguration(database));
        Map<String,List<String>> expectedActivity;
        try(var connection = open(ActivityDatabasePath.forConfiguration(database)))
        { expectedActivity = retainedRows(connection, true); }
        byte[] original = Files.readAllBytes(database);
        assertThrows(SQLException.class, () -> SdrTrunkDatabaseStartup.validateGlobalDatabaseForStartup(database));
        assertArrayEquals(original, Files.readAllBytes(database));
        try(var connection = open(database); var statement = connection.createStatement())
        {
            statement.executeUpdate("UPDATE web_user SET preferences_json=json_set(preferences_json," +
                "'$.appearance.theme','dark','$.playback.volume',0.35,'$.playback.call_display_hangtime_seconds',23,'$.guides.automatic_page_guides',json('false')) WHERE primary_admin=1");
            var before = preferences(connection);
            var retained = retainedRows(connection);
            assertTrue(before.size() >= 2);
            connection.setAutoCommit(false);
            var effects = new Format65To66DatabaseMigration().migrateAndReport(connection);
            DatabaseFormatCatalog.stamp(connection, 66);
            assertEquals(before.size(), effects.getFirst().affectedRows());
            assertConverted(before, preferences(connection));
            assertEquals(retained, retainedRows(connection));
            assertEquals(ConfigurationHistoryDatabase.FORMAT_63_CONFIGURATION_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection));
            assertEquals(66, DatabaseFormatCatalog.inspect(connection).version());
            connection.rollback();
            assertEquals(65, DatabaseFormatCatalog.inspect(connection).version());
            assertEquals(before, preferences(connection));
            new Format65To66DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stamp(connection, 66);
            connection.commit();
            assertConverted(before, preferences(connection));
            assertEquals(retained, retainedRows(connection));
        }
        // The adjacent preference-only step must still leave Activity byte-for-byte untouched.
        assertArrayEquals(activity, Files.readAllBytes(ActivityDatabasePath.forConfiguration(database)));
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        ConfigurationHistoryDatabase.validatePair(database);
        SdrTrunkDatabaseStartup.validateGlobalDatabase(database);
        assertActivityPreserved(database, expectedActivity);
        byte[] current = Files.readAllBytes(database);
        byte[] currentActivity = Files.readAllBytes(ActivityDatabasePath.forConfiguration(database));
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        assertArrayEquals(current, Files.readAllBytes(database));
        assertArrayEquals(currentActivity, Files.readAllBytes(ActivityDatabasePath.forConfiguration(database)));
    }

    @Test void migratorFailureRollsBackAndAnUnchangedSourceCanBeRetried() throws Exception
    {
        Path database = Format65TestDatabase.create(directory.resolve("retry.sqlite"));
        var before = readPreferences(database);
        Map<String,List<String>> originalActivity;
        try(var connection = open(ActivityDatabasePath.forConfiguration(database)))
        { originalActivity = retainedRows(connection); }
        Map<String,List<String>> expectedActivity;
        try(var connection = open(ActivityDatabasePath.forConfiguration(database)))
        { expectedActivity = retainedRows(connection, true); }
        assertThrows(IllegalStateException.class, () -> ApplicationDatabaseMigrator.migrateInPlace(database, phase -> {
            if(phase.equals("Validating the updated schema and configuration"))
                throw new IllegalStateException("injected precommit failure");
        }));
        try(var connection = open(database)) { assertEquals(65, DatabaseFormatCatalog.inspect(connection).version()); }
        assertEquals(before, readPreferences(database));
        try(var connection = open(ActivityDatabasePath.forConfiguration(database)))
        {
            assertEquals(originalActivity, retainedRows(connection));
            assertEquals(63, DatabaseFormatCatalog.inspect(connection).version());
        }
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        assertConvertedToCurrent(before, readPreferences(database));
        assertActivityPreserved(database, expectedActivity);
        ConfigurationHistoryDatabase.validatePair(database);
    }

    @Test void defaultsOnlyUnusableDocumentsAndRebasesOnlyExhaustedRevisions() throws Exception
    {
        for(String damage: List.of("preferences_json='{}'", "preferences_revision=9223372036854775806"))
        {
            Path database = Format65TestDatabase.create(directory.resolve("damaged-" + Math.abs(damage.hashCode()) + ".sqlite"));
            try(var connection = open(database); var statement = connection.createStatement())
            {
                var before = preferences(connection);
                var retained = retainedRows(connection);
                statement.executeUpdate("UPDATE web_user SET " + damage + " WHERE primary_admin=1");
                var effects = new Format65To66DatabaseMigration().migrateAndReport(connection);
                DatabaseFormatCatalog.stamp(connection, 66);
                assertTrue(effects.stream().anyMatch(effect -> effect.kind() == DatabaseMigrationEffect.Kind.DEFAULT &&
                    effect.affectedRows() == 1));
                for(var entry: preferences(connection).entrySet())
                {
                    Format66WebUserPreferencesCodec.validate(entry.getValue().json());
                    assertEquals("queue", JSON.readTree(entry.getValue().json()).path("playback").path("recording_click_mode").textValue());
                    assertTrue(entry.getValue().revision() > 0);
                }
                assertEquals(retained, retainedRows(connection));
                assertEquals(66, DatabaseFormatCatalog.inspect(connection).version());
            }
        }
    }

    @Test void trimsOnlyNecessaryCachedLayoutsAndKeepsTheFrozenPriorPreferenceContract() throws Exception
    {
        ObjectNode source = fullVersionThirteenDocument();
        String json = JSON.writeValueAsString(source);
        Format65WebUserPreferencesCodec.validate(json);
        var converted = Format66WebUserPreferencesCodec.migrateFromFormat65(json);
        assertEquals(1, converted.resetLayouts());
        ObjectNode result = (ObjectNode)JSON.readTree(converted.json());
        source.remove("tables"); result.remove("tables");
        source.put("version", 14); ((ObjectNode)source.get("playback")).put("recording_click_mode", "queue");
        assertEquals(source, result);
        assertThrows(IOException.class, () -> Format65WebUserPreferencesCodec.validate(converted.json()));
        assertThrows(IOException.class, () -> Format66WebUserPreferencesCodec.validate(Format65WebUserPreferencesCodec.defaults()));
    }

    private static ObjectNode fullVersionThirteenDocument() throws Exception
    {
        ObjectNode document = (ObjectNode)JSON.readTree(Format65WebUserPreferencesCodec.defaults());
        ObjectNode tables = (ObjectNode)document.get("tables");
        ArrayNode schema = null, order = null;
        int column = 128, table = 0;
        while(document.toString().length() <= WebUserPreferences.MAXIMUM_JSON_BYTES)
        {
            if(column == 128)
            {
                ObjectNode layout = tables.putObject("table" + table++);
                schema = layout.putArray("schema"); order = layout.putArray("column_order");
                layout.putObject("column_widths"); layout.putArray("hidden_columns"); layout.putArray("collapsed_groups"); column = 0;
            }
            String id = "c" + "x".repeat(58) + String.format(java.util.Locale.ROOT, "%05d", column++);
            schema.add(id); order.add(id);
        }
        int length = 64;
        while(document.toString().length() > WebUserPreferences.MAXIMUM_JSON_BYTES)
        {
            String shorter = schema.get(schema.size()-1).textValue().substring(0, --length);
            schema.set(schema.size()-1, JSON.getNodeFactory().textNode(shorter));
            order.set(order.size()-1, JSON.getNodeFactory().textNode(shorter));
        }
        return document;
    }

    private static Connection open(Path database) throws Exception
    {
        return DriverManager.getConnection("jdbc:sqlite:" + database);
    }
    private static Map<Long,Preference> readPreferences(Path database) throws Exception
    {
        try(var connection = open(database)) { return preferences(connection); }
    }
    private static Map<Long,Preference> preferences(Connection connection) throws Exception
    {
        Map<Long,Preference> result = new LinkedHashMap<>();
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(
            "SELECT id,preferences_json,preferences_revision,updated_at_ms FROM web_user ORDER BY id"))
        { while(rows.next()) result.put(rows.getLong(1), new Preference(rows.getString(2), rows.getLong(3), rows.getLong(4))); }
        return result;
    }
    private static void assertConverted(Map<Long,Preference> before, Map<Long,Preference> after) throws Exception
    {
        assertEquals(before.keySet(), after.keySet());
        for(var entry: before.entrySet())
        {
            ObjectNode expected = (ObjectNode)JSON.readTree(entry.getValue().json());
            expected.put("version", 14); ((ObjectNode)expected.get("playback")).put("recording_click_mode", "queue");
            Preference actual = after.get(entry.getKey());
            assertEquals(expected, JSON.readTree(actual.json()));
            assertEquals(entry.getValue().revision()+1, actual.revision());
            assertEquals(entry.getValue().updatedAt(), actual.updatedAt());
            Format66WebUserPreferencesCodec.validate(actual.json());
            assertEquals("queue", JSON.readTree(actual.json()).path("playback").path("recording_click_mode").textValue());
        }
    }
    private static void assertConvertedToCurrent(Map<Long,Preference> before, Map<Long,Preference> after) throws Exception
    {
        for(var entry: before.entrySet())
        {
            String next = Format66WebUserPreferencesCodec.migrateFromFormat65(entry.getValue().json()).json();
            String current = Format72WebUserPreferencesCodec.migrateFromFormat71(Format67WebUserPreferencesCodec.migrateFromFormat66(next).json());
            Preference actual = after.get(entry.getKey());
            assertEquals(JSON.readTree(current), JSON.readTree(actual.json()));
            assertEquals(entry.getValue().revision()+3, actual.revision());
            assertEquals(entry.getValue().updatedAt(), actual.updatedAt());
        }
    }
    private static void assertActivityPreserved(Path database, Map<String,List<String>> expected) throws Exception
    {
        try(var connection = open(ActivityDatabasePath.forConfiguration(database)))
        {
            assertEquals(expected, retainedRows(connection));
            assertEquals(DatabaseFormatCatalog.CURRENT_VERSION, DatabaseFormatCatalog.requireCurrent(connection).version());
            try(var statement = connection.createStatement(); var result = statement.executeQuery("PRAGMA quick_check"))
            { assertTrue(result.next()); assertEquals("ok", result.getString(1)); }
            try(var statement = connection.createStatement(); var result = statement.executeQuery("PRAGMA foreign_key_check"))
            { assertFalse(result.next()); }
        }
    }
    private static Map<String,List<String>> retainedRows(Connection connection) throws Exception
    { return retainedRows(connection, false); }
    private static Map<String,List<String>> retainedRows(Connection connection, boolean convertEncryption) throws Exception
    {
        Map<String,List<String>> result = new LinkedHashMap<>();
        try(var statement = connection.createStatement(); var tables = statement.executeQuery(
            "SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name"))
        {
            while(tables.next())
            {
                String table = tables.getString(1); List<String> values = new ArrayList<>();
                try(var read = connection.createStatement(); var rows = read.executeQuery("SELECT * FROM \"" + table + "\""))
                {
                    if(table.equals("p25_site_bsi"))
                    {
                        assertFalse(rows.next(), "This fixture has no old carrier callsigns to extract");
                        continue;
                    }
                    while(rows.next())
                    {
                        if(CurrentFormatTestDatabase.addedMessageDefinition(table, rows)) continue;
                        if(table.equals("database_metadata") && DatabaseFormatCatalog.FORMAT_VERSION_KEY.equals(rows.getString(1))) continue;
                        // The encryption conversion intentionally reanalyses only these three replaced indexes.
                        if(table.equals("sqlite_stat1") && rows.getString("idx") != null && List.of("idx_receiver_activity_event_encryption",
                            "idx_receiver_activity_event_system_encrypted_time",
                            "idx_receiver_activity_event_channel_encrypted_time").contains(rows.getString("idx"))) continue;
                        List<String> fields = new ArrayList<>();
                        for(int i=1;i<=rows.getMetaData().getColumnCount();i++)
                        {
                            if(CurrentFormatTestDatabase.addedHistoryColumn(table, rows, i)) continue;
                            String name=rows.getMetaData().getColumnName(i);
                            if(table.equals("web_user") && List.of("preferences_json","preferences_revision").contains(name)) continue;
                            Object value=rows.getObject(i);
                            // The later 68-to-69 step preserves the row but replaces the encryption meaning.
                            if(convertEncryption && table.equals("receiver_activity_event") && name.equals("encrypted"))
                                value = rows.getInt(i) == 1 || List.of(6,8,10,17,20,26).contains(
                                    rows.getInt("event_type_code")) ? 2 : 0;
                            fields.add(value instanceof byte[] bytes ? java.util.HexFormat.of().formatHex(bytes) : String.valueOf(value));
                        }
                        values.add(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(fields.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))));
                    }
                }
                if(List.of("p25_site_channel", "p25_site_channel_summary").contains(table))
                    assertTrue(values.isEmpty(), "This fixture has no learned carrier/callsign rows: " + table);
                values.sort(String::compareTo); result.put(table, values);
            }
        }
        return result;
    }
    private record Preference(String json, long revision, long updatedAt) {}
}
