package eu.kalafatic.dstudio.core.clean;

import java.util.List;

/** Unified CLEAN execute response (family contract). */
public record CleanExecutionResult(
        String operationId,
        String application,
        String executedAt,
        String status,
        String manifestPath,
        List<CleanItemResult> items) {

    public CleanExecutionResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
