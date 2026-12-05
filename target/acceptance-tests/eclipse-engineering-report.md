# Eclipse-Native Engineering — Analysis, Diagnostics, Refactoring and Modification

## 1. Semantic analysis

Verified against the live Workbench project `acc-java`:

- active Java element from the selected method (`repeatGreeting`, METHOD);
- enclosing type, imports, source range, selected text and lines;
- type resolution with JDT bindings (`eclipse_resolve_type`);
- references: 2 `ACCURATE` hits with resource/offset and enclosing caller;
- implementations and type hierarchy (`DefaultGreeter`, `LoudGreeter`);
- call hierarchy: caller test `greetsEveryName`, resource, offset, signature;
- method declaration metadata;
- project model: Java/PDE/Maven classification, natures, builders, source/test roots,
  classpath, project dependencies, error counts.

Evidence: `raw/selection-matrix.json`, `raw/eclipse-tools-evidence.json` (previous phase),
`approval-flow3.log`.

## 2. Compiler diagnostics

- `eclipse_get_compilation_errors` and `eclipse_get_problem_markers` read live
  `IMarker` data: severity, message, file, line, char range, resource and Java element.
- Injected `int broken = "not-an-int";` → ERROR at line 15, type mismatch.
- `eclipse_refresh_diagnostics` performs resource refresh + incremental build; after
  removing the line `errorCount=0`.
- After the approved modification, diagnostics refresh reported `errorCount=0`.

## 3. Native refactoring

`eclipse_rename_java_element` uses JDT corext `RenameMethodProcessor` + LTK
`Change.perform` (reference updating, not text replacement).

- renamed `repeatTimes` → `repeatTimes2` in the live project;
- 4 call sites updated (declaration, `app/Main.java`, two test calls);
- post-refactor diagnostics `errorCount=0`.

## 4. Source modification

The approved proposal is applied through the open `ITextEditor` document
(`document.set` + `doSave`) or the workspace file when no editor is open. The applied
change is a one-line loop correction, validated by a content revision and followed by a
diagnostics refresh.

The agent itself has no direct write path in approval mode: `edit_file`, `write_file`,
`shell`, `git_commit` and `java_rename` are blocked by the session policy. This is the
guarantee that no modification occurs before approval.

## 5. Build and tests after modification

Executed through EVO-Code's shared tools (not an EVO-Studio build engine):

```
run_tests (Maven, repository acc-java)
-> Tests PASSED in acc-java
-> Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
```

Raw output: `raw/post-apply-tests.json`.

## 6. Verification provenance

- Diagnostics: Eclipse marker model.
- Build/test: EVO-Code `run_tests` (Maven) with real exit code and surefire results.
- Source: diff and SHA-256 comparison (`source-diff.patch`).
- Independent evaluator: no compatible LLM verdict was produced for the approval task;
  deterministic build/test evidence is the authoritative verification and is labelled as
  such.

## 7. Not covered

- Extract method / change method signature (not implemented; not registered).
- Multi-file structural refactoring.
- AST rewrite code generation (the proposal applies a validated text range through the
  Eclipse document, not `ASTRewrite`).
