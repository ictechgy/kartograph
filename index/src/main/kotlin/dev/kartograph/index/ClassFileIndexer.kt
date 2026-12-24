package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.ClassHierarchy
import dev.kartograph.core.EdgeOrigin
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.ExternalCall
import dev.kartograph.core.InvocationKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.GraphNode
import dev.kartograph.core.GeneratedSiblingNaming
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.LexicalEnclosure
import dev.kartograph.core.CallbackArgument
import dev.kartograph.core.ParameterUse
import dev.kartograph.core.LambdaEscape
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeKind
import dev.kartograph.core.SourceLocation
import dev.kartograph.core.Visibility
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.BitSet
import java.util.jar.JarFile
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.RecordComponentVisitor
import org.objectweb.asm.Type
import org.objectweb.asm.TypePath
import org.objectweb.asm.tree.MethodNode

/**
 * class root의 JVM 산출물을 읽어 구조와 instruction 관계로 된 코드 그래프를 만든다.
 *
 * @param cache 선택적 class 파싱 캐시다
 * @param callbackFacts 콜백 값 흐름 사실(`callbackArguments`·`parameterUses`·`lambdaEscapes`)을 모을지다. 이 사실은
 *   snapshot의 역방향 순회만 쓰므로 dead·graph·architecture처럼 바로 분석하는 명령은 꺼서 본문 값 흐름 분석 비용을 아낀다.
 *   캐시를 쓰면 항상 모은다 — 캐시 항목을 다른 명령이 재사용해도 사실을 잃지 않게 한다
 */
public class ClassFileIndexer(public val cache: ClassIndexCache? = null, callbackFacts: Boolean = true) {
    private val collectCallbacks: Boolean = callbackFacts || cache != null
    private var targetJdkHome: Path? = null

    /** 콜백 값 흐름 분석의 ASM 계산 한도다. 테스트가 한도 초과의 실패 원인을 재현할 때만 낮춘다. */
    internal var callbackLimits: AnalysisLimits = AnalysisLimits.UNBOUNDED

    /** runtime 값 분석의 ASM 계산 한도다. 테스트가 한도 초과의 계량 경로를 재현할 때만 낮춘다. */
    internal var runtimeLimits: AnalysisLimits = AnalysisLimits.UNBOUNDED

    /** 분석 SDK를 실행 JVM과 분리한다. 미지정 생성자는 기존 host-runtime 동작을 유지한다. */
    public constructor(targetJdkHome: Path, cache: ClassIndexCache? = null, callbackFacts: Boolean = true) :
        this(cache, callbackFacts) {
        this.targetJdkHome = targetJdkHome
    }

    /** 마지막 성공한 SDK 관측의 내용 지문이다. 전체 discovery·검증 비용은 hierarchyNanos에 포함된다. */
    public var targetJdkFingerprint: String? = null
        private set

    /**
     * 각 root를 재귀 탐색하고 JVM class name이 같은 중복 산출물은 첫 번째 것만 사용한다.
     * class 하나라도 깨졌으면 불완전한 그래프를 반환하지 않는다.
     */
    public fun index(classRoots: Iterable<Path>): CodeGraph = indexWithObservations(classRoots).graph

    /** 그래프와 runtime 관측값을 같은 class 방문에서 모아 후속 질의의 재파싱을 없앤다. */
    public fun indexWithObservations(classRoots: Iterable<Path>): IndexedClasses = indexWithObservations(classRoots, null)

    /** 명시된 dependency 입력을 함께 읽어 외부 상속과 runtime 모델의 문맥으로 사용한다. */
    public fun indexWithObservations(classRoots: Iterable<Path>, classpath: Iterable<Path>?): IndexedClasses =
        indexWithObservations(classRoots, classpath, emptyList())

    /** Java resource 입력의 ServiceLoader 등록도 같은 variant의 사실에 포함한다. */
    public fun indexWithObservations(classRoots: Iterable<Path>, classpath: Iterable<Path>?, serviceResources: Iterable<Path>): IndexedClasses =
        indexWithObservations(classRoots, classpath, serviceResources, emptyList())

    /** 생성 전용 컴파일 root의 명시적 출처를 사용하며, 중복 class는 선택된 첫 입력의 출처를 유지한다. */
    public fun indexWithObservations(
        classRoots: Iterable<Path>,
        classpath: Iterable<Path>?,
        serviceResources: Iterable<Path>,
        generatedClassRoots: Iterable<Path>,
    ): IndexedClasses = indexWithObservations(classRoots, classpath, serviceResources, generatedClassRoots, null)

    /** 내보내기에서 제외한 후보는 만들지 않고, 큰 fanout은 부분 선택 대신 전체 생략으로 보고한다. */
    public fun indexForGraphExport(
        classRoots: Iterable<Path>,
        classpath: Iterable<Path>? = null,
        serviceResources: Iterable<Path> = emptyList(),
        generatedClassRoots: Iterable<Path> = emptyList(),
        options: GraphExportIndexOptions = GraphExportIndexOptions(),
    ): GraphExportIndexResult {
        val limitations = mutableListOf<String>()
        val indexed = indexConfigured(classRoots, classpath, serviceResources, generatedClassRoots, null, options, limitations)
        return GraphExportIndexResult(indexed, limitations.distinct().sorted())
    }

    internal fun indexWithObservations(
        classRoots: Iterable<Path>,
        classpath: Iterable<Path>?,
        serviceResources: Iterable<Path>,
        generatedClassRoots: Iterable<Path>,
        observedJarDigests: ObservedJarDigestLookup?,
    ): IndexedClasses = indexConfigured(classRoots, classpath, serviceResources, generatedClassRoots,
        observedJarDigests, null, mutableListOf())

