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

package io.github.dsheirer.database.alias;

import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasListDefinition;
import io.github.dsheirer.alias.AliasListFamily;
import io.github.dsheirer.alias.AliasMatchRegistry;
import io.github.dsheirer.alias.NewAliasBehavior;
import io.github.dsheirer.alias.UnmatchedTalkgroupPolicy;
import io.github.dsheirer.alias.id.AliasID;
import io.github.dsheirer.alias.id.AliasIDType;
import io.github.dsheirer.alias.id.broadcast.BroadcastChannel;
import io.github.dsheirer.alias.id.dcs.Dcs;
import io.github.dsheirer.alias.id.esn.Esn;
import io.github.dsheirer.alias.id.radio.Radio;
import io.github.dsheirer.alias.id.radio.RadioRange;
import io.github.dsheirer.alias.id.radio.P25Subscriber;
import io.github.dsheirer.alias.id.status.UnitStatusID;
import io.github.dsheirer.alias.id.status.UserStatusID;
import io.github.dsheirer.alias.id.talkgroup.StreamAsTalkgroup;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.alias.id.talkgroup.TalkgroupRange;
import io.github.dsheirer.alias.id.tone.TonesID;
import io.github.dsheirer.database.SdrTrunkDatabase;
import io.github.dsheirer.identifier.tone.AmbeTone;
import io.github.dsheirer.identifier.tone.Tone;
import io.github.dsheirer.identifier.tone.ToneSequence;
import io.github.dsheirer.module.decode.dcs.DCSCode;
import io.github.dsheirer.protocol.Protocol;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * SQLite persistence for alias-list definitions and their aliases.
 *
 * <p>Alias schema v6 gives both lists and aliases durable identities. Each alias row contains exactly one operational
 * matcher. Recording and streaming routes remain behavior attached to that matcher. A list-level unmatched
 * talkgroup policy carries actions only and is never represented as an alias or match identifier.</p>
 */
public class AliasDatabaseStore
{
    private final Path mDatabasePath;

    public AliasDatabaseStore(Path databasePath)
    {
        mDatabasePath = databasePath;
    }

    public Path getDatabasePath()
    {
        return mDatabasePath;
    }

    /**
     * Loads all durable alias-list definitions.
     */
    public List<AliasListDefinition> loadAliasListDefinitions() throws IOException, SQLException
    {
        try(Connection connection = SdrTrunkDatabase.open(mDatabasePath))
        {
            return loadAliasListDefinitions(connection);
        }
    }

    /**
     * Loads aliases and attaches them to the supplied definition instances.
     */
    public List<Alias> loadAliases(List<AliasListDefinition> definitions) throws IOException, SQLException
    {
        try(Connection connection = SdrTrunkDatabase.open(mDatabasePath))
        {
            return loadAliases(connection, definitions);
        }
    }

    /**
     * Saves a complete alias/list snapshot using a caller-owned transaction. This overload exists so import workflows
     * can commit aliases, list definitions, channels, and streams atomically.
     *
     * @param connection open connection with auto-commit disabled
     */
    public void replaceAliases(Connection connection, List<Alias> aliases, List<AliasListDefinition> definitions)
        throws SQLException
    {
        if(connection == null || connection.getAutoCommit())
        {
            throw new IllegalArgumentException("Alias snapshot writes require a caller-owned transaction");
        }

        List<Alias> safeAliases = aliases != null ? aliases : List.of();
        List<AliasListDefinition> safeDefinitions = definitions != null ? new ArrayList<>(definitions) :
            new ArrayList<>();
        validateSnapshot(safeAliases, safeDefinitions);
        Map<Long,MatcherSignature> previousMatchers = loadAliasMatcherSignatures(connection);
        boolean separated = hasActivityIdentity(connection);
        Map<Long,ActivityIdentity> activityIdentities = separated ? loadActivityIdentities(connection) : Map.of();
        clearAliasesAndRoutes(connection);
        deleteMissingDefinitions(connection, safeDefinitions);
        saveDefinitions(connection, safeDefinitions);
        attachDefinitions(safeAliases, safeDefinitions);
        saveAliases(connection, safeAliases);
        if(separated)
        {
            Map<Long,MatcherSignature> currentMatchers = loadAliasMatcherSignatures(connection);
            try(PreparedStatement restore = connection.prepareStatement(
                "UPDATE alias SET activity_identity=?, activity_reset_ms=? WHERE id=?"))
            {
                for(var entry: activityIdentities.entrySet())
                {
                    if(Objects.equals(previousMatchers.get(entry.getKey()), currentMatchers.get(entry.getKey())))
                    {
                        restore.setString(1, entry.getValue().identity());
                        if(entry.getValue().resetMs() == null) restore.setNull(2, java.sql.Types.BIGINT);
                        else restore.setLong(2, entry.getValue().resetMs());
                        restore.setLong(3, entry.getKey());
                        restore.addBatch();
                    }
                }
                restore.executeBatch();
            }
        }
        else synchronizeAliasActivitySummaries(connection, previousMatchers);
    }

