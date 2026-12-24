package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.GraphNode
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import dev.kartograph.core.Visibility

/**
 * 그래프 밖 JVM launcher가 호출하는 프로세스 진입점 `main`을 식별한다.
 * 보고 제외([isLauncherMain])는 이름만 보고 넓게 빼지만, 보존 root([find])는 그 메서드가 닿는 class 전부를 미사용 보고에서
 * 지우므로 launcher가 실제로 시작하는 메서드만 인정한다.
 */
internal object JvmEntryPoint {
    /**
     * launcher가 시작하는 `main`마다 runtime 진입점 근거를 만든다. 보고에서만 빼면 `main`이 닿는 class 전부가 미사용으로 남는다.
     * 메서드만 root로 두어 같은 class의 다른 member까지 살리지 않는다. 소유 class는 메서드의 참조 간선으로 도달한다.
     *
     * launcher는 `main(String[])`만 부르고 synthetic 여부를 보지 않는다. 그래서 compiler가 만든 연결 메서드도, 본문을 그대로 담은
     * `@JvmSynthetic fun main(args)`도 root다. Kotlin의 무인자·suspend 본문은 연결 메서드가 실제로 시작할 때만 근거를 더한다.
     */
    fun find(graph: CodeGraph): List<RetentionEvidence> {
        val launched = graph.nodes.values.filter { node -> node.isPublicStaticMain() && node.descriptor() == LAUNCHER_DESCRIPTOR }
        return (launched + launched.flatMap { launcher -> startedBodies(graph, launcher) }).distinctBy(GraphNode::id)
            .map { node -> RetentionEvidence(node.id, RetentionReason.RUNTIME_ENTRY_POINT, node.location) }
    }

    /**
     * public static `main`은 보고하지 않는다. descriptor를 고정하지 않아 이름이 `main`인 user top-level 함수도 보수적으로 뺀다.
     */
    fun isLauncherMain(node: GraphNode): Boolean = node.isPublicStaticMain() && !node.synthesized

    /**
     * compiler가 만든 연결 메서드([launcher])가 시작하는 Kotlin `main` 본문이다. 무인자 본문은 연결 메서드가 직접 부르고, suspend 본문은
     * 연결 메서드가 넘기는 어댑터 class(`Owner$main$2`, Kotlin 1.3은 `Owner$$$main`)가 부른다. 한 파일에 둘 다 있으면 compiler는 하나만
     * 고르므로 같은 facade에 있다는 것만으로는 진입점이 아니다. multi-file facade의 어댑터는 다른 class의 `main`을 부른다.
     */
    private fun startedBodies(graph: CodeGraph, launcher: GraphNode): List<GraphNode> {
        if (JvmModifier.SYNTHETIC !in launcher.jvmModifiers) return emptyList()
        val owner = launcher.owner()
        val direct = graph.callees(launcher.id).filter { it.owner() == owner && it.isMain(setOf("()V")) }
        val suspended = graph.outgoingEdgesFrom(launcher.id).map(GraphEdge::target).distinct()
            .filter { target -> target.value.startsWith("class:$owner$") && graph.node(target)?.synthesized == true }
            .flatMap(graph::outgoingEdgesFrom).filter { edge -> edge.kind == EdgeKind.MEMBER }
            .flatMap { edge -> graph.callees(edge.target) }
            // private 본문은 접근 메서드를 거쳐 부른다.
            .flatMap { callee -> if (callee.name == "access\$main") graph.callees(callee.id) else listOf(callee) }
            .filter { callee -> callee.isMain(SUSPEND_DESCRIPTORS) }
        return direct + suspended
    }

    private fun CodeGraph.callees(source: NodeId): List<GraphNode> =
        outgoingEdgesFrom(source).filter { edge -> edge.kind == EdgeKind.CALL }.mapNotNull { edge -> node(edge.target) }

    private fun GraphNode.isPublicStaticMain(): Boolean = kind == NodeKind.METHOD && name == "main" &&
        JvmModifier.STATIC in jvmModifiers && jvmVisibility == Visibility.PUBLIC

    private fun GraphNode.isMain(descriptors: Set<String>): Boolean = kind == NodeKind.METHOD && name == "main" &&
        JvmModifier.STATIC in jvmModifiers && descriptor() in descriptors

    private fun GraphNode.owner(): String = id.value.removePrefix("method:").substringBefore('#')

    private fun GraphNode.descriptor(): String = id.value.substringAfter("#main", "")

    private const val LAUNCHER_DESCRIPTOR = "([Ljava/lang/String;)V"
    private val SUSPEND_DESCRIPTORS = setOf(
        "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
        "([Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
    )
}
