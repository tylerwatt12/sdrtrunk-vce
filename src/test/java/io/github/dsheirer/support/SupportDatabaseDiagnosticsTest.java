/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.support;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.database.ActivityDatabasePath;
import io.github.dsheirer.database.SdrTrunkTestDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.ProgressHandler;

class SupportDatabaseDiagnosticsTest
{
    @TempDir Path directory;

    @Test void missingDatabaseIsUnavailableWithoutCreatingAProfile()
    {
        Path configuration = directory.resolve("sdrtrunk.sqlite");
        var result = SupportDatabaseDiagnostics.collect(configuration);
        var activity = object(result, "activity");
        assertEquals(-1L, activity.get("file_size_bytes"));
        assertEquals(0L, activity.get("wal_size_bytes"));
        assertEquals("unavailable", activity.get("read_status"));
        assertFalse(Files.exists(configuration));
        assertFalse(Files.exists(ActivityDatabasePath.forConfiguration(configuration)));
    }

    @Test void emptyCurrentHistoryIsDistinguishedFromFailedDiscovery() throws Exception
    {
        Path configuration = fixture();
        byte[] beforeConfig = Files.readAllBytes(configuration);
        byte[] beforeHistory = Files.readAllBytes(ActivityDatabasePath.forConfiguration(configuration));
        var result = SupportDatabaseDiagnostics.collect(configuration);
        var activity = object(result, "activity");
        assertEquals(Files.size(configuration), object(result,"configuration").get("file_size_bytes"));
        assertEquals(Files.size(ActivityDatabasePath.forConfiguration(configuration)), activity.get("file_size_bytes"));
        assertEquals("available", activity.get("read_status"));
        for(String key: new String[]{"detailed_events", "trunked_identity_call_buckets"})
        {
            var bounds = object(activity,key);
            assertEquals("empty", bounds.get("status"));
            assertNull(bounds.get("oldest_at_ms"));
            assertNull(bounds.get("newest_at_ms"));
            assertNull(bounds.get("oldest_age_ms"));
            assertEquals(0L, bounds.get("span_ms"));
        }
        assertArrayEquals(beforeConfig, Files.readAllBytes(configuration));
        assertArrayEquals(beforeHistory, Files.readAllBytes(ActivityDatabasePath.forConfiguration(configuration)));
    }

    @Test void readsUncheckpointedWalAndRealHistoryInsteadOfConfiguredRetentionOrInsertionOrder() throws Exception
    {
        Path configuration = fixture();
        Path history = ActivityDatabasePath.forConfiguration(configuration);
        long now = System.currentTimeMillis();
        long oldest = now - TimeUnit.DAYS.toMillis(9);
        long newest = now - TimeUnit.HOURS.toMillis(1);
        try(Connection writer = DriverManager.getConnection("jdbc:sqlite:" + history); var sql = writer.createStatement())
        {
            sql.execute("PRAGMA journal_mode=WAL");
            sql.execute("PRAGMA wal_autocheckpoint=0");
            seedParent(writer);
            sql.executeUpdate("INSERT INTO receiver_activity_event(id,channel_id,observed_at_ms,action_code) VALUES" +
                "(1,1," + newest + ",4),(2,1," + oldest + ",4),(3,1," + newest + ",4)");
            sql.executeUpdate("INSERT OR REPLACE INTO statistics_status(key,value,updated_at_ms) VALUES" +
                "('retention_days','360',"+now+"),('last_retention_deleted_rows','0',"+now+")," +
                "('private-host','must-not-export',"+now+")");
            sql.executeUpdate("INSERT INTO trunked_logical_call_identity_bucket(radio_system_id,bucket_start_ms," +
                "identity_role_code,identity_kind_code,identity_summary_id,logical_call_count) VALUES" +
                "(1,"+(oldest-3600000)+",1,1,42,1),(1,"+newest+",1,1,42,1)");
            long walSize = Files.size(history.resolveSibling(history.getFileName()+"-wal"));
            assertTrue(walSize > 0);
            var result = SupportDatabaseDiagnostics.collect(configuration);
            var activity = object(result,"activity");
            assertEquals("available", activity.get("read_status"));
            assertEquals(walSize, activity.get("wal_size_bytes"));
            var bounds = object(activity,"detailed_events");
            assertEquals("available", bounds.get("status"));
            assertEquals(oldest, bounds.get("oldest_at_ms"));
            assertEquals(newest, bounds.get("newest_at_ms"));
            assertEquals(newest-oldest, bounds.get("span_ms"));
            assertEquals((long)result.get("sampled_at_ms")-oldest, bounds.get("oldest_age_ms"));
            assertEquals(oldest-3600000, object(activity,"trunked_identity_call_buckets").get("oldest_at_ms"));
            assertEquals(360L, object(object(activity,"statistics_status"),"retention_days").get("value"));
            assertEquals((long)activity.get("page_size_bytes") * (long)activity.get("page_count"), activity.get("logical_size_bytes"));
            assertFalse(result.toString().contains("private-host"));
            assertFalse(result.toString().contains(history.toString()));
            assertEquals(walSize, Files.size(history.resolveSibling(history.getFileName()+"-wal")), "The collector must not checkpoint");
        }
    }

