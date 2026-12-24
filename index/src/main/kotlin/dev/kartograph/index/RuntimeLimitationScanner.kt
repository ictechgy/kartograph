package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.ClassHierarchy
import dev.kartograph.core.CallResolution
import dev.kartograph.core.InvocationKind
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeId
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** 같은 class 방문에서 얻은 그래프와 후속 runtime 질의의 관측값이다. */
public class IndexedClasses internal constructor(
    public val graph: CodeGraph,
    internal val observations: List<ClassRuntimeObservation>,
    public val hierarchy: ClassHierarchy = ClassHierarchy.EMPTY,
    public val declarationsByRoot: List<Set<NodeId>> = emptyList(),
    public val selectedRootByNode: Map<NodeId, Int> = emptyMap(),
    public val statistics: IndexingStatistics = IndexingStatistics(),
    /** 공개 externalCalls에서 제거된 내부 virtual/interface opcode를 재보강 때 재사용한다. */
    private val projectCalls: List<dev.kartograph.core.ExternalCall> = emptyList(),
    private val androidDerivation: AndroidFrameworkDerivation = AndroidFrameworkDerivation(),
    /**
     * class 내부 이름마다 그래프의 사실이 나온 root 순번과 물리 class다. 출처 검증은 이름으로 파일을 다시 고르지 않고 이 선택만 쓴다.
     * 관측 없이 만든 값에는 비어 있어 어떤 출처도 확정하지 않는다.
     */
    internal val selectedClasses: Map<String, SelectedClass> = emptyMap(),
) {
    /** 1회 파싱한 그래프에 dependency header를 보강하며 관측값과 호출 위치는 재사용한다. */
    public fun withHierarchy(hierarchy: ClassHierarchy): IndexedClasses {
        val android = AndroidFrameworkCallbacks.enrich(androidDerivation.removeFrom(graph), hierarchy)
        return IndexedClasses(CallDeclarationIndexer(ExternalDispatchIndexer.enrichBounded(android.graph, hierarchy, null, projectCalls).graph, hierarchy).enrich(),
            observations, hierarchy, declarationsByRoot, selectedRootByNode, statistics, projectCalls, android.derivation, selectedClasses)
    }
}

/** 같은 이름의 후보 가운데 그래프가 고른 class다. */
internal data class SelectedClass(val root: Int, val origin: ClassOrigin)

/** 한 인덱싱 실행에서 관측한 캐시 수명주기와 주요 phase 시간이다. */
public data class IndexingStatistics(
    val classFiles: Int = 0,
    val cacheHits: Int = 0,
    val cacheMisses: Int = 0,
    val parsedClasses: Int = 0,
    val invalidEntries: Int = 0,
    val writeFailures: Int = 0,
    val readNanos: Long = 0,
    val cacheReadNanos: Long = 0,
    /** cache 없는 작업 창은 read와 겹친 worker CPU를 더하지 않고 제출·순서 대기의 caller wall만 센다. */
    val parseNanos: Long = 0,
    val assemblyNanos: Long = 0,
    val hierarchyNanos: Long = 0,
    val runtimeNanos: Long = 0,
    val cacheWriteNanos: Long = 0,
    val totalNanos: Long = 0,
    val unavailableEntries: Int = 0,
    val hierarchyJars: Int = 0,
    val hierarchyCacheHits: Int = 0,
    val hierarchyParsedJars: Int = 0,
    val hierarchyInvalidEntries: Int = 0,
    val hierarchyWriteFailures: Int = 0,
    val hierarchyUnavailableEntries: Int = 0,
    val dispatchNanos: Long = 0,
)

/** 파일 이름과 시각은 신선도 비교에만 사용하며 절대경로를 내보내지 않는다. */
internal data class ClassRuntimeObservation(
    val sourceFile: String? = null,
    val modified: FileTime = FileTime.fromMillis(0),
    val nativeMethods: Int = 0,
    val reflectionCalls: Int = 0,
    val dynamicRegistrations: Int = 0,
    val classLoadingCalls: Int = 0,
    val reflectiveConstructions: Int = 0,
    val outsideRuntimeTargets: Int = 0,
    val valueAnalysisLimits: Int = 0,
    val serviceLoadingCalls: Int = 0,
    val reflectiveMethods: Int = 0,
    val reflectiveFields: Int = 0,
    val reflectiveMemberMisses: Int = 0,
    val modifiedPrecisionMillis: Long = 0,
)