    /**
     * Persists an authoritative complete snapshot while retaining unchanged rows and dependent identities. Missing
     * owners are deletions, just as in replaceAliases; this is not a partial-update API. The caller owns the atomic
     * transaction and reads the canonical committed configuration back before publishing it.
     */
    public void synchronizeAliases(Connection connection, List<Alias> aliases,
                                   List<AliasListDefinition> definitions) throws SQLException
    {
        if(connection == null || connection.getAutoCommit())
        {
            throw new IllegalArgumentException("Alias snapshot writes require a caller-owned transaction");
        }

        List<Alias> desiredAliases = aliases != null ? aliases : List.of();
        List<AliasListDefinition> desiredDefinitions = definitions != null ? definitions : List.of();
        validateSnapshot(desiredAliases, desiredDefinitions);
        List<AliasListDefinition> existingDefinitions = loadAliasListDefinitions(connection);
        Map<Long,AliasListDefinition> definitionsById = new HashMap<>();
        existingDefinitions.forEach(definition -> definitionsById.put(definition.getId(), definition));
        Map<Long,Alias> aliasesById = new HashMap<>();
        loadAliases(connection, existingDefinitions).forEach(alias -> aliasesById.put(alias.getId(), alias));
        Map<Long,MatcherSignature> previousMatchers = loadAliasMatcherSignatures(connection);
        boolean separated = hasActivityIdentity(connection);

        Set<Long> retainedAliasIds = new HashSet<>();
        desiredAliases.forEach(alias -> retainedAliasIds.add(alias.getId()));
        try(PreparedStatement summary = separated ? null : connection.prepareStatement(
                "DELETE FROM alias_activity_summary WHERE alias_id=?");
            PreparedStatement alias = connection.prepareStatement("DELETE FROM alias WHERE id=?"))
        {
            for(long id: aliasesById.keySet())
            {
                if(!retainedAliasIds.contains(id))
                {
                    //The summary's deferred NO ACTION reference is intentionally not an ON DELETE cascade.
                    if(summary != null)
                    {
                        summary.setLong(1, id);
                        summary.addBatch();
                    }
                    alias.setLong(1, id);
                    alias.addBatch();
                }
            }
            if(summary != null) summary.executeBatch();
            alias.executeBatch();
        }

        Map<Long,AliasListDefinition> desiredDefinitionsById = new HashMap<>();
        desiredDefinitions.forEach(definition -> desiredDefinitionsById.put(definition.getId(), definition));
        try(PreparedStatement rename = connection.prepareStatement("UPDATE alias_list SET name=? WHERE id=?"))
        {
            for(AliasListDefinition existing: existingDefinitions)
            {
                AliasListDefinition desired = desiredDefinitionsById.get(existing.getId());
                if(desired == null || !Objects.equals(existing.getName(), desired.getName()))
                {
                    //Free names before insertion/rename without deleting a still-referenced list parent.
                    rename.setString(1, "VCE pending " + UUID.randomUUID());
                    rename.setLong(2, existing.getId());
                    rename.executeUpdate();
                }
            }
        }
        for(AliasListDefinition definition: desiredDefinitions)
        {
            AliasListDefinition existing = definitionsById.get(definition.getId());
            if(existing == null || !sameDefinitionFields(existing, definition))
            {
                saveDefinition(connection, definition);
            }
        }
        attachDefinitions(desiredAliases, desiredDefinitions);

        for(Alias alias: desiredAliases)
        {
            Alias existing = aliasesById.get(alias.getId());
            if(existing == null)
            {
                saveAliases(connection, List.of(alias));
            }
            else
            {
                boolean matcherChanged = !Objects.equals(matcherData(existing), matcherData(alias)) ||
                    !Objects.equals(subscriberIdentity(existing), subscriberIdentity(alias));
                if(!aliasFields(existing).equals(aliasFields(alias)))
                {
                    updateAlias(connection, alias);
                }
                if(!Objects.equals(subscriberIdentity(existing), subscriberIdentity(alias)))
                {
                    synchronizeSubscriberIdentity(connection, alias);
                }
                if(separated && matcherChanged)
                {
                    try(PreparedStatement reset = connection.prepareStatement(
                        "UPDATE alias SET activity_identity=?, activity_reset_ms=? WHERE id=?"))
                    {
                        reset.setString(1, UUID.randomUUID().toString());
                        reset.setLong(2, Math.max(1L, System.currentTimeMillis()));
                        reset.setLong(3, alias.getId());
                        reset.executeUpdate();
                    }
                }
            }
        }

        //Move summary ownership before an old list's cascading deletion can remove retained history.
        if(!separated) synchronizeAliasActivitySummaries(connection, previousMatchers);
        //An Alias may move out of a removed list. Apply that move before its old parent is deleted.
        deleteMissingDefinitions(connection, desiredDefinitions);
        Map<Long,Set<String>> aliasRoutes = new HashMap<>();
        desiredAliases.forEach(alias -> aliasRoutes.put(alias.getId(), destinationIds(alias.getBroadcastChannels())));
        synchronizeStreamRoutes(connection, "alias_broadcast_channel", "alias_id", aliasRoutes);
        Map<Long,Set<String>> unmatchedRoutes = new HashMap<>();
        Map<Long,Set<String>> newAliasRoutes = new HashMap<>();
        desiredDefinitions.forEach(definition ->
        {
            unmatchedRoutes.put(definition.getId(),
                destinationIds(definition.getUnmatchedTalkgroupPolicy().getStreamDestinations()));
            newAliasRoutes.put(definition.getId(),
                destinationIds(definition.getNewAliasBehavior().getStreamDestinations()));
        });
        synchronizeStreamRoutes(connection, "alias_list_unmatched_talkgroup_stream", "alias_list_id",
            unmatchedRoutes);
        synchronizeStreamRoutes(connection, "alias_list_new_alias_stream", "alias_list_id", newAliasRoutes);
    }

    private static boolean sameDefinitionFields(AliasListDefinition first, AliasListDefinition second)
    {
        return Objects.equals(first.getName(), second.getName()) && first.getFamily() == second.getFamily() &&
            first.getUnmatchedTalkgroupPolicy().isRecordEnabled() ==
                second.getUnmatchedTalkgroupPolicy().isRecordEnabled() &&
            first.getNewAliasBehavior().isRecordEnabled() == second.getNewAliasBehavior().isRecordEnabled();
    }

    private AliasFields aliasFields(Alias alias) throws SQLException
    {
        StreamAsTalkgroup streamAsTalkgroup = alias.getStreamTalkgroupAlias();
        return new AliasFields(alias.getAliasListId(), alias.getName(), alias.getDescription(), alias.getGroup(),
            alias.getColor(), alias.getIconName(), streamAsTalkgroup != null ? streamAsTalkgroup.getValue() : null,
            alias.isRecordable(), alias.isRecordMbe(), alias.isTranscribeRecordings(), matcherData(alias));
    }

    private static SubscriberIdentity subscriberIdentity(Alias alias)
    {
        return alias.getMatchIdentifier() instanceof P25Subscriber subscriber ?
            new SubscriberIdentity(subscriber.getHomeWacn(), subscriber.getHomeSystemId(),
                subscriber.getSubscriberId()) : null;
    }

    private void updateAlias(Connection connection, Alias alias) throws SQLException
    {
        boolean options = supportsAliasRecordingOptions(connection);
        String sql = "UPDATE alias SET alias_list_id=?, name=?, description=?, group_name=?, color=?, icon_name=?, " +
            "stream_as_talkgroup=?, record_enabled=?, matcher_type=?, protocol=?, value=?, min_value=?, " +
            "max_value=?, text_value=?, numeric_value=?, tone_sequence=?" +
            (options ? ", record_mbe=?, transcribe_recordings=?" : "") + " WHERE id=?";
        try(PreparedStatement statement = connection.prepareStatement(sql))
        {
            bindAlias(statement, alias, 1, options);
            statement.setLong(options ? 19 : 17, alias.getId());
            statement.executeUpdate();
        }
    }

