---
name: kartograph
description: Investigate kartograph Kotlin/Android dependency findings, symbol reachability, and Flutter/React Native bridge evidence. Use for interpreting analysis reports or planning a requested edit, not for unrelated Kotlin development.
---

# kartograph

## Scope and inputs

Follow the user's requested outcome. Explanation/review requests are read-only; this skill does not authorize edits, builds, downloads, baseline updates, commits, or publishing by itself. Make an authorized change only after examining its evidence.

Use an available trusted CLI and the matching compiled variant. Do not guess class roots, install a tool, or run the application's build merely to answer a report question when supplied evidence suffices. If evidence is missing or stale, identify the missing input; rebuild when that is within the authorized task.

When trusted kartograph MCP tools are connected, use `query_symbol`, `impact`, and `freshness` for the same investigation.
Read the original report in the tool wrapper's `document` field with its snapshot identity. Query and impact use snapshots
loaded when the server started; they do not check live inputs. Call `freshness` before making a current-build claim, retain
`stale`/`unverified` reasons, and restart the server after an authorized recapture. Request paths in `impact.files` are graph
selectors, not file reads. Use the advertised limits and pagination; an oversized tool result is incomplete evidence.
The CLI workflow below remains available when MCP is not connected. See `docs/MCP.md` for startup configuration.
If a source-style method or file selector is missing, inspect the real USRs and locations in `suggestions`.
Use `discover_symbols` with exactly one `symbol` or `file` selector to page candidates with `nextOffset`.
Kotlin `package.function` discovery requires captured file-facade metadata. File discovery tries exact graph paths
first, then path-segment suffixes; multiple matching files and overloads remain candidates to check against source.
If file impact exceeds the content budget, discover its declarations and retry `impact` with only the selected USRs.
Discovery does not automatically resolve a missing/ambiguous selector or establish that unselected declarations are safe.
Read `response.effective` when a page/path budget was adapted to the 16 KiB content limit; follow the returned
navigation and retain path omissions. `impact.files` and `impact.symbols` select a union, so use a narrow selector
when investigating one method.
MCP impact also bounds summary buckets. Read `summaryNavigation` and the effective `summaryLimit`; omitted
summary buckets do not reduce candidate totals or prove absent callers. Use the full CLI summary when needed.

```bash
kartograph query '<symbol-or-usr>' --classes <compiled-root> --project <root>
```

Repeat `--classes` for relevant main Kotlin/Java/generated outputs. Preserve the report's manifest, resources, namespace, keep/consumer rules, dependency `--classpath`, baseline and `--include-private-members` mode. Missing inputs are not proof that a declaration is unused.

Preserve any `--generated-classes` markers: they identify supplied roots containing only generated declarations. The graph still contains those nodes; the marker does not make a declaration a retention root. Do not infer generated input from class names.

For one declaration's verdict in a single step, `kartograph why <symbol>` (same live-input options as `dead`)
prints the state (`retained`, `retainedByMember`, `reachable`, `unreachable`), every retention evidence line with
its file:line provenance, the representative path from a retention root, direct callers, a `used-by-tests` marker
when `--test-classes` is supplied, and for unreachable declarations a measured `confidence` tier derived from the
unresolved runtime channels observed in that declaration's own source file. The tier is a review aid; the global
limitations are still printed, and the answer remains a reachability fact rather than deletion approval.

For repeated investigation, `kartograph snapshot <the same live-input options>` writes a versioned graph with retention evidence, baseline state and measured limitations. Query it with `kartograph query '<symbol-or-usr>' --graph-file <snapshot.json>`. Ordinary `graph --format json` output lacks this query context. Saved queries use the captured state, add a `saved-graph` limitation, and do not recheck source freshness. Recapture after authorized changes before drawing conclusions about the current build. Live-input options cannot be mixed with `--graph-file`. For a large app, capture with `--compact --snapshot-max-mib 1024` and pass the same `--snapshot-max-mib` to every command that reads the file, including `routes`, `bridges` and `schema`; the default bound is 64 MiB.

For a current-build check, attach the successful registered compiler task's file with `snapshot --build-witness <file>`
and include the matching `--source-root` / `--build-input` inputs. Run
`kartograph verify-snapshot --graph-file snapshot.json --project <root>` with the required `--input external/slot=<path>`
bindings. `matched` confirms recorded file contents and compiler lifecycle evidence; `stale` or `unverified` cannot support
a current-build claim. Preserve the reason list, and rebuild/recapture only within the authorized task. A commit label alone
is not compiler evidence, and matching evidence is not runtime completeness or authentication of a malicious producer.

For inlined constant uses or selected Dagger relations, use a snapshot captured
with explicit `--compiler-evidence` inputs and completed version 2 build receipts.
Raw TSV resources are not discovered or trusted automatically. The producer and
all external inputs must match. Keep `compiler-evidence-unmapped-references`,
`compiler-evidence-outside-graph`, and `compiler-evidence-shadowed-references`
counts in the assessment; default retention still applies. See
`docs/COMPILER-EVIDENCE.md` for the supported collector/build workflow.

