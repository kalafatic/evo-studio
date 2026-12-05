package eu.kalafatic.dstudio.eclipse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;

/**
 * JDT semantic navigation over the live Java model: type resolution, references,
 * implementations, type hierarchy, call hierarchy and method declarations.
 *
 * <p>Uses {@link SearchEngine} and {@link ITypeHierarchy}; results are real Java elements
 * with resource locations and matched offsets.</p>
 */
public final class EclipseJavaSearchService {

    private final EclipseWorkspaceService workspace;

    public EclipseJavaSearchService(EclipseWorkspaceService workspace) {
        this.workspace = workspace;
    }

    public Map<String, Object> resolveType(String projectName, String typeName) {
        IType type = resolve(projectName, typeName);
        return describeType(type);
    }

    public Map<String, Object> findReferences(String projectName, String elementName,
                                              String kind, int parameterCount) {
        IJavaElement element = resolveElement(projectName, elementName, kind,
                parameterCount);
        List<Map<String, Object>> matches = search(element,
                IJavaSearchConstants.REFERENCES);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("target", label(element));
        result.put("referenceCount", matches.size());
        result.put("references", matches);
        return result;
    }

    public Map<String, Object> findImplementations(String projectName, String typeName) {
        IType type = resolve(projectName, typeName);
        List<Map<String, Object>> matches = search(type,
                IJavaSearchConstants.IMPLEMENTORS);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type.getFullyQualifiedName());
        result.put("implementationCount", matches.size());
        result.put("implementations", matches);
        return result;
    }

    public Map<String, Object> typeHierarchy(String projectName, String typeName) {
        IType type = resolve(projectName, typeName);
        try {
            ITypeHierarchy hierarchy = type.newTypeHierarchy(
                    new NullProgressMonitor());
            List<String> supertypes = new ArrayList<>();
            for (IType supertype : hierarchy.getAllSupertypes(type)) {
                supertypes.add(supertype.getFullyQualifiedName());
            }
            List<String> subtypes = new ArrayList<>();
            for (IType subtype : hierarchy.getAllSubtypes(type)) {
                subtypes.add(subtype.getFullyQualifiedName());
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", type.getFullyQualifiedName());
            result.put("supertypes", supertypes);
            result.put("subtypes", subtypes);
            return result;
        } catch (JavaModelException e) {
            throw new IllegalStateException("Type hierarchy failed: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> methodDeclaration(String projectName, String typeName,
                                                 String methodName,
                                                 int parameterCount) {
        IType type = resolve(projectName, typeName);
        IMethod method = findMethod(type, methodName, parameterCount);
        Map<String, Object> result = describeType(type);
        result.put("method", describeMethod(method));
        return result;
    }

    /** Call hierarchy: references to a method, with the enclosing caller method. */
    public Map<String, Object> callHierarchy(String projectName, String typeName,
                                             String methodName, int parameterCount) {
        IType type = resolve(projectName, typeName);
        IMethod method = findMethod(type, methodName, parameterCount);
        List<Map<String, Object>> references = search(method,
                IJavaSearchConstants.REFERENCES);
        List<Map<String, Object>> callers = new ArrayList<>();
        for (Map<String, Object> reference : references) {
            callers.add(new LinkedHashMap<>(reference));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("method", type.getFullyQualifiedName() + "#" + method.getElementName());
        try {
            result.put("signature", method.getSignature());
        } catch (Exception e) {
            result.put("signature", "");
        }
        result.put("callerCount", callers.size());
        result.put("callers", callers);
        return result;
    }

    public IType resolve(String projectName, String typeName) {
        if (typeName == null || typeName.isBlank()) {
            throw new IllegalArgumentException("type is required");
        }
        IJavaProject javaProject = projectName == null || projectName.isBlank() ? null
                : workspace.requireJavaProject(projectName);
        try {
            if (javaProject != null) {
                IType type = javaProject.findType(typeName);
                if (type != null && type.exists()) {
                    return type;
                }
            }
            for (IJavaProject candidate : projects(javaProject)) {
                IType type = candidate.findType(typeName);
                if (type != null && type.exists()) {
                    return type;
                }
            }
        } catch (JavaModelException e) {
            throw new IllegalStateException("Type lookup failed: " + e.getMessage(), e);
        }
        throw new IllegalArgumentException("Type not found: " + typeName);
    }

    public IMethod findMethod(IType type, String methodName, int parameterCount) {
        if (methodName == null || methodName.isBlank()) {
            throw new IllegalArgumentException("method is required");
        }
        try {
            List<IMethod> candidates = new ArrayList<>();
            for (IMethod method : type.getMethods()) {
                if (method.getElementName().equals(methodName)
                        && (parameterCount < 0
                                || method.getNumberOfParameters() == parameterCount)) {
                    candidates.add(method);
                }
            }
            if (candidates.isEmpty()) {
                throw new IllegalArgumentException("Method not found: "
                        + type.getFullyQualifiedName() + "#" + methodName);
            }
            if (candidates.size() > 1) {
                throw new IllegalArgumentException("Method is ambiguous: "
                        + type.getFullyQualifiedName() + "#" + methodName
                        + " (provide parameterCount)");
            }
            return candidates.get(0);
        } catch (JavaModelException e) {
            throw new IllegalStateException("Method lookup failed: " + e.getMessage(), e);
        }
    }

    private IJavaElement resolveElement(String projectName, String elementName,
                                        String kind, int parameterCount) {
        if ("type".equalsIgnoreCase(kind)) {
            return resolve(projectName, elementName);
        }
        String methodName = elementName;
        String typeName = null;
        if (elementName.contains("#")) {
            int hash = elementName.indexOf('#');
            typeName = elementName.substring(0, hash);
            methodName = elementName.substring(hash + 1);
        }
        if (typeName == null) {
            throw new IllegalArgumentException(
                    "Method references require 'Type#method' or a Java element handle");
        }
        IType type = resolve(projectName, typeName);
        return findMethod(type, methodName, parameterCount);
    }

    private List<IJavaProject> projects(IJavaProject preferred) {
        List<IJavaProject> result = new ArrayList<>();
        if (preferred != null) {
            result.add(preferred);
        }
        for (org.eclipse.core.resources.IProject project
                : org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot()
                        .getProjects()) {
            if (!project.isAccessible()) {
                continue;
            }
            IJavaProject javaProject = org.eclipse.jdt.core.JavaCore.create(project);
            if (javaProject.exists() && !result.contains(javaProject)) {
                result.add(javaProject);
            }
        }
        return result;
    }

    private List<Map<String, Object>> search(IJavaElement element, int limitTo) {
        try {
            SearchPattern pattern = SearchPattern.createPattern(element, limitTo);
            IJavaSearchScope scope = SearchEngine.createWorkspaceScope();
            List<Map<String, Object>> results = new ArrayList<>();
            SearchRequestor requestor = new SearchRequestor() {
                @Override
                public void acceptSearchMatch(SearchMatch match) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    Object matched = match.getElement();
                    if (matched instanceof IJavaElement javaElement) {
                        entry.put("element", javaElement.getElementName());
                        entry.put("elementType", javaElement.getElementType());
                        if (javaElement instanceof IMethod method
                                && method.getDeclaringType() != null) {
                            entry.put("declaringType", method.getDeclaringType()
                                    .getFullyQualifiedName());
                        }
                        IJavaElement current = javaElement;
                        while (current != null && !(current instanceof IMethod)) {
                            current = current.getParent();
                        }
                        if (current instanceof IMethod enclosing) {
                            entry.put("callerMethod", enclosing.getElementName());
                            try {
                                entry.put("callerSignature", enclosing.getSignature());
                            } catch (Exception e) {
                                entry.put("callerSignature", "");
                            }
                            if (enclosing.getDeclaringType() != null) {
                                entry.put("callerType", enclosing.getDeclaringType()
                                        .getFullyQualifiedName());
                            }
                        }
                    }
                    IResource resource = match.getResource();
                    entry.put("resource", resource == null ? ""
                            : resource.getLocation() == null ? resource.getName()
                                    : resource.getLocation().toOSString());
                    entry.put("offset", match.getOffset());
                    entry.put("length", match.getLength());
                    entry.put("accuracy", match.getAccuracy() == SearchMatch.A_ACCURATE
                            ? "ACCURATE" : "POTENTIAL");
                    results.add(entry);
                }
            };
            new SearchEngine().search(pattern,
                    new SearchParticipant[]{SearchEngine.getDefaultSearchParticipant()},
                    scope, requestor, new NullProgressMonitor());
            return results;
        } catch (Exception e) {
            throw new IllegalStateException("Java search failed: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> describeType(IType type) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("qualifiedName", type.getFullyQualifiedName());
        result.put("name", type.getElementName());
        try {
            result.put("kind", type.isInterface() ? "interface" : type.isEnum() ? "enum"
                    : type.isAnnotation() ? "annotation" : "class");
            result.put("superclass", type.getSuperclassName());
            result.put("interfaces", java.util.Arrays.asList(type.getSuperInterfaceNames()));
            result.put("sourceFile", type.getResource() == null ? ""
                    : type.getResource().getLocation() == null ? ""
                            : type.getResource().getLocation().toOSString());
            List<Map<String, Object>> methods = new ArrayList<>();
            for (IMethod method : type.getMethods()) {
                methods.add(describeMethod(method));
            }
            result.put("methods", methods);
            result.put("fields", java.util.Arrays.stream(type.getFields())
                    .map(org.eclipse.jdt.core.IField::getElementName).toList());
            result.put("package", type.getPackageFragment().getElementName());
        } catch (JavaModelException e) {
            result.put("error", e.getMessage());
        }
        return result;
    }

    private Map<String, Object> describeMethod(IMethod method) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", method.getElementName());
        try {
            info.put("signature", method.getSignature());
            info.put("returnType", method.getReturnType());
            info.put("parameterCount", method.getNumberOfParameters());
            info.put("sourceFile", method.getResource() == null ? ""
                    : method.getResource().getLocation() == null ? ""
                            : method.getResource().getLocation().toOSString());
            org.eclipse.jdt.core.ISourceRange range = method.getSourceRange();
            if (range != null) {
                info.put("offset", range.getOffset());
                info.put("length", range.getLength());
            }
            if (method.getDeclaringType() != null) {
                info.put("declaringType", method.getDeclaringType()
                        .getFullyQualifiedName());
            }
        } catch (JavaModelException e) {
            info.put("error", e.getMessage());
        }
        return info;
    }

    private static String label(IJavaElement element) {
        if (element instanceof IType type) {
            return type.getFullyQualifiedName();
        }
        if (element instanceof IMethod method && method.getDeclaringType() != null) {
            return method.getDeclaringType().getFullyQualifiedName() + "#"
                    + method.getElementName();
        }
        return element.getElementName();
    }
}
