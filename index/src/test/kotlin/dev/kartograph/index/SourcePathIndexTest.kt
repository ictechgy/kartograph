package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.SourceLocation
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.io.TempDir

class SourcePathIndexTest {
    @Test
    fun `declared package resolves sources whose directory layout differs`() {
        val root = java.nio.file.Files.createTempDirectory("package-path")
        try {
            val first = root.resolve("feature-one/Screen.kt"); first.parent.createDirectories()
            first.writeText("package sample.north\nclass Screen")
            val other = root.resolve("feature-two/Screen.kt"); other.parent.createDirectories()
            other.writeText("package sample.south\nclass Screen")
            val id = node("class:sample/north/Screen", "Screen", "Screen.kt")
            val result = SourcePathIndex.resolve(CodeGraph(listOf(id), emptyList()), root)
            assertEquals("feature-one/Screen.kt", result.byNodeId[id.id])
        } finally { root.toFile().deleteRecursively() }
    }

    @Test
    fun `package paths narrow duplicate filenames and distinguish ambiguous from absent source`(@TempDir root: Path) {
        write(root, "src/main/kotlin/north/Screen.kt")
        write(root, "src/main/kotlin/south/Screen.kt")
        write(root, "module-one/north/Shared.kt")
        write(root, "module-two/north/Shared.kt")
        val precise = node("class:north/Screen", "Screen", "Screen.kt")
        val ambiguous = node("class:north/Shared", "Shared", "Shared.kt")
        val absent = node("class:north/Generated", "Generated", "Generated.kt")
        val result = SourcePathIndex.resolve(CodeGraph(listOf(precise, ambiguous, absent), emptyList()), root)
        assertEquals("src/main/kotlin/north/Screen.kt", result.byNodeId[precise.id])
        assertEquals(null, result.byNodeId[ambiguous.id])
        assertEquals(null, result.byNodeId[absent.id])
        assertTrue(result.limitations.any { it.startsWith("ambiguous-source-paths: 1 ") })
        assertTrue(result.limitations.any { it.startsWith("unavailable-source-paths: 1 ") })
    }

