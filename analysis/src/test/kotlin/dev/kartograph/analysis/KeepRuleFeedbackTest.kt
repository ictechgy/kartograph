package dev.kartograph.analysis

import dev.kartograph.core.*
import kotlin.test.*

class KeepRuleFeedbackTest {
    @Test fun `strict hierarchy failures report every applicable rule once`() {
        val nodes = listOf("Example", "ExampleSibling", "Other").map { name ->
            GraphNode(NodeId("class:$name"), name, NodeKind.CLASS,
                supertypes = setOf(if (name == "Other") "external/MissingB" else "external/MissingA"))
        }
        val inherited = CodeGraph(nodes, emptyList())
        val rules = listOf(
            KeepRule(KeepDeclarationKind.CLASS, "Example*", "external.ContractA", SourceLocation("keep.pro", 3)),
            KeepRule(KeepDeclarationKind.CLASS, "Other", "external.ContractB", SourceLocation("consumer.pro", 7)),
            KeepRule(KeepDeclarationKind.CLASS, "Absent", "external.Unknown", SourceLocation("unused.pro", 9)),
        )
        val failure = assertFailsWith<IncompleteKeepRuleHierarchyException> { KeepRuleRetention.find(inherited, rules) }
        val message = failure.message.orEmpty()
        assertEquals(1, Regex("keep\\.pro:3").findAll(message).count())
        assertEquals(1, Regex("consumer\\.pro:7").findAll(message).count())
        assertFalse("unused.pro" in message)
        val unknown = KeepRuleRetention.find(inherited, rules, lenient = true)
        // 모든 정점은 첫 규칙의 근거 하나로 unknown이 되고, 상속을 확인하지 못한 나머지 규칙은 근거 하나씩만 더한다.
        assertEquals(nodes.size + 1, unknown.size)
        assertEquals(nodes.map { it.id }.toSet(), unknown.map { it.nodeId }.toSet())
        assertTrue(unknown.all { it.reason == RetentionReason.UNKNOWN_KEEP_RULE })
        assertEquals(listOf(rules[2]), KeepRuleRetention.unmatched(rules, unknown))
        val hierarchy = ClassHierarchy(mapOf("external/MissingA" to setOf("external/ContractA"),
            "external/MissingB" to setOf("external/ContractB"), "external/ContractA" to emptySet(),
            "external/ContractB" to emptySet()))
        assertTrue(KeepRuleRetention.find(inherited, rules, hierarchy).all { it.reason == RetentionReason.KEEP_RULE })
    }
    private val owner = GraphNode(NodeId("class:Example"), "Example", NodeKind.CLASS)
    private val method = GraphNode(NodeId("method:Example#work()V"), "work", NodeKind.METHOD)
    private val graph = CodeGraph(listOf(owner, method), listOf(GraphEdge(owner.id, method.id, EdgeKind.MEMBER)))
    @Test fun `global disabled shrinking retains methods with distinct evidence`() {
        val rules = listOf(KeepRule(KeepDeclarationKind.CLASS, "**", location = SourceLocation("keep.pro", 1), shrinkingDisabled = true))
        val evidence = KeepRuleRetention.find(graph, rules)
        assertEquals(graph.nodeIds.toSet(), evidence.map { it.nodeId }.toSet())
        assertTrue(evidence.all { it.reason == RetentionReason.SHRINKING_DISABLED })
        assertTrue(KeepRuleRetention.unmatched(rules, evidence).isEmpty())
        assertTrue(KeepRuleRetention.find(graph, emptyList()).isEmpty())
    }
    @Test fun `unknown rule remains unknown instead of proving runtime entry`() {
        val evidence = KeepRuleRetention.find(graph, listOf(KeepRule(KeepDeclarationKind.CLASS, "**", location = SourceLocation("keep.pro", 1), unresolved = true)))
        assertEquals(graph.nodeCount, evidence.size)
        assertTrue(evidence.all { it.reason == RetentionReason.UNKNOWN_KEEP_RULE })
        val reachability = ReachabilityAnalyzer.analyze(graph, evidence)
        val result = SymbolQuery.query(graph, reachability, owner.id.value, listOf("unknown-keep-rules")).result!!
        assertEquals("unknown", result.reachability.state)
    }
    @Test fun `missing hierarchy stays unknown in lenient mode and strict fails`() {
        val inherited = CodeGraph(listOf(owner.copy(supertypes = setOf("external/Missing")), method), graph.edges)
        val rules = listOf(KeepRule(KeepDeclarationKind.CLASS, "Example", "external/Contract".replace('/', '.'), SourceLocation("keep.pro", 1)))
        assertFailsWith<IncompleteKeepRuleHierarchyException> { KeepRuleRetention.find(inherited, rules) }
        val evidence = KeepRuleRetention.find(inherited, rules, lenient = true)
        assertEquals(inherited.nodeIds.toSet(), evidence.map { it.nodeId }.toSet())
        assertTrue(evidence.all { it.reason == RetentionReason.UNKNOWN_KEEP_RULE })
    }
    @Test fun `unknown rules add evidence per node once instead of per node and rule`() {
        val nodes = (0 until 200).map { GraphNode(NodeId("class:Type$it"), "Type$it", NodeKind.CLASS) }
        val rules = (1..100).map { KeepRule(KeepDeclarationKind.CLASS, "**", location = SourceLocation("keep.pro", it), unresolved = true) } +
            KeepRule(KeepDeclarationKind.CLASS, "Absent", location = SourceLocation("keep.pro", 101))
        val evidence = KeepRuleRetention.find(CodeGraph(nodes, emptyList()), rules, lenient = true)
        assertEquals(nodes.size, evidence.size)
        assertEquals(setOf(SourceLocation("keep.pro", 1)), evidence.map { it.location }.toSet())
        // 근거가 없는 미해결 규칙은 일치하지 않은 규칙이 아니다.
        assertEquals(listOf("Absent"), KeepRuleRetention.unmatched(rules, evidence).map { it.classNamePattern })
    }
    @Test fun `one sided member descriptors constrain only their own side`() {
        fun method(descriptor: String) = GraphNode(NodeId("method:Example#load$descriptor"), "load", NodeKind.METHOD,
            jvmSignature = "Example#load$descriptor")
        val methods = listOf("()V", "(I)V", "(I)LResult;", "()[LResult;").map(::method)
        val graph = CodeGraph(methods + owner, methods.map { GraphEdge(owner.id, it.id, EdgeKind.MEMBER) })
        fun kept(condition: KeepMemberCondition) = KeepRuleRetention.find(graph, listOf(KeepRule(KeepDeclarationKind.CLASS, "Example",
            location = SourceLocation("keep.pro", 1), keptMembers = listOf(condition)))).map { it.nodeId.value.substringAfter("#load", "class") }
        val any = KeepMemberCondition(KeepMemberKind.METHODS, namePattern = "load")
        assertEquals(setOf("class", "()V", "(I)V"), kept(any.copy(jvmReturnDescriptor = "V")).toSet())
        assertEquals(setOf("class", "(I)V", "(I)LResult;"), kept(any.copy(jvmParameterDescriptor = "(I)")).toSet())
        assertEquals(setOf("class", "()[LResult;"), kept(any.copy(jvmReturnDescriptor = "[LResult;", jvmParameterDescriptor = "()")).toSet())
    }
    @Test fun `comma separated class names match any listed pattern`() {
        val nodes = listOf("app/First", "app/deep/Second", "other/Third").map { GraphNode(NodeId("class:$it"), it, NodeKind.CLASS) }
        val rule = KeepRule(KeepDeclarationKind.CLASS, "app.First,app.**.Sec*", location = SourceLocation("keep.pro", 1))
        assertEquals(nodes.take(2).map { it.id }, KeepRuleRetention.find(CodeGraph(nodes, emptyList()), listOf(rule)).map { it.nodeId })
    }
}
