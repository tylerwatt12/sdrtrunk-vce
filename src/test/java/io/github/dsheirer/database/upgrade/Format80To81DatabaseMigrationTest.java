/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.database.ActivityDatabasePath;
import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.SqliteSchemaValidator;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Format80To81DatabaseMigrationTest
{
    @TempDir Path directory;

    @Test void preservesHistoryIndexesAndNamesAndRollsBackForRetry() throws Exception
    {
        Path database = Format80TestDatabase.create(directory.resolve("configuration.sqlite"));
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
        {
            attach.setString(1, ActivityDatabasePath.forConfiguration(database).toString()); attach.execute();
            String configuration = SqliteSchemaValidator.fingerprint(connection);
            String eventRows = rows(connection, "SELECT * FROM activity.receiver_activity_event ORDER BY id");
            String eventIndexes = rows(connection, "SELECT name,rootpage,sql FROM activity.sqlite_schema WHERE type='index' ORDER BY name");
            String allocator = rows(connection, "SELECT * FROM activity.sqlite_sequence ORDER BY name");
            try(var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE activity.activity_message_type SET label='My acknowledgments' WHERE definition_kind='EVENT' AND code=3");
            }
            connection.setAutoCommit(false);
            new Format80To81DatabaseMigration().migrate(connection);
            assertEquals(ConfigurationHistoryDatabase.HISTORY_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection, "activity"));
            assertEquals(eventRows, rows(connection, "SELECT * FROM activity.receiver_activity_event ORDER BY id"));
            assertEquals(eventIndexes, rows(connection, "SELECT name,rootpage,sql FROM activity.sqlite_schema WHERE type='index' ORDER BY name"));
            assertEquals(allocator, rows(connection, "SELECT * FROM activity.sqlite_sequence ORDER BY name"));
            assertEquals("My acknowledgments|", rows(connection, "SELECT label FROM activity.activity_message_type WHERE definition_kind='EVENT' AND code=3"));
            assertEquals("EMERGENCY_ALARM_ACKNOWLEDGED|", rows(connection, "SELECT name FROM activity.activity_message_type WHERE definition_kind='EVENT' AND code=79"));
            connection.rollback();
            assertEquals(80, DatabaseFormatCatalog.inspect(connection).version());
            assertEquals(ConfigurationHistoryDatabase.FORMAT_80_HISTORY_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection, "activity"));
            new Format80To81DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stampForMigration(connection, 81);
            assertEquals(configuration, SqliteSchemaValidator.fingerprint(connection));
            DatabaseFormatCatalog.requireCurrent(connection);
            var admission = connection.setSavepoint();
            try(var statement = connection.createStatement())
            {
                assertEquals(1, statement.executeUpdate("UPDATE activity.receiver_activity_event SET action_code=10," +
                    "event_type_code=79,duration_ms=NULL,denial_reason_code=NULL,denial_reason_vendor_specific=NULL " +
                    "WHERE id=(SELECT id FROM activity.receiver_activity_event LIMIT 1)"));
                statement.executeUpdate("INSERT INTO activity.conventional_activity_summary" +
                    "(channel_id,frequency_hz,timeslot,first_seen_ms,last_seen_ms,last_event_type_code) " +
                    "VALUES((SELECT id FROM activity.receiver_channel LIMIT 1),851012500,1,1,2,79)");
            }
            connection.rollback(admission); connection.releaseSavepoint(admission);
            assertEquals(eventRows, rows(connection, "SELECT * FROM activity.receiver_activity_event ORDER BY id"));
            connection.commit();
        }
        ConfigurationHistoryDatabase.validatePair(database);
    }

    private static String rows(Connection connection, String sql) throws Exception
    {
        StringBuilder result = new StringBuilder();
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(sql))
        {
            int columns = rows.getMetaData().getColumnCount();
            while(rows.next()) for(int index = 1; index <= columns; index++) result.append(rows.getString(index)).append('|');
        }
        return result.toString();
    }
}
