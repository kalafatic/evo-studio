package eu.kalafatic.dstudio.tests;

import eu.kalafatic.dstudio.core.agent.DefaultAgentProfileRegistry;
import eu.kalafatic.dstudio.core.config.DefaultExecutionConfigurationService;
import eu.kalafatic.dstudio.core.event.DefaultEventBus;
import eu.kalafatic.dstudio.core.harness.DefaultHarnessRegistry;
import eu.kalafatic.dstudio.core.inference.DefaultInferenceEngineRegistry;
import eu.kalafatic.dstudio.core.inference.DefaultInferenceService;
import eu.kalafatic.dstudio.core.service.DefaultExecutionService;
import eu.kalafatic.dstudio.core.service.DefaultProjectService;
import eu.kalafatic.dstudio.infrastructure.clean.DStudioCleanupService;
import eu.kalafatic.dstudio.infrastructure.config.DStudioPaths;
import eu.kalafatic.dstudio.infrastructure.persistence.SchemaMigrationService;
import eu.kalafatic.dstudio.infrastructure.persistence.SecretCodec;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteAgentProfileStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteDatabaseManager;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteExecutionConfigurationStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteExecutionStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteHarnessStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteInferenceEngineStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteInferenceSessionStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteProjectStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteReviewStore;
import java.nio.file.Files;
import java.sql.PreparedStatement;
import java.util.List;

/** Isolated temp-directory fixture for CLEAN service tests (never touches ~/.dstudio). */
final class CleanupFixture implements AutoCloseable {

    final DStudioPaths paths;
    final SqliteDatabaseManager databaseManager;
    final SecretCodec secretCodec;
    final SqliteHarnessStore harnessStore;
    final DefaultHarnessRegistry harnessRegistry;
    final SqliteInferenceEngineStore engineStore;
    final DefaultInferenceEngineRegistry engineRegistry;
    final SqliteInferenceSessionStore sessionStore;
    final DefaultInferenceService inferenceService;
    final SqliteAgentProfileStore agentProfileStore;
    final DefaultAgentProfileRegistry agentProfileRegistry;
    final SqliteExecutionConfigurationStore configStore;
    final DefaultExecutionConfigurationService configService;
    final SqliteProjectStore projectStore;
    final DefaultProjectService projectService;
    final SqliteExecutionStore executionStore;
    final SqliteReviewStore reviewStore;
    final DefaultExecutionService executionService;
    final DStudioCleanupService cleanupService;

    CleanupFixture(java.nio.file.Path root) throws Exception {
        paths = new DStudioPaths(root.resolve("dstudio-home"));
        Files.createDirectories(paths.getConfigurationDirectory());
        databaseManager = new SqliteDatabaseManager(paths.getDatabaseFile());
        new SchemaMigrationService().migrate(databaseManager.connection());
        secretCodec = new SecretCodec(paths.getConfigurationDirectory());
        harnessStore = new SqliteHarnessStore(databaseManager.connection(), secretCodec);
        harnessRegistry = new DefaultHarnessRegistry(harnessStore);
        engineStore = new SqliteInferenceEngineStore(databaseManager.connection(), secretCodec);
        engineRegistry = new DefaultInferenceEngineRegistry(engineStore);
        sessionStore = new SqliteInferenceSessionStore(databaseManager.connection());
        inferenceService = new DefaultInferenceService(engineRegistry, sessionStore,
                new DefaultEventBus());
        agentProfileStore = new SqliteAgentProfileStore(databaseManager.connection());
        agentProfileRegistry = new DefaultAgentProfileRegistry(agentProfileStore,
                harnessRegistry, engineRegistry);
        configStore = new SqliteExecutionConfigurationStore(databaseManager.connection());
        configService = new DefaultExecutionConfigurationService(configStore);
        projectStore = new SqliteProjectStore(databaseManager.connection());
        projectService = new DefaultProjectService(projectStore);
        executionStore = new SqliteExecutionStore(databaseManager.connection());
        reviewStore = new SqliteReviewStore(databaseManager.connection());
        executionService = new DefaultExecutionService(harnessRegistry, executionStore,
                reviewStore, new eu.kalafatic.dstudio.infrastructure.git.JGitWorkspaceDiffService(),
                new DefaultEventBus(), agentProfileRegistry, engineRegistry, configService);
        cleanupService = new DStudioCleanupService(paths, databaseManager, executionService,
                inferenceService, harnessRegistry, engineRegistry);
    }

    DStudioCleanupService newCleanupService(DefaultHarnessRegistry customHarnessRegistry,
            DefaultInferenceEngineRegistry customEngineRegistry) {
        return new DStudioCleanupService(paths, databaseManager, executionService,
                inferenceService, customHarnessRegistry, customEngineRegistry);
    }

    void sql(String sql, Object... params) throws Exception {
        try (PreparedStatement ps = databaseManager.connection().prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    int count(String sql, Object... params) throws Exception {
        try (PreparedStatement ps = databaseManager.connection().prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    List<String> strings(String sql, Object... params) throws Exception {
        try (PreparedStatement ps = databaseManager.connection().prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                java.util.List<String> result = new java.util.ArrayList<>();
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
                return result;
            }
        }
    }

    @Override
    public void close() {
        try {
            executionService.shutdown();
        } catch (RuntimeException ignored) {
            // fixture teardown
        }
        databaseManager.close();
    }
}