    /** 기존 인덱싱과 export 선택이 같은 class 파싱·소유권·관측을 공유하는 내부 경계다. */
    private fun indexConfigured(
        classRoots: Iterable<Path>, classpath: Iterable<Path>?, serviceResources: Iterable<Path>,
        generatedClassRoots: Iterable<Path>, observedJarDigests: ObservedJarDigestLookup?,
        exportOptions: GraphExportIndexOptions?, exportLimitations: MutableList<String>,
    ): IndexedClasses {
        val started = System.nanoTime()
        targetJdkFingerprint = null
        var classFiles = 0
        var cacheHits = 0
        var cacheMisses = 0
        var parsedClasses = 0
        var invalidEntries = 0
        var unavailableEntries = 0
        var writeFailures = 0
        var readNanos = 0L
        var cacheReadNanos = 0L
        var parseNanos = 0L
        var assemblyNanos = 0L
        var hierarchyNanos = 0L
        var runtimeNanos = 0L
        var cacheWriteNanos = 0L
        fun parse(bytes: ByteArray): ClassFacts = try {
            readFacts(ClassReader(bytes))
        } catch (error: ClassIndexingException) {
            // 메서드 값 흐름 분석의 한도 초과처럼 원인을 이미 밝힌 실패는 "invalid class file"로 덮지 않는다.
            throw error
        } catch (error: RuntimeException) {
            throw ClassIndexingException(INVALID_CLASS_FILE, error)
        }
        val roots = classRoots.toList()
        val generated = generatedClassRoots.toList()
        val markedRoots = if (generated.isEmpty()) emptySet() else try {
            val selected = roots.associateWith { it.toRealPath() }
            val marked = generated.mapTo(mutableSetOf()) { it.toRealPath() }
            if (!selected.values.containsAll(marked)) throw ClassIndexingException("generated class roots must also be supplied as class roots")
            selected.filterValues(marked::contains).keys
        } catch (error: IOException) {
            throw ClassIndexingException("class roots cannot be resolved; check the compiled inputs", error)
        }
        val factsByClass = linkedMapOf<String, ClassFacts>()
        val rootByClass = linkedMapOf<String, Int>()
        val declarationsByRoot = mutableListOf<Set<NodeId>>()
        val loader = cache?.let { CachedClassBatchLoader(it, ::parse) }
        val uncachedLoader = if (loader == null) UncachedClassBatchLoader(::parse) else null
        fun readMany(inputs: List<() -> ClassInput>): List<ClassFacts> {
            if (loader != null) {
                val loaded = loader.load(inputs)
                val measured = loaded.statistics
                classFiles += measured.classFiles
                cacheHits += measured.cacheHits
                cacheMisses += measured.cacheMisses
                parsedClasses += measured.parsedClasses
                invalidEntries += measured.invalidEntries
                unavailableEntries += measured.unavailableEntries
                writeFailures += measured.writeFailures
                readNanos += measured.readNanos
                cacheReadNanos += measured.cacheReadNanos
                parseNanos += measured.parseNanos
                cacheWriteNanos += measured.cacheWriteNanos
                return loaded.facts
            }
            val loaded = requireNotNull(uncachedLoader).load(inputs)
            readNanos += loaded.statistics.readNanos
            parseNanos += loaded.statistics.parseNanos
            classFiles += loaded.statistics.classFiles
            parsedClasses += loaded.statistics.parsedClasses
            return loaded.facts
        }
        try {
            roots.forEachIndexed { rootIndex, root ->
                val generatedInput = root in markedRoots
                val rootFacts = readRoot(root, ::readMany)
                declarationsByRoot += rootFacts.flatMap { facts -> facts.nodes.map { it.id } }.toSet()
                rootFacts.forEach { facts ->
                    val selected = if (generatedInput) facts.copy(nodes = facts.nodes.map { node ->
                        node.copy(synthesized = true, attributes = node.attributes + NodeAttribute.GENERATED_INPUT)
                    }) else facts
                    val previous = factsByClass.putIfAbsent(facts.internalName, selected)
                    if (previous == null) {
                        rootByClass[facts.internalName] = rootIndex
                    } else {
                        // 첫 root의 구현 선택은 유지하지만 shadowed class의 capture를 완전한 enum 근거로 쓰지 않는다.
                        factsByClass[facts.internalName] = previous.copy(nodes = previous.nodes.map { node ->
                            if (node.enumConstants == null) node else node.copy(enumConstants = null)
                        })
                    }
                }
            }
        } finally {
            loader?.close()
            uncachedLoader?.close()
        }
        if (factsByClass.isEmpty()) throw ClassIndexingException("no compiled declarations found; check class roots and build the project")
        val generatedSiblingNames = factsByClass.values.flatMapTo(mutableSetOf(), ClassFacts::generatedSiblingNames)
        factsByClass.values.filter { facts ->
            facts.nodes.any { node ->
                node.id == JvmNodeId.classId(facts.internalName) && node.annotations.any(GENERATED_MARKERS::contains)
            }
        }.forEach { facts -> generatedSiblingNames.add(facts.internalName) }
        // 이름의 '$'가 아니라 classfile의 실제 enclosing 관계만 전파한다.
        val enclosedClasses = factsByClass.values.groupBy(ClassFacts::enclosingClass)
        val pendingGenerated = ArrayDeque(generatedSiblingNames)
        while (pendingGenerated.isNotEmpty()) {
            enclosedClasses[pendingGenerated.removeFirst()].orEmpty().forEach { enclosed ->
                if (generatedSiblingNames.add(enclosed.internalName)) pendingGenerated.addLast(enclosed.internalName)
            }
        }
        val classFacts = PropertyAnnotationHolders.attach(factsByClass.values.map { facts ->
            if (facts.internalName in generatedSiblingNames) facts.asSynthesized() else facts
        })
        val assemblyStart = System.nanoTime()
        val enclosures = lexicalEnclosures(classFacts)
        val inheritedMembers = InheritedMemberReferences(classFacts)
        val graph = CodeGraph(
            nodes = classFacts.flatMap(ClassFacts::nodes),
            edges = classFacts.flatMap(ClassFacts::edges) +
                projectOverrideEdges(classFacts) +
                inheritedMembers.edges +
                inheritedInterfaceCallEdges(classFacts) +
                frameworkCallbackEdges(classFacts) +
                enclosingContainerEdges(classFacts),
            externalCalls = inheritedMembers.calls,
            serviceProviders = ServiceProviderScanner.scan(roots + serviceResources),
            enclosures = enclosures,
            callbackArguments = localCallbackArguments(classFacts, enclosures),
            parameterUses = classFacts.flatMap(ClassFacts::parameterUses),
            lambdaEscapes = localLambdaEscapes(classFacts, enclosures),
        )
        assemblyNanos = System.nanoTime() - assemblyStart
        val hierarchyStart = System.nanoTime()
        val targetHome = targetJdkHome
        val hierarchyIndexer = when {
            targetHome != null && observedJarDigests != null -> ClassHierarchyIndexer(targetHome, cache, observedJarDigests)
            targetHome != null -> ClassHierarchyIndexer(targetHome, cache)
            observedJarDigests != null -> ClassHierarchyIndexer(cache, observedJarDigests)
            else -> ClassHierarchyIndexer(cache)
        }
        val hierarchy = if (classpath != null || targetHome != null) {
            val referenced = graph.nodes.values.flatMap(GraphNode::supertypes) +
                if (targetHome != null) inheritedMembers.calls.map(ExternalCall::owner) else emptyList()
            hierarchyIndexer.index(classpath ?: emptyList(), referenced)
        } else ClassHierarchy.EMPTY
        hierarchyNanos = System.nanoTime() - hierarchyStart
        val runtimeStart = System.nanoTime()
        val (runtimeModeled, observations) = RuntimeValueAnalyzer.enrich(graph, classFacts, hierarchy, runtimeLimits)
        val android = AndroidFrameworkCallbacks.derive(runtimeModeled, hierarchy)
        // 파생 간선은 dispatch 보강의 재구성에 함께 넣는다(dispatch는 간선을 읽지 않는다). call 재해석은 dispatch가 읽으므로 먼저 반영한다.
        val modeled = android.withCalls(runtimeModeled)
        runtimeNanos = System.nanoTime() - runtimeStart
        val selectedRootByNode = classFacts.flatMap { facts -> facts.nodes.map { it.id to rootByClass.getValue(facts.internalName) } }.toMap()
        val selectedClasses = factsByClass.values.mapNotNull { facts ->
            facts.origin?.let { origin -> facts.internalName to SelectedClass(rootByClass.getValue(facts.internalName), origin) }
        }.toMap()
        val dispatchStart = System.nanoTime()
        val dispatchResult = when {
            exportOptions == null -> ExternalDispatchIndexer.enrichBounded(modeled, hierarchy, null, inheritedMembers.calls, android.edges)
            EdgeOrigin.DISPATCH_MODEL in exportOptions.excludedOrigins -> DispatchEnrichment(android.applyTo(modeled).graph, 0)
            else -> ExternalDispatchIndexer.enrichBounded(modeled, hierarchy, exportOptions.maximumDispatchCandidates,
                inheritedMembers.calls, android.edges)
        }
        if (dispatchResult.overLimitCalls > 0) exportLimitations +=
            "dispatch-candidates-over-limit: ${dispatchResult.overLimitCalls} call site(s) exceeded " +
                "${exportOptions!!.maximumDispatchCandidates} distinct targets; all candidates for those calls were omitted " +
                "(raise --dispatch-candidate-limit, or dispatchCandidateLimit in Gradle, to include them)"
        val declared = CallDeclarationIndexer(dispatchResult.graph, hierarchy).enrich()
        val expanded = if (exportOptions?.includeExternalStubs == true) externalStubs(declared, classFacts) else declared
        val selected = selectForGraphExport(expanded, exportOptions)
        if (exportOptions != null) dispatchCandidateLimitation(selected)?.let(exportLimitations::add)
        val dispatched = IndexedClasses(selected, observations, hierarchy, declarationsByRoot.toList(), selectedRootByNode)
        val dispatchNanos = System.nanoTime() - dispatchStart
        val statistics = IndexingStatistics(classFiles, cacheHits, cacheMisses, parsedClasses, invalidEntries, writeFailures,
            readNanos, cacheReadNanos, parseNanos, assemblyNanos, hierarchyNanos, runtimeNanos, cacheWriteNanos,
            System.nanoTime() - started, unavailableEntries,
            hierarchyIndexer.statistics.hierarchyJars, hierarchyIndexer.statistics.hierarchyCacheHits,
            hierarchyIndexer.statistics.hierarchyParsedJars, hierarchyIndexer.statistics.hierarchyInvalidEntries,
            hierarchyIndexer.statistics.hierarchyWriteFailures, hierarchyIndexer.statistics.hierarchyUnavailableEntries,
            dispatchNanos)
        targetJdkFingerprint = hierarchyIndexer.targetJdkFingerprint
        return IndexedClasses(dispatched.graph, observations, hierarchy, dispatched.declarationsByRoot, selectedRootByNode, statistics,
            inheritedMembers.calls.filter { it.target in graph.nodes &&
                (it.kind == InvocationKind.VIRTUAL || it.kind == InvocationKind.INTERFACE) }, android.derivation, selectedClasses)
    }

    /** 내보낸 그래프에 정적 dispatch 후보가 남아 있으면 그 수와 빼는 방법을 알린다. 후보를 실제 호출로 세지 않게 한다. */
    private fun dispatchCandidateLimitation(graph: CodeGraph): String? {
        val candidates = graph.edges.count { it.origin == EdgeOrigin.DISPATCH_MODEL }
        if (candidates == 0) return null
        return "dispatch-candidates-included: $candidates edge(s) are possible dispatch targets, not observed calls " +
            "(kind dispatchCandidate in NDJSON/CSV, origin dispatchModel in JSON); " +
            "omit them with --exclude-origin dispatchModel, or excludeOrigins in Gradle"
    }

    /** 전체 필터를 한 번 평가한 뒤 제거와 compiler 위치 상태가 없을 때만 정규화된 그래프를 재사용한다. */
    private fun selectForGraphExport(expanded: CodeGraph, exportOptions: GraphExportIndexOptions?): CodeGraph {
        if (exportOptions == null || exportOptions.excludedOrigins.isEmpty()) return expanded
        val edges = expanded.edges.filter { it.origin !in exportOptions.excludedOrigins }
        return if (edges.size == expanded.edgeCount && expanded.locatedCompilerReferences.isEmpty() &&
            !expanded.compilerCallPositionsCaptured) expanded else
            CodeGraph(expanded.nodes.values, edges,
                expanded.externalCalls, expanded.serviceProviders, expanded.enclosures,
                expanded.callbackArguments, expanded.parameterUses, expanded.lambdaEscapes)
    }

