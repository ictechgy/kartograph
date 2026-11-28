package dev.kartograph.index

import dev.kartograph.core.EdgeKind
import dev.kartograph.core.EdgeOrigin
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.NodeId
import kotlin.metadata.KmAnnotation
import kotlin.metadata.KmAnnotationArgument
import kotlin.metadata.KmClass
import kotlin.metadata.KmFunction
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.jvm.annotations
import kotlin.metadata.jvm.signature
import kotlin.metadata.jvm.toJvmInternalName

/**
 * Kotlin metadata에만 남는 타입 어노테이션을 그 선언의 정점에서 어노테이션 class까지 잇는다.
 *
 * kotlinc는 `@Target(AnnotationTarget.TYPE)` 어노테이션을 `-Xemit-jvm-type-annotations` 없이는 class 파일 타입 어노테이션으로 남기지
 * 않고 metadata의 타입(`KmType.annotations`)에만 기록한다(kotlinc 2.4.21·javap로 확인). 그래서 함수 매개변수·반환·receiver·property·
 * 상위 타입 인자에만 쓰는 어노테이션 class는 쓰여도 도달하지 않았다. kotlin-reflect의 `KType.annotations`가 실행 중에 읽는 것도 이
 * metadata다. 타입 매개변수 어노테이션(`AnnotationTarget.TYPE_PARAMETER`)은 kotlinc 2.4.21이 class 파일(class·method, property는 getter)에도
 * 남겨 class 파일 간선으로 잇고 여기서는 걷지 않는다(타입 매개변수의 상한 타입은 걷는다).
 *
 * 소유 정점은 class 파일 타입 어노테이션과 같다. class의 타입 매개변수 상한·상위 타입은 그 class, 함수의
 * 타입 매개변수 상한·receiver·context 매개변수·매개변수(vararg 원소 포함)·반환은 그 method, 생성자 매개변수는 그 생성자, property의
 * 타입 매개변수 상한·receiver·context 매개변수·타입·setter 매개변수는 이 class에 있는 property 정점(getter·setter·backing field)이다.
 * 타입 인자, 바깥 class 타입(`Outer<@A T>.Inner`), typealias를 쓴 자리의 약어(`abbreviatedType`, 쓴 그대로의 타입) 안의 어노테이션도 같은
 * 정점이 소유한다. 약어는 펼친 타입에 없는 어노테이션을 가질 수 있다(`typealias Id<T> = String`의 `Id<@A Int>`는 `@A`가 약어의 타입
 * 인자에만 남는다, kotlinc 2.4.21 확인). flexible 타입은 하한만 걷는다(kotlinc 2.4.21 표본에서는 Java 선언의 어노테이션이 두 경계에
 * 함께 적혔다. 상한에만 있는 입력은 확인하지 못했다). 어노테이션 class로 ANNOTATION 간선, 값이 가리키는 class(`KClass`·
 * `Array<T>::class`의 원소·enum·중첩 어노테이션)로 REFERENCE 간선을 `kotlinMetadata` 출처로 낸다. 같은 정점에서 같은 대상·종류로
 * class 파일 간선이 이미 있으면(`-Xemit-jvm-type-annotations`로 compile한 경우, 같은 어노테이션을 선언에도 쓴 경우) 더하지 않고, 한
 * 선언에 여러 번 나와도 간선은 하나다. 정점의 `annotations` 목록에는 더하지 않는다(JVM 선언 어노테이션 목록이다).
 *
 * 걷지 않는 것: typealias 선언(정점이 없다. 쓰는 자리의 펼친 타입에 그 어노테이션이 남는다), 함수 본문의 지역 delegated property,
 * contract, class로 compile된 lambda의 metadata, 폐기된 context receiver 기능으로 compile된 metadata(`contextReceiverTypes`). 지역 변수
 * 타입·cast·lambda 매개변수 같은 함수 본문 위치는 metadata에도 남지 않는다. 이 class에 정점이 없는 선언(field가 바깥 class에 있고
 * accessor가 없는 companion property, field가 facade에 있는 multi-file `const val`)과, `DefaultImpls`에 따로 남는 interface default 본문
 * (`-jvm-default=disable`에서 구현 class 타입으로 부르면 interface 선언 정점은 도달하지 않는다)은 잇지 않는다.
 */
