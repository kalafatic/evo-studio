package eu.kalafatic.dstudio.core.inference;

import java.time.Instant;
import java.util.Objects;

/**
 * One file attached to a structured inference turn. The textual representation is
 * bounded and supplied to the model; the local filesystem path is never sent.
 */
public record InferenceAttachment(
        String id,
        String filename,
        String mimeType,
        long sizeBytes,
        String checksum,
        String textContent,
        String status,
        String error,
        Instant createdAt
) {
    public static final String AVAILABLE = "AVAILABLE";

    public InferenceAttachment {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(filename, "filename");
        mimeType = mimeType == null || mimeType.isBlank()
                ? "application/octet-stream" : mimeType;
        sizeBytes = Math.max(0, sizeBytes);
        checksum = checksum == null ? "" : checksum;
        status = status == null || status.isBlank() ? AVAILABLE : status;
        error = error == null ? "" : error;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public boolean hasText() {
        return textContent != null && !textContent.isBlank();
    }
}
