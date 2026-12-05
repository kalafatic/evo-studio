# Integrated Acceptance — Live Selection → Analysis → Proposal → Approval → Apply → Build/Test

## 1. Environment

- EVO-Studio 2.6.11 desktop RCP on display `:1`, TEIP 59080, workspace `/tmp/opencode/gui-ws2`.
- EVO-Code 2.6.11 headless on 48080, remote Eclipse endpoint `http://127.0.0.1:59080`.
- ENR 2.6.11 on 28780; provider `enr-openai`, model `ollama:qwen3-coder-30b-128k:latest`.
- Test project `acc-java` (Maven reactor `core`+`app`), opened in Eclipse; the JDT editor
  displays `GreetingService.java`.

## 2. Selection

The method was selected in the real Workbench editor (JDT `CompilationUnitEditor`).
`/api/eclipse/v1/context` returned:

- `selection.kind=TEXT`, offset 512, length 573, lines 22–36, full method text;
- Java element `GreetingService#repeatGreeting` (METHOD), signature `(QString;I)QString;`;
- source range 512/573; active project `acc-java`; `documentRevision` hash.

The same matrix was verified for field, type, empty selection and a non-Java editor
(`live-selection-report.md`).

## 3. Request and analysis

Request: "Analyze the Java method I currently have selected … do not modify … propose the
smallest safe correction … wait for my approval."

Observed:

- the agent received the live Eclipse snapshot and used
  `eclipse_get_active_java_element`, `eclipse_get_source_context`,
  `eclipse_get_compilation_errors`, `eclipse_get_call_hierarchy`,
  `eclipse_get_method_declaration`, `eclipse_list_projects`, `eclipse_project_info`;
- it produced a proposal via `eclipse_propose_edit`:

```
--- a/core/src/main/java/com/example/core/GreetingService.java
+++ b/core/src/main/java/com/example/core/GreetingService.java
@@ -31,1 +31,1 @@
-for (int i = 0; i <= times; i++) {
+for (int i = 0; i < times; i++) {
```

- TEIP state: **WAITING_FOR_APPROVAL** (124.2 s), not COMPLETED;
- source SHA-256 before and after analysis identical: **no modification occurred**.

## 4. Approval

- Proposal `prop-43405129-fa22-4baa-8a34-110a841da857`, status `PENDING`,
  `documentRevision` recorded, risk `REVERSIBLE_SOURCE_CHANGE`.
- Approve with the proposal revision → `APPROVED`; source hash still unchanged.
- Apply → `APPLIED`; file changed; `errorCount=0`.

## 5. Build and tests after approval

Through EVO-Code's shared `run_tests` tool (not an EVO-Studio build engine):

```
Tests PASSED in acc-java
Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
```

## 6. Independent verification

- Eclipse diagnostics: `errorCount=0` after apply.
- Build/test: real Maven exit + surefire 3/3.
- Source diff: `source-diff.patch`.
- LLM evaluator: not used for this specific approval task; verification is explicitly
  deterministic.

## 7. Mandatory assertions

| Assertion | Result |
|---|---|
| Real selection captured (not fabricated) | PASS (`live-selection-report.md`) |
| Correct Java element/source range reached the harness | PASS (context + tool calls) |
| Unsaved editor content represented | PASS (`unsaved-editor-context-report.md`) |
| Stale context detected | PASS (stale approval refused) |
| No modification before approval | PASS (hash unchanged) |
| Approval bound to proposal + revision | PASS (revision validation) |
| Authorized modification uses Eclipse document API | PASS |
| Diagnostics refreshed | PASS (`errorCount=0`) |
| Build succeeded | PASS (`run_tests` reactor build) |
| Relevant tests succeeded | PASS (3/3) |
| Independent verification | PASS (deterministic evidence; no LLM claim) |
| Restart/recovery safe | PASS (pending survives; no auto-apply; open execution fails safe) |
| PDE verified | PARTIAL (instances/ranges/require-bundle/Tycho check; limitations documented) |
| Shared EVO-Code architecture intact | PASS (no second runtime/tool engine) |
| No silent model substitution | PASS (enr-openai + Qwen3-Coder) |
| Final state truthful | PASS for the executed phases; the original analysis task remains WAITING_FOR_APPROVAL rather than falsely COMPLETED |

## 8. Caveats

- The proposal was produced by Qwen3-Coder; one earlier attempt produced a corrupted
  `oldText` and was rejected by the proposal validator (no write). The successful run used
  an explicit, small edit instruction.
- The approved execution is a separate verification run, not the same TEIP execution
  transitioning to COMPLETED. This is a documented lifecycle gap.
- The scenario used `eclipse_select_range` for the method selection; the same provider and
  lifecycle were also exercised with real X11 caret/drag and a visible editor.
