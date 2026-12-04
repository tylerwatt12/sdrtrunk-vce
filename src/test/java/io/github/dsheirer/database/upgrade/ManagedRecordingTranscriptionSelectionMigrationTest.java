/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.database.upgrade;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.record.managed.ManagedRecordingSchema;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.ProgressHandler;

class ManagedRecordingTranscriptionSelectionMigrationTest
{
    @TempDir Path directory;

    @Test void statusWideningPreservesHistoryAndIndexesAndSkippedCallsDoNotAccumulatePendingWork() throws Exception
    {
        Path database = directory.resolve("format12.sqlite");
        var trees = new LinkedHashMap<String,Integer>();
        String original;
        int pending;
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var sql = connection.createStatement())
        {
            byte[] frozen;
            try(var input = getClass().getResourceAsStream("/database/managed-recordings-format-12.sql"))
            { assertNotNull(input); frozen = input.readAllBytes(); }
            assertEquals("f4d079dbf932794a0bf704a918d3d4aeaadb05c64915aa21b78afc88ae0ca079", java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(frozen)));
            for(String ddl: new String(frozen, java.nio.charset.StandardCharsets.UTF_8).lines().toList()) sql.execute(ddl);
            ManagedRecordingSchema.validate(connection, 12);
            sql.executeUpdate("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<20000) " +
                "INSERT INTO recording_call(start_ms,end_ms,duration_ms,relative_path,size_bytes,protocol,call_type,voice_type) " +
                "SELECT 1000,2000,1000,'call-'||i||'.mp3',64,1,1,1 FROM n");
            sql.executeUpdate("UPDATE catalog_metadata SET call_count=call_count+20000,total_bytes=total_bytes+1280000");
            try(var rows = sql.executeQuery("SELECT name,rootpage FROM sqlite_schema WHERE rootpage>0"))
            { while(rows.next()) trees.put(rows.getString(1), rows.getInt(2)); }
            original = recordingFacts(connection);
            try(var rows = sql.executeQuery("SELECT count(*) FROM recording_call WHERE transcription_status='pending'"))
            { assertTrue(rows.next()); pending = rows.getInt(1); }
        }
        assertThrows(SQLException.class, () -> ManagedRecordingCatalogMigrator.migrate(database, false,
            connection -> { throw new SQLException("Injected before commit"); },
            path -> DriverManager.getConnection("jdbc:sqlite:" + path)));
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database))
        { ManagedRecordingSchema.validate(connection, 12); }
        AtomicInteger operations = new AtomicInteger();
        assertTrue(ManagedRecordingCatalogMigrator.migrate(database, false, connection -> {}, path -> {
            var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
            ProgressHandler.setHandler(connection, 100, new ProgressHandler()
            { @Override protected int progress() { return operations.incrementAndGet() > 1000 ? 1 : 0; } });
            return connection;
        }).migrated(), "Upgrade must remain bounded with 20,000 retained calls");
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var sql = connection.createStatement())
        {
            ManagedRecordingSchema.validate(connection, 13);
            var after = new LinkedHashMap<String,Integer>();
            try(var rows = sql.executeQuery("SELECT name,rootpage FROM sqlite_schema WHERE rootpage>0"))
            { while(rows.next()) after.put(rows.getString(1), rows.getInt(2)); }
            assertEquals(trees, after, "No recording table or index may be rebuilt");
            try(var rows = sql.executeQuery("SELECT count(*) FROM recording_call WHERE transcription_status='pending'"))
            { assertTrue(rows.next()); assertEquals(pending, rows.getInt(1)); }
            assertEquals(original, recordingFacts(connection));
            sql.executeUpdate("UPDATE recording_call SET transcription_status='skipped'");
            assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE recording_call SET transcription_status='invalid' WHERE id=41"));
            operations.set(0);
            ProgressHandler.setHandler(connection, 100, new ProgressHandler()
            { @Override protected int progress() { return operations.incrementAndGet() > 50 ? 1 : 0; } });
            try(var rows = sql.executeQuery("SELECT id FROM recording_call INDEXED BY idx_recording_call_transcription_pending " +
                "WHERE transcription_status='pending' AND id>0 AND duration_ms>=500 ORDER BY id LIMIT 1"))
            { assertFalse(rows.next(), "Excluded calls must not be visited on every transcription poll"); }
            finally { ProgressHandler.clearHandler(connection); }
        }
    }
    private static String recordingFacts(java.sql.Connection connection) throws Exception
    {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try(var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT * FROM recording_call ORDER BY id"))
        {
            while(rows.next()) for(int column = 1; column <= rows.getMetaData().getColumnCount(); column++)
                digest.update((String.valueOf(rows.getObject(column)) + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

}