    /** 실제 classfile 참조의 identity만 복원한다. SDK 구현이나 source 위치를 만들어내지 않는다. */
    private fun externalStubs(graph: CodeGraph, facts: List<ClassFacts>): CodeGraph {
        val stubs = linkedMapOf<NodeId, GraphNode>()
        facts.forEach { fact -> fact.edges.forEach edgeLoop@ { edge ->
            if (edge.target in graph.nodes) return@edgeLoop
            val id = edge.target
            val owner = id.value.substringAfter(':').substringBefore('#')
            val member = id.value.substringAfter('#', "").substringBefore('(').substringBefore(':')
            val kind = when {
                id.value.startsWith("class:") -> if (edge.kind == EdgeKind.ANNOTATION) NodeKind.ANNOTATION_CLASS else NodeKind.CLASS
                id.value.startsWith("method:") -> if (member == "<init>") NodeKind.CONSTRUCTOR else NodeKind.METHOD
                id.value.startsWith("field:") -> NodeKind.FIELD
                else -> return@edgeLoop
            }
            val name = if (member.isEmpty()) owner.substringAfterLast('/') else member
            if (name.isNotEmpty()) stubs.putIfAbsent(id, GraphNode(id, name, kind, jvmSignature = id.value.substringAfter(':'),
                attributes = setOf(NodeAttribute.EXTERNAL_STUB)))
        } }
        val edges = sequence {
            yieldAll(graph.edges)
            facts.forEach { fact -> fact.edges.forEach { edge -> if (edge.target in stubs) yield(edge) } }
        }
        return CodeGraph(graph.nodes.values + stubs.values, edges.asIterable(), graph.externalCalls,
            graph.serviceProviders, graph.enclosures, graph.callbackArguments, graph.parameterUses, graph.lambdaEscapes)
    }

    private fun readRoot(root: Path, readMany: (List<() -> ClassInput>) -> List<ClassFacts>): List<ClassFacts> = when {
        root.isDirectory() -> readMany(discoverClassFiles(root).map { file ->
            { try {
                ClassInput(Files.readAllBytes(file), Files.getLastModifiedTime(file), root.relativize(file).invariantSeparatorsPathString)
            } catch (error: IOException) {
                throw ClassIndexingException("class file cannot be read", error)
            } }
        })
        root.isRegularFile() && root.fileName.toString().endsWith(".jar", ignoreCase = true) -> readJar(root, readMany)
        !root.exists() -> throw ClassIndexingException("class root does not exist; build the project before indexing")
        else -> throw ClassIndexingException("class root must be a class directory or JAR")
    }.filterNot { facts -> facts.internalName == "module-info" || facts.internalName.endsWith("/package-info") }

    private fun discoverClassFiles(root: Path): List<Path> {
        if (!root.isDirectory()) {
            throw ClassIndexingException("class root does not exist; build the project before indexing")
        }
        return try {
            Files.walk(root).use { paths ->
                paths.filter { path -> isClassFile(path) && !isVersionedDirectoryClass(root, path) }.sorted().toList()
            }
        } catch (error: IOException) {
            throw ClassIndexingException("class root cannot be read", error)
        }
    }

    private fun readJar(jar: Path, readMany: (List<() -> ClassInput>) -> List<ClassFacts>): List<ClassFacts> = try {
        JarFile(jar.toFile(), false).use { archive ->
            val entries = archive.classEntries { targetJdkHome?.let(TargetJdkHeaders::javaFeature) ?: Runtime.version().feature() }
            readMany(entries.map { entry ->
                { val modified = entry.time.takeIf { it >= 0 }?.let(FileTime::fromMillis) ?: Files.getLastModifiedTime(jar)
                    ClassInput(archive.readClassEntry(entry), modified, entry.name) }
            }).map { parsed ->
                // 일반 ZIP의 DOS timestamp는 2초 단위다. 더 정밀한 extra가 있어도 이 상한을 보수적으로 쓴다.
                val facts = parsed.copy(runtime = parsed.runtime.copy(modifiedPrecisionMillis = 2_000))
                if (jar.fileName.toString() == "R.jar") facts.asSynthesized() else facts
            }
        }
    } catch (error: IOException) {
        throw ClassIndexingException("class JAR cannot be read", error)
    } catch (error: ClassHierarchyIndexingException) {
        // multi-release 선택에 쓸 target JDK를 읽지 못했다. class 손상이 아니므로 원인을 그대로 알린다.
        throw error
    } catch (error: RuntimeException) {
        // 크기·분석 한도 초과처럼 원인을 이미 밝힌 실패는 "invalid class file"로 덮지 않는다.
        if (error is ClassIndexingException && error.message != INVALID_CLASS_FILE) throw error
        throw ClassIndexingException("invalid class file in class JAR", error)
    }

    // runtime 호출과 반환값 후보의 본문만 보관한다. 같은 reader를 재사용해 파일을 다시 읽지 않는다.
    private fun readFacts(reader: ClassReader): ClassFacts {
        val visitor = FactsVisitor()
        reader.accept(visitor, 0)
        val facts = visitor.facts()
        val methods = facts.calls.filter { RuntimeValueAnalyzer.requiresValueAnalysis(it) }.map { it.caller }.toSet()
        val finalOwner = facts.nodes.any { it.id == JvmNodeId.classId(facts.internalName) && JvmModifier.FINAL in it.jvmModifiers }
        val returns = facts.nodes.filter { node ->
            (JvmModifier.STATIC in node.jvmModifiers || JvmModifier.FINAL in node.jvmModifiers ||
                node.jvmVisibility == Visibility.PRIVATE || finalOwner) &&
                (node.id.value.endsWith(")Ljava/lang/String;") || node.id.value.endsWith(")Ljava/lang/Class;"))
        }.mapTo(mutableSetOf(), GraphNode::id)
        val writes = facts.fieldWriteMethods
        if (!collectCallbacks && methods.isEmpty() && returns.isEmpty() && writes.isEmpty()) return facts
        // 콜백 값 흐름은 모든 본문을 보므로 그때는 본문 전체를 한 번 읽고, runtime 분석용 본문은 그중 필요한 것만 보관한다.
        val bodies = linkedMapOf<NodeId, MethodNode>()
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                val id = JvmNodeId.methodId(facts.internalName, name, descriptor)
                if (!collectCallbacks && id !in methods && id !in returns && id !in writes) return null
                return MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions).also { bodies[id] = it }
            }
        }, ClassReader.SKIP_FRAMES)
        val withCallbacks = if (!collectCallbacks) facts else CallbackFactScanner.scan(facts.internalName, bodies.values.toList(), callbackLimits).let { callbacks ->
            facts.copy(callbackArguments = callbacks.arguments, parameterUses = callbacks.uses, lambdaEscapes = callbacks.escapes)
        }
        if (methods.isEmpty() && returns.isEmpty() && writes.isEmpty()) return withCallbacks
        return withCallbacks.copy(runtimeMethods = bodies.filterKeys(methods::contains).values.toList(),
            returnMethods = bodies.filterKeys(returns::contains).values.toList(),
            fieldMethods = bodies.filterKeys { it in writes || it in methods }.values.toList())
    }

    private fun isClassFile(path: Path): Boolean =
        Files.isRegularFile(path) && path.fileName.toString().endsWith(".class")
}

internal class FactsVisitor : ClassVisitor(Opcodes.ASM9) {
    private lateinit var internalName: String
    private var enclosingClass: String? = null
    // EnclosingMethod 속성의 감싼 메서드(초기화 문맥이면 class)다. 지역·익명 class에만 있다.
    private var enclosingDeclaration: NodeId? = null
    private var classAccess: Int = 0
    private var capturesEnumInventory = false
    private val enumConstants = mutableListOf<NodeId>()
    private var innerClassAccess: Int? = null
    private var sourceFile: String? = null
    private var lastSourceLocation: SourceLocation? = null
    private var sourceDebugMapper: SourceDebugMapper? = null
    private var sourceDebugPresent = false
    private var metadataValues: MetadataAnnotationValues? = null
    /** class에 Java·Kotlin `@Retention(SOURCE)`가 붙었는지다. 어노테이션 class일 때만 의미가 있다. */
    private var sourceRetention = false
    private val nodes = mutableListOf<GraphNode>()
    private val edges = mutableListOf<GraphEdge>()
    private val calls = mutableListOf<ExternalCall>()
    private val fieldWriteMethods = mutableSetOf<NodeId>()
    private val constantStringFields = mutableMapOf<NodeId, String>()
    private val classAnnotations = mutableSetOf<String>()
    private val supertypes = mutableSetOf<String>()
    private var nativeMethods = 0
    private var reflectionCalls = 0
    private var dynamicRegistrations = 0

