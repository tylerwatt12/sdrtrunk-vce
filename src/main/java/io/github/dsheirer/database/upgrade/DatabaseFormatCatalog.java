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

package io.github.dsheirer.database.upgrade;

import io.github.dsheirer.database.SqliteSchemaValidator;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Authoritative catalog for every supported whole-file SQLite database format.
 *
 * <p>The complete schema fingerprint is the structural identity. Strict inspection also validates subsystem metadata
 * and critical row invariants. Migration inspection uses an authoritative legacy whole-file marker plus that exact
 * fingerprint so adjacent steps can repair recoverable metadata and row damage; uniquely fingerprinted markerless
 * historical formats still require their subsystem metadata, and shared markerless layouts remain strict and
 * ambiguity-safe. Current-format migration inspection relaxes recoverable row/content invariants and retired
 * metadata so the staged migrator can repair those components independently; structural identity and the storage of
 * any authoritative format marker remain strict.
 * Release-channel names and file names are deliberately not inputs.</p>
 */
public final class DatabaseFormatCatalog
{
    public static final String FORMAT_VERSION_KEY = "database_format_version";
    public static final int MINIMUM_SUPPORTED_VERSION = 2;
    public static final int CURRENT_VERSION = 81;
    static final String RETIRED_TRUNKED_IDENTITY_BOUNDARY_KEY = "trunked_identity_metrics_started_at_ms";
    static final List<String> RETIRED_SUBSYSTEM_VERSION_KEYS = List.of(
        "alias_schema_version", "configuration_schema_version", "settings_schema_version", "icon_schema_version",
        "p25_activity_schema_version", "trunked_site_schema_version", "dmr_activity_schema_version");
    private static final List<String> RETIRED_FORMAT_15_METADATA_KEYS = retiredFormat15MetadataKeys();

    private static final String RETIRED_FORMAT_1_FINGERPRINT =
        "ef9197c7cee7261cdda03a395b6552754f3607f6c0053acbe21c273e4242ce3a";
    private static final String FORMAT_2_FINGERPRINT =
        "38294d5173dbaa550b7818006f09b9d2b83fe3c2bae1ba15b6c56416d8fd69dc";
    private static final String FORMAT_3_FINGERPRINT =
        "d1a300bf3cfc32870a36c6c4d009d5eb3ae0fea794782357ed2ea3c2948d270d";
    private static final String FORMAT_4_FINGERPRINT =
        "d4b539e9486d81c0d21ec7816a8a1a0c07d7274dd45f659e44155beef404c3f1";
    private static final String FORMAT_5_FINGERPRINT =
        "cc4ab232780c6445865d86c69d4f04eb43f4f6064cf9e6770ff1405c4da32080";
    private static final String FORMAT_6_FINGERPRINT = FORMAT_5_FINGERPRINT;
    private static final String FORMAT_7_FINGERPRINT = FORMAT_6_FINGERPRINT;
    private static final String FORMAT_8_FINGERPRINT = FORMAT_7_FINGERPRINT;
    private static final String FORMAT_9_FINGERPRINT = FORMAT_8_FINGERPRINT;
    private static final String FORMAT_10_FINGERPRINT = FORMAT_9_FINGERPRINT;
    private static final String FORMAT_11_FINGERPRINT = FORMAT_10_FINGERPRINT;
    private static final String FORMAT_12_FINGERPRINT = FORMAT_11_FINGERPRINT;
    private static final String FORMAT_13_FINGERPRINT = FORMAT_12_FINGERPRINT;
    private static final String FORMAT_14_FINGERPRINT = FORMAT_13_FINGERPRINT;
    private static final String FORMAT_15_FINGERPRINT =
        "ea94d75d85937561e38e1cc58560a37f46969cd6af1e9bc6a1efdff1dc9c3896";
    private static final String FORMAT_16_FINGERPRINT =
        "4fc2e9c7bf96f51fa2ad3e25907c12b5675b49d264deec843ba9711145d2520e";
    private static final String FORMAT_17_FINGERPRINT =
        "05e863208c96d7cf3d317733b90aaf687ca463f1c012f94cfd3af4f8096545dc";
    private static final String FORMAT_18_FINGERPRINT =
        "99ea9b24172056c97ef8c84603f916c7825f29521a17d5959761ff836b2ae905";
    private static final String FORMAT_19_FINGERPRINT =
        "5d009af3663ca630a74c5d2723b80ba62fa8ed8b08f9c104cb22372879244330";
    private static final String FORMAT_20_FINGERPRINT =
        "190b00e68d988236732ad25a10de187e54944a6dd6f7d1cd7a7fd3e60956722a";
    private static final String FORMAT_21_FINGERPRINT =
        "1a99f9cf678ae68cc38248dc4eaf34c41ce32088341c264c8f79f8cd4b9b1dad";
    private static final String FORMAT_22_FINGERPRINT =
        "918d6a5d9530af078d94ef4827397e4d6c6d52f36f1e3306f0a43987424f0e7b";
    private static final String FORMAT_23_FINGERPRINT = FORMAT_22_FINGERPRINT;
    private static final String FORMAT_24_FINGERPRINT =
        "9c45651252ddabe25930b701487c30840132f9a9be4dc33b7b7bd305b0c7a03d";
    private static final String FORMAT_25_FINGERPRINT = FORMAT_24_FINGERPRINT;
    private static final String FORMAT_26_FINGERPRINT =
        "578ba3ea7686e7a04703a8e8536903cf4ab2bddb7ef2539ac67bef59feb704d2";
    private static final String FORMAT_27_FINGERPRINT =
        "5e4b968f42dd9a861d38d63824dd8c6989b1bb34f18ff9d09b98396dd786bca1";
    private static final String FORMAT_28_FINGERPRINT = FORMAT_27_FINGERPRINT;
    private static final String FORMAT_29_FINGERPRINT = FORMAT_28_FINGERPRINT;
    private static final String FORMAT_30_FINGERPRINT =
        "5693062af70c86ce2eb3bc79f4ec01a71f778c93c8fa7aca21563fdb04dfea9e";
    private static final String FORMAT_31_FINGERPRINT = FORMAT_30_FINGERPRINT;
    private static final String FORMAT_32_FINGERPRINT = "3a0bca87ac6492884053fe9d7102a72162f52449b96b54d1e653aa03d173879a";
    private static final String FORMAT_33_FINGERPRINT = "67288fe27e7cbdfeb576a9c9dd2b9dc6986931ecfaf16f71e6ce52e296d5fcb2";

    private static final String FORMAT_37_FINGERPRINT = "37ac78471f3a1d121c0af4db5e76822b6c4a4afab84c1c3990d763961cb110c0";

    private static final String FORMAT_38_FINGERPRINT = "f38cf9d43b6120cb21a5375aa64e631881e5a96c90c2d3e43e9193c631ab66c4";
    private static final String FORMAT_39_FINGERPRINT = "b681c3aa302fdf4f65cb7f5570e41b80e282952e451edfbb64616c8fc27318cb";
    private static final String FORMAT_40_FINGERPRINT = "c318b74d848a9beccb82600922e79fd6570c60e2d25762857194aa004a9c0f3c";
    private static final String FORMAT_41_FINGERPRINT = "5c979781c76d50bec5bcacfe972497b41e57e29a41f2d94672869c22dc72961e";
    private static final String FORMAT_42_FINGERPRINT = "7ea75507b7840b9f7f42a05f7d70062360e8cc74cd014565c80b426b6d9f6d0b";
    private static final String FORMAT_43_FINGERPRINT = FORMAT_42_FINGERPRINT;
    private static final String FORMAT_44_FINGERPRINT = "c2d192d86163383407e72d50491d0cbc804ec8765239461fbf8f23f93f910e2e";
    private static final String FORMAT_45_FINGERPRINT = "4e2d76530ef91009959cbf0d19fc0008e2798380d4464002e79dfc59152202ff";

