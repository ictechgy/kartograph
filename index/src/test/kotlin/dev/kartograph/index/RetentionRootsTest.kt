package dev.kartograph.index

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.analysis.ReachabilityResult
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import dev.kartograph.core.Visibility
import dev.kartograph.index.fixture.retentionroots.StartedFromMain
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** 실제 compiler 산출물에서 launcher `main`과 치환된 상수가 만드는 보존 root를 확인한다. */
class RetentionRootsTest {
    @Test
    fun `java launcher main keeps the classes it starts but not unrelated members`(@TempDir root: Path) {
        val graph = compile(root, """
            public class App {
                public static void main(String[] args) { new Service().run(); }
                public static void unusedHelper() { new OnlyFromHelper(); }
            }
            class Service { void run() {} }
            class OnlyFromHelper {}
            class Lookalike { static void main(String[] args) { new OnlyFromLookalike(); } }
            class OnlyFromLookalike {}
        """)
        val result = analyze(graph)

        val main = JvmNodeId.methodId("App", "main", "([Ljava/lang/String;)V")
        assertEquals(listOf(RetentionReason.RUNTIME_ENTRY_POINT), result.retentionEvidenceFor(main).map { it.reason })
        assertEquals(setOf("class:Lookalike", "class:OnlyFromHelper", "class:OnlyFromLookalike"), dead(graph, result))
    }

    @Test
    fun `main overloads the launcher never starts are not roots`(@TempDir root: Path) {
        val graph = compile(root, """
            public class App {
                public static void main(String[] args) { new Service(); }
                public static int main(int code) { new OnlyFromOrdinaryMethod(); return code; }
                public static void main() { new OnlyFromNoArgument(); }
                public static int main(String[] args, int code) { new OnlyFromTwoArguments(); return code; }
            }
            class Returning { public static int main(String[] args) { new OnlyFromReturning(); return 0; } }
            class Service {}
            class OnlyFromOrdinaryMethod {}
            class OnlyFromNoArgument {}
            class OnlyFromTwoArguments {}
            class OnlyFromReturning {}
        """)
        val result = analyze(graph)

        assertEquals(setOf("method:App#main([Ljava/lang/String;)V"), entryPoints(graph, result))
        // overload 자체는 이름만 보고 보고에서 빼지만, 그 메서드가 부르는 class까지 숨기지는 않는다.
        assertEquals(setOf("class:OnlyFromNoArgument", "class:OnlyFromOrdinaryMethod", "class:OnlyFromReturning",
            "class:OnlyFromTwoArguments", "class:Returning"), dead(graph, result))
    }

    @Test
    fun `kotlin suspend main keeps the classes it starts`(@TempDir root: Path) {
        val launcher = "$PACKAGE/suspended/SuspendMainKt"
        val graph = kotlinFixture(root, "suspended/SuspendMainKt", "suspended/SuspendMainKt\$main\$2",
            "suspended/StartedFromSuspendMain", "suspended/OnlyFromOverload")
        val result = analyze(graph)

        val main = JvmNodeId.methodId(launcher, "main", "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")
        assertEquals(listOf(RetentionReason.RUNTIME_ENTRY_POINT), result.retentionEvidenceFor(main).map { it.reason })
        assertEquals(setOf("class:$PACKAGE/suspended/OnlyFromOverload"), dead(graph, result))
    }

    @Test
    fun `kotlin top level main keeps the classes it starts`(@TempDir root: Path) {
        val graph = kotlinFixture(root, "LauncherMainKt", "StartedFromMain", "OnlyFromUnusedFunction")
        val result = analyze(graph)

        val main = JvmNodeId.methodId("$PACKAGE/LauncherMainKt", "main", "()V")
        assertEquals(listOf(RetentionReason.RUNTIME_ENTRY_POINT), result.retentionEvidenceFor(main).map { it.reason })
        assertEquals(setOf("class:$PACKAGE/OnlyFromUnusedFunction", "method:$PACKAGE/LauncherMainKt#neverCalledFromMain()V"),
            dead(graph, result))
    }

