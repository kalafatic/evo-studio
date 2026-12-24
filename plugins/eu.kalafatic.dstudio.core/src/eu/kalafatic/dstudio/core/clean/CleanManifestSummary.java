package eu.kalafatic.dstudio.core.clean;

/** Lightweight manifest metadata for GET /api/clean/manifests. */
public record CleanManifestSummary(
        String operationId,
        String application,
        String timestamp,
        CleanScope scope,
        String status,
        int settingsRetention,
        String planHash,
        String manifestPath,
        int entryCount,
        int remainingDeletes) {
}
