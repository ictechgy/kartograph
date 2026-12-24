package dev.kartograph.cli

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.IncompleteKeepRuleHierarchyException
import dev.kartograph.analysis.ReachabilityResult
import dev.kartograph.core.AnalysisLimitation
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.Finding
import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import dev.kartograph.export.AdoptionReporter
import dev.kartograph.export.BaselineCodec
import dev.kartograph.export.ExternalRetentionCaveats
import dev.kartograph.export.ReportFormat
import dev.kartograph.export.SuppressCodec
import dev.kartograph.export.toPlainTextLocation
import dev.kartograph.index.AndroidResourceScanningException
import dev.kartograph.index.ClassHierarchyIndexingException
import dev.kartograph.index.ClassIndexingException
import dev.kartograph.index.KeepRuleScanningException
import dev.kartograph.index.RuntimeEvidenceScanner
import dev.kartograph.index.RuntimeEvidenceScanningException
import dev.kartograph.index.SourcePathIndex
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal object DeadCommand {
    fun runBaseline(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(BASELINE_HELP)
            return ExitStatus.SUCCESS.code
        }
        val writeIndex = arguments.indexOf("--write")
        if (writeIndex < 0 || arguments.getOrNull(writeIndex + 1)?.startsWith('-') != false) {
            error.println("error: baseline requires --write <file>")
            return ExitStatus.USAGE.code
        }
        val writePath = arguments[writeIndex + 1]
        val deadArguments = arguments.toMutableList().apply {
            removeAt(writeIndex + 1)
            removeAt(writeIndex)
            add("--write-baseline")
            add(writePath)
        }
        return run(deadArguments, output, error)
    }

    fun run(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) {
            output.print(HELP)
            return ExitStatus.SUCCESS.code
        }
        val options = try {
            parseOptions(arguments, error)
        } catch (pathError: InvalidPathException) {
            error.println("error: invalid path")
            null
        } ?: return ExitStatus.USAGE.code
        if (!Files.isDirectory(options.projectRoot)) {
            return toolFailure(error, "project root does not exist")
        }

        return try {
            execute(options, output, error)
        } catch (indexingError: ClassIndexingException) {
            toolFailure(error, indexingError.message ?: "class indexing failed")
        } catch (scanningError: AndroidResourceScanningException) {
            toolFailure(error, scanningError.message ?: "Android resource scanning failed")
        } catch (scanningError: KeepRuleScanningException) {
            toolFailure(error, scanningError.message ?: "keep rule scanning failed")
        } catch (hierarchyError: IncompleteKeepRuleHierarchyException) {
            toolFailure(error, hierarchyError.message ?: "dependency hierarchy is incomplete")
        } catch (indexingError: ClassHierarchyIndexingException) {
            toolFailure(error, indexingError.message ?: "dependency hierarchy indexing failed")
        } catch (scanningError: RuntimeEvidenceScanningException) {
            toolFailure(error, scanningError.message ?: "runtime evidence scanning failed")
        } catch (changedFilesError: ChangedFilesException) {
            toolFailure(error, changedFilesError.message ?: "changed files unavailable")
        } catch (fileError: java.io.IOException) {
            toolFailure(error, "unable to read or write adoption file")
        } catch (baselineError: IllegalArgumentException) {
            toolFailure(error, baselineError.message ?: "invalid baseline")
        }
    }

    private fun execute(options: DeadOptions, output: PrintStream, error: PrintStream): Int {
        val externalDocument = options.externalRetentions?.let(ExternalRetentionFiles::read)
        val analysis = RetentionPipeline.analyze(
            RetentionInputs(
                classRoots = options.classRoots,
                generatedClassRoots = options.generatedClassRoots,
                testClassRoots = options.testClassRoots,
                projectRoot = options.projectRoot,
                manifest = options.manifest,
                resources = options.resources,
                resourceRoots = options.resourceRoots,
                lenientKeepRules = options.lenientKeepRules,
                namespace = options.namespace,
                keepRules = options.keepRules,
                classpath = options.classpath,
                serviceResources = options.serviceResources,
                includePrivateMembers = options.includePrivateMembers,
                externalRetentions = externalDocument?.retentions.orEmpty(),
                externalRetentionContexts = listOfNotNull(externalDocument?.context),
            ),
        )
        analysis.keepDiagnostics.forEach { error.println("warning: unknown-keep-rule: $it") }
        val keepUnknown = dev.kartograph.core.InputHint.UNKNOWN_KEEP_RULES in analysis.inputHints
        if (keepUnknown && options.writeBaseline != null) return toolFailure(error, "cannot write a baseline from unknown keep rules")
        val graph = analysis.graph
        val result = analysis.reachability
        if (options.explainNodeId != null) {
            val status = explain(options.explainNodeId, graph, result, output, error)
            if (status == ExitStatus.SUCCESS.code) printLimitations(output)
            val caveatOutput = if (status == ExitStatus.SUCCESS.code) output else error
            analysis.inputHints.forEach { caveatOutput.println("input-hint\t${it.id}\t${it.description}") }
            (analysis.keepDiagnostics + analysis.sourceDiagnostics).forEach { caveatOutput.println("limitation\t$it") }
            ExternalRetentionCaveats.messages(analysis.externalRetentionContexts).forEach { caveatOutput.println("limitation\t$it") }
            return status
        }

        val suppressions = options.suppress?.let { path -> SuppressCodec.parse(SnapshotFiles.readBounded(path, "suppressions")) }.orEmpty()
        // 만료일은 시간대 없는 날짜다. 실행 기계의 시간대에 따라 같은 파일의 판정이 달라지지 않게 UTC 날짜로 비교한다.
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
        val activeSuppressions = suppressions.filter { entry -> entry.expires >= today }
            .mapTo(mutableSetOf()) { entry -> entry.fingerprint }
        val expiredSuppressions = suppressions.count { entry -> entry.expires < today }
        val allFindings = RetentionPipeline.markTestOnly(
            DeadFindings.collect(graph, result, options.includePrivateMembers),
            graph,
            options.classRoots,
            options.testClassRoots,
        )
        if (options.writeBaseline != null) {
            val target = options.writeBaseline
            target.parent?.let { parent -> Files.createDirectories(parent) }
            Files.writeString(target, BaselineCodec.render(allFindings))
            output.println("baseline\twritten\t${allFindings.size}")
            analysis.inputHints.forEach { output.println("input-hint\t${it.id}\t${it.description}") }
            (analysis.keepDiagnostics + analysis.sourceDiagnostics).forEach { output.println("limitation\t$it") }
            ExternalRetentionCaveats.messages(analysis.externalRetentionContexts).forEach { output.println("limitation\t$it") }
            return ExitStatus.SUCCESS.code
        }
        val scoped = options.since?.let { reference ->
            val changed = ChangedFiles.since(reference, options.projectRoot)
            val sourceRoot = options.projectRoot.toRealPath()
            val sourcePaths = SourcePathIndex.byFileName(sourceRoot)
            // 보고서와 같은 확정 경로로 판정한다. basename만으로는 같은 이름의 다른 파일이 바뀌어도 구분하지 못한다.
            // fingerprint는 원래 위치로 계산하므로 finding 자체는 바꾸지 않는다.
            allFindings.filter { finding -> finding.matchesChangedFiles(changed, sourceRoot, sourcePaths, analysis.projectPathOf(finding)) }
        } ?: allFindings
        val fingerprints = options.baseline?.let { path -> BaselineCodec.parse(SnapshotFiles.readBounded(path, "baseline")) }.orEmpty()
        val findings = scoped.filterNot { it.fingerprint in fingerprints || it.fingerprint in activeSuppressions }
        val observedClasses = if (options.runtimeClasses.isEmpty() && options.coverageReports.isEmpty()) {
            emptySet()
        } else {
            RuntimeEvidenceScanner().scan(options.runtimeClasses, options.coverageReports)
        }
        val confidence = dev.kartograph.export.FindingConfidences.forFindings(findings, graph, analysis.unresolvedChannelsBySource,
            observedClasses) { nodeId -> analysis.bindingReview?.requiresReview(nodeId) == true }
        output.print(
            AdoptionReporter.render(
                options.reportFormat,
                findings.map { finding ->
                    val declaration = graph.node(finding.nodeId)?.sourceDeclaration
                    val path = analysis.projectPathOf(finding)
                    finding.copy(location = path?.let { dev.kartograph.core.SourceLocation(it,
                        declaration?.line ?: finding.location?.line, declaration?.column ?: finding.location?.column) } ?: finding.location)
                },
                AnalysisLimitation.entries,
                scoped.size - findings.size,
                confidence,
                expiredSuppressions,
                analysis.unmatchedKeepRules,
                inputHints = analysis.inputHints,
                externalRetentionContexts = analysis.externalRetentionContexts,
                diagnostics = analysis.sourceDiagnostics + analysis.keepDiagnostics.map { "unknown-keep-rule: $it" },
            ),
        )
        if (options.strict && keepUnknown) return toolFailure(error, "keep-rule analysis is unknown; strict check cannot pass")
        return if (options.strict && findings.isNotEmpty()) ExitStatus.FINDINGS.code else ExitStatus.SUCCESS.code
    }

    private fun explain(
        nodeId: NodeId,
        graph: CodeGraph,
        result: ReachabilityResult,
        output: PrintStream,
        error: PrintStream,
    ): Int {
        if (!graph.contains(nodeId)) {
            error.println("error: no declaration matches the requested node ID")
            return ExitStatus.USAGE.code
        }
        if (nodeId in result.unreachableNodeIds) {
            output.println("unreachable\t$nodeId")
            // 도달 불가지만 보고에서 빠지는 노드다. 뒤에 붙는 정적 한계 목록과 별개로 이 노드에 적용된 한계를 밝혀
            // `dead` 보고(미포함)와 설명이 어긋나 보이지 않게 한다.
            if (dev.kartograph.core.NodeAttribute.SOURCE_RETENTION_ANNOTATION in graph.node(nodeId)?.attributes.orEmpty()) {
                output.println("not-reported\t$nodeId\t${AnalysisLimitation.SOURCE_RETENTION_ANNOTATIONS.name}")
            }
            return ExitStatus.SUCCESS.code
        }
        val directEvidence = result.retentionEvidenceFor(nodeId)
        if (directEvidence.isNotEmpty()) {
            directEvidence.forEach { evidence -> output.println(evidence.explanation()) }
        } else {
            output.println("reachable\t$nodeId\tvia\t${result.pathFromRootTo(nodeId)?.joinToString(" -> ")}")
        }
        return ExitStatus.SUCCESS.code
    }

    private fun parseOptions(arguments: List<String>, error: PrintStream): DeadOptions? {
        val classRoots = mutableListOf<Path>()
        val generatedClassRoots = mutableListOf<Path>()
        val testClassRoots = mutableListOf<Path>()
        var projectRoot: Path? = null
        var manifestPath: String? = null
        val resourcesPaths = mutableListOf<String>()
        var lenientKeepRules = false
        var namespace: String? = null
        var explainNodeId: NodeId? = null
        val keepRulePaths = mutableListOf<String>()
        val classpathPaths = mutableListOf<String>()
        val servicePaths = mutableListOf<String>()
        val runtimeClassPaths = mutableListOf<String>()
        val coveragePaths = mutableListOf<String>()
        var strict = false
        var includePrivateMembers = false
        var baselineValue: String? = null
        var writeBaselineValue: String? = null
        var suppressValue: String? = null
        var externalRetentionsValue: String? = null
        var since: String? = null
        var reportFormat = ReportFormat.TEXT
        var index = 0
        while (index < arguments.size) {
            val option = arguments[index]
            if (option == "--include-private-members") {
                includePrivateMembers = true
                index++
                continue
            }
            if (option == "--strict") {
                strict = true
                index++
                continue
            }
            val value = valueAfter(arguments, index, option, error) ?: return null
            when (option) {
                "--classes" -> classRoots.add(Path.of(value))
                "--generated-classes" -> generatedClassRoots.add(Path.of(value))
                "--test-classes" -> testClassRoots.add(Path.of(value))
                "--project" -> projectRoot = Path.of(value).toAbsolutePath().normalize()
                "--manifest" -> manifestPath = value
                "--resources" -> resourcesPaths += value
                "--keep-rule-mode" -> {
                    if (value !in setOf("strict", "lenient")) return missingOption(error, "--keep-rule-mode strict|lenient")
                    lenientKeepRules = value == "lenient"
                }
                "--namespace" -> namespace = value
                "--explain" -> explainNodeId = NodeId(value)
                "--keep-rules" -> keepRulePaths += value
                "--classpath" -> classpathPaths += value
                "--service-resources" -> servicePaths += value
                "--runtime-classes" -> runtimeClassPaths += value
                "--coverage" -> coveragePaths += value
                "--baseline" -> baselineValue = value
                "--write-baseline" -> writeBaselineValue = value
                "--suppress" -> suppressValue = value
                "--external-retentions" -> externalRetentionsValue = value
                "--since" -> since = value
                "--report-format" -> reportFormat = ReportFormat.fromOption(value) ?: run {
                    error.println("error: invalid report format: $value")
                    return null
                }
                else -> {
                    error.println("error: unknown dead option: $option")
                    return null
                }
            }
            index += 2
        }

        val exclusiveMode = when {
            explainNodeId != null -> "--explain"
            writeBaselineValue != null -> "--write-baseline"
            else -> null
        }
        if (exclusiveMode != null) {
            val ignored = setOf(
                "--baseline", "--since", "--strict", "--report-format", "--suppress",
                "--runtime-classes", "--coverage",
            ) + if (explainNodeId != null) setOf("--write-baseline", "--test-classes") else emptySet()
            val conflict = arguments.firstOrNull { it in ignored }
            if (conflict != null) {
                error.println("error: $conflict cannot be combined with $exclusiveMode")
                return null
            }
        }
        val project = projectRoot ?: return missingOption(error, "--project")
        return DeadOptions(
            classRoots = classRoots.takeIf(List<Path>::isNotEmpty) ?: return missingOption(error, "--classes"),
            generatedClassRoots = generatedClassRoots,
            testClassRoots = testClassRoots,
            projectRoot = project,
            manifest = resolveProjectPath(project, manifestPath ?: return missingOption(error, "--manifest")),
            resources = resolveProjectPath(project, resourcesPaths.firstOrNull() ?: return missingOption(error, "--resources")),
            resourceRoots = resourcesPaths.map { resolveProjectPath(project, it) }.distinct().sorted(),
            lenientKeepRules = lenientKeepRules,
            namespace = namespace?.takeIf(String::isNotBlank) ?: return missingOption(error, "--namespace"),
            keepRules = keepRulePaths.map { value -> resolveProjectPath(project, value) },
            classpath = classpathPaths.map { value -> resolveProjectPath(project, value) },
            serviceResources = servicePaths.map { value -> resolveProjectPath(project, value) },
            runtimeClasses = runtimeClassPaths.map { value -> resolveProjectPath(project, value) },
            coverageReports = coveragePaths.map { value -> resolveProjectPath(project, value) },
            strict = strict,
            includePrivateMembers = includePrivateMembers,
            explainNodeId = explainNodeId,
            baseline = baselineValue?.let { value -> resolveProjectPath(project, value) },
            writeBaseline = writeBaselineValue?.let { value -> resolveProjectPath(project, value) },
            suppress = suppressValue?.let { value -> resolveProjectPath(project, value) },
            externalRetentions = externalRetentionsValue?.let { value -> resolveProjectPath(project, value) },
            since = since,
            reportFormat = reportFormat,
        )
    }

    private fun valueAfter(arguments: List<String>, index: Int, option: String, error: PrintStream): String? {
        val value = arguments.getOrNull(index + 1)
        if (value == null || value.startsWith('-')) {
            error.println("error: missing value for $option")
            return null
        }
        return value
    }

    private fun missingOption(error: PrintStream, option: String): Nothing? {
        error.println("error: missing required $option")
        return null
    }

    private fun resolveProjectPath(projectRoot: Path, value: String): Path {
        val path = Path.of(value)
        return if (path.isAbsolute) path.normalize() else projectRoot.resolve(path).normalize()
    }

    private fun toolFailure(error: PrintStream, message: String): Int {
        error.println("error: $message")
        return ExitStatus.FAILURE.code
    }

    private fun printLimitations(output: PrintStream) {
        AnalysisLimitation.entries.forEach { limitation ->
            output.println("limitation\t${limitation.name}\t${limitation.description}")
        }
    }

    private fun RetentionEvidence.explanation(): String =
        "${if (reason == dev.kartograph.core.RetentionReason.UNKNOWN_KEEP_RULE) "unknown" else "retained"}\t$nodeId\t${reason.name}\t${location.toPlainTextLocation()}\t${reason.description}" +
            (externalBridge?.let { bridge ->
                "; channel " + bridge.channel + (bridge.method?.let { "; method " + it } ?: "") +
                    "; callers " + bridge.callers.joinToString(", ") { it.platform + ":" + it.path + ":" + it.line } +
                    (if (bridge.callersOmitted > 0) "; callers omitted " + bridge.callersOmitted else "")
            } ?: "")

    private data class DeadOptions(
        val classRoots: List<Path>,
        val generatedClassRoots: List<Path>,
        val testClassRoots: List<Path>,
        val projectRoot: Path,
        val manifest: Path,
        val resources: Path,
        val resourceRoots: List<Path>,
        val lenientKeepRules: Boolean,
        val namespace: String,
        val keepRules: List<Path>,
        val classpath: List<Path>,
        val serviceResources: List<Path>,
        val runtimeClasses: List<Path>,
        val coverageReports: List<Path>,
        val strict: Boolean,
        val includePrivateMembers: Boolean,
        val explainNodeId: NodeId?,
        val baseline: Path?,
        val writeBaseline: Path?,
        val suppress: Path?,
        val externalRetentions: Path?,
        val since: String?,
        val reportFormat: ReportFormat,
    )

    private val BASELINE_HELP = """
        Find class declarations that are unreachable from Android retention roots and write the baseline file.

        Usage:
          kartograph baseline --write <file> --classes <directory> --project <directory> \
            --manifest <file> --resources <directory> --namespace <name> [options]

        Takes the same options as kartograph dead. Writes fingerprints of the current findings
        to <file> instead of reporting them.
    """.trimIndent() + "\n"

    private val HELP = """        Find class declarations that are unreachable from Android retention roots.

        Usage:
          kartograph dead --classes <directory> [--classes <directory>]... --project <directory> \
            --manifest <file> --resources <directory> --namespace <name> \
            [--keep-rules <file>]... [--keep-rule-mode strict|lenient] [--classpath <directory-or-jar>] [--service-resources <directory-or-jar>]... \
            [--test-classes <directory-or-jar>]... \
            [--strict] [--explain <node-id>]
            [--include-private-members]
            [--generated-classes <directory-or-jar>]...
            [--baseline <file>] [--suppress <file>] [--since <git-ref>]
            [--external-retentions <file>]
            [--runtime-classes <file>]... [--coverage <file>]...
            [--report-format text|gradle|github-actions|sarif|json|markdown]

        This command reports graph reachability. It does not say that a declaration is safe to delete.
        --test-classes marks findings that only test code reaches as "(used only by tests)"; they remain reported.
        --generated-classes marks a supplied class root as generated-only; its declarations remain in the graph.
        --suppress hides fingerprinted findings until the entry's ISO expires date (inclusive); expired
        entries stop suppressing and machine formats report the count. Fingerprints are the baseline values.
        --runtime-classes (one class name per line; nested classes use "$") and --coverage (JaCoCo/Kover XML) accept
        user-supplied runtime evidence and mark findings whose class was observed as "runtime-observed" confidence.
        Findings, strict results and exit codes are unchanged; coverage is not collected or executed here.
        These options cannot be combined with --explain or --write-baseline.
        markdown renders a human-readable findings table for review descriptions.
        --external-retentions reads isthmus external-retentions v0 using exact JVM identifiers and preserves
        Dart/JS caller evidence in --explain. Unmatched identifiers fail; use facts from the same indexed build.
    """.trimIndent() + "\n"

}