## Read the actual document

- Check top-level `status` and `limitations` first. For `ambiguous`, use an explicit candidate `usr`; never choose by display name. `notFound` is missing evidence, not an unused result; retain its limitations.
- For a found symbol, read `result.usedBy`, `dependsOn`, `members`, `reachability`, and `truncated` together.
- `result.truncated` is an object with `usedBy`, `dependsOn`, and `members` booleans, not a single boolean. When a relevant flag is true, increase the supported limit/depth or narrow the query; do not treat omitted neighbors as absent.
- `result.reachability.suppressedByBaseline` means the fingerprint is suppressed. It does not establish who reviewed it or grant permission to change/delete the symbol.
- `reachability.state = unreachable` means no configured root reaches the declaration in this compiled graph: evidence for review and never deletion approval. Check reflection, JNI, resources, runtime registration, variants, generated code and cross-language callers as relevant. Empty query limitations are not a completeness guarantee.
- A `dependencies` `unused-dependency` finding means the supplied class roots never reference any class in that declared artifact. It does not measure reflection strings, resources, annotation processors, unsupplied roots or test-only usage, so it is a review candidate, not a removal approval.
- Since 0.12.0, `dependencies --library` checks API/implementation placement and `--resolved-dependencies` uses a resolved classpath TSV to identify undeclared uses. Preserve `evidenceClasses`, optional `suggestedScope`, and all limitations; an omitted suggestion means the API scope is unresolved. JVM/Android dependency tasks use the same analysis.

## Change impact preflight

For an actual patch, use `impact --git-base <ref> --git-head <ref> --project <head-checkout>` with matching scoped
`--base-graph` and `--graph-file` captures. Use `--working-tree` instead of `--git-head` for staged, unstaged and
non-ignored untracked edits. Supply `--base-project` and separate external `--input` / `--base-input` bindings.
The additive `kartograph-change-impact` wrapper preserves the original `graphImpact`, resolved Git endpoints,
whole-file seed precision, exact snapshot-byte identities and separate before/current freshness. Rebuild and capture
both sides with the same tool version; a revision label alone cannot establish compiler freshness. The mode never builds,
checks out or fetches. Keep the files quiescent during sequential Git selection and hashing. Empty/stale/unverified results
cannot approve edits or test skipping. With fixed MCP startup projects, `change_impact` accepts `base` and optional `head`
or `workingTree: true`; it rechecks freshness on each call, while loaded graphs still require server restart after recapture.

Before an authorized edit, capture the matching compiled inputs with `kartograph snapshot ... --include-paths`
and run `kartograph impact '<symbol-or-usr>' --graph-file snapshot.json`. Repeat `--symbol` for multiple declarations.
For large inputs, add `snapshot --compact` to store the same facts with a v2 string table and indexed rows; query/impact read both versions.
For a committed change, provide `--base-graph base.json` and repeat `--file <project-relative-path>` for the changed paths.
The CI helper `Scripts/check-impact.py` obtains both old and new paths for renames/deletions from Git and requires
snapshot `--revision <full-commit-hash>` labels to match the commits. Use the same `--scope <project:variant>` when capturing.
Labels identify the intended inputs; freshness limitations still need review.
The helper compares current input contents and can verify the base with `--base-project`; without that checkout the base is
unverified. Read `freshness` with the impact report. Report-only mode retains these diagnostics, while `--strict` fails on
stale/unverified evidence. Pass external bindings separately for base and current inputs.

Read `changed`, `affected`, `unresolved`, `truncated` and `limitations` together. Each affected declaration has `paths.nodes`
ordered from the dependent toward the changed declaration. `edges` preserve original graph endpoints; `traversal` marks
`overrideContract` when a changed method contract affects an implementation in the opposite graph direction.
`revision` selects the base or current graph for that path;
never combine edges from different revisions. `origin` separates bytecode, metadata and runtime/dispatch models.
Retention entries have their own revision and explain exposure roots; retention alone is not a caller edge.

`observedAffected` counts discovered candidates within traversal bounds. Missing symbols/files and truncated searches are
incomplete checks. Empty affected lists do not certify no behavioral impact. Generated/private declarations stay in impact
results, and baseline suppression never hides a candidate. Review known runtime gaps, inlined constants, unbuilt variants and
external consumers before acting. The report does not approve deleting code or skipping tests.

