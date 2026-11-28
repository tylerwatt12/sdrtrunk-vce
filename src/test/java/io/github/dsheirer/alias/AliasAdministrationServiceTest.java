/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * ****************************************************************************
 */

package io.github.dsheirer.alias;

import static io.github.dsheirer.test.BroadcastRouteTestSupport.route;
import static io.github.dsheirer.test.BroadcastRouteTestSupport.routeNames;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dsheirer.alias.id.broadcast.BroadcastChannel;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.alias.id.talkgroup.TalkgroupRange;
import io.github.dsheirer.alias.id.tone.TonesID;
import io.github.dsheirer.alias.id.radio.Radio;
import io.github.dsheirer.audio.broadcast.BroadcastFormat;
import io.github.dsheirer.audio.broadcast.broadcastify.BroadcastifyCallConfiguration;
import io.github.dsheirer.configuration.ConfigurationManager;
import io.github.dsheirer.configuration.ChannelConfigurationSnapshot;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.database.SdrTrunkDatabasePath;
import io.github.dsheirer.database.SdrTrunkDatabase;
import io.github.dsheirer.database.SdrTrunkTestDatabase;
import io.github.dsheirer.database.alias.AliasDatabaseStore;
import io.github.dsheirer.database.configuration.ConfigurationDatabaseStore;
import io.github.dsheirer.database.configuration.ConfigurationRepository;
import io.github.dsheirer.database.scanlist.ScanListDatabaseStore;
import io.github.dsheirer.eventbus.MyEventBus;
import io.github.dsheirer.identifier.tone.AmbeTone;
import io.github.dsheirer.identifier.tone.Tone;
import io.github.dsheirer.identifier.tone.ToneSequence;
import io.github.dsheirer.map.StandardMapIconCatalog;
import io.github.dsheirer.module.decode.DecoderType;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.preference.UserPreferences;
import io.github.dsheirer.preference.directory.DirectoryPreference;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.scanlist.ScanList;
import io.github.dsheirer.scanlist.ScanListConfiguration;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AliasAdministrationServiceTest
{
    @TempDir
    Path mTemporaryFolder;

    @Test
    void bundledIconsAreTheOnlyChoicesAndUnchangedLegacyNamesRemainEditable() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("bundled-icons");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        String legacyIcons = "{\"defaultIcon\":\"Custom\",\"icons\":[{\"name\":\"Custom\",\"path\":\"/old/custom.png\"}]}";
        try(Connection connection = SdrTrunkDatabase.open(database);
            var statement = connection.prepareStatement("""
                INSERT INTO application_icons(key, icons_json, updated_at_ms) VALUES ('default', ?, 1234)
                """))
        {
            statement.setString(1, legacyIcons);
            statement.executeUpdate();
        }
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long listId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            assertEquals(java.util.Arrays.stream(StandardMapIconCatalog.values())
                .map(StandardMapIconCatalog::aliasName).sorted().toList(), service.options(listId).iconNames());

            Alias created = alias("Dispatch", listId, 101);
            created.setIconName("Police");
            long aliasId = service.createAlias(created).aliasIds().getFirst();
            assertEquals("Police", service.getAlias(aliasId).alias().getIconName());

            //An older imported alias may reference a custom name even though the runtime does not offer it.
            try(Connection connection = SdrTrunkDatabase.open(database);
                var statement = connection.prepareStatement("UPDATE alias SET icon_name='Custom' WHERE id=?"))
            {
                statement.setLong(1, aliasId);
                statement.executeUpdate();
            }
            manager.getAliasModel().getAlias(aliasId).setIconName("Custom");
            var opened = service.getAlias(aliasId);
            opened.alias().setDescription("Updated description");
            service.replaceAlias(aliasId, opened.alias(), opened.editRevision());
            assertEquals("Custom", service.getAlias(aliasId).alias().getIconName());
            assertEquals("Custom", new AliasDatabaseStore(database).loadAliases(
                new AliasDatabaseStore(database).loadAliasListDefinitions()).stream()
                .filter(value -> value.getId() == aliasId).findFirst().orElseThrow().getIconName());

            var invalid = service.getAlias(aliasId);
            invalid.alias().setIconName("Another custom icon");
            assertThrows(IllegalArgumentException.class,
                () -> service.replaceAlias(aliasId, invalid.alias(), invalid.editRevision()));
            Alias invalidCreate = alias("New custom", listId, 102);
            invalidCreate.setIconName("Custom");
            assertThrows(IllegalArgumentException.class, () -> service.createAlias(invalidCreate));

            var replacement = service.getAlias(aliasId);
            replacement.alias().setIconName("Ambulance");
            service.replaceAlias(aliasId, replacement.alias(), replacement.editRevision());
            assertEquals("Ambulance", service.getAlias(aliasId).alias().getIconName());
            try(Connection connection = SdrTrunkDatabase.open(database);
                var statement = connection.prepareStatement(
                    "SELECT icons_json, updated_at_ms FROM application_icons WHERE key='default'");
                var rows = statement.executeQuery())
            {
                assertTrue(rows.next());
                assertEquals(legacyIcons, rows.getString(1));
                assertEquals(1234, rows.getLong(2));
            }
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void concurrentAliasListCreatesRecheckTheCapacityInsideTheSerializedMutation() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("alias-list-capacity-race");
        SdrTrunkTestDatabase.create(SdrTrunkDatabasePath.getDatabasePath(dataRoot));
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            int missing = AliasAdministrationService.MAX_ALIAS_LISTS - 1 - service.catalog().aliasLists().size();
            for(int index = 0; index < missing; index++)
            {
                AliasListDefinition definition = new AliasListDefinition("Existing List " + index, AliasListFamily.P25);
                definition.setId(10_000L + index);
                manager.getAliasModel().addAliasListDefinition(definition);
            }
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> writers = new ArrayList<>();
            for(String name: List.of("First New List", "Second New List"))
            {
                writers.add(executor.submit(() ->
                {
                    start.await();
                    try
                    {
                        return service.createAliasList(name, AliasListFamily.P25);
                    }
                    catch(IllegalStateException exception)
                    {
                        return exception;
                    }
                }));
            }
            start.countDown();
            List<Object> outcomes = List.of(writers.get(0).get(10, TimeUnit.SECONDS),
                writers.get(1).get(10, TimeUnit.SECONDS));
            assertEquals(1, outcomes.stream().filter(AliasAdministrationService.MutationResult.class::isInstance).count());
            assertEquals(1, outcomes.stream().filter(outcome -> outcome instanceof IllegalStateException exception &&
                exception.getMessage().contains("cannot exceed")).count());
            assertEquals(AliasAdministrationService.MAX_ALIAS_LISTS, service.catalog().aliasLists().size());
        }
        finally
        {
            executor.shutdownNow();
            flushAndUnregister(manager);
        }
    }

    @Test
    void aliasEditorVersionsIgnoreOtherItemsAndDerivedOverlapButRejectChangesToTheEditedAlias() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("scoped-alias-data");
        SdrTrunkTestDatabase.create(SdrTrunkDatabasePath.getDatabasePath(dataRoot));
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long list = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long first = service.createAlias(alias("Dispatch", list, 101)).aliasIds().getFirst();
            long second = service.createAlias(alias("Operations", list, 102)).aliasIds().getFirst();
            AliasAdministrationService.AliasEntry opened = service.getAlias(first);
            Alias draft = opened.alias();
            draft.setDescription("Saved from the open editor");

            Alias other = service.getAlias(second).alias();
            other.setName("County Operations");
            service.replaceAlias(second, other, service.getAlias(second).editRevision());
            service.createAlias(alias("Overlapping dispatch", list, 101));
            Channel unrelatedChannel = new Channel("Runtime activity");
            unrelatedChannel.setAliasListDefinition(manager.getAliasModel().getAliasListDefinition(list));
            unrelatedChannel.setDecodeConfiguration(new DecodeConfigP25Phase1());
            manager.getChannelModel().addChannel(unrelatedChannel);
            io.github.dsheirer.controller.channel.ChannelTestAccess.setProcessing(unrelatedChannel, true);
            io.github.dsheirer.controller.channel.ChannelTestAccess.setProcessing(unrelatedChannel, false);
            BroadcastifyCallConfiguration destination = new BroadcastifyCallConfiguration(BroadcastFormat.MP3);
            destination.setName("Other destination");
            commitDestination(manager, destination);

            assertNotEquals(opened.revision(), service.currentRevision());
            assertEquals(opened.editRevision(), service.getAlias(first).editRevision(),
                "Other aliases, overlap flags, channels and destinations do not own this Alias's saved fields");
            service.replaceAlias(first, draft, opened.scanListIds(), opened.editRevision());
            assertEquals("Saved from the open editor", service.getAlias(first).alias().getDescription());
            assertEquals("County Operations", service.getAlias(second).alias().getName());
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.replaceAlias(first, opened.alias(), opened.editRevision()));
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.deleteAlias(first, opened.editRevision()));

            AliasAdministrationService.AliasEntry beforeMembership = service.getAlias(first);
            long additional = service.createScanList(new ScanList("Additional")).scanListId();
            service.updateScanListMemberships(additional, Set.of(first),
                AliasAdministrationService.MembershipOperation.ADD, service.getScanList(additional).editRevision());
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.replaceAlias(first, beforeMembership.alias(), beforeMembership.scanListIds(),
                    beforeMembership.editRevision()), "An Alias editor must not overwrite concurrent routing edits");
            assertTrue(service.getAlias(first).scanListIds().contains(additional));
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void scanListsAndAliasListDefaultsUseTheirOwnSavedSettingsAndValidateCurrentDependencies() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("scoped-routing-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long firstList = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long otherList = service.createAliasList("City P25", AliasListFamily.P25).aliasListId();
            long firstScan = service.createScanList(new ScanList("County")).scanListId();
            long otherScan = service.createScanList(new ScanList("City")).scanListId();
            long alias = service.createAlias(alias("Dispatch", firstList, 101), Set.of()).aliasIds().getFirst();
            var defaults = service.getAliasListDefaults(firstList);
            var firstScanSnapshot = service.getScanList(firstScan);
            var otherSnapshot = service.getScanList(otherScan);
            service.updateScanList(otherScan, otherSnapshot.scanList().withDefinition(5, "City Updated", null,
                true, false), otherSnapshot.editRevision());
            service.createAlias(alias("Other Alias", otherList, 201));
            service.updateAliasListDefaults(otherList,
                new AliasListDefaults(new UnmatchedTalkgroupPolicy(true, List.of()), Set.of(otherScan)),
                service.getAliasListDefaults(otherList).editRevision());
            assertEquals(defaults.editRevision(), service.options(firstList).editRevision());
            service.updateAliasListDefaults(firstList,
                new AliasListDefaults(new UnmatchedTalkgroupPolicy(true, List.of()), Set.of(firstScan)),
                defaults.editRevision());
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.updateAliasListDefaults(firstList, defaults.defaults(), defaults.editRevision()));
            // Defaults just added an owner to the first Scan List: it is a real change to this target.
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.deleteScanList(firstScan, firstScanSnapshot.editRevision()));
            var openedScan = service.getScanList(firstScan);
            Alias renamed = service.getAlias(alias).alias();
            renamed.setName("Dispatch Updated");
            service.replaceAlias(alias, renamed, service.getAlias(alias).editRevision());
            assertEquals(openedScan.editRevision(), service.getScanList(firstScan).editRevision());
            service.updateScanListMemberships(firstScan, Set.of(alias),
                AliasAdministrationService.MembershipOperation.ADD, openedScan.editRevision());
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.updateScanListMemberships(firstScan, Set.of(),
                    AliasAdministrationService.MembershipOperation.REPLACE, openedScan.editRevision()));
            assertEquals(Set.of(alias), service.getScanList(firstScan).aliasIds());
            assertEquals("City Updated", service.getScanList(otherScan).scanList().getName());

            var aliasDraft = service.getAlias(alias);
            long removedScan = service.createScanList(new ScanList("Temporary")).scanListId();
            service.deleteScanList(removedScan, service.getScanList(removedScan).editRevision());
            assertThrows(AliasAdministrationService.NotFoundException.class,
                () -> service.replaceAlias(alias, aliasDraft.alias(), Set.of(removedScan), aliasDraft.editRevision()),
                "A dependency removed after the editor opened is checked against the current model");
            assertEquals(Set.of(firstScan), service.getAlias(alias).scanListIds());
            assertEquals(Set.of(firstScan), new ScanListDatabaseStore(database).loadConfiguration().scanListIdsForAlias(alias));
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void concurrentEditorsForTheSameAliasCommitOneCompleteWinner() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("scoped-alias-race");
        SdrTrunkTestDatabase.create(SdrTrunkDatabasePath.getDatabasePath(dataRoot));
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long list = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long id = service.createAlias(alias("Dispatch", list, 101)).aliasIds().getFirst();
            var opened = service.getAlias(id);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> writers = new ArrayList<>();
            for(String name: List.of("First writer", "Second writer"))
            {
                writers.add(executor.submit(() ->
                {
                    start.await();
                    Alias draft = AliasFactory.copyOf(opened.alias());
                    draft.setName(name);
                    try
                    {
                        return service.replaceAlias(id, draft, opened.editRevision());
                    }
                    catch(AliasAdministrationService.StaleEditException exception)
                    {
                        return exception;
                    }
                }));
            }
            start.countDown();
            List<Object> outcomes = List.of(writers.get(0).get(10, TimeUnit.SECONDS),
                writers.get(1).get(10, TimeUnit.SECONDS));
            assertEquals(1, outcomes.stream().filter(AliasAdministrationService.MutationResult.class::isInstance).count());
            assertEquals(1, outcomes.stream().filter(AliasAdministrationService.StaleEditException.class::isInstance).count());
            assertTrue(Set.of("First writer", "Second writer").contains(service.getAlias(id).alias().getName()));
        }
        finally
        {
            executor.shutdownNow();
            flushAndUnregister(manager);
        }
    }

    @Test
    void persistsValidatedChangesAndUpdatesTheLiveCatalog() throws Exception
    {
        exerciseService();
    }

    @Test
    void aliasListNamesAccept128CodeUnitsAndKeepBlankAndOverlongValidation() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("long-list-name-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);
        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            String name = "x".repeat(126) + "🚒";
            var saved = service.createAliasList("  " + name + "  ", AliasListFamily.P25);
            assertEquals(128, name.length());
            assertEquals(name, service.catalog().aliasLists().stream()
                .filter(list -> list.getId() == saved.aliasListId()).findFirst().orElseThrow().getName());
            assertEquals(name, new ConfigurationRepository(database)
                .load().aliasListDefinitions().stream().filter(list -> list.getId() == saved.aliasListId())
                .findFirst().orElseThrow().getName());
            assertThrows(IllegalArgumentException.class,
                () -> service.createAliasList("x".repeat(129), AliasListFamily.P25));
            assertThrows(IllegalArgumentException.class,
                () -> service.createAliasList("   ", AliasListFamily.P25));
            assertEquals(saved.revision(), service.currentRevision(), "invalid names do not change configuration");
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void sharedServiceAtomicallyAppliesMixedTransferCreatesAndReplacements() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("mixed-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));

        try
        {
            manager.init();
            assertSame(manager.getAliasAdministrationService(), manager.getAliasAdministrationService());
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            assertEquals(service.catalog().revision(), service.currentRevision());
            long aliasListId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long initialRevision = service.currentRevision();
            AliasAdministrationService.MutationResult initial = service.applyTransfer(aliasListId, List.of(
                new AliasAdministrationService.AliasEntry(initialRevision,
                    alias("Dispatch", aliasListId, 101), Set.of()),
                new AliasAdministrationService.AliasEntry(initialRevision,
                    alias("Operations", aliasListId, 102), Set.of())), List.of(), initialRevision);
            long dispatchId = initial.aliasIds().getFirst();
            Alias replacement = service.getAlias(dispatchId).alias();
            replacement.setName("Dispatch Updated");
            Alias created = alias("Tactical", aliasListId, 103);
            int commitsBeforeMixedSave = manager.commitCount();

            Alias duplicateReplacement = service.getAlias(dispatchId).alias();
            long duplicateRevision = service.currentRevision();
            assertThrows(IllegalArgumentException.class,
                () -> service.applyTransfer(aliasListId, List.of(
                    new AliasAdministrationService.AliasEntry(duplicateRevision, replacement, Set.of()),
                    new AliasAdministrationService.AliasEntry(duplicateRevision, duplicateReplacement, Set.of())),
                    List.of(), duplicateRevision));
            assertEquals(commitsBeforeMixedSave, manager.commitCount());
            assertEquals("Dispatch", service.getAlias(dispatchId).alias().getName());

            Alias invalidCreate = alias("Invalid", aliasListId + 1000, 104);
            long invalidRevision = service.currentRevision();
            assertThrows(IllegalArgumentException.class,
                () -> service.applyTransfer(aliasListId, List.of(
                    new AliasAdministrationService.AliasEntry(invalidRevision, replacement, Set.of()),
                    new AliasAdministrationService.AliasEntry(invalidRevision, invalidCreate, Set.of())),
                    List.of(), invalidRevision));
            assertEquals(commitsBeforeMixedSave, manager.commitCount());
            assertEquals("Dispatch", service.getAlias(dispatchId).alias().getName());

            long mixedRevision = service.currentRevision();
            AliasAdministrationService.MutationResult mixed = service.applyTransfer(aliasListId, List.of(
                new AliasAdministrationService.AliasEntry(mixedRevision, replacement, Set.of()),
                new AliasAdministrationService.AliasEntry(mixedRevision, created, Set.of())), List.of(),
                mixedRevision);

            assertEquals(commitsBeforeMixedSave + 1, manager.commitCount());
            assertEquals(2, mixed.affected());
            assertEquals(2, mixed.aliasIds().size());
            assertEquals(dispatchId, mixed.aliasIds().getFirst());
            assertEquals(2, new HashSet<>(mixed.aliasIds()).size());
            assertEquals("Dispatch Updated", service.getAlias(dispatchId).alias().getName());
            assertEquals(3, manager.getAliasModel().getAliases().size());
            assertEquals(3, new HashSet<>(manager.getAliasModel().getAliases().stream()
                .map(Alias::getId).toList()).size());

            service.applyTransfer(aliasListId, List.of(), mixed.aliasIds(), mixed.revision());
            assertEquals(1, manager.getAliasModel().getAliases().size());

            AliasDatabaseStore store = new AliasDatabaseStore(database);
            List<AliasListDefinition> definitions = store.loadAliasListDefinitions();
            assertEquals(1, store.loadAliases(definitions).size());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void aliasListDisplayNameDoesNotEstablishAServiceRelationship() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("name-only-alias-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            service.createAliasList("County P25", AliasListFamily.P25);
            Alias nameOnly = new Alias("Dispatch");
            nameOnly.setAliasListName("County P25");
            nameOnly.setMatchIdentifier(new Talkgroup(Protocol.APCO25, 101));

            assertThrows(AliasAdministrationService.NotFoundException.class,
                () -> service.createAlias(nameOnly));
            assertTrue(manager.getAliasModel().getAliases().isEmpty());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void maximumBulkEditUsesOneCommit() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("large-bulk-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long aliasListId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            List<Alias> aliases = new ArrayList<>();
            for(int index = 1; index <= AliasAdministrationService.MAX_BULK_ALIASES; index++)
            {
                aliases.add(alias("Alias " + index, aliasListId, index));
            }
            long createRevision = service.currentRevision();
            AliasAdministrationService.MutationResult created = service.applyTransfer(aliasListId,
                aliases.stream().map(alias -> new AliasAdministrationService.AliasEntry(createRevision, alias,
                    Set.of())).toList(), List.of(), createRevision);
            int commitsBeforeBulk = manager.commitCount();

            AliasAdministrationService.MutationResult changed = service.bulkEdit(
                new AliasAdministrationService.BulkEdit(created.aliasIds(), null, null, null, true,
                    null, null, null, null, false), created.revision());

            assertEquals(commitsBeforeBulk + 1, manager.commitCount());
            assertEquals(AliasAdministrationService.MAX_BULK_ALIASES, changed.affected());
            assertEquals(AliasAdministrationService.MAX_BULK_ALIASES, changed.aliasIds().size());
            assertEquals(AliasAdministrationService.MAX_BULK_ALIASES,
                manager.getAliasModel().getAliases().stream().filter(Alias::isRecordable).count());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void conflictLookupIsSameListExactAndResponseBounded() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("conflict-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long countyListId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long metroListId = service.createAliasList("Metro P25", AliasListFamily.P25).aliasListId();
            long sourceId = service.createAlias(alias("Source", countyListId, 101)).aliasIds().getFirst();
            Alias phaseTwo = alias("Phase Two", countyListId, 101);
            phaseTwo.setMatchIdentifier(new Talkgroup(Protocol.APCO25_PHASE2, 101));
            long phaseTwoId = service.createAlias(phaseTwo).aliasIds().getFirst();
            service.createAlias(alias("Second Conflict", countyListId, 101));
            service.createAlias(alias("Other List", metroListId, "Metro P25", 101));

            AliasAdministrationService.AliasConflictEntry conflicts = service.getAliasConflicts(sourceId, 1);
            assertEquals(sourceId, conflicts.alias().getId());
            assertEquals(2, conflicts.conflictCount());
            assertEquals(1, conflicts.conflicts().size());
            assertTrue(conflicts.truncated());
            assertEquals(phaseTwoId, conflicts.conflicts().getFirst().getId(),
                "P25 Phase 1 and Phase 2 use the same runtime lookup domain");
            assertTrue(conflicts.conflicts().stream()
                .allMatch(alias -> alias.getAliasListId() == countyListId && alias.getId() != sourceId));

            AliasAdministrationService.AliasConflictEntry allConflicts = service.getAliasConflicts(sourceId, 10);
            assertEquals(2, allConflicts.conflicts().size());
            assertFalse(allConflicts.truncated());

            long toneSourceId = service.createAlias(toneAlias("Tone Source", countyListId, 2))
                .aliasIds().getFirst();
            service.createAlias(toneAlias("Different Duration", countyListId, 3));
            assertEquals(0, service.getAliasConflicts(toneSourceId, 10).conflictCount(),
                "Persisted tone overlap includes duration");
            long exactToneId = service.createAlias(toneAlias("Exact Tone", countyListId, 2))
                .aliasIds().getFirst();
            AliasAdministrationService.AliasConflictEntry toneConflicts =
                service.getAliasConflicts(toneSourceId, 10);
            assertEquals(1, toneConflicts.conflictCount());
            assertEquals(exactToneId, toneConflicts.conflicts().getFirst().getId());
            assertThrows(IllegalArgumentException.class, () -> service.getAliasConflicts(sourceId, -1));
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void concurrentCreatesUseCurrentStateAndAllocateDistinctIdentities() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("same-revision-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            AliasAdministrationService.MutationResult list =
                service.createAliasList("County P25", AliasListFamily.P25);
            long revision = list.revision();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for(int index = 0; index < 2; index++)
            {
                int talkgroup = 101 + index;
                futures.add(executor.submit(() ->
                {
                    ready.countDown();
                    start.await();
                    try
                    {
                        return service.createAlias(alias("Dispatch " + talkgroup, list.aliasListId(), talkgroup));
                    }
                    catch(RuntimeException exception)
                    {
                        return exception;
                    }
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<Object> results = new ArrayList<>();
            for(Future<Object> future: futures)
            {
                results.add(future.get(10, TimeUnit.SECONDS));
            }

            assertEquals(2, results.stream()
                .filter(AliasAdministrationService.MutationResult.class::isInstance).count());
            assertEquals(2, manager.getAliasModel().getAliases().size());
            AliasDatabaseStore store = new AliasDatabaseStore(database);
            List<AliasListDefinition> definitions = store.loadAliasListDefinitions();
            assertEquals(2, store.loadAliases(definitions).size());
        }
        finally
        {
            executor.shutdownNow();
            flushAndUnregister(manager);
        }
    }

    @Test
    void concurrentUnversionedMutationsSerializeAndAllocateUniqueIds() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("unversioned-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));
        int count = 12;
        ExecutorService executor = Executors.newFixedThreadPool(4);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long aliasListId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<AliasAdministrationService.MutationResult>> futures = new ArrayList<>();
            for(int index = 0; index < count; index++)
            {
                int talkgroup = 1000 + index;
                futures.add(executor.submit(() ->
                {
                    ready.countDown();
                    start.await();
                    return service.createAlias(alias("Talkgroup " + talkgroup, aliasListId, talkgroup));
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            Set<Long> identifiers = new HashSet<>();
            for(Future<AliasAdministrationService.MutationResult> future: futures)
            {
                identifiers.add(future.get(15, TimeUnit.SECONDS).aliasIds().getFirst());
            }

            assertEquals(count, identifiers.size());
            assertEquals(count, manager.getAliasModel().getAliases().size());
            AliasDatabaseStore store = new AliasDatabaseStore(database);
            List<AliasListDefinition> definitions = store.loadAliasListDefinitions();
            List<Alias> stored = store.loadAliases(definitions);
            assertEquals(count, stored.size());
            assertEquals(identifiers, stored.stream().map(Alias::getId).collect(java.util.stream.Collectors.toSet()));
        }
        finally
        {
            executor.shutdownNow();
            flushAndUnregister(manager);
        }
    }

    @Test
    void rejectsBroadcastRouteStateBeyondTheSharedServiceBound() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("broadcast-bound-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long aliasListId = service.createAliasList("County P25", AliasListFamily.P25).aliasListId();
            long aliasId = service.createAlias(alias("Dispatch", aliasListId, 101)).aliasIds().getFirst();
            List<String> routeIds = new ArrayList<>();

            for(int index = 0; index <= AliasAdministrationService.MAX_BROADCAST_CHANNELS; index++)
            {
                String name = "Route " + index;
                BroadcastifyCallConfiguration route = new BroadcastifyCallConfiguration(BroadcastFormat.MP3);
                route.setName(name);
                commitDestination(manager, route);
                routeIds.add(route.getConfigurationId());
            }

            Alias bounded = service.getAlias(aliasId).alias();
            bounded.setBroadcastChannels(manager.getBroadcastModel().getBroadcastConfigurations().stream()
                .limit(AliasAdministrationService.MAX_BROADCAST_CHANNELS)
                .map(configuration -> new BroadcastChannel(configuration.getConfigurationId(),
                    configuration.getName())).toList());
            AliasAdministrationService.MutationResult configured = service.replaceAlias(aliasId, bounded,
                service.getAlias(aliasId).editRevision());
            int commitsBeforeOverflow = manager.commitCount();

            IllegalArgumentException overflow = assertThrows(IllegalArgumentException.class,
                () -> service.bulkEdit(new AliasAdministrationService.BulkEdit(List.of(aliasId), null, null,
                    null, null, null, null, AliasAdministrationService.StreamOperation.ADD,
                    List.of(routeIds.getLast()), false), configured.revision()));
            assertTrue(overflow.getMessage().contains("more than " +
                AliasAdministrationService.MAX_BROADCAST_CHANNELS));
            assertEquals(commitsBeforeOverflow, manager.commitCount());
            assertEquals(AliasAdministrationService.MAX_BROADCAST_CHANNELS,
                service.getAlias(aliasId).alias().getBroadcastChannels().size());

        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void managesScanListLifecycleMembershipsAndOwnerCleanup() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("scan-list-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            ScanList initialDefault = manager.getScanListModel().defaultScanList();
            assertNotEquals(ScanList.UNASSIGNED_ID, initialDefault.getId());

            AliasAdministrationService.MutationResult countyList = service.createAliasList(
                "County P25", AliasListFamily.P25);
            AliasAdministrationService.MutationResult metroList = service.createAliasList(
                "Metro P25", AliasListFamily.P25);
            long countyListId = countyList.aliasListId();
            long metroListId = metroList.aliasListId();
            AliasAdministrationService.MutationResult dispatch = service.createAlias(
                alias("Dispatch", countyListId, "County P25", 101));
            AliasAdministrationService.MutationResult operations = service.createAlias(
                alias("Operations", countyListId, "County P25", 102));
            AliasAdministrationService.MutationResult tactical = service.createAlias(
                alias("Tactical", metroListId, "Metro P25", 201));
            long dispatchId = dispatch.aliasIds().getFirst();
            long operationsId = operations.aliasIds().getFirst();
            long tacticalId = tactical.aliasIds().getFirst();
            manager.getAliasModel().getAlias(operationsId).setColor(-16776961);

            ScanList southwest = new ScanList(ScanList.UNASSIGNED_ID, 10, "SouthWest",
                "Southwest calls", true, false);
            AliasAdministrationService.ScanListMutationResult southwestCreated = service.createScanList(southwest);
            long southwestId = southwestCreated.scanListId();
            AliasAdministrationService.ScanListMutationResult clevelandCreated = service.createScanList(
                new ScanList(ScanList.UNASSIGNED_ID, 20, "Cleveland", null, true, false));
            long clevelandId = clevelandCreated.scanListId();

            AliasAdministrationService.ScanListMutationResult clevelandUpdated = service.updateScanList(clevelandId,
                new ScanList(clevelandId, 5, "Cleveland", "Citywide calls", true, true), service.getScanList(clevelandId).editRevision());
            assertEquals("Cleveland", manager.getScanListModel().defaultScanList().getName());
            assertFalse(manager.getScanListModel().scanList(initialDefault.getId()).isDefault());
            assertThrows(IllegalArgumentException.class,
                () -> service.deleteScanList(clevelandId, service.getScanList(clevelandId).editRevision()));
            AliasAdministrationService.ScanListMutationResult oldDefaultDeleted = service.deleteScanList(
                initialDefault.getId(), service.getScanList(initialDefault.getId()).editRevision());
            assertNull(manager.getScanListModel().scanList(initialDefault.getId()));

            AliasAdministrationService.ScanListMutationResult countyScoped =
                service.updateScanListMembershipsByScope(southwestId, countyListId,
                    AliasAdministrationService.MembershipOperation.ADD, service.getScanList(southwestId).editRevision());
            assertEquals(2, countyScoped.affected(),
                "Alias-list scope must add every Alias from that source list");
            assertEquals(Set.of(dispatchId, operationsId), service.getScanList(southwestId).aliasIds());
            AliasAdministrationService.ScanListMutationResult allScopedRemoved =
                service.updateScanListMembershipsByScope(southwestId, null,
                    AliasAdministrationService.MembershipOperation.REMOVE, service.getScanList(southwestId).editRevision());
            assertEquals(2, allScopedRemoved.affected(),
                "An omitted Alias-list scope must remove every current Alias member");
            assertTrue(service.getScanList(southwestId).aliasIds().isEmpty());
            assertThrows(IllegalArgumentException.class, () ->
                service.updateScanListMembershipsByScope(southwestId, null,
                    AliasAdministrationService.MembershipOperation.REPLACE, service.getScanList(southwestId).editRevision()));

            AliasAdministrationService.ScanListMutationResult southwestAdded = service.updateScanListMemberships(
                southwestId, List.of(dispatchId, operationsId),
                List.of(countyListId),
                AliasAdministrationService.MembershipOperation.ADD, service.getScanList(southwestId).editRevision());
            assertEquals(Set.of(dispatchId, operationsId), service.getScanList(southwestId).aliasIds());
            assertEquals(Set.of(countyListId), service.getScanList(southwestId).unmatchedAliasListIds());

            AliasAdministrationService.ScanListMutationResult clevelandAdded = service.updateScanListMemberships(
                clevelandId, List.of(dispatchId, tacticalId),
                List.of(metroListId),
                AliasAdministrationService.MembershipOperation.ADD, service.getScanList(clevelandId).editRevision());
            AliasAdministrationService.ScanListMutationResult southwestRemoved = service.updateScanListMemberships(
                southwestId, List.of(operationsId),
                List.of(countyListId),
                AliasAdministrationService.MembershipOperation.REMOVE, service.getScanList(southwestId).editRevision());
            assertEquals(Set.of(dispatchId), service.getScanList(southwestId).aliasIds());
            assertTrue(service.getScanList(southwestId).unmatchedAliasListIds().isEmpty());

            AliasAdministrationService.ScanListMutationResult southwestReplaced = service.updateScanListMemberships(
                southwestId, List.of(operationsId, tacticalId),
                List.of(countyListId),
                AliasAdministrationService.MembershipOperation.REPLACE, service.getScanList(southwestId).editRevision());
            AliasAdministrationService.ScanListEntry replaced = service.getScanList(southwestId);
            assertEquals(Set.of(operationsId, tacticalId), replaced.aliasIds());
            assertEquals(Set.of(countyListId), replaced.unmatchedAliasListIds());
            AliasAdministrationService.ScanListSummary southwestSummary = service.scanListCatalog().scanLists()
                .stream().filter(summary -> summary.scanList().getId() == southwestId).findFirst().orElseThrow();
            assertEquals(2, southwestSummary.aliasCount());
            assertEquals(1, southwestSummary.unmatchedAliasListCount());
            assertEquals(List.of("County P25"), southwestSummary.unmatchedAliasLists().stream()
                .map(AliasAdministrationService.ScanListCoverageAliasList::name).toList());

            AliasAdministrationService.ScanListCoverage southwestCoverage =
                service.scanListCoverage(southwestId);
            assertEquals(southwestId, southwestCoverage.scanList().getId());
            assertEquals(-16776961, southwestCoverage.aliases().getFirst().color());
            assertEquals(2, southwestCoverage.aliasCount());
            assertFalse(southwestCoverage.truncated());
            assertEquals(List.of(operationsId, tacticalId), southwestCoverage.aliases().stream()
                .map(AliasAdministrationService.ScanListCoverageAlias::aliasId).toList());
            assertTrue(southwestCoverage.aliases().stream().allMatch(alias -> alias.matcherType() != null &&
                alias.matcher() != null));
            assertEquals(List.of(countyListId), southwestCoverage.unmatchedAliasLists().stream()
                .map(AliasAdministrationService.ScanListCoverageAliasList::aliasListId).toList());

            ScanListDatabaseStore scanListStore = new ScanListDatabaseStore(database);
            ScanListConfiguration workflowStored = scanListStore.loadConfiguration();
            assertEquals(List.of("Cleveland", "SouthWest"), workflowStored.scanLists().stream()
                .map(ScanList::getName).toList());
            assertEquals(Set.of(clevelandId), workflowStored.scanListIdsForAlias(dispatchId));
            assertEquals(Set.of(southwestId), workflowStored.scanListIdsForAlias(operationsId));
            assertEquals(Set.of(southwestId, clevelandId), workflowStored.scanListIdsForAlias(tacticalId));
            assertEquals(Set.of(southwestId), workflowStored.scanListIdsForUnmatchedTalkgroups(countyListId));
            assertEquals(Set.of(clevelandId), workflowStored.scanListIdsForUnmatchedTalkgroups(metroListId));

            Alias unrelatedEdit = service.getAlias(tacticalId).alias();
            unrelatedEdit.setDescription("Unrelated Alias edit");
            AliasAdministrationService.MutationResult aliasUpdated = service.replaceAlias(tacticalId, unrelatedEdit, service.getAlias(tacticalId).editRevision());
            assertEquals(Set.of(southwestId, clevelandId), service.getAlias(tacticalId).scanListIds());

            AliasAdministrationService.MutationResult aliasDeleted = service.deleteAlias(operationsId, service.getAlias(operationsId).editRevision());
            assertEquals(Set.of(tacticalId), service.getScanList(southwestId).aliasIds());

            AliasAdministrationService.MutationResult aliasListDeleted = service.deleteAliasList(metroListId,
                aliasDeleted.revision(), true);
            assertTrue(service.getScanList(southwestId).aliasIds().isEmpty());
            assertEquals(Set.of(dispatchId), service.getScanList(clevelandId).aliasIds());
            assertTrue(service.getScanList(clevelandId).unmatchedAliasListIds().isEmpty());

            AliasAdministrationService.ScanListMutationResult southwestRefilled = service.updateScanListMemberships(
                southwestId, List.of(dispatchId),
                AliasAdministrationService.MembershipOperation.ADD, service.getScanList(southwestId).editRevision());
            service.deleteScanList(southwestId, service.getScanList(southwestId).editRevision());
            assertEquals(Set.of(clevelandId), service.getAlias(dispatchId).scanListIds());

            ScanListConfiguration stored = scanListStore.loadConfiguration();
            assertEquals(List.of(clevelandId), stored.scanLists().stream().map(ScanList::getId).toList());
            assertTrue(stored.defaultScanList().isDefault());
            assertEquals(Set.of(clevelandId), stored.scanListIdsForAlias(dispatchId));
            assertTrue(stored.scanListIdsForUnmatchedTalkgroups(countyListId).isEmpty());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void createsAliasAndInitialScanListMembershipsInOneCommit() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("atomic-alias-membership-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        CountingConfigurationManager manager = new CountingConfigurationManager(new TestUserPreferences(dataRoot));

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            AliasAdministrationService.MutationResult list = service.createAliasList(
                "County P25", AliasListFamily.P25);
            long defaultScanListId = manager.getScanListModel().defaultScanList().getId();
            AliasAdministrationService.MutationResult retired = service.createAlias(
                alias("Retired", list.aliasListId(), "County P25", 100));
            long retiredAliasId = retired.aliasIds().getFirst();
            AliasAdministrationService.MutationResult retiredDeleted = service.deleteAlias(retiredAliasId, service.getAlias(retiredAliasId).editRevision());
            int commitsBeforeCreate = manager.commitCount();

            AliasAdministrationService.MutationResult created = service.createAlias(
                alias("Dispatch", list.aliasListId(), "County P25", 101), List.of(defaultScanListId));
            long aliasId = created.aliasIds().getFirst();

            assertEquals(commitsBeforeCreate + 1, manager.commitCount());
            assertTrue(aliasId > retiredAliasId);
            assertEquals(Set.of(defaultScanListId), service.getAlias(aliasId).scanListIds());
            assertEquals(Set.of(defaultScanListId),
                new ScanListDatabaseStore(database).loadConfiguration().scanListIdsForAlias(aliasId));
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void newAliasDefaultsInitializeEveryNewMatcherAndExplicitRoutingWins() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("central-defaults-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long defaultScanListId = manager.getScanListModel().defaultScanList().getId();
            AliasAdministrationService.MutationResult list = service.createAliasList(
                "County P25", AliasListFamily.P25);
            assertTrue(service.getAliasListDefaults(list.aliasListId()).defaults().scanListIds().isEmpty());

            BroadcastifyCallConfiguration primary = new BroadcastifyCallConfiguration(BroadcastFormat.MP3);
            primary.setName("Primary");
            commitDestination(manager, primary);
            AliasAdministrationService.MutationResult configured = service.updateAliasListDefaults(
                list.aliasListId(), new AliasListDefaults(
                    new UnmatchedTalkgroupPolicy(true, List.of(route(primary))), Set.of(defaultScanListId)), service.getAliasListDefaults(list.aliasListId()).editRevision());

            Alias talkgroup = alias("Dispatch", list.aliasListId(), "County P25", 101);
            long talkgroupId = service.createAlias(talkgroup).aliasIds().getFirst();
            Alias inherited = service.getAlias(talkgroupId).alias();
            assertTrue(inherited.isRecordable());
            assertEquals(Set.of("Primary"), inherited.getBroadcastChannels().stream()
                .map(BroadcastChannel::getChannelName).collect(java.util.stream.Collectors.toSet()));
            assertEquals(Set.of(defaultScanListId), service.getAlias(talkgroupId).scanListIds());

            Alias range = alias("Range", list.aliasListId(), "County P25", 200);
            range.setMatchIdentifier(new TalkgroupRange(Protocol.APCO25, 200, 210));
            long rangeId = service.createAlias(range).aliasIds().getFirst();
            assertTrue(service.getAlias(rangeId).alias().isRecordable());
            assertEquals(Set.of(defaultScanListId), service.getAlias(rangeId).scanListIds());

            Alias radio = new Alias("Radio");
            radio.setAliasListId(list.aliasListId());
            radio.setAliasListName("County P25");
            radio.setMatchIdentifier(new Radio(Protocol.APCO25, 5001));
            long radioId = service.createAlias(radio).aliasIds().getFirst();
            assertTrue(service.getAlias(radioId).alias().isRecordable());
            assertEquals(Set.of("Primary"), service.getAlias(radioId).alias().getBroadcastChannels().stream()
                .map(BroadcastChannel::getChannelName).collect(java.util.stream.Collectors.toSet()));
            assertEquals(Set.of(defaultScanListId), service.getAlias(radioId).scanListIds());

            Alias explicit = alias("Encrypted", list.aliasListId(), "County P25", 102);
            long explicitId = service.createAlias(explicit, Set.of()).aliasIds().getFirst();
            assertFalse(service.getAlias(explicitId).alias().isRecordable());
            assertTrue(service.getAlias(explicitId).alias().getBroadcastChannels().isEmpty());
            assertTrue(service.getAlias(explicitId).scanListIds().isEmpty());

            service.updateAliasListDefaults(list.aliasListId(),
                new AliasListDefaults(UnmatchedTalkgroupPolicy.DEFAULT, Set.of()), service.getAliasListDefaults(list.aliasListId()).editRevision());
            assertTrue(service.getAlias(talkgroupId).alias().isRecordable());
            assertEquals(Set.of(defaultScanListId), service.getAlias(talkgroupId).scanListIds());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    @Test
    void onlyCanonicalFactoryAliasListsReceiveTheDefaultScanListOnCreation() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("factory-defaults-data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);
        ConfigurationManager manager = new ConfigurationManager(new TestUserPreferences(dataRoot), null,
            new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long defaultScanListId = manager.getScanListModel().defaultScanList().getId();
            AliasAdministrationService.MutationResult custom = service.createAliasList(
                "Default P25 Copy", AliasListFamily.P25);
            assertTrue(service.getAliasListDefaults(custom.aliasListId()).defaults().scanListIds().isEmpty());

            AliasListDefinition factory = manager.getAliasModel().getAliasListDefinition(
                AliasListFamily.P25.getDefaultAliasListName());
            AliasAdministrationService.MutationResult deleted = service.deleteAliasList(factory.getId(),
                custom.revision(), true);
            AliasAdministrationService.MutationResult recreated = service.createAliasList(
                "default p25", AliasListFamily.P25);

            assertEquals(Set.of(defaultScanListId),
                service.getAliasListDefaults(recreated.aliasListId()).defaults().scanListIds());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    private void exerciseService() throws Exception
    {
        Path dataRoot = mTemporaryFolder.resolve("data");
        Path database = SdrTrunkDatabasePath.getDatabasePath(dataRoot);
        SdrTrunkTestDatabase.create(database);

        UserPreferences preferences = new TestUserPreferences(dataRoot);
        ConfigurationManager manager = new ConfigurationManager(preferences, null, new AliasModel(), null);

        try
        {
            manager.init();
            AliasAdministrationService service = AliasAdministrationServiceTestSupport.create(manager);
            long emptyRevision = service.catalog().revision();

            AliasAdministrationService.MutationResult createdList = service.createAliasList(
                "County P25", AliasListFamily.P25);
            long aliasListId = createdList.aliasListId();
            assertNotEquals(AliasListDefinition.UNASSIGNED_ID, aliasListId);
            assertEquals(aliasListId,
                manager.getAliasModel().getAliasListDefinition("County P25").getId());

            service.createAliasList("Current State", AliasListFamily.DMR);
            assertTrue(manager.getAliasModel().getAliasListDefinition("Current State") != null,
                "Creating a list validates current state without rejecting an unrelated change");
            service.deleteAliasList(manager.getAliasModel().getAliasListDefinition("Current State").getId(),
                service.currentRevision(), true);

            AliasAdministrationService.MutationResult first = service.createAlias(
                alias("Dispatch", aliasListId, 101));
            AliasAdministrationService.MutationResult second = service.createAlias(
                alias("Operations", aliasListId, 102));
            long firstAliasId = first.aliasIds().getFirst();
            long secondAliasId = second.aliasIds().getFirst();
            assertNotEquals(Alias.UNASSIGNED_ID, firstAliasId);
            assertNotEquals(Alias.UNASSIGNED_ID, secondAliasId);

            Alias retiredCatchAll = alias("Unknown talkgroups", aliasListId, 1);
            retiredCatchAll.setMatchIdentifier(new TalkgroupRange(Protocol.APCO25, 1, 0xFFFF));
            IllegalArgumentException catchAllFailure = assertThrows(IllegalArgumentException.class,
                () -> service.createAlias(retiredCatchAll));
            assertTrue(catchAllFailure.getMessage().contains("Unmatched Talkgroups"));

            BroadcastifyCallConfiguration primary = new BroadcastifyCallConfiguration(BroadcastFormat.MP3);
            primary.setName("Primary");
            commitDestination(manager, primary);
            BroadcastifyCallConfiguration archive = new BroadcastifyCallConfiguration(BroadcastFormat.MP3);
            archive.setName("Archive");
            commitDestination(manager, archive);

            AliasAdministrationService.MutationResult policyChanged = service.updateUnmatchedTalkgroupPolicy(
                aliasListId, new UnmatchedTalkgroupPolicy(true, List.of(route(primary))), service.getAliasListDefaults(aliasListId).editRevision());
            UnmatchedTalkgroupPolicy livePolicy = manager.getAliasModel()
                .getAliasListDefinition(aliasListId).getUnmatchedTalkgroupPolicy();
            assertTrue(livePolicy.isRecordEnabled());
            assertEquals(List.of("Primary"), routeNames(livePolicy));
            assertEquals(livePolicy, service.catalog().aliasLists().stream()
                .filter(definition -> definition.getId() == aliasListId)
                .findFirst().orElseThrow().getUnmatchedTalkgroupPolicy());
            assertThrows(IllegalArgumentException.class, () -> service.updateUnmatchedTalkgroupPolicy(aliasListId,
                new UnmatchedTalkgroupPolicy(false, List.of(route("Missing"))), service.getAliasListDefaults(aliasListId).editRevision()));

            long bulkRevision = service.catalog().revision();
            AliasAdministrationService.MutationResult configured = service.bulkEdit(
                new AliasAdministrationService.BulkEdit(List.of(firstAliasId, secondAliasId), null, null, null,
                    null, AliasAdministrationService.GroupOperation.SET, "Fire Dispatch",
                    AliasAdministrationService.StreamOperation.ADD, List.of(primary.getConfigurationId()), false),
                bulkRevision);
            configured = service.bulkEdit(new AliasAdministrationService.BulkEdit(
                List.of(firstAliasId, secondAliasId), null, null, null, null, null, null,
                AliasAdministrationService.StreamOperation.ADD, List.of(archive.getConfigurationId()), false),
                configured.revision());
            configured = service.bulkEdit(new AliasAdministrationService.BulkEdit(
                List.of(firstAliasId, secondAliasId), null, null, null, null, null, null,
                AliasAdministrationService.StreamOperation.REMOVE, List.of(primary.getConfigurationId()), false),
                configured.revision());

            for(long aliasId: List.of(firstAliasId, secondAliasId))
            {
                Alias liveAlias = service.getAlias(aliasId).alias();
                assertEquals("Fire Dispatch", liveAlias.getGroup());
                assertEquals(List.of("Archive"), liveAlias.getBroadcastChannels().stream()
                    .map(BroadcastChannel::getChannelName).toList());
            }

            configured = service.bulkEdit(new AliasAdministrationService.BulkEdit(
                List.of(firstAliasId, secondAliasId), null, null, null, null,
                AliasAdministrationService.GroupOperation.CLEAR, null,
                AliasAdministrationService.StreamOperation.REPLACE, List.of(primary.getConfigurationId()), false),
                configured.revision());
            configured = service.bulkEdit(new AliasAdministrationService.BulkEdit(
                List.of(firstAliasId, secondAliasId), null, null, null, null, null, null,
                AliasAdministrationService.StreamOperation.CLEAR, null, false), configured.revision());
            assertNull(service.getAlias(firstAliasId).alias().getGroup());
            assertTrue(service.getAlias(firstAliasId).alias().getBroadcastChannels().isEmpty());

            Alias unrelatedEdit = service.getAlias(firstAliasId).alias();
            unrelatedEdit.setDescription("Unrelated edit");
            AliasAdministrationService.MutationResult preserved = service.replaceAlias(firstAliasId, unrelatedEdit, service.getAlias(firstAliasId).editRevision());
            assertEquals("Unrelated edit", service.getAlias(firstAliasId).alias().getDescription());

            Alias invalidReference = service.getAlias(firstAliasId).alias();
            invalidReference.addBroadcastChannel(route("Never configured"));
            assertThrows(IllegalArgumentException.class, () ->
                service.replaceAlias(firstAliasId, invalidReference, service.getAlias(firstAliasId).editRevision()));

            String beforeDesktopEdit = service.getAlias(firstAliasId).editRevision();
            Alias desktopEdited = service.getAlias(firstAliasId).alias();
            desktopEdited.setDescription("Edited on desktop");
            AliasAdministrationService.MutationResult desktopSaved = service.replaceAlias(firstAliasId,
                desktopEdited, beforeDesktopEdit);
            assertNotEquals(beforeDesktopEdit, service.getAlias(firstAliasId).editRevision());
            assertThrows(AliasAdministrationService.StaleEditException.class,
                () -> service.replaceAlias(firstAliasId, alias("Stale overwrite", aliasListId, 101),
                    beforeDesktopEdit));
            assertEquals("Edited on desktop", service.getAlias(firstAliasId).alias().getDescription());

            AliasList liveList = manager.getAliasModel().getAliasList("County P25");
            assertEquals(firstAliasId,
                liveList.getAliases(APCO25Talkgroup.createAny(101)).getFirst().getId());

            AliasDatabaseStore aliasStore = new AliasDatabaseStore(database);
            List<AliasListDefinition> storedDefinitions = aliasStore.loadAliasListDefinitions();
            List<Alias> storedAliases = aliasStore.loadAliases(storedDefinitions);
            assertEquals(AliasListFamily.values().length + 1, storedDefinitions.size());
            AliasListDefinition storedDefinition = storedDefinitions.stream()
                .filter(definition -> definition.getId() == aliasListId)
                .findFirst().orElseThrow();
            assertEquals(aliasListId, storedDefinition.getId());
            assertEquals(livePolicy, storedDefinition.getUnmatchedTalkgroupPolicy());
            assertEquals(2, storedAliases.size());
            assertTrue(storedAliases.stream().anyMatch(alias -> alias.getId() == firstAliasId));
            assertTrue(storedAliases.stream().anyMatch(alias -> alias.getId() == secondAliasId));

            Channel channel = new Channel("County Control");
            channel.setAliasListDefinition(manager.getAliasModel().getAliasListDefinition(aliasListId));
            channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
            long beforeChannelAssignment = service.catalog().revision();
            manager.addChannel(channel);
            assertNotEquals(beforeChannelAssignment, service.catalog().revision());
            AliasAdministrationService.Catalog countedCatalog = service.catalog();
            assertEquals(2, countedCatalog.aliasCounts().get(aliasListId).intValue());
            assertEquals(1, countedCatalog.assignedChannelCounts().get(aliasListId).intValue());
            manager.flushConfiguration();

            long beforeBulk = service.catalog().revision();
            AliasAdministrationService.MutationResult bulk = service.bulkEdit(
                new AliasAdministrationService.BulkEdit(List.of(firstAliasId, secondAliasId), null,
                    0x123456, null, true, null, null, null, null, false), beforeBulk);
            assertNotEquals(beforeBulk, bulk.revision());

            for(long aliasId: List.of(firstAliasId, secondAliasId))
            {
                Alias liveAlias = service.getAlias(aliasId).alias();
                assertEquals(0x123456, liveAlias.getColor());
                assertTrue(liveAlias.isRecordable());
            }

            storedDefinitions = aliasStore.loadAliasListDefinitions();
            storedAliases = aliasStore.loadAliases(storedDefinitions);
            assertTrue(storedAliases.stream().allMatch(Alias::isRecordable));

            AliasAdministrationService.DeleteImpact impact = service.aliasListDeleteImpact(aliasListId);
            assertEquals(2, impact.aliasCount());
            assertEquals(1, impact.channelCount());
            AliasAdministrationService.DeleteImpact boundedImpact =
                service.aliasListDeleteImpact(aliasListId, 1);
            assertEquals(2, boundedImpact.aliasCount());
            assertEquals(1, boundedImpact.channelCount());
            IllegalStateException assigned = assertThrows(IllegalStateException.class,
                () -> service.deleteAliasList(aliasListId, impact.revision(), false));
            assertTrue(assigned.getMessage().contains("Reassign 1 configured channel"));
            assertThrows(IllegalStateException.class,
                () -> service.deleteAliasList(aliasListId, impact.revision(), true));
            assertEquals(2, manager.getAliasModel().getAliases().size());

            AliasListDefinition defaultP25 = manager.getAliasModel().getDefaultAliasListDefinition(
                DecoderType.P25_PHASE1);
            Channel reassigned = manager.getChannelModel().getChannels().getFirst().copyOfPreservingIdentity();
            reassigned.setAliasListDefinition(defaultP25);
            manager.commitAndPublishChannelConfiguration(new ChannelConfigurationSnapshot(List.of(reassigned)),
                Set.of(reassigned.getConfigurationId()), false);
            assertEquals(defaultP25.getId(), manager.getChannelModel().getChannels().getFirst().getAliasListId());

            AliasAdministrationService.MutationResult deleted = service.deleteAliasList(
                aliasListId, service.currentRevision(), true);
            assertEquals(2, deleted.affected());
            assertTrue(manager.getAliasModel().getAliases().isEmpty());
            assertNull(manager.getAliasModel().getAliasListDefinition(aliasListId));
            assertEquals("Default P25", manager.getChannelModel().getChannels().getFirst().getAliasListName());
            assertTrue(liveList.getAliases(APCO25Talkgroup.createAny(101)).isEmpty());

            List<AliasListDefinition> remainingDefinitions = aliasStore.loadAliasListDefinitions();
            assertEquals(AliasListFamily.values().length, remainingDefinitions.size());
            assertTrue(remainingDefinitions.stream().noneMatch(definition -> definition.getId() == aliasListId));
            assertTrue(aliasStore.loadAliases(remainingDefinitions).isEmpty());
            List<Channel> storedChannels = new ConfigurationDatabaseStore(database)
                .load().channels();
            assertEquals(1, storedChannels.size());
            assertEquals("Default P25", storedChannels.getFirst().getAliasListName());
            assertTrue(storedChannels.getFirst().hasRadioResolveId());
        }
        finally
        {
            flushAndUnregister(manager);
        }
    }

    private static void commitDestination(ConfigurationManager manager,
                                          io.github.dsheirer.audio.broadcast.BroadcastConfiguration destination)
    {
        var proposed = new java.util.ArrayList<>(manager.getBroadcastModel().getBroadcastConfigurations());
        proposed.add(destination);
        manager.commitAndPublishStreamingConfiguration(proposed, destination.getConfigurationId());
    }

    private static void flushAndUnregister(ConfigurationManager manager)
    {
        try
        {
            manager.flushConfiguration();
        }
        finally
        {
            manager.quiesceAdministration();
            manager.getChannelProcessingManager().close();
            manager.getBroadcastModel().close();
            manager.close();
            manager.getRadioReferenceDirectoryService().close();
        }
    }

    private static Alias alias(String name, long aliasListId, int talkgroup)
    {
        return alias(name, aliasListId, "County P25", talkgroup);
    }

    private static Alias alias(String name, long aliasListId, String aliasListName, int talkgroup)
    {
        Alias alias = new Alias(name);
        alias.setAliasListId(aliasListId);
        alias.setAliasListName(aliasListName);
        alias.setMatchIdentifier(new Talkgroup(Protocol.APCO25, talkgroup));
        return alias;
    }

    private static Alias toneAlias(String name, long aliasListId, int duration)
    {
        Alias alias = alias(name, aliasListId, 1);
        alias.setMatchIdentifier(new TonesID(new ToneSequence(List.of(new Tone(AmbeTone.DTMF_1, duration)))));
        return alias;
    }

    private static class TestUserPreferences extends UserPreferences
    {
        private final DirectoryPreference mDirectoryPreference;

        private TestUserPreferences(Path dataRoot)
        {
            mDirectoryPreference = new DirectoryPreference(preferenceType -> {})
            {
                @Override
                public Path getDirectoryApplicationRoot()
                {
                    return dataRoot;
                }
            };
        }

        @Override
        public DirectoryPreference getDirectoryPreference()
        {
            return mDirectoryPreference;
        }
    }

    private static final class CountingConfigurationManager extends ConfigurationManager
    {
        private final AtomicInteger mCommitCount = new AtomicInteger();

        private CountingConfigurationManager(UserPreferences preferences)
        {
            super(preferences, null, new AliasModel(), null);
        }

        @Override
        protected AliasConfigurationSnapshot commitAliasConfiguration(AliasConfigurationSnapshot proposed,
            AliasConfigurationPublication publication)
        {
            mCommitCount.incrementAndGet();
            return super.commitAliasConfiguration(proposed, publication);
        }

        private int commitCount()
        {
            return mCommitCount.get();
        }
    }
}
