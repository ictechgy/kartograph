package dev.kartograph.cli

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir

/** 저장 파일 읽기의 링크 확인과 힙 부족 안내를 고정한다. */
class SnapshotReadSafetyTest {
    @Test
    fun `a read that must not follow links rejects a link at the check and not at the open`(@TempDir root: Path) {
        val target = root.resolve("target.json").also { it.writeText("{}") }
        val link = Files.createSymbolicLink(root.resolve("link.json"), target)
        val directoryLink = Files.createSymbolicLink(root.resolve("directory"), root)

        assertEquals("{}", SnapshotFiles.readText(target.toString(), 16, followLinks = false))
        assertEquals("{}", SnapshotFiles.readText(link.toString(), 16, followLinks = true))
        // 확인이 링크의 대상을 보면 여기서 통과하고 열기가 IOException으로 실패했다. 이제 확인에서 같은 종류로 실패한다.
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readText(link.toString(), 16, followLinks = false) }
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readText(directoryLink.toString(), 16, followLinks = false) }
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readText(root.resolve("missing.json").toString(), 16, followLinks = false) }
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readText(root.resolve("missing.json").toString(), 16) }
        // 상한은 링크를 따라가지 않을 때도 그 파일의 크기로 잰다.
        assertFailsWith<IllegalArgumentException> { SnapshotFiles.readText(target.toString(), 1, followLinks = false) }
    }

    @Test
    fun `a snapshot that does not fit in the heap names the heap option instead of failing with a stack trace`(@TempDir root: Path) {
        val failure = assertFailsWith<SnapshotReadException.InsufficientHeap> {
            SnapshotFiles.heapBounded<QuerySnapshot> { throw OutOfMemoryError("Java heap space") }
        }
        assertContains(failure.message.orEmpty(), "JAVA_OPTS=-Xmx")
        assertContains(failure.message.orEmpty(), "--compact")
        assertFalse(failure.message.orEmpty().contains(root.toString()))
        assertEquals(7, SnapshotFiles.heapBounded { 7 })
        // 다른 실패는 그대로 지나간다.
        assertFailsWith<SnapshotReadException.Missing> { SnapshotFiles.read(root.resolve("missing.json").toString()) }

        // 명령은 읽기 실패의 문구를 그대로 낸다. 힙 부족도 같은 경로로 나간다.
        val snapshot = QuerySnapshot(CodeGraph(listOf(GraphNode(NodeId("class:Target"), "Target", NodeKind.CLASS)), emptyList()), emptyList(), emptyList())
        val file = root.resolve("snapshot.json").also { it.writeText(QuerySnapshotCodec.render(snapshot)) }
        assertEquals(0, execute("query", "Target", "--graph-file", file.toString()).first)
        val missing = execute("query", "Target", "--graph-file", root.resolve("missing.json").toString())
        assertEquals(2, missing.first)
        assertEquals("error: unable to read query snapshot: ${SnapshotReadException.Missing().message}\n", missing.second)
    }

    private fun execute(vararg arguments: String): Pair<Int, String> {
        val error = ByteArrayOutputStream()
        val status = KartographCli.run(arrayOf(*arguments), PrintStream(ByteArrayOutputStream()), PrintStream(error))
        return status to error.toString()
    }
}