/** 현재 산출물에서 정적 그래프가 놓칠 runtime 채널을 실제 개수로 보고한다. */
public object RuntimeLimitationScanner {
    /** 단독 호출에서도 그래프와 관측값에 같은 class 선택 규칙을 적용한다. */
    public fun scan(classRoots: List<Path>, projectRoot: Path): List<String> =
        scan(ClassFileIndexer(callbackFacts = false).indexWithObservations(classRoots), projectRoot)

    /** 이미 인덱싱한 class를 다시 읽지 않고 source 신선도와 계량 한계를 반환한다. */
    public fun scan(indexed: IndexedClasses, projectRoot: Path): List<String> {
        val sources = mutableListOf<Path>()
        if (Files.isDirectory(projectRoot)) ProjectTraversal.walkSources(projectRoot) { sources.add(it) }
        return scanSources(indexed, sources)
    }

    /** 빌드가 제공한 소스 inventory만 관측하며 다른 source set을 project에서 찾아 섞지 않는다. */
    public fun scan(indexed: IndexedClasses, sourceFiles: Collection<Path>): List<String> =
        scanSources(indexed, sourceInventoryFiles(sourceFiles))

    /**
     * 소스 파일(파일 이름)별로 측정한 미해결 runtime 채널 관측 횟수다. 중첩 class 등 같은 소스의
     * 관측은 합산한다. 보고의 신뢰도 등급 재료이며 채널이 없다는 사실은 완전성 증명이 아니다.
     */
    public fun sourceChannelCounts(indexed: IndexedClasses): Map<String, Int> = indexed.observations
        .filter { it.sourceFile != null }
        .groupingBy { requireNotNull(it.sourceFile) }
        .fold(0) { total, observation -> total + channelTotal(observation) }

    private fun channelTotal(observation: ClassRuntimeObservation): Int =
        observation.reflectionCalls + observation.dynamicRegistrations + observation.nativeMethods +
            observation.classLoadingCalls + observation.reflectiveConstructions + observation.outsideRuntimeTargets +
            observation.valueAnalysisLimits + observation.serviceLoadingCalls + observation.reflectiveMethods +
            observation.reflectiveFields + observation.reflectiveMemberMisses

