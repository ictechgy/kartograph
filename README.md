# kartograph

<img src="icon.png" alt="kartograph's bird mascot" width="112" height="112" align="right">

**See what a Kotlin, Java or Android change can reach before you make it, in a few lines a coding agent can read.**

[한국어 문서](README.ko.md)

kartograph reads the class files your build already produces, together with Kotlin metadata, the Android manifest, XML and keep rules, and turns them into one dependency graph. Change impact, unused code, cycles and layer rules are all queries over that graph.

## 30-second quick start

```bash
# Install the CLI (needs JDK 17+)
curl -fLO https://github.com/ictechgy/kartograph/releases/download/v0.28.0/kartograph-0.28.0.zip
unzip -q kartograph-0.28.0.zip && export PATH="$PWD/kartograph-0.28.0/bin:$PATH"

# In your project: build, capture the compiled classes, then ask about a class you plan to change
./gradlew classes
kartograph snapshot --classes build/classes/kotlin/main --project . --include-paths > graph.json
kartograph impact OrderRepository --format agent --graph-file graph.json --project .
```

Each declaration the change can reach takes one line. This is an excerpt of real output from this repository:

```text
[IMPACT] AgentTraversalRenderer (export/src/main/kotlin/dev/kartograph/export/AgentTraversalRenderer.kt) | reached:6 | depth:5
  d1 cli/src/main/kotlin/dev/kartograph/cli/TraversalCommand.kt:161 TraversalCommand.execute [direct] | val snapshot = try {
  d2 cli/src/main/kotlin/dev/kartograph/cli/TraversalCommand.kt:47 TraversalCommand.run [direct] | if (isHelpRequest(arguments)) { output.print(help(direction)); return 0
unknown: 15 repo-wide limitation(s) (see --format language-traversal)
```

