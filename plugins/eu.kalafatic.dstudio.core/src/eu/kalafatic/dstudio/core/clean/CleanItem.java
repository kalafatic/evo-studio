package eu.kalafatic.dstudio.core.clean;

/** One planned CLEAN entry as exposed in the preview and manifest. */
public record CleanItem(
        CleanCategory category,
        String subCategory,
        String id,
        String location,
        long sizeBytes,
        long updatedAtMillis,
        CleanAction action,
        String reason) {
}
