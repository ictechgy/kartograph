package dev.kartograph.index

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.NodeId
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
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

    @Test
    fun `classes reached only through dynamic constants run and stay reachable`(@TempDir root: Path) {
        // App의 bytecode에는 Link와 Loaded의 부트스트랩, 그 인자에 든 handle만 있고 나머지 class 이름은 어디에도 직접 나오지 않는다.
        val source = root.resolve("Link.java")
        Files.writeString(source, """
            package demo;
            import java.lang.invoke.*;
            public class Link {
                public static CallSite link(MethodHandles.Lookup lookup, String name, MethodType type, Object value) {
                    return new ConstantCallSite(MethodHandles.constant(Object.class, value));
                }
            }
            class ValueBootstrap {
                static Object value(MethodHandles.Lookup lookup, String name, Class<?> type, MethodHandle supplier) throws Throwable {
                    return "value:" + supplier.invoke();
                }
            }
            class Supplier { static Object supply() { return new Payload(); } }
            class Payload { public String toString() { return "payload"; } }
            class Loaded { static Object load(MethodHandles.Lookup lookup, String name, Class<?> type) { return "loaded"; } }
            class Direct { static void direct() { } }
            class Unused { static Object value(MethodHandles.Lookup lookup, String name, Class<?> type) { return null; } }
        """)
        val classes = Files.createDirectories(root.resolve("classes"))
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()))
        val supplier = Handle(Opcodes.H_INVOKESTATIC, "demo/Supplier", "supply", "()Ljava/lang/Object;", false)
        val value = ConstantDynamic("value", "Ljava/lang/Object;", Handle(Opcodes.H_INVOKESTATIC, "demo/ValueBootstrap", "value",
            "(${LOOKUP_ARGUMENTS}Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;", false), supplier)
        val loaded = ConstantDynamic("load", "Ljava/lang/Object;",
            Handle(Opcodes.H_INVOKESTATIC, "demo/Loaded", "load", "($LOOKUP_ARGUMENTS)Ljava/lang/Object;", false))
        val app = ClassWriter(0).apply {
            visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/App", null, "java/lang/Object", null)
            constantMethod("linked") {
                visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", Handle(Opcodes.H_INVOKESTATIC, "demo/Link", "link",
                    "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
                    false), value)
            }
            constantMethod("loaded") { visitLdcInsn(loaded) }
            constantMethod("direct") { visitLdcInsn(Handle(Opcodes.H_INVOKESTATIC, "demo/Direct", "direct", "()V", false)) }
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null).apply {
                visitCode()
                for (method in listOf("linked", "loaded", "direct")) {
                    visitMethodInsn(Opcodes.INVOKESTATIC, "demo/App", method, "()Ljava/lang/Object;", false)
                    visitInsn(Opcodes.POP)
                }
                visitInsn(Opcodes.RETURN); visitMaxs(1, 1); visitEnd()
            }
            visitEnd()
        }.toByteArray()
        Files.write(classes.resolve("demo/App.class"), app)
        // 실제 JVM도 이 class들을 실행한다. 미사용으로 보고하면 지웠을 때 깨진다.
        URLClassLoader(arrayOf(classes.toUri().toURL()), null).use { loader ->
            val type = loader.loadClass("demo.App")
            assertEquals("value:payload", type.getMethod("linked").invoke(null))
            assertEquals("loaded", type.getMethod("loaded").invoke(null))
        }

        val graph = ClassFileIndexer().index(listOf(classes))
        val result = ReachabilityAnalyzer.analyze(graph, DefaultRetention.find(graph, emptyList(), emptyList()))

        assertEquals(setOf("class:demo/Unused"), DeadFindings.collect(graph, result).mapTo(mutableSetOf()) { it.nodeId.value })
        val onlyApp = Files.createDirectories(root.resolve("app")).also { Files.write(it.resolve("App.class"), app) }
        assertEquals(setOf("demo/App", "demo/Link", "demo/ValueBootstrap", "demo/Supplier", "demo/Loaded", "demo/Direct"),
            ExternalReferenceScanner().scan(listOf(onlyApp)).filterTo(mutableSetOf()) { it.startsWith("demo/") })
    }

    @Test
    fun `types of an external method handle stay reachable however the handle is passed`(@TempDir root: Path) {
        // Helper는 dependency라 그 signature의 Payload는 App의 handle에만 나온다. 받는 쪽은 Object로만 다룬다.
        val payload = "package demo; public class Payload { }"
        val classes = compileJava(root.resolve("app"), "Payload" to payload, "Unused" to "package demo; class Unused { }")
        val library = compileJava(root.resolve("library"), "Helper" to """
            package demo;
            import java.lang.invoke.*;
            public class Helper {
                public static Object receive(Payload value) { return "received"; }
                public static CallSite link(MethodHandles.Lookup lookup, String name, MethodType type, Object first, Object second) {
                    return new ConstantCallSite(MethodHandles.constant(Object.class, String.valueOf(first != null && second != null)));
                }
                public static Object same(MethodHandles.Lookup lookup, String name, Class<?> type, Object value) { return value; }
            }
        """, "Payload" to payload)
        Files.delete(library.resolve("demo/Payload.class"))
        val receive = handle("demo/Helper", "receive", "(Ldemo/Payload;)Ljava/lang/Object;")
        val other = Handle(Opcodes.H_INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false)
        val constant = ConstantDynamic("same", "Ljava/lang/Object;",
            handle("demo/Helper", "same", "(${LOOKUP_ARGUMENTS}Ljava/lang/Object;)Ljava/lang/Object;"), receive)
        val link = handle("demo/Helper", "link", "(${LINK_ARGUMENTS}Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/invoke/CallSite;")
        val passed = mapOf<String, MethodVisitor.() -> Unit>(
            "constant and direct" to { visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", link, constant, receive) },
            "direct twice" to { visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", link, receive, receive) },
            "constant only" to { visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", link, constant, other) },
            "loaded handle" to { visitLdcInsn(receive) },
            "loaded constant" to { visitLdcInsn(constant) },
        )
        for ((name, instruction) in passed) {
            val onlyApp = writeApp(root.resolve("only"), classes, instruction)

            assertEquals(setOf("class:demo/Unused"), deadClasses(classes, library), name)
            // Payload를 지우면 JVM이 handle을 해석하다 실패한다.
            runApp(classes, library)
            assertPayloadMissing(name, onlyApp, library)
        }
    }

    @Test
    fun `types of an external bootstrap signature stay reachable`(@TempDir root: Path) {
        // 정적 인자가 없는 varargs나 null 상수를 받는 매개변수의 타입은 App의 부트스트랩 handle signature에만 남는다.
        val payload = "package demo; public class Payload { }"
        val classes = compileJava(root.resolve("app"), "Payload" to payload)
        val library = compileJava(root.resolve("library"), "Helper" to """
            package demo;
            import java.lang.invoke.*;
            public class Helper {
                public static CallSite varargs(MethodHandles.Lookup lookup, String name, MethodType type, Payload... values) {
                    return new ConstantCallSite(MethodHandles.constant(Object.class, "length=" + values.length));
                }
                public static CallSite typed(MethodHandles.Lookup lookup, String name, MethodType type, Payload value) {
                    return new ConstantCallSite(MethodHandles.constant(Object.class, "null=" + (value == null)));
                }
                public static CallSite untyped(MethodHandles.Lookup lookup, String name, MethodType type, Object value) {
                    return new ConstantCallSite(MethodHandles.constant(Object.class, "null=" + (value == null)));
                }
            }
        """, "Payload" to payload)
        Files.delete(library.resolve("demo/Payload.class"))
        val nothing = ConstantDynamic("nothing", "Ljava/lang/Object;",
            handle("java/lang/invoke/ConstantBootstraps", "nullConstant", "($LOOKUP_ARGUMENTS)Ljava/lang/Object;"))
        fun link(name: String, last: String) = handle("demo/Helper", name, "($LINK_ARGUMENTS$last)Ljava/lang/invoke/CallSite;")
        val external = setOf("demo/App", "demo/Helper")
        for ((bootstrap, arguments, expected) in listOf(
            Triple(link("varargs", "[Ldemo/Payload;"), emptyArray<Any>(), "length=0"),
            Triple(link("typed", "Ldemo/Payload;"), arrayOf<Any>(nothing), "null=true"),
        )) {
            val onlyApp = writeApp(root.resolve("only"), classes) { visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", bootstrap, *arguments) }

            assertEquals(expected, runApp(classes, library))
            assertPayloadMissing(bootstrap.name, onlyApp, library)
            assertEquals(emptySet(), deadClasses(classes, library), bootstrap.name)
            assertEquals(external + "demo/Payload", demoReferences(onlyApp), bootstrap.name)
        }
        // 같은 null 상수를 받아도 signature가 Object면 JVM은 Payload를 찾지 않는다. 이때는 계속 보고해야 한다.
        val onlyApp = writeApp(root.resolve("only"), classes) {
            visitInvokeDynamicInsn("make", "()Ljava/lang/Object;", link("untyped", "Ljava/lang/Object;"), nothing)
        }
        assertEquals("null=true", runApp(onlyApp, library))
        assertEquals(setOf("class:demo/Payload"), deadClasses(classes, library))
        assertEquals(external, demoReferences(onlyApp))
    }

    @Test
    fun `handle shared by a dynamic constant and an argument is one call with its types`() {
        val shared = handle("demo/Shared", "shared", "(Ldemo/SharedArgument;)Ldemo/SharedResult;")
        val constant = ConstantDynamic("value", "Ldemo/Value;", handle("demo/Bootstrap", "value", "(Ldemo/BootstrapArgument;)Ldemo/Value;"), shared)
        val facts = facts {
            visitInvokeDynamicInsn("make", "()V", handle("demo/Link", "link", "([Ldemo/LinkArgument;)Ldemo/LinkResult;"), constant, shared)
            visitLdcInsn(Handle(Opcodes.H_GETSTATIC, "demo/Holder", "field", "Ldemo/FieldType;", false))
        }

        assertEquals(listOf("BOOTSTRAP Link", "STATIC Shared", "BOOTSTRAP Bootstrap"), facts.calls.map { "${it.kind} ${it.owner.removePrefix("demo/")}" })
        assertEquals(setOf("Bootstrap", "BootstrapArgument", "Caller", "FieldType", "Holder", "Link", "LinkArgument", "LinkResult", "Shared",
            "SharedArgument", "SharedResult", "Value"),
            facts.edges.references("method:demo/Caller#run()V").mapTo(mutableSetOf()) { it.removePrefix("demo/") })
    }

    @Test
    fun `dynamic constant calls share the ordinal of the instruction that resolves them`() {
        val nested = handle("demo/Nested", "nested", "(Ldemo/NestedArgument;)V")
        val inner = ConstantDynamic("inner", "Ldemo/Inner;", handle("demo/InnerBootstrap", "inner", "()Ldemo/Inner;"), nested)
        val outer = ConstantDynamic("outer", "Ldemo/Outer;", handle("demo/OuterBootstrap", "outer", "()Ldemo/Outer;"), inner,
            Handle(Opcodes.H_GETSTATIC, "demo/Holder", "field", "Ldemo/FieldType;", false))
        val facts = facts {
            visitInvokeDynamicInsn("make", "()V", handle("demo/Link", "link", "()V"), handle("demo/Direct", "direct", "()V"), outer, inner)
            visitLdcInsn(outer)
            visitMethodInsn(Opcodes.INVOKESTATIC, "demo/After", "after", "()V", false)
        }

        // 한 명령이 같은 동적 상수를 두 번 써도 한 번만 세고, 뒤 호출은 다음 순번을 쓴다.
        assertEquals(listOf(
            "0 BOOTSTRAP Link.link", "0 STATIC Direct.direct", "0 BOOTSTRAP OuterBootstrap.outer", "0 BOOTSTRAP InnerBootstrap.inner",
            "0 STATIC Nested.nested", "1 BOOTSTRAP OuterBootstrap.outer", "1 BOOTSTRAP InnerBootstrap.inner", "1 STATIC Nested.nested",
            "2 STATIC After.after",
        ), facts.calls.map { "${it.ordinal} ${it.kind} ${it.owner.removePrefix("demo/")}.${it.name}" })
        assertEquals(setOf("After", "Caller", "Direct", "FieldType", "Holder", "Inner", "InnerBootstrap", "Link", "Nested", "NestedArgument", "Outer", "OuterBootstrap"),
            facts.edges.references("method:demo/Caller#run()V").mapTo(mutableSetOf()) { it.removePrefix("demo/") })
        assertTrue(facts.edges.any { it.kind == EdgeKind.FIELD_ACCESS && it.target.value == "field:demo/Holder#field:Ldemo/FieldType;" })
    }

    @Test
    fun `runtime models stay on their own call after a dynamic constant`(@TempDir root: Path) {
        val constant = ConstantDynamic("value", "Ljava/lang/Object;", handle("demo/Bootstrap", "value", "()Ljava/lang/Object;"))
        val caller = classWithRun {
            for (value in listOf(constant, handle("demo/Bootstrap", "value", "()Ljava/lang/Object;"))) { visitLdcInsn(value); visitInsn(Opcodes.POP) }
            visitLdcInsn("demo.Named")
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", false)
            visitInsn(Opcodes.POP)
            visitMethodInsn(Opcodes.INVOKESTATIC, "demo/Other", "other", "()V", false)
        }
        val named = ClassWriter(0).apply { visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/Named", null, "java/lang/Object", null); visitEnd() }.toByteArray()
        Files.write(root.resolve("Caller.class"), caller); Files.write(root.resolve("Named.class"), named)

        val calls = ClassFileIndexer().index(listOf(root)).externalCalls

        // 상수 명령을 세지 않으면 forName의 해석이 앞 순번의 부트스트랩 호출에 붙는다.
        assertEquals(mapOf("java/lang/Class" to listOf(NodeId("class:demo/Named"))),
            calls.filter { it.resolvedTargets.isNotEmpty() }.associate { it.owner to it.resolvedTargets })
        assertEquals(listOf(2), calls.filter { it.owner == "java/lang/Class" }.map { it.ordinal })
    }

    @Test
    fun `shared dynamic constants are expanded once`() {
        // 단계마다 앞 상수를 두 번 쓰면 펼친 경로는 2^64개다. 상수마다 한 번만 읽어야 끝난다.
        var constant = ConstantDynamic("leaf", "Ldemo/Leaf;", handle("demo/LeafBootstrap", "leaf", "()Ldemo/Leaf;"), Type.getObjectType("demo/Literal"))
        repeat(64) { level -> constant = ConstantDynamic("level$level", "Ldemo/Level;", handle("demo/LevelBootstrap", "level", "()Ldemo/Level;"), constant, constant) }
        val visitor = FactsVisitor()
        visitor.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/Caller", null, "java/lang/Object", emptyArray())
        requireNotNull(visitor.visitMethod(Opcodes.ACC_STATIC, "run", "()V", null, null)).apply { visitLdcInsn(constant); visitEnd() }
        visitor.visitEnd()

        val facts = visitor.facts()

        assertEquals(listOf("demo/LevelBootstrap", "demo/LeafBootstrap"), facts.calls.map { it.owner })
        assertEquals(setOf("demo/Caller", "demo/Leaf", "demo/LeafBootstrap", "demo/Level", "demo/LevelBootstrap", "demo/Literal"),
            facts.edges.references("method:demo/Caller#run()V"))
    }

    private fun compileJava(directory: Path, vararg sources: Pair<String, String>): Path {
        val files = sources.map { (name, text) -> Files.createDirectories(directory).resolve("$name.java").also { Files.writeString(it, text) }.toString() }
        val classes = Files.createDirectories(directory.resolve("classes"))
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), *files.toTypedArray()))
        return classes
    }

    /** `main`이 [instruction]을 한 번 실행하는 `demo.App`을 [classes]에 더하고, 그 class만 있는 class root를 [directory]에 만든다. */
    private fun writeApp(directory: Path, classes: Path, instruction: MethodVisitor.() -> Unit): Path {
        val app = ClassWriter(0).apply {
            visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/App", null, "java/lang/Object", null)
            constantMethod("run", instruction)
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null).apply {
                visitCode(); visitMethodInsn(Opcodes.INVOKESTATIC, "demo/App", "run", "()Ljava/lang/Object;", false)
                visitInsn(Opcodes.POP); visitInsn(Opcodes.RETURN); visitMaxs(1, 1); visitEnd()
            }
            visitEnd()
        }.toByteArray()
        for (root in listOf(classes, directory)) Files.write(Files.createDirectories(root.resolve("demo")).resolve("App.class"), app)
        return directory
    }

    private fun deadClasses(classes: Path, library: Path): Set<String> {
        val graph = ClassFileIndexer().indexWithObservations(listOf(classes), listOf(library)).graph
        val result = ReachabilityAnalyzer.analyze(graph, DefaultRetention.find(graph, emptyList(), emptyList()))
        return DeadFindings.collect(graph, result).mapTo(mutableSetOf()) { it.nodeId.value }
    }

    private fun demoReferences(root: Path): Set<String> =
        ExternalReferenceScanner().scan(listOf(root)).filterTo(mutableSetOf()) { it.startsWith("demo/") }

    private fun assertPayloadMissing(name: String, vararg roots: Path) {
        val failure = assertFailsWith<InvocationTargetException>(name) { runApp(*roots) }
        assertTrue(generateSequence(failure as Throwable) { it.cause }.any { "demo/Payload" in it.message.orEmpty() }, "$name: ${failure.cause}")
    }

    private fun runApp(vararg roots: Path): Any? = URLClassLoader(roots.map { it.toUri().toURL() }.toTypedArray(), null)
        .use { loader -> loader.loadClass("demo.App").getMethod("run").invoke(null) }

    private fun handle(owner: String, name: String, descriptor: String) = Handle(Opcodes.H_INVOKESTATIC, owner, name, descriptor, false)

    private fun facts(body: MethodVisitor.() -> Unit): ClassFacts = FactsVisitor().also { ClassReader(classWithRun(body)).accept(it, 0) }.facts()

    private fun classWithRun(body: MethodVisitor.() -> Unit): ByteArray = ClassWriter(0).apply {
        visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "demo/Caller", null, "java/lang/Object", null)
        visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "run", "()V", null, null).apply {
            visitCode(); body(); visitInsn(Opcodes.RETURN); visitMaxs(4, 0); visitEnd()
        }
        visitEnd()
    }.toByteArray()

    private fun ClassWriter.constantMethod(name: String, constant: MethodVisitor.() -> Unit) {
        visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
            visitCode(); constant(); visitInsn(Opcodes.ARETURN); visitMaxs(1, 0); visitEnd()
        }
    }

    private companion object {
        const val LINK_ARGUMENTS = "Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
        const val LOOKUP_ARGUMENTS = "Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/Class;"
    }

    private fun Iterable<GraphEdge>.references(source: String): Set<String> =
        filter { it.source == NodeId(source) && it.kind == EdgeKind.REFERENCE }.mapTo(sortedSetOf()) { it.target.value.removePrefix("class:") }
}
