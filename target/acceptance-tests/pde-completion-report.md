# PDE / OSGi Completion

## 1. Extension instances (fixed)

`PluginXmlInfo` previously reported only the `<extension point=...>` element, whose
`id`/`name` attributes are usually empty. It now collects each child element as an
`ExtensionInstance` (element name, id, name, class).

Live verification on `eu.kalafatic.dstudio.ui`:

```
extension org.eclipse.ui.perspectives
  perspective id=eu.kalafatic.dstudio.ui.perspective.development name=Development class=...DevelopmentPerspective
  perspective id=eu.kalafatic.dstudio.ui.perspective.harness     name=AI & Harness class=...HarnessPerspective
  perspective id=eu.kalafatic.dstudio.ui.perspective.review      name=Review class=...ReviewPerspective
  perspective id=eu.kalafatic.dstudio.ui.perspective.repository  name=Repository class=...RepositoryPerspective
extension org.eclipse.ui.editors
  editor id=eu.kalafatic.dstudio.ui.editors.multi name=EVO-Studio Inference class=...DStudioMultiPageEditor
```

Raw: `raw/pde-completion.json`.

## 2. Version ranges (fixed)

`BundleManifest` splits clauses only outside quoted values. Verified:

`Import-Package: org.osgi.framework;version="[1.10.0,2.0.0)"`
→ one clause, version `[1.10.0,2.0.0)`, no bogus `2.0.0)"` package.

Unit test: `BundleManifestParsingTest` (commas in Require-Bundle and Import-Package).

## 3. Require-Bundle resolution

`OsgiDependencyAnalyzer` now reports, per bundle:

- `resolvedRequireBundles` — required symbolic names present in the scanned bundle index;
- `unresolvedRequireBundles` — required bundles absent from the index (platform bundles
  are reported explicitly, not assumed resolved).

`pde_analyze_dependencies` exposes both lists and `unresolvedRequireBundleCount`.

## 4. Tycho validation

New tool `pde_validate_tycho` checks a module `pom.xml` for:

- Eclipse/Tycho packaging (`eclipse-plugin`, `eclipse-test-plugin`, `eclipse-feature`,
  `eclipse-repository`);
- `tycho-maven-plugin` declaration;
- target-platform configuration/reference.

Live check on `plugins/eu.kalafatic.dstudio.teip`:

```
packaging=eclipse-plugin, tychoPlugin=false, targetPlatformReference=false, valid=false
issues: plugin/target platform are declared in the parent (reported, not hidden)
```

This is a pom-level check, not a full Tycho reactor build.

## 5. Remaining limitations

- The parser is JDK DOM, not the PDE model; it does not evaluate fragment bundles,
  lazy activation or DS component metadata.
- Require-Bundle version ranges are not semantically validated (only name presence).
- Tycho validation does not resolve parent inheritance automatically; it reports a
  parent-provided plugin as an issue rather than inspecting the parent POM.
- No automatic PDE repair; analysis is reported for the agent/user.
