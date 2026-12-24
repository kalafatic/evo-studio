package eu.kalafatic.dstudio.core.clean;

/** Result of one CLEAN entry during execution. */
public record CleanItemResult(
        CleanCategory category,
        String subCategory,
        String id,
        String location,
        CleanAction action,
        String result,
        String failureReason) {
}
