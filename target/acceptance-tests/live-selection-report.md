# Live Eclipse Selection Capture — Root Cause and Verification

## 1. Root cause (confirmed)

The selection API was not the problem. The Java editor never existed:

- `eclipse_open_editor` opened `GreetingService.java`.
- JDT's `CompilationUnitEditorActionContributor.init` threw
  `IllegalArgumentException: can't find IDfind.ext` and the Workbench replaced the
  editor with `org.eclipse.ui.internal.ErrorEditorPart`.
- `debugSelection` proved it: `activeEditorClass=ErrorEditorPart`,
  `isTextEditor=false`.
- Consequently there was no `ISelectionProvider`, no `ITextSelection` and no Java element.
  Earlier snapshots that appeared to show a `CompilationUnitEditor` came from an editor
  created before the failure surfaced, or from a different lifecycle instant.

The defect was in EVO-Studio's custom menu bar: `ApplicationActionBarAdvisor.editMenu()`
did not define the groups the standard text/Java editor contributors insert into.

## 2. Fix

`plugins/eu.kalafatic.dstudio.application/.../ApplicationActionBarAdvisor.java` now adds
the required Edit-menu groups:

- `IWorkbenchActionConstants.FIND_EXT`
- `IWorkbenchActionConstants.PRINT_EXT`
- `IWorkbenchActionConstants.MB_ADDITIONS`
- `additions2`

After a clean rebuild, the editor is `org.eclipse.jdt.internal.ui.javaeditor.CompilationUnitEditor`,
visible, with `JavaEditor$JdtSelectionProvider`.

## 3. Selection model (verified)

`EclipseContextService` now reports:

- text selection (`kind=TEXT`, offset/length, start/end line, text, document revision);
- resolved Java element (`IJavaElement` from `ICompilationUnit.getElementAt`);
- enclosing type/method, signature, imports, source range;
- active editor (id, file, project, dirty, document revision);
- empty selection;
- non-Java editor (generic editor, no Java context);
- context revision (UUID) per snapshot and a content hash (`documentRevision`).

## 4. Test matrix (live Workbench, `/api/eclipse/v1/context`)

| Case | Selection | Resolved element | Result |
|---|---|---|---|
| Method signature selected in the Java editor | TEXT, offset 618, len 54, line 25 | `repeatGreeting` (METHOD), enclosing `repeatGreeting` | PASS |
| Field selected | TEXT, offset 166, len 30, line 8 | `greeter` (FIELD) | PASS |
| Type selected | TEXT, offset 131, len 28, line 7 | `GreetingService` (TYPE) | PASS |
| Empty selection | TEXT, offset 0, len 0 | package fragment (OTHER) | PASS |
| Non-Java editor | TEXT, len 0, `GenericEditor`, javaEditor=false | no Java context | PASS |
| Real UI caret/drag | TEXT, offset 506/982, len 0 | `greetAll` / `repeatGreeting` resolved from the caret | PASS |
| Programmatic range (same provider/lifecycle) | TEXT, offset 512, len 573 | `repeatGreeting` + full method source range | PASS |

Screenshot: `screenshots/editor-live.png` (Java editor with the method selected in the
actual Workbench). Raw matrix: `raw/selection-matrix.json`.

## 5. Freshness

Every snapshot has `contextRevision` (UUID), `capturedAt`, active project/editor, selection
and `documentRevision` (SHA-256 of the live document). A proposal captures the exact
`documentRevision`; approval/apply revalidate it and refuse a changed document
(`Stale context: the document changed since the proposal`). A stale proposal is marked
`STALE` and cannot be applied.

## 6. Remaining limitation

The automated visual test used the same selection provider/lifecycle as a user selection
(programmatic `selectAndReveal` plus real X11 caret/drag), not a human mouse gesture on a
production desktop. The evidence proves the Workbench selection is real; it does not
exercise every editor (e.g. multiple selected elements in a viewer).
