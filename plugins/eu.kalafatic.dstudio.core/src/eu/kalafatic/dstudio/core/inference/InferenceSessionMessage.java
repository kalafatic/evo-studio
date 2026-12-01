package eu.kalafatic.dstudio.core.inference;

import java.time.Instant;
import java.util.UUID;

/**
 * One message (user/system/assistant) of an {@link InferenceSession} conversation.
 * Structured user turns keep their canonical content in {@code content} and the
 * originating associations (quotes/comments/attachment metadata) in {@code metadataJson}.
 */
public record InferenceSessionMessage(String id, String sessionId, String role,
        String content, Instant createdAt, String metadataJson) {

    public InferenceSessionMessage {
        content = content == null ? "" : content;
        metadataJson = metadataJson == null ? "" : metadataJson;
    }

    /** Backward-compatible constructor for plain messages. */
    public InferenceSessionMessage(String id, String sessionId, String role,
            String content, Instant createdAt) {
        this(id, sessionId, role, content, createdAt, "");
    }

    public static InferenceSessionMessage of(String sessionId, String role, String content) {
        return of(sessionId, role, content, "");
    }

    public static InferenceSessionMessage of(String sessionId, String role, String content,
            String metadataJson) {
        return new InferenceSessionMessage(UUID.randomUUID().toString(), sessionId, role,
                content == null ? "" : content, Instant.now(), metadataJson);
    }
}