/** 선언 위치 보강이나 package까지 대조한 색인이 하나로 확정한 project 기준 경로다. 확정하지 못했으면 null이다. */
private fun RetentionAnalysisResult.projectPathOf(finding: Finding): String? =
    graph.node(finding.nodeId)?.sourceDeclaration?.path ?: sourcePaths[finding.nodeId]

/** @param resolvedPath project 기준으로 확정한 source 경로다. 있으면 basename 추측 없이 이 경로만으로 판정한다 */
internal fun Finding.matchesChangedFiles(
    changed: Set<Path>,
    projectRoot: Path,
    sourcePaths: Map<String, Set<Path>> = emptyMap(),
    resolvedPath: String? = null,
): Boolean {
    if (resolvedPath != null) return projectRoot.resolve(resolvedPath).normalize() in changed
    val sourcePath = location?.path ?: return true
    val relativePath = try {
        Path.of(sourcePath)
    } catch (error: InvalidPathException) {
        return true
    }
    if (projectRoot.resolve(relativePath).normalize() in changed) return true
    if (relativePath.nameCount != 1) return false
    // debug 정보가 basename만 남긴 경우, 프로젝트에 유일한 source면 그 경로로 정확히 판정한다.
    val candidates = sourcePaths[relativePath.fileName.toString()]
    if (candidates != null && candidates.size == 1) return candidates.single() in changed
    // 여러 개거나 인덱스가 없으면 기존 보수적 basename 매칭으로 폴백한다.
    return changed.any { path -> path.fileName == relativePath.fileName }
}
