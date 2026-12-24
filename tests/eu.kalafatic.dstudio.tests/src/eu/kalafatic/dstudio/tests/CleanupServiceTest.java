package eu.kalafatic.dstudio.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.dstudio.core.clean.CleanAction;
import eu.kalafatic.dstudio.core.clean.CleanCategory;
import eu.kalafatic.dstudio.core.clean.CleanCategorySummary;
import eu.kalafatic.dstudio.core.clean.CleanExecutionResult;
import eu.kalafatic.dstudio.core.clean.CleanItem;
import eu.kalafatic.dstudio.core.clean.CleanPreview;
import eu.kalafatic.dstudio.core.clean.CleanScope;
import eu.kalafatic.dstudio.core.harness.DefaultHarnessRegistry;
import eu.kalafatic.dstudio.core.inference.DefaultInferenceEngineRegistry;
import eu.kalafatic.dstudio.infrastructure.clean.DStudioCleanupService;
import eu.kalafatic.dstudio.infrastructure.persistence.JsonSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unified CLEAN service contract tests against isolated temp databases/directories. */
class CleanupServiceTest {

    @TempDir
    Path tempDir;

    private static CleanCategorySummary summary(CleanPreview preview, CleanCategory category) {
        return preview.categories().stream()
                .filter(c -> c.category() == category).findFirst().orElseThrow();
    }

    private static CleanItem findItem(CleanCategorySummary summary, String subCategory, String id) {
        return summary.items().stream()
                .filter(i -> i.subCategory().equals(subCategory) && i.id().equals(id))
                .findFirst().orElseThrow();
    }

