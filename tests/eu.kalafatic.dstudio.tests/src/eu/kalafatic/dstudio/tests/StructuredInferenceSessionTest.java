package eu.kalafatic.dstudio.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.kalafatic.dstudio.core.event.DefaultEventBus;
import eu.kalafatic.dstudio.core.inference.DefaultInferenceEngineRegistry;
import eu.kalafatic.dstudio.core.inference.DefaultInferenceService;
import eu.kalafatic.dstudio.core.inference.InferenceAttachment;
import eu.kalafatic.dstudio.core.inference.InferenceComment;
import eu.kalafatic.dstudio.core.inference.InferenceEngineAdapter;
import eu.kalafatic.dstudio.core.inference.InferenceQuote;
import eu.kalafatic.dstudio.core.inference.InferenceService;
import eu.kalafatic.dstudio.core.inference.InferenceSession;
import eu.kalafatic.dstudio.core.inference.InferenceSessionMessage;
import eu.kalafatic.dstudio.core.inference.InferenceStructuredInput;
import eu.kalafatic.dstudio.core.inference.StructuredInputRenderer;
import eu.kalafatic.dstudio.infrastructure.persistence.SchemaMigrationService;
import eu.kalafatic.dstudio.infrastructure.persistence.SecretCodec;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteDatabaseManager;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteInferenceEngineStore;
import eu.kalafatic.dstudio.infrastructure.persistence.SqliteInferenceSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Structured inference input in EVO-Studio: multiple quotes/comments/attachments are
 * rendered into one model-facing turn and persisted with their associations.
 */
class StructuredInferenceSessionTest {

    @TempDir
    Path tempDir;

    private SqliteDatabaseManager databaseManager;
    private DefaultInferenceService service;
    private FakeInferenceEngineAdapter engine;

    @BeforeEach
    void setUp() {
        databaseManager = new SqliteDatabaseManager(tempDir.resolve("structured.db"));
        new SchemaMigrationService().migrate(databaseManager.connection());
        DefaultInferenceEngineRegistry registry = new DefaultInferenceEngineRegistry(
                new SqliteInferenceEngineStore(databaseManager.connection(),
                        new SecretCodec(tempDir)));
        engine = new FakeInferenceEngineAdapter("enr", "ENR");
        registry.registerEngine(engine);
        registry.selectDefaultEngine("enr");
        service = new DefaultInferenceService(registry,
                new SqliteInferenceSessionStore(databaseManager.connection()),
                new DefaultEventBus());
    }

    @AfterEach
    void tearDown() {
        databaseManager.close();
    }

    @Test
    void structuredTurnReachesEngineAndPersistsAssociations() {
        InferenceSession session = service.createSession("enr", "demo:1", null);
        InferenceAttachment attachment = new InferenceAttachment("a1", "Greeter.java",
                "text/x-java", 22, "sha256:x", "public class Greeter {}", "AVAILABLE",
                "", Instant.now());
        InferenceQuote quote = new InferenceQuote("q1", "The assumption is invalid.",
                "assistant", "m1", 4, 30, "before", "after", 0);
        InferenceComment first = new InferenceComment("c1", "Explain this section.",
                "q1", "m1", "The assumption is invalid.", 0);
        InferenceComment second = new InferenceComment("c2",
                "Check for a regression.", "", "m2", "old code", 1);
        InferenceStructuredInput input = new InferenceStructuredInput(
                "Review this implementation", List.of(attachment), List.of(quote),
                List.of(first, second));

        List<String> chunks = new ArrayList<>();
        service.streamStructuredMessage(session.id(), input, chunk -> {
            if (chunk.text() != null) {
                chunks.add(chunk.text());
            }
        });

        InferenceEngineAdapter.InferenceChatRequest request = engine.getLastRequest();
        String modelFacing = request.messages().stream().map(message -> message.content())
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(modelFacing.contains("USER REQUEST:"));
        assertTrue(modelFacing.contains("Review this implementation"));
        assertTrue(modelFacing.contains("QUOTED CONTEXT (1):"));
        assertTrue(modelFacing.contains("Quote ID: q1"));
        assertTrue(modelFacing.contains("The assumption is invalid."));
        assertTrue(modelFacing.contains("USER COMMENTS (2):"));
        assertTrue(modelFacing.contains("Comment ID: c1 (on quote q1)"));
        assertTrue(modelFacing.contains("Comment ID: c2"));
        assertTrue(modelFacing.contains("ATTACHMENTS (1):"));
        assertTrue(modelFacing.contains("public class Greeter {}"));

        List<InferenceSessionMessage> messages = service.getMessages(session.id());
        assertEquals(2, messages.size());
        InferenceSessionMessage user = messages.get(0);
        assertEquals("user", user.role());
        assertEquals(StructuredInputRenderer.render(input), user.content());
        assertTrue(user.metadataJson().contains("\"q1\""));
        assertTrue(user.metadataJson().contains("\"c1\""));
        assertTrue(user.metadataJson().contains("\"Greeter.java\""));
        assertFalse(user.metadataJson().contains("public class Greeter"));
        assertEquals("assistant", messages.get(1).role());
        assertTrue(chunks.size() > 0);
    }

    @Test
    void plainMessageStillHasEmptyMetadata() {
        InferenceSession session = service.createSession("enr", "demo:1", null);
        service.sendMessage(session.id(), "hello");
        InferenceSessionMessage user = service.getMessages(session.id()).get(0);
        assertEquals("hello", user.content());
        assertEquals("", user.metadataJson());
    }

    @Test
    void harnessJsonForwardsTextQuotesAndCommentsWithoutStudioAttachmentIds() {
        InferenceStructuredInput input = new InferenceStructuredInput("Fix the bug",
                List.of(new InferenceAttachment("a1", "Bug.java", "text/x-java", 10,
                        "sha256:x", "class Bug {}", "AVAILABLE", "", Instant.now())),
                List.of(new InferenceQuote("q1", "this line", "assistant", "m1",
                        1, 9, "", "", 0)),
                List.of(new InferenceComment("c1", "rewrite it", "q1", "m1",
                        "this line", 0)));

        String json = StructuredInputRenderer.harnessMetadataJson(input);
        assertTrue(json.contains("\"q1\""));
        assertTrue(json.contains("\"c1\""));
        assertTrue(json.contains("class Bug {}"),
                "attachment text must be carried in the harness text");
        assertFalse(json.contains("\"attachments\""),
                "Studio attachment ids must not be forwarded as DCode attachment refs");

        String harnessText = StructuredInputRenderer.renderForHarness(input);
        assertTrue(harnessText.contains("class Bug {}"));
        assertFalse(harnessText.contains("QUOTED CONTEXT"),
                "quote/comment sections are forwarded structurally, not flattened");
    }
}