    @Test
    fun `explicit inventory keeps generated sources and ignores unselected names without claiming external paths`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        write(project, "src/p/Target.kt")
        write(project, "other/p/Target.kt")
        write(project, "build/generated/p/Generated.kt")
        write(root, "external/Outside.kt")
        val target = node("class:p/Target", "Target", "Target.kt")
        val generated = node("class:p/Generated", "Generated", "Generated.kt")
        val outside = node("class:Outside", "Outside", "Outside.kt")
        val graph = CodeGraph(listOf(target, generated, outside), emptyList())
        val files = listOf(project.resolve("src/p/Target.kt"), project.resolve("build/generated/p/Generated.kt"), root.resolve("external/Outside.kt"))
        val selected = SourcePathIndex.resolve(graph, project, files)
        assertEquals("src/p/Target.kt", selected.byNodeId[target.id])
        assertEquals("build/generated/p/Generated.kt", selected.byNodeId[generated.id])
        assertEquals(null, selected.byNodeId[outside.id])
        assertTrue(selected.limitations.any { it.startsWith("unresolved-source-paths: 1 of 3") })
        assertTrue(SourcePathIndex.resolve(graph, project, files + listOf(project.resolve("other/p/Target.kt")))
            .limitations.any { it.startsWith("unresolved-source-paths: 2 of 3") })
        assertFailsWith<IllegalArgumentException> { SourcePathIndex.resolve(graph, project, listOf(project.resolve("missing.kt"))) }
    }

    @Test
    fun `external file link cannot become a confirmed project source`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val outside = root.resolve("Outside.kt")
        outside.writeText("class Outside")
        java.nio.file.Files.createSymbolicLink(project.resolve("Outside.kt"), outside)
        assertEquals(emptyMap(), SourcePathIndex.byFileName(project))
    }

    @Test
    fun `failed source traversal is reported as the cause instead of absent sources`(@TempDir root: Path) {
        val outside = root.resolve("Outside.kt").also { it.writeText("class Outside") }
        for ((name, target) in listOf("outside" to outside, "broken" to root.resolve("missing.kt"))) {
            val project = root.resolve("project-$name").createDirectories()
            write(project, "src/p/Real.kt")
            java.nio.file.Files.createSymbolicLink(project.resolve("src/p/Linked.kt"), target)
            val graph = CodeGraph(listOf(node("class:p/Real", "Real", "Real.kt"), node("class:p/Generated", "Generated", "Generated.kt")), emptyList())

            // 공개 계약은 그대로다. 순회가 실패하면 부분 색인 대신 빈 색인이다.
            assertEquals(emptyMap(), SourcePathIndex.byFileName(project))
            val failed = SourcePathIndex.resolve(graph, project).limitations
            assertTrue(failed.any { it.startsWith("unresolved-source-paths: 2 of 2 ") && "project source traversal failed" in it }, "$name: $failed")
            assertTrue(failed.any { it.startsWith("unavailable-source-paths: 2 ") && "project source traversal failed" in it }, "$name: $failed")
            assertFalse(failed.any { "generated, external or omitted" in it || "marked compiler-generated" in it }, "$name: $failed")
            assertFalse(failed.any { root.toString() in it || root.toRealPath().toString() in it || "Linked.kt" in it }, "$name: $failed")

            // 링크를 치우면 같은 그래프의 한계가 원래 안내로 돌아온다.
            java.nio.file.Files.delete(project.resolve("src/p/Linked.kt"))
            val healthy = SourcePathIndex.resolve(graph, project).limitations
            assertTrue(healthy.any { it.startsWith("unavailable-source-paths: 1 ") && it.endsWith("generated, external or omitted sources may be absent") }, "$name: $healthy")
            assertFalse(healthy.any { "traversal failed" in it }, "$name: $healthy")
        }
    }

    @Test
    fun `unavailable paths are split into the causes the inputs prove`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        write(project, "src/p/Real.kt")
        write(project, "src/other/Shared.kt")
        // package 선언을 읽지 못하면 다른 package라고 말할 수 없다.
        project.resolve("src/other/Unread.kt").writeText("package `unterminated\nclass Unread")
        // 산출물 디렉터리는 훑지 않으므로 그 안의 생성 소스는 찾지 못한 것으로 센다.
        write(project, "build/generated/p/Generated.kt")
        val graph = CodeGraph(listOf(
            node("class:p/Real", "Real", "Real.kt"),
            node("class:p/Shared", "Shared", "Shared.kt"),
            node("class:p/Unread", "Unread", "Unread.kt"),
            node("class:p/Generated", "Generated", "Generated.kt"),
            node("class:p/Library", "Library", "Library.kt"),
            // 표시가 있으면 파일 유무와 상관없이 compiler 생성으로만 센다.
            node("class:p/Shared\$1", "1", "Shared.kt").copy(synthesized = true),
            node("class:p/Inlined", "Inlined", "Comparisons.kt").copy(synthesized = true),
        ), emptyList())

        val limitations = SourcePathIndex.resolve(graph, project).limitations

        assertEquals("unavailable-source-paths: 6 located node(s) have no package-compatible source file " +
            "(2 marked compiler-generated, 2 with a same-named source file whose package could not be matched, 2 with no source file of that name); " +
            "generated, external or omitted sources may be absent", limitations.single { it.startsWith("unavailable-source-paths:") })
        assertTrue(limitations.any { it.startsWith("unresolved-source-paths: 6 of 7 ") })
    }

    @Test
    fun `backticked package segments match the JVM package`(@TempDir root: Path) {
        // 디렉터리가 package와 달라도 선언으로 확정한다. 수정 전에는 "다른 package에만 있음"으로 셌다.
        fun source(relative: String, header: String) = root.resolve(relative).also { it.parent.createDirectories(); it.writeText("$header\nclass Screen") }
        source("feature-one/Screen.kt", "@file:Suppress(\"unused\")\npackage app.`when`")
        source("feature-two/Screen.kt", "package app . `in` . ui ;")
        val first = node("class:app/when/Screen", "Screen", "Screen.kt")
        val second = node("class:app/in/ui/Screen", "Screen", "Screen.kt")
        val absent = node("class:app/is/Screen", "Screen", "Screen.kt")
        val result = SourcePathIndex.resolve(CodeGraph(listOf(first, second, absent), emptyList()), root)
        assertEquals(mapOf(first.id to "feature-one/Screen.kt", second.id to "feature-two/Screen.kt"), result.byNodeId)
        assertTrue(result.limitations.any { "1 with a same-named source file whose package could not be matched" in it }, result.limitations.toString())
    }

    @Test
    fun `spaces inside a backticked package segment are part of its name`(@TempDir root: Path) {
        // 수정 전에는 app.`a b`를 app.ab로 읽어, 다른 package의 정점에 이 파일의 경로를 붙이고 실제 정점과는 맞지 않았다.
        root.resolve("src/main/kotlin/Source.kt").also { it.parent.createDirectories(); it.writeText("package app . `a b`\nclass Source") }
        val spaced = node("class:app/a b/Source", "Source", "Source.kt")
        val joined = node("class:app/ab/Source", "Source", "Source.kt")
        val matched = SourcePathIndex.resolve(CodeGraph(listOf(spaced), emptyList()), root)
        assertEquals(mapOf(spaced.id to "src/main/kotlin/Source.kt"), matched.byNodeId)
        assertEquals(emptyList(), matched.limitations)
        val unrelated = SourcePathIndex.resolve(CodeGraph(listOf(joined), emptyList()), root)
        assertEquals(emptyMap(), unrelated.byNodeId)
        assertTrue(unrelated.limitations.any { "1 with a same-named source file whose package could not be matched" in it }, unrelated.limitations.toString())
    }

    @Test
    fun `project root alias and internal file links stay inside the root`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        write(project, "src/Local.kt")
        val alias = root.resolve("alias")
        java.nio.file.Files.createSymbolicLink(alias, project)
        java.nio.file.Files.createSymbolicLink(project.resolve("Linked.kt"), project.resolve("src/Local.kt"))
        assertEquals(setOf(project.toRealPath().resolve("src/Local.kt")), SourcePathIndex.byFileName(alias)["Local.kt"])
        assertEquals(setOf(project.toRealPath().resolve("Linked.kt")), SourcePathIndex.byFileName(alias)["Linked.kt"])
    }

    @Test
    fun `confirms a path only when the declaration package matches the source directory`(@TempDir root: Path) {
        write(root, "src/main/kotlin/app/feature/Screen.kt")
        write(root, "src/main/kotlin/unrelated/Shared.kt")
        val graph = CodeGraph(
            nodes = listOf(
                node("class:app/feature/Screen", "Screen", "Screen.kt"),
                // package가 unrelated가 아니라 external인 선언은 이름만 같을 뿐이므로 확정하지 않는다.
                node("class:external/Shared", "Shared", "Shared.kt"),
            ),
            edges = emptyList(),
        )

        val resolution = SourcePathIndex.resolve(graph, root.toRealPath())

        assertEquals(
            mapOf(NodeId("class:app/feature/Screen") to "src/main/kotlin/app/feature/Screen.kt"),
            resolution.byNodeId,
        )
        assertTrue(resolution.limitations.any { it.startsWith("unresolved-source-paths: 1 of 2") })
    }

    @Test
    fun `confirms a default package declaration without a directory to compare`(@TempDir root: Path) {
        write(root, "src/Entry.kt")
        val graph = CodeGraph(nodes = listOf(node("class:Entry", "Entry", "Entry.kt")), edges = emptyList())

        val resolution = SourcePathIndex.resolve(graph, root.toRealPath())

        assertEquals(mapOf(NodeId("class:Entry") to "src/Entry.kt"), resolution.byNodeId)
        assertEquals(emptyList(), resolution.limitations)
    }

    @Test
    fun `reports nodes without a source file as a measured limitation on its own`(@TempDir root: Path) {
        val graph = CodeGraph(
            nodes = listOf(
                GraphNode(NodeId("class:a/Stripped"), "Stripped", NodeKind.CLASS),
                node("class:a/Located", "Located", "Located.kt"),
            ),
            edges = emptyList(),
        )

        // 경로 해석 없이도 개수만으로 계산되는 한계다.
        assertEquals(
            listOf("missing-source-paths: 1 of 2 node(s) have no source file in the class debug attributes"),
            SourcePathIndex.missingSourcePaths(graph),
        )
        assertTrue(SourcePathIndex.resolve(graph, root.toRealPath()).limitations.any { it.startsWith("missing-source-paths: 1 of 2") })
    }

    @Test
    fun `prunes build outputs and dependency directories from the index`(@TempDir root: Path) {
        write(root, "src/main/kotlin/Sample.kt")
        write(root, "build/generated/Sample.kt")
        write(root, "node_modules/pkg/Sample.kt")
        write(root, ".claude/skills/Sample.kt")
        write(root, ".omx/notes/Sample.kt")
        write(root, ".idea/scratch/Sample.kt")
        write(root, ".gradle/cache/Sample.kt")
        write(root, ".worktrees/copy/Sample.kt")

        val index = SourcePathIndex.byFileName(root.toRealPath())

        assertEquals(setOf(root.toRealPath().resolve("src/main/kotlin/Sample.kt")), index["Sample.kt"])
    }

    @Test
    fun `returns no index for a project root that is not a directory`(@TempDir root: Path) {
        assertEquals(emptyMap(), SourcePathIndex.byFileName(root.resolve("missing")))
    }

    private fun node(id: String, name: String, sourceFile: String) =
        GraphNode(NodeId(id), name, NodeKind.CLASS, location = SourceLocation(sourceFile))

    private fun write(root: Path, relative: String) {
        val target = root.resolve(relative)
        target.parent.createDirectories()
        target.writeText("// fixture")
    }
}
