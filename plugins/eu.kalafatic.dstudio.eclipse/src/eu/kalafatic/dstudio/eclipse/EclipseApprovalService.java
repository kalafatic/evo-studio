package eu.kalafatic.dstudio.eclipse;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Proposal and approval authority for source modifications. A proposal is computed from
 * the live editor document (or disk when no editor is open) and persisted; nothing is
 * written until an explicit approval of that exact proposal and content revision.
 *
 * <p>Approvals and proposals survive process restarts (JSON store under the EVO-Studio
 * configuration directory). A proposal whose document revision changed, or whose
 * validity expired, cannot be applied.</p>
 */
public final class EclipseApprovalService {

    private static final Duration VALIDITY = Duration.ofHours(24);

    private final EclipseDocumentService documents;
    private final EclipseWorkspaceService workspace;
    private final EclipseDiagnosticsService diagnostics;
    private final Path storeFile;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Map<String, Object>> proposals = new LinkedHashMap<>();

    public EclipseApprovalService(EclipseDocumentService documents,
                                  EclipseWorkspaceService workspace,
                                  EclipseDiagnosticsService diagnostics,
                                  Path configurationDirectory) {
        this.documents = documents;
        this.workspace = workspace;
        this.diagnostics = diagnostics;
        this.storeFile = configurationDirectory.resolve("eclipse-approvals.json");
        load();
    }

