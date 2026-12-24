package dev.kartograph.index

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.analysis.ReachabilityResult
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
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
    fun `kotlin top level main keeps the classes it starts`(@TempDir root: Path) {
        val graph = kotlinFixture(root, "LauncherMainKt", "StartedFromMain", "OnlyFromUnusedFunction")
        val result = analyze(graph)

        val main = JvmNodeId.methodId("$PACKAGE/LauncherMainKt", "main", "()V")
        assertEquals(listOf(RetentionReason.RUNTIME_ENTRY_POINT), result.retentionEvidenceFor(main).map { it.reason })
        assertEquals(setOf("class:$PACKAGE/OnlyFromUnusedFunction", "method:$PACKAGE/LauncherMainKt#neverCalledFromMain()V"),
            dead(graph, result))
    }

    @Test
    fun `private constants and serialVersionUID do not root an unused owner`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Unused { private static final int LIMIT = 3; int limit() { return LIMIT; } }
            class UnusedPayload implements java.io.Serializable { private static final long serialVersionUID = 1L; }
            class ExposedUid implements java.io.Serializable { static final long serialVersionUID = 2L; }
            class Shared { static final int VALUE = 4; }
        """)
        val result = analyze(graph)

        assertEquals(setOf("class:Unused", "class:UnusedPayload", "class:ExposedUid"), dead(graph, result))
        // 다른 class도 값으로 가져갈 수 있는 상수는 사용처 부재를 증명할 수 없어 계속 owner를 보존한다.
        assertEquals(listOf(RetentionReason.INLINE_CONSTANT), result.retentionEvidenceFor(NodeId("class:Shared")).map { it.reason })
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

    private fun analyze(graph: CodeGraph, vararg kept: String): ReachabilityResult = ReachabilityAnalyzer.analyze(graph,
        DefaultRetention.find(graph, kept.map { RetentionEvidence(NodeId(it), RetentionReason.KEEP_RULE, null) }, emptyList()))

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
        names.forEach { name -> Files.copy(compiled.resolve("$name.class"), target.resolve("$name.class")) }
        return ClassFileIndexer().index(listOf(root))
    }

    private companion object {
        const val PACKAGE = "dev/kartograph/index/fixture/retentionroots"
    }
}
