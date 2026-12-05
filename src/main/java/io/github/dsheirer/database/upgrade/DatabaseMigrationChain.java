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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Linear staged runner for the complete adjacent migration chain. */
public final class DatabaseMigrationChain
{
    private static final List<DatabaseMigrationStep> ORDERED_STEPS = List.of(
        new Format2To3DatabaseMigration(),
        new Format3To4DatabaseMigration(), new Format4To5DatabaseMigration(),
        new Format5To6DatabaseMigration(), new Format6To7DatabaseMigration(),
        new Format7To8DatabaseMigration(), new Format8To9DatabaseMigration(),
        new Format9To10DatabaseMigration(), new Format10To11DatabaseMigration(), new Format11To12DatabaseMigration(),
        new Format12To13DatabaseMigration(), new Format13To14DatabaseMigration(),
        new Format14To15DatabaseMigration(), new Format15To16DatabaseMigration(),
        new Format16To17DatabaseMigration(), new Format17To18DatabaseMigration(),
        new Format18To19DatabaseMigration(), new Format19To20DatabaseMigration(),
        new Format20To21DatabaseMigration(), new Format21To22DatabaseMigration(),
        new Format22To23DatabaseMigration(), new Format23To24DatabaseMigration(),
        new Format24To25DatabaseMigration(), new Format25To26DatabaseMigration(),
        new Format26To27DatabaseMigration(), new Format27To28DatabaseMigration(),
        new Format28To29DatabaseMigration(), new Format29To30DatabaseMigration(),
        new Format30To31DatabaseMigration(), new Format31To32DatabaseMigration(),
        new Format32To33DatabaseMigration(), new Format33To34DatabaseMigration(),
        new Format34To35DatabaseMigration(), new Format35To36DatabaseMigration(), new Format36To37DatabaseMigration(),
        new Format37To38DatabaseMigration(), new Format38To39DatabaseMigration(),
        new Format39To40DatabaseMigration(), new Format40To41DatabaseMigration(), new Format41To42DatabaseMigration(),
        new Format42To43DatabaseMigration(), new Format43To44DatabaseMigration(), new Format44To45DatabaseMigration(),
        new Format45To46DatabaseMigration(), new Format46To47DatabaseMigration(), new Format47To48DatabaseMigration(), new Format48To49DatabaseMigration(), new Format49To50DatabaseMigration(), new Format50To51DatabaseMigration(), new Format51To52DatabaseMigration(), new Format52To53DatabaseMigration(), new Format53To54DatabaseMigration(), new Format54To55DatabaseMigration(), new Format55To56DatabaseMigration(), new Format56To57DatabaseMigration(), new Format57To58DatabaseMigration(), new Format58To59DatabaseMigration(), new Format59To60DatabaseMigration(), new Format60To61DatabaseMigration(), new Format61To62DatabaseMigration(), new Format62To63DatabaseMigration(), new Format63To64DatabaseMigration(), new Format64To65DatabaseMigration(), new Format65To66DatabaseMigration(), new Format66To67DatabaseMigration(), new Format67To68DatabaseMigration(), new Format68To69DatabaseMigration(), new Format69To70DatabaseMigration(), new Format70To71DatabaseMigration(), new Format71To72DatabaseMigration(), new Format72To73DatabaseMigration(), new Format73To74DatabaseMigration(), new Format74To75DatabaseMigration(), new Format75To76DatabaseMigration(), new Format76To77DatabaseMigration(), new Format77To78DatabaseMigration(), new Format78To79DatabaseMigration(), new Format79To80DatabaseMigration(), new Format80To81DatabaseMigration());
    private static final Map<Integer,DatabaseMigrationStep> STEPS = ORDERED_STEPS.stream().collect(
        Collectors.toUnmodifiableMap(DatabaseMigrationStep::sourceVersion, Function.identity()));

    private DatabaseMigrationChain()
    {
    }

