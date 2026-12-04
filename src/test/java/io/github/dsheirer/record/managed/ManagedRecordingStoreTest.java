/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * *****************************************************************************
 */
package io.github.dsheirer.record.managed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dsheirer.record.managed.ManagedRecordingCatalog.Member;
import io.github.dsheirer.record.managed.ManagedRecordingCatalog.IdentityNameMatch;
import io.github.dsheirer.record.managed.ManagedRecordingCatalog.SearchFilter;
import io.github.dsheirer.record.managed.ManagedRecordingCatalog.SearchPage;
import io.github.dsheirer.record.managed.ManagedRecordingCatalog.Site;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedRecordingStoreTest
{
    @TempDir
    Path temporary;

    @Test
    void excludedCallIsPersistedAsSkippedAndNeverEntersThePendingIndex() throws Exception
    {
        Path database = temporary.resolve("skipped.sqlite"), root = temporary.resolve("skipped-audio");
        Files.createDirectories(root);
        try(var store = new ManagedRecordingStore(database, root))
        {
            var item = new ManagedRecordingMetadata(1000, 2000, 1000L, 5L, "skipped.mp3", "county",
                "channel", 7L, 1, ManagedRecordingCatalog.CALL_GROUP, ManagedRecordingCatalog.VOICE_CLEAR,
                501, null, null, null, 7001, null, null, null,
                851012500L, 1, 0x293, null, null, null, List.of(), List.of(), null,
                List.of(), List.of(), null, false);
            save(store, root, item);
            assertEquals("skipped", store.transcription(1L).status());
            assertEquals(0L, store.nextPendingTranscription(0L, 0L));
            assertFalse(store.retryTranscription(1L));
            assertTrue(Files.isRegularFile(root.resolve("skipped.mp3")));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var sql = connection.createStatement();
                var rows = sql.executeQuery("SELECT transcription_status FROM recording_call WHERE id=1"))
            { assertTrue(rows.next()); assertEquals("skipped", rows.getString(1)); }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void pageMetadataUsesFiveReadsAndOneSnapshotAcrossConcurrentChanges() throws Exception
    {
        Path database = temporary.resolve("page-snapshot.sqlite");
        Site winner = new Site(1,2,3,4), other = new Site(1,2,3,5);
        try(var store = new ManagedRecordingStore(database,temporary.resolve("page-audio")))
        {
            for(int id = 1; id <= 100; id++)
                store.insert(metadata((101-id)*1000L,"p25:00001:002",id + ".mp3",501,7001,
                    ManagedRecordingCatalog.CALL_PATCH,winner,List.of(other,winner),
                    List.of(new Member("radio",502,null,null,null),new Member("talkgroup",7002,1,2,7003))));
            try(var writer = DriverManager.getConnection("jdbc:sqlite:" + database); var sql = writer.createStatement())
            {
                sql.executeUpdate("INSERT INTO recording_tone_sequence SELECT id,1,1,1,start_ms,start_ms,end_ms,2 " +
                    "FROM recording_call WHERE id IN(1,2)");
                sql.executeUpdate("INSERT INTO recording_tone SELECT id,0,600000,NULL,NULL,0,200,NULL " +
                    "FROM recording_call WHERE id IN(1,2)");
                sql.executeUpdate("INSERT INTO recording_tone SELECT id,1,900000,NULL,NULL,200,200,NULL " +
                    "FROM recording_call WHERE id IN(1,2)");
                sql.executeUpdate("INSERT INTO recording_identifier SELECT id,'MDC1200','radio','source','unit',start_ms " +
                    "FROM recording_call WHERE id IN(1,2)");
            }
            var expected = new java.util.ArrayList<ManagedRecordingCatalog.RecordingCall>();
            for(long id = 100; id > 0; id--) expected.add(store.find(id));
            assertEquals(expected,store.search(SearchFilter.builder().fromMs(0L).toMs(101000L)
                .limit(100).sortAscending(true).build()).calls());
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            try(var reader = DriverManager.getConnection("jdbc:sqlite:" + database))
            {
                reader.setAutoCommit(false);
                var counted = (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args) -> {
                        if(method.getName().equals("prepareStatement") && reads.incrementAndGet() == 2)
                        {
                            try(var writer = DriverManager.getConnection("jdbc:sqlite:" + database);
                                var sql = writer.createStatement())
                            {
                                writer.setAutoCommit(false);
                                sql.executeUpdate("UPDATE recording_call SET target_id=999");
                                sql.executeUpdate("UPDATE recording_patch_member SET local_id=local_id+10000");
                                sql.executeUpdate("UPDATE recording_identifier SET value='changed'");
                                sql.executeUpdate("UPDATE recording_tone SET frequency_1_millihz=700000");
                                sql.executeUpdate("DELETE FROM recording_call_site");
                                writer.commit();
                            }
                        }
                        try { return method.invoke(reader,args); }
                        catch(java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                    });
                var read = ManagedRecordingStore.class.getDeclaredMethod("readCalls",java.sql.Connection.class,List.class);
                read.setAccessible(true);
                var page = (List<ManagedRecordingCatalog.RecordingCall>)read.invoke(null,counted,
                    java.util.stream.LongStream.rangeClosed(1,100).boxed().toList());
                assertEquals(expected,page,"Base rows and every child stay in the same pre-commit snapshot");
                assertEquals(5,reads.get(),"Hydration query count must stay independent of the page size");
                reader.commit();
            }
            var changed = store.find(1);
            assertEquals(999,changed.targetId());
            assertTrue(changed.alsoReceivedOn().isEmpty());
            assertEquals("changed",changed.auxiliaryIdentifiers().getFirst().value());
        }
    }

    @Test
    void incompleteToneSequencesRejectMixedPagesAndIndividualDetails() throws Exception
    {
        Path database = temporary.resolve("incomplete-tones.sqlite");
        try(var store = new ManagedRecordingStore(database,temporary.resolve("tone-audio")))
        {
            for(int id = 1; id <= 2; id++) store.insert(metadata(id*1000L,"system-a",id + ".mp3",501,7001,
                ManagedRecordingCatalog.CALL_GROUP,null,List.of(),List.of()));
            try(var writer = DriverManager.getConnection("jdbc:sqlite:" + database); var sql = writer.createStatement())
            {
                sql.executeUpdate("INSERT INTO recording_tone_sequence SELECT id,1,1,1,start_ms,start_ms,end_ms,2 FROM recording_call");
                sql.executeUpdate("INSERT INTO recording_tone SELECT id,0,600000,NULL,NULL,0,200,NULL FROM recording_call");
                sql.executeUpdate("INSERT INTO recording_tone SELECT id,1,900000,NULL,NULL,200,200,NULL FROM recording_call");
                var filter = SearchFilter.builder().fromMs(0L).toMs(5000L).build();
                assertEquals(2,store.search(filter).calls().size());
                for(String damage: List.of("UPDATE recording_tone SET ordinal=2 WHERE call_id=2 AND ordinal=1",
                    "DELETE FROM recording_tone WHERE call_id=2"))
                {
                    sql.executeUpdate(damage);
                    assertThrows(SQLException.class,() -> store.search(filter));
                    assertThrows(SQLException.class,() -> store.find(2));
                    assertNotNull(store.find(1).pagingToneSummary());
                }
            }
        }
    }

    @Test
    void browserServingContextUsesTheStoredAudioWinnerRatherThanOtherReceiverSites() throws Exception
    {
        Path root = temporary.resolve("serving-context");
        Files.createDirectories(root);
        Site winner = new Site(0xBEE00, 0x348, 1, 2);
        Site other = new Site(0xABCDE, 0x123, 3, 4);
        List<ManagedRecordingMetadata> calls = List.of(
            metadata(1000, "p25:bee00:348", "known.mp3", 501, 1001,
                ManagedRecordingCatalog.CALL_GROUP, winner, List.of(winner, other), List.of()),
            metadata(2000, "p25:abcde:123", "unknown.mp3", 501, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(other), List.of()),
            metadata(3000, "p25:abcde:123", "conflict.mp3", 501, 1001,
                ManagedRecordingCatalog.CALL_GROUP, winner, List.of(winner, other), List.of()),
            metadata(4000, null, "legacy-null.mp3", 501, 1001,
                ManagedRecordingCatalog.CALL_GROUP, winner, List.of(winner, other), List.of()));
        try(ManagedRecordingStore store = new ManagedRecordingStore(temporary.resolve("serving.sqlite"), root))
        {
            for(ManagedRecordingMetadata call : calls) store.insert(call);
            assertEquals("p25:bee00:348", store.find(1L).toMap().get("serving_system_key"));
            for(long id : List.of(2L, 3L))
            {
                var row = store.find(id).toMap();
                assertTrue(row.containsKey("serving_system_key"));
                assertNull(row.get("serving_system_key"));
                assertEquals("p25:abcde:123", row.get("system_key"), "Routing facts remain unchanged");
            }
            var legacy = store.find(4L);
            assertEquals("p25:bee00:348", legacy.systemKey(), "Legacy routing inference remains available");
            assertNull(legacy.servingSystemKey(), "A stored unknown cannot become proof after a read");
            assertTrue(legacy.toMap().containsKey("serving_system_key"));
            assertNull(legacy.toMap().get("serving_system_key"));
        }
    }

    @Test
    void refusedOlderCatalogRetainsItsBytesAndJournalMode() throws Exception
    {
        Path database = temporary.resolve("older-catalog.sqlite");
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var statement = connection.createStatement())
        {
            for(String ddl: ManagedRecordingSchema.ddlForFormat(2).values()) statement.execute(ddl);
            statement.execute("INSERT INTO catalog_metadata(id,format_version,call_count,total_bytes) VALUES(1,2,0,0)");
            statement.execute("PRAGMA application_id=" + ManagedRecordingSchema.APPLICATION_ID);
            statement.execute("PRAGMA user_version=2");
        }
        byte[] before = Files.readAllBytes(database);
        assertThrows(SQLException.class, () -> new ManagedRecordingStore(database, temporary.resolve("audio")));
        org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(database));
        assertFalse(Files.exists(Path.of(database + "-wal")));
        assertFalse(Files.exists(Path.of(database + "-shm")));
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var statement = connection.createStatement(); var mode = statement.executeQuery("PRAGMA journal_mode"))
        {
            assertTrue(mode.next());
            assertEquals("delete", mode.getString(1));
        }
    }

    @Test
    void numericSuggestionsUseRecordedRolesPrefixesAndSystemScopeWithoutAliases() throws Exception
    {
        Path root = temporary.resolve("numeric-suggestions");
        Files.createDirectories(root);
        Site legacySite = new Site(1, 1, 4, 9);
        try(ManagedRecordingStore store = new ManagedRecordingStore(temporary.resolve("numeric.sqlite"), root))
        {
            store.insert(metadata(1000, "system-a", "group.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(2000, "system-a", "direct.mp3", 102, 4002,
                ManagedRecordingCatalog.CALL_DIRECT, null, List.of(), List.of()));
            store.insert(metadata(3000, "system-a", "patch.mp3", 103, 7001,
                ManagedRecordingCatalog.CALL_PATCH, null, List.of(),
                List.of(new Member("talkgroup", 4003, null, null, null),
                    new Member("radio", 4004, null, null, null))));
            store.insert(metadata(4000, "system-b", "other.mp3", 104, 4005,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(5000, null, "legacy.mp3", 105, 4006,
                ManagedRecordingCatalog.CALL_GROUP, legacySite, List.of(legacySite), List.of()));
            store.insert(metadata(6000, "system-a", "single.mp3", 106, 4,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));

            assertEquals(List.of(4001, 4003), store.identitySuggestions("system-a", "40", false, 20));
            assertEquals(List.of(4002, 4004), store.identitySuggestions("system-a", "40", true, 20));
            assertEquals(List.of(4005), store.identitySuggestions("system-b", "40", false, 20));
            assertEquals(List.of(4006), store.identitySuggestions("p25:00001:001", "40", false, 20));
            assertTrue(store.identitySuggestions("p25:00002:002", "40", false, 20).isEmpty());
            assertEquals(List.of(4), store.identitySuggestions("system-a", "4", false, 1));
            assertEquals(List.of(4001), store.identitySuggestions("system-a", "4001", false, 20));
            assertTrue(store.identitySuggestions("system-a", "4002", false, 20).isEmpty());
            assertTrue(store.identitySuggestions(null, "4294967296", false, 20).isEmpty());
            assertTrue(store.identitySuggestions(null, "Dispatch", false, 20).isEmpty());
            assertTrue(store.identitySuggestions(null, "04", false, 20).isEmpty());
            assertTrue(store.delete(1));
            assertTrue(store.identitySuggestions("system-a", "4001", false, 20).isEmpty());
        }
    }

    @Test
    void numericSuggestionsSeekPastDuplicateCallsAndKeepBoundedIndexPlans() throws Exception
    {
        Path root = temporary.resolve("numeric-indexes");
        Files.createDirectories(root);
        Path database = temporary.resolve("numeric-indexes.sqlite");
        try(ManagedRecordingStore store = new ManagedRecordingStore(database, root))
        {
            for(int index = 0; index < 40; index++)
            {
                store.insert(metadata(index + 1, "system-a", "duplicate-" + index + ".mp3", 101, 4001,
                    ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            }
            for(int index = 0; index < 30; index++)
            {
                store.insert(metadata(index + 1000, "system-a", "distinct-" + index + ".mp3", 101,
                    4002 + index, ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            }
            assertEquals(List.of(4001, 4002, 4003), store.identitySuggestions("system-a", "40", false, 3));
            for(boolean radio: new boolean[]{false, true})
            {
                for(String system: new String[]{null, "system-a", "p25:00001:001"})
                {
                    for(ManagedRecordingStore.CandidateQuery query:
                        ManagedRecordingStore.identitySuggestionQueries(radio, system))
                    {
                        var parameters = new java.util.ArrayList<Object>(List.of(4000, 4999));
                        parameters.addAll(query.parameters());
                        String explanation = plan(database,
                            new ManagedRecordingStore.CandidateQuery(query.sql(), parameters));
                        assertTrue(explanation.contains("idx_recording_call_source_time") ||
                            explanation.contains("idx_recording_call_target_time") ||
                            explanation.contains("idx_recording_patch_member_lookup"), explanation);
                        assertTrue(explanation.contains(">?") && explanation.contains("<?"), explanation);
                        assertFalse(explanation.contains("SCAN c") || explanation.contains("SCAN member") ||
                            explanation.contains("USE TEMP B-TREE FOR ORDER BY"), explanation);
                    }
                }
            }
        }
    }

    @Test
    void transcriptSearchFiltersBeforePaginationInBothQueryPaths() throws Exception
    {
        Path root = temporary.resolve("transcript-search");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(temporary.resolve("search.sqlite"), root))
        {
            for(int index = 1; index <= 4; index++)
            {
                save(store, root, metadata(index * 1000, "system-a", index + ".mp3", 101, 4001,
                    ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
                assertTrue(store.storeTranscript(index, index % 2 == 0 ? "Engine arriving 100%_" : "No match", 5000L));
            }
            for(Integer talkgroup : new Integer[]{null, 4001})
            {
                SearchPage first = store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                    .talkgroupId(talkgroup).transcript("ENGINE").limit(1).build());
                assertEquals(4L, first.calls().getFirst().id());
                assertNotNull(first.nextCursor());
                SearchPage second = store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                    .talkgroupId(talkgroup).transcript("ENGINE").limit(1).cursor(first.nextCursor()).build());
                assertEquals(2L, second.calls().getFirst().id());
                assertNull(second.nextCursor());
            }
            assertEquals(2, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .transcript("100%_").build()).calls().size());
            assertTrue(store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .transcript("unmatched").build()).calls().isEmpty());
            assertEquals("Engine arriving 100%_", store.transcriptExcerpts(List.of(2L)).get(2L));
        }
    }

    @Test
    void freshCatalogStoresTranscriptSeparatelyWithTimestampAndCascade() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "one.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(2000L)
                .build()).calls().size());
            assertTrue(store.storeTranscript(1, "hello world", 1234L));
            assertEquals("complete", store.transcription(1).status());
        }
        assertFalse(ManagedRecordingSchema.ddlForFormat(1).containsKey("recording_transcript"));
        assertTrue(ManagedRecordingSchema.ddlForFormat(2).containsKey("recording_transcript"));

        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement())
        {
            statement.execute("PRAGMA foreign_keys=ON");
            try(var applicationId = statement.executeQuery("PRAGMA application_id"))
            {
                assertTrue(applicationId.next());
                assertEquals(ManagedRecordingSchema.APPLICATION_ID, applicationId.getInt(1));
            }
            try(var version = statement.executeQuery("PRAGMA user_version"))
            {
                assertTrue(version.next());
                assertEquals(ManagedRecordingSchema.CURRENT_FORMAT_VERSION, version.getInt(1));
            }
            try(var metadata = statement.executeQuery(
                "SELECT format_version FROM catalog_metadata WHERE id=1"))
            {
                assertTrue(metadata.next());
                assertEquals(ManagedRecordingSchema.CURRENT_FORMAT_VERSION, metadata.getInt(1));
            }
            try(var rows = statement.executeQuery("SELECT text,stored_at_ms FROM recording_transcript " +
                "WHERE call_id=1"))
            {
                assertTrue(rows.next());
                assertEquals("hello world", rows.getString(1));
                assertEquals(1234L, rows.getLong(2));
            }
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "INSERT INTO recording_transcript(call_id,text,stored_at_ms) VALUES(1,'duplicate',2)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "INSERT INTO recording_transcript(call_id,text,stored_at_ms) VALUES(999,'orphan',2)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "UPDATE recording_transcript SET text=NULL WHERE call_id=1"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "UPDATE recording_transcript SET stored_at_ms=-1 WHERE call_id=1"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "UPDATE recording_call SET transcription_status='unknown' WHERE id=1"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "UPDATE recording_call SET transcription_status=NULL WHERE id=1"));

            statement.executeUpdate("DELETE FROM recording_call WHERE id=1");
            try(var rows = statement.executeQuery("SELECT count(*) FROM recording_transcript"))
            {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    @Test
    void pendingSelectionUsesDurationAndStatusAndSupportsRetry() throws Exception
    {
        Path root = temporary.resolve("managed-pending");
        Path db = temporary.resolve("database/pending.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "first.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            save(store, root, metadata(2000, "system-a", "second.mp3", 101, 4002,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            save(store, root, metadata(3000, "system-a", "short.mp3", 101, 4003,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE recording_call SET duration_ms=400 WHERE id=3");
            }
            assertEquals(1L, store.nextPendingTranscription(0, 500));
            assertEquals(2L, store.nextPendingTranscription(1, 500));
            assertEquals(0L, store.nextPendingTranscription(2, 500));
            assertEquals(2L, store.transcriptionCounts(500).pending());

            assertTrue(store.storeTranscript(1, "spoken text", 5000L));
            assertFalse(store.storeTranscript(1, "overwritten", 6000L));
            assertTrue(store.failTranscription(2));
            assertEquals(0L, store.nextPendingTranscription(0, 500));
            assertEquals(1L, store.transcriptionCounts(500).completed());
            assertEquals(1L, store.transcriptionCounts(500).failed());
            assertEquals("spoken text", store.transcription(1).text());
            assertEquals(5000L, store.transcription(1).storedAtMs());
            assertEquals("failed", store.transcription(2).status());
            assertFalse(store.retryTranscription(1));
            assertTrue(store.retryTranscription(2));
            assertEquals(2L, store.nextPendingTranscription(0, 500));
            assertEquals(3L, store.nextPendingTranscription(2, 0));
            assertTrue(store.storeTranscript(3, "", 7000L));
            assertEquals("complete", store.transcription(3).status());
            assertEquals("", store.transcription(3).text());
            assertEquals(null, store.transcription(999));
        }
    }

    @Test
    void catalogAcknowledgesTranscriptAfterStatusAndTextCommit() throws Exception
    {
        Path root = temporary.resolve("managed-catalog");
        Path db = temporary.resolve("database/catalog.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "one.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
        }
        try(ManagedRecordingCatalog catalog = new ManagedRecordingCatalog(db, root))
        {
            assertEquals(db.toAbsolutePath().normalize(), catalog.databaseFile());
            assertEquals(1L, catalog.nextPendingTranscription(0, 500));
            assertTrue(catalog.storeTranscript(1, "", 1234L).get(5, TimeUnit.SECONDS));
            assertEquals("complete", catalog.transcription(1).status());
            assertEquals("", catalog.transcription(1).text());
            assertEquals(0L, catalog.nextPendingTranscription(0, 500));
            assertFalse(catalog.failTranscription(1).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsAdditionalOrMissingCatalogObjects() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore ignored = new ManagedRecordingStore(db, root))
        {
        }
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement())
        {
            statement.execute("CREATE VIEW unexpected_view AS SELECT id FROM recording_call");
        }
        assertThrows(SQLException.class, () -> new ManagedRecordingStore(db, root));
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement())
        {
            statement.execute("DROP VIEW unexpected_view");
            statement.execute("DROP TABLE recording_transcript");
        }
        assertThrows(SQLException.class, () -> new ManagedRecordingStore(db, root));
    }

    @Test
    void pagesAndFiltersAcrossSystemsSitesAndPatchMembers() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        Site winner = new Site(0x12345, 0x321, 1, 2);
        Site also = new Site(0x12345, 0x321, 2, 3);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "one.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, winner, List.of(winner), List.of()));
            save(store, root, metadata(2000, "system-a", "two.mp3", 102, 7001,
                ManagedRecordingCatalog.CALL_PATCH, winner, List.of(winner, also),
                List.of(new Member("talkgroup", 9001, null, null, null),
                    new Member("radio", 5555, null, null, null))));
            save(store, root, metadata(3000, "system-b", "three.mp3", 103, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            assertEquals(3, store.stats().callCount());

            SearchFilter firstPage = SearchFilter.builder().fromMs(0L).toMs(5000L).limit(2).build();
            SearchPage first = store.search(firstPage);
            assertEquals(List.of(3000L, 2000L), first.calls().stream().map(call -> call.startMs()).toList());
            assertNotNull(first.nextCursor());
            SearchPage next = store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .cursor(first.nextCursor()).limit(2).build());
            assertEquals(List.of(1000L), next.calls().stream().map(call -> call.startMs()).toList());
            assertNull(next.nextCursor());

            SearchPage ascending = store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .sortAscending(true).limit(2).build());
            assertEquals(List.of(1000L, 2000L), ascending.calls().stream().map(call -> call.startMs()).toList());
            assertNotNull(ascending.nextCursor());
            assertEquals(3000L, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .sortAscending(true).cursor(ascending.nextCursor()).limit(2).build())
                .calls().getFirst().startMs());

            SearchPage site = store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .wacn(also.wacn()).systemId(also.systemId()).rfss(also.rfss())
                .siteId(also.siteId()).build());
            assertEquals(1, site.calls().size());
            assertEquals(2000L, site.calls().getFirst().startMs());
            assertEquals(List.of(also), site.calls().getFirst().alsoReceivedOn());
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .talkgroupId(9001).build()).calls().size());
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .talkgroupId(9001).wacn(also.wacn()).systemId(also.systemId())
                .rfss(also.rfss()).siteId(also.siteId()).build()).calls().size());
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .systemKey("system-a").anyIdentityIds(List.of(103, 9001)).build()).calls().size());
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .talkgroupMin(9000).talkgroupMax(9100).build()).calls().size());
            assertEquals(2, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .sourceMin(102).sourceMax(103).build()).calls().size());
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .sourceId(5555).build()).calls().size());
            assertEquals(1, store.sites("system-a", "02-03", 25).size());
            assertEquals(List.of("system-a", "system-b"), store.systemKeys("system", 25));
        }
        try(ManagedRecordingStore reopened = new ManagedRecordingStore(db, root))
        {
            assertEquals(3, reopened.stats().callCount());
            assertNotNull(reopened.find(2L));
        }
    }

    @Test
    void dimensionSuggestionsRequireLiveCallsBeforeTheLimitAndAfterDeletion() throws Exception
    {
        Path root = temporary.resolve("suggestions");
        Path db = temporary.resolve("suggestions.sqlite");
        Files.createDirectories(root);
        Site site = new Site(0x12345, 0x321, 1, 2);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-recorded", "one.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("INSERT INTO recording_system(system_key) VALUES('system-empty')");
                statement.executeUpdate("INSERT INTO recording_channel(channel_uuid) VALUES('channel-0-empty')");
                statement.executeUpdate("INSERT INTO recording_site(wacn,system_id,rfss,site_id) VALUES(0,0,0,0)");
                statement.executeUpdate("INSERT INTO recording_system_site(system_id,site_id) " +
                    "SELECT sys.id,site.id FROM recording_system sys,recording_site site " +
                    "WHERE sys.system_key='system-empty' AND site.wacn=0");
            }
            assertEquals(List.of("system-recorded"), store.systemKeys("system", 1));
            assertEquals(List.of("channel-a"), store.channelIds("channel", 1));
            assertEquals(List.of(site), store.sites(null, null, 1));
            assertTrue(store.sites("system-empty", null, 1).isEmpty());

            assertTrue(store.delete(1));
            assertTrue(store.systemKeys("system", 25).isEmpty());
            assertTrue(store.channelIds("channel", 25).isEmpty());
            assertTrue(store.sites(null, null, 25).isEmpty());
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT count(*) FROM recording_system"))
            {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void retentionRemovesSuggestionsOnlyWhenTheLastMatchingCallExpires() throws Exception
    {
        Path root = temporary.resolve("retained-suggestions");
        Files.createDirectories(root);
        Site expiredSite = new Site(0x12345, 0x321, 1, 2);
        Site retainedSite = new Site(0x12345, 0x321, 2, 3);
        try(ManagedRecordingStore store = new ManagedRecordingStore(temporary.resolve("retention.sqlite"), root))
        {
            save(store, root, metadata(1000, "system-expired", "old.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, expiredSite, List.of(expiredSite), List.of(), "channel-old"));
            save(store, root, metadata(2000, "system-retained", "recent.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, retainedSite, List.of(retainedSite), List.of(), "channel-new"));
            assertEquals(1L, store.pruneOlderThan(1500).removed());
            assertEquals(List.of("system-retained"), store.systemKeys("system", 25));
            assertEquals(List.of("channel-new"), store.channelIds("channel", 25));
            assertEquals(List.of(retainedSite), store.sites(null, null, 25));
            assertTrue(store.channelIds("system-expired", "channel", 25).isEmpty());
            assertTrue(store.sites("system-expired", null, 25).isEmpty());
        }
    }

    @Test
    void scopedDimensionSuggestionsUseRecordedP25EvidenceWithoutASystemSitePair() throws Exception
    {
        Path root = temporary.resolve("legacy-suggestions");
        Files.createDirectories(root);
        Site selected = new Site(0xbee00, 0x49f, 1, 1);
        Site other = new Site(0xaaaaa, 0x111, 2, 2);
        String selectedKey = "p25:bee00:49f";
        String otherKey = "p25:aaaaa:111";
        try(ManagedRecordingStore store = new ManagedRecordingStore(temporary.resolve("legacy.sqlite"), root))
        {
            save(store, root, metadata(1000, null, "winner.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, selected, List.of(selected), List.of(), "channel-1"));
            save(store, root, metadata(2000, null, "observed.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(selected), List.of(), "channel-2"));
            save(store, root, metadata(3000, otherKey, "owned-other.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, selected, List.of(selected), List.of(), "channel-3"));
            save(store, root, metadata(4000, null, "winner-other.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, other, List.of(other, selected), List.of(), "channel-4"));
            save(store, root, metadata(5000, null, "ambiguous.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(other, selected), List.of(), "channel-5"));
            save(store, root, metadata(6000, selectedKey, "owned-selected.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of(), "channel-6"));

            assertEquals(List.of("channel-1", "channel-2", "channel-6"),
                store.channelIds(selectedKey, "channel", 25));
            assertEquals(List.of("channel-3", "channel-4"), store.channelIds(otherKey, "channel", 25));
            assertEquals(List.of(selected), store.sites(selectedKey, null, 25));
            assertEquals(List.of(other, selected), store.sites(otherKey, null, 25));
            assertTrue(store.sites("p25:00001:001", null, 25).isEmpty());

            assertTrue(store.delete(1));
            assertTrue(store.delete(2));
            assertTrue(store.sites(selectedKey, null, 25).isEmpty());
            assertEquals(List.of("channel-6"), store.channelIds(selectedKey, "channel", 25));
        }
    }

    @Test
    void p25SystemSearchFindsHistoricalCallsByRecordedSiteWithoutCrossingSystemOwnership() throws Exception
    {
        Path root = temporary.resolve("managed");
        Files.createDirectories(root);
        Site selected = new Site(0xbee00, 0x49f, 1, 1);
        Site other = new Site(0xaaaaa, 0x111, 2, 2);
        String selectedKey = "p25:bee00:49f";
        String otherKey = "p25:aaaaa:111";
        try(ManagedRecordingStore store = new ManagedRecordingStore(
            temporary.resolve("database/recordings.sqlite"), root))
        {
            save(store, root, metadata(1000, null, "winner.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, selected, List.of(selected), List.of()));
            save(store, root, metadata(2000, null, "observed.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(selected), List.of()));
            save(store, root, metadata(3000, otherKey, "stored-other.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, selected, List.of(selected), List.of()));
            save(store, root, metadata(4000, null, "winner-other.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, other, List.of(other, selected), List.of()));
            save(store, root, metadata(5000, null, "ambiguous-observed.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(other, selected), List.of()));
            save(store, root, metadata(6000, null, "no-site.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            save(store, root, metadata(7000, selectedKey, "stored-selected.mp3", 101, 56128,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));

            SearchPage first = store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .systemKey(selectedKey).limit(2).build());
            assertEquals(List.of(7000L, 2000L), first.calls().stream()
                .map(ManagedRecordingCatalog.RecordingCall::startMs).toList());
            assertNotNull(first.nextCursor());
            SearchPage next = store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .systemKey(selectedKey).cursor(first.nextCursor()).limit(2).build());
            assertEquals(List.of(1000L), next.calls().stream()
                .map(ManagedRecordingCatalog.RecordingCall::startMs).toList());
            assertNull(next.nextCursor());

            SearchPage identity = store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .systemKey(selectedKey).talkgroupId(56128).build());
            assertEquals(List.of(7000L, 2000L, 1000L), identity.calls().stream()
                .map(ManagedRecordingCatalog.RecordingCall::startMs).toList());
            assertEquals(selectedKey, store.find(1L).systemKey());
            assertEquals(otherKey, store.find(3L).systemKey());
            assertEquals(selectedKey, store.find(2L).systemKey());
            assertNull(store.find(5L).systemKey());
        }
    }

    @Test
    void directDestinationAndDplAreTypedWithoutInventingTalkgroup() throws Exception
    {
        Path root = temporary.resolve("managed");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(
            temporary.resolve("database/recordings.sqlite"), root))
        {
            ManagedRecordingMetadata base = metadata(1000, "system-a", "direct.mp3", 101, 8008,
                ManagedRecordingCatalog.CALL_DIRECT, null, List.of(), List.of());
            ManagedRecordingMetadata tagged = new ManagedRecordingMetadata(base.startMs(), base.endMs(),
                base.durationMs(), base.sizeBytes(), base.relativePath(), base.systemKey(), base.channelId(),
                base.aliasListId(), base.protocol(), base.callType(), base.voiceType(), base.sourceId(),
                base.sourceHomeWacn(), base.sourceHomeSystem(), base.sourceHomeId(), base.targetId(),
                base.targetHomeWacn(), base.targetHomeSystem(), base.targetHomeId(), base.frequencyHz(),
                base.timeslot(), base.nac(), 1, "N023", base.winnerSite(), base.observedSites(),
                base.patchMembers(), null);
            save(store, root, tagged);
            var map = store.find(1L).toMap();
            assertEquals(8008, map.get("destination_radio_id"));
            assertFalse(map.containsKey("talkgroup_id"));
            assertEquals("N023", map.get("dpl"));
            assertEquals("DPL", map.get("tone_kind"));
            assertEquals(1, store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .sourceId(8008).build()).calls().size());
        }
    }

    @Test
    void popularIdentityPagesUseBoundedIndexStreamsAndDeduplicatePatchMembers() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db))
            {
                connection.setAutoCommit(false);
                try(PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO recording_call(start_ms,end_ms,duration_ms,relative_path,size_bytes," +
                        "protocol,call_type,voice_type,source_id,target_id) VALUES(?,?,?,?,?,?,?,?,?,?)"))
                {
                    for(int index = 1; index <= 30_000; index++)
                    {
                        insert.setLong(1, index);
                        insert.setLong(2, index + 1L);
                        insert.setLong(3, 1L);
                        insert.setString(4, "popular-" + index + ".mp3");
                        insert.setLong(5, 5L);
                        insert.setInt(6, 1);
                        insert.setInt(7, ManagedRecordingCatalog.CALL_GROUP);
                        insert.setInt(8, ManagedRecordingCatalog.VOICE_CLEAR);
                        insert.setInt(9, 5555);
                        insert.setInt(10, 4001);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                try(var statement = connection.createStatement())
                {
                    statement.executeUpdate("INSERT INTO recording_system(system_key) VALUES('system-a')");
                    statement.executeUpdate("UPDATE recording_call SET system_id=(SELECT id FROM " +
                        "recording_system WHERE system_key='system-a') WHERE id=100");
                    statement.executeUpdate("INSERT INTO recording_site(wacn,system_id,rfss,site_id) " +
                        "VALUES(74565,801,1,2)");
                    statement.executeUpdate("INSERT INTO recording_call_site(call_id,site_id,start_ms) " +
                        "SELECT 200,id,200 FROM recording_site WHERE wacn=74565 AND system_id=801 " +
                        "AND rfss=1 AND site_id=2");
                }
                connection.commit();
            }
            store.insert(metadata(30_001, null, "patch.mp3", 100, 7001,
                ManagedRecordingCatalog.CALL_PATCH, null, List.of(),
                List.of(new Member("talkgroup", 4001, 1, 2, 3),
                    new Member("talkgroup", 4001, 4, 5, 6))));

            SearchFilter descending = SearchFilter.builder().fromMs(0L).toMs(40_000L)
                .talkgroupId(4001).limit(3).build();
            SearchPage first = store.search(descending);
            assertEquals(List.of(30_001L, 30_000L, 29_999L),
                first.calls().stream().map(call -> call.startMs()).toList());
            assertNotNull(first.nextCursor());
            SearchPage second = store.search(SearchFilter.builder().fromMs(0L).toMs(40_000L)
                .talkgroupId(4001).limit(3).cursor(first.nextCursor()).build());
            assertEquals(List.of(29_998L, 29_997L, 29_996L),
                second.calls().stream().map(call -> call.startMs()).toList());
            SearchPage ascending = store.search(SearchFilter.builder().fromMs(0L).toMs(40_000L)
                .talkgroupId(4001).sortAscending(true).limit(3).build());
            assertEquals(List.of(1L, 2L, 3L),
                ascending.calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(30_000L, 29_999L), store.search(SearchFilter.builder()
                .fromMs(0L).toMs(40_000L).sourceId(5555).limit(2).build()).calls().stream()
                .map(call -> call.startMs()).toList());
            assertEquals(List.of(100L), store.search(SearchFilter.builder().fromMs(0L)
                .toMs(40_000L).talkgroupId(4001).systemKey("system-a").limit(3).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(200L), store.search(SearchFilter.builder().fromMs(0L)
                .toMs(40_000L).talkgroupId(4001).wacn(74565).systemId(801).rfss(1).siteId(2)
                .limit(3).build()).calls().stream().map(call -> call.startMs()).toList());

            for(ManagedRecordingStore.CandidateQuery branch :
                store.singleIdentityCandidateQueries(descending))
            {
                String details = plan(db, branch);
                assertFalse(details.contains("USE TEMP B-TREE"), details);
                if(branch.sql().contains("recording_patch_member pm"))
                {
                    assertTrue(details.contains("SEARCH pm USING COVERING INDEX " +
                        "idx_recording_patch_member_lookup") || details.contains(
                            "SEARCH pm USING INDEX idx_recording_patch_member_lookup"), details);
                }
                else
                {
                    assertTrue(details.contains("SEARCH c USING INDEX idx_recording_call_target_time") ||
                        details.contains("SEARCH c USING COVERING INDEX idx_recording_call_target_time"), details);
                }
            }
            for(ManagedRecordingStore.CandidateQuery branch : store.singleIdentityCandidateQueries(
                SearchFilter.builder().fromMs(0L).toMs(40_000L).sourceId(5555).limit(3).build()))
            {
                String details = plan(db, branch);
                assertFalse(details.contains("USE TEMP B-TREE"), details);
                if(branch.sql().contains("recording_patch_member pm"))
                {
                    assertTrue(details.contains("idx_recording_patch_member_lookup"), details);
                }
                else
                {
                    assertTrue(details.contains("idx_recording_call_source_time") ||
                        details.contains("idx_recording_call_target_time"), details);
                }
            }
        }
    }

    @Test
    void otaNameScopeUsesStoredHomeAcrossRolesAndPagesWithoutBorrowingAnUnknownOwner() throws Exception
    {
        Path db = temporary.resolve("home-name.sqlite");
        Path root = temporary.resolve("home-name-audio");
        String system = "p25:00001:001";
        int radio = 10_900_077;
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            store.insert(metadata(1000, system, "ordinary.mp3", radio, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(2000, system, "working.mp3", 555, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(3000, system, "foreign.mp3", radio, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(4000, system, "direct.mp3", 999, 555,
                ManagedRecordingCatalog.CALL_DIRECT, null, List.of(), List.of()));
            store.insert(metadata(5000, system, "patch.mp3", 999, 1002,
                ManagedRecordingCatalog.CALL_PATCH, null, List.of(),
                List.of(new Member("radio", 777, 1, 1, radio))));
            store.insert(metadata(6000, "p25:00002:002", "different-system.mp3", radio, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            Site site = new Site(1, 1, 1, 1);
            store.insert(metadata(7000, null, "legacy-site.mp3", 555, 1001,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE recording_call SET source_home_wacn=1,source_home_system=1," +
                    "source_home_id=" + radio + " WHERE start_ms IN(2000,6000,7000)");
                statement.executeUpdate("UPDATE recording_call SET source_home_wacn=2,source_home_system=2," +
                    "source_home_id=" + radio + " WHERE start_ms=3000");
                statement.executeUpdate("UPDATE recording_call SET target_home_wacn=1,target_home_system=1," +
                    "target_home_id=" + radio + " WHERE start_ms=4000");
            }
            IdentityNameMatch home = new IdentityNameMatch(radio, system, 1, 1, false);
            SearchFilter firstFilter = SearchFilter.builder().fromMs(0L).toMs(8000L)
                .identityNameMatches(List.of(home)).limit(2).build();
            SearchPage first = store.search(firstFilter);
            assertEquals(List.of(7000L, 5000L), first.calls().stream().map(call -> call.startMs()).toList());
            assertNotNull(first.nextCursor());
            SearchPage second = store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .identityNameMatches(List.of(home)).limit(2).cursor(first.nextCursor()).build());
            assertEquals(List.of(4000L, 2000L), second.calls().stream().map(call -> call.startMs()).toList());
            assertNull(second.nextCursor());
            assertEquals(List.of(3000L), store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .identityNameMatches(List.of(new IdentityNameMatch(radio, system, 2, 2, false))).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(1000L), store.search(SearchFilter.builder().fromMs(0L).toMs(8000L)
                .identityNameMatches(List.of(new IdentityNameMatch(radio, system, -1, -1, true))).build())
                .calls().stream().map(call -> call.startMs()).toList());
            for(ManagedRecordingStore.CandidateQuery branch: store.singleIdentityCandidateQueries(firstFilter))
            {
                String details = plan(db, branch);
                assertTrue(details.contains(branch.sql().split("INDEXED BY ",2)[1].split(" ")[0]),details);
                assertFalse(details.contains("USE TEMP B-TREE"), details);
            }
            assertThrows(IllegalArgumentException.class,
                () -> new IdentityNameMatch(radio, system, 2, 2, true));
        }
    }

    @Test
    void exactRadioIdentityFiltersEveryRoleWithoutConfusingWorkingIds() throws Exception
    {
        Path db = temporary.resolve("exact-radio.sqlite");
        String system = "p25:00001:001";
        Site site = new Site(1, 1, 1, 1);
        IdentityNameMatch foreign = new IdentityNameMatch(777, system, 2, 2, false);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, temporary.resolve("exact-audio")))
        {
            store.insert(metadata(1000, system, "local.mp3", 101, 1001,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(2000, system, "foreign-same-working.mp3", 101, 1001,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(3000, system, "foreign-other-working.mp3", 555, 1001,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(4000, system, "direct.mp3", 999, 888,
                ManagedRecordingCatalog.CALL_DIRECT, site, List.of(site), List.of()));
            store.insert(metadata(5000, system, "patch.mp3", 999, 1002,
                ManagedRecordingCatalog.CALL_PATCH, site, List.of(site),
                List.of(new Member("radio", 999, 2, 2, 777))));
            store.insert(metadata(6000, system, "different-group.mp3", 555, 1002,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(7000, "p25:00002:002", "different-system.mp3", 555, 1001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            store.insert(metadata(8000, system, "not-a-radio-target.mp3", 999, 777,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE recording_call SET source_home_wacn=2,source_home_system=2," +
                    "source_home_id=777 WHERE start_ms IN(2000,3000,6000,7000)");
                statement.executeUpdate("UPDATE recording_call SET target_home_wacn=2,target_home_system=2," +
                    "target_home_id=777 WHERE start_ms IN(4000,8000)");
            }
            SearchFilter firstFilter = SearchFilter.builder().fromMs(0L).toMs(9000L).systemKey(system)
                .radioIdentityMatch(foreign).limit(2).build();
            SearchPage first = store.search(firstFilter);
            assertEquals(List.of(6000L, 5000L), first.calls().stream().map(call -> call.startMs()).toList());
            assertNotNull(first.nextCursor());
            SearchPage second = store.search(SearchFilter.builder().fromMs(0L).toMs(9000L).systemKey(system)
                .radioIdentityMatch(foreign).limit(2).cursor(first.nextCursor()).build());
            assertEquals(List.of(4000L, 3000L), second.calls().stream().map(call -> call.startMs()).toList());
            SearchPage third = store.search(SearchFilter.builder().fromMs(0L).toMs(9000L).systemKey(system)
                .radioIdentityMatch(foreign).limit(2).cursor(second.nextCursor()).build());
            assertEquals(List.of(2000L), third.calls().stream().map(call -> call.startMs()).toList());
            assertNull(third.nextCursor());
            assertEquals(List.of(1000L), store.search(SearchFilter.builder().fromMs(0L).toMs(9000L)
                .systemKey(system).radioIdentityMatch(new IdentityNameMatch(101, system, 1, 1, true)).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(3000L, 2000L), store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .systemKey(system).radioIdentityMatch(foreign).talkgroupId(1001).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(2000L), store.search(SearchFilter.builder().fromMs(0L).toMs(9000L)
                .systemKey(system).radioIdentityMatch(foreign).talkgroupId(1001).sourceId(101).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertEquals(List.of(3000L), store.search(SearchFilter.builder().fromMs(0L).toMs(5000L)
                .systemKey(system).radioIdentityMatch(foreign).sourceMin(500).sourceMax(600)
                .talkgroupMin(1000).talkgroupMax(1001).anyIdentityId(1001)
                .wacn(1).systemId(1).rfss(1).siteId(1).build())
                .calls().stream().map(call -> call.startMs()).toList());
            assertTrue(store.storeTranscript(third.calls().getFirst().id(), "witness statement", 2001L));
            assertEquals(List.of(2000L), store.search(SearchFilter.builder().fromMs(0L).toMs(9000L)
                .systemKey(system).radioIdentityMatch(foreign).transcript("witness").build())
                .calls().stream().map(call -> call.startMs()).toList());
            for(ManagedRecordingStore.CandidateQuery branch: store.singleIdentityCandidateQueries(firstFilter))
            {
                String details = plan(db, branch);
                assertTrue(details.contains(branch.sql().split("INDEXED BY ",2)[1].split(" ")[0]),details);
                assertFalse(details.contains("USE TEMP B-TREE"), details);
            }
        }
        assertThrows(IllegalArgumentException.class, () -> SearchFilter.builder().radioIdentityMatch(foreign).build());
        assertThrows(IllegalArgumentException.class, () -> SearchFilter.builder().systemKey("p25:00002:002")
            .radioIdentityMatch(foreign).build());
    }

    @Test
    void exactGroupIdentityMatchesCanonicalTargetsAndMembersWithLocalAliasesAndStablePaging() throws Exception
    {
        Path db = temporary.resolve("exact-group.sqlite");
        String system = "p25:00001:001";
        Site site = new Site(1, 1, 1, 1);
        IdentityNameMatch foreign = new IdentityNameMatch(501, system, 2, 2, false);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, temporary.resolve("exact-group-audio")))
        {
            store.insert(metadata(1000, system, "local-group.mp3", 101, 501,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(2000, system, "foreign-one.mp3", 101, 3101,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(3000, system, "foreign-two.mp3", 101, 3201,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(4000, system, "private-must-not-match.mp3", 101, 3101,
                ManagedRecordingCatalog.CALL_DIRECT, site, List.of(site), List.of()));
            store.insert(metadata(5000, system, "patch-member.mp3", 101, 900,
                ManagedRecordingCatalog.CALL_PATCH, site, List.of(site),
                List.of(new Member("talkgroup", 91, 2, 2, 501), new Member("radio", 501, 2, 2, 501))));
            store.insert(metadata(6000, system, "different-home.mp3", 101, 3101,
                ManagedRecordingCatalog.CALL_GROUP, site, List.of(site), List.of()));
            store.insert(metadata(7000, "p25:00002:002", "different-receiver.mp3", 101, 3101,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE recording_call SET target_home_wacn=2,target_home_system=2," +
                    "target_home_id=501 WHERE start_ms IN(2000,3000,4000,7000)");
                statement.executeUpdate("UPDATE recording_call SET target_home_wacn=3,target_home_system=3," +
                    "target_home_id=501 WHERE start_ms=6000");
            }
            SearchFilter filter = SearchFilter.builder().fromMs(0L).toMs(9000L).systemKey(system)
                .talkgroupIdentityMatch(foreign).limit(2).build();
            SearchPage first = store.search(filter);
            assertEquals(List.of(5000L, 3000L), first.calls().stream().map(call -> call.startMs()).toList());
            SearchPage second = store.search(SearchFilter.builder().fromMs(0L).toMs(9000L).systemKey(system)
                .talkgroupIdentityMatch(foreign).limit(2).cursor(first.nextCursor()).build());
            assertEquals(List.of(2000L), second.calls().stream().map(call -> call.startMs()).toList());
            assertNull(second.nextCursor());
            assertEquals(List.of(2000L), store.search(SearchFilter.builder().fromMs(0L).toMs(9000L)
                .systemKey(system).talkgroupIdentityMatch(foreign).talkgroupId(3101).build())
                .calls().stream().map(call -> call.startMs()).toList());
            for(var query: store.singleIdentityCandidateQueries(filter))
            {
                String details = plan(db, query);
                assertTrue(details.contains(query.sql().split("INDEXED BY ",2)[1].split(" ")[0]),details);
                assertFalse(details.contains("USE TEMP B-TREE"), details);
                assertFalse(query.sql().contains("p25_subscriber_identity"));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> SearchFilter.builder().talkgroupIdentityMatch(foreign).build());
    }

    @Test
    void catalogQualifiedGroupLocalHintsDoNotClaimProofForZeroOrHomeOnlyScalars() throws Exception
    {
        Path db = temporary.resolve("group-local-proof.sqlite");
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, temporary.resolve("group-proof-audio")))
        {
            for(int local: new int[]{0, 501, 3101})
            {
                store.insert(metadata(1000 + local, "p25:00001:001", "group-" + local + ".mp3", 101, local,
                    ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
                Member member = new Member("talkgroup", local, 2, 2, 501);
                assertEquals(local, member.toMap().get("id"));
                if(local == 0 || local == 501) assertNull(member.toMap().get("observed_local_id"));
                else assertEquals(local, member.toMap().get("observed_local_id"));
            }
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE recording_call SET target_home_wacn=2,target_home_system=2,target_home_id=501");
            }
            for(var row: store.search(SearchFilter.builder().fromMs(0L).toMs(5000L).build()).calls())
            {
                var map = row.toMap();
                assertEquals(row.targetId(), map.get("target_id"));
                assertEquals(501, ((java.util.Map<?,?>)map.get("target_canonical_group_identity")).get("talkgroup_id"));
                assertTrue(map.containsKey("target_observed_local_id"), "null is an authoritative captured unknown");
                if(row.targetId() == 0 || row.targetId() == 501) assertNull(map.get("target_observed_local_id"));
                else assertEquals(3101, map.get("target_observed_local_id"));
            }
        }
    }

    @Test
    void manualRecountAndReindexDropMissingRowsWithoutImportingLooseFiles() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "one.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            save(store, root, metadata(2000, "system-a", "two.mp3", 102, 4002,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                var statement = connection.createStatement())
            {
                statement.executeUpdate("UPDATE catalog_metadata SET call_count=0,total_bytes=0 WHERE id=1");
            }
            assertEquals(2, store.recount(false).callCount());
            assertEquals(10, store.stats().totalBytes());
            Files.delete(root.resolve("two.mp3"));
            Files.write(root.resolve("loose.mp3"), new byte[]{'I', 'D', '3', 0, 0});
            var result = store.recount(true);
            assertEquals(2, result.inspected());
            assertEquals(1, result.removed());
            assertEquals(1, result.callCount());
            assertNull(store.find(2L));
            assertTrue(Files.exists(root.resolve("loose.mp3")));
            assertEquals(1, store.stats().callCount());
            assertEquals(1, store.pruneOlderThan(1500L).removed());
            assertEquals(0, store.stats().callCount());
        }
    }

    @Test
    void recountAndRetentionDropRowsWhoseAudioPathBecameADirectory() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            save(store, root, metadata(1000, "system-a", "corrupt.mp3", 101, 4001,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            Path corrupt = root.resolve("corrupt.mp3");
            Files.delete(corrupt);
            Files.createDirectory(corrupt);
            Files.writeString(corrupt.resolve("marker"), "keep");

            assertEquals(1, store.recount(false).removed());
            assertNull(store.find(1L));
            assertTrue(Files.exists(corrupt.resolve("marker")));

            save(store, root, metadata(2000, "system-a", "expired.mp3", 102, 4002,
                ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            Path expired = root.resolve("expired.mp3");
            Files.delete(expired);
            Files.createDirectory(expired);
            Files.writeString(expired.resolve("marker"), "keep");

            assertEquals(1, store.pruneOlderThan(3000L).removed());
            assertNull(store.find(2L));
            assertTrue(Files.exists(expired.resolve("marker")));
            assertEquals(0, store.stats().callCount());
        }
    }

    @Test
    void rejectsInvalidExistingDatabaseAndUsesTimeIndex() throws Exception
    {
        Path root = temporary.resolve("managed");
        Path db = temporary.resolve("database/recordings.sqlite");
        Files.createDirectories(root);
        try(ManagedRecordingStore store = new ManagedRecordingStore(db, root))
        {
            for(int index = 1; index <= 2_000; index++)
            {
                store.insert(metadata(index, "system-a", "call-" + index + ".mp3", 101,
                    4001, ManagedRecordingCatalog.CALL_GROUP, null, List.of(), List.of()));
            }
        }
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement();
            var rows = statement.executeQuery("EXPLAIN QUERY PLAN SELECT id FROM recording_call " +
                "WHERE start_ms BETWEEN 1 AND 2000 ORDER BY start_ms DESC,id DESC LIMIT 50"))
        {
            assertTrue(rows.next());
            assertTrue(rows.getString("detail").contains("idx_recording_call_time"));
        }
        String talkgroupPlan = plan(db, "SELECT c.id FROM recording_call c WHERE " +
            "c.start_ms BETWEEN 1 AND 2000 AND c.id IN (" +
            "SELECT id FROM recording_call INDEXED BY idx_recording_call_target_time " +
            "WHERE target_id=4001 AND call_type IN(1,2) AND start_ms BETWEEN 1 AND 2000 " +
            "UNION SELECT pm.call_id FROM recording_patch_member pm " +
            "INDEXED BY idx_recording_patch_member_lookup WHERE pm.kind=1 AND pm.local_id=4001 " +
            "AND pm.start_ms BETWEEN 1 AND 2000) " +
            "ORDER BY c.start_ms DESC,c.id DESC LIMIT 50");
        assertTrue(talkgroupPlan.contains("SEARCH recording_call USING INDEX " +
            "idx_recording_call_target_time"), talkgroupPlan);
        assertTrue(talkgroupPlan.contains("SEARCH pm USING COVERING INDEX " +
            "idx_recording_patch_member_lookup") || talkgroupPlan.contains(
                "SEARCH pm USING INDEX idx_recording_patch_member_lookup"), talkgroupPlan);
        String sitePlan = plan(db, "SELECT c.id FROM recording_call_site cs " +
            "INDEXED BY idx_recording_call_site_lookup JOIN recording_call c ON c.id=cs.call_id " +
            "WHERE cs.site_id=1 AND cs.start_ms BETWEEN 1 AND 2000 " +
            "ORDER BY cs.start_ms DESC,cs.call_id DESC LIMIT 50");
        assertTrue(sitePlan.contains("SEARCH cs USING COVERING INDEX " +
            "idx_recording_call_site_lookup") || sitePlan.contains(
                "SEARCH cs USING INDEX idx_recording_call_site_lookup"), sitePlan);
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement();
            var rows = statement.executeQuery("PRAGMA quick_check"))
        {
            assertTrue(rows.next());
            assertEquals("ok", rows.getString(1));
        }
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement())
        {
            statement.execute("PRAGMA user_version=999");
        }
        assertThrows(java.sql.SQLException.class, () -> new ManagedRecordingStore(db, root));
    }

    private static String plan(Path db, String query) throws Exception
    {
        StringBuilder details = new StringBuilder();
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.createStatement();
            var rows = statement.executeQuery("EXPLAIN QUERY PLAN " + query))
        {
            while(rows.next())
            {
                details.append(rows.getString("detail")).append('\n');
            }
        }
        return details.toString();
    }

    private static String plan(Path db, ManagedRecordingStore.CandidateQuery query) throws Exception
    {
        StringBuilder details = new StringBuilder();
        try(var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
            var statement = connection.prepareStatement("EXPLAIN QUERY PLAN " + query.sql()))
        {
            int position = 1;
            for(Object value : query.parameters())
            {
                statement.setObject(position++, value);
            }
            try(var rows = statement.executeQuery())
            {
                while(rows.next())
                {
                    details.append(rows.getString("detail")).append('\n');
                }
            }
        }
        return details.toString();
    }

    private static void save(ManagedRecordingStore store, Path root, ManagedRecordingMetadata metadata)
        throws Exception
    {
        Files.write(root.resolve(metadata.relativePath()), new byte[]{'I', 'D', '3', 0, 0});
        store.insert(metadata);
    }

    private static ManagedRecordingMetadata metadata(long start, String system, String path, int source,
                                                      int target, int type, Site winner, List<Site> sites,
                                                      List<Member> members)
    {
        return metadata(start, system, path, source, target, type, winner, sites, members, "channel-a");
    }

    private static ManagedRecordingMetadata metadata(long start, String system, String path, int source,
                                                      int target, int type, Site winner, List<Site> sites,
                                                      List<Member> members, String channel)
    {
        return new ManagedRecordingMetadata(start, start + 1000, 1000L, 5L, path, system,
            channel, 7L, 1, type, ManagedRecordingCatalog.VOICE_CLEAR,
            source, null, null, null, target, null, null, null,
            851012500L, 1, 0x293, null, null, winner, sites, members, null);
    }
}
