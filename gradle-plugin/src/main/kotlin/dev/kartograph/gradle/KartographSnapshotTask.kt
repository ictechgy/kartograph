package dev.kartograph.gradle

import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.Finding
import dev.kartograph.core.InputFingerprint
import dev.kartograph.core.NodeId
import dev.kartograph.core.SnapshotProvenance
import dev.kartograph.export.BuildWitnessCodec
import dev.kartograph.export.BaselineCodec
import dev.kartograph.export.ExternalInputBindingsCodec
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.index.IndexedClasses
import dev.kartograph.index.CaptureInput
import dev.kartograph.index.VerifiedCaptureScope
import dev.kartograph.index.ClassIndexCache
import dev.kartograph.index.CompilerEvidenceContext
import dev.kartograph.index.CompilerEvidenceIndexer
import dev.kartograph.index.CompilerEvidenceReader
import dev.kartograph.index.AndroidManifestScanner
import dev.kartograph.index.AndroidXmlScanner
import dev.kartograph.index.ContentFingerprint
import dev.kartograph.index.KeepRuleScanner
import dev.kartograph.index.ProvenanceVerifier
import dev.kartograph.index.RuntimeLimitationScanner
import dev.kartograph.index.SourcePathIndex
import java.nio.file.Files
import java.nio.file.Path
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** 성공한 compiler provider의 main/test 그래프·보존 근거·내용 지문을 저장한다. */
@DisableCachingByDefault(because = "Keep-rule includes and captured timestamp diagnostics require cache lifecycle validation")
public abstract class KartographSnapshotTask : DefaultTask() {
    @get:Internal internal var safeArgsCapture: (() -> SafeArgsGenerationLifecycle.Result)? = null
    /** 입력 파일을 찾은 뒤 첫 지문을 뜨기 전에 부른다. 그 사이의 편집을 시험이 재현하는 자리다. */
    @get:Internal internal var beforeCapture: (() -> Unit)? = null
    @get:Nested
    public abstract val compilations: ListProperty<SnapshotCompilation>

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val classRoots: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val dependencyClasspath: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceDirectories: ConfigurableFileCollection

    /** 실제 선택한 compiler의 파일 집합이며 경로 해석과 runtime 관측의 읽기 경계다. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceFiles: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val resourceDirectories: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val serviceResourceRoots: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val buildInputFiles: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val buildFileWatches: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val buildDirectoryWatches: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val buildLogicWatches: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val buildWitnessFiles: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val compilerInputFiles: ConfigurableFileCollection

    /** 선택한 compiler witness와 같은 managed output 아래의 완료 증거 후보만 task 입력으로 선언한다. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val compilerEvidenceFiles: ConfigurableFileCollection

    private val inferredCompilerEvidenceFiles: ConfigurableFileCollection = project.objects.fileCollection()

    /** 별도 runner의 출력 관찰을 붙이는 명시적 로컬 설정이다. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val processorOutputConfigs: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val keepRuleFiles: ConfigurableFileCollection
    @get:Input public abstract val keepRuleMode: Property<String>
    @get:Input public abstract val useVariantKeepRules: Property<Boolean>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val excludedKeepRuleFiles: ConfigurableFileCollection

    /** AGP가 선언한 rule 중 build 출력 아래의 미생성 파일만 선택적으로 처리한다. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val generatedKeepRuleFiles: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val generatedClassRoots: ConfigurableFileCollection

    /** 기존 baseline은 그래프 정점을 제거하지 않고 query의 억제 상태로 보존한다. */
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val baselineFile: RegularFileProperty

    /** Android adapter가 선택 variant의 merged manifest와 resource provider를 연결한다. */
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val manifestFile: RegularFileProperty

    @get:Input @get:Optional public abstract val namespace: Property<String>

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val androidResourceDirectories: ConfigurableFileCollection

    /** application main provider의 전체 root 목록이다. unit-test retention 목록과 합치지 않는다. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val androidMainResourceDirectories: ConfigurableFileCollection

    /** 지원 adapter가 같은 main provider를 producer에 연결했을 때만 설정한다. */
    @get:Input @get:Optional public abstract val androidResourceProducerArtifact: Property<String>

    /** adapter가 캡처 범위에서 의도적으로 뺀 입력(예: unit-test component)을 snapshot limitation으로 알린다. */
    @get:Input public abstract val captureLimitations: ListProperty<String>