    override fun visit(
        version: Int,
        access: Int,
        name: String,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>,
    ) {
        internalName = name
        classAccess = access
        // 상수별 익명 subclass와 Kotlin metadata의 enum-entry kind만으로 빈 enum을 확정하지 않는다.
        capturesEnumInventory = access and Opcodes.ACC_ENUM != 0 && superName == "java/lang/Enum"
        if (superName != null && superName != "java/lang/Object") supertypes += superName
        supertypes += interfaces
        if (superName != null && superName != "java/lang/Object") {
            edges += GraphEdge(JvmNodeId.classId(name), JvmNodeId.classId(superName), EdgeKind.INHERITANCE)
        }
        interfaces.forEach { interfaceName ->
            edges += GraphEdge(JvmNodeId.classId(name), JvmNodeId.classId(interfaceName), EdgeKind.INHERITANCE)
        }
        // 상속 자체는 위 간선에 이미 있으므로 지워진 타입 인자·bound만 선언 참조로 더한다.
        (signatureClassNames(signature) - supertypes - "java/lang/Object").forEach { target ->
            edges += GraphEdge(JvmNodeId.classId(name), JvmNodeId.classId(target), EdgeKind.REFERENCE)
        }
    }

    override fun visitSource(source: String?, debug: String?) {
        sourceFile = source?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf(String::isNotBlank)
        lastSourceLocation = null
        sourceDebugPresent = debug?.startsWith("SMAP") == true
        sourceDebugMapper = if (sourceDebugPresent) SourceDebugMapper.parse(debug, sourceFile) else null
    }

