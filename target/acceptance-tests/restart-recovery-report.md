# Restart and Recovery Behaviour

## 1. Verified scenarios

| Scenario | Observed | Status |
|---|---|---|
| Pending approval survives EVO-Studio restart | Proposals are persisted at `~/.dstudio` (configured dir) in `eclipse-approvals.json`; after restart a `PENDING` proposal was listed and could be rejected | PASS |
| Applied/stale/rejected states survive restart | Audit after restart: APPLIED, STALE, REJECTED, PENDING entries preserved with timestamps | PASS |
| Outstanding approval not auto-applied after restart | No source write occurred on restart; only an explicit `apply` performs it | PASS |
| Open execution at restart | EVO-Studio reconciles open executions to `FAILED` ("EVO-Studio restarted; execution cannot be resumed"); runtime status before restart was `WAITING_FOR_APPROVAL` | PASS (safe fail) |
| Stale proposal apply | Changed document then approve/apply → explicit stale-context error; status `STALE` | PASS |
| Rejected proposal apply | Apply refused (`Proposal is not approved (status REJECTED)`) | PASS |
| Cancellation | Inference cancel stops at 3.086 s; harness cancellation path present | PASS |
| Evaluator unavailable | Deterministic build/test verification; explicit provenance | PASS |
| Editor/project close | Snapshot reports no active editor / project state instead of stale values | PASS (code path) |
| Build/test failure after modification | Not injected in this phase; the existing deterministic verifier marks FAILED for failed results (unit tests) | NOT_TESTED (live) |

## 2. Resume policy

- Execution state that cannot be reconstructed (agent loop, pending tool) is **not**
  resumed; EVO-Studio marks it FAILED explicitly.
- Approval proposals are reconstructed independently of executions; a pending proposal
  survives but its execution does not. Applying it after restart is possible only through
  an explicit user decision and revision validation.
- No approval is executed automatically after restart.

## 3. Persistence locations

- EVO-Studio tasks/sessions: SQLite (`dstudio.db`).
- Proposals/approvals: `eclipse-approvals.json` in the EVO-Studio configuration directory.
- EVO-Code sessions: SQLite (`~/.dcode/dcode.db`).

Evidence: `approval-audit.json`, `raw/approval-flow3.log`, GUI restart observation.

## 4. Gaps

- A pending approval is not re-associated with a resumable execution; after restart the
  original task stays FAILED/WAITING and the user must trigger verification separately.
- No approval expiry cleanup job; expired proposals are rejected only on apply.
- EVO-Code restart with an active approval is not transactionally coordinated with
  EVO-Studio (proposal store is authoritative).
