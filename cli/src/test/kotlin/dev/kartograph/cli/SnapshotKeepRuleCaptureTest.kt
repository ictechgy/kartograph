package dev.kartograph.cli

import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionReason
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.index.ContentFingerprint
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir

/** 저장한 그래프의 보존 규칙이 함께 저장한 지문의 규칙과 같은 내용인지 확인한다. */
class SnapshotKeepRuleCaptureTest {
    @Test
    fun `rules edited before the first fingerprint are the rules in the snapshot`(@TempDir root: Path) {
        val rules = root.resolve("keep.pro").also { it.writeText("-keep class Before\n") }

        val captured = capture(root) { rules.writeText("-keep class After\n") }

        assertEquals(0, captured.status, captured.error)
        val snapshot = QuerySnapshotCodec.parse(captured.output)
        // 저장된 지문은 바뀐 규칙의 것이다. 이전 규칙으로 만든 그래프를 이 지문으로 증명하면 안 된다.
        assertEquals(ContentFingerprint.capture(root, rules, "keepRules", "keepRules-0").sha256,
            snapshot.provenance!!.inputs.single { it.role == "keepRules" }.sha256)
        assertEquals(setOf(NodeId("class:After")),
            snapshot.retention.filter { it.reason == RetentionReason.KEEP_RULE }.mapTo(mutableSetOf()) { it.nodeId })
    }

    @Test
    fun `include added before the first fingerprint fails the capture`(@TempDir root: Path) {
        val rules = root.resolve("keep.pro").also { it.writeText("-keep class Before\n") }
        root.resolve("extra.pro").writeText("-keep class After\n")

        val captured = capture(root) { rules.writeText("-include extra.pro\n") }

        assertEquals(2, captured.status, captured.output)
        assertContains(captured.error, "keep rule includes changed during verified capture; retry the snapshot")
        assertEquals("", captured.output)
        assertFalse(captured.error.contains(root.toString()))
    }

    private fun capture(root: Path, beforeCapture: () -> Unit): Captured {
        val source = root.resolve("Before.java").also { it.writeText("public class Before {}\nclass After {}\n") }
        val classes = root.resolve("classes").createDirectories()
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(), source.toString()))
        val output = ByteArrayOutputStream(); val error = ByteArrayOutputStream()
        val status = AgentCommand.snapshot(listOf("--classes", classes.toString(), "--project", root.toString(), "--scope", "app:main",
            "--keep-rules", "keep.pro"), PrintStream(output), PrintStream(error), beforeCapture)
        return Captured(status, output.toString(Charsets.UTF_8), error.toString(Charsets.UTF_8))
    }

    private data class Captured(val status: Int, val output: String, val error: String)
}
