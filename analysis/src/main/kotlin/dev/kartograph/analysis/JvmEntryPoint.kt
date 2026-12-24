package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.NodeKind
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import dev.kartograph.core.Visibility

/**
 * 그래프 밖 JVM launcher가 호출하는 프로세스 진입점 `main`을 식별한다.
 * 진입점은 호출자가 없다는 이유만으로 미사용으로 보고되면 안 된다.
 */
internal object JvmEntryPoint {
    /**
     * launcher가 부르는 `main`마다 runtime 진입점 근거를 만든다. 보고에서만 빼면 `main`이 닿는 class 전부가 미사용으로 남는다.
     * 메서드만 root로 두어 같은 class의 다른 member까지 살리지 않는다. 소유 class는 메서드의 참조 간선으로 도달한다.
     */
    fun find(graph: CodeGraph): List<RetentionEvidence> = graph.nodes.values
        .filter(::isLauncherMain)
        .map { node -> RetentionEvidence(node.id, RetentionReason.RUNTIME_ENTRY_POINT, node.location) }

    /**
     * public static `main`은 launcher 진입점으로 본다. descriptor를 고정하지 않아
     * `suspend fun main()`처럼 compiler가 만드는 진입점 변형도 오탐에서 제외한다.
     * 이름이 `main`인 user top-level 함수를 보수적으로 제외하는 방향이다.
     */
    fun isLauncherMain(node: GraphNode): Boolean =
        node.kind == NodeKind.METHOD && !node.synthesized && node.name == "main" &&
            JvmModifier.STATIC in node.jvmModifiers && node.jvmVisibility == Visibility.PUBLIC
}