    override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
        if (name == internalName) {
            innerClassAccess = access
            if (outerName != null) enclosingClass = outerName
        }
    }

    override fun visitOuterClass(owner: String, name: String?, descriptor: String?) {
        enclosingClass = owner
        enclosingDeclaration = if (name != null && descriptor != null) JvmNodeId.methodId(owner, name, descriptor)
            else JvmNodeId.classId(owner)
    }

    override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
        val annotationName = annotationInternalName(descriptor)
        classAnnotations += annotationName
        edges += annotationEdge(JvmNodeId.classId(internalName), annotationName)
        if (descriptor == "Lkotlin/Metadata;") {
            return MetadataAnnotationValues().also { metadataValues = it }
        }
        val values = AnnotationValueVisitor(JvmNodeId.classId(internalName))
        if (descriptor !in RETENTION_ANNOTATIONS) return values
        return object : AnnotationVisitor(Opcodes.ASM9, values) {
            override fun visitEnum(name: String?, enumDescriptor: String?, value: String?) {
                if (name == "value" && value == "SOURCE" && enumDescriptor == RETENTION_ANNOTATIONS[descriptor]) sourceRetention = true
                super.visitEnum(name, enumDescriptor, value)
            }
        }
    }

    // class 타입 매개변수·bound·`extends`/`implements` 타입에 붙은 어노테이션이다.
    override fun visitTypeAnnotation(typeRef: Int, typePath: TypePath?, descriptor: String, visible: Boolean): AnnotationVisitor =
        usedAnnotation(JvmNodeId.classId(internalName), descriptor)

    // record component 어노테이션은 `@Target(RECORD_COMPONENT)`만 허용하면 class의 Record attribute에만 남는다(javac 확인).
    // compiler가 component마다 만드는 같은 이름·descriptor의 private field에서 잇는다. class에서 이으면 record class만 도달해도
    // 생성되지도 읽히지도 않는 component의 어노테이션까지 도달한다. field가 입력에 없으면 그래프 조립이 이 간선을 버린다.
    override fun visitRecordComponent(name: String, descriptor: String, signature: String?): RecordComponentVisitor {
        val componentField = JvmNodeId.fieldId(internalName, name, descriptor)
        return object : RecordComponentVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(annotationDescriptor: String, visible: Boolean): AnnotationVisitor =
                usedAnnotation(componentField, annotationDescriptor)

            override fun visitTypeAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(componentField, annotationDescriptor)
        }
    }

    override fun visitField(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        value: Any?,
    ): FieldVisitor {
        val fieldId = JvmNodeId.fieldId(internalName, name, descriptor)
        val enumConstant = access and Opcodes.ACC_ENUM != 0
        require(!enumConstant || capturesEnumInventory && descriptor == "L$internalName;") {
            "enum constant does not match its enum owner"
        }
        if (enumConstant) {
            require(fieldId !in enumConstants) { "duplicate enum constant field" }
            enumConstants += fieldId
        }
        if (value is String && descriptor == "Ljava/lang/String;" && access and Opcodes.ACC_STATIC != 0) {
            constantStringFields[fieldId] = value
        }
        val annotations = mutableSetOf<String>()
        edges += GraphEdge(JvmNodeId.classId(internalName), fieldId, EdgeKind.MEMBER)
        edges += GraphEdge(fieldId, JvmNodeId.classId(internalName), EdgeKind.REFERENCE)
        val references = linkedSetOf<String>()
        addDescriptorClassNames(descriptor, references)
        references.addAll(signatureClassNames(signature, typeOnly = true))
        references.remove(internalName)
        references.forEach { target ->
            edges += GraphEdge(fieldId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
        }
        return object : FieldVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(annotationDescriptor: String, visible: Boolean): AnnotationVisitor? {
                val annotationName = annotationInternalName(annotationDescriptor)
                annotations += annotationName
                edges += annotationEdge(fieldId, annotationName)
                return AnnotationValueVisitor(fieldId)
            }

            // field 타입(타입 인자·배열 원소·중첩 타입 포함)에 붙은 어노테이션이다.
            override fun visitTypeAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(fieldId, annotationDescriptor)

            override fun visitEnd() {
                nodes += GraphNode(
                    id = fieldId,
                    name = name,
                    kind = NodeKind.FIELD,
                    jvmSignature = fieldId.value.removePrefix("field:"),
                    location = sourceLocation(),
                    visibility = access.toVisibility(),
                    jvmVisibility = access.toVisibility(),
                    jvmModifiers = access.toJvmModifiers(),
                    attributes = buildSet {
                        if (value != null) add(NodeAttribute.COMPILE_TIME_CONSTANT)
                        if (enumConstant) add(NodeAttribute.ENUM_CONSTANT)
                    },
                    annotations = annotations,
                    synthesized = access.isSynthetic() || internalName.isAndroidGeneratedClass(),
                )
            }
        }
    }

    override fun visitMethod(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor {
        if (access and Opcodes.ACC_NATIVE != 0) nativeMethods++
        val methodId = JvmNodeId.methodId(internalName, name, descriptor)
        val annotations = mutableSetOf<String>()
        edges += GraphEdge(JvmNodeId.classId(internalName), methodId, EdgeKind.MEMBER)
        edges += GraphEdge(methodId, JvmNodeId.classId(internalName), EdgeKind.REFERENCE)
        if (name == "<clinit>") {
            edges += GraphEdge(JvmNodeId.classId(internalName), methodId, EdgeKind.REFERENCE)
        }
        val references = linkedSetOf<String>()
        addDescriptorClassNames(descriptor, references)
        references.addAll(signatureClassNames(signature))
        references.addAll(exceptions.orEmpty())
        references.remove(internalName)
        references.forEach { target ->
            edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
        }
        return object : MethodVisitor(Opcodes.ASM9) {
            private var firstLine: Int? = null
            private var currentLine: Int? = null
            private var callOrdinal = 0

            override fun visitAnnotationDefault(): AnnotationVisitor = AnnotationValueVisitor(methodId, JvmNodeId.classId(internalName))

            override fun visitAnnotation(annotationDescriptor: String, visible: Boolean): AnnotationVisitor? {
                val annotationName = annotationInternalName(annotationDescriptor)
                annotations += annotationName
                edges += annotationEdge(methodId, annotationName)
                return AnnotationValueVisitor(methodId)
            }

            override fun visitParameterAnnotation(
                parameter: Int,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor {
                // parameter annotation 타입 자체도 연결해 값 없는 어노테이션이 referenced class를 잃지 않게 한다.
                edges += annotationEdge(methodId, annotationInternalName(annotationDescriptor))
                return AnnotationValueVisitor(methodId)
            }

            // 반환·매개변수·throws·receiver·method 타입 매개변수와 bound의 타입에 붙은 어노테이션이다.
            override fun visitTypeAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(methodId, annotationDescriptor)

            // 본문의 `new`·cast·`instanceof`·method reference 등 명령 위치의 타입 어노테이션이다.
            override fun visitInsnAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(methodId, annotationDescriptor)

            // `catch` 매개변수 타입의 어노테이션이다.
            override fun visitTryCatchAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(methodId, annotationDescriptor)

            // 지역 변수·try-with-resources 변수 타입의 어노테이션이다.
            override fun visitLocalVariableAnnotation(
                typeRef: Int,
                typePath: TypePath?,
                start: Array<out Label>,
                end: Array<out Label>,
                index: IntArray,
                annotationDescriptor: String,
                visible: Boolean,
            ): AnnotationVisitor = usedAnnotation(methodId, annotationDescriptor)

            override fun visitLineNumber(line: Int, start: Label) {
                if (firstLine == null) firstLine = line
                currentLine = line
            }

            override fun visitMethodInsn(
                opcode: Int,
                owner: String,
                targetName: String,
                targetDescriptor: String,
                isInterface: Boolean,
            ) {
                val invocationKind = when (opcode) {
                    Opcodes.INVOKESTATIC -> InvocationKind.STATIC
                    Opcodes.INVOKESPECIAL -> InvocationKind.SPECIAL
                    Opcodes.INVOKEINTERFACE -> InvocationKind.INTERFACE
                    else -> InvocationKind.VIRTUAL
                }
                val call = ExternalCall(methodId, owner, targetName, targetDescriptor, invocationKind, sourceLocation(currentLine), callOrdinal++)
                calls += call
                if (owner == "java/lang/Class" && targetName == "forName") reflectionCalls++
                if (RuntimeLimitationScanner.isDynamicRegistration(owner, targetName)) dynamicRegistrations++
                edges += GraphEdge(
                    methodId,
                    call.target,
                    EdgeKind.CALL,
                    callSiteLines = callSiteLine(currentLine)?.let(::listOf).orEmpty(),
                )
                edges += GraphEdge(methodId, JvmNodeId.classId(owner), EdgeKind.REFERENCE)
            }

            override fun visitFieldInsn(opcode: Int, owner: String, targetName: String, targetDescriptor: String) {
                if (opcode == Opcodes.PUTSTATIC && targetDescriptor.startsWith("L")) fieldWriteMethods += methodId
                edges += GraphEdge(
                    methodId,
                    JvmNodeId.fieldId(owner, targetName, targetDescriptor),
                    EdgeKind.FIELD_ACCESS,
                )
                edges += GraphEdge(methodId, JvmNodeId.classId(owner), EdgeKind.REFERENCE)
            }

            override fun visitInvokeDynamicInsn(
                name: String,
                descriptor: String,
                bootstrapMethodHandle: Handle,
                vararg bootstrapMethodArguments: Any,
            ) {
                val ordinal = callOrdinal++
                addBootstrapCall(bootstrapMethodHandle, ordinal)
                // 만들어지는 functional interface·캡처 타입과 class 상수 인자는 다른 명령에 남지 않고 여기에만 있을 수 있다.
                val types = linkedSetOf<String>()
                addDescriptorClassNames(descriptor, types)
                // 인자로 넘기는 handle처럼 부트스트랩 handle의 signature도 JVM이 해석한다. 인자가 없는 varargs의 타입은 여기에만 남는다.
                addDescriptorClassNames(bootstrapMethodHandle.desc, types)
                addConstants(bootstrapMethodArguments.asList(), types, ordinal)
            }

            /**
             * [arguments]를 해석할 때 쓰이는 타입과 메서드를 이 명령의 참조로 잇는다. [types]에는 명령 자체의 타입을 미리 담는다.
             * JVM은 method handle을 해석할 때 descriptor의 타입까지 읽는다. 호출은 직접 인자와 안쪽 handle을 나눠 한 번씩만 세지만,
             * 타입은 부트스트랩과 모든 handle에서 모은다. 외부 class의 메서드라면 그 타입은 이 명령에만 남는다.
             */
            private fun addConstants(arguments: List<Any?>, types: MutableSet<String>, ordinal: Int) {
                val constants = ConstantReferences(arguments)
                val direct = arguments.filterIsInstance<Handle>()
                val nested = constants.handles - direct.toSet()
                constants.descriptors.forEach { addDescriptorClassNames(it, types) }
                (constants.bootstraps + constants.handles).forEach { addDescriptorClassNames(it.desc, types) }
                types.remove(internalName)
                types.forEach { target -> edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE) }
                direct.forEach { handle -> addHandle(handle, ordinal) }
                constants.bootstraps.forEach { handle -> addBootstrapCall(handle, ordinal) }
                nested.forEach { handle -> addHandle(handle, ordinal) }
            }

            private fun addBootstrapCall(handle: Handle, ordinal: Int) = addCall(handle, InvocationKind.BOOTSTRAP, ordinal)

            private fun addHandle(handle: Handle, ordinal: Int) {
                when (handle.tag) {
                    Opcodes.H_GETFIELD, Opcodes.H_GETSTATIC, Opcodes.H_PUTFIELD, Opcodes.H_PUTSTATIC -> {
                        edges += GraphEdge(
                            methodId,
                            JvmNodeId.fieldId(handle.owner, handle.name, handle.desc),
                            EdgeKind.FIELD_ACCESS,
                        )
                        edges += GraphEdge(methodId, JvmNodeId.classId(handle.owner), EdgeKind.REFERENCE)
                    }
                    Opcodes.H_INVOKESTATIC -> addCall(handle, InvocationKind.STATIC, ordinal)
                    Opcodes.H_INVOKEINTERFACE -> addCall(handle, InvocationKind.INTERFACE, ordinal)
                    Opcodes.H_INVOKEVIRTUAL -> addCall(handle, InvocationKind.VIRTUAL, ordinal)
                    Opcodes.H_INVOKESPECIAL, Opcodes.H_NEWINVOKESPECIAL -> addCall(handle, InvocationKind.SPECIAL, ordinal)
                }
            }

            private fun addCall(handle: Handle, kind: InvocationKind, ordinal: Int) {
                val call = ExternalCall(methodId, handle.owner, handle.name, handle.desc, kind, sourceLocation(currentLine), ordinal)
                calls += call
                edges += GraphEdge(methodId, call.target, EdgeKind.CALL)
                edges += GraphEdge(methodId, JvmNodeId.classId(handle.owner), EdgeKind.REFERENCE)
            }

            override fun visitTypeInsn(opcode: Int, type: String) {
                val targetTypes = if (type.startsWith('[')) descriptorClassNames(type) else setOf(type)
                targetTypes.forEach { target ->
                    edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
                }
            }

            override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
                type?.let { target ->
                    edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
                }
            }

            override fun visitMultiANewArrayInsn(descriptor: String, numDimensions: Int) {
                descriptorClassNames(descriptor).forEach { target ->
                    edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
                }
            }

            override fun visitLdcInsn(value: Any?) {
                if (value is Type && value.sort in setOf(Type.OBJECT, Type.ARRAY)) {
                    descriptorClassNames(value.descriptor).forEach { target ->
                        edges += GraphEdge(methodId, JvmNodeId.classId(target), EdgeKind.REFERENCE)
                    }
                } else if (value.isInvokingConstant()) {
                    addConstants(listOf(value), linkedSetOf(), callOrdinal++)
                }
            }

            override fun visitEnd() {
                nodes += GraphNode(
                    id = methodId,
                    name = name,
                    kind = if (name == "<init>") NodeKind.CONSTRUCTOR else NodeKind.METHOD,
                    jvmSignature = methodId.value.removePrefix("method:"),
                    location = sourceLocation(firstLine),
                    visibility = access.toVisibility(),
                    jvmVisibility = access.toVisibility(),
                    jvmModifiers = access.toJvmModifiers(),
                    annotations = annotations,
                    synthesized = access.isSynthetic() || name == "<clinit>" || internalName.isAndroidGeneratedClass(),
                )
            }
        }
    }

    override fun visitEnd() {
        val classId = JvmNodeId.classId(internalName)
        val effectiveClassAccess = innerClassAccess ?: classAccess
        nodes += GraphNode(
            id = classId,
            name = internalName.substringAfterLast('/'),
            kind = effectiveClassAccess.toNodeKind(),
            jvmSignature = internalName,
            location = sourceLocation(),
            visibility = effectiveClassAccess.toVisibility(),
            jvmVisibility = effectiveClassAccess.toVisibility(),
            jvmModifiers = effectiveClassAccess.toJvmModifiers().let { modifiers ->
                if (classAccess and Opcodes.ACC_FINAL != 0) modifiers + JvmModifier.FINAL
                else modifiers - JvmModifier.FINAL
            },
            annotations = classAnnotations,
            supertypes = supertypes,
            attributes = if (sourceRetention && classAccess and Opcodes.ACC_ANNOTATION != 0) {
                setOf(NodeAttribute.SOURCE_RETENTION_ANNOTATION)
            } else emptySet(),
            synthesized = effectiveClassAccess.isSynthetic() || internalName.isAndroidGeneratedClass(),
            enumConstants = if (capturesEnumInventory) enumConstants.sorted() else null,
        )
    }

    fun facts(): ClassFacts {
        val facts = ClassFacts(internalName, nodes, edges, enclosingClass,
            ClassRuntimeObservation(sourceLocation()?.path, FileTime.fromMillis(0),
                nativeMethods, reflectionCalls, dynamicRegistrations), calls, fieldWriteMethods = fieldWriteMethods,
            constantStringFields = constantStringFields, enclosingDeclaration = enclosingDeclaration)
        val metadata = metadataValues?.toMetadata() ?: return facts
        return KotlinMetadataEnricher.enrich(facts, metadata)
    }

    private fun annotationEdge(source: NodeId, annotationName: String): GraphEdge = GraphEdge(
        source,
        JvmNodeId.classId(annotationName),
        EdgeKind.ANNOTATION,
    )

    private fun annotationInternalName(descriptor: String): String = Type.getType(descriptor).internalName

    /**
     * 선언 어노테이션 목록 밖에서 class 파일이 기록한 어노테이션 사용(타입 어노테이션·record component)을 [source]에서
     * 어노테이션 class와 그 값이 가리키는 class로 잇는다. `TYPE_USE`·`TYPE_PARAMETER` 어노테이션 class는 이 attribute에만
     * 나타나므로, 잇지 않으면 쓰여도 도달 불가로 보인다. 노드의 `annotations` 목록에는 더하지 않는다. 그 목록은 JVM 선언
     * 어노테이션이고 keep 규칙의 `@Annotation` 조건과 framework 어노테이션 보존이 읽는다.
     */
    private fun usedAnnotation(source: NodeId, descriptor: String): AnnotationVisitor {
        edges += annotationEdge(source, annotationInternalName(descriptor))
        return AnnotationValueVisitor(source)
    }

    /**
     * 어노테이션 member 값으로 참조되는 class를 선언과 REFERENCE 간선으로 연결한다.
     * 중첩 어노테이션과 배열 값을 재귀적으로 따라가지만 값이 없는 primitive·문자열은 무시한다.
     */
    private inner class AnnotationValueVisitor(private val source: NodeId, private val defaultOwner: NodeId? = null) : AnnotationVisitor(Opcodes.ASM9) {
        override fun visit(name: String?, value: Any?) {
            if (value is Type) addTypeReference(value)
        }

        override fun visitEnum(name: String?, descriptor: String?, value: String?) {
            descriptor?.let { addReference(Type.getType(it).internalName) }
        }

        override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
            descriptor?.let { addReference(Type.getType(it).internalName) }
            return this
        }

        override fun visitArray(name: String?): AnnotationVisitor = this

        private fun addTypeReference(type: Type) {
            val elementType = if (type.sort == Type.ARRAY) type.elementType else type
            if (elementType.sort == Type.OBJECT) addReference(elementType.internalName)
        }

        private fun addReference(internalName: String) {
            edges += GraphEdge(source, JvmNodeId.classId(internalName), EdgeKind.REFERENCE)
            defaultOwner?.let { owner -> edges += GraphEdge(owner, JvmNodeId.classId(internalName), EdgeKind.REFERENCE) }
        }
    }

    /**
     * JVM `SourceFile` attribute는 임의 문자열이라 컴파일러나 후처리 도구가 절대경로를 남길 수 있다.
     * 그래프에 들어가기 전에 파일 이름 성분만 남겨, 보고서·교환 문서·baseline 지문 어디로도 빌드 기계의
     * 로컬 경로가 흘러가지 않게 한다. 남는 이름이 없으면 위치를 만들지 않는다.
     */
    private fun sourceLocation(line: Int? = null): SourceLocation? {
        val path = sourceFile ?: return null
        val normalized = line?.takeIf { it > 0 }
        // 같은 줄의 연속 instruction은 불변 위치를 공유한다. source 변경 때 비우며 한 개만 보관한다.
        return lastSourceLocation?.takeIf { it.path == path && it.line == normalized }
            ?: SourceLocation(path, normalized).also { lastSourceLocation = it }
    }

    /** 새 호출부 근거만 SMAP으로 확인한다. 같은 basename의 inline body도 caller 위치로 오인하지 않게 identity만 쓴다. */
    private fun callSiteLine(line: Int?): Int? {
        if (line == null || line !in 1..65535) return null
        if (!sourceDebugPresent) return if (sourceFile == null) null else line
        if (sourceDebugMapper?.isIdentity(line) != true) return null
        // primary SMAP의 output/input identity만 확정적인 caller 위치다. KotlinDebug stratum이나 inline 매핑은 추정하지 않는다.
        return line
    }
}