    /** AGP PROJECT provider에서 선택한 Hilt artifact의 제한된 바이트 관계 검증을 허용한다. */
    @get:Input public abstract val hiltArtifactObservation: Property<Boolean>

    @get:Input public abstract val scope: Property<String>
    @get:Input @get:Optional public abstract val revision: Property<String>
    @get:Input public abstract val includeSourcePaths: Property<Boolean>
    @get:Input public abstract val includePrivateMembers: Property<Boolean>
    /** 저장 파일 크기만 제한하며 snapshot graph/provenance 사실에는 포함하지 않는다. */
    @get:Input public abstract val snapshotMaxMiB: Property<Int>
    /** 파싱 캐시는 결과 의미나 compiler 증거를 변경하지 않는 명시적 성능 옵션이다. */
    @get:Input public abstract val indexCacheEnabled: Property<Boolean>
    @get:LocalState public abstract val indexCacheDirectory: DirectoryProperty
    @get:Internal public abstract val projectDirectory: DirectoryProperty
    @get:Internal public abstract val buildDirectory: DirectoryProperty
    @get:OutputFile public abstract val snapshotFile: RegularFileProperty
    @get:LocalState public abstract val localBindingsFile: RegularFileProperty

    init {
        snapshotMaxMiB.convention(QuerySnapshotCodec.DEFAULT_MAX_MIB)
        keepRuleMode.convention("strict")
        useVariantKeepRules.convention(true)
        indexCacheEnabled.convention(false)
        captureLimitations.convention(emptyList())
        hiltArtifactObservation.convention(false)
        indexCacheDirectory.convention(buildDirectory.dir("kartograph/index-cache"))
        inferredCompilerEvidenceFiles.from(buildWitnessFiles.elements.map { files ->
            files.mapNotNull { managedCompilerEvidenceDirectory(it.asFile.toPath())?.toFile() }.filter { it.isDirectory }
        })
        inputs.files(inferredCompilerEvidenceFiles).withPropertyName("kartographInferredCompilerEvidence")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        // 설정 안의 동적 파일 집합은 action에서 전후 확인한다. 같은 설정 파일만 보고
        // snapshot을 UP-TO-DATE로 재사용하지 않는다. native compiler cache는 그대로 둔다.
        outputs.upToDateWhen { (it as KartographSnapshotTask).processorOutputConfigs.isEmpty }
    }

    /** 입력 집합이 같아도 root 순서에 따라 중복 JVM 선언의 선택이 달라진다. */
    @get:Input
    public val orderedRootIdentities: List<String>
        get() {
            val project = projectDirectory.get().asFile.canonicalFile.toPath()
            return (classRoots.files.toList() + dependencyClasspath.files.toList()).mapIndexed { index, file ->
                val path = file.canonicalFile.toPath()
                if (path.startsWith(project)) project.relativize(path).toString().replace('\\', '/')
                else "external-$index"
            }
        }

