package dev.kartograph.gradle

import dev.kartograph.index.KeepRuleScanningException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.io.TempDir

/** snapshot task가 지문이 검증하는 구간 안에서 keep rule을 다시 읽는지 확인한다. */
class SnapshotKeepRuleCaptureTaskTest {
    @Test
    fun `rules are read again after the inputs were discovered`(@TempDir root: Path) {
        val rules = root.resolve("keep.pro").also { it.writeText("-keep class Before\n") }
        root.resolve("extra.pro").writeText("-keep class After\n")
        val classes = root.resolve("classes").createDirectories()
        classes.resolve("Before.class").writeText("not read before the rules")
        val project = ProjectBuilder.builder().withProjectDir(root.toFile()).build()
        val task = project.tasks.register("capture", KartographSnapshotTask::class.java) {
            it.projectDirectory.set(project.layout.projectDirectory)
            it.buildDirectory.set(project.layout.buildDirectory)
            it.classRoots.from(classes.toFile())
            it.keepRuleFiles.from(rules.toFile())
            it.scope.set(":main")
            it.includeSourcePaths.set(false)
            it.includePrivateMembers.set(false)
            it.snapshotFile.set(project.layout.buildDirectory.file("snapshot.json"))
            // 전후 지문이 모두 바뀐 규칙을 보므로 지문 비교만으로는 이전 규칙을 쓴 것을 알 수 없다.
            it.beforeCapture = { rules.writeText("-include extra.pro\n") }
        }.get()

        val error = assertFailsWith<KeepRuleScanningException> { task.captureSnapshot() }

        assertContains(error.message.orEmpty(), "keep rule includes changed during verified capture")
        assertFalse(error.message.orEmpty().contains(root.toString()))
        assertFalse(task.snapshotFile.get().asFile.exists())
    }
}
