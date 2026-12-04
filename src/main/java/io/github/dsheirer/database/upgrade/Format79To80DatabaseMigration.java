/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.ConfigurationHistorySchema;
import io.github.dsheirer.database.SqliteSchemaValidator;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/** Adds independent codec-recording and transcription choices to bounded alias configuration. */
final class Format79To80DatabaseMigration implements DatabaseMigrationStep
{
    public String id() { return "alias-recording-options-v1"; }
    public String description() { return "Add per-alias codec recording and transcription choices"; }
    public int sourceVersion() { return 79; }
    public int targetVersion() { return 80; }

    public List<DatabaseMigrationEffect> declaredEffects()
    {
        return List.of(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.PRESERVE,
                "configuration and receiver history", 0,
                "Preserve channels, auto-start positions, settings, recordings and every retained event and index"),
            new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.DEFAULT,
                "alias recording choices", 0,
                "Begin MBE disabled and transcription enabled; inspect bounded alias rows only"));
    }

    public List<DatabaseMigrationEffect> inspectSource(Connection connection) { return declaredEffects(); }

    public void migrateSource(Connection connection) throws SQLException
    {
        ApplicationMigrationTransaction.requireActive(connection);
        boolean configurationOwner = ConfigurationHistoryDatabase.isPairedConfiguration(connection);
        if(!configurationOwner && !ConfigurationHistorySchema.HISTORY_ROLE.equals(
            ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.ROLE_KEY)))
            throw new SQLException("Alias recording options migration requires a recognized database role");
        String companion = configurationOwner ? "activity" : "configuration";
        String role = configurationOwner ? ConfigurationHistorySchema.HISTORY_ROLE :
            ConfigurationHistorySchema.CONFIGURATION_ROLE;
        ConfigurationHistoryDatabase.validateAdmittedRole(connection, role,
            SqliteSchemaValidator.fingerprint(connection, companion), companion);
        if(!"79".equals(ConfigurationHistorySchema.metadata(connection, companion,
            DatabaseFormatCatalog.FORMAT_VERSION_KEY)) ||
            !Objects.equals(ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.PAIR_ID_KEY),
                ConfigurationHistorySchema.metadata(connection, companion, ConfigurationHistorySchema.PAIR_ID_KEY)))
            throw new SQLException("Alias recording options requires its exact matching format-79 companion");

        // ADD COLUMN preserves the configuration table and indexes. Its boolean CHECK visits only alias rows.
        // A pre-63 monolith completing the same adjacent chain has its configuration attached at this point.
        ConfigurationHistorySchema.addAliasRecordingOptions(connection, configurationOwner ? "main" : "configuration");
        try(var update = connection.prepareStatement("UPDATE " + companion +
            ".database_metadata SET value='80',updated_at_ms=? WHERE key=? AND value='79'"))
        {
            update.setLong(1, System.currentTimeMillis());
            update.setString(2, DatabaseFormatCatalog.FORMAT_VERSION_KEY);
            if(update.executeUpdate() != 1)
                throw new SQLException("The companion format marker changed during alias recording options migration");
        }
        ConfigurationHistoryDatabase.validateAdmittedRole(connection, role,
            SqliteSchemaValidator.fingerprint(connection, companion), companion);
    }
}
