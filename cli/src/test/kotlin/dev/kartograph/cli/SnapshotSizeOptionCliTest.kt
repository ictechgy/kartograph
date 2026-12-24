package dev.kartograph.cli

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.SourceLocation
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

class SnapshotSizeOptionCliTest {
    @Test
    fun `saved snapshot readers share the selected startup limit`(@TempDir root: Path) {
        val snapshot = QuerySnapshot(
            CodeGraph(listOf(GraphNode(NodeId("class:Target"), "Target", NodeKind.CLASS)), emptyList()),
            emptyList(),
            emptyList(),
        )
        val encoded = QuerySnapshotCodec.render(snapshot)
        val padding = " ".repeat(MIB + 1 - encoded.toByteArray(Charsets.UTF_8).size)
        val file = root.resolve("large.json").also { Files.writeString(it, encoded + padding) }
        assertTrue(Files.size(file) in (MIB + 1L)..(2L * MIB))

        assertEquals(2, execute("query", "Target", "--graph-file", file.toString(), "--snapshot-max-mib", "1").status)
        assertEquals(0, execute("query", "Target", "--graph-file", file.toString(), "--snapshot-max-mib", "2").status)
        assertEquals(2, execute("impact", "Target", "--graph-file", file.toString(), "--snapshot-max-mib", "1").status)
        assertEquals(0, execute("impact", "Target", "--graph-file", file.toString(), "--snapshot-max-mib", "2").status)
        assertEquals(2, execute("verify-snapshot", "--graph-file", file.toString(), "--project", root.toString(),
            "--snapshot-max-mib", "1").status)
        assertEquals(1, execute("verify-snapshot", "--graph-file", file.toString(), "--project", root.toString(),
            "--snapshot-max-mib", "2").status)
        assertEquals(2, executeMcp(file, "1"))
        assertEquals(0, executeMcp(file, "2"))

        McpTestClient { input, output, error ->
            KartographCli.runWithInput(
                arrayOf("mcp", "--graph-file", file.toString(), "--base-graph", file.toString(),
                    "--snapshot-max-mib", "2"),
                output,
                error,
                input,
            )
        }.use { client ->
            client.initialize()
            Files.writeString(file, "invalid replacement")
            val result = client.call("query_symbol", mapOf("symbol" to "Target"))
            val wrapper = result["structuredContent"] as Map<*, *>
            val document = wrapper["document"] as Map<*, *>
            assertEquals("found", document["status"])
        }
    }

    @Test
    fun `saved snapshot readers reject compact string references that expand beyond the budget`(@TempDir root: Path) {
        // 1 MiB 경로 하나를 2,100개 정점 위치가 공유한다. 파일은 약 1 MiB라 기본 64 MiB 상한 안이지만
        // 펼친 문자 수가 예산(2^31자)을 넘는다. 예산이 없으면 참조마다 경로 검사가 공유 경로 전체를 다시 훑는다.
        val nodes = listOf(GraphNode(NodeId("class:Target"), "Target", NodeKind.CLASS, location = SourceLocation("Shared.kt"))) +
            (1 until 2_100).map { GraphNode(NodeId("class:p/C$it"), "C$it", NodeKind.CLASS, location = SourceLocation("Shared.kt")) }
        val compact = QuerySnapshotCodec.render(QuerySnapshot(CodeGraph(nodes, emptyList()), emptyList(), emptyList()), compact = true)
        val file = root.resolve("amplified.json")
        Files.writeString(file, compact.replace("\"Shared.kt\"", "\"" + "a".repeat(MIB) + ".kt\""))
        assertTrue(Files.size(file) < 2L * MIB)

        val query = execute("query", "Target", "--graph-file", file.toString())
        assertEquals(2, query.status)
        assertContains(query.error, "unable to read query snapshot")
        assertEquals(2, execute("impact", "Target", "--graph-file", file.toString()).status)
        assertEquals(2, execute("verify-snapshot", "--graph-file", file.toString(), "--project", root.toString()).status)
        assertEquals(2, executeMcp(file, "64"))
    }

