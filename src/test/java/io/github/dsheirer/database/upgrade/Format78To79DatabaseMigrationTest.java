/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.alerts.NotificationDestination;
import io.github.dsheirer.alerts.TopicAlertStore;
import io.github.dsheirer.database.ActivityDatabasePath;
import io.github.dsheirer.database.ConfigurationHistoryDatabase;
import io.github.dsheirer.database.SdrTrunkDatabaseStartup;
import io.github.dsheirer.database.SqliteSchemaValidator;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Format78To79DatabaseMigrationTest
{
    @TempDir Path directory;

    @Test void preservesDirectOwnershipAndHistoryRetiresHostedWorkAndRollsBackForRetry() throws Exception
    {
        Path database = populated78();
        try(var connection = openPair(database))
        {
            String activityFingerprint = SqliteSchemaValidator.fingerprint(connection, "activity");
            String messageTree = scalar(connection, "SELECT rootpage FROM sqlite_schema WHERE name='topic_alert_message'");
            connection.setAutoCommit(false);
            migrate(connection);
            assertConverted(connection, messageTree, activityFingerprint);
            connection.rollback();
            assertEquals(78, DatabaseFormatCatalog.inspect(connection).version());
            assertEquals("queued", scalar(connection, "SELECT state FROM topic_alert_delivery WHERE id=790002"));
            assertEquals("2", scalar(connection, "SELECT count(*) FROM topic_alert_device WHERE id IN ('migration-browser','migration-hosted')"));
            migrate(connection); connection.commit();
            assertConverted(connection, messageTree, activityFingerprint);
        }
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        ConfigurationHistoryDatabase.validatePair(database);
        SdrTrunkDatabaseStartup.validateGlobalDatabaseForStartup(database);
        var destination = new TopicAlertStore(database).findBrowserByTokenHash("f".repeat(64)).orElseThrow();
        assertEquals("migration-browser", destination.id());
        assertEquals("migration-topic", destination.topicIds().getFirst());
        var browser = assertInstanceOf(NotificationDestination.Browser.class, destination.target());
        assertEquals("https://push.example.test/retained", browser.endpoint());
        assertFalse(browser.subscriptionExpired());
        assertEquals("VCE test", new TopicAlertStore(database).configuration().senderLabel());
    }

    @Test void ownedUpgradeAndCurrentNoopUseTheSameExactFreshTarget() throws Exception
    {
        Path database = populated78();
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        try(var connection = openPair(database))
        {
            assertEquals(DatabaseFormatCatalog.CURRENT_VERSION, DatabaseFormatCatalog.requireCurrent(connection).version());
            assertEquals(ConfigurationHistoryDatabase.CONFIGURATION_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection));
            assertEquals("cancelled", scalar(connection, "SELECT state FROM topic_alert_delivery WHERE id=790002"));
        }
        ApplicationDatabaseMigrator.migrateInPlace(database, null);
        Path fresh = directory.resolve("fresh.sqlite"); SdrTrunkDatabaseStartup.createGlobalDatabase(fresh);
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + fresh))
        { assertEquals(ConfigurationHistoryDatabase.CONFIGURATION_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection)); }
    }

    @Test void emptyDeliveryTableRetainsItsAllocatorHighWaterMark() throws Exception
    {
        Path database = populated78();
        try(var connection = openPair(database); var statement = connection.createStatement())
        {
            statement.executeUpdate("DELETE FROM topic_alert_delivery");
            connection.setAutoCommit(false); migrate(connection); connection.commit();
            assertEquals("790002", scalar(connection, "SELECT seq FROM sqlite_sequence WHERE name='topic_alert_delivery'"));
        }
    }

    private Path populated78() throws Exception
    {
        Path database = Format78TestDatabase.create(directory.resolve("source.sqlite"));
        try(var connection = openPair(database); var statement = connection.createStatement())
        {
            statement.executeUpdate("INSERT INTO topic_alert_topic VALUES('migration-topic','Migration topic','',0,1,0)");
            statement.executeUpdate("UPDATE application_settings SET settings_json='{\"revision\":5,\"builtin_action_button_enabled\":false,\"push\":{\"enabled\":true,\"mode\":\"direct\",\"site_url\":\"https://vce.example.test\",\"sender_label\":\"VCE test\"}}' WHERE key='alert.configuration'");
            statement.executeUpdate("INSERT OR REPLACE INTO application_settings VALUES('alerts.push.credentials','{\"directPublicKey\":\"retained-public\",\"directPrivateKey\":\"retained-private\",\"apiKey\":\"retired-hosted-value\"}',1)");
            statement.executeUpdate("INSERT INTO topic_alert_device VALUES('migration-browser','Retained browser','direct','','https://push.example.test/retained','key','auth','" + "f".repeat(64) + "',0)");
            statement.executeUpdate("INSERT INTO topic_alert_device VALUES('migration-hosted','Hosted phone','proxy','remote-hosted','','','','" + "e".repeat(64) + "',0)");
            statement.executeUpdate("INSERT INTO topic_alert_membership VALUES('migration-browser','migration-topic'),('migration-hosted','migration-topic')");
            statement.executeUpdate("INSERT INTO topic_alert_message(id,rule_id,topic_id,topic_name,alert_name,title,body,click_action,event_type,created_at_ms,expires_at_ms) VALUES('migration-alert','old-rule','migration-topic','Migration topic','Rule','Original title','Original body','details','call',1800000000000,1800003600000)");
            statement.executeUpdate("INSERT INTO topic_alert_delivery VALUES(790001,'migration-alert','migration-browser','','direct','pending',0,1800000000000,'','',1800000000000),(790002,'migration-alert','migration-hosted','remote-hosted','proxy','queued',1,1800000000000,'remote-alert','',1800000000000)");
        }
        return database;
    }
    private static void migrate(Connection connection) throws Exception
    {
        long hosted = Long.parseLong(scalar(connection, "SELECT count(*) FROM topic_alert_device WHERE method='proxy'"));
        long pairings = Long.parseLong(scalar(connection, "SELECT count(*) FROM topic_alert_enrollment"));
        long unsent = Long.parseLong(scalar(connection, "SELECT count(*) FROM topic_alert_delivery WHERE method='proxy' AND state IN ('pending','retry','queued')"));
        var effects = new Format78To79DatabaseMigration().migrateAndReport(connection);
        assertEquals(hosted, effects.stream().filter(effect -> effect.subject().equals("hosted subscriptions")).findFirst().orElseThrow().affectedRows());
        assertEquals(pairings, effects.stream().filter(effect -> effect.subject().equals("temporary hosted pairings")).findFirst().orElseThrow().affectedRows());
        assertEquals(unsent, effects.stream().filter(effect -> effect.subject().equals("unsent hosted notifications")).findFirst().orElseThrow().affectedRows());
        DatabaseFormatCatalog.stampForMigration(connection, 79);
        assertEquals(79, DatabaseFormatCatalog.inspect(connection).version());
    }
    private static void assertConverted(Connection connection, String messageTree, String activityFingerprint) throws Exception
    {
        assertEquals(ConfigurationHistoryDatabase.FORMAT_79_CONFIGURATION_FINGERPRINT, SqliteSchemaValidator.fingerprint(connection));
        assertEquals(activityFingerprint, SqliteSchemaValidator.fingerprint(connection, "activity"));
        assertEquals(messageTree, scalar(connection, "SELECT rootpage FROM sqlite_schema WHERE name='topic_alert_message'"));
        assertEquals("Original body", scalar(connection, "SELECT body FROM topic_alert_message WHERE id='migration-alert'"));
        assertEquals("pending", scalar(connection, "SELECT state FROM topic_alert_delivery WHERE id=790001"));
        assertEquals("cancelled", scalar(connection, "SELECT state FROM topic_alert_delivery WHERE id=790002"));
        assertEquals("retired-cloud", scalar(connection, "SELECT connector FROM topic_alert_delivery WHERE id=790002"));
        assertEquals("retained-private", scalar(connection, "SELECT json_extract(settings_json,'$.browser.private_key') FROM application_settings WHERE key='alerts.notification.connectors'"));
        assertEquals("1", scalar(connection, "SELECT json_extract(settings_json,'$.browser.enabled') FROM application_settings WHERE key='alerts.notification.connectors'"));
        assertEquals("0", scalar(connection, "SELECT count(*) FROM application_settings WHERE key='alerts.push.credentials'"));
        assertEquals("0", scalar(connection, "SELECT count(*) FROM sqlite_schema WHERE name IN ('topic_alert_device','topic_alert_membership','topic_alert_enrollment','topic_alert_enrollment_topic')"));
        assertEquals("ok", scalar(connection, "PRAGMA integrity_check"));
        try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA foreign_key_check"))
        { assertFalse(rows.next()); }
    }
    private static Connection openPair(Path database) throws Exception
    {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
        try(var attach = connection.prepareStatement("ATTACH DATABASE ? AS activity"))
        { attach.setString(1, ActivityDatabasePath.forConfiguration(database).toString()); attach.execute(); }
        return connection;
    }
    private static String scalar(Connection connection, String sql) throws SQLException
    {
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(sql))
        { return rows.next() ? rows.getString(1) : null; }
    }
}
