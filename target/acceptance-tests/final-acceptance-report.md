# Final Acceptance Report — Live IDE Context, Approval and Eclipse Engineering

**Date:** 2026-12-03
**Verdict:** **PARTIALLY ACCEPTED**

## 1. Executive summary

The central workflow now works with the real Eclipse Workbench:

**Select a Java method → AI receives the actual JDT element and source range → analyses
with Eclipse tools → proposes a reviewable diff → no source change → WAITING_FOR_APPROVAL
→ user approves the exact proposal/revision → apply through the Eclipse document →
diagnostics refresh → build/tests pass → deterministic verification.**

The selection failure was root-caused and fixed: EVO-Studio's custom Edit menu lacked the
JDT-required groups (`find.ext`, `print.ext`, `additions`), so JDT editor creation threw
`can't find IDfind.ext` and the Workbench fell back to `ErrorEditorPart` with no selection
provider. After adding the groups, the real `CompilationUnitEditor` opens and method,
field, type, empty and non-Java selection contexts were verified.

Two critical requirements remain incomplete for full acceptance:

1. The approved change is not bound to the original TEIP execution for automatic
   completion: the analysis task stays `WAITING_FOR_APPROVAL`, and a separate verification
   run provides the passing build/tests. Final state is truthful but not a single-task
   `COMPLETED`.
2. PDE/Tycho depth is partial (extension instances and ranges fixed; Require-Bundle
   version resolution and parent-POM/Tycho inheritance are not resolved).

## 2. Acceptance criteria

| # | Criterion | Status | Evidence |
|---|---|---|---|
| 1 | Real Eclipse selection captured | **PASS** | `live-selection-report.md`, `raw/selection-matrix.json` |
| 2 | Correct Java element/source range reaches EVO-Code | **PASS** | context offset 512/573, METHOD `repeatGreeting`; agent tool calls |
| 3 | Unsaved editor contents represented | **PASS** | `unsaved-editor-context-report.md` |
| 4 | Stale context detected | **PASS** | stale approval refused; proposal `STALE` |
| 5 | AI analysis uses Eclipse/JDT context | **PASS** | `eclipse_get_active_java_element`, source context, call hierarchy, diagnostics |
| 6 | Proposed change reviewable | **PASS** | unified diff in `approval-audit.json` / `source-diff.patch` |
| 7 | No protected modification before approval | **PASS** | blocked tools; source hash unchanged |
| 8 | Approval bound to proposal + revision | **PASS** | approve/apply revision validation |
| 9 | Authorized modification uses Eclipse-native capability | **PASS** | `ITextEditor` document set + `doSave`, diagnostics refresh |
| 10 | Compiler diagnostics refreshed | **PASS** | `errorCount=0` after apply |
| 11 | Build succeeds | **PASS** | Maven reactor build via `run_tests` |
| 12 | Relevant tests succeed | **PASS** | 3 tests, 0 failures |
| 13 | Independent verification | **PASS** | diagnostics + real Maven/surefire; deterministic provenance |
| 14 | Restart/recovery safe | **PASS** | pending survives; no auto-apply; open execution fails safe |
| 15 | PDE requirements verified | **PARTIAL** | instances/ranges/require-bundle/Tycho check; no parent/Tycho resolution |
| 16 | Shared EVO-Code architecture intact | **PASS** | no second runtime/tool engine/lifecycle |
| 17 | No silent model substitution | **PASS** | `enr-openai` + Qwen3-Coder session |
| 18 | Final state truthful and evidence-based | **PASS** | `WAITING_FOR_APPROVAL` retained; no false COMPLETED |

## 3. End-to-end evidence

- Selection: real `CompilationUnitEditor`; TEXT 512/573; METHOD `repeatGreeting`.
- Proposal: `prop-43405129-fa22-4baa-8a34-110a841da857`, loop `i <= times` → `i < times`.
- Source hash unchanged before approval and after approval; changed only after apply.
- Apply: `APPLIED`, diagnostics 0.
- Post-apply: `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`.
- Restart: proposal store persisted; pending proposal survived; reject after restart worked.
- Stale: document changed after proposal → approve refused with explicit stale error.

## 4. Builds

| Repository | Command | Result |
|---|---|---|
| EVO-Code | `./mvnw -B -o clean verify` | BUILD SUCCESS — **318 tests, 0 failures, 1 skipped** |
| EVO-Studio | `./mvnw -B -o clean verify` | BUILD SUCCESS — **233 tests, 0 failures** |
| Products | Tycho materialization | `evostudio` and `dcode-headless` start; Workbench + editor verified |

## 5. What changed in this phase

- Fixed the JDT editor root cause (Edit menu groups).
- `EclipseDocumentService` — live/dirty document content, SHA-256 revision.
- Context snapshot — `contextRevision`, `documentRevision`, end line, unsaved content,
  editor content revision.
- `EclipseApprovalService` — proposal/diff/revision, persisted JSON store, approve/reject/
  apply, expiry/stale handling, atomic restart-safe persistence.
- `eclipse_propose_edit`, `eclipse_list_proposals`, `eclipse_apply_proposal`,
  `eclipse_debug_selection` tools; approval HTTP API.
- EVO-Code: blocked-tool policy per session, multi-action execution, approval prompt
  policy, pending proposal propagation to EVO-Studio.
- PDE: extension instances, Require-Bundle analysis, Tycho validation tool.
- Tests: `PluginXmlInfoTest`; EVO-Code suite 318; EVO-Studio suite 233.

## 6. Remaining limitations

1. **Completion binding**: a proposal applied after `WAITING_FOR_APPROVAL` does not
   automatically complete the originating execution. A separate verification run is used,
   and the original task remains WAITING. This is the main blocker for full acceptance.
2. **PDE/Tycho**: Require-Bundle version ranges, parent POM inheritance and full Tycho
   reactor validation are not resolved.
3. **Model reliability**: one Qwen3-Coder proposal contained a corrupted `oldText`; the
   validator rejected it (no write). A second, explicitly scoped proposal succeeded.
4. **Structural approval**: rename/refactoring tools are blocked in approval mode but
   have no dedicated proposal format.
5. **UI approval surface**: the HTTP approval API was exercised; the desktop review
   dialog was not independently driven in this run.
6. Previous-phase evidence files were removed by the mandated `clean` builds; this report
   set is the regenerated evidence for the current build.

## 7. Final decision

**PARTIALLY ACCEPTED.**

The defining workflow is real and objectively verified through the Eclipse Workbench:
selection, JDT context, analysis, a reviewable proposal, a genuine pre-execution approval
gate, revision-bound application through the Eclipse editor, diagnostics refresh, and
passing build/tests. Full acceptance is withheld only for the documented single-task
completion binding and PDE/Tycho depth.