    private static boolean supportsAliasRecordingOptions(Connection connection) throws SQLException
    {
        try(var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA table_info(alias)"))
        {
            while(rows.next()) if("record_mbe".equals(rows.getString("name"))) return true;
        }
        return false;
    }

    private static String aliasRecordingProjection(Connection connection) throws SQLException
    {
        return supportsAliasRecordingOptions(connection) ? "alias.record_mbe, alias.transcribe_recordings" :
            "0 AS record_mbe, 1 AS transcribe_recordings";
    }

    private void synchronizeSubscriberIdentity(Connection connection, Alias alias) throws SQLException
    {
        try(PreparedStatement delete = connection.prepareStatement(
            "DELETE FROM alias_p25_subscriber_identity WHERE alias_id=?"))
        {
            delete.setLong(1, alias.getId());
            delete.executeUpdate();
        }
        if(alias.getMatchIdentifier() instanceof P25Subscriber subscriber)
        {
            insertSubscriberIdentity(connection, alias.getId(), subscriber);
        }
    }

    private static Set<String> destinationIds(Iterable<BroadcastChannel> destinations)
    {
        Set<String> ids = new LinkedHashSet<>();
        destinations.forEach(destination -> ids.add(destination.getConfigurationId()));
        return ids;
    }

    /** Table/column names are internal constants; route identity belongs to each unchanged owner/destination edge. */
    private static void synchronizeStreamRoutes(Connection connection, String table, String ownerColumn,
                                                Map<Long,Set<String>> desired) throws SQLException
    {
        Map<Long,Set<String>> existing = new HashMap<>();
        try(Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery(
                "SELECT " + ownerColumn + ",broadcast_configuration_id FROM " + table))
        {
            while(rows.next())
            {
                existing.computeIfAbsent(rows.getLong(1), ignored -> new HashSet<>()).add(rows.getString(2));
            }
        }
        try(PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table + " WHERE " +
                ownerColumn + "=? AND broadcast_configuration_id=?");
            PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table + "(" + ownerColumn +
                ",broadcast_configuration_id) VALUES (?,?)"))
        {
            for(Map.Entry<Long,Set<String>> entry: existing.entrySet())
            {
                for(String destination: entry.getValue())
                {
                    if(!desired.getOrDefault(entry.getKey(), Set.of()).contains(destination))
                    {
                        delete.setLong(1, entry.getKey());
                        delete.setString(2, destination);
                        delete.addBatch();
                    }
                }
            }
            for(Map.Entry<Long,Set<String>> entry: desired.entrySet())
            {
                for(String destination: entry.getValue())
                {
                    if(!existing.getOrDefault(entry.getKey(), Set.of()).contains(destination))
                    {
                        insert.setLong(1, entry.getKey());
                        insert.setString(2, destination);
                        insert.addBatch();
                    }
                }
            }
            delete.executeBatch();
            insert.executeBatch();
        }
    }

    private record AliasFields(long aliasListId, String name, String description, String group, int color,
                               String icon, Integer streamAsTalkgroup, boolean recordable, boolean recordMbe, boolean transcribeRecordings, MatcherData matcher) {}
    private record SubscriberIdentity(int homeWacn, int homeSystemId, int subscriberId) {}
    private record ActivityIdentity(String identity, Long resetMs) {}

    /** Frozen import stages retain their historical summary contract; current configuration owns no counters. */
    private static boolean hasActivityIdentity(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement(); ResultSet columns =
            statement.executeQuery("PRAGMA table_info(alias)"))
        {
            while(columns.next()) if("activity_identity".equals(columns.getString("name"))) return true;
            return false;
        }
    }

    private static Map<Long,ActivityIdentity> loadActivityIdentities(Connection connection) throws SQLException
    {
        Map<Long,ActivityIdentity> identities = new HashMap<>();
        try(Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
            "SELECT id,activity_identity,activity_reset_ms FROM alias"))
        {
            while(rows.next())
            {
                long reset = rows.getLong(3);
                Long resetMs = rows.wasNull() ? null : reset;
                identities.put(rows.getLong(1), new ActivityIdentity(rows.getString(2), resetMs));
            }
        }
        return identities;
    }

    private void clearAliasesAndRoutes(Connection connection) throws SQLException
    {
        try(Statement statement = connection.createStatement())
        {
            statement.executeUpdate("DELETE FROM alias");
            statement.executeUpdate("DELETE FROM alias_list_unmatched_talkgroup_stream");
            statement.executeUpdate("DELETE FROM alias_list_new_alias_stream");
        }
    }

    /**
     * Captures only matcher identity before the snapshot-style alias rewrite.  The format-20 summary foreign key is
     * deferred, so rows with the same durable alias ID survive the delete/reinsert transaction.  Presentation,
     * routing, and import-field changes preserve counters; changing the identity that an alias matches resets it.
     */
    private static Map<Long,MatcherSignature> loadAliasMatcherSignatures(Connection connection) throws SQLException
    {
        Map<Long,MatcherSignature> signatures = new HashMap<>();
        boolean canonicalP25Aliases = supportsP25SubscriberAliases(connection);
        String sql = """
            SELECT alias.id, alias.matcher_type, alias.protocol, alias.value, alias.min_value, alias.max_value,
                  alias.text_value, alias.numeric_value, alias.tone_sequence, %s
            FROM alias
            %s
            ORDER BY alias.id
            """.formatted(p25SubscriberProjection(canonicalP25Aliases),
            p25SubscriberJoins(canonicalP25Aliases));
        try(PreparedStatement statement = connection.prepareStatement(sql);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                signatures.put(resultSet.getLong("id"), matcherSignature(resultSet));
            }
        }
        return signatures;
    }

    private static void synchronizeAliasActivitySummaries(Connection connection,
                                                            Map<Long,MatcherSignature> previousMatchers)
        throws SQLException
    {
        try(PreparedStatement delete = connection.prepareStatement("""
            DELETE FROM alias_activity_summary
            WHERE NOT EXISTS (SELECT 1 FROM alias WHERE alias.id = alias_activity_summary.alias_id)
            """))
        {
            delete.executeUpdate();
        }

        List<SummarySeed> seeds = new ArrayList<>();
        List<SummarySeed> resets = new ArrayList<>();
        List<SummarySeed> metadataChanges = new ArrayList<>();
        boolean canonicalP25Aliases = supportsP25SubscriberAliases(connection);
        String sql = """
            SELECT alias.id, alias.alias_list_id, alias.matcher_type, alias.protocol, alias.value,
                alias.min_value, alias.max_value, alias.text_value, alias.numeric_value, alias.tone_sequence, %s,
                summary.alias_id AS summary_alias_id, summary.alias_list_id AS summary_alias_list_id,
                summary.protocol_code AS summary_protocol_code
            FROM alias
            %s
            LEFT JOIN alias_activity_summary summary ON summary.alias_id = alias.id
            ORDER BY alias.id
            """.formatted(p25SubscriberProjection(canonicalP25Aliases),
            p25SubscriberJoins(canonicalP25Aliases));
        try(PreparedStatement statement = connection.prepareStatement(sql);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long aliasId = resultSet.getLong("id");
                long aliasListId = resultSet.getLong("alias_list_id");
                MatcherSignature current = matcherSignature(resultSet);
                int protocolCode = current.activityProtocolCode();
                SummarySeed seed = new SummarySeed(aliasId, aliasListId, protocolCode);
                Long summaryAliasId = nullableLong(resultSet, "summary_alias_id");

                if(summaryAliasId == null)
                {
                    seeds.add(seed);
                }
                else if(previousMatchers.containsKey(aliasId) &&
                    !current.equals(previousMatchers.get(aliasId)))
                {
                    resets.add(seed);
                }
                else
                {
                    long storedAliasListId = resultSet.getLong("summary_alias_list_id");
                    int storedProtocolCode = resultSet.getInt("summary_protocol_code");
                    if(storedAliasListId != aliasListId || storedProtocolCode != protocolCode)
                    {
                        metadataChanges.add(seed);
                    }
                }
            }
        }

        long updatedAt = Math.max(1L, System.currentTimeMillis());
        try(PreparedStatement insert = connection.prepareStatement("""
            INSERT INTO alias_activity_summary(
                alias_id, alias_list_id, protocol_code, metrics_state, updated_at_ms, last_reset_ms
            ) VALUES (?, ?, ?, ?, ?, ?)
            """))
        {
            for(SummarySeed seed: seeds)
            {
                bindSummaryIdentity(insert, seed, updatedAt);
                insert.addBatch();
            }
            insert.executeBatch();
        }

        try(PreparedStatement reset = connection.prepareStatement("""
            UPDATE alias_activity_summary
            SET alias_list_id = ?, protocol_code = ?, metrics_state = ?,
                logical_call_count = NULL, recorded_logical_call_count = NULL,
                stream_submitted_logical_call_count = NULL, encrypted_logical_call_count = NULL,
                grant_observation_count = NULL, join_observation_count = NULL,
                emergency_observation_count = NULL, register_observation_count = NULL,
                logout_observation_count = NULL, denial_observation_count = NULL,
                data_observation_count = NULL, other_signaling_observation_count = NULL,
                signaling_observation_count = NULL,
                first_evidence_ms = NULL, last_evidence_ms = NULL, updated_at_ms = ?, last_reset_ms = ?
            WHERE alias_id = ?
            """))
        {
            for(SummarySeed seed: resets)
            {
                reset.setLong(1, seed.aliasListId());
                reset.setInt(2, seed.protocolCode());
                reset.setString(3, seed.initialState());
                reset.setLong(4, updatedAt);
                reset.setLong(5, updatedAt);
                reset.setLong(6, seed.aliasId());
                reset.addBatch();
            }
            reset.executeBatch();
        }

        try(PreparedStatement update = connection.prepareStatement("""
            UPDATE alias_activity_summary
            SET alias_list_id = ?, protocol_code = ?, updated_at_ms = ?
            WHERE alias_id = ?
            """))
        {
            for(SummarySeed seed: metadataChanges)
            {
                update.setLong(1, seed.aliasListId());
                update.setInt(2, seed.protocolCode());
                update.setLong(3, updatedAt);
                update.setLong(4, seed.aliasId());
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    private static void bindSummaryIdentity(PreparedStatement statement, SummarySeed seed, long updatedAt)
        throws SQLException
    {
        statement.setLong(1, seed.aliasId());
        statement.setLong(2, seed.aliasListId());
        statement.setInt(3, seed.protocolCode());
        statement.setString(4, seed.initialState());
        statement.setLong(5, updatedAt);
        statement.setLong(6, updatedAt);
    }

    private static MatcherSignature matcherSignature(ResultSet resultSet) throws SQLException
    {
        return new MatcherSignature(resultSet.getString("matcher_type"),
            protocolFamilyCode(resultSet.getString("protocol")), getInteger(resultSet, "value"),
            getInteger(resultSet, "min_value"), getInteger(resultSet, "max_value"),
            resultSet.getString("text_value"), getInteger(resultSet, "numeric_value"),
            resultSet.getString("tone_sequence"), getInteger(resultSet, "p25_home_wacn"),
            getInteger(resultSet, "p25_home_system_id"), getInteger(resultSet, "p25_subscriber_id"));
    }

    private static int protocolFamilyCode(String protocol)
    {
        return switch(protocol != null ? protocol : "")
        {
            case "APCO25", "APCO25_PHASE2" -> 1;
            case "DMR" -> 3;
            case "NXDN" -> 4;
            case "NBFM" -> 10;
            case "AM" -> 11;
            default -> 0;
        };
    }

    private static Long nullableLong(ResultSet resultSet, String column) throws SQLException
    {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private record MatcherSignature(String matcherType, int protocolCode, Integer value, Integer minimum,
                                    Integer maximum, String textValue, Integer numericValue, String toneSequence,
                                    Integer p25HomeWacn, Integer p25HomeSystemId, Integer p25SubscriberId)
    {
        private int activityProtocolCode()
        {
            return "P25_SUBSCRIBER_IDENTITY".equals(matcherType) ? 1 : protocolCode > 0 &&
                (protocolCode < 10 || "TALKGROUP".equals(matcherType) || "TALKGROUP_RANGE".equals(matcherType)) &&
                ("TALKGROUP".equals(matcherType) ||
                "TALKGROUP_RANGE".equals(matcherType) || "RADIO_ID".equals(matcherType) ||
                "RADIO_ID_RANGE".equals(matcherType)) ? protocolCode : 0;
        }
    }

    private record SummarySeed(long aliasId, long aliasListId, int protocolCode)
    {
        private String initialState()
        {
            return protocolCode > 0 ? "not_collected" : "unsupported";
        }
    }

    private void deleteMissingDefinitions(Connection connection, List<AliasListDefinition> definitions)
        throws SQLException
    {
        Set<Long> retainedIds = definitions.stream()
            .map(AliasListDefinition::getId)
            .filter(id -> id > AliasListDefinition.UNASSIGNED_ID)
            .collect(java.util.stream.Collectors.toSet());
        List<Long> removedIds = new ArrayList<>();
        try(Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT id FROM alias_list"))
        {
            while(rows.next())
            {
                long id = rows.getLong(1);
                if(!retainedIds.contains(id))
                {
                    removedIds.add(id);
                }
            }
        }
        try(PreparedStatement statement = connection.prepareStatement("DELETE FROM alias_list WHERE id=?"))
        {
            for(long id: removedIds)
            {
                statement.setLong(1, id);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    public List<AliasListDefinition> loadAliasListDefinitions(Connection connection) throws SQLException
    {
        List<AliasListDefinition> definitions = new ArrayList<>();
        Map<Long,List<BroadcastChannel>> streamDestinations = loadUnmatchedTalkgroupStreams(connection);
        Map<Long,List<BroadcastChannel>> newAliasStreamDestinations = loadNewAliasStreams(connection);
        Set<Long> loadedDefinitionIds = new HashSet<>();

        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT id, name, family, unmatched_talkgroup_record_enabled, new_alias_record_enabled
            FROM alias_list
            ORDER BY id
            """);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long definitionId = resultSet.getLong("id");
                if(resultSet.wasNull() || definitionId <= AliasListDefinition.UNASSIGNED_ID)
                {
                    throw new SQLException("Persisted alias-list IDs must be greater than zero");
                }
                UnmatchedTalkgroupPolicy policy;
                NewAliasBehavior newAliasBehavior;
                try
                {
                    policy = new UnmatchedTalkgroupPolicy(
                        getBoolean(resultSet, "unmatched_talkgroup_record_enabled"),
                        streamDestinations.getOrDefault(definitionId, List.of()));
                    newAliasBehavior = new NewAliasBehavior(getBoolean(resultSet, "new_alias_record_enabled"),
                        newAliasStreamDestinations.getOrDefault(definitionId, List.of()));
                }
                catch(IllegalArgumentException e)
                {
                    throw new SQLException("Alias list [" + definitionId +
                        "] has an invalid unmatched talkgroup policy", e);
                }

                AliasListDefinition definition = new AliasListDefinition(resultSet.getString("name"),
                    requireEnum(AliasListFamily.class, resultSet.getString("family"), "alias_list.family"), policy,
                    newAliasBehavior);
                definition.setId(definitionId);
                definitions.add(definition);
                loadedDefinitionIds.add(definitionId);
            }
        }

        for(Long aliasListId: streamDestinations.keySet())
        {
            if(!loadedDefinitionIds.contains(aliasListId))
            {
                throw new SQLException("Unmatched talkgroup stream route references unknown alias_list_id [" +
                    aliasListId + "]");
            }
        }
        for(Long aliasListId: newAliasStreamDestinations.keySet())
        {
            if(!loadedDefinitionIds.contains(aliasListId))
            {
                throw new SQLException("New Alias stream route references unknown alias_list_id [" +
                    aliasListId + "]");
            }
        }

        validateSnapshot(List.of(), definitions);
        return definitions;
    }

    public List<Alias> loadAliases(Connection connection, List<AliasListDefinition> definitions) throws SQLException
    {
        Map<Long,AliasListDefinition> definitionsById = new HashMap<>();
        if(definitions != null)
        {
            for(AliasListDefinition definition: definitions)
            {
                if(definition != null && definition.getId() != AliasListDefinition.UNASSIGNED_ID)
                {
                    definitionsById.put(definition.getId(), definition);
                }
            }
        }

        Map<Long,Alias> aliases = new LinkedHashMap<>();
        boolean canonicalP25Aliases = supportsP25SubscriberAliases(connection);
        String sql = """
            SELECT alias.id, alias.alias_list_id, alias.name, alias.description,
                   alias.group_name, alias.color, alias.icon_name, alias.stream_as_talkgroup,
                   alias.record_enabled, %s,
                   alias.matcher_type, alias.protocol, alias.value,
                   alias.min_value, alias.max_value, alias.text_value,
                   alias.numeric_value, alias.tone_sequence, %s
            FROM alias
            %s
            ORDER BY alias.id
            """.formatted(aliasRecordingProjection(connection), p25SubscriberProjection(canonicalP25Aliases),
            p25SubscriberJoins(canonicalP25Aliases));
        try(PreparedStatement statement = connection.prepareStatement(sql);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long aliasId = resultSet.getLong("id");
                if(resultSet.wasNull() || aliasId <= Alias.UNASSIGNED_ID)
                {
                    throw new SQLException("Persisted alias IDs must be greater than zero");
                }
                Alias alias = new Alias(resultSet.getString("name"));
                alias.setId(aliasId);
                alias.setDescription(resultSet.getString("description"));
                alias.setGroup(resultSet.getString("group_name"));
                alias.setColor(resultSet.getInt("color"));
                alias.setIconName(resultSet.getString("icon_name"));

                Long aliasListId = getLong(resultSet, "alias_list_id");
                if(aliasListId == null)
                {
                    throw new SQLException("Alias row [" + aliasId + "] has no alias_list_id");
                }
                AliasListDefinition definition = definitionsById.get(aliasListId);
                if(definition == null)
                {
                    throw new SQLException("Alias row [" + aliasId + "] references unknown alias_list_id [" +
                        aliasListId + "]");
                }
                alias.setAliasListDefinition(definition);

                Integer streamTalkgroup = getInteger(resultSet, "stream_as_talkgroup");
                if(streamTalkgroup != null)
                {
                    alias.setStreamTalkgroupAlias(new StreamAsTalkgroup(streamTalkgroup));
                }

                AliasID matcher = toMatcher(resultSet);
                if(matcher != null)
                {
                    alias.setMatchIdentifier(matcher);
                }
                alias.setRecordable(getBoolean(resultSet, "record_enabled"));
                alias.setRecordMbe(getBoolean(resultSet, "record_mbe"));
                alias.setTranscribeRecordings(getBoolean(resultSet, "transcribe_recordings"));
                aliases.put(aliasId, alias);
            }

            Map<Long,List<BroadcastChannel>> broadcastChannels =
                loadBroadcastChannels(connection, aliases.keySet());

            for(Map.Entry<Long,Alias> entry: aliases.entrySet())
            {
                Alias alias = entry.getValue();

                for(BroadcastChannel broadcastChannel:
                    broadcastChannels.getOrDefault(entry.getKey(), List.of()))
                {
                    alias.addBroadcastChannel(broadcastChannel);
                }
            }
        }

        List<Alias> loaded = new ArrayList<>(aliases.values());
        validateSnapshot(loaded, definitions != null ? definitions : List.of());
        return loaded;
    }

    /** Historical migration stages do not contain the format-21 canonical Alias association yet. */
    private static boolean supportsP25SubscriberAliases(Connection connection) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT count(*)
            FROM sqlite_schema
            WHERE type='table' AND name IN ('alias_p25_subscriber_identity', 'p25_subscriber_identity')
            """); ResultSet resultSet = statement.executeQuery())
        {
            return resultSet.next() && resultSet.getInt(1) == 2;
        }
    }

    private static String p25SubscriberProjection(boolean supported)
    {
        return supported ? """
            subscriber.home_wacn AS p25_home_wacn,
            subscriber.home_system_id AS p25_home_system_id,
            subscriber.subscriber_id AS p25_subscriber_id
            """.strip() : """
            NULL AS p25_home_wacn,
            NULL AS p25_home_system_id,
            NULL AS p25_subscriber_id
            """.strip();
    }

    private static String p25SubscriberJoins(boolean supported)
    {
        return supported ? """
            LEFT JOIN alias_p25_subscriber_identity subscriber_alias ON subscriber_alias.alias_id=alias.id
            LEFT JOIN p25_subscriber_identity subscriber
              ON subscriber.id=subscriber_alias.p25_subscriber_identity_id
            """.strip() : "";
    }

    private void validateSnapshot(List<Alias> aliases, List<AliasListDefinition> definitions) throws SQLException
    {
        Set<Long> definitionIds = new HashSet<>();
        Set<String> definitionNames = new HashSet<>();
        Set<AliasListDefinition> definitionInstances = Collections.newSetFromMap(new IdentityHashMap<>());

        for(AliasListDefinition definition: definitions)
        {
            if(definition == null || definition.getName() == null || definition.getName().isBlank())
            {
                throw new SQLException("Alias-list definitions must have a name");
            }
            definitionInstances.add(definition);
            if(definition.getId() != AliasListDefinition.UNASSIGNED_ID && !definitionIds.add(definition.getId()))
            {
                throw new SQLException("Duplicate alias-list id [" + definition.getId() + "]");
            }
            if(!definitionNames.add(normalize(definition.getName())))
            {
                throw new SQLException("Duplicate alias-list name [" + definition.getName() + "]");
            }
            if(definition.getFamily() == null)
            {
                throw new SQLException("Alias list [" + definition.getName() +
                    "] must declare a protocol family");
            }
            UnmatchedTalkgroupPolicy policy = definition.getUnmatchedTalkgroupPolicy();
            if(policy == null)
            {
                throw new SQLException("Alias list [" + definition.getName() +
                    "] has an invalid unmatched talkgroup policy");
            }
            NewAliasBehavior newAliasBehavior = definition.getNewAliasBehavior();
            if(newAliasBehavior == null)
            {
                throw new SQLException("Alias list [" + definition.getName() +
                    "] has an invalid New Alias behavior");
            }
            Set<String> newAliasStreams = new HashSet<>();
            for(BroadcastChannel destination: newAliasBehavior.getStreamDestinations())
            {
                if(destination == null || !destination.isValid() ||
                    !newAliasStreams.add(destination.getConfigurationId()))
                {
                    throw new SQLException("Alias list [" + definition.getName() +
                        "] has invalid New Alias stream destinations");
                }
            }
            Set<String> streamDestinations = new HashSet<>();
            for(BroadcastChannel destination: policy.getStreamDestinations())
            {
                if(destination == null || !destination.isValid() ||
                    !streamDestinations.add(destination.getConfigurationId()))
                {
                    throw new SQLException("Alias list [" + definition.getName() +
                        "] has invalid unmatched talkgroup stream destinations");
                }
            }
        }

        Set<Long> aliasIds = new HashSet<>();
        Map<Long,AliasListDefinition> definitionsById = new HashMap<>();
        for(AliasListDefinition definition: definitions)
        {
            if(definition.getId() != AliasListDefinition.UNASSIGNED_ID)
            {
                definitionsById.put(definition.getId(), definition);
            }
        }

        for(Alias alias: aliases)
        {
            if(alias == null)
            {
                throw new SQLException("Alias collection contains a null entry");
            }
            if(alias.getId() != Alias.UNASSIGNED_ID && !aliasIds.add(alias.getId()))
            {
                throw new SQLException("Duplicate alias id [" + alias.getId() + "]");
            }

            AliasListDefinition definition = definitionsById.get(alias.getAliasListId());
            if(definition == null && alias.getAliasListId() == Alias.UNASSIGNED_ALIAS_LIST_ID)
            {
                AliasListDefinition attachedDefinition = alias.getAliasListDefinition();
                if(definitionInstances.contains(attachedDefinition))
                {
                    definition = attachedDefinition;
                }
            }
            if(definition == null)
            {
                throw new SQLException("Alias [" + alias.getName() +
                    "] must reference an existing alias-list definition");
            }
            AliasID matcher = alias.getMatchIdentifier();
            if(matcher == null)
            {
                throw new SQLException("Alias [" + alias.getName() + "] must have exactly one match identifier");
            }
            if(!AliasMatchRegistry.isOperational(definition, matcher))
            {
                throw new SQLException("Alias matcher [" + matcher + "] is not valid for alias list [" +
                    definition.getName() + "]");
            }
            for(BroadcastChannel broadcastChannel: alias.getBroadcastChannels())
            {
                if(broadcastChannel == null || !broadcastChannel.isValid())
                {
                    throw new SQLException("Alias [" + alias.getName() +
                        "] contains an invalid broadcast route");
                }
            }
        }
    }

    private void saveDefinitions(Connection connection, List<AliasListDefinition> definitions) throws SQLException
    {
        for(AliasListDefinition definition: definitions)
        {
            saveDefinition(connection, definition);
            insertUnmatchedTalkgroupStreams(connection, definition);
            insertNewAliasStreams(connection, definition);
        }
    }

    private void saveDefinition(Connection connection, AliasListDefinition definition) throws SQLException
    {
        if(definition.getId() == AliasListDefinition.UNASSIGNED_ID)
        {
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO alias_list (
                    name, family, unmatched_talkgroup_record_enabled, new_alias_record_enabled
                ) VALUES (?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS))
            {
                bindDefinition(statement, definition, 1);
                statement.executeUpdate();
                try(ResultSet keys = statement.getGeneratedKeys())
                {
                    if(!keys.next())
                    {
                        throw new SQLException("SQLite did not return an alias-list id");
                    }
                    definition.setId(keys.getLong(1));
                }
            }
        }
        else
        {
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO alias_list (
                    id, name, family, unmatched_talkgroup_record_enabled, new_alias_record_enabled
                ) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    name=excluded.name,
                    family=excluded.family,
                    unmatched_talkgroup_record_enabled=excluded.unmatched_talkgroup_record_enabled,
                    new_alias_record_enabled=excluded.new_alias_record_enabled
                """))
            {
                statement.setLong(1, definition.getId());
                bindDefinition(statement, definition, 2);
                statement.executeUpdate();
            }
        }
    }

    private void bindDefinition(PreparedStatement statement, AliasListDefinition definition, int offset)
        throws SQLException
    {
        statement.setString(offset, definition.getName());
        statement.setString(offset + 1, definition.getFamily().name());
        UnmatchedTalkgroupPolicy policy = definition.getUnmatchedTalkgroupPolicy();
        statement.setInt(offset + 2, policy.isRecordEnabled() ? 1 : 0);
        statement.setInt(offset + 3, definition.getNewAliasBehavior().isRecordEnabled() ? 1 : 0);
    }

    private void insertUnmatchedTalkgroupStreams(Connection connection, AliasListDefinition definition)
        throws SQLException
    {
        for(BroadcastChannel destination: definition.getUnmatchedTalkgroupPolicy().getStreamDestinations())
        {
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO alias_list_unmatched_talkgroup_stream (
                    alias_list_id, broadcast_configuration_id
                )
                VALUES (?, ?)
                """))
            {
                statement.setLong(1, definition.getId());
                statement.setString(2, destination.getConfigurationId());
                statement.executeUpdate();
            }
        }
    }

    private Map<Long,List<BroadcastChannel>> loadUnmatchedTalkgroupStreams(Connection connection) throws SQLException
    {
        Map<Long,List<BroadcastChannel>> destinations = new LinkedHashMap<>();
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT route.alias_list_id, route.broadcast_configuration_id,
                   json_extract(stream.config_json, '$.name') AS channel_name
            FROM alias_list_unmatched_talkgroup_stream route
            JOIN configuration_broadcast_stream stream
              ON stream.configuration_id = route.broadcast_configuration_id
            ORDER BY route.alias_list_id, route.id
            """);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long aliasListId = resultSet.getLong("alias_list_id");
                if(resultSet.wasNull() || aliasListId <= AliasListDefinition.UNASSIGNED_ID)
                {
                    throw new SQLException("Unmatched talkgroup stream route has no valid alias_list_id");
                }

                BroadcastChannel destination = new BroadcastChannel(
                    resultSet.getString("broadcast_configuration_id"), resultSet.getString("channel_name"));
                if(!destination.isValid())
                {
                    throw new SQLException("Unmatched talkgroup stream route for alias list [" + aliasListId +
                        "] must have a valid broadcast configuration ID");
                }
                destinations.computeIfAbsent(aliasListId, ignored -> new ArrayList<>()).add(destination);
            }
        }
        return destinations;
    }

    private void insertNewAliasStreams(Connection connection, AliasListDefinition definition) throws SQLException
    {
        for(BroadcastChannel destination: definition.getNewAliasBehavior().getStreamDestinations())
        {
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO alias_list_new_alias_stream (alias_list_id, broadcast_configuration_id)
                VALUES (?, ?)
                """))
            {
                statement.setLong(1, definition.getId());
                statement.setString(2, destination.getConfigurationId());
                statement.executeUpdate();
            }
        }
    }

    private Map<Long,List<BroadcastChannel>> loadNewAliasStreams(Connection connection) throws SQLException
    {
        Map<Long,List<BroadcastChannel>> destinations = new LinkedHashMap<>();
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT route.alias_list_id, route.broadcast_configuration_id,
                   json_extract(stream.config_json, '$.name') AS channel_name
            FROM alias_list_new_alias_stream route
            JOIN configuration_broadcast_stream stream
              ON stream.configuration_id = route.broadcast_configuration_id
            ORDER BY route.alias_list_id, route.id
            """); ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long aliasListId = resultSet.getLong("alias_list_id");
                if(resultSet.wasNull() || aliasListId <= AliasListDefinition.UNASSIGNED_ID)
                {
                    throw new SQLException("New Alias stream route has no valid alias_list_id");
                }

                BroadcastChannel destination = new BroadcastChannel(
                    resultSet.getString("broadcast_configuration_id"), resultSet.getString("channel_name"));
                if(!destination.isValid())
                {
                    throw new SQLException("New Alias stream route for alias list [" + aliasListId +
                        "] must have a valid broadcast configuration ID");
                }
                destinations.computeIfAbsent(aliasListId, ignored -> new ArrayList<>()).add(destination);
            }
        }
        return destinations;
    }

    private void attachDefinitions(List<Alias> aliases, List<AliasListDefinition> definitions) throws SQLException
    {
        Map<Long,AliasListDefinition> byId = new HashMap<>();
        Set<AliasListDefinition> definitionInstances = Collections.newSetFromMap(new IdentityHashMap<>());
        for(AliasListDefinition definition: definitions)
        {
            byId.put(definition.getId(), definition);
            definitionInstances.add(definition);
        }

        for(Alias alias: aliases)
        {
            AliasListDefinition definition = byId.get(alias.getAliasListId());
            if(definition == null &&
                alias.getAliasListId() == Alias.UNASSIGNED_ALIAS_LIST_ID)
            {
                AliasListDefinition attachedDefinition = alias.getAliasListDefinition();
                if(definitionInstances.contains(attachedDefinition))
                {
                    definition = attachedDefinition;
                }
            }
            if(definition != null)
            {
                alias.setAliasListDefinition(definition);
            }
            else
            {
                throw new SQLException("Alias [" + alias.getName() +
                    "] must reference an existing alias-list definition");
            }
        }
    }

    private void saveAliases(Connection connection, List<Alias> aliases) throws SQLException
    {
        boolean separated = hasActivityIdentity(connection);
        boolean options = supportsAliasRecordingOptions(connection);
        String columns = "alias_list_id,name,description,group_name,color,icon_name,stream_as_talkgroup," +
            "record_enabled,matcher_type,protocol,value,min_value,max_value,text_value,numeric_value,tone_sequence" +
            (options ? ",record_mbe,transcribe_recordings" : "");
        String values = String.join(",", java.util.Collections.nCopies(options ? 18 : 16, "?"));
        long createdAt = Math.max(1L, System.currentTimeMillis());
        for(Alias alias: aliases)
        {
            long aliasId;
            if(alias.getId() == Alias.UNASSIGNED_ID)
            {
                try(PreparedStatement statement = connection.prepareStatement("INSERT INTO alias (" + columns + ") VALUES (" + values + ")", Statement.RETURN_GENERATED_KEYS))
                {
                    bindAlias(statement, alias, 1, options);
                    statement.executeUpdate();
                    try(ResultSet keys = statement.getGeneratedKeys())
                    {
                        if(!keys.next())
                        {
                            throw new SQLException("SQLite did not return an alias id");
                        }
                        aliasId = keys.getLong(1);
                        alias.setId(aliasId);
                    }
                }
            }
            else
            {
                aliasId = alias.getId();
                try(PreparedStatement statement = connection.prepareStatement("INSERT INTO alias (id," + columns + ") VALUES (?," + values + ")"))
                {
                    statement.setLong(1, aliasId);
                    bindAlias(statement, alias, 2, options);
                    statement.executeUpdate();
                }
            }

            insertAliasChildren(connection, aliasId, alias);
            if(separated)
            {
                try(PreparedStatement boundary = connection.prepareStatement(
                    "UPDATE alias SET activity_reset_ms=? WHERE id=? AND activity_reset_ms IS NULL"))
                {
                    boundary.setLong(1, createdAt);
                    boundary.setLong(2, aliasId);
                    boundary.executeUpdate();
                }
            }
        }
    }

    private void bindAlias(PreparedStatement statement, Alias alias, int offset, boolean options) throws SQLException
    {
        MatcherData matcher = matcherData(alias);
        if(alias.getAliasListId() == Alias.UNASSIGNED_ALIAS_LIST_ID)
        {
            throw new SQLException("Alias [" + alias.getName() + "] has no durable alias-list assignment");
        }
        statement.setLong(offset, alias.getAliasListId());
        statement.setString(offset + 1, alias.getName());
        statement.setString(offset + 2, alias.getDescription());
        statement.setString(offset + 3, alias.getGroup());
        statement.setInt(offset + 4, alias.getColor());
        statement.setString(offset + 5, alias.getIconName());

        StreamAsTalkgroup streamAsTalkgroup = alias.getStreamTalkgroupAlias();
        setInteger(statement, offset + 6, streamAsTalkgroup != null ? streamAsTalkgroup.getValue() : null);
        statement.setInt(offset + 7, alias.isRecordable() ? 1 : 0);
        statement.setString(offset + 8, matcher.type());
        statement.setString(offset + 9, matcher.protocol());
        setInteger(statement, offset + 10, matcher.value());
        setInteger(statement, offset + 11, matcher.minimum());
        setInteger(statement, offset + 12, matcher.maximum());
        statement.setString(offset + 13, matcher.textValue());
        setInteger(statement, offset + 14, matcher.numericValue());
        statement.setString(offset + 15, matcher.toneSequence());
        if(options)
        {
            statement.setInt(offset + 16, alias.isRecordMbe() ? 1 : 0);
            statement.setInt(offset + 17, alias.isTranscribeRecordings() ? 1 : 0);
        }
    }

    private MatcherData matcherData(Alias alias) throws SQLException
    {
        AliasID matcher = alias.getMatchIdentifier();
        if(matcher == null)
        {
            throw new SQLException("Alias [" + alias.getName() + "] has no match identifier");
        }

        String protocol = null;
        Integer value = null;
        Integer minimum = null;
        Integer maximum = null;
        String textValue = null;
        Integer numericValue = null;
        String toneSequence = null;

        switch(matcher.getType())
        {
            case P25_SUBSCRIBER_IDENTITY -> {
                //The identity is normalized through alias_p25_subscriber_identity after the owning row is inserted.
            }
            case TALKGROUP -> {
                Talkgroup talkgroup = (Talkgroup)matcher;
                protocol = protocol(talkgroup.getProtocol());
                value = talkgroup.getValue();
            }
            case TALKGROUP_RANGE -> {
                TalkgroupRange range = (TalkgroupRange)matcher;
                protocol = protocol(range.getProtocol());
                minimum = range.getMinTalkgroup();
                maximum = range.getMaxTalkgroup();
            }
            case RADIO_ID -> {
                Radio radio = (Radio)matcher;
                protocol = protocol(radio.getProtocol());
                value = radio.getValue();
            }
            case RADIO_ID_RANGE -> {
                RadioRange range = (RadioRange)matcher;
                protocol = protocol(range.getProtocol());
                minimum = range.getMinRadio();
                maximum = range.getMaxRadio();
            }
            case STATUS -> numericValue = ((UserStatusID)matcher).getStatus();
            case UNIT_STATUS -> numericValue = ((UnitStatusID)matcher).getStatus();
            case TONES -> toneSequence = serializeToneSequence(((TonesID)matcher).getToneSequence());
            case DCS -> {
                DCSCode dcsCode = ((Dcs)matcher).getDCSCode();
                textValue = dcsCode != null ? dcsCode.name() : null;
            }
            case ESN -> textValue = ((Esn)matcher).getEsn();
            default -> throw new SQLException("Unsupported alias matcher type [" + matcher.getType() + "]");
        }

        return new MatcherData(matcher.getType().name(), protocol, value, minimum, maximum,
            textValue, numericValue, toneSequence);
    }

    private AliasID toMatcher(ResultSet resultSet) throws SQLException
    {
        String storedType = resultSet.getString("matcher_type");
        if(storedType == null || storedType.isBlank())
        {
            throw new SQLException("Alias row has no matcher_type");
        }

        Protocol protocol = parseOptionalEnum(Protocol.class, resultSet.getString("protocol"),
            "alias.protocol");
        Integer value = getInteger(resultSet, "value");
        Integer minimum = getInteger(resultSet, "min_value");
        Integer maximum = getInteger(resultSet, "max_value");
        Integer numericValue = getInteger(resultSet, "numeric_value");
        String textValue = resultSet.getString("text_value");
        String toneSequence = resultSet.getString("tone_sequence");
        Integer p25HomeWacn = getInteger(resultSet, "p25_home_wacn");
        Integer p25HomeSystemId = getInteger(resultSet, "p25_home_system_id");
        Integer p25SubscriberId = getInteger(resultSet, "p25_subscriber_id");

        AliasIDType type = requireEnum(AliasIDType.class, storedType, "alias.matcher_type");

        AliasID matcher = switch(type)
        {
            case P25_SUBSCRIBER_IDENTITY -> {
                requireNullPayload(type, protocol, value, minimum, maximum, textValue, numericValue, toneSequence);
                yield new P25Subscriber(requireInteger(p25HomeWacn, "p25_subscriber_identity.home_wacn", type),
                    requireInteger(p25HomeSystemId, "p25_subscriber_identity.home_system_id", type),
                    requireInteger(p25SubscriberId, "p25_subscriber_identity.subscriber_id", type));
            }
            case TALKGROUP -> {
                requireNullPayload(type, minimum, maximum, textValue, numericValue, toneSequence);
                yield new Talkgroup(protocol, requireInteger(value, "alias.value", type));
            }
            case TALKGROUP_RANGE -> {
                requireNullPayload(type, value, textValue, numericValue, toneSequence);
                yield new TalkgroupRange(protocol, requireInteger(minimum, "alias.min_value", type),
                    requireInteger(maximum, "alias.max_value", type));
            }
            case RADIO_ID -> {
                requireNullPayload(type, minimum, maximum, textValue, numericValue, toneSequence);
                yield new Radio(protocol, requireInteger(value, "alias.value", type));
            }
            case RADIO_ID_RANGE -> {
                requireNullPayload(type, value, textValue, numericValue, toneSequence);
                yield new RadioRange(protocol, requireInteger(minimum, "alias.min_value", type),
                    requireInteger(maximum, "alias.max_value", type));
            }
            case STATUS -> {
                requireNullPayload(type, protocol, value, minimum, maximum, textValue, toneSequence);
                UserStatusID status = new UserStatusID();
                status.setStatus(requireInteger(numericValue, "alias.numeric_value", type));
                yield status;
            }
            case UNIT_STATUS -> {
                requireNullPayload(type, protocol, value, minimum, maximum, textValue, toneSequence);
                UnitStatusID status = new UnitStatusID();
                status.setStatus(requireInteger(numericValue, "alias.numeric_value", type));
                yield status;
            }
            case TONES -> {
                requireNullPayload(type, protocol, value, minimum, maximum, textValue, numericValue);
                yield new TonesID(parseToneSequence(toneSequence));
            }
            case DCS -> {
                requireNullPayload(type, protocol, value, minimum, maximum, numericValue, toneSequence);
                Dcs dcs = new Dcs();
                dcs.setDCSCode(parseOptionalEnum(DCSCode.class, textValue, "alias.text_value"));
                yield dcs;
            }
            case ESN -> {
                requireNullPayload(type, protocol, value, minimum, maximum, numericValue, toneSequence);
                Esn esn = new Esn();
                esn.setEsn(textValue);
                yield esn;
            }
            default -> throw new SQLException("Unsupported stored alias matcher type [" + type + "]");
        };

        if(type != AliasIDType.P25_SUBSCRIBER_IDENTITY &&
            (p25HomeWacn != null || p25HomeSystemId != null || p25SubscriberId != null))
        {
            throw new SQLException("Alias matcher [" + type + "] has an unexpected P25 subscriber association");
        }

        return matcher;
    }

    private void insertAliasChildren(Connection connection, long aliasId, Alias alias) throws SQLException
    {
        if(alias.getMatchIdentifier() instanceof P25Subscriber subscriber)
        {
            insertSubscriberIdentity(connection, aliasId, subscriber);
        }

        for(BroadcastChannel broadcastChannel: alias.getBroadcastChannels())
        {
            if(!broadcastChannel.isValid())
            {
                throw new SQLException("Alias [" + alias.getName() + "] contains an invalid broadcast route");
            }
            try(PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO alias_broadcast_channel (alias_id, broadcast_configuration_id)
                VALUES (?, ?)
                """))
            {
                statement.setLong(1, aliasId);
                statement.setString(2, broadcastChannel.getConfigurationId());
                statement.executeUpdate();
            }
        }
    }

    private static void insertSubscriberIdentity(Connection connection, long aliasId, P25Subscriber subscriber)
        throws SQLException
    {
        long subscriberIdentityId = requireP25SubscriberIdentityId(connection, subscriber);
        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO alias_p25_subscriber_identity(alias_id, p25_subscriber_identity_id) VALUES (?, ?)
            """))
        {
            statement.setLong(1, aliasId);
            statement.setLong(2, subscriberIdentityId);
            statement.executeUpdate();
        }
    }

    private static long requireP25SubscriberIdentityId(Connection connection, P25Subscriber subscriber)
        throws SQLException
    {
        if(subscriber == null || !subscriber.isValid())
        {
            throw new SQLException("P25 subscriber alias requires a valid canonical identity");
        }

        //Reuse this configuration dictionary's identity without an INSERT attempt. History owns its own keys.
        try(PreparedStatement select = connection.prepareStatement("""
            SELECT id FROM p25_subscriber_identity WHERE home_wacn=? AND home_system_id=? AND subscriber_id=?
            """))
        {
            select.setInt(1, subscriber.getHomeWacn());
            select.setInt(2, subscriber.getHomeSystemId());
            select.setInt(3, subscriber.getSubscriberId());
            try(ResultSet rows = select.executeQuery())
            {
                if(rows.next())
                {
                    return rows.getLong(1);
                }
            }
        }

        try(PreparedStatement insert = connection.prepareStatement("""
            INSERT INTO p25_subscriber_identity(home_wacn, home_system_id, subscriber_id)
            VALUES (?, ?, ?)
            ON CONFLICT(home_wacn, home_system_id, subscriber_id) DO NOTHING
            """))
        {
            insert.setInt(1, subscriber.getHomeWacn());
            insert.setInt(2, subscriber.getHomeSystemId());
            insert.setInt(3, subscriber.getSubscriberId());
            insert.executeUpdate();
        }

        try(PreparedStatement select = connection.prepareStatement("""
            SELECT id FROM p25_subscriber_identity
            WHERE home_wacn=? AND home_system_id=? AND subscriber_id=?
            """))
        {
            select.setInt(1, subscriber.getHomeWacn());
            select.setInt(2, subscriber.getHomeSystemId());
            select.setInt(3, subscriber.getSubscriberId());
            try(ResultSet resultSet = select.executeQuery())
            {
                if(resultSet.next())
                {
                    return resultSet.getLong(1);
                }
            }
        }

        throw new SQLException("Unable to resolve the canonical P25 subscriber identity");
    }

    private Map<Long,List<BroadcastChannel>> loadBroadcastChannels(Connection connection, Set<Long> aliasIds)
        throws SQLException
    {
        Map<Long,List<BroadcastChannel>> channels = new LinkedHashMap<>();
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT route.alias_id, route.broadcast_configuration_id,
                   json_extract(stream.config_json, '$.name') AS channel_name
            FROM alias_broadcast_channel route
            JOIN configuration_broadcast_stream stream
              ON stream.configuration_id = route.broadcast_configuration_id
            ORDER BY route.alias_id, route.id
            """);
            ResultSet resultSet = statement.executeQuery())
        {
            while(resultSet.next())
            {
                long aliasId = resultSet.getLong("alias_id");
                if(resultSet.wasNull() || aliasId <= Alias.UNASSIGNED_ID || !aliasIds.contains(aliasId))
                {
                    throw new SQLException("Broadcast route references unknown alias_id [" + aliasId + "]");
                }

                BroadcastChannel channel = new BroadcastChannel(
                    resultSet.getString("broadcast_configuration_id"), resultSet.getString("channel_name"));
                if(!channel.isValid())
                {
                    throw new SQLException("Broadcast route for alias [" + aliasId +
                        "] must have a valid broadcast configuration ID");
                }
                channels.computeIfAbsent(aliasId, ignored -> new ArrayList<>())
                    .add(channel);
            }
        }
        return channels;
    }

    private String serializeToneSequence(ToneSequence toneSequence)
    {
        if(toneSequence == null || !toneSequence.hasTones())
        {
            return null;
        }

        StringJoiner joiner = new StringJoiner(",");
        for(Tone tone: toneSequence.getTones())
        {
            joiner.add(tone.getAmbeTone().name() + ':' + tone.getDuration());
        }
        return joiner.toString();
    }

    private ToneSequence parseToneSequence(String value) throws SQLException
    {
        ToneSequence sequence = new ToneSequence();
        if(value == null)
        {
            return sequence;
        }

        if(value.isBlank())
        {
            throw new SQLException("alias.tone_sequence must be NULL or use the canonical TONE:duration format");
        }

        for(String encodedTone: value.split(",", -1))
        {
            String[] parts = encodedTone.split(":", -1);
            if(parts.length != 2)
            {
                throw new SQLException("Malformed alias.tone_sequence entry [" + encodedTone + "]");
            }

            int duration;
            try
            {
                duration = Integer.parseInt(parts[1]);
            }
            catch(NumberFormatException e)
            {
                throw new SQLException("Malformed alias.tone_sequence duration [" + parts[1] + "]", e);
            }

            sequence.addTone(new Tone(requireEnum(AmbeTone.class, parts[0], "alias.tone_sequence"), duration));
        }

        if(!value.equals(serializeToneSequence(sequence)))
        {
            throw new SQLException("alias.tone_sequence is not in canonical TONE:duration form");
        }

        return sequence;
    }

    private static String normalize(String value)
    {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String protocol(Protocol protocol)
    {
        return protocol != null ? protocol.name() : null;
    }

    private static int requireInteger(Integer value, String column, AliasIDType type) throws SQLException
    {
        if(value == null)
        {
            throw new SQLException(column + " is required for alias matcher type [" + type + "]");
        }
        return value;
    }

    private static void requireNullPayload(AliasIDType type, Object... values) throws SQLException
    {
        for(Object value: values)
        {
            if(value != null)
            {
                throw new SQLException("Alias matcher type [" + type + "] contains unused payload");
            }
        }
    }

    private static Integer getInteger(ResultSet resultSet, String column) throws SQLException
    {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Long getLong(ResultSet resultSet, String column) throws SQLException
    {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private static boolean getBoolean(ResultSet resultSet, String column) throws SQLException
    {
        int value = resultSet.getInt(column);
        if(resultSet.wasNull() || (value != 0 && value != 1))
        {
            throw new SQLException(column + " must be stored as integer 0 or 1");
        }
        return value == 1;
    }

    private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException
    {
        if(value != null)
        {
            statement.setInt(index, value);
        }
        else
        {
            statement.setNull(index, Types.INTEGER);
        }
    }

    private static <T extends Enum<T>> T requireEnum(Class<T> enumType, String value, String column)
        throws SQLException
    {
        if(value == null || value.isBlank())
        {
            throw new SQLException(column + " must contain a " + enumType.getSimpleName() + " value");
        }
        try
        {
            return Enum.valueOf(enumType, value);
        }
        catch(IllegalArgumentException e)
        {
            throw new SQLException(column + " contains unknown " + enumType.getSimpleName() +
                " value [" + value + "]", e);
        }
    }

    private static <T extends Enum<T>> T parseOptionalEnum(Class<T> enumType, String value, String column)
        throws SQLException
    {
        return value == null ? null : requireEnum(enumType, value, column);
    }

    private record MatcherData(String type, String protocol, Integer value, Integer minimum,
                               Integer maximum, String textValue, Integer numericValue, String toneSequence)
    {
    }
}