    /** local bindings는 경로를 포함하므로 snapshot과 분리하고 공개 결과에 넣지 않는다. */
    @TaskAction
    public fun captureSnapshot() {
        val snapshotMaximumBytes = QuerySnapshotCodec.maximumBytes(snapshotMaxMiB.get())
        val project = projectDirectory.get().asFile.toPath()
        val generation = safeArgsCapture?.invoke()
        val generationReceipts = listOfNotNull(generation?.receipt?.let(dev.kartograph.export.GenerationReceiptCodec::parse))
        val processorOutputs = ProcessorOutputInputs(project, processorOutputConfigs.files.map { it.toPath() })
        val witnessPaths = buildWitnessFiles.files.filter { it.isFile }.map { it.toPath() }
        val witnesses = witnessPaths.map { path ->
            require(Files.size(path) <= QuerySnapshotCodec.MAX_BYTES) { "build witness is too large" }
            BuildWitnessCodec.parse(Files.readString(path))
        }
        val hasCompilerEvidence = witnesses.any { witness -> witness.compilerEvidence.any { it.role == "compilerEvidence" } }
        val receiptedDirectories = witnessPaths.zip(witnesses).filter { (_, witness) ->
            witness.compilerEvidence.any { it.role == "compilerEvidence" }
        }.mapNotNull { (path, _) -> managedCompilerEvidenceDirectory(path) }
        val evidenceInputs = (compilerEvidenceFiles.files.map { it.toPath() } + receiptedDirectories).distinct()
        val compilerEvidenceCandidates = if (hasCompilerEvidence) compilerEvidenceCandidates(evidenceInputs) else emptyList()
        val selectedRoots = classRoots.files.map { it.canonicalFile }.toSet()
        val compiledOutputs = compilations.get().filter { !it.primarySources.isEmpty }.map { compilation ->
            val identity = compilation.identity.get()
            val paths = compilation.witnessFiles.files
            require(paths.size == 1 && paths.single().isFile) {
                "missing compiler witness for $identity: ${WitnessRejection.describe(compilation.rejectionFiles.get())}; rebuild the selected compilation"
            }
            val witness = witnesses.singleOrNull { it.artifact == identity && it.compiler == compilation.compiler.get() }
            require(witness != null) { "compiler witness identity does not match $identity" }
            val outputs = compilation.classDirectories.files.map { it.canonicalFile }
            require(outputs.isNotEmpty() && outputs.all { it.isDirectory && (it in selectedRoots || hiltArtifactObservation.get()) }) {
                "missing compiler output for $identity; include and rebuild the selected compilation"
            }
            witness to outputs
        }
        val roots = classRoots.files.map { it.toPath() }.filter { path ->
            Files.exists(path) && (witnesses.any { witness -> witness.outputs.any {
                !it.path.startsWith("external/") && project.resolve(it.path).normalize() == path.toAbsolutePath().normalize()
            } } || containsClasses(path))
        }
        val classpath = dependencyClasspath.files.filter { it.exists() }.map { it.toPath() }
        val resources = serviceResourceRoots.files.filter { it.exists() }.map { it.toPath() }
        val generated = generatedClassRoots.files.map { it.toPath() }
        require(keepRuleMode.get() in setOf("strict", "lenient")) { "keepRuleMode must be strict or lenient" }
        val scanner = KeepRuleScanner(project, includePrivateMembers.get(), keepRuleMode.get() == "lenient")
        val excluded = excludedKeepRuleFiles.files.mapTo(mutableSetOf()) { it.canonicalFile.toPath() }
        val generatedRules = if (useVariantKeepRules.get()) generatedKeepRuleFiles.files.map { it.toPath() }
            .filter { it.toFile().canonicalFile.toPath() !in excluded } else emptyList()
        val existingGeneratedRules = AndroidKeepRules.existing(generatedRules, buildDirectory.get().asFile.toPath())
        val missingGeneratedRules = generatedRules - existingGeneratedRules.toSet()
        val ruleFiles = keepRuleFiles.files.filter { it.canonicalFile.toPath() !in excluded }.map { it.toPath() } + existingGeneratedRules
        // 지문을 뜰 include까지 찾는 스캔이다. 그래프에 쓸 규칙은 검증 구간 안에서 다시 읽는다.
        scanner.scan(ruleFiles)
        val files = roots.map { "classes" to it } + classpath.map { "classpath" to it } +
            generation?.files.orEmpty() +
            processorOutputs.files +
            resources.map { "service-resources" to it } + generated.map { "generated-classes" to it } +
            sourceDirectories.files.map { "source-watch" to it.toPath() } +
            resourceDirectories.files.map { "directory-watch" to it.toPath() } +
            buildInputFiles.files.map { "buildConfig" to it.toPath() } +
            buildFileWatches.files.map { "file-watch" to it.toPath() } +
            buildDirectoryWatches.files.map { "directory-watch" to it.toPath() } +
            buildLogicWatches.files.map { "build-logic-watch" to it.toPath() } +
            scanner.inputFiles.map { "keepRules" to it } + witnessPaths.map { "witness" to it } +
            listOfNotNull(baselineFile.orNull?.asFile?.toPath()?.let { "baseline" to it },
                manifestFile.orNull?.asFile?.toPath()?.let { "manifest" to it }) +
            androidResourceDirectories.files.map { "directory-watch" to it.toPath() } +
            missingGeneratedRules.map { "directory-watch" to requireNotNull(it.parent) }.distinct()
        val bindings = linkedMapOf<String, Path>()
        fun capture(observation: VerifiedCaptureScope): SnapshotProvenance {
            val requested = files.mapIndexed { index, (role, path) -> CaptureInput(path, role, "$role-$index") }
            val inputs = observation.captureAll(project, requested).onEachIndexed { index, captured ->
                if (captured.path.startsWith("external/")) bindings[captured.path] = requested[index].path.toFile().canonicalFile.toPath()
            } + InputFingerprint("options", "snapshot-options", ContentFingerprint.values(listOf(
                scope.get(), includeSourcePaths.get().toString(), includePrivateMembers.get().toString(), namespace.orNull.orEmpty(),
                keepRuleMode.get(), useVariantKeepRules.get().toString(), excluded.size.toString(),
            ) + if (hiltArtifactObservation.get()) listOf("hilt-artifact-observation", dev.kartograph.index.HiltClassTransforms.POLICY) else emptyList()))
            val provenance = SnapshotProvenance(inputs, witnesses)
            if (!hiltArtifactObservation.get() || compiledOutputs.all { (_, outputs) -> outputs.all { it in selectedRoots } }) return provenance
            bindCompilerInputs(provenance, bindings)
            return observeHiltArtifacts(provenance, bindings)
        }
        val indexCache = if (indexCacheEnabled.get()) ClassIndexCache(indexCacheDirectory.get().asFile.toPath()) else null
        beforeCapture?.invoke()
        val prepared = ContentFingerprint.withVerifiedCapture(::capture, indexCache) { observation, before ->
            val rules = scanner.rescan(ruleFiles)
            bindCompilerInputs(before, bindings)
            val compilerEvidence = bindCompilerEvidence(before, compilerEvidenceCandidates, bindings)
            compiledOutputs.forEach { (witness, outputs) ->
                require(outputs.all { output -> witness.outputs.any { recorded ->
                    val path = if (recorded.path.startsWith("external/")) bindings[recorded.path] else project.resolve(recorded.path)
                    path?.toFile()?.canonicalFile == output
                } }) { "compiler witness output does not match ${witness.artifact}" }
            }
            val verified = ProvenanceVerifier.verify(before, project, scope.get(), bindings)
            require(verified.status == "matched") {
                "snapshot compiler inputs are ${verified.status}: ${verified.reasons.joinToString()}; rebuild the selected compilations; " +
                    "class roots=${before.inputs.filter { it.role == "classes" }.map { it.path }.take(10)}; " +
                    "compiler outputs=${witnesses.flatMap { it.outputs }.map { it.path }.take(10)}"
            }
            val selectedSources = sourceFiles.files.map { file ->
                require(file.isFile && !Files.isSymbolicLink(file.toPath())) { "snapshot source inventory contains an unavailable file" }
                file.canonicalFile.toPath()
            }.toSet()
            val compilerSources = witnesses.flatMap { witness ->
                val compilerWitness = witness.compiler in setOf("javac", "kotlin")
                witness.inputs.filter { it.role == "sources" }.flatMap { input ->
                    val path = if (input.path.startsWith("external/")) bindings.getValue(input.path) else project.resolve(input.path)
                    val supported: (Path) -> Boolean = { candidate -> Files.isRegularFile(candidate) && candidate.fileName.toString().let { name ->
                        name.endsWith(".java") || witness.compiler == "kotlin" && name.endsWith(".kt")
                    } }
                    if (compilerWitness && Files.isDirectory(path))
                        Files.walk(path).use { entries -> entries.filter(supported).toList() }
                    else listOf(path).filter(supported)
                }
            }.map { it.toRealPath() }.toSet()
            require(selectedSources == compilerSources) { "snapshot source inventory does not match compiler units" }
            val indexed = observation.indexWithObservations(roots, classpath, resources, generated, indexCache)
            val compilerEnrichment = CompilerEvidenceIndexer.enrichWithCallPositions(indexed, roots, compilerEvidence,
                if (compilerEvidence.isEmpty()) null else CompilerEvidenceContext(project, scope.get(), before, bindings))
            val compilerFacts = compilerEnrichment.result
            val generationResult = if (generationReceipts.isEmpty()) null else dev.kartograph.index.GeneratedSourceIndexer.attribute(
                project, indexed, compilerFacts.graph, roots, before, scope.get(), generationReceipts, bindings)
            val graph = generationResult?.graph ?: compilerFacts.graph
            val generationEvidence = generationResult?.let { attributed ->
                val current = requireNotNull(generation)
                val observations = attributed.receipts.map { receipt -> dev.kartograph.core.GenerationConsumptionObservation(
                    requireNotNull(current.originContext), requireNotNull(current.currentContext), requireNotNull(current.invocation),
                    current.currentAttempt, requireNotNull(current.originBasis), requireNotNull(current.currentGenerationStatus),
                    dev.kartograph.core.GenerationDigests.inventory(receipt),
                    dev.kartograph.core.GenerationDigests.declarations(attributed.declarations.filter { it.generatorTask == receipt.task }, before)) }
                dev.kartograph.core.GenerationEvidence(attributed.receipts, attributed.declarations, observations)
                    .also { it.requireMatches(graph, before, scope.get()) }
            }
            val entryPoints = buildList {
                manifestFile.orNull?.asFile?.toPath()?.let { manifest ->
                    require(namespace.isPresent) { "snapshot manifest requires its Android namespace" }
                    // build 디렉터리를 project 밖으로 옮겨도 merged manifest는 같은 project의 build 출력이다.
                    addAll(AndroidManifestScanner(project, buildDirectory.get().asFile.toPath()).scan(manifest, namespace.get()))
                }
                androidResourceDirectories.files.filter { it.isDirectory }.forEach { directory ->
                    addAll(AndroidXmlScanner(project, buildDirectory.get().asFile.toPath(), namespace.orNull).scan(directory.toPath()))
                }
            }
            val retention = DefaultRetention.find(graph, entryPoints, rules, indexed.hierarchy,
                includePrivateMembers = includePrivateMembers.get(), lenientKeepRules = keepRuleMode.get() == "lenient")
            val baseline = baselineFile.orNull?.asFile?.toPath()?.let { BaselineCodec.parse(Files.readString(it)) }.orEmpty()
            val suppressed = graph.nodes.values.filter { Finding(it.id, it.location).fingerprint in baseline }
                .mapTo(mutableSetOf()) { it.id }
            val paths = if (includeSourcePaths.get()) SourcePathIndex.resolve(graph, project, selectedSources) else null
            // 경로만 옮기는 재조립이다. 콜백 사실 세 목록을 빠뜨리면 캡처 표식은 참인데 사실이 비어 콜백 간선이 사라진다.
            val located = if (paths == null) graph else relocateSnapshotSourcePaths(graph, paths.byNodeId)
            val outputObservations = dev.kartograph.index.ProcessorOutputIndexer.attribute(project, indexed, roots, processorOutputs.verify(scope.get()))
            val compilerLimitations = compilerEnrichment.limitations + scanner.diagnostics.map { "unknown-keep-rule: $it" } + buildList {
                if (retention.any { it.reason == dev.kartograph.core.RetentionReason.UNKNOWN_KEEP_RULE })
                    add("unknown-keep-rules: conservative retention because a keep rule or hierarchy is unresolved; not proof of reachability")
                if (!useVariantKeepRules.get() || excluded.isNotEmpty())
                    add("keep-rule-inputs-excluded: explicitly selected subset; omitted shrinker inputs are not assessed")
                if (compilerFacts.unmappedReferences > 0) add("compiler-evidence-unmapped-references: ${compilerFacts.unmappedReferences}")
                if (compilerFacts.outsideGraphReferences > 0) add("compiler-evidence-outside-graph: ${compilerFacts.outsideGraphReferences}")
                if (compilerFacts.shadowedReferences > 0) add("compiler-evidence-shadowed-references: ${compilerFacts.shadowedReferences}")
            }
            val resourceEvidence = androidResourceProducerArtifact.orNull?.let { producer ->
                namespace.orNull?.let { resourceNamespace ->
                    AndroidResourceSnapshotEvidence.capture(project, scope.get(), resourceNamespace,
                        androidMainResourceDirectories.files.map { it.toPath() }, producer, before, indexed, located)
                } ?: AndroidResourceSnapshotEvidence.Result(limitations =
                    listOf("android-resource-bindings-unavailable: namespace-unavailable"))
            } ?: AndroidResourceSnapshotEvidence.Result()
            val resourceProducerLimitations = ResourceProcessWitnesses.resourceLimitations(witnesses).filterNot {
                resourceEvidence.bindings != null && it == ResourceProcessWitnesses.INVENTORY_UNVERIFIED
            }
            val bindingReview = dev.kartograph.analysis.AndroidBindingReview.analyze(graph, indexed.hierarchy,
                dev.kartograph.index.AndroidBindingScanner.scan(graph, roots,
                    androidResourceDirectories.files.filter { it.isDirectory }.map { it.toPath() }, project,
                    buildRoot = buildDirectory.get().asFile.toPath()),
                retention)
            val limitations = (bindingReview.diagnostics + RuntimeLimitationScanner.scan(indexed, selectedSources) +
                generationResult?.limitations.orEmpty() + listOfNotNull(generation?.reason?.let { "generation-unverified: $it" }) +
                dev.kartograph.index.ProcessorOutputIndexer.limitations(outputObservations) +
                compilerLimitations + resourceProducerLimitations + resourceEvidence.limitations +
                paths?.limitations.orEmpty() + captureLimitations.get() +
                (if (before.transformations.isEmpty()) emptyList() else listOf(dev.kartograph.index.HiltClassTransforms.LIMITATION)) +
                if (missingGeneratedRules.isEmpty()) emptyList() else
                    listOf("missing-generated-keep-files: ${missingGeneratedRules.size}")).distinct().sorted()
            val snapshot = QuerySnapshot(located, retention, limitations,
                suppressed = suppressed, includePrivateMembers = includePrivateMembers.get(), revision = revision.orNull,
                scope = scope.get(), provenance = before, processorGenerations = compilerFacts.processorGenerations,
                processorOutputs = outputObservations, androidResourceEvidence = resourceEvidence.facts,
                androidResourceBindings = resourceEvidence.bindings, generationEvidence = generationEvidence)
            val content = AndroidResourceSnapshotEvidence.render(snapshot, snapshotMaximumBytes)
            SnapshotOutput(content, indexed, before, located)
        }
        val finalVerification = ProvenanceVerifier.verify(prepared.provenance, project, scope.get(), bindings)
        require(finalVerification.status == "matched") { "compiler inputs changed during snapshot capture" }
        require(safeArgsCapture?.invoke() == generation) { "generation evidence changed during snapshot capture" }
        val output = snapshotFile.get().asFile.toPath()
        val local = localBindingsFile.get().asFile.toPath()
        Files.createDirectories(requireNotNull(local.parent))
        Files.writeString(local, ExternalInputBindingsCodec.render(bindings.mapValues { it.value.toString() }))
        Files.createDirectories(requireNotNull(output.parent))
        Files.writeString(output, prepared.content)
        val graph = prepared.graph
        logger.lifecycle("kartograph ${scope.get()}: snapshot ${graph.nodeCount} nodes and ${graph.edgeCount} edges")
        val stats = prepared.indexed.statistics
        logger.info("kartograph index: classes=${stats.classFiles} hits=${stats.cacheHits} parsed=${stats.parsedClasses} " +
            "invalid=${stats.invalidEntries} writeFailures=${stats.writeFailures} unavailable=${stats.unavailableEntries}")
    }