    @Test
    fun `kotlin mains started by a synthetic launcher keep their classes`(@TempDir root: Path) {
        // 본문이 private이거나(연결 메서드가 직접 부른다) launcher가 부르는 메서드 자체가 synthetic이다.
        val launcher = "main([Ljava/lang/String;)V"
        val suspended = "main(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        for ((name, expected) in listOf(
            listOf("privatemain/PrivateMainKt", "privatemain/StartedFromPrivateMain") to setOf(launcher, "main()V"),
            listOf("syntheticmain/SyntheticMainKt", "syntheticmain/StartedFromSyntheticMain") to setOf(launcher),
            listOf("privatesuspended/PrivateSuspendMainKt", "privatesuspended/PrivateSuspendMainKt\$main\$2",
                "privatesuspended/StartedFromPrivateSuspendMain") to setOf(launcher, suspended),
        )) {
            val graph = kotlinFixture(root.resolve(name.first().substringBefore('/')), *name.toTypedArray())
            val result = analyze(graph)

            assertEquals(emptySet(), dead(graph, result), name.first())
            assertEquals(expected.mapTo(sortedSetOf()) { "method:$PACKAGE/${name.first()}#$it" }, entryPoints(graph, result))
        }
    }

    @Test
    fun `kotlin launcher starts only one of two mains in a file`(@TempDir root: Path) {
        val graph = kotlinFixture(root, "mixedmain/MixedMainKt", "mixedmain/MixedMainKt\$main\$2",
            "mixedmain/OnlyFromUnselectedMain", "mixedmain/StartedFromSelectedMain")
        val result = analyze(graph)

        val facade = "method:$PACKAGE/mixedmain/MixedMainKt#main"
        assertEquals(setOf("$facade([Ljava/lang/String;)V", "$facade([Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"),
            entryPoints(graph, result))
        // 이름만 보고 보고에서 뺀 `main()`도 실행되지 않으므로 그 메서드에서만 쓰는 class는 보고한다.
        assertFalse(NodeId("$facade()V") in result.reachableNodeIds)
        assertEquals(setOf("class:$PACKAGE/mixedmain/OnlyFromUnselectedMain"), dead(graph, result))
    }

    @Test
    fun `private constants do not root an unused owner`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Unused { private static final int LIMIT = 3; int limit() { return LIMIT; } }
            class UnusedPayload implements java.io.Serializable { private static final long serialVersionUID = 1L; }
            class ExposedUid implements java.io.Serializable { static final long serialVersionUID = 2L; }
            class Shared { static final int VALUE = 4; }
        """)
        val result = analyze(graph)

        assertEquals(setOf("class:Unused", "class:UnusedPayload"), dead(graph, result))
        // 다른 class도 값으로 가져갈 수 있는 상수는 사용처 부재를 증명할 수 없어 계속 owner를 보존한다. 이름은 가시성을 바꾸지 않는다.
        for (owner in listOf("class:ExposedUid", "class:Shared")) {
            assertEquals(listOf(RetentionReason.INLINE_CONSTANT), result.retentionEvidenceFor(NodeId(owner)).map { it.reason })
        }
    }

    @Test
    fun `serialVersionUID read as a value keeps its declaring class`(@TempDir root: Path) {
        val graph = compile(root, """
            public class App {
                public static void main(String[] args) { System.out.println(Payload.serialVersionUID + new Extra().version()); }
            }
            class Payload implements java.io.Serializable { public static final long serialVersionUID = 1L; }
            class Extra {
                long version() { return Key.serialVersionUID; }
                static class Key implements java.io.Serializable { private static final long serialVersionUID = 2L; }
            }
            class Forgotten { static class Key implements java.io.Serializable { private static final long serialVersionUID = 3L; } }
        """)
        // javac가 값을 복사해 두 읽기 모두 bytecode에는 사용 간선이 없다. 지우면 컴파일이 깨지는 class다.
        for (field in listOf("field:Payload#serialVersionUID:J", "field:Extra\u0024Key#serialVersionUID:J")) {
            assertTrue(graph.incomingEdgesTo(NodeId(field)).none { it.kind.impliesUsage }, field)
        }

        assertEquals(setOf("class:Forgotten", "class:Forgotten\u0024Key"), dead(graph, analyze(graph)))
    }

    @Test
    fun `private constants stay explained when their owner is reachable`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Used implements java.io.Serializable {
                private static final long serialVersionUID = 1L;
                private static final int LIMIT = 3;
                int limit() { return LIMIT; }
            }
        """)
        val result = analyze(graph, "class:Used")

        for (field in listOf("field:Used#LIMIT:I", "field:Used#serialVersionUID:J")) {
            assertContains(result.reachableNodeIds, NodeId(field))
            assertEquals(listOf(RetentionReason.INLINE_CONSTANT), result.retentionEvidenceFor(NodeId(field)).map { it.reason })
        }
        assertEquals(listOf(RetentionReason.KEEP_RULE), result.retentionEvidenceFor(NodeId("class:Used")).map { it.reason })
    }

    @Test
    fun `private constant owner stays when a class of the same private scope is reachable`(@TempDir root: Path) {
        // 중첩 class의 private 상수는 바깥 class가 값으로 가져가도 bytecode에 참조가 남지 않는다.
        val graph = compile(root, """
            public class Outer {
                int limit() { return Keys.LIMIT; }
                static class Keys { private static final int LIMIT = 3; private static final String NEXT = Chained.class.getName(); }
            }
            class Chained { static class Values { private static final int DEPTH = 5; } int depth() { return Values.DEPTH; } }
            class Elsewhere { static class Keys { private static final int LIMIT = 7; } }
        """)
        assertTrue(graph.incomingEdgesTo(NodeId("field:Outer\u0024Keys#LIMIT:I")).none { it.kind.impliesUsage })
        val result = analyze(graph, "class:Outer")

        // Outer → Outer.Keys(상수) → Chained(정적 초기화) → Chained.Values(상수)로 범위 확장이 이어진다.
        assertEquals(setOf("class:Elsewhere", "class:Elsewhere\u0024Keys"), dead(graph, result))
        for (owner in listOf("class:Outer\u0024Keys", "class:Chained\u0024Values")) {
            assertEquals(listOf(RetentionReason.INLINE_CONSTANT), result.retentionEvidenceFor(NodeId(owner)).map { it.reason })
        }
    }

    @Test
    fun `kotlin file private constant follows the classes of its file`(@TempDir root: Path) {
        val graph = kotlinFixture(root, "ScopedConstantsKt", "FileScopedConstantReader", "StartedFromMain")
        val constant = NodeId("field:$PACKAGE/ScopedConstantsKt#FILE_SCOPED_LIMIT:I")
        assertTrue(constant in graph.nodes)

        assertFalse(constant in analyze(graph).reachableNodeIds)
        assertFalse(constant in analyze(graph, "class:$PACKAGE/StartedFromMain").reachableNodeIds,
            "another file of the same package cannot read a file-private constant")
        assertTrue(constant in analyze(graph, "class:$PACKAGE/FileScopedConstantReader").reachableNodeIds)
    }

    @Test
    fun `scoped constants join private member retention until nothing changes`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Outer {
                int limit() { return Keys.LIMIT; }
                static class Keys { private static final int LIMIT = 3; public void open() { Target.used(); } }
            }
            class Target { static void used() {} }
        """)
        val evidence = DefaultRetention.find(graph, listOf(RetentionEvidence(NodeId("class:Outer"), RetentionReason.KEEP_RULE, null)),
            emptyList(), includePrivateMembers = true)
        val result = ReachabilityAnalyzer.analyze(graph, evidence)

        assertTrue(NodeId("class:Target") in result.reachableNodeIds)
        assertEquals(evidence.size, evidence.distinct().size)
    }

    @Test
    fun `scope chain of many constants opens every scope once`(@TempDir root: Path) {
        // 도달한 범위가 다음 범위를 하나씩 여는 사슬이다. 회차마다 남은 상수를 모두 다시 거르면 상수 수의 제곱이 든다.
        val depth = 3_000
        val nodes = (0..depth).flatMap { index ->
            listOf(GraphNode(NodeId("class:p/C$index"), "C$index", NodeKind.CLASS),
                GraphNode(NodeId("class:p/C$index\u0024Keys"), "Keys", NodeKind.CLASS),
                GraphNode(NodeId("field:p/C$index\u0024Keys#LIMIT:I"), "LIMIT", NodeKind.FIELD, jvmVisibility = Visibility.PRIVATE,
                    attributes = setOf(NodeAttribute.COMPILE_TIME_CONSTANT)))
        }
        val edges = (0..depth).flatMap { index ->
            listOf(GraphEdge(NodeId("class:p/C$index\u0024Keys"), NodeId("field:p/C$index\u0024Keys#LIMIT:I"), EdgeKind.MEMBER),
                GraphEdge(NodeId("class:p/C$index\u0024Keys"), NodeId("class:p/C${index + 1}"), EdgeKind.REFERENCE))
        }.filter { edge -> edge.target != NodeId("class:p/C${depth + 1}") }
        val graph = CodeGraph(nodes, edges)

        assertEquals(emptySet(), dead(graph, analyze(graph, "class:p/C0")))
        assertEquals(2 * depth, dead(graph, analyze(graph, "class:p/C$depth")).size)
    }

    @Test
    fun `many constants of one reached scope are retained together`() {
        // 한 회차에 함께 고른 상수를 목록에서 하나씩 찾아 지우면 여기서도 상수 수의 제곱이 든다.
        val owner = GraphNode(NodeId("class:p/Outer\u0024Keys"), "Keys", NodeKind.CLASS)
        val constants = (1..20_000).map { index ->
            GraphNode(NodeId("field:p/Outer\u0024Keys#LIMIT_$index:I"), "LIMIT_$index", NodeKind.FIELD, jvmVisibility = Visibility.PRIVATE,
                attributes = setOf(NodeAttribute.COMPILE_TIME_CONSTANT))
        }
        val graph = CodeGraph(constants + owner + GraphNode(NodeId("class:p/Outer"), "Outer", NodeKind.CLASS),
            constants.map { GraphEdge(owner.id, it.id, EdgeKind.MEMBER) })

        val result = analyze(graph, "class:p/Outer")

        assertTrue(owner.id in result.reachableNodeIds)
        assertTrue(constants.all { result.retentionEvidenceFor(it.id).single().reason == RetentionReason.INLINE_CONSTANT })
        assertEquals(setOf(owner.id.value, "class:p/Outer"), dead(graph, analyze(graph)))
    }

    private fun analyze(graph: CodeGraph, vararg kept: String): ReachabilityResult = ReachabilityAnalyzer.analyze(graph,
        DefaultRetention.find(graph, kept.map { RetentionEvidence(NodeId(it), RetentionReason.KEEP_RULE, null) }, emptyList()))

    private fun entryPoints(graph: CodeGraph, result: ReachabilityResult): Set<String> = graph.nodes.keys
        .filter { id -> result.retentionEvidenceFor(id).any { it.reason == RetentionReason.RUNTIME_ENTRY_POINT } }.mapTo(sortedSetOf()) { it.value }

    private fun dead(graph: CodeGraph, result: ReachabilityResult): Set<String> =
        DeadFindings.collect(graph, result).mapTo(sortedSetOf()) { it.nodeId.value }

    private fun compile(root: Path, source: String): CodeGraph {
        val file = root.resolve(requireNotNull(Regex("public class (\\w+)").find(source)).groupValues[1] + ".java")
        Files.writeString(file, source)
        val classes = Files.createDirectories(root.resolve("classes"))
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(), file.toString()))
        return ClassFileIndexer().index(listOf(classes))
    }

    /** test 전체 class root에는 다른 root가 섞이므로 필요한 Kotlin fixture class만 옮겨 색인한다. */
    private fun kotlinFixture(root: Path, vararg names: String): CodeGraph {
        val compiled = Path.of(StartedFromMain::class.java.protectionDomain.codeSource.location.toURI()).resolve(PACKAGE)
        val target = Files.createDirectories(root.resolve(PACKAGE))
        names.forEach { name ->
            Files.createDirectories(target.resolve(name).parent)
            Files.copy(compiled.resolve("$name.class"), target.resolve("$name.class"))
        }
        return ClassFileIndexer().index(listOf(root))
    }

    private companion object {
        const val PACKAGE = "dev/kartograph/index/fixture/retentionroots"
    }
}
