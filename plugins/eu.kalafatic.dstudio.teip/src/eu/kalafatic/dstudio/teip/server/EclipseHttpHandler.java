package eu.kalafatic.dstudio.teip.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import eu.kalafatic.dstudio.eclipse.EclipseToolService;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HTTP surface of the EVO-Studio Eclipse integration:
 *
 * <ul>
 *   <li>{@code GET  /api/eclipse/v1/context} — live workspace + Workbench snapshot</li>
 *   <li>{@code GET  /api/eclipse/v1/tools} — discoverable Eclipse tool catalog</li>
 *   <li>{@code POST /api/eclipse/v1/tools/{name}} — execute one Eclipse tool</li>
 *   <li>{@code GET  /api/eclipse/v1/health} — integration availability</li>
 * </ul>
 *
 * Loopback clients are trusted exactly like the other management APIs; remote clients use
 * the shared bearer token.
 */
public final class EclipseHttpHandler implements HttpHandler {

    public static final String PATH = "/api/eclipse";

    private final EclipseToolService service;
    private final boolean devModeConfigured;
    private final ObjectMapper mapper = new ObjectMapper();

    public EclipseHttpHandler(EclipseToolService service, boolean devModeConfigured) {
        this.service = service;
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
        if (service == null) {
            respond(exchange, 503, error("UNAVAILABLE",
                    "Eclipse integration is not available in this runtime"));
            return;
        }
        String path = exchange.getRequestURI().getPath().substring(PATH.length());
        String method = exchange.getRequestMethod();
        try {
            if (path.equals("/v1/health") && "GET".equals(method)) {
                respond(exchange, 200, Map.of("status", "UP", "application", "DSTUDIO",
                        "component", "eclipse", "toolCount", service.tools().size()));
                return;
            }
            if (path.equals("/v1/context") && "GET".equals(method)) {
                respond(exchange, 200, service.contextSnapshot());
                return;
            }
            if (path.equals("/v1/approvals") && "GET".equals(method)) {
                respond(exchange, 200, Map.of("proposals",
                        service.approvalService().list()));
                return;
            }
            if (path.startsWith("/v1/approvals/")) {
                String rest = path.substring("/v1/approvals/".length());
                String[] parts = rest.split("/");
                String id = parts[0];
                if (parts.length == 1 && "GET".equals(method)) {
                    respond(exchange, 200, service.approvalService().get(id)
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Unknown proposal: " + id)));
                    return;
                }
                if (parts.length == 2 && "POST".equals(method)) {
                    Map<String, Object> body = readArguments(exchange);
                    String revision = String.valueOf(body.getOrDefault("revision", ""));
                    switch (parts[1]) {
                        case "approve" -> respond(exchange, 200,
                                service.approvalService().approve(id, revision));
                        case "reject" -> respond(exchange, 200,
                                service.approvalService().reject(id));
                        case "apply" -> respond(exchange, 200,
                                service.approvalService().apply(id, revision));
                        default -> respond(exchange, 404,
                                error("NOT_FOUND", "Unknown approval action"));
                    }
                    return;
                }
            }
            if (path.equals("/v1/tools") && "GET".equals(method)) {
                respond(exchange, 200, Map.of("tools", service.tools()));
                return;
            }
            if (path.startsWith("/v1/tools/") && "POST".equals(method)) {
                String toolName = path.substring("/v1/tools/".length());
                Map<String, Object> arguments = readArguments(exchange);
                respond(exchange, 200, service.execute(toolName, arguments));
                return;
            }
            respond(exchange, 404, error("NOT_FOUND", "Unknown Eclipse route: " + path));
        } catch (Exception e) {
            respond(exchange, 500, error("INTERNAL_ERROR",
                    e.getClass().getSimpleName() + ": " + e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private Map<String, Object> readArguments(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (body.length == 0) {
            return Map.of();
        }
        return mapper.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() {
        });
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] payload = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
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
