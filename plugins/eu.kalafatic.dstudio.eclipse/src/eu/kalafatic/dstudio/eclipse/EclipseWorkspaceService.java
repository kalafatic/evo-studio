package eu.kalafatic.dstudio.eclipse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;

/**
 * Live Eclipse workspace model: projects, Java/PDE/Maven classification, source and test
 * roots, classpaths, project dependencies and nature/builders.
 *
 * <p>All data comes from Eclipse Resources and the JDT Java model of the running
 * workspace. No filesystem scan is used as a substitute for the Eclipse model.</p>
 */
public final class EclipseWorkspaceService {

    private static final String MAVEN_NATURE = "org.eclipse.m2e.core.maven2Nature";
    private static final String PDE_NATURE = "org.eclipse.pde.PluginNature";

    public record ProjectInfo(String name, String type, boolean open, boolean javaProject,
                              boolean pde, boolean maven, List<String> natures,
                              List<String> builders, List<String> sourceRoots,
                              List<String> testRoots, List<String> classpath,
                              List<String> projectDependencies, int problemCount,
                              int errorCount, String location) {
    }

    /** Ensures the Eclipse workspace is available before any query. */
    public void ensureStarted() {
        EclipseRuntime.ensureStarted();
    }

    /** Lists all workspace projects (open and closed). */
    public List<ProjectInfo> listProjects() {
        ensureStarted();
        List<ProjectInfo> result = new ArrayList<>();
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            result.add(describe(project));
        }
        return result;
    }

    /** Returns one project by name, or null when it is not in the workspace. */
    public ProjectInfo projectInfo(String name) {
        ensureStarted();
        if (name == null || name.isBlank()) {
            return null;
        }
        IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
        return project.exists() ? describe(project) : null;
    }

    /** Project dependency graph inferred from JDT project classpath entries. */
    public Map<String, Object> projectDependencies(String name) {
        IProject project = requireProject(name);
        IJavaProject javaProject = JavaCore.create(project);
        List<String> dependsOn = new ArrayList<>();
        List<String> usedBy = new ArrayList<>();
        if (javaProject.exists()) {
            for (IClasspathEntry entry : rawClasspath(javaProject)) {
                if (entry.getEntryKind() == IClasspathEntry.CPE_PROJECT) {
                    dependsOn.add(entry.getPath().lastSegment());
                }
            }
        }
        for (IProject candidate : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            IJavaProject other = JavaCore.create(candidate);
            if (!other.exists()) {
                continue;
            }
            for (IClasspathEntry entry : rawClasspath(other)) {
                if (entry.getEntryKind() == IClasspathEntry.CPE_PROJECT
                        && project.getName().equals(entry.getPath().lastSegment())) {
                    usedBy.add(candidate.getName());
                    break;
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project", project.getName());
        result.put("dependsOn", dependsOn);
        result.put("usedBy", usedBy);
        return result;
    }

    /** Compact workspace summary used for IDE context snapshots. */
    public Map<String, Object> workspaceSummary() {
        List<Map<String, Object>> projects = new ArrayList<>();
        int javaCount = 0;
        int pdeCount = 0;
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (!project.isAccessible()) {
                continue;
            }
            ProjectInfo info = describe(project);
            if (info.javaProject()) {
                javaCount++;
            }
            if (info.pde()) {
                pdeCount++;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", info.name());
            entry.put("type", info.type());
            entry.put("sourceRoots", info.sourceRoots());
            entry.put("testRoots", info.testRoots());
            entry.put("dependencies", info.projectDependencies());
            entry.put("errorCount", info.errorCount());
            projects.add(entry);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectCount", projects.size());
        result.put("javaProjectCount", javaCount);
        result.put("pdeProjectCount", pdeCount);
        result.put("projects", projects);
        return result;
    }

    /**
     * Imports (or reopens) a project directory into the live Eclipse workspace. Used when
     * the Workspace was started empty (headless runtime) or when a new project folder is
     * added. Existing .project metadata is honored; otherwise a Java project is created
     * when a .classpath is present.
     */
    public ProjectInfo importProject(String absolutePath) {
        ensureStarted();
        if (absolutePath == null || absolutePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Path path = Path.of(absolutePath).toAbsolutePath().normalize();
        if (!Files.isDirectory(path)) {
            throw new IllegalArgumentException("Not a directory: " + path);
        }
        Path dotProject = path.resolve(".project");
        try {
            IProject project;
            if (Files.isRegularFile(dotProject)) {
                var description = org.eclipse.core.resources.ResourcesPlugin
                        .getWorkspace().loadProjectDescription(
                                new org.eclipse.core.runtime.Path(
                                        dotProject.toString()));
                project = org.eclipse.core.resources.ResourcesPlugin.getWorkspace()
                        .getRoot().getProject(description.getName());
                if (!project.exists()) {
                    org.eclipse.core.runtime.IPath location = project.getLocation();
                    if (location == null || !path.equals(Path.of(
                            location.toOSString()).normalize())) {
                        description.setLocation(new org.eclipse.core.runtime.Path(
                                path.toString()));
                    }
                    project.create(description, null);
                }
            } else {
                String name = path.getFileName().toString().replaceAll(
                        "[^a-zA-Z0-9_.-]", "_");
                project = org.eclipse.core.resources.ResourcesPlugin.getWorkspace()
                        .getRoot().getProject(name);
                if (!project.exists()) {
                    var description = org.eclipse.core.resources.ResourcesPlugin
                            .getWorkspace().newProjectDescription(name);
                    description.setLocation(new org.eclipse.core.runtime.Path(
                            path.toString()));
                    if (Files.isRegularFile(path.resolve(".classpath"))) {
                        description.setNatureIds(new String[]{JavaCore.NATURE_ID});
                        var command = description.newCommand();
                        command.setBuilderName(JavaCore.BUILDER_ID);
                        description.setBuildSpec(new org.eclipse.core.resources.ICommand[]{
                                command});
                    }
                    project.create(description, null);
                }
            }
            if (!project.isOpen()) {
                project.open(null);
            }
            return describe(project);
        } catch (CoreException e) {
            throw new IllegalStateException("Cannot import project at " + path + ": "
                    + e.getMessage(), e);
        }
    }

    /** Resolves the Java project containing an absolute path, if any. */
    public Optional<IJavaProject> javaProjectForPath(String absolutePath) {
        ensureStarted();
        if (absolutePath == null || absolutePath.isBlank()) {
            return Optional.empty();
        }
        Path path = Path.of(absolutePath).toAbsolutePath().normalize();
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (!project.isAccessible() || project.getLocation() == null) {
                continue;
            }
            Path location = Path.of(project.getLocation().toOSString()).normalize();
            if (path.startsWith(location)) {
                IJavaProject javaProject = JavaCore.create(project);
                if (javaProject.exists()) {
                    return Optional.of(javaProject);
                }
            }
        }
        return Optional.empty();
    }

    public IProject requireProject(String name) {
        ensureStarted();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("project is required");
        }
        IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
        if (!project.exists()) {
            List<String> available = new ArrayList<>();
            for (IProject candidate : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
                if (candidate.exists()) {
                    available.add(candidate.getName());
                }
            }
            throw new IllegalArgumentException("Unknown project: " + name
                    + " (workspace projects: " + available + ")");
        }
        if (!project.isAccessible()) {
            throw new IllegalStateException("Project is closed: " + name);
        }
        return project;
    }

    public IJavaProject requireJavaProject(String name) {
        IProject project = requireProject(name);
        IJavaProject javaProject = JavaCore.create(project);
        if (!javaProject.exists()) {
            throw new IllegalArgumentException("Project is not a Java project: " + name);
        }
        return javaProject;
    }

    private ProjectInfo describe(IProject project) {
        List<String> natures = new ArrayList<>();
        List<String> builders = new ArrayList<>();
        try {
            for (String nature : project.getDescription().getNatureIds()) {
                natures.add(nature);
            }
            for (var command : project.getDescription().getBuildSpec()) {
                builders.add(command.getBuilderName());
            }
        } catch (CoreException e) {
            // A project without a readable description is reported as unclassified.
        }
        boolean pde = natures.contains(PDE_NATURE);
        boolean maven = natures.contains(MAVEN_NATURE)
                || (project.getLocation() != null
                        && Files.isRegularFile(Path.of(project.getLocation().toOSString(),
                                "pom.xml")));
        boolean javaProjectFlag = false;
        List<String> sourceRoots = new ArrayList<>();
        List<String> testRoots = new ArrayList<>();
        List<String> classpath = new ArrayList<>();
        List<String> dependencies = new ArrayList<>();
        IJavaProject javaProject = project.isAccessible() ? JavaCore.create(project) : null;
        if (javaProject != null && javaProject.exists()) {
            javaProjectFlag = true;
            try {
                for (IPackageFragmentRoot root : javaProject.getPackageFragmentRoots()) {
                    if (root.getKind() != IPackageFragmentRoot.K_SOURCE) {
                        continue;
                    }
                    String path = root.getPath().toOSString();
                    if (root.getPath().segmentCount() > 0) {
                        path = String.join("/",
                                java.util.Arrays.copyOfRange(root.getPath().segments(), 1,
                                        root.getPath().segmentCount()));
                    }
                    if (path.contains("src/test") || path.endsWith("/test")
                            || path.contains("src/it")) {
                        testRoots.add(path);
                    } else {
                        sourceRoots.add(path);
                    }
                }
                for (IClasspathEntry entry : rawClasspath(javaProject)) {
                    classpath.add(entry.getPath().toOSString());
                    if (entry.getEntryKind() == IClasspathEntry.CPE_PROJECT) {
                        dependencies.add(entry.getPath().lastSegment());
                    }
                }
            } catch (JavaModelException e) {
                // Partial model: keep the classification, report no roots.
            }
        }
        String type = pde ? "PDE" : javaProjectFlag ? (maven ? "MAVEN" : "JAVA")
                : "RESOURCE";
        int problems = 0;
        int errors = 0;
        if (project.isAccessible()) {
            try {
                var markers = project.findMarkers(org.eclipse.core.resources.IMarker.PROBLEM,
                        true, IResource.DEPTH_INFINITE);
                problems = markers.length;
                for (var marker : markers) {
                    Object severity = marker.getAttribute(
                            org.eclipse.core.resources.IMarker.SEVERITY);
                    if (severity instanceof Integer value
                            && value == org.eclipse.core.resources.IMarker.SEVERITY_ERROR) {
                        errors++;
                    }
                }
            } catch (CoreException e) {
                // markers unavailable: report zero rather than fabricate
            }
        }
        return new ProjectInfo(project.getName(), type, project.isAccessible(),
                javaProjectFlag, pde,
                maven, natures, builders, sourceRoots, testRoots, classpath, dependencies,
                problems, errors,
                project.getLocation() == null ? "" : project.getLocation().toOSString());
    }

    private static IClasspathEntry[] rawClasspath(IJavaProject javaProject) {
        try {
            return javaProject.getRawClasspath();
        } catch (JavaModelException e) {
            return new IClasspathEntry[0];
        }
    }
}
