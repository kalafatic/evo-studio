package eu.kalafatic.dstudio.eclipse;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Discoverable Eclipse tool surface owned by EVO-Studio. The catalog describes every
 * implemented capability (schema, permissions, workbench requirement); execution runs
 * against the live Eclipse workspace/workbench model.
 *
 * <p>EVO-Code consumes this through a remote tool proxy; it never re-implements the
 * Eclipse-specific operations.</p>
 */
public final class EclipseToolService {

    private final EclipseWorkspaceService workspace;
    private final EclipseContextService context;
    private final EclipseJavaSearchService search;
    private final EclipseDiagnosticsService diagnostics;
    private final EclipseRefactoringService refactoring;
    private final EclipseApprovalService approvals;

    public EclipseToolService() {
        this.workspace = new EclipseWorkspaceService();
        this.context = new EclipseContextService(workspace);
        this.search = new EclipseJavaSearchService(workspace);
        this.diagnostics = new EclipseDiagnosticsService(workspace);
        this.refactoring = new EclipseRefactoringService(search, diagnostics);
        Path configDir = Path.of(System.getProperty("dstudio.config.dir",
                System.getProperty("user.home", ".") + "/.dstudio"));
        this.approvals = new EclipseApprovalService(new EclipseDocumentService(),
                workspace, diagnostics, configDir);
    }

    public EclipseContextService contextService() {
        return context;
    }

    public EclipseApprovalService approvalService() {
        return approvals;
    }

