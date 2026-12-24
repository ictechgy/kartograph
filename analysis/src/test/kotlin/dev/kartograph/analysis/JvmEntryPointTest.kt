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
        val launcher = main(LAUNCHER)
        assertEquals(listOf(launcher.id), roots(listOf(launcher, main("(I)I"), main("()V"), main("([Ljava/lang/String;)I"), main("([Ljava/lang/Object;)V"))))
        assertEquals(emptyList(), roots(listOf(main(LAUNCHER, jvmVisibility = Visibility.PROTECTED))))
        assertEquals(emptyList(), roots(listOf(main(LAUNCHER, modifiers = emptySet()))))
    }

    @Test
    fun `synthetic launcher is a root and lends evidence only to the main it calls`() {
        // `private fun main()`의 본문은 private이고, `@JvmSynthetic fun main(args)`는 연결 메서드 자체가 본문이다.
        for (visibility in listOf(Visibility.PUBLIC, Visibility.PRIVATE)) {
            val body = main("()V", jvmVisibility = visibility)
            assertEquals(listOf(BRIDGE.id, body.id), roots(listOf(BRIDGE, body), BRIDGE.id to body.id))
        }
        assertEquals(listOf(BRIDGE.id), roots(listOf(BRIDGE)))
        // 같은 facade에 있어도 연결 메서드가 부르지 않으면 진입점이 아니다.
        assertEquals(listOf(BRIDGE.id), roots(listOf(BRIDGE, main("()V")) + SUSPENDED.map(::main)))
        val helper = main("(I)V")
        assertEquals(listOf(BRIDGE.id), roots(listOf(BRIDGE, helper), BRIDGE.id to helper.id))
        // 본문을 직접 적은 `main(String[])`이 부르는 다른 `main`은 도달할 뿐 진입점은 아니다.
        assertEquals(listOf(main(LAUNCHER).id), roots(listOf(main(LAUNCHER), main("()V")), main(LAUNCHER).id to main("()V").id))
        val other = method("OtherKt", "main", "()V")
        assertEquals(listOf(BRIDGE.id), roots(listOf(BRIDGE, other), BRIDGE.id to other.id))
    }

    @Test
    fun `suspend main is started through the adapter its launcher passes on`() {
        // Kotlin 2.x와 1.3이 만드는 어댑터 class 이름이다.
        for (name in listOf("FacadeKt\$main\$2" to "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;", "FacadeKt\$\$\$main" to "(Ljava/lang/Object;)Ljava/lang/Object;")) {
            val invoke = method(name.first, "invoke", name.second, setOf())
            for (descriptor in SUSPENDED) {
                val body = main(descriptor)
                val nodes = listOf(BRIDGE, main("()V"), body, invoke)
                assertEquals(listOf(BRIDGE.id, body.id), roots(nodes, BRIDGE.id to adapter(name.first), invoke.id to body.id), "$name $descriptor")
                // 연결 메서드가 넘기지 않은 class나 compiler가 만들지 않은 class의 호출은 근거가 아니다.
                assertEquals(listOf(BRIDGE.id), roots(nodes, invoke.id to body.id))
                assertEquals(listOf(BRIDGE.id), roots(nodes, BRIDGE.id to adapter(name.first), invoke.id to body.id, synthesizedAdapters = false))
                // 어댑터가 무인자 본문을 부르는 형태는 compiler가 만들지 않는다.
                assertEquals(listOf(BRIDGE.id), roots(nodes, BRIDGE.id to adapter(name.first), invoke.id to main("()V").id))
            }
        }
    }

    @Test
    fun `private suspend and multi-file mains are followed past the class of the launcher`() {
        val invoke = method("FacadeKt\$main\$2", "invoke", SUSPENDED[0], setOf())
        val body = main(SUSPENDED[0], jvmVisibility = Visibility.PRIVATE)
        val accessor = method("FacadeKt", "access\$main", SUSPENDED[0], setOf(JvmModifier.STATIC, JvmModifier.SYNTHETIC))
        assertEquals(listOf(BRIDGE.id, body.id), roots(listOf(BRIDGE, body, accessor, invoke),
            BRIDGE.id to adapter("FacadeKt\$main\$2"), invoke.id to accessor.id, accessor.id to body.id))
        // multi-file facade의 부분 class가 만든 어댑터는 facade의 `main`을 부른다.
        val facade = method("Facade", "main", SUSPENDED[0])
        assertEquals(listOf(BRIDGE.id, facade.id), roots(listOf(BRIDGE, facade, invoke),
            BRIDGE.id to adapter("FacadeKt\$main\$2"), invoke.id to facade.id))
    }

    private fun main(descriptor: String, modifiers: Set<JvmModifier> = setOf(JvmModifier.STATIC),
        jvmVisibility: Visibility = Visibility.PUBLIC) = method("FacadeKt", "main", descriptor, modifiers, jvmVisibility)

    private fun method(owner: String, name: String, descriptor: String, modifiers: Set<JvmModifier> = setOf(JvmModifier.STATIC),
        jvmVisibility: Visibility = Visibility.PUBLIC) = GraphNode(NodeId("method:$owner#$name$descriptor"), name, NodeKind.METHOD,
        jvmModifiers = modifiers, jvmVisibility = jvmVisibility, synthesized = JvmModifier.SYNTHETIC in modifiers)

    private fun adapter(name: String): NodeId = NodeId("class:$name")

    /** [uses]의 대상이 class면 REFERENCE, 메서드면 CALL 간선이다. */
    private fun roots(methods: List<GraphNode>, vararg uses: Pair<NodeId, NodeId>, synthesizedAdapters: Boolean = true): List<NodeId> {
        val owners = methods.groupBy { it.id.value.removePrefix("method:").substringBefore('#') }
        val classes = owners.keys.map { owner ->
            GraphNode(NodeId("class:$owner"), owner, NodeKind.CLASS, synthesized = synthesizedAdapters && '$' in owner)
        }
        val members = owners.flatMap { (owner, owned) -> owned.map { GraphEdge(NodeId("class:$owner"), it.id, EdgeKind.MEMBER) } }
        val used = uses.map { (from, to) -> GraphEdge(from, to, if (to.value.startsWith("class:")) EdgeKind.REFERENCE else EdgeKind.CALL) }
        return JvmEntryPoint.find(CodeGraph(methods + classes, members + used)).map { it.nodeId }
    }

    private companion object {
        const val LAUNCHER = "([Ljava/lang/String;)V"
        val SUSPENDED = listOf("(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
            "([Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")

        /** compiler가 만든 연결 메서드다. */
        val BRIDGE = GraphNode(NodeId("method:FacadeKt#main$LAUNCHER"), "main", NodeKind.METHOD, synthesized = true,
            jvmModifiers = setOf(JvmModifier.STATIC, JvmModifier.SYNTHETIC), jvmVisibility = Visibility.PUBLIC)
    }
}