    /** Re-inspects the selected source and returns the immutable declared plan without modifying it. */
    public static PreflightReport validateSource(Connection connection,
                                                 DatabaseFormatCatalog.DetectedFormat expected) throws SQLException
    {
        DatabaseFormatCatalog.DetectedFormat actual = DatabaseFormatCatalog.inspectForMigration(connection);

        if(actual.version() != expected.version() || !actual.id().equals(expected.id()) ||
            actual.markerPresent() != expected.markerPresent())
        {
            throw new SQLException("SQLite database changed after inspection: expected [" + expected.id() +
                ", marker=" + expected.markerPresent() + "] but found [" + actual.id() + ", marker=" +
                actual.markerPresent() + "]");
        }

        return plan(actual);
    }

    /** Builds the ordered plan from the checked catalog identity without scanning every source subsystem. */
    static PreflightReport plan(DatabaseFormatCatalog.DetectedFormat source) throws SQLException
    {
        return plan(source, true);
    }

    /** Builds an owned-profile plan without inspecting physical integrity or derived history. */
    static PreflightReport planInPlace(Connection connection, DatabaseFormatCatalog.DetectedFormat source)
        throws SQLException
    {
        PreflightReport plan = plan(source, false);
        if(source.version() != DatabaseFormatCatalog.CURRENT_VERSION) return plan;
        List<StepPreflight> steps = new ArrayList<>();
        int portable = ApplicationDatabaseMigrator.inspectCurrentPortablePreferenceRepairs(connection);
        if(portable > 0)
        {
            steps.add(new StepPreflight("repair-portable-preferences", "Repair unusable portable preferences",
                source.version(), source.version(), List.of(new DatabaseMigrationEffect(
                    DatabaseMigrationEffect.Kind.RESET, "unusable portable preference components", portable,
                    "Preserve independent usable settings"))));
        }
        var administrative = CurrentDatabaseAdministrativeRepair.inspect(connection, false);
        if(administrative.requiresRepair()) steps.add(CurrentDatabaseAdministrativeRepair.preflight(administrative));
        var configuration = CurrentDatabaseBestEffortRepair.inspect(connection);
        if(configuration.requiresRepair()) steps.add(CurrentDatabaseBestEffortRepair.preflight(configuration));
        steps.addAll(plan.steps());
        return new PreflightReport(source, plan.target(), List.copyOf(steps));
    }

    private static PreflightReport plan(DatabaseFormatCatalog.DetectedFormat source,
                                        boolean includeDirectSourceRepairs) throws SQLException
    {
        List<StepPreflight> steps = new ArrayList<>();
        int version = source.version();

        while(version < DatabaseFormatCatalog.CURRENT_VERSION)
        {
            DatabaseMigrationStep step = requireStep(version);
            requireAdjacent(step);
            steps.add(new StepPreflight(step.id(), step.description(), step.sourceVersion(), step.targetVersion(),
                List.copyOf(step.declaredEffects(includeDirectSourceRepairs &&
                    step.sourceVersion() == source.version()))));
            version = step.targetVersion();
        }

        if(!source.markerPresent() && source.version() == DatabaseFormatCatalog.CURRENT_VERSION)
        {
            steps.add(markerAdoptionPreflight(source.version()));
        }

        return new PreflightReport(source, DatabaseFormatCatalog.current(), List.copyOf(steps));
    }

    /** Adds the bounded, same-schema preference sanitizer run by the Application Migrator when it may be needed. */
    static PreflightReport planForApplicationMigration(Connection connection,
                                                        DatabaseFormatCatalog.DetectedFormat source)
        throws SQLException
    {
        PreflightReport schemaPlan = plan(source);
        List<StepPreflight> steps = new ArrayList<>();
        StepPreflight preferenceRepair = new StepPreflight("repair-portable-preferences",
            "Validate and independently repair portable preference components",
            DatabaseFormatCatalog.CURRENT_VERSION, DatabaseFormatCatalog.CURRENT_VERSION,
            List.of(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.RESET,
                "unusable portable preference components", DatabaseMigrationEffect.UNKNOWN_COUNT,
                "Preserve usable entries and remove or reset only malformed, obsolete, or invalid components")));

        SqliteIdentityRepair.Inspection identityRepair = SqliteIdentityRepair.inspect(connection);
        if(source.version() < DatabaseFormatCatalog.CURRENT_VERSION && identityRepair.requiresRepair())
        {
            //Allocator damage must be repaired before historical steps create factory rows.
            steps.add(SqliteIdentityRepair.preflight(identityRepair, source.version()));
        }