    @Test void boundarySeeksStayBoundedAsHistoryGrowsAndMissingIndexesDoNotBecomeScans() throws Exception
    {
        Path configuration = fixture();
        Path history = ActivityDatabasePath.forConfiguration(configuration);
        try(Connection connection = DriverManager.getConnection("jdbc:sqlite:" + history); var sql = connection.createStatement())
        {
            seedParent(connection);
            sql.executeUpdate("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<100000) " +
                "INSERT INTO receiver_activity_event(id,channel_id,observed_at_ms,action_code) SELECT i,1,1000000-i,4 FROM n");
            int[] steps = {0};
            ProgressHandler.setHandler(connection,1,new ProgressHandler() {
                @Override protected int progress() { return ++steps[0] > 1000 ? 1 : 0; }
            });
            try
            {
                for(String query: new String[]{SupportDatabaseDiagnostics.OLDEST_EVENT_SQL, SupportDatabaseDiagnostics.NEWEST_EVENT_SQL,
                    SupportDatabaseDiagnostics.OLDEST_CALL_BUCKET_SQL, SupportDatabaseDiagnostics.NEWEST_CALL_BUCKET_SQL})
                {
                    try(var plan=sql.executeQuery("EXPLAIN QUERY PLAN "+query))
                    {
                        boolean index=false;
                        while(plan.next()) index |= plan.getString("detail").contains("USING COVERING INDEX idx_");
                        assertTrue(index,query);
                    }
                    try(var rows=sql.executeQuery(query)) { while(rows.next()) assertTrue(rows.getLong(1)>0); }
                }
            }
            finally { ProgressHandler.clearHandler(connection); }
            assertTrue(steps[0] < 1000, "Four endpoint queries must not enumerate retained history");
            sql.execute("DROP INDEX idx_receiver_activity_event_retention");
        }
        var activity=object(SupportDatabaseDiagnostics.collect(configuration),"activity");
        assertEquals("partial",activity.get("read_status"));
        assertEquals("unavailable",object(activity,"detailed_events").get("status"));
        assertEquals("empty",object(activity,"trunked_identity_call_buckets").get("status"));
    }

    @Test void interruptedReadStillPreservesTheFileSizes() throws Exception
    {
        Path configuration=fixture();
        Thread.currentThread().interrupt();
        Map<String,Object> activity;
        try { activity=object(SupportDatabaseDiagnostics.collect(configuration),"activity"); }
        finally { Thread.interrupted(); }
        assertTrue((long)activity.get("file_size_bytes")>0);
        assertEquals("unavailable", activity.get("read_status"));
    }

    private Path fixture() throws Exception
    {
        Path configuration=directory.resolve("sdrtrunk.sqlite");
        SdrTrunkTestDatabase.create(configuration);
        return configuration;
    }

    private static void seedParent(Connection connection) throws Exception
    {
        try(var sql=connection.createStatement())
        {
            sql.executeUpdate("INSERT INTO receiver_channel(id,configuration_id,first_seen_ms,last_seen_ms) " +
                "VALUES(1,'00000000-0000-0000-0000-000000000001',1,1)");
            sql.executeUpdate("INSERT INTO radio_system(id,system_key,protocol_code,address_domain_code,p25_wacn,p25_system_id,first_seen_ms,last_seen_ms) " +
                "VALUES(1,'p25:bee00:001',1,0,781824,1,1,1)");
            sql.executeUpdate("INSERT INTO radio_system_identity_summary(id,radio_system_id,identity_kind_code,home_wacn,home_system_id,identity_id,first_seen_ms,last_seen_ms) " +
                "VALUES(42,1,1,781824,1,101,1,1)");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> object(Map<String,Object> parent,String key) { return (Map<String,Object>)parent.get(key); }
}
