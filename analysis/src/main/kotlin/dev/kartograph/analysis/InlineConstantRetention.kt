package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import dev.kartograph.core.Visibility

/** Compiler가 사용처를 값으로 치환해 reference를 남기지 않는 상수의 source owner를 보존한다. */
public object InlineConstantRetention {
    /**
     * 어느 class든 값으로 가져갈 수 있는 상수 선언과 직접 owner에 bytecode의 사용처 손실을 설명하는 보존 근거를 반환한다.
     * private 상수는 사용처가 될 수 있는 범위가 정해져 있어 여기서 root로 만들지 않고 [expandScoped]가 판단한다. `serialVersionUID`도
     * 이름이 아니라 가시성으로 가른다. 직렬화 runtime이 reflection으로 읽는다고 해서 소스가 그 상수를 직접 읽지 못하는 것은 아니다.
     */
    public fun find(graph: CodeGraph): List<RetentionEvidence> = graph.nodes.values
        .filter { node -> NodeAttribute.COMPILE_TIME_CONSTANT in node.attributes && scopeOf(graph, node) == null }
        .flatMap { constant ->
            listOf(evidence(constant.id, constant)) + ownersOf(graph, constant).map { owner -> evidence(owner, constant) }
        }
        .distinct()
        .sortedBy(RetentionEvidence::nodeId)

    /**
     * 이미 도달한 class가 값으로 가져갈 수 있는 범위 상수만 보존 근거에 더한다. 더할 것이 없으면 [evidence]를 그대로 반환한다.
     *
     * - owner가 이미 도달했으면 상수 field만 더한다. 사용처가 남지 않아 쓰이지 않는 것처럼 보이는 field를 설명하는 근거다.
     * - 같은 private 범위의 다른 class가 도달했으면 owner까지 더한다. 그 class가 값을 가져갔는지 bytecode로는 알 수 없다.
     * - 범위 안의 어떤 class도 도달하지 않으면 더하지 않는다. private 상수 하나가 아무도 쓰지 않는 owner를 영구히 숨기지 않는다.
     */
    internal fun expandScoped(graph: CodeGraph, evidence: List<RetentionEvidence>): List<RetentionEvidence> {
        val retained = evidence.mapTo(mutableSetOf(), RetentionEvidence::nodeId)
        // owner가 도달하면 그 범위도 도달하므로 범위마다 한 번만 꺼내면 된다. 남은 상수를 회차마다 다시 거르지 않는다.
        val waiting = graph.nodes.values
            .filter { node -> NodeAttribute.COMPILE_TIME_CONSTANT in node.attributes && node.id !in retained }
            .mapNotNull { constant -> scopeOf(graph, constant)?.let { scope -> constant to scope } }
            .groupByTo(mutableMapOf()) { (_, scope) -> scope.key }
        if (waiting.isEmpty()) return evidence

        val reached = ReachedScopes(graph)
        reached.follow(retained)
        val added = mutableListOf<RetentionEvidence>()
        while (true) {
            val opened = reached.takeOpenedKeys().ifEmpty { break }
            val selected = opened.flatMap { key -> waiting.remove(key).orEmpty() }
            selected.forEach { (constant, scope) ->
                added += evidence(constant.id, constant)
                if (scope.owner !in reached.nodes) added += evidence(scope.owner, constant)
            }
            // 새로 살아난 owner가 다른 범위에 닿을 수 있으므로 새 범위가 없을 때까지 잇는다.
            selected.forEach { (constant, scope) -> reached.follow(listOf(constant.id, scope.owner)) }
        }
        return if (added.isEmpty()) evidence else evidence + added.distinct().sortedBy(RetentionEvidence::nodeId)
    }

    private fun evidence(id: NodeId, constant: GraphNode) =
        RetentionEvidence(id, RetentionReason.INLINE_CONSTANT, constant.location)

    private fun ownersOf(graph: CodeGraph, node: GraphNode): List<NodeId> =
        graph.incomingEdgesTo(node.id).filter { edge -> edge.kind == EdgeKind.MEMBER }.map { edge -> edge.source }

    /** private 상수를 값으로 가져갈 수 있는 범위다. [owner]가 속한 nest나 파일 하나다. */
    private data class ConstantScope(val owner: NodeId, val key: String)

    /** private이 아니거나 범위를 확정할 수 없으면 null을 반환해 영구 보존한다. */
    private fun scopeOf(graph: CodeGraph, constant: GraphNode): ConstantScope? {
        if (constant.jvmVisibility !in PRIVATE_VISIBILITIES) return null
        val owner = ownersOf(graph, constant).singleOrNull()?.let(graph::node) ?: return null
        val key = if (NodeAttribute.FILE_FACADE in owner.attributes) fileKey(owner) else nestKey(owner)
        return key?.let { ConstantScope(owner.id, it) }
    }

    /** private은 가장 바깥 class 본문 안에서 접근할 수 있다. `$`가 든 이름은 범위를 넓히는 쪽으로만 틀린다. */
    private fun nestKey(type: GraphNode): String? = internalName(type)?.let { name ->
        "nest:" + name.substringBeforeLast('/', "") + "/" + name.substringAfterLast('/').substringBefore('$')
    }

    /** Kotlin 최상위 `private const`는 같은 파일의 모든 class가 접근할 수 있다. */
    private fun fileKey(type: GraphNode): String? {
        val file = type.location?.path ?: return null
        return internalName(type)?.let { name -> "file:" + name.substringBeforeLast('/', "") + "/" + file }
    }

    private fun internalName(type: GraphNode): String? = type.id.value.takeIf { it.startsWith("class:") }?.removePrefix("class:")

    /** root에서 usage 간선으로 닿은 정점과 그 class들이 속한 범위를 한 번씩만 방문하며 모은다. */
    private class ReachedScopes(private val graph: CodeGraph) {
        val nodes = mutableSetOf<NodeId>()
        private val keys = mutableSetOf<String>()
        private val opened = mutableListOf<String>()

        /** 지난 호출 뒤 처음 도달한 범위다. 범위마다 한 번만 나온다. */
        fun takeOpenedKeys(): List<String> = opened.toList().also { opened.clear() }

        fun follow(roots: Collection<NodeId>) {
            val queue = ArrayDeque(roots.filter { id -> graph.contains(id) && nodes.add(id) })
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                graph.node(id)?.let { node -> listOfNotNull(nestKey(node), fileKey(node)).filterTo(opened, keys::add) }
                graph.outgoingEdgesFrom(id).forEach { edge ->
                    if (edge.kind.impliesUsage && nodes.add(edge.target)) queue.addLast(edge.target)
                }
            }
        }
    }

    private val PRIVATE_VISIBILITIES = setOf(Visibility.PRIVATE, Visibility.PRIVATE_TO_THIS)
}
