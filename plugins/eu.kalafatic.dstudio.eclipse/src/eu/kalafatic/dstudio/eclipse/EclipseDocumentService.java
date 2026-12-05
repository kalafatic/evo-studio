package eu.kalafatic.dstudio.eclipse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Reads the text the user actually sees: the live editor document when the file is open
 * (including unsaved changes), otherwise the on-disk content. Every read returns a
 * content revision so callers can detect stale context.
 */
public final class EclipseDocumentService {

    public record Document(String path, String content, String revision, boolean dirty,
                           boolean editorOpen, long modificationStamp) {
    }

    public Document read(String absolutePath) {
        if (absolutePath == null || absolutePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Path path = Path.of(absolutePath).toAbsolutePath().normalize();
        if (EclipseRuntime.workbenchAvailable()) {
            Document live = readFromEditor(path);
            if (live != null) {
                return live;
            }
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            return new Document(path.toString(), content, hash(content), false, false,
                    Files.getLastModifiedTime(path).toMillis());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read " + path + ": " + e.getMessage(), e);
        }
    }

    private Document readFromEditor(Path path) {
        AtomicReference<Document> holder = new AtomicReference<>();
        runOnUiThread(() -> {
            IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            IWorkbenchPage page = window == null ? null : window.getActivePage();
            if (page == null) {
                return;
            }
            for (IEditorReference reference : page.getEditorReferences()) {
                IEditorPart editor = reference.getEditor(false);
                if (editor == null) {
                    continue;
                }
                IEditorInput input = editor.getEditorInput();
                IFile file = input == null ? null : input.getAdapter(IFile.class);
                if (file == null || file.getLocation() == null) {
                    continue;
                }
                Path editorPath = Path.of(file.getLocation().toOSString()).normalize();
                if (!editorPath.equals(path)) {
                    continue;
                }
                String content = null;
                if (editor instanceof ITextEditor textEditor) {
                    try {
                        var document = textEditor.getDocumentProvider()
                                .getDocument(editor.getEditorInput());
                        content = document == null ? null : document.get();
                    } catch (RuntimeException e) {
                        content = null;
                    }
                }
                if (content == null && file.getLocation() != null) {
                    try {
                        content = Files.readString(path, StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        return;
                    }
                }
                holder.set(new Document(path.toString(), content, hash(content),
                        editor.isDirty(), true, file.getModificationStamp()));
                return;
            }
        });
        return holder.get();
    }

    /** Replaces text in the live editor document (or on disk) and saves it. */
    public Document replace(String absolutePath, String oldText, String newText,
                            String expectedRevision) {
        Document current = read(absolutePath);
        if (expectedRevision != null && !expectedRevision.isBlank()
                && !expectedRevision.equals(current.revision())) {
            throw new IllegalStateException("Stale context: the document changed (expected "
                    + expectedRevision + ", current " + current.revision() + ")");
        }
        int index = current.content().indexOf(oldText);
        if (index < 0) {
            throw new IllegalStateException("oldText was not found in " + absolutePath);
        }
        if (current.content().indexOf(oldText, index + oldText.length()) >= 0) {
            throw new IllegalStateException("oldText is ambiguous in " + absolutePath);
        }
        String updated = current.content().substring(0, index) + newText
                + current.content().substring(index + oldText.length());
        Path path = Path.of(absolutePath).toAbsolutePath().normalize();
        boolean written = false;
        if (EclipseRuntime.workbenchAvailable()) {
            AtomicReference<Boolean> done = new AtomicReference<>(false);
            runOnUiThread(() -> {
                IWorkbenchWindow window = PlatformUI.getWorkbench()
                        .getActiveWorkbenchWindow();
                IWorkbenchPage page = window == null ? null : window.getActivePage();
                if (page == null) {
                    return;
                }
                for (IEditorReference reference : page.getEditorReferences()) {
                    IEditorPart editor = reference.getEditor(false);
                    if (editor == null) {
                        continue;
                    }
                    IFile file = editor.getEditorInput() == null ? null
                            : editor.getEditorInput().getAdapter(IFile.class);
                    if (file == null || file.getLocation() == null) {
                        continue;
                    }
                    if (!Path.of(file.getLocation().toOSString()).normalize().equals(path)) {
                        continue;
                    }
                    if (!(editor instanceof ITextEditor textEditor)) {
                        continue;
                    }
                    try {
                        var document = textEditor.getDocumentProvider()
                                .getDocument(editor.getEditorInput());
                        document.set(updated);
                        textEditor.doSave(null);
                        done.set(true);
                    } catch (Exception e) {
                        throw new IllegalStateException("Editor update failed: "
                                + e.getMessage(), e);
                    }
                    return;
                }
            });
            written = Boolean.TRUE.equals(done.get());
        }
        if (!written) {
            try {
                Files.writeString(path, updated, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("Cannot write " + path + ": "
                        + e.getMessage(), e);
            }
        }
        return new Document(path.toString(), updated, hash(updated), false, written,
                System.currentTimeMillis());
    }

    public static String hash(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((content == null ? "" : content)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : bytes) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Exception e) {
            return Integer.toHexString(content == null ? 0 : content.hashCode());
        }
    }

    private void runOnUiThread(Runnable action) {
        Display display = Display.getDefault();
        if (display == null) {
            return;
        }
        if (Display.getCurrent() != null) {
            action.run();
            return;
        }
        display.syncExec(action);
    }
}