    private static String integrity(CleanupFixture fixture) throws Exception {
        try (Connection connection = fixture.databaseManager.openConnection();
                Statement statement = connection.createStatement();
                java.sql.ResultSet rs = statement.executeQuery("PRAGMA integrity_check")) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    @Test
    void executionConfigsRetainTenNewestPerScopeTiesFallbackAndOrphans() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            Instant base = Instant.parse("2026-01-01T00:00:00Z");
            for (int i = 0; i < 12; i++) {
                f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                        + "VALUES ('GLOBAL', ?, '{}', ?)", String.format("k%02d", i),
                        base.plusSeconds(i).toString());
            }
            String tie = "2026-02-01T00:00:00Z";
            for (int i = 0; i < 12; i++) {
                f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                        + "VALUES ('TASK', ?, '{}', ?)", String.format("t%02d", i), tie);
            }
            for (int i = 1; i <= 3; i++) {
                f.sql("INSERT INTO projects (id, name, root_path) VALUES (?, ?, ?)",
                        "p" + i, "Project " + i, tempDir.resolve("p" + i).toString());
                f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                        + "VALUES ('PROJECT', ?, '{}', ?)", "p" + i,
                        base.plusSeconds(i).toString());
            }
            f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                    + "VALUES ('PROJECT', 'ghost', '{}', '2026-12-01T00:00:00Z')");

            CleanPreview preview = f.cleanupService.preview(CleanScope.SETTINGS);
            assertEquals("DSTUDIO", preview.application());
            assertEquals(10, preview.settingsRetention());
            assertEquals(CleanScope.SETTINGS, preview.scope());
            assertNotNull(preview.operationId());
            assertNotNull(preview.planHash());
            assertEquals(1, preview.categories().size());
            CleanCategorySummary settings = summary(preview, CleanCategory.SETTINGS);
            assertEquals(28, settings.found());
            assertEquals(23, settings.retained());
            assertEquals(5, settings.toDelete());
            assertEquals(settings.found(), settings.retained() + settings.toDelete()
                    + settings.blocked() + settings.excluded());
            CleanItem orphan = findItem(settings, "execution_configs", "PROJECT:ghost");
            assertEquals(CleanAction.DELETE, orphan.action());
            assertEquals("orphan", orphan.reason());
            assertEquals(CleanAction.DELETE,
                    findItem(settings, "execution_configs", "GLOBAL:k00").action());
            assertEquals(CleanAction.RETAIN,
                    findItem(settings, "execution_configs", "GLOBAL:k02").action());
            assertEquals(CleanAction.RETAIN,
                    findItem(settings, "execution_configs", "TASK:t09").action());
            assertEquals(CleanAction.DELETE,
                    findItem(settings, "execution_configs", "TASK:t10").action());
            assertEquals(CleanAction.RETAIN,
                    findItem(settings, "execution_configs", "PROJECT:p3").action());

            CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                    CleanScope.SETTINGS, true);
            assertEquals("COMPLETED", result.status());
            assertEquals("DSTUDIO", result.application());
            assertTrue(Files.isRegularFile(Path.of(result.manifestPath())));
            assertEquals(f.paths.getCleanupManifestFile(preview.operationId()).toAbsolutePath()
                    .normalize(), Path.of(result.manifestPath()));
            JsonNode manifest = JsonSupport.MAPPER.readTree(
                    Files.readString(Path.of(result.manifestPath())));
            assertEquals(1, manifest.path("schemaVersion").asInt());
            assertEquals("DSTUDIO", manifest.path("application").asText());
            assertEquals("COMPLETED", manifest.path("status").asText());
            assertTrue(manifest.path("verification").path("passed").asBoolean());
            assertEquals(0, manifest.path("verification").path("remainingDeletes").asInt());

            assertEquals(10, f.count("SELECT COUNT(*) FROM execution_configs WHERE scope='GLOBAL'"));
            assertEquals(List.of("k02", "k03", "k04", "k05", "k06", "k07", "k08", "k09",
                    "k10", "k11"), f.strings(
                    "SELECT scope_key FROM execution_configs WHERE scope='GLOBAL' ORDER BY scope_key"));
            assertEquals(10, f.count("SELECT COUNT(*) FROM execution_configs WHERE scope='TASK'"));
            assertEquals(List.of("t00", "t01", "t02", "t03", "t04", "t05", "t06", "t07",
                    "t08", "t09"), f.strings(
                    "SELECT scope_key FROM execution_configs WHERE scope='TASK' ORDER BY scope_key"));
            assertEquals(3, f.count(
                    "SELECT COUNT(*) FROM execution_configs WHERE scope='PROJECT'"));
            assertEquals(0, f.count(
                    "SELECT COUNT(*) FROM execution_configs WHERE scope_key='ghost'"));
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void agentProfilesRetentionFallbackAndDefaultClearing() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                    + "VALUES ('a00', 'Old Empty', '2026-01-01T00:00:00Z', '')");
            f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                    + "VALUES ('a01', 'Fallback Created', '2026-02-01T00:00:00Z', 'not-a-date')");
            Instant base = Instant.parse("2026-03-01T00:00:00Z");
            for (int i = 0; i < 10; i++) {
                f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?)", String.format("b%02d", i),
                        "Retained " + i, base.toString(), base.plusSeconds(i).toString());
            }
            f.sql("INSERT INTO agent_profile_state (key, value) VALUES ('default', 'a00')");

            CleanPreview preview = f.cleanupService.preview(CleanScope.SETTINGS);
            CleanCategorySummary settings = summary(preview, CleanCategory.SETTINGS);
            CleanItem fallbackItem = findItem(settings, "agent_profiles", "a01");
            assertEquals(Instant.parse("2026-02-01T00:00:00Z").toEpochMilli(),
                    fallbackItem.updatedAtMillis());
            CleanItem emptyItem = findItem(settings, "agent_profiles", "a00");
            assertEquals(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(),
                    emptyItem.updatedAtMillis());
            assertEquals(CleanAction.DELETE, fallbackItem.action());
            assertEquals(CleanAction.DELETE, emptyItem.action());

            CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                    CleanScope.SETTINGS, true);
            assertEquals("COMPLETED", result.status());
            assertEquals(10, f.count("SELECT COUNT(*) FROM agent_profiles"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM agent_profiles WHERE id IN ('a00','a01')"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM agent_profile_state WHERE key='default'"));
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void timestampParsingAcceptsEpochMillisIsoAndZeroFallback() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                    + "VALUES ('epoch', 'Epoch', '2020-01-01T00:00:00Z', '1700000000000')");
            f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                    + "VALUES ('iso', 'Iso', '2020-01-01T00:00:00Z', '2026-01-02T03:04:05Z')");
            f.sql("INSERT INTO agent_profiles (id, name, created_at, updated_at) "
                    + "VALUES ('zero', 'Zero', '', 'invalid')");
            CleanPreview preview = f.cleanupService.preview(CleanScope.SETTINGS);
            CleanCategorySummary settings = summary(preview, CleanCategory.SETTINGS);
            assertEquals(1700000000000L,
                    findItem(settings, "agent_profiles", "epoch").updatedAtMillis());
            assertEquals(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(),
                    findItem(settings, "agent_profiles", "iso").updatedAtMillis());
            assertEquals(0L, findItem(settings, "agent_profiles", "zero").updatedAtMillis());
        }
    }

    @Test
    void harnessesAndEnginesRetentionConfigOrphansSelectionAndRegistrySync() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            Instant base = Instant.parse("2026-04-01T00:00:00Z");
            for (int i = 0; i < 12; i++) {
                String id = String.format("h%02d", i);
                f.sql("INSERT INTO harnesses (id, name, type, capabilities, created_at, updated_at) "
                        + "VALUES (?, ?, 'FAKE', '', ?, ?)", id, "Harness " + id, base.toString(),
                        base.plusSeconds(i).toString());
                f.sql("INSERT INTO inference_engines (id, name, type, enabled, status, "
                        + "status_message, created_at, updated_at) VALUES (?, ?, 'FAKE', 1, "
                        + "'UNKNOWN', '', ?, ?)", String.format("e%02d", i), "Engine " + i,
                        base.toString(), base.plusSeconds(i).toString());
            }
            f.sql("INSERT INTO harness_config (harness_id, config_json) VALUES ('h00', '{}')");
            f.sql("INSERT INTO harness_config (harness_id, config_json) VALUES ('h11', '{}')");
            f.sql("INSERT INTO harness_config (harness_id, config_json) VALUES ('cfg-ghost', '{}')");
            f.sql("INSERT INTO harness_state (key, value) VALUES ('selected_harness_id', 'h00')");
            f.sql("INSERT INTO inference_engine_config (engine_id, config_json) VALUES ('e00', '{}')");
            f.sql("INSERT INTO inference_engine_config (engine_id, config_json) VALUES ('e11', '{}')");
            f.sql("INSERT INTO inference_engine_config (engine_id, config_json) "
                    + "VALUES ('cfg-engine-ghost', '{}')");
            f.sql("INSERT INTO inference_engine_state (key, value) "
                    + "VALUES ('selected_engine_id', 'e00')");

            DefaultHarnessRegistry syncHarnesses = new DefaultHarnessRegistry(f.harnessStore);
            DefaultInferenceEngineRegistry syncEngines =
                    new DefaultInferenceEngineRegistry(f.engineStore);
            assertEquals(12, syncHarnesses.listHarnesses().size());
            assertEquals(12, syncEngines.listEngines().size());
            DStudioCleanupService service = f.newCleanupService(syncHarnesses, syncEngines);

            CleanPreview preview = service.preview(CleanScope.SETTINGS);
            CleanCategorySummary settings = summary(preview, CleanCategory.SETTINGS);
            assertEquals("orphan", findItem(settings, "harness_config", "cfg-ghost").reason());
            assertEquals("orphan",
                    findItem(settings, "inference_engine_config", "cfg-engine-ghost").reason());
            assertEquals(CleanAction.DELETE, findItem(settings, "harnesses", "h00").action());
            assertEquals(CleanAction.RETAIN, findItem(settings, "harnesses", "h11").action());

            CleanExecutionResult result = service.execute(preview.operationId(),
                    CleanScope.SETTINGS, true);
            assertEquals("COMPLETED", result.status());
            assertEquals(10, f.count("SELECT COUNT(*) FROM harnesses"));
            assertEquals(List.of("h02", "h03", "h04", "h05", "h06", "h07", "h08", "h09",
                    "h10", "h11"), f.strings("SELECT id FROM harnesses ORDER BY id"));
            assertEquals(List.of("h11"), f.strings(
                    "SELECT harness_id FROM harness_config ORDER BY harness_id"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM harness_state"));
            assertEquals(10, f.count("SELECT COUNT(*) FROM inference_engines"));
            assertEquals(List.of("e11"), f.strings(
                    "SELECT engine_id FROM inference_engine_config ORDER BY engine_id"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM inference_engine_state"));

            assertEquals(10, syncHarnesses.listHarnesses().size());
            assertTrue(syncHarnesses.findHarness("h00").isEmpty());
            assertTrue(syncHarnesses.getSelectedDefaultHarnessId().isEmpty());
            assertEquals(10, syncEngines.listEngines().size());
            assertTrue(syncEngines.findEngine("e00").isEmpty());
            assertTrue(syncEngines.getSelectedDefaultEngineId().isEmpty());
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void sessionsAndChatsCascadeOrphansAndBlockActiveWork() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            SlowEngine slow = new SlowEngine();
            f.engineRegistry.registerEngine(slow);
            var activeSession = f.inferenceService.createSession("slow", "demo:1", "", "Active");
            Thread sender = new Thread(() -> f.inferenceService.sendMessage(
                    activeSession.id(), "active secret"));
            sender.start();
            assertTrue(slow.started.await(5, TimeUnit.SECONDS));
            assertTrue(f.inferenceService.isActive(activeSession.id()));

            f.sql("INSERT INTO inference_sessions (id, engine_id, model, created_at, updated_at) "
                    + "VALUES ('s-idle', 'slow', 'demo:1', '2026-01-01T00:00:00Z', "
                    + "'2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO inference_messages (id, session_id, role, content, created_at) "
                    + "VALUES ('m-idle-1', 's-idle', 'user', 'TOP SECRET CONVERSATION', "
                    + "'2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO inference_messages (id, session_id, role, content, created_at) "
                    + "VALUES ('m-orphan', 's-missing', 'user', 'orphan secret', "
                    + "'2026-01-01T00:00:00Z')");

            String ws = tempDir.resolve("ws").toString();
            f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                    + "working_directory, created_at) VALUES ('x-active', 'h', NULL, 'RUNNING', ?, "
                    + "'2026-01-01T00:00:00Z')", ws);
            f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                    + "working_directory, created_at, completed_at) VALUES ('x-done', 'h', NULL, "
                    + "'COMPLETED', ?, '2026-01-01T00:00:00Z', '2026-01-01T01:00:00Z')", ws);
            for (String exec : List.of("x-active", "x-done", "x-missing")) {
                f.sql("INSERT INTO execution_events (execution_id, sequence, event_type, timestamp) "
                        + "VALUES (?, 1, 'EXECUTION_STARTED', '2026-01-01T00:00:00Z')", exec);
                f.sql("INSERT INTO execution_idempotency (idempotency_key, execution_id, "
                        + "created_at) VALUES (?, ?, '2026-01-01T00:00:00Z')",
                        "idem-" + exec, exec);
                f.sql("INSERT INTO execution_snapshots (execution_id, config_json, created_at) "
                        + "VALUES (?, '{}', '2026-01-01T00:00:00Z')", exec);
                f.sql("INSERT INTO reviews (id, execution_id, state) VALUES (?, ?, 'OPEN')",
                        "r-" + exec, exec);
                f.sql("INSERT INTO review_files (review_id, path, diff, decision) "
                        + "VALUES (?, ?, 'diff', 'PENDING')", "r-" + exec, "src/" + exec + ".java");
            }
            f.sql("INSERT INTO review_files (review_id, path, diff, decision) "
                    + "VALUES ('r-missing', 'src/orphan.java', 'diff', 'PENDING')");

            CleanPreview preview = f.cleanupService.preview(CleanScope.SESSIONS_CHATS);
            CleanCategorySummary sessions = summary(preview, CleanCategory.SESSIONS);
            CleanCategorySummary chats = summary(preview, CleanCategory.CHATS);
            CleanItem activeExec = findItem(sessions, "executions", "x-active");
            assertEquals(CleanAction.BLOCK, activeExec.action());
            assertEquals("active execution", activeExec.reason());
            assertEquals(CleanAction.DELETE, findItem(sessions, "executions", "x-done").action());
            CleanItem activeChat = findItem(chats, "inference_sessions", activeSession.id());
            assertEquals(CleanAction.BLOCK, activeChat.action());
            assertEquals("active inference session", activeChat.reason());
            assertEquals(CleanAction.DELETE, findItem(chats, "inference_sessions", "s-idle").action());
            assertTrue(chats.items().stream().anyMatch(i -> i.subCategory().equals(
                    "inference_messages") && i.action() == CleanAction.BLOCK
                    && i.reason().equals("active inference session")));

            CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                    CleanScope.SESSIONS_CHATS, true);
            assertEquals("COMPLETED", result.status());
            slow.release.countDown();
            sender.join(5000);
            assertFalse(sender.isAlive());

            assertEquals(List.of("x-active"), f.strings("SELECT id FROM executions ORDER BY id"));
            assertEquals(List.of("x-active"), f.strings(
                    "SELECT DISTINCT execution_id FROM execution_events ORDER BY execution_id"));
            assertEquals(List.of("x-active"), f.strings(
                    "SELECT execution_id FROM execution_idempotency ORDER BY execution_id"));
            assertEquals(List.of("x-active"), f.strings(
                    "SELECT execution_id FROM execution_snapshots ORDER BY execution_id"));
            assertEquals(List.of("r-x-active"), f.strings("SELECT id FROM reviews ORDER BY id"));
            assertEquals(List.of("src/x-active.java"), f.strings(
                    "SELECT path FROM review_files ORDER BY path"));
            assertEquals(List.of(activeSession.id()), f.strings(
                    "SELECT id FROM inference_sessions ORDER BY id"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM inference_messages "
                    + "WHERE session_id != ?", activeSession.id()));
            assertTrue(f.count("SELECT COUNT(*) FROM inference_messages WHERE session_id = ?",
                    activeSession.id()) >= 1);
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void projectsCleanupLeavesGitWorkingTreesAndBlocksActiveProject() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            Path p1 = tempDir.resolve("working-tree-p1");
            Path p2 = tempDir.resolve("working-tree-p2");
            for (Path dir : List.of(p1, p2)) {
                Files.createDirectories(dir.resolve(".git"));
                Files.writeString(dir.resolve(".git/config"), "[core]\n\trepositoryformatversion = 0\n");
                Files.writeString(dir.resolve("README.md"), "keep me");
            }
            f.sql("INSERT INTO projects (id, name, root_path) VALUES ('p1', 'P1', ?)",
                    p1.toString());
            f.sql("INSERT INTO projects (id, name, root_path) VALUES ('p2', 'P2', ?)",
                    p2.toString());
            f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                    + "working_directory, created_at) VALUES ('ax', 'h', 'p2', 'RUNNING', ?, "
                    + "'2026-01-01T00:00:00Z')", p2.toString());
            f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                    + "working_directory, created_at, completed_at) VALUES ('cx', 'h', 'p1', "
                    + "'COMPLETED', ?, '2026-01-01T00:00:00Z', '2026-01-01T01:00:00Z')",
                    p1.toString());
            f.sql("INSERT INTO execution_events (execution_id, sequence, event_type, timestamp) "
                    + "VALUES ('cx', 1, 'EXECUTION_COMPLETED', '2026-01-01T01:00:00Z')");
            f.sql("INSERT INTO execution_idempotency (idempotency_key, execution_id, created_at) "
                    + "VALUES ('idem-cx', 'cx', '2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO execution_snapshots (execution_id, config_json, created_at) "
                    + "VALUES ('cx', '{}', '2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO reviews (id, execution_id, state) VALUES ('r-cx', 'cx', 'OPEN')");
            f.sql("INSERT INTO review_files (review_id, path, diff, decision) "
                    + "VALUES ('r-cx', 'README.md', 'diff', 'PENDING')");
            f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                    + "VALUES ('PROJECT', 'p1', '{}', '2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO execution_configs (scope, scope_key, config_json, updated_at) "
                    + "VALUES ('PROJECT', 'p2', '{}', '2026-01-01T00:00:00Z')");

            CleanPreview preview = f.cleanupService.preview(CleanScope.PROJECTS);
            CleanCategorySummary projects = summary(preview, CleanCategory.PROJECTS);
            assertEquals(CleanAction.DELETE, findItem(projects, "projects", "p1").action());
            assertEquals(CleanAction.BLOCK, findItem(projects, "projects", "p2").action());
            assertEquals("project referenced by active execution",
                    findItem(projects, "projects", "p2").reason());
            CleanCategorySummary repositories = summary(preview,
                    CleanCategory.REPOSITORY_REGISTRATIONS);
            assertEquals(0, repositories.found());

            CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                    CleanScope.PROJECTS, true);
            assertEquals("COMPLETED", result.status());
            assertEquals(List.of("p2"), f.strings("SELECT id FROM projects ORDER BY id"));
            assertEquals(List.of("ax"), f.strings("SELECT id FROM executions ORDER BY id"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM execution_configs WHERE scope_key='p1'"));
            assertEquals(1, f.count("SELECT COUNT(*) FROM execution_configs WHERE scope_key='p2'"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM execution_events"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM execution_idempotency"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM execution_snapshots"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM reviews"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM review_files"));
            assertEquals(0, f.count("SELECT COUNT(*) FROM executions WHERE project_id IS NOT NULL "
                    + "AND project_id != '' AND project_id NOT IN (SELECT id FROM projects)"));
            assertTrue(Files.isDirectory(p1.resolve(".git")));
            assertTrue(Files.isRegularFile(p1.resolve(".git/config")));
            assertEquals("keep me", Files.readString(p1.resolve("README.md")));
            assertTrue(Files.isRegularFile(p2.resolve(".git/config")));
            assertEquals("keep me", Files.readString(p2.resolve("README.md")));
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void cachesCleanupStaysInsideHarnessRunsAndBlocksActiveReference() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            Path runs = f.paths.getHarnessRunsDirectory();
            Path oldRun = runs.resolve("run-old");
            Files.createDirectories(oldRun.resolve("sub"));
            Files.writeString(oldRun.resolve("sub/cache.bin"), "cache-bytes");
            Path activeRun = runs.resolve("run-active");
            Files.createDirectories(activeRun);
            Files.writeString(activeRun.resolve("state.bin"), "state");
            Path external = tempDir.resolve("external-cache");
            Files.createDirectories(external);
            Files.writeString(external.resolve("keep.txt"), "external");
            Path link = runs.resolve("run-link");
            boolean symlinkCreated = false;
            try {
                Files.createSymbolicLink(link, external);
                symlinkCreated = true;
            } catch (Exception ignored) {
                // filesystem without symlink support
            }
            f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                    + "working_directory, created_at) VALUES ('run-active', 'h', NULL, "
                    + "'RUNNING', ?, '2026-01-01T00:00:00Z')", tempDir.toString());

            CleanPreview preview = f.cleanupService.preview(CleanScope.GLOBAL);
            CleanCategorySummary caches = summary(preview, CleanCategory.CACHES);
            assertEquals(CleanAction.DELETE, findItem(caches, "harness-runs", "run-old").action());
            assertEquals(CleanAction.BLOCK, findItem(caches, "harness-runs", "run-active").action());
            if (symlinkCreated) {
                assertEquals(CleanAction.EXCLUDE,
                        findItem(caches, "harness-runs", "run-link").action());
            }
            CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                    CleanScope.GLOBAL, true);
            assertEquals("COMPLETED", result.status());
            assertFalse(Files.exists(oldRun));
            assertTrue(Files.isDirectory(activeRun));
            assertTrue(Files.isRegularFile(activeRun.resolve("state.bin")));
            assertEquals("external", Files.readString(external.resolve("keep.txt")));
            if (symlinkCreated) {
                assertTrue(Files.isSymbolicLink(link));
                assertTrue(Files.isRegularFile(external.resolve("keep.txt")));
            }
            assertEquals("ok", integrity(f));
        }
    }

    @Test
    void forceDeleteOverridesBlockedActiveWorkAndPreservesGitTrees() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            SlowEngine slow = new SlowEngine();
            f.engineRegistry.registerEngine(slow);
            var activeSession = f.inferenceService.createSession("slow", "demo:1", "", "Active");
            Thread sender = new Thread(() -> f.inferenceService.sendMessage(
                    activeSession.id(), "active secret"));
            sender.start();
            assertTrue(slow.started.await(5, TimeUnit.SECONDS));
            assertTrue(f.inferenceService.isActive(activeSession.id()));
            try {
                Path p1 = tempDir.resolve("force-project");
                Files.createDirectories(p1.resolve(".git"));
                Files.writeString(p1.resolve(".git/config"), "[core]");
                Files.writeString(p1.resolve("README.md"), "keep me");
                f.sql("INSERT INTO projects (id, name, root_path) VALUES ('pf', 'PF', ?)",
                        p1.toString());
                f.sql("INSERT INTO executions (id, harness_id, project_id, status, "
                        + "working_directory, created_at) VALUES ('axis', 'h', 'pf', 'RUNNING', ?, "
                        + "'2026-01-01T00:00:00Z')", p1.toString());
                f.sql("INSERT INTO execution_events (execution_id, sequence, event_type, timestamp) "
                        + "VALUES ('axis', 1, 'EXECUTION_STARTED', '2026-01-01T00:00:00Z')");
                Path runs = f.paths.getHarnessRunsDirectory();
                Path activeRun = runs.resolve("axis");
                Files.createDirectories(activeRun);
                Files.writeString(activeRun.resolve("state.bin"), "state");

                CleanPreview preview = f.cleanupService.preview(CleanScope.GLOBAL);
                assertTrue(summary(preview, CleanCategory.SESSIONS).blocked() >= 1);
                assertTrue(summary(preview, CleanCategory.CHATS).blocked() >= 1);
                assertTrue(summary(preview, CleanCategory.PROJECTS).blocked() >= 1);
                assertTrue(summary(preview, CleanCategory.CACHES).blocked() >= 1);
                assertEquals(CleanAction.BLOCK,
                        findItem(summary(preview, CleanCategory.PROJECTS), "projects", "pf").action());

                Thread releaser = new Thread(() -> {
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    slow.release.countDown();
                });
                releaser.start();
                CleanExecutionResult forced = f.cleanupService.execute(
                        preview.operationId(), CleanScope.GLOBAL, true, true);
                releaser.join(2000);
                assertEquals("COMPLETED", forced.status(), String.valueOf(
                        forced.items().stream().filter(i -> "FAILED".equals(i.result()))
                                .map(i -> i.id() + ":" + i.failureReason()).toList()));
                sender.join(5000);
                assertEquals(0, f.count("SELECT COUNT(*) FROM executions"));
                assertEquals(0, f.count("SELECT COUNT(*) FROM execution_events"));
                assertEquals(0, f.count("SELECT COUNT(*) FROM projects"));
                assertEquals(0, f.count("SELECT COUNT(*) FROM inference_sessions"));
                assertFalse(Files.exists(activeRun));
                // User Git working tree untouched.
                assertTrue(Files.isDirectory(p1.resolve(".git")));
                assertTrue(Files.isRegularFile(p1.resolve(".git/config")));
                assertEquals("keep me", Files.readString(p1.resolve("README.md")));
                String manifest = Files.readString(
                        f.paths.getCleanupManifestFile(preview.operationId()));
                assertTrue(manifest.contains("\"forceDelete\" : true")
                        || manifest.contains("\"forceDelete\":true"));
                assertEquals("ok", integrity(f));
            } finally {
                slow.release.countDown();
                sender.join(5000);
            }
        }
    }

    @Test
    void previewManifestRetryInterruptedAndCompletedIdempotency() throws Exception {
        try (CleanupFixture f = new CleanupFixture(tempDir)) {
            for (String status : List.of("PREVIEW", "RUNNING", "PARTIAL", "FAILED")) {
                String sessionId = "s-" + status;
                f.sql("INSERT INTO inference_sessions (id, engine_id, model, created_at, "
                        + "updated_at) VALUES (?, 'slow', 'demo:1', '2026-01-01T00:00:00Z', "
                        + "'2026-01-01T00:00:00Z')", sessionId);
                f.sql("INSERT INTO inference_messages (id, session_id, role, content, created_at) "
                        + "VALUES (?, ?, 'user', 'SQLITE-SECRET-CONTENT', "
                        + "'2026-01-01T00:00:00Z')", "m-" + status, sessionId);
                CleanPreview preview = f.cleanupService.preview(CleanScope.SESSIONS_CHATS);
                Path manifestFile = f.paths.getCleanupManifestFile(preview.operationId());
                assertTrue(Files.isRegularFile(manifestFile));
                String previewText = Files.readString(manifestFile);
                assertFalse(previewText.contains("SQLITE-SECRET-CONTENT"));
                JsonNode previewJson = JsonSupport.MAPPER.readTree(previewText);
                assertEquals("PREVIEW", previewJson.path("status").asText());
                assertEquals("DSTUDIO", previewJson.path("application").asText());
                assertEquals(10, previewJson.path("settingsRetention").asInt());
                assertEquals("SESSIONS_CHATS", previewJson.path("scope").asText());
                assertEquals(CleanScope.SESSIONS_CHATS, preview.scope());
                if (!status.equals("PREVIEW")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = JsonSupport.MAPPER.convertValue(previewJson,
                            java.util.LinkedHashMap.class);
                    map.put("status", status);
                    Files.writeString(manifestFile,
                            JsonSupport.MAPPER.writeValueAsString(map));
                }
                CleanExecutionResult result = f.cleanupService.execute(preview.operationId(),
                        CleanScope.SESSIONS_CHATS, true);
                assertEquals("COMPLETED", result.status(), "retry from " + status);
                assertEquals(0, f.count("SELECT COUNT(*) FROM inference_sessions WHERE id = ?",
                        sessionId));
                assertEquals(0, f.count("SELECT COUNT(*) FROM inference_messages WHERE id = ?",
                        "m-" + status));
            }

            // Preview, manually delete one object, then execute safely.
            f.sql("INSERT INTO inference_sessions (id, engine_id, model, created_at, updated_at) "
                    + "VALUES ('s-manual-1', 'slow', 'demo:1', '2026-01-01T00:00:00Z', "
                    + "'2026-01-01T00:00:00Z')");
            f.sql("INSERT INTO inference_sessions (id, engine_id, model, created_at, updated_at) "
                    + "VALUES ('s-manual-2', 'slow', 'demo:1', '2026-01-01T00:00:00Z', "
                    + "'2026-01-01T00:00:00Z')");
            CleanPreview manualPreview = f.cleanupService.preview(CleanScope.SESSIONS_CHATS);
            Path manualManifest = f.paths.getCleanupManifestFile(manualPreview.operationId());
            assertEquals("PREVIEW", JsonSupport.MAPPER.readTree(
                    Files.readString(manualManifest)).path("status").asText());
            f.sql("DELETE FROM inference_sessions WHERE id = 's-manual-1'");
            CleanExecutionResult manualResult = f.cleanupService.execute(
                    manualPreview.operationId(), CleanScope.SESSIONS_CHATS, true);
            assertEquals("COMPLETED", manualResult.status());
            assertEquals(0, f.count("SELECT COUNT(*) FROM inference_sessions WHERE id IN "
                    + "('s-manual-1','s-manual-2')"));
            String completedManifest = Files.readString(manualManifest);
            CleanExecutionResult repeated = f.cleanupService.execute(
                    manualPreview.operationId(), CleanScope.SESSIONS_CHATS, true);
            assertEquals("COMPLETED", repeated.status());
            assertEquals(manualResult.operationId(), repeated.operationId());
            assertEquals(manualResult.manifestPath(), repeated.manifestPath());
            assertEquals(manualResult.items(), repeated.items());
            assertEquals(completedManifest, Files.readString(manualManifest));

            assertThrows(IllegalArgumentException.class,
                    () -> f.cleanupService.execute(manualPreview.operationId(),
                            CleanScope.SESSIONS_CHATS, false));
            assertThrows(IllegalStateException.class,
                    () -> f.cleanupService.execute("clean-missing", CleanScope.GLOBAL, true));
            assertThrows(IllegalArgumentException.class,
                    () -> f.cleanupService.execute("../escape", CleanScope.GLOBAL, true));
            assertEquals("ok", integrity(f));
        }
    }

    private static final class SlowEngine extends FakeInferenceEngineAdapter {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        SlowEngine() {
            super("slow", "FAKE");
        }

        @Override
        public void streamChat(InferenceChatRequest request,
                Consumer<InferenceChatChunk> chunkConsumer,
                BooleanSupplier cancellationSupplier) {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            chunkConsumer.accept(new InferenceChatChunk("ok", false, "slow"));
            chunkConsumer.accept(InferenceChatChunk.done("slow"));
        }
    }
}
