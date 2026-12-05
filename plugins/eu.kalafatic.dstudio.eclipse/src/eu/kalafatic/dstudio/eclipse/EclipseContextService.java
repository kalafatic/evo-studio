package eu.kalafatic.dstudio.eclipse;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IAdaptable;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.ISourceReference;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.ui.JavaUI;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Live Eclipse Workbench context: active editor, current selection, selected Java
 * element, enclosing type/method, source range and unsaved editor contents.
 *
 * <p>In headless mode there is no Workbench: the snapshot explicitly reports
 * {@code workbenchAvailable=false} and never fabricates editor state. Staleness is
 * expressed by the capture timestamp and the dirty/modification stamp.</p>
 */
public final class EclipseContextService {

    private final EclipseWorkspaceService workspace;

    public EclipseContextService(EclipseWorkspaceService workspace) {
        this.workspace = workspace;
    }

    /** Full snapshot: workspace summary + workbench context. */
    public Map<String, Object> snapshot() {
        return snapshot(true);
    }

    public Map<String, Object> snapshot(boolean includeWorkspace) {
        EclipseRuntime.ensureStarted();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("capturedAt", Instant.now().toString());
        result.put("contextRevision", java.util.UUID.randomUUID().toString());
        result.put("workbenchAvailable", EclipseRuntime.workbenchAvailable());
        if (includeWorkspace) {
            result.put("workspace", workspace.workspaceSummary());
        }
        if (!EclipseRuntime.workbenchAvailable()) {
            result.put("activeEditor", null);
            result.put("selection", null);
            result.put("javaContext", null);
            return result;
        }
        Map<String, Object> ui = onUiThread(this::captureWorkbench);
        result.putAll(ui);
        return result;
    }