internal object KotlinTypeAnnotationEdges {
    /**
     * 사용자가 쓴 어노테이션이 아니라 compiler가 타입의 성질을 metadata에 적으려고 붙이는 이름이다. 잇지 않는다.
     * 함수 타입 문법(`T.() -> R`, 이름 있는 매개변수, context 함수 타입)의 부호화는 stdlib class라 프로젝트 도달성과 무관하다.
     * `kotlin/jvm/internal/Enhanced*`는 Java nullability·mutability 어노테이션으로 향상된 타입의 compiler 내부 표시로, 그런 class가
     * 없다(kotlinc 2.4.21은 JSpecify `@NonNull` 원소 타입을 추론한 반환 타입에 `EnhancedNullability`를 적는다. `EnhancedMutability`는
     * compiler가 같은 곳에 선언한 이름이고 이 확인에서는 나오지 않았다).
     */
    private val COMPILER_TYPE_ATTRIBUTES = setOf(
        "kotlin/ExtensionFunctionType", "kotlin/ParameterName", "kotlin/ContextFunctionTypeParams",
        "kotlin/jvm/internal/EnhancedNullability", "kotlin/jvm/internal/EnhancedMutability",
    )

    /**
     * [owner] class의 metadata 선언에서 타입 어노테이션 간선을 모은다. [kmClass]는 일반 class일 때만 주고, [functions]·[properties]는
     * class나 file facade·multi-file part의 선언이다. [declared]는 이 class의 정점이고 [existing]은 이미 모은 class 파일 간선이다.
     * [propertyVertices]는 property 하나의 정점 목록을 준다. 그중 이 class에 없는 정점(multi-file facade의 `const` field)은 쓰지 않는다.
     * 다른 class의 정점은 여기서 존재를 확인할 수 없고, 없을 때 외부 대상의 간선이 짝 없는 stub을 만들 수 있다.
     */
    @OptIn(ExperimentalContextParameters::class)
    fun collect(
        owner: String,
        kmClass: KmClass?,
        functions: List<KmFunction>,
        properties: List<KmProperty>,
        declared: Set<NodeId>,
        existing: List<GraphEdge>,
        propertyVertices: (KmProperty) -> List<NodeId>,
    ): List<GraphEdge> {
        // 어노테이션이 없는 선언(대부분)은 정점 ID를 만들거나 class 파일 간선 집합을 찾지 않고 넘어간다.
        val collector = Collector(existing)
        if (kmClass != null) {
            collector.link(listOf(JvmNodeId.classId(owner)), annotationsIn(kmClass.supertypes, kmClass.typeParameters))
            kmClass.constructors.forEach { constructor ->
                val annotations = annotationsIn(constructor.valueParameters.flatMap { listOfNotNull(it.type, it.varargElementType) }, emptyList())
                if (annotations.isEmpty()) return@forEach
                val signature = constructor.signature ?: return@forEach
                val id = JvmNodeId.methodId(owner, signature.name, signature.descriptor).takeIf { it in declared } ?: return@forEach
                collector.link(listOf(id), annotations)
            }
        }
        functions.forEach { function ->
            val types = listOfNotNull(function.receiverParameterType, function.returnType) +
                (function.contextParameters + function.valueParameters).flatMap { listOfNotNull(it.type, it.varargElementType) }
            val annotations = annotationsIn(types, function.typeParameters)
            if (annotations.isEmpty()) return@forEach
            val signature = function.signature ?: return@forEach
            val id = JvmNodeId.methodId(owner, signature.name, signature.descriptor).takeIf { it in declared } ?: return@forEach
            collector.link(listOf(id), annotations)
        }
        properties.forEach { property ->
            val types = listOfNotNull(property.receiverParameterType, property.returnType, property.setterParameter?.type) +
                property.contextParameters.map { it.type }
            val annotations = annotationsIn(types, property.typeParameters)
            if (annotations.isEmpty()) return@forEach
            collector.link(propertyVertices(property).filter { it in declared }, annotations)
        }
        return collector.edges.toList()
    }

