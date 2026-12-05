# Unsaved Editor Context, Revisions and Stale Detection

## 1. Implementation

**`EclipseDocumentService`** (new) reads the live editor document when the file is open
(`ITextEditor.getDocumentProvider().getDocument(...)`), including unsaved changes, and
falls back to disk only when no editor is open. Every read returns:

- absolute path;
- content;
- SHA-256 revision;
- dirty flag;
- editor-open flag;
- modification stamp.

Context snapshots expose the same freshness data:

```json
"activeEditor": {
  "dirty": true,
  "documentRevision": "f989fb0fe785…",
  "content": "…the actual editor text, including unsaved changes…"
},
"selection": {
  "documentRevision": "f989fb0fe785…",
  "hasUnsavedChanges": true,
  "editorRevision": -564157691
}
```

`content` is only embedded when the editor is dirty (bounded to 200k characters), so the
agent sees what the user sees without shipping a full clean file.

## 2. Safe modification

`eclipse_propose_edit` reads the live document and records the exact `documentRevision`
plus the unified diff. `eclipse_apply_proposal` (HTTP approve → apply) re-reads the
document, verifies the revision, and applies only when it still matches.

If the document changed, approval/apply fails with an explicit stale-context error and the
proposal becomes `STALE`. No blind overwrite is possible through this path.

The document write path uses the open `ITextEditor` document
(`document.set(updated)` + `doSave`) when the editor is open, then refreshes project
diagnostics. Otherwise it writes the workspace file.

## 3. Tests performed

| Test | Observation | Status |
|---|---|---|
| Dirty Java editor | Inserted text into the live editor; `dirty=true`; `content` contained the unsaved marker (offset 708) | PASS |
| Selected method with unsaved edit | Selection offset moved with the edit; Java element still resolved | PASS |
| Proposal from live document | `eclipse_propose_edit` found `UNSAVED-MARKER` that exists only in the editor, not on disk; proposal recorded `documentDirty=true` | PASS |
| Stale context | Modified the document after proposing; approve with the original revision → `Stale context: the document changed since the proposal`; proposal `STALE` | PASS |
| Saved document | Revision equals the on-disk SHA-256; `dirty=false` | PASS |
| Apply after approval | Source changed only after approve+apply; diagnostics `errorCount=0` | PASS |
| Post-apply tests | `Tests run: 3, Failures: 0` in `core` | PASS |

Raw evidence: `raw/approval-flow3.log`, `raw/post-apply-tests.json`.

## 4. Limitations

- Conflict detection compares content hashes; it does not merge concurrent edits. A
  conflict always requires a new proposal.
- If a file is modified on disk while an editor holds unsaved changes, the editor is
  authoritative; the proposal will report the editor revision.
- Project close/editor close during analysis invalidates the editor context; the next
  snapshot reports no active editor rather than stale content.
