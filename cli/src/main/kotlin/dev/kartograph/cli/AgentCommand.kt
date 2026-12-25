package dev.kartograph.cli

import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.analysis.IncompleteKeepRuleHierarchyException
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.analysis.SymbolQuery
import dev.kartograph.core.Finding
import dev.kartograph.export.AgentDocumentRenderer
import dev.kartograph.export.BaselineCodec
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.export.QuerySnapshotSizeException
import dev.kartograph.index.AndroidManifestScanner
import dev.kartograph.index.AndroidXmlScanner
import dev.kartograph.index.BridgeFactScanner
import dev.kartograph.index.ClassFileIndexer
import dev.kartograph.index.ClassIndexCache
import dev.kartograph.index.CompilerEvidenceContext
import dev.kartograph.index.CompilerEvidenceIndexer
import dev.kartograph.index.ClassHierarchyIndexer
import dev.kartograph.index.KeepRuleScanner
import dev.kartograph.index.KeepRuleScanningException
import dev.kartograph.index.RuntimeLimitationScanner
import dev.kartograph.index.JPA_NAMING_PROFILES
import dev.kartograph.index.SchemaFactScanner
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.io.IOException

internal object AgentCommand {
    fun skill(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(SKILL_HELP)
            return ExitStatus.SUCCESS.code
        }
        var projectValue = "."
        var force = false
        var index = 0
        while (index < arguments.size) {
            when (val option = arguments[index]) {
                "--project" -> {
                    val value = arguments.getOrNull(index + 1)?.takeUnless { it.startsWith('-') }
                        ?: return usage(error, "missing value for --project")
                    projectValue = value
                    index += 2
                }
                "--force" -> {
                    force = true
                    index++
                }
                else -> return usage(error, "unknown skill option: $option")
            }
        }
        val project = try {
            Path.of(projectValue).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return usage(error, "invalid project path")
        }
        if (!Files.isDirectory(project)) {
            error.println("error: project root does not exist")
            return ExitStatus.FAILURE.code
        }
        return try {
            val target = skillTarget(project)
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !force) {
                return usage(error, "skill already exists; pass --force to overwrite")
            }
            val text = AgentCommand::class.java.getResourceAsStream("/kartograph/SKILL.md")
                ?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("bundled skill is missing")
            val content = text + if (text.endsWith('\n')) "" else "\n"
            if (force) {
                // 기존 파일을 truncate하면 프로젝트 밖 hard link도 함께 바뀌므로 디렉터리 항목만 교체한다.
                val temporary = Files.createTempFile(target.parent, ".kartograph-skill-", ".tmp")
                try {
                    Files.writeString(temporary, content, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            } else {
                Files.writeString(target, content, StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)
            }
            output.println("Wrote .claude/skills/kartograph/SKILL.md")
            ExitStatus.SUCCESS.code
        } catch (_: Exception) {
            error.println("error: unable to install the bundled skill; check project permissions")
            ExitStatus.FAILURE.code
        }
    }

    // 프로젝트 루트 alias는 허용하지만 설치 경로 안의 링크는 따라가지 않는다.
    private fun skillTarget(project: Path): Path {
        val root = project.toRealPath()
        var parent = root
        for (name in listOf(".claude", "skills", "kartograph")) {
            val directory = parent.resolve(name)
            if (Files.isSymbolicLink(directory)) throw IOException("skill directory must not be a symbolic link")
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(directory)
            parent = directory.toRealPath()
            if (!parent.startsWith(root) || !Files.isDirectory(parent)) throw IOException("invalid skill directory")
        }
        val target = parent.resolve("SKILL.md")
        if (Files.isSymbolicLink(target)) throw IOException("skill file must not be a symbolic link")
        return target
    }

