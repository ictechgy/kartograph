package dev.kartograph.cli

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 파일 상한 안의 snapshot이 JVM 힙에 들어가지 않을 때 저장 snapshot을 읽는 명령이 모두 힙을 올리라고 안내하는지 고정한다.
 *
 * 명령마다 `catch (Exception)`이 따로 있어서, 공용 로더가 만든 안내를 한 명령이라도 일반 문구로 덮으면 사용자는 멀쩡한 파일을 의심한다.
 * 힙 부족은 같은 JVM에서 만들 수 없으므로 힙을 줄인 별도 JVM으로 실제 CLI를 실행한다.
 */
class SnapshotHeapHintCliTest {
    @Test
    fun `every command that reads a saved snapshot names the heap option when the heap is too small`(@TempDir root: Path) {
        val snapshot = QuerySnapshot(CodeGraph(listOf(GraphNode(NodeId("class:Target"), "Target", NodeKind.CLASS)), emptyList()), emptyList(), emptyList())
        // JSON 뒤의 공백은 문서의 일부다. 기본 상한(64 MiB) 안에서 파일만 키운다.
        val file = root.resolve("snapshot.json")
        Files.writeString(file, QuerySnapshotCodec.render(snapshot))
        Files.newOutputStream(file, StandardOpenOption.APPEND).use { output ->
            val block = ByteArray(1024 * 1024) { ' '.code.toByte() }
            repeat(PADDED_MIB) { output.write(block) }
        }
        Files.createDirectories(root.resolve("first"))
        Files.createDirectories(root.resolve("second"))
        val path = file.toString()
        val commands = mapOf(
            "query" to listOf("query", "class:Target", "--graph-file", path),
            "reach" to listOf("reach", "class:Target", "--graph-file", path, "--project", root.toString()),
            "impact" to listOf("impact", "class:Target", "--graph-file", path),
            "verify-snapshot" to listOf("verify-snapshot", "--graph-file", path, "--project", root.toString()),
            "snapshot merge" to listOf("snapshot", "merge", "--project", root.toString(),
                "--module", "first", "--graph-file", path, "--module", "second", "--graph-file", path),
        )

        commands.forEach { (name, arguments) ->
            val small = launch(root, "-Xmx24m", arguments)
            assertEquals(2, small.first, "$name: ${small.second}")
            assertContains(small.second, "JAVA_OPTS=-Xmx", message = name)
            assertTrue(small.second.lineSequence().count { it.isNotBlank() } == 1 && small.second.startsWith("error: "), "$name: ${small.second}")
            assertFalse(small.second.contains(root.toString()), name)
            // 힙이 넉넉하면 같은 파일을 읽는다. 뒤따르는 실패가 있어도 힙 안내는 아니다.
            val roomy = launch(root, "-Xmx256m", arguments)
            assertFalse(roomy.second.contains("JAVA_OPTS"), "$name: ${roomy.second}")
        }
    }

    /** 이 테스트 JVM의 classpath로 CLI를 다른 JVM에서 실행한다. classpath는 명령행 길이 제한을 피해 인자 파일로 넘긴다. */
    private fun launch(root: Path, heap: String, arguments: List<String>): Pair<Int, String> {
        val classpath = root.resolve("classpath.args")
        if (!Files.exists(classpath)) {
            val quoted = System.getProperty("java.class.path").replace("\\", "\\\\").replace("\"", "\\\"")
            Files.writeString(classpath, "-cp \"$quoted\"\n")
        }
        val errors = root.resolve("stderr.txt")
        val process = ProcessBuilder(listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), heap, "@$classpath", "dev.kartograph.cli.MainKt") + arguments)
            // 전역 주입되는 에이전트 옵션이 힙 설정이나 stderr를 바꾸지 않게 한다.
            .apply { environment().remove("JAVA_TOOL_OPTIONS"); environment().remove("JDK_JAVA_OPTIONS") }
            .redirectInput(ProcessBuilder.Redirect.from(root.resolve("empty.txt").also { if (!Files.exists(it)) Files.createFile(it) }.toFile()))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errors.toFile()).start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "CLI did not finish")
            return process.exitValue() to Files.readString(errors)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private companion object {
        /** 줄인 힙(24 MiB)보다 크고 기본 파일 상한(64 MiB)보다 작은 크기다. */
        const val PADDED_MIB = 32
    }
}