    @Test
    fun `snapshot writer uses the selected limit without changing its document`(@TempDir root: Path) {
        val methods = (0 until 5_500).joinToString("\n") { index -> "public abstract void value$index();" }
        val source = root.resolve("Large.java")
        Files.writeString(source, "public abstract class Large {\n$methods\n}")
        val classes = root.resolve("classes").createDirectories()
        val errors = ByteArrayOutputStream()
        assertEquals(0, requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, errors, "--release", "17", "-g:none", "-d", classes.toString(), source.toString(),
        ), errors.toString())
        val arguments = arrayOf("snapshot", "--classes", classes.toString(), "--project", root.toString())
        val default = execute(*arguments)
        assertEquals(0, default.status, default.error)
        val bytes = default.output.toByteArray(Charsets.UTF_8).size
        val requiredMiB = ((bytes + MIB - 1) / MIB)
        assertTrue(requiredMiB in 2..QuerySnapshotCodec.MAX_MIB, "snapshot bytes=$bytes")

        val rejected = execute(*arguments, "--snapshot-max-mib", (requiredMiB - 1).toString())
        val accepted = execute(*arguments, "--snapshot-max-mib", requiredMiB.toString())

        assertEquals(2, rejected.status)
        assertContains(rejected.error, "${requiredMiB - 1} MiB")
        // 안내 문구의 상한은 옵션이 실제로 받는 상한과 같아야 한다.
        assertContains(rejected.error, "increase --snapshot-max-mib up to ${QuerySnapshotCodec.MAX_MIB},")
        assertEquals(0, accepted.status, accepted.error)
        assertEquals(default.output, accepted.output)
    }

    @Test
    fun `snapshot size option rejects invalid duplicates and live query use`(@TempDir root: Path) {
        val file = root.resolve("snapshot.json").also {
            Files.writeString(it, QuerySnapshotCodec.render(QuerySnapshot(CodeGraph(emptyList(), emptyList()), emptyList(), emptyList())))
        }
        for (value in listOf("0", "1025", "invalid")) {
            assertEquals(64, execute("snapshot", "--snapshot-max-mib", value).status)
            assertEquals(64, execute("query", "Missing", "--graph-file", file.toString(), "--snapshot-max-mib", value).status)
            assertEquals(64, execute("impact", "Missing", "--graph-file", file.toString(), "--snapshot-max-mib", value).status)
            assertEquals(64, execute("verify-snapshot", "--graph-file", file.toString(), "--project", root.toString(),
                "--snapshot-max-mib", value).status)
            assertEquals(64, executeMcp(file, value))
        }
        assertEquals(64, execute("query", "Missing", "--graph-file", file.toString(), "--snapshot-max-mib", "1",
            "--snapshot-max-mib", "2").status)
        assertEquals(64, execute("snapshot", "--snapshot-max-mib", "1", "--snapshot-max-mib", "2").status)
        assertEquals(64, execute("impact", "Missing", "--graph-file", file.toString(), "--snapshot-max-mib", "1",
            "--snapshot-max-mib", "2").status)
        assertEquals(64, execute("verify-snapshot", "--graph-file", file.toString(), "--project", root.toString(),
            "--snapshot-max-mib", "1", "--snapshot-max-mib", "2").status)
        assertEquals(64, executeMcpArguments("mcp", "--graph-file", file.toString(), "--snapshot-max-mib", "1",
            "--snapshot-max-mib", "2"))
        assertEquals(64, execute("query", "Missing", "--classes", root.toString(), "--project", root.toString(),
            "--snapshot-max-mib", "2").status)
    }

    @Test
    fun `snapshot help exposes the bounded opt in consistently`() {
        for (command in listOf("snapshot", "query", "impact", "verify-snapshot", "mcp", "routes", "bridges", "schema")) {
            val result = execute(command, "--help")
            assertEquals(0, result.status)
            assertContains(result.output, "--snapshot-max-mib")
            assertContains(result.output, "1024")
        }
    }

    @Test
    fun `source scanners name why the graph file could not be read`(@TempDir root: Path) {
        val valid = root.resolve("valid.json").also { Files.writeString(it, emptySnapshot()) }
        val large = root.resolve("large.json").also { Files.writeString(it, emptySnapshot().padEnd(MIB + 1)) }
        val huge = root.resolve("huge.json").also { path ->
            // 내용을 쓰지 않는 희소 파일이라 절대 상한보다 큰 입력도 싸게 만든다.
            java.io.RandomAccessFile(path.toFile(), "rw").use { it.setLength(QuerySnapshotCodec.MAX_MIB.toLong() * MIB + 1) }
        }
        val corrupt = root.resolve("corrupt.json").also { Files.writeString(it, "{\"secret-marker\": ") }
        val foreign = root.resolve("graph.json").also { Files.writeString(it, "{\"secret-marker\": []}") }
        val invalidText = root.resolve("binary.json").also { Files.write(it, byteArrayOf(0xC3.toByte(), 0x28)) }
        val missing = "the snapshot file does not exist or is not a regular file"
        val malformed = "the file is not a valid kartograph query snapshot; recapture it with `kartograph snapshot`"
        val recapture = "recapture it with `kartograph snapshot --compact` or a narrower input scope"

        for ((command, prefix) in SCANNERS) {
            fun scan(file: Path, vararg options: String) =
                execute(*command.toTypedArray(), "--project", root.toString(), "--graph-file", file.toString(), *options)

            assertEquals(0, scan(valid).status, "$command ${scan(valid).error}")
            assertEquals(0, scan(large).status, "$command ${scan(large).error}")
            assertEquals(0, scan(large, "--snapshot-max-mib", "2").status)
            for ((file, options, reason) in listOf(
                Triple(large, listOf("--snapshot-max-mib", "1"),
                    "the snapshot is 2 MiB, over the 1 MiB limit; pass --snapshot-max-mib 2 or higher (up to 1024), or $recapture"),
                // 절대 상한보다 크면 상한을 올리라고 권하지 않는다.
                Triple(huge, listOf("--snapshot-max-mib", "1024"), "the snapshot is 1025 MiB, over the 1024 MiB limit; $recapture"),
                Triple(huge, emptyList(), "the snapshot is 1025 MiB, over the 64 MiB limit; $recapture"),
                Triple(root.resolve("absent.json"), emptyList(), missing),
                Triple(root, emptyList(), missing),
                Triple(corrupt, emptyList(), malformed),
                Triple(foreign, emptyList(), malformed),
                Triple(invalidText, emptyList(), malformed),
            )) {
                val result = scan(file, *options.toTypedArray())
                assertEquals(2, result.status, "$command $file")
                assertEquals("", result.output)
                assertEquals("error: $prefix: $reason\n", result.error)
            }
        }
        // 저장 질의도 같은 원인을 말한다.
        assertEquals("error: unable to read query snapshot: $missing\n",
            execute("query", "Target", "--graph-file", root.resolve("absent.json").toString()).error)
    }

    @Test
    fun `an unreadable graph file is not reported as corrupt`(@TempDir root: Path) {
        val file = root.resolve("locked.json").also { Files.writeString(it, emptySnapshot()) }
        assumeTrue(file.toFile().setReadable(false) && !Files.isReadable(file), "권한을 거둘 수 없는 환경이다")

        for ((command, prefix) in SCANNERS) {
            val result = execute(*command.toTypedArray(), "--project", root.toString(), "--graph-file", file.toString())
            assertEquals(2, result.status)
            assertEquals("error: $prefix: the snapshot file could not be read completely; " +
                "check its permissions and that nothing is rewriting it\n", result.error)
        }
    }

    @Test
    fun `a graph file behind a locked directory is not reported as missing`(@TempDir root: Path) {
        val directory = root.resolve("locked").createDirectories()
        val file = directory.resolve("snapshot.json").also { Files.writeString(it, emptySnapshot()) }
        val absent = directory.resolve("absent.json")
        assumeTrue(directory.toFile().setExecutable(false, false) && Files.notExists(file) == Files.exists(file), "디렉터리 권한을 거둘 수 없는 환경이다")
        val unreadable = "the snapshot file could not be read completely; check its permissions and that nothing is rewriting it\n"
        try {
            for ((command, prefix) in SCANNERS) for (target in listOf(file, absent)) {
                val result = execute(*command.toTypedArray(), "--project", root.toString(), "--graph-file", target.toString())
                assertEquals(2, result.status)
                assertEquals("error: $prefix: $unreadable", result.error)
            }
            assertEquals("error: unable to read query snapshot: $unreadable", execute("query", "Target", "--graph-file", file.toString()).error)
        } finally {
            directory.toFile().setExecutable(true, false)
        }
    }

    @Test
    fun `source scanners validate the snapshot limit option`(@TempDir root: Path) {
        val file = root.resolve("snapshot.json").also { Files.writeString(it, emptySnapshot()) }
        for ((command, _) in SCANNERS) {
            val scan = command + listOf("--project", root.toString())
            val graph = listOf("--graph-file", file.toString())
            for (options in listOf(listOf("0"), listOf("1025"), listOf("-1"), listOf("invalid"), listOf("1", "2"))) {
                val limits = options.flatMap { listOf("--snapshot-max-mib", it) }
                val result = execute(*(scan + graph + limits).toTypedArray())
                assertEquals(64, result.status, "$command $options")
                assertContains(result.error, "--snapshot-max-mib")
            }
            val unused = execute(*(scan + listOf("--snapshot-max-mib", "2")).toTypedArray())
            assertEquals(64, unused.status)
            assertContains(unused.error, "--snapshot-max-mib requires --graph-file")
            assertEquals(64, execute(*(scan + graph + "--snapshot-max-mib").toTypedArray()).status)
        }
    }

    @Test
    fun `oversize advice skips what the capture already used`() {
        fun advice(maximumMiB: Int, compact: Boolean, narrower: String? = "capture a narrower input scope") =
            SnapshotFiles.oversizeAdvice(requireNotNull(SnapshotFiles.limit(listOf(maximumMiB.toString()))), compact, narrower)
        val readers = "; commands that read the snapshot need the same --snapshot-max-mib"

        assertEquals("use --compact, increase --snapshot-max-mib up to 1024, or capture a narrower input scope$readers", advice(64, compact = false))
        assertEquals("increase --snapshot-max-mib up to 1024 or capture a narrower input scope$readers", advice(64, compact = true))
        assertEquals("use --compact or capture a narrower input scope", advice(1024, compact = false))
        assertEquals("capture a narrower input scope", advice(1024, compact = true))
        assertEquals("use --compact or increase --snapshot-max-mib up to 1024$readers", advice(64, compact = false, narrower = null))
    }

    @Test
    fun `compact capture over the limit is not told to use compact`(@TempDir root: Path) {
        // 이름이 모두 달라 압축 형식도 1 MiB를 넘는다.
        val methods = (0 until 9_000).joinToString("\n") { index -> "public abstract void value${index}${"x".repeat(60)}();" }
        val source = root.resolve("Large.java").also { Files.writeString(it, "public abstract class Large {\n$methods\n}") }
        val classes = root.resolve("classes").createDirectories()
        val errors = ByteArrayOutputStream()
        assertEquals(0, requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, errors, "--release", "17", "-g:none", "-d", classes.toString(), source.toString(),
        ), errors.toString())

        val rejected = execute("snapshot", "--classes", classes.toString(), "--project", root.toString(), "--compact", "--snapshot-max-mib", "1")

        assertEquals(2, rejected.status)
        assertContains(rejected.error, "error: query snapshot exceeds 1 MiB; increase --snapshot-max-mib up to 1024 or capture a narrower input scope; ")
    }

    private fun emptySnapshot(): String =
        QuerySnapshotCodec.render(QuerySnapshot(CodeGraph(emptyList(), emptyList()), emptyList(), emptyList()))

    private fun execute(vararg arguments: String): Result {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        val status = KartographCli.run(arguments, PrintStream(output), PrintStream(error))
        return Result(status, output.toString(Charsets.UTF_8), error.toString(Charsets.UTF_8))
    }

    private fun executeMcp(file: Path, maximumMiB: String): Int {
        return executeMcpArguments("mcp", "--graph-file", file.toString(), "--snapshot-max-mib", maximumMiB)
    }

    private fun executeMcpArguments(vararg arguments: String): Int {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        return KartographCli.runWithInput(
            arguments,
            PrintStream(output),
            PrintStream(error),
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    private data class Result(val status: Int, val output: String, val error: String)

    private companion object {
        const val MIB = 1024 * 1024

        /** `--graph-file`을 선택으로 받는 소스 스캐너와 그 실패 문구의 앞부분이다. */
        val SCANNERS = listOf(
            listOf("routes", "--role", "client") to "unable to scan route calls",
            listOf("routes", "--role", "server") to "unable to scan route declarations",
            listOf("bridges") to "unable to scan bridge facts",
            listOf("schema") to "unable to scan schema facts",
        )
    }
}