    private fun scanSources(indexed: IndexedClasses, sources: Collection<Path>): List<String> {
        val observations = indexed.observations
        val sourcesByName = sources.groupBy { it.fileName.toString() }
        val outputByName = observations.filter { it.sourceFile != null }.groupBy { it.sourceFile }
        var staleCount = 0
        var unknownCount = 0
        for (source in sources) {
            val name = source.fileName.toString()
            val outputs = outputByName[name].orEmpty()
            if (sourcesByName.getValue(name).size != 1 || outputs.isEmpty()) {
                unknownCount++
                continue
            }
            // 같은 source에서 나온 nested/facade 중 하나라도 오래됐으면 새 class가 이를 가리지 않는다.
            val sourceTime = Files.getLastModifiedTime(source)
            if (outputs.any { output ->
                    if (output.modifiedPrecisionMillis == 0L) sourceTime > output.modified
                    else sourceTime.toInstant() >= output.modified.toInstant().plusMillis(output.modifiedPrecisionMillis)
                }) {
                staleCount++
            } else if (outputs.any { sourceTime > it.modified }) {
                // ZIP 시각의 손실 구간 안에서는 새 컴파일과 이후 source 변경을 구분할 수 없다.
                unknownCount++
            }
        }
        val dynamicRegistrations = observations.sumOf { it.dynamicRegistrations }
        val nativeMethods = observations.sumOf { it.nativeMethods }
        val reflectionCalls = observations.sumOf { it.reflectionCalls }
        val calls = indexed.graph.externalCalls
        val loading = observations.sumOf { it.classLoadingCalls }
        val constructions = observations.sumOf { it.reflectiveConstructions }
        val serviceLoading = observations.sumOf { it.serviceLoadingCalls }
        val externalDispatch = calls.count { it.kind in setOf(InvocationKind.VIRTUAL, InvocationKind.INTERFACE) && it.resolution == CallResolution.UNRESOLVED }
        val modeledDispatch = calls.count {
            it.kind in setOf(InvocationKind.VIRTUAL, InvocationKind.INTERFACE) && it.resolution == CallResolution.PROJECT_CANDIDATES
        }
        val constants = indexed.graph.nodes.values.count { NodeAttribute.COMPILE_TIME_CONSTANT in it.attributes }
        return buildList {
            val missingMembers = observations.sumOf { it.reflectiveMemberMisses }
            if (missingMembers > 0) add("runtime-member-lookup: $missingMembers known reflective lookup(s) have no project member matching lookup semantics")
            val methods = observations.sumOf { it.reflectiveMethods }
            val fields = observations.sumOf { it.reflectiveFields }
            if (methods > 0) add("reflective-method-invocation: $methods Method.invoke call(s) have no resolved member")
            if (fields > 0) add("reflective-field-access: $fields reflective field access call(s) have no resolved member")
            val outside = observations.sumOf { it.outsideRuntimeTargets }
            val bounded = observations.sumOf { it.valueAnalysisLimits }
            if (outside > 0) add("runtime-targets-outside-graph: $outside resolved runtime target site(s) have no matching project declaration")
            if (bounded > 0) add("runtime-analysis-limits: $bounded method(s) exceeded or could not complete bounded value analysis")
            if (loading > 0) add("class-loading: $loading ClassLoader.loadClass call(s) have no resolved runtime target")
            if (constructions > 0) add("reflective-construction: $constructions reflective constructor call(s) require runtime target modeling")
            if (serviceLoading > 0) add("service-loading: $serviceLoading ServiceLoader call(s) require provider registration inputs")
            if (externalDispatch > 0) add("external-dispatch: $externalDispatch external virtual call(s) have no project implementation target")
            val missingHeaders = AndroidFrameworkCallbacks.missingLibraryHeaderTypes(indexed.graph, indexed.hierarchy)
            if (missingHeaders > 0) add(
                "library-callback-headers: $missingHeaders project type(s) extend library types without supplied class headers; " +
                    "overrides that the library calls are not connected (supply the dependency classpath)",
            )
            if (modeledDispatch > 0) add("dispatch-candidates: $modeledDispatch external virtual call(s) use conservative hierarchy candidates rather than proven receivers")
            val bindingEntries = indexed.graph.externalCalls.filter { it.owner == "androidx/databinding/DataBindingUtil" &&
                it.name in setOf("setContentView", "inflate", "bind") }
            val bindingDeclarations = indexed.graph.nodes.values.count { node ->
                node.annotations.any { it == "androidx/databinding/BindingAdapter" || it == "android/databinding/BindingAdapter" } ||
                    node.supertypes.any { it in setOf("androidx/databinding/ViewDataBinding", "android/databinding/ViewDataBinding",
                        "androidx/databinding/DataBinderMapper", "android/databinding/DataBinderMapper") }
            }
            if (bindingEntries.isNotEmpty() || bindingDeclarations > 0) add(
                "data-binding-selection-partial: ${bindingEntries.size} generic entry call(s), " +
                    "${bindingEntries.count { it.model == "android-data-binding-mapper" }} with a captured root mapper; " +
                    "compiled callback and adapter paths are candidates; layout IDs, XML requireAll/attribute selection and variant overlays are not resolved",
            )
            if (constants > 0) add("inlined-constant-references: $constants compile-time constant declaration(s) may have erased use sites")
            val sourceAnnotations = indexed.graph.nodes.values.count {
                NodeAttribute.SOURCE_RETENTION_ANNOTATION in it.attributes && !it.synthesized
            }
            if (sourceAnnotations > 0) add(
                // 사용 중인 어노테이션도 포함한 수다. 사용 여부와 무관하게 미사용 보고에서 빠지는 class 수를 뜻한다.
                "source-retention-annotations: $sourceAnnotations SOURCE-retention annotation class(es) are never reported " +
                    "as unused because class files do not record their uses",
            )
            if (dynamicRegistrations > 0) add(
                "dynamic-registration: $dynamicRegistrations runtime component registration call(s) are absent from the manifest graph",
            )
            if (staleCount > 0) add(
                "index-staleness: $staleCount of ${sources.size} source file(s) changed after a matching class file",
            )
            if (unknownCount > 0) add(
                "index-freshness-unknown: $unknownCount of ${sources.size} source file(s) have uncertain compiled-source matching or timestamp precision",
            )
            if (nativeMethods > 0) add("jni-methods: $nativeMethods native method(s) may be called outside the JVM graph")
            if (reflectionCalls > 0) add("reflection-strings: $reflectionCalls Class.forName call(s) have unresolved names")
        }.sorted()
    }

    internal fun isDynamicRegistration(owner: String, name: String): Boolean =
        name in DYNAMIC_REGISTRATION_METHODS && owner in REGISTRATION_OWNERS

    private val DYNAMIC_REGISTRATION_METHODS = setOf(
        "registerReceiver", "registerComponentCallbacks", "registerActivityLifecycleCallbacks",
    )
    private val REGISTRATION_OWNERS = setOf(
        "android/app/Activity",
        "android/app/Application",
        "android/content/Context",
        "android/content/ContextWrapper",
        "androidx/core/content/ContextCompat",
    )
}
