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

package io.github.dsheirer.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Guards the database ownership boundary: schema definition classes own DDL, and only the startup/migrator
 * orchestrators may invoke schema creation.
 */
class SdrTrunkDatabaseDdlBoundaryTest
{
    private static final Path MAIN_SOURCE = Path.of("src", "main");
    private static final Pattern DDL = Pattern.compile(
        "(?i)\\b(?:CREATE\\s+(?:(?:UNIQUE|TEMP|TEMPORARY|VIRTUAL)\\s+)*(?:TABLE|INDEX|VIEW|TRIGGER)|" +
            "ALTER\\s+TABLE|DROP\\s+(?:TABLE|INDEX|VIEW|TRIGGER))\\b");
    private static final Pattern TEMP_VIEW_DDL = Pattern.compile("(?i)CREATE\\s+TEMP(?:ORARY)?\\s+VIEW");
    private static final Pattern SCHEMA_DDL_CALL = Pattern.compile(
        "\\b(?:(?:SdrTrunkDatabaseSchema|DmrActivitySchema|TrunkedSiteSchema|" +
            "TrunkedIdentitySchema|ReceiverActivitySchema)\\.create\\w*|" +
            "ReceiverActivitySchema\\.(?:rebuildCoveringActivityIndexes|rebuildHistoricalMemberEvidenceIndexes|" +
                "rebuildStoredMemberChannelEvidence|rebuildTargetIdentityForeignKeyIndex)|" +
            "ConfigurationHistorySchema\\.(?:createConfiguration|createHistory|separateHistoryOwners|" +
                "addAliasActivityIdentity|removeConfiguration)|" +
            "Format(?:2|4|5)SchemaSql\\.create\\w*|ManagedRecordingSchema\\.ddlForFormat)\\s*\\(");
    private static final Pattern FRESH_SCHEMA_CALL = Pattern.compile(
        "\\bSdrTrunkDatabaseStartup(?:::|\\.)createGlobalDatabase\\b");
    private static final Set<String> DDL_OWNERS = Set.of(
        "java/io/github/dsheirer/alerts/TopicAlertSchema.java",
        "java/io/github/dsheirer/stats/activity/ActivityMessageCatalog.java",
        "java/io/github/dsheirer/stats/activity/ActivityMessageSchemaMigration.java",
        "java/io/github/dsheirer/stats/activity/ToneActivitySchema.java",
        "java/io/github/dsheirer/database/SdrTrunkDatabaseSchema.java",
        "java/io/github/dsheirer/database/ConfigurationHistorySchema.java",
        "java/io/github/dsheirer/stats/activity/ReceiverActivitySchema.java",
        "java/io/github/dsheirer/stats/activity/RadioSystemSchema.java",
        "java/io/github/dsheirer/stats/activity/TrunkedIdentitySchema.java",
        "java/io/github/dsheirer/stats/activity/DmrActivitySchema.java",
        "java/io/github/dsheirer/stats/site/TrunkedSiteSchema.java",
        "java/io/github/dsheirer/record/managed/ManagedRecordingSchema.java",
        "java/io/github/dsheirer/database/upgrade/Format2To3DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format3To4DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format4SchemaSql.java",
        "java/io/github/dsheirer/database/upgrade/Format4To5DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format14To15DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format15To16DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format17To18DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format20To21DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format21To22DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format25To26DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format26To27DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format31To32DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format43To44DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format47TopicAlertSchema.java",
        "java/io/github/dsheirer/database/upgrade/Format47To48DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format48To49DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format72To73DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format78TopicAlertSchema.java",
        "java/io/github/dsheirer/database/upgrade/Format78To79DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/ManagedRecordingCatalogMigrator.java",
        "java/io/github/dsheirer/database/upgrade/Format5SchemaSql.java");
    private static final Set<String> CREATION_ORCHESTRATORS = Set.of(
        "java/io/github/dsheirer/database/SdrTrunkDatabaseStartup.java",
        "java/io/github/dsheirer/database/SdrTrunkDatabaseSchema.java",
        "java/io/github/dsheirer/database/ConfigurationHistorySchema.java",
        "java/io/github/dsheirer/stats/activity/ReceiverActivitySchema.java",
        "java/io/github/dsheirer/stats/activity/ToneActivitySchema.java",
        "java/io/github/dsheirer/database/upgrade/ConfigurationOnlyDatabaseSnapshot.java",
        "java/io/github/dsheirer/database/upgrade/Format3To4DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format4To5DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format14To15DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format15To16DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format16To17DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format17To18DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format18To19DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format19To20DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format20To21DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format21To22DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format23To24DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format25To26DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format26To27DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format29To30DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format31To32DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format32To33DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format33To34DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format34To35DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format35To36DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format36To37DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format37To38DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format38To39DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format39To40DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format40To41DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format41To42DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format43To44DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format60To61DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format62To63DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format72To73DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/Format78TopicAlertSchema.java",
        "java/io/github/dsheirer/database/upgrade/Format78To79DatabaseMigration.java",
        "java/io/github/dsheirer/database/upgrade/ManagedRecordingCatalogMigrator.java");
    // These views live only on the current read connection; their owner still cannot change persisted objects.
    private static final Set<String> TEMP_VIEW_OWNERS = Set.of(
        "java/io/github/dsheirer/stats/StatsHistoryContext.java");
    private static final Set<String> FRESH_DATABASE_CALLERS = Set.of(
        "java/io/github/dsheirer/database/SdrTrunkDatabaseBootstrap.java",
        "java/io/github/dsheirer/database/importer/LegacyXmlConfigurationImporter.java");

