package eu.kalafatic.dstudio.core.clean;

/** Unified CLEAN scopes (family contract). */
public enum CleanScope {
    GLOBAL,
    SETTINGS,
    SESSIONS_CHATS,
    PROJECTS,
    REPOSITORIES,
    EVO_MODELS;

    public static CleanScope parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("scope is required");
        }
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown CLEAN scope: " + value);
        }
    }
}
