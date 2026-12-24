package eu.kalafatic.dstudio.core.clean;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Unified CLEAN contract: preview, guarded execution on live state, manifest listing and
 * lookup. Implementations persist immutable per-operation manifests under the application
 * configuration directory and never expose secrets or user content.
 *
 * <p>Settings retention keeps exactly the 10 newest entries per applicable settings
 * sub-category, sorted by authoritative updatedAt descending with stable id ascending as
 * the tie-breaker. Timestamps accept ISO-8601 and epoch-millis strings; a missing or
 * invalid updatedAt falls back to createdAt when valid and finally to epoch 0
 * (1970-01-01T00:00:00Z). Fewer than 10 entries are always retained.</p>
 */
public interface CleanupService {

    /** Builds a deterministic plan, writes a PREVIEW manifest and returns the preview. */
    CleanPreview preview(CleanScope scope);

    /**
     * Executes CLEAN for a previously previewed operation. Requires explicit confirmation;
     * re-plans live state, executes idempotently and writes a final manifest. Repeated
     * execution of a COMPLETED manifest returns the prior result safely.
     */
    CleanExecutionResult execute(String operationId, CleanScope scope, boolean confirm);

    /**
     * Executes CLEAN with optional explicit force-delete of blocked active/stale
     * application metadata. Force never deletes excluded/symlink resources, protected
     * settings or user source/Git working trees and never modifies external models.
     */
    default CleanExecutionResult execute(String operationId, CleanScope scope, boolean confirm,
            boolean force) {
        if (force) {
            throw new IllegalArgumentException("CLEAN force delete is not supported");
        }
        return execute(operationId, scope, confirm);
    }

    /** Lists persisted manifests, newest first where timestamps are available. */
    List<CleanManifestSummary> listManifests();

    /** Loads a persisted manifest payload as JSON-compatible maps. */
    Optional<Map<String, Object>> findManifest(String operationId);
}
