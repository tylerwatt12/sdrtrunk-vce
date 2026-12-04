/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 * ****************************************************************************
 */
package io.github.dsheirer.web.http;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.sun.net.httpserver.HttpExchange;
import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasImportService;
import io.github.dsheirer.alias.AliasTransferCsv;
import io.github.dsheirer.alias.AliasAdministrationService;
import io.github.dsheirer.alias.AliasListDefinition;
import io.github.dsheirer.alias.AliasListFamily;
import io.github.dsheirer.alias.AliasMatchDescriptor;
import io.github.dsheirer.alias.AliasListDefaults;
import io.github.dsheirer.alias.NewAliasBehavior;
import io.github.dsheirer.alias.UnmatchedTalkgroupPolicy;
import io.github.dsheirer.alias.id.AliasID;
import io.github.dsheirer.alias.id.AliasIDType;
import io.github.dsheirer.alias.id.broadcast.BroadcastChannel;
import io.github.dsheirer.alias.id.dcs.Dcs;
import io.github.dsheirer.alias.id.esn.Esn;
import io.github.dsheirer.alias.id.radio.Radio;
import io.github.dsheirer.alias.id.radio.RadioFormat;
import io.github.dsheirer.alias.id.radio.RadioRange;
import io.github.dsheirer.alias.id.radio.P25Subscriber;
import io.github.dsheirer.alias.id.status.UnitStatusID;
import io.github.dsheirer.alias.id.status.UserStatusID;
import io.github.dsheirer.alias.id.talkgroup.StreamAsTalkgroup;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.alias.id.talkgroup.TalkgroupFormat;
import io.github.dsheirer.alias.id.talkgroup.TalkgroupRange;
import io.github.dsheirer.alias.id.tone.TonesID;
import io.github.dsheirer.identifier.tone.AmbeTone;
import io.github.dsheirer.identifier.tone.Tone;
import io.github.dsheirer.identifier.tone.ToneSequence;
import io.github.dsheirer.module.decode.dcs.DCSCode;
import io.github.dsheirer.module.decode.traffic.RadioSystemIdentityKey;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.scanlist.ScanList;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Strict JSON adapter for administrator alias-list changes. Register each context with
 * {@link WebRequestSecurity#protectApi} so every request is administrator-only and mutations also require the
 * existing same-origin and CSRF checks.
 */
public final class AliasAdminHttpController
{
    public static final String ALIAS_LISTS_PATH = "/api/v1/admin/alias-lists";
    public static final String ALIASES_PATH = "/api/v1/admin/aliases";
    public static final String SCAN_LISTS_PATH = "/api/v1/admin/scan-lists";
    public static final String OPTIONS_PATH = ALIASES_PATH + "/options";
    public static final String BULK_PATH = ALIASES_PATH + "/bulk";
    private static final Logger mLog = LoggerFactory.getLogger(AliasAdminHttpController.class);
    /** Accommodates 10,000 unique 64-bit Alias IDs plus worst-case escaped bounded edit fields. */
    private static final int MAXIMUM_JSON_BODY_BYTES = 512 * 1024;
    private static final int MAXIMUM_ALIAS_TRANSFER_BODY_BYTES = 256 * 1024 * 1024;
    private static final int MAXIMUM_TEXT_CHARACTERS = 256;
    private static final int MAXIMUM_DESCRIPTION_CHARACTERS = 4096;
    private static final int MAXIMUM_TONES = 64;
    private static final int MAXIMUM_ADMIN_COLLECTION_ITEMS = 500;
    private static final int MAXIMUM_ALIAS_CONFLICTS = 100;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private final AliasAdministrationService mService;
    private final Runnable mAliasChanged;
    private final AliasListDeletion mAliasListDeletion;
    private final AliasListExporter mAliasListExporter;
    private final java.util.concurrent.Semaphore mTransferAdmission = new java.util.concurrent.Semaphore(1);

    public AliasAdminHttpController(AliasAdministrationService service)
    {
        this(service, () -> {});
    }

    public AliasAdminHttpController(AliasAdministrationService service, Runnable aliasChanged)
    {
        this(service, aliasChanged, new AliasListDeletion()
        {
            @Override
            public AliasAdministrationService.DeleteImpact impact(long aliasListId)
            {
                return service.aliasListDeleteImpact(aliasListId);
            }

            @Override
            public AliasAdministrationService.MutationResult delete(long aliasListId, long revision,
                                                                     boolean confirmed)
            {
                return service.deleteAliasList(aliasListId, revision, confirmed);
            }
        }, defaultAliasListExporter(service));
    }

    public AliasAdminHttpController(AliasAdministrationService service, Runnable aliasChanged,
                                    AliasListExporter aliasListExporter)
    {
        this(service, aliasChanged, new AliasListDeletion()
        {
            @Override
            public AliasAdministrationService.DeleteImpact impact(long aliasListId)
            {
                return service.aliasListDeleteImpact(aliasListId);
            }

            @Override
            public AliasAdministrationService.MutationResult delete(long aliasListId, long revision,
                                                                     boolean confirmed)
            {
                return service.deleteAliasList(aliasListId, revision, confirmed);
            }
        }, aliasListExporter);
    }

    AliasAdminHttpController(AliasAdministrationService service, Runnable aliasChanged,
                             AliasListDeletion aliasListDeletion)
    {
        this(service, aliasChanged, aliasListDeletion, defaultAliasListExporter(service));
    }

    AliasAdminHttpController(AliasAdministrationService service, Runnable aliasChanged,
                             AliasListDeletion aliasListDeletion, AliasListExporter aliasListExporter)
    {
        mService = Objects.requireNonNull(service, "Alias administration service cannot be null");
        mAliasChanged = Objects.requireNonNull(aliasChanged, "Alias change callback cannot be null");
        mAliasListDeletion = Objects.requireNonNull(aliasListDeletion, "Alias-list deletion cannot be null");
        mAliasListExporter = Objects.requireNonNull(aliasListExporter, "Alias-list exporter cannot be null");
    }

    /** Handles all alias-administration contexts. */
    public void handle(HttpExchange exchange) throws IOException
    {
        WebRequestSecurity.prepareSecurityHeaders(exchange);

        try
        {
            String path = exchange.getRequestURI().getRawPath();

            if(OPTIONS_PATH.equals(path))
            {
                handleOptions(exchange);
            }
            else if(BULK_PATH.equals(path))
            {
                handleBulk(exchange);
            }
            else if(path.equals(ALIAS_LISTS_PATH) || path.startsWith(ALIAS_LISTS_PATH + "/"))
            {
                handleAliasLists(exchange, path);
            }
            else if(path.equals(ALIASES_PATH) || path.startsWith(ALIASES_PATH + "/"))
            {
                handleAliases(exchange, path);
            }
            else if(path.equals(SCAN_LISTS_PATH) || path.startsWith(SCAN_LISTS_PATH + "/"))
            {
                handleScanLists(exchange, path);
            }
            else
            {
                throw error(404, "not_found", "Not found");
            }
        }
        catch(RequestException exception)
        {
            sendError(exchange, exception.status(), exception.code(), exception.getMessage(), exception.field());
        }
        catch(AliasAdministrationService.NotFoundException exception)
        {
            sendError(exchange, 404, "not_found", safeMessage(exception, "Alias configuration was not found"));
        }
        catch(AliasAdministrationService.StaleEditException exception)
        {
            sendError(exchange, 409, "stale_revision",
                "These settings changed after you opened them. Your edits are still available; review the current settings before saving again");
        }
        catch(AliasAdministrationService.StaleRevisionException exception)
        {
            sendError(exchange, 409, "stale_revision", "Alias configuration changed; reload and try again");
        }
        catch(AliasAdministrationService.ConfirmationRequiredException exception)
        {
            sendError(exchange, 409, "confirmation_required",
                "Confirm the alias-list deletion after reviewing its impact");
        }
        catch(AliasAdministrationService.NotInitializedException exception)
        {
            sendError(exchange, 503, "configuration_loading", "Alias configuration is still loading");
        }
        catch(AliasAdministrationService.ConfigurationBusyException exception)
        {
            exchange.getResponseHeaders().set("Retry-After", "1");
            sendError(exchange, 429, "configuration_busy", "Alias configuration is busy; try again");
        }
        catch(AliasAdministrationService.PersistenceException exception)
        {
            mLog.warn("Unable to persist alias administration change", exception);
            sendError(exchange, 503, "storage_unavailable", "The alias change could not be saved");
        }
        catch(IllegalArgumentException exception)
        {
            sendError(exchange, 400, "invalid_request", safeMessage(exception, "The alias request is invalid"));
        }
        catch(IllegalStateException exception)
        {
            sendError(exchange, 409, "conflict",
                safeMessage(exception, "The alias request conflicts with current configuration"));
        }
        catch(Exception exception)
        {
            if(exchange.getResponseCode() >= 0 && exception instanceof IOException ioException)
            {
                throw ioException;
            }

            mLog.warn("Unable to complete alias administration request", exception);
            sendError(exchange, 503, "storage_unavailable", "The alias change could not be saved");
        }
    }

    private void handleAliasLists(HttpExchange exchange, String path) throws Exception
    {
        if(path.endsWith("/transfer"))
        {
            handleTransfer(exchange, requiredItemId(path.substring(0, path.length() - "/transfer".length()), ALIAS_LISTS_PATH));
            return;
        }
        if(ALIAS_LISTS_PATH.equals(path))
        {
            switch(exchange.getRequestMethod())
            {
                case "GET" -> {
                    requireNoBody(exchange);
                    Map<String,String> query = queryParameters(exchange, Set.of("include_counts"));
                    boolean includeCounts = optionalBoolean(query, "include_counts", true);
                    AliasAdministrationService.Catalog catalog = mService.catalog(includeCounts);
                    sendData(exchange, 200, Map.of("revision", catalog.revision(), "aliasLists",
                        catalog.aliasLists().stream()
                            .map(definition -> aliasListCatalogView(definition,
                                catalog.unmatchedAliasListMemberships().getOrDefault(definition.getId(), Set.of()),
                                catalog.newAliasListMemberships().getOrDefault(definition.getId(), Set.of()),
                                catalog.aliasCounts().get(definition.getId()),
                                catalog.assignedChannelCounts().get(definition.getId())))
                            .toList(), "scanLists", catalog.scanLists().stream()
                            .map(AliasAdminHttpController::scanListView).toList()));
                }
                case "POST" -> {
                    requireNoQuery(exchange);
                    CreateListRequest request = readJson(exchange, CreateListRequest.class);
                    AliasAdministrationService.MutationResult result = changed(mService.createAliasList(
                        requiredText(request.name(), "name", MAXIMUM_TEXT_CHARACTERS),
                        requiredAliasListFamily(request.family())));
                    exchange.getResponseHeaders().set("Location", ALIAS_LISTS_PATH + "/" + result.aliasListId());
                    sendData(exchange, 201, mutationResponse(result));
                }
                default -> methodNotAllowed(exchange, "GET, POST");
            }
            return;
        }

        String impactSuffix = "/delete-impact";
        String policySuffix = "/unmatched-talkgroups";
        String defaultsSuffix = "/defaults";
        boolean impact = path.endsWith(impactSuffix);
        boolean policy = path.endsWith(policySuffix);
        boolean defaults = path.endsWith(defaultsSuffix);
        String itemPath = impact ? path.substring(0, path.length() - impactSuffix.length()) :
            policy ? path.substring(0, path.length() - policySuffix.length()) :
            defaults ? path.substring(0, path.length() - defaultsSuffix.length()) : path;
        long aliasListId = requiredItemId(itemPath,
            ALIAS_LISTS_PATH);
        requireNoQuery(exchange);

        if(impact)
        {
            requireMethod(exchange, "GET");
            requireNoBody(exchange);
            sendData(exchange, 200, mAliasListDeletion.impact(aliasListId));
            return;
        }

        if(policy)
        {
            requireMethod(exchange, "PUT");
            UnmatchedPolicyRequest request = readJson(exchange, UnmatchedPolicyRequest.class);
            UnmatchedTalkgroupPolicy replacement = new UnmatchedTalkgroupPolicy(
                required(request.recordable(), "recordable"),
                requiredConfigurationIds(request.broadcastConfigurationIds()).stream()
                    .map(configurationId -> new BroadcastChannel(configurationId, null)).toList());
            sendData(exchange, 200, mutationResponse(changed(mService.updateUnmatchedTalkgroupPolicy(aliasListId,
                replacement, boundedIds(request.scanListIds(), "scan_list_ids"),
                requiredEditRevision(request.editRevision())))));
            return;
        }

        if(defaults)
        {
            requireMethod(exchange, "PUT");
            AliasListDefaultsRequest request = readJson(exchange, AliasListDefaultsRequest.class);
            BehaviorRequest unknown = required(request.unknownAliasBehavior(), "unknown_alias_behavior");
            BehaviorRequest newAliases = required(request.newAliasBehavior(), "new_alias_behavior");
            AliasListDefaults replacement = new AliasListDefaults(
                new UnmatchedTalkgroupPolicy(required(unknown.recordable(), "unknown_alias_behavior.recordable"),
                    requiredConfigurationIds(unknown.broadcastConfigurationIds()).stream()
                        .map(configurationId -> new BroadcastChannel(configurationId, null)).toList()),
                boundedIds(unknown.scanListIds(), "unknown_alias_behavior.scan_list_ids"),
                new NewAliasBehavior(required(newAliases.recordable(), "new_alias_behavior.recordable"),
                    requiredConfigurationIds(newAliases.broadcastConfigurationIds()).stream()
                        .map(configurationId -> new BroadcastChannel(configurationId, null)).toList()),
                boundedIds(newAliases.scanListIds(), "new_alias_behavior.scan_list_ids"));
            sendData(exchange, 200, mutationResponse(changed(mService.updateAliasListDefaults(aliasListId,
                replacement, requiredEditRevision(request.editRevision())))));
            return;
        }

        switch(exchange.getRequestMethod())
        {
            case "PUT" -> {
                RenameListRequest request = readJson(exchange, RenameListRequest.class);
                String name = requiredText(request.name() != null ? request.name().trim() : null, "name",
                    AliasAdministrationService.MAX_ALIAS_LIST_NAME_LENGTH);
                AliasAdministrationService.MutationResult result = changed(mService.renameAliasList(aliasListId,
                    name, requiredEditRevision(request.editRevision())));
                Map<String,Object> response = new LinkedHashMap<>(mutationResponse(result));
                response.put("name", name);
                response.put("nameEditRevision", AliasAdministrationService.aliasListNameEditRevision(aliasListId, name));
                sendData(exchange, 200, response);
            }
            case "DELETE" -> {
                DeleteListRequest request = readJson(exchange, DeleteListRequest.class);
                long revision = requiredRevision(request.revision());
                boolean confirmed = required(request.confirmed(), "confirmed");
                AliasAdministrationService.DeleteImpact deleteImpact =
                    mAliasListDeletion.impact(aliasListId);

                if(deleteImpact.revision() != revision)
                {
                    throw new AliasAdministrationService.StaleRevisionException(revision, deleteImpact.revision());
                }

                AliasAdministrationService.MutationResult result = changed(
                    mAliasListDeletion.delete(aliasListId, revision, confirmed));
                sendData(exchange, 200, mutationResponse(result));
            }
            default -> methodNotAllowed(exchange, "PUT, DELETE");
        }
    }

    private void handleTransfer(HttpExchange exchange, long listId) throws Exception
    {
        String exportToken = null;

        if("GET".equals(exchange.getRequestMethod()))
        {
            exportToken = optionalAliasExportToken(exchange);

            if(exportToken != null)
            {
                // The surrounding ADMIN_ALIASES guard has already authorized this route.
                WebRequestSecurity.allowSameOriginDownloadFrame(exchange);
            }
        }
        else
        {
            requireNoQuery(exchange);
        }

        if(!mTransferAdmission.tryAcquire())
            throw error(429, "configuration_busy", "Another alias transfer is running; try again");
        try
        {
            if("GET".equals(exchange.getRequestMethod()))
            {
                requireNoBody(exchange);
                AliasListExport export;

                try
                {
                    export = mAliasListExporter.prepare(listId);
                }
                catch(AliasAdministrationService.NotFoundException exception)
                {
                    throw exception;
                }
                catch(Exception exception)
                {
                    mLog.warn("Unable to prepare Alias CSV export", exception);
                    throw error(503, "export_failed", "Alias CSV export could not be prepared");
                }

                try
                {
                    exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
                    exchange.getResponseHeaders().set("Content-Disposition",
                        "attachment; filename=\"" + export.fileName() + "\"");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                    exchange.getResponseHeaders().set("X-Export-Row-Count", Long.toString(export.rowCount()));

                    if(exportToken != null)
                    {
                        WebRequestSecurity.markAliasExportReady(exchange, exportToken);
                    }

                    exchange.sendResponseHeaders(200, export.byteCount());

                    try(OutputStream output = exchange.getResponseBody())
                    {
                        Files.copy(export.path(), output);
                    }
                    catch(IOException exception)
                    {
                        mLog.warn("Alias CSV download was interrupted after validation", exception);
                    }
                }
                finally
                {
                    export.close();
                }

                return;
            }

            requireMethod(exchange, "POST");
            AliasImportService importer = new AliasImportService(mService);
            String contentType = Objects.toString(exchange.getRequestHeaders().getFirst("Content-Type"), "");
            boolean multipart = "multipart/form-data".equalsIgnoreCase(contentType.split(";", 2)[0].strip());
            TransferRequest request;
            AliasImportService.Mode mode;
            List<AliasImportService.Input> inputs;
            var options = mService.options(listId);
            if(multipart)
            {
                try(var upload = new AliasTransferUpload(exchange.getRequestBody(), contentType, AliasTransferCsv.MAX_BYTES))
                {
                    try { request = OBJECT_MAPPER.readValue(upload.options(), TransferRequest.class); }
                    catch(Exception failure) { throw invalid("Import settings could not be read. Reopen the import and try again"); }
                    if(request == null || request.csv() != null) throw invalid("Select a CSV file and try again");
                    AliasTransferCsv.Format format = AliasTransferCsv.Format.valueOf(required(request.format(), "format"));
                    mode = AliasImportService.Mode.valueOf(required(request.mode(), "mode"));
                    validateTransferAction(request);
                    try(var reader = new InputStreamReader(upload.csv(), StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)))
                    {
                        inputs = AliasTransferCsv.read(reader, format, options.aliasList());
                    }
                    upload.finish();
                }
                catch(RequestException failure) { throw failure; }
                catch(IOException failure)
                {
                    if(hasUploadCause(failure, AliasTransferUpload.TooLargeException.class))
                        throw error(413, "request_too_large", "The alias import file or options are too large");
                    throw invalid("The alias file could not be read. Select a UTF-8 CSV file and try again");
                }
                catch(IllegalArgumentException failure)
                {
                    if(hasUploadCause(failure, AliasTransferUpload.TooLargeException.class))
                        throw error(413, "request_too_large", "The alias import file or options are too large");
                    if(hasUploadCause(failure, AliasTransferUpload.InvalidUploadException.class) ||
                        hasUploadCause(failure, java.nio.charset.CharacterCodingException.class))
                        throw invalid("The alias file could not be read. Select a UTF-8 CSV file and try again");
                    throw failure; // Preserve actionable CSV column/row validation just as the JSON route does.
                }
            }
            else
            {
                request = readJson(exchange, TransferRequest.class, MAXIMUM_ALIAS_TRANSFER_BODY_BYTES);
                AliasTransferCsv.Format format = AliasTransferCsv.Format.valueOf(required(request.format(), "format"));
                mode = AliasImportService.Mode.valueOf(required(request.mode(), "mode"));
                validateTransferAction(request);
                if(request.csv() == null || request.csv().getBytes(StandardCharsets.UTF_8).length > AliasTransferCsv.MAX_BYTES)
                    throw invalid("CSV must be at most " + (AliasTransferCsv.MAX_BYTES / (1024 * 1024)) + " MiB");
                inputs = AliasTransferCsv.read(request.csv(), format, options.aliasList());
            }
            var plan = importer.preview(listId, mode, inputs, request.defaults());
            var preview = plan.preview();
            if(preview.revision() != options.revision())
                throw new AliasAdministrationService.StaleRevisionException(options.revision(), preview.revision());
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(OBJECT_MAPPER.writeValueAsBytes(preview)));
            if("apply".equals(request.action()))
            {
                if(request.revision() == null || request.revision() != preview.revision() || !digest.equals(request.digest()))
                    throw error(409, "stale_revision", "Import changed; refresh the preview before applying");
                if(mode == AliasImportService.Mode.REPLACE && !Boolean.TRUE.equals(request.confirmReplace()))
                    throw invalid("Confirm replacement of the selected list");
                sendData(exchange, 200, mutationResponse(changed(importer.apply(plan))));
            }
            else if("preview".equals(request.action()))
            {
                int offset = request.offset() == null ? 0 : request.offset();
                if(offset < 0 || offset > preview.rows().size()) throw invalid("Invalid preview offset");
                int end = Math.min(offset + 100, preview.rows().size());
                Map<String,Object> response = new LinkedHashMap<>();
                response.put("revision", preview.revision());
                response.put("digest", digest);
                response.put("source_list", preview.sourceList());
                response.put("destination_list", preview.list());
                response.put("counts", preview.counts());
                response.put("rows", preview.rows().subList(offset, end));
                response.put("total", preview.rows().size());
                response.put("offset", offset);
                sendData(exchange, 200, response);
            }
            else throw invalid("action must be preview or apply");
        }
        finally { mTransferAdmission.release(); }
    }

    private static AliasListExporter defaultAliasListExporter(AliasAdministrationService service)
    {
        return aliasListId ->
        {
            Path temporary = Files.createTempFile("sdrtrunk-alias-export-compatibility-", ".csv");

            try
            {
                long rowCount = service.transferSnapshot(aliasListId).aliases().size();
                String csv = new AliasImportService(service).export(aliasListId);
                Files.writeString(temporary, csv, StandardCharsets.UTF_8);
                return new AliasListExport(temporary, "vce-alias-list-" + aliasListId + ".csv",
                    rowCount, Files.size(temporary), () -> Files.deleteIfExists(temporary));
            }
            catch(Exception exception)
            {
                Files.deleteIfExists(temporary);
                throw exception;
            }
        };
    }

    private static void validateTransferAction(TransferRequest request) throws RequestException
    {
        if(!"preview".equals(request.action()) && !"apply".equals(request.action()))
            throw invalid("action must be preview or apply");
        if(request.offset() != null && request.offset() < 0) throw invalid("Invalid preview offset");
    }

    private static boolean hasUploadCause(Throwable failure, Class<? extends Throwable> type)
    {
        for(Throwable cause = failure; cause != null; cause = cause.getCause())
            if(type.isInstance(cause)) return true;
        return false;
    }

    private record TransferRequest(String action, String format, String mode, String csv,
        AliasImportService.Defaults defaults, Long revision, String digest, Boolean confirmReplace, Integer offset) {}

    private void handleAliases(HttpExchange exchange, String path) throws Exception
    {
        if(ALIASES_PATH.equals(path))
        {
            requireNoQuery(exchange);

            switch(exchange.getRequestMethod())
            {
                case "POST" -> {
                    AliasRequest request = readJson(exchange, AliasRequest.class);
                    AliasPayload payload = required(request.alias(), "alias");
                    AliasAdministrationService.MutationResult result = changed(payload.scanListIds() != null ?
                        mService.createAlias(toAlias(payload), boundedIds(payload.scanListIds(), "scan_list_ids")) :
                        mService.createAlias(toAlias(payload)));

                    if(!result.aliasIds().isEmpty())
                    {
                        exchange.getResponseHeaders().set("Location", ALIASES_PATH + "/" +
                            result.aliasIds().getFirst());
                    }
                    sendData(exchange, 201, mutationResponse(result));
                }
                default -> methodNotAllowed(exchange, "POST");
            }
            return;
        }

        requireNoQuery(exchange);
        String conflictsSuffix = "/conflicts";
        boolean conflicts = path.endsWith(conflictsSuffix);
        String itemPath = conflicts ? path.substring(0, path.length() - conflictsSuffix.length()) : path;
        long aliasId = requiredItemId(itemPath, ALIASES_PATH);

        if(conflicts)
        {
            requireMethod(exchange, "GET");
            requireNoBody(exchange);
            AliasAdministrationService.AliasConflictEntry entry =
                mService.getAliasConflicts(aliasId, MAXIMUM_ALIAS_CONFLICTS);
            Map<String,Object> response = new LinkedHashMap<>();
            response.put("revision", entry.revision());
            response.put("alias", conflictAliasView(entry.alias()));
            response.put("conflicts", entry.conflicts().stream()
                .map(AliasAdminHttpController::conflictAliasView).toList());
            response.put("conflictsTotal", entry.conflictCount());
            response.put("conflictsTruncated", entry.truncated());
            sendData(exchange, 200, response);
            return;
        }

        switch(exchange.getRequestMethod())
        {
            case "GET" -> {
                requireNoBody(exchange);
                AliasAdministrationService.AliasEntry entry = mService.getAlias(aliasId);
                sendData(exchange, 200, Map.of("revision", entry.revision(), "editRevision", entry.editRevision(),
                    "alias", aliasView(entry.alias(), entry.scanListIds())));
            }
            case "PUT" -> {
                AliasRequest request = readJson(exchange, AliasRequest.class);
                AliasPayload payload = required(request.alias(), "alias");
                Alias replacement = toAlias(payload);
                Alias previous = mService.getAlias(aliasId).alias();
                if(payload.recordMbe() == null) replacement.setRecordMbe(previous.isRecordMbe());
                if(payload.transcribeRecordings() == null) replacement.setTranscribeRecordings(previous.isTranscribeRecordings());
                AliasAdministrationService.MutationResult result = payload.scanListIds() != null ?
                    mService.replaceAlias(aliasId, replacement, boundedIds(payload.scanListIds(),
                        "scan_list_ids"), requiredEditRevision(request.editRevision())) :
                    mService.replaceAlias(aliasId, replacement, requiredEditRevision(request.editRevision()));
                sendData(exchange, 200, mutationResponse(changed(result)));
            }
            case "DELETE" -> {
                RevisionRequest request = readJson(exchange, RevisionRequest.class);
                sendData(exchange, 200, mutationResponse(changed(mService.deleteAlias(aliasId,
                    requiredEditRevision(request.editRevision())))));
            }
            default -> methodNotAllowed(exchange, "GET, PUT, DELETE");
        }
    }

    private void handleScanLists(HttpExchange exchange, String path) throws Exception
    {
        String membersSuffix = "/members";
        boolean members = path.endsWith(membersSuffix);
        String itemPath = members ? path.substring(0, path.length() - membersSuffix.length()) : path;

        if(SCAN_LISTS_PATH.equals(itemPath))
        {
            if(members)
            {
                throw error(404, "not_found", "Not found");
            }

            requireNoQuery(exchange);
            switch(exchange.getRequestMethod())
            {
                case "GET" -> {
                    requireNoBody(exchange);
                    AliasAdministrationService.ScanListCatalog catalog = mService.scanListCatalog();
                    sendData(exchange, 200, Map.of("revision", catalog.revision(), "scanLists",
                        catalog.scanLists().stream().map(AliasAdminHttpController::scanListSummaryView).toList()));
                }
                case "POST" -> {
                    ScanListRequest request = readJson(exchange, ScanListRequest.class);
                    AliasAdministrationService.ScanListMutationResult result = mService.createScanList(
                        toScanList(ScanList.UNASSIGNED_ID, required(request.scanList(), "scan_list")));
                    exchange.getResponseHeaders().set("Location", SCAN_LISTS_PATH + "/" + result.scanListId());
                    mAliasChanged.run();
                    sendData(exchange, 201, scanListMutationResponse(result));
                }
                default -> methodNotAllowed(exchange, "GET, POST");
            }
            return;
        }

        long scanListId = requiredItemId(itemPath, SCAN_LISTS_PATH);
        requireNoQuery(exchange);

        if(members)
        {
            requireMethod(exchange, "PUT");
            ScanListMembershipRequest request = readJson(exchange, ScanListMembershipRequest.class);
            AliasAdministrationService.MembershipOperation operation =
                membershipOperation(requiredText(request.operation(), "operation", 16));
            AliasAdministrationService.ScanListMutationResult result;
            if(request.aliasScope() != null)
            {
                if(request.aliasIds() != null || request.unmatchedAliasListIds() != null)
                {
                    throw invalid("alias_scope cannot be combined with explicit owner IDs");
                }
                if(operation == AliasAdministrationService.MembershipOperation.REPLACE)
                {
                    throw invalid("alias_scope supports only add or remove");
                }
                result = mService.updateScanListMembershipsByScope(scanListId,
                    optionalPositive(request.aliasScope().aliasListId(), "alias_scope.alias_list_id"), operation,
                    requiredEditRevision(request.editRevision()));
            }
            else
            {
                result = mService.updateScanListMemberships(scanListId,
                    request.aliasIds() != null ? boundedIds(request.aliasIds(), "alias_ids",
                        AliasAdministrationService.MAX_BULK_ALIASES) : null,
                    request.unmatchedAliasListIds() != null ?
                        boundedIds(request.unmatchedAliasListIds(), "unmatched_alias_list_ids") : null,
                    operation, requiredEditRevision(request.editRevision()));
            }
            mAliasChanged.run();
            sendData(exchange, 200, scanListMutationResponse(result));
            return;
        }

        switch(exchange.getRequestMethod())
        {
            case "GET" -> {
                requireNoBody(exchange);
                AliasAdministrationService.ScanListEntry entry = mService.getScanList(scanListId);
                Map<String,Object> response = new LinkedHashMap<>();
                response.put("revision", entry.revision());
                response.put("editRevision", entry.editRevision());
                response.put("scanList", scanListView(entry.scanList()));
                putBoundedIds(response, "aliasIds", entry.aliasIds());
                putBoundedIds(response, "unmatchedAliasListIds", entry.unmatchedAliasListIds());
                sendData(exchange, 200, response);
            }
            case "PUT" -> {
                ScanListRequest request = readJson(exchange, ScanListRequest.class);
                AliasAdministrationService.ScanListMutationResult result = mService.updateScanList(scanListId,
                    toScanList(scanListId, required(request.scanList(), "scan_list")),
                    requiredEditRevision(request.editRevision()));
                mAliasChanged.run();
                sendData(exchange, 200, scanListMutationResponse(result));
            }
            case "DELETE" -> {
                RevisionRequest request = readJson(exchange, RevisionRequest.class);
                AliasAdministrationService.ScanListMutationResult result = mService.deleteScanList(scanListId,
                    requiredEditRevision(request.editRevision()));
                mAliasChanged.run();
                sendData(exchange, 200, scanListMutationResponse(result));
            }
            default -> methodNotAllowed(exchange, "GET, PUT, DELETE");
        }
    }

    private void handleOptions(HttpExchange exchange) throws Exception
    {
        requireMethod(exchange, "GET");
        requireNoBody(exchange);
        Map<String,String> query = queryParameters(exchange, Set.of("alias_list_id", "include_group_names"));
        long aliasListId = requiredPositiveQuery(query, "alias_list_id");
        boolean includeGroupNames = optionalBoolean(query, "include_group_names", true);
        AliasAdministrationService.Options options = mService.options(aliasListId, includeGroupNames);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("revision", options.revision());
        response.put("editRevision", options.editRevision());
        response.put("aliasList", aliasListView(options.aliasList(), options.unmatchedScanListIds(),
            options.newAliasScanListIds()));
        response.put("matchers", boundedCollection(options.matchers(), "matchers").stream()
            .map(descriptor -> matcherOption(descriptor, options.aliasList())).toList());
        putBoundedOptions(response, "iconNames", options.iconNames());
        putBoundedOptions(response, "streams", prioritizedDefaultStreams(options));
        putBoundedOptions(response, "groupNames", options.groupNames());
        response.put("scanLists", options.scanLists().stream().map(scanList ->
        {
            Map<String,Object> view = new LinkedHashMap<>(scanListView(scanList));
            view.put("editRevision", options.scanListEditRevisions().get(scanList.getId()));
            return view;
        }).toList());

        if(options.matchers().stream().anyMatch(descriptor -> descriptor.type() == AliasIDType.DCS))
        {
            response.put("dcsCodes", Arrays.stream(DCSCode.values()).filter(code -> code != DCSCode.UNKNOWN)
                .map(AliasAdminHttpController::dcsCodeName).toList());
        }
        if(options.matchers().stream().anyMatch(descriptor -> descriptor.type() == AliasIDType.TONES))
        {
            response.put("tones", AmbeTone.ALL_VALID_TONES.stream()
                .map(AliasAdminHttpController::toneName).sorted().toList());
        }
        sendData(exchange, 200, response);
    }

    private void handleBulk(HttpExchange exchange) throws Exception
    {
        requireMethod(exchange, "POST");
        requireNoQuery(exchange);
        BulkRequest request = readJson(exchange, BulkRequest.class);
        AliasAdministrationService.BulkEdit edit = new AliasAdministrationService.BulkEdit(
            requiredIds(request.aliasIds()), optionalPositive(request.aliasListId(), "alias_list_id"), request.color(),
            optionalText(request.iconName(), "icon_name", MAXIMUM_TEXT_CHARACTERS),
            request.recordable(), request.recordMbe(), request.transcribeRecordings(), groupOperation(request.groupOperation()),
            optionalText(request.group(), "group", MAXIMUM_TEXT_CHARACTERS),
            streamOperation(request.streamOperation()),
            optionalConfigurationIds(request.broadcastConfigurationIds()),
            Boolean.TRUE.equals(request.delete()));
        sendData(exchange, 200,
            mutationResponse(changed(mService.bulkEdit(edit, requiredRevision(request.revision())))));
    }

    private AliasAdministrationService.MutationResult changed(AliasAdministrationService.MutationResult result)
    {
        mAliasChanged.run();
        return result;
    }

    private static Map<String,Object> mutationResponse(AliasAdministrationService.MutationResult result)
    {
        List<Long> aliasIds = result.aliasIds();
        int returned = Math.min(aliasIds.size(), MAXIMUM_ADMIN_COLLECTION_ITEMS);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("revision", result.revision());
        response.put("aliasListId", result.aliasListId());
        response.put("aliasIds", List.copyOf(aliasIds.subList(0, returned)));
        response.put("aliasIdsTotal", aliasIds.size());
        response.put("aliasIdsTruncated", returned < aliasIds.size());
        response.put("affected", result.affected());
        return response;
    }

    private static Alias toAlias(AliasPayload payload) throws RequestException
    {
        required(payload, "alias");
        Alias alias = new Alias(requiredText(payload.name(), "name", MAXIMUM_TEXT_CHARACTERS));
        alias.setAliasListId(requiredPositive(payload.aliasListId(), "alias_list_id"));
        alias.setDescription(optionalText(payload.description(), "description", MAXIMUM_DESCRIPTION_CHARACTERS));
        alias.setGroup(optionalText(payload.group(), "group", MAXIMUM_TEXT_CHARACTERS));
        alias.setColor(required(payload.color(), "color"));
        alias.setIconName(optionalText(payload.iconName(), "icon_name", MAXIMUM_TEXT_CHARACTERS));
        alias.setRecordable(required(payload.recordable(), "recordable"));
        alias.setRecordMbe(Boolean.TRUE.equals(payload.recordMbe()));
        alias.setTranscribeRecordings(!Boolean.FALSE.equals(payload.transcribeRecordings()));
        alias.setBroadcastChannels(requiredConfigurationIds(payload.broadcastConfigurationIds()).stream()
            .map(configurationId -> new BroadcastChannel(configurationId, null)).toList());

        if(payload.streamAsTalkgroup() != null)
        {
            alias.setStreamTalkgroupAlias(new StreamAsTalkgroup(bounded(payload.streamAsTalkgroup(),
                "stream_as_talkgroup", StreamAsTalkgroup.MINIMUM_VALUE, StreamAsTalkgroup.MAXIMUM_VALUE)));
        }
        alias.setMatchIdentifier(toMatcher(required(payload.matcher(), "matcher")));
        return alias;
    }

    private static AliasID toMatcher(MatcherPayload payload) throws RequestException
    {
        AliasIDType type = matcherType(payload.type());
        boolean protocolMatcher = type == AliasIDType.TALKGROUP || type == AliasIDType.TALKGROUP_RANGE ||
            type == AliasIDType.RADIO_ID || type == AliasIDType.RADIO_ID_RANGE;

        if(!protocolMatcher && payload.variant() != null)
        {
            throw invalid("variant is only valid for protocol matchers");
        }

        int populated = (payload.protocol() != null ? 1 : 0) + (payload.value() != null ? 1 : 0) +
            (payload.minimum() != null ? 1 : 0) + (payload.maximum() != null ? 1 : 0) +
            (payload.status() != null ? 1 : 0) + (payload.code() != null ? 1 : 0) +
            (payload.esn() != null ? 1 : 0) + (payload.tones() != null ? 1 : 0) +
            (payload.homeWacn() != null ? 1 : 0) + (payload.homeSystemId() != null ? 1 : 0) +
            (payload.subscriberId() != null ? 1 : 0);
        int expected = switch(type)
        {
            case P25_SUBSCRIBER_IDENTITY -> 3;
            case TALKGROUP, RADIO_ID -> 2;
            case TALKGROUP_RANGE, RADIO_ID_RANGE -> 3;
            case STATUS, UNIT_STATUS, DCS, ESN, TONES -> 1;
            default -> throw invalid("matcher type is invalid");
        };
        if(populated != expected)
        {
            throw invalid("matcher fields do not match its type");
        }

        AliasID matcher = switch(type)
        {
            case P25_SUBSCRIBER_IDENTITY -> new P25Subscriber(
                bounded(payload.homeWacn(), "home_wacn", 0, 0xFFFFF),
                bounded(payload.homeSystemId(), "home_system_id", 0, 0xFFF),
                bounded(payload.subscriberId(), "subscriber_id", 1,
                    RadioSystemIdentityKey.MAX_P25_RADIO_ID));
            case TALKGROUP -> new Talkgroup(requiredProtocol(payload.protocol(), payload.variant()),
                required(payload.value(), "value"));
            case RADIO_ID -> new Radio(requiredProtocol(payload.protocol(), payload.variant()),
                required(payload.value(), "value"));
            case TALKGROUP_RANGE -> new TalkgroupRange(requiredProtocol(payload.protocol(), payload.variant()),
                required(payload.minimum(), "minimum"), required(payload.maximum(), "maximum"));
            case RADIO_ID_RANGE -> new RadioRange(requiredProtocol(payload.protocol(), payload.variant()),
                required(payload.minimum(), "minimum"), required(payload.maximum(), "maximum"));
            case STATUS -> {
                UserStatusID status = new UserStatusID();
                status.setStatus(bounded(payload.status(), "status", 0, 255));
                yield status;
            }
            case UNIT_STATUS -> {
                UnitStatusID status = new UnitStatusID();
                status.setStatus(bounded(payload.status(), "status", 0, 255));
                yield status;
            }
            case DCS -> {
                DCSCode code = dcsCode(payload.code());
                if(code == DCSCode.UNKNOWN)
                {
                    throw invalid("code is invalid");
                }
                Dcs dcs = new Dcs();
                dcs.setDCSCode(code);
                yield dcs;
            }
            case ESN -> {
                Esn esn = new Esn();
                esn.setEsn(requiredText(payload.esn(), "esn", MAXIMUM_TEXT_CHARACTERS));
                yield esn;
            }
            case TONES -> new TonesID(toToneSequence(payload.tones()));
            default -> throw invalid("matcher type is invalid");
        };

        if(!matcher.isValid())
        {
            throw invalid("matcher value is invalid");
        }
        return matcher;
    }

    private static ToneSequence toToneSequence(List<TonePayload> tones) throws RequestException
    {
        if(tones == null || tones.isEmpty() || tones.size() > MAXIMUM_TONES)
        {
            throw invalid("tones is invalid");
        }

        List<Tone> result = new ArrayList<>(tones.size());
        for(TonePayload tone: tones)
        {
            AmbeTone value = tone != null ? tone(tone.tone()) : null;
            if(value == null || !AmbeTone.ALL_VALID_TONES.contains(value))
            {
                throw invalid("tone is invalid");
            }
            result.add(new Tone(value, bounded(tone.duration(), "duration", 1, 50)));
        }
        return new ToneSequence(result);
    }

    private static AliasView aliasView(Alias alias, Set<Long> scanListIds)
    {
        return new AliasView(alias.getId(), alias.getAliasListId(), alias.getName(), alias.getDescription(),
            alias.getGroup(), alias.getColor(), alias.getIconName(), alias.isRecordable(),
            alias.isRecordMbe(), alias.isTranscribeRecordings(),
            alias.getBroadcastChannels().stream().map(BroadcastChannel::getConfigurationId).toList(),
            alias.getStreamTalkgroupAlias() != null ? alias.getStreamTalkgroupAlias().getValue() : null,
            alias.isOverlap(), matcherView(alias.getMatchIdentifier()), scanListIds);
    }

    private static Map<String,Object> matcherView(AliasID matcher)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("type", matcherTypeName(matcher.getType()));

        switch(matcher)
        {
            case P25Subscriber value -> {
                response.put("homeWacn", value.getHomeWacn());
                response.put("homeSystemId", value.getHomeSystemId());
                response.put("subscriberId", value.getSubscriberId());
            }
            case TalkgroupRange value -> {
                addProtocol(response, value.getProtocol());
                response.put("minimum", value.getMinTalkgroup());
                response.put("maximum", value.getMaxTalkgroup());
            }
            case Talkgroup value -> {
                addProtocol(response, value.getProtocol());
                response.put("value", value.getValue());
            }
            case RadioRange value -> {
                addProtocol(response, value.getProtocol());
                response.put("minimum", value.getMinRadio());
                response.put("maximum", value.getMaxRadio());
            }
            case Radio value -> {
                addProtocol(response, value.getProtocol());
                response.put("value", value.getValue());
            }
            case UserStatusID value -> response.put("status", value.getStatus());
            case UnitStatusID value -> response.put("status", value.getStatus());
            case Dcs value -> response.put("code", dcsCodeName(value.getDCSCode()));
            case Esn value -> response.put("esn", value.getEsn());
            case TonesID value -> response.put("tones", value.getToneSequence().getTones().stream()
                .map(tone -> new TonePayload(toneName(tone.getAmbeTone()), tone.getDuration())).toList());
            default -> throw new IllegalArgumentException("Unsupported alias matcher");
        }
        return response;
    }

    private static Map<String,Object> matcherOption(AliasMatchDescriptor descriptor, AliasListDefinition definition)
    {
        AliasID example = descriptor.create(definition);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("type", matcherTypeName(descriptor.type()));
        response.put("label", descriptor.label());
        response.put("fields", matcherFields(descriptor.type()));

        if(descriptor.type() == AliasIDType.TALKGROUP && example instanceof Talkgroup talkgroup)
        {
            addProtocol(response, talkgroup.getProtocol());
            TalkgroupFormat format = TalkgroupFormat.get(talkgroup.getProtocol());
            response.put("minimum", format.getMinimumValidValue());
            response.put("maximum", format.getMaximumValidValue());
        }
        else if(descriptor.type() == AliasIDType.TALKGROUP_RANGE && example instanceof TalkgroupRange range)
        {
            addProtocol(response, range.getProtocol());
            TalkgroupFormat format = TalkgroupFormat.get(range.getProtocol());
            response.put("minimum", format.getMinimumValidValue());
            response.put("maximum", format.getMaximumValidValue());
        }
        else if(descriptor.type() == AliasIDType.RADIO_ID && example instanceof Radio radio)
        {
            addProtocol(response, radio.getProtocol());
            RadioFormat format = RadioFormat.get(radio.getProtocol());
            response.put("minimum", format.getMinimumValidValue());
            response.put("maximum", format.getMaximumValidValue());
        }
        else if(descriptor.type() == AliasIDType.RADIO_ID_RANGE && example instanceof RadioRange range)
        {
            addProtocol(response, range.getProtocol());
            RadioFormat format = RadioFormat.get(range.getProtocol());
            response.put("minimum", format.getMinimumValidValue());
            response.put("maximum", format.getMaximumValidValue());
        }
        else if(descriptor.type() == AliasIDType.P25_SUBSCRIBER_IDENTITY)
        {
            response.put("homeWacnMinimum", 0);
            response.put("homeWacnMaximum", 0xFFFFF);
            response.put("homeSystemIdMinimum", 0);
            response.put("homeSystemIdMaximum", 0xFFF);
            response.put("subscriberIdMinimum", 1);
            response.put("subscriberIdMaximum", RadioSystemIdentityKey.MAX_P25_RADIO_ID);
        }
        return response;
    }

    private static Map<String,Object> aliasListView(AliasListDefinition definition, Set<Long> unmatchedScanListIds,
                                                     Set<Long> newAliasScanListIds)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("aliasListId", definition.getId());
        response.put("name", definition.getName());
        response.put("nameEditRevision", AliasAdministrationService.aliasListNameEditRevision(definition));
        response.put("family", familyName(definition.getFamily()));
        Map<String,Object> unknown = behaviorView(definition.getUnmatchedTalkgroupPolicy().isRecordEnabled(),
            definition.getUnmatchedTalkgroupPolicy().getStreamDestinations(), unmatchedScanListIds);
        response.put("unmatchedTalkgroupPolicy", unknown);
        response.put("unknownAliasBehavior", unknown);
        response.put("newAliasBehavior", behaviorView(definition.getNewAliasBehavior().isRecordEnabled(),
            definition.getNewAliasBehavior().getStreamDestinations(), newAliasScanListIds));
        return response;
    }

    private static Map<String,Object> aliasListCatalogView(AliasListDefinition definition,
                                                            Set<Long> unmatchedScanListIds,
                                                            Set<Long> newAliasScanListIds, Integer aliasCount,
                                                            Integer assignedChannelCount)
    {
        Map<String,Object> response = aliasListView(definition, unmatchedScanListIds, newAliasScanListIds);

        if(aliasCount != null)
        {
            response.put("aliasCount", aliasCount);
        }

        if(assignedChannelCount != null)
        {
            response.put("assignedChannelCount", assignedChannelCount);
        }

        return response;
    }

    private static Map<String,Object> conflictAliasView(Alias alias)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("aliasId", alias.getId());
        response.put("aliasListId", alias.getAliasListId());
        response.put("aliasListName", alias.getAliasListName());
        response.put("name", alias.getName());
        response.put("matcher", matcherView(alias.getMatchIdentifier()));
        return response;
    }

    private static Map<String,Object> behaviorView(boolean recordable, List<BroadcastChannel> destinations,
                                                    Set<Long> scanListIds)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("recordable", recordable);
        response.put("broadcastConfigurationIds", destinations.stream()
            .map(BroadcastChannel::getConfigurationId).toList());
        response.put("scanListIds", scanListIds.stream().sorted().toList());
        return response;
    }

    private static Map<String,Object> scanListSummaryView(AliasAdministrationService.ScanListSummary summary)
    {
        Map<String,Object> response = new LinkedHashMap<>(scanListView(summary.scanList()));
        response.put("editRevision", summary.editRevision());
        response.put("aliasCount", summary.aliasCount());
        response.put("unmatchedAliasListCount", summary.unmatchedAliasListCount());
        response.put("unmatchedAliasLists", summary.unmatchedAliasLists().stream()
            .map(AliasAdminHttpController::scanListCoverageAliasListView).toList());
        return response;
    }

    private static Map<String,Object> scanListCoverageAliasListView(
        AliasAdministrationService.ScanListCoverageAliasList aliasList)
    {
        return Map.of("aliasListId", aliasList.aliasListId(), "name", aliasList.name(), "family",
            familyName(AliasListFamily.valueOf(aliasList.family())));
    }

    private static Map<String,Object> scanListView(ScanList scanList)
    {
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("id", scanList.getId());
        response.put("sortOrder", scanList.getSortOrder());
        response.put("name", scanList.getName());
        response.put("description", scanList.getDescription());
        response.put("published", scanList.isPublished());
        response.put("default", scanList.isDefault());
        return response;
    }

    private static ScanList toScanList(long id, ScanListPayload payload) throws RequestException
    {
        return new ScanList(id, bounded(payload.sortOrder(), "sort_order", 0, 1_000_000),
            requiredText(payload.name(), "name", ScanList.MAXIMUM_NAME_LENGTH),
            optionalText(payload.description(), "description", ScanList.MAXIMUM_DESCRIPTION_LENGTH),
            required(payload.published(), "published"), required(payload.defaultScanList(), "default"));
    }

    private static Map<String,Object> scanListMutationResponse(
        AliasAdministrationService.ScanListMutationResult result)
    {
        return Map.of("revision", result.revision(), "scanListId", result.scanListId(),
            "affected", result.affected());
    }

    private static List<String> matcherFields(AliasIDType type)
    {
        return switch(type)
        {
            case P25_SUBSCRIBER_IDENTITY -> List.of("home_wacn", "home_system_id", "subscriber_id");
            case TALKGROUP, RADIO_ID -> List.of("value");
            case TALKGROUP_RANGE, RADIO_ID_RANGE -> List.of("minimum", "maximum");
            case STATUS, UNIT_STATUS -> List.of("status");
            case TONES -> List.of("tones");
            case DCS -> List.of("code");
            case ESN -> List.of("esn");
            default -> List.of();
        };
    }

    private static AliasIDType matcherType(String value) throws RequestException
    {
        return switch(requiredText(value, "matcher.type", 32))
        {
            case "talkgroup" -> AliasIDType.TALKGROUP;
            case "talkgroup_range" -> AliasIDType.TALKGROUP_RANGE;
            case "p25_subscriber_identity" -> AliasIDType.P25_SUBSCRIBER_IDENTITY;
            case "radio" -> AliasIDType.RADIO_ID;
            case "radio_range" -> AliasIDType.RADIO_ID_RANGE;
            case "user_status" -> AliasIDType.STATUS;
            case "unit_status" -> AliasIDType.UNIT_STATUS;
            case "tone_sequence" -> AliasIDType.TONES;
            case "dcs" -> AliasIDType.DCS;
            case "esn" -> AliasIDType.ESN;
            default -> throw invalid("matcher type is invalid");
        };
    }

    private static String matcherTypeName(AliasIDType type)
    {
        return switch(type)
        {
            case P25_SUBSCRIBER_IDENTITY -> "p25_subscriber_identity";
            case TALKGROUP -> "talkgroup";
            case TALKGROUP_RANGE -> "talkgroup_range";
            case RADIO_ID -> "radio";
            case RADIO_ID_RANGE -> "radio_range";
            case STATUS -> "user_status";
            case UNIT_STATUS -> "unit_status";
            case TONES -> "tone_sequence";
            case DCS -> "dcs";
            case ESN -> "esn";
            default -> throw new IllegalArgumentException("Unsupported alias matcher type");
        };
    }

    private static AliasListFamily requiredAliasListFamily(String value) throws RequestException
    {
        return switch(requiredText(value, "family", 16))
        {
            case "p25" -> AliasListFamily.P25;
            case "dmr" -> AliasListFamily.DMR;
            case "nxdn" -> AliasListFamily.NXDN;
            case "nbfm" -> AliasListFamily.NBFM;
            default -> throw invalid("family is invalid");
        };
    }

    private static String familyName(AliasListFamily family)
    {
        return switch(Objects.requireNonNull(family, "Alias-list family cannot be null"))
        {
            case P25 -> "p25";
            case DMR -> "dmr";
            case NXDN -> "nxdn";
            case NBFM -> "nbfm";
        };
    }

    private static void addProtocol(Map<String,Object> response, Protocol protocol)
    {
        response.put("protocol", protocolName(protocol));

        if(protocol == Protocol.APCO25)
        {
            response.put("variant", "phase_1");
        }
        else if(protocol == Protocol.APCO25_PHASE2)
        {
            response.put("variant", "phase_2");
        }
    }

    private static String protocolName(Protocol protocol)
    {
        return switch(Objects.requireNonNull(protocol, "Protocol cannot be null"))
        {
            case AM -> "am";
            case APCO25, APCO25_PHASE2 -> "p25";
            case DMR -> "dmr";
            case NXDN -> "nxdn";
            case NBFM -> "nbfm";
            case FLEETSYNC -> "fleetsync";
            case MDC1200 -> "mdc1200";
            default -> throw new IllegalArgumentException("Unsupported alias protocol");
        };
    }

    private static Protocol requiredProtocol(String protocol, String variant) throws RequestException
    {
        if(protocol == null)
        {
            throw invalid("protocol is invalid");
        }

        return switch(protocol)
        {
            case "am" -> protocolWithoutVariant(Protocol.AM, variant);
            case "p25" -> switch(variant)
            {
                case "phase_1" -> Protocol.APCO25;
                case "phase_2" -> Protocol.APCO25_PHASE2;
                case null, default -> throw invalid("variant is invalid for p25");
            };
            case "dmr" -> protocolWithoutVariant(Protocol.DMR, variant);
            case "nxdn" -> protocolWithoutVariant(Protocol.NXDN, variant);
            case "nbfm" -> protocolWithoutVariant(Protocol.NBFM, variant);
            case "fleetsync" -> protocolWithoutVariant(Protocol.FLEETSYNC, variant);
            case "mdc1200" -> protocolWithoutVariant(Protocol.MDC1200, variant);
            default -> throw invalid("protocol is invalid");
        };
    }

    private static Protocol protocolWithoutVariant(Protocol protocol, String variant) throws RequestException
    {
        if(variant != null)
        {
            throw invalid("variant is only valid for p25");
        }

        return protocol;
    }

    private static DCSCode dcsCode(String value) throws RequestException
    {
        if(value != null)
        {
            for(DCSCode code: DCSCode.values())
            {
                if(dcsCodeName(code).equals(value))
                {
                    return code;
                }
            }
        }

        throw invalid("code is invalid");
    }

    private static String dcsCodeName(DCSCode code)
    {
        return code.name().toLowerCase(Locale.ROOT);
    }

    private static AmbeTone tone(String value)
    {
        if(value != null)
        {
            for(AmbeTone tone: AmbeTone.ALL_VALID_TONES)
            {
                if(toneName(tone).equals(value))
                {
                    return tone;
                }
            }
        }

        return null;
    }

    private static String toneName(AmbeTone tone)
    {
        return tone.name().toLowerCase(Locale.ROOT);
    }

    private static AliasAdministrationService.GroupOperation groupOperation(String value) throws RequestException
    {
        return switch(value)
        {
            case null -> null;
            case "set" -> AliasAdministrationService.GroupOperation.SET;
            case "clear" -> AliasAdministrationService.GroupOperation.CLEAR;
            default -> throw invalid("group_operation is invalid");
        };
    }

    private static AliasAdministrationService.StreamOperation streamOperation(String value) throws RequestException
    {
        return switch(value)
        {
            case null -> null;
            case "add" -> AliasAdministrationService.StreamOperation.ADD;
            case "remove" -> AliasAdministrationService.StreamOperation.REMOVE;
            case "replace" -> AliasAdministrationService.StreamOperation.REPLACE;
            case "clear" -> AliasAdministrationService.StreamOperation.CLEAR;
            default -> throw invalid("stream_operation is invalid");
        };
    }

    private static AliasAdministrationService.MembershipOperation membershipOperation(String value)
        throws RequestException
    {
        return switch(value)
        {
            case "add" -> AliasAdministrationService.MembershipOperation.ADD;
            case "remove" -> AliasAdministrationService.MembershipOperation.REMOVE;
            case "replace" -> AliasAdministrationService.MembershipOperation.REPLACE;
            default -> throw invalid("operation is invalid");
        };
    }

    private static List<String> requiredConfigurationIds(List<String> configurationIds) throws RequestException
    {
        if(configurationIds == null || configurationIds.size() > AliasAdministrationService.MAX_BROADCAST_CHANNELS)
        {
            throw invalid("broadcast_configuration_ids is invalid");
        }

        Set<String> unique = new HashSet<>();
        List<String> canonical = new ArrayList<>(configurationIds.size());
        for(String configurationId: configurationIds)
        {
            String checked = requiredText(configurationId, "broadcast_configuration_ids", 36);
            try
            {
                checked = UUID.fromString(checked).toString();
            }
            catch(IllegalArgumentException exception)
            {
                throw invalid("broadcast_configuration_ids contains an invalid UUID");
            }
            if(!unique.add(checked))
            {
                throw invalid("broadcast_configuration_ids contains a duplicate");
            }
            canonical.add(checked);
        }
        return List.copyOf(canonical);
    }

    private static List<String> optionalConfigurationIds(List<String> configurationIds) throws RequestException
    {
        return configurationIds != null ? requiredConfigurationIds(configurationIds) : null;
    }

    private static List<Long> requiredIds(List<Long> ids) throws RequestException
    {
        if(ids == null || ids.isEmpty())
        {
            throw invalid("alias_ids is invalid");
        }
        return boundedIds(ids, "alias_ids", AliasAdministrationService.MAX_BULK_ALIASES);
    }

    private static List<Long> boundedIds(List<Long> ids, String field) throws RequestException
    {
        return boundedIds(ids, field, MAXIMUM_ADMIN_COLLECTION_ITEMS);
    }

    private static List<Long> boundedIds(List<Long> ids, String field, int maximum) throws RequestException
    {
        if(ids == null || ids.size() > maximum)
        {
            throw invalid(field + " is invalid");
        }
        Set<Long> unique = new HashSet<>();
        for(Long id : ids)
        {
            if(id == null || id <= 0 || !unique.add(id))
            {
                throw invalid(field + " must contain positive unique IDs");
            }
        }
        return List.copyOf(ids);
    }

    private static void putBoundedIds(Map<String,Object> response, String field, Set<Long> ids)
    {
        List<Long> ordered = ids.stream().sorted().toList();
        int returned = Math.min(ordered.size(), MAXIMUM_ADMIN_COLLECTION_ITEMS);
        response.put(field, ordered.subList(0, returned));
        response.put(field + "Total", ordered.size());
        response.put(field + "Truncated", returned < ordered.size());
    }

    private static Map<String,String> queryParameters(HttpExchange exchange, Set<String> allowed)
        throws RequestException
    {
        String raw = exchange.getRequestURI().getRawQuery();

        if(raw == null)
        {
            return Map.of();
        }

        if(raw.isEmpty() || raw.length() > 512)
        {
            throw invalid("query parameters are invalid");
        }

        Map<String,String> parameters = new LinkedHashMap<>();

        for(String entry: raw.split("&", -1))
        {
            int separator = entry.indexOf('=');

            if(separator < 1 || separator != entry.lastIndexOf('='))
            {
                throw invalid("query parameters are invalid");
            }

            try
            {
                String name = ApiRequestDecoder.decodeComponent(entry.substring(0, separator), true);
                String value = ApiRequestDecoder.decodeComponent(entry.substring(separator + 1), true);

                if(!allowed.contains(name) || parameters.putIfAbsent(name, value) != null)
                {
                    throw invalid("query parameters are invalid");
                }
            }
            catch(IllegalArgumentException exception)
            {
                throw invalid("query parameters contain invalid percent encoding");
            }
        }

        return Map.copyOf(parameters);
    }

    private static long requiredPositiveQuery(Map<String,String> parameters, String name) throws RequestException
    {
        String value = parameters.get(name);

        if(value == null)
        {
            throw invalid(name + " is required");
        }

        return positiveDecimal(value, name);
    }

    private static boolean optionalBoolean(Map<String,String> parameters, String name, boolean defaultValue)
        throws RequestException
    {
        String value = parameters.get(name);

        if(value == null)
        {
            return defaultValue;
        }
        else if("true".equals(value))
        {
            return true;
        }
        else if("false".equals(value))
        {
            return false;
        }

        throw invalid(name + " must be true or false");
    }

    private static String optionalAliasExportToken(HttpExchange exchange) throws RequestException
    {
        String query = exchange.getRequestURI().getRawQuery();

        if(query == null)
        {
            return null;
        }

        String prefix = "export_token=";

        if(query.length() > prefix.length() + 32 || !query.startsWith(prefix) || query.indexOf('&') >= 0)
        {
            throw invalid("Only one export_token query parameter is supported");
        }

        String token;

        try
        {
            token = ApiRequestDecoder.decodeComponent(query.substring(prefix.length()), true);
        }
        catch(IllegalArgumentException exception)
        {
            throw invalid("export_token contains invalid percent encoding");
        }

        if(!WebRequestSecurity.isValidAliasExportToken(token))
        {
            throw invalid("export_token is invalid");
        }

        return token;
    }

    private static String requiredEditRevision(String value) throws RequestException
    {
        if(value == null || !value.matches("[0-9a-f]{64}"))
        {
            throw invalid("Reopen these settings before saving again");
        }
        return value;
    }

    private static long requiredItemId(String path, String collection) throws RequestException
    {
        String prefix = collection + "/";
        if(path == null || !path.startsWith(prefix) || path.substring(prefix.length()).contains("/"))
        {
            throw error(404, "not_found", "Not found");
        }
        try
        {
            return positiveDecimal(ApiRequestDecoder.decodeComponent(path.substring(prefix.length()), false), "id");
        }
        catch(IllegalArgumentException exception)
        {
            throw invalid("id contains invalid percent encoding");
        }
    }

    private static long positiveDecimal(String value, String field) throws RequestException
    {
        try
        {
            if(value == null || !value.matches("[0-9]+"))
            {
                throw new NumberFormatException();
            }

            long parsed = Long.parseLong(value);
            if(parsed <= 0)
            {
                throw invalid(field + " is invalid");
            }
            return parsed;
        }
        catch(NumberFormatException exception)
        {
            throw invalid(field + " is invalid");
        }
    }

    private static <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException, RequestException
    {
        return readJson(exchange, type, MAXIMUM_JSON_BODY_BYTES);
    }

    private static <T> T readJson(HttpExchange exchange, Class<T> type, int maximumBytes) throws IOException, RequestException
    {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if(contentType == null || !"application/json".equals(contentType.toLowerCase(Locale.ROOT)
            .split(";", 2)[0].strip()))
        {
            throw error(415, "invalid_content_type", "Content-Type must be application/json");
        }

        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if(length != null)
        {
            try
            {
                long parsed = Long.parseLong(length);
                if(parsed < 0)
                {
                    throw invalid("Content-Length is invalid");
                }
                if(parsed > maximumBytes)
                {
                    throw error(413, "request_too_large", "The JSON request is too large");
                }
            }
            catch(NumberFormatException exception)
            {
                throw invalid("Content-Length is invalid");
            }
        }

        byte[] bytes = ApiRequestDecoder.readBody(exchange, maximumBytes);

        try
        {
            if(bytes.length == 0)
            {
                throw invalid("A JSON request body is required");
            }
            if(bytes.length > maximumBytes)
            {
                throw error(413, "request_too_large", "The JSON request is too large");
            }
            return OBJECT_MAPPER.readValue(bytes, type);
        }
        catch(RequestException exception)
        {
            throw exception;
        }
        catch(Exception exception)
        {
            throw invalid("The JSON body is invalid");
        }
        finally
        {
            Arrays.fill(bytes, (byte)0);
        }
    }

    private static void requireNoQuery(HttpExchange exchange) throws RequestException
    {
        if(exchange.getRequestURI().getRawQuery() != null)
        {
            throw invalid("query parameters are not supported");
        }
    }

    private static void requireNoBody(HttpExchange exchange) throws RequestException
    {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if(length != null && !"0".equals(length) || exchange.getRequestHeaders().containsKey("Transfer-Encoding"))
        {
            throw invalid("This request cannot include a body");
        }
    }

    private static void requireMethod(HttpExchange exchange, String method) throws RequestException
    {
        if(!method.equals(exchange.getRequestMethod()))
        {
            exchange.getResponseHeaders().set("Allow", method);
            throw error(405, "method_not_allowed", "Method not allowed");
        }
    }

    private static void methodNotAllowed(HttpExchange exchange, String allow) throws IOException
    {
        exchange.getResponseHeaders().set("Allow", allow);
        sendError(exchange, 405, "method_not_allowed", "Method not allowed");
    }

    private static long requiredRevision(Long revision) throws RequestException
    {
        return requiredPositiveOrZero(revision, "revision");
    }

    private static long requiredPositive(Long value, String field) throws RequestException
    {
        if(value == null || value <= 0)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static Long optionalPositive(Long value, String field) throws RequestException
    {
        return value == null ? null : requiredPositive(value, field);
    }

    private static long requiredPositiveOrZero(Long value, String field) throws RequestException
    {
        if(value == null || value < 0)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static int bounded(Integer value, String field, int minimum, int maximum) throws RequestException
    {
        if(value == null || value < minimum || value > maximum)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static String requiredText(String value, String field, int maximum) throws RequestException
    {
        if(value == null || value.isBlank() || value.length() > maximum)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static String optionalText(String value, String field, int maximum) throws RequestException
    {
        if(value != null && value.length() > maximum)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static <T> T required(T value, String field) throws RequestException
    {
        if(value == null)
        {
            throw invalid(field + " is invalid");
        }
        return value;
    }

    private static <T> List<T> boundedCollection(List<T> values, String field) throws RequestException
    {
        if(values == null || values.size() > MAXIMUM_ADMIN_COLLECTION_ITEMS)
        {
            throw error(422, "collection_limit_exceeded",
                field + " exceeds the maximum of " + MAXIMUM_ADMIN_COLLECTION_ITEMS + " items");
        }

        return values;
    }

    private static <T> void putBoundedOptions(Map<String,Object> response, String field, List<T> values)
    {
        List<T> safeValues = values != null ? values : List.of();
        int returned = Math.min(safeValues.size(), MAXIMUM_ADMIN_COLLECTION_ITEMS);
        response.put(field, List.copyOf(safeValues.subList(0, returned)));
        response.put(field + "Total", safeValues.size());
        response.put(field + "Truncated", returned < safeValues.size());
    }

    /** Keeps the selected list's effective streaming defaults named even when the general picker is truncated. */
    private static List<AliasAdministrationService.BroadcastDestination> prioritizedDefaultStreams(
        AliasAdministrationService.Options options)
    {
        Set<String> defaults = options.aliasList().getUnmatchedTalkgroupPolicy().getStreamDestinations().stream()
            .map(BroadcastChannel::getConfigurationId).collect(java.util.stream.Collectors.toSet());
        options.aliasList().getNewAliasBehavior().getStreamDestinations().stream()
            .map(BroadcastChannel::getConfigurationId).forEach(defaults::add);
        if(defaults.isEmpty())
        {
            return options.streams();
        }
        return java.util.stream.Stream.concat(
            options.streams().stream().filter(stream -> defaults.contains(stream.configurationId())),
            options.streams().stream().filter(stream -> !defaults.contains(stream.configurationId()))).toList();
    }

    private static void sendError(HttpExchange exchange, int status, String code, String message) throws IOException
    {
        sendError(exchange, status, code, message, null);
    }

    private static void sendError(HttpExchange exchange, int status, String code, String message, String field)
        throws IOException
    {
        WebRequestSecurity.prepareSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Vary", "Cookie");
        ApiHttpResponse.sendError(exchange, status, code, message, field);
    }

    private static void sendData(HttpExchange exchange, int status, Object value) throws IOException
    {
        WebRequestSecurity.prepareSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Vary", "Cookie");
        ApiHttpResponse.sendData(exchange, status, value);
    }

    private static String safeMessage(RuntimeException exception, String fallback)
    {
        String message = exception.getMessage();
        return message == null || message.isBlank() || message.length() > 240 ? fallback : message;
    }

    private static RequestException invalid(String message)
    {
        return error(400, "invalid_request", message);
    }

    private static RequestException error(int status, String code, String message)
    {
        return error(status, code, message, null);
    }

    private static RequestException error(int status, String code, String message, String field)
    {
        return new RequestException(status, code, message, field);
    }

    private record CreateListRequest(String name, String family) {}
    private record RenameListRequest(String name, String editRevision) {}
    private record DeleteListRequest(Long revision, Boolean confirmed) {}
    private record UnmatchedPolicyRequest(String editRevision, Boolean recordable,
                                          List<String> broadcastConfigurationIds,
                                          List<Long> scanListIds) {}
    private record AliasListDefaultsRequest(String editRevision, BehaviorRequest unknownAliasBehavior,
                                            BehaviorRequest newAliasBehavior) {}
    private record BehaviorRequest(Boolean recordable, List<String> broadcastConfigurationIds,
                                   List<Long> scanListIds) {}
    private record RevisionRequest(String editRevision) {}
    private record AliasRequest(String editRevision, AliasPayload alias) {}
    private record BulkRequest(Long revision, List<Long> aliasIds, Long aliasListId, Integer color, String iconName,
                               Boolean recordable, Boolean recordMbe, Boolean transcribeRecordings, String groupOperation, String group, String streamOperation,
                               List<String> broadcastConfigurationIds, Boolean delete) {}
    private record AliasPayload(Long aliasListId, String name, String description, String group, Integer color,
                                String iconName, Boolean recordable, Boolean recordMbe, Boolean transcribeRecordings, List<String> broadcastConfigurationIds,
                                Integer streamAsTalkgroup, MatcherPayload matcher, List<Long> scanListIds) {}
    private record AliasView(long id, long aliasListId, String name, String description, String group, int color,
                             String iconName, boolean recordable, boolean recordMbe, boolean transcribeRecordings,
                             List<String> broadcastConfigurationIds, Integer streamAsTalkgroup, boolean overlap,
                             Map<String,Object> matcher, Set<Long> scanListIds) {}
    private record ScanListRequest(String editRevision, ScanListPayload scanList) {}
    private record ScanListPayload(Integer sortOrder, String name, String description, Boolean published,
                                   @JsonProperty("default") Boolean defaultScanList) {}
    private record ScanListMembershipRequest(String editRevision, String operation, List<Long> aliasIds,
                                             List<Long> unmatchedAliasListIds, AliasScopePayload aliasScope) {}
    private record AliasScopePayload(Long aliasListId) {}
    private record TonePayload(String tone, Integer duration) {}

    private record MatcherPayload(String type, String protocol, String variant, Integer value, Integer minimum,
                                  Integer maximum, Integer status, String code, String esn, List<TonePayload> tones,
                                  Integer homeWacn, Integer homeSystemId, Integer subscriberId)
    {}

    private static final class RequestException extends Exception
    {
        private final int mStatus;
        private final String mCode;
        private final String mField;

        private RequestException(int status, String code, String message, String field)
        {
            super(message);
            mStatus = status;
            mCode = code;
            mField = field;
        }

        private int status()
        {
            return mStatus;
        }

        private String code()
        {
            return mCode;
        }

        private String field()
        {
            return mField;
        }
    }

    interface AliasListDeletion
    {
        AliasAdministrationService.DeleteImpact impact(long aliasListId);

        AliasAdministrationService.MutationResult delete(long aliasListId, long revision, boolean confirmed);
    }

    @FunctionalInterface
    public interface AliasListExporter
    {
        AliasListExport prepare(long aliasListId) throws Exception;
    }

    public record AliasListExport(Path path, String fileName, long rowCount, long byteCount,
                                  AutoCloseable cleanup) implements AutoCloseable
    {
        public AliasListExport
        {
            Objects.requireNonNull(path, "Alias export path cannot be null");
            Objects.requireNonNull(fileName, "Alias export file name cannot be null");
            Objects.requireNonNull(cleanup, "Alias export cleanup cannot be null");
        }

        @Override
        public void close() throws Exception
        {
            cleanup.close();
        }
    }
}
