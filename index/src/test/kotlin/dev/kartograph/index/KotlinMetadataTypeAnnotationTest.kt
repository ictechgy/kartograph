package dev.kartograph.index

import dev.kartograph.analysis.DeadFindings
import dev.kartograph.analysis.PrivateMemberRetention
import dev.kartograph.analysis.ReachabilityAnalyzer
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.EdgeOrigin
import dev.kartograph.core.GraphEdge
import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionEvidence
import dev.kartograph.core.RetentionReason
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

/**
 * `-Xemit-jvm-type-annotations` 없이 compile한 Kotlin 타입 어노테이션은 class 파일이 아니라 metadata에만 남는다. 그 metadata에서
 * 선언 정점 → 어노테이션 class 간선을 잇는지 실제 kotlinc 산출물로 확인한다.
 */
class KotlinMetadataTypeAnnotationTest {
    private val pkg = "dev/kartograph/index/fixture/metadatatypeannotations"
    private val holder = "$pkg/MetadataTypeHolder"

    @Test
    fun `metadata-only Kotlin type annotations reach their annotation classes from the declaring vertex`(@TempDir root: Path) {
        val classes = copyFixture(root)
        val uncached = ClassFileIndexer().indexWithObservations(listOf(classes), emptyList()).graph
        val cache = ClassIndexCache(root.resolve("cache"), "metadata-type-annotation-regression")
        val cold = ClassFileIndexer(cache).indexWithObservations(listOf(classes), emptyList())
        val warm = ClassFileIndexer(cache).indexWithObservations(listOf(classes), emptyList())
        assertEquals(uncached.edges, cold.graph.edges, "cache miss")
        assertEquals(uncached.edges, warm.graph.edges, "cache hit")
        assertTrue(warm.statistics.cacheHits > 0 && warm.statistics.cacheMisses == 0, warm.statistics.toString())
        val graph = warm.graph

        val describe = method("describe", "(Ljava/lang/String;[ILjava/util/List;)Ljava/lang/String;")
        val valued = method("valued", "(Ljava/lang/String;)Ljava/lang/String;")
        for ((source, annotation) in listOf(
            JvmNodeId.classId("$pkg/Boxed") to "OnSupertypeArgument",
            method("<init>", "(I)V") to "OnConstructorParameter",
            method("getSize", "()I") to "OnConstructorParameter",
            JvmNodeId.fieldId(holder, "size", "I") to "OnConstructorParameter",
            method("getLabel", "()Ljava/lang/String;") to "OnPropertyType",
            method("setLabel", "(Ljava/lang/String;)V") to "OnPropertyType",
            JvmNodeId.fieldId(holder, "label", "Ljava/lang/String;") to "OnPropertyType",
            method("setTagged", "(Ljava/lang/String;)V") to "OnSetterParameter",
            describe to "OnBound",
            describe to "OnParameter",
            describe to "OnVararg",
            describe to "OnTypeArgument",
            describe to "OnReturn",
            method("twice", "(Ljava/lang/String;)Ljava/lang/String;") to "OnReceiver",
            method("nested", "(I)I") to "Container\$Inner",
            method("outer", "(L$pkg/Generic\$Inner;)I") to "OnOuterTypeArgument",
            valued to "WithValues",
            method("abbreviated", "(Ljava/lang/String;)Ljava/lang/String;") to "OnAbbreviationOnly",
        )) {
            assertEquals(1, metadataEdge(graph, source, annotation, EdgeKind.ANNOTATION)?.weight, "$source -> $annotation")
        }
        // typealias를 쓰는 자리는 펼친 타입에 그 어노테이션이 남는다. 한 선언에 두 번 나와도 간선은 한 번이다.
        val function1 = "Lkotlin/jvm/functions/Function1;"
        val register = method("register", "($function1$function1$function1$function1)V")
        assertEquals(1, metadataEdge(graph, register, "InAlias", EdgeKind.ANNOTATION)?.weight, "typealias expansion")
        for (value in listOf("ValueOnly", "ValueMode", "NestedValue", "NestedValueOnly", "ArrayValueOnly", "ArrayTypeValueOnly")) {
            assertTrue(metadataEdge(graph, valued, value, EdgeKind.REFERENCE) != null, "annotation value $value")
        }
        // 같은 정점에서 같은 class로 가는 class 파일 간선(여기서는 선언 어노테이션)이 있으면 metadata 간선을 겹쳐 내지 않는다.
        val both = graph.outgoingEdgesFrom(method("both", "(I)I")).filter { it.target == JvmNodeId.classId("$pkg/OnFunctionAndType") }
        assertEquals(listOf(EdgeOrigin.BYTECODE), both.map(GraphEdge::origin), "declaration annotation edge only")
        // 타입 어노테이션은 선언 어노테이션 목록(keep 규칙의 `@Annotation` 조건이 읽는다)에 들어가지 않는다.
        assertEquals(emptyList(), requireNotNull(graph.node(describe)).annotations.filter { it.startsWith(pkg) })

        val roots = listOf(RetentionEvidence(JvmNodeId.methodId("$pkg/MetadataTypeAnnotationFixturesKt", "useMetadataTypeAnnotations",
            "(L$holder;)I"), RetentionReason.KEEP_RULE, null))
        // 남는 보고: 쓰지 않는 typealias·함수·class의 것, 어디에도 쓰지 않는 것, metadata에도 남지 않는 본문 지역 변수 타입의 것.
        val expected = listOf("InUnusedAlias", "NeverUsed", "OnLocalVariable", "OnUnreachedClass", "OnUnusedFunction", "UnreachedTypeHolder")
        assertEquals(expected, reported(graph, roots, includePrivateMembers = false))
        // private 모드는 reachable owner의 비-private member(`unused`)를 진입점으로 보존한다.
        assertEquals(expected - "OnUnusedFunction", reported(graph, PrivateMemberRetention.expand(graph, roots), includePrivateMembers = true))
    }