/** Kotlin SMAP에서 자기 source의 output/input identity만 저장하며 다른 위치로 재귀속하지 않는다. */
private class SourceDebugMapper private constructor(private val identityLines: BitSet) {
    fun isIdentity(outputLine: Int): Boolean = identityLines[outputLine]

    companion object {
        private const val MAX_DEBUG_BYTES = 1_048_576
        private const val MAX_MAPPED_LINES = 100_000
        private val linePattern = Regex("^(\\d+)#(\\d+)(?:,(\\d+))?:(\\d+)(?:,(\\d+))?$")
        private val rowSeparator = Regex("\\r?\\n")
        private val fileSeparator = Regex("\\s+")

        fun parse(debug: String?, ownSource: String?): SourceDebugMapper? {
            if (debug == null || debug.toByteArray(Charsets.UTF_8).size > MAX_DEBUG_BYTES || !debug.startsWith("SMAP")) return null
            val rows = debug.split(rowSeparator)
            val defaultStratum = rows.getOrNull(2)?.trimEnd('\r')?.takeIf(String::isNotBlank) ?: return null
            val files = mutableMapOf<Int, SmapFile>()
            val basenames = mutableMapOf<String, String>()
            val ambiguousBasenames = mutableSetOf<String>()
            // JVM line 범위만 저장한다. seen은 충돌/null도 세어 기존 mapped.size 예산을 보존한다.
            val seen = BitSet(65536)
            val identityLines = BitSet(65536)
            var mappedSize = 0
            var section = ""
            var hasStratum = false
            var activeStratum = false
            var index = 0
            while (index < rows.size) {
                val row = rows[index].trimEnd('\r')
                when (row) {
                    "*F" -> if (!hasStratum || activeStratum) section = "files"
                    "*L" -> if (!hasStratum || activeStratum) section = "lines"
                    "*E" -> break
                    else -> if (row.startsWith("*S ")) {
                        hasStratum = true
                        activeStratum = row.removePrefix("*S ") == defaultStratum
                        section = ""
                    } else when (section) {
                        "files" -> {
                            val tokens = row.removePrefix("+").trim().split(fileSeparator, limit = 3)
                            val id = tokens.firstOrNull()?.toIntOrNull() ?: return null
                            if (row.trimStart().startsWith("+")) {
                                if (index + 1 >= rows.size) return null
                                val fullPath = rows[++index].trimEnd('\r')
                                val logicalName = tokens.drop(1).joinToString(" ").substringAfterLast('/').substringAfterLast('\\')
                                val basename = logicalName.takeIf(String::isNotBlank) ?: fullPath.substringAfterLast('/').substringAfterLast('\\')
                                if (files.put(id, SmapFile(fullPath, basename)) != null) return null
                                val prior = basenames.putIfAbsent(basename, fullPath)
                                if (prior != null && prior != fullPath) ambiguousBasenames += basename
                            } else {
                                val fullPath = tokens.drop(1).joinToString(" ")
                                val basename = fullPath.substringAfterLast('/').substringAfterLast('\\').takeIf(String::isNotBlank) ?: return null
                                if (files.put(id, SmapFile(fullPath, basename)) != null) return null
                                val prior = basenames.putIfAbsent(basename, fullPath)
                                if (prior != null && prior != fullPath) ambiguousBasenames += basename
                            }
                        }
                        "lines" -> {
                            val match = linePattern.matchEntire(row) ?: return null
                            val inputStart = match.groupValues[1].toLongOrNull() ?: return null
                            val fileId = match.groupValues[2].toIntOrNull() ?: return null
                            val repeat = match.groupValues[3].takeIf(String::isNotEmpty)?.toLongOrNull() ?: 1L
                            val outputStart = match.groupValues[4].toLongOrNull() ?: return null
                            val outputIncrement = match.groupValues[5].takeIf(String::isNotEmpty)?.toLongOrNull() ?: 1L
                            val file = files[fileId] ?: return null
                            if (repeat < 1 || repeat > MAX_MAPPED_LINES || outputIncrement < 1 || mappedSize + repeat > MAX_MAPPED_LINES) return null
                            repeat(repeat.toInt()) { offset ->
                                val output = outputStart + offset.toLong() * outputIncrement
                                val input = inputStart + offset
                                if (output in 1..65535 && input in 1..65535 && file.basename !in ambiguousBasenames) {
                                    // SourceLocation 생성이 거부하던 잘못된 입력은 ownSource가 없어도 거부한다.
                                    require(file.basename.isNotBlank()) { "source path must not be blank" }
                                    val outputLine = output.toInt()
                                    val identity = file.basename == ownSource && input == output
                                    if (!seen[outputLine]) {
                                        seen.set(outputLine)
                                        mappedSize++
                                        if (identity) identityLines.set(outputLine)
                                    } else if (!identity) {
                                        // 한 번 충돌하거나 비identity였던 위치는 이후 identity로 복구하지 않는다.
                                        identityLines.clear(outputLine)
                                    }
                                }
                            }
                        }
                    }
                }
                index++
            }
            return SourceDebugMapper(identityLines)
        }

        private data class SmapFile(val fullPath: String, val basename: String)
    }
}

