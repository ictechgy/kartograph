package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeKind
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** 실제 kotlinc 산출물로 확인하는 Kotlin field·property 선언 줄이다. class 파일에는 field 줄이 없어 모두 source에서 온다. */
class KotlinFieldDeclarationLinesTest {
    @Test
    fun `enum entries take their own lines past annotations arguments bodies and members`(@TempDir root: Path) {
        val plain = lines(root.resolve("plain"), "PlainEntriesFixture")
        assertEquals(mapOf("ALPHA" to PLAIN, "BETA" to PLAIN), plain)

        val rich = lines(root.resolve("rich"), "RichEntriesFixture")
        assertEquals(mapOf(
            "FIRST" to "FIRST(1),",
            "SECOND" to "@Deprecated(\"x\") @FieldTypeMark<Map<String, Int>> SECOND(2, { it.toString() }) {",
            "THIRD" to "/* GHOST, */ @[FieldMark FieldTypeMark<Int>] THIRD(maxOf(3, 4)),",
            "in" to "`in`(5),",
            "code" to "val code: Int,",
            "render" to "private val render: (Int) -> String = { value -> val shown = value + 1; shown.toString() },",
            // 생성자 기본값 람다의 지역 `shown`과 헷갈리지 않는다.
            "shown" to "val shown: Int = code * 2",
            "FIRST_CODE" to "const val FIRST_CODE = 1",
            "byCode" to "private val byCode = entries.associateBy { it.code }",
            "Companion" to null,
        ), rich)
    }

    @Test
    fun `companion fields stored on the outer class take the companion declaration line`(@TempDir root: Path) {
        val graph = enriched(root.resolve("same"), "CompanionFieldsFixture")
        val byDescriptor = fields(graph).associate { node -> node.id.value.substringAfter('#') to sourceLine(node.location?.line) }
        // kotlinc는 이름이 겹치면 바깥 instance field를 `limit$1`로 바꾼다. 둘 다 자기 선언 줄을 받는다.
        assertEquals("val limit = 1", byDescriptor["limit\$1:I"])
        assertEquals("val limit = 2", byDescriptor["limit:I"])
        assertEquals("const val MAX = 3", byDescriptor["MAX:I"])
        assertEquals("@JvmField val shared: Any = Any()", byDescriptor["shared:Ljava/lang/Object;"])
        assertEquals("private var counter = 0", byDescriptor["counter:I"])
        assertEquals("val INSTANCE = CompanionFieldsFixture()", byDescriptor["INSTANCE:L$PACKAGE/CompanionFieldsFixture;"])
        assertNull(byDescriptor["Companion:L$PACKAGE/CompanionFieldsFixture\$Companion;"])

        assertEquals(mapOf("TIMEOUT" to "const val TIMEOUT = 30", "names" to "val names = listOf(\"a\")", "Defaults" to null),
            lines(root.resolve("named"), "NamedCompanionFixture"))
        assertEquals(mapOf("TIMEOUT" to "const val TIMEOUT = 60", "INSTANCE" to null),
            lines(root.resolve("object"), "NamedCompanionFixture\$Sibling"))
        assertEquals("const val PATH = \"/v1\"", lines(root.resolve("interface"), "InterfaceCompanionFixture")["PATH"])
        assertEquals("val loaded = listOf(PATH)", lines(root.resolve("holder"), "InterfaceCompanionFixture\$Companion")["loaded"])
    }

    @Test
    fun `compiler companion references never take the line of a same-named property`(@TempDir root: Path) {
        for ((type, companion) in listOf("TrickyNamedFixture" to "Factory", "TrickyUnnamedFixture" to "Companion")) {
            val reference = fields(enriched(root.resolve(type), type)).single()
            assertEquals("field:$PACKAGE/$type#$companion:L$PACKAGE/$type\$$companion;", reference.id.value)
            assertNull(reference.location?.line, type)
            assertNull(reference.sourceDeclaration, type)
            assertTrue(NodeAttribute.SOURCE_DECLARATION_LOCATION !in reference.attributes, type)
        }
        assertEquals(mapOf("Factory" to "val Factory: NestedNameFixture.Factory = NestedNameFixture.Factory()", "Companion" to null),
            lines(root.resolve("nested"), "NestedNameFixture"))
    }

    @Test
    fun `primary constructor properties take their header lines`(@TempDir root: Path) {
        assertEquals(mapOf(
            "callback" to "val callback: (first: Int, second: String) -> Unit = { first, _ -> val inner = first; println(inner) },",
            "token" to "@field:FieldMark(\")\") private var token: Char = ')',",
            "rest" to "vararg val rest: T,",
            "inner" to "val inner = plain",
        ), lines(root.resolve("header"), "HeaderPropertiesFixture").filterKeys { !it.startsWith("\$\$delegate") })
        val nested = "class Nested(val inner: Int, val outerToken: String = \"val fake: Int\")"
        assertEquals(mapOf("inner" to nested, "outerToken" to nested), lines(root.resolve("nested"), "HeaderPropertiesFixture\$Nested"))
        assertEquals(mapOf("raw" to "@JvmInline value class InlineHeaderFixture(val raw: String)"),
            lines(root.resolve("inline"), "InlineHeaderFixture"))
    }

    @Test
    fun `source evidence points at the declared name`(@TempDir root: Path) {
        val text = Files.readString(repository().resolve(SOURCE))
        for (type in listOf("RichEntriesFixture", "CompanionFieldsFixture", "NamedCompanionFixture", "HeaderPropertiesFixture")) {
            val located = fields(enriched(root.resolve(type), type)).filter { it.sourceDeclaration != null }
            assertTrue(located.isNotEmpty())
            for (node in located) {
                val evidence = requireNotNull(node.sourceDeclaration)
                assertTrue(text.startsWith(node.name, evidence.offsetUtf16), node.id.value)
                assertEquals(evidence.line, node.location?.line)
                assertContains(node.attributes, NodeAttribute.SOURCE_DECLARATION_LOCATION)
            }
        }
    }

    private fun lines(root: Path, type: String): Map<String, String?> =
        fields(enriched(root, type)).associate { it.name to sourceLine(it.location?.line) }

    private fun fields(graph: CodeGraph) = graph.nodes.values.filter {
        (it.kind == NodeKind.FIELD || it.kind == NodeKind.PROPERTY) && !it.synthesized
    }

    private fun enriched(root: Path, type: String): CodeGraph {
        val compiled = Path.of(KotlinFieldDeclarationLinesTest::class.java.protectionDomain.codeSource.location.toURI())
        val target = Files.createDirectories(root.resolve("classes/$PACKAGE")).resolve("$type.class")
        Files.copy(compiled.resolve("$PACKAGE/$type.class"), target)
        val graph = ClassFileIndexer(callbackFacts = false).index(listOf(root.resolve("classes")))
        return SourceDeclarationLocations.enrich(graph, repository(), graph.nodeIds.associateWith { SOURCE })
    }

    private fun sourceLine(line: Int?): String? = line?.let { Files.readAllLines(repository().resolve(SOURCE))[it - 1].trim() }

    private fun repository(): Path = generateSequence(Path.of("").toRealPath(), Path::getParent)
        .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }

    private companion object {
        const val PACKAGE = "dev/kartograph/index/fixture"
        const val SOURCE = "index/src/test/kotlin/$PACKAGE/FieldDeclarationFixtures.kt"
        const val PLAIN = "enum class PlainEntriesFixture { ALPHA, BETA }"
    }
}