    /** Creates a reviewable proposal; never modifies source. */
    public synchronized Map<String, Object> propose(String path, String oldText,
                                                    String newText, String reason) {
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("oldText is required");
        }
        if (newText == null) {
            throw new IllegalArgumentException("newText is required");
        }
        path = resolvePath(path);
        EclipseDocumentService.Document document = documents.read(path);
        int index = document.content().indexOf(oldText);
        if (index < 0) {
            throw new IllegalArgumentException("The proposed oldText does not occur in the "
                    + "current document; refresh context and re-propose");
        }
        if (document.content().indexOf(oldText, index + oldText.length()) >= 0) {
            throw new IllegalArgumentException("The proposed oldText is ambiguous in the "
                    + "current document");
        }
        String id = "prop-" + UUID.randomUUID();
        Map<String, Object> proposal = new LinkedHashMap<>();
        proposal.put("id", id);
        proposal.put("path", Path.of(path).toAbsolutePath().normalize().toString());
        proposal.put("reason", reason == null ? "" : reason);
        proposal.put("oldText", oldText);
        proposal.put("newText", newText);
        proposal.put("diff", unifiedDiff(path, document.content(), oldText, newText));
        proposal.put("revision", document.revision());
        proposal.put("documentDirty", document.dirty());
        proposal.put("editorOpen", document.editorOpen());
        proposal.put("risk", "REVERSIBLE_SOURCE_CHANGE");
        proposal.put("status", "PENDING");
        proposal.put("createdAt", Instant.now().toString());
        proposal.put("expiresAt", Instant.now().plus(VALIDITY).toString());
        proposals.put(id, proposal);
        save();
        return publicView(proposal);
    }

    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> proposal : proposals.values()) {
            result.add(publicView(proposal));
        }
        return result;
    }

    public synchronized Optional<Map<String, Object>> get(String id) {
        return Optional.ofNullable(proposals.get(id)).map(this::publicView);
    }

    public synchronized Map<String, Object> approve(String id, String expectedRevision) {
        Map<String, Object> proposal = require(id);
        requirePending(proposal);
        verifyRevision(proposal, expectedRevision);
        proposal.put("status", "APPROVED");
        proposal.put("approvedAt", Instant.now().toString());
        save();
        return publicView(proposal);
    }

    public synchronized Map<String, Object> reject(String id) {
        Map<String, Object> proposal = require(id);
        proposal.put("status", "REJECTED");
        proposal.put("rejectedAt", Instant.now().toString());
        save();
        return publicView(proposal);
    }

    /**
     * Applies an approved proposal. Returns the applied document and refreshed
     * diagnostics. Throws when the proposal is not approved, expired or stale.
     */
    public synchronized Map<String, Object> apply(String id, String expectedRevision) {
        Map<String, Object> proposal = require(id);
        if (!"APPROVED".equals(proposal.get("status"))) {
            throw new IllegalStateException("Proposal is not approved (status "
                    + proposal.get("status") + ")");
        }
        Instant expires = Instant.parse(String.valueOf(proposal.get("expiresAt")));
        if (Instant.now().isAfter(expires)) {
            proposal.put("status", "STALE");
            save();
            throw new IllegalStateException("Approval expired; request a new proposal");
        }
        String revision = expectedRevision == null || expectedRevision.isBlank()
                ? String.valueOf(proposal.get("revision")) : expectedRevision;
        verifyRevision(proposal, revision);
        String path = String.valueOf(proposal.get("path"));
        EclipseDocumentService.Document updated = documents.replace(path,
                String.valueOf(proposal.get("oldText")),
                String.valueOf(proposal.get("newText")),
                String.valueOf(proposal.get("revision")));
        proposal.put("status", "APPLIED");
        proposal.put("appliedAt", Instant.now().toString());
        proposal.put("appliedRevision", updated.revision());
        save();
        Map<String, Object> result = publicView(proposal);
        String project = projectOf(path);
        if (project != null) {
            result.put("diagnostics", diagnostics.refresh(project));
        }
        result.put("documentRevision", updated.revision());
        return result;
    }

    /** Number of proposals still waiting for a decision (used for task state). */
    public synchronized int pendingCount() {
        int count = 0;
        for (Map<String, Object> proposal : proposals.values()) {
            if ("PENDING".equals(proposal.get("status"))) {
                count++;
            }
        }
        return count;
    }

    public synchronized int pendingCountSince(Instant since) {
        int count = 0;
        for (Map<String, Object> proposal : proposals.values()) {
            if (!"PENDING".equals(proposal.get("status"))) {
                continue;
            }
            Instant created = Instant.parse(String.valueOf(proposal.get("createdAt")));
            if (since == null || !created.isBefore(since)) {
                count++;
            }
        }
        return count;
    }

    private void verifyRevision(Map<String, Object> proposal, String expected) {
        String revision = expected == null || expected.isBlank()
                ? String.valueOf(proposal.get("revision")) : expected;
        EclipseDocumentService.Document current = documents.read(
                String.valueOf(proposal.get("path")));
        if (!current.revision().equals(revision)
                || !current.revision().equals(String.valueOf(proposal.get("revision")))) {
            proposal.put("status", "STALE");
            save();
            throw new IllegalStateException("Stale context: the document changed since the "
                    + "proposal; request a new proposal");
        }
    }

    private void requirePending(Map<String, Object> proposal) {
        if (!"PENDING".equals(proposal.get("status"))) {
            throw new IllegalStateException("Proposal is not pending (status "
                    + proposal.get("status") + ")");
        }
    }

    private Map<String, Object> require(String id) {
        Map<String, Object> proposal = proposals.get(id);
        if (proposal == null) {
            throw new IllegalArgumentException("Unknown proposal: " + id);
        }
        return proposal;
    }

    private Map<String, Object> publicView(Map<String, Object> proposal) {
        return new LinkedHashMap<>(proposal);
    }

    /** Resolves a workspace-relative path against the live workspace projects. */
    private String resolvePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Path candidate = Path.of(path);
        if (candidate.isAbsolute()) {
            return candidate.normalize().toString();
        }
        for (var project : workspace.listProjects()) {
            if (project.location() == null || project.location().isBlank()) {
                continue;
            }
            Path resolved = Path.of(project.location()).resolve(candidate).normalize();
            if (Files.isRegularFile(resolved)) {
                return resolved.toString();
            }
        }
        return candidate.toAbsolutePath().normalize().toString();
    }

    private String projectOf(String path) {
        return workspace.javaProjectForPath(path)
                .map(project -> project.getProject().getName()).orElse(null);
    }

    private String unifiedDiff(String path, String content, String oldText,
                               String newText) {
        int index = content.indexOf(oldText);
        int line = 1;
        for (int i = 0; i < index; i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        int oldLines = countLines(oldText);
        int newLines = countLines(newText);
        StringBuilder diff = new StringBuilder();
        diff.append("--- a/").append(path).append('\n');
        diff.append("+++ b/").append(path).append('\n');
        diff.append("@@ -").append(line).append(',').append(oldLines)
                .append(" +").append(line).append(',').append(newLines).append(" @@\n");
        for (String oldLine : oldText.split("\n", -1)) {
            diff.append('-').append(oldLine).append('\n');
        }
        for (String newLine : newText.split("\n", -1)) {
            diff.append('+').append(newLine).append('\n');
        }
        return diff.toString();
    }

    private static int countLines(String text) {
        return text.split("\n", -1).length;
    }

    private synchronized void save() {
        try {
            Files.createDirectories(storeFile.getParent());
            Path temp = storeFile.resolveSibling(storeFile.getFileName() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(),
                    new ArrayList<>(proposals.values()));
            Files.move(temp, storeFile, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot persist approvals: " + e.getMessage(), e);
        }
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode loaded = mapper.readTree(
                    storeFile.toFile());
            if (loaded != null && loaded.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode node : loaded) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> proposal = mapper.convertValue(node, Map.class);
                    Object id = proposal.get("id");
                    if (id != null) {
                        proposals.put(String.valueOf(id), new LinkedHashMap<>(proposal));
                    }
                }
            }
        } catch (Exception e) {
            // Corrupt store: start empty rather than inventing approvals.
        }
    }
}
