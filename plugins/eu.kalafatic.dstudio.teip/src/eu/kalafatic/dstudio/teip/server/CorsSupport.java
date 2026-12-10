package eu.kalafatic.dstudio.teip.server;

import com.sun.net.httpserver.HttpExchange;

/**
 * Explicit CORS policy for the EVO-Studio HTTP surfaces. The Studio UI is served
 * same-origin; no wildcard is emitted by default. A separately hosted origin must be
 * listed in {@code dstudio.http.cors.origins}.
 */
public final class CorsSupport {

    public static final String PROPERTY = "dstudio.http.cors.origins";

    private CorsSupport() {
    }

    public static void apply(HttpExchange exchange) {
        if (exchange == null) {
            return;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) {
            return;
        }
        String configured = System.getProperty(PROPERTY, "");
        if (configured == null || configured.isBlank()) {
            return;
        }
        for (String candidate : configured.split(",")) {
            String value = candidate.trim();
            if ("*".equals(value) || value.equals(origin)) {
                exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                exchange.getResponseHeaders().add("Vary", "Origin");
                return;
            }
        }
    }
}
