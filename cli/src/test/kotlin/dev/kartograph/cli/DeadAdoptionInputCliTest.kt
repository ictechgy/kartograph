package dev.kartograph.cli

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir

/** `--since`·`--baseline`·`--suppress`가 보고 범위를 정하는 입력을 확인한다. */
class DeadAdoptionInputCliTest {
    @Test
    fun `since uses the resolved package path when source basenames repeat`(@TempDir root: Path) {
        val project = Project(root)
        project.source("feature").writeText("package feature; public class Helper { int changed; }\n")

        val execution = project.dead("--since", "HEAD")

        assertEquals(ExitStatus.SUCCESS.code, execution.status, execution.error)
        assertContains(execution.output, "class:feature/Helper")
        // 바뀌지 않은 other/Helper.java는 같은 basename이 바뀌었다는 이유만으로 보고되지 않는다.
        assertFalse(execution.output.contains("class:other/Helper"), execution.output)
    }

    @Test
    fun `since keeps baseline fingerprints on the original location`(@TempDir root: Path) {
        val project = Project(root)
        val baseline = root.resolve("build/baseline.json")
        assertEquals(ExitStatus.SUCCESS.code, project.dead("--write-baseline", baseline.toString()).status)
        assertContains(baseline.readText(), "dead|class:feature/Helper|Helper.java")
        project.source("feature").writeText("package feature; public class Helper { int changed; }\n")

        val execution = project.dead("--since", "HEAD", "--baseline", baseline.toString(), "--report-format", "json")

        assertEquals(ExitStatus.SUCCESS.code, execution.status, execution.error)
        assertContains(execution.output, "\"suppressedCount\": 1")
        assertFalse(execution.output.contains("class:feature/Helper"), execution.output)
    }

    @Test
    fun `suppression expiry follows the UTC date in every time zone`(@TempDir root: Path) {
        val project = Project(root)
        val original = TimeZone.getDefault()
        try {
            // 어느 시각이든 두 시간대 가운데 적어도 하나는 UTC와 날짜가 다르다.
            for (zone in listOf("Etc/GMT-14", "Etc/GMT+12")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val today = LocalDate.ofInstant(Instant.now(), ZoneOffset.UTC)
                val active = project.suppressedUntil(today)
                val expired = project.suppressedUntil(today.minusDays(1))
                // 실행 도중 UTC 자정을 넘기면 기대값 자체가 바뀌므로 그 순간만 건너뛴다.
                if (LocalDate.now(ZoneOffset.UTC) != today) continue
                assertFalse(active.output.contains("class:feature/Helper"), "$zone ${LocalDate.now(ZoneId.of(zone))}")
                assertContains(expired.output, "class:feature/Helper", message = zone)
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun `oversized adoption files fail with a limit instead of being loaded`(@TempDir root: Path) {
        val project = Project(root)
        val oversized = root.resolve("oversized.json")
        RandomAccessFile(oversized.toFile(), "rw").use { it.setLength(64L * 1024 * 1024 + 1) }

        for ((option, label) in listOf("--baseline" to "baseline", "--suppress" to "suppressions")) {
            val execution = project.dead(option, oversized.toString())
            assertEquals(ExitStatus.FAILURE.code, execution.status)
            assertContains(execution.error, "error: $label file exceeds the 64 MiB limit")
            assertFalse(execution.error.contains(root.toString()))
        }
        assertContains(project.dead("--baseline", root.resolve("missing.json").toString()).error, "unable to read or write adoption file")

        // query와 snapshot도 같은 상한으로 읽는다. 예전에는 크기를 묻지 않고 파일 전체를 문자열로 올렸다.
        for (command in listOf(arrayOf("query", "class:feature/Helper"), arrayOf("snapshot"))) {
            val execution = project.run(*command, "--baseline", oversized.toString())
            assertEquals(ExitStatus.FAILURE.code, execution.status, execution.error)
            assertEquals("error: baseline file exceeds the 64 MiB limit\n", execution.error)
        }
        root.resolve("baseline.json").writeText(dev.kartograph.export.BaselineCodec.renderFingerprints(listOf("dead|class:feature/Helper|Helper.java")))
        val suppressed = project.run("query", "class:feature/Helper", "--baseline", "baseline.json")
        assertEquals(ExitStatus.SUCCESS.code, suppressed.status, suppressed.error)
        assertContains(suppressed.output, "\"suppressedByBaseline\": true")
    }

    @Test
    fun `bounded reads accept the exact limit and reject invalid text`(@TempDir root: Path) {
        val file = root.resolve("file.json")
        file.writeText("가a")
        assertEquals("가a", SnapshotFiles.readBounded(file, "baseline", 4))
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readBounded(file, "baseline", 3) }
        Files.write(file, byteArrayOf(0xC3.toByte(), 0x28))
        assertFailsWith<java.nio.charset.CharacterCodingException> { SnapshotFiles.readBounded(file, "baseline", 4) }
    }

    /** 이름이 같은 source 둘을 서로 다른 package에 둔 git 저장소다. */
    private class Project(private val root: Path) {
        private val classes = root.resolve("build/classes").createDirectories()

        init {
            val packages = listOf("feature", "other")
            packages.forEach { name -> source(name).apply { parent.createDirectories() }.writeText("package $name; public class Helper {}\n") }
            check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(),
                *packages.map { source(it).toString() }.toTypedArray()) == 0)
            root.resolve("AndroidManifest.xml").writeText("<manifest />")
            root.resolve("res").createDirectories()
            root.resolve(".gitignore").writeText("build/\n*.json\n")
            GitFixture.commit(root, emptyMap())
        }

        fun source(name: String): Path = root.resolve("$name/src/main/java/$name/Helper.java")

        fun suppressedUntil(date: LocalDate): Execution {
            root.resolve("suppress.json").writeText("""{"suppressions": [{"expires": "$date",
                "fingerprint": "dead|class:feature/Helper|Helper.java", "reason": "reviewed"}], "version": 1}""")
            return dead("--suppress", "suppress.json")
        }

        fun dead(vararg extra: String): Execution = run("dead", *extra)

        fun run(vararg command: String): Execution {
            val output = ByteArrayOutputStream()
            val error = ByteArrayOutputStream()
            val status = KartographCli.run(arrayOf(*command, "--classes", classes.toString(), "--project", root.toString(),
                "--manifest", "AndroidManifest.xml", "--resources", "res", "--namespace", "sample"),
                PrintStream(output), PrintStream(error))
            return Execution(status, output.toString(), error.toString())
        }
    }

    private data class Execution(val status: Int, val output: String, val error: String)
}
