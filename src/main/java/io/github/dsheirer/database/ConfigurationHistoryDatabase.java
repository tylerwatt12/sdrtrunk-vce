/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database;

import io.github.dsheirer.database.upgrade.DatabaseFormatCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.sqlite.SQLiteConfig;

/** Exact admission of the two files which make one portable receiver profile. Never creates or repairs a file. */
public final class ConfigurationHistoryDatabase
{
    // Exact role signatures; supported historical history layouts remain explicit migration inputs.
    public static final String FORMAT_63_CONFIGURATION_FINGERPRINT = "fb1754c8bf00abc163ad8955f6452151d88477768f7848fd8e71f25fdc6d93d1";
    public static final String FORMAT_77_CONFIGURATION_FINGERPRINT = "d9865528cb5c0d827b1d60245f309134183d89f1c989c8bbb5ef3bdae3c3f568";
    public static final String CONFIGURATION_FINGERPRINT = "a9c557458f4aa76b53d9c2ee3f87e44a54be24f04944e254fd7c1b9eca6339db";
    public static final String FORMAT_79_CONFIGURATION_FINGERPRINT = "dac1a3274a4ed6b84ea1f212b42447b6b165050bd356d1e43b78b2ae4542a836";
    public static final String FORMAT_63_HISTORY_FINGERPRINT = "a359803e101642d77f5ce5591ea2e493bde753696c8ee9e6c0180f5995717d3d";
    public static final String FORMAT_69_HISTORY_FINGERPRINT = "c2443a47e0a9fc529e887076cc5086c75ead2118d52e521027306cc009222ac9";

    public static final String FORMAT_73_HISTORY_FINGERPRINT = "894bff6404d6314954be485f9efc355b029e50360b43fd32fb69c07f9f747336";

    public static final String FORMAT_74_HISTORY_FINGERPRINT = "6ff6891471d8812a2b01f9b95f0f3086bcf9637377825ccb39f4370a0b8bc522";

    public static final String FORMAT_80_HISTORY_FINGERPRINT = "616fe1da679d146faccf82cd907dbdf80215d25afbf79d03c9d23f9a4802b146";

    public static final String HISTORY_FINGERPRINT = "f32fd8b6af9c893d8ff43cef540b269af81ea487c687cb3a1384dd52404abb17";

    /** The versioned signature is checked before any historical role is admitted. */
    public static String historyFingerprint(int version) throws SQLException
    {
        if(version >= 63 && version <= 68) return FORMAT_63_HISTORY_FINGERPRINT;
        if(version >= 69 && version <= 72) return FORMAT_69_HISTORY_FINGERPRINT;
        if(version == 73) return FORMAT_73_HISTORY_FINGERPRINT;
        if(version == 74) return FORMAT_74_HISTORY_FINGERPRINT;
        if(version >= 75 && version <= 80) return FORMAT_80_HISTORY_FINGERPRINT;
        if(version == 81) return HISTORY_FINGERPRINT;
        throw new SQLException("Unsupported activity database format");
    }

    public static boolean isHistoryFingerprint(String fingerprint)
    {
        return HISTORY_FINGERPRINT.equals(fingerprint) || FORMAT_80_HISTORY_FINGERPRINT.equals(fingerprint) || FORMAT_74_HISTORY_FINGERPRINT.equals(fingerprint) ||
            FORMAT_73_HISTORY_FINGERPRINT.equals(fingerprint) ||
            FORMAT_69_HISTORY_FINGERPRINT.equals(fingerprint) ||
            FORMAT_63_HISTORY_FINGERPRINT.equals(fingerprint);
    }
    private ConfigurationHistoryDatabase()
    {
    }

    public static Path companionPath(Path configuration)
    {
        return ActivityDatabasePath.forConfiguration(configuration);
    }

