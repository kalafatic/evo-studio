package eu.kalafatic.dstudio.core.inference;

/** User-authored comment anchored to an exact text selection. */
public record InferenceComment(
        String id,
        String text,
        String quoteId,
        String sourceMessageId,
        String selectedText,
        long order
) {
    public InferenceComment {
        text = text == null ? "" : text;
        quoteId = quoteId == null ? "" : quoteId;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
        selectedText = selectedText == null ? "" : selectedText;
    }
}
