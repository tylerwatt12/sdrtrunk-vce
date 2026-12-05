/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.database.ActivityDatabasePath;
import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.SqliteSchemaValidator;
import java.nio.file.Path;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Format79To80DatabaseMigrationTest
{
    @TempDir Path directory;

    @Test void preservesOldChoicesAndHistoryAndRollsBackForRetry() throws Exception
    {
        Path database = Format79TestDatabase.create(directory.resolve("configuration.sqlite"));
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
        {
            attach.setString(1, ActivityDatabasePath.forConfiguration(database).toString()); attach.execute();
            String history = SqliteSchemaValidator.fingerprint(connection, "activity");
            connection.setAutoCommit(false);
            new Format79To80DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stampForMigration(connection, 80);
            assertEquals(ConfigurationHistoryDatabase.CONFIGURATION_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection));
            try(var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SELECT count(*) FROM alias WHERE record_mbe<>0 OR transcribe_recordings<>1"))
            { assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); }
            assertEquals(history, SqliteSchemaValidator.fingerprint(connection, "activity"));
            connection.rollback();
            assertEquals(79, DatabaseFormatCatalog.inspect(connection).version());
            assertEquals(ConfigurationHistoryDatabase.FORMAT_79_CONFIGURATION_FINGERPRINT,
                SqliteSchemaValidator.fingerprint(connection));
            new Format79To80DatabaseMigration().migrate(connection);
            DatabaseFormatCatalog.stampForMigration(connection, 80);
            assertEquals(80, DatabaseFormatCatalog.inspect(connection).version());
            connection.commit();
        }
        ConfigurationHistoryDatabase.validatePairIdentity(database);
    }
}