    private data class SnapshotOutput(
        val content: String,
        val indexed: IndexedClasses,
        val provenance: SnapshotProvenance,
        val graph: CodeGraph,
    )

    /** compiler 출력은 원래 지문으로 남기고 선택 artifact와 검증된 관계만 별도로 기록한다. */
    private fun observeHiltArtifacts(provenance: SnapshotProvenance, bindings: Map<String, Path>): SnapshotProvenance {
        val project = projectDirectory.get().asFile.toPath()
        fun locate(input: InputFingerprint): Path = if (input.path.startsWith("external/")) bindings.getValue(input.path) else project.resolve(input.path)
        val classes = provenance.inputs.filter { it.role == "classes" }
        val outputs = provenance.witnesses.flatMap { it.outputs }.distinct()
        fun same(left: InputFingerprint, right: InputFingerprint) =
            left.sha256 == right.sha256 && locate(left).toRealPath() == locate(right).toRealPath()
        // 같은 root는 기존 witness로 검증한다. 합쳐진 resource 클래스는 별도 바이트 복사 관측이다.
        val selected = classes.filter { input -> outputs.none { same(it, input) } }
        val originals = provenance.witnesses.filter { it.compiler in setOf("javac", "kotlin") }
            .flatMap { it.outputs }.distinct().filter { output -> classes.none { same(output, it) } }
        val primary = dev.kartograph.index.HiltClassTransforms.primarySourceNames(provenance.witnesses
            .filter { it.compiler in setOf("javac", "kotlin") }.flatMap { it.inputs }.filter { it.role == "sources" }.map(::locate))
        val resources = provenance.witnesses.filter { it.compiler == "agp-process-resources" }.flatMap { it.outputs }
            .distinct().filter { output -> classes.none { same(output, it) } }
        val included = dev.kartograph.index.HiltClassTransforms.selectPassthroughRoots(selected.map(::locate), resources.map(::locate)).toSet()
        val passthrough = resources.filter { locate(it) in included }
        val changed = dev.kartograph.index.HiltClassTransforms.verify(originals.map(::locate), selected.map(::locate), primary, passthrough.map(::locate))
        require(changed.isNotEmpty()) { "selected artifact relocation has no supported Hilt transformation" }
        return provenance.copy(transformations = listOf(dev.kartograph.core.ClassTransformObservation(scope.get(), path,
            dev.kartograph.index.HiltClassTransforms.POLICY, originals, selected, changed, passthrough)))
    }

