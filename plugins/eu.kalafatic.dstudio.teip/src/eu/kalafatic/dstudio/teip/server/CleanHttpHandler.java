package eu.kalafatic.dstudio.teip.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import eu.kalafatic.dstudio.core.clean.CleanExecutionResult;
import eu.kalafatic.dstudio.core.clean.CleanPreview;
import eu.kalafatic.dstudio.core.clean.CleanScope;
import eu.kalafatic.dstudio.core.clean.CleanupService;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Unified CLEAN HTTP surface: preview, explicit-confirm execute and manifest listing.
 * Uses the shared API auth, Jackson and CORS conventions of the other DStudio handlers.
 */
public class CleanHttpHandler implements HttpHandler {

    public static final String PATH = "/api/clean";
    private static final String OPERATION_ID_PATTERN =
            "[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}";

    private final CleanupService cleanupService;
    private final boolean devModeConfigured;
    private final ObjectMapper mapper = new ObjectMapper();

    public CleanHttpHandler(CleanupService cleanupService, boolean devModeConfigured) {
        this.cleanupService = cleanupService;
        this.devModeConfigured = devModeConfigured;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            ApiAuth.authenticate(exchange, devModeConfigured);
        } catch (ApiAuth.ApiAuthException e) {
            respond(exchange, 401, error("AUTHENTICATION_FAILED", e.getMessage()));
            return;
        }
        try {
            if (cleanupService == null) {
                respond(exchange, 503, error("UNAVAILABLE", "CLEAN service is not available"));
                return;
            }
            String method = exchange.getRequestMethod();
            String rest = exchange.getRequestURI().getPath().substring(PATH.length());
            if (rest.equals("/preview") && ("GET".equals(method) || "POST".equals(method))) {
                handlePreview(exchange, method);
                return;
            }
            if (rest.equals("/execute") && "POST".equals(method)) {
                handleExecute(exchange);
                return;
            }
            if (rest.equals("/manifests") && "GET".equals(method)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("application", "DSTUDIO");
                body.put("manifests", cleanupService.listManifests());
                respond(exchange, 200, body);
                return;
            }
            if (rest.startsWith("/manifests/") && "GET".equals(method)) {
                String operationId = URLDecoder.decode(
                        rest.substring("/manifests/".length()), StandardCharsets.UTF_8);
                if (!validOperationId(operationId)) {
                    respond(exchange, 400, error("VALIDATION_FAILED",
                            "Invalid CLEAN operation id"));
                    return;
                }
                Optional<Map<String, Object>> manifest =
                        cleanupService.findManifest(operationId);
                if (manifest.isEmpty()) {
                    respond(exchange, 404, error("NOT_FOUND",
                            "Unknown CLEAN manifest: " + operationId));
                    return;
                }
                respond(exchange, 200, manifest.get());
                return;
            }
            respond(exchange, 404, error("NOT_FOUND", "Unknown CLEAN route: " + rest));
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, error("VALIDATION_FAILED", e.getMessage()));
        } catch (IllegalStateException e) {
            respond(exchange, 409, error("CONFLICT", e.getMessage()));
        } catch (Exception e) {
            respond(exchange, 500, error("INTERNAL_ERROR", e.getClass().getSimpleName()
                    + ": " + e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void handlePreview(HttpExchange exchange, String method) throws IOException {
        CleanScope scope = CleanScope.GLOBAL;
        if ("POST".equals(method)) {
            JsonNode body = readBody(exchange);
            if (body.hasNonNull("scope")) {
                scope = CleanScope.parse(body.path("scope").asText(""));
            }
        } else {
            String queryScope = query(exchange, "scope");
            if (queryScope != null && !queryScope.isBlank()) {
                scope = CleanScope.parse(queryScope);
            }
        }
        CleanPreview preview = cleanupService.preview(scope);
        respond(exchange, 200, preview);
    }

    private void handleExecute(HttpExchange exchange) throws IOException {
        JsonNode body = readBody(exchange);
        String operationId = body.path("operationId").asText("");
        if (operationId.isBlank()) {
            respond(exchange, 400, error("VALIDATION_FAILED",
                    "operationId is required"));
            return;
        }
        if (!body.hasNonNull("scope")) {
            respond(exchange, 400, error("VALIDATION_FAILED", "scope is required"));
            return;
        }
        CleanScope scope = CleanScope.parse(body.path("scope").asText(""));
        JsonNode confirmNode = body.path("confirm");
        if (!confirmNode.isBoolean() || !confirmNode.asBoolean()) {
            respond(exchange, 400, error("CONFIRMATION_REQUIRED",
                    "CLEAN execution requires explicit confirm=true"));
            return;
        }
        boolean force = body.path("force").asBoolean(false)
                || body.path("forceDelete").asBoolean(false)
                || body.path("force_delete").asBoolean(false);
        CleanExecutionResult result = cleanupService.execute(operationId, scope, true, force);
        respond(exchange, 200, result);
    }

    private JsonNode readBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(bytes);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON request body: "
                    + e.getOriginalMessage());
        }
    }

    private static boolean validOperationId(String value) {
        return value != null && value.matches(OPERATION_ID_PATTERN) && !value.contains("..");
    }

    private static String query(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                return URLDecoder.decode(pair.substring(equals + 1),
                        StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] payload = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        CorsSupport.apply(exchange);
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private Map<String, Object> error(String code, String message) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("code", code);
        envelope.put("message", message == null ? "" : message);
        return envelope;
    }
}