    @Test
    fun `function type syntax and Kotlin builtin class values do not become external stubs`(@TempDir root: Path) {
        val classes = copyFixture(root)
        val graph = ClassFileIndexer().indexForGraphExport(listOf(classes),
            options = GraphExportIndexOptions(includeExternalStubs = true)).indexed.graph
        // compiler가 `(count: Int) -> Unit`·`String.() -> Unit`을 metadata에 적는 어노테이션과, Kotlin 이름으로 적힌 `Int::class` 값이다.
        for (name in listOf("kotlin/ParameterName", "kotlin/ExtensionFunctionType", "kotlin/Int")) {
            assertTrue(JvmNodeId.classId(name) !in graph.nodes, name)
        }
        assertTrue(metadataEdge(graph, method("nested", "(I)I"), "Container\$Inner", EdgeKind.ANNOTATION) != null, "project edge kept")
    }

    @Test
    fun `a property vertex outside the class does not leave an external stub without its edge`(@TempDir root: Path) {
        val multiFile = "dev/kartograph/index/fixture/metadatatypemultifile"
        val anchor = Class.forName(multiFile.replace('/', '.') + ".MetadataTypeMultiFile")
        val source = Path.of(anchor.protectionDomain.codeSource.location.toURI()).resolve(multiFile)
        val classes = root.resolve("classes")
        val target = Files.createDirectories(classes.resolve(multiFile))
        // part만 복사한다. `const val`의 field가 있는 facade는 입력에 없다.
        Files.list(source).use { files ->
            files.filter { it.fileName.toString().startsWith("MetadataTypeMultiFile__") }.forEach { Files.copy(it, target.resolve(it.fileName)) }
        }
        val graph = ClassFileIndexer().indexForGraphExport(listOf(classes),
            options = GraphExportIndexOptions(includeExternalStubs = true)).indexed.graph
        assertTrue(graph.nodes.keys.any { it.value.startsWith("class:$multiFile/MetadataTypeMultiFile__") }, "part indexed")
        assertTrue(JvmNodeId.classId("kotlin/jvm/JvmSuppressWildcards") !in graph.nodes, "no stub without an edge")
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KARTOGRAPH_KOTLIN_COMPILER_LIB", matches = ".+")
    fun `context parameter types are linked and class file type annotations are not duplicated`(@TempDir root: Path) {
        val source = root.resolve("src/A.kt")
        Files.createDirectories(source.parent)
        Files.writeString(source, """
            package p7
            @Target(AnnotationTarget.TYPE) annotation class OnContext
            @Target(AnnotationTarget.TYPE) annotation class OnParam
            context(c: @OnContext String) fun withContext(x: @OnParam Int): Int = c.length + x
            fun takesContextFunction(f: context(String) () -> Int): Int = with("b") { f() }
            fun use(): Int = with("a") { withContext(1) } + takesContextFunction { 2 }
        """.trimIndent())
        // 기본 설정은 두 어노테이션을 metadata에만, `-Xemit-jvm-type-annotations`는 class 파일 매개변수 타입 어노테이션에도 남긴다(javap).
        mapOf("metadata" to emptyList(), "emitted" to listOf("-Xemit-jvm-type-annotations")).forEach { (mode, extra) ->
            val classes = kotlinc(root.resolve("classes-$mode"), source, listOf("-Xcontext-parameters") + extra)
            val graph = ClassFileIndexer().indexForGraphExport(listOf(classes),
                options = GraphExportIndexOptions(includeExternalStubs = true)).indexed.graph
            val withContext = JvmNodeId.methodId("p7/AKt", "withContext", "(Ljava/lang/String;I)I")
            val expectedOrigin = if (mode == "metadata") EdgeOrigin.KOTLIN_METADATA else EdgeOrigin.BYTECODE
            for (annotation in listOf("OnContext", "OnParam")) {
                val edges = graph.outgoingEdgesFrom(withContext).filter { it.target == JvmNodeId.classId("p7/$annotation") }
                assertEquals(listOf(expectedOrigin), edges.map(GraphEdge::origin), "$mode $annotation")
            }
            assertTrue(JvmNodeId.classId("kotlin/ContextFunctionTypeParams") !in graph.nodes, "$mode context function type")
            val roots = listOf(RetentionEvidence(JvmNodeId.methodId("p7/AKt", "use", "()I"), RetentionReason.KEEP_RULE, null))
            assertEquals(emptyList(), DeadFindings.collect(graph, ReachabilityAnalyzer.analyze(graph, roots)).map { it.nodeId.value }
                .filter { it.startsWith("class:p7/On") }, mode)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KARTOGRAPH_KOTLIN_COMPILER_LIB", matches = ".+")
    fun `type annotations copied from Java signatures are linked without compiler nullability markers`(@TempDir root: Path) {
        // kotlinc는 Java 선언에서 추론한 반환 타입에 그 선언의 타입 사용 어노테이션을 옮겨 적고, JSpecify `@NonNull` 원소 타입에는 class가
        // 없는 compiler 내부 표시 `kotlin/jvm/internal/EnhancedNullability`도 함께 적는다(kotlinc 2.4.21 metadata로 확인).
        val javaSources = mapOf(
            "org/jspecify/annotations/NonNull" to "package org.jspecify.annotations; import java.lang.annotation.*; " +
                "@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.RUNTIME) public @interface NonNull {}",
            "j/JNullable" to "package j; import java.lang.annotation.*; " +
                "@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.RUNTIME) public @interface JNullable {}",
            "j/JApi" to "package j; import java.util.*; import org.jspecify.annotations.NonNull; public class JApi { " +
                "public static List<@NonNull String> names() { return new ArrayList<>(); } " +
                "public static @JNullable String maybe() { return null; } }",
        )
        val javaClasses = Files.createDirectories(root.resolve("java-classes"))
        val files = javaSources.map { (name, body) -> root.resolve("java-src/$name.java").also { Files.createDirectories(it.parent); Files.writeString(it, body) } }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", javaClasses.toString(), *files.map(Path::toString).toTypedArray()))
        val source = root.resolve("src/K.kt")
        Files.createDirectories(source.parent)
        Files.writeString(source, """
            package k8
            fun inferredList() = j.JApi.names()
            fun inferredMaybe() = j.JApi.maybe()
            fun use(): Int = inferredList().size + (inferredMaybe()?.length ?: 0)
        """.trimIndent())
        val classes = kotlinc(root.resolve("kotlin-classes"), source, emptyList(), javaClasses)
        val graph = ClassFileIndexer().indexForGraphExport(listOf(classes, javaClasses),
            options = GraphExportIndexOptions(includeExternalStubs = true)).indexed.graph
        val inferredList = JvmNodeId.methodId("k8/KKt", "inferredList", "()Ljava/util/List;")
        val inferredMaybe = JvmNodeId.methodId("k8/KKt", "inferredMaybe", "()Ljava/lang/String;")
        assertTrue(graph.outgoingEdgesFrom(inferredList).any { it.target == JvmNodeId.classId("org/jspecify/annotations/NonNull") &&
            it.origin == EdgeOrigin.KOTLIN_METADATA }, "copied JSpecify annotation")
        assertTrue(graph.outgoingEdgesFrom(inferredMaybe).any { it.target == JvmNodeId.classId("j/JNullable") &&
            it.origin == EdgeOrigin.KOTLIN_METADATA }, "copied project annotation")
        assertTrue(JvmNodeId.classId("kotlin/jvm/internal/EnhancedNullability") !in graph.nodes, "compiler nullability marker")
    }

    /** `KARTOGRAPH_KOTLIN_COMPILER_LIB`의 kotlinc로 [source]를 [output]에 compile한다. [classpath]는 stdlib 뒤에 더한다. */
    private fun kotlinc(output: Path, source: Path, extra: List<String>, vararg classpath: Path): Path {
        val compilerLib = Path.of(requireNotNull(System.getenv("KARTOGRAPH_KOTLIN_COMPILER_LIB")))
        val javaHome = System.getenv("KARTOGRAPH_JAVA_HOME") ?: System.getProperty("java.home")
        val stdlib = Files.list(compilerLib).use { files -> files.filter { it.fileName.toString().matches(Regex("kotlin-stdlib(-[0-9.]+)?\\.jar")) }.findFirst().orElseThrow() }
        Files.createDirectories(output)
        val path = (listOf(stdlib) + classpath).joinToString(java.io.File.pathSeparator)
        val process = ProcessBuilder(listOf("$javaHome/bin/java", "-cp", "$compilerLib/*", "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib", "-no-reflect", "-classpath", path) + extra + listOf("-d", output.toString(), source.toString()))
            .redirectErrorStream(true).start()
        val log = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertEquals(0, process.waitFor(), log)
        return output
    }

    private fun method(name: String, descriptor: String): NodeId = JvmNodeId.methodId(holder, name, descriptor)

    /** [source]에서 fixture class [target]으로 가는 [kind] 종류의 `kotlinMetadata` 간선이다. */
    private fun metadataEdge(graph: CodeGraph, source: NodeId, target: String, kind: EdgeKind): GraphEdge? =
        graph.outgoingEdgesFrom(source).singleOrNull { edge ->
            edge.target == JvmNodeId.classId("$pkg/$target") && edge.kind == kind && edge.origin == EdgeOrigin.KOTLIN_METADATA
        }

    private fun reported(graph: CodeGraph, roots: List<RetentionEvidence>, includePrivateMembers: Boolean): List<String> =
        DeadFindings.collect(graph, ReachabilityAnalyzer.analyze(graph, roots), includePrivateMembers)
            .map { it.nodeId.value }.filter { it.startsWith("class:$pkg/") }.map { it.removePrefix("class:$pkg/") }.sorted()

    /** test source set이 kotlinc로 만든 fixture package의 class 파일만 복사한다. */
    private fun copyFixture(root: Path): Path {
        val anchor = Class.forName(pkg.replace('/', '.') + ".MetadataTypeAnnotationFixturesKt")
        val source = Path.of(anchor.protectionDomain.codeSource.location.toURI()).resolve(pkg)
        val classes = root.resolve("classes")
        val target = Files.createDirectories(classes.resolve(pkg))
        Files.list(source).use { files -> files.filter { it.toString().endsWith(".class") }.forEach { Files.copy(it, target.resolve(it.fileName)) } }
        return classes
    }
}
