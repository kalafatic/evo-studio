package eu.kalafatic.dstudio.harness.dcode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.dstudio.core.harness.HarnessAdapter;
import eu.kalafatic.dstudio.core.harness.HarnessCapabilityDescriptor;
import eu.kalafatic.dstudio.core.harness.HarnessConnectionTestResult;
import eu.kalafatic.dstudio.core.harness.HarnessExecutionRequest;
import eu.kalafatic.dstudio.core.harness.HarnessExecutionResult;
import eu.kalafatic.dstudio.core.harness.HarnessExecutionSink;
import eu.kalafatic.dstudio.core.model.ExecutionEventType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * EVO-Code coding-harness adapter for EVO-Studio (Phase 6, WP-6.7). Delegates executions to
 * the native EVO-Code harness through its stable /api/v1 surface (FHC 1.0 wire mapping).
 * EVO-Code owns agent execution and its harness-specific state; EVO-Studio owns executions,
 * review and persistence. EVO-Code never commits in delegated mode — sessions with changes
 * end in WAITING_FOR_APPROVAL and the diff is collected for EVO-Studio review.
 */
public class DCodeHarnessAdapter implements HarnessAdapter {

    public static final String HARNESS_ID = "dcode";
    public static final String HARNESS_NAME = "EVO-Code";
    public static final String HARNESS_TYPE = "DCODE";

    public static final String CONFIG_ENDPOINT = "endpoint";
    public static final String CONFIG_AUTH_TOKEN = "authToken";
    public static final String CONFIG_PROVIDER_ID = "providerId";
    public static final String CONFIG_MODEL = "model";
    public static final String CONFIG_TIMEOUT_SECONDS = "timeoutSeconds";
    /** When true, mutating tools are blocked and the agent must propose an edit. */
    public static final String CONFIG_REQUIRE_APPROVAL = "requireApproval";

    /**
     * Reserved execution-parameter key carrying a structured turn (JSON matching the
     * EVO-Code contract: {@code text}/{@code quotes}/{@code comments}). When present the
     * adapter forwards the structure instead of a flattened {@code task}.
     */
    public static final String PARAM_STRUCTURED_INPUT = "dcode.structured";

    /**
     * Authoritative live Eclipse IDE context snapshot collected by EVO-Studio. It is
     * prepended to the task so the shared harness reasons over the real Workbench state
     * instead of guessing file paths.
     */
    public static final String PARAM_ECLIPSE_CONTEXT = "eclipse.context";

    /**
     * Family port convention: EVO-Code owns the 48xxx block (48080 default); it
     * must never point at EVO-Studio's own TEIP port (58xxx block, 58080 primary).
     */
    public static final String DEFAULT_ENDPOINT = "http://localhost:48080"; // EVO-Code owns 48xxx (48080)

    private final Map<String, String> config = new ConcurrentHashMap<>();
    private volatile java.util.function.Supplier<Integer> pendingApprovals = () -> 0;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    public DCodeHarnessAdapter() {
        config.put(CONFIG_ENDPOINT, DEFAULT_ENDPOINT);
        config.put(CONFIG_AUTH_TOKEN, "");
        config.put(CONFIG_PROVIDER_ID, "");
        config.put(CONFIG_MODEL, "");
        config.put(CONFIG_TIMEOUT_SECONDS, "1800");
        config.put(CONFIG_REQUIRE_APPROVAL, "false");
    }

    /** Number of proposals waiting for a decision (wired to the Eclipse approval store). */
    public void setPendingApprovalsSupplier(
            java.util.function.Supplier<Integer> supplier) {
        this.pendingApprovals = supplier == null ? () -> 0 : supplier;
    }

    private boolean approvalRequired() {
        return "true".equalsIgnoreCase(config.getOrDefault(CONFIG_REQUIRE_APPROVAL, "false"));
    }

    @Override
    public String getHarnessId() {
        return HARNESS_ID;
    }

    @Override
    public String getHarnessName() {
        return HARNESS_NAME;
    }

    @Override
    public String getHarnessType() {
        return HARNESS_TYPE;
    }

    @Override
    public List<String> getCapabilities() {
        return List.of("CODE_IMPLEMENTATION", "CODE_ANALYSIS");
    }