        if(source.version() == DatabaseFormatCatalog.CURRENT_VERSION && currentPortablePreferencesNeedRepair(connection))
        {
            //Current-format preference repair runs before strict marker adoption.
            steps.add(preferenceRepair);
        }
        if(source.version() == DatabaseFormatCatalog.CURRENT_VERSION)
        {
            CurrentDatabaseAdministrativeRepair.Inspection administrativeRepair =
                CurrentDatabaseAdministrativeRepair.inspect(connection);
            if(administrativeRepair.requiresRepair())
            {
                steps.add(CurrentDatabaseAdministrativeRepair.preflight(administrativeRepair));
            }
            CurrentDatabaseBestEffortRepair.requireOnlyRepairableForeignKeys(connection);
            CurrentDatabaseDerivedStateRepair.attachHistoryForInspection(connection);
            CurrentDatabaseDerivedStateRepair.Inspection derivedStateRepair =
                CurrentDatabaseDerivedStateRepair.inspect(connection);
            if(derivedStateRepair.requiresRepair())
            {
                steps.add(CurrentDatabaseDerivedStateRepair.preflight(derivedStateRepair));
            }
            CurrentDatabaseBestEffortRepair.Inspection currentRepair =
                CurrentDatabaseBestEffortRepair.inspect(connection);
            if(currentRepair.requiresRepair())
            {
                steps.add(CurrentDatabaseBestEffortRepair.preflight(currentRepair));
            }
            if(identityRepair.requiresRepair())
            {
                //Current component repair first isolates JSON-unsafe owners; allocator repair then uses the retained
                //maximum. Keep the displayed plan in the same order as execution.
                steps.add(SqliteIdentityRepair.preflight(identityRepair, source.version()));
            }
        }
        steps.addAll(schemaPlan.steps());
        if(source.version() < DatabaseFormatCatalog.CURRENT_VERSION)
        {
            //Historical preference layouts reach current semantics through the chain before this final sanitizer.
            steps.add(preferenceRepair);
        }
        return new PreflightReport(schemaPlan.source(), schemaPlan.target(), List.copyOf(steps));
    }

    private static boolean currentPortablePreferencesNeedRepair(Connection connection) throws SQLException
    {
        try(PreparedStatement statement = connection.prepareStatement(
            """
            SELECT CASE WHEN typeof(settings_json)='text'
                              AND length(CAST(settings_json AS BLOB)) <= 4194304
                        THEN settings_json END AS settings_json,
                   updated_at_ms, typeof(settings_json), typeof(updated_at_ms),
                   length(CAST(settings_json AS BLOB)) AS settings_json_bytes
            FROM application_settings WHERE key='portable_java_preferences_v1'
            """);
            ResultSet resultSet = statement.executeQuery())
        {
            if(!resultSet.next())
            {
                return false;
            }

            String json = resultSet.getString(1);
            if(!"text".equals(resultSet.getString(3)) || !"integer".equals(resultSet.getString(4)) ||
                resultSet.getLong(2) <= 0 || resultSet.getLong("settings_json_bytes") > 4_194_304)
            {
                return true;
            }
            try
            {
                Format5WebStateValidator.validateCurrentPortablePreferences(json);
                return false;
            }
            catch(SQLException ignored)
            {
                //The reason may contain a preference key, so expose only the value-free declared repair action.
                return true;
            }
        }
    }

    /** Ordered immutable adjacent-step manifest. */
    public static List<StepDescriptor> steps()
    {
        return ORDERED_STEPS.stream().map(step -> new StepDescriptor(step.id(), step.description(),
            step.sourceVersion(), step.targetVersion(), List.copyOf(step.declaredEffects()))).toList();
    }

    /** Runs every required adjacent step on the caller-provided staged connection. */
    public static MigrationReport migrate(Connection connection) throws SQLException
    {
        return migrate(connection, DatabaseFormatCatalog.inspectForMigration(connection), true, ignored -> { });
    }

    /** Runs the shared chain with an already admitted source and caller-owned final validation. */
    static MigrationReport migrate(Connection connection, DatabaseFormatCatalog.DetectedFormat source,
                                   boolean repairSelectedSource, Consumer<StepDescriptor> progress)
        throws SQLException
    {
        return migrate(connection, source, repairSelectedSource, progress, step -> {});
    }

    @FunctionalInterface
    interface BeforeStep
    {
        void accept(StepDescriptor step) throws SQLException;
    }

    static MigrationReport migrate(Connection connection, DatabaseFormatCatalog.DetectedFormat source,
                                   boolean repairSelectedSource, Consumer<StepDescriptor> progress,
                                   BeforeStep beforeStep) throws SQLException
    {
        return migrate(connection, source, repairSelectedSource, progress, beforeStep,
            DatabaseFormatCatalog.CURRENT_VERSION);
    }

    /** Runs the same adjacent engine to an explicitly registered historical target for frozen-format verification. */
    static MigrationReport migrate(Connection connection, DatabaseFormatCatalog.DetectedFormat source,
                                   boolean repairSelectedSource, Consumer<StepDescriptor> progress,
                                   BeforeStep beforeStep, int targetVersion) throws SQLException
    {
        return migrate(connection, source, repairSelectedSource, progress, beforeStep, targetVersion,
            MigrationTimings.NONE);
    }

    static MigrationReport migrate(Connection connection, DatabaseFormatCatalog.DetectedFormat source,
                                   boolean repairSelectedSource, Consumer<StepDescriptor> progress,
                                   BeforeStep beforeStep, int targetVersion, MigrationTimings timings) throws SQLException
    {
        DatabaseFormatCatalog.requireVersion(targetVersion);
        if(targetVersion < source.version() || targetVersion > DatabaseFormatCatalog.CURRENT_VERSION)
        {
            throw new SQLException("Migration target " + targetVersion + " is outside the forward supported chain");
        }
        List<StepReport> reports = new ArrayList<>();
        DatabaseFormatCatalog.DetectedFormat detected = source;

        while(detected.version() < targetVersion)
        {
            DatabaseMigrationStep step = requireStep(detected.version());
            requireAdjacent(step);
            try(var phase = timings.phase("Database format " + step.sourceVersion() + " -> " +
                step.targetVersion() + ": " + step.description()))
            {
                progress.accept(new StepDescriptor(step.id(), step.description(), step.sourceVersion(),
                    step.targetVersion(), List.copyOf(step.declaredEffects(false))));
                beforeStep.accept(new StepDescriptor(step.id(), step.description(), step.sourceVersion(),
                    step.targetVersion(), List.copyOf(step.declaredEffects(false))));
                List<DatabaseMigrationEffect> effects = List.copyOf(
                    step.migrateSourceAndReport(connection,
                        repairSelectedSource && step.sourceVersion() == source.version()));
                requireObservedCounts(step, effects);
                DatabaseFormatCatalog.DetectedFormat target =
                    DatabaseFormatCatalog.stampForMigration(connection, step.targetVersion());

                if(target.version() != step.targetVersion() || !target.markerPresent())
                {
                    throw new SQLException("Migration step [" + step.id() + "] did not produce exact target format " +
                        step.targetVersion());
                }

                reports.add(new StepReport(step.id(), step.description(), step.sourceVersion(), step.targetVersion(),
                    effects));
                detected = target;
                phase.complete();
            }
        }

        try(var phase = timings.phase("Complete migration chain metadata and final admission"))
        {
            if(!detected.markerPresent())
            {
                detected = DatabaseFormatCatalog.stampForMigration(connection, detected.version());
                StepPreflight adoption = markerAdoptionPreflight(detected.version());
                reports.add(new StepReport(adoption.id(), adoption.description(), adoption.sourceVersion(),
                    adoption.targetVersion(), adoption.effects()));
            }

            if(source.version() < DatabaseFormatCatalog.CURRENT_VERSION &&
                reports.stream().flatMap(report -> report.effects().stream()).anyMatch(effect ->
                    effect.kind() == DatabaseMigrationEffect.Kind.DEFAULT &&
                        effect.subject().equals(CurrentDatabaseDerivedStateRepair.EMPTY_ALIAS_COUNTERS) && effect.affectedRows() > 0))
            {
                //Discarded observations are never reconstructed. Only configuration seeds empty current counters.
                io.github.dsheirer.stats.AliasActivitySummaryMaintenance.resetAll(connection);
            }
            if(repairSelectedSource)
            {
                DatabaseFormatCatalog.DetectedFormat strictTarget = targetVersion == DatabaseFormatCatalog.CURRENT_VERSION ?
                    DatabaseFormatCatalog.requireCurrent(connection) : DatabaseFormatCatalog.inspect(connection);
                if(strictTarget.version() != targetVersion || !strictTarget.markerPresent())
                {
                    throw new SQLException("Migration did not produce exact marked target format " + targetVersion);
                }
            }
            phase.complete();
        }
        return new MigrationReport(source, detected, List.copyOf(reports));
    }

    private static DatabaseMigrationStep requireStep(int sourceVersion) throws SQLException
    {
        DatabaseMigrationStep step = STEPS.get(sourceVersion);

        if(step == null)
        {
            throw new SQLException("No adjacent database migration step registered from format " + sourceVersion);
        }

        return step;
    }

    private static void requireAdjacent(DatabaseMigrationStep step) throws SQLException
    {
        if(step.targetVersion() != step.sourceVersion() + 1)
        {
            throw new SQLException("Database migration step [" + step.id() + "] is not adjacent: " +
                step.sourceVersion() + " -> " + step.targetVersion());
        }
    }

    private static void requireObservedCounts(DatabaseMigrationStep step, List<DatabaseMigrationEffect> effects)
        throws SQLException
    {
        for(DatabaseMigrationEffect effect: effects)
        {
            if(effect.affectedRows() < 0)
            {
                throw new SQLException("Migration step [" + step.id() + "] did not report an exact completion " +
                    "count for " + effect.subject());
            }
        }
    }

    private static StepPreflight markerAdoptionPreflight(int version)
    {
        return new StepPreflight("adopt-global-format-marker", "Adopt the authoritative whole-file format marker",
            version, version, List.of(new DatabaseMigrationEffect(DatabaseMigrationEffect.Kind.TRANSFORM,
                DatabaseFormatCatalog.FORMAT_VERSION_KEY, 1,
                "Record the already-recognized exact legacy layout as global format " + version)));
    }

    public record PreflightReport(DatabaseFormatCatalog.DetectedFormat source,
                                  DatabaseFormatCatalog.FormatDescriptor target, List<StepPreflight> steps,
                                  MigrationContent content)
    {
        public PreflightReport(DatabaseFormatCatalog.DetectedFormat source,
                               DatabaseFormatCatalog.FormatDescriptor target, List<StepPreflight> steps)
        {
            this(source, target, steps, MigrationContent.FULL);
        }

        public PreflightReport
        {
            steps = List.copyOf(steps);
            Objects.requireNonNull(content, "Migration contents cannot be null");
        }

        /** Pure review choice: no database copy, inspection or mutation occurs when the user changes selection. */
        public PreflightReport withContent(MigrationContent selected)
        {
            Objects.requireNonNull(selected, "Migration contents cannot be null");
            List<StepPreflight> declared = new ArrayList<>();
            if(selected == MigrationContent.CONFIGURATION_ONLY)
                declared.add(MigrationActivityReset.preflight(source.version()));
            steps.stream().filter(step -> !MigrationActivityReset.STEP_ID.equals(step.id())).forEach(declared::add);
            return new PreflightReport(source, target, declared, selected);
        }

        public boolean requiresMigration()
        {
            return source.requiresMigration() || !steps.isEmpty();
        }
    }

    public record StepPreflight(String id, String description, int sourceVersion, int targetVersion,
                                List<DatabaseMigrationEffect> effects)
    {
    }

    public record MigrationReport(DatabaseFormatCatalog.DetectedFormat source,
                                  DatabaseFormatCatalog.DetectedFormat target, List<StepReport> steps)
    {
        public String releaseSummary()
        {
            if(steps.isEmpty())
            {
                return "Database is already at current format " + target.version() + ".";
            }

            return "Migrated database format " + source.version() + " [" + source.id() + "] to " +
                target.version() + " [" + target.id() + "] through " + steps.size() +
                " step(s). See the itemized completion counts above.";
        }
    }

    public record StepReport(String id, String description, int sourceVersion, int targetVersion,
                             List<DatabaseMigrationEffect> effects)
    {
    }

    public record StepDescriptor(String id, String description, int sourceVersion, int targetVersion,
                                 List<DatabaseMigrationEffect> declaredEffects)
    {
    }
}
