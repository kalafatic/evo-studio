package eu.kalafatic.dstudio.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.kalafatic.dstudio.application.lifecycle.DStudioLifecycleCoordinator;
import eu.kalafatic.dstudio.application.lifecycle.DStudioLifecycleStage;
import eu.kalafatic.dstudio.core.inference.InferenceSession;
import eu.kalafatic.dstudio.core.model.Project;
import eu.kalafatic.dstudio.infrastructure.config.DStudioPaths;
import eu.kalafatic.dstudio.infrastructure.persistence.JsonSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** CLEAN HTTP API and post-clean coordinator restart/isolation checks. */
class CleanHttpAndLifecycleTest {

    @TempDir
    Path tempDir;

    private HttpResponse<String> send(HttpClient client, int port, String method,
            String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path));
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void cleanHttpPreviewConfirmManifestsAndRestartRecovery() throws Exception {
        DStudioPaths paths = new DStudioPaths(tempDir.resolve("dstudio-http-home"));
        Files.createDirectories(paths.getConfigurationDirectory());
        Files.writeString(paths.getPropertiesFile(), "teip.devMode=true\nteip.port=0\n");
        DStudioLifecycleCoordinator coordinator = new DStudioLifecycleCoordinator(paths);
        coordinator.advance(DStudioLifecycleStage.APPLICATION_READY);
        assertTrue(coordinator.getServer().isRunning());
        assertNotNull(coordinator.getCleanupService());
        int port = coordinator.getServer().getBoundPort();
        HttpClient client = HttpClient.newHttpClient();

        Path projectDir = tempDir.resolve("http-project");
        Files.createDirectories(projectDir.resolve(".git"));
        Files.writeString(projectDir.resolve(".git/config"), "[core]\n");
        Project project = coordinator.getProjectService().openProject(projectDir.toString());
        InferenceSession session = coordinator.getInferenceService()
                .createSession("enr", "test-model", "", "HTTP session");
        try (PreparedStatement ps = coordinator.getDatabaseManager().connection()
                .prepareStatement("INSERT INTO executions (id, harness_id, project_id, status, "
                        + "working_directory, created_at) VALUES ('http-exec', 'enr', ?, "
                        + "'COMPLETED', ?, '2026-01-01T00:00:00Z')")) {
            ps.setString(1, project.id());
            ps.setString(2, projectDir.toString());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = coordinator.getDatabaseManager().connection()
                .prepareStatement("INSERT INTO inference_messages (id, session_id, role, "
                        + "content, created_at) VALUES ('http-msg', ?, 'user', "
                        + "'HTTP SECRET CONTENT', '2026-01-01T00:00:00Z')")) {
            ps.setString(1, session.id());
            ps.executeUpdate();
        }

        HttpResponse<String> previewResponse = send(client, port, "GET",
                "/api/clean/preview?scope=GLOBAL", null);
        assertEquals(200, previewResponse.statusCode(), previewResponse.body());
        JsonNode preview = JsonSupport.MAPPER.readTree(previewResponse.body());
        assertEquals("DSTUDIO", preview.path("application").asText());
        assertEquals("GLOBAL", preview.path("scope").asText());
        assertEquals(10, preview.path("settingsRetention").asInt());
        assertFalse(preview.path("operationId").asText().isBlank());
        assertFalse(preview.path("planHash").asText().isBlank());
        String operationId = preview.path("operationId").asText();
        assertTrue(preview.path("categories").isArray());
        assertTrue(previewResponse.body().contains("\"category\":\"REPOSITORY_REGISTRATIONS\""));
        assertFalse(previewResponse.body().contains("HTTP SECRET CONTENT"));
        Path manifestFile = paths.getCleanupManifestFile(operationId);
        assertTrue(Files.isRegularFile(manifestFile));
        JsonNode previewManifest = JsonSupport.MAPPER.readTree(Files.readString(manifestFile));
        assertEquals("PREVIEW", previewManifest.path("status").asText());
        assertEquals(1, previewManifest.path("schemaVersion").asInt());
        assertEquals("DSTUDIO", previewManifest.path("application").asText());
        assertEquals(10, previewManifest.path("settingsRetention").asInt());
        assertTrue(previewManifest.path("entries").isArray());
        assertFalse(Files.readString(manifestFile).contains("HTTP SECRET CONTENT"));

        HttpResponse<String> postPreview = send(client, port, "POST",
                "/api/clean/preview", "{\"scope\":\"PROJECTS\"}");
        assertEquals(200, postPreview.statusCode(), postPreview.body());
        assertEquals("PROJECTS", JsonSupport.MAPPER.readTree(postPreview.body())
                .path("scope").asText());

        // Confirmation and manifest validation.
        assertEquals(400, send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"" + operationId + "\",\"scope\":\"GLOBAL\"}")
                .statusCode());
        assertEquals(400, send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"" + operationId + "\",\"scope\":\"GLOBAL\","
                        + "\"confirm\":false}").statusCode());
        assertEquals(409, send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"clean-missing\",\"scope\":\"GLOBAL\","
                        + "\"confirm\":true}").statusCode());
        assertEquals(400, send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"../escape\",\"scope\":\"GLOBAL\","
                        + "\"confirm\":true}").statusCode());
        assertEquals(409, send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"" + operationId + "\",\"scope\":\"PROJECTS\","
                        + "\"confirm\":true}").statusCode());

        HttpResponse<String> manifests = send(client, port, "GET",
                "/api/clean/manifests", null);
        assertEquals(200, manifests.statusCode());
        JsonNode manifestsJson = JsonSupport.MAPPER.readTree(manifests.body());
        assertEquals("DSTUDIO", manifestsJson.path("application").asText());
        assertTrue(manifestsJson.path("manifests").isArray());
        assertTrue(manifestsJson.path("manifests").size() >= 2);
        assertTrue(manifests.body().contains(operationId));
        HttpResponse<String> manifestGet = send(client, port, "GET",
                "/api/clean/manifests/" + operationId, null);
        assertEquals(200, manifestGet.statusCode());
        assertEquals("PREVIEW", JsonSupport.MAPPER.readTree(manifestGet.body())
                .path("status").asText());
        assertEquals(404, send(client, port, "GET",
                "/api/clean/manifests/clean-missing", null).statusCode());
        assertEquals(400, send(client, port, "GET",
                "/api/clean/manifests/bad!id", null).statusCode());

        HttpResponse<String> execute = send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"" + operationId + "\",\"scope\":\"GLOBAL\","
                        + "\"confirm\":true}");
        assertEquals(200, execute.statusCode(), execute.body());
        JsonNode executed = JsonSupport.MAPPER.readTree(execute.body());
        assertEquals("COMPLETED", executed.path("status").asText(), execute.body());
        assertEquals("DSTUDIO", executed.path("application").asText());
        assertEquals(operationId, executed.path("operationId").asText());
        assertEquals(manifestFile.toAbsolutePath().normalize().toString(),
                executed.path("manifestPath").asText());
        JsonNode finalManifest = JsonSupport.MAPPER.readTree(Files.readString(manifestFile));
        assertEquals("COMPLETED", finalManifest.path("status").asText());
        assertTrue(finalManifest.path("verification").path("passed").asBoolean());
        assertEquals(0, finalManifest.path("verification").path("remainingDeletes").asInt());
        assertTrue(coordinator.getProjectService().findProject(project.id()).isEmpty());
        assertTrue(coordinator.getInferenceService().getSession(session.id()).isEmpty());
        assertTrue(Files.isRegularFile(projectDir.resolve(".git/config")));

        HttpResponse<String> repeated = send(client, port, "POST", "/api/clean/execute",
                "{\"operationId\":\"" + operationId + "\",\"scope\":\"GLOBAL\","
                        + "\"confirm\":true}");
        assertEquals(200, repeated.statusCode());
        JsonNode repeatedJson = JsonSupport.MAPPER.readTree(repeated.body());
        assertEquals("COMPLETED", repeatedJson.path("status").asText());
        assertEquals(executed.path("items"), repeatedJson.path("items"));

        // Restart coordinator on the same isolated home.
        coordinator.advance(DStudioLifecycleStage.APPLICATION_TERMINATED);
        DStudioLifecycleCoordinator restarted = new DStudioLifecycleCoordinator(paths);
        restarted.advance(DStudioLifecycleStage.APPLICATION_READY);
        try {
            assertTrue(restarted.getServer().isRunning());
            assertNotNull(restarted.getCleanupService());
            int newPort = restarted.getServer().getBoundPort();
            HttpResponse<String> status = send(client, newPort, "GET", "/api/status", null);
            assertEquals(200, status.statusCode());
            JsonNode statusJson = JsonSupport.MAPPER.readTree(status.body());
            assertEquals("UP", statusJson.path("status").asText());
            assertEquals("DSTUDIO", statusJson.path("application").asText());
            HttpResponse<String> diagnostics = send(client, newPort, "GET",
                    "/api/diagnostics", null);
            assertEquals(200, diagnostics.statusCode());
            JsonNode diag = JsonSupport.MAPPER.readTree(diagnostics.body());
            assertTrue(diag.path("harnesses").isArray());
            assertTrue(diag.path("harnesses").size() >= 1);
            HttpResponse<String> engines = send(client, newPort, "GET",
                    "/api/inference/engines", null);
            assertEquals(200, engines.statusCode());
            JsonNode engineJson = JsonSupport.MAPPER.readTree(engines.body());
            assertTrue(engineJson.path("engines").isArray());
            assertTrue(engineJson.path("engines").size() >= 1);

            InferenceSession newSession = restarted.getInferenceService()
                    .createSession("enr", "test-model", "", "After clean");
            assertNotNull(newSession);
            assertTrue(restarted.getInferenceService().getSession(newSession.id()).isPresent());
            Path newProjectDir = tempDir.resolve("post-clean-project");
            Files.createDirectories(newProjectDir);
            Project newProject = restarted.getProjectService()
                    .openProject(newProjectDir.toString());
            assertNotNull(newProject);
            assertTrue(restarted.getProjectService().findProject(newProject.id()).isPresent());

            HttpResponse<String> afterRestartPreview = send(client, newPort, "GET",
                    "/api/clean/preview?scope=SETTINGS", null);
            assertEquals(200, afterRestartPreview.statusCode(),
                    afterRestartPreview.body());
        } finally {
            restarted.advance(DStudioLifecycleStage.APPLICATION_TERMINATED);
        }
    }
}