    @Override
    public HarnessCapabilityDescriptor getCapabilityDescriptor() {
        List<HarnessCapabilityDescriptor.ModelDescriptor> models = new ArrayList<>();
        String model = config.getOrDefault(CONFIG_MODEL, "");
        if (!model.isBlank()) {
            models.add(new HarnessCapabilityDescriptor.ModelDescriptor(model, model,
                    "EVO-Code", true, 0, true));
        }
        return new HarnessCapabilityDescriptor(HARNESS_ID, HARNESS_NAME, HARNESS_TYPE,
                List.of("CODE_IMPLEMENTATION", "CODE_ANALYSIS"),
                List.of("DEFAULT"), models, List.of("default"),
                Map.of("asyncExecution", true, "eventStreaming", true, "cancellation", true),
                List.of("DCODE_NATIVE"));
    }

    @Override
    public boolean isAvailable() {
        return testConnection().success();
    }

    @Override
    public HarnessConnectionTestResult testConnection() {
        try {
            HttpResponse<String> response = send("GET", "/health", null);
            if (response.statusCode() == 200) {
                return HarnessConnectionTestResult.ok("EVO-Code harness available at "
                        + endpoint());
            }
            return HarnessConnectionTestResult.error("EVO-Code at " + endpoint()
                    + " returned HTTP " + response.statusCode());
        } catch (Exception e) {
            return HarnessConnectionTestResult.error("EVO-Code harness unreachable at "
                    + endpoint() + ": " + e.getMessage());
        }
    }

    /**
     * EVO-Studio inference-engine ids are not EVO-Code runtime ids. Map the known family
     * names explicitly so an execution can select the ENR OpenAI-compatible proxy or the
     * direct Ollama runtime without weakening provider validation. Unknown ids are
     * rejected by returning an empty string.
     */
    @Override
    public String resolveProviderId(String requestedProviderId) {
        if (requestedProviderId == null || requestedProviderId.isBlank()) {
            return "";
        }
        return switch (requestedProviderId) {
            case "enr", "enr-native" -> "enr";
            case "enr-ollama" -> "enr-ollama";
            case "enr-openai" -> "enr-openai";
            case "ollama" -> "ollama";
            // EVO-Studio's OpenAI-compatible engine is backed by ENR's /v1 gateway.
            case "openai" -> "enr-openai";
            default -> "";
        };
    }

    @Override
    public void updateConfiguration(Map<String, String> configuration) {
        if (configuration != null) {
            config.putAll(configuration);
        }
    }

    @Override
    public Map<String, String> getConnectionConfiguration() {
        Map<String, String> result = new LinkedHashMap<>(config);
        if (result.containsKey(CONFIG_AUTH_TOKEN)
                && !result.get(CONFIG_AUTH_TOKEN).isBlank()) {
            result.put(CONFIG_AUTH_TOKEN, "****** (configured)");
        }
        return result;
    }

    private String endpoint() {
        return config.getOrDefault(CONFIG_ENDPOINT, DEFAULT_ENDPOINT);
    }

    private Duration timeout() {
        try {
            return Duration.ofSeconds(Long.parseLong(
                    config.getOrDefault(CONFIG_TIMEOUT_SECONDS, "1800")));
        } catch (NumberFormatException e) {
            return Duration.ofSeconds(1800);
        }
    }