    /**
     * Opens (or activates) a workspace file in the default Workbench editor. Used by the
     * agent/user to focus the IDE on the code under discussion.
     */
    public Map<String, Object> openEditor(String absolutePath) {
        EclipseRuntime.ensureStarted();
        if (!EclipseRuntime.workbenchAvailable()) {
            throw new IllegalStateException("Eclipse Workbench is not running");
        }
        if (absolutePath == null || absolutePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        java.util.concurrent.atomic.AtomicReference<String> opened =
                new java.util.concurrent.atomic.AtomicReference<>("");
        onUiThread(() -> {
            try {
                org.eclipse.core.runtime.IPath path = new org.eclipse.core.runtime.Path(
                        Path.of(absolutePath).toAbsolutePath().toString());
                org.eclipse.core.resources.IFile file = org.eclipse.core.resources
                        .ResourcesPlugin.getWorkspace().getRoot().getFileForLocation(path);
                if (file == null || !file.exists()) {
                    throw new IllegalArgumentException("File is not in the workspace: "
                            + absolutePath);
                }
                IWorkbenchWindow window = PlatformUI.getWorkbench()
                        .getActiveWorkbenchWindow();
                org.eclipse.ui.ide.IDE.openEditor(window.getActivePage(), file, true);
                opened.set(file.getFullPath().toString());
            } catch (Exception e) {
                throw new IllegalStateException("Cannot open editor for " + absolutePath
                        + ": " + e.getMessage(), e);
            }
            return Map.of();
        });
        Map<String, Object> result = new LinkedHashMap<>(snapshot(false));
        result.put("opened", opened.get());
        return result;
    }

    /**
     * Selects a source range in the active text editor and returns the resulting context.
     * This is the same JDT text selection a user produces with the mouse.
     */
    public Map<String, Object> selectRange(int offset, int length) {
        EclipseRuntime.ensureStarted();
        if (!EclipseRuntime.workbenchAvailable()) {
            throw new IllegalStateException("Eclipse Workbench is not running");
        }
        if (offset < 0 || length < 0) {
            throw new IllegalArgumentException("offset and length must be >= 0");
        }
        onUiThread(() -> {
            IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            IEditorPart editor = window == null || window.getActivePage() == null
                    ? null : window.getActivePage().getActiveEditor();
            if (!(editor instanceof ITextEditor textEditor)) {
                throw new IllegalStateException("No active text editor");
            }
            window.getActivePage().activate(editor);
            window.getActivePage().bringToTop(editor);
            textEditor.selectAndReveal(offset, length);
            if (textEditor.getSelectionProvider() != null) {
                textEditor.getSelectionProvider().setSelection(
                        new org.eclipse.jface.text.TextSelection(offset, length));
            }
            return Map.of();
        });
        return snapshot(false);
    }

    /** Diagnostic view of the live selection plumbing (no fabricated values). */
    public Map<String, Object> debugSelection() {
        EclipseRuntime.ensureStarted();
        if (!EclipseRuntime.workbenchAvailable()) {
            return Map.of("workbenchAvailable", false);
        }
        return onUiThread(() -> {
            Map<String, Object> out = new LinkedHashMap<>();
            IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            out.put("window", window == null ? null : window.toString());
            if (window == null) {
                return out;
            }
            IWorkbenchPage page = window.getActivePage();
            out.put("page", page == null ? null : page.toString());
            if (page == null) {
                return out;
            }
            IEditorPart editor = page.getActiveEditor();
            out.put("activeEditorClass", editor == null ? null
                    : editor.getClass().getName());
            out.put("activeEditorVisible", editor != null && page.isPartVisible(editor));
            out.put("activePart", page.getActivePart() == null ? null
                    : page.getActivePart().getClass().getName());
            out.put("workbenchSelectionClass", page.getSelection() == null ? null
                    : page.getSelection().getClass().getName());
            if (editor != null) {
                out.put("isTextEditor", editor instanceof ITextEditor);
                out.put("editorInput", editor.getEditorInput() == null ? null
                        : editor.getEditorInput().getName());
                if (editor instanceof ITextEditor textEditor) {
                    var provider = textEditor.getSelectionProvider();
                    out.put("provider", provider == null ? null
                            : provider.getClass().getName());
                    if (provider != null && provider.getSelection() != null) {
                        var selection = provider.getSelection();
                        out.put("providerSelectionClass", selection.getClass().getName());
                        if (selection instanceof ITextSelection textSelection) {
                            out.put("providerOffset", textSelection.getOffset());
                            out.put("providerLength", textSelection.getLength());
                            out.put("providerEmpty", textSelection.isEmpty());
                        }
                    }
                }
            }
            return out;
        });
    }

    /** Compact snapshot intended for prompt injection. */
    public String compactSnapshot() {
        Map<String, Object> snapshot = snapshot(true);
        StringBuilder out = new StringBuilder();
        out.append("capturedAt=").append(snapshot.get("capturedAt"));
        Map<String, Object> workspace = asMap(snapshot.get("workspace"));
        if (workspace != null && workspace.get("projects") instanceof java.util.List<?> list) {
            out.append("; eclipseProjects=[");
            int count = 0;
            for (Object entry : list) {
                if (count++ > 0) {
                    out.append(", ");
                }
                Map<String, Object> project = asMap(entry);
                if (project == null) {
                    continue;
                }
                out.append(project.get("name")).append("(").append(project.get("type"))
                        .append(", errors=").append(project.get("errorCount"));
                Object sources = project.get("sourceRoots");
                if (sources instanceof java.util.List<?> roots) {
                    out.append(", sources=").append(roots);
                }
                out.append(")");
            }
            out.append("]");
        }
        Map<String, Object> editor = asMap(snapshot.get("activeEditor"));
        if (editor == null) {
            out.append("; no active editor");
        } else {
            out.append("; editor=").append(editor.get("title"))
                    .append(" project=").append(editor.get("project"))
                    .append(" file=").append(editor.get("path"))
                    .append(" dirty=").append(editor.get("dirty"));
        }
        Map<String, Object> javaContext = asMap(snapshot.get("javaContext"));
        if (javaContext != null && javaContext.get("element") != null) {
            out.append("; element=").append(javaContext.get("element"));
            if (javaContext.get("enclosingType") != null) {
                out.append(" type=").append(javaContext.get("enclosingType"));
            }
            if (javaContext.get("enclosingMethod") != null) {
                out.append(" method=").append(javaContext.get("enclosingMethod"));
            }
        }
        Map<String, Object> selection = asMap(snapshot.get("selection"));
        if (selection != null && selection.get("text") != null) {
            String text = String.valueOf(selection.get("text"));
            out.append("; selection=").append(text.length() > 300
                    ? text.substring(0, 300) + "…" : text);
        }
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    private Map<String, Object> captureWorkbench() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activeEditor", null);
        result.put("selection", null);
        result.put("javaContext", null);
        IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        if (window == null) {
            return result;
        }
        IWorkbenchPage page = window.getActivePage();
        if (page == null) {
            return result;
        }
        IEditorPart editor = page.getActiveEditor();
        if (editor == null) {
            return result;
        }
        IEditorInput input = editor.getEditorInput();
        String title = input == null ? "" : input.getName();
        boolean dirty = editor.isDirty();
        IFile file = input instanceof IFileEditorInput fileInput ? fileInput.getFile()
                : input == null ? null : input.getAdapter(IFile.class);
        IJavaElement editorElement = null;
        try {
            editorElement = JavaUI.getEditorInputJavaElement(input);
        } catch (RuntimeException e) {
            // Non-Java editor: no Java element.
        }
        ICompilationUnit unit = editorElement instanceof ICompilationUnit cu ? cu
                : editorElement instanceof IType type ? type.getCompilationUnit() : null;

        Map<String, Object> editorInfo = new LinkedHashMap<>();
        editorInfo.put("editorId", editor.getSite() == null
                || editor.getSite().getId() == null ? "" : editor.getSite().getId());
        editorInfo.put("title", title);
        editorInfo.put("dirty", dirty);
        editorInfo.put("javaEditor", unit != null);
        editorInfo.put("language", unit != null ? "java" : language(title));
        editorInfo.put("project", file == null ? "" : file.getProject().getName());
        editorInfo.put("path", file == null || file.getLocation() == null ? ""
                : file.getLocation().toOSString());
        editorInfo.put("modificationStamp", file == null ? -1
                : file.getModificationStamp());
        editorInfo.put("contextRevision", result.get("contextRevision"));
        result.put("activeEditor", editorInfo);

        ISelection selection = page.getSelection();
        // The Workbench selection can point at another view; for Java context the active
        // text editor's own selection provider is authoritative.
        if (editor instanceof ITextEditor textEditor && textEditor.getSelectionProvider() != null) {
            ISelection editorSelection = textEditor.getSelectionProvider().getSelection();
            if (editorSelection instanceof ITextSelection text && !text.isEmpty()) {
                selection = editorSelection;
            }
        }
        IJavaElement selectedElement = null;
        Map<String, Object> selectionInfo = new LinkedHashMap<>();
        if (selection instanceof ITextSelection textSelection && !textSelection.isEmpty()) {
            selectionInfo.put("kind", "TEXT");
            selectionInfo.put("offset", textSelection.getOffset());
            selectionInfo.put("length", textSelection.getLength());
            selectionInfo.put("text", textSelection.getText());
            selectionInfo.put("startLine", textSelection.getStartLine() + 1);
            String selectedText = textSelection.getText();
            int additionalLines = selectedText == null ? 0
                    : (int) selectedText.chars().filter(ch -> ch == '\n').count();
            selectionInfo.put("endLine", textSelection.getStartLine() + 1
                    + additionalLines);
            if (unit != null) {
                try {
                    selectedElement = unit.getElementAt(textSelection.getOffset());
                } catch (Exception e) {
                    // offset outside a known Java element
                }
            }
        } else if (selection instanceof IStructuredSelection structured) {
            Object first = structured.getFirstElement();
            IJavaElement element = asJavaElement(first);
            if (element != null) {
                selectedElement = element;
                selectionInfo.put("kind", "JAVA_ELEMENT");
                selectionInfo.put("element", describeElement(element));
                selectionInfo.put("sourceRange", sourceRange(element));
            } else {
                selectionInfo.put("kind", "RESOURCE");
                selectionInfo.put("element", first == null ? null : String.valueOf(first));
            }
        } else {
            selectionInfo.put("kind", selection == null ? "NONE" : selection.getClass()
                    .getSimpleName());
        }

        // Live editor text takes precedence over the on-disk copy.
        if (editor instanceof ITextEditor textEditor && input != null) {
            try {
                var document = textEditor.getDocumentProvider().getDocument(input);
                if (document != null) {
                    selectionInfo.put("editorContentLength", document.getLength());
                    selectionInfo.put("editorRevision", document.get().hashCode());
                    selectionInfo.put("hasUnsavedChanges", dirty);
                    String editorText = document.get();
                    String revision = EclipseDocumentService.hash(editorText);
                    editorInfo.put("documentRevision", revision);
                    selectionInfo.put("documentRevision", revision);
                    if (dirty) {
                        // The agent must see what the user sees, not the stale disk copy.
                        editorInfo.put("content", editorText.length() > 200_000
                                ? editorText.substring(0, 200_000) + "…(truncated)"
                                : editorText);
                    }
                }
            } catch (RuntimeException e) {
                // Editor without a document provider.
            }
        }
        result.put("selection", selectionInfo);

        Map<String, Object> javaContext = new LinkedHashMap<>();
        IJavaElement contextElement = selectedElement != null ? selectedElement
                : editorElement;
        if (contextElement != null) {
          try {
            javaContext.put("element", describeElement(contextElement));
            IType enclosingType = enclosingType(contextElement);
            if (enclosingType != null) {
                javaContext.put("enclosingType", enclosingType.getFullyQualifiedName());
                javaContext.put("typeKind", enclosingType.isInterface() ? "interface"
                        : enclosingType.isEnum() ? "enum" : "class");
                List<String> supertypes = new ArrayList<>();
                for (String superInterface : enclosingType.getSuperInterfaceNames()) {
                    supertypes.add(superInterface);
                }
                if (enclosingType.getSuperclassName() != null) {
                    javaContext.put("superclass", enclosingType.getSuperclassName());
                }
                javaContext.put("interfaces", supertypes);
                javaContext.put("imports", compilationUnitImports(enclosingType));
            }
            IMethod enclosingMethod = enclosingMethod(contextElement);
            if (enclosingMethod != null) {
                javaContext.put("enclosingMethod", enclosingMethod.getElementName());
                javaContext.put("enclosingMethodSignature",
                        enclosingMethod.getSignature());
            }
            if (contextElement instanceof IField field) {
                javaContext.put("field", field.getElementName());
                javaContext.put("fieldType", field.getTypeSignature());
            }
            if (contextElement instanceof ISourceReference reference) {
                javaContext.put("sourceRange", sourceRange(reference));
            }
            javaContext.put("sourceFile", contextElement.getResource() == null ? ""
                    : contextElement.getResource().getLocation() == null ? ""
                            : contextElement.getResource().getLocation().toOSString());
          } catch (Exception e) {
            javaContext.put("error", "Java context unavailable: " + e.getMessage());
          }
        }
        result.put("javaContext", javaContext);
        return result;
    }

    private static List<String> compilationUnitImports(IType type) {
        List<String> imports = new ArrayList<>();
        ICompilationUnit unit = type.getCompilationUnit();
        if (unit == null) {
            return imports;
        }
        try {
            for (var importDeclaration : unit.getImports()) {
                imports.add(importDeclaration.getElementName());
            }
        } catch (Exception e) {
            // imports unavailable
        }
        return imports;
    }

    private static String language(String title) {
        int dot = title == null ? -1 : title.lastIndexOf('.');
        return dot < 0 ? "unknown" : title.substring(dot + 1);
    }

    private static IJavaElement asJavaElement(Object candidate) {
        if (candidate instanceof IJavaElement element) {
            return element;
        }
        if (candidate instanceof IAdaptable adaptable) {
            return adaptable.getAdapter(IJavaElement.class);
        }
        if (candidate instanceof IResource resource) {
            return JavaCore.create(resource);
        }
        return null;
    }

    private static Map<String, Object> describeElement(IJavaElement element) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("handle", element.getHandleIdentifier());
        info.put("name", element.getElementName());
        info.put("kind", element.getElementType());
        info.put("kindName", switch (element.getElementType()) {
            case IJavaElement.COMPILATION_UNIT -> "COMPILATION_UNIT";
            case IJavaElement.TYPE -> "TYPE";
            case IJavaElement.METHOD -> "METHOD";
            case IJavaElement.FIELD -> "FIELD";
            case IJavaElement.PACKAGE_FRAGMENT -> "PACKAGE";
            case IJavaElement.PACKAGE_FRAGMENT_ROOT -> "SOURCE_ROOT";
            case IJavaElement.JAVA_PROJECT -> "PROJECT";
            default -> "OTHER";
        });
        if (element instanceof IType type) {
            info.put("qualifiedName", type.getFullyQualifiedName());
        }
        if (element instanceof IMethod method) {
            try {
                info.put("signature", method.getSignature());
            } catch (Exception e) {
                info.put("signature", "");
            }
            if (method.getDeclaringType() != null) {
                info.put("declaringType",
                        method.getDeclaringType().getFullyQualifiedName());
            }
        }
        if (element instanceof IField field && field.getDeclaringType() != null) {
            info.put("declaringType", field.getDeclaringType().getFullyQualifiedName());
        }
        return info;
    }

    private static IType enclosingType(IJavaElement element) {
        IJavaElement current = element;
        while (current != null && !(current instanceof IType)) {
            current = current.getParent();
        }
        return (IType) current;
    }

    private static IMethod enclosingMethod(IJavaElement element) {
        IJavaElement current = element;
        while (current != null && !(current instanceof IMethod)) {
            current = current.getParent();
        }
        return (IMethod) current;
    }

    private static Map<String, Object> sourceRange(Object element) {
        if (!(element instanceof ISourceReference reference)) {
            return null;
        }
        try {
            ISourceRange range = reference.getSourceRange();
            if (range == null) {
                return null;
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("offset", range.getOffset());
            info.put("length", range.getLength());
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> onUiThread(Supplier<Map<String, Object>> action) {
        Display display = Display.getDefault();
        if (display == null) {
            return Map.of("workbenchError", "no SWT display");
        }
        if (Display.getCurrent() != null) {
            return action.get();
        }
        AtomicReference<Map<String, Object>> holder = new AtomicReference<>();
        display.syncExec(() -> holder.set(action.get()));
        return holder.get() == null ? Map.of("workbenchError", "no context captured")
                : holder.get();
    }
}