    public static boolean isPairedConfiguration(Connection connection) throws SQLException
    {
        return ConfigurationHistorySchema.CONFIGURATION_ROLE.equals(
            ConfigurationHistorySchema.metadata(connection, ConfigurationHistorySchema.ROLE_KEY));
    }

    public static boolean isPairedConfiguration(Path path) throws IOException, SQLException
    {
        if(!Files.isRegularFile(path))
        {
            throw new IOException("Configuration database is missing");
        }
        try(Connection connection = openReadOnly(path))
        {
            return isPairedConfiguration(connection);
        }
    }

    public static void validateRole(Connection connection, String role) throws SQLException
    {
        validateAdmittedRole(connection, role, SqliteSchemaValidator.fingerprint(connection));
    }

    /** Reuses the exact fingerprint just admitted on this connection while checking all role content. */
    public static void validateAdmittedRole(Connection connection, String role, String admittedFingerprint)
        throws SQLException
    {
        validateAdmittedRole(connection, role, admittedFingerprint, "main");
    }

    /** Validates the already-admitted private companion within its caller-owned migration transaction. */
    public static void validateAdmittedRole(Connection connection, String role, String admittedFingerprint, String schema)
        throws SQLException
    {
        validateRoleIdentity(connection, role, admittedFingerprint, schema);
        if(role.equals(ConfigurationHistorySchema.HISTORY_ROLE))
        {
            io.github.dsheirer.stats.activity.ActivityMessageCatalog.validate(connection, schema, Integer.parseInt(
                ConfigurationHistorySchema.metadata(connection, schema, DatabaseFormatCatalog.FORMAT_VERSION_KEY)) >= 81 ? 79 : 78);
            for(String key: java.util.List.of("conventional_call_output_metrics_started_at_ms",
                "trunked_logical_call_metrics_started_at_ms", "radio_system_metrics_started_at_ms"))
            {
                String value = ConfigurationHistorySchema.metadata(connection, schema, key);
                try
                {
                    if(value == null || Long.parseLong(value) <= 0 || !Long.toString(Long.parseLong(value)).equals(value))
                    {
                        throw new NumberFormatException();
                    }
                }
                catch(NumberFormatException invalid)
                {
                    throw new SQLException("The activity database is missing a valid collection boundary", invalid);
                }
            }
        }
    }

    private static void validateRoleIdentity(Connection connection, String role, String fingerprint) throws SQLException
    {
        validateRoleIdentity(connection, role, fingerprint, "main");
    }

