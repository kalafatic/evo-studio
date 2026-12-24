package eu.kalafatic.dstudio.core.clean;

import java.util.List;

/** CLEAN preview / PREVIEW manifest payload (family contract). */
public record CleanPreview(
        String application,
        String operationId,
        String generatedAt,
        CleanScope scope,
        int settingsRetention,
        String planHash,
        List<CleanCategorySummary> categories) {

    public CleanPreview {
        categories = categories == null ? List.of() : List.copyOf(categories);
    }
}
