package eu.kalafatic.dstudio.infrastructure.config;

import java.nio.file.Path;

public final class DStudioPaths {

    private final Path configurationDirectory;

    public DStudioPaths() {
        this(defaultConfigurationDirectory());
    }

    public DStudioPaths(Path configurationDirectory) {
        this.configurationDirectory = configurationDirectory.toAbsolutePath().normalize();
    }

    public static Path defaultConfigurationDirectory() {
        String override = System.getProperty("dstudio.config.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        return Path.of(System.getProperty("user.home", ".")).resolve(".dstudio");
    }

    public Path getConfigurationDirectory() {
        return configurationDirectory;
    }

    public Path getDatabaseFile() {
        return configurationDirectory.resolve("dstudio.db");
    }

    public Path getPropertiesFile() {
        return configurationDirectory.resolve("dstudio.properties");
    }

    public Path getHarnessRunsDirectory() {
        return configurationDirectory.resolve("harness-runs");
    }

    public Path getCleanupDirectory() {
        return configurationDirectory.resolve("cleanup");
    }

    public Path getCleanupManifestsDirectory() {
        return getCleanupDirectory().resolve("manifests");
    }

    /**
     * Resolves the manifest file for a validated operation id. Operation ids are
     * restricted to a safe filename alphabet and may never escape the manifests root.
     */
    public Path getCleanupManifestFile(String operationId) {
        validateOperationId(operationId);
        Path root = getCleanupManifestsDirectory().normalize();
        Path target = root.resolve(operationId + ".json").normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("Invalid CLEAN operation id: " + operationId);
        }
        return target;
    }

    public static void validateOperationId(String operationId) {
        if (operationId == null || operationId.isBlank()
                || !operationId.matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
                || operationId.contains("..")) {
            throw new IllegalArgumentException("Invalid CLEAN operation id");
        }
    }
}
