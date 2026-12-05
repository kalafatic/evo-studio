package eu.kalafatic.dstudio.eclipse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.internal.corext.refactoring.rename.RenameFieldProcessor;
import org.eclipse.jdt.internal.corext.refactoring.rename.RenameMethodProcessor;
import org.eclipse.jdt.internal.corext.refactoring.rename.RenameTypeProcessor;
import org.eclipse.ltk.core.refactoring.Change;
import org.eclipse.ltk.core.refactoring.RefactoringStatus;
import org.eclipse.ltk.core.refactoring.participants.CheckConditionsContext;
import org.eclipse.ltk.core.refactoring.participants.ResourceChangeChecker;
import org.eclipse.ltk.core.refactoring.participants.ValidateEditChecker;

/**
 * Native JDT refactoring on the live Eclipse Java model (LTK + JDT corext processors).
 * Reference updating and compilation-unit rewriting are performed by JDT; this class
 * never edits source text directly.
 */
@SuppressWarnings("restriction")
public final class EclipseRefactoringService {

    private final EclipseJavaSearchService search;
    private final EclipseDiagnosticsService diagnostics;

    public EclipseRefactoringService(EclipseJavaSearchService search,
                                     EclipseDiagnosticsService diagnostics) {
        this.search = search;
        this.diagnostics = diagnostics;
    }