    /** Gradle input으로 선언된 managed 후보 중 완료 receipt가 지목한 문서만 반환한다. */
    private fun bindCompilerEvidence(provenance: SnapshotProvenance, candidates: List<Path>,
        bindings: MutableMap<String, Path>): List<Path> {
        val project = projectDirectory.get().asFile.toPath().toRealPath()
        val hashes = mutableMapOf<Path, String>()
        fun hash(path: Path): String = hashes.getOrPut(path) { ContentFingerprint.hashInput(path, "compilerEvidence") }
        return provenance.witnesses.flatMap { witness ->
            witness.compilerEvidence.filter { it.role == "compilerEvidence" }.map { receipt ->
                if (receipt.path.startsWith("external/")) {
                    val matches = candidates.filter { hash(it) == receipt.sha256 }
                    require(matches.size == 1) {
                        "compiler evidence binding is ${if (matches.isEmpty()) "missing" else "ambiguous"} for ${witness.artifact}; " +
                            "declare exactly the managed evidence output recorded by its completed receipt"
                    }
                    matches.single().also { bindings[receipt.path] = it }
                } else {
                    val declared = project.resolve(receipt.path).normalize()
                    require(declared.startsWith(project)) { "compiler evidence path is outside the project" }
                    val path = declared.toRealPath()
                    require(path.startsWith(project) && path in candidates && hash(path) == receipt.sha256) {
                        "compiler evidence does not match the managed output recorded by ${witness.artifact}"
                    }
                    path
                }
            }
        }
    }

