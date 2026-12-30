package dev.kartograph.index

import dev.kartograph.core.BridgeFactsDocument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** 산출물 디렉터리와 이름이 같은 패키지를 source 스캐너가 놓치지 않고, 놓치면 알리는지 본다. */
class SourceExclusionsTest {
    @TempDir
    lateinit var project: Path

    private fun write(path: String, name: String) = project.resolve(path).apply { parent.createDirectories() }.writeText(
        """
        import java.net.URL
        import org.springframework.web.bind.annotation.*
        import org.jetbrains.exposed.sql.Table
        import com.facebook.react.modules.core.DeviceEventManagerModule
        object T_$name : Table("t_$name")
        @RestController class C_$name { @GetMapping("/$name") fun get() = 1 }
        class P_$name(m: Any) {
            fun call() = URL("https://a.com/$name").readText()
            fun attach() { MethodChannel(m, "ch_$name").setMethodCallHandler { _, r -> r.notImplemented() } }
            fun events() { EventChannel(m, "ev_$name").setStreamHandler(this) }
            fun emit() { ctx.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java).emit("rn_$name", null) }
        }
        """.trimIndent(),
    )

    private fun scanners(roots: List<Path> = emptyList()): Map<String, BridgeFactsDocument> = mapOf(
        "client" to RouteCallScanner(project, roots).scan("2026-01-01T00:00:00Z"),
        "server" to RouteDeclScanner(project, roots).scan("2026-01-01T00:00:00Z"),
        "schema" to SchemaFactScanner(project).scan("2026-01-01T00:00:00Z"),
        "bridges" to BridgeFactScanner(project).scan("2026-01-01T00:00:00Z"),
        "events" to BridgeFactScanner(project).scanEvents("2026-01-01T00:00:00Z"),
        "rn" to BridgeFactScanner(project).scanReactNativeEvents("2026-01-01T00:00:00Z"),
    )

    private fun BridgeFactsDocument.names() = facts.mapNotNull { it.channel?.substringAfter('_')?.removePrefix("/") }.toSet()
    private fun BridgeFactsDocument.excluded() = limitations.filter { it.startsWith("excluded-output-sources:") || it.startsWith("oversized-source-files:") }

    @Test
    fun `packages named build and out under src are scanned by every scanner`() {
        listOf("build", "out", "core").forEach { write("app/src/main/kotlin/com/acme/$it/X.kt", it) }
        project.resolve("app/build.gradle.kts").writeText("")
        write("app/build/generated/src/main/kotlin/com/acme/G.kt", "generated")
        scanners().forEach { (scanner, document) ->
            assertEquals(setOf("build", "out", "core"), document.names(), scanner)
            assertEquals(emptyList(), document.excluded(), scanner)
        }
        // source 루트를 직접 줘도 프로젝트 기준의 `src`를 근거로 쓴다.
        val roots = listOf(project.resolve("app/src/main/kotlin"))
        listOf("client", "server").forEach { assertEquals(setOf("build", "out", "core"), scanners(roots).getValue(it).names(), it) }
    }

    @Test
    fun `sources skipped as output outside src are counted`() {
        listOf("build", "out", "core").forEach { write("com/acme/$it/X.kt", it) }
        scanners().forEach { (scanner, document) ->
            assertEquals(setOf("core"), document.names(), scanner)
            assertEquals(1, document.excluded().count { it.startsWith("excluded-output-sources: 2 source file(s)") }, scanner + document.limitations)
        }
    }

    @Test
    fun `module output stays pruned without a limitation`() {
        write("src/main/kotlin/Core.kt", "core")
        project.resolve("build.gradle.kts").writeText("")
        write("build/generated/src/Main.kt", "generated")
        // `src` 아래에 둔 모듈의 산출물도 패키지가 아니다.
        project.resolve("src/tool").createDirectories().resolve("build.gradle.kts").writeText("")
        write("src/tool/build/generated/Main.kt", "generated")
        scanners().forEach { (scanner, document) ->
            assertEquals(setOf("core"), document.names(), scanner)
            assertEquals(emptyList(), document.excluded(), scanner)
        }
        assertFalse(ProjectTraversal.isPruned(project, project.resolve("src/main/java/com/acme/build/X.java")))
        assertTrue(ProjectTraversal.isPruned(project, project.resolve("src/main/node_modules/X.java")))
        assertTrue(ProjectTraversal.isPrunedSource(project, project.resolve("src/test/java/com/acme/build/X.java")))
    }

    @Test
    fun `oversized sources are counted instead of scanned`() {
        write("src/main/kotlin/Core.kt", "core")
        write("src/main/kotlin/Huge.kt", "huge")
        val huge = project.resolve("src/main/kotlin/Huge.kt")
        huge.writeText(Files.readString(huge) + "\n//" + "x".repeat(ProjectTraversal.MAX_SOURCE_BYTES.toInt()))
        scanners().forEach { (scanner, document) ->
            assertEquals(setOf("core"), document.names(), scanner)
            assertEquals(1, document.excluded().count { it.startsWith("oversized-source-files: 1 source file(s) larger than 2 MiB") }, scanner)
        }
    }

    @Test
    fun `variant test source sets are not production sources`() {
        listOf("testDebug", "androidTestRelease", "integrationTest", "commonTest", "testFixtures", "test").forEach {
            write("app/src/$it/kotlin/com/acme/build/Only.kt", "only")
            write("app/src/$it/kotlin/com/acme/Plain.kt", "plain")
        }
        write("app/src/main/kotlin/com/acme/build/X.kt", "main")
        // test처럼 보이는 상위 디렉터리와 이름만 비슷한 source set은 production이다.
        write("src/LoadTest/app/src/main/kotlin/Load.kt", "load")
        write("app/src/latest/kotlin/Latest.kt", "latest")
        val huge = project.resolve("app/src/testDebug/kotlin/Huge.kt")
        huge.writeText("//" + "x".repeat(ProjectTraversal.MAX_SOURCE_BYTES.toInt()))
        scanners().filterKeys { it != "client" && it != "server" }.forEach { (scanner, document) ->
            assertEquals(setOf("main", "load", "latest"), document.names(), scanner)
            assertEquals(emptyList(), document.excluded(), scanner)
        }
        assertEquals(setOf("main", "load", "latest"), scanners().getValue("client").names())
    }
}
