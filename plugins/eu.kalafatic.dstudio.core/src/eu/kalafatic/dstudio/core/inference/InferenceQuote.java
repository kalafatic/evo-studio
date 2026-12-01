package eu.kalafatic.dstudio.core.inference;

/** Exact text selection quoted from a rendered message. */
public record InferenceQuote(
        String id,
        String text,
        String sourceType,
        String sourceMessageId,
        int startOffset,
        int endOffset,
        String contextBefore,
        String contextAfter,
        long order
) {
    public InferenceQuote {
        text = text == null ? "" : text;
        sourceType = sourceType == null || sourceType.isBlank() ? "message" : sourceType;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        contextBefore = contextBefore == null ? "" : contextBefore;
        contextAfter = contextAfter == null ? "" : contextAfter;
    }
}
