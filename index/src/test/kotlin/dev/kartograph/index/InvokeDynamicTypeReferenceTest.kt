package dev.kartograph.index

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.NodeId
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/** invokedynamic에만 남는 타입 참조가 그래프에 이어지는지 고정한다. */
class InvokeDynamicTypeReferenceTest {
    @Test
    fun `functional interface seen only at a lambda call site is reachable`(@TempDir root: Path) {
        val source = root.resolve("App.java")
        // Callback과 Payload는 lambda를 만드는 명령의 descriptor와 method type 상수에만 나온다.
        Files.writeString(source, """
            public class App {
                public static void main(String[] args) { System.out.println(create()); }
                static Object create() { return (Callback) value -> { }; }
            }
            interface Callback { void on(Payload value); }
            class Payload { }
            class Unused { }
        """)
        val classes = Files.createDirectories(root.resolve("classes"))
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()))
        val graph = ClassFileIndexer().index(listOf(classes))

        // 메서드는 invokedynamic과 무관하게 자기 owner도 참조한다.
        assertEquals(setOf("App", "Callback", "Payload"), graph.edges.references("method:App#create()Ljava/lang/Object;").filterTo(mutableSetOf()) { '/' !in it })
        val result = ReachabilityAnalyzer.analyze(graph, DefaultRetention.find(graph, emptyList(), emptyList()))
        assertEquals(setOf("class:Unused"), DeadFindings.collect(graph, result).mapTo(mutableSetOf()) { it.nodeId.value })
    }

    @Test
    fun `class method type and dynamic constants in bootstrap arguments are references`() {
        val bootstrap = Handle(Opcodes.H_INVOKESTATIC, "demo/Bootstrap", "link", "()V", false)
        val writer = ClassWriter(0).apply {
            visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/Caller", null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "run", "()V", null, null).apply {
                visitCode()
                visitInvokeDynamicInsn("make", "(I[Ldemo/Captured;)Ldemo/Produced;", bootstrap,
                    Type.getObjectType("demo/Literal"), Type.getType("[[Ldemo/Element;"), Type.getMethodType("(Ldemo/Argument;)Ldemo/Caller;"),
                    ConstantDynamic("constant", "Ldemo/Constant;", bootstrap, Type.getObjectType("demo/Nested")), "demo/OnlyText", 7)
                visitMaxs(2, 0)
                visitEnd()
            }
            visitEnd()
        }
        val facts = FactsVisitor().also { ClassReader(writer.toByteArray()).accept(it, 0) }.facts()

        // 문자열·숫자 상수는 class 이름처럼 생겼어도 타입 참조가 아니다.
        assertEquals(setOf("Argument", "Bootstrap", "Caller", "Captured", "Constant", "Element", "Literal", "Nested", "Produced"),
            facts.edges.references("method:demo/Caller#run()V").mapTo(mutableSetOf()) { it.removePrefix("demo/") })
    }

    private fun Iterable<GraphEdge>.references(source: String): Set<String> =
        filter { it.source == NodeId(source) && it.kind == EdgeKind.REFERENCE }.mapTo(sortedSetOf()) { it.target.value.removePrefix("class:") }
}
