package eu.kalafatic.dstudio.eclipse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.JavaCore;

/**
 * Live Eclipse problem markers and compiler diagnostics.
 *
 * <p>Reads the Eclipse marker model, not a re-compilation of a copy. Marker severity,
 * location, resource and owning Java element are returned so the agent can correlate a
 * problem with a semantic element.</p>
 */
public final class EclipseDiagnosticsService {

    private final EclipseWorkspaceService workspace;

    public EclipseDiagnosticsService(EclipseWorkspaceService workspace) {
        this.workspace = workspace;
    }

    /** All problems of one project (or the whole workspace when project is blank). */
    public Map<String, Object> problems(String projectName, boolean errorsOnly) {
        workspace.ensureStarted();
        List<IResource> roots = new ArrayList<>();
        if (projectName != null && !projectName.isBlank()) {
            roots.add(workspace.requireProject(projectName));
        } else {
            for (IProject project : org.eclipse.core.resources.ResourcesPlugin
                    .getWorkspace().getRoot().getProjects()) {
                if (project.isAccessible()) {
                    roots.add(project);
                }
            }
        }
        List<Map<String, Object>> problems = new ArrayList<>();
        int errors = 0;
        int warnings = 0;
        int infos = 0;
        for (IResource root : roots) {
            try {
                for (IMarker marker : root.findMarkers(IMarker.PROBLEM, true,
                        IResource.DEPTH_INFINITE)) {
                    int severity = marker.getAttribute(IMarker.SEVERITY,
                            IMarker.SEVERITY_INFO);
                    if (errorsOnly && severity != IMarker.SEVERITY_ERROR) {
                        continue;
                    }
                    Map<String, Object> problem = describe(marker, severity);
                    problems.add(problem);
                    if (severity == IMarker.SEVERITY_ERROR) {
                        errors++;
                    } else if (severity == IMarker.SEVERITY_WARNING) {
                        warnings++;
                    } else {
                        infos++;
                    }
                }
            } catch (CoreException e) {
                throw new IllegalStateException("Cannot read problem markers for "
                        + root.getName() + ": " + e.getMessage(), e);
            }
        }
        problems.sort((a, b) -> {
            String pa = String.valueOf(a.get("path"));
            String pb = String.valueOf(b.get("path"));
            int cmp = pa.compareTo(pb);
            return cmp != 0 ? cmp : Integer.compare((int) a.get("line"),
                    (int) b.get("line"));
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project", projectName == null ? "" : projectName);
        result.put("problemCount", problems.size());
        result.put("errorCount", errors);
        result.put("warningCount", warnings);
        result.put("infoCount", infos);
        result.put("problems", problems);
        return result;
    }

    public Map<String, Object> compilationErrors(String projectName) {
        return problems(projectName, true);
    }

    /**
     * Refreshes resources and rebuilds a project, then returns the resulting problems.
     * Used after an authorized correction to prove the original marker disappeared.
     */
    public Map<String, Object> refresh(String projectName) {
        workspace.ensureStarted();
        IProject project = workspace.requireProject(projectName);
        try {
            project.refreshLocal(IResource.DEPTH_INFINITE, new NullProgressMonitor());
            project.build(IncrementalProjectBuilder.INCREMENTAL_BUILD,
                    new NullProgressMonitor());
        } catch (CoreException e) {
            throw new IllegalStateException("Refresh/build failed for " + projectName
                    + ": " + e.getMessage(), e);
        }
        Map<String, Object> result = new LinkedHashMap<>(problems(projectName, false));
        result.put("refreshed", true);
        result.put("refreshedAt", java.time.Instant.now().toString());
        return result;
    }

    private Map<String, Object> describe(IMarker marker, int severity)
            throws CoreException {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("severity", switch (severity) {
            case IMarker.SEVERITY_ERROR -> "ERROR";
            case IMarker.SEVERITY_WARNING -> "WARNING";
            default -> "INFO";
        });
        problem.put("message", String.valueOf(marker.getAttribute(IMarker.MESSAGE, "")));
        problem.put("line", marker.getAttribute(IMarker.LINE_NUMBER, 0));
        problem.put("charStart", marker.getAttribute(IMarker.CHAR_START, -1));
        problem.put("charEnd", marker.getAttribute(IMarker.CHAR_END, -1));
        problem.put("markerType", marker.getType());
        IResource resource = marker.getResource();
        problem.put("resource", resource.getName());
        problem.put("path", resource.getLocation() == null ? ""
                : resource.getLocation().toOSString());
        if (resource.getProject() != null) {
            problem.put("project", resource.getProject().getName());
        }
        IJavaElement element = JavaCore.create(resource);
        if (element != null && element.exists()) {
            problem.put("javaElement", element.getElementName());
            problem.put("javaElementKind", element.getElementType());
            if (element instanceof org.eclipse.jdt.core.IType type) {
                problem.put("qualifiedType", type.getFullyQualifiedName());
            }
        }
        problem.put("createdAt", marker.getCreationTime());
        return problem;
    }
}
