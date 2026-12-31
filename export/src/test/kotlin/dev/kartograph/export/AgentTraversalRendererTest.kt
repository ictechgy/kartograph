package dev.kartograph.export

import dev.kartograph.analysis.LanguageTraversalResult
import dev.kartograph.analysis.TraversalDirection
import dev.kartograph.analysis.TraversalDispatch
import dev.kartograph.analysis.TraversalEvidence
import dev.kartograph.analysis.TraversalReached
import dev.kartograph.analysis.TraversalRoot
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.SourceLocation
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `--format agent` 압축 텍스트의 줄 형식, 표시 상한, 생략·한계 고지를 확인한다. */
class AgentTraversalRendererTest {
    private val target = GraphNode(NodeId("method:p/q/Target#run()V"), "run", NodeKind.METHOD, location = SourceLocation("src/p/q/Target.kt", 5, 1))

    private fun row(index: Int, location: SourceLocation? = SourceLocation("src/p/C$index.kt", index + 1), depth: Int = 1 + index / 10) =
        TraversalReached(GraphNode(NodeId("method:p/C$index#call()V"), "call", NodeKind.METHOD, location = location),
            target.id.value, depth, listOf(0), listOf("call"), TraversalEvidence.DIRECT)

    private fun result(reached: List<TraversalReached>, limitations: List<String> = emptyList(),
        roots: List<TraversalRoot> = listOf(TraversalRoot(target.id.value, target)), depthTruncated: Boolean = false,
        direction: TraversalDirection = TraversalDirection.DEPENDENTS) =
        LanguageTraversalResult(direction, TraversalDispatch.CANDIDATES, roots, reached, depthTruncated, false, limitations)

    @Test
    fun `symbols take one line each and limitations are counted`() {
        val text = AgentTraversalRenderer.render(result(listOf(row(0), row(1).copy(evidence = TraversalEvidence.CANDIDATE)), listOf("b: 1", "a: 2", "a: 2"))) {
            if (it.path == "src/p/C0.kt") "\tfun call() =   Target().run()" else null
        }
        assertEquals("""
            [IMPACT] Target.run (src/p/q/Target.kt:5) | reached:2 | depth:1
              d1 src/p/C0.kt:1 C0.call [direct] | fun call() = Target().run()
              d1 src/p/C1.kt:2 C1.call [candidate]
            unknown: 2 repo-wide limitation(s) (see --format language-traversal)
        """.trimIndent() + "\n", text)
    }

    @Test
    fun `reach without results or limitations is a single line`() {
        assertEquals("[REACH] Target.run (src/p/q/Target.kt:5) | reached:0 | depth:0\n",
            AgentTraversalRenderer.render(result(emptyList(), direction = TraversalDirection.DEPENDENCIES)))
    }

    @Test
    fun `only the symbols past the cap are omitted and counted`() {
        val full = AgentTraversalRenderer.render(result(List(20) { row(it) }))
        assertEquals(20, full.lines().count { it.startsWith("  d") })
        assertFalse("more" in full)
        val read = mutableListOf<String>()
        val capped = AgentTraversalRenderer.render(result(List(25) { row(it) })) { read += it.path; null }
        assertTrue(capped.startsWith("[IMPACT] Target.run (src/p/q/Target.kt:5) | reached:25 | depth:3\n"), capped)
        assertEquals(20, capped.lines().count { it.startsWith("  d") })
        assertTrue(capped.endsWith("  ... +5 more (re-run with --format language-traversal for full list)\n"), capped)
        assertEquals(20, read.size, "omitted symbols must not read their sources")
    }

    @Test
    fun `cut traversals and unknown roots are disclosed`() {
        val roots = listOf(TraversalRoot(target.id.value, target)) + listOf("p.A", "p.B", "p.C").map { TraversalRoot(it, null) }
        val text = AgentTraversalRenderer.render(result(listOf(row(0)), roots = roots, depthTruncated = true))
        assertTrue(text.startsWith("[IMPACT] Target.run (src/p/q/Target.kt:5), p.A (not-found) +2 | reached:1 | depth:1 | truncated:depth,root-not-found\n"), text)
        assertContains(text, "\nnot-found: p.A, p.B +1\n")
    }

    @Test
    fun `unknown locations fall back to the usr and lines are never invented`() {
        val text = AgentTraversalRenderer.render(result(listOf(row(0, null), row(1, SourceLocation("C1.kt", 3)), row(2, SourceLocation("src/p/C2.kt"))))) { "source" }
        assertContains(text, "\n  d1 method:p/C0#call()V C0.call [direct]\n")
        assertContains(text, "\n  d1 method:p/C1#call()V C1.call [direct]\n")
        assertContains(text, "\n  d1 src/p/C2.kt C2.call [direct]\n")
    }

    @Test
    fun `previews are bounded and control characters cannot break the line`() {
        fun preview(line: String) = AgentTraversalRenderer.render(result(listOf(row(0)))) { line }.lines()[1].substringAfter("[direct]")
        assertEquals(" | " + "x".repeat(72), preview("x".repeat(200)))
        assertEquals(" | " + "x".repeat(71), preview("x".repeat(71) + "\uD83D\uDE00"), "a surrogate pair must not be split")
        assertEquals(" | a [31mb c", preview("a\u001b[31mb\u2028c"))
        assertEquals("", preview("   \t"))
        val named = row(0).let { it.copy(node = it.node.copy(name = "a\nb")) }
        assertEquals(3, AgentTraversalRenderer.render(result(listOf(named))).lines().size)
    }
}
