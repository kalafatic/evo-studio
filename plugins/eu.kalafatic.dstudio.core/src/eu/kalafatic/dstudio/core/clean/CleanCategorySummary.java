package eu.kalafatic.dstudio.core.clean;

import java.util.List;

/** Category summary for the CLEAN preview (found = retained + toDelete + blocked + excluded). */
public record CleanCategorySummary(
        CleanCategory category,
        int found,
        int retained,
        int toDelete,
        int blocked,
        int excluded,
        List<CleanItem> items) {

    public CleanCategorySummary {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static CleanCategorySummary of(CleanCategory category, List<CleanItem> items) {
        List<CleanItem> copy = items == null ? List.of() : List.copyOf(items);
        int retained = 0;
        int toDelete = 0;
        int blocked = 0;
        int excluded = 0;
        for (CleanItem item : copy) {
            switch (item.action()) {
                case RETAIN -> retained++;
                case DELETE -> toDelete++;
                case BLOCK -> blocked++;
                case EXCLUDE -> excluded++;
            }
        }
        return new CleanCategorySummary(category,
                retained + toDelete + blocked + excluded,
                retained, toDelete, blocked, excluded, copy);
    }
}
