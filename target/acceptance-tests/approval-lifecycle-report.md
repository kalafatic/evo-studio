# Pre-Execution Approval Lifecycle

## 1. Design

Approval is integrated into the existing execution/session lifecycle; there is no second
lifecycle manager.

- EVO-Studio harness adapter runs delegated executions with `requireApproval=true`
  (configurable). It sends `blockedTools` in the EVO-Code session start request:
  `edit_file`, `write_file`, `shell`, `git_commit`, `java_rename`, `eclipse_apply_proposal`.
- EVO-Code's `ToolCallingAgentLoop` refuses blocked tools with a structured error and
  instructs the model to use `eclipse_propose_edit`. No source can be modified by the
  agent before approval.
- `eclipse_propose_edit` (read-only) reads the live editor document, computes a unified
  diff and stores a proposal with the exact document revision.
- The adapter detects pending proposals after the harness run and returns
  `HarnessExecutionResult.pendingApproval(...)`. EVO-Studio persists
  `WAITING_FOR_APPROVAL` (not `COMPLETED`).
- The user decides through the approval API/UI:
  `GET /api/eclipse/v1/approvals`, `POST /{id}/approve|reject|apply`.
- Approve validates the proposal is pending and the document revision is unchanged.
- Apply requires `APPROVED`, an unexpired proposal (24 h) and a matching revision; it
  writes through the open Eclipse document and refreshes diagnostics.

## 2. Proposal contents

id, path, reason, oldText/newText, unified diff, document revision, documentDirty,
editorOpen, risk classification (`REVERSIBLE_SOURCE_CHANGE`), status, createdAt,
expiresAt, approvedAt/rejectedAt/appliedAt.

## 3. State model

`PENDING → APPROVED → APPLIED`, `PENDING → REJECTED`, `PENDING/APPROVED → STALE`.
Outstanding approvals are never converted to COMPLETED and are never auto-applied after a
restart.

## 4. Verified lifecycle (live)

| Step | Observed | Status |
|---|---|---|
| Analysis with live selection | Agent used `eclipse_get_active_java_element`, `eclipse_get_source_context`, call hierarchy, diagnostics | PASS |
| No modification before approval | File SHA-256 before/after analysis identical | PASS |
| Proposal | `eclipse_propose_edit` created `prop-43405129…`, diff `for (int i = 0; i <= times; i++)` → `<` | PASS |
| Completion state | TEIP `WAITING_FOR_APPROVAL` in 124.2 s (not COMPLETED) | PASS |
| Approve | status `APPROVED`, file hash unchanged | PASS |
| Apply | status `APPLIED`, file changed, `errorCount=0` | PASS |
| Post-apply tests | 3 tests, 0 failures | PASS |
| Reject | status `REJECTED`; apply refused (`Proposal is not approved`) | PASS |
| Stale | document changed then approve → explicit stale error, status `STALE` | PASS |
| Persistence across restart | `PENDING` proposal survived EVO-Studio restart; after restart reject returned `REJECTED` | PASS |

Audit: `approval-audit.json`; flow log: `raw/approval-flow3.log`.

## 5. Gaps

- Approval is bound to the document revision and proposal, but **not yet bound to a
  specific TEIP execution ID**; applying a proposal does not automatically transition the
  original EVO-Studio execution to COMPLETED. The task remains `WAITING_FOR_APPROVAL` and a
  separate verification run (build/tests) provides the completion evidence. This is
  truthful but not a single-task completion.
- Approval is exercised through the HTTP surface, not the desktop review dialog; the RCP
  UI consumes the same registry/state.
- No pre-execution approval exists for **structural** operations such as
  `eclipse_rename_java_element`; it is blocked in approval mode, but there is no
  rename-specific proposal format.
- Risk classification is static (`REVERSIBLE_SOURCE_CHANGE`); no severity escalation for
  multi-file or destructive changes.
