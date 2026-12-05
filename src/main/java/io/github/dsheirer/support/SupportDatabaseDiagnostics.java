/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.support;

import io.github.dsheirer.database.ActivityDatabasePath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;

/** Small support-report metadata reads; never count, export, checkpoint or compact retained history. */
final class SupportDatabaseDiagnostics
{
    private static final long QUERY_BUDGET_NANOSECONDS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
    static final String OLDEST_EVENT_SQL = "SELECT observed_at_ms FROM receiver_activity_event " +
        "INDEXED BY idx_receiver_activity_event_retention ORDER BY observed_at_ms, id LIMIT 1";
    static final String NEWEST_EVENT_SQL = "SELECT observed_at_ms FROM receiver_activity_event " +
        "INDEXED BY idx_receiver_activity_event_retention ORDER BY observed_at_ms DESC, id DESC LIMIT 1";
    static final String OLDEST_CALL_BUCKET_SQL = "SELECT bucket_start_ms FROM trunked_logical_call_identity_bucket " +
        "INDEXED BY idx_trunked_logical_identity_dashboard_time ORDER BY bucket_start_ms LIMIT 1";
    static final String NEWEST_CALL_BUCKET_SQL = "SELECT bucket_start_ms FROM trunked_logical_call_identity_bucket " +
        "INDEXED BY idx_trunked_logical_identity_dashboard_time ORDER BY bucket_start_ms DESC LIMIT 1";

    private SupportDatabaseDiagnostics() {}

    static Map<String,Object> collect(Path configuration)
    {
        long sampledAt = System.currentTimeMillis();
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("sampled_at_ms", sampledAt);
        result.put("configuration", fileInformation(configuration));
        Path history = ActivityDatabasePath.forConfiguration(configuration);
        Map<String,Object> activity = fileInformation(history);
        result.put("activity", activity);
        activity.put("read_status", "unavailable");
        if(!Files.isRegularFile(history)) return result;

        long deadline = System.nanoTime() + QUERY_BUDGET_NANOSECONDS;
        SQLiteConfig options = new SQLiteConfig();
        options.setReadOnly(true);
        options.setBusyTimeout(100);
        try(Connection connection = DriverManager.getConnection("jdbc:sqlite:" + history, options.toProperties()))
        {
            ProgressHandler.setHandler(connection, 1, new ProgressHandler()
            {
                @Override protected int progress()
                {
                    return Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline ? 1 : 0;
                }
            });
            try
            {
                try(var statement = connection.createStatement()) { statement.execute("PRAGMA query_only=ON"); }
                connection.setAutoCommit(false);
                // One short WAL-aware read snapshot. Disk file/WAL sizes above are separate filesystem samples.
                activity.put("sqlite_version", text(connection, "SELECT sqlite_version()"));
                activity.put("journal_mode", text(connection, "PRAGMA journal_mode"));
                long pageSize = number(connection, "PRAGMA page_size");
                long pages = number(connection, "PRAGMA page_count");
                long freePages = number(connection, "PRAGMA freelist_count");
                activity.put("page_size_bytes", pageSize);
                activity.put("page_count", pages);
                activity.put("freelist_page_count", freePages);
                activity.put("logical_size_bytes", Math.multiplyExact(pageSize, pages));
                activity.put("reusable_page_bytes", Math.multiplyExact(pageSize, freePages));
                boolean events = historyBounds(connection, activity, "detailed_events", OLDEST_EVENT_SQL,
                    NEWEST_EVENT_SQL, sampledAt);
                boolean calls = historyBounds(connection, activity, "trunked_identity_call_buckets", OLDEST_CALL_BUCKET_SQL,
                    NEWEST_CALL_BUCKET_SQL, sampledAt);
                // These are the writer's recorded values, not a substitute for current UI settings or row counts.
                Map<String,Object> status = new LinkedHashMap<>();
                try(var statement = connection.createStatement(); var rows = statement.executeQuery("""
                    SELECT key,value,updated_at_ms FROM statistics_status WHERE key IN (
                        'retention_days','last_retention_cleanup_ms','last_retention_deleted_rows',
                        'last_successful_write_ms','records_written','records_dropped',
                        'writer_queue_overflow_drops','constraint_rejection_drops')
                    """))
                {
                    while(rows.next())
                    {
                        try
                        {
                            status.put(rows.getString(1), Map.of("value", Long.parseLong(rows.getString(2)),
                                "updated_at_ms", rows.getLong(3)));
                        }
                        catch(NumberFormatException ignored) { /* Never export arbitrary status text. */ }
                    }
                }
                activity.put("statistics_status", status);
                connection.rollback();
                activity.put("read_status", events && calls ? "available" : "partial");
            }
            finally { ProgressHandler.clearHandler(connection); }
        }
        catch(SQLException | ArithmeticException exception)
        {
            // Preserve file sizes/independently completed facts; do not fail a report or expose driver/path errors.
            activity.put("read_status", activity.containsKey("sqlite_version") ? "partial" : "unavailable");
        }
        return result;
    }

    private static boolean historyBounds(Connection connection, Map<String,Object> activity, String key,
                                         String oldestSql, String newestSql, long sampledAt)
    {
        Map<String,Object> bounds = new LinkedHashMap<>();
        activity.put(key, bounds);
        try
        {
            Long oldest = boundary(connection, oldestSql);
            Long newest = boundary(connection, newestSql);
            bounds.put("status", oldest == null ? "empty" : "available");
            bounds.put("oldest_at_ms", oldest);
            bounds.put("newest_at_ms", newest);
            bounds.put("span_ms", oldest == null || newest == null ? 0L : newest - oldest);
            bounds.put("oldest_age_ms", oldest == null ? null : Math.max(0L, sampledAt - oldest));
            return true;
        }
        catch(SQLException exception)
        {
            bounds.put("status", "unavailable");
            return false; // Missing indexes fail explicitly instead of falling back to a history scan.
        }
    }

    private static Long boundary(Connection connection, String sql) throws SQLException
    {
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(sql))
        {
            return rows.next() ? rows.getLong(1) : null;
        }
    }

    private static long number(Connection connection, String sql) throws SQLException
    {
        Long value = boundary(connection, sql);
        if(value == null) throw new SQLException("Metadata unavailable");
        return value;
    }

    private static String text(Connection connection, String sql) throws SQLException
    {
        try(var statement = connection.createStatement(); var rows = statement.executeQuery(sql))
        {
            if(!rows.next()) throw new SQLException("Metadata unavailable");
            return rows.getString(1);
        }
    }

    private static Map<String,Object> fileInformation(Path database)
    {
        Map<String,Object> file = new LinkedHashMap<>();
        file.put("file_size_bytes", size(database, -1L));
        file.put("wal_size_bytes", size(database.resolveSibling(database.getFileName() + "-wal"), 0L));
        return file;
    }

    private static long size(Path path, long absent)
    {
        try { return Files.size(path); }
        catch(java.nio.file.NoSuchFileException exception) { return absent; }
        catch(java.io.IOException exception) { return -1L; }
    }
}