internal data class ClassFacts(
    val internalName: String,
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
    val enclosingClass: String? = null,
    val runtime: ClassRuntimeObservation = ClassRuntimeObservation(),
    val calls: List<ExternalCall> = emptyList(),
    val runtimeMethods: List<MethodNode> = emptyList(),
    val returnMethods: List<MethodNode> = emptyList(),
    val fieldWriteMethods: Set<NodeId> = emptySet(),
    val fieldMethods: List<MethodNode> = emptyList(),
    val constantStringFields: Map<NodeId, String> = emptyMap(),
    /** classfile `EnclosingMethod`가 가리킨 감싼 선언이다. 이름 붙은 중첩 class·최상위 class는 null이다. */
    val enclosingDeclaration: NodeId? = null,
    /** 이 class 본문에서 람다 값이 호출 인자로 넘어간 관측 사실이다. 지역 class 여부는 조립 단계에서 거른다. */
    val callbackArguments: List<CallbackArgument> = emptyList(),
    /** 이 class 메서드의 콜백일 수 있는 파라미터 쓰임이다. */
    val parameterUses: List<ParameterUse> = emptyList(),
    /** 이 class 본문에서 람다 값이 호출 인자가 아닌 방식으로 쓰인 관측 사실이다. */
    val lambdaEscapes: List<LambdaEscape> = emptyList(),
    /** 이번 실행이 이 사실을 읽은 물리 class다. 읽는 쪽이 붙이며 파서와 캐시는 모른다. */
    val origin: ClassOrigin? = null,
) {
    // 내부 입력 상수가 디버그·예외 문자열에 섞이지 않게 한다.
    override fun toString(): String = "class-facts"
}

private const val INVALID_CLASS_FILE = "invalid class file"

// CLASS-retention 생성 marker는 이름만 닮은 사용자 선언을 숨기지 않는다.
private val GENERATED_MARKERS = setOf(
    "dagger/internal/DaggerGenerated",
    "dagger/hilt/codegen/OriginatingElement",
    "dagger/hilt/processor/internal/aggregateddeps/AggregatedDeps",
    "dagger/hilt/internal/componenttreedeps/ComponentTreeDeps",
    "dagger/hilt/internal/aggregatedroot/AggregatedRoot",
    "dagger/hilt/internal/processedrootsentinel/ProcessedRootSentinel",
)

private fun ClassFacts.asSynthesized(): ClassFacts = copy(
    nodes = nodes.map { node -> node.copy(synthesized = true) },
)

private fun ClassFacts.generatedSiblingNames(): Set<String> {
    val annotations = nodes.firstOrNull { node -> node.id == JvmNodeId.classId(internalName) }?.annotations.orEmpty()
    return GeneratedSiblingNaming.candidatesFor(internalName, annotations)
}

private fun projectOverrideEdges(classFacts: List<ClassFacts>): List<GraphEdge> {
    val factsByName = classFacts.associateBy(ClassFacts::internalName)
    val methodsByOwner = classFacts.associate { facts ->
        facts.internalName to facts.nodes.filter(GraphNode::isOverrideCandidate)
            .mapNotNull { node -> node.memberSignature?.let { signature -> signature to node } }
            .toMap()
    }
    return classFacts.flatMap { implementation ->
        val implementationMethods = methodsByOwner.getValue(implementation.internalName)
        implementation.projectSupertypes(factsByName).flatMap { supertype ->
            val superMethods = methodsByOwner[supertype].orEmpty()
            implementationMethods.mapNotNull { (signature, method) ->
                val superMethod = superMethods[signature]?.takeIf { candidate ->
                    candidate.isVisibleToImplementation(supertype, implementation.internalName)
                } ?: return@mapNotNull null
                GraphEdge(superMethod.id, method.id, EdgeKind.OVERRIDE)
            }
        }
    }
}

/**
 * 하위 인터페이스를 수신 타입으로 부른 상속 추상 메서드를 JVM 해석 결과인 선언으로 잇는다.
 *
 * `invokeinterface Sub.m`의 `Sub`가 `m`을 선언하지 않으면 `Sub#m` 정점이 없어 CALL 간선이 사라진다. dispatch 모델은
 * 구현 후보만 잇고 추상 선언 자신은 잇지 않으므로, 상위 인터페이스의 추상 선언(예: Retrofit 서비스 메서드)에서 역방향
 * 순회가 이 호출자에 닿지 못한다. JVM 인터페이스 메서드 해석(JVMS §5.4.3.4)이 고르는 최대 특수 상위 인터페이스
 * 선언으로 CALL 간선을 더해, 선언 타입으로 부른 것과 같은 간선을 만든다. 추상 선언만 잇는다 — default 메서드는
 * dispatch 모델이 이미 후보로 잇는다. 외부 호출 사실은 그대로 두어 실행 대상 해석(`external-dispatch`)은 바뀌지 않는다.
 * `java/lang/Object` 공개 메서드는 인터페이스 해석이 Object를 먼저 고르므로 제외한다.
 */
private fun inheritedInterfaceCallEdges(classFacts: List<ClassFacts>): List<GraphEdge> {
    val factsByName = classFacts.associateBy(ClassFacts::internalName)
    val typeNodes = classFacts.mapNotNull { facts -> facts.nodes.firstOrNull { it.id == JvmNodeId.classId(facts.internalName) } }
        .associateBy { it.id.value.removePrefix("class:") }
    val methods = classFacts.flatMap(ClassFacts::nodes).associateBy(GraphNode::id)
    // 관련된 unresolved interface 호출만 먼저 묶어, 대형 그래프의 unrelated edge에는 key 객체를 만들지 않는다.
    val relevantCalls = linkedMapOf<NodeId, MutableMap<NodeId, MutableList<ExternalCall>>>()
    classFacts.forEach { facts ->
        facts.calls.forEach { call ->
            if (call.kind != InvocationKind.INTERFACE || typeNodes[call.owner]?.kind != NodeKind.INTERFACE || call.target in methods ||
                call.name + call.descriptor in OBJECT_PUBLIC_METHODS) return@forEach
            relevantCalls.getOrPut(call.caller) { linkedMapOf() }
                .getOrPut(call.target) { mutableListOf() }
                .add(call)
        }
    }
    if (relevantCalls.isEmpty()) return emptyList()

    // 실제 BYTECODE CALL 사실도 위의 caller/target 집합에 맞는 것만 보존한다. bootstrap CALL은 호출 후보를 만들지 않는다.
    val directBytecodeCalls = linkedMapOf<NodeId, MutableMap<NodeId, MutableList<GraphEdge>>>()
    classFacts.forEach { facts ->
        facts.edges.forEach { edge ->
            if (edge.kind != EdgeKind.CALL || edge.origin != EdgeOrigin.BYTECODE) return@forEach
            val targets = relevantCalls[edge.source] ?: return@forEach
            if (edge.target !in targets) return@forEach
            directBytecodeCalls.getOrPut(edge.source) { linkedMapOf() }
                .getOrPut(edge.target) { mutableListOf() }
                .add(edge)
        }
    }
    val ancestors = mutableMapOf<String, Set<String>>()
    fun ancestorsOf(name: String): Set<String> = ancestors.getOrPut(name) { factsByName[name]?.projectSupertypes(factsByName).orEmpty() }
    val derived = mutableListOf<GraphEdge>()
    relevantCalls.forEach { (caller, targets) ->
        targets.forEach { (target, calls) ->
            val call = calls.first()
            val declarations = ancestorsOf(call.owner).mapNotNull { owner ->
                methods[JvmNodeId.methodId(owner, call.name, call.descriptor)]?.takeIf(GraphNode::isOverrideCandidate)
            }
            val owners = declarations.map { it.id.value.removePrefix("method:").substringBefore('#') }
            // 다른 후보의 상위 인터페이스인 선언은 가려진다(최대 특수 선언만 남긴다).
            val specific = declarations.filterIndexed { index, _ -> owners.none { other -> owners[index] in ancestorsOf(other) } }
            if (specific.any { JvmModifier.ABSTRACT !in it.jvmModifiers } || specific.isEmpty()) return@forEach

            val direct = directBytecodeCalls[caller]?.get(target).orEmpty()
            val weight = direct.sumOf(GraphEdge::weight).takeIf { it > 0 } ?: calls.size
            val lines = direct.flatMap(GraphEdge::callSiteLines).distinct().sorted()
            specific.forEach { declaration ->
                derived += GraphEdge(caller, declaration.id, EdgeKind.CALL, weight = weight, callSiteLines = lines)
            }
        }
    }
    return derived
}

/** 인터페이스 메서드 해석이 상위 인터페이스보다 먼저 고르는 `java/lang/Object` 공개 인스턴스 메서드다. */
private val OBJECT_PUBLIC_METHODS = setOf(
    "equals(Ljava/lang/Object;)Z", "hashCode()I", "toString()Ljava/lang/String;", "getClass()Ljava/lang/Class;",
    "notify()V", "notifyAll()V", "wait()V", "wait(J)V", "wait(JI)V",
)

private fun frameworkCallbackEdges(classFacts: List<ClassFacts>): List<GraphEdge> {
    val factsByName = classFacts.associateBy(ClassFacts::internalName)
    return classFacts.flatMap { facts ->
        if (facts.projectSupertypes(factsByName).none(RUNTIME_CALLBACK_TYPES::contains)) return@flatMap emptyList()
        val classId = JvmNodeId.classId(facts.internalName)
        facts.nodes.filter(GraphNode::isRuntimeCallbackMember)
            .map { member -> GraphEdge(classId, member.id, EdgeKind.REFERENCE, origin = EdgeOrigin.RUNTIME_MODEL) }
    }
}