    /** 후보 파일은 importer가 읽는 receipt 목록이 아니며 경로 binding에만 사용한다. */
    private fun compilerEvidenceCandidates(inputs: List<Path>): List<Path> {
        val declared = mutableListOf<Path>()
        fun add(path: Path) {
            declared.add(path)
            require(declared.size <= MAX_EVIDENCE_DOCUMENTS) { "compiler evidence inputs exceed the document limit" }
        }
        inputs.forEach { path ->
            require(!Files.isSymbolicLink(path)) { "symbolic compiler evidence inputs are not supported" }
            if (Files.isDirectory(path)) Files.list(path).use { entries ->
                val iterator = entries.iterator()
                while (iterator.hasNext()) add(iterator.next())
            } else add(path)
        }
        val distinct = declared.distinct()
        require(distinct.all { Files.isRegularFile(it) && !Files.isSymbolicLink(it) &&
            it.fileName.toString().endsWith(".tsv") }) { "compiler evidence inputs are invalid or exceed the document limit" }
        require(distinct.all { Files.size(it) <= CompilerEvidenceReader.MAX_BYTES }) {
            "compiler evidence input exceeds the document byte limit"
        }
        val candidates = distinct.map { it.toRealPath() }.sorted()
        require(candidates.sumOf(Files::size) <= QuerySnapshotCodec.MAX_BYTES) { "compiler evidence inputs exceed the total byte limit" }
        return candidates
    }

