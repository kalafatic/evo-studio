package eu.kalafatic.dstudio.infrastructure.clean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.dstudio.core.clean.CleanAction;
import eu.kalafatic.dstudio.core.clean.CleanCategory;
import eu.kalafatic.dstudio.core.clean.CleanCategorySummary;
import eu.kalafatic.dstudio.core.clean.CleanExecutionResult;
import eu.kalafatic.dstudio.core.clean.CleanItem;
import eu.kalafatic.dstudio.core.clean.CleanItemResult;
import eu.kalafatic.dstudio.core.clean.CleanManifestSummary;
import eu.kalafatic.dstudio.core.clean.CleanPreview;
import eu.kalafatic.dstudio.core.clean.CleanScope;
import eu.kalafatic.dstudio.core.clean.CleanupService;
import eu.kalafatic.dstudio.core.harness.HarnessRegistry;
import eu.kalafatic.dstudio.core.inference.InferenceEngineRegistry;
import eu.kalafatic.dstudio.core.inference.InferenceService;
import eu.kalafatic.dstudio.core.service.ExecutionService;
import eu.kalafatic.dstudio.infrastructure.config.DStudioPaths;
import eu.kalafatic.dstudio.infrastructure.persistence.JsonSupport;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteDatabaseManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Workspace-independent DStudio CLEAN implementation. Plans from live SQLite state,
 * performs all database deletions in a single transaction on a fresh connection, deletes
 * only exclusively owned filesystem cache directories inside {@code harness-runs}, then
 * verifies integrity and writes an immutable manifest.
 */
public class DStudioCleanupService implements CleanupService {

    public static final String APPLICATION = "DSTUDIO";
    public static final int SETTINGS_RETENTION = 10;
    public static final int MANIFEST_SCHEMA_VERSION = 1;
    private static final List<String> TERMINAL_EXECUTION_STATUSES =
            List.of("COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT");

    private final DStudioPaths paths;
    private final SqliteDatabaseManager databaseManager;
    private final ExecutionService executionService;
    private final InferenceService inferenceService;
    private final HarnessRegistry harnessRegistry;
    private final InferenceEngineRegistry inferenceEngineRegistry;
    private final ObjectMapper mapper = JsonSupport.MAPPER;

    public DStudioCleanupService(DStudioPaths paths, SqliteDatabaseManager databaseManager,
            ExecutionService executionService, InferenceService inferenceService,
            HarnessRegistry harnessRegistry, InferenceEngineRegistry inferenceEngineRegistry) {
        this.paths = paths;
        this.databaseManager = databaseManager;
        this.executionService = executionService;
        this.inferenceService = inferenceService;
        this.harnessRegistry = harnessRegistry;
        this.inferenceEngineRegistry = inferenceEngineRegistry;
    }

    @Override
    public CleanPreview preview(CleanScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        String operationId = "clean-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 16);
        String generatedAt = Instant.now().toString();
        Plan plan;
        try (Connection connection = databaseManager.openConnection()) {
            plan = buildPlan(scope, connection, false);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build CLEAN preview: " + e.getMessage(), e);
        }
        List<CleanCategorySummary> categories = summarize(plan);
        CleanPreview preview = new CleanPreview(APPLICATION, operationId, generatedAt, scope,
                SETTINGS_RETENTION, plan.planHash, categories);
        writePreviewManifest(preview, plan);
        return preview;
    }

    @Override
    public CleanExecutionResult execute(String operationId, CleanScope scope, boolean confirm) {
        return execute(operationId, scope, confirm, false);
    }