    /** Renames a type, method or field and returns affected resources + diagnostics. */
    public Map<String, Object> rename(String projectName, String typeName,
                                      String kind, String name, String newName,
                                      int parameterCount) {
        if (newName == null || newName.isBlank()) {
            throw new IllegalArgumentException("newName is required");
        }
        RenameProcessor processor = processor(projectName, typeName, kind, name, newName,
                parameterCount);
        Change change = processor.perform(newName);
        List<String> affected = new ArrayList<>();
        Object[] affectedObjects = change.getAffectedObjects();
        if (affectedObjects != null) {
            for (Object object : affectedObjects) {
                if (object instanceof IResource resource) {
                    affected.add(resource.getLocation() == null ? resource.getName()
                            : resource.getLocation().toOSString());
                }
            }
        }
        try {
            change.perform(new NullProgressMonitor());
        } catch (Exception e) {
            throw new IllegalStateException("Refactoring failed: " + e.getMessage(), e);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("renamed", kind + " " + name + " -> " + newName);
        result.put("newName", newName);
        result.put("affectedResources", affected);
        result.put("changePerformed", true);
        if (projectName != null && !projectName.isBlank()) {
            result.put("diagnostics", diagnostics.refresh(projectName));
        }
        return result;
    }

    private RenameProcessor processor(String projectName, String typeName, String kind,
                                      String name, String newName, int parameterCount) {
        if (typeName == null || typeName.isBlank()) {
            throw new IllegalArgumentException("type is required");
        }
        IType type = search.resolve(projectName, typeName);
        return switch (kind == null ? "" : kind.toLowerCase(java.util.Locale.ROOT)) {
            case "type" -> new TypeRename(type, newName);
            case "method" -> new MethodRename(
                    search.findMethod(type, name, parameterCount), newName);
            case "field" -> new FieldRename(findField(type, name), newName);
            default -> throw new IllegalArgumentException(
                    "Unknown Java element kind '" + kind + "' (type, method or field)");
        };
    }

    private IField findField(IType type, String name) {
        try {
            for (IField field : type.getFields()) {
                if (field.getElementName().equals(name)) {
                    return field;
                }
            }
        } catch (JavaModelException e) {
            throw new IllegalStateException("Field lookup failed: " + e.getMessage(), e);
        }
        throw new IllegalArgumentException("Field not found: "
                + type.getFullyQualifiedName() + "#" + name);
    }

    private abstract static class RenameProcessor {
        abstract Change perform(String newName);
    }

    private static final class RefactoringOperationException extends RuntimeException {
        RefactoringOperationException(String message) {
            super(message);
        }
    }

    private interface Conditions {
        RefactoringStatus checkInitial() throws Exception;

        RefactoringStatus checkFinal(CheckConditionsContext context) throws Exception;

        Change create() throws Exception;
    }

    private static Change execute(String label, Conditions conditions) {
        try {
            RefactoringStatus status = conditions.checkInitial();
            if (status != null && status.hasError()) {
                throw new RefactoringOperationException(label + " preconditions failed: "
                        + status.getMessageMatchingSeverity(RefactoringStatus.ERROR));
            }
            CheckConditionsContext context = new CheckConditionsContext();
            context.add(new ResourceChangeChecker());
            context.add(new ValidateEditChecker(null));
            status = conditions.checkFinal(context);
            if (status != null && status.hasError()) {
                throw new RefactoringOperationException(label + " conditions failed: "
                        + status.getMessageMatchingSeverity(RefactoringStatus.ERROR));
            }
            return conditions.create();
        } catch (RefactoringOperationException e) {
            throw e;
        } catch (Exception e) {
            throw new RefactoringOperationException(label + " failed: " + e.getMessage());
        }
    }

    private static final class TypeRename extends RenameProcessor {
        private final RenameTypeProcessor processor;
        private final String newName;

        TypeRename(IType type, String newName) {
            this.processor = new RenameTypeProcessor(type);
            this.newName = newName;
            processor.setUpdateReferences(true);
            processor.setNewElementName(newName);
        }

        @Override
        Change perform(String ignored) {
            return execute("Type rename", new Conditions() {
                @Override
                public RefactoringStatus checkInitial() throws Exception {
                    return processor.checkInitialConditions(new NullProgressMonitor());
                }

                @Override
                public RefactoringStatus checkFinal(CheckConditionsContext context)
                        throws Exception {
                    return processor.checkFinalConditions(new NullProgressMonitor(),
                            context);
                }

                @Override
                public Change create() throws Exception {
                    return processor.createChange(new NullProgressMonitor());
                }
            });
        }
    }

    private static final class MethodRename extends RenameProcessor {
        private final RenameMethodProcessorAccess processor;

        MethodRename(IMethod method, String newName) {
            this.processor = new RenameMethodProcessorAccess(method);
            processor.setUpdateReferences(true);
            processor.setNewElementName(newName);
        }

        @Override
        Change perform(String ignored) {
            return execute("Method rename", new Conditions() {
                @Override
                public RefactoringStatus checkInitial() throws Exception {
                    return processor.checkInitialConditions(new NullProgressMonitor());
                }

                @Override
                public RefactoringStatus checkFinal(CheckConditionsContext context)
                        throws Exception {
                    return processor.checkFinalConditions(new NullProgressMonitor(),
                            context);
                }

                @Override
                public Change create() throws Exception {
                    return processor.createChange(new NullProgressMonitor());
                }
            });
        }
    }

    private static final class FieldRename extends RenameProcessor {
        private final RenameFieldProcessorAccess processor;

        FieldRename(IField field, String newName) {
            this.processor = new RenameFieldProcessorAccess(field);
            processor.setUpdateReferences(true);
            processor.setNewElementName(newName);
        }

        @Override
        Change perform(String ignored) {
            return execute("Field rename", new Conditions() {
                @Override
                public RefactoringStatus checkInitial() throws Exception {
                    return processor.checkInitialConditions(new NullProgressMonitor());
                }

                @Override
                public RefactoringStatus checkFinal(CheckConditionsContext context)
                        throws Exception {
                    return processor.checkFinalConditions(new NullProgressMonitor(),
                            context);
                }

                @Override
                public Change create() throws Exception {
                    return processor.createChange(new NullProgressMonitor());
                }
            });
        }
    }

    /** Protected-constructor access for the internal rename processors. */
    private static final class RenameMethodProcessorAccess extends RenameMethodProcessor {
        RenameMethodProcessorAccess(IMethod method) {
            super(method);
        }

        @Override
        public String getDelegateUpdatingTitle(boolean add) {
            return null;
        }
    }

    /** Protected-constructor access for the internal rename processors. */
    private static final class RenameFieldProcessorAccess extends RenameFieldProcessor {
        RenameFieldProcessorAccess(IField field) {
            super(field);
        }
    }
}