    private static void validateRoleIdentity(Connection connection, String role, String fingerprint, String schema)
        throws SQLException
    {
        String actualRole = ConfigurationHistorySchema.metadata(connection, schema, ConfigurationHistorySchema.ROLE_KEY);
        String pairId = ConfigurationHistorySchema.metadata(connection, schema, ConfigurationHistorySchema.PAIR_ID_KEY);
        if(!java.util.Set.of(ConfigurationHistorySchema.CONFIGURATION_ROLE, ConfigurationHistorySchema.HISTORY_ROLE)
            .contains(role) || !role.equals(actualRole) || pairId == null || !pairId.matches(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        {
            throw new SQLException("The configuration/activity database identity is missing or invalid");
        }
        String versionText = ConfigurationHistorySchema.metadata(connection, schema, DatabaseFormatCatalog.FORMAT_VERSION_KEY);
        int version;
        try
        {
            version = Integer.parseInt(versionText);
            if(version < 63 || version > DatabaseFormatCatalog.CURRENT_VERSION || !Integer.toString(version).equals(versionText))
                throw new NumberFormatException();
        }
        catch(NumberFormatException invalid)
        {
            throw new SQLException("The " + role + " database format marker is missing or incompatible");
        }
        String expected = role.equals(ConfigurationHistorySchema.CONFIGURATION_ROLE) ?
            (version < 77 ? FORMAT_63_CONFIGURATION_FINGERPRINT : version < 79 ? FORMAT_77_CONFIGURATION_FINGERPRINT : version < 80 ? FORMAT_79_CONFIGURATION_FINGERPRINT : CONFIGURATION_FINGERPRINT) : historyFingerprint(version);
        if(!expected.equals(fingerprint))
            throw new SQLException("The " + role + " database does not have the exact format-" + version + " schema");
    }

    public static void validatePair(Path configuration) throws IOException, SQLException
    {
        validatePair(configuration, true);
    }

    /** Migration/snapshot admission permits repairable content while requiring exact paired schemas and identities. */
    public static void validatePairIdentity(Path configuration) throws IOException, SQLException
    {
        validatePair(configuration, false);
    }

    private static void validatePair(Path configuration, boolean validateConfigurationContent)
        throws IOException, SQLException
    {
        requireNoPendingSplit(configuration);
        Path history = companionPath(configuration);
        if(Files.isSymbolicLink(configuration) || Files.isSymbolicLink(history) ||
            !Files.isRegularFile(configuration) || !Files.isRegularFile(history))
        {
            throw new IOException("A complete configuration/activity database pair is required. " +
                "Restore both matching files or complete the Application Migrator update.");
        }
        try(Connection config = openReadOnly(configuration); Connection activity = openReadOnly(history))
        {
            SdrTrunkDatabaseStartup.requireMainTrackDatabase(config);
            SdrTrunkDatabaseStartup.requireMainTrackDatabase(activity);
            if(validateConfigurationContent)
            {
                validateRole(activity, ConfigurationHistorySchema.HISTORY_ROLE);
                DatabaseFormatCatalog.requireCurrent(config);
                DatabaseFormatCatalog.requireCurrent(activity);
            }
            else
            {
                validateRoleIdentity(config, ConfigurationHistorySchema.CONFIGURATION_ROLE,
                    SqliteSchemaValidator.fingerprint(config));
                validateRoleIdentity(activity, ConfigurationHistorySchema.HISTORY_ROLE,
                    SqliteSchemaValidator.fingerprint(activity));
            }
            if(!ConfigurationHistorySchema.metadata(config, ConfigurationHistorySchema.PAIR_ID_KEY).equals(
                ConfigurationHistorySchema.metadata(activity, ConfigurationHistorySchema.PAIR_ID_KEY)))
            {
                throw new SQLException("The configuration and activity databases belong to different profiles");
            }
            int configurationVersion = Integer.parseInt(ConfigurationHistorySchema.metadata(config,
                DatabaseFormatCatalog.FORMAT_VERSION_KEY));
            int activityVersion = Integer.parseInt(ConfigurationHistorySchema.metadata(activity,
                DatabaseFormatCatalog.FORMAT_VERSION_KEY));
            if(configurationVersion < activityVersion || configurationVersion >= 69 && activityVersion < 69 ||
                configurationVersion >= 70 && activityVersion < 70 ||
                configurationVersion >= 71 && activityVersion < 71)
                throw new SQLException("The configuration and activity database versions are incompatible");
        }
    }

    public static void requireNoPendingSplit(Path configuration) throws IOException
    {
        if(Files.exists(ActivityDatabasePath.splitReceipt(configuration)))
        {
            throw new IOException("The configuration/activity database update was interrupted. " +
                "Complete it with the Application Migrator before starting the receiver.");
        }
    }

    public static Connection openReadOnly(Path database) throws SQLException
    {
        SQLiteConfig options = new SQLiteConfig();
        options.setReadOnly(true);
        options.setBusyTimeout(SdrTrunkDatabase.BUSY_TIMEOUT_MILLISECONDS);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database, options.toProperties());
        try(Statement statement = connection.createStatement())
        {
            statement.execute("PRAGMA query_only=ON");
            statement.execute("PRAGMA foreign_keys=ON");
        }
        catch(SQLException failure)
        {
            connection.close();
            throw failure;
        }
        return connection;
    }
}
