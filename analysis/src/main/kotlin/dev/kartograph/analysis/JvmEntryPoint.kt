package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphNode
import dev.kartograph.core.JvmModifier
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
     */
    fun find(graph: CodeGraph): List<RetentionEvidence> = graph.nodes.values
        .filter { node -> isLauncherMain(node) && startsProcess(graph, node) }
        .map { node -> RetentionEvidence(node.id, RetentionReason.RUNTIME_ENTRY_POINT, node.location) }

    /**
     * public static `main`은 보고하지 않는다. descriptor를 고정하지 않아 이름이 `main`인 user top-level 함수도 보수적으로 뺀다.
     */
    fun isLauncherMain(node: GraphNode): Boolean = node.isPublicStaticMain() && !node.synthesized

    /**
     * launcher는 `main(String[])`만 부른다. Kotlin의 무인자·suspend `main`은 compiler가 같은 facade에 함께 만든 synthetic
     * `main(String[])`이 부르므로, 그 연결 메서드가 있을 때만 진입점이다. 없으면 이름만 같은 overload다.
     */
    private fun startsProcess(graph: CodeGraph, node: GraphNode): Boolean = when (node.descriptor()) {
        LAUNCHER_DESCRIPTOR -> true
        in KOTLIN_MAIN_DESCRIPTORS -> graph.incomingEdgesTo(node.id).filter { it.kind == EdgeKind.MEMBER }
            .flatMap { graph.outgoingEdgesFrom(it.source) }
            .any { edge -> edge.kind == EdgeKind.MEMBER && graph.node(edge.target)?.isCompilerLauncher() == true }
        else -> false
    }

    private fun GraphNode.isCompilerLauncher(): Boolean =
        isPublicStaticMain() && JvmModifier.SYNTHETIC in jvmModifiers && descriptor() == LAUNCHER_DESCRIPTOR

    private fun GraphNode.isPublicStaticMain(): Boolean = kind == NodeKind.METHOD && name == "main" &&
        JvmModifier.STATIC in jvmModifiers && jvmVisibility == Visibility.PUBLIC

    private fun GraphNode.descriptor(): String = id.value.substringAfter("#main", "")

    private const val LAUNCHER_DESCRIPTOR = "([Ljava/lang/String;)V"
    private val KOTLIN_MAIN_DESCRIPTORS = setOf(
        "()V",
        "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
        "([Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
    )
}