For a large impact report, treat `affected` as a page, not the complete candidate set. `summary.observed` is calculated
before filters and page limits; `summary.filtered` is calculated after filters but before the page. Use
`navigation.hasNext`, `navigation.offset`, and `navigation.limit` for deterministic pagination, or `--all` for an export of
all observed matching candidates. `--module`, `--affected-file`, `--kind`, `--test-status`, `--relation`, and
`--path-status` are focused filters. `--file` remains the changed-declaration selector and must not be confused with
`--affected-file`, which filters candidate source locations. When base/current facts differ, a candidate can appear in
more than one module, file, or test-status summary bucket; bucket totals are not a partition of the observed candidate count.
Each metadata filter axis can match either revision independently; inspect `facts` to identify the matching revision.
Test status describes a recognized source-root convention, not proof that a declaration is a runnable test.
Keep inputs, filters, sort, and budgets fixed between pages. Set `--path-limit` explicitly when changing page limits,
because the default path budget depends on the result limit.
The CLI defaults to `--sort review`: direct paths, then transitive, structural, and unknown paths, with path depth and
USR as deterministic tie-breakers. Use `--sort usr` for canonical identity order. Review order changes the page order
only; retain structural and unknown candidates when assessing interface changes and uncertain runtime behavior.
Relation combines recorded paths and omissions: any structural edge keeps a candidate structural even when another
path is direct. Inspect the revision-specific paths instead of interpreting the order as a risk score.
`--kind` selects the representative declaration's kind (current if present). Sorting by test status uses the common
revision status, or `unknown` when statuses differ; test filters and summary buckets use individual revision facts.
An offset page remains `partial` relative to the full candidate set even when `hasNext` is false.

Read each candidate's `facts`, `observedIn`, `relation`, `pathStatus`, and `pathOmissions` with its existing `paths`.
Facts are revision-specific; null module/location and `unknown` test status are missing evidence, not inferred values.
`direct`, `structural`, and `transitive` are explainable path categories, not risk scores or test-selection advice.
When `pathStatus` is partial or unavailable, inspect `budgets` and the omission's `requiredEdges`; a path budget omission
does not remove the candidate or establish that no path exists. Filters and pages never erase unresolved selectors,
base/current path separation, traversal truncation, freshness limitations, or runtime uncertainty.
An omission's `edgeKinds` contains distinct kinds, not the full sequence of omitted edges.

## Direct source-selection reports

When a saved snapshot explicitly captured v3 source evidence with `snapshot --include-source-uses`, inspect a uniquely resolved
method with `query '<usr>' --graph-file snapshot.json --source-uses`. Use `impact '<usr>' --graph-file snapshot.json --source-edits`
for direct compiler-selected callers of resolved changed declarations. The wrapper retains the ordinary `query` or `graphImpact`
separately; it does not combine counts or traverse source selections. Never interpret missing BYTECODE correlation as proof of
inlining or deletion safety. No Gradle/MCP source mode or live-query source mode is enabled.

Read each revision's coverage, selection status, page totals and bindings. Unavailable evidence and unresolved selections have
null pages; captured-empty and offset-exhausted pages are different states. Global original capture counts and uncovered roots
are preserved independently of pages. Coverage is unknown or partial, never complete. Use `--source-limit 1..1000` and
`--source-offset 0..200000` independently of existing graph budgets; the same request applies separately to base/current.
Source impact rejects affected filters, explicit sorting, `--all` and language-traversal format. Reduce page sizes if the
16 MiB wrapper limit is exceeded; partial successful JSON is not emitted.

Saved source reports bind exact snapshot bytes with `currentness: notChecked`. Selector coordinates/hash refer to captured
source bytes, separately from current graph-view declaration metadata. Use the original snapshot to re-query omitted rows;
a normalized report is not a snapshot and cannot be passed as `--graph-file`. Follow the explicit currentness workflow above
before a current-build claim, and retain direct-only and runtime/external-consumer limitations.

## After inspecting evidence

A public API is not a retention root: public visibility alone neither proves a caller nor rules out external callers. R8 removal is an optimizer result, not source-level unused-code or runtime-safety proof. Static facts do not create deletion authority.

For an analysis-only task, explain the finding, evidence, uncertainty and next check, then stop without edits. If the user requested a code change, make the smallest reviewable change supported by the evidence, run affected tests/build, and re-run kartograph against fresh outputs. If an `index-staleness` limitation persists, inspect the inputs; rebuilding does not guarantee that the marker disappears.

`--since` limits changed files and can miss an untouched symbol made unreachable by caller removal. A full-graph PR gate compares the base commit's baseline; never refresh that baseline just to make the gate pass.

## Bridge investigations

For Flutter MethodChannel or React Native NativeModule questions, use `kartograph bridges --project <root>` and, when available and in scope, join facts through isthmus. For Kotlin/JVM Flutter BasicMessageChannel questions, opt in with `--target flutter --messages`; for EventChannel stream handlers, use `--target flutter --events` (separate document, not combinable with `--messages`). Pass the matching compiler snapshot with `--graph-file` when JVM identities are needed. Dynamic or unattributed facts are limitations. Missing isthmus or other-platform evidence does not block a useful local explanation or prove that the other side is absent.

## Deliverable

Report the relevant symbol/variant, observed state and retention evidence, missing/truncated/stale inputs, and any authorized change plus its actual verification. Keep findings separate from recommendations; do not label a declaration safe to delete.
