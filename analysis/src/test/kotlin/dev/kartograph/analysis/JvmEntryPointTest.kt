package dev.kartograph.analysis

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.GraphNode
import dev.kartograph.core.JvmModifier
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.Visibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmEntryPointTest {
    private fun node(
        name: String = "main",
        kind: NodeKind = NodeKind.METHOD,
        modifiers: Set<JvmModifier> = setOf(JvmModifier.STATIC),
        jvmVisibility: Visibility = Visibility.PUBLIC,
        synthesized: Boolean = false,
    ) = GraphNode(NodeId("method:FacadeKt#$name()V"), name, kind,
        jvmModifiers = modifiers, jvmVisibility = jvmVisibility, synthesized = synthesized)

    @Test
    fun `public static main of any descriptor is left out of reports`() {
        assertTrue(JvmEntryPoint.isLauncherMain(node()))
        assertTrue(JvmEntryPoint.isLauncherMain(
            GraphNode(NodeId("method:FacadeKt#main(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"),
                "main", NodeKind.METHOD, jvmModifiers = setOf(JvmModifier.STATIC), jvmVisibility = Visibility.PUBLIC),
        ))
    }

    @Test
    fun `non-static, non-public, synthetic, non-main and constructors stay in reports`() {
        assertFalse(JvmEntryPoint.isLauncherMain(node(modifiers = emptySet())))
        assertFalse(JvmEntryPoint.isLauncherMain(node(jvmVisibility = Visibility.PRIVATE)))
        assertFalse(JvmEntryPoint.isLauncherMain(node(synthesized = true)))
        assertFalse(JvmEntryPoint.isLauncherMain(node(name = "mainish")))
        assertFalse(JvmEntryPoint.isLauncherMain(node(kind = NodeKind.CONSTRUCTOR)))
    }

    @Test
    fun `only descriptors the launcher starts become roots`() {
        val launcher = main("([Ljava/lang/String;)V")
        assertEquals(listOf(launcher.id), roots(launcher, main("(I)I"), main("()V"), main("([Ljava/lang/String;)I"), main("([Ljava/lang/Object;)V")))
        assertEquals(emptyList(), roots(main("([Ljava/lang/String;)V", jvmVisibility = Visibility.PROTECTED)))
        assertEquals(emptyList(), roots(main("([Ljava/lang/String;)V", modifiers = emptySet())))
    }

    @Test
    fun `kotlin main variants need the launcher bridge of the same facade`() {
        val bridge = main("([Ljava/lang/String;)V", modifiers = setOf(JvmModifier.STATIC, JvmModifier.SYNTHETIC), synthesized = true)
        for (descriptor in listOf("()V", "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
            "([Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")) {
            val main = main(descriptor)
            assertEquals(listOf(main.id), roots(main, bridge, main("(I)I")), descriptor)
            assertEquals(emptyList(), roots(main), descriptor)
            // 다른 class의 연결 메서드는 이 메서드를 부르지 않는다.
            assertEquals(emptyList(), JvmEntryPoint.find(graph(mapOf("FacadeKt" to listOf(main), "OtherKt" to
                listOf(bridge.copy(id = NodeId("method:OtherKt#main([Ljava/lang/String;)V")))))).map { it.nodeId }, descriptor)
        }
        assertEquals(emptyList(), roots(main("(I)V"), bridge))
    }

    private fun main(descriptor: String, modifiers: Set<JvmModifier> = setOf(JvmModifier.STATIC),
        jvmVisibility: Visibility = Visibility.PUBLIC, synthesized: Boolean = false) =
        node(modifiers = modifiers, jvmVisibility = jvmVisibility, synthesized = synthesized).copy(id = NodeId("method:FacadeKt#main$descriptor"))

    private fun roots(vararg methods: GraphNode): List<NodeId> =
        JvmEntryPoint.find(graph(mapOf("FacadeKt" to methods.toList()))).map { it.nodeId }

    private fun graph(members: Map<String, List<GraphNode>>): CodeGraph = CodeGraph(
        members.flatMap { (owner, methods) -> methods + GraphNode(NodeId("class:$owner"), owner, NodeKind.CLASS) },
        members.flatMap { (owner, methods) -> methods.map { GraphEdge(NodeId("class:$owner"), it.id, EdgeKind.MEMBER) } },
    )
}