/**
 * 지역·익명 class의 `EnclosingMethod`를 어휘적 소속 사실로 모은다.
 * 감싼 메서드 정점이 그래프에 없으면(분석 입력 밖·생략된 멤버) 소유 class로 넓혀 소속을 잃지 않는다.
 * 넓힌 결과도 없으면 CodeGraph가 버린다. 이름의 `$`는 해석하지 않는다.
 */
private fun lexicalEnclosures(classFacts: List<ClassFacts>): List<LexicalEnclosure> {
    val declared = classFacts.flatMapTo(mutableSetOf()) { facts -> facts.nodes.map(GraphNode::id) }
    return classFacts.mapNotNull { facts ->
        val enclosing = facts.enclosingDeclaration ?: return@mapNotNull null
        val resolved = if (enclosing in declared || !enclosing.value.startsWith("method:")) enclosing
            else JvmNodeId.classId(enclosing.value.removePrefix("method:").substringBefore('#'))
        LexicalEnclosure(JvmNodeId.classId(facts.internalName), resolved)
    }
}

/**
 * 람다로 넘어간 값 중 지역·익명 class 인스턴스와 invokedynamic 람다만 남긴다. `new Foo()`처럼 이름 붙은 class의
 * 객체를 넘긴 호출은 콜백 전달이 아니므로 버린다. 지역 class 여부는 이름이 아니라 `EnclosingMethod` 사실로 판단한다.
 */
private fun localCallbackArguments(classFacts: List<ClassFacts>, enclosures: List<LexicalEnclosure>): List<CallbackArgument> {
    val isLambda = lambdaPredicate(enclosures)
    return classFacts.flatMap(ClassFacts::callbackArguments).filter { isLambda(it.lambda) }
}

/** 두 람다 사실 목록이 같은 기준을 쓰도록 한 곳에 둔다. 한쪽만 걸러지면 빠져나감을 잃은 전달이 bound가 될 수 있다. */
private fun lambdaPredicate(enclosures: List<LexicalEnclosure>): (NodeId) -> Boolean {
    val localClasses = enclosures.mapTo(mutableSetOf(), LexicalEnclosure::localClass)
    return { lambda -> lambda.value.startsWith("method:") || lambda in localClasses }
}

/** [localCallbackArguments]와 같은 기준으로 람다의 빠져나감 사실을 거른다. */
private fun localLambdaEscapes(classFacts: List<ClassFacts>, enclosures: List<LexicalEnclosure>): List<LambdaEscape> {
    val isLambda = lambdaPredicate(enclosures)
    return classFacts.flatMap(ClassFacts::lambdaEscapes).filter { isLambda(it.lambda) }
}

// 중첩 class의 사용 사실만으로는 바깥 container가 죽어 보이지 않게 실제 enclosing 관계를 참조로 연결한다.
private fun enclosingContainerEdges(classFacts: List<ClassFacts>): List<GraphEdge> = classFacts.mapNotNull { facts ->
    val enclosingClass = facts.enclosingClass
    if (enclosingClass == null || enclosingClass == facts.internalName) return@mapNotNull null
    GraphEdge(JvmNodeId.classId(facts.internalName), JvmNodeId.classId(enclosingClass), EdgeKind.REFERENCE)
}

private fun ClassFacts.projectSupertypes(factsByName: Map<String, ClassFacts>): Set<String> {
    val directSupertypes = nodes.firstOrNull { node -> node.id == JvmNodeId.classId(internalName) }
        ?.supertypes.orEmpty()
    val pending = ArrayDeque(directSupertypes)
    return buildSet {
        while (pending.isNotEmpty()) {
            val supertype = pending.removeFirst()
            if (!add(supertype)) continue
            factsByName[supertype]?.nodes
                ?.firstOrNull { node -> node.id == JvmNodeId.classId(supertype) }
                ?.supertypes
                ?.let(pending::addAll)
        }
    }
}

private val GraphNode.memberSignature: String?
    get() = jvmSignature?.substringAfter('#', missingDelimiterValue = "")?.takeIf(String::isNotEmpty)

private fun GraphNode.isOverrideCandidate(): Boolean =
    kind == NodeKind.METHOD && jvmVisibility != Visibility.PRIVATE && JvmModifier.STATIC !in jvmModifiers

private fun GraphNode.isVisibleToImplementation(owner: String, implementation: String): Boolean =
    jvmVisibility != Visibility.PACKAGE_PRIVATE || owner.substringBeforeLast('/') == implementation.substringBeforeLast('/')

private fun GraphNode.isRuntimeCallbackMember(): Boolean =
    kind in RUNTIME_CALLBACK_MEMBER_KINDS &&
        jvmVisibility != Visibility.PRIVATE &&
        JvmModifier.STATIC !in jvmModifiers

private val RUNTIME_CALLBACK_TYPES = setOf(
    "android/hardware/camera2/CameraCaptureSession\$CaptureCallback",
    "android/hardware/camera2/CameraCaptureSession\$StateCallback",
    "android/hardware/camera2/CameraDevice\$StateCallback",
    "android/hardware/camera2/CameraManager\$AvailabilityCallback",
    "android/webkit/WebViewClient",
    "androidx/lifecycle/ViewModel",
    "androidx/lifecycle/ViewModelProvider\$Factory",
    "org/objectweb/asm/tree/analysis/Interpreter",
    "org/objectweb/asm/AnnotationVisitor",
    "org/objectweb/asm/ClassVisitor",
    "org/objectweb/asm/FieldVisitor",
    "org/objectweb/asm/MethodVisitor",
)

private val RUNTIME_CALLBACK_MEMBER_KINDS = setOf(NodeKind.CONSTRUCTOR, NodeKind.METHOD)

/** retention meta-annotation descriptor와 그 `value` enum descriptor다(Java·Kotlin). */
private val RETENTION_ANNOTATIONS = mapOf(
    "Ljava/lang/annotation/Retention;" to "Ljava/lang/annotation/RetentionPolicy;",
    "Lkotlin/annotation/Retention;" to "Lkotlin/annotation/AnnotationRetention;",
)

private fun Int.isSynthetic(): Boolean = this and Opcodes.ACC_SYNTHETIC != 0

internal fun descriptorClassNames(descriptor: String): Set<String> = buildSet {
    addDescriptorClassNames(descriptor, this)
}

private fun addDescriptorClassNames(descriptor: String, destination: MutableSet<String>) {
    if (descriptor.startsWith('(')) {
        Type.getArgumentTypes(descriptor).forEach { type -> destination.addDescriptorType(type) }
        destination.addDescriptorType(Type.getReturnType(descriptor))
    } else {
        destination.addDescriptorType(Type.getType(descriptor))
    }
}

private fun MutableSet<String>.addDescriptorType(type: Type) {
    val elementType = if (type.sort == Type.ARRAY) type.elementType else type
    if (elementType.sort == Type.OBJECT) add(elementType.internalName)
}

// Class.forName 인자 binary name이나 배열 descriptor를 internal name으로 바꾼다. class 이름이 아니면 무시한다.
private fun String.isAndroidGeneratedClass(): Boolean {
    val simpleName = substringAfterLast('/')
    return simpleName == "BuildConfig" || simpleName == "BR" || simpleName == "R" ||
        simpleName.startsWith("R$") || simpleName == "Manifest" || simpleName.startsWith("Manifest$")
}

private fun Int.toJvmModifiers(): Set<JvmModifier> = buildSet {
    if (this@toJvmModifiers and Opcodes.ACC_FINAL != 0) add(JvmModifier.FINAL)
    if (this@toJvmModifiers and Opcodes.ACC_ABSTRACT != 0) add(JvmModifier.ABSTRACT)
    if (this@toJvmModifiers and Opcodes.ACC_SYNTHETIC != 0) add(JvmModifier.SYNTHETIC)
    if (this@toJvmModifiers and Opcodes.ACC_NATIVE != 0) add(JvmModifier.NATIVE)
    if (this@toJvmModifiers and Opcodes.ACC_STATIC != 0) add(JvmModifier.STATIC)
}

private fun Int.toNodeKind(): NodeKind = when {
    this and Opcodes.ACC_ANNOTATION != 0 -> NodeKind.ANNOTATION_CLASS
    this and Opcodes.ACC_ENUM != 0 -> NodeKind.ENUM
    this and Opcodes.ACC_INTERFACE != 0 -> NodeKind.INTERFACE
    else -> NodeKind.CLASS
}

private fun Int.toVisibility(): Visibility = when {
    this and Opcodes.ACC_PUBLIC != 0 -> Visibility.PUBLIC
    this and Opcodes.ACC_PROTECTED != 0 -> Visibility.PROTECTED
    this and Opcodes.ACC_PRIVATE != 0 -> Visibility.PRIVATE
    else -> Visibility.PACKAGE_PRIVATE
}