    /** Tool catalog with stable ids, schemas, permissions and availability. */
    public List<Map<String, Object>> tools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        tools.add(catalog("eclipse_workspace_info",
                "Summarize the live Eclipse workspace: projects, Java/PDE counts, source "
                        + "roots and errors.",
                Map.of(), List.of(), true, false));
        tools.add(catalog("eclipse_list_projects",
                "List all Eclipse projects with Java/PDE/Maven classification.",
                Map.of(), List.of(), true, false));
        tools.add(catalog("eclipse_project_info",
                "Describe one Eclipse project: natures, builders, source/test roots, "
                        + "classpath and project dependencies.",
                Map.of("project", Map.of("type", "string")), List.of("project"), true,
                false));
        tools.add(catalog("eclipse_import_project",
                "Import (or reopen) a project directory into the live Eclipse workspace. "
                        + "Honors existing .project metadata; creates a Java project when "
                        + "a .classpath is present.",
                Map.of("path", Map.of("type", "string")), List.of("path"), false, false));
        tools.add(catalog("eclipse_project_dependencies",
                "Report the JDT project dependency graph edges for one project.",
                Map.of("project", Map.of("type", "string")), List.of("project"), true,
                false));
        tools.add(catalog("eclipse_project_problems",
                "List Eclipse problem markers of one project (or the whole workspace).",
                Map.of("project", Map.of("type", "string"),
                        "errorsOnly", Map.of("type", "boolean")), List.of(), true, false));
        tools.add(catalog("eclipse_open_editor",
                "Open or activate a workspace file in the default Workbench editor.",
                Map.of("path", Map.of("type", "string")), List.of("path"), false, true));
        tools.add(catalog("eclipse_select_range",
                "Select a source range in the active text editor (the JDT selection a "
                        + "user would produce) and return the resulting Java context.",
                Map.of("offset", Map.of("type", "integer"),
                        "length", Map.of("type", "integer")),
                List.of("offset", "length"), false, true));
        tools.add(catalog("eclipse_propose_edit",
                "Propose a source edit from the live editor document. Computes a unified "
                        + "diff and a content-bound proposal; does not modify source. The "
                        + "user must approve before eclipse_apply_proposal.",
                Map.of("path", Map.of("type", "string"),
                        "oldText", Map.of("type", "string"),
                        "newText", Map.of("type", "string"),
                        "reason", Map.of("type", "string")),
                List.of("path", "oldText", "newText"), true, false));
        tools.add(catalog("eclipse_list_proposals",
                "List source-edit proposals and their approval status.",
                Map.of(), List.of(), true, false));
        tools.add(catalog("eclipse_apply_proposal",
                "Apply an APPROVED proposal after revalidating its context revision.",
                Map.of("proposalId", Map.of("type", "string"),
                        "revision", Map.of("type", "string")),
                List.of("proposalId"), false, false));
        tools.add(catalog("eclipse_debug_selection",
                "Diagnostic: raw Workbench editor/selection provider state.",
                Map.of(), List.of(), true, true));
        tools.add(catalog("eclipse_get_active_editor",
                "Return the active Workbench editor (id, file, project, dirty state).",
                Map.of(), List.of(), true, true));
        tools.add(catalog("eclipse_get_selection",
                "Return the current Workbench selection, including selected text and "
                        + "offset/length.",
                Map.of(), List.of(), true, true));
        tools.add(catalog("eclipse_get_active_java_element",
                "Resolve the Java element at the active editor selection.",
                Map.of(), List.of(), true, true));
        tools.add(catalog("eclipse_get_source_context",
                "Return enclosing type/method, imports, source range and selected text of "
                        + "the active Java context.",
                Map.of(), List.of(), true, true));
        tools.add(catalog("eclipse_resolve_type",
                "Resolve a Java type by fully-qualified name in the live Java model.",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string")), List.of("type"), true, false));
        tools.add(catalog("eclipse_find_references",
                "Find all references to a type or method in the live Java model.",
                Map.of("project", Map.of("type", "string"),
                        "name", Map.of("type", "string"),
                        "kind", Map.of("type", "string"),
                        "parameterCount", Map.of("type", "integer")),
                List.of("name"), true, false));
        tools.add(catalog("eclipse_find_implementations",
                "Find implementations/subtypes of a type using JDT search.",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string")), List.of("type"), true, false));
        tools.add(catalog("eclipse_get_type_hierarchy",
                "Return supertypes and subtypes of a Java type (ITypeHierarchy).",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string")), List.of("type"), true, false));
        tools.add(catalog("eclipse_get_call_hierarchy",
                "Return callers of a Java method, including caller method and offsets.",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string"),
                        "method", Map.of("type", "string"),
                        "parameterCount", Map.of("type", "integer")),
                List.of("type", "method"), true, false));
        tools.add(catalog("eclipse_get_method_declaration",
                "Locate a method declaration and its declaring type.",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string"),
                        "method", Map.of("type", "string"),
                        "parameterCount", Map.of("type", "integer")),
                List.of("type", "method"), true, false));
        tools.add(catalog("eclipse_get_problem_markers",
                "List Eclipse problem markers with severity, line and Java element.",
                Map.of("project", Map.of("type", "string"),
                        "errorsOnly", Map.of("type", "boolean")), List.of(), true, false));
        tools.add(catalog("eclipse_get_compilation_errors",
                "List only Eclipse compilation errors.",
                Map.of("project", Map.of("type", "string")), List.of(), true, false));
        tools.add(catalog("eclipse_refresh_diagnostics",
                "Refresh a project and rebuild it, then return the resulting markers.",
                Map.of("project", Map.of("type", "string")), List.of("project"),
                false, false));
        tools.add(catalog("eclipse_rename_java_element",
                "Rename a Java type, method or field using JDT/LTK refactoring with "
                        + "reference updating, then rebuild and report diagnostics.",
                Map.of("project", Map.of("type", "string"),
                        "type", Map.of("type", "string"),
                        "kind", Map.of("type", "string"),
                        "name", Map.of("type", "string"),
                        "newName", Map.of("type", "string"),
                        "parameterCount", Map.of("type", "integer")),
                List.of("type", "kind", "name", "newName"), false, false));
        return tools;
    }

    /** Full context snapshot (workspace + workbench). */
    public Map<String, Object> contextSnapshot() {
        return context.snapshot();
    }

    /** Executes one tool; never throws for tool-level failures. */
    public Map<String, Object> execute(String toolName, Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", toolName);
        result.put("executedAt", java.time.Instant.now().toString());
        try {
            Object output = dispatch(toolName, args);
            result.put("success", true);
            result.put("output", output);
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.put("success", false);
            result.put("error", e.getMessage());
        } catch (RuntimeException e) {
            result.put("success", false);
            result.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return result;
    }

    private Object dispatch(String toolName, Map<String, Object> args) {
        String project = string(args, "project", "");
        switch (toolName) {
            case "eclipse_workspace_info":
                return workspace.workspaceSummary();
            case "eclipse_list_projects":
                return Map.of("projects", workspace.listProjects());
            case "eclipse_project_info": {
                var info = workspace.projectInfo(require(args, "project"));
                if (info == null) {
                    throw new IllegalArgumentException("Unknown project: "
                            + string(args, "project", ""));
                }
                return info;
            }
            case "eclipse_import_project":
                return workspace.importProject(require(args, "path"));
            case "eclipse_project_dependencies":
                return workspace.projectDependencies(require(args, "project"));
            case "eclipse_project_problems":
                return diagnostics.problems(project,
                        bool(args, "errorsOnly", false));
            case "eclipse_open_editor":
                return context.openEditor(require(args, "path"));
            case "eclipse_select_range":
                return context.selectRange(integer(args, "offset", 0),
                        integer(args, "length", 0));
            case "eclipse_propose_edit":
                return approvals.propose(require(args, "path"),
                        require(args, "oldText"), require(args, "newText"),
                        string(args, "reason", ""));
            case "eclipse_list_proposals":
                return Map.of("proposals", approvals.list());
            case "eclipse_apply_proposal":
                return approvals.apply(require(args, "proposalId"),
                        string(args, "revision", ""));
            case "eclipse_debug_selection":
                return context.debugSelection();
            case "eclipse_get_active_editor": {
                Map<String, Object> snapshot = context.snapshot(false);
                requireWorkbench(snapshot);
                return snapshot.get("activeEditor");
            }
            case "eclipse_get_selection": {
                Map<String, Object> snapshot = context.snapshot(false);
                requireWorkbench(snapshot);
                return snapshot.get("selection");
            }
            case "eclipse_get_active_java_element": {
                Map<String, Object> snapshot = context.snapshot(false);
                requireWorkbench(snapshot);
                Map<String, Object> javaContext = map(snapshot.get("javaContext"));
                return javaContext == null || javaContext.isEmpty()
                        ? Map.of("element", null) : javaContext.get("element");
            }
            case "eclipse_get_source_context": {
                Map<String, Object> snapshot = context.snapshot(false);
                requireWorkbench(snapshot);
                Map<String, Object> output = new LinkedHashMap<>();
                output.put("activeEditor", snapshot.get("activeEditor"));
                output.put("selection", snapshot.get("selection"));
                output.put("javaContext", snapshot.get("javaContext"));
                return output;
            }
            case "eclipse_resolve_type":
                return search.resolveType(project, require(args, "type"));
            case "eclipse_find_references":
                return search.findReferences(project,
                        string(args, "name", string(args, "type", "")),
                        string(args, "kind", "type"), integer(args, "parameterCount", -1));
            case "eclipse_find_implementations":
                return search.findImplementations(project, require(args, "type"));
            case "eclipse_get_type_hierarchy":
                return search.typeHierarchy(project, require(args, "type"));
            case "eclipse_get_call_hierarchy":
                return search.callHierarchy(project, require(args, "type"),
                        require(args, "method"), integer(args, "parameterCount", -1));
            case "eclipse_get_method_declaration":
                return search.methodDeclaration(project, require(args, "type"),
                        require(args, "method"), integer(args, "parameterCount", -1));
            case "eclipse_get_problem_markers":
                return diagnostics.problems(project, bool(args, "errorsOnly", false));
            case "eclipse_get_compilation_errors":
                return diagnostics.compilationErrors(project);
            case "eclipse_refresh_diagnostics":
                return diagnostics.refresh(require(args, "project"));
            case "eclipse_rename_java_element":
                return refactoring.rename(project, require(args, "type"),
                        require(args, "kind"), require(args, "name"),
                        require(args, "newName"), integer(args, "parameterCount", -1));
            default:
                throw new IllegalArgumentException("Unknown Eclipse tool: " + toolName);
        }
    }

    private static void requireWorkbench(Map<String, Object> snapshot) {
        if (!Boolean.TRUE.equals(snapshot.get("workbenchAvailable"))) {
            throw new IllegalStateException("Eclipse Workbench is not running (headless "
                    + "runtime); active editor/selection context is unavailable");
        }
    }

    private static Map<String, Object> catalog(String name, String description,
                                              Map<String, Object> properties,
                                              List<String> required, boolean readOnly,
                                              boolean requiresWorkbench) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return tool(name, description, schema, readOnly, requiresWorkbench);
    }

    private static Map<String, Object> tool(String name, String description,
                                            Map<String, Object> inputSchema,
                                            boolean readOnly, boolean requiresWorkbench) {
        return tool(name, description, inputSchema, List.of(), readOnly,
                requiresWorkbench);
    }

    private static Map<String, Object> tool(String name, String description,
                                            Map<String, Object> inputSchema,
                                            List<String> required, boolean readOnly,
                                            boolean requiresWorkbench) {
        Map<String, Object> schema = new LinkedHashMap<>(inputSchema);
        schema.put("required", required);
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema);
        tool.put("readOnly", readOnly);
        tool.put("scope", requiresWorkbench ? "WORKBENCH" : "WORKSPACE");
        tool.put("requiresWorkbench", requiresWorkbench);
        tool.put("permissions", readOnly ? List.of("read:workspace")
                : List.of("read:workspace", "write:workspace", "execute:build"));
        tool.put("availability", "available");
        return tool;
    }

    private static Map<String, Object> schema(Map<String, Object> properties) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        return schema;
    }

    private static Map<String, Object> schema(Map<String, Object> properties,
                                              List<String> required) {
        Map<String, Object> schema = schema(properties);
        schema.put("required", required);
        return schema;
    }

    private static String require(Map<String, Object> args, String key) {
        String value = string(args, key, "");
        if (value.isBlank()) {
            throw new IllegalArgumentException("Argument '" + key + "' is required");
        }
        return value;
    }

    private static String string(Map<String, Object> args, String key, String fallback) {
        Object value = args.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static int integer(Map<String, Object> args, String key, int fallback) {
        Object value = args.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean bool(Map<String, Object> args, String key, boolean fallback) {
        Object value = args.get(key);
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            return Boolean.parseBoolean(text);
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }
}
