package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.NodeId
import java.util.ArrayDeque

/** 하나의 SCC를 설명하는 결정적 대표 순환과 가장 가벼운 경계다. */
public data class DependencyCycle(
    val component: List<NodeId>,
    val path: List<NodeId>,
    val edges: List<GraphEdge>,
) {
    /** 참조 횟수가 같을 때도 그래프 간선 순서로 고정되는 수정 후보다. */
    public val weakestEdge: GraphEdge = edges.minWith(compareBy<GraphEdge>({ it.weight }, { it }))
}

/** 공유 usage 간선 위에서 반복형 Tarjan SCC 분석을 수행한다. */
public object CycleAnalyzer {
    /** 각 SCC에서 하나의 실제 대표 경로를 찾아 짧은 순으로 반환한다. */
    public fun analyze(graph: CodeGraph): List<DependencyCycle> = components(graph)
        .filter { component ->
            component.size > 1 || graph.usageSuccessorsOf(component.single()).contains(component.single())
        }
        .mapNotNull { component -> representativeCycle(graph, component) }
        .sortedWith(compareBy({ it.path.size }, { it.path.joinToString("\u0000") { id -> id.value } }))

    private fun components(graph: CodeGraph): List<List<NodeId>> {
        data class Frame(val node: NodeId, val successors: List<NodeId>, var next: Int = 0)
        var index = 0
        val indices = mutableMapOf<NodeId, Int>()
        val low = mutableMapOf<NodeId, Int>()
        val stack = ArrayDeque<NodeId>()
        val onStack = mutableSetOf<NodeId>()
        val result = mutableListOf<List<NodeId>>()
        for (root in graph.nodeIds) {
            if (root in indices) continue
            indices[root] = index
            low[root] = index++
            stack.addLast(root)
            onStack += root
            val frames = ArrayDeque<Frame>()
            frames.addLast(Frame(root, graph.usageSuccessorsOf(root).distinct().sorted()))
            while (frames.isNotEmpty()) {
                val frame = frames.last()
                if (frame.next < frame.successors.size) {
                    val successor = frame.successors[frame.next++]
                    if (successor !in indices) {
                        indices[successor] = index
                        low[successor] = index++
                        stack.addLast(successor)
                        onStack += successor
                        frames.addLast(Frame(successor, graph.usageSuccessorsOf(successor).distinct().sorted()))
                    } else if (successor in onStack) {
                        low[frame.node] = minOf(low.getValue(frame.node), indices.getValue(successor))
                    }
                } else {
                    frames.removeLast()
                    if (low.getValue(frame.node) == indices.getValue(frame.node)) {
                        val component = mutableListOf<NodeId>()
                        do {
                            val member = stack.removeLast()
                            onStack -= member
                            component += member
                        } while (member != frame.node)
                        result += component.sorted()
                    }
                    frames.lastOrNull()?.let { parent ->
                        low[parent.node] = minOf(low.getValue(parent.node), low.getValue(frame.node))
                    }
                }
            }
        }
        return result.sortedBy { it.joinToString("\u0000") { id -> id.value } }
    }

    /**
     * SCC에서 가장 짧은 순환 하나를 고른다. 시작점 하나만 탐색하면 그 정점을 지나지 않는 더 짧은 순환이 가려진다.
     *
     * 최단이 보장되는 것은 SCC에 길이 2 순환이 있거나 SCC 크기가 [MAXIMUM_SEARCH_STARTS] 이하일 때다. 그보다 큰 SCC에서는
     * 식별자 순 앞쪽 시작점에서 찾은 것 가운데 가장 짧은 순환이며, 길이가 같으면 먼저 찾은 것을 쓴다.
     */
    private fun representativeCycle(graph: CodeGraph, component: List<NodeId>): DependencyCycle? {
        if (component.size == 1) return cycleOf(graph, component, component)
        // component가 정렬돼 있으므로 색인 순서가 곧 식별자 순서다. 시작점마다 간선을 다시 거르지 않도록 한 번만 옮긴다.
        val indices = component.withIndex().associate { (index, node) -> node to index }
        val successors = component.map { node -> graph.usageSuccessorsOf(node).mapNotNull(indices::get).distinct().sorted() }
        // 서로를 곧바로 가리키는 쌍은 가능한 가장 짧은 순환이며 간선을 한 번 훑으면 SCC 전체에서 찾는다.
        val shortest = firstMutualPair(successors) ?: shortestFromBoundedStarts(successors) ?: return null
        return cycleOf(graph, component, shortest.map(component::get))
    }

    private fun firstMutualPair(successors: List<List<Int>>): List<Int>? {
        for (source in successors.indices) {
            val target = successors[source].firstOrNull { it != source && successors[it].binarySearch(source) >= 0 } ?: continue
            return listOf(source, target)
        }
        return null
    }

    private fun shortestFromBoundedStarts(successors: List<List<Int>>): List<Int>? {
        val visitedBy = IntArray(successors.size) { -1 }
        val predecessors = IntArray(successors.size)
        var best: List<Int>? = null
        for (start in 0 until minOf(successors.size, MAXIMUM_SEARCH_STARTS)) {
            val path = breadthFirstCycle(successors, start, visitedBy, predecessors) ?: continue
            if (path.size < (best?.size ?: Int.MAX_VALUE)) best = path
            // 길이 2 순환이 없는 것을 이미 확인했으므로 3보다 짧은 순환은 없다.
            if (best?.size == 3) break
        }
        return best
    }

    /** 방문 표시에 시작점 색인을 남겨 시작점마다 배열을 지우지 않는다. 자기 순환은 여러 정점 SCC를 설명하지 못해 건너뛴다. */
    private fun breadthFirstCycle(successors: List<List<Int>>, start: Int, visitedBy: IntArray, predecessors: IntArray): List<Int>? {
        val queue = ArrayDeque<Int>()
        queue += start
        visitedBy[start] = start
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (next in successors[current]) {
                if (next == start && current != start) {
                    return generateSequence(current) { node -> if (node == start) null else predecessors[node] }.toList().asReversed()
                }
                if (visitedBy[next] == start) continue
                visitedBy[next] = start
                predecessors[next] = current
                queue += next
            }
        }
        return null
    }

    private fun cycleOf(graph: CodeGraph, component: List<NodeId>, path: List<NodeId>): DependencyCycle {
        val edges = path.indices.map { position ->
            val target = path[(position + 1) % path.size]
            graph.outgoingEdgesFrom(path[position])
                .filter { it.target == target && it.kind.impliesUsage }
                .minWith(compareBy<GraphEdge>({ it.weight }, { it }))
        }
        return DependencyCycle(component, path, edges)
    }

    /** 한 SCC에서 너비 우선 탐색을 시작할 정점 수의 상한이다. 큰 SCC에서 정점 수 × 간선 수로 커지지 않게 한다. */
    private const val MAXIMUM_SEARCH_STARTS = 32
}