    private static final FormatDescriptor FORMAT_2 = descriptor(2, "scan-lists-p25-v26",
        "Scan-list and protocol-neutral identity database format", FORMAT_2_FINGERPRINT,
        new SubsystemVersions(6, 2, 2, 2, 26, 2, 1),
        List.of("Alpha12 (971e4caf341e6a672ad4aa6995bc26459c83a574)", "Alpha11", "b131d0927", "6b3500f4c",
            "successful nightly publications 2026-08-19 through 2026-08-25"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format2TestDatabase.java",
        List.of(
            "Preserve administrator-owned configuration and reset reproducible receiver activity",
            "Add P25 site projection fields to the empty derived schema",
            "Create missing factory Alias Lists and Default routing",
            "Preserve same-family canonical list spelling and routing; move wrong-family custom-name collisions " +
                "to unique names without changing their IDs or references"));
    private static final FormatDescriptor FORMAT_3 = descriptor(3, "p25-site-projection-v27",
        "P25 site-projection database format", FORMAT_3_FINGERPRINT,
        new SubsystemVersions(6, 2, 2, 2, 27, 2, 1),
        List.of("64b3cb552", "b10be0ab7"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format3TestDatabase.java",
        List.of(
            "Preserve administrator-owned configuration",
            "Reset P25, DMR, NXDN, site, quality, event, identity, and conventional activity",
            "Create logical-call and site-observation summaries with fresh boundaries"));
    private static final FormatDescriptor FORMAT_4 = descriptor(4, "logical-call-site-observation-v28",
        "Logical-call and P25 site-observation database format", FORMAT_4_FINGERPRINT,
        new SubsystemVersions(6, 2, 2, 2, 28, 2, 1),
        List.of("406b992e8"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format4TestDatabase.java",
        List.of("Preserve the format-4 logical-call and site-observation model"));
    private static final FormatDescriptor FORMAT_5 = descriptor(5, "web-users-channel-identity-v1",
        "Normalized web users, per-user preferences, access policy, and saved-channel identity format",
        FORMAT_5_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 28, 2, 1),
        List.of("main format 5"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format5TestDatabase.java",
        List.of(
            "Preserve exact password verifiers, roles, access policy, and shared receiver preferences",
            "Move personal browser settings into each account's bounded preference document",
            "Drop known retired channel rows, web policy overrides, and superseded personal-setting storage",
            "Recover missing, invalid, or duplicate saved-channel identities and skip only unclassifiable channels"));
    private static final FormatDescriptor FORMAT_6 = descriptor(6, "conventional-context-identity-v29",
        "Canonical configured conventional receiver-context identity format",
        FORMAT_6_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 6"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format6TestDatabase.java",
        List.of(
            "Preserve administrator-owned channel configuration",
            "Reset receiver activity instead of translating obsolete conventional context identities",
            "Let live traffic rebuild activity with canonical configuration-ID context keys"));
    private static final FormatDescriptor FORMAT_7 = descriptor(7, "web-user-playback-preferences-v2",
        "Per-user conversation playback preference format",
        FORMAT_7_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 7"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format7TestDatabase.java",
        List.of(
            "Preserve every account, credential, role, access policy, and unrelated browser preference",
            "Add conversation grouping and its bounded burst limit to each complete user preference document",
            "Default only a malformed or unrepresentable per-user preference document",
            "Drop the five retired global browser-audio capacity settings"));
    private static final FormatDescriptor FORMAT_8 = descriptor(8, "web-user-health-alert-preferences-v3",
        "Per-user receiver-health alert visibility preference format",
        FORMAT_8_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 8"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format8TestDatabase.java",
        List.of(
            "Preserve every account, credential, role, access policy, and version-2 browser preference",
            "Add a bounded list of disabled stable receiver-health alert codes to each user preference document",
            "Enable every receiver-health alert by default"));
    private static final FormatDescriptor FORMAT_9 = descriptor(9, "web-user-live-presentation-preferences-v4",
        "Per-user Live channel and completed-call presentation preference format",
        FORMAT_9_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 9"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format9TestDatabase.java",
        List.of(
            "Preserve every account, credential, role, access policy, and version-3 browser preference",
            "Add per-user active-trunked-channel filtering and completed-call presentation choices",
            "Seed both moved presentation choices from the former receiver-wide settings for every account",
            "Remove the two obsolete shared presentation keys while preserving traffic-grant age-out and revision"));
    private static final FormatDescriptor FORMAT_10 = descriptor(10, "p25-bandplan-overrides-v1",
        "Optional P25 bandplan override profile and saved-channel opt-in configuration format",
        FORMAT_10_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 10"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format10TestDatabase.java",
        List.of(
            "Preserve every saved channel, application setting, and received per-site P25 band observation",
            "Treat the absent saved-channel P25 override opt-in setting as disabled",
            "Keep override profiles absent until an administrator creates one"));

    private static final FormatDescriptor FORMAT_11 = descriptor(11, "factory-alias-list-analog-v1",
        "Default Analog naming and missing factory Alias List recovery",
        FORMAT_11_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 11"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format11TestDatabase.java",
        List.of(
            "Rename a same-family Default NBFM list to Default Analog only when the target name is free",
            "Restore missing factory Alias Lists and route only newly created lists to the Default scan list",
            "Assign compatible defaults only to channels without an Alias List",
            "Preserve custom lists, IDs, aliases, existing routing, recording settings, and assigned channels",
            "Move incompatible factory-name collisions to unique custom names and repair saved channel Alias List " +
                "JSON from the projection used by the previous runtime"));

    private static final FormatDescriptor FORMAT_12 = descriptor(12, "idle-fft-channel-markers-v1",
        "Per-user idle FFT channel marker preference format",
        FORMAT_12_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 12"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format12TestDatabase.java",
        List.of(
            "Preserve all existing browser preferences, accounts, credentials, roles, and receiver configuration",
            "Add disabled-by-default idle FFT channel markers to each user preference document",
            "Increment usable preference revisions and default only malformed documents or exhausted revisions"));

    private static final FormatDescriptor FORMAT_13 = descriptor(13, "resumable-setup-wizard",
        "Bounded setup wizard progress", FORMAT_12_FINGERPRINT, new SubsystemVersions(6, 3, 3, 2, 29, 2, 1),
        List.of("main format 13"), "src/test/java/io/github/dsheirer/database/upgrade/Format13TestDatabase.java",
        List.of("Preserve existing configuration and add a single bounded setup progress record"));

    private static final FormatDescriptor FORMAT_14 = descriptor(14, "country-spectrum-frequency-scopes-v1",
        "Receiver-wide country selection for code-owned frequency scopes and snap rules", FORMAT_14_FINGERPRINT,
        new SubsystemVersions(6, 3, 3, 2, 29, 2, 1), List.of("main format 14"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format14TestDatabase.java",
        List.of("Preserve all existing configuration and select the United States frequency-scope catalog"));

    private static final FormatDescriptor FORMAT_15 = new FormatDescriptor(15, "stable-radio-system-identity-v1",
        "Stable radio-system, saved-channel, Alias List, and broadcast-provider identities",
        FORMAT_15_FINGERPRINT, Map.of(), List.of("main format 15"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format15TestDatabase.java", List.of(
            "Preserve administrator-owned channels, aliases, stream providers, accounts, credentials, settings, icons, and decoder channel maps",
            "Replace name-based configuration relationships with stable database or UUID identities and store explicit DMR/NXDN channel types",
            "Group P25 by WACN and System ID, standard DMR Tier III by model and Network ID, and NXDN Type-C by location category and System ID",
            "Keep unsupported or incomplete DMR/NXDN native identity scoped to the exact saved channel until complete supported evidence is observed",
            "Rename stable-target browser playback preferences and simplify web access policies",
            "Reset derived receiver, system, site, activity, and quality observations whose old identity cannot be converted exactly",
            "Drop retired named Channel Maps while preserving decoder channel maps stored with saved channels",
            "Remove redundant subsystem schema versions and keep one authoritative whole-database format"));

    private static final FormatDescriptor FORMAT_16 = new FormatDescriptor(16, "required-channel-alias-list-v1",
        "Required compatible Alias List assignment for every saved channel", FORMAT_16_FINGERPRINT, Map.of(),
        List.of("main format 16"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format16TestDatabase.java", List.of(
            "Preserve administrator-owned channel, Alias List, Alias, scan-list, stream, and account configuration",
            "Preserve every compatible channel assignment and assign a preferred compatible list only when needed",
            "Create a family-specific Alias List only when affected channels have no compatible list",
            "Prevent an Alias List from being deleted until its assigned channels are moved to another compatible list",
            "Group standard DMR Tier III by model and Network ID and NXDN Type-C by location category and System ID",
            "Keep unsupported or incomplete native identity scoped to the exact saved channel"));

    private static final FormatDescriptor FORMAT_17 = new FormatDescriptor(17, "large-alias-editor-indexes-v1",
        "Bounded Alias Editor list browsing and name-sort index format", FORMAT_17_FINGERPRINT, Map.of(),
        List.of("main format 17"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format17TestDatabase.java", List.of(
            "Preserve every administrator-owned Alias and all other database content",
            "Add only bounded Alias List browse and case-insensitive name-sort indexes",
            "Keep activity metrics derived from existing retention-bounded summaries",
            "Group standard DMR Tier III by model and Network ID and NXDN Type-C by location category and System ID",
            "Keep unsupported or incomplete native identity scoped to the exact saved channel"));

    private static final FormatDescriptor FORMAT_18 = new FormatDescriptor(18, "protocol-neutral-activity-site-v1",
        "Full DMR and NXDN site identifiers in detailed receiver activity", FORMAT_18_FINGERPRINT, Map.of(),
        List.of("main format 18"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format18TestDatabase.java", List.of(
            "Preserve every existing detailed receiver activity event and all administrator-owned configuration",
            "Accept the complete supported P25, DMR, and NXDN site identifier range in new detailed activity",
            "Keep all other activity, identity, quality, configuration, and Alias behavior unchanged",
            "Group standard DMR Tier III by model and Network ID and NXDN Type-C by location category and System ID",
            "Keep unsupported or incomplete native identity scoped to the exact saved channel"));

    private static final FormatDescriptor FORMAT_19 = new FormatDescriptor(19, "receiver-health-incidents-v1",
        "Bounded receiver status alert history in SQLite", FORMAT_19_FINGERPRINT, Map.of(),
        List.of("main format 19"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format19TestDatabase.java", List.of(
            "Preserve every administrator-owned setting and all existing receiver activity",
            "Start an empty history and retain the newest 200 receiver status alert occurrences",
            "Keep receiver status sampling and the live status display process-local",
            "Group standard DMR Tier III by model and Network ID and NXDN Type-C by location category and System ID",
            "Keep unsupported or incomplete native identity scoped to the exact saved channel"));

    private static final FormatDescriptor FORMAT_20 = new FormatDescriptor(20, "alias-activity-summary-v1",
        "Durable indexed Alias Activity summary format", FORMAT_20_FINGERPRINT, Map.of(),
        List.of("main format 20"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format20TestDatabase.java", List.of(
            "Preserve every administrator-owned Alias and all retained receiver activity",
            "Project retained exact, range, conventional, and multisite activity into one summary per Alias",
            "Keep Alias Activity filtering, sorting, and paging database-driven without a short-lived snapshot",
            "Keep unsupported or incomplete native identity scoped to the exact saved channel"));

    private static final FormatDescriptor FORMAT_21 = new FormatDescriptor(21, "split-alias-list-defaults-v1",
        "Independent unknown-call and new-Alias behavior defaults", FORMAT_21_FINGERPRINT, Map.of(),
        List.of("main format 21"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format21TestDatabase.java", List.of(
            "Preserve every administrator-owned Alias and all other database content",
            "Keep the durable indexed Alias Activity summary unchanged",
            "Copy existing Alias List recording, scan-list, and streaming defaults into both behavior tabs",
            "Allow future unknown calls and newly created Aliases to use independent handling defaults"));

    private static final FormatDescriptor FORMAT_22 = new FormatDescriptor(22, "nxdn-null-group-statistics-v1",
        "Distinct NXDN Null Group call statistics", FORMAT_22_FINGERPRINT, Map.of(),
        List.of("main format 22"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format22TestDatabase.java", List.of(
            "Preserve every administrator-owned setting and all retained receiver activity",
            "Preserve every existing conventional call identity counter",
            "Allow future NXDN Null Group calls, recordings, and stream submissions to use talkgroup zero",
            "Keep the durable indexed Alias Activity summary unchanged",
            "Keep talkgroup zero unavailable to Alias matching and editing"));

    private static final FormatDescriptor FORMAT_23 = new FormatDescriptor(23, "table-row-group-preferences-v7",
        "Per-user expandable table row-group preference format", FORMAT_23_FINGERPRINT, Map.of(),
        List.of("main format 23"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format23TestDatabase.java", List.of(
            "Preserve every account, credential, access policy, receiver setting, and table column preference",
            "Add an empty bounded collapsed row-group list to every saved table layout",
            "Keep all table row groups expanded until each user explicitly collapses one",
            "Default only a malformed, oversized, or revision-exhausted per-user preference document"));

    private static final FormatDescriptor FORMAT_24 = new FormatDescriptor(24, "activity-filter-indexes-v1",
        "Owner-first Activity action, event-type, and conventional-ID index format", FORMAT_24_FINGERPRINT, Map.of(),
        List.of("main format 24"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format24TestDatabase.java", List.of(
            "Preserve every administrator-owned setting and every retained receiver activity row",
            "Add radio-system and saved-channel action/time indexes for bounded Activity filtering",
            "Add radio-system and saved-channel event-type/time indexes for bounded Activity filtering",
            "Add saved-channel source-ID and target-ID time indexes for conventional digital Activity filtering",
            "Keep existing Activity retention, pruning, identity, and encryption behavior unchanged",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_25 = new FormatDescriptor(25, "encrypted-traffic-channel-skip-v1",
        "Per-channel opt-in encrypted traffic-channel suppression", FORMAT_25_FINGERPRINT, Map.of(),
        List.of("main format 25"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format25TestDatabase.java", List.of(
            "Preserve every usable database row and saved channel JSON document unchanged",
            "Repair, default, reset, or skip only recoverable format-24 row damage and report exact counts",
            "Treat an absent ignoreEncryptedCalls setting as disabled for P25, DMR, and NXDN channels",
            "Preserve an explicit existing NXDN encrypted-call suppression selection",
            "Keep the saved preference unchanged when a loaded voice-decryption module overrides it at runtime",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_26 = new FormatDescriptor(26, "p25-radio-control-activity-v1",
        "Exact P25 radio inhibit and uninhibit Activity event format", FORMAT_26_FINGERPRINT, Map.of(),
        List.of("main format 26"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format26TestDatabase.java", List.of(
            "Preserve every administrator-owned setting and every retained receiver activity row and event ID",
            "Preserve every Activity event identity-member relationship and conventional Activity summary",
            "Repair recoverable direct format-25 row damage before rebuilding the Activity tables",
            "Allow exact radio uninhibit, radio inhibit, and their acknowledgement event types",
            "Keep existing Activity action/time indexes, retention, pruning, identity, and encryption behavior unchanged",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_27 = new FormatDescriptor(27, "single-administrator-account-v1",
        "One fixed administrator and USER-only managed web accounts", FORMAT_27_FINGERPRINT, Map.of(),
        List.of("main format 27"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format27TestDatabase.java", List.of(
            "Preserve every primary and managed account, password verifier, preference document, timestamp, and revision",
            "Keep the fixed primary administrator as the only ADMIN-tier account",
            "Convert each non-primary ADMIN account to USER without changing its credential or preferences",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_28 = new FormatDescriptor(28, "remote-p25-source-v1",
        "Saved remote P25 bitstream source configuration", FORMAT_28_FINGERPRINT, Map.of(),
        List.of("main format 28"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format28TestDatabase.java", List.of(
            "Preserve every usable existing saved channel and application setting unchanged",
            "Repair or default only recoverable direct format-27 damage and report exact counts",
            "Keep existing channels local; do not infer remote sender or feed identities",
            "Allow an explicitly configured P25 trunked channel to persist stable sender and feed UUIDs plus frequency",
            "Keep connection, session, stream, and generation identifiers out of persisted configuration",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_29 = new FormatDescriptor(29, "recording-mode-setup-v1",
        "Dedicated recording-mode setup choice", FORMAT_29_FINGERPRINT, Map.of(),
        List.of("main format 29"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format29TestDatabase.java", List.of(
            "Preserve the recording mode and every other usable portable preference unchanged",
            "Preserve existing wizard progress and carry over the new Recordings step",
            "Show Managed Recordings as the recommended choice only during fresh setup",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_30 = new FormatDescriptor(30, "encrypted-activity-indexes-v1",
        "Sparse encrypted Activity owner/time indexes", FORMAT_30_FINGERPRINT, Map.of(),
        List.of("main format 30"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format30TestDatabase.java", List.of(
            "Preserve every retained Activity row and event ID unchanged",
            "Add sparse encrypted-only saved-channel and radio-system time indexes",
            "Keep clear and unfiltered Activity storage and indexes unchanged",
            "Repair only bounded current-component damage when format 29 is the selected source",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_31 = new FormatDescriptor(31, "personal-theme-hue-preferences-v8",
        "Per-user original palette or custom theme hue", FORMAT_31_FINGERPRINT, Map.of(),
        List.of("main format 31"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format31TestDatabase.java", List.of(
            "Preserve every usable account, credential, personal setting, table layout, and receiver setting",
            "Add a null appearance hue so existing users begin with the original palette",
            "Allow each user to save a custom integer hue from 0 through 359",
            "Default only malformed or oversized per-user preference documents",
            "Rebase an unusable preference revision without discarding usable personal settings",
            "Reset only the necessary cached table layouts if adding the hue would exceed the unchanged storage limit"));

    private static final FormatDescriptor FORMAT_32 = new FormatDescriptor(32, "canonical-p25-subscriber-v1",
        "Canonical P25 subscriber and observed working-address format", FORMAT_32_FINGERPRINT, Map.of(),
        List.of("main format 32"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format32TestDatabase.java", List.of(
            "Preserve every administrator-owned Alias without converting local radio-ID matchers",
            "Start canonical P25 subscriber, WUID observation, and canonical Alias matcher storage empty",
            "Retain best-effort WUID observations only from new qualified registration or affiliation evidence",
            "Keep existing receiver activity and identity history without inferring historical assignments"));

    private static final FormatDescriptor FORMAT_33 = new FormatDescriptor(33, "source-working-evidence-index-v1",
        "Sparse source Working-ID evidence lookup index", FORMAT_33_FINGERPRINT, Map.of(),
        List.of("main format 33"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format33TestDatabase.java", List.of(
            "Preserve every retained receiver activity event and identity relationship unchanged",
            "Add one sparse covering index for qualified source Working-ID alias evidence",
            "Keep every administrator-owned configuration, credential, and personal setting unchanged"));

    private static final FormatDescriptor FORMAT_34 = new FormatDescriptor(34, "receiver-evidence-accounting-v2",
        "Corrected prospective receiver identity and observation accounting", FORMAT_33_FINGERPRINT, Map.of(),
        List.of("main format 34"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format34TestDatabase.java", List.of(
            "Preserve every administrator-owned configuration, credential, and personal setting unchanged",
            "Preserve retained history without guessing missing radio attribution or reception timestamps",
            "Apply corrected identity types, late conventional attribution, and fresh site-fact semantics to new observations",
            "Keep database-generated references at their full SQLite width and classify future statistics drops",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_35 = new FormatDescriptor(35, "source-name-display-preferences-v9",
        "Per-user Talker Alias, Source Alias, or combined source-name display", FORMAT_33_FINGERPRINT, Map.of(),
        List.of("main format 35"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format35TestDatabase.java", List.of(
            "Preserve every usable account, credential, personal setting, table layout, and receiver setting",
            "Prefer Talker Alias with Source Alias fallback for existing and new users",
            "Allow each user to prefer Source Alias or show both distinct names",
            "Default only malformed or oversized per-user preference documents",
            "Rebase an unusable preference revision without discarding usable personal settings",
            "Reset only the necessary cached table layouts if adding the choice exceeds the unchanged storage limit",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_36 = new FormatDescriptor(36, "live-channel-sort-preferences-v10",
        "Per-user Live calls sorting method", FORMAT_33_FINGERPRINT, Map.of(),
        List.of("main format 36"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format36TestDatabase.java", List.of(
            "Preserve every usable account, credential, personal setting, and receiver setting",
            "Default Live calls sorting to order appeared for active-only views and LCN for views with idle rows",
            "Allow each user to save LCN, order appeared, or frequency sorting independently of the row filter",
            "Default only malformed or oversized per-user preference documents",
            "Rebase an unusable preference revision without discarding usable personal settings",
            "Reset only necessary cached table layouts if adding the sort method exceeds the unchanged storage limit"));

    private static final FormatDescriptor FORMAT_37 = new FormatDescriptor(37, "identity-retention-index-v1",
        "Fast radio history cleanup", FORMAT_37_FINGERPRINT, Map.of(),
        List.of("main format 37"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format37TestDatabase.java", List.of(
            "Preserve every retained activity row, identity relationship, and counter unchanged",
            "Add one identity-first index for bounded retention and foreign-key checks",
            "Keep every administrator-owned configuration, credential, and personal setting unchanged"));

    private static final FormatDescriptor FORMAT_38 = new FormatDescriptor(38, "covering-activity-lookups-v1",
        "Covering identity-evidence and saved-channel activity indexes", FORMAT_38_FINGERPRINT, Map.of(),
        List.of("main format 38"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format38TestDatabase.java", List.of(
            "Preserve every retained receiver activity event, event ID, and identity relationship unchanged",
            "Replace four existing lookup indexes with covering equivalents in the same ordering",
            "Add one narrow event/channel index without changing retained rows or foreign-key parent keys",
            "Keep every administrator-owned configuration, credential, and personal setting unchanged"));

    private static final FormatDescriptor FORMAT_39 = new FormatDescriptor(39, "covered-local-alias-evidence-v1",
        "Stored member observation channels and local-address evidence indexes", FORMAT_39_FINGERPRINT, Map.of(),
        List.of("main format 39"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format39TestDatabase.java", List.of(
            "Preserve every retained event, member relationship, identity, and administrator-owned setting",
            "Copy each member's immutable observation channel from its existing parent event",
            "Enforce the event/channel relationship with a unique parent index and composite foreign key",
            "Add member channel/address and positive P25 local-address covers while preserving Activity order"));

    private static final FormatDescriptor FORMAT_40 = new FormatDescriptor(40, "positive-local-address-evidence-v1",
        "Positive retained source and target local-address covering indexes", FORMAT_40_FINGERPRINT, Map.of(),
        List.of("main format 40"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format40TestDatabase.java", List.of(
            "Preserve every retained Activity row, member channel, identity relationship, and allocator unchanged",
            "Add two sparse covering source and target local-address indexes for identity name search",
            "Keep existing time ordering, Working-ID evidence, ownership, and retention behavior unchanged",
            "Preserve every administrator-owned configuration, credential, and personal setting unchanged"));

    private static final FormatDescriptor FORMAT_41 = new FormatDescriptor(41, "filtered-activity-lookup-v1",
        "Target event-type and channel frequency Activity covering indexes", FORMAT_41_FINGERPRINT, Map.of(),
        List.of("main format 41"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format41TestDatabase.java", List.of(
            "Add two sparse Activity indexes for target event-type and channel frequency lookups",
            "Preserve every existing schema definition, retained row, relationship, and allocator unchanged",
            "Keep existing Activity time/ID ordering, ownership, and bounded retention behavior unchanged",
            "Preserve every administrator-owned configuration, credential, and personal setting unchanged"));

    private static final FormatDescriptor FORMAT_42 = new FormatDescriptor(42, "covered-target-identity-cleanup-v1",
        "Covering target identity foreign-key lookup", FORMAT_42_FINGERPRINT, Map.of(),
        List.of("main format 42"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format42TestDatabase.java", List.of(
            "Rebuild one existing target/time index with the complete target identity foreign-key values",
            "Keep the same index count, partial predicate, and Activity time/ID ordering",
            "Preserve every retained row, identity relationship, and allocator unchanged",
            "Preserve every administrator-owned configuration, credential, and personal setting unchanged",
            "If selected-source Activity or statistics are damaged, discard that receiver-history component; " +
                "preserve usable configuration, accounts and recordings"));

    private static final FormatDescriptor FORMAT_43 = new FormatDescriptor(43, "personal-live-row-density-v1",
        "Personal Live row density", FORMAT_43_FINGERPRINT, Map.of(),
        List.of("main format 43"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format43TestDatabase.java", List.of(
            "Preserve usable personal preferences and add Normal Live row density with an incremented preference revision",
            "Rebase unusable or exhausted preference revisions while preserving usable personal settings",
            "Default only malformed or oversized preference documents and remove only necessary cached layouts at the storage bound",
            "Preserve every administrator setting, credential, retained row, identity relationship, and allocator",
            "Repair directly selected format-42 components with the existing bounded recovery policy"));

    private static final FormatDescriptor FORMAT_44 = new FormatDescriptor(44, "long-alias-list-names-v1",
        "Alias List names up to 128 characters", FORMAT_44_FINGERPRINT, Map.of(),
        List.of("main format 44"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format44TestDatabase.java", List.of(
            "Widen only the Alias List name constraint from 25 to 128 characters",
            "Preserve every existing name, Alias List ID, Alias and channel assignment without truncating or renaming",
            "Preserve recording and streaming policies, scan-list routes, retained rows, credentials and personal settings",
            "Preserve every allocator high-water mark and foreign-key relationship unchanged",
            "Repair directly selected format-43 configuration components with the existing bounded recovery policy"));

    private static final FormatDescriptor FORMAT_45 = new FormatDescriptor(45, "consolidated-p25-home-radio-v1",
        "One radio identity for matching P25 home and serving systems", FORMAT_45_FINGERPRINT, Map.of(),
        List.of("main format 45"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format45TestDatabase.java", List.of(
            "Normalize ordinary P25 radios to their exact serving WACN and System ID without inventing canonical subscriber evidence",
            "Physically consolidate matching home-system duplicates and preserve retained Activity, counters and relationships",
            "Preserve accepted historical role credits and independent system totals without guessing unrecorded call overlap",
            "Keep different home identities and ambiguous retained foreign Working-ID evidence separate",
            "Preserve every administrator configuration, credential, personal setting and allocator high-water mark",
            "Rebuild only the resolved Activity view to use stored home identity keys; change no table or index and reset or drop no retained history"));

    private static final FormatDescriptor FORMAT_46 = new FormatDescriptor(46, "saved-trunked-discovery-identity-v1",
        "Receiver-confirmed discovery identity stored with its saved channel", FORMAT_45_FINGERPRINT, Map.of(),
        List.of("main format 46"),
        "src/test/java/io/github/dsheirer/database/upgrade/Format46TestDatabase.java", List.of(
            "Preserve all saved channels and other administrator configuration, credentials, preferences and retained history",
            "Treat an absent saved DMR or NXDN discovery identity as unknown; do not infer identity from retained history",
            "Store future receiver-confirmed discovery identity in the existing channel document without another table or relationship",
            "Keep format-45 schema unchanged and require the authoritative format marker for this shared semantic layout"));

    private static final FormatDescriptor FORMAT_47 = new FormatDescriptor(47, "topic-alerts-v1",
        "Receiver-owned alert topics, guest enrollment, history, and durable delivery", "46929f208c709cd3efabe7bcde84d88cf479ed053888437a9a5e6ff6f68891d0", Map.of(),
        List.of("main format 47"), "src/test/java/io/github/dsheirer/database/upgrade/Format47TestDatabase.java", List.of(
            "Preserve all existing administrator configuration, credentials, personal preferences, and receiver history",
            "Create explicit topic, rule, anonymous device, membership, enrollment, alert-message, and delivery storage",
            "Start notification delivery disabled and the built-in Administrator alerts topic hidden",
            "Bound guest enrollment, retained alert history and pending delivery; do not infer prior subscriptions"));

    private static final FormatDescriptor FORMAT_48 = new FormatDescriptor(48, "topic-alerts-source-family-v2",
        "Source protocol family scope and retired personal notification suppression", "1da5a9684c9b8496bfbf238898966c7a824e4eeddafe70820ea1f2363d22ce37", Map.of(),
        List.of("main format 48"), "src/test/java/io/github/dsheirer/database/upgrade/Format48TestDatabase.java", List.of(
            "Preserve device and pairing ownership, topic choices, subscription expiry, alert history and delivery lifecycle",
            "Drop retired personal pause, quiet hours and time zones; preserve custom rule schedules and their time zones",
            "Keep existing rule scopes unchanged; absent protocol_family matches all source decoder families"));

    private static final FormatDescriptor FORMAT_49 = new FormatDescriptor(49, "topic-alert-action-snapshots-v1",
        "Optional popup actions retain a canonical event destination independently of notification taps", "18d031a2432381b25ffd9a015b436ee23277d7592129d7b42bab6c74f7825d73", Map.of(),
        List.of("main format 49"), "src/test/java/io/github/dsheirer/database/upgrade/Format49TestDatabase.java", List.of(
            "Preserve every prior configuration, account, credential, topic, membership, retained message and delivery state",
            "Snapshot action kind and optional canonical entity reference on each existing bounded alert message; never store an arbitrary action URL",
            "Preserve prior Listen popup behavior explicitly; missing rule flags follow the old click_action and existing valid boolean flags remain unchanged",
            "Start the new built-in popup-action setting disabled; refuse malformed premature flags rather than coerce or guess"));

    private static final FormatDescriptor FORMAT_50 = new FormatDescriptor(50, "tone-activity-v1",
        "Ordered encoded and audio-detected tone Activity", "647986ceed39f192239e2a7d74a8032543e1f3832a5e78701658edfcfef49cfc", Map.of(),
        List.of("main format 50"), "src/test/java/io/github/dsheirer/database/upgrade/Format50TestDatabase.java", List.of(
            "Preserve all configuration, credentials, personal preferences, retained observations, relationships, counters and allocators",
            "Add prospective optional tone context and ordered facts without relabeling old Activity or radio pages",
            "Keep audio inference distinct from codec-provided tone symbols; keep RF carrier and audio frequency separate",
            "Follow detailed Activity retention and bounded child-first cleanup; infer no historical tones"));

    private static final FormatDescriptor FORMAT_51 = new FormatDescriptor(51, "analog-alias-activity-v1",
        "Prospective analog Alias calls and assigned-number discovery", "b4b1c36f41af9139c4cd62fdfb092ed7b50cf29974fffae845d6084cc295a4d7", Map.of(),
        List.of("main format 51"), "src/test/java/io/github/dsheirer/database/upgrade/Format51TestDatabase.java", List.of(
            "Preserve configuration, digital Alias totals, receiver history, relationships and allocators",
            "Extend Alias activity to AM/NBFM exact and range assignments with explicit reset boundaries",
            "Start list/channel/assigned-number counters empty without inventing historical alias matches"));

    private static final FormatDescriptor FORMAT_52 = new FormatDescriptor(52, "nominal-pcm-tone-method-v2",
        "AMBE+2 frequencies for new audio-detected paging tones", "4b8bb01a7b346866f0af8dadc087f680a30bfe310aeeaef2c28d8f282ba00d41", Map.of(),
        List.of("main format 52"), "src/test/java/io/github/dsheirer/database/upgrade/Format52TestDatabase.java", List.of(
            "Preserve every configuration, credential, observation, relationship, counter and allocator",
            "Retain all previously stored tone frequencies and encoded symbols unchanged",
            "Use AMBE+2 frequencies for newly detected tones without rewriting existing tone history"));

    private static final FormatDescriptor FORMAT_53 = new FormatDescriptor(53, "database-receiver-settings-v1",
        "Database-owned Remote Links, paging-tone and voice-enhancement settings", FORMAT_52.fingerprint(), Map.of(),
        List.of("main format 53"), "src/test/java/io/github/dsheirer/database/upgrade/Format53TestDatabase.java", List.of(
            "Preserve every valid existing configuration, credential, observation, relationship, counter and allocator",
            "Require distinct typed Remote Links, paging-tone and voice-enhancement application_settings rows",
            "Initialize absent rows only during fresh creation or the adjacent migration; refuse malformed saved values",
            "Keep startup validation-only and preserve these settings through database imports and replacement"));

    private static final FormatDescriptor FORMAT_54 = new FormatDescriptor(54, "profile-json-settings-import-v1",
        "Profile-scoped legacy JSON receiver settings import", FORMAT_53.fingerprint(), Map.of(),
        List.of("main format 54"), "src/test/java/io/github/dsheirer/database/upgrade/Format54TestDatabase.java", List.of(
            "Preserve every existing SQLite setting, credential, observation, relationship and allocator",
            "Import missing legacy receiver settings from explicitly profile-scoped input before defaults are created",
            "Never read neighboring files for SQLite-only imports; preserve original JSON files",
            "Require explicit reviewed recovery before replacing any earlier defaulted receiver settings"));

    private static final FormatDescriptor FORMAT_55 = new FormatDescriptor(55, "call-tone-annotations-v1",
        "Call-owned digital and analog tone evidence", "abcf67ea57618a57c37963dfef0674a8eead6cbb02e9a55f6f687b8512102b60", Map.of(),
        List.of("main format 55"), "src/test/java/io/github/dsheirer/database/upgrade/Format55TestDatabase.java", List.of(
            "Preserve configuration, call classifications, observations, counters, relationships and allocators",
            "Keep historical standalone tone observations without guessing original calls",
            "Attach prospective tone evidence to exact original calls and preserve encoded metadata",
            "Default absent analog CTCSS selection to disabled; CTCSS controls squelch only"));

    private static final FormatDescriptor FORMAT_56 = new FormatDescriptor(56, "retired-audio-options-v1",
        "Retire application-managed voice enhancement and continuous gain settings", FORMAT_55.fingerprint(), Map.of(),
        List.of("main format 56"), "src/test/java/io/github/dsheirer/database/upgrade/Format56TestDatabase.java", List.of(
            "Preserve active Remote Links, paging-tone, recording and streaming settings and all receiver history",
            "Drop the retired voice-enhancement setting and exact portable continuous-gain preference with declared counts",
            "Keep historical format-53 through format-55 settings contracts frozen and require explicit migration",
            "Never load unused legacy model-selection files or repair database settings during runtime startup"));

    private static final FormatDescriptor FORMAT_57 = new FormatDescriptor(57, "analog-paging-frequencies-v1",
        "Expanded analog paging nominal frequencies", FORMAT_56.fingerprint(), Map.of(),
        List.of("main format 57"), "src/test/java/io/github/dsheirer/database/upgrade/Format57TestDatabase.java", List.of(
            "Preserve every setting, call classification, tone fact, counter, relationship and allocator",
            "Admit additional QCII and Plectron nominal single-tone frequencies for prospective analog PCM evidence",
            "Keep P25 Phase 1 method 3 and encoded digital evidence unchanged; never renormalize retained tones",
            "Require the format marker for this unchanged-DDL semantic contract"));

    private static final FormatDescriptor FORMAT_58 = new FormatDescriptor(58, "source-call-references-v1",
        "Exact source call references for Activity and alerts", "e09282473478f52c09c9564b205b09adc4f8cb04c2c4f8250c28112f401d1693", Map.of(),
        List.of("main format 58"), "src/test/java/io/github/dsheirer/database/upgrade/Format58TestDatabase.java", List.of(
            "Preserve all configuration, retained Activity, alert messages, delivery state, counters and allocators",
            "Add optional canonical source call UUIDs and sparse lookup indexes to existing Activity and alert message tables",
            "Leave historical call references unknown without timestamp or radio-identity matching",
            "Keep Activity and alerts independently retained; recording relationships remain in their separate catalog"));

    private static final FormatDescriptor FORMAT_59 = new FormatDescriptor(59, "activity-call-duration-v1",
        "Accepted call length in Activity", "ff886887b8cd41f75a4b6498e38f6b9a3e4acea2b2de878e13d774560334701e", Map.of(),
        List.of("main format 59"), "src/test/java/io/github/dsheirer/database/upgrade/Format59TestDatabase.java", List.of(
            "Preserve all configuration, retained Activity, exact source references, relationships, counters and allocators",
            "Add nullable duration milliseconds to existing Activity call rows; keep historical timing unknown",
            "Use shared accepted call timing only, without reconstructing duration from recordings or adjacent events"));

    private static final FormatDescriptor FORMAT_60 = new FormatDescriptor(60, "shared-activity-message-definitions-v1",
        "Shared Activity message names, meanings and protocol support", "783659af6211d4fdf7efcec85a0cea0882555aae5a3810ee6c4a1a041dbbbd85", Map.of(),
        List.of("main format 60"), "src/test/java/io/github/dsheirer/database/upgrade/Format60TestDatabase.java", List.of(
            "Preserve every setting, observation, relationship, counter, exact call reference and allocator",
            "Store shared action and event definitions in one bounded SQLite catalogue",
            "Admit prospective radio control commands and responses without reclassifying historical generic messages",
            "Add zero-initialized command counters to existing signaling summaries and buckets"));

    private static final FormatDescriptor FORMAT_61 = new FormatDescriptor(61, "account-tour-dismissal-history-v1",
        "Tour dismissal history owned by each web account", "e4175ae34ade87991411eb040dbc260dde188c0b8b3969693d03a2d4f77284f4", Map.of(),
        List.of("main format 61"), "src/test/java/io/github/dsheirer/database/upgrade/Format61TestDatabase.java", List.of(
            "Preserve every account, credential, preference, setting, retained row, relationship and allocator",
            "Add one bounded account-owned tour dismissal table with exact guide IDs and highest dismissed versions",
            "Begin history empty without guessing browser-local state; deleting an account cascades to its history"));

    private static final FormatDescriptor FORMAT_62 = new FormatDescriptor(62, "account-automatic-page-guides-v1",
        "Automatic page-guide preference owned by each web account", FORMAT_61.fingerprint(), Map.of(),
        List.of("main format 62"), "src/test/java/io/github/dsheirer/database/upgrade/Format62TestDatabase.java", List.of(
            "Convert usable version-11 personal preferences to version 12 and enable automatic page guides",
            "Preserve all non-layout personal settings, credentials, account timestamps and tour dismissal history",
            "Increment each preference revision once; default unusable components and count necessary cached-layout trimming",
            "Require the format marker for this unchanged-DDL semantic contract"));

    private static final FormatDescriptor FORMAT_63 = new FormatDescriptor(63, "configuration-history-pair-v1",
        "Independent configuration and retained receiver activity databases",
        io.github.dsheirer.database.ConfigurationHistoryDatabase.FORMAT_63_CONFIGURATION_FINGERPRINT, Map.of(),
        List.of("main format 63"), "src/test/java/io/github/dsheirer/database/upgrade/Format63TestDatabase.java", List.of(
            "Preserve every configuration component, historical row, counter, relationship and allocator",
            "Extract configuration before converting the original file into its activity companion",
            "Remove configuration-to-history cascades and retain historical owner context until scheduled expiry",
            "Require exact matching role schemas, format markers and profile identity for both files"));

    private static final FormatDescriptor FORMAT_64 = new FormatDescriptor(64, "receiver-nicknames-v1",
        "Administrator-owned receiver nicknames independent of tuner configuration", FORMAT_63.fingerprint(), Map.of(),
        List.of("main format 64"), "src/test/java/io/github/dsheirer/database/upgrade/Format64TestDatabase.java", List.of(
            "Preserve every setting, configuration component, historical row, relationship and allocator",
            "Initialize one bounded empty receiver nickname map without guessing names from device configuration",
            "Keep the unchanged activity role at its exact format-63 contract; require the matching profile identity",
            "Require the global format marker for the new configuration semantics"));

    private static final FormatDescriptor FORMAT_65 = new FormatDescriptor(65, "account-call-display-hangtime-v1",
        "Call display hangtime owned by each web account", FORMAT_64.fingerprint(), Map.of(),
        List.of("main format 65"), "src/test/java/io/github/dsheirer/database/upgrade/Format65TestDatabase.java", List.of(
            "Convert usable version-12 personal preferences to version 13 with a five-second call display hangtime",
            "Preserve all other personal settings, credentials, account timestamps, receiver configuration and retained history",
            "Increment each preference revision once; default unusable documents and trim only necessary cached layouts",
            "Keep the unchanged activity role and require the global format marker for the new configuration semantics"));

    private static final FormatDescriptor FORMAT_66 = new FormatDescriptor(66, "account-recording-click-mode-v1",
        "Recording click action owned by each web account", FORMAT_65.fingerprint(), Map.of(),
        List.of("main format 66"), "src/test/java/io/github/dsheirer/database/upgrade/Format66TestDatabase.java", List.of(
            "Convert usable version-13 personal preferences to version 14 with queue as the recording click action",
            "Preserve all other personal settings, credentials, account timestamps, receiver configuration and retained history",
            "Increment each preference revision once; default unusable documents and trim only necessary cached layouts",
            "Keep the unchanged activity role and require the global format marker for the new configuration semantics"));

    private static final FormatDescriptor FORMAT_67 = new FormatDescriptor(67, "account-workspace-display-v1",
        "Live workspace, P25 visualizer and tuner display choices owned by each web account", FORMAT_66.fingerprint(), Map.of(),
        List.of("main format 67"), "src/test/java/io/github/dsheirer/database/upgrade/Format67TestDatabase.java", List.of(
            "Convert usable version-14 personal preferences to version 15 with explicit workspace display defaults",
            "Preserve all other personal settings, credentials, account timestamps, receiver configuration and retained history",
            "Increment each preference revision once; default unusable documents and trim only necessary cached layouts",
            "Keep the unchanged activity role and require the global format marker for the new configuration semantics"));

    private static final FormatDescriptor FORMAT_68 = new FormatDescriptor(68, "remote-link-destinations-v1",
        "Independent Remote Link destinations with stable administrator-owned identities", FORMAT_67.fingerprint(), Map.of(),
        List.of("main format 68"), "src/test/java/io/github/dsheirer/database/upgrade/Format68TestDatabase.java", List.of(
            "Convert the single outbound connection into a bounded destination list with one stable identity",
            "Preserve the existing host, credentials, enable state and selected feeds exactly, including disabled configuration",
            "Preserve every other setting, account, retained observation, relationship and allocator",
            "Keep the unchanged activity role and require the global format marker for the new configuration semantics"));

    private static final FormatDescriptor FORMAT_69 = new FormatDescriptor(69, "activity-encryption-state-v1",
        "Explicit clear, encrypted and unknown Activity state", FORMAT_68.fingerprint(), Map.of(),
        List.of("main format 69"), "src/test/java/io/github/dsheirer/database/upgrade/Format69TestDatabase.java", List.of(
            "Preserve every Activity event, event ID, exact call link, child relationship, counter and allocator",
            "Replace the binary Activity flag with explicit unknown, clear and encrypted states",
            "Retain confirmed encryption and explicit encrypted-call signaling; leave other historical flags unknown",
            "Preserve all administrator configuration, credentials, recording files and the separate recording catalog"));

    private static final FormatDescriptor FORMAT_70 = new FormatDescriptor(70, "call-owned-voice-activity-v1",
        "Call-owned prospective voice activity without duplicate active-channel history", FORMAT_69.fingerprint(), Map.of(),
        List.of("main format 70"), "src/test/java/io/github/dsheirer/database/upgrade/Format70TestDatabase.java", List.of(
            "Enrich new exact voice calls instead of retaining their same-call active-channel snapshots",
            "Preserve every historical Activity row, identity relationship, exact call link, counter and allocator",
            "Keep independent signaling and data activity without guessing historical call associations",
            "Preserve configuration, credentials, recordings, schema objects and planner statistics"));

    private static final FormatDescriptor FORMAT_71 = new FormatDescriptor(71, "retired-mp3-normalization-v1",
        "Retired MP3 normalization without a second audio gain stage", FORMAT_70.fingerprint(), Map.of(),
        List.of("main format 71"), "src/test/java/io/github/dsheirer/database/upgrade/Format71TestDatabase.java", List.of(
            "Remove only the retired MP3 normalization preference from its exact portable preference node",
            "Preserve every unrelated preference and its timestamp, setting, credential, recording and retained observation",
            "Advance both matching format markers without scanning or rewriting Activity rows or indexes"));

    private static final FormatDescriptor FORMAT_72 = new FormatDescriptor(72, "live-decode-column-preferences-v16",
        "Live decode quality controlled by column visibility", FORMAT_71.fingerprint(), Map.of(),
        List.of("main format 72"), "src/test/java/io/github/dsheirer/database/upgrade/Format72TestDatabase.java", List.of(
            "Remove the two retired personal decode-quality switches and increment each preference revision once",
            "Preserve all other personal choices, accounts, credentials, receiver settings and retained history",
            "Update bounded configuration only without scanning or rewriting Activity rows or indexes"));

    private static final FormatDescriptor FORMAT_73 = new FormatDescriptor(73, "carrier-bsi-v1",
        "Source-scoped BSI with actual reception timestamps", FORMAT_72.fingerprint(), Map.of(),
        List.of("main format 73"), "src/test/java/io/github/dsheirer/database/upgrade/Format73TestDatabase.java", List.of(
            "Preserve learned control callsigns without inventing reception times",
            "Keep voice and control BSI distinct by carrier; rename current CWID tags and icon to BSI",
            "Preserve configuration, calls, counters, recordings and unaffected history indexes"));

    private static final FormatDescriptor FORMAT_74 = new FormatDescriptor(74, "p25-denial-reasons-v1",
        "Raw P25 denial reasons with explicit vendor selection", FORMAT_73.fingerprint(), Map.of(),
        List.of("main format 74"), "src/test/java/io/github/dsheirer/database/upgrade/Format74TestDatabase.java", List.of(
            "Preserve every historical Activity row without guessing missing denial reasons",
            "Add optional raw reason codes and vendor-specific selection to new denial entries",
            "Preserve all settings, counters, recordings and event/index b-trees"));

    private static final FormatDescriptor FORMAT_75 = new FormatDescriptor(75, "p25-regroup-types-v1",
        "Explicit patch and simulselect grouping types", FORMAT_74.fingerprint(), Map.of(),
        List.of("main format 75"), "src/test/java/io/github/dsheirer/database/upgrade/Format75TestDatabase.java", List.of(
            "Preserve every historical patch, member and counter with its previously unknown grouping type",
            "Retain newly decoded two-way patch and one-way simulselect types explicitly",
            "Preserve settings, recordings, retained events and table/index b-trees"));

    private static final FormatDescriptor FORMAT_76 = new FormatDescriptor(76, "database-voice-keys-v1",
        "Voice encryption keys stored as ordinary configuration", FORMAT_75.fingerprint(), Map.of(),
        List.of("main format 76"), "src/test/java/io/github/dsheirer/database/upgrade/Format76TestDatabase.java", List.of(
            "Store voice encryption keys unencrypted with application settings",
            "Preserve all other settings, recordings, retained events and table/index b-trees"));

    private static final FormatDescriptor FORMAT_77 = new FormatDescriptor(77, "duplicate-audio-start-order-v1",
        "Per-channel auto-start-order preference for duplicate audio",
        io.github.dsheirer.database.ConfigurationHistoryDatabase.FORMAT_77_CONFIGURATION_FINGERPRINT, Map.of(),
        List.of("main format 77"), "src/test/java/io/github/dsheirer/database/upgrade/Format77TestDatabase.java", List.of(
            "Preserve every channel and auto-start position; begin audio-order preference disabled",
            "Preserve settings, recordings, retained events and table/index b-trees",
            "Add one explicit channel boolean without scanning or rewriting receiver Activity"));

    private static final FormatDescriptor FORMAT_78 = new FormatDescriptor(78, "broadcastify-health-reporting-v1",
        "Saved Broadcastify Calls health reporting choices", FORMAT_77.fingerprint(), Map.of(),
        List.of("main format 78"), "src/test/java/io/github/dsheirer/database/upgrade/Format78TestDatabase.java", List.of(
            "Preserve the exact saved JSON and explicit reporting choice for both Broadcastify Calls providers",
            "An absent reporting choice remains enabled without a configuration backfill",
            "Advance matching role markers without changing tables, indexes, retained history or outbound reports"));

    private static final FormatDescriptor FORMAT_79 = new FormatDescriptor(79, "notification-connectors-v1",
        "Local notification connectors and shared topic destinations",
        io.github.dsheirer.database.ConfigurationHistoryDatabase.FORMAT_79_CONFIGURATION_FINGERPRINT, Map.of(),
        List.of("main format 79"), "src/test/java/io/github/dsheirer/database/upgrade/Format79TestDatabase.java", List.of(
            "Preserve topics, rules, Direct browser subscriptions, VAPID keys, management ownership and alert history",
            "Retire hosted registrations and pairing; cancel hosted pending work without sending external requests",
            "Replace the bounded destination and delivery tables; preserve every receiver Activity table and index"));

    private static final FormatDescriptor FORMAT_80 = new FormatDescriptor(80, "alias-recording-options-v1",
        "Independent per-alias codec recording and transcription choices",
        io.github.dsheirer.database.ConfigurationHistoryDatabase.CONFIGURATION_FINGERPRINT, Map.of(),
        List.of("main format 80"), "src/test/java/io/github/dsheirer/database/upgrade/Format80TestDatabase.java", List.of(
            "Begin alias codec recording disabled and transcription enabled",
            "Preserve existing audio recording choices, channels and every receiver Activity table and index",
            "Add two booleans by visiting bounded alias configuration only"));

    private static final FormatDescriptor FORMAT_81 = new FormatDescriptor(81, "emergency-acknowledgment-v1",
        "Distinct emergency alarm acknowledgment history", FORMAT_80.fingerprint(), Map.of(),
        List.of("main format 81"), "src/test/java/io/github/dsheirer/database/upgrade/Format81TestDatabase.java", List.of(
            "Preserve all configuration, Activity rows, counters, indexes and historical message meanings",
            "Admit the distinct emergency alarm acknowledgment event for new reception only",
            "Widen event and conventional last-event CHECKs and add one catalogue definition without scanning retained events"));

    private static final List<FormatDescriptor> FORMATS =
        List.of(FORMAT_2, FORMAT_3, FORMAT_4, FORMAT_5, FORMAT_6, FORMAT_7, FORMAT_8, FORMAT_9,
            FORMAT_10, FORMAT_11, FORMAT_12, FORMAT_13, FORMAT_14, FORMAT_15, FORMAT_16, FORMAT_17, FORMAT_18,
            FORMAT_19, FORMAT_20, FORMAT_21, FORMAT_22, FORMAT_23, FORMAT_24, FORMAT_25, FORMAT_26, FORMAT_27,
            FORMAT_28, FORMAT_29, FORMAT_30, FORMAT_31, FORMAT_32, FORMAT_33, FORMAT_34, FORMAT_35, FORMAT_36,
            FORMAT_37, FORMAT_38, FORMAT_39, FORMAT_40, FORMAT_41, FORMAT_42, FORMAT_43, FORMAT_44, FORMAT_45, FORMAT_46,
            FORMAT_47, FORMAT_48, FORMAT_49, FORMAT_50, FORMAT_51, FORMAT_52, FORMAT_53, FORMAT_54, FORMAT_55, FORMAT_56, FORMAT_57, FORMAT_58, FORMAT_59, FORMAT_60, FORMAT_61, FORMAT_62, FORMAT_63, FORMAT_64, FORMAT_65, FORMAT_66, FORMAT_67, FORMAT_68, FORMAT_69, FORMAT_70, FORMAT_71, FORMAT_72, FORMAT_73, FORMAT_74, FORMAT_75, FORMAT_76, FORMAT_77, FORMAT_78, FORMAT_79, FORMAT_80, FORMAT_81);

    private static final Map<Integer,FormatDescriptor> BY_VERSION = FORMATS.stream().collect(
        java.util.stream.Collectors.toUnmodifiableMap(FormatDescriptor::version, descriptor -> descriptor));
    /* Several marker-bearing semantic formats may intentionally share one DDL fingerprint. */
    private static final Map<String,List<FormatDescriptor>> BY_FINGERPRINT = formatsByFingerprint();

    /** Exact investigated states which must never be guessed into a supported format. */
    private static final Map<String,String> KNOWN_UNSUPPORTED_FINGERPRINTS = Map.of(
        "46fa0cf3e890e3b6fbf91a5b38fa0de87189c5396cce4828ee868eb07c6a5b04",
            "unreleased development schema at 7ec7b887",
        "cec72fb1e4f3438738c9187953f3a3ad84ad0ca176ac0b5b710b3173382fb834",
            "unreleased development schema at 51d33b52",
        "185142536870e4ae6ce9bc1bf55c4d21e9ece966d69cf1ad4df36cb76455093f",
            "unreleased development schema at 07125683",
        "4413598b7db3a7c4de9514fbf8ed016f45eb966d8f44b45a56477e74ef1ff578",
            "unreleased development schema at 342e8116",
        "da64bc56c921d22498b92a742151a6816979329059ccaf1893dbf7699a5f0b0e",
            "investigated pre-format-2 Alias v5/P25 v26 schema at 6c0d291b",
        "a5d19fbc8d061a457ddbae805bf3c6c97e58c87f79860baf031715a47d50da1e",
            "unpublished logical-call developer schema at 4bcc1795a",
        "391c6787c5754e92c0efc6983c759c56b5279c6ace9c86d3e01ba163ba2ee0ad",
            "unpublished logical-call developer schema at 3fffc459");

    private DatabaseFormatCatalog()
    {
    }

    /** Inspects without modifying the database. */
    public static DetectedFormat inspect(Connection connection) throws SQLException
    {
        return inspect(connection, false);
    }

    /**
     * Inspects a source that the Application Migrator can repair.  An authoritative historical marker and its exact
     * schema fingerprint select the adjacent chain; redundant subsystem markers and recoverable row invariants are
     * left to those steps.  A uniquely fingerprinted markerless historical layout still has to match its subsystem
     * metadata, while shared markerless layouts remain strict. Current-format sources relax recoverable row/content
     * invariants and retired metadata only for bounded staged repair; structural identity and the storage of any
     * authoritative format marker remain strict.
     */
    static DetectedFormat inspectForMigration(Connection connection) throws SQLException
    {
        return inspect(connection, true);
    }

    private static DetectedFormat inspect(Connection connection, boolean allowRecoverableLegacyData)
        throws SQLException
    {
        String fingerprint = SqliteSchemaValidator.fingerprint(connection);
        if(io.github.dsheirer.database.ConfigurationHistoryDatabase.isHistoryFingerprint(fingerprint))
        {
            io.github.dsheirer.database.ConfigurationHistoryDatabase.validateAdmittedRole(connection,
                io.github.dsheirer.database.ConfigurationHistorySchema.HISTORY_ROLE, fingerprint);
            int version = parseMarker(metadata(connection, FORMAT_VERSION_KEY));
            return new DetectedFormat(BY_VERSION.get(version), true);
        }
        List<FormatDescriptor> candidates = BY_FINGERPRINT.get(fingerprint);

        if(candidates == null)
        {
            if(RETIRED_FORMAT_1_FINGERPRINT.equals(fingerprint))
            {
                throw new FormatRejectionException("This VCE database predates Alpha 12. Open it in Alpha 12 and " +
                    "complete the update before using this build.");
            }
            String knownState = KNOWN_UNSUPPORTED_FINGERPRINTS.get(fingerprint);

            if(knownState != null)
            {
                throw new FormatRejectionException("Known but unsupported SQLite database format [" + knownState + "] (" +
                    fingerprint + "); add an explicit catalog entry and adjacent migration before using it");
            }

            throw new FormatRejectionException("Unrecognized SQLite database schema fingerprint (" + fingerprint + ")");
        }

        String marker = allowRecoverableLegacyData ? metadataForMigration(connection, FORMAT_VERSION_KEY) :
            metadata(connection, FORMAT_VERSION_KEY);
        boolean markerPresent = marker != null;

        if(markerPresent)
        {
            int markedVersion = parseMarker(marker);

            if(markedVersion > CURRENT_VERSION)
            {
                throw new FormatRejectionException("SQLite database format version " + markedVersion +
                    " is newer than this build supports (current " + CURRENT_VERSION + ")");
            }

            FormatDescriptor descriptor = BY_VERSION.get(markedVersion);

            if(descriptor == null)
            {
                throw new FormatRejectionException("SQLite database format marker " + markedVersion +
                    " is not registered by this build");
            }

            if(!descriptor.fingerprint().equals(fingerprint))
            {
                throw new FormatRejectionException("SQLite database format marker " + markedVersion +
                    " [" + descriptor.id() + "] does not match schema fingerprint " + fingerprint +
                    "; the database is mixed or partially migrated");
            }

            if(!allowRecoverableLegacyData)
            {
                validateMetadata(connection, descriptor);
            }
            if(!allowRecoverableLegacyData || descriptor.version() == CURRENT_VERSION)
            {
                validateInvariants(connection, descriptor, allowRecoverableLegacyData);
            }
            return new DetectedFormat(descriptor, true);
        }

        if(FORMAT_25_FINGERPRINT.equals(fingerprint) || FORMAT_28_FINGERPRINT.equals(fingerprint) ||
            FORMAT_33_FINGERPRINT.equals(fingerprint) || FORMAT_45_FINGERPRINT.equals(fingerprint) ||
            FORMAT_52.fingerprint().equals(fingerprint))
        {
            //These DDL families contain adjacent semantic formats with identical preserved row content.
            //Keep the authoritative marker requirement for the whole family, including later preference revisions
            //and otherwise repairable current-component damage, rather than guessing historical receiver semantics.
            throw new FormatRejectionException("Markerless SQLite schema fingerprint " + fingerprint +
                " is ambiguous across formats " + candidates.stream().map(format ->
                    Integer.toString(format.version())).toList() + "; an authoritative " + FORMAT_VERSION_KEY +
                " marker is required");
        }

        if(allowRecoverableLegacyData && candidates.size() == 1)
        {
            FormatDescriptor descriptor = candidates.getFirst();

            if(descriptor.version() < CURRENT_VERSION)
            {
                //Historical metadata remains part of the exact markerless format signature. A structurally unique
                //current schema can instead remove redundant retired metadata through staged administrative repair.
                validateMetadata(connection, descriptor);
            }
            validateInvariants(connection, descriptor, true);
            return new DetectedFormat(descriptor, false);
        }

        List<FormatDescriptor> matches = new ArrayList<>();
        List<String> rejections = new ArrayList<>();

        for(FormatDescriptor candidate: candidates)
        {
            try
            {
                if(!allowRecoverableLegacyData || candidate.version() != CURRENT_VERSION)
                {
                    validateMetadata(connection, candidate);
                }
                //A marker is the only safe authority for fully relaxed current-format repair when semantic formats
                //share one DDL fingerprint. Without it, require the frozen current preference generation that
                //distinguishes this semantic format, while leaving unrelated bounded current components repairable.
                if(allowRecoverableLegacyData && candidate.version() == CURRENT_VERSION)
                {
                    validateWebPreferenceGeneration(connection, candidate);
                }
                else
                {
                    validateInvariants(connection, candidate, allowRecoverableLegacyData);
                }
                matches.add(candidate);
            }
            catch(FormatRejectionException e)
            {
                rejections.add(e.getMessage());
            }
        }

        if(matches.size() == 1)
        {
            return new DetectedFormat(matches.getFirst(), false);
        }

        if(matches.isEmpty())
        {
            throw new FormatRejectionException("Markerless SQLite schema fingerprint " + fingerprint +
                " does not satisfy any matching catalog entry: " + String.join("; ", rejections));
        }

        throw new FormatRejectionException("Markerless SQLite schema fingerprint " + fingerprint +
            " is ambiguous across formats " + matches.stream().map(format -> Integer.toString(format.version()))
                .toList() + "; an authoritative " + FORMAT_VERSION_KEY + " marker is required");
    }

    /** Current catalog descriptor. */
    public static FormatDescriptor current()
    {
        return FORMAT_81;
    }

    /** Ordered manifest used by completeness tests and migration UX. */
    public static List<FormatDescriptor> formats()
    {
        return FORMATS;
    }

    /** Requires both the exact current signature and its authoritative global marker. */
    public static DetectedFormat requireCurrent(Connection connection) throws SQLException
    {
        return requireCurrentIdentity(inspect(connection));
    }

    /** Completes strict current admission after the same connection's exact source inspection. */
    static DetectedFormat requireCurrent(Connection connection, DetectedFormat detected) throws SQLException
    {
        requireCurrentIdentity(detected);
        if(!Integer.toString(detected.version()).equals(metadata(connection, FORMAT_VERSION_KEY)))
        {
            throw new FormatRejectionException("SQLite database format marker changed after source admission");
        }
        validateMetadata(connection, detected.descriptor());
        validateInvariants(connection, detected.descriptor(), false);
        return detected;
    }

    private static DetectedFormat requireCurrentIdentity(DetectedFormat detected) throws SQLException
    {
        if(detected.version() != CURRENT_VERSION)
        {
            throw new SQLException("SQLite database format " + detected.version() + " [" + detected.id() +
                "] requires migration to current format " + CURRENT_VERSION);
        }

        if(!detected.markerPresent())
        {
            throw new SQLException("Current-layout SQLite database is missing authoritative metadata [" +
                FORMAT_VERSION_KEY + "]; run the Application Migrator to adopt it safely");
        }

        return detected;
    }

    /** Writes only the whole-file format marker. Existing schema mutation remains the migrator's responsibility. */
    public static void stamp(Connection connection, int version) throws SQLException
    {
        stamp(connection, version, false);
    }

    /**
     * Stamps an intermediate migration result after its exact schema has been verified.  Redundant subsystem markers
     * and recoverable data invariants may remain until bounded repair completes. The caller validates all required
     * current invariants before committing; the public chain validates them before returning.
     */
    static DetectedFormat stampForMigration(Connection connection, int version) throws SQLException
    {
        return stamp(connection, version, true);
    }

    private static DetectedFormat stamp(Connection connection, int version, boolean allowRecoverableLegacyData)
        throws SQLException
    {
        FormatDescriptor descriptor = BY_VERSION.get(version);

        if(descriptor == null)
        {
            throw new SQLException("Cannot stamp unregistered SQLite database format version " + version);
        }

        String fingerprint = SqliteSchemaValidator.fingerprint(connection);

        boolean historyTarget = version >= 63 && version <= CURRENT_VERSION &&
            io.github.dsheirer.database.ConfigurationHistoryDatabase.historyFingerprint(version).equals(fingerprint) &&
            io.github.dsheirer.database.ConfigurationHistorySchema.HISTORY_ROLE.equals(
                io.github.dsheirer.database.ConfigurationHistorySchema.metadata(connection,
                    io.github.dsheirer.database.ConfigurationHistorySchema.ROLE_KEY));
        if(!descriptor.fingerprint().equals(fingerprint) && !historyTarget)
        {
            throw new SQLException("Cannot stamp SQLite database format " + version + " [" + descriptor.id() +
                "]: schema fingerprint is " + fingerprint + "; expected " + descriptor.fingerprint());
        }

        if(!allowRecoverableLegacyData)
        {
            validateMetadata(connection, descriptor);
        }
        if(!allowRecoverableLegacyData)
        {
            validateInvariants(connection, descriptor, false);
        }
        String existing = allowRecoverableLegacyData ? metadataForMigration(connection, FORMAT_VERSION_KEY) :
            metadata(connection, FORMAT_VERSION_KEY);

        if(existing != null)
        {
            int existingVersion = parseMarker(existing);

            if(existingVersion != version && existingVersion != version - 1)
            {
                throw new SQLException("Cannot replace SQLite database format marker " + existing + " with " +
                    version + " without an adjacent migration");
            }
        }

        try(PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO database_metadata (key, value, updated_at_ms)
            VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                value = excluded.value,
                updated_at_ms = excluded.updated_at_ms
            """))
        {
            statement.setString(1, FORMAT_VERSION_KEY);
            statement.setString(2, Integer.toString(version));
            statement.setLong(3, System.currentTimeMillis());
            statement.executeUpdate();
        }
        return new DetectedFormat(descriptor, true);
    }

    static FormatDescriptor requireVersion(int version) throws SQLException
    {
        FormatDescriptor descriptor = BY_VERSION.get(version);

        if(descriptor == null)
        {
            throw new SQLException("No registered SQLite database format version " + version);
        }

        return descriptor;
    }

    private static FormatDescriptor descriptor(int version, String id, String description, String fingerprint,
                                                SubsystemVersions versions, List<String> sourceReferences,
                                                String fixtureResource, List<String> migrationPolicy)
    {
        Map<String,String> metadata = new LinkedHashMap<>();
        metadata.put("alias_schema_version", Integer.toString(versions.alias()));
        metadata.put("configuration_schema_version", Integer.toString(versions.configuration()));
        metadata.put("settings_schema_version", Integer.toString(versions.settings()));
        metadata.put("icon_schema_version", Integer.toString(versions.icon()));
        metadata.put("p25_activity_schema_version", Integer.toString(versions.p25Activity()));
        metadata.put("trunked_site_schema_version", Integer.toString(versions.trunkedSite()));
        metadata.put("dmr_activity_schema_version", Integer.toString(versions.dmrActivity()));
        return new FormatDescriptor(version, id, description, fingerprint, Map.copyOf(metadata),
            List.copyOf(sourceReferences), fixtureResource, List.copyOf(migrationPolicy));
    }

    private static Map<String,List<FormatDescriptor>> formatsByFingerprint()
    {
        Map<String,List<FormatDescriptor>> grouped = new LinkedHashMap<>();

        for(FormatDescriptor format: FORMATS)
        {
            grouped.computeIfAbsent(format.fingerprint(), ignored -> new ArrayList<>()).add(format);
        }

        grouped.replaceAll((ignored, formats) -> List.copyOf(formats));
        return Map.copyOf(grouped);
    }

    private static void validateMetadata(Connection connection, FormatDescriptor descriptor) throws SQLException
    {
        for(Map.Entry<String,String> expected: descriptor.subsystemMetadata().entrySet())
        {
            String actual = metadata(connection, expected.getKey());

            if(!expected.getValue().equals(actual))
            {
                throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] metadata [" +
                    expected.getKey() + "] does not match expected version " + expected.getValue() +
                    "; the database is mixed or partially migrated");
            }
        }

        if(descriptor.version() >= 15)
        {
            for(String retiredKey: RETIRED_FORMAT_15_METADATA_KEYS)
            {
                if(metadata(connection, retiredKey) != null)
                {
                    throw new FormatRejectionException("SQLite schema format [" + descriptor.id() +
                        "] contains retired metadata [" + retiredKey + "]; the database is mixed or partially migrated");
                }
            }
        }
    }

    private static List<String> retiredFormat15MetadataKeys()
    {
        List<String> keys = new ArrayList<>(RETIRED_SUBSYSTEM_VERSION_KEYS);
        keys.add(RETIRED_TRUNKED_IDENTITY_BOUNDARY_KEY);
        return List.copyOf(keys);
    }

    private static void validateInvariants(Connection connection, FormatDescriptor descriptor,
                                           boolean allowRecoverableCurrentData) throws SQLException
    {
        if(descriptor.version() >= 63 && io.github.dsheirer.database.ConfigurationHistorySchema.HISTORY_ROLE.equals(
            io.github.dsheirer.database.ConfigurationHistorySchema.metadata(connection,
                io.github.dsheirer.database.ConfigurationHistorySchema.ROLE_KEY)))
        {
            io.github.dsheirer.stats.activity.ActivityMessageCatalog.validate(connection, "main", descriptor.version() >= 81 ? 79 : 78);
            return;
        }
        if(descriptor.version() >= 61)
        {
            io.github.dsheirer.database.SdrTrunkDatabaseSchema.validateWebTourDismissals(connection);
        }
        if(descriptor.version() >= 60 && descriptor.version() < 63)
        {
            io.github.dsheirer.stats.activity.ActivityMessageCatalog.validate(connection, "main", descriptor.version() >= 81 ? 79 : 78);
        }
        if(descriptor.version() >= 56)
        {
            if(descriptor.version() >= 68)
                io.github.dsheirer.database.settings.ReceiverSettingsSchema.validate(connection);
            else Format67ReceiverSettingsSchema.validate(connection);
            Format55To56DatabaseMigration.validateRetirement(connection);
        }
        else if(descriptor.version() >= 53)
        {
            Format53ReceiverSettingsSchema.validate(connection);
        }
        if(descriptor.version() >= 64)
        {
            io.github.dsheirer.database.settings.ReceiverNicknameSchema.validate(connection);
        }
        if(descriptor.version() >= 76)
        {
            io.github.dsheirer.database.settings.EncryptionKeySchema.validate(connection);
        }
        if(descriptor.version() >= 71)
        {
            Format70To71DatabaseMigration.validateRetirement(connection);
        }
        if(allowRecoverableCurrentData && descriptor.version() == CURRENT_VERSION)
        {
            //Only the staged Application Migrator uses this admission. It repairs each bounded current component
            //before the normal strict current-format validator is allowed to accept the result.
            return;
        }

        if(descriptor.version() >= 13)
        {
            try
            {
                if(descriptor.version() >= 29) io.github.dsheirer.gui.setup.SetupProgress.read(connection);
                else io.github.dsheirer.gui.setup.SetupProgress.readLegacy(connection);
            }
            catch(SQLException e) { throw new FormatRejectionException("Invalid or missing bounded setup progress"); }
        }
        if(descriptor.version() >= 14)
        {
            try { io.github.dsheirer.web.settings.SpectrumSnapSettings.read(connection); }
            catch(SQLException e) { throw new FormatRejectionException("Invalid or missing spectrum-snap country selection"); }
        }
        if(descriptor.version() >= 79)
        {
            io.github.dsheirer.alerts.TopicAlertSchema.validate(connection);
        }
        else if(descriptor.version() >= 49)
        {
            Format78TopicAlertSchema.validate(connection);
        }
        else if(descriptor.version() >= 47)
        {
            Format48TopicAlertSchema.validate(connection);
        }
        if(descriptor.version() >= 63)
        {
            io.github.dsheirer.database.ConfigurationHistoryDatabase.validateAdmittedRole(connection,
                io.github.dsheirer.database.ConfigurationHistorySchema.CONFIGURATION_ROLE, descriptor.fingerprint());
        }
        else if(descriptor.version() <= 3)
        {
            requirePositiveMetadata(connection, "p25_call_output_metrics_started_at_ms", descriptor);
            requirePositiveMetadata(connection, "all_mode_call_output_metrics_started_at_ms", descriptor);
        }
        else
        {
            requirePositiveMetadata(connection, "conventional_call_output_metrics_started_at_ms", descriptor);
            requirePositiveMetadata(connection, "trunked_logical_call_metrics_started_at_ms", descriptor);
        }

        if(descriptor.version() < 63) requirePositiveMetadata(connection, descriptor.version() >= 15 ?
            "radio_system_metrics_started_at_ms" : "trunked_identity_metrics_started_at_ms", descriptor);

        if(descriptor.version() >= 2)
        {
            long defaultScanLists = scalarLong(connection,
                "SELECT COUNT(*) FROM scan_list WHERE is_default = 1");

            if(defaultScanLists != 1)
            {
                throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] must contain exactly one " +
                    "Default scan list; found " + defaultScanLists);
            }
        }

        if(descriptor.version() >= 5)
        {
            try
            {
                if(descriptor.version() == CURRENT_VERSION)
                {
                    Format5WebStateValidator.validate(connection);
                }
                else if(descriptor.version() >= 15)
                {
                    Format5WebStateValidator.validateCurrentPolicy(connection, webPreferenceVersion(descriptor));
                }
                else
                {
                    Format5WebStateValidator.validate(connection, webPreferenceVersion(descriptor));
                }
            }
            catch(SQLException exception)
            {
                throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] " +
                    exception.getMessage(), exception);
            }
        }

        if(descriptor.version() >= 6 && descriptor.version() <= 14)
        {
            try
            {
                Format6ReceiverContextValidator.validate(connection);
            }
            catch(SQLException exception)
            {
                throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] " +
                    exception.getMessage(), exception);
            }
        }
    }

    private static void validateWebPreferenceGeneration(Connection connection, FormatDescriptor descriptor)
        throws SQLException
    {
        try
        {
            Format5WebStateValidator.validatePreferenceDocuments(connection, webPreferenceVersion(descriptor));
        }
        catch(SQLException exception)
        {
            throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] " +
                exception.getMessage(), exception);
        }
    }

    /** Keeps historical database-format validation independent from future preference revisions. */
    private static int webPreferenceVersion(FormatDescriptor descriptor)
    {
        return switch(descriptor.version())
        {
            case 5, 6 -> 1;
            case 7 -> 2;
            case 8 -> 3;
            case 9, 10, 11 -> 4;
            case 12, 13, 14 -> 5;
            case 15, 16, 17, 18, 19, 20, 21, 22 -> 6;
            case 23, 24, 25, 26, 27, 28, 29, 30 -> 7;
            case 31, 32, 33, 34 -> 8;
            case 35 -> 9;
            case 36, 37, 38, 39, 40, 41, 42 -> 10;
            case 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61 -> 11;
            case 62, 63, 64 -> 12;
            case 65 -> 13;
            case 66 -> 14;
            case 67, 68, 69, 70, 71 -> 15;
            case 72, 73, 74, 75, 76, 77, 78, 79, 80, 81 -> 16;
            default -> throw new IllegalArgumentException("No web preference version for database format " +
                descriptor.version());
        };
    }

    private static int parseMarker(String marker) throws SQLException
    {
        try
        {
            int parsed = Integer.parseInt(marker);

            if(parsed <= 0 || !Integer.toString(parsed).equals(marker))
            {
                throw new NumberFormatException("non-canonical positive integer");
            }

            return parsed;
        }
        catch(NumberFormatException e)
        {
            throw new FormatRejectionException("SQLite database metadata [" + FORMAT_VERSION_KEY + "] is not a canonical " +
                "positive integer", e);
        }
    }

    private static String metadata(Connection connection, String key) throws SQLException
    {
        return metadata(connection, key, false);
    }

    /** Allows only the replaceable update timestamp to be repaired after value/type/uniqueness identify the format. */
    private static String metadataForMigration(Connection connection, String key) throws SQLException
    {
        return metadata(connection, key, true);
    }

    private static String metadata(Connection connection, String key, boolean allowTimestampRepair)
        throws SQLException
    {
        try(PreparedStatement statement =
                connection.prepareStatement("""
                    SELECT CASE WHEN typeof(value)='text' AND length(CAST(value AS BLOB)) <= 128
                                THEN value END AS value,
                           updated_at_ms, typeof(key), typeof(value), typeof(updated_at_ms)
                    FROM database_metadata
                    WHERE key=? OR (typeof(key)<>'text' AND CAST(key AS TEXT)=?)
                    """))
        {
            statement.setString(1, key);
            statement.setString(2, key);

            try(ResultSet resultSet = statement.executeQuery())
            {
                if(!resultSet.next())
                {
                    return null;
                }
                String value = resultSet.getString(1);
                boolean invalidTimestamp = !"integer".equals(resultSet.getString(5)) ||
                    resultSet.getLong(2) <= 0;
                if(value == null || !"text".equals(resultSet.getString(3)) ||
                    !"text".equals(resultSet.getString(4)) || invalidTimestamp && !allowTimestampRepair)
                {
                    throw new FormatRejectionException("SQLite database metadata [" + key +
                        "] has invalid storage or update time");
                }
                if(resultSet.next())
                {
                    throw new FormatRejectionException("SQLite database metadata [" + key +
                        "] is duplicated across incompatible storage types");
                }
                return value;
            }
        }
    }

    private static void requirePositiveMetadata(Connection connection, String key, FormatDescriptor descriptor)
        throws SQLException
    {
        String value = metadata(connection, key);

        try
        {
            if(value == null || Long.parseLong(value) <= 0)
            {
                throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] metadata [" + key +
                    "] must be a positive timestamp");
            }
        }
        catch(NumberFormatException e)
        {
            throw new FormatRejectionException("SQLite schema format [" + descriptor.id() + "] metadata [" + key +
                "] is not a valid timestamp", e);
        }
    }

    private static long scalarLong(Connection connection, String sql) throws SQLException
    {
        try(java.sql.Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery(sql))
        {
            return resultSet.next() ? resultSet.getLong(1) : 0;
        }
    }

    /** Immutable checked-in format manifest entry. */
    public record FormatDescriptor(int version, String id, String description, String fingerprint,
                                   Map<String,String> subsystemMetadata, List<String> sourceReferences,
                                   String fixtureResource, List<String> migrationPolicy)
    {
    }

    private record SubsystemVersions(int alias, int configuration, int settings, int icon, int p25Activity,
                                     int trunkedSite, int dmrActivity)
    {
    }

    /** Result of exact, read-only catalog inspection. */
    public record DetectedFormat(FormatDescriptor descriptor, boolean markerPresent)
    {
        public int version()
        {
            return descriptor.version();
        }

        public String id()
        {
            return descriptor.id();
        }

        public String description()
        {
            return descriptor.description();
        }

        public boolean requiresMigration()
        {
            return descriptor.version() < CURRENT_VERSION || !markerPresent;
        }
    }

    /** A structurally readable database that the exact format catalog deliberately refuses. */
    public static final class FormatRejectionException extends SQLException
    {
        private FormatRejectionException(String message)
        {
            super(message);
        }

        private FormatRejectionException(String message, Throwable cause)
        {
            super(message, cause);
        }
    }
}