    @Test
    void ddlIsConfinedToSchemaAndMigrationOwners() throws IOException
    {
        List<String> violations = matchingSources((path, source) -> hasUnownedDdl(relative(path), source)).stream()
            .map(SdrTrunkDatabaseDdlBoundaryTest::relative)
            .toList();

        assertEquals(List.of(), violations,
            "Runtime stores/services must not create, repair, alter, or drop database objects");
    }

    @Test
    void readContextMayCreateOnlyConnectionLocalViews()
    {
        String owner = "java/io/github/dsheirer/stats/StatsHistoryContext.java";
        String view = "CREATE TEMP VIEW configured_channel AS SELECT * FROM configuration.configuration_channel";
        assertFalse(hasUnownedDdl(owner, view));
        assertFalse(hasUnownedDdl(owner, view.replace("TEMP", "TEMPORARY")));
        assertTrue(hasUnownedDdl(owner, view + "; CREATE TABLE persisted(id INTEGER)"));
        assertTrue(hasUnownedDdl(owner, "CREATE VIEW persisted AS SELECT 1"));
        assertTrue(hasUnownedDdl(owner, "CREATE TEMP TABLE scratch(id INTEGER)"));
        assertTrue(hasUnownedDdl(owner, "CREATE INDEX persisted ON alias(name)"));
        assertTrue(hasUnownedDdl(owner, "ALTER TABLE alias ADD COLUMN extra TEXT"));
        assertTrue(hasUnownedDdl(owner, "DROP VIEW persisted"));
        assertTrue(hasUnownedDdl("java/io/github/dsheirer/stats/OtherRuntimeStore.java", view));
    }

    @Test
    void schemaCreationHasOnlyStartupAndMigratorCallers() throws IOException
    {
        List<String> violations = matchingSources(SCHEMA_DDL_CALL).stream()
            .filter(path -> !CREATION_ORCHESTRATORS.contains(relative(path)))
            .map(SdrTrunkDatabaseDdlBoundaryTest::relative)
            .toList();

        assertEquals(List.of(), violations,
            "Fresh schema creation belongs to startup; deployed transitions belong to the Application Migrator");
    }

    @Test
    void freshSchemaEntryPointHasOnlyBootstrapAndImportCallers() throws IOException
    {
        List<String> violations = matchingSources(FRESH_SCHEMA_CALL).stream()
            .filter(path -> !FRESH_DATABASE_CALLERS.contains(relative(path)))
            .map(SdrTrunkDatabaseDdlBoundaryTest::relative)
            .toList();

        assertEquals(List.of(), violations,
            "Only first-start bootstrap and one-way import may create a fresh database");
    }

    private static List<Path> matchingSources(Pattern pattern) throws IOException
    {
        return matchingSources((path, source) -> pattern.matcher(source).find());
    }

    private static boolean hasUnownedDdl(String path, String source)
    {
        if(DDL_OWNERS.contains(path))
        {
            return false;
        }
        return DDL.matcher(source).results().anyMatch(match ->
            !TEMP_VIEW_OWNERS.contains(path) || !TEMP_VIEW_DDL.matcher(match.group()).matches());
    }

    private static List<Path> matchingSources(BiPredicate<Path,String> predicate) throws IOException
    {
        List<Path> matches = new ArrayList<>();

        try(var paths = Files.walk(MAIN_SOURCE))
        {
            for(Path path: paths.filter(Files::isRegularFile)
                .filter(SdrTrunkDatabaseDdlBoundaryTest::isSqlBearingSource).sorted().toList())
            {
                if(predicate.test(path, Files.readString(path)))
                {
                    matches.add(path);
                }
            }
        }

        return matches;
    }

    private static String relative(Path path)
    {
        return MAIN_SOURCE.relativize(path).toString().replace('\\', '/');
    }

    private static boolean isSqlBearingSource(Path path)
    {
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".java") || name.endsWith(".sql");
    }
}