Java, Android and multi-module builds only need different class directories: see [Choose your class directories](#choose-your-class-directories).

## When to use `grep` or LSP, and when to use `kartograph`

| Task | Best tool | Why |
|---|---|---|
| Find text, comments, strings or a uniquely named symbol | **`grep`** | Answers in milliseconds, with no build |
| Jump to a definition, list direct usages, rename | **LSP / IDE** | Already in your editor, and it sees unsaved edits |
| Everything a change can reach, through several hops of calls and overrides | **`kartograph impact`** | Follows the compiled graph and labels how strong each path is |
| Code that looks unused on Android | **`kartograph dead` / `why`** | Accounts for the manifest, XML, keep rules, DI and serialization, which a text search cannot connect |
| Cycles, layer rules and new findings in CI | **`kartograph cycles` / `rules`**, [PR gate](docs/PR-CHECK.md) | Needs the whole graph |
| A web, iOS or Flutter caller, or a SQL table on the other side | **[`isthmus`](https://github.com/ictechgy/isthmus)** | The link is a string, which no Kotlin or Java compiler follows |

The price is a build and a capture. On this repository the capture and each `impact` call took about 5 seconds, and the graph is only as fresh as the last build. Reflection and dynamic registration can still hide callers, so a result is never a "safe to delete" verdict. Our [evaluation](https://github.com/ictechgy/kartograph/blob/b7bcc1570d1adc851abf77be9f728f186ada1b9b/experiments/impact-evaluation/README.md) found concrete benefits for review before an edit, but has not shown a general productivity gain for AI agents.

## Part of `isthmus`: the Kotlin / Java / Android engine

[isthmus](https://github.com/ictechgy/isthmus) is the front door to a family of eight language engines, and kartograph is its **Kotlin / Java / Android engine**. Use kartograph alone for questions inside JVM code. Start from isthmus when a change crosses into a server, a web or iOS client, Flutter, React Native or a database:

```bash
npx isthmus-cli try ./server ./android-app   # runs kartograph for directories that contain build.gradle(.kts)
```

`isthmus-cli` is the npm package name; plain `npx isthmus` runs an unrelated package. To export the Kotlin and Java side yourself, see [Facts for isthmus](#facts-for-isthmus).

## Install

### CLI

Download `kartograph-<version>.zip` or `.tar` from [GitHub Releases](https://github.com/ictechgy/kartograph/releases), check it against `SHA256SUMS`, unpack it and run `bin/kartograph`. Releases also include CycloneDX runtime SBOMs. Detached signatures are not published.

```bash
curl -fLO https://github.com/ictechgy/kartograph/releases/download/v0.28.0/SHA256SUMS
shasum -a 256 -c SHA256SUMS --ignore-missing   # on Linux: sha256sum -c SHA256SUMS --ignore-missing
```

### Gradle plugin

```kotlin
plugins {
    id("io.github.ictechgy.kartograph") version "0.28.0"
}
```

The install example pins [0.28.0 on the Plugin Portal](https://plugins.gradle.org/plugin/io.github.ictechgy.kartograph/0.28.0). The Portal and GitHub Releases publish separately, so check both when you upgrade.

Use the same version of the CLI, the plugin, the optional compiler collectors and any kartograph library.

### Compatibility

| Use | Requirements and tested versions |
|---|---|
| CLI | JDK 17 or later |
| Android `dead` and `graph` tasks | AGP 8.7+, Gradle 8.10+, JDK 17+ (tested with AGP 8.7.3 / Gradle 8.10.2 and with AGP 9.x) |
| Automatic JVM snapshots | Gradle 9.6.1 on JDK 17 and 21 |
| Automatic Android snapshots | The [tested combinations](docs/IMPACT.md#android-variant-자동-캡처) |
| Kotlin compiler adapter | KGP 2.4.10. Other KGP versions are not guaranteed |
| Building kartograph itself | JDK 17 or 21. This checkout uses Gradle 9.8.1 and KGP 2.4.21 |

The minimum Android combination was tested on Gradle 8.10.2, although KGP itself recommends 8.14.4 or later.

<details>
<summary>Upgrade notes by version</summary>

Every change is in the [changelog](CHANGELOG.md). These versions need action when you upgrade:

| Version | What to do |
|---|---|
| 0.26.0 | `impact --git-base` and MCP `change_impact` compare real Git changes. Build and capture both revisions with the same kartograph version. See the [input and reporting migration](docs/FEEDBACK-026.md) and the [validation on real changes](docs/GIT-IMPACT-VALIDATION.md) |
| 0.25.0 | Recapture both revisions to use [Android layout impact](docs/ANDROID-RESOURCE-IMPACT.md). Module snapshots that hold resource evidence cannot be merged |
| 0.24.0 | Rebuild code that uses the kartograph libraries, because the public shape of `GraphNode` and `QuerySnapshot` changed. See the [migration](docs/COMPILER-EVIDENCE.md#0240-upgrade-and-enum-migration) |
| 0.23.0 | A 0.22 reader drops source-use evidence when it saves a snapshot again. Recapture instead of relabeling old snapshots. See the [compatibility guide](docs/COMPILER-EVIDENCE.md#0230-upgrade-and-api-compatibility) |
| 0.22.0 | Rebuild code compiled against an earlier `QuerySnapshot` or `GraphNode` |
| 0.21.0 | Skip this version. Its release failed, so it has no downloads and no Portal plugin |

</details>

<details>
<summary>JVM options set by the CLI launcher</summary>

The launcher raises HotSpot's four Tier4 (C2) thresholds to 4x their tiered defaults: `-XX:Tier4InvocationThreshold=20000 -XX:Tier4MinInvocationThreshold=2400 -XX:Tier4CompileThreshold=60000 -XX:Tier4BackEdgeThreshold=160000`.

- `JAVA_OPTS` and `KARTOGRAPH_OPTS` come later on the command line and override them. `JAVA_TOOL_OPTIONS` and `JDK_JAVA_OPTIONS` are read earlier and do not.
- If you disable tiered compilation (`-XX:-TieredCompilation` or `-XX:CompilationMode=high-only`), also pass HotSpot's values for that mode: `-XX:Tier4InvocationThreshold=5000 -XX:Tier4MinInvocationThreshold=600 -XX:Tier4CompileThreshold=10000 -XX:Tier4BackEdgeThreshold=15000`.

</details>

## Commands

| Command | What it answers | Details |
|---|---|---|
| `impact` | What can this symbol, file or Git change reach? | [Change impact](docs/IMPACT.md) |
| `reach` | What does this symbol depend on, at any depth? | [Traversal](docs/IMPACT.md#isthmus-trace용-순회-문서-language-traversal-v1) |
| `query` | Who uses this symbol, and what does it use? | [Agent contract](docs/PHASE4-AGENT.md) |
| `why` | Why is this declaration retained, reachable or unreachable? | [Unused code](#find-unused-code) |
| `dead`, `baseline` | Which declarations are unreachable, and which of those are new? | [Adoption](docs/PHASE3-ADOPTION.md) |
| `dependencies` | Which declared dependencies does the bytecode never use? | [Dependencies](docs/DEPENDENCIES.md) |
| `cycles`, `rules`, `metrics` | Where are the cycles and layer violations, and what are the Martin metrics? | [Validation](docs/PHASE5-VALIDATION.md) |
| `graph` | The whole graph as DOT, JSON, NDJSON or Neo4j CSV | [Graph export](docs/GRAPH-EXPORT.md) |
| `bindings` | Which Android DataBinding adapters can an XML attribute reach? | [DataBinding](docs/DATA-BINDING-EVIDENCE.md) |
| `snapshot`, `verify-snapshot` | Save a graph, merge modules, and check that a saved graph matches the current inputs | [Capture](docs/IMPACT.md#jvm-빌드에서-자동-캡처) |
| `bridges`, `routes`, `schema` | The Kotlin and Java side of native bridges, HTTP routes and SQL tables | [Facts for isthmus](#facts-for-isthmus) |
| `mcp`, `skill` | The same reports for coding agents | [Coding agents](#use-it-from-a-coding-agent) |

Run `kartograph <command> --help` for every option. Exit codes: `0` success, `1` findings under `--strict` or a crossed threshold, `2` tool failure, `64` usage error or a symbol that is ambiguous or not found.

## Usage

### Choose your class directories

`--classes` takes a directory or JAR of compiled classes. Repeat it for every module and language you want in the graph. If a class appears in more than one, the first wins.

| Build | Class directory |
|---|---|
| Kotlin/JVM | `build/classes/kotlin/main` |
| Java | `build/classes/java/main` |
| Android, AGP 8 | `app/build/tmp/kotlin-classes/debug` |
| Android, AGP 9 built-in Kotlin | `app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes` |

Snapshots are read and written up to 64 MiB. For a large app, capture with `--compact --snapshot-max-mib 1024` and pass the same `--snapshot-max-mib` to every command that reads the file. `graph --format json` output cannot replace a snapshot, because it lacks the retention evidence. See [Android CLI inputs](docs/ANDROID-CLI-INPUTS.md) for dependency classpaths and variants.

### Check a change before you make it

```bash
# Everything that can reach the symbol (impact), or everything it uses (reach)
kartograph impact OrderRepository --format agent --graph-file graph.json --project .
kartograph reach  OrderRepository --format agent --graph-file graph.json --project .

# One symbol with its direct neighbors, reachability and exact JVM id, as JSON
kartograph query OrderRepository --graph-file graph.json --depth 2 --limit 100
```

A saved graph does not follow your edits. Build and capture again after a change. To compare a branch with its base commit, or to select changed files, see [change impact](docs/IMPACT.md).

### Use it from a coding agent

`--format agent` prints up to 20 symbols, nearest first:

| Marker | Meaning |
|---|---|
| `d1`, `d2`, … | Number of hops from the symbol you asked about |
| `[direct]` | Every step is a call or reference the compiler resolved |
| `[bound]` | A step goes through an interface or override with a single project implementation, or a known runtime callback |
| `[candidate]` | A step is only a possible target from the class hierarchy. Read the source before relying on it |
| `... +N more` | Symbols left out. Use `--format language-traversal` for the full list |
| `truncated:` / `not-found:` | The traversal stopped early, or a symbol did not match |
| `unknown: N` | Number of limitations that apply to the whole analysis. It does not mean "nothing else is affected" |

`kartograph skill --project .` installs instructions for Claude Code. The [MCP server](docs/MCP.md) offers `query_symbol`, `impact`, `change_impact`, `freshness` and `discover_symbols` over a saved graph. It loads the graph once, so repeated questions skip the startup cost.

### Find unused code

```bash
kartograph dead \
  --classes path/to/compiled/classes \
  --project path/to/project \
  --manifest app/src/main/AndroidManifest.xml \
  --resources app/src/main/res \
  --namespace dev.example.app \
  --keep-rules app/proguard-rules.pro \
  --classpath path/to/dependency/classes.jar \
  --test-classes path/to/test/classes \
  --strict
```

Android has recorded "looks unused, but must stay" for over a decade, in ProGuard/R8 keep rules. kartograph reads them along with the manifest, XML, `@Keep`, inheritance, DI and serialization annotations, JNI and framework callbacks. Missing inputs make the report too long, so `dead` prints an `input-hint` when one was not supplied. Keep-rule syntax it does not support fails with the file and line.

- **One declaration:** `kartograph why <symbol>` with the same inputs shows the retention evidence, a path from a root, the direct callers and whether only tests use it.
- **Existing findings:** `kartograph baseline --write .kartograph-baseline.json` with the same inputs records today's findings. `dead --baseline .kartograph-baseline.json --strict` then fails only on new ones. A relative `--write` path starts from `--project`.
- **Reports:** `--report-format` takes `text`, `gradle`, `github-actions`, `sarif`, `json` or `markdown`. Use `--suppress` for exceptions with an expiry date and `--since <ref>` to show changed files only.
- **Pull requests:** `--since` misses code that became unused because its caller was deleted elsewhere. The [PR gate](docs/PR-CHECK.md) checks the whole graph.
- **Confidence:** JSON, SARIF and markdown findings carry `static`, `needs-runtime-review`, `runtime-observed` or `unmeasured`. Class lists (`--runtime-classes`) and JaCoCo/Kover XML (`--coverage`) mark what actually ran. They never remove a finding or change the exit code.

<details>
<summary>What <code>dead</code> reports, and what it leaves out</summary>

**Reported:** unreachable classes, interfaces, objects, enums and annotation classes, plus non-private top-level functions of Kotlin files.

**Never reported:**

- Unused public, protected or internal members of a reachable class.
- Annotation classes with SOURCE retention, because class files do not record their uses.
- Inline functions, property accessors, compile-time constants, native methods, a launcher `main` and synthesized declarations.
- Classes retained by the manifest, XML layouts, service registration, generated code, DI, serialization or a runtime entry point, together with all their direct members, private ones included. Examples are a class with only an `@Inject` constructor, an `@Expose` DTO, a Room `@TypeConverter` class, and a class with JUnit `@Test` or Retrofit methods.

A class that owns a compile-time constant stays retained, except when the constant is `private` and nothing that could read it (the same nest or Kotlin file) is reachable. Every report states the constant and annotation cases as `INLINE_CONSTANT_REFERENCES`, `FRAMEWORK_ANNOTATION_OWNERS` and `SOURCE_RETENTION_ANNOTATIONS`.

A keep rule that retained nothing appears as `unmatched-keep-rule` with its file and line. That is a measurement, not proof that you can remove the rule.

**Private members.** `--include-private-members` adds private methods, fields and properties of reachable classes, and private top-level functions. Pass it to `baseline` and `query` too, or set `includePrivateMembers` in Gradle.

- It can report fewer classes than the default mode, because `-keepclassmembers` targets are retained together with their owners. A signature it cannot interpret widens to all direct members of the matching classes.
- A write to a field counts as a use, so this is not an unread-field check.
- Constructors, native and synthesized members, compile-time constants, file facades and members of unreachable owners are left out.
- Private helpers of assumed external entry points are retained as `EXTERNAL_MEMBER_ENTRY`, which can hide unused code. Reflection and serialization conventions are not fully proven, so check your keep rules and runtime tests as well.

**Generated code.** If a class directory contains only generated code, list it in both `--classes` and `--generated-classes` (Gradle: `generatedClassRoots`). Its declarations stay in the graph, marked `synthesized` and `generatedInput`. Do not mark a directory that mixes generated and handwritten code. The Gradle extension applies to every variant, so set a debug-only directory on the debug task.

</details>

### Check architecture

```bash
kartograph cycles  --classes path/to/classes --strict
kartograph rules   --classes path/to/classes --config .kartograph.yml --strict
kartograph metrics --classes path/to/classes
```

`cycles` points at the weakest edge of each module or package cycle. `rules` fails if it cannot read the layer configuration.

### Run it from Gradle

```kotlin
kartograph {
    keepRules.from("proguard-rules.pro", "path/to/dependency/consumer-rules.pro")
    strict.set(true)
    baseline.set(layout.projectDirectory.file(".kartograph-baseline.json"))
    reportFormat.set("github-actions") // gradle, github-actions, sarif, json, markdown, text
    includeSourcePaths.set(true) // resolve project-relative source paths into the graph document (default false)
}
```

```bash
./gradlew kartographDeadDebug      # build/reports/kartograph/debug.txt
./gradlew kartographGraphDebug     # build/reports/kartograph/debug-graph.json
./gradlew kartographSnapshotDebug  # Android; kartographSnapshot on the JVM
```

- The snapshot tasks also record evidence from the compiler tasks, so `verify-snapshot` can tell whether a graph still matches the build. See [build provenance](docs/BUILD-PROVENANCE.md).
- `kartograph snapshot merge` combines per-module snapshots. Build directories may live outside the repository ([multi-module capture](docs/IMPACT.md#여러-모듈과-저장소-밖-build-디렉터리)).
- AGP does not expose dependency consumer rules through its public API, so pass those files yourself.
- The dead task always runs again, because keep-rule includes are discovered only while it runs. The graph task does so only when source-path resolution is on.
- `kartographDependencies` checks declared dependencies on JVM and Android projects.

### Facts for isthmus

These commands write JSON that [isthmus](https://github.com/ictechgy/isthmus) joins with other languages. When the code does not prove a name or path, the fact stays `dynamic` or is counted as a limitation. kartograph does not guess.

```bash
kartograph bridges --project . --format json                           # Flutter and React Native handlers
kartograph schema  --project . --format json --graph-file graph.json   # SQL tables and columns used by the code
kartograph routes  --role client --project . --graph-file graph.json > routes.json   # HTTP calls the app makes
kartograph routes  --role server --project . --graph-file graph.json   # Spring MVC and WebFlux routes
kartograph impact  --format language-traversal --roots-from routes.json --graph-file graph.json --project .
```

Capture `graph.json` with `--include-paths`, and use the same `--project` for every command. The graph adds exact JVM ids, which isthmus needs to trace from a route to its callers.

<details>
<summary><code>bridges</code>: Flutter and React Native</summary>

- **Flutter:** `MethodChannel` handlers by default. `--target flutter --messages` exports `BasicMessageChannel` handlers and `--target flutter --events` exports `EventChannel` handlers, each in a separate document.
- **React Native:** core `@ReactModule` / `@ReactMethod`, and Expo Modules (`ModuleDefinition { Name(...) / Function(...) / View(...) }`). Expo facts carry `"mechanism": "expo"`.
- **React Native events:** `--rn-events` exports explicit `getJSModule(...RCTDeviceEventEmitter::class.java).emit(...)` calls. Expo and codegen events, and emitters held in variables or wrappers, are not resolved. This flag cannot be combined with `--messages` or `--events`.
- `generatedAt` is the extraction time, and `sourceModifiedAt` is the source file time. Neither proves that the graph is current.

Rules and boundaries are in the [agent contract](docs/PHASE4-AGENT.md#bridge-facts).

</details>

<details>
<summary><code>schema</code>: Room, JDBC, Exposed, jOOQ, SQLDelight, JPA and Spring Data</summary>

**Read from Kotlin and Java sources:** Room annotations; JDBC calls in files that import `java.sql` or `javax.sql`; Spring `JdbcTemplate`, `NamedParameterJdbcTemplate` and `JdbcClient`; Exposed tables; jOOQ plain SQL; SQL-shaped string literals; SQLDelight `.sq` and `.sqm` files. Ktorm, jdbi and Criteria string paths are not supported. An empty scan writes `"target": null`.

**JPA and Spring Data:**

- Entity mappings become table and column names under the Hibernate naming strategy found in your build and configuration files: Spring Boot 3 or 4, or plain Hibernate 6 or 7. Fix it with `--jpa-naming spring-boot-3|spring-boot-4|hibernate-6|hibernate-7`.
- If the version is unknown, only the names that differ between strategies stay dynamic. A custom strategy or globally quoted identifiers leave every JPA name dynamic.
- Derived query names, `@Query` JPQL and native SQL, named queries, inherited CRUD methods and `EntityManager` calls are read too.
- The naming rules are [checked against schema exports from real Hibernate 6 and 7](experiments/jpa-persistence/README.md).

With a fresh `--graph-file`, each repository call is attributed to the method that makes it. Pass the resulting document to `reach` or `impact` with `--persistence-facts <file>`, and those calls no longer count as unresolved.

</details>

<details>
<summary><code>routes --role client</code>: Retrofit, Spring clients, <code>java.net.URL</code> and your own wrappers</summary>

- **Retrofit:** verb annotations in Kotlin and Java, including `@HTTP`. Base URLs are followed through local values, properties, functions, Dagger/Hilt `@Provides` and Koin, then joined by the RFC 3986 rules OkHttp uses. The templates [match requests recorded from Retrofit 2.12.0](experiments/phase4-retrofit/README.md).
- **Spring:** `RestTemplate`, `RestClient`, `WebClient` and `@HttpExchange` interfaces. See [Spring HTTP clients](docs/SPRING-CLIENTS.md).
- **Wrappers:** declare your own HTTP helpers in an isthmus `http-wrappers` v1 file and pass it with `--wrappers`. Only entries with `"language": "kotlin"` are used.
- **Kept dynamic:** `@Url`, `@Path(encoded = true)`, and constants the scanned sources do not prove, such as one declared separately for each build flavor.
- **Unresolved base URL:** the fact keeps `pathAnchor: base` and a `baseRef` that you can link in an isthmus workspace (`match.baseRefs`). `unresolved-base-url:` counts them.
- **Interceptors that rewrite URLs** drop the base only for the Retrofit instances proven to use them. If a rewrite cannot be tied to a client, every base is dropped. Both cases appear as `url-rewrite-interceptors:`.
- **Other clients**, such as direct OkHttp calls or Ktor, are counted as limitations.

Literal URLs lose their user info, query and fragment, and segments that look like secrets or webhooks are masked. Test sources are left out unless you pass `--include-tests`. With `--graph-file`, a Retrofit fact points at the interface method that declares the annotation, so `impact` finds every caller. `missing-route-usrs:` counts the facts left without a JVM id. The full rules are in the [0.18.0 changelog](CHANGELOG.md).

</details>

<details>
<summary><code>routes --role server</code>: Spring MVC and WebFlux</summary>

Each handler mapping becomes one `route-decl` fact: `@RequestMapping` and its shortcuts, `@HttpExchange` on controllers, custom meta-annotations, inherited mappings, and context paths from the default profile in your repository. With a fresh `--graph-file`, annotation values come from the bytecode, where the compiler has already folded constants.

Functional routers, other profiles and routes the framework adds itself (`/error`, actuator, static resources) are reported as limitations. In the [recorded comparison](docs/SPRING-ROUTES.md) with Spring's own actuator, precision was 100% on three public Spring Boot apps and two synthetic ones.

</details>

<details>
<summary><code>impact --format language-traversal</code> and <code>reach</code>: documents for <code>isthmus trace</code></summary>

One pass covers many roots. For each declaration, the document records every root that reaches it, a shortest path, the strength of the evidence (`direct`, `bound`, `candidate`) and the calls that could not be resolved.

- `--dispatch direct|bound|candidates|all` chooses which edges to follow. The default is `candidates`, which does not fan out into every lambda that matches a `FunctionN` or SAM type.
- Test sources are a separate program and are left out unless you pass `--include-tests`.
- `revision` is `--revision`, then the label saved in the snapshot, then Git `HEAD`, but only when the project directory has no uncommitted or untracked files. Otherwise it is omitted.
- `graphRevision` is a hash of the graph content, so forward and reverse documents from one snapshot agree.

Callback handling, class hops and the other rules are in [change impact](docs/IMPACT.md#isthmus-trace용-순회-문서-language-traversal-v1).

</details>

<details>
<summary><code>--external-retentions</code>: keep handlers that Dart or JavaScript calls</summary>

`isthmus retentions --for kartograph` (isthmus 0.8.0+) lists the native handlers that Dart or JavaScript calls. Pass that file to `dead`, `query` or `snapshot` with `--external-retentions <file>`, together with the usual inputs.

- Every JVM id must exist in the graph. A malformed or unmatched document fails as a whole instead of being applied in part.
- The called member and its enclosing types are retained. Sibling methods are not.
- `dead --explain` shows `EXTERNAL_BRIDGE` with the Dart or JavaScript caller, channel and method.
- Optional provenance (wire version 1) travels with the graph through snapshots, merges and reports, and adds caveats when the source is stale or unsupported. It does not prove that the source facts are complete or current.
- The file must be a regular file, not a symbolic link, of at most 16 MiB. Provenance is limited to 1 MiB, 256 source headers, 4,096 limitations and 64 levels of nesting. Write the file completely before you pass it.

</details>

## Read results safely

A finding, including `unreachable`, is a fact about the inputs you supplied. **kartograph never says that code is safe to delete.** Reflection, JNI, dynamic registration, a missing variant or classpath, and stale build output can all change the answer. Before you edit, read the evidence (`why` or `dead --explain`), the runtime paths and that variant's tests.

- [Limitations](docs/LIMITATIONS.md) describes what the graph cannot see.
- [SECURITY.md](SECURITY.md) explains how local inputs are handled and what to review before you publish a report.

<details>
<summary>How runtime behavior and optional evidence are handled</summary>

- **Reflection and class loading:** values are tracked within bounds, through methods, static helpers, and private or final instance helpers. [Five executed samples](https://github.com/ictechgy/kartograph/blob/b7bcc1570d1adc851abf77be9f728f186ada1b9b/experiments/runtime-returns/README.md) recovered three paths that were missed before. Overridable methods and unknown receivers stay unresolved. This does not establish that kartograph is more accurate or faster than other tools.
- **Calls through library types** link to every possible override in the class hierarchy. Narrowing them is still an experiment.
- **Services:** `META-INF/services` entries in class directories and `--service-resources` keep their providers.
- **Call lines:** direct calls in `query` carry the caller's file and line. Bytecode has no columns. Older snapshots report that this evidence is missing.
- **[Compiler collectors](docs/COMPILER-EVIDENCE.md)** (optional, built separately) add constant references, selected Dagger bindings and source uses. They also support [enum expansion candidates](docs/IMPACT.md#opt-in-enum-expansion-candidates): places where a new enum constant may fall into an existing default branch.
- **[Processor attribution](docs/PROCESSOR-GENERATION.md)** (optional) records which annotation processor generated a file. It does not change reachability.
- **Android inputs:** [callbacks](docs/ANDROID-CALLBACK-INPUTS.md) and [layout resources](docs/ANDROID-RESOURCE-IMPACT.md) each have their own coverage limits.
- **[Index cache](docs/INDEX-CACHE.md)** (optional) reuses unchanged class facts. Current inputs are still checked on every capture.

</details>

## Documentation

| Document | Contents |
|---|---|
| [Change impact](docs/IMPACT.md) | Capture, Git comparison, JSON contract and traversal |
| [MCP](docs/MCP.md) | Connecting a coding agent to a saved graph |
| [PR gate](docs/PR-CHECK.md) and [adoption](docs/PHASE3-ADOPTION.md) | Baselines, suppression, reports and CI |
| [Agent contract](docs/PHASE4-AGENT.md) | `query` output, bridge facts and the agent skill |
| [Limitations](docs/LIMITATIONS.md) | What the analysis cannot see |
| [Public validation](docs/PUBLIC-VALIDATION.md), [retention](docs/PHASE2-VALIDATION.md) and [architecture](docs/PHASE5-VALIDATION.md) checks | Measured results on public samples and fixtures |
| [Why bytecode and Kotlin metadata](docs/DECISION-truth-source.md), [research](docs/RESEARCH.md) | The experiments and sources behind the design |
| [Product scope](docs/PRD.md), [plan](docs/PLAN.md) | What kartograph will and will not do |

Most documents under `docs/` are in Korean.

## Development

You need a source checkout and JDK 17 or later. [CONTRIBUTING.md](CONTRIBUTING.md) explains the workflow.

```bash
./gradlew test
./gradlew :koverVerify
./gradlew :cli:installDist   # cli/build/install/kartograph/bin/kartograph
Scripts/verify-cli-contract.sh
```

<details>
<summary>All verification scripts</summary>

```bash
Scripts/verify-fixture-corpus.sh
Scripts/verify-gradle-plugin-fixture.sh
Scripts/verify-agent-surface.sh
python3 -m unittest discover -s Scripts/tests -v
python3 Scripts/verify-runtime-corpus.py # 13 Java/Kotlin cases; JDK 17
python3 Scripts/verify-runtime-contracts.py # 6 differential cases; SDK Build Tools 35.0.0
python3 experiments/compiler-references/run.py # JDK 17
python3 experiments/dagger-bindings/run.py # JDK 17
python3 experiments/callgraph-precision/run.py # JDK 17
Scripts/verify-release-readiness.sh # two clean builds, never publishes
```

</details>

## License

kartograph is [MIT licensed](LICENSE). Copyright and license texts of bundled dependencies are in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`LICENSES/`](LICENSES/).

The name is **K**otlin + cartograph. [cartograph](https://github.com/ictechgy/cartograph), its sister project, does the same for Swift.