    private fun containsClasses(path: Path): Boolean = if (Files.isDirectory(path)) {
        Files.walk(path).use { files -> files.anyMatch { it.fileName.toString().endsWith(".class") } }
    } else path.fileName.toString().endsWith(".jar")

    private fun bindCompilerInputs(provenance: SnapshotProvenance, bindings: MutableMap<String, Path>) {
        // 자동 producer와 snapshot은 같은 순서의 설정 입력을 공유한다. 동일한 내용의 파일도 위치로 구분한다.
        val configuration = buildInputFiles.files.map { it.canonicalFile.toPath() }
        provenance.witnesses.forEach { witness ->
            val recorded = witness.inputs.filter { it.role == "buildConfig" }
            require(recorded.size == configuration.size) { "snapshot build configuration inventory does not match compiler inputs" }
            recorded.zip(configuration).forEach { (input, path) ->
                if (input.path.startsWith("external/")) bindings[input.path] = path
                else require(projectDirectory.get().asFile.toPath().resolve(input.path).toFile().canonicalFile.toPath() == path) {
                    "snapshot build configuration order does not match compiler inputs"
                }
            }
        }
        // compiler가 선언한 입력을 snapshot 전용 classpath보다 먼저 둔다. 같은 바이트의 JAR가 여러 위치에 있어도 compiler 쪽을 고른다.
        val project = projectDirectory.get().asFile.toPath()
        // resource producer witness는 res 디렉터리와 merged manifest를 기록한다. build 디렉터리가 project 밖이면 이들도 external이다.
        val resourceInputs = androidResourceDirectories.files + listOfNotNull(manifestFile.orNull?.asFile)
        val originalOutputs = compilations.get().flatMap { it.classDirectories.files }
        val groups = listOf(compilerInputFiles.files, sourceFiles.files, buildInputFiles.files, resourceInputs, classRoots.files, originalOutputs,
            dependencyClasspath.files).map { group -> group.map { it.canonicalFile.toPath() } }
        val binder = CompilerInputBinder(project, groups)
        val candidates = groups.flatten().distinct()
        provenance.witnesses.forEach { witness ->
            val taken = mutableSetOf<Path>()
            (witness.inputs + witness.outputs + witness.compilerEvidence)
                .filter { it.path.startsWith("external/") && it.role !in setOf("options", "buildConfig", "compilerEvidence") }.forEach { input ->
                    val located = if (CompilerDirectoryInput.hasIdentity(input.path)) {
                        candidates.filter { path -> input.path == "external/${CompilerDirectoryInput.slot(project, path)}" }
                    } else null
                    val selected = binder.bind(witness, input, located, taken)
                    taken.add(selected)
                    bindings[input.path] = selected
                }
        }
    }
}