    @Override
    public CleanExecutionResult execute(String operationId, CleanScope scope, boolean confirm,
            boolean force) {
        DStudioPaths.validateOperationId(operationId);
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        if (!confirm) {
            throw new IllegalArgumentException("CLEAN execution requires explicit confirm=true");
        }
        Path manifestFile = paths.getCleanupManifestFile(operationId);
        if (!Files.isRegularFile(manifestFile)) {
            throw new IllegalStateException("Unknown CLEAN preview/manifest: " + operationId);
        }
        JsonNode existing;
        try {
            existing = mapper.readTree(Files.readString(manifestFile, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Invalid CLEAN manifest " + operationId + ": "
                    + e.getMessage(), e);
        }
        if (!APPLICATION.equals(existing.path("application").asText())) {
            throw new IllegalStateException("CLEAN manifest application mismatch: " + operationId);
        }
        String manifestScope = existing.path("scope").asText("");
        if (!scope.name().equals(manifestScope)) {
            throw new IllegalStateException("CLEAN manifest scope mismatch: expected "
                    + manifestScope + " but request was " + scope.name());
        }
        String existingStatus = existing.path("status").asText("");
        if ("COMPLETED".equals(existingStatus)) {
            return completedResultFromManifest(operationId, manifestFile, existing);
        }
        boolean effectiveForce = force || existing.path("forceDelete").asBoolean(false);
        String startedAt = Instant.now().toString();
        writeRunningManifest(operationId, existing, startedAt, effectiveForce);

        Plan plan;
        try (Connection connection = databaseManager.openConnection()) {
            plan = buildPlan(scope, connection, effectiveForce);
        } catch (Exception e) {
            String message = "Failed to plan live CLEAN state: " + e.getMessage();
            writeFailedManifest(operationId, scope, startedAt, existing, message, effectiveForce);
            throw new IllegalStateException(message, e);
        }
        if (effectiveForce) {
            cancelActiveWork(plan);
        }

        List<PlanEntry> deleteEntries = new ArrayList<>();
        for (PlanEntry entry : plan.entries) {
            if (entry.action == CleanAction.DELETE) {
                deleteEntries.add(entry);
            }
        }
        List<PlanEntry> dbDeleteEntries = new ArrayList<>();
        List<PlanEntry> fsDeleteEntries = new ArrayList<>();
        for (PlanEntry entry : deleteEntries) {
            if ("caches".equals(entry.table)) {
                fsDeleteEntries.add(entry);
            } else {
                dbDeleteEntries.add(entry);
            }
        }

        boolean dbCommitted = false;
        String dbFailure = null;
        if (!dbDeleteEntries.isEmpty()) {
            try (Connection connection = databaseManager.openConnection()) {
                connection.setAutoCommit(false);
                try {
                    for (PlanEntry entry : dbDeleteEntries) {
                        applyDbDelete(connection, entry);
                    }
                    clearDanglingSelections(connection);
                    connection.commit();
                    dbCommitted = true;
                } catch (Exception e) {
                    try {
                        connection.rollback();
                    } catch (Exception ignored) {
                        // preserve the original failure
                    }
                    dbFailure = e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage();
                }
            } catch (Exception e) {
                dbFailure = e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage();
            }
        } else {
            dbCommitted = true;
        }

        if (dbCommitted && !dbDeleteEntries.isEmpty()) {
            synchronizeRegistries(plan);
        }

        Map<PlanEntry, String> results = new HashMap<>();
        Map<PlanEntry, String> failures = new HashMap<>();
        if (dbFailure != null) {
            for (PlanEntry entry : dbDeleteEntries) {
                results.put(entry, "FAILED");
                failures.put(entry, "Database transaction rolled back: " + dbFailure);
            }
            for (PlanEntry entry : fsDeleteEntries) {
                results.put(entry, "FAILED");
                failures.put(entry, "Database transaction rolled back; filesystem deletion skipped");
            }
        } else {
            for (PlanEntry entry : dbDeleteEntries) {
                results.put(entry, "DELETED");
            }
            for (PlanEntry entry : fsDeleteEntries) {
                String failure = deleteContainedDirectory(entry);
                if (failure == null) {
                    results.put(entry, "DELETED");
                } else {
                    results.put(entry, "FAILED");
                    failures.put(entry, failure);
                }
            }
        }
        for (PlanEntry entry : plan.entries) {
            if (entry.action != CleanAction.DELETE) {
                results.put(entry, resultForNonDelete(entry.action));
            }
        }

        String integrity = checkIntegrity();
        int remainingDeletes = countRemainingDeletes(scope, effectiveForce);
        boolean integrityOk = "ok".equalsIgnoreCase(integrity);
        boolean verificationPassed = integrityOk && remainingDeletes == 0;
        String status = determineStatus(plan, results, verificationPassed);

        writeFinalManifest(operationId, scope, startedAt, status, plan, results, failures,
                verificationPassed, remainingDeletes, effectiveForce);
        List<CleanItemResult> itemResults = new ArrayList<>();
        for (PlanEntry entry : plan.entries) {
            String result = results.getOrDefault(entry, resultForNonDelete(entry.action));
            String failureReason = failures.getOrDefault(entry, "");
            itemResults.add(new CleanItemResult(entry.category, entry.subCategory, entry.id,
                    entry.location, entry.action, result, failureReason));
        }
        return new CleanExecutionResult(operationId, APPLICATION, startedAt, status,
                manifestFile.toString(), itemResults);
    }

    @Override
    public List<CleanManifestSummary> listManifests() {
        Path directory = paths.getCleanupManifestsDirectory();
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        List<CleanManifestSummary> summaries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(directory)) {
            for (Path file : stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted().toList()) {
                try {
                    JsonNode root = mapper.readTree(Files.readString(file,
                            StandardCharsets.UTF_8));
                    String operationId = root.path("operationId").asText(
                            file.getFileName().toString().replaceFirst("\\.json$", ""));
                    CleanScope scope;
                    try {
                        scope = CleanScope.valueOf(root.path("scope").asText(""));
                    } catch (Exception e) {
                        continue;
                    }
                    JsonNode entries = root.path("entries");
                    int entryCount = entries.isArray() ? entries.size() : 0;
                    int remaining = root.path("verification").path("remainingDeletes")
                            .asInt(0);
                    summaries.add(new CleanManifestSummary(operationId,
                            root.path("application").asText(APPLICATION),
                            root.path("timestamp").asText(""),
                            scope,
                            root.path("status").asText(""),
                            root.path("settingsRetention").asInt(SETTINGS_RETENTION),
                            root.path("planHash").asText(""),
                            file.toAbsolutePath().normalize().toString(),
                            entryCount,
                            remaining));
                } catch (Exception ignored) {
                    // A malformed manifest is skipped from the listing, never rewritten.
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to list CLEAN manifests: "
                    + e.getMessage(), e);
        }
        summaries.sort(Comparator.comparing(CleanManifestSummary::timestamp).reversed()
                .thenComparing(CleanManifestSummary::operationId));
        return summaries;
    }

    @Override
    public Optional<Map<String, Object>> findManifest(String operationId) {
        DStudioPaths.validateOperationId(operationId);
        Path file = paths.getCleanupManifestFile(operationId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            @SuppressWarnings("unchecked")
            Map<String, Object> map = mapper.convertValue(root, LinkedHashMap.class);
            return Optional.of(map);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid CLEAN manifest " + operationId + ": "
                    + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ planning

    private Plan buildPlan(CleanScope scope, Connection connection, boolean force)
            throws Exception {
        PlanContext context = new PlanContext();
        context.force = force;
        context.connection = connection;
        context.activeExecutionIds.addAll(computeActiveExecutionIds(connection));
        context.executions = loadExecutionRows(connection);
        context.projects = loadProjectRows(connection);
        for (ExecutionRow row : context.executions) {
            if (!isTerminalStatus(row.status)) {
                context.activeExecutionIds.add(row.id);
            }
        }
        if (force) {
            // Preserve the live active ids for cooperative cancellation, but plan every
            // blocked execution/chat/project/cache as DELETE for explicit force mode.
            context.forceCancelExecutionIds.addAll(context.activeExecutionIds);
            context.activeExecutionIds.clear();
        }
        context.projectsIncluded = scope == CleanScope.GLOBAL || scope == CleanScope.PROJECTS;
        if (context.projectsIncluded) {
            for (ProjectRow project : context.projects) {
                boolean referencedByActive = context.executions.stream().anyMatch(row ->
                        project.id.equals(row.projectId)
                                && context.activeExecutionIds.contains(row.id));
                if (!referencedByActive) {
                    context.deletableProjectIds.add(project.id);
                }
            }
        }
        List<CleanCategory> categories = new ArrayList<>();
        for (CleanCategory category : CleanCategory.values()) {
            if (categoryInScope(scope, category)) {
                categories.add(category);
            }
        }
        Plan plan = new Plan(scope);
        plan.categories.addAll(categories);
        for (CleanCategory category : categories) {
            List<PlanEntry> entries = switch (category) {
                case SETTINGS -> planSettings(connection, context);
                case SESSIONS -> planSessions(context);
                case CHATS -> planChats(connection, context);
                case PROJECTS -> planProjects(context);
                case REPOSITORY_REGISTRATIONS -> List.of();
                case EVO_MODEL_REGISTRATIONS, EVO_MODEL_ARTIFACTS -> List.of();
                case CACHES -> planCaches(connection, context);
            };
            List<PlanEntry> sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparing((PlanEntry e) -> e.subCategory)
                    .thenComparing(e -> e.id)
                    .thenComparing(e -> e.action.name()));
            plan.entries.addAll(sorted);
        }
        if (force) {
            plan.cancelExecutionIds.addAll(context.forceCancelExecutionIds);
            plan.cancelInferenceSessionIds.addAll(context.forceCancelInferenceIds);
        }
        plan.planHash = computePlanHash(scope, plan.entries);
        return plan;
    }

    private static boolean categoryInScope(CleanScope scope, CleanCategory category) {
        return switch (scope) {
            case GLOBAL -> true;
            case SETTINGS -> category == CleanCategory.SETTINGS;
            case SESSIONS_CHATS -> category == CleanCategory.SESSIONS
                    || category == CleanCategory.CHATS;
            case PROJECTS -> category == CleanCategory.PROJECTS
                    || category == CleanCategory.REPOSITORY_REGISTRATIONS;
            case REPOSITORIES -> category == CleanCategory.REPOSITORY_REGISTRATIONS;
            case EVO_MODELS -> category == CleanCategory.EVO_MODEL_REGISTRATIONS
                    || category == CleanCategory.EVO_MODEL_ARTIFACTS;
        };
    }

    private List<PlanEntry> planSettings(Connection connection, PlanContext context)
            throws Exception {
        List<PlanEntry> entries = new ArrayList<>();

        Path propertiesFile = paths.getPropertiesFile();
        if (Files.isRegularFile(propertiesFile)) {
            long size = safeFileSize(propertiesFile);
            long updated = safeLastModified(propertiesFile);
            entries.add(new PlanEntry(CleanCategory.SETTINGS, "configuration",
                    "dstudio.properties", propertiesFile.toAbsolutePath().normalize().toString(),
                    size, updated, CleanAction.RETAIN,
                    "global single configuration retained", "none"));
        }

        // execution_configs: 10 newest per scope (GLOBAL/PROJECT/TASK), orphans always deleted.
        Set<String> existingProjectIds = new HashSet<>();
        for (ProjectRow row : context.projects) {
            existingProjectIds.add(row.id);
        }
        List<ExecutionConfigRow> configs = loadExecutionConfigRows(connection);
        Map<String, List<ExecutionConfigRow>> configGroups = new LinkedHashMap<>();
        for (ExecutionConfigRow row : configs) {
            boolean orphan = "PROJECT".equals(row.scope)
                    && (!existingProjectIds.contains(row.scopeKey)
                            || context.deletableProjectIds.contains(row.scopeKey));
            if (orphan) {
                entries.add(dbEntry(CleanCategory.SETTINGS, "execution_configs",
                        row.scope + ":" + row.scopeKey,
                        "dstudio.db#execution_configs/" + row.scope + "/" + row.scopeKey,
                        0, parseUpdatedAtMillis(row.updatedAt, null),
                        CleanAction.DELETE, "orphan", "execution_configs",
                        Map.of("scope", row.scope, "scopeKey", row.scopeKey)));
            } else {
                configGroups.computeIfAbsent(row.scope, k -> new ArrayList<>()).add(row);
            }
        }
        for (Map.Entry<String, List<ExecutionConfigRow>> group : configGroups.entrySet()) {
            List<ExecutionConfigRow> rows = new ArrayList<>(group.getValue());
            rows.sort(Comparator.comparingLong((ExecutionConfigRow r) ->
                            parseUpdatedAtMillis(r.updatedAt, null)).reversed()
                    .thenComparing(r -> r.scopeKey));
            for (int i = 0; i < rows.size(); i++) {
                ExecutionConfigRow row = rows.get(i);
                boolean keep = i < SETTINGS_RETENTION;
                entries.add(dbEntry(CleanCategory.SETTINGS, "execution_configs",
                        row.scope + ":" + row.scopeKey,
                        "dstudio.db#execution_configs/" + row.scope + "/" + row.scopeKey,
                        0, parseUpdatedAtMillis(row.updatedAt, null),
                        keep ? CleanAction.RETAIN : CleanAction.DELETE,
                        keep ? "retained: within " + SETTINGS_RETENTION
                                + " newest execution_configs for scope " + row.scope
                                : "delete: outside " + SETTINGS_RETENTION
                                        + " newest execution_configs for scope " + row.scope,
                        "execution_configs",
                        Map.of("scope", row.scope, "scopeKey", row.scopeKey)));
            }
        }

        // agent_profiles: 10 newest by updated_at fallback created_at, tie id ascending.
        List<ProfileRow> profiles = loadRows(connection,
                "SELECT id, created_at, updated_at FROM agent_profiles ORDER BY id",
                rs -> new ProfileRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        profiles.sort(Comparator.comparingLong((ProfileRow r) ->
                        parseUpdatedAtMillis(r.updatedAt, r.createdAt)).reversed()
                .thenComparing(r -> r.id));
        for (int i = 0; i < profiles.size(); i++) {
            ProfileRow row = profiles.get(i);
            boolean keep = i < SETTINGS_RETENTION;
            entries.add(dbEntry(CleanCategory.SETTINGS, "agent_profiles", row.id,
                    "dstudio.db#agent_profiles/" + row.id, 0,
                    parseUpdatedAtMillis(row.updatedAt, row.createdAt),
                    keep ? CleanAction.RETAIN : CleanAction.DELETE,
                    keep ? "retained: within " + SETTINGS_RETENTION
                            + " newest agent_profiles"
                            : "delete: outside " + SETTINGS_RETENTION
                                    + " newest agent_profiles",
                    "agent_profiles", Map.of("id", row.id)));
        }

        // harnesses + harness_config.
        List<ProfileRow> harnesses = loadRows(connection,
                "SELECT id, created_at, updated_at FROM harnesses ORDER BY id",
                rs -> new ProfileRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        harnesses.sort(Comparator.comparingLong((ProfileRow r) ->
                        parseUpdatedAtMillis(r.updatedAt, r.createdAt)).reversed()
                .thenComparing(r -> r.id));
        Set<String> allHarnessIds = new HashSet<>();
        Set<String> deletedHarnessIds = new HashSet<>();
        for (ProfileRow row : harnesses) {
            allHarnessIds.add(row.id);
        }
        for (int i = 0; i < harnesses.size(); i++) {
            ProfileRow row = harnesses.get(i);
            boolean keep = i < SETTINGS_RETENTION;
            if (!keep) {
                deletedHarnessIds.add(row.id);
            }
            entries.add(dbEntry(CleanCategory.SETTINGS, "harnesses", row.id,
                    "dstudio.db#harnesses/" + row.id, 0,
                    parseUpdatedAtMillis(row.updatedAt, row.createdAt),
                    keep ? CleanAction.RETAIN : CleanAction.DELETE,
                    keep ? "retained: within " + SETTINGS_RETENTION + " newest harnesses"
                            : "delete: outside " + SETTINGS_RETENTION + " newest harnesses",
                    "harnesses", Map.of("id", row.id)));
        }
        for (String harnessId : loadSingleColumn(connection,
                "SELECT harness_id FROM harness_config ORDER BY harness_id")) {
            if (deletedHarnessIds.contains(harnessId)) {
                entries.add(dbEntry(CleanCategory.SETTINGS, "harness_config", harnessId,
                        "dstudio.db#harness_config/" + harnessId, 0, 0, CleanAction.DELETE,
                        "cascade: harness registration deleted", "harness_config",
                        Map.of("id", harnessId)));
            } else if (!allHarnessIds.contains(harnessId)) {
                entries.add(dbEntry(CleanCategory.SETTINGS, "harness_config", harnessId,
                        "dstudio.db#harness_config/" + harnessId, 0, 0, CleanAction.DELETE,
                        "orphan", "harness_config", Map.of("id", harnessId)));
            }
        }

        // inference_engines + inference_engine_config.
        List<ProfileRow> engines = loadRows(connection,
                "SELECT id, created_at, updated_at FROM inference_engines ORDER BY id",
                rs -> new ProfileRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        engines.sort(Comparator.comparingLong((ProfileRow r) ->
                        parseUpdatedAtMillis(r.updatedAt, r.createdAt)).reversed()
                .thenComparing(r -> r.id));
        Set<String> allEngineIds = new HashSet<>();
        Set<String> deletedEngineIds = new HashSet<>();
        for (ProfileRow row : engines) {
            allEngineIds.add(row.id);
        }
        for (int i = 0; i < engines.size(); i++) {
            ProfileRow row = engines.get(i);
            boolean keep = i < SETTINGS_RETENTION;
            if (!keep) {
                deletedEngineIds.add(row.id);
            }
            entries.add(dbEntry(CleanCategory.SETTINGS, "inference_engines", row.id,
                    "dstudio.db#inference_engines/" + row.id, 0,
                    parseUpdatedAtMillis(row.updatedAt, row.createdAt),
                    keep ? CleanAction.RETAIN : CleanAction.DELETE,
                    keep ? "retained: within " + SETTINGS_RETENTION
                            + " newest inference_engines"
                            : "delete: outside " + SETTINGS_RETENTION
                                    + " newest inference_engines",
                    "inference_engines", Map.of("id", row.id)));
        }
        for (String engineId : loadSingleColumn(connection,
                "SELECT engine_id FROM inference_engine_config ORDER BY engine_id")) {
            if (deletedEngineIds.contains(engineId)) {
                entries.add(dbEntry(CleanCategory.SETTINGS, "inference_engine_config", engineId,
                        "dstudio.db#inference_engine_config/" + engineId, 0, 0,
                        CleanAction.DELETE, "cascade: inference engine registration deleted",
                        "inference_engine_config", Map.of("id", engineId)));
            } else if (!allEngineIds.contains(engineId)) {
                entries.add(dbEntry(CleanCategory.SETTINGS, "inference_engine_config", engineId,
                        "dstudio.db#inference_engine_config/" + engineId, 0, 0,
                        CleanAction.DELETE, "orphan", "inference_engine_config",
                        Map.of("id", engineId)));
            }
        }
        return entries;
    }

    private List<PlanEntry> planSessions(PlanContext context) throws Exception {
        List<PlanEntry> entries = new ArrayList<>();
        Map<String, CleanAction> executionActions = new HashMap<>();
        for (ExecutionRow row : context.executions) {
            boolean active = !context.force
                    && (context.activeExecutionIds.contains(row.id)
                    || !isTerminalStatus(row.status));
            CleanAction action = active ? CleanAction.BLOCK : CleanAction.DELETE;
            executionActions.put(row.id, action);
            long updated = parseUpdatedAtMillis(row.completedAt, row.createdAt);
            entries.add(dbEntry(CleanCategory.SESSIONS, "executions", row.id,
                    "dstudio.db#executions/" + row.id, 0, updated, action,
                    active ? "active execution" : "completed execution",
                    "executions", Map.of("id", row.id)));
        }
        Connection connection = context.connection;
        List<EventRow> events = loadRows(connection,
                "SELECT execution_id, sequence, timestamp FROM execution_events "
                        + "ORDER BY execution_id, sequence",
                rs -> new EventRow(rs.getString(1), rs.getLong(2), rs.getString(3)));
        for (EventRow row : events) {
            CleanAction parent = executionActions.get(row.executionId);
            if (parent == CleanAction.BLOCK) {
                continue;
            }
            String reason = parent == CleanAction.DELETE
                    ? "cascade: execution deleted" : "orphan";
            Map<String, Object> meta = new HashMap<>();
            meta.put("executionId", row.executionId);
            meta.put("sequence", row.sequence);
            entries.add(dbEntry(CleanCategory.SESSIONS, "execution_events",
                    row.executionId + ":" + row.sequence,
                    "dstudio.db#execution_events/" + row.executionId + "/" + row.sequence,
                    0, parseUpdatedAtMillis(row.timestamp, null), CleanAction.DELETE,
                    reason, "execution_events", meta));
        }
        List<IdempotencyRow> idempotency = loadRows(connection,
                "SELECT idempotency_key, execution_id, created_at FROM execution_idempotency "
                        + "ORDER BY idempotency_key",
                rs -> new IdempotencyRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (IdempotencyRow row : idempotency) {
            CleanAction parent = executionActions.get(row.executionId);
            if (parent == CleanAction.BLOCK) {
                continue;
            }
            String reason = parent == CleanAction.DELETE
                    ? "cascade: execution deleted" : "orphan";
            entries.add(dbEntry(CleanCategory.SESSIONS, "execution_idempotency",
                    row.key, "dstudio.db#execution_idempotency/" + row.key, 0,
                    parseUpdatedAtMillis(row.createdAt, null), CleanAction.DELETE, reason,
                    "execution_idempotency", Map.of("key", row.key)));
        }
        List<ProfileRow> snapshots = loadRows(connection,
                "SELECT execution_id, created_at, '' FROM execution_snapshots "
                        + "ORDER BY execution_id",
                rs -> new ProfileRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (ProfileRow row : snapshots) {
            CleanAction parent = executionActions.get(row.id);
            if (parent == CleanAction.BLOCK) {
                continue;
            }
            String reason = parent == CleanAction.DELETE
                    ? "cascade: execution deleted" : "orphan";
            entries.add(dbEntry(CleanCategory.SESSIONS, "execution_snapshots", row.id,
                    "dstudio.db#execution_snapshots/" + row.id, 0,
                    parseUpdatedAtMillis(row.createdAt, null), CleanAction.DELETE, reason,
                    "execution_snapshots", Map.of("id", row.id)));
        }
        List<ReviewRow> reviews = loadRows(connection,
                "SELECT id, execution_id FROM reviews ORDER BY id",
                rs -> new ReviewRow(rs.getString(1), rs.getString(2)));
        Map<String, Boolean> reviewDelete = new HashMap<>();
        Set<String> existingReviewIds = new HashSet<>();
        for (ReviewRow row : reviews) {
            existingReviewIds.add(row.id);
            CleanAction parent = executionActions.get(row.executionId);
            if (parent == CleanAction.BLOCK) {
                reviewDelete.put(row.id, false);
                continue;
            }
            reviewDelete.put(row.id, true);
            String reason = parent == CleanAction.DELETE
                    ? "cascade: execution deleted" : "orphan";
            entries.add(dbEntry(CleanCategory.SESSIONS, "reviews", row.id,
                    "dstudio.db#reviews/" + row.id, 0, 0, CleanAction.DELETE, reason,
                    "reviews", Map.of("id", row.id)));
        }
        List<ReviewFileRow> reviewFiles = loadRows(connection,
                "SELECT review_id, path FROM review_files ORDER BY review_id, path",
                rs -> new ReviewFileRow(rs.getString(1), rs.getString(2)));
        for (ReviewFileRow row : reviewFiles) {
            if (Boolean.FALSE.equals(reviewDelete.get(row.reviewId))) {
                continue;
            }
            String reason = existingReviewIds.contains(row.reviewId)
                    ? "cascade: review deleted" : "orphan";
            Map<String, Object> meta = new HashMap<>();
            meta.put("reviewId", row.reviewId);
            meta.put("path", row.path);
            entries.add(dbEntry(CleanCategory.SESSIONS, "review_files",
                    row.reviewId + "|" + row.path,
                    "dstudio.db#review_files/" + row.reviewId + "/" + row.path, 0, 0,
                    CleanAction.DELETE, reason, "review_files", meta));
        }
        return entries;
    }

    private List<PlanEntry> planChats(Connection connection, PlanContext context)
            throws Exception {
        List<PlanEntry> entries = new ArrayList<>();
        Map<String, CleanAction> sessionActions = new HashMap<>();
        List<ProfileRow> sessions = loadRows(connection,
                "SELECT id, created_at, updated_at FROM inference_sessions ORDER BY id",
                rs -> new ProfileRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (ProfileRow row : sessions) {
            boolean liveActive = inferenceService != null && inferenceService.isActive(row.id);
            if (liveActive) {
                context.forceCancelInferenceIds.add(row.id);
            }
            boolean active = !context.force && liveActive;
            CleanAction action = active ? CleanAction.BLOCK : CleanAction.DELETE;
            sessionActions.put(row.id, action);
            entries.add(dbEntry(CleanCategory.CHATS, "inference_sessions", row.id,
                    "dstudio.db#inference_sessions/" + row.id, 0,
                    parseUpdatedAtMillis(row.updatedAt, row.createdAt), action,
                    active ? "active inference session" : "non-active conversation",
                    "inference_sessions", Map.of("id", row.id)));
        }
        List<MessageRow> messages = loadRows(connection,
                "SELECT id, session_id, created_at FROM inference_messages ORDER BY id",
                rs -> new MessageRow(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (MessageRow row : messages) {
            CleanAction parent = sessionActions.get(row.sessionId);
            if (parent == null) {
                entries.add(dbEntry(CleanCategory.CHATS, "inference_messages", row.id,
                        "dstudio.db#inference_messages/" + row.id, 0,
                        parseUpdatedAtMillis(row.createdAt, null), CleanAction.DELETE,
                        "orphan", "inference_messages", Map.of("id", row.id)));
            } else if (parent == CleanAction.BLOCK) {
                entries.add(dbEntry(CleanCategory.CHATS, "inference_messages", row.id,
                        "dstudio.db#inference_messages/" + row.id, 0,
                        parseUpdatedAtMillis(row.createdAt, null), CleanAction.BLOCK,
                        "active inference session", "inference_messages",
                        Map.of("id", row.id)));
            } else {
                entries.add(dbEntry(CleanCategory.CHATS, "inference_messages", row.id,
                        "dstudio.db#inference_messages/" + row.id, 0,
                        parseUpdatedAtMillis(row.createdAt, null), CleanAction.DELETE,
                        "cascade: session deleted", "inference_messages",
                        Map.of("id", row.id)));
            }
        }
        return entries;
    }

    private List<PlanEntry> planProjects(PlanContext context) {
        List<PlanEntry> entries = new ArrayList<>();
        for (ProjectRow project : context.projects) {
            boolean referencedByActive = context.executions.stream().anyMatch(row ->
                    project.id.equals(row.projectId)
                            && context.activeExecutionIds.contains(row.id));
            entries.add(dbEntry(CleanCategory.PROJECTS, "projects", project.id,
                    "dstudio.db#projects/" + project.id, 0, 0,
                    referencedByActive ? CleanAction.BLOCK : CleanAction.DELETE,
                    referencedByActive
                            ? "project referenced by active execution"
                            : "project registration removed; working tree and Git data untouched: "
                                    + project.rootPath,
                    "projects", Map.of("id", project.id,
                            "rootPath", project.rootPath == null ? "" : project.rootPath)));
        }
        return entries;
    }

    private List<PlanEntry> planCaches(Connection connection, PlanContext context) {
        List<PlanEntry> entries = new ArrayList<>();
        Path root = paths.getHarnessRunsDirectory().toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return entries;
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(root)) {
            children = stream.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (Exception e) {
            return entries;
        }
        List<String> activeWorkingDirectories = new ArrayList<>();
        for (ExecutionRow row : context.executions) {
            if (context.activeExecutionIds.contains(row.id) && row.workingDirectory != null
                    && !row.workingDirectory.isBlank()) {
                activeWorkingDirectories.add(row.workingDirectory);
            }
        }
        for (Path child : children) {
            String name = child.getFileName().toString();
            Path normalized = child.toAbsolutePath().normalize();
            if (Files.isSymbolicLink(child)) {
                entries.add(dbEntry(CleanCategory.CACHES, "harness-runs", name,
                        normalized.toString(), 0, safeLastModified(child), CleanAction.EXCLUDE,
                        "symbolic link not followed", "none", Map.of()));
                continue;
            }
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            boolean activeReference = !context.force
                    && context.activeExecutionIds.contains(name);
            if (!activeReference) {
                for (String working : activeWorkingDirectories) {
                    try {
                        Path workPath = Path.of(working).toAbsolutePath().normalize();
                        if (workPath.equals(normalized) || workPath.startsWith(normalized)) {
                            activeReference = true;
                            break;
                        }
                    } catch (Exception ignored) {
                        // unparseable working directory cannot reference the cache
                    }
                }
            }
            long size = directorySize(child);
            long updated = safeLastModified(child);
            entries.add(dbEntry(CleanCategory.CACHES, "harness-runs", name,
                    normalized.toString(), size, updated,
                    activeReference ? CleanAction.BLOCK : CleanAction.DELETE,
                    activeReference ? "referenced by active execution" : "harness run cache",
                    "caches", Map.of("path", normalized.toString())));
        }
        return entries;
    }

    // ------------------------------------------------------------------ db deletion

    private void cancelActiveWork(Plan plan) {
        if (plan == null) {
            return;
        }
        if (executionService != null) {
            for (String id : plan.cancelExecutionIds) {
                try {
                    executionService.cancel(id);
                } catch (RuntimeException ignored) {
                    // best-effort cooperative cancellation
                }
            }
        }
        if (inferenceService != null) {
            for (String id : plan.cancelInferenceSessionIds) {
                try {
                    inferenceService.cancel(id);
                } catch (RuntimeException ignored) {
                    // best-effort cooperative cancellation
                }
            }
        }
        // Wait a bounded time for cooperative cancellation to finish finalizing its
        // durable status update before force-deleting metadata, so an in-flight worker
        // cannot re-insert a cancelled session/execution after CLEAN deletes it.
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            boolean stillActive = false;
            if (executionService != null && !plan.cancelExecutionIds.isEmpty()) {
                try {
                    for (var task : executionService.listActiveTasks()) {
                        if (task != null && plan.cancelExecutionIds.contains(task.getId())) {
                            stillActive = true;
                            break;
                        }
                    }
                } catch (RuntimeException ignored) {
                    // treat as stopped when the execution API is unavailable
                }
            }
            if (!stillActive && inferenceService != null
                    && !plan.cancelInferenceSessionIds.isEmpty()) {
                for (String id : plan.cancelInferenceSessionIds) {
                    if (inferenceService.isActive(id)) {
                        stillActive = true;
                        break;
                    }
                }
            }
            if (!stillActive) {
                return;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void applyDbDelete(Connection connection, PlanEntry entry) throws Exception {
        switch (entry.table) {
            case "execution_configs" -> execute(connection,
                    "DELETE FROM execution_configs WHERE scope = ? AND scope_key = ?",
                    entry.meta.get("scope"), entry.meta.get("scopeKey"));
            case "agent_profiles" -> execute(connection,
                    "DELETE FROM agent_profiles WHERE id = ?", entry.meta.get("id"));
            case "harnesses" -> {
                execute(connection, "DELETE FROM harness_config WHERE harness_id = ?",
                        entry.meta.get("id"));
                execute(connection, "DELETE FROM harnesses WHERE id = ?",
                        entry.meta.get("id"));
            }
            case "harness_config" -> execute(connection,
                    "DELETE FROM harness_config WHERE harness_id = ?", entry.meta.get("id"));
            case "inference_engines" -> {
                execute(connection,
                        "DELETE FROM inference_engine_config WHERE engine_id = ?",
                        entry.meta.get("id"));
                execute(connection, "DELETE FROM inference_engines WHERE id = ?",
                        entry.meta.get("id"));
            }
            case "inference_engine_config" -> execute(connection,
                    "DELETE FROM inference_engine_config WHERE engine_id = ?",
                    entry.meta.get("id"));
            case "executions" -> {
                Object id = entry.meta.get("id");
                execute(connection, "DELETE FROM review_files WHERE review_id IN "
                        + "(SELECT id FROM reviews WHERE execution_id = ?)", id);
                execute(connection, "DELETE FROM reviews WHERE execution_id = ?", id);
                execute(connection, "DELETE FROM execution_events WHERE execution_id = ?", id);
                execute(connection,
                        "DELETE FROM execution_idempotency WHERE execution_id = ?", id);
                execute(connection,
                        "DELETE FROM execution_snapshots WHERE execution_id = ?", id);
                execute(connection, "DELETE FROM executions WHERE id = ?", id);
            }
            case "execution_events" -> execute(connection,
                    "DELETE FROM execution_events WHERE execution_id = ? AND sequence = ?",
                    entry.meta.get("executionId"), entry.meta.get("sequence"));
            case "execution_idempotency" -> execute(connection,
                    "DELETE FROM execution_idempotency WHERE idempotency_key = ?",
                    entry.meta.get("key"));
            case "execution_snapshots" -> execute(connection,
                    "DELETE FROM execution_snapshots WHERE execution_id = ?",
                    entry.meta.get("id"));
            case "reviews" -> {
                execute(connection, "DELETE FROM review_files WHERE review_id = ?",
                        entry.meta.get("id"));
                execute(connection, "DELETE FROM reviews WHERE id = ?", entry.meta.get("id"));
            }
            case "review_files" -> execute(connection,
                    "DELETE FROM review_files WHERE review_id = ? AND path = ?",
                    entry.meta.get("reviewId"), entry.meta.get("path"));
            case "inference_sessions" -> {
                execute(connection, "DELETE FROM inference_messages WHERE session_id = ?",
                        entry.meta.get("id"));
                execute(connection, "DELETE FROM inference_sessions WHERE id = ?",
                        entry.meta.get("id"));
            }
            case "inference_messages" -> execute(connection,
                    "DELETE FROM inference_messages WHERE id = ?", entry.meta.get("id"));
            case "projects" -> {
                Object id = entry.meta.get("id");
                execute(connection,
                        "DELETE FROM execution_configs WHERE scope = 'PROJECT' "
                                + "AND scope_key = ?", id);
                String terminal = "('COMPLETED','FAILED','CANCELLED','TIMED_OUT')";
                execute(connection, "DELETE FROM review_files WHERE review_id IN "
                        + "(SELECT id FROM reviews WHERE execution_id IN "
                        + "(SELECT id FROM executions WHERE project_id = ? AND status IN "
                        + terminal + "))", id);
                execute(connection, "DELETE FROM reviews WHERE execution_id IN "
                        + "(SELECT id FROM executions WHERE project_id = ? AND status IN "
                        + terminal + ")", id);
                execute(connection, "DELETE FROM execution_events WHERE execution_id IN "
                        + "(SELECT id FROM executions WHERE project_id = ? AND status IN "
                        + terminal + ")", id);
                execute(connection, "DELETE FROM execution_idempotency WHERE execution_id IN "
                        + "(SELECT id FROM executions WHERE project_id = ? AND status IN "
                        + terminal + ")", id);
                execute(connection, "DELETE FROM execution_snapshots WHERE execution_id IN "
                        + "(SELECT id FROM executions WHERE project_id = ? AND status IN "
                        + terminal + ")", id);
                execute(connection, "DELETE FROM executions WHERE project_id = ? "
                        + "AND status IN " + terminal, id);
                execute(connection, "DELETE FROM projects WHERE id = ?", id);
            }
            default -> {
                // non-DB entries are handled by the filesystem path
            }
        }
    }

    private static void execute(Connection connection, String sql, Object... params)
            throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                Object value = params[i];
                if (value instanceof Number number) {
                    ps.setLong(i + 1, number.longValue());
                } else {
                    ps.setString(i + 1, value == null ? null : String.valueOf(value));
                }
            }
            ps.executeUpdate();
        }
    }

    private static void clearDanglingSelections(Connection connection) throws Exception {
        execute(connection, "DELETE FROM agent_profile_state WHERE key = 'default' "
                + "AND value NOT IN (SELECT id FROM agent_profiles)");
        execute(connection, "DELETE FROM harness_state WHERE key = 'selected_harness_id' "
                + "AND value NOT IN (SELECT id FROM harnesses)");
        execute(connection, "DELETE FROM inference_engine_state "
                + "WHERE key = 'selected_engine_id' "
                + "AND value NOT IN (SELECT id FROM inference_engines)");
    }

    private void synchronizeRegistries(Plan plan) {
        for (PlanEntry entry : plan.entries) {
            if (entry.action != CleanAction.DELETE) {
                continue;
            }
            if (entry.category == CleanCategory.SETTINGS
                    && "harnesses".equals(entry.subCategory) && harnessRegistry != null) {
                try {
                    harnessRegistry.unregisterHarness(entry.id);
                } catch (RuntimeException e) {
                    System.err.println("CLEAN harness registry sync failed for " + entry.id
                            + ": " + e.getMessage());
                }
            }
            if (entry.category == CleanCategory.SETTINGS
                    && "inference_engines".equals(entry.subCategory)
                    && inferenceEngineRegistry != null) {
                try {
                    inferenceEngineRegistry.removeEngine(entry.id);
                } catch (RuntimeException e) {
                    System.err.println("CLEAN engine registry sync failed for " + entry.id
                            + ": " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------------ filesystem

    private String deleteContainedDirectory(PlanEntry entry) {
        Object raw = entry.meta.get("path");
        if (raw == null) {
            return "Missing deletion path";
        }
        Path root = paths.getHarnessRunsDirectory().toAbsolutePath().normalize();
        Path target;
        try {
            target = Path.of(String.valueOf(raw)).toAbsolutePath().normalize();
        } catch (Exception e) {
            return "Invalid path: " + e.getMessage();
        }
        if (!target.startsWith(root) || target.equals(root)
                || !root.equals(target.getParent())) {
            return "Refused path outside normalized harness-runs root";
        }
        if (Files.isSymbolicLink(target)) {
            return "Refused symbolic link";
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Files.walkFileTree(target, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                        throws IOException {
                    Path normalized = dir.toAbsolutePath().normalize();
                    if (!normalized.startsWith(root)) {
                        throw new IOException("Path escapes harness-runs root: " + dir);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                        throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    private static long directorySize(Path root) {
        final long[] total = {0L};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        total[0] += attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
            // best-effort preview size
        }
        return total[0];
    }

    // ------------------------------------------------------------------ verification / manifest

    private String checkIntegrity() {
        try (Connection connection = databaseManager.openConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("PRAGMA integrity_check")) {
            if (!rs.next()) {
                return "no result";
            }
            String first = rs.getString(1);
            while (rs.next()) {
                if (!"ok".equalsIgnoreCase(rs.getString(1))) {
                    return rs.getString(1);
                }
            }
            return first == null ? "no result" : first;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    private int countRemainingDeletes(CleanScope scope, boolean force) {
        try (Connection connection = databaseManager.openConnection()) {
            Plan post = buildPlan(scope, connection, force);
            int count = 0;
            for (PlanEntry entry : post.entries) {
                if (entry.action == CleanAction.DELETE) {
                    count++;
                }
            }
            return count;
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    private static String determineStatus(Plan plan, Map<PlanEntry, String> results,
            boolean verificationPassed) {
        int successfulDeletes = 0;
        int failed = 0;
        for (PlanEntry entry : plan.entries) {
            String result = results.get(entry);
            if ("DELETED".equals(result)) {
                successfulDeletes++;
            } else if ("FAILED".equals(result)) {
                failed++;
            }
        }
        if (failed == 0 && verificationPassed) {
            return "COMPLETED";
        }
        if (successfulDeletes > 0) {
            return "PARTIAL";
        }
        return "FAILED";
    }

    private void writePreviewManifest(CleanPreview preview, Plan plan) {
        Map<String, Object> manifest = baseManifest(preview.operationId(), preview.generatedAt(),
                preview.scope(), "PREVIEW", plan.planHash);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (PlanEntry entry : plan.entries) {
            entries.add(manifestEntry(entry, "PENDING", ""));
        }
        manifest.put("entries", entries);
        int deletes = 0;
        for (PlanEntry entry : plan.entries) {
            if (entry.action == CleanAction.DELETE) {
                deletes++;
            }
        }
        manifest.put("forceDelete", false);
        manifest.put("verification", verificationMap(true, deletes, false));
        writeManifestAtomically(preview.operationId(), manifest);
    }

    private void writeRunningManifest(String operationId, JsonNode existing, String timestamp,
            boolean force) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", existing.path("schemaVersion").asInt(
                MANIFEST_SCHEMA_VERSION));
        manifest.put("application", APPLICATION);
        manifest.put("operationId", operationId);
        manifest.put("timestamp", timestamp);
        manifest.put("scope", existing.path("scope").asText());
        manifest.put("status", "RUNNING");
        manifest.put("settingsRetention", existing.path("settingsRetention")
                .asInt(SETTINGS_RETENTION));
        manifest.put("planHash", existing.path("planHash").asText(""));
        List<Map<String, Object>> entries = new ArrayList<>();
        JsonNode existingEntries = existing.path("entries");
        if (existingEntries.isArray()) {
            for (JsonNode node : existingEntries) {
                @SuppressWarnings("unchecked")
                Map<String, Object> entry = mapper.convertValue(node, LinkedHashMap.class);
                entries.add(entry);
            }
        }
        manifest.put("entries", entries);
        JsonNode verification = existing.path("verification");
        manifest.put("forceDelete", force);
        manifest.put("verification", verificationMap(verification.path("passed").asBoolean(true),
                verification.path("remainingDeletes").asInt(0), force));
        writeManifestAtomically(operationId, manifest);
    }

    private void writeFailedManifest(String operationId, CleanScope scope, String timestamp,
            JsonNode existing, String message, boolean force) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", MANIFEST_SCHEMA_VERSION);
        manifest.put("application", APPLICATION);
        manifest.put("operationId", operationId);
        manifest.put("timestamp", timestamp);
        manifest.put("scope", scope.name());
        manifest.put("status", "FAILED");
        manifest.put("settingsRetention", SETTINGS_RETENTION);
        manifest.put("planHash", existing.path("planHash").asText(""));
        manifest.put("forceDelete", force);
        manifest.put("entries", List.of());
        manifest.put("verification", verificationMap(false, 1, force));
        manifest.put("error", message == null ? "" : message);
        writeManifestAtomically(operationId, manifest);
    }

    private void writeFinalManifest(String operationId, CleanScope scope, String timestamp,
            String status, Plan plan, Map<PlanEntry, String> results,
            Map<PlanEntry, String> failures, boolean verificationPassed,
            int remainingDeletes, boolean force) {
        Map<String, Object> manifest = baseManifest(operationId, timestamp, scope, status,
                plan.planHash);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (PlanEntry entry : plan.entries) {
            String result = results.getOrDefault(entry, resultForNonDelete(entry.action));
            String failure = failures.getOrDefault(entry, "");
            entries.add(manifestEntry(entry, result, failure));
        }
        manifest.put("entries", entries);
        manifest.put("forceDelete", force);
        manifest.put("verification", verificationMap(verificationPassed, remainingDeletes, force));
        writeManifestAtomically(operationId, manifest);
    }

    private Map<String, Object> baseManifest(String operationId, String timestamp,
            CleanScope scope, String status, String planHash) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", MANIFEST_SCHEMA_VERSION);
        manifest.put("application", APPLICATION);
        manifest.put("operationId", operationId);
        manifest.put("timestamp", timestamp);
        manifest.put("scope", scope.name());
        manifest.put("status", status);
        manifest.put("settingsRetention", SETTINGS_RETENTION);
        manifest.put("planHash", planHash == null ? "" : planHash);
        return manifest;
    }

    private static Map<String, Object> manifestEntry(PlanEntry entry, String result,
            String failureReason) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("category", entry.category.name());
        map.put("subCategory", entry.subCategory);
        map.put("id", entry.id);
        map.put("objectId", entry.id);
        map.put("location", entry.location);
        map.put("originalStorageLocation", entry.location);
        map.put("sizeBytes", entry.sizeBytes);
        map.put("updatedAtMillis", entry.updatedAtMillis);
        map.put("action", entry.action.name());
        map.put("result", result == null ? "" : result);
        map.put("failureReason", failureReason == null ? "" : failureReason);
        return map;
    }

    private static Map<String, Object> verificationMap(boolean passed, int remainingDeletes,
            boolean force) {
        Map<String, Object> verification = new LinkedHashMap<>();
        verification.put("passed", passed);
        verification.put("remainingDeletes", remainingDeletes);
        verification.put("forceDelete", force);
        return verification;
    }

    private void writeManifestAtomically(String operationId, Map<String, Object> manifest) {
        Path directory = paths.getCleanupManifestsDirectory();
        Path target = paths.getCleanupManifestFile(operationId);
        Path temp = null;
        try {
            Files.createDirectories(directory);
            temp = Files.createTempFile(directory, operationId + "-", ".tmp");
            String json = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(manifest);
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to persist CLEAN manifest " + operationId
                    + ": " + e.getMessage(), e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (Exception ignored) {
                    // temp cleanup best effort
                }
            }
        }
    }

    private CleanExecutionResult completedResultFromManifest(String operationId, Path file,
            JsonNode root) {
        List<CleanItemResult> items = new ArrayList<>();
        JsonNode entries = root.path("entries");
        if (entries.isArray()) {
            for (JsonNode node : entries) {
                CleanCategory category;
                CleanAction action;
                try {
                    category = CleanCategory.valueOf(node.path("category").asText());
                    action = CleanAction.valueOf(node.path("action").asText());
                } catch (Exception e) {
                    continue;
                }
                String id = node.hasNonNull("id") ? node.path("id").asText()
                        : node.path("objectId").asText("");
                String location = node.hasNonNull("location") ? node.path("location").asText()
                        : node.path("originalStorageLocation").asText("");
                items.add(new CleanItemResult(category, node.path("subCategory").asText(""),
                        id, location, action, node.path("result").asText(""),
                        node.path("failureReason").asText("")));
            }
        }
        return new CleanExecutionResult(operationId, APPLICATION,
                root.path("timestamp").asText(""), "COMPLETED",
                file.toAbsolutePath().normalize().toString(), items);
    }

    // ------------------------------------------------------------------ helpers

    private Set<String> computeActiveExecutionIds(Connection connection) throws Exception {
        Set<String> active = new LinkedHashSet<>();
        if (executionService != null) {
            try {
                executionService.listActiveTasks().forEach(task -> active.add(task.getId()));
            } catch (RuntimeException ignored) {
                // fall through to DB status detection
            }
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id, status FROM executions");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (!isTerminalStatus(rs.getString(2))) {
                    active.add(rs.getString(1));
                }
            }
        }
        return active;
    }

    private static boolean isTerminalStatus(String status) {
        return status != null && TERMINAL_EXECUTION_STATUSES.contains(
                status.trim().toUpperCase(Locale.ROOT));
    }

    private List<ExecutionRow> loadExecutionRows(Connection connection) throws Exception {
        return loadRows(connection,
                "SELECT id, project_id, status, working_directory, created_at, started_at, "
                        + "completed_at FROM executions ORDER BY id",
                rs -> new ExecutionRow(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)));
    }

    private List<ProjectRow> loadProjectRows(Connection connection) throws Exception {
        return loadRows(connection,
                "SELECT id, name, root_path FROM projects ORDER BY id",
                rs -> new ProjectRow(rs.getString(1), rs.getString(2), rs.getString(3)));
    }

    private List<ExecutionConfigRow> loadExecutionConfigRows(Connection connection)
            throws Exception {
        return loadRows(connection,
                "SELECT scope, scope_key, updated_at FROM execution_configs "
                        + "ORDER BY scope, scope_key",
                rs -> new ExecutionConfigRow(rs.getString(1), rs.getString(2),
                        rs.getString(3)));
    }

    private static List<String> loadSingleColumn(Connection connection, String sql)
            throws Exception {
        List<String> values = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static <T> List<T> loadRows(Connection connection, String sql,
            RowMapper<T> mapper) throws Exception {
        List<T> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(mapper.map(rs));
            }
        }
        return rows;
    }

    private static long parseUpdatedAtMillis(String updatedAt, String createdAt) {
        Long updated = parseTimestamp(updatedAt);
        if (updated != null) {
            return updated;
        }
        Long created = parseTimestamp(createdAt);
        return created != null ? created : 0L;
    }

    /**
     * Parses ISO-8601 timestamps or epoch-millis strings. Missing/invalid values return
     * null so the caller can fall back to createdAt and finally epoch 0.
     */
    static Long parseTimestamp(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.matches("[+-]?\\d{1,18}")) {
            try {
                long millis = Long.parseLong(value);
                return millis < 0 ? null : millis;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (Exception ignored) {
            // try other ISO-8601 forms below
        }
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            // try local date-time as UTC
        }
        try {
            return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long safeLastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String resultForNonDelete(CleanAction action) {
        return switch (action) {
            case RETAIN -> "RETAINED";
            case BLOCK -> "BLOCKED";
            case EXCLUDE -> "EXCLUDED";
            case DELETE -> "DELETED";
        };
    }

    private static String computePlanHash(CleanScope scope, List<PlanEntry> entries) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder canonical = new StringBuilder();
            canonical.append(APPLICATION).append('|').append(scope.name()).append('|')
                    .append(SETTINGS_RETENTION);
            for (PlanEntry entry : entries) {
                canonical.append('\n')
                        .append(entry.category.name()).append('\u001f')
                        .append(entry.subCategory).append('\u001f')
                        .append(entry.id).append('\u001f')
                        .append(entry.location).append('\u001f')
                        .append(entry.sizeBytes).append('\u001f')
                        .append(entry.updatedAtMillis).append('\u001f')
                        .append(entry.action.name()).append('\u001f')
                        .append(entry.reason == null ? "" : entry.reason);
            }
            return HexFormat.of().formatHex(digest.digest(
                    canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    private static List<CleanCategorySummary> summarize(Plan plan) {
        List<CleanCategorySummary> summaries = new ArrayList<>();
        Map<CleanCategory, List<CleanItem>> byCategory = new LinkedHashMap<>();
        for (PlanEntry entry : plan.entries) {
            byCategory.computeIfAbsent(entry.category, k -> new ArrayList<>())
                    .add(entry.toItem());
        }
        for (CleanCategory category : plan.categories) {
            summaries.add(CleanCategorySummary.of(category,
                    byCategory.getOrDefault(category, List.of())));
        }
        return summaries;
    }

    private static PlanEntry dbEntry(CleanCategory category, String subCategory, String id,
            String location, long sizeBytes, long updatedAtMillis, CleanAction action,
            String reason, String table, Map<String, Object> meta) {
        PlanEntry entry = new PlanEntry(category, subCategory, id, location, sizeBytes,
                updatedAtMillis, action, reason, table);
        if (meta != null) {
            entry.meta.putAll(meta);
        }
        return entry;
    }

    @FunctionalInterface
    private interface RowMapper<T> {
        T map(ResultSet rs) throws Exception;
    }

    private static final class Plan {
        final CleanScope scope;
        final List<CleanCategory> categories = new ArrayList<>();
        final List<PlanEntry> entries = new ArrayList<>();
        final Set<String> cancelExecutionIds = new LinkedHashSet<>();
        final Set<String> cancelInferenceSessionIds = new LinkedHashSet<>();
        String planHash = "";

        Plan(CleanScope scope) {
            this.scope = scope;
        }
    }

    private static final class PlanEntry {
        final CleanCategory category;
        final String subCategory;
        final String id;
        final String location;
        final long sizeBytes;
        final long updatedAtMillis;
        final CleanAction action;
        final String reason;
        final String table;
        final Map<String, Object> meta = new HashMap<>();

        PlanEntry(CleanCategory category, String subCategory, String id, String location,
                long sizeBytes, long updatedAtMillis, CleanAction action, String reason,
                String table) {
            this.category = category;
            this.subCategory = subCategory == null ? "" : subCategory;
            this.id = id == null ? "" : id;
            this.location = location == null ? "" : location;
            this.sizeBytes = sizeBytes;
            this.updatedAtMillis = updatedAtMillis;
            this.action = action;
            this.reason = reason == null ? "" : reason;
            this.table = table == null ? "none" : table;
        }

        CleanItem toItem() {
            return new CleanItem(category, subCategory, id, location, sizeBytes,
                    updatedAtMillis, action, reason);
        }
    }

    private static final class PlanContext {
        boolean force;
        final Set<String> activeExecutionIds = new LinkedHashSet<>();
        final Set<String> forceCancelExecutionIds = new LinkedHashSet<>();
        final Set<String> forceCancelInferenceIds = new LinkedHashSet<>();
        final Set<String> deletableProjectIds = new LinkedHashSet<>();
        List<ExecutionRow> executions = new ArrayList<>();
        List<ProjectRow> projects = new ArrayList<>();
        boolean projectsIncluded;
        Connection connection;
    }

    private record ExecutionRow(String id, String projectId, String status,
            String workingDirectory, String createdAt, String startedAt, String completedAt) {
    }

    private record ProjectRow(String id, String name, String rootPath) {
    }

    private record ExecutionConfigRow(String scope, String scopeKey, String updatedAt) {
    }

    private record ProfileRow(String id, String createdAt, String updatedAt) {
    }

    private record EventRow(String executionId, long sequence, String timestamp) {
    }

    private record IdempotencyRow(String key, String executionId, String createdAt) {
    }

    private record ReviewRow(String id, String executionId) {
    }

    private record ReviewFileRow(String reviewId, String path) {
    }

    private record MessageRow(String id, String sessionId, String createdAt) {
    }
}
