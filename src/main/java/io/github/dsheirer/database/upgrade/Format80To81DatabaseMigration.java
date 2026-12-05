/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.ConfigurationHistorySchema;
import io.github.dsheirer.database.SqliteSchemaValidator;
import io.github.dsheirer.stats.activity.ReceiverActivitySchema;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/** Retains emergency acknowledgments as their own prospective message type. */
final class Format80To81DatabaseMigration implements DatabaseMigrationStep
{
    public String id() { return "emergency-acknowledgment-v1"; }
    public String description() { return "Distinguish emergency alarm acknowledgments in Activity"; }
    public int sourceVersion() { return 80; }
    public int targetVersion() { return 81; }

    public List<DatabaseMigrationEffect> declaredEffects()
    {
        return List.of(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.PRESERVE,
            "configuration and retained Activity", 0,
            "Preserve every row, counter, identity, setting, index and allocator; do not guess old acknowledgment services"),
            new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.TRANSFORM,
                "emergency acknowledgment message definition", 1,
                "Admit one new event code and catalogue definition for new reception without scanning retained events"));
    }

    public List<DatabaseMigrationEffect> inspectSource(Connection connection) { return declaredEffects(); }

    public void migrateSource(Connection connection) throws SQLException
    {
        ApplicationMigrationTransaction.requireActive(connection);
        boolean configurationOwner = ConfigurationHistoryDatabase.isPairedConfiguration(connection);
        if(!configurationOwner && !ConfigurationHistorySchema.HISTORY_ROLE.equals(
            ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.ROLE_KEY)))
            throw new SQLException("Emergency acknowledgment migration requires a recognized database role");
        String companion = configurationOwner ? "activity" : "configuration";
        String role = configurationOwner ? ConfigurationHistorySchema.HISTORY_ROLE : ConfigurationHistorySchema.CONFIGURATION_ROLE;
        ConfigurationHistoryDatabase.validateAdmittedRole(connection, role,
            SqliteSchemaValidator.fingerprint(connection, companion), companion);
        if(!"80".equals(ConfigurationHistorySchema.metadata(connection, companion, DatabaseFormatCatalog.FORMAT_VERSION_KEY)) ||
            !Objects.equals(ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.PAIR_ID_KEY),
                ConfigurationHistorySchema.metadata(connection, companion, ConfigurationHistorySchema.PAIR_ID_KEY)))
            throw new SQLException("Emergency acknowledgment migration requires its exact matching format-80 companion");

        ReceiverActivitySchema.addEmergencyAcknowledgment(connection, configurationOwner ? "activity" : "main");
        try(var update = connection.prepareStatement("UPDATE " + companion +
            ".database_metadata SET value='81',updated_at_ms=? WHERE key=? AND value='80'"))
        {
            update.setLong(1, System.currentTimeMillis()); update.setString(2, DatabaseFormatCatalog.FORMAT_VERSION_KEY);
            if(update.executeUpdate() != 1) throw new SQLException("The companion format marker changed during emergency acknowledgment migration");
        }
    }
}