private const val MAX_EVIDENCE_DOCUMENTS: Int = 256

/** compiler witness와 같은 build root에서 producer가 관리하는 evidence 디렉터리만 유도한다. */
internal fun managedCompilerEvidenceDirectory(witness: Path): Path? {
    val file = witness.toAbsolutePath().normalize()
    if (file.fileName?.toString() != "witness.json") return null
    val artifact = file.parent ?: return null
    val witnesses = artifact.parent ?: return null
    if (witnesses.fileName?.toString() != "witnesses") return null
    val kartograph = witnesses.parent ?: return null
    if (kartograph.fileName?.toString() != "kartograph") return null
    return kartograph.resolve("compiler-evidence").resolve(artifact.fileName.toString())
}

/** node source path만 옮기고 compiler evidence의 원본 identity와 captured-empty 상태를 보존한다. */
internal fun relocateSnapshotSourcePaths(graph: CodeGraph, paths: Map<NodeId, String>): CodeGraph {
    val relocated = CodeGraph(graph.nodes.values.map { node ->
        paths[node.id]?.let { path -> node.copy(location = node.location?.copy(path = path)) } ?: node
    }, graph.edges, graph.externalCalls, graph.serviceProviders, graph.enclosures,
        graph.callbackArguments, graph.parameterUses, graph.lambdaEscapes).preserveCompilerSourceUsesFrom(graph)
    val located = if (graph.compilerCallPositionsCaptured) relocated.withCompilerCallPositions(graph.locatedCompilerReferences) else relocated
    return located.withCompilerSourceFactsFrom(graph)
}