    @Override
    public HarnessExecutionResult execute(HarnessExecutionRequest request,
            HarnessExecutionSink sink) {
        if (request.workingDirectory() == null
                || !java.nio.file.Files.isDirectory(request.workingDirectory())) {
            return HarnessExecutionResult.error(-1,
                    "EVO-Code working directory does not exist: "
                            + request.workingDirectory());
        }
        Duration effectiveTimeout = timeout();
        if (request.timeout() != null) {
            effectiveTimeout = Duration.ofMillis(Math.min(request.timeout().toMillis(),
                    effectiveTimeout.toMillis()));
        }
        sink.emit(ExecutionEventType.EXECUTION_STARTED,
                "EVO-Code execution started in " + request.workingDirectory());
        String sessionId = null;
        try {
            String workspaceId = createWorkspace(
                    "dstudio-" + sanitize(request.taskId()),
                    request.workingDirectory().toAbsolutePath().toString());
            addRepository(workspaceId, request.workingDirectory().getFileName().toString(),
                    request.workingDirectory().toAbsolutePath().toString());
            String model = request.model() != null && !request.model().isBlank()
                    ? request.model() : config.getOrDefault(CONFIG_MODEL, "");
            String requestedProvider = request.providerId() == null
                    || request.providerId().isBlank()
                            ? config.getOrDefault(CONFIG_PROVIDER_ID, "")
                            : request.providerId();
            String providerId = resolveProviderId(requestedProvider);
            if (!requestedProvider.isBlank() && providerId.isBlank()) {
                return HarnessExecutionResult.error(-1,
                        "EVO-Code cannot map provider '" + requestedProvider
                                + "' to a runtime");
            }
            sessionId = createSession("EVO-Studio execution " + sanitize(request.taskId()),
                    workspaceId, providerId, model);
            String effectivePrompt = request.prompt() != null && !request.prompt().isBlank()
                    ? request.prompt() : request.instruction();
            String eclipseContext = request.executionParameters()
                    .getOrDefault(PARAM_ECLIPSE_CONTEXT, "");
            if (eclipseContext != null && !eclipseContext.isBlank()) {
                String bounded = eclipseContext.length() > 8000
                        ? eclipseContext.substring(0, 8000) + "…(truncated)" : eclipseContext;
                effectivePrompt = "Eclipse IDE context (live snapshot captured by "
                        + "EVO-Studio; authoritative for the active project, editor and "
                        + "selection. Use the eclipse_* tools for a fresh snapshot before "
                        + "modifying source):\n" + bounded + "\n\nTask: " + effectivePrompt;
            }
            String structured = request.executionParameters()
                    .getOrDefault(PARAM_STRUCTURED_INPUT, "");
            List<String> blocked = approvalRequired()
                    ? List.of("edit_file", "write_file", "shell", "git_commit",
                            "java_rename", "eclipse_apply_proposal")
                    : List.of();
            if (approvalRequired()) {
                effectivePrompt = "APPROVAL POLICY (mandatory): do not modify, rename or "
                        + "write any source file, and do not run shell commands that "
                        + "could modify files. Analyze using read-only tools, then call "
                        + "eclipse_propose_edit with path, oldText, newText and a reason "
                        + "to produce a reviewable proposal. End with a final message. "
                        + "The user must approve before any change is applied.\n\n"
                        + effectivePrompt;
            }
            startSession(sessionId, effectivePrompt, structured, blocked);
            sink.emit(ExecutionEventType.EXECUTION_LOG,
                    "EVO-Code session " + sessionId + " submitted");

            long deadline = System.currentTimeMillis() + effectiveTimeout.toMillis();
            int loggedMessages = 0;
            int loggedToolCalls = 0;
            while (true) {
                if (request.cancellationSupplier().getAsBoolean()) {
                    cancelSession(sessionId);
                    sink.emit(ExecutionEventType.EXECUTION_CANCELLED,
                            "EVO-Code execution cancelled");
                    return HarnessExecutionResult.cancelled("EVO-Code execution cancelled");
                }
                if (System.currentTimeMillis() > deadline) {
                    cancelSession(sessionId);
                    sink.emit(ExecutionEventType.EXECUTION_LOG, "EVO-Code execution timed out");
                    return HarnessExecutionResult.timedOut("EVO-Code execution timed out");
                }
                List<String> messages = messages(sessionId);
                for (int i = loggedMessages; i < messages.size(); i++) {
                    sink.log("[EVO-Code] " + messages.get(i));
                }
                loggedMessages = messages.size();

                // Structured tool events: EVO-Code records every tool call through its
                // single ToolEngine; forward new calls so EVO-Studio can display tool
                // execution instead of only free-form log lines.
                List<JsonNode> toolCalls = toolCalls(sessionId);
                for (int i = loggedToolCalls; i < toolCalls.size(); i++) {
                    JsonNode call = toolCalls.get(i);
                    String toolName = call.path("toolName").asText("");
                    String callState = call.path("state").asText("");
                    String error = call.path("errorMessage").asText("");
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("tool", toolName);
                    data.put("state", callState);
                    if (!error.isBlank()) {
                        data.put("error", error);
                    }
                    sink.emit(ExecutionEventType.TOOL_INVOKED,
                            toolName + " " + callState, data);
                }
                loggedToolCalls = toolCalls.size();

                String state = sessionState(sessionId);
                switch (state) {
                    case "WAITING_FOR_APPROVAL" -> {
                        ChangeResult changes = changes(sessionId);
                        String summary = lastMessage(messages);
                        summary = summary.isBlank()
                                ? "Execution finished with changes pending review"
                                : summary + " (changes pending review)";
                        sink.progress(1.0, "awaiting approval");
                        sink.emit(ExecutionEventType.EXECUTION_AWAITING_APPROVAL, summary,
                                Map.of("modifiedFiles", changes.files()));
                        return HarnessExecutionResult.pendingApproval(
                                "EVO-Code execution awaiting approval: " + summary,
                                changes.files(), changes.diff());
                    }
                    case "COMPLETED" -> {
                        ChangeResult changes = changes(sessionId);
                        String summary = lastMessage(messages);
                        if (approvalRequired() && pendingApprovals.get() > 0) {
                            // Analysis finished, but a protected modification is awaiting
                            // authorization. This is not a completion.
                            sink.progress(1.0, "awaiting approval");
                            sink.emit(ExecutionEventType.EXECUTION_AWAITING_APPROVAL,
                                    "Proposal awaiting approval", Map.of());
                            return HarnessExecutionResult.pendingApproval(
                                    "Proposal awaiting approval: " + summary,
                                    changes.files(), changes.diff());
                        }
                        sink.progress(1.0, "completed");
                        sink.emit(ExecutionEventType.EXECUTION_COMPLETED, summary,
                                Map.of("modifiedFiles", changes.files()));
                        return HarnessExecutionResult.ok(
                                "EVO-Code execution completed: " + summary, changes.files(),
                                changes.diff());
                    }
                    case "FAILED" -> {
                        sink.emit(ExecutionEventType.EXECUTION_FAILED,
                                "EVO-Code execution failed");
                        return HarnessExecutionResult.error(-1,
                                "EVO-Code execution failed: " + lastMessage(messages));
                    }
                    case "CANCELLED" -> {
                        return HarnessExecutionResult.cancelled(
                                "EVO-Code execution was cancelled");
                    }
                    default -> Thread.sleep(2000);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HarnessExecutionResult.cancelled("EVO-Code execution interrupted");
        } catch (Exception e) {
            sink.emit(ExecutionEventType.EXECUTION_FAILED, "EVO-Code execution failed: "
                    + e.getMessage());
            return HarnessExecutionResult.error(-1, "EVO-Code execution failed: "
                    + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Wire operations
    // ------------------------------------------------------------------

    private String createWorkspace(String name, String rootPath) throws Exception {
        String body = mapper.writeValueAsString(Map.of("name", name, "rootPath", rootPath));
        JsonNode node = requireJson(sendWithRetry("POST", "/api/v1/workspaces", body),
                200, "workspace creation");
        return node.path("id").asText("");
    }

    private void addRepository(String workspaceId, String name, String localPath)
            throws Exception {
        String body = mapper.writeValueAsString(Map.of("name", name,
                "localPath", localPath, "accessPolicy", "READ_WRITE"));
        requireJson(sendWithRetry("POST", "/api/v1/workspaces/" + workspaceId
                + "/repositories", body), 200, "repository registration");
    }

    /**
     * EVO-Code persists workspace and repository rows in two immediately consecutive
     * SQLite write transactions. The second write can lose the WAL writer race and fail
     * with "Database transaction failed" when a client registers a repository right after
     * creating the workspace (observed live: HTTP 400 within milliseconds of the create).
     * Registration is idempotent for a new workspace, so retry the transient lock briefly
     * instead of failing the whole execution. Genuine validation errors are returned
     * unchanged on the first attempt.
     */
    private HttpResponse<String> sendWithRetry(String method, String path, String body)
            throws Exception {
        HttpResponse<String> response = send(method, path, body);
        for (int attempt = 1; attempt <= 4 && isTransientDatabaseFailure(response);
                attempt++) {
            Thread.sleep(150L * attempt);
            response = send(method, path, body);
        }
        return response;
    }

    private static boolean isTransientDatabaseFailure(HttpResponse<String> response) {
        if (response == null) {
            return false;
        }
        int status = response.statusCode();
        if (status != 400 && status != 409 && status != 500 && status != 503) {
            return false;
        }
        String body = response.body();
        return body != null && (body.contains("Database transaction failed")
                || body.contains("database is locked")
                || body.contains("SQLITE_BUSY"));
    }

    private String createSession(String title, String workspaceId, String providerId,
            String model) throws Exception {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("workspaceId", workspaceId);
        if (providerId != null && !providerId.isBlank()) {
            payload.put("providerId", providerId);
        }
        if (model != null && !model.isBlank()) {
            payload.put("modelId", model);
        }
        JsonNode node = requireJson(send("POST", "/api/v1/sessions",
                mapper.writeValueAsString(payload)), 200, "session creation");
        return node.path("id").asText("");
    }

    private void startSession(String sessionId, String task, String structuredJson,
                              List<String> blockedTools)
            throws Exception {
        String body;
        if (structuredJson == null || structuredJson.isBlank()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("task", task);
            if (blockedTools != null && !blockedTools.isEmpty()) {
                payload.put("blockedTools", blockedTools);
            }
            body = mapper.writeValueAsString(payload);
        } else {
            JsonNode structured = mapper.readTree(structuredJson);
            com.fasterxml.jackson.databind.node.ObjectNode node = mapper.createObjectNode();
            node.put("text", structured.has("text")
                    ? structured.path("text").asText(task) : task);
            if (structured.path("quotes").isArray()) {
                node.set("quotes", structured.path("quotes"));
            }
            if (structured.path("comments").isArray()) {
                node.set("comments", structured.path("comments"));
            }
            if (blockedTools != null && !blockedTools.isEmpty()) {
                node.set("blockedTools", mapper.valueToTree(blockedTools));
            }
            // Studio attachment ids are not EVO-Code attachment ids; attachment content is
            // carried in the rendered prompt text, so it is deliberately not forwarded here.
            body = mapper.writeValueAsString(node);
        }
        requireJson(send("POST", "/api/v1/sessions/" + sessionId + "/start", body), 200,
                "execution submission");
    }

    private void cancelSession(String sessionId) {
        try {
            send("POST", "/api/v1/sessions/" + sessionId + "/cancel", "{}");
        } catch (Exception ignored) {
        }
    }

    private List<JsonNode> toolCalls(String sessionId) throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/sessions/" + sessionId
                + "/toolcalls", null);
        if (response.statusCode() != 200) {
            return List.of();
        }
        List<JsonNode> calls = new ArrayList<>();
        for (JsonNode call : mapper.readTree(response.body())) {
            calls.add(call);
        }
        return calls;
    }

    private String sessionState(String sessionId) throws Exception {
        JsonNode node = requireJson(send("GET", "/api/v1/sessions/" + sessionId, null),
                200, "session lookup");
        return node.path("state").asText("");
    }

    private List<String> messages(String sessionId) throws Exception {
        JsonNode node = requireJson(send("GET", "/api/v1/sessions/" + sessionId
                + "/messages", null), 200, "message lookup");
        List<String> contents = new ArrayList<>();
        for (JsonNode message : node) {
            String content = message.path("content").asText("");
            if (!content.isBlank()) {
                contents.add(content);
            }
        }
        return contents;
    }

    private ChangeResult changes(String sessionId) throws Exception {
        JsonNode node = requireJson(send("GET", "/api/v1/sessions/" + sessionId
                + "/changes", null), 200, "change lookup");
        List<String> files = new ArrayList<>();
        StringBuilder diff = new StringBuilder();
        for (JsonNode repository : node.path("repositories")) {
            for (JsonNode file : repository.path("changedFiles")) {
                String path = file.asText("");
                if (!isBuildArtifact(path)) {
                    files.add(path);
                }
            }
            String repositoryDiff = repository.path("diff").asText("");
            if (!repositoryDiff.isBlank()) {
                if (diff.length() > 0) {
                    diff.append('\n');
                }
                diff.append(repositoryDiff);
            }
        }
        return new ChangeResult(files, diff.toString());
    }

    private record ChangeResult(List<String> files, String diff) {
    }

    private static boolean isBuildArtifact(String path) {
        if (path == null || path.isBlank()) {
            return true;
        }
        String normalized = path.replace('\\', '/');
        return normalized.startsWith("target/") || normalized.contains("/target/")
                || normalized.endsWith(".class") || normalized.endsWith(".lst")
                || normalized.endsWith(".jar") || normalized.endsWith(".classpath")
                || normalized.startsWith(".settings/");
    }

    private JsonNode requireJson(HttpResponse<String> response, int expected,
            String operation) throws Exception {
        if (response.statusCode() != expected) {
            throw new IllegalStateException("EVO-Code " + operation + " failed: HTTP "
                    + response.statusCode() + " " + response.body());
        }
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> send(String method, String path, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint() + path))
                .header("Content-Type", "application/json")
                .timeout(timeout());
        String token = config.getOrDefault(CONFIG_AUTH_TOKEN, "");
        if (!token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String lastMessage(List<String> messages) {
        String content = "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            content = messages.get(i);
            if (!content.isBlank()) {
                return content;
            }
        }
        return content;
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "task";
        }
        return value.replaceAll("[^a-zA-Z0-9._-]", "-");
    }
}