    /** 간선을 정점·대상·종류마다 한 번만 모으고 class 파일 간선과 겹치는 것은 뺀다. */
    private class Collector(existing: List<GraphEdge>) {
        /** class 파일 간선의 identity다. 타입 어노테이션이 있는 class에서만 만든다. */
        private val linked by lazy(LazyThreadSafetyMode.NONE) { existing.mapTo(HashSet()) { edge -> Link(edge.source, edge.target, edge.kind) } }

        /** 모은 `kotlinMetadata` 간선이다. 처음 본 순서를 지킨다. */
        val edges = LinkedHashSet<GraphEdge>()

        /** [sources] 정점마다 [annotations]를 잇는다. */
        fun link(sources: List<NodeId>, annotations: List<KmAnnotation>) {
            sources.forEach { source -> annotations.forEach { annotation -> link(source, annotation) } }
        }

        private fun link(source: NodeId, annotation: KmAnnotation) {
            if (annotation.className in COMPILER_TYPE_ATTRIBUTES) return
            add(source, annotation.className, EdgeKind.ANNOTATION)
            val pending = ArrayDeque(annotation.arguments.values)
            while (pending.isNotEmpty()) {
                when (val argument = pending.removeLast()) {
                    is KmAnnotationArgument.KClassValue -> addValue(source, argument.className)
                    is KmAnnotationArgument.ArrayKClassValue -> addValue(source, argument.className)
                    is KmAnnotationArgument.EnumValue -> addValue(source, argument.enumClassName)
                    is KmAnnotationArgument.AnnotationValue -> {
                        addValue(source, argument.annotation.className)
                        pending.addAll(argument.annotation.arguments.values)
                    }
                    is KmAnnotationArgument.ArrayValue -> pending.addAll(argument.elements)
                    else -> Unit
                }
            }
        }

        /**
         * 어노테이션 값이 가리키는 class를 잇는다. metadata는 `kotlin` package의 내장 형식을 JVM 이름이 아니라 Kotlin 이름
         * (`kotlin/Int`, `kotlin/collections/List`)으로 적어 그런 이름의 class가 JVM에 없을 수 있다. 외부 stub을 지어내지 않도록 건너뛴다.
         */
        private fun addValue(source: NodeId, className: String) {
            if (!className.startsWith(KOTLIN_PACKAGE)) add(source, className, EdgeKind.REFERENCE)
        }

        private fun add(source: NodeId, className: String, kind: EdgeKind) {
            val target = JvmNodeId.classId(className.toJvmInternalName())
            if (Link(source, target, kind) !in linked) edges += GraphEdge(source, target, kind, origin = EdgeOrigin.KOTLIN_METADATA)
        }
    }

    /** 간선 identity에서 출처를 뺀 부분이다. class 파일 간선과 겹치는지 볼 때 쓴다. */
    private data class Link(val source: NodeId, val target: NodeId, val kind: EdgeKind)

    /** [types]와 [typeParameters]의 상한 안의 모든 타입 어노테이션이다. 타입 인자·바깥 class 타입·typealias 약어를 재귀 없이 따라간다. */
    private fun annotationsIn(types: List<KmType>, typeParameters: List<KmTypeParameter>): List<KmAnnotation> {
        val found = mutableListOf<KmAnnotation>()
        val pending = ArrayDeque(types)
        typeParameters.forEach { parameter -> pending.addAll(parameter.upperBounds) }
        while (pending.isNotEmpty()) {
            val type = pending.removeLast()
            found += type.annotations
            type.arguments.forEach { argument -> argument.type?.let(pending::addLast) }
            type.outerType?.let(pending::addLast)
            type.abbreviatedType?.let(pending::addLast)
        }
        return found
    }

    private const val KOTLIN_PACKAGE = "kotlin/"
}