    fun query(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(QUERY_HELP)
            return ExitStatus.SUCCESS.code
        }
        val requested = arguments.firstOrNull()?.takeUnless { it.startsWith('-') }
            ?: return usage(error, "query requires a symbol")
        val options = arguments.drop(1)
        return if ("--graph-file" in options) savedQuery(requested, options, output, error)
        else compiledQuery(options, requested, output, error)
    }

    /** @param beforeCapture 입력 파일을 찾은 뒤 첫 지문을 뜨기 전에 부른다. 그 사이의 편집을 시험이 재현하는 자리다 */
    fun snapshot(arguments: List<String>, output: PrintStream, error: PrintStream, beforeCapture: () -> Unit = {}): Int {
        // 모듈별 snapshot 병합은 live 입력 capture와 옵션이 달라 별도 명령으로 처리한다.
        if (arguments.firstOrNull() == "merge") return SnapshotMergeCommand.run(arguments.drop(1), output, error)
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(SNAPSHOT_HELP)
            return ExitStatus.SUCCESS.code
        }
        return compiledQuery(arguments, null, output, error, beforeCapture)
    }

    private fun compiledQuery(
        arguments: List<String>,
        requested: String?,
        output: PrintStream,
        error: PrintStream,
        beforeCapture: () -> Unit = {},
    ): Int {
        val options = parsePaths(
            arguments,
            setOf(
                "--classes", "--project", "--manifest", "--resources", "--namespace",
                "--keep-rules", "--keep-rule-mode", "--classpath", "--service-resources", "--baseline", "--include-private-members", "--generated-classes", "--external-retentions",
            ) + if (requested != null) setOf("--depth", "--limit") else setOf("--include-paths", "--revision", "--scope", "--compact", "--build-witness", "--source-root", "--build-input", "--timings", "--compiler-evidence", "--processor-output-config", "--input", "--index-cache", "--snapshot-max-mib", "--include-source-uses", "--include-enum-decisions"),
            error,
        )
            ?: return ExitStatus.USAGE.code
        if (options.values("--external-retentions").size > 1) return usage(error, "provide at most one --external-retentions file")
        if (options.values("--include-source-uses").size > 1) return usage(error, "duplicate --include-source-uses")
        val includeSourceUses = options.values("--include-source-uses").isNotEmpty()
        if (options.values("--include-enum-decisions").size > 1) return usage(error, "duplicate --include-enum-decisions")
        val includeEnumDecisions = options.values("--include-enum-decisions").isNotEmpty()
        if (includeEnumDecisions && (options.values("--compiler-evidence").isEmpty() || options.single("--scope") == null ||
                options.values("--build-witness").isEmpty()))
            return usage(error, "--include-enum-decisions requires --compiler-evidence, --scope and completed --build-witness inputs")
        if (includeSourceUses && (options.values("--compiler-evidence").isEmpty() || options.single("--scope") == null ||
                options.values("--build-witness").isEmpty()))
            return usage(error, "--include-source-uses requires --compiler-evidence, --scope and completed --build-witness inputs")
        val snapshotLimit = if (requested == null) SnapshotFiles.limit(options.values("--snapshot-max-mib"))
            ?: return usage(error, "--snapshot-max-mib must be one integer from 1 to 1024") else null
        if (requested == null) {
            if (options.values("--revision").size > 1 || options.values("--scope").size > 1) return usage(error, "duplicate snapshot context option")
            if (options.values("--index-cache").size > 1 || options.single("--index-cache")?.isBlank() == true)
                return usage(error, "--index-cache requires one non-empty directory path")
            if (options.single("--revision")?.let { !Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}").matches(it) } == true) return usage(error, "snapshot revision must be a full commit hash")
            if (options.single("--scope")?.let { it.length > 200 || !Regex("[A-Za-z0-9_.:-]+").matches(it) } == true) return usage(error, "scope must be a portable project:variant label")
        }
        val classRoots: List<Path>
        val project: Path
        try {
            classRoots = options.values("--classes").map { Path.of(it) }
            project = options.single("--project")?.let(Path::of)?.toAbsolutePath()?.normalize()
                ?: return usage(error, "missing required --project path")
        } catch (_: InvalidPathException) {
            return usage(error, "invalid path")
        }
        if (classRoots.isEmpty()) return usage(error, "missing required --classes path")
        if (classRoots.any { root -> !Files.isDirectory(root) && !Files.isRegularFile(root) } ||
            !Files.isDirectory(project)
        ) {
            error.println("error: query input does not exist")
            return ExitStatus.FAILURE.code
        }
        val depth = options.positiveInt("--depth", 1, error) ?: return ExitStatus.USAGE.code
        val limit = options.positiveInt("--limit", 50, error) ?: return ExitStatus.USAGE.code
        if (options.values("--compiler-evidence").isNotEmpty() && options.single("--scope") == null)
            return usage(error, "--compiler-evidence requires --scope and completed --build-witness inputs")
        if (options.values("--input").isNotEmpty() && options.values("--compiler-evidence").isEmpty())
            return usage(error, "--input requires --compiler-evidence on snapshot")
        if (options.values("--processor-output-config").isNotEmpty() && options.single("--scope") == null)
            return usage(error, "--processor-output-config requires --scope")
        val externalInputs = try { FreshnessCommand.inputBindings(options.values("--input")) }
            catch (_: IllegalArgumentException) { return usage(error, "invalid --input binding") }
        return try {
            val classpath = options.values("--classpath").map { resolveProjectPath(project, it) }
            val keepMode = options.single("--keep-rule-mode") ?: "strict"
            if (keepMode !in setOf("strict", "lenient")) return usage(error, "--keep-rule-mode must be strict or lenient")
            val keepScanner = KeepRuleScanner(project, options.values("--include-private-members").isNotEmpty(), keepMode == "lenient")
            val keepRuleFiles = options.values("--keep-rules").map { resolveProjectPath(project, it) }
            val discoveredRules = keepScanner.scan(keepRuleFiles)
            val generatedRoots = options.values("--generated-classes").map(Path::of)
            val compilerEvidence = options.values("--compiler-evidence").map { resolveProjectPath(project, it) }
            val processorOutputs = ProcessorOutputFiles(project, options.values("--processor-output-config").map { resolveProjectPath(project, it) })
            val fingerprintFiles = classRoots.map { "classes" to it } + classpath.map { "classpath" to it } +
                processorOutputs.trackedFiles +
                compilerEvidence.map { "compilerEvidence" to it } +
                generatedRoots.map { "generated-classes" to it } +
                listOf("--manifest", "--resources", "--service-resources", "--baseline", "--source-root", "--build-input", "--external-retentions").flatMap { option ->
                    val role = when (option) { "--source-root" -> "sources"; "--build-input" -> "buildConfig"; else -> option.removePrefix("--") }
                    options.values(option).map { role to resolveProjectPath(project, it) }
                } + keepScanner.inputFiles.map { "keepRules" to it }
            val context = listOf("--namespace", "--include-private-members", "--include-paths", "--scope", "--keep-rule-mode").flatMap { listOf(it) + options.values(it) } +
                (if (includeSourceUses) listOf("--include-source-uses", "true") else emptyList()) +
                (if (includeEnumDecisions) listOf("--include-enum-decisions", "true") else emptyList())
            val witnessPaths = options.values("--build-witness").map { resolveProjectPath(project, it) }
            val indexCache = options.single("--index-cache")?.let { ClassIndexCache(resolveProjectPath(project, it)) }
            var captureHashNanos = 0L
            var renderNanos = 0L
            var renderedSnapshot: String? = null
            var indexStatistics: dev.kartograph.index.IndexingStatistics? = null
            fun capture(scope: dev.kartograph.index.VerifiedCaptureScope): dev.kartograph.core.SnapshotProvenance {
                val started = System.nanoTime()
                return FreshnessCommand.capture(project, fingerprintFiles, context, witnessPaths, scope).also {
                    captureHashNanos += System.nanoTime() - started
                }
            }
            fun analyze(scope: dev.kartograph.index.VerifiedCaptureScope?, provenance: dev.kartograph.core.SnapshotProvenance?): Int {
                // 첫 스캔은 지문 대상을 찾은 것이다. 저장할 그래프에는 지문이 검증하는 구간 안에서 다시 읽은 규칙만 쓴다.
                val keepRules = if (scope == null) discoveredRules else keepScanner.rescan(keepRuleFiles)
                val services = options.values("--service-resources").map { resolveProjectPath(project, it) }
                val indexed = scope?.indexWithObservations(classRoots, classpath, services, generatedRoots, indexCache)
                    ?: ClassFileIndexer().indexWithObservations(classRoots, classpath, services, generatedRoots)
                indexStatistics = indexed.statistics
                val compilerEnrichment = try {
                    val context = if (compilerEvidence.isEmpty()) null else CompilerEvidenceContext(project,
                        requireNotNull(options.single("--scope")), requireNotNull(provenance), externalInputs)
                    if (includeEnumDecisions) CompilerEvidenceIndexer.enrichWithEnumDecisions(indexed, classRoots, compilerEvidence, context, includeSourceUses)
                    else if (includeSourceUses) CompilerEvidenceIndexer.enrichWithSourceUses(indexed, classRoots, compilerEvidence, context)
                    else CompilerEvidenceIndexer.enrichWithCallPositions(indexed, classRoots, compilerEvidence, context)
                } catch (evidenceError: IllegalArgumentException) {
                    error.println("error: ${evidenceError.message ?: "invalid compiler evidence"}")
                    return ExitStatus.FAILURE.code
                }
                val compilerFacts = compilerEnrichment.result
                val sourcePaths = if (requested != null || options.values("--include-paths").isNotEmpty())
                    dev.kartograph.index.SourcePathIndex.resolve(compilerFacts.graph, project) else null
                val graph = if (sourcePaths == null) compilerFacts.graph else
                    dev.kartograph.index.SourceDeclarationLocations.enrich(compilerFacts.graph, project, sourcePaths.byNodeId,
                        fillMissingLines = false)
                val hierarchy = indexed.hierarchy
                // verified capture의 전후 해시 사이에서 읽어 이전 문맥과 새 파일 해시가 섞이지 않게 한다.
                val externalDocument = options.single("--external-retentions")?.let {
                    ExternalRetentionFiles.read(resolveProjectPath(project, it))
                }
                val externalContexts = listOfNotNull(externalDocument?.context)
                ExternalRetentionFiles.requireMatches(graph, externalDocument?.retentions.orEmpty(), externalContexts)
                val inputEvidence = buildList {
                    addAll(externalDocument?.retentions.orEmpty())
                    options.single("--manifest")?.let { manifest ->
                        val namespace = options.single("--namespace")
                            ?: return usage(error, "query with --manifest requires --namespace")
                        addAll(AndroidManifestScanner(project).scan(resolveProjectPath(project, manifest), namespace))
                    }
                    options.values("--resources").forEach { resources ->
                        addAll(AndroidXmlScanner(project, null, options.single("--namespace")).scan(resolveProjectPath(project, resources)))
                    }
                }
                val evidence = DefaultRetention.find(graph, inputEvidence, keepRules, hierarchy,
                    includePrivateMembers = options.values("--include-private-members").isNotEmpty(), lenientKeepRules = keepMode == "lenient")
                val baseline = options.single("--baseline")?.let { path ->
                    BaselineCodec.parse(SnapshotFiles.readBounded(resolveProjectPath(project, path), "baseline"))
                }.orEmpty()
                val suppressed = graph.nodes.values
                    .filter { node -> Finding(node.id, node.location).fingerprint in baseline }
                    .mapTo(mutableSetOf()) { node -> node.id }
                val outputObservations = dev.kartograph.index.ProcessorOutputIndexer.attribute(project, indexed, classRoots, processorOutputs.verify(options.single("--scope")))
                val keepLimitations = keepScanner.diagnostics.map { "unknown-keep-rule: $it" } +
                    if (evidence.any { it.reason == dev.kartograph.core.RetentionReason.UNKNOWN_KEEP_RULE }) listOf("unknown-keep-rules: retained conservatively because rules or hierarchy are unresolved; not proof of reachability") else emptyList()
                val bindingReview = dev.kartograph.analysis.AndroidBindingReview.analyze(graph, hierarchy,
                    dev.kartograph.index.AndroidBindingScanner.scan(graph, classRoots,
                        options.values("--resources").map { resolveProjectPath(project, it) }, project),
                    evidence)
                val limitations = keepLimitations + bindingReview.diagnostics + RuntimeLimitationScanner.scan(indexed, project) +
                    sourcePaths?.limitations.orEmpty() +
                    dev.kartograph.index.ProcessorOutputIndexer.limitations(outputObservations) + compilerEnrichment.limitations + buildList {
                    if (compilerFacts.unmappedReferences > 0) add("compiler-evidence-unmapped-references: ${compilerFacts.unmappedReferences}")
                    if (compilerFacts.outsideGraphReferences > 0) add("compiler-evidence-outside-graph: ${compilerFacts.outsideGraphReferences}")
                    if (compilerFacts.shadowedReferences > 0) add("compiler-evidence-shadowed-references: ${compilerFacts.shadowedReferences}")
                }
                return if (requested == null) {
                    val capturedGraph = if (sourcePaths == null) graph else relocateSourcePaths(graph, sourcePaths.byNodeId)
                    val renderStarted = System.nanoTime()
                    val selectedLimit = requireNotNull(snapshotLimit)
                    val captured = try {
                        QuerySnapshotCodec.render(QuerySnapshot(capturedGraph, evidence, limitations, suppressed,
                            options.values("--include-private-members").isNotEmpty(), revision = options.single("--revision"),
                            scope = options.single("--scope"), provenance = provenance, processorGenerations = compilerFacts.processorGenerations,
                            processorOutputs = outputObservations, externalRetentionContexts = externalContexts,
                            enumDecisionEvidence = compilerEnrichment.enumDecisions),
                            compact = options.values("--compact").isNotEmpty(), maximumBytes = selectedLimit.maximumBytes)
                    } catch (_: QuerySnapshotSizeException) {
                        renderNanos = System.nanoTime() - renderStarted
                        val advice = SnapshotFiles.oversizeAdvice(selectedLimit, options.values("--compact").isNotEmpty(), "capture a narrower input scope")
                        error.println("error: query snapshot exceeds ${selectedLimit.maximumMiB} MiB; $advice")
                        return ExitStatus.FAILURE.code
                    }
                    renderNanos = System.nanoTime() - renderStarted
                    renderedSnapshot = captured
                    ExitStatus.SUCCESS.code
                } else {
                    val document = SymbolQuery.query(graph, ReachabilityAnalyzer.analyze(graph, evidence), requested,
                        limitations + dev.kartograph.export.ExternalRetentionCaveats.messages(externalContexts), depth, limit, suppressed)
                    output.print(AgentDocumentRenderer.query(document, graph))
                    if (document.status == "found") ExitStatus.SUCCESS.code else ExitStatus.USAGE.code
                }
            }
            beforeCapture()
            val status = if (requested == null) dev.kartograph.index.ContentFingerprint.withVerifiedCapture(::capture, indexCache) { scope, before ->
                analyze(scope, before)
            } else analyze(null, null)
            if (requested == null && status == ExitStatus.SUCCESS.code) {
                if (options.values("--timings").isNotEmpty()) {
                    error.println("captureHashNanos=$captureHashNanos snapshotRenderNanos=$renderNanos")
                    val stats = requireNotNull(indexStatistics)
                    error.println("indexClassFiles=${stats.classFiles} indexCacheHits=${stats.cacheHits} " +
                        "indexCacheMisses=${stats.cacheMisses} indexParsedClasses=${stats.parsedClasses} " +
                        "indexInvalidEntries=${stats.invalidEntries} indexWriteFailures=${stats.writeFailures} " +
                        "indexUnavailableEntries=${stats.unavailableEntries} " +
                        "indexReadNanos=${stats.readNanos} indexCacheReadNanos=${stats.cacheReadNanos} " +
                        "indexParseNanos=${stats.parseNanos} indexAssemblyNanos=${stats.assemblyNanos} " +
                        "indexHierarchyNanos=${stats.hierarchyNanos} indexRuntimeNanos=${stats.runtimeNanos} indexDispatchNanos=${stats.dispatchNanos} " +
                        "indexCacheWriteNanos=${stats.cacheWriteNanos} indexTotalNanos=${stats.totalNanos} " +
                        "hierarchyJars=${stats.hierarchyJars} hierarchyCacheHits=${stats.hierarchyCacheHits} " +
                        "hierarchyParsedJars=${stats.hierarchyParsedJars} hierarchyInvalidEntries=${stats.hierarchyInvalidEntries} " +
                        "hierarchyWriteFailures=${stats.hierarchyWriteFailures} hierarchyUnavailableEntries=${stats.hierarchyUnavailableEntries}")
                }
                output.print(requireNotNull(renderedSnapshot))
            }
            status
        } catch (_: InvalidPathException) {
            usage(error, "invalid path")
        } catch (hierarchyError: IncompleteKeepRuleHierarchyException) {
            error.println("error: ${hierarchyError.message ?: "dependency hierarchy is incomplete"}")
            ExitStatus.FAILURE.code
        } catch (indexError: dev.kartograph.index.ClassIndexingException) {
            error.println("error: ${indexError.message}")
            ExitStatus.FAILURE.code
        } catch (hierarchyError: dev.kartograph.index.ClassHierarchyIndexingException) {
            error.println("error: ${hierarchyError.message}")
            ExitStatus.FAILURE.code
        } catch (ruleError: KeepRuleScanningException) {
            error.println("error: ${ruleError.message}")
            ExitStatus.FAILURE.code
        } catch (inputError: ExternalRetentionInputException) {
            error.println("error: ${inputError.message}")
            ExitStatus.FAILURE.code
        } catch (limitError: AdoptionFileLimitException) {
            error.println("error: ${limitError.message}")
            ExitStatus.FAILURE.code
        } catch (_: Exception) {
            error.println("error: unable to query compiled declarations; check the inputs")
            ExitStatus.FAILURE.code
        }
    }

    /** 정점 source path만 바꾸며 모든 외부 사실과 compiler 위치 캡처 상태를 보존한다. */
    private fun relocateSourcePaths(
        graph: dev.kartograph.core.CodeGraph,
        paths: Map<dev.kartograph.core.NodeId, String>,
    ): dev.kartograph.core.CodeGraph {
        val relocated = dev.kartograph.core.CodeGraph(graph.nodes.values.map { node ->
            paths[node.id]?.let { path -> node.copy(location = node.location?.copy(path = path)) } ?: node
        }, graph.edges, graph.externalCalls, graph.serviceProviders, graph.enclosures,
            graph.callbackArguments, graph.parameterUses, graph.lambdaEscapes).preserveCompilerSourceUsesFrom(graph)
        val located = if (graph.compilerCallPositionsCaptured) {
            relocated.withCompilerCallPositions(graph.locatedCompilerReferences)
        } else relocated
        return located.withCompilerSourceFactsFrom(graph)
    }

    private fun savedQuery(requested: String, arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        val options = parsePaths(arguments, setOf("--graph-file", "--depth", "--limit", "--snapshot-max-mib", "--source-uses", "--source-limit", "--source-offset"), error)
            ?: return ExitStatus.USAGE.code
        if (options.values("--graph-file").size != 1) return usage(error, "provide exactly one --graph-file")
        val sourceUses = options.values("--source-uses").isNotEmpty()
        if (listOf("--source-uses", "--source-limit", "--source-offset").any { options.values(it).size > 1 })
            return usage(error, "duplicate source-use option")
        if (!sourceUses && (options.values("--source-limit").isNotEmpty() || options.values("--source-offset").isNotEmpty()))
            return usage(error, "source pagination requires --source-uses")
        val sourceLimit = options.single("--source-limit")?.toIntOrNull() ?: if (options.single("--source-limit") == null) 100 else 0
        val sourceOffset = options.single("--source-offset")?.toIntOrNull() ?: if (options.single("--source-offset") == null) 0 else -1
        if (sourceLimit !in 1..1000 || sourceOffset !in 0..200000)
            return usage(error, "source-limit must be 1..1000 and source-offset must be 0..200000")
        val snapshotLimit = SnapshotFiles.limit(options.values("--snapshot-max-mib"))
            ?: return usage(error, "--snapshot-max-mib must be one integer from 1 to 1024")
        val depth = options.positiveInt("--depth", 1, error) ?: return ExitStatus.USAGE.code
        val limit = options.positiveInt("--limit", 50, error) ?: return ExitStatus.USAGE.code
        return try {
            val document = if (sourceUses) {
                val loaded = SnapshotFiles.readWithIdentity(options.single("--graph-file")!!, snapshotLimit.maximumBytes)
                SavedSnapshotOperations.sourceQuery(loaded, requested, depth, limit,
                    dev.kartograph.analysis.SourceUsePageRequest(sourceLimit, sourceOffset))
            } else {
                val snapshot = SnapshotFiles.read(options.single("--graph-file")!!, snapshotLimit.maximumBytes)
                SavedSnapshotOperations.query(snapshot, requested, depth, limit)
            }
            output.print(document.json)
            document.status
        } catch (_: dev.kartograph.export.SourceUseDocumentSizeException) {
            error.println("error: source report exceeds 16 MiB; reduce graph/source pages or use a narrower snapshot")
            ExitStatus.FAILURE.code
        } catch (_: InvalidPathException) {
            usage(error, "invalid graph file path")
        } catch (unreadable: SnapshotReadException) {
            error.println("error: unable to read query snapshot: ${unreadable.message}")
            ExitStatus.FAILURE.code
        } catch (_: Exception) {
            error.println("error: unable to read query snapshot (maximum ${snapshotLimit.maximumMiB} MiB); capture a valid file with `kartograph snapshot`")
            ExitStatus.FAILURE.code
        }
    }

    fun bridges(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(BRIDGES_HELP)
            return ExitStatus.SUCCESS.code
        }
        val options = parsePaths(arguments, setOf("--project", "--format", "--target", "--graph-file", "--snapshot-max-mib", "--messages", "--events", "--rn-events"), error)
            ?: return ExitStatus.USAGE.code
        val project = try {
            options.single("--project")?.let(Path::of)?.toAbsolutePath()?.normalize()
                ?: return usage(error, "missing required --project path")
        } catch (_: InvalidPathException) {
            return usage(error, "invalid path")
        }
        if (options.single("--format")?.let { it != "json" } == true) return usage(error, "invalid bridges format")
        val snapshotLimit = graphFileLimit(options, error) ?: return ExitStatus.USAGE.code
        val rnEvents = options.values("--rn-events").isNotEmpty()
        val messages = options.values("--messages").isNotEmpty()
        val events = options.values("--events").isNotEmpty()
        val target = options.single("--target")
        if (target != null && target !in setOf("flutter", "react-native")) return usage(error, "invalid bridges target")
        val requiredTarget = when {
            rnEvents -> "react-native"
            messages || events -> "flutter"
            else -> null
        }
        if (target != null && requiredTarget != null && target != requiredTarget) {
            return usage(error, "invalid bridges target for the selected transport")
        }
        if (messages && events) return usage(error, "--messages and --events are separate documents and cannot be combined")
        if (rnEvents && (messages || events)) return usage(error, "--rn-events requires a separate event document")
        if (!Files.isDirectory(project)) {
            error.println("error: project root does not exist")
            return ExitStatus.FAILURE.code
        }
        return try {
            val snapshot = options.single("--graph-file")?.let { SnapshotFiles.read(it, snapshotLimit.maximumBytes) }
            val freshness = snapshot?.let { SavedSnapshotOperations.freshness(it, project, null, emptyMap()) }
            val graph = snapshot?.takeUnless { freshness?.status == "stale" }?.graph
            val scanner = BridgeFactScanner(project)
            val scanned = when {
                rnEvents -> scanner.scanReactNativeEvents(graph = graph)
                messages -> scanner.scanMessages(graph = graph)
                events -> scanner.scanEvents(graph = graph)
                else -> scanner.scan(graph = graph, targetFilter = options.single("--target"))
            }
            val document = snapshot?.let {
                val evidence = SavedSnapshotOperations.freshnessLimitation(freshness!!)
                scanned.copy(limitations = (scanned.limitations + it.limitations + listOfNotNull(evidence)).distinct().sorted())
            } ?: scanned
            output.print(AgentDocumentRenderer.bridges(document))
            ExitStatus.SUCCESS.code
        } catch (unreadable: SnapshotReadException) {
            error.println("error: unable to scan bridge facts: ${unreadable.message}")
            ExitStatus.FAILURE.code
        } catch (_: Exception) {
            error.println("error: unable to scan bridge facts; check the project inputs")
            ExitStatus.FAILURE.code
        }
    }

    fun schema(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(SCHEMA_HELP)
            return ExitStatus.SUCCESS.code
        }
        val options = parsePaths(arguments, setOf("--project", "--format", "--graph-file", "--snapshot-max-mib", "--jpa-naming"), error)
            ?: return ExitStatus.USAGE.code
        val project = try {
            options.single("--project")?.let(Path::of)?.toAbsolutePath()?.normalize()
                ?: return usage(error, "missing required --project path")
        } catch (_: InvalidPathException) {
            return usage(error, "invalid path")
        }
        if (options.single("--format")?.let { it != "json" } == true) return usage(error, "invalid schema format")
        val snapshotLimit = graphFileLimit(options, error) ?: return ExitStatus.USAGE.code
        val jpaNaming = options.single("--jpa-naming")
        if (jpaNaming != null && jpaNaming !in JPA_NAMING_PROFILES) {
            return usage(error, "invalid --jpa-naming; use one of ${JPA_NAMING_PROFILES.joinToString(", ")}")
        }
        if (!Files.isDirectory(project)) {
            error.println("error: project root does not exist")
            return ExitStatus.FAILURE.code
        }
        return try {
            val snapshot = options.single("--graph-file")?.let { SnapshotFiles.read(it, snapshotLimit.maximumBytes) }
            val freshness = snapshot?.let { SavedSnapshotOperations.freshness(it, project, null, emptyMap()) }
            val graph = snapshot?.takeUnless { freshness?.status == "stale" }?.graph
            val scanned = SchemaFactScanner(project, jpaNaming).scan(graph = graph)
            val document = snapshot?.let {
                val evidence = SavedSnapshotOperations.freshnessLimitation(freshness!!)
                scanned.copy(limitations = (scanned.limitations + it.limitations + listOfNotNull(evidence)).distinct().sorted())
            } ?: scanned
            output.print(AgentDocumentRenderer.bridges(document))
            ExitStatus.SUCCESS.code
        } catch (unreadable: SnapshotReadException) {
            error.println("error: unable to scan schema facts: ${unreadable.message}")
            ExitStatus.FAILURE.code
        } catch (_: Exception) {
            error.println("error: unable to scan schema facts; check the project inputs")
            return ExitStatus.FAILURE.code
        }
    }

    /** 저장 snapshot을 선택으로 받는 명령의 읽기 상한이다. 읽을 snapshot이 없으면 상한도 받지 않는다. */
    private fun graphFileLimit(options: ParsedOptions, error: PrintStream): SnapshotFileLimit? {
        val values = options.values("--snapshot-max-mib")
        if (values.isNotEmpty() && options.single("--graph-file") == null) {
            usage(error, "--snapshot-max-mib requires --graph-file")
            return null
        }
        return SnapshotFiles.limit(values) ?: null.also { usage(error, SnapshotFiles.LIMIT_USAGE) }
    }

    private fun parsePaths(arguments: List<String>, allowed: Set<String>, error: PrintStream): ParsedOptions? {
        val values = mutableMapOf<String, MutableList<String>>()
        var index = 0
        while (index < arguments.size) {
            val option = arguments[index]
            if (option !in allowed) {
                error.println("error: unknown option: $option")
                return null
            }
            if (option in setOf("--include-private-members", "--include-paths", "--compact", "--timings", "--messages", "--events", "--rn-events", "--include-source-uses", "--include-enum-decisions", "--source-uses")) {
                values.getOrPut(option) { mutableListOf() } += "true"
                index++
                continue
            }
            val value = arguments.getOrNull(index + 1)?.takeUnless { it.startsWith('-') }
            if (value == null) {
                error.println("error: missing value for $option")
                return null
            }
            values.getOrPut(option) { mutableListOf() } += value
            index += 2
        }
        return ParsedOptions(values)
    }

    private fun usage(error: PrintStream, message: String): Int {
        error.println("error: $message")
        return ExitStatus.USAGE.code
    }

    private val QUERY_HELP = """
        Query one symbol against the compiled graph.

        Usage:
          kartograph query <symbol> --classes <directory> [--classes <directory>]... --project <directory> [options]
          kartograph query <symbol> --graph-file <snapshot.json> [--depth <n>] [--limit <n>] [--snapshot-max-mib <1..1024>]

        Options:
          --depth <n>               neighbor depth, a positive integer (default 1)
          --limit <n>               neighbor cap per section, a positive integer (default 50)
          --manifest <file>         read entry points from the manifest (requires --namespace)
          --resources <directory>   read entry points from resources
          --namespace <name>        manifest package name
          --keep-rules <file>       retention rule file, repeatable
          --classpath <path>        dependency hierarchy entry, repeatable
          --service-resources <path> Java resource directory or JAR, repeatable
          --external-retentions <file>  preserve JVM roots and cross-language document caveats
          --baseline <file>         suppress fingerprinted findings
          --include-private-members include private members in the graph
          --generated-classes <path> mark a supplied class root as generated, repeatable
          --source-uses             separate direct compiler-selection observations (saved snapshots only)
          --source-limit <n>        source page size, 1..1000 (default 100; requires --source-uses)
          --source-offset <n>       source page offset, 0..200000 (default 0; requires --source-uses)
          --graph-file <file>       query a saved snapshot without reading live inputs
          --snapshot-max-mib <n>    saved snapshot read maximum in MiB, 1..1024 (default 64)

        --classes and --generated-classes resolve from the working directory. Other live-input paths resolve
        from --project. Saved queries accept no live-input overrides.
    """.trimIndent() + "\n"

    private val SNAPSHOT_HELP = """
        Capture a compiled graph with its retention evidence, baseline state and measured limitations.

        Usage:
          kartograph snapshot --classes <directory-or-jar> [--classes <path>]... --project <directory> [options]

        Merge per-module snapshots with `kartograph snapshot merge` (see `kartograph snapshot merge --help`).
        Accepts the live-input options of query except --depth and --limit. Writes a deterministic JSON
        snapshot to stdout. Query it with `kartograph query <symbol> --graph-file <snapshot.json>`.
        --include-paths resolves source locations for `impact --file` and records unresolved path counts.
        --compact writes lossless v2 indexed graph rows and a string table; v1 remains the default.
        --revision <full-commit-hash> and --scope <project:variant> label CI artifacts for input matching.
        --build-witness <file> attaches a successful supported Gradle compiler-task record (repeatable).
        --source-root <directory> and --build-input <file> capture additional explicit source/config inputs.
        --index-cache <directory> reuses content-verified class parse facts; relative paths use --project.
        --snapshot-max-mib <n> sets the output maximum to 1..1024 MiB (default 64).
        For a large app, combine both: kartograph snapshot --compact --snapshot-max-mib 1024 ... > graph.snapshot.json
        Commands that read a snapshot over 64 MiB need --snapshot-max-mib too.
        Global analysis, retention and current input checks still run on every capture.
        --timings reports fingerprint, index/cache phases and render time to stderr.
        verify-snapshot reports comparison time. Cache and timing settings do not change snapshot facts.
        --compiler-evidence <file> attaches explicitly selected compiler facts with completed build receipts.
        --include-enum-decisions captures opt-in v4 typed enum fallback/membership sites with completed witnesses.
        --include-source-uses captures direct compiler selections from explicit validated v3 evidence;
        requires --compiler-evidence, --scope and completed --build-witness inputs. No transitive impact is inferred.
        --processor-output-config <file> attaches verified v2 javac/KAPT/KSP output receipts as metadata (requires --scope).
        It requires --scope, --build-witness and --input bindings for every external witness input.
        These labels are caller assertions; the source freshness checks still apply.
        A snapshot records its input state; it does not prove that current sources or runtime behavior match.
        Ordinary `graph --format json` output does not contain the required retention context.
    """.trimIndent() + "\n"

    private val BRIDGES_HELP = """
        Scan project sources for Flutter MethodChannel and React Native module registrations.

        Usage:
          kartograph bridges --project <directory> [--format json] [--target flutter]
          kartograph bridges --project <directory> --target flutter --messages [--graph-file <snapshot>]
          kartograph bridges --project <directory> --target flutter --events [--graph-file <snapshot>]
          kartograph bridges --project <directory> --rn-events [--target react-native] [--graph-file <snapshot>]
          Add --snapshot-max-mib <1..1024> to any form that reads --graph-file.

        --messages emits opt-in bridge-facts v2 for Kotlin/JVM BasicMessageChannel native handlers.
        --events emits opt-in bridge-facts v2 for Kotlin/JVM EventChannel stream handlers and cannot
        be combined with --messages.
        --rn-events emits core React Native global event emissions in a separate v2 document. It cannot
        be combined with Flutter channel flags. Expo module events and emitter aliases are not resolved.
        --graph-file may attach a compiler snapshot JVM symbol at the observed or enclosing source location.
        --snapshot-max-mib <n> bounds the --graph-file read to 1..1024 MiB (default 64).
        Static literals only; dynamic channel names and unattributed handlers are reported as limitations.
        generatedAt is the newest scanned source modification time (Unix epoch for an empty source tree).
    """.trimIndent() + "\n"

    private val SCHEMA_HELP = """
        Scan project sources for database relation uses and emit a bridge-facts persistence document.

        Usage:
          kartograph schema --project <directory> [--format json] [--graph-file <snapshot>]
                            [--snapshot-max-mib <1..1024>] [--jpa-naming <spring-boot-3|spring-boot-4|hibernate-6|hibernate-7>]

        Covers Room annotations (@Entity, @DatabaseView, @Query, @ColumnInfo, @ForeignKey, DAO
        operation annotations), JDBC call arguments, Spring JDBC template calls, Exposed Table
        objects and DSL receivers, jOOQ plain-SQL methods, SQL-shaped string literals, SQLDelight
        .sq/.sqm files, JPA entity mappings (tables, columns, joins, embeddables, inheritance,
        element collections), Spring Data repository methods (inherited CRUD, derived queries,
        @Query JPQL and native SQL, named queries) and EntityManager queries.
        JPA names follow the Hibernate naming strategy detected from build and configuration
        files (Spring Boot 3/4 or plain Hibernate 6/7); --jpa-naming fixes it. Names that differ
        across the candidate strategies, or depend on a custom strategy, stay dynamic.
        With --graph-file, repository call sites are attributed to the calling method's JVM id.
        --snapshot-max-mib <n> bounds the --graph-file read to 1..1024 MiB (default 64).
        Dynamic or unresolved evidence stays in the document as dynamic facts and limitations.
        Facts carry the persistence target; an empty scan emits target=null.
        generatedAt is the scan time; the newest scanned source modification time is kept
        separately in sourceModifiedAt.
    """.trimIndent() + "\n"

    private val SKILL_HELP = """
        Install the bundled kartograph skill file.

        Usage:
          kartograph skill [--project <directory>] [--force]

        Writes .claude/skills/kartograph/SKILL.md under the project. Refuses to overwrite without --force.
    """.trimIndent() + "\n"

    private fun resolveProjectPath(projectRoot: Path, value: String): Path {
        val path = Path.of(value)
        return if (path.isAbsolute) path.normalize() else projectRoot.resolve(path).normalize()
    }

    private data class ParsedOptions(val options: Map<String, List<String>>) {        fun values(name: String): List<String> = options[name].orEmpty()
        fun single(name: String): String? = values(name).lastOrNull()
        fun positiveInt(name: String, default: Int, error: PrintStream): Int? {
            val raw = single(name) ?: return default
            val value = raw.toIntOrNull()
            if (value == null || value < 1) error.println("error: $name must be a positive integer")
            return value?.takeIf { it > 0 }
        }
    }
}
