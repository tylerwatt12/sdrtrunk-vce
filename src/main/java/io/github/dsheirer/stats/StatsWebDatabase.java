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

package io.github.dsheirer.stats;

import static io.github.dsheirer.stats.StatsSqlRows.forEachRow;
import static io.github.dsheirer.stats.StatsSqlRows.queryRows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import io.github.dsheirer.audio.call.CallEncryptionState;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.channel.ChannelAdministrationService;
import io.github.dsheirer.database.SdrTrunkDatabase;
import io.github.dsheirer.database.SdrTrunkDatabasePath;
import io.github.dsheirer.database.settings.ApplicationSettingsStore;
import io.github.dsheirer.module.decode.p25.bandplan.P25BandplanOverrideBand;
import io.github.dsheirer.module.decode.p25.bandplan.P25BandplanOverrideProfile;
import io.github.dsheirer.module.decode.p25.bandplan.P25BandplanOverrideRegistry;
import io.github.dsheirer.module.decode.traffic.TrunkedIdentityDomain;
import io.github.dsheirer.module.decode.traffic.TrunkedIdentityEligibility;
import io.github.dsheirer.module.decode.traffic.RadioSystemIdentityKey;
import io.github.dsheirer.preference.encryption.VoiceEncryptionDisplay;
import io.github.dsheirer.preference.encryption.VoiceEncryptionProtocol;
import io.github.dsheirer.preference.UserPreferences;
import io.github.dsheirer.stats.activity.ReceiverActivityFilterCatalog;
import io.github.dsheirer.stats.activity.ActivityMessageCatalog;
import io.github.dsheirer.stats.activity.ReceiverActivitySchema;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.source.tuner.diagnostic.TunerAllocationContext;
import io.github.dsheirer.source.tuner.diagnostic.TunerAllocationKnownSite;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only, bounded SQLite read models for the embedded Stats Server.
 */
class StatsWebDatabase
{
    private static final Logger mLog = LoggerFactory.getLogger(StatsWebDatabase.class);
    private static final long HOUR_MILLISECONDS = 3_600_000L;
    private static final long DAY_MILLISECONDS = 24L * HOUR_MILLISECONDS;
    private static final int MAX_GLOBAL_FORWARD_ACTIVITY_LIMIT = 5_000;
    private static final int MAX_ACTIVITY_ACTION_FILTERS = ReceiverActivityFilterCatalog.actions().size();
    private static final int MAX_ACTIVITY_RADIO_INDEX_HINT_EVENTS = 1_000;
    private static final Set<String> MAIN_QUALITY_FIELDS = Set.of(
        "configuration_id", "channel_kind", "name", "site_name", "system_name", "system_name_source",
        "protocol", "signal_dbfs", "average_signal_dbfs", "decode_health_pct", "last_observed_ms",
        "remote_origin", "radio_system_key", "wacn", "system_id", "rfss", "site_id", "ran");
    private static final Set<String> MAIN_SYSTEM_FIELDS = Set.of(
        "system_name", "system_name_source", "radio_system_key", "entity_ref", "protocol", "protocol_label",
        "wacn", "system_id", "network_id", "model", "location_category", "alias_lists", "children");
    private static final Set<String> MAIN_CHANNEL_FIELDS = Set.of(
        "configuration_id", "name", "site_name", "system_name", "system_name_source", "protocol",
        "protocol_label", "alias_list_id", "alias_list_name", "processing_state", "frequencies_hz",
        "display_frequency_hz", "display_frequency_source", "remote_origin", "radio_system_key");
    static final String DASHBOARD_LAST_SEEN_SQL = """
        SELECT MAX(last_seen_ms) FROM (
            SELECT MAX(last_seen_ms) AS last_seen_ms FROM p25_site_snapshot
            UNION ALL SELECT MAX(last_seen_ms) FROM radio_system
            UNION ALL SELECT MAX(last_seen_ms) FROM radio_system_identity_summary
            UNION ALL SELECT MAX(last_seen_ms) FROM p25_site_frequency_band_summary
            UNION ALL SELECT MAX(last_seen_ms) FROM conventional_activity_summary
            UNION ALL SELECT MAX(last_seen_ms) FROM trunked_site_snapshot
        )
        """;

    /** Optional names are projected on the HTTP/request worker, never on decoder or audio ingress callbacks. */
    Object enrichSystemNames(Object value)
    {
        try
        {
            return readSnapshot(connection -> new StatsSystemNameResolver(connection).enrich(value));
        }
        catch(StatsApiException unavailable)
        {
            //Health, Map, recordings and cached calls remain usable while the statistics database is unavailable.
            try
            {
                return new StatsSystemNameResolver(null).enrich(value);
            }
            catch(SQLException impossible)
            {
                throw new IllegalStateException("Catalog-only name lookup cannot access SQLite", impossible);
            }
        }
    }

    Object namedP25Overrides(Object profiles)
    {
        try
        {
            return readSnapshot(connection -> {
                StatsSystemNameResolver names = new StatsSystemNameResolver(connection);
                return names.enrich(Map.of("profiles", profiles, "known_systems", names.knownP25Systems()));
            });
        }
        catch(StatsApiException unavailable)
        {
            return Map.of("profiles", profiles, "known_systems", List.of());
        }
    }
    private static final int MAX_ACTIVITY_SOURCE_LOOKUP_IDS = 5_000;
    private static final long CURRENT_STATE_WINDOW_MILLISECONDS = 6L * HOUR_MILLISECONDS;
    private static final long QUALITY_BUCKET_MILLISECONDS = 10_000L;
    private static final int QUALITY_DEFAULT_POINTS = 240;
    private static final int QUALITY_MINIMUM_POINTS = 60;
    private static final int QUALITY_MAXIMUM_POINTS = 360;
    private static final int ACTIVITY_TARGET_POINTS = 240;
    private static final int DASHBOARD_HOURS = 24;
    private static final int DASHBOARD_IDENTITY_LIMIT = 20;
    private static final int IDENTITY_DIRECTORY_CANDIDATE_LIMIT = 500;
    private static final int DASHBOARD_SOURCE_LIMIT = 100;
    static final int MAXIMUM_PATCH_GROUP_PAGE = 100;
    static final int MAXIMUM_PATCH_MEMBERS_PER_GROUP = 32;
    static final int MAXIMUM_PATCH_MEMBER_ROWS = 512;
    private static final int IDENTITY_ROLE_DESTINATION = ReceiverActivitySchema.IDENTITY_ROLE_DESTINATION;
    private static final int IDENTITY_ROLE_SOURCE = ReceiverActivitySchema.IDENTITY_ROLE_SOURCE;
    private static final int IDENTITY_KIND_CHANNEL_OR_UNKNOWN =
        ReceiverActivitySchema.IDENTITY_KIND_CHANNEL_OR_UNKNOWN;
    private static final int IDENTITY_KIND_TALKGROUP = ReceiverActivitySchema.IDENTITY_KIND_TALKGROUP;
    private static final int IDENTITY_KIND_RADIO = ReceiverActivitySchema.IDENTITY_KIND_RADIO;
    private static final int IDENTITY_KIND_PATCH_GROUP = ReceiverActivitySchema.IDENTITY_KIND_PATCH_GROUP;
    private static final String IDENTITY_KEY_SQL = "'v1-' || CASE %1$s.identity_kind_code " +
        "WHEN 1 THEN 'g' WHEN 2 THEN 'r' WHEN 3 THEN 'p' END || '-' || " +
        "CASE WHEN %1$s.home_wacn = -1 THEN 'x' ELSE printf('%%05x', %1$s.home_wacn) END || '-' || " +
        "CASE WHEN %1$s.home_system_id = -1 THEN 'x' ELSE printf('%%03x', %1$s.home_system_id) END || '-' || " +
        "%1$s.identity_id";
    /** Protocol-native identity stored on the radio-system row, never inferred from one of its site snapshots. */
    private static final String RADIO_SYSTEM_IDENTITY_PROJECTION_SQL = """
        system.p25_wacn AS wacn,
        CASE system.protocol_code WHEN 1 THEN system.p25_system_id
            WHEN 4 THEN system.nxdn_system_id END AS system_id,
        system.dmr_network_id AS network_id,
        system.dmr_model_code, system.nxdn_location_category_code,
        CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
            WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant
        """;
    static final String DASHBOARD_CALL_ACTIVITY_SQL = """
        SELECT bucket.bucket_start_ms AS time_ms,
            system.protocol_code,
            'TRUNKED' AS channel_kind,
            SUM(bucket.logical_call_count) AS logical_call_count,
            SUM(bucket.recorded_output_count) AS recorded_logical_call_count,
            SUM(bucket.streamed_output_count) AS stream_submitted_logical_call_count,
            SUM(bucket.encrypted_logical_call_count) AS encrypted_logical_call_count
        FROM trunked_logical_call_bucket AS bucket INDEXED BY idx_trunked_logical_call_bucket_time
        JOIN radio_system system ON system.id = bucket.radio_system_id
        WHERE bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
        GROUP BY bucket.bucket_start_ms, system.protocol_code

        UNION ALL

        SELECT bucket.bucket_start_ms AS time_ms,
            CASE config.decoder_type
                WHEN 'DMR' THEN 3 WHEN 'NXDN' THEN 4 WHEN 'NBFM' THEN 10 WHEN 'AM' THEN 11
                ELSE 1 END AS protocol_code,
            'CONVENTIONAL' AS channel_kind,
            SUM(bucket.call_count) AS logical_call_count,
            SUM(bucket.recorded_count) AS recorded_logical_call_count,
            SUM(bucket.streamed_count) AS stream_submitted_logical_call_count,
            SUM(bucket.encrypted_count) AS encrypted_logical_call_count
        FROM receiver_channel channel
        JOIN conventional_activity_bucket AS bucket INDEXED BY idx_conventional_bucket_dashboard_time
            ON bucket.channel_id = channel.id
        JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
        WHERE config.channel_kind = 'CONVENTIONAL'
          AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
        GROUP BY bucket.bucket_start_ms,
            CASE config.decoder_type
                WHEN 'DMR' THEN 3 WHEN 'NXDN' THEN 4 WHEN 'NBFM' THEN 10 WHEN 'AM' THEN 11
                ELSE 1 END
        ORDER BY time_ms, protocol_code, channel_kind
        """;
    static final String DASHBOARD_SOURCE_ACTIVITY_SQL = """
        WITH source_activity AS (
            SELECT channel.id AS channel_id, config.configuration_id,
                CASE config.decoder_type
                    WHEN 'DMR' THEN 3 WHEN 'NXDN' THEN 4 WHEN 'NBFM' THEN 10 WHEN 'AM' THEN 11
                    ELSE 1 END AS protocol_code,
                'CONVENTIONAL' AS channel_kind,
                config.decoder_type AS decoder, config.primary_frequency_hz,
                system.system_key AS radio_system_key,
                system.p25_wacn AS wacn, system.p25_system_id AS system_id,
                nullif(trim(config.system_name), '') AS system_name,
                nullif(trim(config.site_name), '') AS site_name,
                nullif(trim(config.name), '') AS name,
                NULL AS current_control_hz, NULL AS network_id, NULL AS site_id, NULL AS ran,
                SUM(bucket.call_count) AS logical_call_count,
                SUM(bucket.recorded_count) AS recorded_logical_call_count,
                SUM(bucket.streamed_count) AS stream_submitted_logical_call_count,
                SUM(bucket.encrypted_count) AS encrypted_logical_call_count
            FROM receiver_channel channel
            JOIN conventional_activity_bucket AS bucket INDEXED BY idx_conventional_bucket_dashboard_time
                ON bucket.channel_id = channel.id
            JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            WHERE config.channel_kind = 'CONVENTIONAL'
              AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
            GROUP BY channel.id,
                CASE config.decoder_type
                    WHEN 'DMR' THEN 3 WHEN 'NXDN' THEN 4 WHEN 'NBFM' THEN 10 WHEN 'AM' THEN 11
                    ELSE 1 END,
                config.configuration_id, config.name, config.decoder_type, config.primary_frequency_hz,
                system.system_key, system.p25_wacn, system.p25_system_id, config.system_name,
                config.site_name
        )
        SELECT source_activity.*, CASE protocol_code
                WHEN 1 THEN 'P25'
                WHEN 3 THEN 'DMR'
                WHEN 4 THEN 'NXDN'
                WHEN 10 THEN 'NBFM'
                WHEN 11 THEN 'AM'
                ELSE 'Unknown'
            END AS protocol,
            SUM(logical_call_count) OVER () AS total_logical_call_count
        FROM source_activity
        WHERE logical_call_count > 0
        ORDER BY logical_call_count DESC, protocol_code, channel_kind,
            lower(coalesce(name, configuration_id))
        """;
    static final String DASHBOARD_IDENTITY_ACTIVITY_SQL = """
        WITH configured_system_names AS MATERIALIZED (
            SELECT system.id AS radio_system_id, %s AS system_name
            FROM radio_system system
        ), identity_activity AS (
            SELECT NULL AS channel_id, NULL AS configuration_id,
                system.protocol_code,
                CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                    WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                'TRUNKED' AS channel_kind, NULL AS name, NULL AS site_name,
                NULL AS alias_list_name, NULL AS alias_list_id, NULL AS decoder,
                NULL AS primary_frequency_hz, NULL AS current_control_hz,
                system.system_key AS radio_system_key, system.p25_wacn AS wacn,
                CASE system.protocol_code WHEN 1 THEN system.p25_system_id
                    WHEN 4 THEN system.nxdn_system_id END AS system_id,
                NULL AS rfss, cached_name.system_name AS system_name,
                system.dmr_network_id AS network_id, NULL AS site_id, NULL AS ran, NULL AS variant_code,
                system.dmr_model_code, system.nxdn_location_category_code,
                CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
                    WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant,
                system.address_domain_code,
                summary.id AS identity_summary_id, summary.identity_kind_code,
                summary.identity_id AS native_id,
                summary.home_wacn, summary.home_system_id,
                summary.p25_subscriber_identity_id,
                canonical_subscriber.home_wacn AS canonical_wacn,
                canonical_subscriber.home_system_id AS canonical_system_id,
                canonical_subscriber.subscriber_id AS canonical_subscriber_id,
                %s AS identity_key,
                CASE summary.identity_kind_code WHEN 1 THEN 'Talkgroup' WHEN 2 THEN 'Radio'
                    WHEN 3 THEN 'Patch Group' ELSE 'Channel / Unknown' END AS identity_kind,
                SUM(bucket.logical_call_count) AS logical_call_count,
                SUM(bucket.encrypted_logical_call_count) AS encrypted_logical_call_count,
                SUM(bucket.recorded_output_count) AS recorded_logical_call_count,
                SUM(bucket.streamed_output_count) AS stream_submitted_logical_call_count,
                MAX(bucket.bucket_start_ms) AS last_active_ms,
                MAX(summary.last_talker_alias) AS last_talker_alias,
                MAX(summary.last_talker_alias_seen_ms) AS last_talker_alias_seen_ms
            FROM trunked_logical_call_identity_bucket bucket
                INDEXED BY idx_trunked_logical_identity_dashboard_time
            JOIN radio_system system ON system.id = bucket.radio_system_id
            JOIN configured_system_names cached_name ON cached_name.radio_system_id = system.id
            JOIN radio_system_identity_summary summary
              ON summary.radio_system_id = bucket.radio_system_id
             AND summary.id = bucket.identity_summary_id
            LEFT JOIN p25_subscriber_identity canonical_subscriber
              ON canonical_subscriber.id = summary.p25_subscriber_identity_id
            WHERE bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
              AND bucket.identity_role_code = ?
            GROUP BY bucket.radio_system_id, summary.id

            UNION ALL

            SELECT bucket.channel_id, config.configuration_id,
                CASE config.decoder_type
                    WHEN 'DMR' THEN 3 WHEN 'NXDN' THEN 4 WHEN 'NBFM' THEN 10 WHEN 'AM' THEN 11
                    ELSE 1 END AS protocol_code,
                CASE config.decoder_type WHEN 'DMR' THEN 'DMR' WHEN 'NXDN' THEN 'NXDN'
                    WHEN 'NBFM' THEN 'NBFM' WHEN 'AM' THEN 'AM' ELSE 'P25' END AS protocol,
                'CONVENTIONAL' AS channel_kind, nullif(trim(config.name), '') AS name,
                nullif(trim(config.site_name), '') AS site_name, alias_list.name AS alias_list_name,
                config.alias_list_id, config.decoder_type AS decoder, config.primary_frequency_hz,
                NULL AS current_control_hz, system.system_key AS radio_system_key,
                system.p25_wacn AS wacn, system.p25_system_id AS system_id, NULL AS rfss,
                nullif(trim(config.system_name), '') AS system_name,
                NULL AS network_id, NULL AS site_id, NULL AS ran,
                NULL AS variant_code, NULL AS dmr_model_code, NULL AS nxdn_location_category_code,
                NULL AS variant, coalesce(system.address_domain_code, 0) AS address_domain_code,
                NULL AS identity_summary_id, bucket.identity_kind_code,
                bucket.identity_id AS native_id,
                NULL AS home_wacn, NULL AS home_system_id,
                NULL AS p25_subscriber_identity_id,
                NULL AS canonical_wacn, NULL AS canonical_system_id,
                NULL AS canonical_subscriber_id, NULL AS identity_key,
                CASE bucket.identity_kind_code WHEN 1 THEN 'Talkgroup' WHEN 2 THEN 'Radio'
                    WHEN 3 THEN 'Patch Group' ELSE 'Channel / Unknown' END AS identity_kind,
                SUM(bucket.call_count) AS logical_call_count,
                SUM(bucket.encrypted_count) AS encrypted_logical_call_count,
                SUM(bucket.recorded_count) AS recorded_logical_call_count,
                SUM(bucket.streamed_count) AS stream_submitted_logical_call_count,
                MAX(bucket.bucket_start_ms) AS last_active_ms,
                NULL AS last_talker_alias, NULL AS last_talker_alias_seen_ms
            FROM conventional_call_identity_bucket bucket
                INDEXED BY idx_conventional_call_identity_dashboard_time
            JOIN receiver_channel channel ON channel.id = bucket.channel_id
            JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
            LEFT JOIN alias_list ON alias_list.id = config.alias_list_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            WHERE config.channel_kind = 'CONVENTIONAL'
              AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
              AND bucket.identity_role_code = ?
            GROUP BY bucket.channel_id, config.configuration_id, config.system_name,
                config.site_name, config.name,
                bucket.identity_kind_code, bucket.identity_id
        )
        SELECT * FROM identity_activity
        ORDER BY logical_call_count DESC, last_active_ms DESC, protocol_code, channel_kind,
            identity_kind_code, native_id
        LIMIT ?
        """.formatted(StatsSystemNameResolver.displayNameSql("system"),
            IDENTITY_KEY_SQL.formatted("summary"));
    private static final String P25_CHANNEL_RADIO_ALIAS_IDENTIFIER_SQL =
        "CASE WHEN grouped.p25_subscriber_identity_id IS NULL THEN coalesce(grouped.observed_local_id, grouped.native_id) " +
            "WHEN grouped.observed_working_id IS NOT NULL THEN grouped.observed_working_id " +
            "WHEN grouped.home_system_radio=1 AND grouped.observed_local_id=grouped.canonical_subscriber_id " +
            "THEN grouped.observed_local_id END";
    private static final String ACTIVITY_PROJECTION_SQL = """
        SELECT activity.id, activity.channel_id, activity.configuration_id,
            activity.observed_at_ms, activity.duration_ms, activity.channel_kind,
            activity.channel_kind_code,
            CASE WHEN activity.protocol_code = 11 THEN 'AM' ELSE activity.protocol END AS protocol,
            activity.action, activity.event_type,
            activity.denial_reason_code, activity.denial_reason_vendor_specific,
            activity.source_observed_local_id AS source_radio_id,
            activity.target_observed_local_id AS target_id,
            activity.source_identity_key, activity.target_identity_key,
            activity.source_identity_kind_code, activity.target_identity_kind_code,
            activity.source_identity_id AS source_native_id,
            activity.target_identity_id AS target_native_id,
            source_canonical.home_wacn AS source_canonical_wacn,
            source_canonical.home_system_id AS source_canonical_system_id,
            source_canonical.subscriber_id AS source_canonical_subscriber_id,
            source_directory.p25_subscriber_identity_id AS source_p25_subscriber_identity_id,
            activity.source_observed_working_id,
            target_canonical.home_wacn AS target_canonical_wacn,
            target_canonical.home_system_id AS target_canonical_system_id,
            target_canonical.subscriber_id AS target_canonical_subscriber_id,
            target_directory.p25_subscriber_identity_id AS target_p25_subscriber_identity_id,
            activity.target_observed_working_id,
            activity.target_kind_code, activity.target_kind,
            activity.frequency_hz, activity.lcn, activity.timeslot, activity.encryption_state,
            activity.encryption_algorithm_id, activity.encryption_key_id,
            activity.resolved_channel_name AS name,
            nullif(trim(config.system_name), '') AS system_name,
            activity.resolved_alias_list_name AS alias_list_name,
            config.alias_list_id,
            activity.resolved_system_key AS radio_system_key, system.address_domain_code,
            coalesce(system.protocol_code, activity.protocol_code) AS protocol_code,
            activity.resolved_wacn AS wacn, activity.resolved_system_id AS system_id,
            activity.resolved_nac AS nac, activity.resolved_rfss AS rfss,
            activity.resolved_site AS site_id,
            source_directory.last_talker_alias AS source_talker_alias
        """;
    static final String ACTIVITY_RELATED_JOINS_SQL = """
        LEFT JOIN configuration_channel config ON config.configuration_id = activity.configuration_id
        LEFT JOIN radio_system system ON system.id = activity.radio_system_id
        LEFT JOIN radio_system_identity_summary source_directory
          ON source_directory.id = activity.source_identity_summary_id
         AND source_directory.radio_system_id = activity.radio_system_id
         AND source_directory.identity_kind_code = 2
        LEFT JOIN p25_subscriber_identity source_canonical
          ON source_canonical.id = source_directory.p25_subscriber_identity_id
        LEFT JOIN radio_system_identity_summary target_directory
          ON target_directory.id = activity.target_identity_summary_id
         AND target_directory.radio_system_id = activity.radio_system_id
         AND target_directory.identity_kind_code = 2
        LEFT JOIN p25_subscriber_identity target_canonical
          ON target_canonical.id = target_directory.p25_subscriber_identity_id
        """;
    /** Only graph identity, label and affiliation evidence; internal columns support the shared Alias resolver. */
    static final String P25_ACTIVITY_PROJECTION_SQL = """
        SELECT activity.id, activity.configuration_id, activity.observed_at_ms,
            activity.channel_kind, activity.protocol, activity.action,
            activity.source_observed_local_id AS source_radio_id,
            activity.target_observed_local_id AS target_id,
            activity.source_identity_key, activity.target_identity_key,
            activity.source_identity_id AS source_native_id,
            activity.target_identity_id AS target_native_id,
            source_canonical.home_wacn AS source_canonical_wacn,
            source_canonical.home_system_id AS source_canonical_system_id,
            source_canonical.subscriber_id AS source_canonical_subscriber_id,
            source_directory.p25_subscriber_identity_id AS source_p25_subscriber_identity_id,
            activity.source_observed_working_id,
            target_canonical.home_wacn AS target_canonical_wacn,
            target_canonical.home_system_id AS target_canonical_system_id,
            target_canonical.subscriber_id AS target_canonical_subscriber_id,
            target_directory.p25_subscriber_identity_id AS target_p25_subscriber_identity_id,
            activity.target_observed_working_id, activity.target_kind_code, activity.target_kind,
            nullif(trim(config.system_name), '') AS system_name, config.alias_list_id,
            activity.resolved_system_key AS radio_system_key,
            coalesce(system.protocol_code, activity.protocol_code) AS protocol_code,
            activity.resolved_wacn AS wacn, activity.resolved_system_id AS system_id,
            source_directory.last_talker_alias AS source_talker_alias
        """;
    static final String ACTIVITY_SELECT_SQL = ACTIVITY_PROJECTION_SQL + """
        FROM receiver_activity_event_resolved activity
        """ + ACTIVITY_RELATED_JOINS_SQL + """
        WHERE 1 = 1
        """;
    static final String ACTIVITY_ORDER_SQL =
        " ORDER BY activity.observed_at_ms DESC, activity.id DESC LIMIT ?";
    private static final String ACTIVITY_FORWARD_ORDER_SQL = " ORDER BY activity.id ASC LIMIT ?";
    static final String ACTIVITY_GLOBAL_WINDOW_FLOOR_SQL = """
        SELECT MIN(id) AS minimum_id
        FROM receiver_activity_event INDEXED BY idx_receiver_activity_event_retention
        WHERE observed_at_ms >= ? AND observed_at_ms < ?
        """;
    private static final List<String> CALL_ACTIVITY_FIELDS = List.of(
        "logical_call_count", "recorded_logical_call_count", "stream_submitted_logical_call_count",
        "encrypted_logical_call_count"
    );
    private static final List<CallActivityGroup> CALL_ACTIVITY_GROUPS = List.of(
        new CallActivityGroup(1, "P25", "TRUNKED", true),
        new CallActivityGroup(1, "P25", "CONVENTIONAL", true),
        new CallActivityGroup(3, "DMR", "TRUNKED", true),
        new CallActivityGroup(3, "DMR", "CONVENTIONAL", true),
        new CallActivityGroup(4, "NXDN", "TRUNKED", true),
        new CallActivityGroup(4, "NXDN", "CONVENTIONAL", true),
        new CallActivityGroup(10, "NBFM", "CONVENTIONAL", true),
        new CallActivityGroup(11, "AM", "CONVENTIONAL", true)
    );
    private static final List<String> GROUP_IDENTITY_SIGNALING_FIELDS = ReceiverActivityFilterCatalog.actions()
        .entrySet().stream().filter(entry -> !Set.of("CALL", "TONE").contains(entry.getKey()))
        .sorted(Map.Entry.comparingByValue())
        .map(entry -> entry.getKey().toLowerCase(Locale.ROOT) + "_count").toList();
    private static final List<String> TALKGROUP_ACTIVITY_FIELDS = java.util.stream.Stream.concat(
        GROUP_IDENTITY_SIGNALING_FIELDS.stream().map(StatsWebDatabase::observationCountField),
        CALL_ACTIVITY_FIELDS.stream()).toList();
    private static final List<String> IDENTITY_EVIDENCE_FIELDS = GROUP_IDENTITY_SIGNALING_FIELDS.stream()
        .filter(field -> !"continue_count".equals(field) && !"unknown_count".equals(field))
        .toList();
    private static final String GROUP_IDENTITY_SIGNALING_COUNT_SQL = IDENTITY_EVIDENCE_FIELDS.stream()
        .map(field -> "summary." + field)
        .collect(java.util.stream.Collectors.joining(" + "));
    private static final String TRUNKED_IDENTITY_OBSERVATION_PROJECTION_SQL =
        GROUP_IDENTITY_SIGNALING_FIELDS.stream()
            .map(field -> "summary." + field + " AS " + observationCountField(field))
            .collect(java.util.stream.Collectors.joining(",\n                    "));
    private static final String TRUNKED_IDENTITY_METRIC_PROJECTION_SQL = """
        summary.logical_call_count,
                    summary.source_logical_call_count,
                    summary.target_logical_call_count,
                    summary.encrypted_logical_call_count,
                    summary.recorded_output_count AS recorded_logical_call_count,
                    summary.streamed_output_count AS stream_submitted_logical_call_count,
                    %s,
                    %s AS signaling_observation_count
        """.formatted(TRUNKED_IDENTITY_OBSERVATION_PROJECTION_SQL, GROUP_IDENTITY_SIGNALING_COUNT_SQL).strip();
    private static final String TRUNKED_IDENTITY_DIRECTORY_PROJECTION_SQL = """
        summary.id AS identity_summary_id, summary.identity_kind_code, summary.identity_id AS native_id,
                    summary.home_wacn, summary.home_system_id,
                    summary.p25_subscriber_identity_id,
                    canonical_subscriber.home_wacn AS canonical_wacn,
                    canonical_subscriber.home_system_id AS canonical_system_id,
                    canonical_subscriber.subscriber_id AS canonical_subscriber_id,
                    %s AS identity_key,
                    summary.first_seen_ms, summary.last_seen_ms,
                    %s,
                    summary.last_encryption_algorithm_id, summary.last_encryption_key_id,
                    summary.last_talker_alias, summary.last_talker_alias_seen_ms
        """.formatted(IDENTITY_KEY_SQL.formatted("summary"), TRUNKED_IDENTITY_METRIC_PROJECTION_SQL).strip();
    private static final String TRUNKED_RELATIONSHIP_OBSERVATION_PROJECTION_SQL =
        GROUP_IDENTITY_SIGNALING_FIELDS.stream()
            .map(field -> "relationship." + field + " AS " + observationCountField(field))
            .collect(java.util.stream.Collectors.joining(",\n                    "));
    private static final String TRUNKED_RELATIONSHIP_METRIC_PROJECTION_SQL = """
        relationship.logical_call_count,
                    relationship.encrypted_logical_call_count,
                    relationship.recorded_output_count AS recorded_logical_call_count,
                    relationship.streamed_output_count AS stream_submitted_logical_call_count,
                    %s
        """.formatted(TRUNKED_RELATIONSHIP_OBSERVATION_PROJECTION_SQL).strip();
    private static final String CONVENTIONAL_ACTIVITY_OBSERVATION_PROJECTION_SQL =
        GROUP_IDENTITY_SIGNALING_FIELDS.stream()
            .map(field -> "summary." + field + " AS " + observationCountField(field))
            .collect(java.util.stream.Collectors.joining(",\n                    "));
    private static final String CONVENTIONAL_ACTIVITY_PUBLIC_PROJECTION_SQL = """
        summary.channel_id, summary.frequency_hz, summary.timeslot,
                    summary.first_seen_ms, summary.last_seen_ms,
                    summary.call_count AS logical_call_count,
                    summary.encrypted_count AS encrypted_logical_call_count,
                    summary.recorded_count AS recorded_logical_call_count,
                    summary.streamed_count AS stream_submitted_logical_call_count,
                    summary.last_event_type_code,
                    %s
        """.formatted(CONVENTIONAL_ACTIVITY_OBSERVATION_PROJECTION_SQL).strip();
    private static final String CURRENT_RELATIONSHIP_AFFILIATION_SQL =
        "relationship.group_kind_code = 1 AND affiliation.radio_identity_id IS NOT NULL " +
            "AND affiliation.talkgroup_identity_id = relationship.group_identity_id";
    private static final String RADIO_CHANNEL_SORT_SQL = "CASE WHEN presence.channel_id IS NULL THEN NULL ELSE " +
        "lower(coalesce(nullif(trim(presence_config.name), ''), " +
        "nullif(trim(presence_config.site_name), ''), presence_config.configuration_id, '')) || char(0) || " +
        "CASE WHEN system.protocol_code = 1 THEN printf('%03d:%03d', " +
        "coalesce(presence_p25.rfss, -1), coalesce(presence_p25.site, -1)) " +
        "ELSE printf('%010d', coalesce(presence_trunked.observed_site_id, -1)) END END";
    private static final Map<String,String> SYSTEM_SORT_COLUMNS = Map.ofEntries(
        Map.entry("wacn", "wacn"),
        Map.entry("system_id", "system_id"),
        Map.entry("channel_names", "lower(channel_names)"),
        Map.entry("channels", "channels"),
        Map.entry("talkgroups", "talkgroups"),
        Map.entry("radios", "radios"),
        Map.entry("affiliated_radios", "affiliated_radios"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );
    private static final Map<String,String> RADIO_SYSTEM_CHANNEL_SORT_COLUMNS = Map.ofEntries(
        Map.entry("radio_system", "radio_system_key"),
        Map.entry("rfss", "rfss"),
        Map.entry("site", "site_id"),
        Map.entry("name", "lower(coalesce(nullif(trim(config.name), ''), nullif(trim(config.site_name), ''), " +
            "config.name))"),
        Map.entry("protocol", "protocol_code"),
        Map.entry("decoder", "lower(decoder)"),
        Map.entry("control", "current_control_hz"),
        Map.entry("control_frequency", "current_control_hz"),
        Map.entry("channels", "channels"),
        Map.entry("neighbors", "neighbors"),
        Map.entry("bands", "bands"),
        Map.entry("observations", "observation_count"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );
    private static final Map<String,String> GROUP_IDENTITY_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "summary.identity_id"),
        Map.entry("group_identity", "summary.identity_id"),
        Map.entry("kind", "summary.identity_kind_code"),
        Map.entry("alias", radioSystemAliasSortExpression("alias_talkgroup", "summary.identity_id", "name")),
        Map.entry("name", radioSystemAliasSortExpression("alias_talkgroup", "summary.identity_id", "name")),
        Map.entry("alias_group", radioSystemAliasSortExpression("alias_talkgroup", "summary.identity_id", "group_name")),
        Map.entry("logical_call_count", "summary.logical_call_count"),
        Map.entry("recorded_logical_call_count", "summary.recorded_output_count"),
        Map.entry("stream_submitted_logical_call_count", "summary.streamed_output_count"),
        Map.entry("grant_observation_count", "summary.grant_count"),
        Map.entry("join_observation_count", "summary.join_count"),
        Map.entry("signaling_observation_count", "signaling_observation_count"),
        Map.entry("encrypted_logical_call_count", "summary.encrypted_logical_call_count"),
        Map.entry("first_seen", "summary.first_seen_ms"),
        Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> RADIO_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "summary.identity_id"),
        Map.entry("radio", "summary.identity_id"),
        Map.entry("alias", radioSystemAliasSortExpression("alias_radio", "summary.identity_id", "name")),
        Map.entry("name", radioSystemAliasSortExpression("alias_radio", "summary.identity_id", "name")),
        Map.entry("talker_alias", "lower(summary.last_talker_alias)"),
        Map.entry("talker_alias_seen", "summary.last_talker_alias_seen_ms"),
        Map.entry("logical_call_count", "summary.logical_call_count"),
        Map.entry("grant_observation_count", "summary.grant_count"),
        Map.entry("encrypted_logical_call_count", "summary.encrypted_logical_call_count"),
        Map.entry("affiliated_talkgroup", "affiliated_group.identity_id"),
        Map.entry("affiliated", "affiliation.radio_identity_id IS NOT NULL"),
        Map.entry("affiliation_confirmed", "affiliation.confirmed_at_ms"),
        Map.entry("channel", RADIO_CHANNEL_SORT_SQL),
        Map.entry("first_seen", "summary.first_seen_ms"),
        Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> ISSI_SUBSCRIBER_SORT_COLUMNS = Map.ofEntries(
        Map.entry("canonical_identity", "printf('%07d:%04d:%08d', canonical_wacn, " +
            "canonical_system_id, canonical_subscriber_id)"),
        Map.entry("working_id", "last_observed_working_id"),
        Map.entry("registration_observation_count", "registration_observation_count"),
        Map.entry("affiliation_observation_count", "affiliation_observation_count"),
        Map.entry("logical_call_count", "logical_call_count"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms"),
        Map.entry("last_mapping_seen", "last_mapping_observed_ms")
    );
    private static final Map<String,String> ISSI_FOREIGN_SYSTEM_SORT_COLUMNS = Map.ofEntries(
        Map.entry("identity", "printf('%07d:%04d', foreign_systems.home_wacn, " +
            "foreign_systems.home_system_id)"),
        Map.entry("wacn", "foreign_systems.home_wacn"),
        Map.entry("system_id", "foreign_systems.home_system_id"),
        Map.entry("subscribers", "coalesce(subscribers.subscriber_count, 0)"),
        Map.entry("talkgroups", "coalesce(groups.talkgroup_count, 0)"),
        Map.entry("patch_groups", "coalesce(groups.patch_group_count, 0)"),
        Map.entry("wuid_observed_subscribers", "coalesce(assignments.wuid_observed_subscriber_count, 0)"),
        Map.entry("registrations", "coalesce(assignments.registration_observation_count, 0)"),
        Map.entry("affiliations", "coalesce(assignments.affiliation_observation_count, 0)"),
        Map.entry("logical_call_count", "coalesce(calls.logical_call_count, 0)"),
        Map.entry("bands", "coalesce(bands.band_count, 0)"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );
    private static final Map<String,String> ISSI_BAND_SORT_COLUMNS = Map.ofEntries(
        Map.entry("identity", "printf('%07d:%04d:%02d',summary.foreign_wacn,summary.foreign_system_id,summary.band)"),
        Map.entry("wacn", "summary.foreign_wacn"), Map.entry("system_id", "summary.foreign_system_id"),
        Map.entry("band", "summary.band"), Map.entry("base_hz", "base_hz"),
        Map.entry("spacing_hz", "spacing_hz"), Map.entry("transmit_offset_hz", "transmit_offset_hz"),
        Map.entry("channel", "lower(coalesce(config.name,config.configuration_id))"),
        Map.entry("site", "lower(coalesce(config.site_name,config.name,config.configuration_id))"),
        Map.entry("observations", "summary.observation_count"),
        Map.entry("first_seen", "summary.first_seen_ms"), Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> TALKER_ALIAS_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "summary.identity_id"),
        Map.entry("radio", "summary.identity_id"),
        Map.entry("alias", radioSystemAliasSortExpression("alias_radio", "summary.identity_id", "name")),
        Map.entry("name", radioSystemAliasSortExpression("alias_radio", "summary.identity_id", "name")),
        Map.entry("talker_alias", "lower(summary.last_talker_alias)"),
        Map.entry("talker_alias_seen", "summary.last_talker_alias_seen_ms"),
        Map.entry("logical_call_count", "summary.logical_call_count"),
        Map.entry("grant_observation_count", "summary.grant_count"),
        Map.entry("encrypted_logical_call_count", "summary.encrypted_logical_call_count"),
        Map.entry("first_seen", "summary.first_seen_ms"),
        Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> RELATIONSHIP_SORT_COLUMNS = Map.ofEntries(
        Map.entry("radio", "radio.identity_id"),
        Map.entry("talker_alias", "lower(radio.last_talker_alias)"),
        Map.entry("group_identity", "group_identity.identity_id"),
        Map.entry("logical_call_count", "relationship.logical_call_count"),
        Map.entry("grant_observation_count", "relationship.grant_count"),
        Map.entry("encrypted_logical_call_count", "relationship.encrypted_logical_call_count"),
        Map.entry("affiliated", CURRENT_RELATIONSHIP_AFFILIATION_SQL),
        Map.entry("channel", RADIO_CHANNEL_SORT_SQL),
        Map.entry("first_seen", "relationship.first_seen_ms"),
        Map.entry("last_seen", "relationship.last_seen_ms")
    );
    private static final Map<String,String> CHANNEL_DIRECTORY_SORT_COLUMNS = Map.ofEntries(
        Map.entry("name", "lower(coalesce(configured.name, ''))"),
        Map.entry("system", "lower(coalesce(configured.system_name, ''))"),
        Map.entry("site", "lower(coalesce(configured.site_name, ''))"),
        Map.entry("type", "configured.channel_kind"),
        Map.entry("protocol", "lower(configured.decoder)"),
        Map.entry("frequency", "coalesce(configured.primary_frequency_hz, 0)"),
        Map.entry("logical_call_count", "logical_call_count"),
        Map.entry("first_seen", "configured.first_seen_ms"),
        Map.entry("last_seen", "configured.last_seen_ms")
    );
    private static final Map<String,String> PUBLIC_IDENTITY_ALIAS_SORT_COLUMNS = Map.ofEntries(
        Map.entry("name", "lower(alias.name)"),
        Map.entry("identity", "coalesce(alias.value, alias.min_value, alias.numeric_value, 0)"),
        Map.entry("type", "identity_type"),
        Map.entry("group", "lower(coalesce(alias.group_name, ''))"),
        Map.entry("logical_call_count", "coalesce(summary.logical_call_count, 0)"),
        Map.entry("signaling_observation_count", "coalesce(summary.signaling_observation_count, 0)"),
        Map.entry("first_evidence", "summary.first_evidence_ms"),
        Map.entry("last_evidence", "summary.last_evidence_ms")
    );
    private static final Map<String,String> DMR_CONVENTIONAL_GROUP_IDENTITY_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "summary.talkgroup_id"),
        Map.entry("group_identity", "summary.talkgroup_id"),
        Map.entry("alias", dmrAliasSortExpression("alias_talkgroup", "summary.talkgroup_id", "name")),
        Map.entry("name", dmrAliasSortExpression("alias_talkgroup", "summary.talkgroup_id", "name")),
        Map.entry("frequency", "summary.frequency_hz"),
        Map.entry("slot", "summary.timeslot"),
        Map.entry("logical_call_count", "summary.call_count"),
        Map.entry("encrypted_logical_call_count", "summary.encrypted_count"),
        Map.entry("last_source", "summary.last_source_radio_id"),
        Map.entry("first_seen", "summary.first_seen_ms"),
        Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> CHANNEL_GROUP_IDENTITY_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "coalesce(observed_local_id, native_id)"),
        Map.entry("group_identity", "coalesce(observed_local_id, native_id)"),
        Map.entry("kind", "group_identity_kind_code"),
        Map.entry("alias", "lower(coalesce(matched_alias_name, ''))"),
        Map.entry("name", "lower(coalesce(matched_alias_name, ''))"),
        Map.entry("frequency", "frequency_hz"),
        Map.entry("slot", "timeslot"),
        Map.entry("logical_call_count", "logical_call_count"),
        Map.entry("encrypted_logical_call_count", "encrypted_logical_call_count"),
        Map.entry("recorded_logical_call_count", "recorded_logical_call_count"),
        Map.entry("stream_submitted_logical_call_count", "stream_submitted_logical_call_count"),
        Map.entry("last_source", "last_source_radio_id"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );
    private static final Map<String,String> CHANNEL_RADIO_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "coalesce(observed_local_id, native_id)"),
        Map.entry("radio", "coalesce(observed_local_id, native_id)"),
        Map.entry("alias", "lower(coalesce(matched_alias_name, ''))"),
        Map.entry("name", "lower(coalesce(matched_alias_name, ''))"),
        Map.entry("frequency", "frequency_hz"),
        Map.entry("slot", "timeslot"),
        Map.entry("logical_call_count", "logical_call_count"),
        Map.entry("source_logical_call_count", "source_logical_call_count"),
        Map.entry("target_logical_call_count", "target_logical_call_count"),
        Map.entry("encrypted_logical_call_count", "encrypted_logical_call_count"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );
    private static final Map<String,String> DMR_CONVENTIONAL_RADIO_SORT_COLUMNS = Map.ofEntries(
        Map.entry("id", "summary.radio_id"),
        Map.entry("radio", "summary.radio_id"),
        Map.entry("alias", dmrAliasSortExpression("alias_radio", "summary.radio_id", "name")),
        Map.entry("name", dmrAliasSortExpression("alias_radio", "summary.radio_id", "name")),
        Map.entry("frequency", "summary.frequency_hz"),
        Map.entry("slot", "summary.timeslot"),
        Map.entry("logical_call_count", "summary.call_count"),
        Map.entry("source_logical_call_count", "summary.source_call_count"),
        Map.entry("target_logical_call_count", "summary.target_call_count"),
        Map.entry("group_logical_call_count", "summary.group_call_count"),
        Map.entry("private_logical_call_count", "summary.private_call_count"),
        Map.entry("encrypted_logical_call_count", "summary.encrypted_count"),
        Map.entry("last_talkgroup", "summary.last_talkgroup_id"),
        Map.entry("last_talkgroup_name",
            dmrAliasSortExpression("alias_talkgroup", "summary.last_talkgroup_id", "name")),
        Map.entry("last_peer", "summary.last_peer_radio_id"),
        Map.entry("last_peer_name", dmrAliasSortExpression("alias_radio", "summary.last_peer_radio_id", "name")),
        Map.entry("first_seen", "summary.first_seen_ms"),
        Map.entry("last_seen", "summary.last_seen_ms")
    );
    private static final Map<String,String> OBSERVED_GROUP_IDENTITY_SORT_COLUMNS = Map.ofEntries(
        Map.entry("system", "lower(coalesce(channel_names, system_name, radio_system_key, configuration_id))"),
        Map.entry("protocol", "protocol_code"),
        Map.entry("topology", "topology"),
        Map.entry("id", "group_identity_id"),
        Map.entry("group_identity", "group_identity_id"),
        Map.entry("kind", "group_identity_kind_code"),
        Map.entry("frequency", "frequency_hz"),
        Map.entry("slot", "timeslot"),
        Map.entry("logical_call_count", "logical_call_count"),
        Map.entry("recorded_logical_call_count", "recorded_logical_call_count"),
        Map.entry("stream_submitted_logical_call_count", "stream_submitted_logical_call_count"),
        Map.entry("encrypted_logical_call_count", "encrypted_logical_call_count"),
        Map.entry("grant_observation_count", "grant_observation_count"),
        Map.entry("join_observation_count", "join_observation_count"),
        Map.entry("emergency_observation_count", "emergency_observation_count"),
        Map.entry("register_observation_count", "register_observation_count"),
        Map.entry("first_seen", "first_seen_ms"),
        Map.entry("last_seen", "last_seen_ms")
    );

    private final UserPreferences mUserPreferences;
    private final Path mDatabasePath;
    private final P25BandplanOverrideRegistry mP25BandplanOverrides;
    private final StatsAliasResolver mAliasResolver = new StatsAliasResolver();
    private final StatsAliasCatalog mAliasCatalog = new StatsAliasCatalog(mAliasResolver);
    private final WebConfiguredEntityRepository mConfiguredEntities = new WebConfiguredEntityRepository();

    StatsWebDatabase(UserPreferences userPreferences)
    {
        this(userPreferences, SdrTrunkDatabasePath.getDatabasePath(userPreferences),
            userPreferences.getP25BandplanOverrideRegistry());
    }

    StatsWebDatabase(UserPreferences userPreferences, Path databasePath)
    {
        this(userPreferences, databasePath,
            new P25BandplanOverrideRegistry(new ApplicationSettingsStore(databasePath)));
    }

    private StatsWebDatabase(UserPreferences userPreferences, Path databasePath,
                             P25BandplanOverrideRegistry p25BandplanOverrides)
    {
        mUserPreferences = userPreferences;
        mDatabasePath = databasePath;
        mP25BandplanOverrides = p25BandplanOverrides;
    }

    /**
     * Loads one complete navigation generation for the live web adapter.  This method is called only by the
     * catalog's low-priority refresh worker; receiver callbacks consume the returned immutable snapshot and never
     * access SQLite.
     */
    WebEntityNavigationCatalog.Snapshot webEntityNavigationSnapshot()
    {
        return readSnapshot(connection -> WebEntityNavigationCatalog.Snapshot.of(mConfiguredEntities.channels(
            connection).stream().map(configured -> new WebEntityNavigationCatalog.Channel(
                configured.configurationId(), WebEntityRef.channel(configured.configurationId()),
                configured.radioSystemKey() != null ? WebEntityRef.radioSystem(configured.radioSystemKey()) : null,
                configured.protocolCode(), configured.addressDomainCode() != null ?
                configured.addressDomainCode() : 0, configured.p25Wacn(), configured.p25SystemId())).toList()));
    }

    Map<String,Object> status()
    {
        Path path = SdrTrunkDatabase.historyPath(getDatabasePath());
        Map<String,Object> status = new LinkedHashMap<>();
        status.put("database_exists", Files.isRegularFile(path));
        status.put("database_bytes", fileBytes(path));
        status.put("wal_bytes", fileBytes(Path.of(path + "-wal")));
        status.put("shm_bytes", fileBytes(Path.of(path + "-shm")));
        status.put("stats_logging_enabled", mUserPreferences.getApplicationPreference().isStatsLoggingEnabled());
        status.put("detailed_history_enabled", mUserPreferences.getApplicationPreference().isStatsDetailedHistoryEnabled());
        status.put("retention_days", mUserPreferences.getApplicationPreference().getStatsLoggingRetentionDays());

        try
        {
            status.putAll(read(connection -> {
                Map<String,Object> details = new LinkedHashMap<>();
                long lastDetailedHistoryMs = scalarLong(connection, """
                    SELECT COALESCE((SELECT observed_at_ms FROM receiver_activity_event ORDER BY id DESC LIMIT 1), 0)
                    """);
                details.put("logger", loggerStatus(connection));
                details.put("detailed_history_available", lastDetailedHistoryMs > 0);
                details.put("last_detailed_history_ms", lastDetailedHistoryMs);
                return details;
            }));
        }
        catch(StatsApiException e)
        {
            status.put("logger", List.of());
            status.put("detailed_history_available", false);
            status.put("last_detailed_history_ms", 0);
        }

        return status;
    }

    /**
     * Produces one complete CSV dataset from one explicit read transaction.  The page controls are intentionally not
     * used; search and allowlisted sort controls retain the same meaning as their corresponding JSON table.
     */
    StatsCsvExport csvExport(String dataset, StatsRequest request)
    {
        if(!List.of("radio-system-group-identities", "radio-system-radios", "radio-system-talker-aliases",
            "channel-frequencies", "channel-neighbors", "channels", "channel-group-identities", "channel-radios",
            "signal-health", "channel-quality", "aliases").contains(dataset))
        {
            throw new StatsApiException(400, "Unsupported CSV dataset");
        }

        return readSnapshot(connection -> {
            int queryLimit = StatsCsvExport.MAX_ROWS + 1;
            List<Map<String,Object>> rows;
            String fileScope;

            switch(dataset)
            {
                case "radio-system-group-identities" ->
                {
                    String radioSystemKey = request.requiredText("radio_system_key");
                    Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
                    rows = queryRadioSystemGroupIdentities(connection, radioSystemKey, request, queryLimit, 0);
                    addExportMetadata(rows, Map.of(
                        "system_name", textValue(radioSystem.get("system_name")),
                        "radio_system_key", textValue(radioSystem.get("radio_system_key"))));
                    fileScope = exportLabel(radioSystem, "system_name", "radio_system_key");
                }
                case "radio-system-radios" ->
                {
                    String radioSystemKey = request.requiredText("radio_system_key");
                    Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
                    rows = queryRadioSystemRadios(connection, radioSystemKey, request, queryLimit, 0);
                    addExportMetadata(rows, Map.of(
                        "system_name", textValue(radioSystem.get("system_name")),
                        "radio_system_key", textValue(radioSystem.get("radio_system_key"))));
                    fileScope = exportLabel(radioSystem, "system_name", "radio_system_key");
                }
                case "radio-system-talker-aliases" ->
                {
                    String radioSystemKey = request.requiredText("radio_system_key");
                    Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
                    rows = queryRadioSystemTalkerAliases(connection, radioSystemKey, request, queryLimit, 0);
                    addExportMetadata(rows, Map.of(
                        "system_name", textValue(radioSystem.get("system_name")),
                        "radio_system_key", textValue(radioSystem.get("radio_system_key"))));
                    fileScope = exportLabel(radioSystem, "system_name", "radio_system_key");
                }
                case "channel-frequencies" ->
                {
                    String configurationId = request.requiredText("configuration_id");
                    WebConfiguredEntityRepository.ConfiguredChannel configured =
                        mConfiguredEntities.requireChannel(connection, configurationId);
                    Map<String,Object> metadata = channelExportMetadata(connection, configured);
                    rows = configured.channelKind() == WebConfiguredEntityRepository.ChannelKind.TRUNKED ?
                        queryTrunkedChannelFrequencies(connection, configured, queryLimit, 0) :
                        queryConventionalFrequencySummaries(connection, configured, queryLimit, 0);
                    addExportMetadata(rows, metadata);
                    fileScope = exportLabel(metadata, "name", "configuration_id");
                }
                case "channel-neighbors" ->
                {
                    String configurationId = request.requiredText("configuration_id");
                    WebConfiguredEntityRepository.ConfiguredChannel configured =
                        mConfiguredEntities.requireChannel(connection, configurationId);
                    Map<String,Object> metadata = sourceChannelExportMetadata(
                        channelExportMetadata(connection, configured));
                    rows = queryTrunkedChannelNeighbors(connection, configured, queryLimit, 0);
                    addExportMetadata(rows, metadata);
                    fileScope = exportLabel(metadata, "source_name", "source_configuration_id");
                }
                case "channels" ->
                {
                    rows = queryChannelDirectory(connection, request, queryLimit, 0);
                    fileScope = "all-channels";
                }
                case "channel-group-identities" ->
                {
                    WebConfiguredEntityRepository.ConfiguredChannel configured = mConfiguredEntities.requireChannel(
                        connection, request.requiredText("configuration_id"));
                    rows = configured.channelKind() == WebConfiguredEntityRepository.ChannelKind.TRUNKED ?
                        queryTrunkedChannelGroupIdentities(connection, configured, request, queryLimit, 0) :
                        queryConventionalGroupIdentities(connection, configured, request, queryLimit, 0);
                    addExportMetadata(rows, channelIdentityExportMetadata(configured));
                    fileScope = configured.configurationId();
                }
                case "channel-radios" ->
                {
                    WebConfiguredEntityRepository.ConfiguredChannel configured = mConfiguredEntities.requireChannel(
                        connection, request.requiredText("configuration_id"));
                    rows = queryChannelRadios(connection, configured, request, queryLimit, 0);
                    addExportMetadata(rows, channelIdentityExportMetadata(configured));
                    fileScope = configured.configurationId();
                }
                case "signal-health" ->
                {
                    rows = querySignalHealthExport(connection, queryLimit);
                    fileScope = "all-channels";
                }
                case "channel-quality" ->
                {
                    String configurationId = request.requiredText("configuration_id");
                    WebConfiguredEntityRepository.ConfiguredChannel configured =
                        mConfiguredEntities.requireChannel(connection, configurationId);
                    Map<String,Object> channel = configuredTrunkedChannelReadModel(connection, configured);
                    rows = queryChannelQualityExport(connection, request, configured, channel);
                    fileScope = exportLabel(channel, "name", "configuration_id");
                }
                case "aliases" ->
                {
                    rows = mAliasCatalog.exportRows(connection, request, StatsCsvExport.MAX_ROWS);
                    fileScope = request.text("list") != null ? request.text("list") : "all-aliases";
                }
                default -> throw new StatsApiException(400, "Unsupported CSV dataset");
            }

            return StatsCsvExport.create(dataset, fileScope, rows);
        });
    }

    Map<String,Object> aliasLists(StatsRequest request)
    {
        return readSnapshot(connection -> mAliasCatalog.aliasLists(connection, request));
    }

    Map<String,Object> aliases(StatsRequest request)
    {
        return readSnapshot(connection -> mAliasCatalog.aliases(connection, request));
    }

    /** Public Alias List choices used by the read-only Alias inventory. */
    Map<String,Object> publicIdentityLists(StatsRequest request)
    {
        int limit = request.limit();
        int offset = request.offset();
        return readSnapshot(connection -> {
            List<Map<String,Object>> rows = queryRows(connection, """
                SELECT list.id AS alias_list_id, list.name, list.family,
                    (SELECT count(*) FROM alias WHERE alias.alias_list_id = list.id) AS alias_count,
                    (SELECT count(*) FROM configured_channel configuration
                        WHERE configuration.alias_list_id = list.id) AS correlated_channel_count
                FROM alias_list list
                ORDER BY CASE list.family WHEN 'P25' THEN 1 WHEN 'DMR' THEN 2
                    WHEN 'NXDN' THEN 3 ELSE 4 END, lower(list.name), list.id
                LIMIT ? OFFSET ?
                """, limit + 1, offset);
            rows.forEach(AliasListCapabilities::decorate);
            Map<String,Object> response = page(rows, limit, offset);
            response.put("total_count", scalarLong(connection, "SELECT count(*) FROM alias_list"));
            return response;
        });
    }

    /**
     * Returns bounded, read-only coverage for one Alias List. The selected range defines which aliases are considered
     * recently heard; zero-call and never-heard counts remain lifetime inventory facts.
     */
    Map<String,Object> publicIdentityOverview(long aliasListId, StatsRequest request)
    {
        long activeAfter = identityActivityCutoff(request);
        return readSnapshot(connection -> {
            Map<String,Object> aliasList = requirePublicAliasList(connection, aliasListId);
            List<Map<String,Object>> channels = queryRows(connection, """
                SELECT configuration.configuration_id,
                    nullif(trim(configuration.name), '') AS name,
                    nullif(trim(configuration.system_name), '') AS system_name,
                    nullif(trim(configuration.site_name), '') AS site_name,
                    configuration.channel_kind, configuration.decoder_type AS decoder,
                    system.system_key AS radio_system_key,
                    CASE configuration.decoder_type WHEN 'DMR' THEN 'DMR' WHEN 'NXDN' THEN 'NXDN'
                        WHEN 'NBFM' THEN 'NBFM' WHEN 'AM' THEN 'AM' ELSE 'P25' END AS protocol
                FROM configured_channel configuration
                LEFT JOIN receiver_channel channel ON channel.configuration_id = configuration.configuration_id
                LEFT JOIN radio_system system ON system.id = channel.radio_system_id
                WHERE configuration.alias_list_id = ?
                ORDER BY lower(coalesce(nullif(trim(configuration.system_name), ''),
                    nullif(trim(configuration.name), ''), configuration.configuration_id)),
                    lower(coalesce(nullif(trim(configuration.site_name), ''), '')),
                    configuration.configuration_id
                LIMIT 501
                """, aliasListId);
            if(channels.size() > 500)
            {
                throw new StatsApiException(413, "identity_scope_too_large",
                    "Alias List is assigned to too many channels");
            }

            for(Map<String,Object> channel: channels)
            {
                String configurationId = textValue(channel.get("configuration_id"));
                String radioSystemKey = textValue(channel.get("radio_system_key"));
                if(!configurationId.isBlank())
                {
                    WebEntityRef.put(channel, "channel_entity_ref", WebEntityRef.channel(configurationId));
                }
                if(!radioSystemKey.isBlank())
                {
                    WebEntityRef.put(channel, "radio_system_entity_ref", WebEntityRef.radioSystem(radioSystemKey));
                }
            }

            Map<String,Object> totals = first(queryRows(connection, """
                SELECT count(*) AS configured_alias_count,
                    count(CASE WHEN %1$s THEN 1 END) AS activity_eligible_alias_count,
                    count(CASE WHEN %1$s AND summary.last_evidence_ms >= ?
                        THEN 1 END) AS active_alias_count,
                    count(CASE WHEN %1$s AND coalesce(summary.logical_call_count, 0) = 0
                        THEN 1 END)
                        AS zero_call_alias_count,
                    count(CASE WHEN %1$s AND summary.last_evidence_ms IS NULL
                        THEN 1 END) AS never_heard_alias_count
                FROM alias
                LEFT JOIN alias_activity_summary summary ON summary.alias_id = alias.id
                    AND summary.activity_identity=alias.activity_identity
                WHERE alias.alias_list_id = ?
                """.formatted(StatsAliasCatalog.SUPPORTED_ALIAS_SQL), activeAfter, aliasListId),
                "Alias List was not found");

            if("NBFM".equals(aliasList.get("family")))
            {
                totals.putAll(first(queryRows(connection, """
                    SELECT coalesce(sum(call_count), 0) AS logical_call_count,
                        coalesce(sum(call_count - unmatched_call_count), 0) AS matched_logical_call_count,
                        coalesce(sum(unmatched_call_count), 0) AS unmatched_logical_call_count
                    FROM alias_list_analog_activity_summary WHERE alias_list_id = ?
                    """, aliasListId), "Alias List totals were not found"));
            }

            long systems = channels.stream().map(row -> row.get("radio_system_key"))
                .filter(java.util.Objects::nonNull).distinct().count();
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("alias_list", aliasList);
            response.put("range", identityActivityRange(request));
            response.put("active_after_ms", activeAfter);
            response.put("totals", totals);
            response.put("channels", channels);
            response.put("correlated_channel_count", channels.size());
            response.put("correlated_radio_system_count", systems);
            return response;
        });
    }

    /** Public, configuration-safe Alias inventory for one selected list. */
    Map<String,Object> publicIdentityAliases(long aliasListId, StatsRequest request)
    {
        long activeAfter = identityActivityCutoff(request);
        String type = request.text("type");
        String requestedStatus = request.text("status");
        String status = requestedStatus == null ? "all" : requestedStatus;
        if(type != null && !Set.of("talkgroup", "radio", "other").contains(type))
        {
            throw new StatsApiException(400, "invalid_parameter", "type must be talkgroup, radio, or other", "type");
        }
        if(!Set.of("all", "recent", "zero_calls", "never_heard").contains(status))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "status must be all, recent, zero_calls, or never_heard", "status");
        }
        int limit = request.limit();
        int offset = request.offset();
        String search = request.search();
        StringBuilder sql = new StringBuilder("""
            SELECT alias.id AS alias_id, alias.name, alias.description, alias.group_name AS `group`,
                CASE WHEN alias.matcher_type IN ('RADIO_ID', 'RADIO_ID_RANGE') THEN 'radio'
                    WHEN alias.matcher_type IN ('TALKGROUP', 'TALKGROUP_RANGE') THEN 'talkgroup'
                    ELSE 'other' END AS identity_type,
                alias.matcher_type,
                CASE alias.matcher_type
                    WHEN 'TALKGROUP' THEN 'Talkgroup'
                    WHEN 'TALKGROUP_RANGE' THEN 'Talkgroup range'
                    WHEN 'RADIO_ID' THEN 'Radio ID'
                    WHEN 'RADIO_ID_RANGE' THEN 'Radio ID range'
                    WHEN 'STATUS' THEN 'User status'
                    WHEN 'UNIT_STATUS' THEN 'Unit status'
                    WHEN 'TONES' THEN 'Tones'
                    WHEN 'DCS' THEN 'DCS'
                    WHEN 'ESN' THEN 'ESN'
                END AS matcher_label,
                CASE WHEN alias.matcher_type IN ('TALKGROUP_RANGE', 'RADIO_ID_RANGE')
                    THEN CAST(alias.min_value AS TEXT) || '–' || CAST(alias.max_value AS TEXT)
                    ELSE coalesce(CAST(alias.value AS TEXT), CAST(alias.numeric_value AS TEXT),
                        alias.text_value, alias.tone_sequence, '') END AS identity_display,
                alias.protocol, alias.value, alias.min_value, alias.max_value,
                CASE WHEN NOT %1$s THEN 'unsupported'
                    WHEN summary.metrics_state = 'observed' THEN 'observed'
                    WHEN alias.protocol IN ('AM', 'NBFM') AND %2$s > 0 THEN 'covered_no_evidence'
                    ELSE coalesce(summary.metrics_state, 'not_collected') END AS metrics_state,
                CASE WHEN %1$s AND alias.protocol IN ('AM', 'NBFM')
                        AND (summary.metrics_state = 'observed' OR %2$s > 0)
                    THEN coalesce(summary.logical_call_count, 0)
                    ELSE summary.logical_call_count END AS logical_call_count,
                CASE WHEN coalesce(alias.protocol, '') NOT IN ('AM', 'NBFM')
                    THEN summary.signaling_observation_count END AS signaling_observation_count,
                summary.first_evidence_ms, summary.last_evidence_ms
            FROM alias
            LEFT JOIN alias_activity_summary summary ON summary.alias_id = alias.id
                    AND summary.activity_identity=alias.activity_identity
            WHERE alias.alias_list_id = ?
            """.formatted(StatsAliasCatalog.SUPPORTED_ALIAS_SQL, StatsAliasCatalog.ANALOG_COVERAGE_COUNT_SQL));
        List<Object> parameters = new ArrayList<>(List.of(aliasListId));
        switch(status)
        {
            case "recent" ->
            {
                sql.append(" AND ").append(StatsAliasCatalog.SUPPORTED_ALIAS_SQL)
                    .append(" AND summary.last_evidence_ms >= ?");
                parameters.add(activeAfter);
            }
            case "zero_calls" -> sql.append(" AND ").append(StatsAliasCatalog.SUPPORTED_ALIAS_SQL)
                .append(" AND coalesce(summary.logical_call_count, 0) = 0");
            case "never_heard" -> sql.append(" AND ").append(StatsAliasCatalog.SUPPORTED_ALIAS_SQL)
                .append(" AND summary.last_evidence_ms IS NULL");
            default -> { }
        }
        if(type != null)
        {
            sql.append(switch(type)
            {
                case "radio" -> " AND alias.matcher_type IN ('RADIO_ID', 'RADIO_ID_RANGE')";
                case "talkgroup" -> " AND alias.matcher_type IN ('TALKGROUP', 'TALKGROUP_RANGE')";
                default -> " AND alias.matcher_type NOT IN ('TALKGROUP', 'TALKGROUP_RANGE', " +
                    "'RADIO_ID', 'RADIO_ID_RANGE')";
            });
        }
        if(search != null)
        {
            sql.append(" AND lower(alias.name || ' ' || coalesce(alias.description, '') || ' ' || " +
                "coalesce(alias.group_name, '') || ' ' || coalesce(CAST(alias.value AS TEXT), '') || ' ' || " +
                "coalesce(CAST(alias.min_value AS TEXT), '') || ' ' || " +
                "coalesce(CAST(alias.max_value AS TEXT), '') || ' ' || " +
                "coalesce(CAST(alias.numeric_value AS TEXT), '') || ' ' || " +
                "coalesce(alias.text_value, '') || ' ' || coalesce(alias.tone_sequence, '') || ' ' || " +
                "alias.matcher_type) LIKE ?");
            parameters.add(like(search));
        }
        sql.append(" ORDER BY ").append(order(request, PUBLIC_IDENTITY_ALIAS_SORT_COLUMNS, "last_evidence"))
            .append(", alias.id LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit + 1, offset);

        return readSnapshot(connection -> {
            requirePublicAliasList(connection, aliasListId);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            for(Map<String,Object> row: rows)
            {
                if(Set.of("AM", "NBFM").contains(textValue(row.get("protocol"))) &&
                    Set.of("TALKGROUP", "TALKGROUP_RANGE").contains(textValue(row.get("matcher_type"))))
                {
                    row.put("identity_origin", "configured_assignment");
                }
            }
            decoratePublicAliasEntityReferences(connection, aliasListId, rows);
            Map<String,Object> response = page(rows, limit, offset);
            response.put("range", identityActivityRange(request));
            response.put("status", status);
            return response;
        });
    }

    /**
     * Adds a canonical destination only when one exact configured identity resolves to one unambiguous page.
     * Range aliases and identifiers shared by multiple systems deliberately remain plain text instead of linking
     * to an arbitrary owner.  A zero-call exact alias can still resolve from its configured channel ownership.
     */
    private void decoratePublicAliasEntityReferences(Connection connection, long aliasListId,
                                                       List<Map<String,Object>> aliases) throws SQLException
    {
        if(aliases.isEmpty())
        {
            return;
        }

        List<WebConfiguredEntityRepository.ConfiguredChannel> channels = mConfiguredEntities.channels(connection)
            .stream().filter(channel -> channel.aliasListId() != null && channel.aliasListId() == aliasListId)
            .toList();
        Map<String,Long> assignedNumbers = new LinkedHashMap<>();
        for(Map<String,Object> row: queryRows(connection, """
            SELECT configuration_id,
                CASE WHEN json_type(config_json, '$.decodeConfiguration.talkgroup') IS NULL THEN 1
                    WHEN json_type(config_json, '$.decodeConfiguration.talkgroup') = 'integer'
                        THEN json_extract(config_json, '$.decodeConfiguration.talkgroup')
                    ELSE NULL END AS assigned_number
            FROM configured_channel
            WHERE alias_list_id = ? AND decoder_type IN ('AM', 'NBFM')
            """, aliasListId))
        {
            if(row.get("assigned_number") instanceof Number assigned)
            {
                assignedNumbers.put(textValue(row.get("configuration_id")), assigned.longValue());
            }
        }

        for(Map<String,Object> alias: aliases)
        {
            if(!(alias.get("value") instanceof Number value))
            {
                continue;
            }

            StatsApiProtocol aliasProtocol = StatsApiProtocol.fromName(textValue(alias.get("protocol")));
            Form form = "radio".equals(alias.get("identity_type")) ? Form.RADIO : Form.TALKGROUP;
            Map<String,WebEntityRef> destinations = new LinkedHashMap<>();

            for(WebConfiguredEntityRepository.ConfiguredChannel channel: channels)
            {
                if(channel.protocol() != aliasProtocol)
                {
                    continue;
                }
                if((aliasProtocol == StatsApiProtocol.AM || aliasProtocol == StatsApiProtocol.NBFM) &&
                    !Long.valueOf(value.longValue()).equals(assignedNumbers.get(channel.configurationId())))
                {
                    continue;
                }

                WebEntityRef destination;
                if(channel.channelKind() == WebConfiguredEntityRepository.ChannelKind.CONVENTIONAL)
                {
                    destination = WebEntityRef.channel(channel.configurationId());
                }
                else
                {
                    WebEntityNavigationCatalog.Channel navigation = new WebEntityNavigationCatalog.Channel(
                        channel.configurationId(), WebEntityRef.channel(channel.configurationId()),
                        channel.radioSystemKey() != null ? WebEntityRef.radioSystem(channel.radioSystemKey()) : null,
                        channel.protocolCode(), channel.addressDomainCode() != null ? channel.addressDomainCode() : 0,
                        channel.p25Wacn(), channel.p25SystemId());
                    Protocol protocol = switch(aliasProtocol)
                    {
                        case P25 -> Protocol.APCO25;
                        case DMR -> Protocol.DMR;
                        case NXDN -> Protocol.NXDN;
                        default -> Protocol.UNKNOWN;
                    };
                    destination = navigation.identity(form, protocol, value.intValue());
                }

                if(destination != null)
                {
                    destinations.put(destination.toMap().toString(), destination);
                }
            }

            if(destinations.size() == 1)
            {
                WebEntityRef.put(alias, destinations.values().iterator().next());
            }
        }
    }

    Map<String,Object> unassignedGroupIdentities(long aliasListId, StatsRequest request)
    {
        Map<String,Object> response = observedGroupIdentities(aliasListId, request, ignored -> {}, true);
        Object rows = response.get("rows");
        if(rows instanceof List<?> values)
        {
            for(Object value: values)
            {
                if(value instanceof Map<?,?> map)
                {
                    map.remove("promotion_supported");
                    map.remove("promotion_reason");
                }
            }
        }
        response.remove("include_exact");
        return response;
    }

    /** Prepares one complete, importable Alias List CSV without materializing the selection in memory. */
    AliasTransferExport.Prepared aliasTransferExport(StatsRequest request)
    {
        String scope = request.requiredText("scope");

        if(!"all".equals(scope))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "Importable configuration exports require the entire Alias List", "scope");
        }

        request.requireOnly("scope", "list", "export_token");
        String list = request.requiredText("list");
        long aliasListId;

        try
        {
            if(!list.matches("[1-9][0-9]*"))
            {
                throw new NumberFormatException();
            }

            aliasListId = Long.parseLong(list);
        }
        catch(NumberFormatException exception)
        {
            throw new StatsApiException(400, "invalid_parameter", "list must be a positive integer", "list");
        }

        try
        {
            return AliasTransferExport.prepare(aliasListId, consumer ->
                readSnapshot(connection ->
                {
                    if(queryRows(connection, "SELECT id FROM alias_list WHERE id=?", aliasListId).isEmpty())
                    {
                        throw new StatsApiException(404, "Alias List was not found");
                    }

                    mAliasCatalog.forEachAliasConfigurationBatch(connection, aliasListId,
                        AliasTransferExport.BATCH_SIZE, consumer::accept);
                    return null;
                }));
        }
        catch(IOException | SQLException exception)
        {
            mLog.warn("Unable to prepare Alias CSV export", exception);
            throw new StatsApiException(503, "export_failed", "Alias CSV export could not be prepared");
        }
    }

    AliasTransferExport.Prepared aliasTransferExport(long aliasListId)
    {
        return aliasTransferExport(new StatsRequest(Map.of("scope", "all", "list",
            Long.toString(aliasListId))));
    }

    private final java.util.concurrent.atomic.AtomicLong mAffiliationPresentationGeneration = new java.util.concurrent.atomic.AtomicLong();

    long affiliationPresentationGeneration() { return mAffiliationPresentationGeneration.get(); }

    void invalidateAliasActivitySnapshots()
    {
        mAffiliationPresentationGeneration.incrementAndGet();
    }

    List<Long> matchingAliasIds(StatsRequest request)
    {
        return readSnapshot(connection -> mAliasCatalog.matchingAliasIds(connection, request));
    }

    Map<String,Object> alias(long aliasId)
    {
        return readSnapshot(connection -> mAliasCatalog.alias(connection, aliasId));
    }

    /**
     * Returns one bounded row per observed P25, DMR, or NXDN group identity assigned to one durable Alias List.
     * The default excludes identities with an exact definition so an ordinary range cannot hide groups that still
     * need names.
     */
    Map<String,Object> observedGroupIdentities(long aliasListId, StatsRequest request)
    {
        return observedGroupIdentities(aliasListId, request, ignored -> {}, false);
    }

    /**
     * Runs the observed-group-identity query and exposes the exact immutable statement to focused query-plan diagnostics.
     */
    Map<String,Object> observedGroupIdentities(long aliasListId, StatsRequest request,
                                          Consumer<ObservedGroupIdentityQuery> queryObserver)
    {
        return observedGroupIdentities(aliasListId, request, queryObserver, false);
    }

    Map<String,Object> observedGroupIdentities(long aliasListId, StatsRequest request,
        Consumer<ObservedGroupIdentityQuery> queryObserver, boolean onlyUnassigned)
    {
        if(aliasListId <= 0)
        {
            throw new StatsApiException(400, "list is invalid");
        }

        boolean includeExact = booleanParameter(request, "include_exact", false);

        return readSnapshot(connection -> {
            Map<String,Object> aliasList = first(queryRows(connection, """
                SELECT id AS alias_list_id, name, family
                FROM alias_list
                WHERE id = ?
                """, aliasListId), "Alias list not found");
            String family = String.valueOf(aliasList.get("family"));
            AliasListCapabilities.decorate(aliasList);

            if("NBFM".equals(family))
            {
                return observedAnalogAssignments(connection, aliasList, request, queryObserver,
                    includeExact, onlyUnassigned);
            }

            if(!Set.of("P25", "DMR", "NXDN").contains(family))
            {
                throw new StatsApiException(400,
                    "Observed group discovery is available only for P25, DMR, and NXDN alias lists");
            }

            String aliasListName = String.valueOf(aliasList.get("name"));
            int protocolCode = switch(family)
            {
                case "P25" -> 1;
                case "DMR" -> 3;
                case "NXDN" -> 4;
                default -> throw new IllegalStateException();
            };
            String decoderPredicate = switch(family)
            {
                case "P25" -> "config.decoder_type LIKE 'P25%'";
                case "DMR" -> "config.decoder_type = 'DMR'";
                case "NXDN" -> "config.decoder_type = 'NXDN'";
                default -> "0";
            };
            StringBuilder sql = new StringBuilder("""
                WITH trunked_owner AS (
                    /* A native system can be shared by several saved channels.  The Alias List selects the system,
                       but no single channel owns its system-wide identity facts. */
                    SELECT system.id AS radio_system_id,
                        NULL AS channel_id, NULL AS configuration_id,
                        %s AS system_name, NULL AS channel_names, NULL AS frequency_hz
                    FROM configuration_channel config
                    JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                    JOIN radio_system system ON system.id = channel.radio_system_id
                      AND system.configuration_id IS NULL
                    WHERE config.alias_list_id = ? AND system.protocol_code = %d
                      AND system.protocol_code IN (3, 4)
                    GROUP BY system.id

                    UNION ALL

                    /* A channel-scoped fallback keeps its exact configuration owner after that receiver has been
                       promoted to a native system, so its retained history remains discoverable from the same list. */
                    SELECT system.id AS radio_system_id,
                        channel.id AS channel_id, config.configuration_id,
                        nullif(trim(config.system_name), '') AS system_name,
                        coalesce(nullif(trim(config.site_name), ''), nullif(trim(config.name), '')) AS channel_names,
                        config.primary_frequency_hz AS frequency_hz
                    FROM configuration_channel config
                    JOIN radio_system system ON system.configuration_id = config.configuration_id
                    LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                    WHERE config.alias_list_id = ? AND system.protocol_code = %d
                      AND system.protocol_code IN (3, 4)
                ), observed AS (
                    SELECT ? AS alias_list_id, ? AS alias_list_name, ? AS family,
                        system.id AS radio_system_id, system.system_key AS radio_system_key,
                        channel.id AS channel_id, config.configuration_id,
                        system.protocol_code,
                        CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                            WHEN 4 THEN 'NXDN' END AS protocol,
                        config.address_domain_code, 'TRUNKED' AS topology,
                        nullif(trim(config.system_name), '') AS system_name,
                        coalesce(nullif(trim(config.site_name), ''), nullif(trim(config.name), '')) AS channel_names,
                        system.p25_wacn AS wacn,
                        CASE system.protocol_code WHEN 1 THEN system.p25_system_id
                            WHEN 4 THEN system.nxdn_system_id END AS system_id,
                        system.dmr_network_id AS network_id,
                        system.dmr_model_code, system.nxdn_location_category_code,
                        CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
                            WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant,
                        config.primary_frequency_hz AS frequency_hz, NULL AS timeslot,
                        identity.identity_id AS native_id,
                        calls.observed_local_id AS group_identity_id,
                        identity.identity_kind_code AS group_identity_kind_code,
                        %s AS identity_key,
                        min(calls.bucket_start_ms) AS first_seen_ms,
                        max(calls.last_observed_at_ms) AS last_seen_ms,
                        sum(calls.observed_call_count) AS logical_call_count,
                        NULL AS recorded_logical_call_count,
                        NULL AS stream_submitted_logical_call_count,
                        sum(calls.encrypted_observed_call_count) AS encrypted_logical_call_count,
                        NULL AS signaling_observation_count,
                        EXISTS (SELECT 1 FROM alias definition INDEXED BY idx_alias_talkgroup_value
                            WHERE definition.alias_list_id = ? AND definition.matcher_type = 'TALKGROUP'
                              AND definition.value = calls.observed_local_id
                              AND definition.protocol IN ('APCO25', 'APCO25_PHASE2')) AS has_exact_definition
                    FROM configuration_channel config
                    CROSS JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                    CROSS JOIN radio_system system ON system.id = channel.radio_system_id
                    CROSS JOIN p25_site_call_identity_bucket calls
                        INDEXED BY idx_p25_site_call_identity_channel_time ON calls.channel_id = channel.id
                      AND calls.radio_system_id = system.id AND calls.identity_role_code = 1
                    CROSS JOIN radio_system_identity_summary identity ON identity.id = calls.identity_summary_id
                      AND identity.radio_system_id = calls.radio_system_id
                    WHERE config.alias_list_id = ? AND system.protocol_code = 1
                      AND identity.identity_kind_code IN (1, 3)
                      AND calls.observed_local_id IS NOT NULL
                    GROUP BY channel.id, identity.id, calls.observed_local_id

                    UNION ALL

                    SELECT ? AS alias_list_id, ? AS alias_list_name, ? AS family,
                        system.id AS radio_system_id, system.system_key AS radio_system_key,
                        owner.channel_id, owner.configuration_id,
                        system.protocol_code,
                        CASE system.protocol_code WHEN 3 THEN 'DMR' WHEN 4 THEN 'NXDN' END AS protocol,
                        system.address_domain_code, 'TRUNKED' AS topology,
                        owner.system_name, owner.channel_names,
                        system.p25_wacn AS wacn,
                        CASE system.protocol_code WHEN 1 THEN system.p25_system_id
                            WHEN 4 THEN system.nxdn_system_id END AS system_id,
                        system.dmr_network_id AS network_id,
                        system.dmr_model_code, system.nxdn_location_category_code,
                        CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
                            WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant,
                        owner.frequency_hz, NULL AS timeslot,
                        identity.identity_id AS native_id,
                        identity.identity_id AS group_identity_id,
                        identity.identity_kind_code AS group_identity_kind_code,
                        %s AS identity_key,
                        min(calls.bucket_start_ms) AS first_seen_ms,
                        max(calls.bucket_start_ms) AS last_seen_ms,
                        sum(calls.logical_call_count) AS logical_call_count,
                        sum(calls.recorded_output_count) AS recorded_logical_call_count,
                        sum(calls.streamed_output_count) AS stream_submitted_logical_call_count,
                        sum(calls.encrypted_logical_call_count) AS encrypted_logical_call_count,
                        NULL AS signaling_observation_count,
                        EXISTS (SELECT 1 FROM alias definition INDEXED BY idx_alias_talkgroup_value
                            WHERE definition.alias_list_id = ? AND definition.matcher_type = 'TALKGROUP'
                              AND definition.value = identity.identity_id
                              AND definition.protocol = CASE system.protocol_code WHEN 3 THEN 'DMR' ELSE 'NXDN' END)
                            AS has_exact_definition
                    FROM trunked_owner owner
                    JOIN radio_system system ON system.id = owner.radio_system_id
                    JOIN trunked_logical_call_identity_bucket calls ON calls.radio_system_id = system.id
                      AND calls.identity_role_code = 1
                    JOIN radio_system_identity_summary identity ON identity.id = calls.identity_summary_id
                      AND identity.radio_system_id = calls.radio_system_id
                    WHERE system.protocol_code IN (3, 4) AND identity.identity_kind_code IN (1, 3)
                    GROUP BY system.id, identity.id, owner.channel_id, owner.configuration_id,
                        owner.system_name, owner.channel_names, owner.frequency_hz

                    UNION ALL

                    SELECT ? AS alias_list_id, ? AS alias_list_name, ? AS family,
                        NULL AS radio_system_id, NULL AS radio_system_key,
                        channel.id AS channel_id, config.configuration_id,
                        %d AS protocol_code, ? AS protocol,
                        config.address_domain_code, 'CONVENTIONAL' AS topology,
                        coalesce(nullif(trim(config.system_name), ''), nullif(trim(config.name), '')) AS system_name,
                        nullif(trim(config.name), '') AS channel_names,
                        NULL AS wacn, NULL AS system_id, NULL AS network_id,
                        NULL AS dmr_model_code, NULL AS nxdn_location_category_code, NULL AS variant,
                        config.primary_frequency_hz AS frequency_hz, NULL AS timeslot,
                        bucket.identity_id AS native_id, bucket.identity_id AS group_identity_id,
                        bucket.identity_kind_code AS group_identity_kind_code, NULL AS identity_key,
                        min(bucket.bucket_start_ms) AS first_seen_ms,
                        max(bucket.bucket_start_ms) AS last_seen_ms,
                        sum(bucket.call_count) AS logical_call_count,
                        sum(bucket.recorded_count) AS recorded_logical_call_count,
                        sum(bucket.streamed_count) AS stream_submitted_logical_call_count,
                        sum(bucket.encrypted_count) AS encrypted_logical_call_count,
                        NULL AS signaling_observation_count,
                        EXISTS (SELECT 1 FROM alias definition INDEXED BY idx_alias_talkgroup_value
                            WHERE definition.alias_list_id = ? AND definition.matcher_type = 'TALKGROUP'
                              AND definition.value = bucket.identity_id
                              AND ((%d = 1 AND definition.protocol IN ('APCO25', 'APCO25_PHASE2'))
                                OR (%d = 3 AND definition.protocol = 'DMR')
                                OR (%d = 4 AND definition.protocol = 'NXDN'))) AS has_exact_definition
                    FROM conventional_call_identity_bucket bucket
                    JOIN receiver_channel channel ON channel.id = bucket.channel_id
                    JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                    WHERE config.alias_list_id = ? AND config.channel_kind = 'CONVENTIONAL'
                      AND %s AND config.decoder_type <> 'DMR' AND bucket.identity_role_code = 1
                      AND bucket.identity_kind_code IN (1, 3)
                    GROUP BY channel.id, bucket.identity_kind_code, bucket.identity_id

                    UNION ALL

                    /* A conventional DMR carrier has two independent timeslots.  Keep each carrier/slot observation
                       separate instead of collapsing equal talkgroup numbers into one ambiguous row. */
                    SELECT ? AS alias_list_id, ? AS alias_list_name, ? AS family,
                        NULL AS radio_system_id, NULL AS radio_system_key,
                        channel.id AS channel_id, config.configuration_id,
                        3 AS protocol_code, 'DMR' AS protocol,
                        config.address_domain_code, 'CONVENTIONAL' AS topology,
                        coalesce(nullif(trim(config.system_name), ''), nullif(trim(config.name), '')) AS system_name,
                        nullif(trim(config.name), '') AS channel_names,
                        NULL AS wacn, NULL AS system_id, NULL AS network_id,
                        NULL AS dmr_model_code, NULL AS nxdn_location_category_code, NULL AS variant,
                        summary.frequency_hz, summary.timeslot,
                        summary.talkgroup_id AS native_id, summary.talkgroup_id AS group_identity_id,
                        1 AS group_identity_kind_code, NULL AS identity_key,
                        summary.first_seen_ms, summary.last_seen_ms,
                        summary.call_count AS logical_call_count,
                        NULL AS recorded_logical_call_count,
                        NULL AS stream_submitted_logical_call_count,
                        summary.encrypted_count AS encrypted_logical_call_count,
                        NULL AS signaling_observation_count,
                        EXISTS (SELECT 1 FROM alias definition INDEXED BY idx_alias_talkgroup_value
                            WHERE definition.alias_list_id = ? AND definition.matcher_type = 'TALKGROUP'
                              AND definition.value = summary.talkgroup_id AND definition.protocol = 'DMR')
                            AS has_exact_definition
                    FROM dmr_conventional_talkgroup_summary summary
                    JOIN receiver_channel channel ON channel.id = summary.channel_id
                    JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                    WHERE %d = 3 AND config.alias_list_id = ?
                      AND config.channel_kind = 'CONVENTIONAL' AND config.decoder_type = 'DMR'
                )
                """.formatted(StatsSystemNameResolver.displayNameSql("system"), protocolCode, protocolCode, IDENTITY_KEY_SQL.formatted("identity"),
                    IDENTITY_KEY_SQL.formatted("identity"), protocolCode, protocolCode,
                    protocolCode, protocolCode, decoderPredicate, protocolCode));
            List<Object> parameters = new ArrayList<>(List.of(
                aliasListId, aliasListId,
                aliasListId, aliasListName, family, aliasListId, aliasListId,
                aliasListId, aliasListName, family, aliasListId,
                aliasListId, aliasListName, family, family, aliasListId, aliasListId,
                aliasListId, aliasListName, family, aliasListId, aliasListId));

            if(onlyUnassigned)
            {
                String protocols = "P25".equals(family) ? "('APCO25', 'APCO25_PHASE2')" : "('" + family + "')";
                sql.append("""
                    , unassigned_ranges AS MATERIALIZED (
                        SELECT DISTINCT min_value, max_value FROM alias
                        WHERE alias_list_id = ? AND matcher_type = 'TALKGROUP_RANGE'
                          AND protocol IN %s AND min_value <= max_value
                    )
                    """.formatted(protocols));
                parameters.add(aliasListId);
            }
            sql.append(" SELECT observed.*, count(*) OVER () AS result_total_count FROM observed WHERE 1 = 1");

            if(!includeExact || onlyUnassigned)
            {
                sql.append(" AND has_exact_definition = 0");
            }

            if(onlyUnassigned)
            {
                sql.append("""
                     AND NOT EXISTS (
                       SELECT 1 FROM unassigned_ranges coverage
                       WHERE observed.group_identity_id BETWEEN coverage.min_value AND coverage.max_value)
                    """);
            }

            if(request.search() != null)
            {
                sql.append("""
                     AND lower(coalesce(system_name, '') || ' ' || coalesce(channel_names, '') || ' ' ||
                       coalesce(radio_system_key, '') || ' ' || coalesce(configuration_id, '') || ' ' ||
                       protocol || ' ' || topology || ' ' ||
                       CASE group_identity_kind_code WHEN 1 THEN 'talkgroup'
                           WHEN 3 THEN 'patch group' ELSE '' END || ' ' ||
                       CAST(group_identity_id AS TEXT) || ' ' ||
                       coalesce(identity_key, '') || ' ' || coalesce(CAST(native_id AS TEXT), '') || ' ' ||
                       coalesce(CAST(frequency_hz AS TEXT), '') || ' ' ||
                       coalesce(CAST(timeslot AS TEXT), '')) LIKE ?
                    """);
                parameters.add(like(request.search()));
            }

            sql.append(" ORDER BY ").append(order(request, OBSERVED_GROUP_IDENTITY_SORT_COLUMNS, "last_seen"))
                .append(", last_seen_ms DESC, topology, protocol_code, coalesce(radio_system_key, configuration_id), ")
                .append("group_identity_kind_code, group_identity_id, identity_key, ")
                .append("coalesce(frequency_hz, 0), coalesce(timeslot, 0) LIMIT ? OFFSET ?");
            addPageParameters(parameters, request);
            ObservedGroupIdentityQuery query = new ObservedGroupIdentityQuery(sql.toString(), parameters);
            queryObserver.accept(query);
            List<Map<String,Object>> rows = queryRows(connection, query.sql(), query.parameters().toArray());
            mAliasResolver.resolveObservedGroupIdentities(connection, rows);

            long totalCount = rows.isEmpty() ? 0 : ((Number)rows.getFirst()
                .getOrDefault("result_total_count", 0)).longValue();
            long countsAsOfMilliseconds = System.currentTimeMillis();

            for(Map<String,Object> row: rows)
            {
                row.put("counts_as_of_ms", countsAsOfMilliseconds);
                row.remove("has_exact_definition");
                row.remove("result_total_count");
                String radioSystemKey = textValue(row.get("radio_system_key"));
                String configurationId = textValue(row.get("configuration_id"));
                if(!radioSystemKey.isBlank())
                {
                    WebEntityRef.put(row, "radio_system_entity_ref", WebEntityRef.radioSystem(radioSystemKey));
                    WebEntityRef.put(row, identityReference(row,
                        (int)number(row.get("group_identity_kind_code")), textValue(row.get("identity_key"))));
                }
                if(!configurationId.isBlank())
                {
                    WebEntityRef channelReference = WebEntityRef.channel(configurationId);
                    WebEntityRef.put(row, "channel_entity_ref", channelReference);
                    if(row.get(WebEntityRef.FIELD) == null)
                    {
                        WebEntityRef.put(row, channelReference);
                    }
                }
            }

            Map<String,Object> response = page(rows, request);
            response.put("total_count", totalCount);
            response.put("alias_list", aliasList);
            response.put("include_exact", includeExact);
            response.put("counts_as_of_ms", countsAsOfMilliseconds);
            return response;
        });
    }

    /**
     * Analog discovery is configuration coverage over calls already received. The number is assigned locally,
     * and the saved call-time list remains its owner even after the source channel is assigned to another list.
     */
    private Map<String,Object> observedAnalogAssignments(Connection connection, Map<String,Object> aliasList,
        StatsRequest request, Consumer<ObservedGroupIdentityQuery> queryObserver, boolean includeExact,
        boolean onlyUnassigned) throws SQLException
    {
        long aliasListId = number(aliasList.get("alias_list_id"));
        String matchPredicate = """
            definition.alias_list_id = observed.alias_list_id AND definition.protocol = observed.protocol
              AND ((definition.matcher_type = 'TALKGROUP' AND definition.value = observed.group_identity_id)
                OR (definition.matcher_type = 'TALKGROUP_RANGE'
                  AND observed.group_identity_id BETWEEN definition.min_value AND definition.max_value))
            """;
        StringBuilder sql = new StringBuilder("""
            WITH observed AS (
                SELECT summary.alias_list_id, list.name AS alias_list_name, list.family,
                    NULL AS radio_system_id, NULL AS radio_system_key, NULL AS channel_id,
                    summary.channel_configuration_id AS configuration_id, summary.protocol_code,
                    CASE summary.protocol_code WHEN 10 THEN 'NBFM' WHEN 11 THEN 'AM' END AS protocol,
                    'CONVENTIONAL' AS topology, 'configured_assignment' AS identity_origin,
                    nullif(trim(config.system_name), '') AS system_name,
                    nullif(trim(config.name), '') AS channel_names,
                    config.primary_frequency_hz AS frequency_hz, NULL AS timeslot,
                    summary.assigned_talkgroup, summary.assigned_talkgroup AS native_id,
                    summary.assigned_talkgroup AS group_identity_id, 1 AS group_identity_kind_code,
                    NULL AS identity_key, summary.first_seen_ms, summary.last_seen_ms,
                    summary.call_count AS logical_call_count,
                    summary.unmatched_call_count AS unmatched_logical_call_count,
                    summary.recorded_count AS recorded_logical_call_count,
                    summary.streamed_count AS stream_submitted_logical_call_count,
                    NULL AS encrypted_logical_call_count, NULL AS signaling_observation_count,
                    NULL AS grant_observation_count, NULL AS join_observation_count,
                    NULL AS emergency_observation_count, NULL AS register_observation_count
                FROM alias_list_analog_activity_summary summary
                JOIN alias_list list ON list.id = summary.alias_list_id
                JOIN configuration_channel config
                  ON config.configuration_id = summary.channel_configuration_id
                WHERE summary.alias_list_id = ? AND summary.call_count > 0
            ) SELECT observed.*, count(*) OVER () AS result_total_count FROM observed WHERE 1 = 1
            """);
        List<Object> parameters = new ArrayList<>(List.of(aliasListId));
        if(!includeExact || onlyUnassigned)
        {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM alias definition WHERE ")
                .append(matchPredicate).append(')');
        }
        if(request.search() != null)
        {
            sql.append("""
                 AND (lower(coalesce(system_name, '') || ' ' || coalesce(channel_names, '') || ' ' ||
                   configuration_id || ' ' || protocol || ' assigned number ' ||
                   CAST(group_identity_id AS TEXT) || ' ' || coalesce(CAST(frequency_hz AS TEXT), '')) LIKE ?
                   OR EXISTS (SELECT 1 FROM alias definition WHERE
                """).append(matchPredicate).append("""
                     AND lower(definition.name || ' ' || coalesce(definition.group_name, '') || ' ' ||
                       coalesce(definition.description, '')) LIKE ?))
                """);
            parameters.add(like(request.search()));
            parameters.add(like(request.search()));
        }
        String countSql = sql.toString().replace(
            "SELECT observed.*, count(*) OVER () AS result_total_count FROM observed WHERE 1 = 1",
            "SELECT count(*) AS result_total_count FROM observed WHERE 1 = 1");
        List<Object> countParameters = List.copyOf(parameters);
        sql.append(" ORDER BY ").append(order(request, OBSERVED_GROUP_IDENTITY_SORT_COLUMNS, "last_seen"))
            .append(", configuration_id, protocol_code, group_identity_id LIMIT ? OFFSET ?");
        addPageParameters(parameters, request);
        ObservedGroupIdentityQuery query = new ObservedGroupIdentityQuery(sql.toString(), parameters);
        queryObserver.accept(query);
        List<Map<String,Object>> rows = queryRows(connection, query.sql(), query.parameters().toArray());
        mAliasResolver.resolveObservedGroupIdentities(connection, rows);
        long totalCount = rows.isEmpty() ? 0 : number(rows.getFirst().get("result_total_count"));
        if(rows.isEmpty() && request.offset() > 0)
        {
            // A newly added alias may shrink the result while the browser is on a later page.
            totalCount = scalarLong(connection, countSql, countParameters.toArray());
        }
        long countsAsOfMilliseconds = System.currentTimeMillis();
        for(Map<String,Object> row: rows)
        {
            row.put("counts_as_of_ms", countsAsOfMilliseconds);
            row.remove("result_total_count");
            WebEntityRef channel = WebEntityRef.channel(textValue(row.get("configuration_id")));
            WebEntityRef.put(row, "channel_entity_ref", channel);
            WebEntityRef.put(row, channel);
        }
        Map<String,Object> response = page(rows, request);
        response.put("total_count", totalCount);
        response.put("alias_list", aliasList);
        response.put("include_exact", includeExact);
        response.put("counts_as_of_ms", countsAsOfMilliseconds);
        return response;
    }

    /** Exact statement and bindings used by the observed-group-identity read model. */
    record ObservedGroupIdentityQuery(String sql, List<Object> parameters)
    {
        ObservedGroupIdentityQuery
        {
            parameters = List.copyOf(parameters);
        }
    }

    /** Exact statement and bindings used by a radio-system group or radio directory page. */
    record IdentityDirectoryQuery(String sql, List<Object> parameters)
    {
        IdentityDirectoryQuery
        {
            parameters = List.copyOf(parameters);
        }
    }

    /**
     * Latest quality snapshot for every known monitored trunked channel. A left join deliberately retains channels
     * that have not produced a quality sample yet; their measurement columns remain null in JSON/CSV.
     */
    private static List<Map<String,Object>> querySignalHealthExport(Connection connection, int limit)
        throws SQLException
    {
        return querySignalHealthExport(connection, limit, "configuration_channel");
    }

    private static List<Map<String,Object>> querySignalHealthExport(Connection connection, int limit,
                                                                   String channelOwnerView)
        throws SQLException
    {
        List<Map<String,Object>> rows = queryRows(connection, """
            SELECT site.*, quality.frequency_hz AS quality_frequency_hz,
                quality.observed_at_ms AS last_observed_ms, quality.signal_dbfs,
                quality.average_signal_dbfs, quality.minimum_signal_dbfs, quality.maximum_signal_dbfs,
                quality.decode_health_pct, quality.valid_frames, quality.invalid_frames,
                quality.corrected_bits, quality.sync_loss_bits, quality.dropped_bits,
                quality.last_valid_decode_ms
            FROM (
                %s
            ) site
            LEFT JOIN trunked_control_channel_quality quality ON quality.channel_id = site.channel_id AND
                (quality.frequency_hz, quality.bucket_start_ms) = (
                    SELECT candidate.frequency_hz, candidate.bucket_start_ms
                    FROM trunked_control_channel_quality candidate
                    WHERE candidate.channel_id = site.channel_id
                    ORDER BY candidate.observed_at_ms DESC, candidate.frequency_hz DESC
                    LIMIT 1
                )
            ORDER BY lower(coalesce(site.name, site.configuration_id)), site.configuration_id
            LIMIT ?
            """.formatted(qualityChannelSelect(channelOwnerView)), limit);
        long now = System.currentTimeMillis();

        for(Map<String,Object> row: rows)
        {
            if(row.get("last_observed_ms") instanceof Number observed)
            {
                row.put("sample_age_seconds", Math.max(0, (now - observed.longValue()) / 1_000L));
            }

            row.remove("channel_id");
            row.remove("radio_system_id");
        }

        return rows;
    }

    /**
     * Chart-compatible bounded quality export.  Signal and health percentages are aggregated; rolling 30-second
     * frame/bit counters are intentionally omitted because summing overlapping windows would produce false totals.
     */
    private List<Map<String,Object>> queryChannelQualityExport(Connection connection, StatsRequest request,
        WebConfiguredEntityRepository.ConfiguredChannel configured, Map<String,Object> channel) throws SQLException
    {
        String range = request.requiredText("range").toLowerCase();
        long requestedMilliseconds = switch(range)
        {
            case "1h" -> HOUR_MILLISECONDS;
            case "6h" -> 6L * HOUR_MILLISECONDS;
            case "24h" -> DAY_MILLISECONDS;
            case "7d" -> 7L * DAY_MILLISECONDS;
            case "30d" -> 30L * DAY_MILLISECONDS;
            default -> throw new StatsApiException(400, "range must be one of 1h, 6h, 24h, 7d, or 30d");
        };
        long retentionMilliseconds = Math.max(1,
            mUserPreferences.getApplicationPreference().getStatsLoggingRetentionDays()) * DAY_MILLISECONDS;
        long rangeMilliseconds = Math.min(requestedMilliseconds, retentionMilliseconds);
        Integer requestedPoints = request.optionalInt("points");
        int targetPoints = requestedPoints != null ? requestedPoints : QUALITY_DEFAULT_POINTS;

        if(targetPoints < QUALITY_MINIMUM_POINTS || targetPoints > QUALITY_MAXIMUM_POINTS)
        {
            throw new StatsApiException(400, "invalid_parameter", "points must be between " +
                QUALITY_MINIMUM_POINTS + " and " + QUALITY_MAXIMUM_POINTS, "points");
        }
        long rawBucketMilliseconds = Math.max(1,
            (rangeMilliseconds + targetPoints - 1) / targetPoints);
        long bucketMilliseconds = Math.max(QUALITY_BUCKET_MILLISECONDS,
            ((rawBucketMilliseconds + QUALITY_BUCKET_MILLISECONDS - 1) / QUALITY_BUCKET_MILLISECONDS) *
                QUALITY_BUCKET_MILLISECONDS);
        long toMilliseconds = System.currentTimeMillis();
        long fromMilliseconds = toMilliseconds - rangeMilliseconds;
        List<Map<String,Object>> rows = queryRows(connection, """
            SELECT (observed_at_ms / ?) * ? AS time_ms,
                avg(average_signal_dbfs) AS average_signal_dbfs,
                min(minimum_signal_dbfs) AS minimum_signal_dbfs,
                max(maximum_signal_dbfs) AS maximum_signal_dbfs,
                avg(decode_health_pct) AS decode_health_pct,
                min(decode_health_pct) AS minimum_decode_health_pct,
                max(decode_health_pct) AS maximum_decode_health_pct,
                CASE WHEN min(frequency_hz) = max(frequency_hz) THEN min(frequency_hz) END AS frequency_hz,
                count(DISTINCT frequency_hz) AS frequency_count, count(*) AS sample_count,
                max(observed_at_ms) AS last_observed_ms
            FROM trunked_control_channel_quality INDEXED BY idx_trunked_control_quality_channel_time
            WHERE channel_id = ? AND observed_at_ms >= ? AND observed_at_ms <= ?
            GROUP BY time_ms
            ORDER BY time_ms
            LIMIT ?
            """, bucketMilliseconds, bucketMilliseconds, configured.channelId(), fromMilliseconds, toMilliseconds,
            targetPoints + 2);

        if(rows.size() > targetPoints + 1)
        {
            throw new StatsApiException(413, "Channel quality export exceeds the bounded point limit");
        }

        for(Map<String,Object> row: rows)
        {
            row.put("configuration_id", configured.configurationId());
            row.put("radio_system_key", channel.get("radio_system_key"));
            row.put("range", range);
            row.put("bucket_ms", bucketMilliseconds);
            row.put("bucket_end_ms", number(row.get("time_ms")) + bucketMilliseconds);
            row.put("protocol", StatsApiProtocol.fromCode(number(channel.get("protocol_code"))).name());
            row.put("system_name", channel.get("system_name"));
            row.put("site_name", channel.get("site_name"));
            row.put("name", channel.get("name"));
            for(String field: List.of("wacn", "system_id", "network_id", "rfss", "site", "site_id", "nac",
                "ran"))
            {
                row.put(field, channel.get(field));
            }
        }

        return rows;
    }

    private static void addExportMetadata(List<Map<String,Object>> rows, Map<String,Object> metadata)
    {
        for(Map<String,Object> row: rows)
        {
            for(Map.Entry<String,Object> entry: metadata.entrySet())
            {
                //The row owns observed/foreign identity.  Export context may fill only fields the row did not
                //project; an explicit null is still meaningful and must not be replaced.
                if(!row.containsKey(entry.getKey()))
                {
                    row.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static Map<String,Object> sourceChannelExportMetadata(Map<String,Object> metadata)
    {
        Map<String,Object> source = new LinkedHashMap<>();
        metadata.forEach((field, value) -> source.put("source_" + field, value));
        return source;
    }

    private static Map<String,Object> channelIdentityExportMetadata(
        WebConfiguredEntityRepository.ConfiguredChannel configured)
    {
        Map<String,Object> metadata = new LinkedHashMap<>();
        metadata.put("protocol_code", configured.protocolCode());
        metadata.put("configuration_id", configured.configurationId());
        if(configured.radioSystemKey() != null)
        {
            metadata.put("radio_system_key", configured.radioSystemKey());
        }
        if(configured.aliasListId() != null)
        {
            metadata.put("alias_list_id", configured.aliasListId());
        }
        if(configured.aliasListName() != null)
        {
            metadata.put("alias_list_name", configured.aliasListName());
        }
        return metadata;
    }

    private static String exportLabel(Map<String,Object> values, String preferredKey, String fallbackKey)
    {
        String preferred = textValue(values.get(preferredKey));
        return !preferred.isBlank() ? preferred : textValue(values.get(fallbackKey));
    }

    private static String textValue(Object value)
    {
        return value != null ? String.valueOf(value) : "";
    }

    private Map<String,Object> channelExportMetadata(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured)
        throws SQLException
    {
        Map<String,Object> channel = configured.channelKind() == WebConfiguredEntityRepository.ChannelKind.TRUNKED ?
            configuredTrunkedChannelReadModel(connection, configured) : configured.toApiMap();
        Map<String,Object> metadata = new LinkedHashMap<>();
        metadata.put("configuration_id", configured.configurationId());
        metadata.put("name", textValue(channel.get("name")));
        metadata.put("protocol", configured.protocol().wireName());
        metadata.put("radio_system_key", textValue(channel.get("radio_system_key")));
        metadata.put("system_name", textValue(channel.get("system_name")));
        metadata.put("site_name", textValue(channel.get("site_name")));
        for(String field: List.of("wacn", "system_id", "network_id", "rfss", "site_id", "nac", "ran"))
        {
            metadata.put(field, channel.get(field) != null ? channel.get(field) : "");
        }
        return metadata;
    }

    /**
     * Builds one configuration-owned site row and overlays optional retained observations.  Reapplying the configured
     * values last prevents learned labels from replacing administrator-owned names or canonical identity.
     */
    private static Map<String,Object> configuredTrunkedChannelReadModel(
        Connection connection, WebConfiguredEntityRepository.ConfiguredChannel configured) throws SQLException
    {
        int protocolCode = configured.protocolCode();
        Map<String,Object> channel = configured.toApiMap();
        List<Map<String,Object>> observations = configured.channelId() == null ? List.of() :
            protocolCode == StatsApiProtocol.P25.databaseCode() ?
            queryRows(connection, trunkedChannelSelect() + " WHERE site.channel_id = ?", configured.channelId()) :
            protocolCode == StatsApiProtocol.DMR.databaseCode() ||
                protocolCode == StatsApiProtocol.NXDN.databaseCode() ?
                queryRows(connection, trunkedSiteSelect() +
                    " WHERE site.channel_id = ? AND site.protocol_code = ?", configured.channelId(), protocolCode) :
                List.of();

        if(!observations.isEmpty())
        {
            channel.putAll(observations.getFirst());
        }

        channel.putAll(configured.toApiMap());
        return channel;
    }

    Map<String,Object> dashboard()
    {
        return read(connection -> {
            Map<String,Object> dashboard = new LinkedHashMap<>();
            dashboard.put("last_seen_ms", scalarLong(connection, DASHBOARD_LAST_SEEN_SQL));

            long now = System.currentTimeMillis();
            long firstIdentityHour = Math.floorDiv(now, HOUR_MILLISECONDS) * HOUR_MILLISECONDS -
                (DASHBOARD_HOURS - 1L) * HOUR_MILLISECONDS;
            dashboard.put("top_destinations", topCallIdentities(connection, IDENTITY_ROLE_DESTINATION,
                firstIdentityHour, now));
            dashboard.put("top_sources", topCallIdentities(connection, IDENTITY_ROLE_SOURCE,
                firstIdentityHour, now));
            dashboard.put("call_activity", callActivity(connection));
            dashboard.put("source_activity_24h", sourceActivity24Hours(connection));
            return dashboard;
        });
    }

    /** Main needs current quality and configured navigation, never identity rankings or activity history. */
    Map<String,Object> dashboardMain(List<ChannelAdministrationService.ChannelSummary> currentChannels)
    {
        return readSnapshot(connection -> {
            Map<String,Map<String,Object>> configured = new LinkedHashMap<>();
            queryRows(connection, """
                SELECT config.configuration_id, system.system_key AS radio_system_key,
                    system.protocol_code
                FROM configured_channel config
                LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                LEFT JOIN radio_system system ON system.id = channel.radio_system_id
                """).forEach(channel -> configured.put(String.valueOf(channel.get("configuration_id")), channel));
            Map<String,Map<String,Object>> byConfiguration = new LinkedHashMap<>();
            Map<String,Map<String,Object>> systems = new LinkedHashMap<>();
            Map<String,List<Map<String,Object>>> children = new LinkedHashMap<>();
            List<Map<String,Object>> conventional = new ArrayList<>();

            for(var channel: currentChannels)
            {
                Map<String,Object> row = new LinkedHashMap<>();
                row.put("configuration_id", channel.configurationId());
                row.put("name", channel.name());
                row.put("system_name", channel.system());
                row.put("site_name", channel.site());
                row.put("protocol_label", channel.protocolLabel());
                row.put("channel_kind", channel.channelKind());
                row.put("frequencies_hz", channel.frequenciesHz());
                row.put("display_frequency_hz", channel.displayFrequencyHz());
                row.put("display_frequency_source", channel.displayFrequencySource());
                row.put("processing_state", channel.processingState().name());
                row.put("alias_list_id", channel.aliasListId());
                row.put("alias_list_name", channel.aliasListName());
                if(channel.remoteOrigin() != null) row.put("remote_origin", channel.remoteOrigin());
                byConfiguration.put(channel.configurationId(), row);
                if(!"TRUNKED".equals(channel.channelKind()))
                {
                    if("CONVENTIONAL".equals(channel.channelKind())) conventional.add(row);
                    continue;
                }

                var owner = configured.get(channel.configurationId());
                String systemKey = owner != null ? (String)owner.get("radio_system_key") : null;
                String key = systemKey != null ? systemKey : channel.protocolId() + ":" +
                    (channel.system() != null && !channel.system().isBlank() ?
                        channel.system().strip().toLowerCase(Locale.ROOT) : channel.configurationId());
                systems.computeIfAbsent(key, ignored -> {
                    Map<String,Object> group = new LinkedHashMap<>();
                    group.put("system_name", channel.system());
                    group.put("protocol_label", owner != null && owner.get("protocol_code") instanceof Number code ?
                        StatsApiProtocol.fromCode(code.intValue()).wireName().toUpperCase(Locale.ROOT) :
                        channel.protocolLabel());
                    if(systemKey != null)
                    {
                        group.put("radio_system_key", systemKey);
                        WebEntityRef.put(group, WebEntityRef.radioSystem(systemKey));
                    }
                    return group;
                });
                children.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            }

            systems.forEach((key, system) -> {
                List<Map<String,Object>> sites = children.get(key);
                system.put("children", sites);
                Map<Object,Map<String,Object>> aliases = new LinkedHashMap<>();
                sites.forEach(site -> {
                    if(site.get("alias_list_name") != null)
                        aliases.putIfAbsent(site.get("alias_list_id"), Map.of("id", site.get("alias_list_id"),
                            "name", site.get("alias_list_name")));
                });
                system.put("alias_lists", List.copyOf(aliases.values()));
            });

            List<Map<String,Object>> quality = querySignalHealthExport(connection, Math.max(1, configured.size()),
                "configured_channel")
                .stream().filter(row -> "TRUNKED".equals(row.get("channel_kind"))).toList();
            quality.forEach(row -> {
                Map<String,Object> current = byConfiguration.get(row.get("configuration_id"));
                if(current != null && current.containsKey("remote_origin"))
                    row.put("remote_origin", current.get("remote_origin"));
            });
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("quality", Map.of("current", quality));
            response.put("directory", Map.of("systems", List.copyOf(systems.values()), "channels", conventional));
            return dashboardMainFields(new StatsSystemNameResolver(connection).enrichMap(response));
        });
    }

    /** Preserve shared friendly-name resolution, then send only the Main cards' fields. */
    @SuppressWarnings("unchecked")
    private static Map<String,Object> dashboardMainFields(Map<String,Object> response)
    {
        Map<String,Object> quality = (Map<String,Object>)response.get("quality");
        ((List<Map<String,Object>>)quality.get("current")).forEach(row -> row.keySet().retainAll(MAIN_QUALITY_FIELDS));
        Map<String,Object> directory = (Map<String,Object>)response.get("directory");
        ((List<Map<String,Object>>)directory.get("systems")).forEach(system -> {
            system.keySet().retainAll(MAIN_SYSTEM_FIELDS);
            ((List<Map<String,Object>>)system.get("children"))
                .forEach(row -> row.keySet().retainAll(MAIN_CHANNEL_FIELDS));
        });
        ((List<Map<String,Object>>)directory.get("channels")).forEach(row -> {
            row.keySet().retainAll(MAIN_CHANNEL_FIELDS);
            row.remove("display_frequency_hz");
            row.remove("display_frequency_source");
        });
        return response;
    }

    /**
     * Returns a bounded, protocol-neutral directory of recently active group and radio identities.  The directory
     * reuses the same compact summaries and Alias resolution as the dashboard; it never creates a second activity
     * store or exposes Alias actions and output rules.
     */
    Map<String,Object> identityDirectory(StatsRequest request)
    {
        ActivityRange range = activityRange(request);
        int limit = request.limit();
        int offset = request.offset();

        return readSnapshot(connection -> {
            long now = System.currentTimeMillis();
            long from = now - range.milliseconds();
            List<Map<String,Object>> destinations = callIdentityRows(connection, IDENTITY_ROLE_DESTINATION,
                from, now, IDENTITY_DIRECTORY_CANDIDATE_LIMIT);
            List<Map<String,Object>> sources = callIdentityRows(connection, IDENTITY_ROLE_SOURCE,
                from, now, IDENTITY_DIRECTORY_CANDIDATE_LIMIT);
            List<Map<String,Object>> rows = new ArrayList<>();

            destinations.stream().filter(row -> {
                int kind = (int)number(row.get("identity_kind_code"));
                return kind == IDENTITY_KIND_TALKGROUP || kind == IDENTITY_KIND_PATCH_GROUP;
            }).forEach(rows::add);
            sources.stream().filter(row -> number(row.get("identity_kind_code")) == IDENTITY_KIND_RADIO)
                .forEach(rows::add);
            rows.sort((left, right) -> {
                int recent = Long.compare(number(right.get("last_active_ms")),
                    number(left.get("last_active_ms")));
                if(recent != 0)
                {
                    return recent;
                }
                int calls = Long.compare(number(right.get("logical_call_count")),
                    number(left.get("logical_call_count")));
                if(calls != 0)
                {
                    return calls;
                }
                return Long.compare(number(left.get("native_id")), number(right.get("native_id")));
            });

            int fromIndex = Math.min(offset, rows.size());
            int toIndex = Math.min(rows.size(), fromIndex + limit + 1);
            Map<String,Object> response = page(new ArrayList<>(rows.subList(fromIndex, toIndex)), limit, offset);
            @SuppressWarnings("unchecked")
            List<Map<String,Object>> visible = (List<Map<String,Object>>)response.get("rows");
            enrichCallIdentities(connection, visible.stream()
                .filter(row -> number(row.get("identity_kind_code")) != IDENTITY_KIND_RADIO).toList(),
                IDENTITY_ROLE_DESTINATION);
            enrichCallIdentities(connection, visible.stream()
                .filter(row -> number(row.get("identity_kind_code")) == IDENTITY_KIND_RADIO).toList(),
                IDENTITY_ROLE_SOURCE);
            response.put("total_count", rows.size());
            response.put("range", range.label());
            response.put("candidate_limit_reached", destinations.size() >= IDENTITY_DIRECTORY_CANDIDATE_LIMIT ||
                sources.size() >= IDENTITY_DIRECTORY_CANDIDATE_LIMIT);
            return response;
        });
    }

    Map<String,Object> qualityHistory(StatsRequest request)
    {
        return qualityHistory(request, null);
    }

    private Map<String,Object> qualityHistory(StatsRequest request,
        WebConfiguredEntityRepository.ConfiguredChannel selected)
    {
        boolean includeHistory = request.booleanValue("include_history", selected != null);

        if(selected == null && includeHistory)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "include_history is available for one selected channel", "include_history");
        }
        String range = request.text("range");
        range = range != null ? range.toLowerCase() : "6h";
        long requestedRangeMilliseconds = switch(range)
        {
            case "1h" -> HOUR_MILLISECONDS;
            case "6h" -> 6L * HOUR_MILLISECONDS;
            case "24h" -> DAY_MILLISECONDS;
            case "7d" -> 7L * DAY_MILLISECONDS;
            case "30d" -> 30L * DAY_MILLISECONDS;
            default -> throw new StatsApiException(400, "range must be one of 1h, 6h, 24h, 7d, or 30d");
        };
        Integer requestedPoints = request.optionalInt("points");
        int targetPoints = requestedPoints != null ? requestedPoints : QUALITY_DEFAULT_POINTS;

        if(targetPoints < QUALITY_MINIMUM_POINTS || targetPoints > QUALITY_MAXIMUM_POINTS)
        {
            throw new StatsApiException(400, "invalid_parameter", "points must be between " +
                QUALITY_MINIMUM_POINTS + " and " + QUALITY_MAXIMUM_POINTS, "points");
        }
        long retentionMilliseconds = Math.max(1,
            mUserPreferences.getApplicationPreference().getStatsLoggingRetentionDays()) * DAY_MILLISECONDS;
        long rangeMilliseconds = Math.min(requestedRangeMilliseconds, retentionMilliseconds);
        long rawBucketMilliseconds = Math.max(1, (rangeMilliseconds + targetPoints - 1) / targetPoints);
        long bucketMilliseconds = Math.max(QUALITY_BUCKET_MILLISECONDS,
            ((rawBucketMilliseconds + QUALITY_BUCKET_MILLISECONDS - 1) / QUALITY_BUCKET_MILLISECONDS) *
                QUALITY_BUCKET_MILLISECONDS);
        long toMilliseconds = System.currentTimeMillis();
        long fromMilliseconds = toMilliseconds - rangeMilliseconds;
        String responseRange = range;
        int channelLimit = selected == null ? request.limit() : 1;
        int channelOffset = selected == null ? request.offset() : 0;

        return read(connection -> {
            List<Object> parameters = new ArrayList<>();
            StringBuilder sql = new StringBuilder("""
                SELECT channel.*,
                    quality.frequency_hz AS quality_frequency_hz,
                    quality.observed_at_ms AS last_observed_ms,
                    quality.signal_dbfs, quality.average_signal_dbfs,
                    quality.minimum_signal_dbfs, quality.maximum_signal_dbfs,
                    quality.decode_health_pct, quality.valid_frames, quality.invalid_frames,
                    quality.corrected_bits, quality.sync_loss_bits, quality.dropped_bits,
                    quality.last_valid_decode_ms
                FROM (
                    %s
                ) channel
                LEFT JOIN trunked_control_channel_quality quality ON quality.channel_id = channel.channel_id
                  AND (quality.frequency_hz, quality.bucket_start_ms) = (
                    SELECT candidate.frequency_hz, candidate.bucket_start_ms
                    FROM trunked_control_channel_quality candidate
                    WHERE candidate.channel_id = channel.channel_id
                    ORDER BY candidate.observed_at_ms DESC, candidate.frequency_hz DESC LIMIT 1)
                WHERE channel.channel_kind = 'TRUNKED'
                """.formatted(qualityChannelSelect()));

            if(selected != null)
            {
                sql.append(" AND channel.configuration_id = ?");
                parameters.add(selected.configurationId());
            }

            sql.append(" ORDER BY lower(coalesce(channel.name, channel.configuration_id)), ")
                .append("channel.configuration_id LIMIT ? OFFSET ?");
            addLimitOffset(parameters, channelLimit + 1, channelOffset);
            List<Map<String,Object>> channels = queryRows(connection, sql.toString(), parameters.toArray());
            boolean hasMore = channels.size() > channelLimit;

            if(hasMore)
            {
                channels = new ArrayList<>(channels.subList(0, channelLimit));
            }

            Map<Long,Map<String,Object>> channelsById = new LinkedHashMap<>();
            for(Map<String,Object> channel: channels)
            {
                channel.put("series", new ArrayList<Map<String,Object>>());
                WebEntityRef.put(channel, WebEntityRef.channel(String.valueOf(channel.get("configuration_id"))));
                if(channel.get("channel_id") instanceof Number channelId)
                {
                    channelsById.put(channelId.longValue(), channel);
                }
            }

            if(includeHistory && selected != null && selected.channelId() != null)
            {
                List<Object> seriesParameters = new ArrayList<>(List.of(bucketMilliseconds, bucketMilliseconds,
                    selected.channelId(), fromMilliseconds, toMilliseconds));

                List<Map<String,Object>> series = queryRows(connection, """
                    SELECT channel_id, (observed_at_ms / ?) * ? AS time_ms,
                        avg(average_signal_dbfs) AS average_signal_dbfs,
                        min(minimum_signal_dbfs) AS minimum_signal_dbfs,
                        max(maximum_signal_dbfs) AS maximum_signal_dbfs,
                        avg(decode_health_pct) AS decode_health_pct,
                        CASE WHEN min(frequency_hz) = max(frequency_hz) THEN min(frequency_hz) END AS frequency_hz,
                        count(DISTINCT frequency_hz) AS frequency_count, count(*) AS sample_count,
                        max(observed_at_ms) AS last_observed_ms
                    FROM trunked_control_channel_quality
                    WHERE channel_id = ? AND observed_at_ms >= ? AND observed_at_ms <= ?
                    GROUP BY channel_id, time_ms
                    ORDER BY time_ms
                    """, seriesParameters.toArray());

                for(Map<String,Object> point: series)
                {
                    Map<String,Object> channel = channelsById.get(number(point.get("channel_id")));

                    if(channel != null && channel.get("series") instanceof List<?> values)
                    {
                        @SuppressWarnings("unchecked")
                        List<Map<String,Object>> points = (List<Map<String,Object>>)values;
                        point.remove("channel_id");
                        points.add(point);
                    }
                }
            }

            channels.forEach(channel -> {
                channel.remove("channel_id");
                channel.remove("radio_system_id");
            });

            Map<String,Object> response = new LinkedHashMap<>();
            response.put("range", responseRange);
            response.put("from_ms", fromMilliseconds);
            response.put("to_ms", toMilliseconds);
            response.put("bucket_ms", bucketMilliseconds);
            response.put("target_points", targetPoints);
            response.put("history_included", includeHistory);
            response.put("channels", channels);

            if(selected == null)
            {
                response.put("limit", channelLimit);
                response.put("offset", channelOffset);
                response.put("has_more", hasMore);
                response.put("next_offset", hasMore ? channelOffset + channelLimit : null);
            }

            return response;
        });
    }

    Map<String,Object> radioSystemDirectory(StatsRequest request)
    {
        int limit = request.limit();
        int offset = request.offset();
        String search = request.search();

        return readSnapshot(connection -> {
            List<Object> parameters = new ArrayList<>();
            StringBuilder sql = new StringBuilder("WITH radio_systems AS (")
                .append(radioSystemSummarySelect()).append(") SELECT * FROM radio_systems WHERE 1=1");

            addRadioSystemDirectorySearch(sql, parameters, search);

            sql.append(" ORDER BY ").append(order(request, SYSTEM_SORT_COLUMNS, "last_seen"))
                .append(", radio_system_key LIMIT ? OFFSET ?");
            addLimitOffset(parameters, limit + 1, offset);
            List<Map<String,Object>> parentRows = queryRows(connection, sql.toString(), parameters.toArray());
            Map<String,Object> response = page(parentRows, limit, offset);
            StringBuilder countSql = new StringBuilder("WITH radio_systems AS (")
                .append(radioSystemSummarySelect()).append(") SELECT COUNT(*) FROM radio_systems WHERE 1=1");
            List<Object> countParameters = new ArrayList<>();
            addRadioSystemDirectorySearch(countSql, countParameters, search);
            response.put("total_count", scalarLong(connection, countSql.toString(), countParameters.toArray()));
            @SuppressWarnings("unchecked")
            List<Map<String,Object>> pageRows = (List<Map<String,Object>>)response.get("rows");

            for(Map<String,Object> system: pageRows)
            {
                system.put("capabilities", radioSystemCapabilities((int)number(system.get("protocol_code"))));
                WebEntityRef.put(system, WebEntityRef.radioSystem(String.valueOf(system.get("radio_system_key"))));
            }

            attachRadioSystemAliasLists(connection, pageRows);

            return response;
        });
    }

    private static void addRadioSystemDirectorySearch(StringBuilder sql, List<Object> parameters, String search)
    {
        if(search == null)
        {
            return;
        }

        sql.append("""
             AND (lower(protocol || ' ' || radio_system_key || ' ' ||
               coalesce(system_name, '') || ' ' || coalesce(channel_names, '') || ' ' ||
               coalesce(CAST(wacn AS TEXT), '') || ' ' ||
               CASE WHEN wacn IS NOT NULL THEN printf('%05X', wacn) ELSE '' END || ' ' ||
               coalesce(CAST(system_id AS TEXT), '') || ' ' ||
               CASE WHEN system_id IS NOT NULL THEN printf('%03X', system_id) ELSE '' END || ' ' ||
               coalesce(CAST(network_id AS TEXT), '')) LIKE ?
               OR EXISTS (
                   SELECT 1
                   FROM receiver_channel channel
                   JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                   LEFT JOIN p25_site_snapshot p25 ON p25.channel_id = channel.id
                   LEFT JOIN trunked_site_snapshot trunked ON trunked.channel_id = channel.id
                   WHERE channel.radio_system_id = radio_systems.radio_system_id
                     AND lower(coalesce(config.configuration_id, '') || ' ' ||
                         coalesce(config.system_name, '') || ' ' || coalesce(config.site_name, '') || ' ' ||
                         coalesce(config.name, '') || ' ' ||
                         coalesce(CAST(trunked.observed_network_id AS TEXT), '') || ' ' ||
                         coalesce(CAST(trunked.observed_system_id AS TEXT), '') || ' ' ||
                         coalesce(CAST(trunked.observed_site_id AS TEXT), '') || ' ' ||
                         coalesce(CAST(trunked.observed_ran AS TEXT), '') || ' ' ||
                         coalesce(CAST(p25.rfss AS TEXT), '') || ' ' ||
                         coalesce(CAST(p25.site AS TEXT), '')) LIKE ?))
            """);
        String searchPattern = like(search);
        parameters.add(searchPattern);
        parameters.add(searchPattern);
    }

    Map<String,Object> radioSystem(String radioSystemKey)
    {
        return read(connection -> {
            Map<String,Object> response = new LinkedHashMap<>();
            Map<String,Object> system = requireRadioSystem(connection, radioSystemKey);
            List<Map<String,Object>> activity = queryRows(connection, """
                SELECT coalesce(SUM(logical_call_count), 0) AS logical_call_count,
                    coalesce(SUM(recorded_output_count), 0) AS recorded_logical_call_count,
                    coalesce(SUM(streamed_output_count), 0) AS stream_submitted_logical_call_count,
                    coalesce(SUM(encrypted_logical_call_count), 0) AS encrypted_logical_call_count,
                    MIN(bucket_start_ms) AS calls_from_ms,
                    MAX(bucket_start_ms) AS calls_through_hour_ms
                FROM trunked_logical_call_bucket
                WHERE radio_system_id = ?
                """, system.get("radio_system_id"));

            if(!activity.isEmpty())
            {
                system.putAll(activity.getFirst());
            }

            if(number(system.get("protocol_code")) == StatsApiProtocol.P25.databaseCode())
            {
                List<Map<String,Object>> channelActivity = queryRows(connection, """
                    SELECT coalesce(SUM(observed_call_count), 0) AS channel_observation_count,
                        coalesce(SUM(encrypted_observed_call_count), 0)
                            AS encrypted_channel_observation_count,
                        MIN(bucket_start_ms) AS channel_observations_from_ms,
                        MAX(bucket_start_ms) AS channel_observations_through_hour_ms
                    FROM p25_site_call_bucket
                    WHERE radio_system_id = ?
                    """, system.get("radio_system_id"));
                if(!channelActivity.isEmpty())
                {
                    system.putAll(channelActivity.getFirst());
                }
            }
            else
            {
                system.put("channel_observation_count", system.get("logical_call_count"));
                system.put("encrypted_channel_observation_count", system.get("encrypted_logical_call_count"));
                system.put("channel_observations_from_ms", system.get("calls_from_ms"));
                system.put("channel_observations_through_hour_ms", system.get("calls_through_hour_ms"));
            }

            attachCallTotalsCoverage(connection, system);
            system.put("capabilities", radioSystemCapabilities((int)number(system.get("protocol_code"))));
            WebEntityRef.put(system, WebEntityRef.radioSystem(radioSystemKey));
            attachRadioSystemAliasLists(connection, List.of(system));
            List<Map<String,Object>> actionCounts = systemActionCounts(connection, system);
            system.put("action_counts", actionCounts);
            response.put("radio_system", system);
            response.put("action_counts", actionCounts);
            return response;
        });
    }

    Map<String,Object> radioSystemChannels(String radioSystemKey, StatsRequest request)
    {
        return read(connection -> {
            Map<String,Object> system = requireRadioSystem(connection, radioSystemKey);
            return page(queryRadioSystemChannels(connection, number(system.get("radio_system_id")), request),
                request);
        });
    }

    Map<String,Object> radioSystemGroupIdentities(String radioSystemKey, StatsRequest request)
    {
        return radioSystemGroupIdentities(radioSystemKey, request, ignored -> {});
    }

    /** Runs the group-identity page and exposes its immutable statement to focused query-plan diagnostics. */
    Map<String,Object> radioSystemGroupIdentities(String radioSystemKey, StatsRequest request,
                                                  Consumer<IdentityDirectoryQuery> queryObserver)
    {
        return readSnapshot(connection -> {
            requireRadioSystem(connection, radioSystemKey);
            GroupIdentityPage result = queryRadioSystemGroupIdentities(connection, radioSystemKey, request,
                request.limit() + 1, request.offset(), true, queryObserver);
            Map<String,Object> response = page(result.rows(), request);
            response.put("total_count", result.totalCount());
            return response;
        });
    }

    private List<Map<String,Object>> queryRadioSystemGroupIdentities(Connection connection, String radioSystemKey,
                                                                      StatsRequest request, int limit, int offset)
        throws SQLException
    {
        return queryRadioSystemGroupIdentities(connection, radioSystemKey, request, limit, offset, false,
            ignored -> {}).rows();
    }

    private GroupIdentityPage queryRadioSystemGroupIdentities(Connection connection, String radioSystemKey,
                                                                      StatsRequest request, int limit, int offset,
                                                                      boolean includeTotal,
                                                                      Consumer<IdentityDirectoryQuery> queryObserver)
        throws SQLException
    {
        StringBuilder matches = new StringBuilder("""
            SELECT summary.id
            FROM radio_system_identity_summary summary
            JOIN radio_system system ON system.id = summary.radio_system_id
            WHERE system.system_key = ? AND summary.identity_kind_code IN (1, 3)
            """);
        List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));
        StatsIdentitySearch.append(matches, parameters, radioSystemKey, request.search(), "TALKGROUP", false);
        String ordering = order(request, GROUP_IDENTITY_SORT_COLUMNS, "logical_call_count")
            .replace("signaling_observation_count", "(" + GROUP_IDENTITY_SIGNALING_COUNT_SQL + ")") +
            ", summary.identity_kind_code, summary.identity_id";
        StringBuilder sql = new StringBuilder("""
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    summary.id AS identity_summary_id,
                    summary.identity_id AS native_id,
                    summary.identity_kind_code AS group_identity_kind_code,
                    summary.home_wacn, summary.home_system_id,
                    %s AS identity_key,
                    summary.first_seen_ms, summary.last_seen_ms,
                    summary.logical_call_count,
                    summary.encrypted_logical_call_count,
                    summary.recorded_output_count AS recorded_logical_call_count,
                    summary.streamed_output_count AS stream_submitted_logical_call_count,
                    CASE WHEN system.protocol_code = 1 THEN coalesce((
                        SELECT SUM(site_calls.observed_call_count)
                        FROM p25_site_call_identity_bucket site_calls
                        WHERE site_calls.radio_system_id = summary.radio_system_id
                          AND site_calls.identity_role_code = 1
                          AND site_calls.identity_summary_id = summary.id
                    ), 0) ELSE summary.logical_call_count END AS channel_observation_count,
                    %s AS signaling_observation_count,
                    selected_groups.result_order AS _result_order
                FROM selected_groups
                JOIN radio_system_identity_summary summary ON summary.id=selected_groups.id
                JOIN radio_system system ON system.id = summary.radio_system_id
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
                IDENTITY_KEY_SQL.formatted("summary"),
                GROUP_IDENTITY_SIGNALING_COUNT_SQL));
        // Search the complete scope once, share it with the total, and project expensive observation counts and
        // labels only for the selected page. The left join retains an exact total even beyond the final page.
        sql.insert(0, "WITH group_identity_matches AS MATERIALIZED (" + matches + "), " +
            "selected_groups AS MATERIALIZED (SELECT summary.id, row_number() OVER (ORDER BY " + ordering +
            ") AS result_order FROM group_identity_matches matched JOIN radio_system_identity_summary summary " +
            "ON summary.id=matched.id JOIN radio_system system ON system.id=summary.radio_system_id ORDER BY " +
            ordering + " LIMIT ? OFFSET ?), group_identity_rows AS (");
        sql.append(includeTotal ? ") SELECT group_identity_rows.*, totals.total_count AS _total_count " +
            "FROM (SELECT count(*) AS total_count FROM group_identity_matches) totals " +
            "LEFT JOIN group_identity_rows ON 1=1 ORDER BY group_identity_rows._result_order" :
            ") SELECT * FROM group_identity_rows ORDER BY _result_order");
        addLimitOffset(parameters, limit, offset);
        IdentityDirectoryQuery query = new IdentityDirectoryQuery(sql.toString(), parameters);
        queryObserver.accept(query);
        List<Map<String,Object>> rows = queryRows(connection, query.sql(), query.parameters().toArray());
        long totalCount = includeTotal && !rows.isEmpty() ? number(rows.getFirst().get("_total_count")) : 0;
        rows.removeIf(row -> row.get("identity_summary_id") == null);
        rows.forEach(row -> {
            row.remove("_total_count");
            row.remove("_result_order");
        });
        enrichRadioSystemGroupIdentities(connection, rows, "native_id", "alias_");

        for(Map<String,Object> row: rows)
        {
            int kind = (int)number(row.get("group_identity_kind_code"));
            WebEntityRef.put(row, identityReference(row, kind, textValue(row.get("identity_key"))));
        }

        return new GroupIdentityPage(rows, totalCount);
    }

    private record GroupIdentityPage(List<Map<String,Object>> rows, long totalCount) {}

    Map<String,Object> radioSystemRadios(String radioSystemKey, StatsRequest request)
    {
        return radioSystemRadios(radioSystemKey, request, ignored -> {});
    }

    /** Runs the radio page and exposes its immutable statement to focused query-plan diagnostics. */
    Map<String,Object> radioSystemRadios(String radioSystemKey, StatsRequest request,
                                         Consumer<IdentityDirectoryQuery> queryObserver)
    {
        return readSnapshot(connection -> {
            requireRadioSystem(connection, radioSystemKey);
            List<Map<String,Object>> rows = queryRadioSystemRadios(connection, radioSystemKey, request,
                request.limit() + 1, request.offset(), queryObserver);
            Map<String,Object> response = page(rows, request);
            response.put("total_count", countRadioSystemRadios(connection, radioSystemKey, request));
            return response;
        });
    }

    /**
     * Returns the small, system-scoped ISSI overview. These values are derived only from explicit forward-collected
     * P25 subscriber identities and accepted WUID assignment evidence; legacy identity rows are never inferred into
     * this model.
     */
    Map<String,Object> radioSystemIssiOverview(String radioSystemKey)
    {
        return readSnapshot(connection -> {
            Map<String,Object> system = requireP25RadioSystem(connection, radioSystemKey);
            long radioSystemId = number(system.get("radio_system_id"));
            Map<String,Object> overview = new LinkedHashMap<>();
            List<Map<String,Object>> assignments = queryRows(connection, """
                SELECT COUNT(DISTINCT assignment.p25_subscriber_identity_id)
                        AS wuid_observed_subscriber_count,
                    COUNT(*) AS observed_assignment_pair_count,
                    coalesce(SUM(assignment.registration_count), 0)
                        AS accepted_registration_observation_count,
                    coalesce(SUM(assignment.affiliation_count), 0)
                        AS accepted_affiliation_observation_count
                FROM p25_wuid_assignment_observation_summary assignment
                JOIN p25_subscriber_identity identity ON identity.id = assignment.p25_subscriber_identity_id
                JOIN radio_system system ON system.id = assignment.radio_system_id
                WHERE assignment.radio_system_id = ?
                  AND (identity.home_wacn <> system.p25_wacn
                    OR identity.home_system_id <> system.p25_system_id)
                """, radioSystemId);
            if(!assignments.isEmpty())
            {
                overview.putAll(assignments.getFirst());
            }

            List<Map<String,Object>> observed = queryRows(connection, """
                WITH identity_observation AS (
                    SELECT assignment.p25_subscriber_identity_id, assignment.last_observed_ms
                    FROM p25_wuid_assignment_observation_summary assignment
                    WHERE assignment.radio_system_id = ?
                    UNION ALL
                    SELECT directory.p25_subscriber_identity_id, directory.last_seen_ms
                    FROM radio_system_identity_summary directory
                    WHERE directory.radio_system_id = ? AND directory.identity_kind_code = 2
                      AND directory.p25_subscriber_identity_id IS NOT NULL
                ), observed_identity AS (
                    SELECT p25_subscriber_identity_id, MAX(last_observed_ms) AS last_observed_ms
                    FROM identity_observation
                    GROUP BY p25_subscriber_identity_id
                )
                SELECT COUNT(*) AS observed_subscriber_count,
                    COUNT(DISTINCT identity.home_wacn || ':' || identity.home_system_id)
                        AS foreign_system_count,
                    coalesce(MAX(observed.last_observed_ms), 0) AS last_subscriber_observed_ms
                FROM observed_identity observed
                JOIN p25_subscriber_identity identity
                  ON identity.id = observed.p25_subscriber_identity_id
                JOIN radio_system system ON system.id = ?
                WHERE identity.home_wacn <> system.p25_wacn
                   OR identity.home_system_id <> system.p25_system_id
                """, radioSystemId, radioSystemId, radioSystemId);
            if(!observed.isEmpty())
            {
                overview.putAll(observed.getFirst());
            }

            overview.putAll(queryRows(connection, """
                SELECT coalesce(SUM(directory.identity_kind_code = 1), 0) AS observed_talkgroup_count,
                    coalesce(SUM(directory.identity_kind_code = 3), 0) AS observed_patch_group_count,
                    coalesce(MAX(directory.last_seen_ms), 0) AS last_group_observed_ms
                FROM radio_system_identity_summary directory
                JOIN radio_system serving ON serving.id = directory.radio_system_id
                WHERE directory.radio_system_id = ? AND directory.identity_kind_code IN (1, 3)
                  AND directory.home_wacn >= 0 AND directory.home_system_id >= 0
                  AND directory.identity_id <= 65534
                  AND (directory.home_wacn <> serving.p25_wacn
                    OR directory.home_system_id <> serving.p25_system_id)
                """, radioSystemId).getFirst());
            overview.put("foreign_system_count", queryRows(connection, """
                SELECT COUNT(*) AS count FROM (
                    SELECT identity.home_wacn, identity.home_system_id
                    FROM p25_subscriber_identity identity
                    WHERE identity.id IN (
                        SELECT p25_subscriber_identity_id FROM radio_system_identity_summary
                        WHERE radio_system_id = ? AND identity_kind_code = 2
                        UNION
                        SELECT p25_subscriber_identity_id FROM p25_wuid_assignment_observation_summary
                        WHERE radio_system_id = ?)
                    UNION
                    SELECT home_wacn, home_system_id FROM radio_system_identity_summary
                    WHERE radio_system_id = ? AND identity_kind_code IN (1, 3)
                      AND home_wacn >= 0 AND home_system_id >= 0 AND identity_id <= 65534
                ) homes JOIN radio_system serving ON serving.id = ?
                WHERE homes.home_wacn <> serving.p25_wacn OR homes.home_system_id <> serving.p25_system_id
                """, radioSystemId, radioSystemId, radioSystemId, radioSystemId).getFirst().get("count"));

            List<Map<String,Object>> calls = queryRows(connection, """
                SELECT coalesce(SUM(directory.logical_call_count), 0) AS logical_call_count,
                    coalesce(SUM(directory.encrypted_logical_call_count), 0)
                        AS encrypted_logical_call_count,
                    coalesce(SUM(directory.recorded_output_count), 0)
                        AS recorded_logical_call_count,
                    coalesce(SUM(directory.streamed_output_count), 0)
                        AS stream_submitted_logical_call_count
                FROM radio_system_identity_summary directory
                JOIN p25_subscriber_identity identity
                  ON identity.id = directory.p25_subscriber_identity_id
                JOIN radio_system system ON system.id = directory.radio_system_id
                WHERE directory.radio_system_id = ? AND directory.identity_kind_code = 2
                  AND (identity.home_wacn <> system.p25_wacn
                    OR identity.home_system_id <> system.p25_system_id)
                """, radioSystemId);
            if(!calls.isEmpty())
            {
                overview.putAll(calls.getFirst());
            }

            List<Map<String,Object>> bands = queryRows(connection, """
                SELECT COUNT(DISTINCT summary.foreign_wacn || ':' || summary.foreign_system_id)
                        AS advertised_system_count,
                    COUNT(*) AS advertised_band_count,
                    coalesce(MAX(summary.last_seen_ms), 0) AS last_band_observed_ms
                FROM p25_foreign_system_band_summary summary
                JOIN receiver_channel channel ON channel.id = summary.channel_id
                JOIN radio_system system ON system.id = channel.radio_system_id
                WHERE channel.radio_system_id = ?
                  AND (summary.foreign_wacn <> system.p25_wacn
                    OR summary.foreign_system_id <> system.p25_system_id)
                """, radioSystemId);
            if(!bands.isEmpty())
            {
                overview.putAll(bands.getFirst());
            }

            long lastSubscriber = number(overview.get("last_subscriber_observed_ms"));
            long lastBand = number(overview.get("last_band_observed_ms"));
            overview.put("last_observed_ms", Math.max(Math.max(lastSubscriber, lastBand), number(overview.get("last_group_observed_ms"))));
            overview.put("radio_system_key", radioSystemKey);
            overview.put("protocol_code", StatsApiProtocol.P25.databaseCode());
            WebEntityRef.put(overview, "radio_system_entity_ref", WebEntityRef.radioSystem(radioSystemKey));
            return overview;
        });
    }

    /** Lightweight route admission; never aggregates retained identity or call history. */
    void requireKnownP25RadioSystem(String radioSystemKey)
    {
        read(connection -> requireP25RadioSystem(connection, radioSystemKey));
    }

    /** Adds labels to decoder-owned live rows without requiring or restoring persisted assignment history. */
    List<Map<String,Object>> enrichCurrentP25Assignments(String radioSystemKey, List<Map<String,Object>> input)
    {
        if(input.size() > 512) throw new IllegalArgumentException("Too many live P25 assignments");
        return readSnapshot(connection -> {
            List<Map<String,Object>> result = new ArrayList<>(input.size());
            for(int start = 0; start < input.size(); start += 128)
            {
                List<Map<String,Object>> rows = new ArrayList<>();
                for(Map<String,Object> original: input.subList(start, Math.min(start + 128, input.size())))
                {
                    Map<String,Object> row = new LinkedHashMap<>(original);
                    row.put("radio_system_key", radioSystemKey);
                    row.put("protocol_code", 1);
                    Object configuration = row.get("configuration_id");
                    boolean group = row.get("canonical_group_identity") instanceof Map<?,?>;
                    Map<?,?> groupIdentity = group ? (Map<?,?>)row.get("canonical_group_identity") : Map.of();
                    List<Map<String,Object>> labels = group ? queryRows(connection, """
                        SELECT directory.id AS identity_summary_id, config.alias_list_id AS observation_alias_list_id,
                            config.name AS channel_name, config.site_name
                        FROM (SELECT 1) seed
                        LEFT JOIN radio_system serving ON serving.system_key=?
                        LEFT JOIN radio_system_identity_summary directory
                          ON directory.radio_system_id=serving.id AND directory.identity_kind_code=1
                         AND directory.home_wacn=? AND directory.home_system_id=? AND directory.identity_id=?
                        LEFT JOIN configuration_channel config ON config.configuration_id=?
                        LIMIT 1
                        """, radioSystemKey, groupIdentity.get("wacn"), groupIdentity.get("system_id"),
                        groupIdentity.get("talkgroup_id"), configuration) : queryRows(connection, """
                        SELECT subscriber.id AS p25_subscriber_identity_id,
                            directory.id AS identity_summary_id, config.alias_list_id AS observation_alias_list_id,
                            directory.last_talker_alias, directory.last_talker_alias_seen_ms,
                            config.name AS channel_name, config.site_name
                        FROM (SELECT 1) seed
                        LEFT JOIN p25_subscriber_identity subscriber
                          ON subscriber.home_wacn=? AND subscriber.home_system_id=? AND subscriber.subscriber_id=?
                        LEFT JOIN radio_system serving ON serving.system_key=?
                        LEFT JOIN radio_system_identity_summary directory
                          ON directory.radio_system_id=serving.id AND directory.identity_kind_code=2
                         AND directory.p25_subscriber_identity_id=subscriber.id
                        LEFT JOIN configuration_channel config ON config.configuration_id=?
                        LIMIT 1
                        """, row.get("canonical_wacn"), row.get("canonical_system_id"),
                        row.get("canonical_subscriber_id"), radioSystemKey, configuration);
                    if(!labels.isEmpty()) row.putAll(labels.getFirst());
                    Object listId = row.get("observation_alias_list_id");
                    if(listId != null) row.put("alias_list_id", listId);
                    if(row.get("identity_summary_id") instanceof Number)
                    {
                        String key = RadioSystemIdentityKey.format(group ? RadioSystemIdentityKey.KIND_TALKGROUP :
                            RadioSystemIdentityKey.KIND_RADIO,
                            (int)number(group ? groupIdentity.get("wacn") : row.get("canonical_wacn")),
                            (int)number(group ? groupIdentity.get("system_id") : row.get("canonical_system_id")),
                            (int)number(group ? groupIdentity.get("talkgroup_id") : row.get("canonical_subscriber_id")));
                        row.put("identity_key", key);
                        WebEntityRef.put(row, group ? WebEntityRef.talkgroup(radioSystemKey, key) :
                            WebEntityRef.radio(radioSystemKey, key));
                    }
                    if(original.get("observed_on") instanceof Map<?,?> source)
                    {
                        Map<String,Object> provenance = new LinkedHashMap<>();
                        source.forEach((key,value) -> provenance.put(String.valueOf(key), value));
                        if(row.get("channel_name") != null) provenance.put("name", row.get("channel_name"));
                        if(row.get("site_name") != null) provenance.put("site_name", row.get("site_name"));
                        row.put("observed_on", provenance);
                    }
                    rows.add(row);
                }
                List<Map<String,Object>> groups = rows.stream().filter(row -> row.containsKey("canonical_group_identity"))
                    .toList();
                mAliasResolver.enrichP25ConventionalTalkgroups(connection, groups, "observed_local_id", "alias_");
                mAliasResolver.enrichIssiSubscriberAliases(connection,
                    rows.stream().filter(row -> !row.containsKey("canonical_group_identity")).toList(),
                    "identity_summary_id", "observed_working_id", "observation_alias_list_id", "alias_");
                Map<String,Object> enriched = new StatsSystemNameResolver(connection)
                    .enrichMap(Map.of("rows", rows));
                @SuppressWarnings("unchecked")
                List<Map<String,Object>> named = (List<Map<String,Object>>)enriched.get("rows");
                result.addAll(named);
            }
            return result;
        });
    }

    /** One bounded page of foreign P25 subscribers and their best-effort Working-ID observation history. */
    Map<String,Object> radioSystemIssiSubscribers(String radioSystemKey, StatsRequest request)
    {
        return readSnapshot(connection -> {
            Map<String,Object> system = requireP25RadioSystem(connection, radioSystemKey);
            StringBuilder sql = new StringBuilder("""
                WITH assignment_choice AS (
                    SELECT assignment.*,
                        ROW_NUMBER() OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id
                            ORDER BY assignment.last_observed_ms DESC, assignment.working_id DESC
                        ) AS assignment_rank,
                        MIN(assignment.first_observed_ms) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS assignment_first_seen_ms,
                        MAX(assignment.last_observed_ms) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS assignment_last_seen_ms,
                        MAX(assignment.last_registration_ms) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS aggregate_last_registration_ms,
                        MAX(assignment.last_affiliation_ms) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS aggregate_last_affiliation_ms,
                        SUM(assignment.registration_count) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS aggregate_registration_count,
                        SUM(assignment.affiliation_count) OVER (
                            PARTITION BY assignment.radio_system_id,
                                assignment.p25_subscriber_identity_id) AS aggregate_affiliation_count
                    FROM p25_wuid_assignment_observation_summary assignment
                    WHERE assignment.radio_system_id = ?
                ), subscriber_rows AS (
                    SELECT choice.radio_system_id,
                        identity.id AS p25_subscriber_identity_id,
                        identity.home_wacn AS canonical_wacn,
                        identity.home_system_id AS canonical_system_id,
                        identity.subscriber_id AS canonical_subscriber_id,
                        choice.working_id AS last_observed_working_id,
                        CASE choice.last_evidence_code WHEN 1 THEN 'registration'
                            WHEN 2 THEN 'affiliation' END AS last_assignment_evidence,
                        min(choice.assignment_first_seen_ms,
                            coalesce(directory.first_seen_ms, choice.assignment_first_seen_ms)) AS first_seen_ms,
                        max(choice.assignment_last_seen_ms,
                            coalesce(directory.last_seen_ms, choice.assignment_last_seen_ms)) AS last_seen_ms,
                        choice.assignment_last_seen_ms AS last_mapping_observed_ms,
                        choice.aggregate_last_registration_ms AS last_registration_ms,
                        choice.aggregate_last_affiliation_ms AS last_affiliation_ms,
                        choice.aggregate_registration_count AS registration_observation_count,
                        choice.aggregate_affiliation_count AS affiliation_observation_count,
                        directory.id AS identity_summary_id,
                        directory.identity_id AS native_id,
                        directory.home_wacn, directory.home_system_id,
                        coalesce(directory.logical_call_count, 0) AS logical_call_count,
                        coalesce(directory.encrypted_logical_call_count, 0)
                            AS encrypted_logical_call_count,
                        coalesce(directory.recorded_output_count, 0) AS recorded_logical_call_count,
                        coalesce(directory.streamed_output_count, 0)
                            AS stream_submitted_logical_call_count,
                        directory.last_talker_alias, directory.last_talker_alias_seen_ms,
                        affiliated_group.identity_id AS affiliated_talkgroup_id,
                        affiliated_group.id AS affiliated_talkgroup_identity_summary_id,
                        %s AS affiliated_talkgroup_identity_key,
                        affiliation.confirmed_at_ms AS affiliation_confirmed_at_ms,
                        CASE WHEN affiliation.radio_identity_id IS NOT NULL THEN 1 ELSE 0 END
                            AS currently_affiliated,
                        observation_config.configuration_id AS observation_configuration_id,
                        observation_config.alias_list_id AS observation_alias_list_id,
                        nullif(trim(observation_config.site_name), '') AS observation_site_name,
                        nullif(trim(observation_config.name), '') AS observation_name,
                        observation_site.nac AS observation_nac,
                        observation_site.rfss AS observation_rfss,
                        observation_site.site AS observation_site_id,
                        'v1-r-' || printf('%%05x', identity.home_wacn) || '-' ||
                            printf('%%03x', identity.home_system_id) || '-' || identity.subscriber_id
                            AS identity_key,
                        system.system_key AS radio_system_key,
                        system.protocol_code, system.address_domain_code
                    FROM assignment_choice choice
                    JOIN p25_subscriber_identity identity
                      ON identity.id = choice.p25_subscriber_identity_id
                    JOIN radio_system system ON system.id = choice.radio_system_id
                    LEFT JOIN radio_system_identity_summary directory
                      ON directory.radio_system_id = choice.radio_system_id
                     AND directory.identity_kind_code = 2
                     AND directory.p25_subscriber_identity_id = choice.p25_subscriber_identity_id
                    LEFT JOIN trunked_radio_affiliation affiliation
                      ON affiliation.radio_system_id = choice.radio_system_id
                     AND affiliation.radio_identity_id = directory.id
                    LEFT JOIN radio_system_identity_summary affiliated_group
                      ON affiliated_group.id = affiliation.talkgroup_identity_id
                     AND affiliated_group.radio_system_id = choice.radio_system_id
                    LEFT JOIN receiver_channel observation_channel
                      ON observation_channel.id = choice.last_channel_id
                     AND observation_channel.radio_system_id = choice.radio_system_id
                    LEFT JOIN configuration_channel observation_config
                      ON observation_config.configuration_id = observation_channel.configuration_id
                    LEFT JOIN p25_site_snapshot observation_site
                      ON observation_site.channel_id = observation_channel.id
                    WHERE choice.assignment_rank = 1
                      AND (identity.home_wacn <> system.p25_wacn
                        OR identity.home_system_id <> system.p25_system_id)

                    UNION ALL

                    SELECT directory.radio_system_id,
                        identity.id AS p25_subscriber_identity_id,
                        identity.home_wacn AS canonical_wacn,
                        identity.home_system_id AS canonical_system_id,
                        identity.subscriber_id AS canonical_subscriber_id,
                        NULL AS last_observed_working_id, NULL AS last_assignment_evidence,
                        directory.first_seen_ms, directory.last_seen_ms,
                        NULL AS last_mapping_observed_ms,
                        NULL AS last_registration_ms, NULL AS last_affiliation_ms,
                        0 AS registration_observation_count,
                        0 AS affiliation_observation_count,
                        directory.id AS identity_summary_id, directory.identity_id AS native_id,
                        directory.home_wacn, directory.home_system_id,
                        directory.logical_call_count, directory.encrypted_logical_call_count,
                        directory.recorded_output_count AS recorded_logical_call_count,
                        directory.streamed_output_count AS stream_submitted_logical_call_count,
                        directory.last_talker_alias, directory.last_talker_alias_seen_ms,
                        affiliated_group.identity_id AS affiliated_talkgroup_id,
                        affiliated_group.id AS affiliated_talkgroup_identity_summary_id,
                        %s AS affiliated_talkgroup_identity_key,
                        affiliation.confirmed_at_ms AS affiliation_confirmed_at_ms,
                        CASE WHEN affiliation.radio_identity_id IS NOT NULL THEN 1 ELSE 0 END
                            AS currently_affiliated,
                        NULL AS observation_configuration_id, NULL AS observation_alias_list_id,
                        NULL AS observation_site_name,
                        NULL AS observation_name, NULL AS observation_nac, NULL AS observation_rfss,
                        NULL AS observation_site_id,
                        'v1-r-' || printf('%%05x', identity.home_wacn) || '-' ||
                            printf('%%03x', identity.home_system_id) || '-' || identity.subscriber_id
                            AS identity_key,
                        system.system_key AS radio_system_key,
                        system.protocol_code, system.address_domain_code
                    FROM radio_system_identity_summary directory
                    JOIN p25_subscriber_identity identity
                      ON identity.id = directory.p25_subscriber_identity_id
                    JOIN radio_system system ON system.id = directory.radio_system_id
                    LEFT JOIN trunked_radio_affiliation affiliation
                      ON affiliation.radio_system_id = directory.radio_system_id
                     AND affiliation.radio_identity_id = directory.id
                    LEFT JOIN radio_system_identity_summary affiliated_group
                      ON affiliated_group.id = affiliation.talkgroup_identity_id
                     AND affiliated_group.radio_system_id = affiliation.radio_system_id
                    WHERE directory.radio_system_id = ? AND directory.identity_kind_code = 2
                      AND (identity.home_wacn <> system.p25_wacn
                        OR identity.home_system_id <> system.p25_system_id)
                      AND NOT EXISTS (
                        SELECT 1 FROM p25_wuid_assignment_observation_summary assignment
                        WHERE assignment.radio_system_id = directory.radio_system_id
                          AND assignment.p25_subscriber_identity_id =
                            directory.p25_subscriber_identity_id)
                )
                SELECT * FROM subscriber_rows WHERE 1 = 1
                """.formatted(IDENTITY_KEY_SQL.formatted("affiliated_group"),
                IDENTITY_KEY_SQL.formatted("affiliated_group")));
            long radioSystemId = number(system.get("radio_system_id"));
            List<Object> parameters = new ArrayList<>(List.of(radioSystemId, radioSystemId));
            String selectedConfiguration = request.text("configuration_id");
            if(selectedConfiguration != null)
            {
                sql.append(" AND observation_configuration_id = ?");
                parameters.add(selectedConfiguration);
            }
            addIssiSubscriberSearch(sql, parameters, request.search());
            sql.append(" ORDER BY ").append(order(request, ISSI_SUBSCRIBER_SORT_COLUMNS, "last_seen"))
                .append(", canonical_wacn, canonical_system_id, canonical_subscriber_id, ")
                .append("last_observed_working_id LIMIT ? OFFSET ?");
            addPageParameters(parameters, request);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            mAliasResolver.enrichIssiSubscriberAliases(connection, rows, "identity_summary_id",
                "last_observed_working_id", "observation_alias_list_id", "alias_");
            enrichRadioSystemGroupIdentities(connection, rows, "affiliated_talkgroup_identity_summary_id",
                "affiliated_talkgroup_id", "affiliated_talkgroup_alias_");
            nestIssiObservationChannel(rows);

            for(Map<String,Object> row: rows)
            {
                //Observation history can precede the optional activity-directory projection. Only advertise a
                //radio-detail route when its required directory row actually exists.
                if(row.get("identity_summary_id") instanceof Number)
                {
                    WebEntityRef.put(row, identityReference(row, IDENTITY_KIND_RADIO,
                        textValue(row.get("identity_key"))));
                }
                WebEntityRef.put(row, "affiliated_talkgroup_entity_ref", identityReference(row,
                    IDENTITY_KIND_TALKGROUP, textValue(row.get("affiliated_talkgroup_identity_key"))));
            }

            return page(rows, request);
        });
    }

    /** One bounded page of foreign home-system summaries assembled from assignment, call, and band facts. */
    Map<String,Object> radioSystemIssiForeignSystems(String radioSystemKey, StatsRequest request)
    {
        return readSnapshot(connection -> {
            Map<String,Object> system = requireP25RadioSystem(connection, radioSystemKey);
            StringBuilder sql = new StringBuilder("""
                WITH assignment_totals AS (
                    SELECT identity.home_wacn, identity.home_system_id,
                        COUNT(DISTINCT assignment.p25_subscriber_identity_id)
                            AS wuid_observed_subscriber_count,
                        SUM(assignment.registration_count) AS registration_observation_count,
                        SUM(assignment.affiliation_count) AS affiliation_observation_count,
                        MIN(assignment.first_observed_ms) AS first_seen_ms,
                        MAX(assignment.last_observed_ms) AS last_seen_ms
                    FROM p25_wuid_assignment_observation_summary assignment
                    JOIN p25_subscriber_identity identity
                      ON identity.id = assignment.p25_subscriber_identity_id
                    JOIN radio_system serving ON serving.id = assignment.radio_system_id
                    WHERE assignment.radio_system_id = ?
                      AND (identity.home_wacn <> serving.p25_wacn
                        OR identity.home_system_id <> serving.p25_system_id)
                    GROUP BY identity.home_wacn, identity.home_system_id
                ), call_totals AS (
                    SELECT identity.home_wacn, identity.home_system_id,
                        SUM(directory.logical_call_count) AS logical_call_count,
                        SUM(directory.encrypted_logical_call_count) AS encrypted_logical_call_count
                    FROM radio_system_identity_summary directory
                    JOIN p25_subscriber_identity identity
                      ON identity.id = directory.p25_subscriber_identity_id
                    JOIN radio_system serving ON serving.id = directory.radio_system_id
                    WHERE directory.radio_system_id = ? AND directory.identity_kind_code = 2
                      AND (identity.home_wacn <> serving.p25_wacn
                        OR identity.home_system_id <> serving.p25_system_id)
                    GROUP BY identity.home_wacn, identity.home_system_id
                ), observed_subscribers AS (
                    SELECT identity.home_wacn, identity.home_system_id,
                        assignment.p25_subscriber_identity_id, assignment.first_observed_ms AS first_seen_ms,
                        assignment.last_observed_ms AS last_seen_ms
                    FROM p25_wuid_assignment_observation_summary assignment
                    JOIN p25_subscriber_identity identity
                      ON identity.id = assignment.p25_subscriber_identity_id
                    JOIN radio_system serving ON serving.id = assignment.radio_system_id
                    WHERE assignment.radio_system_id = ?
                      AND (identity.home_wacn <> serving.p25_wacn
                        OR identity.home_system_id <> serving.p25_system_id)
                    UNION ALL
                    SELECT identity.home_wacn, identity.home_system_id,
                        directory.p25_subscriber_identity_id, directory.first_seen_ms, directory.last_seen_ms
                    FROM radio_system_identity_summary directory
                    JOIN p25_subscriber_identity identity
                      ON identity.id = directory.p25_subscriber_identity_id
                    JOIN radio_system serving ON serving.id = directory.radio_system_id
                    WHERE directory.radio_system_id = ? AND directory.identity_kind_code = 2
                      AND (identity.home_wacn <> serving.p25_wacn
                        OR identity.home_system_id <> serving.p25_system_id)
                ), subscriber_totals AS (
                    SELECT home_wacn, home_system_id,
                        COUNT(DISTINCT p25_subscriber_identity_id) AS subscriber_count,
                        MIN(first_seen_ms) AS first_seen_ms, MAX(last_seen_ms) AS last_seen_ms
                    FROM observed_subscribers
                    GROUP BY home_wacn, home_system_id
                ), group_totals AS (
                    SELECT directory.home_wacn, directory.home_system_id,
                        SUM(directory.identity_kind_code = 1) AS talkgroup_count,
                        SUM(directory.identity_kind_code = 3) AS patch_group_count,
                        MIN(directory.first_seen_ms) AS first_seen_ms,
                        MAX(directory.last_seen_ms) AS last_seen_ms
                    FROM radio_system_identity_summary directory
                    JOIN radio_system serving ON serving.id = directory.radio_system_id
                    WHERE directory.radio_system_id = ? AND directory.identity_kind_code IN (1, 3)
                      AND directory.home_wacn >= 0 AND directory.home_system_id >= 0
                  AND directory.identity_id <= 65534
                      AND (directory.home_wacn <> serving.p25_wacn
                        OR directory.home_system_id <> serving.p25_system_id)
                    GROUP BY directory.home_wacn, directory.home_system_id
                ), band_totals AS (
                    SELECT band.foreign_wacn AS home_wacn, band.foreign_system_id AS home_system_id,
                        COUNT(DISTINCT band.band) AS band_count,
                        COUNT(*) AS band_observation_source_count,
                        MIN(band.first_seen_ms) AS first_seen_ms,
                        MAX(band.last_seen_ms) AS last_seen_ms
                    FROM p25_foreign_system_band_summary band
                    JOIN receiver_channel channel ON channel.id = band.channel_id
                    JOIN radio_system serving ON serving.id = channel.radio_system_id
                    WHERE channel.radio_system_id = ?
                      AND (band.foreign_wacn <> serving.p25_wacn
                        OR band.foreign_system_id <> serving.p25_system_id)
                    GROUP BY band.foreign_wacn, band.foreign_system_id
                ), foreign_systems AS (
                    SELECT home_wacn, home_system_id FROM subscriber_totals
                    UNION
                    SELECT home_wacn, home_system_id FROM group_totals
                    UNION
                    SELECT home_wacn, home_system_id FROM band_totals
                )
                SELECT foreign_systems.home_wacn AS foreign_wacn,
                    foreign_systems.home_system_id AS foreign_system_id,
                    coalesce(subscribers.subscriber_count, 0) AS subscriber_count,
                    coalesce(groups.talkgroup_count, 0) AS talkgroup_count,
                    coalesce(groups.patch_group_count, 0) AS patch_group_count,
                    coalesce(assignments.wuid_observed_subscriber_count, 0)
                        AS wuid_observed_subscriber_count,
                    coalesce(assignments.registration_observation_count, 0)
                        AS registration_observation_count,
                    coalesce(assignments.affiliation_observation_count, 0)
                        AS affiliation_observation_count,
                    coalesce(calls.logical_call_count, 0) AS logical_call_count,
                    coalesce(calls.encrypted_logical_call_count, 0) AS encrypted_logical_call_count,
                    coalesce(bands.band_count, 0) AS band_count,
                    coalesce(bands.band_observation_source_count, 0) AS band_observation_source_count,
                    min(coalesce(subscribers.first_seen_ms, bands.first_seen_ms, groups.first_seen_ms),
                        coalesce(bands.first_seen_ms, subscribers.first_seen_ms, groups.first_seen_ms),
                        coalesce(groups.first_seen_ms, subscribers.first_seen_ms, bands.first_seen_ms)) AS first_seen_ms,
                    max(coalesce(subscribers.last_seen_ms, bands.last_seen_ms, groups.last_seen_ms),
                        coalesce(bands.last_seen_ms, subscribers.last_seen_ms, groups.last_seen_ms),
                        coalesce(groups.last_seen_ms, subscribers.last_seen_ms, bands.last_seen_ms)) AS last_seen_ms,
                    ? AS radio_system_key, 1 AS protocol_code
                FROM foreign_systems
                LEFT JOIN assignment_totals assignments
                  ON assignments.home_wacn = foreign_systems.home_wacn
                 AND assignments.home_system_id = foreign_systems.home_system_id
                LEFT JOIN subscriber_totals subscribers
                  ON subscribers.home_wacn = foreign_systems.home_wacn
                 AND subscribers.home_system_id = foreign_systems.home_system_id
                LEFT JOIN call_totals calls
                  ON calls.home_wacn = foreign_systems.home_wacn
                 AND calls.home_system_id = foreign_systems.home_system_id
                LEFT JOIN group_totals groups
                  ON groups.home_wacn = foreign_systems.home_wacn
                 AND groups.home_system_id = foreign_systems.home_system_id
                LEFT JOIN band_totals bands
                  ON bands.home_wacn = foreign_systems.home_wacn
                 AND bands.home_system_id = foreign_systems.home_system_id
                WHERE 1 = 1
                """);
            long radioSystemId = number(system.get("radio_system_id"));
            List<Object> parameters = new ArrayList<>(List.of(radioSystemId, radioSystemId,
                radioSystemId, radioSystemId, radioSystemId, radioSystemId, radioSystemKey));
            addIssiForeignSystemSearch(sql, parameters, request.search());
            sql.append(" ORDER BY ").append(order(request, ISSI_FOREIGN_SYSTEM_SORT_COLUMNS, "last_seen"))
                .append(", foreign_systems.home_wacn, foreign_systems.home_system_id LIMIT ? OFFSET ?");
            addPageParameters(parameters, request);
            return page(queryRows(connection, sql.toString(), parameters.toArray()), request);
        });
    }

    /** System-wide, channel-provenance-preserving page of foreign P25 advertised band plans. */
    Map<String,Object> radioSystemIssiFrequencyBands(String radioSystemKey, StatsRequest request)
    {
        return readSnapshot(connection -> {
            Map<String,Object> system = requireP25RadioSystem(connection, radioSystemKey);
            long currentSince = System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS;
            StringBuilder source = new StringBuilder("""
                FROM p25_foreign_system_band_summary summary
                JOIN receiver_channel channel ON channel.id = summary.channel_id
                JOIN radio_system system ON system.id = channel.radio_system_id
                JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                LEFT JOIN p25_site_snapshot site ON site.channel_id = channel.id
                LEFT JOIN p25_foreign_system_band current
                  ON current.channel_id = summary.channel_id
                 AND current.foreign_wacn = summary.foreign_wacn
                 AND current.foreign_system_id = summary.foreign_system_id
                 AND current.band = summary.band
                WHERE channel.radio_system_id = ?
                  AND (summary.foreign_wacn <> system.p25_wacn
                    OR summary.foreign_system_id <> system.p25_system_id)
                """);
            List<Object> filters = new ArrayList<>(List.of(number(system.get("radio_system_id"))));
            String configuration = request.text("configuration_id");
            if(configuration != null)
            {
                source.append(" AND config.configuration_id = ?");
                filters.add(configuration);
            }
            StatsIdentitySearch.appendIssiBand(source, filters, request.search());
            long total = scalarLong(connection, "SELECT count(*) " + source, filters.toArray());
            StringBuilder sql = new StringBuilder("""
                SELECT summary.foreign_wacn, summary.foreign_system_id, summary.band,
                    coalesce(current.channel_type, summary.channel_type) AS channel_type_code,
                    coalesce(current.base_hz, summary.base_hz) AS base_hz,
                    coalesce(current.spacing_hz, summary.spacing_hz) AS spacing_hz,
                    coalesce(current.transmit_offset_hz, summary.transmit_offset_hz)
                        AS transmit_offset_hz,
                    current.confirmed_at_ms, summary.first_seen_ms, summary.last_seen_ms,
                    summary.observation_count,
                    CASE WHEN max(coalesce(current.confirmed_at_ms, 0), summary.last_seen_ms) >= ?
                        THEN 'CURRENT' ELSE 'HISTORICAL' END AS state,
                    config.configuration_id AS observation_configuration_id,
                    nullif(trim(config.site_name), '') AS observation_site_name,
                    nullif(trim(config.name), '') AS observation_name,
                    site.nac AS observation_nac, site.rfss AS observation_rfss,
                    site.site AS observation_site_id,
                    system.system_key AS radio_system_key, system.protocol_code
                """).append(source);
            sql.append(" ORDER BY ").append(order(request, ISSI_BAND_SORT_COLUMNS, "identity"))
                .append(", summary.foreign_wacn, summary.foreign_system_id, summary.band, config.configuration_id")
                .append(" LIMIT ? OFFSET ?");
            List<Object> parameters = new ArrayList<>();
            parameters.add(currentSince);
            parameters.addAll(filters);
            addPageParameters(parameters, request);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            nestIssiObservationChannel(rows);
            Map<String,Object> response = page(rows, request);
            response.put("total_count", total);
            return response;
        });
    }

    private static long countRadioSystemRadios(Connection connection, String radioSystemKey, StatsRequest request)
        throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
            SELECT COUNT(*)
            FROM radio_system_identity_summary summary
            JOIN radio_system system ON system.id = summary.radio_system_id
            LEFT JOIN trunked_radio_affiliation affiliation
              ON affiliation.radio_system_id = system.id AND affiliation.radio_identity_id = summary.id
            LEFT JOIN trunked_radio_channel_presence presence
              ON presence.radio_system_id = system.id AND presence.radio_identity_id = summary.id
            LEFT JOIN receiver_channel presence_channel ON presence_channel.id = presence.channel_id
            LEFT JOIN configuration_channel presence_config
              ON presence_config.configuration_id = presence_channel.configuration_id
            WHERE system.system_key = ? AND summary.identity_kind_code = 2
            """);
        List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));
        StatsIdentitySearch.append(sql, parameters, radioSystemKey, request.search(), "RADIO_ID", true);
        addRadioFilters(sql, parameters, request, "affiliation.radio_identity_id IS NOT NULL");
        return scalarLong(connection, sql.toString(), parameters.toArray());
    }

    private List<Map<String,Object>> queryRadioSystemRadios(Connection connection, String radioSystemKey,
                                                             StatsRequest request, int limit, int offset)
        throws SQLException
    {
        return queryRadioSystemRadios(connection, radioSystemKey, request, limit, offset, ignored -> {});
    }

    private List<Map<String,Object>> queryRadioSystemRadios(Connection connection, String radioSystemKey,
                                                             StatsRequest request, int limit, int offset,
                                                             Consumer<IdentityDirectoryQuery> queryObserver)
        throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    %s,
                    affiliated_group.identity_id AS affiliated_talkgroup_id,
                    affiliated_group.id AS affiliated_talkgroup_identity_summary_id,
                    %s AS affiliated_talkgroup_identity_key,
                    affiliation.confirmed_at_ms AS affiliation_confirmed_at_ms,
                    CASE WHEN affiliation.radio_identity_id IS NOT NULL THEN 1 ELSE 0 END AS currently_affiliated,
                    NULL AS working_subscriber_id,
                    %s
                FROM radio_system_identity_summary summary
                JOIN radio_system system ON system.id = summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                LEFT JOIN trunked_radio_affiliation affiliation
                  ON affiliation.radio_system_id = system.id AND affiliation.radio_identity_id = summary.id
                LEFT JOIN radio_system_identity_summary affiliated_group
                  ON affiliated_group.id = affiliation.talkgroup_identity_id
                 AND affiliated_group.radio_system_id = affiliation.radio_system_id
                %s
                WHERE system.system_key = ? AND summary.identity_kind_code = 2
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
            TRUNKED_IDENTITY_DIRECTORY_PROJECTION_SQL,
            IDENTITY_KEY_SQL.formatted("affiliated_group"), radioPresenceSelect(),
            radioPresenceJoins("summary.id")));
        List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));
        StatsIdentitySearch.append(sql, parameters, radioSystemKey, request.search(), "RADIO_ID", true);
        addRadioFilters(sql, parameters, request, "affiliation.radio_identity_id IS NOT NULL");
        sql.append(" ORDER BY ").append(order(request, RADIO_SORT_COLUMNS, "logical_call_count"))
            .append(", summary.identity_id LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        IdentityDirectoryQuery query = new IdentityDirectoryQuery(sql.toString(), parameters);
        queryObserver.accept(query);
        List<Map<String,Object>> rows = queryRows(connection, query.sql(), query.parameters().toArray());
        enrichRadioSystemRadios(connection, rows, "native_id", "alias_");
        enrichRadioSystemGroupIdentities(connection, rows, "affiliated_talkgroup_identity_summary_id",
            "affiliated_talkgroup_id", "affiliated_talkgroup_alias_");
        nestRadioPresence(rows);

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, identityReference(row, IDENTITY_KIND_RADIO,
                textValue(row.get("identity_key"))));
            WebEntityRef.put(row, "affiliated_talkgroup_entity_ref", identityReference(row,
                IDENTITY_KIND_TALKGROUP, textValue(row.get("affiliated_talkgroup_identity_key"))));
        }

        return rows;
    }

    /** Fixed-width channel-presence projection; current state contributes at most one row for each radio. */
    private static String radioPresenceSelect()
    {
        return """
            CASE presence.evidence_code WHEN 1 THEN 'registration' WHEN 2 THEN 'affiliation' END
                AS presence_evidence,
            presence.confirmed_at_ms AS presence_confirmed_at_ms,
            presence_config.configuration_id AS presence_configuration_id,
            system.protocol_code AS presence_protocol_code,
            system.p25_wacn AS presence_wacn,
            CASE WHEN system.protocol_code = 1 THEN system.p25_system_id
                ELSE presence_trunked.observed_system_id END
                AS presence_system_id,
            presence_trunked.observed_network_id AS presence_network_id,
            CASE WHEN system.protocol_code = 1 THEN presence_p25.nac END
                AS presence_nac,
            CASE WHEN system.protocol_code = 1 THEN presence_p25.rfss END
                AS presence_rfss,
            CASE WHEN system.protocol_code = 1 THEN presence_p25.site
                ELSE presence_trunked.observed_site_id END AS presence_site_id,
            CASE WHEN system.protocol_code IN (3, 4) THEN presence_trunked.observed_ran END AS presence_ran,
            nullif(trim(presence_config.site_name), '') AS presence_site_name,
            nullif(trim(presence_config.name), '') AS presence_name
            """;
    }

    private static String radioPresenceJoins(String radioIdColumn)
    {
        return """
            LEFT JOIN trunked_radio_channel_presence presence
              ON presence.radio_system_id = system.id AND presence.radio_identity_id = %s
            LEFT JOIN receiver_channel presence_channel ON presence_channel.id = presence.channel_id
            LEFT JOIN p25_site_snapshot presence_p25
              ON system.protocol_code = 1 AND presence_p25.channel_id = presence_channel.id
            LEFT JOIN trunked_site_snapshot presence_trunked
              ON system.protocol_code IN (3, 4) AND presence_trunked.channel_id = presence_channel.id
            LEFT JOIN configuration_channel presence_config
              ON presence_config.configuration_id = presence_channel.configuration_id
            """.formatted(radioIdColumn);
    }

    private static void addRadioFilters(StringBuilder sql, List<Object> parameters, StatsRequest request,
                                        String currentlyAffiliatedSql)
    {
        Boolean affiliated = request.optionalBoolean("affiliated");

        if(affiliated != null)
        {
            sql.append(affiliated ? " AND (" : " AND NOT (").append(currentlyAffiliatedSql).append(')');
        }

        String configurationId = request.text("configuration_id");

        if(configurationId != null)
        {
            sql.append(" AND presence_config.configuration_id = ?");
            parameters.add(configurationId);
        }
    }

    private static void nestRadioPresence(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            Object configurationId = row.remove("presence_configuration_id");
            Object evidence = row.remove("presence_evidence");
            Object confirmedAt = row.remove("presence_confirmed_at_ms");

            if(evidence == null || confirmedAt == null)
            {
                removePresenceColumns(row);
                row.put("presence", null);
                continue;
            }

            Map<String,Object> channel = new LinkedHashMap<>();
            channel.put("configuration_id", configurationId);
            movePresenceColumn(row, channel, "protocol_code");
            movePresenceColumn(row, channel, "wacn");
            movePresenceColumn(row, channel, "system_id");
            movePresenceColumn(row, channel, "network_id");
            movePresenceColumn(row, channel, "nac");
            movePresenceColumn(row, channel, "rfss");
            movePresenceColumn(row, channel, "site_id");
            movePresenceColumn(row, channel, "ran");
            movePresenceColumn(row, channel, "site_name");
            movePresenceColumn(row, channel, "name");

            if(configurationId instanceof String channelId && !channelId.isBlank())
            {
                WebEntityRef.put(channel, WebEntityRef.channel(channelId));
            }

            Map<String,Object> presence = new LinkedHashMap<>();
            presence.put("evidence", evidence);
            presence.put("confirmed_at_ms", confirmedAt);
            presence.put("channel", channel);
            row.put("presence", presence);
        }
    }

    private static void movePresenceColumn(Map<String,Object> row, Map<String,Object> channel, String name)
    {
        Object value = row.remove("presence_" + name);

        if(value != null || "site_name".equals(name) || "name".equals(name))
        {
            channel.put(name, value);
        }
    }

    private static void removePresenceColumns(Map<String,Object> row)
    {
        for(String name: List.of("protocol_code", "wacn", "system_id", "network_id", "nac", "rfss",
            "site_id", "ran", "site_name", "name", "configuration_id"))
        {
            row.remove("presence_" + name);
        }
    }

    /** Moves the receiver channel that supplied an ISSI observation into one explicit provenance object. */
    private static void nestIssiObservationChannel(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            Object configurationId = row.remove("observation_configuration_id");
            Map<String,Object> channel = new LinkedHashMap<>();
            channel.put("configuration_id", configurationId);
            channel.put("protocol_code", StatsApiProtocol.P25.databaseCode());

            for(String name: List.of("site_name", "name", "nac", "rfss", "site_id"))
            {
                Object value = row.remove("observation_" + name);
                if(value != null || "site_name".equals(name) || "name".equals(name))
                {
                    channel.put(name, value);
                }
            }

            if(configurationId instanceof String channelId && !channelId.isBlank())
            {
                WebEntityRef.put(channel, WebEntityRef.channel(channelId));
                row.put("observed_on", channel);
            }
            else
            {
                row.put("observed_on", null);
            }
        }
    }

    Map<String,Object> radioSystemTalkerAliases(String radioSystemKey, StatsRequest request)
    {
        return readSnapshot(connection -> {
            requireRadioSystem(connection, radioSystemKey);
            List<Map<String,Object>> rows = queryRadioSystemTalkerAliases(connection, radioSystemKey, request,
                request.limit() + 1, request.offset());
            Map<String,Object> response = page(rows, request);
            response.put("total_count", countRadioSystemTalkerAliases(connection, radioSystemKey, request));
            return response;
        });
    }

    private List<Map<String,Object>> queryRadioSystemTalkerAliases(Connection connection, String radioSystemKey,
                                                                   StatsRequest request, int limit, int offset)
        throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    %s
                FROM radio_system_identity_summary summary
                JOIN radio_system system ON system.id = summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                WHERE system.system_key = ? AND summary.identity_kind_code = 2
                  AND summary.last_talker_alias IS NOT NULL
                  AND trim(summary.last_talker_alias) <> ''
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
            TRUNKED_IDENTITY_DIRECTORY_PROJECTION_SQL));
        List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));

        StatsIdentitySearch.append(sql, parameters, radioSystemKey, request.search(), "RADIO_ID", true);

        sql.append(" ORDER BY ").append(order(request, TALKER_ALIAS_SORT_COLUMNS, "talker_alias"))
            .append(", summary.identity_id LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        enrichRadioSystemRadios(connection, rows, "native_id", "alias_");

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, identityReference(row, IDENTITY_KIND_RADIO,
                textValue(row.get("identity_key"))));
        }

        return rows;
    }

    private static long countRadioSystemTalkerAliases(Connection connection, String radioSystemKey,
                                                       StatsRequest request) throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
            SELECT COUNT(*)
            FROM radio_system_identity_summary summary
            JOIN radio_system system ON system.id = summary.radio_system_id
            WHERE system.system_key = ? AND summary.identity_kind_code = 2
              AND summary.last_talker_alias IS NOT NULL
              AND trim(summary.last_talker_alias) <> ''
            """);
        List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));
        StatsIdentitySearch.append(sql, parameters, radioSystemKey, request.search(), "RADIO_ID", true);
        return scalarLong(connection, sql.toString(), parameters.toArray());
    }

    Map<String,Object> radioSystemGroupIdentity(String radioSystemKey, String identityKey)
    {
        RadioSystemIdentityKey.Identity identity = parsePathIdentityKey(identityKey, Set.of(
            IDENTITY_KIND_TALKGROUP, IDENTITY_KIND_PATCH_GROUP), "identity_key");
        int identityKind = identity.kindCode();
        int groupIdentity = identity.identityId();

        return readSnapshot(connection -> {
            Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
            requireCompatibleIdentity(radioSystem, identity, "Group identity not found");
            List<Map<String,Object>> rows = queryRows(connection, """
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    %s,
                    summary.identity_kind_code AS group_identity_kind_code,
                    (SELECT COUNT(*) FROM trunked_radio_group_summary relationship
                        WHERE relationship.radio_system_id = summary.radio_system_id
                          AND relationship.group_identity_id = summary.id
                          AND relationship.group_kind_code = summary.identity_kind_code) AS radios,
                    (SELECT COUNT(*) FROM trunked_radio_affiliation affiliation
                        WHERE summary.identity_kind_code = 1
                          AND affiliation.radio_system_id = summary.radio_system_id
                          AND affiliation.talkgroup_identity_id = summary.id) AS affiliated_radios,
                    (SELECT COUNT(DISTINCT presence.channel_id)
                      FROM trunked_radio_affiliation affiliation
                      JOIN trunked_radio_channel_presence presence
                        ON presence.radio_system_id = affiliation.radio_system_id
                       AND presence.radio_identity_id = affiliation.radio_identity_id
                      WHERE summary.identity_kind_code = 1
                        AND affiliation.radio_system_id = summary.radio_system_id
                        AND affiliation.talkgroup_identity_id = summary.id) AS affiliated_channels
                FROM radio_system_identity_summary summary
                JOIN radio_system system ON system.id = summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                WHERE system.system_key = ? AND summary.identity_kind_code = ?
                  AND summary.home_wacn = ? AND summary.home_system_id = ? AND summary.identity_id = ?
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
                TRUNKED_IDENTITY_DIRECTORY_PROJECTION_SQL), radioSystemKey, identityKind,
                identity.homeWacn(), identity.homeSystemId(), groupIdentity);
            enrichRadioSystemGroupIdentities(connection, rows, "native_id", "alias_");
            enrichSummaryEncryption(rows);
            if(rows.isEmpty())
            {
                rows = List.of(unobservedGroupIdentity(radioSystem, identityKey, identity));
                enrichRadioSystemGroupIdentities(connection, rows, "native_id", "alias_");
            }
            Map<String,Object> row = rows.getFirst();
            row.put("system_name", radioSystem.get("system_name"));

            attachCallTotalsCoverage(connection, row);
            row.put("signaling_totals_started_at_ms", radioSystemMetricStartedAt(connection));
            attachGroupChannelObservationCoverage(connection, row);
            row.put("capabilities", groupIdentityCapabilities((int)number(row.get("protocol_code")),
                (int)number(row.get("group_identity_kind_code"))));
            WebEntityRef.put(row, identityKind == IDENTITY_KIND_PATCH_GROUP ?
                WebEntityRef.patchGroup(radioSystemKey, identityKey) :
                WebEntityRef.talkgroup(radioSystemKey, identityKey));
            WebEntityRef.put(row, "radio_system_entity_ref", WebEntityRef.radioSystem(radioSystemKey));
            return Map.of("group_identity", row);
        });
    }

    /** A valid configured Alias can be opened before the receiver has retained activity for it. */
    private static Map<String,Object> unobservedGroupIdentity(Map<String,Object> radioSystem, String identityKey,
                                                               RadioSystemIdentityKey.Identity identity)
    {
        Map<String,Object> row = new LinkedHashMap<>();
        for(String field: List.of("radio_system_id", "radio_system_key", "protocol_code", "address_domain_code",
            "protocol", "wacn", "system_id", "network_id", "dmr_model_code",
            "nxdn_location_category_code", "variant", "system_name"))
        {
            if(radioSystem.get(field) != null)
            {
                row.put(field, radioSystem.get(field));
            }
        }
        row.put("identity_key", identityKey);
        row.put("native_id", identity.identityId());
        row.put("group_identity_kind_code", identity.kindCode());
        row.put("logical_call_count", 0L);
        row.put("source_logical_call_count", 0L);
        row.put("target_logical_call_count", 0L);
        row.put("encrypted_logical_call_count", 0L);
        row.put("recorded_logical_call_count", 0L);
        row.put("stream_submitted_logical_call_count", 0L);
        row.put("signaling_observation_count", 0L);
        row.put("radios", 0L);
        row.put("affiliated_radios", 0L);
        row.put("affiliated_channels", 0L);
        row.put("channel_observation_count", 0L);
        for(String field: GROUP_IDENTITY_SIGNALING_FIELDS)
        {
            row.put(observationCountField(field), 0L);
        }
        return row;
    }

    Map<String,Object> radioSystemGroupIdentityActivity(String radioSystemKey, String identityKey,
                                                         StatsRequest request)
    {
        RadioSystemIdentityKey.Identity identity = parsePathIdentityKey(identityKey, Set.of(
            IDENTITY_KIND_TALKGROUP, IDENTITY_KIND_PATCH_GROUP), "identity_key");
        int identityKind = identity.kindCode();
        ActivityRange requestedRange = activityRange(request);
        long rangeMilliseconds = requestedRange.milliseconds();
        long sourceBuckets = Math.max(1, (rangeMilliseconds + HOUR_MILLISECONDS - 1) / HOUR_MILLISECONDS);
        long combinedHours = Math.max(1, (sourceBuckets + ACTIVITY_TARGET_POINTS - 1) / ACTIVITY_TARGET_POINTS);
        long bucketMilliseconds = combinedHours * HOUR_MILLISECONDS;
        long toMilliseconds = System.currentTimeMillis();
        long throughMilliseconds = Math.floorDiv(toMilliseconds, bucketMilliseconds) * bucketMilliseconds;
        long pointCount = Math.max(1, (rangeMilliseconds + bucketMilliseconds - 1) / bucketMilliseconds);
        long fromMilliseconds = throughMilliseconds - (pointCount - 1) * bucketMilliseconds;
        long untilMilliseconds = throughMilliseconds + bucketMilliseconds;
        String responseRange = requestedRange.label();

        return read(connection -> {
            Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
            requireCompatibleIdentity(radioSystem, identity, "Group identity not found");
            long summaryId = requireIdentitySummaryId(connection, number(radioSystem.get("radio_system_id")),
                identity, "Group identity not found");
            List<Map<String,Object>> stored = queryRows(connection, """
                SELECT CAST(bucket.bucket_start_ms / ? AS INTEGER) * ? AS time_ms,
                    SUM(bucket.logical_call_count) AS logical_call_count,
                    SUM(bucket.encrypted_logical_call_count) AS encrypted_logical_call_count,
                    SUM(bucket.recorded_output_count) AS recorded_logical_call_count,
                    SUM(bucket.streamed_output_count) AS stream_submitted_logical_call_count
                FROM trunked_logical_call_identity_bucket bucket
                WHERE bucket.radio_system_id = ? AND bucket.identity_role_code = ?
                    AND bucket.identity_summary_id = ?
                    AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
                GROUP BY time_ms
                ORDER BY time_ms
                LIMIT ?
                """, bucketMilliseconds, bucketMilliseconds, radioSystem.get("radio_system_id"),
                IDENTITY_ROLE_DESTINATION, summaryId, fromMilliseconds, untilMilliseconds,
                pointCount + 1);

            if(stored.size() > pointCount)
            {
                throw new StatsApiException(413, "activity_history_too_large",
                    "Activity history exceeded the requested point limit");
            }
            Map<Long,Map<String,Object>> storedByTime = new LinkedHashMap<>();

            for(Map<String,Object> row: stored)
            {
                if(row.get("time_ms") instanceof Number timestamp)
                {
                    storedByTime.put(timestamp.longValue(), row);
                }
            }

            List<Map<String,Object>> series = new ArrayList<>();
            Map<String,Long> totals = new LinkedHashMap<>();

            for(String field: TALKGROUP_ACTIVITY_FIELDS)
            {
                totals.put(field, 0L);
            }

            for(long timestamp = fromMilliseconds; timestamp <= throughMilliseconds;
                timestamp += bucketMilliseconds)
            {
                Map<String,Object> storedRow = storedByTime.get(timestamp);
                Map<String,Object> point = new LinkedHashMap<>();
                point.put("time_ms", timestamp);

                for(String field: CALL_ACTIVITY_FIELDS)
                {
                    long value = storedRow != null ? number(storedRow.get(field)) : 0L;
                    point.put(field, value);
                    totals.compute(field, (key, total) -> total + value);
                }

                series.add(point);
            }

            List<Map<String,Object>> summary = queryRows(connection, """
                SELECT *
                FROM radio_system_identity_summary
                WHERE id = ? AND radio_system_id = ?
                """, summaryId, radioSystem.get("radio_system_id"));

            if(!summary.isEmpty())
            {
                for(String field: GROUP_IDENTITY_SIGNALING_FIELDS)
                {
                    totals.put(observationCountField(field), number(summary.getFirst().get(field)));
                }
            }

            Map<String,Object> response = new LinkedHashMap<>();
            response.put("range", responseRange);
            response.put("from_ms", fromMilliseconds);
            response.put("to_ms", toMilliseconds);
            response.put("bucket_ms", bucketMilliseconds);
            response.put("logical_metric_start_ms", radioSystemMetricStartedAt(connection));
            response.put("call_totals_started_at_ms", trunkedLogicalCallMetricsStartedAt(connection));
            response.put("signaling_totals_started_at_ms", radioSystemMetricStartedAt(connection));
            response.put("counts_as_of_ms", System.currentTimeMillis());
            response.put("totals", totals);
            response.put("series", series);
            return response;
        });
    }

    Map<String,Object> radio(String radioSystemKey, String identityKey)
    {
        RadioSystemIdentityKey.Identity identity = parsePathIdentityKey(identityKey,
            Set.of(IDENTITY_KIND_RADIO), "identity_key");
        return readSnapshot(connection -> {
            Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);
            requireCompatibleIdentity(radioSystem, identity, "Radio not found");
            Long summaryId = findIdentitySummaryId(connection, number(radioSystem.get("radio_system_id")), identity);
            List<Map<String,Object>> rows = queryRows(connection, """
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    %s,
                    affiliated_group.identity_id AS affiliated_talkgroup_id,
                    affiliated_group.id AS affiliated_talkgroup_identity_summary_id,
                    %s AS affiliated_talkgroup_identity_key,
                    affiliation.confirmed_at_ms AS affiliation_confirmed_at_ms,
                    CASE WHEN affiliation.radio_identity_id IS NOT NULL THEN 1 ELSE 0 END AS currently_affiliated,
                    NULL AS working_subscriber_id,
                    (SELECT COUNT(*) FROM trunked_radio_group_summary relationship
                        WHERE relationship.radio_system_id = summary.radio_system_id
                          AND relationship.radio_identity_id = summary.id) AS groups,
                    %s
                FROM radio_system_identity_summary summary
                JOIN radio_system system ON system.id = summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                LEFT JOIN trunked_radio_affiliation affiliation
                  ON affiliation.radio_system_id = system.id AND affiliation.radio_identity_id = summary.id
                LEFT JOIN radio_system_identity_summary affiliated_group
                  ON affiliated_group.id = affiliation.talkgroup_identity_id
                 AND affiliated_group.radio_system_id = affiliation.radio_system_id
                %s
                WHERE system.system_key = ? AND summary.identity_kind_code = 2
                  AND summary.id = ?
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
                TRUNKED_IDENTITY_DIRECTORY_PROJECTION_SQL,
                IDENTITY_KEY_SQL.formatted("affiliated_group"), radioPresenceSelect(),
                radioPresenceJoins("summary.id")), radioSystemKey, summaryId);
            enrichRadioSystemRadios(connection, rows, "native_id", "alias_");
            enrichRadioSystemGroupIdentities(connection, rows, "affiliated_talkgroup_identity_summary_id",
                "affiliated_talkgroup_id", "affiliated_talkgroup_alias_");
            enrichSummaryEncryption(rows);
            nestRadioPresence(rows);
            if(rows.isEmpty())
            {
                rows = List.of(unobservedRadio(radioSystem, identityKey, identity));
                enrichRadioSystemRadios(connection, rows, "native_id", "alias_");
            }
            Map<String,Object> row = rows.getFirst();
            row.put("system_name", radioSystem.get("system_name"));

            attachCallTotalsCoverage(connection, row);
            row.put("signaling_totals_started_at_ms", radioSystemMetricStartedAt(connection));
            row.put("capabilities", radioSystemCapabilities((int)number(row.get("protocol_code"))));
            WebEntityRef.put(row, identityReference(row, IDENTITY_KIND_RADIO,
                textValue(row.get("identity_key"))));
            WebEntityRef.put(row, "radio_system_entity_ref", WebEntityRef.radioSystem(radioSystemKey));
            WebEntityRef.put(row, "affiliated_talkgroup_entity_ref", identityReference(row,
                IDENTITY_KIND_TALKGROUP, textValue(row.get("affiliated_talkgroup_identity_key"))));
            return Map.of("radio", row);
        });
    }

    /** A configured radio Alias can have a destination before that radio has any retained activity. */
    private static Map<String,Object> unobservedRadio(Map<String,Object> radioSystem, String identityKey,
                                                      RadioSystemIdentityKey.Identity identity)
    {
        Map<String,Object> row = new LinkedHashMap<>();
        for(String field: List.of("radio_system_id", "radio_system_key", "protocol_code", "address_domain_code",
            "protocol", "wacn", "system_id", "network_id", "dmr_model_code",
            "nxdn_location_category_code", "variant", "system_name"))
        {
            if(radioSystem.get(field) != null)
            {
                row.put(field, radioSystem.get(field));
            }
        }
        row.put("identity_key", identityKey);
        row.put("native_id", identity.identityId());
        row.put("logical_call_count", 0L);
        row.put("source_logical_call_count", 0L);
        row.put("target_logical_call_count", 0L);
        row.put("encrypted_logical_call_count", 0L);
        row.put("recorded_logical_call_count", 0L);
        row.put("stream_submitted_logical_call_count", 0L);
        row.put("signaling_observation_count", 0L);
        row.put("groups", 0L);
        row.put("currently_affiliated", 0);
        row.put("presence", null);
        for(String field: GROUP_IDENTITY_SIGNALING_FIELDS)
        {
            row.put(observationCountField(field), 0L);
        }
        return row;
    }

    Map<String,Object> radioSystemRelationships(String radioSystemKey, StatsRequest request)
    {
        String groupIdentityKey = request.text("group_identity_key");
        String radioIdentityKey = request.text("radio_identity_key");

        if(groupIdentityKey == null && radioIdentityKey == null)
        {
            throw new StatsApiException(400, "radio_identity_key or group_identity_key is required");
        }

        RadioSystemIdentityKey.Identity groupIdentity = groupIdentityKey != null ?
            parseQueryIdentityKey(groupIdentityKey, Set.of(IDENTITY_KIND_TALKGROUP, IDENTITY_KIND_PATCH_GROUP),
                "group_identity_key") : null;
        RadioSystemIdentityKey.Identity radio = radioIdentityKey != null ?
            parseQueryIdentityKey(radioIdentityKey, Set.of(IDENTITY_KIND_RADIO), "radio_identity_key") : null;

        return readSnapshot(connection -> {
            Map<String,Object> radioSystem = requireRadioSystem(connection, radioSystemKey);

            if(groupIdentity != null)
            {
                requireCompatibleIdentity(radioSystem, groupIdentity, "Group identity not found");
            }

            if(radio != null)
            {
                requireCompatibleIdentity(radioSystem, radio, "Radio not found");
            }

            Long groupSummaryId = groupIdentity != null ? requireIdentitySummaryId(connection,
                number(radioSystem.get("radio_system_id")), groupIdentity, "Group identity not found") : null;
            Long radioSummaryId = radio != null ? requireIdentitySummaryId(connection,
                number(radioSystem.get("radio_system_id")), radio, "Radio not found") : null;

            StringBuilder sql = new StringBuilder("""
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                        WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                    %s,
                    relationship.radio_system_id, radio.identity_id AS radio_native_id,
                    radio.id AS radio_identity_summary_id,
                    radio.p25_subscriber_identity_id,
                    radio_canonical.home_wacn AS radio_canonical_wacn,
                    radio_canonical.home_system_id AS radio_canonical_system_id,
                    radio_canonical.subscriber_id AS radio_canonical_subscriber_id,
                    NULL AS radio_working_subscriber_id,
                    %s AS radio_identity_key,
                    group_identity.identity_id AS group_native_id,
                    group_identity.id AS group_identity_summary_id,
                    %s AS group_identity_key,
                    relationship.group_kind_code AS group_identity_kind_code,
                    relationship.first_seen_ms,
                    relationship.last_seen_ms, %s,
                    relationship.last_encryption_algorithm_id,
                    relationship.last_encryption_key_id,
                    radio.last_talker_alias,
                    CASE WHEN %s THEN 1 ELSE 0 END AS currently_affiliated,
                    %s
                FROM trunked_radio_group_summary relationship
                JOIN radio_system system ON system.id = relationship.radio_system_id
                JOIN radio_system_identity_summary radio
                  ON radio.radio_system_id = relationship.radio_system_id AND radio.identity_kind_code = 2
                 AND radio.id = relationship.radio_identity_id
                LEFT JOIN p25_subscriber_identity radio_canonical
                  ON radio_canonical.id = radio.p25_subscriber_identity_id
                JOIN radio_system_identity_summary group_identity
                  ON group_identity.radio_system_id = relationship.radio_system_id
                 AND group_identity.identity_kind_code = relationship.group_kind_code
                 AND group_identity.id = relationship.group_identity_id
                LEFT JOIN trunked_radio_affiliation affiliation
                  ON affiliation.radio_system_id = relationship.radio_system_id
                 AND affiliation.radio_identity_id = relationship.radio_identity_id
                %s
                WHERE system.system_key = ?
                """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL,
                IDENTITY_KEY_SQL.formatted("radio"),
                IDENTITY_KEY_SQL.formatted("group_identity"), TRUNKED_RELATIONSHIP_METRIC_PROJECTION_SQL,
                CURRENT_RELATIONSHIP_AFFILIATION_SQL, radioPresenceSelect(),
                radioPresenceJoins("relationship.radio_identity_id")));
            List<Object> parameters = new ArrayList<>(List.of(radioSystemKey));
            addRelationshipIdentityFilters(sql, parameters, groupSummaryId, radioSummaryId);
            addRadioFilters(sql, parameters, request, CURRENT_RELATIONSHIP_AFFILIATION_SQL);

            sql.append(" ORDER BY ").append(order(request, RELATIONSHIP_SORT_COLUMNS, "last_seen"))
                .append(", relationship.group_kind_code, group_identity.identity_id, radio.identity_id")
                .append(" LIMIT ? OFFSET ?");
            addPageParameters(parameters, request);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            enrichRadioSystemRadios(connection, rows, "radio_identity_summary_id", "radio_native_id",
                "radio_alias_");
            enrichRadioSystemGroupIdentities(connection, rows, "group_identity_summary_id",
                "group_native_id", "group_identity_alias_");
            nestRadioPresence(rows);

            for(Map<String,Object> row: rows)
            {
                WebEntityRef.put(row, "radio_entity_ref", identityReference(row, IDENTITY_KIND_RADIO,
                    textValue(row.get("radio_identity_key"))));
                WebEntityRef.put(row, "group_identity_entity_ref", identityReference(row,
                    (int)number(row.get("group_identity_kind_code")),
                    textValue(row.get("group_identity_key"))));
            }

            Map<String,Object> response = page(rows, request);
            response.put("total_count", countRadioGroupRelationships(connection, radioSystemKey, groupSummaryId,
                radioSummaryId, request));
            return response;
        });
    }

    private static long countRadioGroupRelationships(Connection connection, String systemKey, Long groupSummaryId,
                                                      Long radioSummaryId, StatsRequest request)
        throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
            SELECT COUNT(*)
            FROM trunked_radio_group_summary relationship
            JOIN radio_system system ON system.id = relationship.radio_system_id
            LEFT JOIN trunked_radio_affiliation affiliation
              ON affiliation.radio_system_id = relationship.radio_system_id
             AND affiliation.radio_identity_id = relationship.radio_identity_id
            LEFT JOIN trunked_radio_channel_presence presence
              ON presence.radio_system_id = relationship.radio_system_id
             AND presence.radio_identity_id = relationship.radio_identity_id
            LEFT JOIN receiver_channel presence_channel ON presence_channel.id = presence.channel_id
            LEFT JOIN configuration_channel presence_config
              ON presence_config.configuration_id = presence_channel.configuration_id
            WHERE system.system_key = ?
            """);
        List<Object> parameters = new ArrayList<>(List.of(systemKey));
        addRelationshipIdentityFilters(sql, parameters, groupSummaryId, radioSummaryId);
        addRadioFilters(sql, parameters, request, CURRENT_RELATIONSHIP_AFFILIATION_SQL);
        return scalarLong(connection, sql.toString(), parameters.toArray());
    }

    private static void addRelationshipIdentityFilters(StringBuilder sql, List<Object> parameters,
                                                       Long groupSummaryId, Long radioSummaryId)
    {
        if(groupSummaryId != null)
        {
            sql.append(" AND relationship.group_identity_id = ?");
            parameters.add(groupSummaryId);
        }

        if(radioSummaryId != null)
        {
            sql.append(" AND relationship.radio_identity_id = ?");
            parameters.add(radioSummaryId);
        }
    }

    Map<String,Object> trunkedChannelDetail(String configurationId)
    {
        return readSnapshot(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            Map<String,Object> channel = configuredTrunkedChannelReadModel(connection, configured);
            StatsApiProtocol apiProtocol = configured.protocol();
            if(apiProtocol == StatsApiProtocol.P25)
            {
                long frequency = number(channel.get("current_control_hz"));
                if(frequency <= 0) frequency = number(channel.get("primary_frequency_hz"));
                channel.put("bsi_frequency_hz", frequency > 0 ? frequency : null);
                channel.put("bsi", queryP25Bsi(connection, configured.channelId(), frequency));
            }
            Map<String,Boolean> capabilities = new LinkedHashMap<>(apiProtocol.trunkedChannelCapabilities());
            if((apiProtocol == StatsApiProtocol.DMR || apiProtocol == StatsApiProtocol.NXDN) &&
                !configured.hasChannelScopedRadioSystem())
            {
                //Shared native DMR/NXDN metrics are owned by the radio system.  We have no channel dimension for
                //those identity buckets, so advertising them here would present system totals as channel totals.
                capabilities.put("group_identities", false);
            }
            channel.put("capabilities", Map.copyOf(capabilities));

            if(configured.radioSystemKey() != null)
            {
                channel.put("radio_system_key", configured.radioSystemKey());
                WebEntityRef.put(channel, "radio_system_entity_ref",
                    WebEntityRef.radioSystem(configured.radioSystemKey()));
            }

            Object mfid = channel.get("mfid");
            if(configured.protocolCode() == 1 && mfid instanceof Number number)
            {
                channel.put("mfid_display", mfidDisplay(number.intValue()));
            }

            channel.put("affiliated_radios", configured.channelId() == null ? 0L : scalarLong(connection, """
                SELECT COUNT(*)
                FROM trunked_radio_channel_presence presence
                JOIN trunked_radio_affiliation affiliation
                  ON affiliation.radio_system_id = presence.radio_system_id
                 AND affiliation.radio_identity_id = presence.radio_identity_id
                WHERE presence.channel_id = ?
                """, configured.channelId()));

            return Map.of("channel", channel);
        });
    }

    Map<String,Object> trunkedChannelFrequencies(String configurationId, StatsRequest request)
    {
        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            return page(queryTrunkedChannelFrequencies(connection, configured, request.limit() + 1,
                request.offset()), request);
        });
    }

    /** Background-only seed reader. Existing statistics storage is read without retaining any new diagnostic data. */
    List<TunerAllocationKnownSite.Frequency> tunerAllocationKnownFrequencies(String configurationId)
    {
        return readSnapshot(connection -> tunerAllocationKnownFrequencies(connection, configurationId));
    }

    /**
     * Only confirmed current serving-site frequencies with an exact saved P25 binding can guide automatic tuning.
     * Historical summaries, neighbors, foreign bands, uplinks, and unbound/provisional identities are excluded.
     */
    static List<TunerAllocationKnownSite.Frequency> tunerAllocationKnownFrequencies(Connection connection,
                                                                                 String configurationId)
        throws SQLException
    {
        List<TunerAllocationKnownSite.Frequency> frequencies = new ArrayList<>();
        try(PreparedStatement statement = connection.prepareStatement("""
            SELECT frequency.downlink_hz,
                max(CASE WHEN tag.tag IN ('CONFIGURED','CONTROL','CURRENT_CONTROL','ALTERNATE_CONTROL')
                    THEN 1 ELSE 0 END) AS control
            FROM configuration_channel config
            JOIN receiver_channel receiver ON receiver.configuration_id = config.configuration_id
            JOIN radio_system system ON system.id = receiver.radio_system_id
            JOIN p25_site_snapshot site ON site.channel_id = receiver.id
            JOIN p25_site_channel frequency ON frequency.channel_id = receiver.id
            JOIN p25_site_channel_tag tag
              ON tag.channel_id = frequency.channel_id AND tag.channel_key = frequency.channel_key
            WHERE config.configuration_id = ? AND config.channel_kind = 'TRUNKED'
              AND config.decoder_type IN ('P25_PHASE1','P25_PHASE2')
              AND system.p25_wacn = json_extract(config.config_json, '$.p25SiteIdentity.wacn')
              AND system.p25_system_id = json_extract(config.config_json, '$.p25SiteIdentity.system')
              AND site.rfss = json_extract(config.config_json, '$.p25SiteIdentity.rfss')
              AND site.site = json_extract(config.config_json, '$.p25SiteIdentity.site')
              AND tag.tag IN ('CONFIGURED','CONTROL','CURRENT_CONTROL','ALTERNATE_CONTROL','VOICE')
              AND frequency.downlink_hz > 0
            GROUP BY frequency.downlink_hz ORDER BY frequency.downlink_hz LIMIT 256
            """))
        {
            statement.setString(1, configurationId);
            try(ResultSet rows = statement.executeQuery())
            {
                while(rows.next()) frequencies.add(new TunerAllocationKnownSite.Frequency(rows.getLong(1), 12_500,
                    rows.getInt(2) != 0 ? TunerAllocationContext.Role.CONTROL : TunerAllocationContext.Role.CALL));
            }
        }
        return List.copyOf(frequencies);
    }

    /** Historical serving-site frequencies remain reserved while the saved channel exists. */
    List<Map<String,Object>> discoveryFrequencyOwners(long frequencyHz)
    {
        return read(connection -> queryRows(connection, """
            SELECT DISTINCT config.configuration_id, config.name, config.system_name AS system,
                config.site_name AS site, 'known' AS kind
            FROM configured_channel config
            JOIN receiver_channel receiver ON receiver.configuration_id = config.configuration_id
            WHERE EXISTS (
                SELECT 1 FROM p25_site_channel_summary frequency
                JOIN p25_site_channel_tag_summary tag
                  ON tag.channel_id = frequency.channel_id AND tag.channel_key = frequency.channel_key
                WHERE frequency.channel_id = receiver.id
                  AND frequency.downlink_hz BETWEEN ? AND ?
                  AND tag.tag IN ('CONFIGURED','CONTROL','CURRENT_CONTROL','ALTERNATE_CONTROL','VOICE')
            ) OR EXISTS (
                SELECT 1 FROM trunked_site_channel_summary frequency
                WHERE frequency.channel_id = receiver.id
                  AND frequency.frequency_hz BETWEEN ? AND ? AND frequency.role_flags != 0
            )
            ORDER BY config.configuration_id LIMIT 100
            """, frequencyHz - 6250, frequencyHz + 6250, frequencyHz - 6250, frequencyHz + 6250));
    }

    private List<Map<String,Object>> queryTrunkedChannelFrequencies(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, int limit, int offset) throws SQLException
    {
        if(configured.channelId() == null)
        {
            return List.of();
        }

        if(configured.protocolCode() == StatsApiProtocol.DMR.databaseCode() ||
            configured.protocolCode() == StatsApiProtocol.NXDN.databaseCode())
        {
            return queryRows(connection, """
                    SELECT NULLIF(channel_number, -1) AS channel_number,
                        NULLIF(inbound_channel_number, -1) AS inbound_channel_number,
                        NULLIF(timeslot, -1) AS timeslot,
                        NULLIF(frequency_hz, -1) AS frequency_hz,
                        NULLIF(frequency_hz, -1) AS downlink_hz,
                        uplink_hz, role_flags, first_seen_ms, last_seen_ms, observation_count,
                        CASE WHEN last_seen_ms >= ? THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
                    FROM trunked_site_channel_summary
                    WHERE channel_id = ?
                    ORDER BY channel_number = -1, channel_number, timeslot = -1, timeslot,
                        frequency_hz = -1, frequency_hz,
                        inbound_channel_number = -1, inbound_channel_number
                    LIMIT ? OFFSET ?
                    """, System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS, configured.channelId(),
                    limit, offset);
        }

        if(configured.protocolCode() != StatsApiProtocol.P25.databaseCode())
        {
            return List.of();
        }

        List<Map<String,Object>> rows = queryRows(connection, """
            WITH logical AS (
                SELECT summary.channel_id, summary.channel_key AS raw_channel_key,
                    substr(summary.channel_key, 1, 256) AS channel_key,
                    length(summary.channel_key) > 256 AS channel_key_truncated,
                    substr(coalesce(current.descriptor, summary.descriptor), 1, 256) AS descriptor,
                    length(coalesce(current.descriptor, summary.descriptor)) > 256 AS descriptor_truncated,
                    coalesce(current.downlink_hz, summary.downlink_hz) AS downlink_hz,
                    coalesce(current.uplink_hz, summary.uplink_hz) AS uplink_hz,
                    coalesce(current.tdma, summary.tdma) AS tdma,
                    coalesce(current.timeslots, summary.timeslots) AS timeslots,
                    current.confirmed_at_ms, summary.first_seen_ms, summary.last_seen_ms,
                    summary.observation_count,
                    CASE WHEN coalesce(current.downlink_hz, summary.downlink_hz) > 0
                        THEN coalesce(current.downlink_hz, summary.downlink_hz) END AS physical_frequency_hz
                FROM p25_site_channel_summary summary
                LEFT JOIN p25_site_channel current
                  ON current.channel_id = summary.channel_id AND current.channel_key = summary.channel_key
                JOIN p25_site_snapshot site ON site.channel_id = summary.channel_id
                WHERE summary.channel_id = ?
            ), physical AS (
                SELECT physical_frequency_hz,
                    CASE WHEN physical_frequency_hz IS NULL THEN raw_channel_key END AS unassigned_channel_key,
                    min(channel_key) AS channel_key, max(channel_key_truncated) AS channel_key_truncated,
                    min(descriptor) AS descriptor, max(descriptor_truncated) AS descriptor_truncated,
                    max(downlink_hz) AS downlink_hz, max(uplink_hz) AS uplink_hz,
                    max(tdma) AS tdma, max(timeslots) AS timeslots,
                    max(confirmed_at_ms) AS confirmed_at_ms, min(first_seen_ms) AS first_seen_ms,
                    max(last_seen_ms) AS last_seen_ms, sum(observation_count) AS observation_count,
                    count(*) AS logical_channel_count
                FROM logical
                GROUP BY physical_frequency_hz,
                    CASE WHEN physical_frequency_hz IS NULL THEN raw_channel_key END
            ), selected AS MATERIALIZED (
                SELECT row_number() OVER (ORDER BY physical_frequency_hz IS NULL,
                           physical_frequency_hz, unassigned_channel_key) AS result_id,
                    physical.*
                FROM physical
                ORDER BY physical_frequency_hz IS NULL, physical_frequency_hz, unassigned_channel_key
                LIMIT ? OFFSET ?
            ), summary_tags AS (
                SELECT selected.result_id,
                    sum(CASE WHEN tag.tag = 'CONFIGURED' THEN tag.observation_count ELSE 0 END)
                        AS configured_observations,
                    sum(CASE WHEN tag.tag = 'CONTROL' THEN tag.observation_count ELSE 0 END)
                        AS control_observations,
                    sum(CASE WHEN tag.tag = 'ALTERNATE_CONTROL' THEN tag.observation_count ELSE 0 END)
                        AS alternate_control_observations,
                    sum(CASE WHEN tag.tag = 'BSI' THEN tag.observation_count ELSE 0 END)
                        AS bsi_observations,
                    sum(CASE WHEN tag.tag = 'DATA_ANNOUNCED' THEN tag.observation_count ELSE 0 END)
                        AS data_announcement_observations,
                    sum(CASE WHEN tag.tag = 'VOICE' THEN tag.observation_count ELSE 0 END)
                        AS voice_grant_observations,
                    sum(CASE WHEN tag.tag = 'DATA' THEN tag.observation_count ELSE 0 END)
                        AS data_grant_observations
                FROM selected
                JOIN logical ON (selected.physical_frequency_hz IS NOT NULL AND
                        logical.physical_frequency_hz = selected.physical_frequency_hz)
                    OR (selected.physical_frequency_hz IS NULL AND logical.physical_frequency_hz IS NULL AND
                        logical.raw_channel_key = selected.unassigned_channel_key)
                LEFT JOIN p25_site_channel_tag_summary tag
                  ON tag.channel_id = logical.channel_id AND tag.channel_key = logical.raw_channel_key
                 AND tag.tag IN ('CONFIGURED','CONTROL','ALTERNATE_CONTROL','BSI','DATA_ANNOUNCED','VOICE','DATA')
                GROUP BY selected.result_id
            ), current_tags AS (
                SELECT selected.result_id,
                    max(CASE WHEN tag.tag = 'CONFIGURED' THEN 1 ELSE 0 END) AS current_configured,
                    max(CASE WHEN tag.tag = 'CONTROL' THEN 1 ELSE 0 END) AS current_control,
                    max(CASE WHEN tag.tag = 'CURRENT_CONTROL' THEN 1 ELSE 0 END) AS current_current_control,
                    max(CASE WHEN tag.tag = 'ALTERNATE_CONTROL' THEN 1 ELSE 0 END) AS current_alternate_control,
                    max(CASE WHEN tag.tag = 'BSI' THEN 1 ELSE 0 END) AS current_bsi,
                    max(CASE WHEN tag.tag = 'DATA_ANNOUNCED' THEN 1 ELSE 0 END) AS current_data_announced,
                    max(CASE WHEN tag.tag = 'VOICE' THEN 1 ELSE 0 END) AS current_voice,
                    max(CASE WHEN tag.tag = 'DATA' THEN 1 ELSE 0 END) AS current_data
                FROM selected
                JOIN logical ON (selected.physical_frequency_hz IS NOT NULL AND
                        logical.physical_frequency_hz = selected.physical_frequency_hz)
                    OR (selected.physical_frequency_hz IS NULL AND logical.physical_frequency_hz IS NULL AND
                        logical.raw_channel_key = selected.unassigned_channel_key)
                LEFT JOIN p25_site_channel_tag tag
                  ON tag.channel_id = logical.channel_id AND tag.channel_key = logical.raw_channel_key
                 AND tag.tag IN ('CONFIGURED','CONTROL','CURRENT_CONTROL','ALTERNATE_CONTROL','BSI',
                                 'DATA_ANNOUNCED','VOICE','DATA')
                GROUP BY selected.result_id
            )
            SELECT selected.channel_key, selected.channel_key_truncated, selected.descriptor,
                selected.descriptor_truncated, selected.downlink_hz, selected.uplink_hz, selected.tdma,
                selected.timeslots, selected.confirmed_at_ms,
                selected.first_seen_ms, selected.last_seen_ms, selected.observation_count,
                selected.logical_channel_count, 1 AS logical_channels_included,
                selected.logical_channel_count > 1 AS logical_channels_truncated,
                summary_tags.configured_observations, summary_tags.control_observations,
                summary_tags.alternate_control_observations, summary_tags.bsi_observations,
                summary_tags.data_announcement_observations, summary_tags.voice_grant_observations,
                summary_tags.data_grant_observations, current_tags.current_configured,
                current_tags.current_control, current_tags.current_current_control,
                current_tags.current_alternate_control, current_tags.current_bsi,
                current_tags.current_data_announced, current_tags.current_voice, current_tags.current_data,
                CASE WHEN max(coalesce(selected.confirmed_at_ms, 0), selected.last_seen_ms) >= ?
                    THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
            FROM selected
            JOIN summary_tags ON summary_tags.result_id = selected.result_id
            JOIN current_tags ON current_tags.result_id = selected.result_id
            ORDER BY selected.physical_frequency_hz IS NULL, selected.physical_frequency_hz,
                selected.unassigned_channel_key
            """, configured.channelId(), limit, offset,
            System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS);
        addP25ChannelTags(rows);
        for(var row: rows)
        {
            var bsi = queryP25Bsi(connection, configured.channelId(), number(row.get("downlink_hz")));
            row.put("bsi", bsi);
            // The frequency CSV has one callsign column; source evidence remains available in bsi.
            row.put("callsign", bsi.isEmpty() ? null : bsi.getFirst().get("callsign"));
        }
        return rows;
    }

    private static List<Map<String,Object>> queryP25Bsi(Connection connection, Long channelId, long frequency)
        throws SQLException
    {
        if(channelId == null || frequency <= 0) return List.of();
        return queryRows(connection, """
            SELECT CASE source WHEN 0 THEN 'control' ELSE 'voice' END AS source,
                callsign, last_heard_ms AS lastHeardMs FROM p25_site_bsi
            WHERE channel_id=? AND frequency_hz=? ORDER BY last_heard_ms DESC,source
            """, channelId, frequency);
    }

    private static void addP25ChannelTags(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            List<String> observed = new ArrayList<>();
            addTag(observed, row, "configured_observations", "CONFIGURED");
            addTag(observed, row, "control_observations", "CONTROL");
            addTag(observed, row, "alternate_control_observations", "ALTERNATE_CONTROL");
            addTag(observed, row, "bsi_observations", "BSI");
            addTag(observed, row, "data_announcement_observations", "DATA_ANNOUNCED");
            addTag(observed, row, "voice_grant_observations", "VOICE");
            addTag(observed, row, "data_grant_observations", "DATA");
            row.put("tags", List.copyOf(observed));

            List<String> current = new ArrayList<>();
            addCurrentTag(current, row, "current_configured", "CONFIGURED");
            addCurrentTag(current, row, "current_control", "CONTROL");
            addCurrentTag(current, row, "current_current_control", "CURRENT_CONTROL");
            addCurrentTag(current, row, "current_alternate_control", "ALTERNATE_CONTROL");
            addCurrentTag(current, row, "current_bsi", "BSI");
            addCurrentTag(current, row, "current_data_announced", "DATA_ANNOUNCED");
            addCurrentTag(current, row, "current_voice", "VOICE");
            addCurrentTag(current, row, "current_data", "DATA");
            row.put("current_tags", List.copyOf(current));
        }
    }

    private static void addTag(List<String> tags, Map<String,Object> row, String field, String tag)
    {
        if(number(row.get(field)) > 0)
        {
            tags.add(tag);
        }
    }

    private static void addCurrentTag(List<String> tags, Map<String,Object> row, String field, String tag)
    {
        if(number(row.remove(field)) > 0)
        {
            tags.add(tag);
        }
    }

    Map<String,Object> trunkedChannelGroupIdentities(String configurationId, StatsRequest request)
    {
        ActivityRange range = activityRange(request);

        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            long nowMilliseconds = System.currentTimeMillis();
            long throughMilliseconds = Math.floorDiv(nowMilliseconds, HOUR_MILLISECONDS) * HOUR_MILLISECONDS;
            long bucketCount = Math.max(1, (range.milliseconds() + HOUR_MILLISECONDS - 1) / HOUR_MILLISECONDS);
            List<Map<String,Object>> rows = queryTrunkedChannelGroupIdentities(connection, configured, request,
                request.limit() + 1, request.offset(), throughMilliseconds);
            Map<String,Object> response = new LinkedHashMap<>(page(rows, request));
            response.put("range", range.label());
            response.put("from_ms", throughMilliseconds - (bucketCount - 1) * HOUR_MILLISECONDS);
            response.put("to_ms", nowMilliseconds);
            response.put("bucket_ms", HOUR_MILLISECONDS);
            response.put("logical_metric_start_ms", radioSystemMetricStartedAt(connection));
            return response;
        });
    }

    private List<Map<String,Object>> queryTrunkedChannelGroupIdentities(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset)
        throws SQLException
    {
        long throughMilliseconds = Math.floorDiv(System.currentTimeMillis(), HOUR_MILLISECONDS) * HOUR_MILLISECONDS;
        return queryTrunkedChannelGroupIdentities(connection, configured, request, limit, offset,
            throughMilliseconds);
    }

    private List<Map<String,Object>> queryTrunkedChannelGroupIdentities(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset,
        long throughMilliseconds) throws SQLException
    {
        ActivityRange range = activityRange(request);
        long bucketCount = Math.max(1, (range.milliseconds() + HOUR_MILLISECONDS - 1) / HOUR_MILLISECONDS);
        long fromMilliseconds = throughMilliseconds - (bucketCount - 1) * HOUR_MILLISECONDS;
        Long radioSystemId = configured.radioSystemId();
        String search = request.search();
        String requestedOrder = order(request, CHANNEL_GROUP_IDENTITY_SORT_COLUMNS, "logical_call_count");
        String groupedSql;
        List<Object> parameters = new ArrayList<>();

        if(radioSystemId != null && configured.protocolCode() == StatsApiProtocol.P25.databaseCode() &&
            configured.channelId() != null)
        {
            groupedSql = """
                SELECT summary.id AS identity_summary_id,
                    summary.identity_id AS native_id,
                    summary.identity_kind_code AS group_identity_kind_code,
                    %s AS identity_key,
                    (SELECT latest.observed_local_id
                     FROM p25_site_call_identity_bucket latest
                     WHERE latest.radio_system_id = bucket.radio_system_id
                       AND latest.channel_id = bucket.channel_id
                       AND latest.identity_role_code = bucket.identity_role_code
                       AND latest.identity_summary_id = bucket.identity_summary_id
                     ORDER BY latest.last_observed_at_ms DESC, latest.bucket_start_ms DESC
                     LIMIT 1) AS observed_local_id,
                    (SELECT latest.observed_working_id
                     FROM p25_site_call_identity_bucket latest
                     WHERE latest.radio_system_id = bucket.radio_system_id
                       AND latest.channel_id = bucket.channel_id
                       AND latest.identity_summary_id = bucket.identity_summary_id
                     ORDER BY latest.last_observed_at_ms DESC, latest.bucket_start_ms DESC
                     LIMIT 1) AS observed_working_id,
                    SUM(bucket.observed_call_count) AS logical_call_count,
                    SUM(bucket.encrypted_observed_call_count) AS encrypted_logical_call_count,
                    NULL AS recorded_logical_call_count, NULL AS stream_submitted_logical_call_count,
                    NULL AS frequency_hz, NULL AS timeslot, NULL AS last_source_radio_id,
                    MIN(bucket.bucket_start_ms) AS first_seen_ms,
                    MAX(bucket.bucket_start_ms) AS last_seen_ms
                FROM p25_site_call_identity_bucket bucket
                JOIN radio_system_identity_summary summary
                  ON summary.id = bucket.identity_summary_id
                 AND summary.radio_system_id = bucket.radio_system_id
                WHERE bucket.radio_system_id = ?
                  AND bucket.channel_id = ?
                  AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
                  AND bucket.identity_role_code = ? AND summary.identity_kind_code IN (1, 3)
                GROUP BY summary.id
                """.formatted(IDENTITY_KEY_SQL.formatted("summary"));
            parameters.addAll(List.of(radioSystemId, configured.channelId(), fromMilliseconds,
                throughMilliseconds + HOUR_MILLISECONDS, IDENTITY_ROLE_DESTINATION));
        }
        else if(radioSystemId != null && configured.protocolCode() != StatsApiProtocol.P25.databaseCode() &&
            configured.hasChannelScopedRadioSystem())
        {
            groupedSql = """
                SELECT summary.id AS identity_summary_id,
                    summary.identity_id AS native_id,
                    summary.identity_id AS observed_local_id,
                    summary.identity_kind_code AS group_identity_kind_code,
                    %s AS identity_key,
                    SUM(bucket.logical_call_count) AS logical_call_count,
                    SUM(bucket.encrypted_logical_call_count) AS encrypted_logical_call_count,
                    SUM(bucket.recorded_output_count) AS recorded_logical_call_count,
                    SUM(bucket.streamed_output_count) AS stream_submitted_logical_call_count,
                    NULL AS frequency_hz, NULL AS timeslot, NULL AS last_source_radio_id,
                    MIN(bucket.bucket_start_ms) AS first_seen_ms,
                    MAX(bucket.bucket_start_ms) AS last_seen_ms
                FROM trunked_logical_call_identity_bucket bucket
                JOIN radio_system_identity_summary summary
                  ON summary.id = bucket.identity_summary_id
                 AND summary.radio_system_id = bucket.radio_system_id
                WHERE bucket.radio_system_id = ? AND bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
                  AND bucket.identity_role_code = ? AND summary.identity_kind_code IN (1, 3)
                GROUP BY summary.id
                """.formatted(IDENTITY_KEY_SQL.formatted("summary"));
            parameters.addAll(List.of(radioSystemId, fromMilliseconds,
                throughMilliseconds + HOUR_MILLISECONDS, IDENTITY_ROLE_DESTINATION));
        }
        else
        {
            return List.of();
        }

        String aliasJoin = channelAliasJoin(configured, "alias_talkgroup",
            "coalesce(grouped.observed_local_id, grouped.native_id)");
        StringBuilder sql = new StringBuilder("WITH grouped AS (").append(groupedSql).append("), presented AS (")
            .append("SELECT grouped.*, ")
            .append(CHANNEL_ALIAS_PROJECTION).append(" FROM grouped ").append(aliasJoin)
            .append(") SELECT * FROM presented");
        addChannelIdentitySearch(sql, parameters, search, "coalesce(observed_local_id, native_id)", true);
        sql.append(" ORDER BY ").append(requestedOrder)
            .append(", group_identity_kind_code ASC, native_id ASC LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        rows.forEach(StatsAliasResolver::applySelectedChannelAlias);

        for(Map<String,Object> row: rows)
        {
            row.put("configuration_id", configured.configurationId());
            row.put("radio_system_key", configured.radioSystemKey());
            row.put("protocol_code", configured.protocolCode());
            row.put("address_domain_code", configured.addressDomainCode());
            row.put("alias_list_id", configured.aliasListId());
            row.put("alias_list_name", configured.aliasListName());
            WebEntityRef.put(row, identityReference(row,
                (int)number(row.get("group_identity_kind_code")),
                textValue(row.get("identity_key"))));
        }

        return rows;
    }

    Map<String,Object> trunkedChannelFrequencyBands(String configurationId, StatsRequest request)
    {
        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);

            if(configured.protocolCode() != StatsApiProtocol.P25.databaseCode() || configured.channelId() == null)
            {
                return Map.of("rows", List.of());
            }

            long currentSince = System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS;
            Map<String,Object> response = new LinkedHashMap<>();
            List<Map<String,Object>> identityRows = queryRows(connection, """
                SELECT json_extract(config.config_json,
                           '$.decodeConfiguration.useP25BandplanOverride') = 1 AS override_enabled,
                    coalesce(system.p25_wacn,
                        json_extract(config.config_json, '$.p25SiteIdentity.wacn')) AS wacn,
                    coalesce(system.p25_system_id,
                        json_extract(config.config_json, '$.p25SiteIdentity.system')) AS system_id,
                    coalesce(snapshot.rfss,
                        json_extract(config.config_json, '$.p25SiteIdentity.rfss')) AS rfss,
                    coalesce(snapshot.site,
                        json_extract(config.config_json, '$.p25SiteIdentity.site')) AS site_id
                FROM configuration_channel config
                LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                LEFT JOIN p25_site_snapshot snapshot ON snapshot.channel_id = channel.id
                LEFT JOIN radio_system system ON system.id = channel.radio_system_id
                WHERE config.id = ?
                """, configured.rowId());
            Map<String,Object> identity = identityRows.isEmpty() ? Map.of() : identityRows.getFirst();
            response.put("wacn", identity.get("wacn"));
            response.put("system_id", identity.get("system_id"));
            response.put("rfss", identity.get("rfss"));
            response.put("site_id", identity.get("site_id"));
            P25BandplanOverrideProfile override = null;

            if(!identityRows.isEmpty() && number(identityRows.getFirst().get("override_enabled")) == 1)
            {
                Long wacn = nullableNumber(identity.get("wacn"));
                Long system = nullableNumber(identity.get("system_id"));
                Long rfss = nullableNumber(identity.get("rfss"));
                Long site = nullableNumber(identity.get("site_id"));

                if(wacn != null && system != null)
                {
                    override = mP25BandplanOverrides.find(wacn.intValue(), system.intValue(),
                        rfss != null ? rfss.intValue() : null, site != null ? site.intValue() : null).orElse(null);
                }
            }

            if(override != null)
            {
                List<Map<String,Object>> rows = new ArrayList<>();

                for(P25BandplanOverrideBand band: override.bands())
                {
                    Map<String,Object> row = new LinkedHashMap<>();
                    row.put("band", band.identifier());
                    row.put("tdma", band.type().getTimeslotCount() == 2);
                    row.put("base_hz", band.baseFrequency());
                    row.put("bandwidth_hz", band.bandwidth());
                    row.put("spacing_hz", band.channelSpacing());
                    row.put("transmit_offset_hz", band.transmitOffset());
                    row.put("timeslots", band.type().getTimeslotCount());
                    rows.add(row);
                }

                response.put("rows", rows);
                response.put("band_source", "P25_OVERRIDE");
            }
            else
            {
                response.put("rows", queryRows(connection, """
                    SELECT current.band, current.tdma, current.base_hz, current.bandwidth AS bandwidth_hz,
                        current.spacing_hz,
                        current.transmit_offset_hz, current.timeslots, current.confirmed_at_ms,
                        summary.first_seen_ms, summary.last_seen_ms, summary.observation_count,
                        CASE WHEN max(current.confirmed_at_ms, coalesce(summary.last_seen_ms, 0)) >= ?
                            THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
                    FROM p25_site_frequency_band current
                    LEFT JOIN p25_site_frequency_band_summary summary
                      ON summary.channel_id = current.channel_id AND summary.band = current.band
                    WHERE current.channel_id = ? ORDER BY current.band
                    """, currentSince, configured.channelId()));
                response.put("band_source", "OTA");
            }
            return response;
        });
    }

    Map<String,Object> trunkedChannelNeighbors(String configurationId, StatsRequest request)
    {
        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            return page(queryTrunkedChannelNeighbors(connection, configured, request.limit() + 1,
                request.offset()), request);
        });
    }

    private List<Map<String,Object>> queryTrunkedChannelNeighbors(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, int limit, int offset) throws SQLException
    {
        if(configured.channelId() == null)
        {
            return List.of();
        }

        long currentSince = System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS;
        int protocolCode = configured.protocolCode();

        if(protocolCode == 3 || protocolCode == 4)
        {
            List<Map<String,Object>> rows = queryRows(connection, """
                    SELECT 'CHANNEL' AS entry_type, neighbor.variant_code,
                        NULLIF(neighbor.dmr_model_code, 0) AS dmr_model_code,
                        NULLIF(neighbor.nxdn_location_category_code, 0) AS nxdn_location_category_code,
                        NULLIF(neighbor.network_id, -1) AS network_id,
                        NULLIF(neighbor.system_id, -1) AS system_id,
                        NULLIF(neighbor.site_id, -1) AS site_id,
                        NULLIF(neighbor.channel_number, -1) AS channel_number,
                        NULLIF(neighbor.frequency_hz, -1) AS frequency_hz,
                        NULLIF(neighbor.frequency_hz, -1) AS downlink_hz, neighbor.status_flags,
                        neighbor.first_seen_ms, neighbor.last_seen_ms, neighbor.observation_count,
                        CASE WHEN neighbor.last_seen_ms >= ? THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
                    FROM trunked_site_neighbor_summary neighbor
                    WHERE neighbor.channel_id = ?
                    ORDER BY neighbor.dmr_model_code, neighbor.nxdn_location_category_code,
                        neighbor.network_id = -1, neighbor.network_id,
                        neighbor.system_id = -1, neighbor.system_id,
                        neighbor.site_id = -1, neighbor.site_id,
                        neighbor.channel_number = -1, neighbor.channel_number,
                        neighbor.variant_code, neighbor.frequency_hz = -1, neighbor.frequency_hz
                    LIMIT ? OFFSET ?
                    """, currentSince, configured.channelId(), limit, offset);

            for(Map<String,Object> row: rows)
            {
                row.put("protocol_code", protocolCode);
            }

            return rows;
        }

        if(protocolCode != StatsApiProtocol.P25.databaseCode())
        {
            return List.of();
        }

        List<Map<String,Object>> rows = queryRows(connection, """
                SELECT 'CHANNEL' AS entry_type, source_system.p25_wacn AS wacn,
                    summary.neighbor_key,
                    coalesce(current.system_id, summary.system_id) AS system_id,
                    coalesce(current.rfss, summary.rfss) AS rfss,
                    coalesce(current.site, summary.site) AS site_id,
                    coalesce(current.lra, summary.lra) AS lra,
                    coalesce(current.channel_descriptor, summary.channel_descriptor) AS channel_descriptor,
                    coalesce(current.downlink_hz, summary.downlink_hz) AS downlink_hz,
                    coalesce(current.uplink_hz, summary.uplink_hz) AS uplink_hz,
                    coalesce(current.status, summary.status) AS status,
                    current.confirmed_at_ms, summary.first_seen_ms, summary.last_seen_ms,
                    summary.observation_count,
                    nullif(trim(neighbor_config.site_name), '') AS neighbor_site_name,
                    nullif(trim(neighbor_config.name), '') AS neighbor_name,
                    neighbor_config.configuration_id AS neighbor_configuration_id,
                    CASE WHEN max(coalesce(current.confirmed_at_ms, 0), summary.last_seen_ms) >= ?
                        THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
                FROM p25_site_neighbor_summary summary
                LEFT JOIN p25_site_neighbor current
                  ON current.channel_id = summary.channel_id
                 AND current.neighbor_key = summary.neighbor_key
                JOIN receiver_channel source_channel ON source_channel.id = summary.channel_id
                JOIN radio_system source_system ON source_system.id = source_channel.radio_system_id
                LEFT JOIN radio_system neighbor_system
                  ON neighbor_system.p25_wacn = source_system.p25_wacn
                 AND neighbor_system.p25_system_id = coalesce(current.system_id, summary.system_id)
                LEFT JOIN p25_site_snapshot neighbor_site
                  ON neighbor_site.channel_id = (
                    SELECT min(candidate.channel_id)
                    FROM p25_site_snapshot candidate
                    JOIN receiver_channel candidate_channel
                      ON candidate_channel.id = candidate.channel_id
                    WHERE candidate_channel.radio_system_id = neighbor_system.id
                      AND candidate.rfss = coalesce(current.rfss, summary.rfss)
                      AND candidate.site = coalesce(current.site, summary.site)
                    HAVING count(*) = 1
                 )
                LEFT JOIN receiver_channel neighbor_channel
                  ON neighbor_channel.id = neighbor_site.channel_id
                LEFT JOIN configuration_channel neighbor_config
                  ON neighbor_config.configuration_id = neighbor_channel.configuration_id
                WHERE summary.channel_id = ?
                ORDER BY current.neighbor_key IS NULL, system_id, rfss, site_id, summary.neighbor_key
                LIMIT ? OFFSET ?
                """, currentSince, configured.channelId(), limit, offset);

        for(Map<String,Object> row: rows)
        {
            row.put("protocol_code", protocolCode);

            Object neighborConfigurationId = row.get("neighbor_configuration_id");

            if(neighborConfigurationId != null)
            {
                WebEntityRef.put(row, WebEntityRef.channel(String.valueOf(neighborConfigurationId)));
            }
        }

        return rows;
    }

    Map<String,Object> trunkedChannelPatchGroups(String configurationId, StatsRequest request)
    {
        int groupLimit = request.limit(MAXIMUM_PATCH_GROUP_PAGE);
        int offset = request.offset();
        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);

            if(configured.protocolCode() != StatsApiProtocol.P25.databaseCode() || configured.channelId() == null)
            {
                return trunkedChannelPatchResponse(List.of(), List.of(), List.of(), groupLimit, offset,
                    false, false);
            }

            List<Map<String,Object>> groups = queryRows(connection, """
                SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                    system.protocol_code, system.address_domain_code AS address_domain_code,
                    system.p25_wacn AS wacn, system.p25_system_id AS system_id,
                    current.local_patch_group_id, current.version, current.regroup_type,
                    current.confirmed_at_ms, summary.first_seen_ms, summary.last_seen_ms,
                    summary.observation_count,
                    (SELECT COUNT(*) FROM p25_site_patch_group_talkgroup member
                     WHERE member.channel_id = current.channel_id
                       AND member.local_patch_group_id = current.local_patch_group_id)
                        AS talkgroup_count,
                    (SELECT COUNT(*) FROM p25_site_patch_group_radio member
                     WHERE member.channel_id = current.channel_id
                       AND member.local_patch_group_id = current.local_patch_group_id)
                        AS radio_count,
                    CASE WHEN max(current.confirmed_at_ms, coalesce(summary.last_seen_ms, 0)) >= ?
                        THEN 'CURRENT' ELSE 'HISTORICAL' END AS state
                FROM p25_site_patch_group current
                JOIN receiver_channel channel ON channel.id = current.channel_id
                JOIN radio_system system ON system.id = channel.radio_system_id
                LEFT JOIN p25_site_patch_group_summary summary
                  ON summary.channel_id = current.channel_id
                 AND summary.local_patch_group_id = current.local_patch_group_id
                WHERE current.channel_id = ? ORDER BY current.local_patch_group_id
                LIMIT ? OFFSET ?
                """, System.currentTimeMillis() - CURRENT_STATE_WINDOW_MILLISECONDS, configured.channelId(),
                groupLimit + 1, offset);
            boolean hasMore = groups.size() > groupLimit;

            if(hasMore)
            {
                groups = new ArrayList<>(groups.subList(0, groupLimit));
            }

            List<Map<String,Object>> talkgroups = List.of();
            List<Map<String,Object>> radios = List.of();
            boolean talkgroupsTruncated = false;
            boolean radiosTruncated = false;

            if(!groups.isEmpty())
            {
                String placeholders = String.join(",", java.util.Collections.nCopies(groups.size(), "?"));
                List<Object> talkgroupParameters = new ArrayList<>();
                talkgroupParameters.add(configured.channelId());

                for(Map<String,Object> group: groups)
                {
                    talkgroupParameters.add(group.get("local_patch_group_id"));
                }

                talkgroupParameters.add(MAXIMUM_PATCH_MEMBERS_PER_GROUP);
                talkgroupParameters.add(MAXIMUM_PATCH_MEMBER_ROWS + 1);
                talkgroups = queryRows(connection, """
                    WITH ranked AS (
                        SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                            system.protocol_code, system.address_domain_code AS address_domain_code,
                            system.p25_wacn AS wacn, system.p25_system_id AS system_id,
                            current.local_patch_group_id, current.local_talkgroup_id,
                            current.confirmed_at_ms, summary.first_seen_ms,
                            summary.last_seen_ms, summary.observation_count,
                            row_number() OVER (PARTITION BY current.local_patch_group_id
                                ORDER BY current.local_talkgroup_id) AS member_rank
                        FROM p25_site_patch_group_talkgroup current
                        JOIN receiver_channel channel ON channel.id = current.channel_id
                        JOIN radio_system system ON system.id = channel.radio_system_id
                        LEFT JOIN p25_site_patch_group_talkgroup_summary summary
                          ON summary.channel_id = current.channel_id
                         AND summary.local_patch_group_id = current.local_patch_group_id
                         AND summary.local_talkgroup_id = current.local_talkgroup_id
                        WHERE current.channel_id = ? AND current.local_patch_group_id IN (%s)
                    )
                    SELECT radio_system_id, radio_system_key, protocol_code, address_domain_code,
                        wacn, system_id, local_patch_group_id, local_talkgroup_id, confirmed_at_ms,
                        first_seen_ms, last_seen_ms, observation_count
                    FROM ranked WHERE member_rank <= ?
                    ORDER BY local_patch_group_id, local_talkgroup_id LIMIT ?
                    """.formatted(placeholders), talkgroupParameters.toArray());
                List<Object> radioParameters = new ArrayList<>();
                radioParameters.add(configured.channelId());

                for(Map<String,Object> group: groups)
                {
                    radioParameters.add(group.get("local_patch_group_id"));
                }

                radioParameters.add(MAXIMUM_PATCH_MEMBERS_PER_GROUP);
                radioParameters.add(MAXIMUM_PATCH_MEMBER_ROWS + 1);
                radios = queryRows(connection, """
                    WITH ranked AS (
                        SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                            system.protocol_code, system.address_domain_code AS address_domain_code,
                            system.p25_wacn AS wacn, system.p25_system_id AS system_id,
                            current.local_patch_group_id, current.local_radio_id,
                            current.confirmed_at_ms, summary.first_seen_ms,
                            summary.last_seen_ms, summary.observation_count,
                            radio.last_talker_alias, radio.last_talker_alias_seen_ms,
                            row_number() OVER (PARTITION BY current.local_patch_group_id
                                ORDER BY current.local_radio_id) AS member_rank
                        FROM p25_site_patch_group_radio current
                        JOIN receiver_channel channel ON channel.id = current.channel_id
                        JOIN radio_system system ON system.id = channel.radio_system_id
                        LEFT JOIN p25_site_patch_group_radio_summary summary
                          ON summary.channel_id = current.channel_id
                         AND summary.local_patch_group_id = current.local_patch_group_id
                         AND summary.local_radio_id = current.local_radio_id
                        LEFT JOIN radio_system_identity_summary radio
                          ON radio.radio_system_id = system.id AND radio.identity_kind_code = 2
                         AND radio.home_wacn = system.p25_wacn
                         AND radio.home_system_id = system.p25_system_id
                         AND radio.identity_id = current.local_radio_id
                        WHERE current.channel_id = ? AND current.local_patch_group_id IN (%s)
                    )
                    SELECT radio_system_id, radio_system_key, protocol_code, address_domain_code,
                        wacn, system_id, local_patch_group_id, local_radio_id, confirmed_at_ms,
                        first_seen_ms, last_seen_ms, observation_count,
                        last_talker_alias, last_talker_alias_seen_ms
                    FROM ranked WHERE member_rank <= ?
                    ORDER BY local_patch_group_id, local_radio_id LIMIT ?
                    """.formatted(placeholders), radioParameters.toArray());

                talkgroupsTruncated = talkgroups.size() > MAXIMUM_PATCH_MEMBER_ROWS;
                radiosTruncated = radios.size() > MAXIMUM_PATCH_MEMBER_ROWS;

                if(talkgroupsTruncated)
                {
                    talkgroups = new ArrayList<>(talkgroups.subList(0, MAXIMUM_PATCH_MEMBER_ROWS));
                }

                if(radiosTruncated)
                {
                    radios = new ArrayList<>(radios.subList(0, MAXIMUM_PATCH_MEMBER_ROWS));
                }
            }

            groups.forEach(row -> row.put("alias_list_id", configured.aliasListId()));
            talkgroups.forEach(row -> row.put("alias_list_id", configured.aliasListId()));
            radios.forEach(row -> row.put("alias_list_id", configured.aliasListId()));
            mAliasResolver.enrichTalkgroups(connection, groups, "local_patch_group_id", "patch_alias_");
            mAliasResolver.enrichTalkgroups(connection, talkgroups, "local_talkgroup_id", "alias_");
            mAliasResolver.enrichRadios(connection, radios, "local_radio_id", "alias_");
            groups.forEach(row -> putP25IdentityReference(row, IDENTITY_KIND_PATCH_GROUP,
                "local_patch_group_id"));
            talkgroups.forEach(row -> putP25IdentityReference(row, IDENTITY_KIND_TALKGROUP,
                "local_talkgroup_id"));
            radios.forEach(row -> putP25IdentityReference(row, IDENTITY_KIND_RADIO, "local_radio_id"));

            for(Map<String,Object> group: groups)
            {
                long patchGroup = number(group.get("local_patch_group_id"));
                long includedTalkgroups = countPatchMembers(talkgroups, patchGroup);
                long includedRadios = countPatchMembers(radios, patchGroup);
                group.put("talkgroups_included", includedTalkgroups);
                group.put("radios_included", includedRadios);
                group.put("talkgroups_truncated", number(group.get("talkgroup_count")) > includedTalkgroups);
                group.put("radios_truncated", number(group.get("radio_count")) > includedRadios);

            }

            boolean membersTruncated = talkgroupsTruncated || radiosTruncated || groups.stream()
                .anyMatch(group -> Boolean.TRUE.equals(group.get("talkgroups_truncated")) ||
                    Boolean.TRUE.equals(group.get("radios_truncated")));
            return trunkedChannelPatchResponse(groups, talkgroups, radios, groupLimit, offset, hasMore,
                membersTruncated);
        });
    }

    /**
     * Site patch telemetry stores protocol-local identifiers. Talkgroup and patch-group identifiers belong to the
     * serving P25 system. Radio links identify the provisional receiving-system owner; they do not claim a
     * qualified subscriber mapping.
     */
    private static void putP25IdentityReference(Map<String,Object> row, int identityKind, String identifierField)
    {
        if(row == null || number(row.get("protocol_code")) != StatsApiProtocol.P25.databaseCode())
        {
            return;
        }

        String radioSystemKey = textValue(row.get("radio_system_key"));
        int wacn = (int)number(row.get("wacn"));
        int systemId = (int)number(row.get("system_id"));
        int identifier = (int)number(row.get(identifierField));

        if(radioSystemKey.isBlank())
        {
            return;
        }

        try
        {
            String identityKey = RadioSystemIdentityKey.format(identityKind, wacn, systemId, identifier);
            WebEntityRef reference = switch(identityKind)
            {
                case IDENTITY_KIND_TALKGROUP -> WebEntityRef.talkgroup(radioSystemKey, identityKey);
                case IDENTITY_KIND_PATCH_GROUP -> WebEntityRef.patchGroup(radioSystemKey, identityKey);
                case IDENTITY_KIND_RADIO -> WebEntityRef.radio(radioSystemKey, identityKey);
                default -> null;
            };
            WebEntityRef.put(row, reference);
        }
        catch(IllegalArgumentException exception)
        {
            //Reserved or malformed identifiers remain visible as local telemetry but are not linkable.
        }
    }

    private static Map<String,Object> trunkedChannelPatchResponse(List<Map<String,Object>> groups,
                                                        List<Map<String,Object>> talkgroups,
                                                        List<Map<String,Object>> radios, int limit, int offset,
                                                        boolean hasMore, boolean membersTruncated)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("groups", groups);
        response.put("talkgroups", talkgroups);
        response.put("radios", radios);
        response.put("member_limit_per_group", MAXIMUM_PATCH_MEMBERS_PER_GROUP);
        response.put("member_limit_total", MAXIMUM_PATCH_MEMBER_ROWS);
        response.put("members_truncated", membersTruncated);
        response.put("limit", limit);
        response.put("offset", offset);
        response.put("has_more", hasMore);
        response.put("next_offset", hasMore ? offset + limit : null);
        return response;
    }

    private static long countPatchMembers(List<Map<String,Object>> members, long patchGroup)
    {
        long count = 0;

        for(Map<String,Object> member: members)
        {
            if(number(member.get("local_patch_group_id")) == patchGroup)
            {
                count++;
            }
        }

        return count;
    }

    List<Map<String,Object>> activityMessageTypes()
    {
        return readSnapshot(ActivityMessageCatalog::read);
    }

    Map<String,Object> dashboardActivityActions(StatsRequest request)
    {
        DashboardActivityWindow window = dashboardActivityWindow(request);

        return readSnapshot(connection -> {
            Map<String,Object> summary = activityActionSummary(connection, window.fromMilliseconds(),
                window.untilMilliseconds());
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("range", window.range());
            response.put("from_ms", window.fromMilliseconds());
            response.put("to_ms", window.toMilliseconds());
            response.putAll(summary);
            return response;
        });
    }

    Map<String,Object> dashboardActivityRadios(StatsRequest request)
    {
        String requestedAction = request.requiredText("action");
        DashboardActivityWindow window = dashboardActivityWindow(request);
        int limit = request.limit();
        long offset = request.longOffset();

        return readSnapshot(connection -> {
            ActivityAction action = dashboardActivityDefinitions(connection).stream()
                .filter(candidate -> candidate.name().equalsIgnoreCase(requestedAction)).findFirst().orElseThrow(
                    () -> new StatsApiException(400, "invalid_parameter", "action is not supported", "action"));
            List<Map<String,Object>> queryRows = dashboardActivityRadioRows(connection, action,
                window.fromMilliseconds(), window.untilMilliseconds(), limit, offset);
            Map<String,Object> totals = queryRows.isEmpty() ? Map.of() : queryRows.getFirst();
            long actionObservationCount = number(totals.get("action_observation_count"));
            long retainedObservationCount = number(totals.get("retained_observation_count"));
            long identifiedObservationCount = number(totals.get("identified_observation_count"));
            long totalCount = number(totals.get("total_count"));
            List<Map<String,Object>> rows = new ArrayList<>(Math.min(limit, queryRows.size()));

            for(Map<String,Object> row: queryRows)
            {
                if(number(row.get("native_id")) <= 0)
                {
                    continue;
                }

                row.remove("action_observation_count");
                row.remove("retained_observation_count");
                row.remove("identified_observation_count");
                row.remove("total_count");
                rows.add(row);
            }

            enrichDashboardActivityRadios(connection, rows);
            boolean hasMore = offset < totalCount && rows.size() < totalCount - offset;
            Long nextOffset = hasMore ? Math.addExact(offset, rows.size()) : null;
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("range", window.range());
            response.put("action", action.name());
            response.put("from_ms", window.fromMilliseconds());
            response.put("to_ms", window.toMilliseconds());
            response.put("action_observation_count", actionObservationCount);
            response.put("retained_observation_count", retainedObservationCount);
            response.put("identified_observation_count", identifiedObservationCount);
            response.put("unknown_source_observation_count",
                retainedObservationCount - identifiedObservationCount);
            response.put("total_count", totalCount);
            response.put("limit", limit);
            response.put("offset", offset);
            response.put("has_more", hasMore);
            response.put("next_offset", nextOffset);
            response.put("rows", rows);
            return response;
        });
    }

    private static Map<String,Object> activityActionSummary(Connection connection, long fromMilliseconds,
                                                             long untilMilliseconds) throws SQLException
    {
        List<ActivityAction> actions = dashboardActivityDefinitions(connection);
        List<Map<String,Object>> trunked = queryRows(connection, activityActionAggregateSql(actions,
            "trunked_signaling_activity_bucket", "idx_trunked_signaling_activity_time"),
            fromMilliseconds, untilMilliseconds);
        List<Map<String,Object>> conventional = queryRows(connection, activityActionAggregateSql(actions,
            "conventional_activity_bucket", "idx_conventional_bucket_dashboard_time"),
            fromMilliseconds, untilMilliseconds);
        Map<String,Object> trunkedCounts = trunked.isEmpty() ? Map.of() : trunked.getFirst();
        Map<String,Object> conventionalCounts = conventional.isEmpty() ? Map.of() : conventional.getFirst();
        List<Map<String,Object>> rows = new ArrayList<>(actions.size());
        long total = 0;

        for(ActivityAction action: actions)
        {
            long count = number(trunkedCounts.get(action.column())) +
                number(conventionalCounts.get(action.column()));
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("action", action.name());
            row.put("observation_count", count);
            rows.add(row);
            total += count;
        }

        rows.sort((left, right) -> {
            int countOrder = Long.compare(number(right.get("observation_count")),
                number(left.get("observation_count")));
            return countOrder != 0 ? countOrder :
                String.valueOf(left.get("action")).compareTo(String.valueOf(right.get("action")));
        });
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("total_observation_count", total);
        result.put("rows", rows);
        return result;
    }

    private static List<Map<String,Object>> dashboardActivityRadioRows(Connection connection, ActivityAction action,
                                                                       long fromMilliseconds,
                                                                       long untilMilliseconds, int limit,
                                                                       long offset) throws SQLException
    {
        String sql = ("WITH action_slices AS MATERIALIZED (" +
            activityActionSlicesSql(action.column()) + """
            ), observations AS (
                SELECT CASE WHEN config.channel_kind = 'TRUNKED' THEN event.radio_system_id END
                        AS owner_system_id,
                    CASE WHEN config.channel_kind = 'CONVENTIONAL' THEN event.channel_id END
                        AS owner_channel_id,
                    CASE WHEN config.channel_kind = 'TRUNKED' THEN event.source_identity_summary_id END
                        AS source_identity_id,
                    CASE WHEN config.channel_kind = 'CONVENTIONAL' THEN event.source_observed_local_id END
                        AS source_local_id,
                    event.observed_at_ms
                FROM action_slices AS slice
                CROSS JOIN receiver_activity_event AS event
                    INDEXED BY idx_receiver_activity_event_channel_action_time
                JOIN receiver_channel channel ON channel.id = event.channel_id
                JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                WHERE event.channel_id = slice.channel_id
                  AND event.observed_at_ms >= slice.bucket_start_ms
                  AND event.observed_at_ms < slice.bucket_start_ms + ?
                  AND event.action_code = ?
                  AND config.channel_kind IN ('TRUNKED', 'CONVENTIONAL')
            ), grouped AS MATERIALIZED (
                SELECT owner_system_id AS radio_system_id, owner_channel_id AS fallback_channel_id,
                    owner_channel_id AS representative_channel_id,
                    source_identity_id AS source_identity_summary_id, source_local_id AS observed_local_id,
                    COUNT(*) AS observation_count, MAX(observed_at_ms) AS last_seen_ms
                FROM observations
                GROUP BY owner_system_id, owner_channel_id, source_identity_id, source_local_id
            ), totals AS MATERIALIZED (
                SELECT (SELECT COALESCE(SUM(action_count), 0) FROM action_slices)
                        AS action_observation_count,
                    COALESCE(SUM(observation_count), 0) AS retained_observation_count,
                    COALESCE(SUM(CASE WHEN source_identity_summary_id IS NOT NULL OR observed_local_id > 0
                        THEN observation_count ELSE 0 END), 0)
                        AS identified_observation_count,
                    COALESCE(SUM(CASE WHEN source_identity_summary_id IS NOT NULL OR observed_local_id > 0
                        THEN 1 ELSE 0 END), 0) AS total_count
                FROM grouped
            ), paged AS MATERIALIZED (
                SELECT radio_system_id, fallback_channel_id, representative_channel_id,
                    source_identity_summary_id, observed_local_id, observation_count, last_seen_ms
                FROM grouped
                WHERE source_identity_summary_id IS NOT NULL OR observed_local_id > 0
                ORDER BY observation_count DESC, last_seen_ms DESC,
                    CASE WHEN radio_system_id IS NULL THEN 1 ELSE 0 END,
                    coalesce(radio_system_id, fallback_channel_id),
                    coalesce(source_identity_summary_id, observed_local_id)
                LIMIT ? OFFSET ?
            )
            SELECT paged.radio_system_id, paged.representative_channel_id AS channel_id,
                CASE WHEN paged.radio_system_id IS NULL THEN config.configuration_id END AS configuration_id,
                CASE WHEN paged.radio_system_id IS NULL THEN nullif(trim(config.system_name), '') END
                    AS system_name,
                CASE WHEN paged.radio_system_id IS NULL THEN nullif(trim(config.site_name), '') END AS site_name,
                CASE WHEN paged.radio_system_id IS NULL THEN nullif(trim(config.name), '') END AS name,
                CASE WHEN paged.radio_system_id IS NULL THEN alias_list.name END AS alias_list_name,
                CASE WHEN paged.radio_system_id IS NULL THEN config.alias_list_id END AS alias_list_id,
                system.system_key AS radio_system_key,
                coalesce(system.address_domain_code, 0) AS address_domain_code,
                CASE WHEN system.protocol_code IS NOT NULL THEN system.protocol_code
                    WHEN config.decoder_type = 'DMR' THEN 3 WHEN config.decoder_type = 'NXDN' THEN 4
                    WHEN config.decoder_type = 'NBFM' THEN 10 WHEN config.decoder_type = 'AM' THEN 11
                    ELSE 1 END AS protocol_code,
                CASE CASE WHEN system.protocol_code IS NOT NULL THEN system.protocol_code
                    WHEN config.decoder_type = 'DMR' THEN 3 WHEN config.decoder_type = 'NXDN' THEN 4
                    WHEN config.decoder_type = 'NBFM' THEN 10 WHEN config.decoder_type = 'AM' THEN 11
                    ELSE 1 END
                    WHEN 1 THEN 'APCO25'
                    WHEN 2 THEN 'APCO25_PHASE2'
                    WHEN 3 THEN 'DMR'
                    WHEN 4 THEN 'NXDN'
                    WHEN 10 THEN 'NBFM'
                    WHEN 11 THEN 'AM'
                    ELSE 'UNKNOWN'
                END AS protocol,
                CASE WHEN paged.radio_system_id IS NOT NULL THEN 1
                    WHEN config.decoder_type LIKE 'P25%%' THEN 2
                    WHEN config.decoder_type = 'DMR' THEN 3 WHEN config.decoder_type = 'NXDN' THEN 4
                    ELSE 10 END AS channel_kind_code,
                CASE WHEN paged.radio_system_id IS NOT NULL THEN 'TRUNKED'
                    ELSE config.channel_kind END AS channel_kind,
                system.p25_wacn AS wacn,
                CASE system.protocol_code WHEN 1 THEN system.p25_system_id
                    WHEN 4 THEN system.nxdn_system_id END AS system_id,
                system.dmr_network_id AS network_id,
                system.dmr_model_code, system.nxdn_location_category_code,
                CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
                    WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant,
                identity.id AS identity_summary_id,
                coalesce(identity.identity_id, paged.observed_local_id) AS native_id,
                identity.home_wacn, identity.home_system_id,
                identity.p25_subscriber_identity_id,
                identity.last_talker_alias, identity.last_talker_alias_seen_ms,
                canonical_subscriber.home_wacn AS canonical_wacn,
                canonical_subscriber.home_system_id AS canonical_system_id,
                canonical_subscriber.subscriber_id AS canonical_subscriber_id,
                %s AS identity_key,
                coalesce(paged.observed_local_id, identity.identity_id) AS observed_local_id,
                paged.observation_count, paged.last_seen_ms,
                totals.action_observation_count, totals.retained_observation_count,
                totals.identified_observation_count,
                totals.total_count
            FROM totals
            LEFT JOIN paged ON 1 = 1
            LEFT JOIN receiver_channel channel ON channel.id = paged.representative_channel_id
            LEFT JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
            LEFT JOIN alias_list ON alias_list.id = config.alias_list_id
            LEFT JOIN radio_system system ON system.id = paged.radio_system_id
            LEFT JOIN radio_system_identity_summary identity
              ON identity.id = paged.source_identity_summary_id
             AND identity.radio_system_id = paged.radio_system_id
            LEFT JOIN p25_subscriber_identity canonical_subscriber
              ON canonical_subscriber.id = identity.p25_subscriber_identity_id
            ORDER BY paged.observation_count DESC, paged.last_seen_ms DESC,
                CASE WHEN paged.radio_system_id IS NULL THEN 1 ELSE 0 END,
                coalesce(paged.radio_system_id, paged.fallback_channel_id),
                coalesce(paged.source_identity_summary_id, paged.observed_local_id)
            """).formatted(IDENTITY_KEY_SQL.formatted("identity"));
        return queryRows(connection, sql,
            fromMilliseconds, untilMilliseconds, fromMilliseconds, untilMilliseconds,
            HOUR_MILLISECONDS, action.code(), limit, offset);
    }

    /** Sum every summary bucket, then seek each matching channel-hour's retained detail once. */
    private static String activityActionSlicesSql(String actionColumn)
    {
        return """
            SELECT channel_id, bucket_start_ms, SUM(action_count) AS action_count
            FROM (
                SELECT bucket.channel_id, bucket.bucket_start_ms, bucket.%1$s AS action_count
                FROM trunked_signaling_activity_bucket AS bucket
                    INDEXED BY idx_trunked_signaling_activity_time
                WHERE bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
                  AND bucket.%1$s > 0
                UNION ALL
                SELECT bucket.channel_id, bucket.bucket_start_ms, bucket.%1$s AS action_count
                FROM conventional_activity_bucket AS bucket
                    INDEXED BY idx_conventional_bucket_dashboard_time
                WHERE bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?
                  AND bucket.%1$s > 0
            )
            GROUP BY channel_id, bucket_start_ms
            """.formatted(actionColumn);
    }

    private void enrichDashboardActivityRadios(Connection connection, List<Map<String,Object>> rows)
        throws SQLException
    {
        if(rows.isEmpty())
        {
            return;
        }

        List<Map<String,Object>> trunked = new ArrayList<>();
        List<Map<String,Object>> conventional = new ArrayList<>();

        for(Map<String,Object> row: rows)
        {
            if(row.get("radio_system_key") instanceof String systemKey && !systemKey.isBlank())
            {
                trunked.add(row);
            }
            else
            {
                row.put("source_radio_id", row.get("observed_local_id"));
                conventional.add(row);
            }
        }

        enrichRadioSystemRadios(connection, trunked, "native_id", "alias_");
        mAliasResolver.enrichActivity(connection, conventional);
        enrichDashboardActivityEntityReferences(rows);

        for(Map<String,Object> row: conventional)
        {
            copyActivityAlias(row, "source_alias_", row, "alias_");
            row.remove("source_radio_id");

            for(String suffix: List.of("name", "description", "group", "color", "list_id", "list_name"))
            {
                row.remove("source_alias_" + suffix);
            }
        }
    }

    private static void enrichDashboardActivityEntityReferences(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            String systemKey = textValue(row.get("radio_system_key"));

            if(!systemKey.isBlank())
            {
                WebEntityRef.put(row, WebEntityRef.radioSystem(systemKey));
                WebEntityRef.put(row, "radio_entity_ref", identityReference(row, IDENTITY_KIND_RADIO,
                    textValue(row.get("identity_key"))));
            }
            else
            {
                String configurationId = textValue(row.get("configuration_id"));

                if(!configurationId.isBlank())
                {
                    WebEntityRef conventional = WebEntityRef.channel(configurationId);
                    WebEntityRef.put(row, conventional);
                    WebEntityRef.put(row, "radio_entity_ref", conventional);
                }
            }
        }
    }

    private static void copyActivityAlias(Map<String,Object> source, String sourcePrefix,
                                          Map<String,Object> target, String targetPrefix)
    {
        for(String suffix: List.of("name", "description", "group", "color", "list_name"))
        {
            Object value = source.get(sourcePrefix + suffix);

            if(value != null && !String.valueOf(value).isBlank() && target.get(targetPrefix + suffix) == null)
            {
                target.put(targetPrefix + suffix, value);
            }
        }
    }

    private DashboardActivityWindow dashboardActivityWindow(StatsRequest request)
    {
        ActivityRange requestedRange = activityRange(request);
        long now = System.currentTimeMillis();
        long bucketCount = Math.max(1,
            (requestedRange.milliseconds() + HOUR_MILLISECONDS - 1) / HOUR_MILLISECONDS);
        long currentHour = Math.floorDiv(now, HOUR_MILLISECONDS) * HOUR_MILLISECONDS;
        long fromMilliseconds = currentHour - (bucketCount - 1) * HOUR_MILLISECONDS;
        return new DashboardActivityWindow(requestedRange.label(), fromMilliseconds,
            currentHour + HOUR_MILLISECONDS, now);
    }

    long savedActivityWatermark()
    {
        return read(connection -> scalarLong(connection, "SELECT COALESCE(MAX(id), 0) FROM receiver_activity_event"));
    }

    /** Shared append reader: every retained P25 action in ID order, without a history/time cutoff. */
    Map<String,Object> savedActivityAfter(long afterId, Long watermarkId)
    {
        Map<String,String> parameters = new LinkedHashMap<>();
        parameters.put("projection", "p25_visualizer");
        parameters.put("after_id", Long.toString(afterId));
        if(watermarkId != null) parameters.put("watermark_id", Long.toString(watermarkId));
        parameters.put("limit", "64");
        return activity(new StatsRequest(parameters), ignored -> { }, true);
    }

    Map<String,Object> activity(StatsRequest request)
    {
        return activity(request, ignored -> { });
    }

    Map<String,Object> activity(StatsRequest request, Consumer<ActivityQuery> queryObserver)
    {
        return activity(request, queryObserver, false);
    }

    private Map<String,Object> activity(StatsRequest request, Consumer<ActivityQuery> queryObserver,
                                         boolean savedP25Append)
    {
        String projection = request.text("projection");
        boolean p25Visualizer = "p25_visualizer".equals(projection);
        if(projection != null && !p25Visualizer)
        {
            throw new StatsApiException(400, "invalid_parameter", "projection must be p25_visualizer", "projection");
        }
        long beforeId = request.beforeId();
        Long afterId = request.optionalLong("after_id");
        Long requestedWatermarkId = request.optionalLong("watermark_id");
        String groupIdentityKey = request.text("group_identity_key");
        String radioIdentityKey = request.text("radio_identity_key");
        String sourceIdentityKey = request.text("source_identity_key");
        String targetIdentityKey = request.text("target_identity_key");
        String systemKey = request.text("radio_system_key");
        String configurationId = request.text("configuration_id");
        boolean hideGrants = request.booleanValue("hide_grants", false);
        boolean hasTones = request.booleanValue("has_tones", false);
        Long fromMilliseconds = positiveActivityLong(request, "from_ms");
        Long toMilliseconds = positiveActivityLong(request, "to_ms");
        Integer actionCode = activityCode(request.text("action"), "action", true);
        List<Integer> actionCodes = activityCodes(request.text("actions"));
        Integer eventTypeCode = activityCode(request.text("event_type"), "event_type", false);
        String encryptionValue = request.text("encryption");
        Integer encryption = activityEncryption(encryptionValue);
        String radioRoleValue = request.text("radio_role");
        String groupMatchValue = request.text("group_match");
        ActivityRadioRole radioRole = activityRadioRole(radioRoleValue);
        ActivityGroupMatch groupMatch = activityGroupMatch(groupMatchValue);
        Integer sourceId = observedLocalId(request.optionalInt("source_id"), "source_id");
        Integer targetId = observedLocalId(request.optionalInt("target_id"), "target_id");
        Integer targetKind = activityTargetKind(request.text("target_kind"));
        Long frequencyHertz = positiveActivityLong(request, "frequency_hz");
        ActivityLcn lcn = activityLcn(request.text("lcn"));
        Integer timeslot = activityTimeslot(request.optionalInt("timeslot"));

        if(afterId != null && afterId < 0)
        {
            throw new StatsApiException(400, "invalid_parameter", "after_id must be a non-negative integer",
                "after_id");
        }
        if(requestedWatermarkId != null && requestedWatermarkId < 0)
        {
            throw new StatsApiException(400, "invalid_parameter", "watermark_id must be a non-negative integer",
                "watermark_id");
        }
        if(afterId != null && beforeId != Long.MAX_VALUE)
        {
            throw new StatsApiException(400, "invalid_parameter", "after_id cannot be combined with before_id",
                "after_id");
        }
        if(requestedWatermarkId != null && afterId == null)
        {
            throw new StatsApiException(400, "invalid_parameter", "watermark_id requires after_id",
                "watermark_id");
        }
        if(requestedWatermarkId != null && requestedWatermarkId < afterId)
        {
            throw new StatsApiException(400, "invalid_parameter", "watermark_id must not be less than after_id",
                "watermark_id");
        }
        if(actionCode != null && actionCodes != null)
        {
            throw new StatsApiException(400, "invalid_parameter", "action cannot be combined with actions",
                "actions");
        }

        if(fromMilliseconds != null && toMilliseconds != null && fromMilliseconds >= toMilliseconds)
        {
            throw new StatsApiException(400, "invalid_parameter", "from_ms must be less than to_ms", "from_ms");
        }
        if(radioRoleValue != null && radioIdentityKey == null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "radio_role requires radio_identity_key", "radio_role");
        }
        if(groupMatchValue != null && groupIdentityKey == null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "group_match requires group_identity_key", "group_match");
        }
        if((sourceId != null || targetId != null) && configurationId == null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "configuration_id is required with an observed source or target ID", "configuration_id");
        }
        if(hideGrants && (Integer.valueOf(12).equals(actionCode) ||
            actionCodes != null && actionCodes.contains(12)))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "action GRANT cannot be combined with hide_grants=true", "hide_grants");
        }

        if((groupIdentityKey != null || radioIdentityKey != null || sourceIdentityKey != null ||
            targetIdentityKey != null) && systemKey == null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "radio_system_key is required with an identity key", "radio_system_key");
        }

        RadioSystemIdentityKey.Identity groupIdentity = groupIdentityKey != null ? parseQueryIdentityKey(
            groupIdentityKey, Set.of(IDENTITY_KIND_TALKGROUP, IDENTITY_KIND_PATCH_GROUP),
            "group_identity_key") : null;
        RadioSystemIdentityKey.Identity radioIdentity = radioIdentityKey != null ? parseQueryIdentityKey(
            radioIdentityKey, Set.of(IDENTITY_KIND_RADIO), "radio_identity_key") : null;
        RadioSystemIdentityKey.Identity sourceIdentity = sourceIdentityKey != null ? parseQueryIdentityKey(
            sourceIdentityKey, Set.of(IDENTITY_KIND_RADIO), "source_identity_key") : null;
        RadioSystemIdentityKey.Identity targetIdentity = targetIdentityKey != null ? parseQueryIdentityKey(
            targetIdentityKey, Set.of(IDENTITY_KIND_TALKGROUP, IDENTITY_KIND_PATCH_GROUP, IDENTITY_KIND_RADIO),
            "target_identity_key") : null;

        if(groupMatchValue != null && groupIdentity != null &&
            groupIdentity.kindCode() == IDENTITY_KIND_PATCH_GROUP)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "group_match applies only to talkgroup identities", "group_match");
        }
        if(targetKind != null && targetIdentity != null && targetKind != targetIdentity.kindCode())
        {
            throw new StatsApiException(400, "invalid_parameter",
                "target_kind must match target_identity_key", "target_kind");
        }
        boolean hasNewFilter = hasTones || fromMilliseconds != null || toMilliseconds != null || actionCode != null ||
            actionCodes != null || afterId != null || requestedWatermarkId != null ||
            eventTypeCode != null || encryptionValue != null || radioRoleValue != null || groupMatchValue != null ||
            sourceIdentityKey != null || targetIdentityKey != null || sourceId != null || targetId != null ||
            targetKind != null || frequencyHertz != null || lcn.band() != null || timeslot != null;

        boolean globalActivityWindow = systemKey == null && configurationId == null &&
            fromMilliseconds != null && toMilliseconds != null &&
            toMilliseconds - fromMilliseconds <= DAY_MILLISECONDS && actionCodes != null;
        if(p25Visualizer && !savedP25Append && (!globalActivityWindow || afterId == null))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "p25_visualizer requires a bounded global forward Activity window", "projection");
        }
        if(hasNewFilter && systemKey == null && configurationId == null && !globalActivityWindow && !savedP25Append)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "Global Activity filters require from_ms, to_ms within 24 hours, and actions", "radio_system_key");
        }

        int limit = activityLimit(request, globalActivityWindow && afterId != null);

        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured = configurationId != null ?
                mConfiguredEntities.requireChannel(connection, configurationId) : null;
            Long radioSystemId = null;
            Long groupIdentitySummaryId = null;
            Long radioIdentitySummaryId = null;
            Long sourceIdentitySummaryId = null;
            Long targetIdentitySummaryId = null;

            if(systemKey != null)
            {
                Map<String,Object> radioSystem = requireRadioSystem(connection, systemKey);
                radioSystemId = number(radioSystem.get("radio_system_id"));
                if(groupIdentity != null)
                {
                    requireCompatibleIdentity(radioSystem, groupIdentity, "Group identity not found");
                    groupIdentitySummaryId = requireIdentitySummaryId(connection, radioSystemId, groupIdentity,
                        "Group identity not found");
                }
                if(radioIdentity != null)
                {
                    requireCompatibleIdentity(radioSystem, radioIdentity, "Radio not found");
                    radioIdentitySummaryId = requireIdentitySummaryId(connection, radioSystemId, radioIdentity,
                        "Radio not found");
                }
                if(sourceIdentity != null)
                {
                    requireCompatibleIdentity(radioSystem, sourceIdentity, "Source radio not found");
                    sourceIdentitySummaryId = requireIdentitySummaryId(connection, radioSystemId, sourceIdentity,
                        "Source radio not found");
                }
                if(targetIdentity != null)
                {
                    requireCompatibleIdentity(radioSystem, targetIdentity, "Target identity not found");
                    targetIdentitySummaryId = requireIdentitySummaryId(connection, radioSystemId, targetIdentity,
                        "Target identity not found");
                }
            }

            if(configured != null && radioSystemId != null &&
                (configured.channelId() == null || !radioSystemId.equals(configured.radioSystemId())))
            {
                throw new StatsApiException(400, "invalid_parameter",
                    "configuration_id does not belong to radio_system_key", "configuration_id");
            }

            long currentMaximumId = afterId != null ?
                scalarLong(connection, "SELECT COALESCE(MAX(id), 0) FROM receiver_activity_event") : 0;
            long watermarkId = afterId != null ?
                (requestedWatermarkId != null ? requestedWatermarkId : currentMaximumId) : 0;

            if(afterId != null && (afterId > currentMaximumId || watermarkId > currentMaximumId))
            {
                return forwardCursorPage(List.of(), limit, currentMaximumId, true);
            }

            if(configured != null && configured.channelId() == null)
            {
                return afterId != null ? forwardCursorPage(List.of(), limit, watermarkId) :
                    cursorPage(List.of(), limit);
            }

            Long forwardFloorId = null;

            if(globalActivityWindow && afterId != null &&
                activityCursorNeedsWindowFloor(connection, afterId, fromMilliseconds))
            {
                List<Map<String,Object>> floor = queryRows(connection, ACTIVITY_GLOBAL_WINDOW_FLOOR_SQL,
                    fromMilliseconds, toMilliseconds);
                Object minimumId = floor.isEmpty() ? null : floor.getFirst().get("minimum_id");

                if(minimumId == null)
                {
                    return forwardCursorPage(List.of(), limit, watermarkId);
                }

                forwardFloorId = ((Number)minimumId).longValue();
            }

            Long beforeTimestamp = null;

            if(beforeId != Long.MAX_VALUE)
            {
                List<Map<String,Object>> cursor = queryRows(connection,
                    "SELECT observed_at_ms FROM receiver_activity_event WHERE id = ?", beforeId);

                if(cursor.isEmpty())
                {
                    return cursorPage(List.of(), limit);
                }

                beforeTimestamp = number(cursor.getFirst().get("observed_at_ms"));
            }

            ActivityFilters filters = new ActivityFilters(radioSystemId,
                configured != null ? configured.channelId() : null, groupIdentitySummaryId, groupMatch,
                radioIdentitySummaryId, radioRole, sourceIdentitySummaryId, targetIdentitySummaryId,
                fromMilliseconds, toMilliseconds, actionCode, actionCodes, eventTypeCode, encryption, sourceId, targetId,
                targetKind, frequencyHertz, lcn.band(), lcn.number(), timeslot, hideGrants, beforeTimestamp,
                beforeId, afterId, watermarkId, forwardFloorId, limit, p25Visualizer, hasTones);
            ActivityQuery query = buildActivityQuery(connection, filters);
            queryObserver.accept(query);
            List<Map<String,Object>> rows = queryRows(connection, query.sql(), query.parameters().toArray());
            mAliasResolver.enrichActivity(connection, rows);
            if(!p25Visualizer)
            {
                io.github.dsheirer.stats.activity.ToneActivitySchema.enrichPage(connection, rows);
                enrichActivityEncryption(rows);
                enrichActivityDenials(rows);
                enrichActivityEntityReferences(rows);
                enrichActivityCallSources(connection, rows);
            }
            return afterId != null ? forwardCursorPage(rows, limit, watermarkId) : cursorPage(rows, limit);
        });
    }

    Object p25SourceIdentity()
    {
        try
        {
            Path path = SdrTrunkDatabase.historyPath(getDatabasePath());
            var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return p25SourceIdentity(path, attributes);
        }
        catch(IOException exception)
        {
            StatsApiException failure = new StatsApiException(503, "P25 source identity is unavailable");
            failure.initCause(exception);
            throw failure;
        }
    }

    private record CreationStamp(Path path, java.nio.file.attribute.FileTime creationTime) {}

    static Object p25SourceIdentity(Path path, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException
    {
        if(!attributes.isRegularFile())
        {
            throw new IOException("P25 source is not a regular file");
        }
        if(attributes.fileKey() != null)
        {
            return attributes.fileKey();
        }
        // Windows exposes no fileKey. Creation time stays fixed across ordinary writes and WAL checkpoints.
        var creationTime = attributes.creationTime();
        if(creationTime.compareTo(java.nio.file.attribute.FileTime.fromMillis(0)) <= 0)
        {
            throw new IOException("P25 source creation time is unavailable");
        }
        return new CreationStamp(path.toAbsolutePath().normalize(), creationTime);
    }

    /** Native current state only; retained Activity is read separately through its global forward cursor. */
    P25ActivityLiveService.RawSnapshot p25RawSnapshot()
    {
        Object identity = p25SourceIdentity();
        return readSnapshot(connection -> {
            long[] deadline = {System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500)};
            try(Statement statement = connection.createStatement()) { statement.execute("PRAGMA busy_timeout=100"); }
            org.sqlite.ProgressHandler.setHandler(connection, 1000, new org.sqlite.ProgressHandler()
            {
                @Override protected int progress()
                { return Thread.currentThread().isInterrupted() || System.nanoTime() > deadline[0] ? 1 : 0; }
            });
            try
            {
                List<Map<String,Object>> affiliations = new ArrayList<>();
                forEachRow(connection, P25_AFFILIATION_CORE_SQL, row -> {
                    if(Thread.currentThread().isInterrupted()) throw new StatsApiException(503, "P25 read interrupted");
                    affiliations.add(row);
                    // Keep stalled SQL cancellable without timing out a complete read that is making progress.
                    if(affiliations.size() % 64 == 0)
                        deadline[0] = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500);
                });
                if(!identity.equals(p25SourceIdentity()))
                    throw new StatsApiException(503, "P25 source changed during its read");
                return new P25ActivityLiveService.RawSnapshot(identity, affiliations);
            }
            finally { org.sqlite.ProgressHandler.clearHandler(connection); }
        });
    }

    static final String P25_AFFILIATION_CORE_SQL = """
        SELECT system.system_key AS radio_system_key, system.protocol_code,
            system.p25_wacn AS wacn,system.p25_system_id AS system_id,
            config.configuration_id,config.alias_list_id,nullif(trim(config.system_name),'') AS system_name,
            affiliation.confirmed_at_ms, 'APCO25' AS protocol,
            %s AS source_identity_key, %s AS target_identity_key,
            radio.identity_id AS source_native_id, talkgroup.identity_id AS target_native_id,
            radio.home_wacn AS radio_home_wacn,radio.home_system_id AS radio_home_system_id,
            talkgroup.home_wacn AS talkgroup_home_wacn,talkgroup.home_system_id AS talkgroup_home_system_id,
            affiliation.radio_observed_local_id AS source_radio_id,
            affiliation.talkgroup_observed_local_id AS target_id,1 AS target_kind_code,
            affiliation.radio_observed_working_id AS source_observed_working_id,
            radio.p25_subscriber_identity_id AS source_p25_subscriber_identity_id,
            canonical.home_wacn AS source_canonical_wacn,
            canonical.home_system_id AS source_canonical_system_id,
            canonical.subscriber_id AS source_canonical_subscriber_id,
            radio.last_talker_alias AS source_talker_alias
        FROM trunked_radio_affiliation affiliation INDEXED BY idx_trunked_radio_affiliation_retention
        JOIN radio_system system ON system.id=affiliation.radio_system_id AND system.protocol_code=1
        JOIN radio_system_identity_summary radio ON radio.id=affiliation.radio_identity_id
        JOIN radio_system_identity_summary talkgroup ON talkgroup.id=affiliation.talkgroup_identity_id
        JOIN receiver_channel channel ON channel.id=affiliation.channel_id
        JOIN configuration_channel config ON config.configuration_id=channel.configuration_id
        LEFT JOIN p25_subscriber_identity canonical ON canonical.id=radio.p25_subscriber_identity_id
        ORDER BY affiliation.confirmed_at_ms DESC,affiliation.radio_system_id DESC,affiliation.radio_identity_id DESC
        """.formatted(IDENTITY_KEY_SQL.formatted("radio"),IDENTITY_KEY_SQL.formatted("talkgroup"));

    /** Enrich only changed current identities, using the same channel-owned Alias rules as Activity. */
    List<ObjectNode> presentP25Affiliations(List<Map<String,Object>> core)
    {
        if(core.isEmpty()) return List.of();
        return readSnapshot(connection -> {
            // Naming runs only for changed native current identities on the shared observer worker.
            long[] deadline = new long[1];
            try(Statement statement = connection.createStatement()) { statement.execute("PRAGMA busy_timeout=100"); }
            org.sqlite.ProgressHandler.setHandler(connection,1000,new org.sqlite.ProgressHandler()
            {
                @Override protected int progress()
                { return Thread.currentThread().isInterrupted() || System.nanoTime() > deadline[0] ? 1 : 0; }
            });
            try
            {
                List<ObjectNode> result = new ArrayList<>(core.size());
                // Each fact can name a serving system and two home systems. Process all facts in SQL-sized batches.
                for(int offset = 0; offset < core.size(); offset += 64)
                {
                    if(Thread.currentThread().isInterrupted()) throw new SQLException("P25 naming interrupted");
                    deadline[0] = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                    List<Map<String,Object>> rows = core.subList(offset, Math.min(core.size(), offset + 64)).stream()
                        .map(row -> (Map<String,Object>)new LinkedHashMap<>(row)).toList();
                    mAliasResolver.enrichActivity(connection,rows);
                    var named = new StatsSystemNameResolver(connection).enrich(rows);
                    for(com.fasterxml.jackson.databind.JsonNode row: named)
                    {
                        ObjectNode value = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                        for(String field: List.of("radio_system_key","configuration_id","confirmed_at_ms","wacn","system_id",
                            "radio_home_wacn","radio_home_system_id","talkgroup_home_wacn","talkgroup_home_system_id",
                            "system_name","system_names"))
                            if(row.has(field)) value.set(field,row.get(field));
                        value.put("protocol","p25");
                        for(String[] field: new String[][]{{"radio_identity_key","source_identity_key"},
                            {"talkgroup_identity_key","target_identity_key"},{"radio_id","source_native_id"},
                            {"talkgroup_id","target_native_id"},{"radio_observed_local_id","source_radio_id"},
                            {"talkgroup_observed_local_id","target_id"},{"radio_observed_working_id","source_observed_working_id"},
                            {"radio_alias_name","source_alias_name"},{"radio_alias_color","source_alias_color"},
                            {"talkgroup_alias_color","target_alias_color"},{"radio_talker_alias","source_talker_alias"},
                            {"talkgroup_alias_name","target_alias_name"},{"radio_home_system_name","source_home_system_name"},
                            {"talkgroup_home_system_name","target_home_system_name"}})
                            if(row.has(field[1])) value.set(field[0],row.get(field[1]));
                        if(row.hasNonNull("source_canonical_wacn") && row.hasNonNull("source_canonical_system_id") &&
                            row.hasNonNull("source_canonical_subscriber_id"))
                            value.putObject("radio_canonical_identity").put("wacn",row.path("source_canonical_wacn").asInt())
                                .put("system_id",row.path("source_canonical_system_id").asInt())
                                .put("subscriber_id",row.path("source_canonical_subscriber_id").asInt());
                        result.add(value);
                    }
                }
                return List.copyOf(result);
            }
            finally { org.sqlite.ProgressHandler.clearHandler(connection); }
        });
    }

    /** Resolves only the exact persisted call association. Historical/unrelated rows have no source. */
    String activitySourceCallReference(long activityId)
    {
        return read(connection -> {
            List<Map<String,Object>> rows = queryRows(connection,
                "SELECT source_call_uuid FROM receiver_activity_event WHERE id = ?", activityId);
            return rows.isEmpty() ? null : (String)rows.getFirst().get("source_call_uuid");
        });
    }

    /** Optional page-only lookup uses Activity primary keys and never exposes private references in its response. */
    Map<Long,String> activitySourceCallReferences(List<Long> activityIds)
    {
        if(activityIds == null || activityIds.isEmpty()) return Map.of();
        if(activityIds.size() > MAX_ACTIVITY_SOURCE_LOOKUP_IDS)
            throw new IllegalArgumentException("Too many Activity rows");
        List<Long> ids = activityIds.stream().distinct().toList();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100);
        Path path = SdrTrunkDatabase.historyPath(getDatabasePath());
        if(!Files.isRegularFile(path)) return Map.of();
        org.sqlite.SQLiteConfig config = new org.sqlite.SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(100);
        try(Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path, config.toProperties()))
        {
            org.sqlite.ProgressHandler.setHandler(connection, 1000, new org.sqlite.ProgressHandler()
            {
                @Override protected int progress()
                {
                    return Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline ? 1 : 0;
                }
            });
            try
            {
                Map<Long,String> references = new LinkedHashMap<>();
                for(int start = 0; start < ids.size(); start += StatsRequest.MAX_LIMIT)
                {
                    if(Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
                        throw new SQLException("Activity source lookup exceeded its page budget");
                    List<Long> batch = ids.subList(start, Math.min(start + StatsRequest.MAX_LIMIT, ids.size()));
                    String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
                    for(Map<String,Object> row: queryRows(connection,
                        "SELECT id,source_call_uuid FROM receiver_activity_event WHERE id IN (" + placeholders +
                            ") AND source_call_uuid IS NOT NULL", batch.toArray()))
                    {
                        references.put(((Number)row.get("id")).longValue(), (String)row.get("source_call_uuid"));
                    }
                }
                if(System.nanoTime() >= deadline)
                    throw new SQLException("Activity source lookup exceeded its page budget");
                return java.util.Collections.unmodifiableMap(references);
            }
            finally
            {
                org.sqlite.ProgressHandler.clearHandler(connection);
            }
        }
        catch(SQLException exception)
        {
            throw new StatsApiException(503, "Activity source lookup is temporarily unavailable");
        }
    }

    /** Bounded direct source-index lookup for related-content requests. */
    List<Map<String,Object>> activityBySourceCallReferences(List<String> sourceReferences)
    {
        if(sourceReferences == null || sourceReferences.isEmpty()) return List.of();
        if(sourceReferences.size() > 128) throw new IllegalArgumentException("Too many source call references");
        List<String> sources = sourceReferences.stream()
            .map(io.github.dsheirer.audio.call.SourceCallReference::canonical).distinct().toList();
        if(sources.contains(null)) throw new IllegalArgumentException("Missing source call reference");
        return read(connection -> {
            String placeholders = String.join(",", java.util.Collections.nCopies(sources.size(), "?"));
            String sql = ACTIVITY_PROJECTION_SQL + " FROM receiver_activity_event source_event " +
                "INDEXED BY idx_receiver_activity_event_source_call " +
                "JOIN receiver_activity_event_resolved activity ON activity.id = source_event.id " +
                ACTIVITY_RELATED_JOINS_SQL + " WHERE source_event.source_call_uuid IN (" + placeholders +
                ") ORDER BY activity.observed_at_ms DESC, activity.id DESC LIMIT 100";
            List<Map<String,Object>> rows = queryRows(connection, sql, sources.toArray());
            mAliasResolver.enrichActivity(connection, rows);
            io.github.dsheirer.stats.activity.ToneActivitySchema.enrichPage(connection, rows);
            enrichActivityEncryption(rows);
            enrichActivityDenials(rows);
            enrichActivityEntityReferences(rows);
            return rows;
        });
    }

    private static void enrichActivityCallSources(Connection connection, List<Map<String,Object>> rows)
        throws SQLException
    {
        if(rows.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(rows.size(), "?"));
        java.util.Set<Long> linked = new java.util.HashSet<>();
        for(Map<String,Object> source: queryRows(connection,
            "SELECT id FROM receiver_activity_event WHERE source_call_uuid IS NOT NULL AND id IN (" +
                placeholders + ")", rows.stream().map(row -> row.get("id")).toArray()))
        {
            linked.add(((Number)source.get("id")).longValue());
        }
        for(Map<String,Object> row: rows)
        {
            row.put("has_call_source", linked.contains(((Number)row.get("id")).longValue()));
        }
    }

    private static ActivityQuery buildActivityQuery(Connection connection, ActivityFilters filters) throws SQLException
    {
        List<ActivityCandidateBranch> branches = new ArrayList<>();
        String candidateSource = activityCandidateSource(filters);

        if(filters.groupIdentitySummaryId() != null)
        {
            if(filters.groupMatch() != ActivityGroupMatch.VIA_PATCH)
            {
                branches.add(activityCandidateBranch(filters, activityBroadIdentityHistory(filters) ?
                    candidateSource + " INDEXED BY idx_receiver_activity_event_target_time" : candidateSource,
                    "candidate.target_identity_summary_id = ?", List.of(filters.groupIdentitySummaryId()), true));
            }
            if(filters.groupMatch() != ActivityGroupMatch.DIRECT)
            {
                branches.add(activityCandidateBranch(filters, "activity_event_identity_member member\nJOIN " +
                    candidateSource + " ON candidate.id = member.event_id",
                    "member.identity_summary_id = ?", List.of(filters.groupIdentitySummaryId()), true));
            }
        }
        else if(filters.radioIdentitySummaryId() != null)
        {
            if(filters.radioRole() != ActivityRadioRole.TARGET)
            {
                String source = activityRadioCandidateSource(connection, filters, true);
                branches.add(activityCandidateBranch(filters, source,
                    "candidate.source_identity_summary_id = ?", List.of(filters.radioIdentitySummaryId()), false));
            }
            if(filters.radioRole() != ActivityRadioRole.SOURCE)
            {
                String source = activityRadioCandidateSource(connection, filters, false);
                branches.add(activityCandidateBranch(filters, source,
                    "candidate.target_identity_summary_id = ?", List.of(filters.radioIdentitySummaryId()), false));
            }
        }
        else
        {
            branches.add(activityCandidateBranch(filters, candidateSource, null, List.of(), false));
        }

        StringBuilder sql = new StringBuilder("WITH activity_candidates(id, observed_at_ms) AS (\n");
        List<Object> parameters = new ArrayList<>();

        if(branches.size() == 1)
        {
            sql.append(branches.getFirst().sql());
            parameters.addAll(branches.getFirst().parameters());
        }
        else
        {
            for(int index = 0; index < branches.size(); index++)
            {
                if(index > 0)
                {
                    sql.append("\nUNION\n");
                }

                ActivityCandidateBranch branch = branches.get(index);
                sql.append("SELECT id, observed_at_ms FROM (\n")
                    .append(branch.sql())
                    .append("\n) AS activity_branch_").append(index);
                parameters.addAll(branch.parameters());
            }
        }

        sql.append("\n)\n")
            .append(filters.p25Visualizer() ? P25_ACTIVITY_PROJECTION_SQL : ACTIVITY_PROJECTION_SQL)
            .append("FROM activity_candidates candidate_match\n")
            .append("JOIN receiver_activity_event_resolved activity ON activity.id = candidate_match.id\n")
            .append(ACTIVITY_RELATED_JOINS_SQL)
            .append(filters.afterId() != null ? ACTIVITY_FORWARD_ORDER_SQL : ACTIVITY_ORDER_SQL);
        parameters.add(filters.limit() + 1);
        return new ActivityQuery(sql.toString(), List.copyOf(parameters));
    }

    private static String activityRadioCandidateSource(Connection connection, ActivityFilters filters,
                                                        boolean sourceRole) throws SQLException
    {
        String source = activityCandidateSource(filters);
        // Forward polling and sparse tone evidence seek event IDs instead of scanning a role's history.
        if(filters.afterId() != null || filters.hasTones())
        {
            return source;
        }

        String identitySource = source + " INDEXED BY idx_receiver_activity_event_" +
            (sourceRole ? "source" : "target") + "_time";
        // Broad history is already ordered within this identity. Its population must not redirect a page to
        // the system-wide history index, including when the page merely hides grants.
        if(activityBroadIdentityHistory(filters))
        {
            return identitySource;
        }

        // SQLite's system/action averages can hide a particular radio's sparse history. Probe at most 1,001
        // covering-index entries only for selective filters. Busy roles retain the selective action/channel path.
        long events = scalarLong(connection, activityRadioIndexProbeSql(sourceRole),
            filters.radioIdentitySummaryId(), MAX_ACTIVITY_RADIO_INDEX_HINT_EVENTS + 1);
        return events <= MAX_ACTIVITY_RADIO_INDEX_HINT_EVENTS ? identitySource : source;
    }

    private static boolean activityBroadIdentityHistory(ActivityFilters filters)
    {
        int identityScopes = (filters.groupIdentitySummaryId() != null ? 1 : 0) +
            (filters.radioIdentitySummaryId() != null ? 1 : 0) +
            (filters.sourceIdentitySummaryId() != null ? 1 : 0) +
            (filters.targetIdentitySummaryId() != null ? 1 : 0);
        return filters.afterId() == null && !filters.hasTones() && filters.channelId() == null &&
            filters.actionCode() == null && filters.actionCodes() == null && filters.eventTypeCode() == null &&
            filters.encryption() == null && filters.sourceId() == null && filters.targetId() == null &&
            filters.targetKind() == null && filters.frequencyHertz() == null && filters.lcnBand() == null &&
            filters.timeslot() == null && identityScopes == 1;
    }

    static String activityRadioIndexProbeSql(boolean sourceRole)
    {
        String role = sourceRole ? "source" : "target";
        return "SELECT COUNT(*) FROM (SELECT 1 FROM receiver_activity_event INDEXED BY " +
            "idx_receiver_activity_event_" + role + "_time WHERE " + role + "_identity_summary_id = ? LIMIT ?)";
    }

    /**
     * Keeps the sparse encrypted indexes deterministic for the common owner-scoped history page before SQLite has
     * planner statistics. Other identity/filter branches do not use this hint; forward polling retains planner freedom.
     */
    private static String activityCandidateSource(ActivityFilters filters)
    {
        // Seek the sparse tone IDs even before SQLite has owner/history index statistics.
        if(filters.hasTones())
        {
            return "receiver_activity_event candidate NOT INDEXED";
        }
        if(activityBroadIdentityHistory(filters) &&
            (filters.sourceIdentitySummaryId() != null || filters.targetIdentitySummaryId() != null))
        {
            String role = filters.sourceIdentitySummaryId() != null ? "source" : "target";
            return "receiver_activity_event candidate INDEXED BY idx_receiver_activity_event_" + role + "_time";
        }
        String index = activityEncryptedOwnerIndex(filters);
        return index != null ? "receiver_activity_event AS candidate INDEXED BY " + index :
            "receiver_activity_event candidate";
    }

    private static String activityEncryptedOwnerIndex(ActivityFilters filters)
    {
        if(filters.afterId() != null || filters.hasTones() || !Integer.valueOf(CallEncryptionState.ENCRYPTED.code()).equals(filters.encryption()) ||
            filters.groupIdentitySummaryId() != null || filters.radioIdentitySummaryId() != null ||
            filters.sourceIdentitySummaryId() != null || filters.targetIdentitySummaryId() != null ||
            filters.actionCode() != null || filters.actionCodes() != null || filters.eventTypeCode() != null ||
            filters.sourceId() != null || filters.targetId() != null || filters.targetKind() != null ||
            filters.frequencyHertz() != null || filters.lcnBand() != null || filters.lcnNumber() != null ||
            filters.timeslot() != null)
        {
            return null;
        }

        if(filters.channelId() != null)
        {
            return "idx_receiver_activity_event_channel_encrypted_time";
        }

        return filters.radioSystemId() != null ? "idx_receiver_activity_event_system_encrypted_time" : null;
    }

    private static ActivityCandidateBranch activityCandidateBranch(ActivityFilters filters, String fromClause,
                                                                    String primaryPredicate,
                                                                    List<Object> primaryParameters,
                                                                    boolean applyRadioScope)
    {
        StringBuilder sql = new StringBuilder("SELECT candidate.id, candidate.observed_at_ms\nFROM ")
            .append(fromClause).append("\nWHERE 1 = 1");
        List<Object> parameters = new ArrayList<>();

        if(filters.p25Visualizer())
        {
            // Match Activity's event-owned API protocol and saved-channel kind before paging. A channel's
            // current system assignment must not reassign retained history.
            sql.append("""

                  AND candidate.radio_system_id IS NOT NULL
                  AND EXISTS (SELECT 1 FROM radio_system visualizer_system
                      WHERE visualizer_system.id = candidate.radio_system_id
                        AND visualizer_system.protocol_code = 1)
                  AND EXISTS (SELECT 1 FROM receiver_channel visualizer_channel
                      JOIN configuration_channel visualizer_config
                        ON visualizer_config.configuration_id = visualizer_channel.configuration_id
                      WHERE visualizer_channel.id = candidate.channel_id
                        AND visualizer_config.channel_kind = 'TRUNKED')
                """);
        }

        appendActivityPredicate(sql, parameters, "candidate.radio_system_id = ?", filters.radioSystemId());
        appendActivityPredicate(sql, parameters, "candidate.channel_id = ?", filters.channelId());
        appendActivityPredicate(sql, parameters, "candidate.action_code = ?", filters.actionCode());
        appendActivityInPredicate(sql, parameters, "candidate.action_code", filters.actionCodes());
        appendActivityPredicate(sql, parameters, "candidate.event_type_code = ?", filters.eventTypeCode());
        if(filters.hasTones())
        {
            sql.append("\n  AND candidate.id IN (SELECT event_id FROM receiver_activity_tone_sequence)");
        }
        appendActivityPredicate(sql, parameters, "candidate.observed_at_ms >= ?", filters.fromMilliseconds());
        appendActivityPredicate(sql, parameters, "candidate.observed_at_ms < ?", filters.toMilliseconds());

        if(activityEncryptedOwnerIndex(filters) != null)
        {
            // SQLite can prove eligibility for the partial index only from the literal predicate.
            sql.append("\n  AND candidate.encryption_state = 2");
        }
        else if(filters.encryption() != null)
        {
            appendActivityPredicate(sql, parameters, "candidate.encryption_state = ?", filters.encryption());
        }
        if(filters.hideGrants() && filters.actionCode() == null)
        {
            sql.append("\n  AND candidate.action_code <> 12");
        }
        if(primaryPredicate != null)
        {
            sql.append("\n  AND ").append(primaryPredicate);
            parameters.addAll(primaryParameters);
        }
        if(applyRadioScope && filters.radioIdentitySummaryId() != null)
        {
            switch(filters.radioRole())
            {
                case SOURCE -> appendActivityPredicate(sql, parameters,
                    "candidate.source_identity_summary_id = ?", filters.radioIdentitySummaryId());
                case TARGET -> appendActivityPredicate(sql, parameters,
                    "candidate.target_identity_summary_id = ?", filters.radioIdentitySummaryId());
                case ANY ->
                {
                    sql.append("\n  AND (candidate.source_identity_summary_id = ? OR ")
                        .append("candidate.target_identity_summary_id = ?)");
                    parameters.add(filters.radioIdentitySummaryId());
                    parameters.add(filters.radioIdentitySummaryId());
                }
            }
        }

        appendActivityPredicate(sql, parameters, "candidate.source_identity_summary_id = ?",
            filters.sourceIdentitySummaryId());
        appendActivityPredicate(sql, parameters, "candidate.target_identity_summary_id = ?",
            filters.targetIdentitySummaryId());
        appendActivityPredicate(sql, parameters, "candidate.source_observed_local_id = ?", filters.sourceId());
        appendActivityPredicate(sql, parameters, "candidate.target_observed_local_id = ?", filters.targetId());
        appendActivityPredicate(sql, parameters, "candidate.target_kind_code = ?", filters.targetKind());
        appendActivityPredicate(sql, parameters, "candidate.frequency_hz = ?", filters.frequencyHertz());
        appendActivityPredicate(sql, parameters, "candidate.lcn_band = ?", filters.lcnBand());
        appendActivityPredicate(sql, parameters, "candidate.lcn_number = ?", filters.lcnNumber());
        appendActivityPredicate(sql, parameters, "candidate.timeslot = ?", filters.timeslot());

        if(filters.beforeTimestamp() != null)
        {
            sql.append("\n  AND (candidate.observed_at_ms < ? OR ")
                .append("(candidate.observed_at_ms = ? AND candidate.id < ?))");
            parameters.add(filters.beforeTimestamp());
            parameters.add(filters.beforeTimestamp());
            parameters.add(filters.beforeId());
        }

        appendActivityPredicate(sql, parameters, "candidate.id >= ?", filters.forwardFloorId());

        if(filters.afterId() != null)
        {
            sql.append("\n  AND candidate.id > ? AND candidate.id <= ?");
            parameters.add(filters.afterId());
            parameters.add(filters.watermarkId());
        }

        sql.append(filters.afterId() != null ? "\nORDER BY candidate.id ASC\nLIMIT ?" :
            "\nORDER BY candidate.observed_at_ms DESC, candidate.id DESC\nLIMIT ?");
        parameters.add(filters.limit() + 1);
        return new ActivityCandidateBranch(sql.toString(), List.copyOf(parameters));
    }

    private static void appendActivityPredicate(StringBuilder sql, List<Object> parameters, String predicate,
                                                Object value)
    {
        if(value != null)
        {
            sql.append("\n  AND ").append(predicate);
            parameters.add(value);
        }
    }

    private static void appendActivityInPredicate(StringBuilder sql, List<Object> parameters, String column,
                                                  List<Integer> values)
    {
        if(values != null && !values.isEmpty())
        {
            sql.append("\n  AND ").append(column).append(" IN (")
                .append(String.join(",", java.util.Collections.nCopies(values.size(), "?"))).append(')');
            parameters.addAll(values);
        }
    }

    private static boolean activityCursorNeedsWindowFloor(Connection connection, long afterId,
                                                          long fromMilliseconds) throws SQLException
    {
        if(afterId == 0)
        {
            return true;
        }

        List<Map<String,Object>> cursor = queryRows(connection,
            "SELECT observed_at_ms FROM receiver_activity_event WHERE id = ?", afterId);
        return cursor.isEmpty() || number(cursor.getFirst().get("observed_at_ms")) < fromMilliseconds;
    }

    private static int activityLimit(StatsRequest request, boolean globalForward)
    {
        if(!globalForward)
        {
            return request.limit();
        }

        Integer requested = request.optionalInt("limit");
        int value = requested != null ? requested : StatsRequest.DEFAULT_LIMIT;

        if(value < 1 || value > MAX_GLOBAL_FORWARD_ACTIVITY_LIMIT)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "limit must be between 1 and " + MAX_GLOBAL_FORWARD_ACTIVITY_LIMIT, "limit");
        }

        return value;
    }

    private static Long positiveActivityLong(StatsRequest request, String field)
    {
        Long value = request.optionalLong(field);

        if(value != null && value <= 0)
        {
            throw new StatsApiException(400, "invalid_parameter", field + " must be a positive integer", field);
        }

        return value;
    }

    private static Integer activityCode(String name, String field, boolean action)
    {
        if(name == null)
        {
            return null;
        }

        Integer code = action ? ReceiverActivityFilterCatalog.actionCode(name) :
            ReceiverActivityFilterCatalog.eventTypeCode(name);

        if(code == null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                field + " must be a recognized " + (action ? "Activity action" : "event type"), field);
        }

        return code;
    }

    private static List<Integer> activityCodes(String names)
    {
        if(names == null)
        {
            return null;
        }

        LinkedHashSet<Integer> codes = new LinkedHashSet<>();

        for(String name: names.split(",", -1))
        {
            Integer code = activityCode(name, "actions", true);

            if(!codes.add(code))
            {
                throw new StatsApiException(400, "invalid_parameter", "actions must not contain duplicates",
                    "actions");
            }
            if(codes.size() > MAX_ACTIVITY_ACTION_FILTERS)
            {
                throw new StatsApiException(400, "invalid_parameter",
                    "actions contains too many Activity actions", "actions");
            }
        }

        return List.copyOf(codes);
    }

    private static Integer activityEncryption(String value)
    {
        if(value == null || "all".equalsIgnoreCase(value))
        {
            return null;
        }
        for(CallEncryptionState state: CallEncryptionState.values())
        {
            if(state.name().equalsIgnoreCase(value)) return state.code();
        }

        throw new StatsApiException(400, "invalid_parameter",
            "encryption must be all, clear, encrypted, or unknown", "encryption");
    }

    private static ActivityRadioRole activityRadioRole(String value)
    {
        if(value == null || "any".equalsIgnoreCase(value))
        {
            return ActivityRadioRole.ANY;
        }
        if("source".equalsIgnoreCase(value))
        {
            return ActivityRadioRole.SOURCE;
        }
        if("target".equalsIgnoreCase(value))
        {
            return ActivityRadioRole.TARGET;
        }

        throw new StatsApiException(400, "invalid_parameter",
            "radio_role must be any, source, or target", "radio_role");
    }

    private static ActivityGroupMatch activityGroupMatch(String value)
    {
        if(value == null || "all".equalsIgnoreCase(value))
        {
            return ActivityGroupMatch.ALL;
        }
        if("direct".equalsIgnoreCase(value))
        {
            return ActivityGroupMatch.DIRECT;
        }
        if("via_patch".equalsIgnoreCase(value))
        {
            return ActivityGroupMatch.VIA_PATCH;
        }

        throw new StatsApiException(400, "invalid_parameter",
            "group_match must be all, direct, or via_patch", "group_match");
    }

    private static Integer observedLocalId(Integer value, String field)
    {
        if(value != null && (value < 0 || value > 0xFFFFFF))
        {
            throw new StatsApiException(400, "invalid_parameter",
                field + " must be between 0 and 16777215", field);
        }

        return value;
    }

    private static Integer activityTargetKind(String value)
    {
        if(value == null)
        {
            return null;
        }

        return switch(value.toLowerCase(Locale.ROOT))
        {
            case "talkgroup" -> IDENTITY_KIND_TALKGROUP;
            case "radio" -> IDENTITY_KIND_RADIO;
            case "patch_group" -> IDENTITY_KIND_PATCH_GROUP;
            default -> throw new StatsApiException(400, "invalid_parameter",
                "target_kind must be talkgroup, patch_group, or radio", "target_kind");
        };
    }

    private static ActivityLcn activityLcn(String value)
    {
        if(value == null)
        {
            return ActivityLcn.NONE;
        }

        if(!value.matches("[0-9]+-[0-9]+"))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "lcn must use the non-negative band-number form", "lcn");
        }

        String[] parts = value.split("-", 2);

        try
        {
            return new ActivityLcn(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        }
        catch(NumberFormatException exception)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "lcn band and number must be integers", "lcn");
        }
    }

    private static Integer activityTimeslot(Integer value)
    {
        if(value != null && value != 1 && value != 2)
        {
            throw new StatsApiException(400, "invalid_parameter", "timeslot must be 1 or 2", "timeslot");
        }

        return value;
    }

    /** Adds only exact saved-channel and learned-radio-system navigation; retained activity never creates an entity. */
    private static void enrichActivityEntityReferences(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            String configurationId = textValue(row.get("configuration_id"));
            boolean conventional = number(row.get("channel_kind_code")) != 1;
            WebEntityRef channelReference = null;

            if(!configurationId.isBlank())
            {
                channelReference = WebEntityRef.channel(configurationId);
                WebEntityRef.put(row, channelReference);
            }

            String systemKey = textValue(row.get("radio_system_key"));
            WebEntityRef sourceReference = null;
            WebEntityRef targetReference = null;
            int targetKind = (int)number(row.get("target_kind_code"));

            if(!systemKey.isBlank())
            {
                sourceReference = identityReference(row, IDENTITY_KIND_RADIO,
                    textValue(row.get("source_identity_key")));
                targetReference = identityReference(row, targetKind,
                    textValue(row.get("target_identity_key")));
            }
            else if(conventional && channelReference != null)
            {
                int source = (int)number(row.get("source_radio_id"));
                int target = (int)number(row.get("target_id"));
                boolean nxdnNullGroup = row.get("target_id") != null && target == 0 &&
                    targetKind == IDENTITY_KIND_TALKGROUP && "NXDN".equals(row.get("protocol"));
                sourceReference = source > 0 ? channelReference : null;
                targetReference = (target > 0 || nxdnNullGroup) && (targetKind == IDENTITY_KIND_TALKGROUP ||
                    targetKind == IDENTITY_KIND_PATCH_GROUP || targetKind == IDENTITY_KIND_RADIO) ?
                    channelReference : null;
            }

            WebEntityRef.put(row, "source_entity_ref", sourceReference);
            WebEntityRef.put(row, "target_entity_ref", targetReference);
        }
    }

    Map<String,Object> channelDirectory(StatsRequest request)
    {
        String type = request.text("type");
        String protocol = request.text("protocol");
        int limit = request.limit();
        int offset = request.offset();

        if(type != null && !Set.of("trunked", "conventional").contains(type.toLowerCase(Locale.ROOT)))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "type must be trunked or conventional", "type");
        }
        if(protocol != null && !Set.of("p25", "dmr", "nxdn", "am", "nbfm")
            .contains(protocol.toLowerCase(Locale.ROOT)))
        {
            throw new StatsApiException(400, "invalid_parameter",
                "protocol must be p25, dmr, nxdn, am, or nbfm", "protocol");
        }

        return read(connection -> {
            Map<String,Object> response = page(queryChannelDirectory(connection, request, limit + 1, offset), request);
            StringBuilder countSql = new StringBuilder("SELECT COUNT(*) FROM (" +
                WebConfiguredEntityRepository.CONFIGURED_CHANNEL_SELECT + ") configured WHERE 1=1");
            List<Object> countParameters = new ArrayList<>();
            addChannelDirectoryFilters(countSql, countParameters, request);
            response.put("total_count", scalarLong(connection, countSql.toString(), countParameters.toArray()));
            return response;
        });
    }

    private static List<Map<String,Object>> queryChannelDirectory(Connection connection, StatsRequest request,
                                                                   int limit, int offset) throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
            SELECT configured.*,
                CASE
                    WHEN configured.channel_kind = 'CONVENTIONAL' THEN coalesce((
                        SELECT SUM(summary.call_count)
                        FROM conventional_activity_summary summary
                        WHERE summary.channel_id = configured.channel_id
                    ), 0)
                    WHEN configured.radio_system_protocol_code = 1 THEN coalesce((
                        SELECT SUM(bucket.observed_call_count)
                        FROM p25_site_snapshot site
                        JOIN p25_learned_site learned
                          ON learned.radio_system_id = configured.radio_system_id
                         AND learned.rfss = site.rfss AND learned.site = site.site
                        JOIN p25_site_call_bucket bucket
                          ON bucket.radio_system_id = learned.radio_system_id
                         AND bucket.learned_site_id = learned.learned_site_id
                        WHERE site.channel_id = configured.channel_id
                    ), 0)
                    WHEN configured.configuration_id = configured.radio_system_configuration_id THEN coalesce((
                        SELECT SUM(bucket.logical_call_count)
                        FROM trunked_logical_call_bucket bucket
                        WHERE bucket.radio_system_id = configured.radio_system_id
                    ), 0)
                    ELSE 0
                END AS logical_call_count
            FROM (
            """ + WebConfiguredEntityRepository.CONFIGURED_CHANNEL_SELECT + ") configured WHERE 1=1");
        List<Object> parameters = new ArrayList<>();

        addChannelDirectoryFilters(sql, parameters, request);

        sql.append(" ORDER BY ").append(order(request, CHANNEL_DIRECTORY_SORT_COLUMNS, "name"))
            .append(", configured.configuration_row_id LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        List<Map<String,Object>> presented = new ArrayList<>(rows.size());

        for(Map<String,Object> row: rows)
        {
            Map<String,Object> channel = new LinkedHashMap<>(
                WebConfiguredEntityRepository.configuredChannel(row).toApiMap());
            channel.put("logical_call_count", number(row.get("logical_call_count")));
            presented.add(channel);
        }

        return presented;
    }

    private static void addChannelDirectoryFilters(StringBuilder sql, List<Object> parameters,
                                                    StatsRequest request)
    {
        String type = request.text("type");
        String protocol = request.text("protocol");

        if(type != null)
        {
            sql.append(" AND configured.channel_kind = ?");
            parameters.add(type.toUpperCase(Locale.ROOT));
        }
        if(protocol != null)
        {
            String normalized = protocol.toLowerCase(Locale.ROOT);
            sql.append(" AND ").append(switch(normalized)
            {
                case "p25" -> "upper(configured.decoder) LIKE '%P25%'";
                case "dmr" -> "upper(configured.decoder) = 'DMR'";
                case "nxdn" -> "upper(configured.decoder) = 'NXDN'";
                case "am" -> "upper(configured.decoder) = 'AM'";
                case "nbfm" -> "upper(configured.decoder) = 'NBFM'";
                default -> throw new IllegalStateException("Unsupported protocol filter");
            });
        }
        if(request.search() != null)
        {
            sql.append(" AND lower(coalesce(nullif(trim(configured.system_name), ''), " +
                StatsSystemNameResolver.nameForKeySql("configured.radio_system_key") + ") || ' ' || " +
                "coalesce(configured.site_name, '') || ' ' || " +
                "coalesce(configured.name, '') || ' ' || " +
                "coalesce(configured.alias_list_name, '') || ' ' || " +
                "coalesce(configured.decoder, '') || ' ' || configured.configuration_id) LIKE ?");
            parameters.add(like(request.search()));
        }
    }

    Map<String,Object> channelDetail(String configurationId, StatsRequest request)
    {
        WebConfiguredEntityRepository.ChannelKind kind = channelKind(configurationId);
        Map<String,Object> source = kind == WebConfiguredEntityRepository.ChannelKind.TRUNKED ?
            trunkedChannelDetail(configurationId) : conventionalChannelDetail(configurationId, request);
        Map<String,Object> response = new LinkedHashMap<>(source);

        response.putIfAbsent("summaries", List.of());

        return response;
    }

    Map<String,Object> channelFrequencies(String configurationId, StatsRequest request)
    {
        if(channelKind(configurationId) ==
            WebConfiguredEntityRepository.ChannelKind.TRUNKED)
        {
            return trunkedChannelFrequencies(configurationId, request);
        }

        Map<String,Object> detail = conventionalChannelDetail(configurationId, request);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("rows", detail.getOrDefault("summaries", List.of()));
        response.put("limit", detail.get("limit"));
        response.put("offset", detail.get("offset"));
        response.put("has_more", detail.get("has_more"));
        response.put("next_offset", detail.get("next_offset"));
        return response;
    }

    Map<String,Object> channelGroupIdentities(String configurationId, StatsRequest request)
    {
        WebConfiguredEntityRepository.ChannelKind kind = channelKind(configurationId);
        if(kind == WebConfiguredEntityRepository.ChannelKind.TRUNKED)
        {
            return trunkedChannelGroupIdentities(configurationId, request);
        }

        return conventionalChannelGroupIdentities(configurationId, request);
    }

    Map<String,Object> channelRadios(String configurationId, StatsRequest request)
    {
        return readSnapshot(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured = mConfiguredEntities.requireChannel(
                connection, configurationId);
            List<Map<String,Object>> rows = queryChannelRadios(connection, configured, request,
                request.limit() + 1, request.offset());
            return page(rows, request);
        });
    }

    private List<Map<String,Object>> queryChannelRadios(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset)
        throws SQLException
    {
        if(configured.channelKind() == WebConfiguredEntityRepository.ChannelKind.CONVENTIONAL)
        {
            return queryConventionalRadios(connection, configured, request, limit, offset);
        }

        if(configured.radioSystemKey() == null || configured.radioSystemKey().isBlank())
        {
            request.search();
            order(request, CHANNEL_RADIO_SORT_COLUMNS, "logical_call_count");
            return List.of();
        }

        return queryTrunkedChannelRadios(connection, configured, request, limit, offset);
    }

    /**
     * Returns radios observed by exactly one saved trunked channel. P25 systems can span several saved channels, so
     * this must use the channel-owned site buckets instead of the system-wide radio directory.
     */
    private List<Map<String,Object>> queryTrunkedChannelRadios(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset)
        throws SQLException
    {
        String search = request.search();
        String requestedOrder = order(request, CHANNEL_RADIO_SORT_COLUMNS, "logical_call_count");
        String groupedSql;
        List<Object> parameters = new ArrayList<>();

        if(configured.radioSystemId() != null && configured.channelId() != null &&
            configured.protocolCode() == StatsApiProtocol.P25.databaseCode())
        {
            groupedSql = """
                SELECT summary.id AS identity_summary_id, summary.identity_id AS native_id,
                    summary.p25_subscriber_identity_id,
                    summary.last_talker_alias, summary.last_talker_alias_seen_ms,
                    serving.p25_wacn AS wacn, serving.p25_system_id AS system_id,
                    CASE WHEN summary.home_wacn=serving.p25_wacn AND
                        summary.home_system_id=serving.p25_system_id THEN 1 ELSE 0 END AS home_system_radio,
                    canonical_subscriber.home_wacn AS canonical_wacn,
                    canonical_subscriber.home_system_id AS canonical_system_id,
                    canonical_subscriber.subscriber_id AS canonical_subscriber_id,
                    %s AS identity_key,
                    (SELECT latest.observed_local_id
                     FROM p25_site_call_identity_bucket latest
                     WHERE latest.radio_system_id = bucket.radio_system_id
                       AND latest.channel_id = bucket.channel_id
                       AND latest.identity_summary_id = bucket.identity_summary_id
                     ORDER BY latest.last_observed_at_ms DESC, latest.bucket_start_ms DESC
                     LIMIT 1) AS observed_local_id,
                    (SELECT latest.observed_working_id
                     FROM p25_site_call_identity_bucket latest
                     WHERE latest.radio_system_id = bucket.radio_system_id
                       AND latest.channel_id = bucket.channel_id
                       AND latest.identity_summary_id = bucket.identity_summary_id
                     ORDER BY latest.last_observed_at_ms DESC, latest.bucket_start_ms DESC
                     LIMIT 1) AS observed_working_id,
                    NULL AS frequency_hz, NULL AS timeslot,
                    MIN(bucket.bucket_start_ms) AS first_seen_ms,
                    MAX(bucket.bucket_start_ms) AS last_seen_ms,
                    SUM(bucket.observed_call_count) AS logical_call_count,
                    SUM(bucket.encrypted_observed_call_count) AS encrypted_logical_call_count,
                    SUM(CASE WHEN bucket.identity_role_code = 2
                        THEN bucket.observed_call_count ELSE 0 END) AS source_logical_call_count,
                    SUM(CASE WHEN bucket.identity_role_code = 1
                        THEN bucket.observed_call_count ELSE 0 END) AS target_logical_call_count
                FROM p25_site_call_identity_bucket bucket
                    INDEXED BY idx_p25_site_call_identity_channel_time
                JOIN radio_system_identity_summary summary
                  ON summary.id = bucket.identity_summary_id
                 AND summary.radio_system_id = bucket.radio_system_id
                JOIN radio_system serving ON serving.id=summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                WHERE bucket.radio_system_id = ? AND bucket.channel_id = ?
                  AND summary.identity_kind_code = 2
                GROUP BY summary.id
                """.formatted(IDENTITY_KEY_SQL.formatted("summary"));
            parameters.add(configured.radioSystemId());
            parameters.add(configured.channelId());
        }
        else if(configured.radioSystemId() != null && configured.hasChannelScopedRadioSystem())
        {
            groupedSql = """
                SELECT summary.id AS identity_summary_id, summary.identity_id AS native_id,
                    summary.identity_id AS observed_local_id,
                    NULL AS observed_working_id,
                    summary.p25_subscriber_identity_id,
                    summary.last_talker_alias, summary.last_talker_alias_seen_ms,
                    serving.p25_wacn AS wacn, serving.p25_system_id AS system_id,
                    CASE WHEN summary.home_wacn=serving.p25_wacn AND
                        summary.home_system_id=serving.p25_system_id THEN 1 ELSE 0 END AS home_system_radio,
                    canonical_subscriber.home_wacn AS canonical_wacn,
                    canonical_subscriber.home_system_id AS canonical_system_id,
                    canonical_subscriber.subscriber_id AS canonical_subscriber_id,
                    %s AS identity_key,
                    NULL AS frequency_hz, NULL AS timeslot,
                    MIN(bucket.bucket_start_ms) AS first_seen_ms,
                    MAX(bucket.bucket_start_ms) AS last_seen_ms,
                    SUM(bucket.logical_call_count) AS logical_call_count,
                    SUM(bucket.encrypted_logical_call_count) AS encrypted_logical_call_count,
                    SUM(CASE WHEN bucket.identity_role_code = 2
                        THEN bucket.logical_call_count ELSE 0 END) AS source_logical_call_count,
                    SUM(CASE WHEN bucket.identity_role_code = 1
                        THEN bucket.logical_call_count ELSE 0 END) AS target_logical_call_count
                FROM trunked_logical_call_identity_bucket bucket
                JOIN radio_system_identity_summary summary
                  ON summary.id = bucket.identity_summary_id
                 AND summary.radio_system_id = bucket.radio_system_id
                JOIN radio_system serving ON serving.id=summary.radio_system_id
                LEFT JOIN p25_subscriber_identity canonical_subscriber
                  ON canonical_subscriber.id = summary.p25_subscriber_identity_id
                WHERE bucket.radio_system_id = ? AND summary.identity_kind_code = 2
                GROUP BY summary.id
                """.formatted(IDENTITY_KEY_SQL.formatted("summary"));
            parameters.add(configured.radioSystemId());
        }
        else
        {
            return List.of();
        }

        String aliasJoin = channelAliasJoin(configured, "alias_radio",
            configured.protocolCode() == StatsApiProtocol.P25.databaseCode() ?
                P25_CHANNEL_RADIO_ALIAS_IDENTIFIER_SQL : "grouped.observed_local_id");
        StringBuilder sql = new StringBuilder("WITH grouped AS (").append(groupedSql).append("), presented AS (")
            .append("SELECT grouped.*, ? AS configuration_id, ? AS radio_system_key, ? AS protocol_code, ")
            .append("? AS address_domain_code, ? AS alias_list_name, ? AS alias_list_id, ")
            .append(CHANNEL_ALIAS_PROJECTION).append(" FROM grouped ").append(aliasJoin)
            .append(") SELECT * FROM presented");
        parameters.add(configured.configurationId());
        parameters.add(configured.radioSystemKey());
        parameters.add(configured.protocolCode());
        parameters.add(configured.addressDomainCode());
        parameters.add(configured.aliasListName());
        parameters.add(configured.aliasListId());
        addChannelIdentitySearch(sql, parameters, search, "coalesce(observed_local_id, native_id)", true, true);
        sql.append(" ORDER BY ").append(requestedOrder).append(", native_id ASC LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        rows.forEach(StatsAliasResolver::applySelectedChannelAlias);

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, identityReference(row, IDENTITY_KIND_RADIO,
                textValue(row.get("identity_key"))));
        }

        return rows;
    }

    Map<String,Object> channelQuality(String configurationId, StatsRequest request)
    {
        WebConfiguredEntityRepository.ConfiguredChannel configured = read(connection ->
            mConfiguredEntities.requireChannel(connection, configurationId));
        if(configured.channelKind() != WebConfiguredEntityRepository.ChannelKind.TRUNKED)
        {
            request.text("range");
            request.text("points");
            request.text("include_history");
            return Map.of("channels", List.of());
        }

        return qualityHistory(request, configured);
    }

    Map<String,Object> channelBands(String configurationId, StatsRequest request)
    {
        return trunkedChannelFrequencyBands(configurationId, request);
    }

    Map<String,Object> channelNeighbors(String configurationId, StatsRequest request)
    {
        return trunkedChannelNeighbors(configurationId, request);
    }

    Map<String,Object> channelPatches(String configurationId, StatsRequest request)
    {
        return trunkedChannelPatchGroups(configurationId, request);
    }

    private WebConfiguredEntityRepository.ChannelKind channelKind(String configurationId)
    {
        return read(connection -> mConfiguredEntities.requireChannel(connection, configurationId).channelKind());
    }

    Map<String,Object> conventionalChannelDetail(String configurationId, StatsRequest request)
    {
        return read(connection -> {
            Map<String,Object> response = new LinkedHashMap<>();
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            Map<String,Object> channel = configured.toApiMap();
            channel.put("capabilities", configured.protocol().conventionalChannelCapabilities());
            response.put("channel", channel);
            List<Map<String,Object>> summaries = configured.channelId() == null ? List.of() : queryRows(connection, """
                SELECT %s FROM conventional_activity_summary summary
                WHERE summary.channel_id = ? ORDER BY summary.frequency_hz, summary.timeslot
                LIMIT ? OFFSET ?
                """.formatted(CONVENTIONAL_ACTIVITY_PUBLIC_PROJECTION_SQL),
                configured.channelId(), request.limit() + 1, request.offset());
            boolean hasMore = summaries.size() > request.limit();

            if(hasMore)
            {
                summaries = new ArrayList<>(summaries.subList(0, request.limit()));
            }

            response.put("summaries", summaries);
            response.put("limit", request.limit());
            response.put("offset", request.offset());
            response.put("has_more", hasMore);
            response.put("next_offset", hasMore ? request.offset() + request.limit() : null);
            return response;
        });
    }

    private static List<Map<String,Object>> queryConventionalFrequencySummaries(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, int limit, int offset) throws SQLException
    {
        if(configured.channelId() == null)
        {
            return List.of();
        }

        return queryRows(connection, """
            SELECT %s FROM conventional_activity_summary summary
            WHERE summary.channel_id = ? ORDER BY summary.frequency_hz, summary.timeslot
            LIMIT ? OFFSET ?
            """.formatted(CONVENTIONAL_ACTIVITY_PUBLIC_PROJECTION_SQL), configured.channelId(), limit, offset);
    }

    /**
     * Bounded conventional digital group summaries for exactly one saved channel.
     */
    Map<String,Object> conventionalChannelGroupIdentities(String configurationId, StatsRequest request)
    {
        if(request.text("range") != null)
        {
            throw new StatsApiException(400, "invalid_parameter",
                "range is available only for trunked channel group identities", "range");
        }

        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            List<Map<String,Object>> rows = queryConventionalGroupIdentities(connection, configured, request,
                request.limit() + 1, request.offset());
            return page(rows, request);
        });
    }

    private List<Map<String,Object>> queryConventionalGroupIdentities(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset)
        throws SQLException
    {
        if(configured.channelId() == null || configured.protocol() == StatsApiProtocol.AM ||
            configured.protocol() == StatsApiProtocol.NBFM)
        {
            request.search();
            order(request, CHANNEL_GROUP_IDENTITY_SORT_COLUMNS, "logical_call_count");
            return List.of();
        }

        if(configured.protocol() != StatsApiProtocol.DMR)
        {
            String aliasJoin = channelAliasJoin(configured, "alias_talkgroup",
                "grouped.native_id");
            StringBuilder sql = new StringBuilder("""
                WITH grouped AS (
                    SELECT bucket.channel_id, bucket.identity_id AS native_id,
                        NULL AS observed_local_id,
                        bucket.identity_kind_code AS group_identity_kind_code,
                        NULL AS frequency_hz, NULL AS timeslot, NULL AS last_source_radio_id,
                        min(bucket.bucket_start_ms) AS first_seen_ms,
                        max(bucket.bucket_start_ms) AS last_seen_ms,
                        sum(bucket.call_count) AS logical_call_count,
                        sum(bucket.encrypted_count) AS encrypted_logical_call_count,
                        sum(bucket.recorded_count) AS recorded_logical_call_count,
                        sum(bucket.streamed_count) AS stream_submitted_logical_call_count
                    FROM conventional_call_identity_bucket bucket
                    WHERE bucket.channel_id = ? AND bucket.identity_role_code = ?
                      AND bucket.identity_kind_code IN (1, 3)
                    GROUP BY bucket.channel_id, bucket.identity_kind_code, bucket.identity_id
                ), presented AS (
                    SELECT grouped.*, ? AS configuration_id, ? AS alias_list_name,
                        ? AS alias_list_id,
                """).append(CHANNEL_ALIAS_PROJECTION).append(" FROM grouped ").append(aliasJoin)
                .append(") SELECT * FROM presented");
            List<Object> parameters = new ArrayList<>();
            parameters.add(configured.channelId());
            parameters.add(IDENTITY_ROLE_DESTINATION);
            parameters.add(configured.configurationId());
            parameters.add(configured.aliasListName());
            parameters.add(configured.aliasListId());
            addChannelIdentitySearch(sql, parameters, request.search(), "native_id");
            sql.append(" ORDER BY ")
                .append(order(request, CHANNEL_GROUP_IDENTITY_SORT_COLUMNS, "logical_call_count"))
                .append(", group_identity_kind_code ASC, native_id ASC LIMIT ? OFFSET ?");
            addLimitOffset(parameters, limit, offset);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            rows.forEach(StatsAliasResolver::applySelectedChannelAlias);

            for(Map<String,Object> row: rows)
            {
                row.put("protocol_code", configured.protocolCode());
                row.put("address_domain_code", configured.addressDomainCode());
                WebEntityRef.put(row, WebEntityRef.channel(configured.configurationId()));
                row.put("entity_tab", "groups");
            }

            return rows;
        }

        StringBuilder sql = new StringBuilder("""
                SELECT summary.channel_id, config.configuration_id,
                    list.name AS alias_list_name, config.alias_list_id,
                    summary.frequency_hz, summary.timeslot,
                    summary.talkgroup_id AS native_id,
                    NULL AS observed_local_id,
                    1 AS group_identity_kind_code,
                    summary.first_seen_ms, summary.last_seen_ms,
                    summary.call_count AS logical_call_count,
                    summary.encrypted_count AS encrypted_logical_call_count,
                    summary.last_source_radio_id
                FROM dmr_conventional_talkgroup_summary summary
                JOIN configuration_channel config ON config.configuration_id = ?
                LEFT JOIN alias_list list ON list.id = config.alias_list_id
                WHERE summary.channel_id = ?
                """);
        List<Object> parameters = new ArrayList<>(List.of(configured.configurationId(), configured.channelId()));
        addDmrAliasSearch(sql, parameters, request.search(), "alias_talkgroup", "summary.talkgroup_id");
        sql.append(" ORDER BY ")
            .append(order(request, DMR_CONVENTIONAL_GROUP_IDENTITY_SORT_COLUMNS, "logical_call_count"))
            .append(", summary.last_seen_ms DESC, summary.frequency_hz ASC, summary.timeslot ASC, ")
            .append("summary.talkgroup_id ASC LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        mAliasResolver.enrichDmrTalkgroups(connection, rows, "native_id", "alias_");
        mAliasResolver.enrichDmrRadios(connection, rows, "last_source_radio_id", "last_source_alias_");

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, WebEntityRef.channel(configured.configurationId()));
            row.put("entity_tab", "groups");
        }

        return rows;
    }

    /**
     * Bounded conventional digital radio summaries for exactly one saved channel.
     */
    Map<String,Object> conventionalChannelRadios(String configurationId, StatsRequest request)
    {
        return read(connection -> {
            WebConfiguredEntityRepository.ConfiguredChannel configured =
                mConfiguredEntities.requireChannel(connection, configurationId);
            List<Map<String,Object>> rows = queryConventionalRadios(connection, configured, request,
                request.limit() + 1, request.offset());
            return page(rows, request);
        });
    }

    private List<Map<String,Object>> queryConventionalRadios(Connection connection,
        WebConfiguredEntityRepository.ConfiguredChannel configured, StatsRequest request, int limit, int offset)
        throws SQLException
    {
        if(configured.channelId() == null || configured.protocol() == StatsApiProtocol.AM ||
            configured.protocol() == StatsApiProtocol.NBFM)
        {
            request.search();
            order(request, CHANNEL_RADIO_SORT_COLUMNS, "logical_call_count");
            return List.of();
        }

        if(configured.protocol() != StatsApiProtocol.DMR)
        {
            String aliasJoin = channelAliasJoin(configured, "alias_radio", "grouped.native_id");
            StringBuilder sql = new StringBuilder("""
                WITH grouped AS (
                    SELECT bucket.channel_id, bucket.identity_id AS native_id,
                        NULL AS observed_local_id,
                        NULL AS frequency_hz, NULL AS timeslot,
                        min(bucket.bucket_start_ms) AS first_seen_ms,
                        max(bucket.bucket_start_ms) AS last_seen_ms,
                        sum(bucket.call_count) AS logical_call_count,
                        sum(bucket.encrypted_count) AS encrypted_logical_call_count,
                        sum(CASE WHEN bucket.identity_role_code = 2
                            THEN bucket.call_count ELSE 0 END) AS source_logical_call_count,
                        sum(CASE WHEN bucket.identity_role_code = 1
                            THEN bucket.call_count ELSE 0 END) AS target_logical_call_count,
                        sum(bucket.recorded_count) AS recorded_logical_call_count,
                        sum(bucket.streamed_count) AS stream_submitted_logical_call_count
                    FROM conventional_call_identity_bucket bucket
                    WHERE bucket.channel_id = ? AND bucket.identity_kind_code = 2
                    GROUP BY bucket.channel_id, bucket.identity_id
                ), presented AS (
                    SELECT grouped.*, ? AS configuration_id, ? AS protocol_code,
                        ? AS alias_list_name, ? AS alias_list_id,
                """).append(CHANNEL_ALIAS_PROJECTION).append(" FROM grouped ").append(aliasJoin)
                .append(") SELECT * FROM presented");
            List<Object> parameters = new ArrayList<>();
            parameters.add(configured.channelId());
            parameters.add(configured.configurationId());
            parameters.add(configured.protocolCode());
            parameters.add(configured.aliasListName());
            parameters.add(configured.aliasListId());
            addChannelIdentitySearch(sql, parameters, request.search(), "native_id");
            sql.append(" ORDER BY ").append(order(request, CHANNEL_RADIO_SORT_COLUMNS, "logical_call_count"))
                .append(", native_id ASC LIMIT ? OFFSET ?");
            addLimitOffset(parameters, limit, offset);
            List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
            rows.forEach(StatsAliasResolver::applySelectedChannelAlias);

            for(Map<String,Object> row: rows)
            {
                WebEntityRef.put(row, WebEntityRef.channel(configured.configurationId()));
                row.put("entity_tab", "radios");
            }

            return rows;
        }

        StringBuilder sql = new StringBuilder("""
                SELECT summary.channel_id, config.configuration_id,
                    list.name AS alias_list_name, config.alias_list_id,
                    summary.frequency_hz, summary.timeslot, summary.radio_id AS native_id,
                    NULL AS observed_local_id,
                    summary.first_seen_ms, summary.last_seen_ms,
                    summary.call_count AS logical_call_count,
                    summary.source_call_count AS source_logical_call_count,
                    summary.target_call_count AS target_logical_call_count,
                    summary.group_call_count AS group_logical_call_count,
                    summary.private_call_count AS private_logical_call_count,
                    summary.encrypted_count AS encrypted_logical_call_count,
                    summary.last_talkgroup_id,
                    summary.last_peer_radio_id
                FROM dmr_conventional_radio_summary summary
                JOIN configuration_channel config ON config.configuration_id = ?
                LEFT JOIN alias_list list ON list.id = config.alias_list_id
                WHERE summary.channel_id = ?
                """);
        List<Object> parameters = new ArrayList<>(List.of(configured.configurationId(), configured.channelId()));
        addDmrAliasSearch(sql, parameters, request.search(), "alias_radio", "summary.radio_id");
        sql.append(" ORDER BY ")
            .append(order(request, DMR_CONVENTIONAL_RADIO_SORT_COLUMNS, "logical_call_count"))
            .append(", summary.last_seen_ms DESC, summary.frequency_hz ASC, summary.timeslot ASC, ")
            .append("summary.radio_id ASC LIMIT ? OFFSET ?");
        addLimitOffset(parameters, limit, offset);
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());
        mAliasResolver.enrichDmrRadios(connection, rows, "native_id", "alias_");
        mAliasResolver.enrichDmrTalkgroups(connection, rows, "last_talkgroup_id", "last_talkgroup_alias_");
        mAliasResolver.enrichDmrRadios(connection, rows, "last_peer_radio_id", "last_peer_alias_");

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, WebEntityRef.channel(configured.configurationId()));
            row.put("entity_tab", "radios");
        }

        return rows;
    }

    /** One bounded directory row per learned radio system. */
    static String radioSystemSummarySelect()
    {
        return """
            SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                system.protocol_code, system.address_domain_code AS address_domain_code,
                CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                    WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                system.p25_wacn AS wacn,
                CASE system.protocol_code WHEN 1 THEN system.p25_system_id
                    WHEN 4 THEN system.nxdn_system_id END AS system_id,
                system.dmr_network_id AS network_id,
                system.dmr_model_code, system.nxdn_location_category_code,
                CASE WHEN system.dmr_model_code IS NOT NULL THEN 'TIER_III'
                    WHEN system.nxdn_location_category_code IS NOT NULL THEN 'TYPE_C' END AS variant,
                %s AS system_name,
                system.first_seen_ms, system.last_seen_ms,
                CASE WHEN EXISTS (
                    SELECT 1 FROM receiver_channel channel WHERE channel.radio_system_id = system.id
                ) THEN 'CURRENT' ELSE 'HISTORICAL' END AS assignment_state,
                (SELECT COUNT(*) FROM receiver_channel channel
                    WHERE channel.radio_system_id = system.id) AS channels,
                (SELECT COUNT(*) FROM radio_system_identity_summary identity
                    WHERE identity.radio_system_id = system.id
                      AND identity.identity_kind_code IN (1, 3)) AS group_identities,
                (SELECT COUNT(*) FROM radio_system_identity_summary identity
                    WHERE identity.radio_system_id = system.id
                      AND identity.identity_kind_code = 1) AS talkgroups,
                (SELECT COUNT(*) FROM radio_system_identity_summary identity
                    WHERE identity.radio_system_id = system.id
                      AND identity.identity_kind_code = 3) AS patch_groups,
                (SELECT COUNT(*) FROM radio_system_identity_summary identity
                    WHERE identity.radio_system_id = system.id
                      AND identity.identity_kind_code = 2) AS radios,
                (SELECT COUNT(*) FROM trunked_radio_affiliation affiliation
                    WHERE affiliation.radio_system_id = system.id) AS affiliated_radios,
                (SELECT group_concat(channel_display_name, ', ') FROM (
                    SELECT DISTINCT coalesce(nullif(trim(config.name), ''),
                                             nullif(trim(config.site_name), '')) AS channel_display_name
                    FROM configuration_channel config
                    LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                    WHERE (channel.radio_system_id = system.id OR
                           config.configuration_id = system.configuration_id)
                    ORDER BY lower(channel_display_name), channel_display_name
                    LIMIT 8)) AS channel_names,
                (SELECT count(DISTINCT coalesce(nullif(trim(config.name), ''),
                                                nullif(trim(config.site_name), '')))
                 FROM configuration_channel config
                 LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
                 WHERE channel.radio_system_id = system.id OR
                       config.configuration_id = system.configuration_id) AS channel_name_count,
                CASE WHEN (SELECT count(DISTINCT coalesce(nullif(trim(config.name), ''),
                                                          nullif(trim(config.site_name), '')))
                           FROM configuration_channel config
                           LEFT JOIN receiver_channel channel
                             ON channel.configuration_id = config.configuration_id
                           WHERE channel.radio_system_id = system.id OR
                                 config.configuration_id = system.configuration_id) > 8
                    THEN 1 ELSE 0 END AS channel_names_truncated
            FROM radio_system system
            """.formatted(StatsSystemNameResolver.displayNameSql("system"));
    }

    private static Map<String,Object> requireRadioSystem(Connection connection, String systemKey) throws SQLException
    {
        return first(queryRows(connection, "WITH radio_systems AS (" + radioSystemSummarySelect() +
            ") SELECT * FROM radio_systems WHERE radio_system_key = ?", systemKey), "Radio system not found");
    }

    private static Map<String,Object> requireP25RadioSystem(Connection connection, String systemKey)
        throws SQLException
    {
        Map<String,Object> system = requireRadioSystem(connection, systemKey);
        if(number(system.get("protocol_code")) != StatsApiProtocol.P25.databaseCode())
        {
            throw new StatsApiException(404, "ISSI data is available only for P25 radio systems");
        }
        return system;
    }

    private static void attachRadioSystemAliasLists(Connection connection, List<Map<String,Object>> systems)
        throws SQLException
    {
        if(systems.isEmpty())
        {
            return;
        }

        String placeholders = String.join(",", java.util.Collections.nCopies(systems.size(), "?"));
        List<Object> ids = systems.stream().map(system -> system.get("radio_system_id"))
            .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        ids.addAll(new ArrayList<>(ids));
        List<Map<String,Object>> assignments = queryRows(connection, """
            SELECT assignment.radio_system_id, assignment.id, assignment.name
            FROM (
                SELECT channel.radio_system_id, list.id, list.name
                FROM receiver_channel channel
                JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                JOIN alias_list list ON list.id = config.alias_list_id
                WHERE channel.radio_system_id IN (%1$s)
                UNION
                SELECT system.id AS radio_system_id, list.id, list.name
                FROM radio_system system
                JOIN configuration_channel config ON config.configuration_id = system.configuration_id
                JOIN alias_list list ON list.id = config.alias_list_id
                WHERE system.id IN (%1$s)
            ) assignment
            ORDER BY assignment.radio_system_id, lower(assignment.name), assignment.id
            """.formatted(placeholders), ids.toArray());
        Map<Long,List<Map<String,Object>>> bySystem = new LinkedHashMap<>();

        for(Map<String,Object> assignment: assignments)
        {
            long radioSystemId = number(assignment.remove("radio_system_id"));
            bySystem.computeIfAbsent(radioSystemId, ignored -> new ArrayList<>()).add(assignment);
        }

        for(Map<String,Object> system: systems)
        {
            List<Map<String,Object>> aliasLists = List.copyOf(bySystem.getOrDefault(
                number(system.get("radio_system_id")), List.of()));
            system.put("alias_lists", aliasLists);
            system.put("alias_list_count", aliasLists.size());
        }
    }

    private static List<Map<String,Object>> queryRadioSystemChannels(Connection connection, long radioSystemId, StatsRequest request)
        throws SQLException
    {
        StringBuilder sql = new StringBuilder("""
            SELECT system.id AS radio_system_id, system.system_key AS radio_system_key,
                system.protocol_code, system.address_domain_code AS address_domain_code,
                CASE system.protocol_code WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR'
                    WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                config.channel_kind, config.configuration_id,
                %s,
                trunked.observed_system_id AS site_system_id,
                trunked.observed_network_id AS site_network_id,
                nullif(trim(config.system_name), '') AS system_name,
                nullif(trim(config.site_name), '') AS site_name,
                nullif(trim(config.name), '') AS name,
                alias_list.name AS alias_list_name, config.alias_list_id, config.decoder_type AS decoder,
                CASE WHEN system.protocol_code = 1 THEN p25.nac END AS nac,
                CASE WHEN system.protocol_code = 1 THEN p25.rfss END AS rfss,
                CASE WHEN system.protocol_code = 1 THEN p25.site
                    ELSE trunked.observed_site_id END AS site_id,
                CASE WHEN system.protocol_code IN (3, 4) THEN trunked.observed_ran END AS ran,
                CASE WHEN system.protocol_code IN (3, 4) THEN trunked.variant_code END AS site_variant_code,
                CASE WHEN system.protocol_code = 3 THEN trunked.observed_model_code END AS site_model_code,
                CASE WHEN system.protocol_code = 4 THEN trunked.observed_location_category_code END
                    AS site_location_category_code,
                coalesce(p25.primary_frequency_hz, trunked.primary_frequency_hz,
                    config.primary_frequency_hz) AS primary_frequency_hz,
                coalesce(p25.current_control_hz, trunked.current_control_hz) AS current_control_hz,
                coalesce(p25.first_seen_ms, trunked.first_seen_ms, receiver_channel.first_seen_ms) AS first_seen_ms,
                coalesce(p25.last_seen_ms, trunked.last_seen_ms, receiver_channel.last_seen_ms) AS last_seen_ms,
                coalesce(p25.observation_count, trunked.observation_count, 0) AS observation_count,
                CASE WHEN system.protocol_code = 1 THEN
                    (SELECT COUNT(DISTINCT CASE WHEN channel.downlink_hz > 0
                        THEN 'f:' || channel.downlink_hz ELSE 'k:' || channel.channel_key END)
                     FROM p25_site_channel_summary channel WHERE channel.channel_id = receiver_channel.id)
                ELSE (SELECT COUNT(*) FROM trunked_site_channel_summary channel
                      WHERE channel.channel_id = receiver_channel.id) END AS learned_channels,
                CASE WHEN system.protocol_code = 1 THEN
                    (SELECT COUNT(*) FROM p25_site_neighbor neighbor
                     WHERE neighbor.channel_id = receiver_channel.id)
                ELSE (SELECT COUNT(*) FROM trunked_site_neighbor_summary neighbor
                      WHERE neighbor.channel_id = receiver_channel.id) END AS neighbors,
                CASE WHEN system.protocol_code = 1 THEN
                    (SELECT COUNT(*) FROM p25_site_frequency_band band
                     WHERE band.channel_id = receiver_channel.id) ELSE 0 END AS bands,
                CASE WHEN system.protocol_code = 1 THEN
                    (SELECT COUNT(*) FROM p25_site_patch_group patch
                     WHERE patch.channel_id = receiver_channel.id) ELSE 0 END AS patches
            FROM receiver_channel
            JOIN configuration_channel config ON config.configuration_id = receiver_channel.configuration_id
            JOIN radio_system system ON system.id = receiver_channel.radio_system_id
            LEFT JOIN alias_list ON alias_list.id = config.alias_list_id
            LEFT JOIN p25_site_snapshot p25
                ON system.protocol_code = 1 AND p25.channel_id = receiver_channel.id
            LEFT JOIN trunked_site_snapshot trunked
                ON system.protocol_code IN (3, 4) AND trunked.channel_id = receiver_channel.id
                    AND trunked.protocol_code = system.protocol_code
            WHERE receiver_channel.radio_system_id = ?
            """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL));
        List<Object> parameters = new ArrayList<>(List.of(radioSystemId));

        if(request.search() != null)
        {
            sql.append(" AND lower(config.configuration_id || ' ' || coalesce(config.name, '') || ' ' || " +
                "coalesce(config.site_name, '') || ' ' || coalesce(" +
                StatsSystemNameResolver.displayNameSql("system") + ",'')) LIKE ?");
            parameters.add(like(request.search()));
        }

        sql.append(" ORDER BY ").append(order(request, RADIO_SYSTEM_CHANNEL_SORT_COLUMNS, "last_seen"))
            .append(", config.configuration_id LIMIT ? OFFSET ?");
        parameters.add(request.limit() + 1);
        parameters.add(request.offset());
        List<Map<String,Object>> rows = queryRows(connection, sql.toString(), parameters.toArray());

        for(Map<String,Object> row: rows)
        {
            WebEntityRef.put(row, WebEntityRef.channel(String.valueOf(row.get("configuration_id"))));
        }

        return rows;
    }

    private static String trunkedChannelSelect()
    {
        return """
            SELECT site.channel_id, channel.configuration_id,
                system.id AS radio_system_id, system.system_key AS radio_system_key,
                system.protocol_code, system.address_domain_code AS address_domain_code,
                'P25' AS protocol,
                config.system_name AS system_name, nullif(trim(config.site_name), '') AS site_name,
                nullif(trim(config.name), '') AS name,
                CASE upper(json_extract(config.config_json, '$.decodeConfiguration.modulation'))
                    WHEN 'CQPSK' THEN 'CQPSK'
                    WHEN 'C4FM' THEN 'C4FM'
                    WHEN 'AUTO' THEN 'C4FM'
                    ELSE NULL END AS p25_decoder_mode,
                alias_list.name AS alias_list_name, config.alias_list_id,
                config.decoder_type AS decoder, system.p25_wacn AS wacn,
                system.p25_system_id AS system_id,
                site.nac, site.rfss, site.site AS site_id,
                site.lra, site.active_rfss_network_connection, site.mfid, site.broadcast_clock_ms,
                site.micro_slots, site.data_service,
                site.data_access, site.wuid_lease_minutes, site.registration_service, site.tdma,
                site.voice_service,
                site.primary_frequency_hz, site.current_control_hz, site.first_seen_ms, site.last_seen_ms,
                site.observation_count,
                (SELECT COUNT(DISTINCT CASE WHEN channel.downlink_hz > 0
                    THEN 'f:' || channel.downlink_hz ELSE 'k:' || channel.channel_key END)
                    FROM p25_site_channel_summary channel WHERE channel.channel_id = site.channel_id) AS frequencies,
                (SELECT COUNT(*) FROM p25_site_neighbor neighbor
                    WHERE neighbor.channel_id = site.channel_id) AS neighbors,
                (SELECT COUNT(*) FROM p25_site_frequency_band band
                    WHERE band.channel_id = site.channel_id) AS bands,
                (SELECT COUNT(*) FROM p25_site_patch_group patch
                    WHERE patch.channel_id = site.channel_id) AS patches
            FROM p25_site_snapshot site
            JOIN receiver_channel channel ON channel.id = site.channel_id
            JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
            LEFT JOIN alias_list ON alias_list.id = config.alias_list_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            """;
    }

    /**
     * Normalizes the identity fields needed by protocol-neutral control-channel quality views. Quality is owned by
     * the saved receiver channel, and this projection selects the newest retained observation for that channel.
     */
    private static String qualityChannelSelect()
    {
        return qualityChannelSelect("configuration_channel");
    }

    /** Selects an internal owner view before ordering/limiting; retained drilldowns keep their historical default. */
    private static String qualityChannelSelect(String channelOwnerView)
    {
        return """
            SELECT channel.id AS channel_id, config.configuration_id, config.channel_kind,
                p25.nac, p25.rfss,
                coalesce(p25.current_control_hz, trunked.current_control_hz) AS current_control_hz,
                coalesce(p25.last_seen_ms, trunked.last_seen_ms, channel.last_seen_ms) AS site_last_seen_ms,
                %s,
                trunked.observed_system_id AS site_system_id,
                trunked.observed_network_id AS site_network_id,
                trunked.variant_code AS site_variant_code,
                CASE WHEN system.protocol_code = 3 THEN trunked.observed_model_code END AS site_model_code,
                CASE WHEN system.protocol_code = 4 THEN trunked.observed_location_category_code END
                    AS site_location_category_code,
                coalesce(system.protocol_code, trunked.protocol_code) AS protocol_code,
                CASE coalesce(system.protocol_code, trunked.protocol_code)
                    WHEN 1 THEN 'P25' WHEN 3 THEN 'DMR' WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                config.system_name AS system_name,
                nullif(trim(config.site_name), '') AS site_name,
                nullif(trim(config.name), '') AS name,
                CASE WHEN system.protocol_code = 1 THEN p25.site ELSE trunked.observed_site_id END AS site_id,
                trunked.observed_ran AS ran,
                system.address_domain_code,
                system.id AS radio_system_id, system.system_key AS radio_system_key
            FROM %s config
            LEFT JOIN receiver_channel channel ON channel.configuration_id = config.configuration_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            LEFT JOIN p25_site_snapshot p25 ON p25.channel_id = channel.id
            LEFT JOIN trunked_site_snapshot trunked ON trunked.channel_id = channel.id
            """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL, channelOwnerView);
    }

    private static String trunkedSiteSelect()
    {
        return """
            SELECT site.channel_id, channel.configuration_id,
                system.id AS radio_system_id, system.system_key AS radio_system_key,
                site.protocol_code,
                CASE site.protocol_code WHEN 3 THEN 'DMR' WHEN 4 THEN 'NXDN' ELSE 'Unknown' END AS protocol,
                %s,
                site.variant_code AS site_variant_code, system.address_domain_code,
                site.observed_location_category_code AS site_location_category_code,
                config.system_name AS system_name, nullif(trim(config.site_name), '') AS site_name,
                nullif(trim(config.name), '') AS name,
                alias_list.name AS alias_list_name, config.alias_list_id,
                config.decoder_type AS decoder,
                site.observed_network_id AS site_network_id,
                site.observed_system_id AS site_system_id, site.observed_site_id AS site_id,
                site.observed_ran AS ran,
                site.observed_model_code AS site_model_code, site.brand_code, site.mode_code, site.channel_type_code,
                site.color_code_ts1, site.color_code_ts2, site.current_repeater, site.service_flags,
                site.failure_code, site.primary_frequency_hz, site.current_control_hz,
                site.first_seen_ms, site.last_seen_ms, site.observation_count,
                (SELECT COUNT(*) FROM trunked_site_channel_summary channel
                    WHERE channel.channel_id = site.channel_id) AS frequencies,
                (SELECT COUNT(*) FROM trunked_site_neighbor_summary neighbor
                    WHERE neighbor.channel_id = site.channel_id) AS neighbors,
                0 AS bands, 0 AS patches
            FROM trunked_site_snapshot site
            JOIN receiver_channel channel ON channel.id = site.channel_id
            JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
            LEFT JOIN alias_list ON alias_list.id = config.alias_list_id
            LEFT JOIN radio_system system ON system.id = channel.radio_system_id
            """.formatted(RADIO_SYSTEM_IDENTITY_PROJECTION_SQL);
    }

    static String mfidDisplay(int value)
    {
        int normalized = value & 0xFF;
        Vendor vendor = Vendor.fromValue(normalized);
        String hex = String.format("0x%02X", normalized);

        if(vendor == Vendor.VUNK || vendor.name().matches("V\\d+"))
        {
            return hex;
        }

        String description = vendor.getDescription().trim().toLowerCase();
        String name = description.isEmpty() ? null : Character.toUpperCase(description.charAt(0)) +
            description.substring(1);
        return name != null ? name + " (" + hex + ")" : hex;
    }

    private List<Map<String,Object>> loggerStatus(Connection connection) throws SQLException
    {
        // This response is browser-visible.  Keep it to the one numeric value the UI uses so diagnostic exception
        // text such as last_write_error cannot expose local paths or SQL details.
        return queryRows(connection, """
            SELECT key, CAST(value AS INTEGER) AS value, updated_at_ms
            FROM statistics_status
            WHERE key = 'last_successful_write_ms'
            """);
    }

    /**
     * Ranks identities observed in the compact hourly call buckets. Identity roles and kinds are deliberately
     * normalized here so the dashboard never has to infer a protocol-specific meaning from an integer ID.
     */
    private List<Map<String,Object>> topCallIdentities(Connection connection, int identityRole,
                                                       long fromTimestamp, long toTimestamp) throws SQLException
    {
        return topCallIdentities(connection, identityRole, fromTimestamp, toTimestamp,
            DASHBOARD_IDENTITY_LIMIT);
    }

    private List<Map<String,Object>> topCallIdentities(Connection connection, int identityRole,
                                                       long fromTimestamp, long toTimestamp, int limit)
        throws SQLException
    {
        List<Map<String,Object>> rows = callIdentityRows(connection, identityRole, fromTimestamp, toTimestamp, limit);
        enrichCallIdentities(connection, rows, identityRole);
        return rows;
    }

    /** Numeric candidate ranking is independent of Alias presentation, which callers can defer until paging. */
    private static List<Map<String,Object>> callIdentityRows(Connection connection, int identityRole,
                                                            long fromTimestamp, long toTimestamp, int limit)
        throws SQLException
    {
        if(identityRole != IDENTITY_ROLE_DESTINATION && identityRole != IDENTITY_ROLE_SOURCE)
        {
            throw new IllegalArgumentException("Unsupported call identity role");
        }

        return queryRows(connection, DASHBOARD_IDENTITY_ACTIVITY_SQL,
            fromTimestamp, toTimestamp, identityRole,
            fromTimestamp, toTimestamp, identityRole, limit);
    }

    private void enrichCallIdentities(Connection connection, List<Map<String,Object>> rows, int identityRole)
        throws SQLException
    {
        List<Map<String,Object>> trunkedTalkgroups = new ArrayList<>();
        List<Map<String,Object>> trunkedRadios = new ArrayList<>();
        List<Map<String,Object>> p25ConventionalTalkgroups = new ArrayList<>();
        List<Map<String,Object>> p25ConventionalRadios = new ArrayList<>();
        List<Map<String,Object>> dmrConventionalTalkgroups = new ArrayList<>();
        List<Map<String,Object>> dmrConventionalRadios = new ArrayList<>();
        List<Map<String,Object>> nxdnConventionalTalkgroups = new ArrayList<>();
        List<Map<String,Object>> nxdnConventionalRadios = new ArrayList<>();

        for(Map<String,Object> row: rows)
        {
            int protocolCode = (int)number(row.get("protocol_code"));
            int identityKind = (int)number(row.get("identity_kind_code"));
            boolean trunked = "TRUNKED".equals(row.get("channel_kind"));

            if(trunked && (protocolCode == 1 || protocolCode == 3 || protocolCode == 4))
            {
                if(identityKind == IDENTITY_KIND_TALKGROUP || identityKind == IDENTITY_KIND_PATCH_GROUP)
                {
                    trunkedTalkgroups.add(row);
                }
                else if(identityKind == IDENTITY_KIND_RADIO)
                {
                    trunkedRadios.add(row);
                }
            }
            else if(protocolCode == 1 && (identityKind == IDENTITY_KIND_TALKGROUP ||
                identityKind == IDENTITY_KIND_PATCH_GROUP))
            {
                p25ConventionalTalkgroups.add(row);
            }
            else if(protocolCode == 1 && identityKind == IDENTITY_KIND_RADIO)
            {
                p25ConventionalRadios.add(row);
            }
            else if(protocolCode == 3 && (identityKind == IDENTITY_KIND_TALKGROUP ||
                identityKind == IDENTITY_KIND_PATCH_GROUP))
            {
                dmrConventionalTalkgroups.add(row);
            }
            else if(protocolCode == 3 && identityKind == IDENTITY_KIND_RADIO)
            {
                dmrConventionalRadios.add(row);
            }
            else if(protocolCode == 4 && (identityKind == IDENTITY_KIND_TALKGROUP ||
                identityKind == IDENTITY_KIND_PATCH_GROUP))
            {
                nxdnConventionalTalkgroups.add(row);
            }
            else if(protocolCode == 4 && identityKind == IDENTITY_KIND_RADIO)
            {
                nxdnConventionalRadios.add(row);
            }
        }

        enrichRadioSystemGroupIdentities(connection, trunkedTalkgroups, "native_id", "alias_");
        enrichRadioSystemRadios(connection, trunkedRadios, "native_id", "alias_");
        mAliasResolver.enrichP25ConventionalTalkgroups(connection, p25ConventionalTalkgroups,
            "native_id", "alias_");
        mAliasResolver.enrichP25ConventionalRadios(connection, p25ConventionalRadios,
            "native_id", "alias_");
        mAliasResolver.enrichDmrTalkgroups(connection, dmrConventionalTalkgroups, "native_id", "alias_");
        mAliasResolver.enrichDmrRadios(connection, dmrConventionalRadios, "native_id", "alias_");
        mAliasResolver.enrichNxdnTalkgroups(connection, nxdnConventionalTalkgroups, "native_id", "alias_");
        mAliasResolver.enrichNxdnRadios(connection, nxdnConventionalRadios, "native_id", "alias_");

        for(Map<String,Object> row: rows)
        {
            int protocolCode = (int)number(row.get("protocol_code"));
            int identityKind = (int)number(row.get("identity_kind_code"));
            boolean trunked = "TRUNKED".equals(row.get("channel_kind"));
            boolean conventionalDigital = !trunked && (protocolCode == 1 || protocolCode == 3 || protocolCode == 4);
            boolean hasRadioSystem = trunked && row.get("radio_system_key") instanceof String token && !token.isBlank();

            row.put("identity_role_code", identityRole);
            row.put("identity_role", identityRole == IDENTITY_ROLE_DESTINATION ? "Destination" : "Source");

            if(hasRadioSystem)
            {
                WebEntityRef.put(row, identityReference(row, identityKind,
                    textValue(row.get("identity_key"))));
            }
            else if(conventionalDigital && (identityKind == IDENTITY_KIND_TALKGROUP ||
                identityKind == IDENTITY_KIND_RADIO) &&
                row.get("configuration_id") instanceof String configurationId && !configurationId.isBlank())
            {
                WebEntityRef.put(row, WebEntityRef.channel(configurationId));
                row.put("entity_tab", identityKind == IDENTITY_KIND_RADIO ? "radios" : "groups");
            }
        }
    }

    /**
     * Returns the newest saved channels across both topologies, including channels with no retained observations.
     */
    /**
     * Ranks all call-producing saved receiver channels using the existing compact hourly buckets. The query is bounded to
     * 24 hours and uses the time-leading trunked and conventional bucket indexes; detailed event history is never
     * consulted.
     */
    private static Map<String,Object> sourceActivity24Hours(Connection connection) throws SQLException
    {
        long currentHour = Math.floorDiv(System.currentTimeMillis(), HOUR_MILLISECONDS) * HOUR_MILLISECONDS;
        long firstHour = currentHour - (DASHBOARD_HOURS - 1L) * HOUR_MILLISECONDS;
        long nextHour = currentHour + HOUR_MILLISECONDS;
        List<Map<String,Object>> rows = queryRows(connection, DASHBOARD_SOURCE_ACTIVITY_SQL + " LIMIT ?",
            firstHour, nextHour, DASHBOARD_SOURCE_LIMIT + 1);
        boolean hasMore = rows.size() > DASHBOARD_SOURCE_LIMIT;

        if(hasMore)
        {
            rows = new ArrayList<>(rows.subList(0, DASHBOARD_SOURCE_LIMIT));
        }

        for(Map<String,Object> row: rows)
        {
            if(row.get("configuration_id") instanceof String configurationId && !configurationId.isBlank())
            {
                WebEntityRef.put(row, WebEntityRef.channel(configurationId));
            }
        }

        Map<String,Object> result = new LinkedHashMap<>();
        result.put("from_ms", firstHour);
        result.put("to_ms", System.currentTimeMillis());
        result.put("rows", rows);
        result.put("limit", DASHBOARD_SOURCE_LIMIT);
        result.put("has_more", hasMore);
        return result;
    }

    /**
     * Builds a flat, protocol-neutral call series. P25 phase 1 and phase 2 share the P25 protocol row while channel
     * topology remains an independent dimension. A collected source is zero-filled for every hour; an unsupported
     * source uses null values and explicit NOT_COLLECTED coverage so it can never be mistaken for a quiet receiver.
     */
    private static Map<String,Object> callActivity(Connection connection) throws SQLException
    {
        long now = System.currentTimeMillis();
        long currentHour = Math.floorDiv(now, HOUR_MILLISECONDS) * HOUR_MILLISECONDS;
        long firstHour = currentHour - (DASHBOARD_HOURS - 1L) * HOUR_MILLISECONDS;
        long nextHour = currentHour + HOUR_MILLISECONDS;
        long trunkedLogicalMetricStart = trunkedLogicalCallMetricsStartedAt(connection);
        long conventionalMetricStart = conventionalCallOutputMetricsStartedAt(connection);
        List<Map<String,Object>> stored = queryRows(connection, DASHBOARD_CALL_ACTIVITY_SQL,
            firstHour, nextHour, firstHour, nextHour);
        Map<String,Map<Long,Map<String,Object>>> storedByGroupAndTime = new LinkedHashMap<>();

        for(Map<String,Object> row: stored)
        {
            if(row.get("time_ms") instanceof Number timestamp &&
                row.get("protocol_code") instanceof Number protocolCode &&
                row.get("channel_kind") instanceof String channelKind)
            {
                String key = callActivityKey(protocolCode.intValue(), channelKind);
                storedByGroupAndTime.computeIfAbsent(key, ignored -> new LinkedHashMap<>())
                    .put(timestamp.longValue(), row);
            }
        }

        Map<String,Object> totals = new LinkedHashMap<>();

        for(String field: CALL_ACTIVITY_FIELDS)
        {
            totals.put(field, 0L);
        }

        List<Map<String,Object>> breakdown = new ArrayList<>(CALL_ACTIVITY_GROUPS.size());
        List<Map<String,Object>> series = new ArrayList<>(DASHBOARD_HOURS * CALL_ACTIVITY_GROUPS.size());

        for(CallActivityGroup group: CALL_ACTIVITY_GROUPS)
        {
            Map<String,Object> coverage = callActivityCoverage(group, trunkedLogicalMetricStart,
                conventionalMetricStart, firstHour, now);
            Map<String,Object> groupTotals = new LinkedHashMap<>();

            for(String field: CALL_ACTIVITY_FIELDS)
            {
                groupTotals.put(field, "NOT_COLLECTED".equals(coverage.get(field)) ? null : 0L);
            }

            Map<Long,Map<String,Object>> storedByTime =
                storedByGroupAndTime.getOrDefault(group.key(), Map.of());

            for(long timestamp = firstHour; timestamp <= currentHour; timestamp += HOUR_MILLISECONDS)
            {
                Map<String,Object> storedRow = storedByTime.get(timestamp);
                Map<String,Object> point = new LinkedHashMap<>();
                point.put("time_ms", timestamp);
                point.put("protocol_code", group.protocolCode());
                point.put("protocol", group.protocol());
                point.put("channel_kind", group.channelKind());

                for(String field: CALL_ACTIVITY_FIELDS)
                {
                    String fieldCoverage = String.valueOf(coverage.get(field));
                    long metricStart = callActivityMetricStartedAt(group, field, trunkedLogicalMetricStart,
                        conventionalMetricStart);
                    boolean beforeMetricCollection = metricStart > 0 &&
                        timestamp + HOUR_MILLISECONDS <= metricStart;
                    Object value;

                    if("NOT_COLLECTED".equals(fieldCoverage) || beforeMetricCollection)
                    {
                        value = null;
                    }
                    else
                    {
                        value = storedRow != null ? number(storedRow.get(field)) : 0L;
                        groupTotals.compute(field,
                            (key, total) -> ((Number)total).longValue() + ((Number)value).longValue());
                        totals.compute(field,
                            (key, total) -> ((Number)total).longValue() + ((Number)value).longValue());
                    }

                    point.put(field, value);
                }

                series.add(point);
            }

            Map<String,Object> groupRow = new LinkedHashMap<>();
            groupRow.put("protocol_code", group.protocolCode());
            groupRow.put("protocol", group.protocol());
            groupRow.put("channel_kind", group.channelKind());
            groupRow.put("coverage", coverage);
            groupRow.put("totals", groupTotals);
            breakdown.add(groupRow);
        }

        List<Map<String,Object>> coverage = new ArrayList<>(breakdown.size());

        for(Map<String,Object> group: breakdown)
        {
            Map<String,Object> groupCoverage = mapValue(group, "coverage");
            Map<String,Object> coverageRow = new LinkedHashMap<>();
            coverageRow.put("protocol_code", group.get("protocol_code"));
            coverageRow.put("protocol", group.get("protocol"));
            coverageRow.put("channel_kind", group.get("channel_kind"));
            coverageRow.putAll(groupCoverage);
            boolean noneCollected = CALL_ACTIVITY_FIELDS.stream()
                .allMatch(field -> "NOT_COLLECTED".equals(groupCoverage.get(field)));
            boolean fullyCollected = CALL_ACTIVITY_FIELDS.stream()
                .allMatch(field -> "COLLECTED".equals(groupCoverage.get(field)));
            coverageRow.put("status", fullyCollected ? "COLLECTED" :
                noneCollected ? "NOT_COLLECTED" : "PARTIAL");
            coverage.add(coverageRow);
        }

        Map<String,Object> metricCoverage = new LinkedHashMap<>();

        for(String field: CALL_ACTIVITY_FIELDS)
        {
            boolean anyCollected = breakdown.stream()
                .map(row -> mapValue(row, "coverage"))
                .anyMatch(row -> !"NOT_COLLECTED".equals(row.get(field)));
            boolean allCollected = breakdown.stream()
                .map(row -> mapValue(row, "coverage"))
                .allMatch(row -> "COLLECTED".equals(row.get(field)));
            metricCoverage.put(field,
                allCollected ? "COLLECTED" : anyCollected ? "PARTIAL" : "NOT_COLLECTED");

            if(!anyCollected)
            {
                totals.put(field, null);
            }
        }

        Map<String,Object> result = new LinkedHashMap<>();
        result.put("range", "24h");
        result.put("from_ms", firstHour);
        result.put("to_ms", now);
        result.put("bucket_ms", HOUR_MILLISECONDS);
        result.put("trunked_logical_metric_start_ms", trunkedLogicalMetricStart);
        result.put("conventional_logical_metric_start_ms", conventionalMetricStart);
        result.put("coverage", coverage);
        result.put("metric_coverage", metricCoverage);
        result.put("totals", totals);
        result.put("breakdown", breakdown);
        result.put("series", series);
        return result;
    }

    private static Map<String,Object> callActivityCoverage(CallActivityGroup group,
                                                            long trunkedLogicalMetricStart,
                                                            long conventionalMetricStart, long firstHour, long now)
    {
        Map<String,Object> coverage = new LinkedHashMap<>();

        for(String field: CALL_ACTIVITY_FIELDS)
        {
            long metricStart = callActivityMetricStartedAt(group, field, trunkedLogicalMetricStart,
                conventionalMetricStart);
            String status;

            if(!group.collected() || metricStart < 0 || metricStart > now)
            {
                status = "NOT_COLLECTED";
            }
            else if(metricStart > firstHour)
            {
                status = "PARTIAL";
            }
            else
            {
                status = "COLLECTED";
            }

            coverage.put(field, status);
        }

        return coverage;
    }

    /**
     * Returns zero when a metric has existed for the full retained history, a positive collection start for a metric
     * introduced in a later schema, or -1 when collection is not available. DMR and NXDN trunked call starts were
     * introduced with the conventional output metrics, so earlier empty buckets must not be presented as observed
     * zeros.
     */
    private static long callActivityMetricStartedAt(CallActivityGroup group, String field,
                                                     long trunkedLogicalMetricStart,
                                                     long conventionalMetricStart)
    {
        if(!group.collected())
        {
            return -1;
        }

        if("TRUNKED".equals(group.channelKind()))
        {
            return trunkedLogicalMetricStart > 0 ? trunkedLogicalMetricStart : -1;
        }

        if("recorded_logical_call_count".equals(field) ||
            "stream_submitted_logical_call_count".equals(field))
        {
            return conventionalMetricStart > 0 ? conventionalMetricStart : -1;
        }

        if("encrypted_logical_call_count".equals(field) && "CONVENTIONAL".equals(group.channelKind()))
        {
            if(group.protocolCode() == 10)
            {
                return -1;
            }

            return conventionalMetricStart > 0 ? conventionalMetricStart : -1;
        }

        if(group.protocolCode() == 4 && "CONVENTIONAL".equals(group.channelKind()))
        {
            return conventionalMetricStart > 0 ? conventionalMetricStart : -1;
        }

        return 0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> mapValue(Map<String,Object> row, String key)
    {
        return (Map<String,Object>)row.get(key);
    }

    private static String callActivityKey(int protocolCode, String channelKind)
    {
        return protocolCode + ":" + channelKind;
    }

    private static String observationCountField(String databaseField)
    {
        if(databaseField == null || !databaseField.endsWith("_count"))
        {
            throw new IllegalArgumentException("Observation count field must end with _count");
        }

        return databaseField.substring(0, databaseField.length() - "_count".length()) +
            "_observation_count";
    }

    /** Collection dates describe summary counters, independently of first/last call or signaling activity. */
    private static void attachCallTotalsCoverage(Connection connection, Map<String,Object> row) throws SQLException
    {
        row.put("call_totals_started_at_ms", trunkedLogicalCallMetricsStartedAt(connection));
        row.put("call_totals_as_of_ms", System.currentTimeMillis());
    }

    /** Keep the channel-observation count and its date range on the same identity-scoped bucket rows. */
    private static void attachGroupChannelObservationCoverage(Connection connection, Map<String,Object> row)
        throws SQLException
    {
        if(number(row.get("protocol_code")) != StatsApiProtocol.P25.databaseCode())
        {
            row.put("channel_observation_count", row.get("logical_call_count"));
            return;
        }

        Map<String,Object> observations = queryRows(connection, """
            SELECT coalesce(SUM(observed_call_count), 0) AS channel_observation_count,
                MIN(bucket_start_ms) AS channel_observations_from_ms,
                MAX(last_observed_at_ms) AS channel_observations_to_ms
            FROM p25_site_call_identity_bucket INDEXED BY idx_p25_site_call_identity_identity
            WHERE identity_summary_id = ? AND radio_system_id = ? AND identity_role_code = ?
            """, row.get("identity_summary_id"), row.get("radio_system_id"), IDENTITY_ROLE_DESTINATION).getFirst();
        row.putAll(observations);
    }

    private static long trunkedLogicalCallMetricsStartedAt(Connection connection) throws SQLException
    {
        return scalarLong(connection, """
            SELECT COALESCE((SELECT CAST(value AS INTEGER) FROM database_metadata WHERE key = ?), 0)
            """, ReceiverActivitySchema.TRUNKED_LOGICAL_CALL_METRICS_STARTED_AT_KEY);
    }

    private static long conventionalCallOutputMetricsStartedAt(Connection connection) throws SQLException
    {
        return scalarLong(connection, """
            SELECT COALESCE((SELECT CAST(value AS INTEGER) FROM database_metadata WHERE key = ?), 0)
            """, ReceiverActivitySchema.CONVENTIONAL_CALL_OUTPUT_METRICS_STARTED_AT_KEY);
    }

    private static long radioSystemMetricStartedAt(Connection connection) throws SQLException
    {
        return scalarLong(connection, """
            SELECT COALESCE((SELECT CAST(value AS INTEGER) FROM database_metadata WHERE key = ?), 0)
            """, ReceiverActivitySchema.RADIO_SYSTEM_METRICS_STARTED_AT_KEY);
    }

    private static RadioSystemIdentityKey.Identity parsePathIdentityKey(String value, Set<Integer> allowedKinds,
                                                                         String field)
    {
        return parseIdentityKey(value, allowedKinds, field, "invalid_path");
    }

    private static RadioSystemIdentityKey.Identity parseQueryIdentityKey(String value, Set<Integer> allowedKinds,
                                                                          String field)
    {
        return parseIdentityKey(value, allowedKinds, field, "invalid_parameter");
    }

    private static RadioSystemIdentityKey.Identity parseIdentityKey(String value, Set<Integer> allowedKinds,
                                                                     String field, String errorCode)
    {
        try
        {
            RadioSystemIdentityKey.Identity identity = RadioSystemIdentityKey.parse(value);
            if(allowedKinds == null || !allowedKinds.contains(identity.kindCode()))
            {
                throw new IllegalArgumentException("Identity kind is not valid for this resource");
            }
            return identity;
        }
        catch(IllegalArgumentException exception)
        {
            throw new StatsApiException(400, errorCode, "identity_key is not valid", field);
        }
    }

    private static void requireCompatibleIdentity(Map<String,Object> radioSystem,
                                                   RadioSystemIdentityKey.Identity identity,
                                                   String notFoundMessage)
    {
        int protocolCode = (int)number(radioSystem.get("protocol_code"));
        boolean p25Radio = protocolCode == 1 && identity.kindCode() == IDENTITY_KIND_RADIO;
        boolean compatibleHome = p25Radio || (protocolCode == 1) == identity.hasHome();
        if(!validIdentity(radioSystem, identity.kindCode(), identity.identityId()) ||
            !compatibleHome)
        {
            throw new StatsApiException(404, notFoundMessage);
        }
    }

    private static long requireIdentitySummaryId(Connection connection, long radioSystemId,
                                                  RadioSystemIdentityKey.Identity identity,
                                                  String notFoundMessage) throws SQLException
    {
        Long id = findIdentitySummaryId(connection, radioSystemId, identity);
        if(id == null) throw new StatsApiException(404, notFoundMessage);
        return id;
    }

    private static Long findIdentitySummaryId(Connection connection, long radioSystemId,
                                               RadioSystemIdentityKey.Identity identity) throws SQLException
    {
        return io.github.dsheirer.stats.activity.RadioSystemIdentityLookup.find(connection, radioSystemId,
            identity.kindCode(), identity.homeWacn(), identity.homeSystemId(), identity.identityId());
    }

    private static boolean validIdentity(Map<String,Object> radioSystem, int identityKind, int identifier)
    {
        int protocolCode = (int)number(radioSystem.get("protocol_code"));
        Protocol protocol = switch(protocolCode)
        {
            case 1 -> Protocol.APCO25;
            case 3 -> Protocol.DMR;
            case 4 -> Protocol.NXDN;
            default -> Protocol.UNKNOWN;
        };
        TrunkedIdentityDomain domain = switch((int)number(radioSystem.get("address_domain_code")))
        {
            case 1 -> TrunkedIdentityDomain.NXDN_TYPE_C;
            case 2 -> TrunkedIdentityDomain.NXDN_TYPE_D;
            default -> TrunkedIdentityDomain.STANDARD;
        };
        Form form = switch(identityKind)
        {
            case IDENTITY_KIND_TALKGROUP -> Form.TALKGROUP;
            case IDENTITY_KIND_PATCH_GROUP -> Form.PATCH_GROUP;
            case IDENTITY_KIND_RADIO -> Form.RADIO;
            default -> null;
        };

        return TrunkedIdentityEligibility.isEligible(protocol, domain, form, identifier);
    }

    private static WebEntityRef identityReference(Map<String,Object> radioSystem, int identityKind,
                                                   String identityKey)
    {
        RadioSystemIdentityKey.Identity identity;

        try
        {
            identity = RadioSystemIdentityKey.parse(identityKey);
        }
        catch(IllegalArgumentException exception)
        {
            return null;
        }

        int protocolCode = (int)number(radioSystem.get("protocol_code"));
        boolean p25Radio = protocolCode == 1 && identityKind == IDENTITY_KIND_RADIO;
        boolean compatibleHome = p25Radio || (protocolCode == 1) == identity.hasHome();
        if(identity.kindCode() != identityKind || !validIdentity(radioSystem, identityKind, identity.identityId()) ||
            !compatibleHome)
        {
            return null;
        }

        String systemKey = textValue(radioSystem.get("radio_system_key"));

        if(systemKey.isBlank())
        {
            return null;
        }

        return switch(identityKind)
        {
            case IDENTITY_KIND_TALKGROUP -> WebEntityRef.talkgroup(systemKey, identityKey);
            case IDENTITY_KIND_PATCH_GROUP -> WebEntityRef.patchGroup(systemKey, identityKey);
            case IDENTITY_KIND_RADIO -> WebEntityRef.radio(systemKey, identityKey);
            default -> null;
        };
    }

    private static boolean booleanParameter(StatsRequest request, String name, boolean defaultValue)
    {
        return request.booleanValue(name, defaultValue);
    }

    private static Map<String,Boolean> radioSystemCapabilities(int protocolCode)
    {
        return StatsApiProtocol.fromCode(protocolCode).radioSystemCapabilities();
    }

    private static Map<String,Boolean> groupIdentityCapabilities(int protocolCode, int identityKind)
    {
        return StatsApiProtocol.fromCode(protocolCode)
            .groupIdentityCapabilities(identityKind == IDENTITY_KIND_PATCH_GROUP);
    }

    private void enrichRadioSystemGroupIdentities(Connection connection, List<Map<String,Object>> rows,
                                              String identifierColumn,
                                       String prefix) throws SQLException
    {
        enrichRadioSystemGroupIdentities(connection, rows, "identity_summary_id", identifierColumn, prefix);
    }

    private void enrichRadioSystemGroupIdentities(Connection connection, List<Map<String,Object>> rows,
                                                   String summaryIdColumn, String identifierColumn,
                                                   String prefix) throws SQLException
    {
        List<Map<String,Object>> p25 = protocolRows(rows, 1);
        List<Map<String,Object>> dmr = protocolRows(rows, 3);
        List<Map<String,Object>> nxdn = protocolRows(rows, 4);
        mAliasResolver.enrichCanonicalSystemTalkgroups(connection, p25, summaryIdColumn,
            identifierColumn, prefix);
        mAliasResolver.enrichCanonicalSystemTalkgroups(connection, dmr, summaryIdColumn,
            identifierColumn, prefix);
        mAliasResolver.enrichCanonicalSystemTalkgroups(connection, nxdn, summaryIdColumn,
            identifierColumn, prefix);
    }

    private void enrichRadioSystemRadios(Connection connection, List<Map<String,Object>> rows,
                                         String identifierColumn,
                                   String prefix) throws SQLException
    {
        enrichRadioSystemRadios(connection, rows, "identity_summary_id", identifierColumn, prefix);
    }

    private void enrichRadioSystemRadios(Connection connection, List<Map<String,Object>> rows,
                                         String summaryIdColumn, String identifierColumn,
                                         String prefix) throws SQLException
    {
        List<Map<String,Object>> p25 = protocolRows(rows, 1);
        List<Map<String,Object>> dmr = protocolRows(rows, 3);
        List<Map<String,Object>> nxdn = protocolRows(rows, 4);
        mAliasResolver.enrichCanonicalSystemRadios(connection, p25, summaryIdColumn,
            identifierColumn, prefix);
        mAliasResolver.enrichCanonicalSystemRadios(connection, dmr, summaryIdColumn,
            identifierColumn, prefix);
        mAliasResolver.enrichCanonicalSystemRadios(connection, nxdn, summaryIdColumn,
            identifierColumn, prefix);
    }

    private static List<Map<String,Object>> protocolRows(List<Map<String,Object>> rows, int protocolCode)
    {
        return rows.stream().filter(row -> number(row.get("protocol_code")) == protocolCode).toList();
    }

    private static List<Map<String,Object>> systemActionCounts(Connection connection, Map<String,Object> system)
        throws SQLException
    {
        String sums = GROUP_IDENTITY_SIGNALING_FIELDS.stream()
            .map(field -> "SUM(bucket." + field + ") AS " + field)
            .collect(java.util.stream.Collectors.joining(", "));
        List<Map<String,Object>> totals = queryRows(connection, """
            SELECT %s, MIN(bucket.bucket_start_ms) AS signaling_from_ms,
                MAX(bucket.bucket_start_ms) AS signaling_through_hour_ms
            FROM trunked_signaling_activity_bucket bucket
            WHERE bucket.radio_system_id = ?
            """.formatted(sums), system.get("radio_system_id"));

        if(totals.isEmpty())
        {
            return List.of();
        }

        Map<String,Object> row = totals.getFirst();
        system.put("signaling_from_ms", row.get("signaling_from_ms"));
        system.put("signaling_through_hour_ms", row.get("signaling_through_hour_ms"));
        List<Map<String,Object>> result = new ArrayList<>();

        for(String field: GROUP_IDENTITY_SIGNALING_FIELDS)
        {
            long count = number(row.get(field));

            if(count > 0)
            {
                result.add(Map.of("action", field.replace("_count", "").toUpperCase(),
                    "observation_count", count));
            }
        }

        result.sort((left, right) -> Long.compare(number(right.get("observation_count")),
            number(left.get("observation_count"))));
        return result;
    }

    private static long number(Object value)
    {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static Long nullableNumber(Object value)
    {
        return value instanceof Number number ? number.longValue() : null;
    }

    /**
     * Adds protocol-aware encryption names to detailed activity without persisting duplicate display strings.
     */
    private static void enrichActivityEncryption(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            CallEncryptionState state = CallEncryptionState.fromCode((int)number(row.get("encryption_state")));
            row.put("encryption_state", state.name().toLowerCase(Locale.ROOT));
            if(!state.isEncrypted()) continue;

            VoiceEncryptionProtocol protocol =
                VoiceEncryptionProtocol.fromProtocolName(String.valueOf(row.get("protocol")));
            Integer algorithm = integer(row.get("encryption_algorithm_id"));
            Integer key = integer(row.get("encryption_key_id"));
            row.put("encryption_display", VoiceEncryptionDisplay.format(protocol, algorithm, key));
            row.put("encryption_full_display", VoiceEncryptionDisplay.formatFull(protocol, algorithm, key));
        }
    }

    /** Resolve the saved reason byte in its received code space without storing repeated descriptions. */
    private static void enrichActivityDenials(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            Integer reason = integer(row.get("denial_reason_code"));
            Integer vendor = integer(row.get("denial_reason_vendor_specific"));
            row.put("denial_reason_vendor_specific", vendor != null ? vendor != 0 : null);
            row.put("denial_reason_display", "DENIAL".equals(row.get("action")) && reason != null && vendor != null ?
                io.github.dsheirer.stats.activity.P25DenialReasonDisplay.format(reason, vendor != 0) : null);
        }
    }

    /**
     * Shared identity summaries retain only the latest raw algorithm and key IDs. Translate them at read time so the
     * Java GUI and web interface use the same protocol-specific vocabulary. Signaling can identify the algorithm
     * before any encrypted logical call completes.
     */
    private static void enrichSummaryEncryption(List<Map<String,Object>> rows)
    {
        for(Map<String,Object> row: rows)
        {
            Integer algorithm = integer(row.get("last_encryption_algorithm_id"));
            if(algorithm == null && number(row.get("encrypted_logical_call_count")) == 0)
            {
                continue;
            }

            VoiceEncryptionProtocol protocol =
                VoiceEncryptionProtocol.fromProtocolName(String.valueOf(row.get("protocol")));
            row.put("last_encryption_algorithm_display",
                VoiceEncryptionDisplay.compactAlgorithm(protocol, algorithm));
            row.put("last_encryption_algorithm_name",
                VoiceEncryptionDisplay.fullAlgorithm(protocol, algorithm));
        }
    }

    private static Integer integer(Object value)
    {
        return value instanceof Number number ? number.intValue() : null;
    }

    private <T> T read(Query<T> query)
    {
        try(Connection connection = openReadOnly())
        {
            return query.execute(connection);
        }
        catch(StatsApiException e)
        {
            throw e;
        }
        catch(IOException | SQLException e)
        {
            mLog.warn("Stats Server database query failed", e);
            throw new StatsApiException(503, "Stats database is unavailable");
        }
    }

    private <T> T readSnapshot(Query<T> query)
    {
        try(Connection connection = openReadOnly())
        {
            connection.setAutoCommit(false);

            try
            {
                T result = query.execute(connection);
                connection.rollback();
                return result;
            }
            catch(RuntimeException | IOException | SQLException e)
            {
                try
                {
                    connection.rollback();
                }
                catch(SQLException rollbackError)
                {
                    e.addSuppressed(rollbackError);
                }

                throw e;
            }
        }
        catch(StatsApiException e)
        {
            throw e;
        }
        catch(IOException | SQLException e)
        {
            mLog.warn("Stats Server snapshot database query failed", e);
            throw new StatsApiException(503, "Stats database is unavailable");
        }
    }

    private Connection openReadOnly() throws IOException, SQLException
    {
        Path databasePath = getDatabasePath();

        if(!Files.isRegularFile(databasePath))
        {
            throw new IOException("Stats database is missing");
        }

        Connection connection = SdrTrunkDatabase.openHistoryRead(databasePath);

        StatsSystemNameResolver.installCatalog(connection);
        return connection;
    }

    private ActivityRange activityRange(StatsRequest request)
    {
        String label = request.text("range");
        label = label != null ? label.toLowerCase() : "24h";
        long requestedMilliseconds = switch(label)
        {
            case "1h" -> HOUR_MILLISECONDS;
            case "6h" -> 6L * HOUR_MILLISECONDS;
            case "24h" -> DAY_MILLISECONDS;
            case "7d" -> 7L * DAY_MILLISECONDS;
            case "30d" -> 30L * DAY_MILLISECONDS;
            default -> throw new StatsApiException(400, "range must be one of 1h, 6h, 24h, 7d, or 30d");
        };
        long retentionMilliseconds = Math.max(1,
            mUserPreferences.getApplicationPreference().getStatsLoggingRetentionDays()) * DAY_MILLISECONDS;
        return new ActivityRange(label, Math.min(requestedMilliseconds, retentionMilliseconds));
    }

    private long identityActivityCutoff(StatsRequest request)
    {
        return System.currentTimeMillis() - activityRange(request).milliseconds();
    }

    private String identityActivityRange(StatsRequest request)
    {
        return activityRange(request).label();
    }

    private static Map<String,Object> requirePublicAliasList(Connection connection, long aliasListId)
        throws SQLException
    {
        if(aliasListId <= 0)
        {
            throw new StatsApiException(400, "alias_list_id is invalid");
        }

        Map<String,Object> list = first(queryRows(connection, """
            SELECT id AS alias_list_id, name, family
            FROM alias_list
            WHERE id = ?
            """, aliasListId), "Alias List was not found");
        AliasListCapabilities.decorate(list);
        return list;
    }

    private Path getDatabasePath()
    {
        return mDatabasePath;
    }

    private static long fileBytes(Path path)
    {
        try
        {
            return Files.isRegularFile(path) ? Files.size(path) : 0;
        }
        catch(IOException e)
        {
            return 0;
        }
    }

    private record ActivityRange(String label, long milliseconds)
    {
    }

    /** Exact beats range; duplicate exacts and otherwise tied ranges prefer the newest alias ID. */
    private static String aliasWinnerOrder()
    {
        return """
            CASE WHEN identifier.ranged = 0 THEN 1 ELSE 0 END DESC,
            CASE WHEN identifier.ranged <> 0 THEN identifier.min_value END DESC,
            CASE WHEN identifier.ranged <> 0 THEN identifier.max_value END DESC,
            alias.id DESC
            """.strip();
    }

    /**
     * Produces an exact-alias-list DMR alias expression for conventional identity sorting.
     */
    private static String dmrAliasSortExpression(String identifierTable, String identifierColumn,
                                                 String aliasColumn)
    {
        if(!"alias_talkgroup".equals(identifierTable) && !"alias_radio".equals(identifierTable) ||
            !identifierColumn.matches(
                "summary\\.(?:talkgroup_id|radio_id|last_talkgroup_id|last_peer_radio_id)") ||
            !"name".equals(aliasColumn) && !"group_name".equals(aliasColumn))
        {
            throw new IllegalArgumentException("Unsupported conventional DMR alias sort expression");
        }

        return """
            (SELECT lower(alias.%s)
             FROM %s identifier
             JOIN alias ON alias.id = identifier.alias_id
             WHERE identifier.protocol = 'DMR'
               AND identifier.alias_list_id = config.alias_list_id
               AND ((identifier.ranged <> 0 AND %s BETWEEN identifier.min_value AND identifier.max_value)
                 OR (identifier.ranged = 0 AND identifier.value = %s))
             ORDER BY %s
             LIMIT 1)
            """.formatted(aliasColumn, identifierTable, identifierColumn, identifierColumn,
            aliasWinnerOrder()).strip();
    }

    private static final String CHANNEL_ALIAS_PROJECTION = """
        matched.id AS matched_alias_id, matched.name AS matched_alias_name,
        matched.description AS matched_alias_description, matched.group_name AS matched_alias_group,
        matched.color AS matched_alias_color
        """;

    /**
     * Selects one existing Alias row from the saved channel's exact list. The same winner supplies search, sort
     * and returned presentation, including nullable fields on a canonical P25 match.
     */
    private static String channelAliasJoin(WebConfiguredEntityRepository.ConfiguredChannel configured,
                                          String identifierTable, String identifierColumn)
    {
        if((!"alias_talkgroup".equals(identifierTable) && !"alias_radio".equals(identifierTable)) ||
            (!identifierColumn.matches("grouped\\.(?:native_id|observed_local_id|observed_working_id)") &&
                !P25_CHANNEL_RADIO_ALIAS_IDENTIFIER_SQL.equals(identifierColumn) &&
                !"coalesce(grouped.observed_local_id, grouped.native_id)".equals(identifierColumn)))
        {
            throw new IllegalArgumentException("Unsupported saved-channel Alias expression");
        }

        if(configured.aliasListId() == null)
        {
            return "LEFT JOIN alias matched ON matched.id = NULL";
        }

        String protocols = switch(configured.protocol())
        {
            case P25 -> "'APCO25','APCO25_PHASE2'";
            case DMR -> "'DMR'";
            case NXDN -> "'NXDN'";
            default -> throw new IllegalArgumentException("Analog channels do not have identity directories");
        };
        String matcher = "alias_radio".equals(identifierTable) ? "RADIO_ID" : "TALKGROUP";
        String exactIndex = "alias_radio".equals(identifierTable) ? "idx_alias_radio_value" : "idx_alias_talkgroup_value";
        String winner = """
            coalesce(
                (SELECT id FROM alias INDEXED BY %5$s
                 WHERE matcher_type = '%1$s' AND protocol IN (%2$s)
                   AND alias_list_id = %3$d AND value = %4$s
                 ORDER BY id DESC LIMIT 1),
                (SELECT id FROM alias
                 WHERE matcher_type = '%1$s_RANGE' AND protocol IN (%2$s)
                   AND alias_list_id = %3$d AND min_value <= %4$s AND max_value >= %4$s
                 ORDER BY min_value DESC, max_value DESC, id DESC LIMIT 1))
            """.formatted(matcher, protocols, configured.aliasListId(), identifierColumn, exactIndex).strip();
        if(configured.protocol() == StatsApiProtocol.P25 && "alias_radio".equals(identifierTable) &&
            P25_CHANNEL_RADIO_ALIAS_IDENTIFIER_SQL.equals(identifierColumn))
        {
            //Coalesce IDs, never presentation fields: a canonical winner with an empty optional field still wins.
            winner = "coalesce((SELECT alias.id FROM alias_p25_subscriber_identity subscriber " +
                "JOIN alias ON alias.id=subscriber.alias_id WHERE " +
                StatsHistoryContext.sameSubscriber("subscriber.p25_subscriber_identity_id",
                    "grouped.p25_subscriber_identity_id") + " AND alias.alias_list_id=" + configured.aliasListId() +
                " AND alias.matcher_type='P25_SUBSCRIBER_IDENTITY' ORDER BY alias.id DESC LIMIT 1), " + winner + ")";
        }
        return "LEFT JOIN alias matched ON matched.id = " + winner;
    }

    private static void addChannelIdentitySearch(StringBuilder sql, List<Object> parameters, String search,
                                                  String identifierColumn)
    {
        addChannelIdentitySearch(sql, parameters, search, identifierColumn, false);
    }

    private static void addChannelIdentitySearch(StringBuilder sql, List<Object> parameters, String search,
                                                  String identifierColumn, boolean qualifiedHome)
    {
        addChannelIdentitySearch(sql, parameters, search, identifierColumn, qualifiedHome, false);
    }

    private static void addChannelIdentitySearch(StringBuilder sql, List<Object> parameters, String search,
                                                  String identifierColumn, boolean qualifiedHome,
                                                  boolean includeTalkerAlias)
    {
        if(search == null)
        {
            return;
        }

        if(!Set.of("native_id", "coalesce(observed_local_id, native_id)").contains(identifierColumn))
        {
            throw new IllegalArgumentException("Unsupported saved-channel identity search");
        }

        sql.append(" WHERE (CAST(").append(identifierColumn).append(" AS TEXT) LIKE ?")
            .append(" OR lower(coalesce(matched_alias_name, '')) LIKE ?")
            .append(" OR lower(coalesce(matched_alias_description, '')) LIKE ?")
            .append(" OR lower(coalesce(matched_alias_group, '')) LIKE ?");
        if(qualifiedHome) sql.append(" OR lower(coalesce(")
            .append(StatsSystemNameResolver.identityHomeNameSql("identity_key")).append(",'')) LIKE ?");
        if(includeTalkerAlias) sql.append(" OR lower(coalesce(last_talker_alias, '')) LIKE ?");
        sql.append(')');
        String like = like(search);
        parameters.add(like);
        parameters.add(like);
        parameters.add(like);
        parameters.add(like);
        if(qualifiedHome) parameters.add(like);
        if(includeTalkerAlias) parameters.add(like);
    }

    /**
     * Sorts by an alias only when all channel-owned Alias Lists that match this identity agree on one value.
     */
    private static String radioSystemAliasSortExpression(String identifierTable, String identifierColumn,
                                                   String aliasColumn)
    {
        if(!"alias_talkgroup".equals(identifierTable) && !"alias_radio".equals(identifierTable) ||
            !"summary.identity_id".equals(identifierColumn) ||
            !"name".equals(aliasColumn) && !"group_name".equals(aliasColumn))
        {
            throw new IllegalArgumentException("Unsupported radio-system alias sort expression");
        }

        String matcher = "alias_radio".equals(identifierTable) ? "RADIO_ID" : "TALKGROUP";
        String index = "alias_radio".equals(identifierTable) ? "radio" : "talkgroup";
        String protocol =
            "CASE system.protocol_code WHEN 1 THEN 'APCO25' WHEN 3 THEN 'DMR' WHEN 4 THEN 'NXDN' END";
        String assigned = """
            (EXISTS (SELECT 1 FROM receiver_channel channel
                JOIN configuration_channel config ON config.configuration_id = channel.configuration_id
                WHERE channel.radio_system_id = system.id AND config.alias_list_id = alias.alias_list_id)
             OR EXISTS (SELECT 1 FROM configuration_channel config
                WHERE config.configuration_id = system.configuration_id
                  AND config.alias_list_id = alias.alias_list_id))
            """.strip();
        // Separate exact and range lookups so each branch can seek its existing partial matcher index.
        return """
            (SELECT CASE WHEN count(DISTINCT label) = 1 THEN min(label) END FROM (
                SELECT lower(alias.%1$s) AS label
                FROM alias INDEXED BY idx_alias_%2$s_value
                WHERE alias.matcher_type = '%3$s'
                  AND alias.protocol IN (%4$s, CASE WHEN system.protocol_code = 1 THEN 'APCO25_PHASE2' END)
                  AND alias.value = %5$s AND %6$s
                UNION ALL
                SELECT lower(alias.%1$s) AS label
                FROM alias INDEXED BY idx_alias_%2$s_range
                WHERE alias.matcher_type = '%3$s_RANGE'
                  AND alias.protocol IN (%4$s, CASE WHEN system.protocol_code = 1 THEN 'APCO25_PHASE2' END)
                  AND %5$s BETWEEN alias.min_value AND alias.max_value AND %6$s
            ))
            """.formatted(aliasColumn, index, matcher, protocol, identifierColumn, assigned).strip();
    }

    private static String order(StatsRequest request, Map<String,String> columns, String defaultSort)
    {
        String requested = request.sort(defaultSort);
        String column = columns.get(requested);

        if(column == null)
        {
            throw new StatsApiException(400, "invalid_parameter", "sort is not supported", "sort");
        }

        return column + (request.descending() ? " DESC" : " ASC");
    }

    private static void addPageParameters(List<Object> parameters, StatsRequest request)
    {
        addLimitOffset(parameters, request.limit() + 1, request.offset());
    }

    private static void addLimitOffset(List<Object> parameters, int limit, int offset)
    {
        parameters.add(limit);
        parameters.add(offset);
    }

    private static void addIssiSubscriberSearch(StringBuilder sql, List<Object> parameters, String search)
    {
        StatsIdentitySearch.appendIssiSubscriber(sql, parameters, search);
    }

    private static void addIssiForeignSystemSearch(StringBuilder sql, List<Object> parameters, String search)
    {
        StatsIdentitySearch.appendIssiForeignSystem(sql, parameters, search);
    }

    private static void addDmrAliasSearch(StringBuilder sql, List<Object> parameters, String search,
                                          String identifierTable, String identifierColumn)
    {
        if(search == null)
        {
            return;
        }

        if(!"alias_talkgroup".equals(identifierTable) && !"alias_radio".equals(identifierTable) ||
            !identifierColumn.matches("summary\\.(?:talkgroup_id|radio_id)"))
        {
            throw new IllegalArgumentException("Unsupported conventional DMR alias search");
        }

        sql.append("""
             AND (CAST(%s AS TEXT) LIKE ?
               OR CAST(summary.frequency_hz AS TEXT) LIKE ?
               OR EXISTS (
                   SELECT 1 FROM %s identifier
                   JOIN alias ON alias.id = identifier.alias_id
                   WHERE identifier.protocol = 'DMR'
                     AND identifier.alias_list_id = config.alias_list_id
                     AND ((identifier.ranged <> 0 AND %s BETWEEN identifier.min_value AND identifier.max_value)
                       OR (identifier.ranged = 0 AND identifier.value = %s))
                     AND (lower(coalesce(alias.name, '')) LIKE ?
                       OR lower(coalesce(alias.group_name, '')) LIKE ?)))
            """.formatted(identifierColumn, identifierTable, identifierColumn, identifierColumn));
        String like = like(search);
        parameters.add(like);
        parameters.add(like);
        parameters.add(like);
        parameters.add(like);
    }

    private static String like(String value)
    {
        return "%" + value.toLowerCase() + "%";
    }

    private static Map<String,Object> page(List<Map<String,Object>> queriedRows, StatsRequest request)
    {
        return page(queriedRows, request.limit(), request.offset());
    }

    private static Map<String,Object> page(List<Map<String,Object>> queriedRows, int limit, int offset)
    {
        boolean hasMore = queriedRows.size() > limit;
        List<Map<String,Object>> rows = hasMore ? new ArrayList<>(queriedRows.subList(0, limit)) : queriedRows;
        Map<String,Object> page = new LinkedHashMap<>();
        page.put("rows", rows);
        page.put("limit", limit);
        page.put("offset", offset);
        page.put("has_more", hasMore);
        page.put("next_offset", hasMore ? offset + limit : null);
        return page;
    }

    private static Map<String,Object> cursorPage(List<Map<String,Object>> queriedRows, int limit)
    {
        boolean hasMore = queriedRows.size() > limit;
        List<Map<String,Object>> rows = hasMore ? new ArrayList<>(queriedRows.subList(0, limit)) : queriedRows;
        Object nextBeforeId = hasMore && !rows.isEmpty() ? rows.get(rows.size() - 1).get("id") : null;
        Map<String,Object> page = new LinkedHashMap<>();
        page.put("rows", rows);
        page.put("limit", limit);
        page.put("has_more", hasMore);
        page.put("next_before_id", nextBeforeId);
        return page;
    }

    private static Map<String,Object> forwardCursorPage(List<Map<String,Object>> queriedRows, int limit,
                                                        long watermarkId)
    {
        return forwardCursorPage(queriedRows, limit, watermarkId, false);
    }

    private static Map<String,Object> forwardCursorPage(List<Map<String,Object>> queriedRows, int limit,
                                                        long watermarkId, boolean resetRequired)
    {
        boolean hasMore = queriedRows.size() > limit;
        List<Map<String,Object>> rows = hasMore ? new ArrayList<>(queriedRows.subList(0, limit)) : queriedRows;
        Object nextAfterId = hasMore && !rows.isEmpty() ? rows.getLast().get("id") : watermarkId;
        Map<String,Object> page = new LinkedHashMap<>();
        page.put("rows", rows);
        page.put("limit", limit);
        page.put("has_more", hasMore);
        page.put("next_after_id", nextAfterId);
        page.put("watermark_id", watermarkId);
        page.put("reset_required", resetRequired);
        return page;
    }

    private static Map<String,Object> first(List<Map<String,Object>> rows, String notFoundMessage)
    {
        if(rows.isEmpty())
        {
            throw new StatsApiException(404, notFoundMessage);
        }

        return rows.get(0);
    }

    private static long scalarLong(Connection connection, String sql, Object... parameters) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(sql))
        {
            for(int x = 0; x < parameters.length; x++)
            {
                statement.setObject(x + 1, parameters[x]);
            }

            try(ResultSet resultSet = statement.executeQuery())
            {
                return resultSet.next() ? resultSet.getLong(1) : 0;
            }
        }
    }

    private static List<ActivityAction> dashboardActivityDefinitions(Connection connection) throws SQLException
    {
        List<ActivityAction> actions = new ArrayList<>();
        for(Map<String,Object> definition: ActivityMessageCatalog.read(connection))
        {
            if(!"ACTION".equals(definition.get("definition_kind"))) continue;
            String name = String.valueOf(definition.get("name"));
            if(Set.of("CALL", "CONTINUE", "TONE").contains(name)) continue;
            Integer code = ReceiverActivityFilterCatalog.actionCode(name);
            //Only a registered storage column may enter the aggregate SQL. Friendly wording is independent.
            if(code == null || code != number(definition.get("code")))
                throw new SQLException("Unrecognized activity message definition");
            actions.add(new ActivityAction(name, code, name.toLowerCase(Locale.ROOT) + "_count"));
        }
        return List.copyOf(actions);
    }

    private static String activityActionAggregateSql(List<ActivityAction> actions, String table, String index)
    {
        String sums = actions.stream()
            .map(action -> "COALESCE(SUM(bucket." + action.column() + "), 0) AS " + action.column())
            .collect(java.util.stream.Collectors.joining(",\n                "));
        return "SELECT " + sums + "\nFROM " + table + " AS bucket INDEXED BY " + index +
            "\nWHERE bucket.bucket_start_ms >= ? AND bucket.bucket_start_ms < ?";
    }

    private record ActivityAction(String name, int code, String column)
    {
    }

    record ActivityQuery(String sql, List<Object> parameters)
    {
        ActivityQuery
        {
            if(sql == null || sql.isBlank() || parameters == null)
            {
                throw new IllegalArgumentException("Activity query requires SQL and parameters");
            }
        }
    }

    private record ActivityCandidateBranch(String sql, List<Object> parameters)
    {
    }

    private record ActivityFilters(Long radioSystemId, Long channelId, Long groupIdentitySummaryId,
                                   ActivityGroupMatch groupMatch, Long radioIdentitySummaryId,
                                   ActivityRadioRole radioRole, Long sourceIdentitySummaryId,
                                   Long targetIdentitySummaryId, Long fromMilliseconds, Long toMilliseconds,
                                   Integer actionCode, List<Integer> actionCodes, Integer eventTypeCode,
                                   Integer encryption, Integer sourceId,
                                   Integer targetId, Integer targetKind, Long frequencyHertz, Integer lcnBand,
                                   Integer lcnNumber, Integer timeslot, boolean hideGrants, Long beforeTimestamp,
                                   long beforeId, Long afterId, long watermarkId, Long forwardFloorId, int limit,
                                   boolean p25Visualizer, boolean hasTones)
    {
    }

    private record ActivityLcn(Integer band, Integer number)
    {
        private static final ActivityLcn NONE = new ActivityLcn(null, null);
    }

    private enum ActivityRadioRole
    {
        ANY,
        SOURCE,
        TARGET
    }

    private enum ActivityGroupMatch
    {
        ALL,
        DIRECT,
        VIA_PATCH
    }

    private record DashboardActivityWindow(String range, long fromMilliseconds, long untilMilliseconds,
                                           long toMilliseconds)
    {
    }

    private record CallActivityGroup(int protocolCode, String protocol, String channelKind, boolean collected)
    {
        private String key()
        {
            return callActivityKey(protocolCode, channelKind);
        }
    }

    private interface Query<T>
    {
        T execute(Connection connection) throws IOException, SQLException;
    }
}
