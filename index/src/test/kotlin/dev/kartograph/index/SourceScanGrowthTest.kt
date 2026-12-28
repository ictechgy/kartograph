package dev.kartograph.index

import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir

/**
 * 선언이 많은 파일 하나가 스캔을 붙잡지 않는지 본다.
 *
 * 고치기 전에는 선언 2,000개(수십 KB)에서 `routes --role server`가 40초를 넘겼고 `schema`는 8,000개에서 그랬다. 지금은 모두 1초 안팎이라
 * 느린 CI에서도 여유가 있는 상한만 건다.
 */
class SourceScanGrowthTest {
    @TempDir
    lateinit var project: Path

    private fun <T : Any> bounded(source: String, scan: () -> T): T {
        project.resolve("Many.kt").writeText(source)
        return assertTimeoutPreemptively(Duration.ofSeconds(30), ThrowingSupplier { scan() })
    }

    @Test
    fun `bodyless declarations scale for the route declaration scanner`() {
        val header = "package demo\nimport org.springframework.web.bind.annotation.*\n"
        val controller = "@RestController\nclass Api { @GetMapping(\"/x\") fun x() = 1 }\n"
        val types = bounded(header + (0 until COUNT).joinToString("") { "interface I$it\n" } + controller) { RouteDeclScanner(project).scan() }
        assertEquals(listOf("/x"), types.facts.map { it.channel })
        val functions = bounded(header + "interface A {\n" + (0 until COUNT).joinToString("") { "  fun f$it(): Int\n" } + "}\n" + controller) {
            RouteDeclScanner(project).scan()
        }
        assertEquals(listOf("/x"), functions.facts.map { it.channel })
    }

    @Test
    fun `entity and table declarations scale for the schema scanner`() {
        val entities = bounded("import androidx.room.*\n" + (0 until COUNT).joinToString("") { "@Entity data class E$it(val id: Long)\n" }) {
            SchemaFactScanner(project).scan()
        }
        assertEquals(COUNT * 2, entities.facts.size)
        assertEquals(COUNT, entities.facts.last().location.line - 1)
        val tables = bounded("import org.jetbrains.exposed.sql.*\n" + (0 until COUNT).joinToString("") { "object T$it : Table() { val a = integer(\"a\") }\n" }) {
            SchemaFactScanner(project).scan()
        }
        assertEquals(COUNT * 2, tables.facts.size)
    }

    @Test
    fun `annotations and modifiers of the previous bodyless declaration do not leak`() {
        val document = bounded(
            "import org.springframework.web.bind.annotation.*\n" +
                "annotation class Marker\n" +
                "@RequestMapping(\"/base\")\ninterface Base\n" +
                "@RestController\nclass Api { @GetMapping(\"/x\") fun x() = 1 }\n" +
                "@RestController @RequestMapping(\"/own\")\nclass Own { @GetMapping(\"/y\") fun y() = 1 }\n",
        ) { RouteDeclScanner(project).scan() }
        assertEquals(setOf("/x", "/own/y"), document.facts.map { it.channel }.toSet())
    }

    private companion object {
        const val COUNT = 8_000
    }
}
