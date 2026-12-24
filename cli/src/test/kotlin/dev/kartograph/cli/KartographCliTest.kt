package dev.kartograph.cli

import dev.kartograph.core.Finding
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.InputFingerprint
import dev.kartograph.core.SnapshotProvenance
import dev.kartograph.core.SourceLocation
import dev.kartograph.export.BaselineCodec
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.index.ContentFingerprint
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class KartographCliTest {
    @Test
    fun `graph input module tags and external stubs are explicit export metadata`() {
        val result = execute("graph", "--classes", classRoot.toString(), "--module-name", "example-module",
            "--include-external-stubs", "--exclude-origin", "dispatchModel", "--format", "ndjson")
        assertEquals(ExitStatus.SUCCESS.code, result.status, result.error)
        assertContains(result.output, "\"module\": \"example-module\"")
        assertContains(result.output, "\"external\": true")
        assertContains(result.output, "edge-origin-excluded: dispatchModel")
        assertEquals(ExitStatus.USAGE.code, execute("graph", "--module-name", "bad-order", "--classes", classRoot.toString()).status)
        assertEquals(ExitStatus.USAGE.code, execute("graph", "--classes", classRoot.toString(), "--dispatch-candidate-limit", "0").status)
    }

    @Test
    fun `graph reports exported dispatch candidates and explains both options`() {
        val candidates = Regex("dispatch-candidates-included: [1-9][0-9]* edge")
        val arguments = arrayOf("graph", "--classes", classRoot.toString(), "--format")
        val included = execute(*arguments, "ndjson")
        assertTrue(candidates.containsMatchIn(included.output.lineSequence().first()))
        assertContains(included.output, "\"kind\": \"dispatchCandidate\"")
        assertTrue(candidates.containsMatchIn(execute(*arguments, "dot").error))
        val excluded = execute(*arguments, "ndjson", "--exclude-origin", "dispatchModel")
        assertTrue("dispatch-candidates-included" !in excluded.output && "\"dispatchCandidate\"" !in excluded.output)

        val help = execute("graph", "--help").output
        for (text in listOf("--exclude-origin <origin> drops", "--dispatch-candidate-limit <n> caps", "dispatchCandidate", "dispatch-candidates-included")) {
            assertContains(help, text)
        }
    }

    @Test
    fun `Neo4j CSV export creates fixed files and refuses an existing destination`(@TempDir root: Path) {
        val directory = root.resolve("export")
        val first = execute("graph", "--classes", classRoot.toString(), "--format", "neo4j-csv",
            "--output-directory", directory.toString())
        assertEquals(ExitStatus.SUCCESS.code, first.status, first.error)
        assertTrue(directory.resolve("nodes.csv").readText().startsWith("\"usr:ID\""))
        assertTrue(directory.resolve("edges.csv").readText().startsWith("\":START_ID\""))
        assertTrue(directory.resolve("manifest.json").readText().contains("code-graph-csv"))
        val original = directory.resolve("nodes.csv").readText()
        assertEquals(ExitStatus.FAILURE.code, execute("graph", "--classes", classRoot.toString(), "--format", "neo4j-csv",
            "--output-directory", directory.toString()).status)
        assertEquals(original, directory.resolve("nodes.csv").readText())
    }

    @Test
    fun `graph NDJSON is independently parseable and keeps observed source facts`() {
        val result = execute("graph", "--classes", classRoot.toString(), "--format", "ndjson")
        assertEquals(ExitStatus.SUCCESS.code, result.status, result.error)
        val rows = result.output.lineSequence().filter(String::isNotBlank).toList()
        assertTrue(rows.size > 1)
        assertContains(rows.first(), "\"format\": \"code-graph-ndjson\"")
        assertTrue(rows.drop(1).all { it.contains("\"record\":") })
        assertTrue(rows.any { it.contains("\"record\": \"node\"") })
        assertTrue(rows.any { it.contains("\"record\": \"edge\"") })
    }

    @Test
    fun `graph reports a failed output destination as a tool failure`() {
        val sink = object : java.io.OutputStream() {
            override fun write(value: Int) { throw java.io.IOException("synthetic unavailable sink") }
        }
        val errors = ByteArrayOutputStream()
        val status = KartographCli.run(arrayOf("graph", "--classes", classRoot.toString(), "--format", "ndjson"),
            PrintStream(sink), PrintStream(errors))
        assertEquals(ExitStatus.FAILURE.code, status)
        assertContains(errors.toString(), "output could not be written")
    }

    @Test
    fun `graph reports invalid dependency inputs as sanitized tool failures`(@TempDir root: Path) {
        val broken = root.resolve("broken.jar").apply { writeText("not a jar") }
        for (dependency in listOf(broken, root.resolve("missing.jar"))) {
            val result = execute("graph", "--classes", classRoot.toString(), "--classpath", dependency.toString())
            assertEquals(ExitStatus.FAILURE.code, result.status)
            assertEquals("", result.output)
            assertTrue(!result.error.contains(root.toString()))
        }
    }

    @Test
    fun `forced skill replacement preserves external hard link contents`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val target = project.resolve(".claude/skills/kartograph/SKILL.md")
        target.parent.createDirectories()
        val outside = root.resolve("outside.md")
        outside.writeText("external sentinel")
        Files.createLink(target, outside)
        assertEquals(ExitStatus.SUCCESS.code, execute("skill", "--project", project.toString(), "--force").status)
        assertEquals("external sentinel", outside.readText())
        assertContains(target.readText(), "# kartograph")
    }

    @Test
    fun `skill rejects dangling file and parent directory links`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val target = project.resolve(".claude/skills/kartograph/SKILL.md")
        target.parent.createDirectories()
        val outside = root.resolve("outside.md")
        Files.createSymbolicLink(target, outside)
        assertEquals(ExitStatus.FAILURE.code, execute("skill", "--project", project.toString()).status)
        assertTrue(!Files.exists(outside))
        outside.writeText("unchanged")
        assertEquals(ExitStatus.FAILURE.code, execute("skill", "--project", project.toString(), "--force").status)
        assertEquals("unchanged", outside.readText())
        Files.delete(target)
        Files.delete(target.parent)
        val externalDirectory = root.resolve("external").createDirectories()
        Files.createSymbolicLink(target.parent, externalDirectory)
        assertEquals(ExitStatus.FAILURE.code, execute("skill", "--project", project.toString(), "--force").status)
        assertTrue(!Files.exists(externalDirectory.resolve("SKILL.md")))
    }

    @Test
    fun `bridges rejects external source links and repeats deterministically`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val outside = root.resolve("Outside.kt")
        outside.writeText("val channel = MethodChannel(messenger, \"example\")\nchannel.setMethodCallHandler(handler)\n")
        Files.createSymbolicLink(project.resolve("Linked.kt"), outside)
        assertEquals(ExitStatus.FAILURE.code, execute("bridges", "--project", project.toString()).status)
        Files.delete(project.resolve("Linked.kt"))
        project.resolve("Local.kt").writeText(outside.readText())
        val first = execute("bridges", "--project", project.toString())
        val second = execute("bridges", "--project", project.toString())
        assertEquals(ExitStatus.SUCCESS.code, first.status)
        fun content(value: String): String = value.replace(Regex("\"generatedAt\": \"[^\"]+\""), "\"generatedAt\": \"<extraction-time>\"")
        assertEquals(content(first.output), content(second.output))
        val alias = root.resolve("alias")
        Files.createSymbolicLink(alias, project)
        assertEquals(content(first.output), content(execute("bridges", "--project", alias.toString()).output))
    }

    @Test
    fun `architecture rejects options belonging to another command`(@TempDir root: Path) {
        for (args in listOf(
            arrayOf("cycles", "--config", "missing.yml"),
            arrayOf("cycles", "--explain", "missing"),
            arrayOf("metrics", "--strict"),
        )) {
            assertEquals(ExitStatus.USAGE.code, execute(*args, "--classes", root.toString()).status)
        }
    }

    @Test
    fun `baseline and explain reject ignored report options`(@TempDir root: Path) {
        val args = deadArguments(root, "<manifest />")
        for (extra in listOf(
            arrayOf("--since", "missing"),
            arrayOf("--baseline", "missing.json"),
            arrayOf("--strict"),
            arrayOf("--runtime-classes", "missing.txt"),
            arrayOf("--coverage", "missing.xml"),
        )) {
            assertEquals(ExitStatus.USAGE.code,
                execute("baseline", "--write", "out.json", *args.drop(1).toTypedArray(), *extra).status)
            assertEquals(ExitStatus.USAGE.code,
                execute(*args, "--explain", "class:Example", *extra).status)
        }
        assertTrue(!Files.exists(root.resolve("out.json")))
    }

    @Test
    fun `empty compiled input fails instead of passing a strict check`(@TempDir root: Path) {
        val execution = execute("cycles", "--classes", root.toString(), "--strict")
        assertEquals(ExitStatus.FAILURE.code, execution.status)
    }

    @Test
    fun `private member mode reports only unreferenced private members of reachable owners`(@TempDir root: Path) {
        val source = root.resolve("MemberSample.java")
        source.writeText("""
            public class MemberSample {
                private int usedField;
                private int unusedField;
                private void used() { usedField++; }
                private void unused() {}
                private void reflected() {}
                public void entry() { used(); }
                public void publicApi() {}
                public int externalCallback() { return callbackHelper(); }
                private int callbackHelper() { return 3; }
            }
        """.trimIndent())
        val classes = root.resolve("classes").createDirectories()
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-d", classes.toString(), source.toString(),
        ) == 0)
        root.resolve("rules.pro").writeText("""
            -keep class MemberSample { public void entry(); }
            -keepclassmembers class MemberSample { private void reflected(); }
        """.trimIndent())
        val args = deadArguments(root, "<manifest />", "--keep-rules", "rules.pro")
        args[2] = classes.toString()
        val default = execute(*args)
        val members = execute(*args, "--include-private-members", "--strict")
        assertEquals(0, default.status)
        assertEquals(emptyList(), default.output.lines().filter { it.startsWith("unreachable\t") })
        assertEquals(1, members.status)
        assertEquals(
            listOf("field:MemberSample#unusedField:I", "method:MemberSample#unused()V"),
            members.output.lines().filter { it.startsWith("unreachable\t") }.map { it.split('\t')[1] },
        )
        val capture = execute("baseline", "--write", "members.json", *args.drop(1).toTypedArray(), "--include-private-members")
        assertEquals(0, capture.status)
        val filtered = execute(*args, "--include-private-members", "--baseline", "members.json", "--strict")
        assertEquals(0, filtered.status)
        assertEquals(emptyList(), filtered.output.lines().filter { it.startsWith("unreachable\t") })
        val query = execute("query", "method:MemberSample#reflected()V", "--classes", classes.toString(),
            "--project", root.toString(), "--keep-rules", "rules.pro", "--include-private-members")
        assertEquals(0, query.status)
        assertContains(query.output, "\"state\": \"retained\"")
    }

    @Test
    fun `version reports the release artifact version`() {
        val execution = execute("--version")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        val releaseVersion = Path.of("../VERSION").readText().trim()
        assertEquals("kartograph $releaseVersion\n", execution.output)
    }

    @Test
    fun `no arguments print help and succeed`() {
        val execution = execute()

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "kartograph")
        assertContains(execution.output, "Exit codes:")
    }

    @Test
    fun `baseline help prints help and succeeds`() {
        val execution = execute("baseline", "--help")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "Find class declarations")
    }

    @Test
    fun `every command help flag prints usage and succeeds`() {
        val cases = mapOf(
            "query" to "kartograph query",
            "bridges" to "kartograph bridges",
            "schema" to "kartograph schema",
            "skill" to "kartograph skill",
            "cycles" to "kartograph cycles",
            "rules" to "kartograph rules",
            "metrics" to "kartograph metrics",
        )
        cases.forEach { (command, usage) ->
            listOf("--help", "-h").forEach { flag ->
                val execution = execute(command, flag)

                assertEquals(ExitStatus.SUCCESS.code, execution.status)
                assertContains(execution.output, usage)
            }
        }
    }

    @Test
    fun `unknown command is a usage error`() {
        val execution = execute("no-such-command")

        assertEquals(ExitStatus.USAGE.code, execution.status)
        assertContains(execution.error, "unknown command")
    }

    @Test
    fun `architecture commands expose metrics and fail closed on malformed layer yaml`(@TempDir root: Path) {
        val metrics = execute("metrics", "--classes", classRoot.toString())
        root.resolve("layers.yml").writeText(
            "layers:\n  - name: CLI\n    match: [dev.kartograph.cli]\nrules:\n  - from: CLI\n    denied: [CLI]\n",
        )
        val rules = execute(
            "rules", "--classes", classRoot.toString(), "--config", root.resolve("layers.yml").toString(), "--strict",
        )

        assertEquals(ExitStatus.SUCCESS.code, metrics.status)
        assertContains(metrics.output, "module\tCa\tCe\tI\tA\tD")
        assertEquals(ExitStatus.FAILURE.code, rules.status)
        assertContains(rules.error, "invalid layer configuration")
    }

    @Test
    fun `architecture commands accept JAR class roots`(@TempDir root: Path) {
        val jar = root.resolve("classes.jar")
        writeClassJar(KartographCli::class.java, jar)

        val metrics = execute("metrics", "--classes", jar.toString())

        assertEquals(ExitStatus.SUCCESS.code, metrics.status)
        assertContains(metrics.output, "dev.kartograph.cli")
    }

    @Test
    fun `graph accepts JAR class roots consistently`(@TempDir root: Path) {
        val jar = root.resolve("classes.jar")
        writeClassJar(KartographCli::class.java, jar)

        val graph = execute("graph", "--classes", jar.toString(), "--format", "dot")

        assertEquals(ExitStatus.SUCCESS.code, graph.status)
        assertContains(graph.output, "KartographCli")
    }

    @Test
    fun `graph json resolves a project relative path only when one source file matches`(@TempDir root: Path) {
        val classes = compileGraphPathSample(root)

        val execution = execute(
            "graph", "--classes", classes.toString(), "--format", "json",
            "--include-paths", "--project", root.toString(),
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, """"format": "code-graph"""")
        assertContains(execution.output, """"version": "${Path.of("../VERSION").readText().trim()}"""")
        assertContains(
            execution.output,
            """"path": "app/src/main/java/UniqueSample.java", "pathKind": "projectRelative"""",
        )
        // 다른 package의 동명 파일은 JVM package와 디렉터리로 좁혀 각각 확정한다.
        assertContains(execution.output, """"path": "moduleA/src/main/java/a/Shared.java", "pathKind": "projectRelative"""")
        assertContains(execution.output, """"path": "moduleB/src/main/java/b/Shared.java", "pathKind": "projectRelative"""")
        kotlin.test.assertFalse(execution.output.contains("ambiguous-source-paths:"))
        kotlin.test.assertFalse(execution.output.contains(root.toString()))
    }

    @Test
    fun `graph json without include paths reports source file names and no limitations`(@TempDir root: Path) {
        val classes = compileGraphPathSample(root)

        val execution = execute("graph", "--classes", classes.toString(), "--format", "json")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, """"path": "UniqueSample.java", "pathKind": "sourceFileName"""")
        assertContains(execution.output, """"usr": "class:UniqueSample"""")
        // 경로 해석을 요청하지 않아도 계량 가능한 한계는 숨기지 않는다. 여기서는 숨길 것이 없다.
        assertContains(execution.output, """"limitations": []""")
    }

    @Test
    fun `graph json escapes non ascii identifiers so the exchange bytes do not depend on charset`(@TempDir root: Path) {
        val source = root.resolve("한글.java")
        source.writeText("public class 한글 { public void 실행() {} }")
        val classes = root.resolve("classes").createDirectories()
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-encoding", "UTF-8", "-d", classes.toString(), source.toString(),
        ) == 0)

        val execution = execute("graph", "--classes", classes.toString(), "--format", "json")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        // 비ASCII는 \uXXXX로 나가므로 stdout charset이 무엇이든 같은 바이트가 되고 usr가 충돌하지 않는다.
        assertContains(execution.output, """"usr": "class:\ud55c\uae00"""")
        kotlin.test.assertFalse(execution.output.contains("한글"))
        kotlin.test.assertFalse(execution.output.contains("?"))
    }

    @Test
    fun `graph json reports nodes without a source file even without path resolution`(@TempDir root: Path) {
        val source = root.resolve("StrippedOnly.java")
        source.writeText("public class StrippedOnly { public void run() {} }")
        val classes = root.resolve("classes").createDirectories()
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-g:none", "-d", classes.toString(), source.toString(),
        ) == 0)

        val execution = execute("graph", "--classes", classes.toString(), "--format", "json")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        // --include-paths 없이도 개수만으로 계산되는 한계는 보고한다.
        assertContains(execution.output, "missing-source-paths: ")
    }

    @Test
    fun `graph path options are rejected when they cannot be honoured`(@TempDir root: Path) {
        val classes = root.resolve("classes").createDirectories()
        val projectFile = root.resolve("not-a-directory")
        projectFile.writeText("")
        val withoutJson = execute("graph", "--classes", classes.toString(), "--include-paths", "--project", root.toString())
        val withoutProject = execute("graph", "--classes", classes.toString(), "--format", "json", "--include-paths")
        val withoutIncludePaths = execute("graph", "--classes", classes.toString(), "--format", "json", "--project", root.toString())
        val missingProject = execute(
            "graph", "--classes", classes.toString(), "--format", "json",
            "--include-paths", "--project", root.resolve("missing").toString(),
        )
        val fileProject = execute(
            "graph", "--classes", classes.toString(), "--format", "json",
            "--include-paths", "--project", projectFile.toString(),
        )

        assertEquals(ExitStatus.USAGE.code, withoutJson.status)
        assertContains(withoutJson.error, "--include-paths requires --format json")
        assertEquals(ExitStatus.USAGE.code, withoutProject.status)
        assertContains(withoutProject.error, "--include-paths requires --project")
        assertEquals(ExitStatus.USAGE.code, withoutIncludePaths.status)
        assertContains(withoutIncludePaths.error, "--project requires --include-paths")
        assertEquals(ExitStatus.FAILURE.code, missingProject.status)
        assertContains(missingProject.error, "project root does not exist")
        // 존재하지만 디렉터리가 아닌 project root도 같은 도구 실패로 수렴한다.
        assertEquals(ExitStatus.FAILURE.code, fileProject.status)
        assertContains(fileProject.error, "project root does not exist")
    }

    @Test
    fun `graph json reports missing source attributes and stays byte identical across runs`(@TempDir root: Path) {
        val source = root.resolve("app/src/main/java/StrippedSample.java")
        source.parent.createDirectories()
        source.writeText("public class StrippedSample { public void run() {} }")
        val classes = root.resolve("classes").createDirectories()
        // -g:none은 SourceFile attribute를 남기지 않으므로 위치를 복원할 수 없는 정점이 된다.
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-g:none", "-d", classes.toString(), source.toString(),
        ) == 0)
        val arguments = arrayOf(
            "graph", "--classes", classes.toString(), "--format", "json",
            "--include-paths", "--project", root.toString(),
        )

        val first = execute(*arguments)
        val second = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, first.status)
        assertContains(first.output, "missing-source-paths: ")
        kotlin.test.assertFalse(first.output.contains("\"location\""))
        assertEquals(first.output, second.output)
    }

    @Test
    fun `architecture strict commands return findings for cycles violations and unassigned nodes`(@TempDir root: Path) {
        val cycleClasses = compileJavaCycle(root)
        val cycles = execute("cycles", "--classes", cycleClasses.toString(), "--strict")
        val config = root.resolve("layers.yml")
        config.writeText(
            """
                layers:
                  - name: First
                    match: [first]
                  - name: Second
                    match: [second]
                rules:
                  - name: no second
                    from: First
                    deny: [Second]
            """.trimIndent(),
        )
        val rules = execute(
            "rules", "--classes", cycleClasses.toString(), "--config", config.toString(), "--strict",
        )
        config.writeText("layers:\n  - name: Missing\n    match: [does-not-match]\n")
        val unassigned = execute(
            "rules", "--classes", cycleClasses.toString(), "--config", config.toString(), "--strict",
        )

        assertEquals(ExitStatus.FINDINGS.code, cycles.status)
        assertContains(cycles.output, "first -> second -> first")
        assertContains(cycles.output, "weakest edge:")
        assertEquals(ExitStatus.FINDINGS.code, rules.status)
        assertContains(rules.output, "[no second]")
        assertContains(rules.output, "evidence:")
        assertEquals(ExitStatus.FINDINGS.code, unassigned.status)
        assertContains(unassigned.output, "declarations are not assigned")
    }

    @Test
    fun `rules explain accepts the same qualified symbol name as query`(@TempDir root: Path) {
        val config = root.resolve("layers.yml")
        config.writeText("layers:\n  - name: CLI\n    match: [dev.kartograph.cli]\n")

        val execution = execute(
            "rules",
            "--classes",
            classRoot.toString(),
            "--config",
            config.toString(),
            "--explain",
            "dev.kartograph.cli.KartographCli.run",
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "layer: CLI")
    }

    @Test
    fun `query notFound returns sibling schema with measured limitations`(@TempDir projectRoot: Path) {
        val execution = execute(
            "query", "NoSuchSymbol",
            "--classes", classRoot.toString(),
            "--project", projectRoot.toString(),
        )

        assertEquals(ExitStatus.USAGE.code, execution.status)
        assertContains(execution.output, "\"status\": \"notFound\"")
        assertContains(execution.output, "\"limitations\": [")
        kotlin.test.assertFalse(execution.output.contains("\"result\""))
    }

    @Test
    fun `query uses manifest retention and baseline state from dead inputs`(@TempDir projectRoot: Path) {
        val manifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application><activity android:name="dev.kartograph.cli.KartographCli" /></application>
            </manifest>
        """.trimIndent()
        projectRoot.resolve("AndroidManifest.xml").writeText(manifest)
        projectRoot.resolve("res").createDirectories()

        val execution = execute(
            "query", "class:dev/kartograph/cli/KartographCli",
            "--classes", classRoot.toString(),
            "--project", projectRoot.toString(),
            "--manifest", "AndroidManifest.xml",
            "--resources", "res",
            "--namespace", "dev.kartograph.cli",
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"state\": \"retained\"")
        assertContains(execution.output, "\"reason\": \"manifestComponent\"")
    }

    @Test
    fun `query marks an unreachable baseline finding as suppressed`(@TempDir projectRoot: Path) {
        val isolatedClassRoot = copyClassToRoot(ExternalHierarchyLeaf::class.java, projectRoot.resolve("classes"))
        val nodeId = NodeId("class:dev/kartograph/cli/ExternalHierarchyLeaf")
        projectRoot.resolve("baseline.json").writeText(
            BaselineCodec.render(listOf(Finding(nodeId, SourceLocation("KartographCliTest.kt")))),
        )

        val execution = execute(
            "query", nodeId.value,
            "--classes", isolatedClassRoot.toString(),
            "--project", projectRoot.toString(),
            "--baseline", "baseline.json",
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"state\": \"unreachable\"")
        assertContains(execution.output, "\"suppressedByBaseline\": true")
    }

    @Test
    fun `agent commands reject invalid paths as sanitized usage errors`() {
        val query = execute("query", "Subject", "--classes", "invalid\u0000path", "--project", ".")
        val bridges = execute("bridges", "--project", "invalid\u0000path")

        assertEquals(ExitStatus.USAGE.code, query.status)
        assertEquals(ExitStatus.USAGE.code, bridges.status)
        assertContains(query.error, "invalid path")
        assertContains(bridges.error, "invalid path")
        kotlin.test.assertFalse(query.error.contains("invalid\u0000path"))
        kotlin.test.assertFalse(bridges.error.contains("invalid\u0000path"))
    }

    @Test
    fun `agent commands reject invalid query and bridge options`(@TempDir projectRoot: Path) {
        val invalidDepth = execute(
            "query", "Subject",
            "--classes", classRoot.toString(),
            "--project", projectRoot.toString(),
            "--depth", "0",
        )
        val missingNamespace = execute(
            "query", "Subject",
            "--classes", classRoot.toString(),
            "--project", projectRoot.toString(),
            "--manifest", "AndroidManifest.xml",
        )
        val invalidBridgeFormat = execute(
            "bridges", "--project", projectRoot.toString(), "--format", "text",
        )

        assertEquals(ExitStatus.USAGE.code, invalidDepth.status)
        assertContains(invalidDepth.error, "--depth must be a positive integer")
        assertEquals(ExitStatus.USAGE.code, missingNamespace.status)
        assertContains(missingNamespace.error, "requires --namespace")
        assertEquals(ExitStatus.USAGE.code, invalidBridgeFormat.status)
        assertContains(invalidBridgeFormat.error, "invalid bridges format")
    }

    @Test
    fun `bridges filters regular Flutter and React Native sources independently`(@TempDir root: Path) {
        root.resolve("FlutterPlugin.kt").writeText(
            "val channel = MethodChannel(messenger, \"camera\")\nchannel.setMethodCallHandler(handler)\n",
        )
        root.resolve("NativePlugin.kt").writeText(
            """
            import expo.modules.kotlin.modules.Module
            import expo.modules.kotlin.modules.ModuleDefinition
            class HapticsModule : Module() {
              override fun definition() = ModuleDefinition {
                Name("ExpoHaptics")
                AsyncFunction("selectionAsync") { }
              }
            }
            """.trimIndent(),
        )
        val reactNative = execute("bridges", "--project", root.toString(), "--target", "react-native")
        assertEquals(ExitStatus.SUCCESS.code, reactNative.status)
        assertContains(reactNative.output, "\"kind\": \"module-export\"")
        assertContains(reactNative.output, "\"method\": \"selectionAsync\"")
        assertTrue(!reactNative.output.contains("\"channel\": \"camera\""))
        val flutter = execute("bridges", "--project", root.toString(), "--target", "flutter")
        assertEquals(ExitStatus.SUCCESS.code, flutter.status)
        assertContains(flutter.output, "\"channel\": \"camera\"")
        assertTrue(!flutter.output.contains("\"channel\": \"ExpoHaptics\""))
    }

    @Test
    fun `bridges read code after a comment opener in a string template`(@TempDir root: Path) {
        root.resolve("Plugin.kt").writeText(
            """
            /* 예전 구현 /* 안쪽 */
            val old = MethodChannel(messenger, "old")
            */
            val glob = "§{"/*"}"
            val channel = MethodChannel(messenger, "camera")
            fun register() {
              channel.setMethodCallHandler { call, _ -> when (call.method) { "hello" -> Unit } }
              EventChannel(messenger, "frames").setStreamHandler(handler)
              System.loadLibrary("camera")
            }
            """.trimIndent().replace('§', '$'),
        )
        val methods = execute("bridges", "--project", root.toString())
        assertEquals(ExitStatus.SUCCESS.code, methods.status)
        assertContains(methods.output, "\"channel\": \"camera\"")
        assertContains(methods.output, "\"method\": \"hello\"")
        assertContains(methods.output, "unscanned-ffi-interop: 1")
        assertTrue(!methods.output.contains("\"channel\": \"old\""))
        val events = execute("bridges", "--project", root.toString(), "--target", "flutter", "--events")
        assertEquals(ExitStatus.SUCCESS.code, events.status)
        assertContains(events.output, "\"channel\": \"frames\"")
    }

    @Test
    fun `bridges survive an escaped delimiter in a java text block`(@TempDir root: Path) {
        root.resolve("Test.java").writeText(
            """
            class Test {
              static String doc = §Q
                multiline example with an escaped delimiter \§Q
                description: "a\
                b"
                §Q;
              void load() { System.loadLibrary("demo"); }
            }
            """.trimIndent().replace("§Q", "\"\"\""),
        )
        root.resolve("Plugin.kt").writeText("val channel = MethodChannel(messenger, \"camera\")\nchannel.setMethodCallHandler(handler)\n")

        val flutter = execute("bridges", "--project", root.toString(), "--target", "flutter")

        assertEquals(ExitStatus.SUCCESS.code, flutter.status)
        assertContains(flutter.output, "\"channel\": \"camera\"")
        assertContains(flutter.output, "\"line\": 2")
        assertContains(flutter.output, "unscanned-ffi-interop: 1")
    }

    @Test
    fun `bridges validates target against the selected event transport`(@TempDir root: Path) {
        for (options in listOf(
            arrayOf("--target", "unknown"),
            arrayOf("--target", "react-native", "--messages"),
            arrayOf("--target", "react-native", "--events"),
            arrayOf("--target", "flutter", "--rn-events"),
            arrayOf("--rn-events", "--messages"),
            arrayOf("--rn-events", "--events"),
        )) {
            val result = execute("bridges", "--project", root.toString(), *options)
            assertEquals(ExitStatus.USAGE.code, result.status)
            assertEquals("", result.output)
        }
        root.resolve("Events.kt").writeText(
            """
            import com.facebook.react.modules.core.DeviceEventManagerModule
            fun notify() {
              context.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java).emit("ready", null)
            }
            """.trimIndent(),
        )
        val result = execute("bridges", "--project", root.toString(), "--target", "react-native", "--rn-events")
        assertEquals(ExitStatus.SUCCESS.code, result.status)
        assertContains(result.output, "\"transport\": \"react-native-event\"")
        assertContains(result.output, "\"kind\": \"event-emit\"")
    }

    @Test
    fun `bridges emits graph exchange JSON`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Plugin.kt").writeText(
            "val channel = MethodChannel(messenger, \"camera\")\nchannel.setMethodCallHandler(handler)\n",
        )

        val execution = execute("bridges", "--project", projectRoot.toString(), "--format", "json")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"format\": \"bridge-facts\"")
        assertContains(execution.output, "\"kind\": \"channel-register\"")
        assertContains(execution.output, "\"project\": \"${projectRoot.toRealPath().toString().replace('\\', '/')}\"")
        kotlin.test.assertFalse(execution.output.contains(projectRoot.resolve("Plugin.kt").toString()))
    }

    @Test
    fun `schema emits persistence bridge-facts JSON and validates options`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Dao.kt").writeText(
            """
            import androidx.room.Query
            interface Dao { @Query("SELECT * FROM users") fun all(): List<Any> }
            """.trimIndent(),
        )

        val execution = execute("schema", "--project", projectRoot.toString(), "--format", "json")
        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"format\": \"bridge-facts\"")
        assertContains(execution.output, "\"platform\": \"kotlin\"")
        assertContains(execution.output, "\"target\": \"persistence\"")
        assertContains(execution.output, "\"kind\": \"relation-use\"")
        assertContains(execution.output, "\"channel\": \"users\"")
        kotlin.test.assertFalse(execution.output.contains(projectRoot.resolve("Dao.kt").toString()))

        assertEquals(ExitStatus.USAGE.code, execute("schema", "--format", "json").status)
        assertEquals(ExitStatus.USAGE.code, execute("schema", "--project", projectRoot.toString(), "--format", "text").status)
        assertEquals(ExitStatus.FAILURE.code, execute("schema", "--project", projectRoot.resolve("missing").toString()).status)
        assertEquals(ExitStatus.USAGE.code, execute("schema", "--project", projectRoot.toString(), "--target", "x").status)
    }

    @Test
    fun `schema jpa naming option fixes the profile and rejects unknown values`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Job.kt").writeText(
            """
            import jakarta.persistence.Entity
            import jakarta.persistence.Id
            @Entity class JobPost(@Id var id: Long = 0, var createdAt: Long = 0)
            """.trimIndent(),
        )

        val boot = execute("schema", "--project", projectRoot.toString(), "--jpa-naming", "spring-boot-4")
        assertEquals(ExitStatus.SUCCESS.code, boot.status)
        assertContains(boot.output, "\"channel\": \"job_post\"")
        assertContains(boot.output, "\"method\": \"created_at\"")
        assertContains(boot.output, "spring-boot-4 from --jpa-naming")
        val plain = execute("schema", "--project", projectRoot.toString(), "--jpa-naming", "hibernate-6")
        assertContains(plain.output, "\"channel\": \"JobPost\"")
        val invalid = execute("schema", "--project", projectRoot.toString(), "--jpa-naming", "spring-boot-2")
        assertEquals(ExitStatus.USAGE.code, invalid.status)
        assertContains(invalid.error, "spring-boot-3, spring-boot-4, hibernate-6, hibernate-7")
    }

    @Test
    fun `schema on sources without persistence emits null target`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Plain.kt").writeText("class Plain\n")

        val execution = execute("schema", "--project", projectRoot.toString())

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"target\": null")
        assertContains(execution.output, "\"facts\": []")
    }

    @Test
    fun `bridges messages emits Kotlin BasicMessageChannel v2 and target option`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Plugin.kt").writeText(
            """
            fun register(messenger: Any, codec: Any) {
              val channel = BasicMessageChannel<Any?>(messenger, "camera", codec)
              channel.setMessageHandler { _, _ -> Unit }
              channel.send(Unit)
            }
            """.trimIndent(),
        )

        val execution = execute(
            "bridges", "--project", projectRoot.toString(), "--target", "flutter", "--messages",
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"version\": 2")
        assertContains(execution.output, "\"transport\": \"basic-message-channel\"")
        assertContains(execution.output, "\"kind\": \"message-handle\"")
        assertContains(execution.output, "\"project\": \"${projectRoot.toRealPath().toString().replace('\\', '/')}\"")
        kotlin.test.assertFalse(execution.output.contains(projectRoot.resolve("Plugin.kt").toString()))
    }

    @Test
    fun `bridges events emits Kotlin EventChannel v2 and rejects combined transports`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Plugin.kt").writeText(
            """
            fun register(messenger: Any) {
              val channel = EventChannel(messenger, "charging")
              channel.setStreamHandler(handler)
            }
            """.trimIndent(),
        )

        val execution = execute(
            "bridges", "--project", projectRoot.toString(), "--target", "flutter", "--events",
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "\"version\": 2")
        assertContains(execution.output, "\"transport\": \"event-channel\"")
        assertContains(execution.output, "\"kind\": \"stream-handle\"")
        assertContains(execution.output, "\"channel\": \"charging\"")
        kotlin.test.assertFalse(execution.output.contains(projectRoot.resolve("Plugin.kt").toString()))

        val combined = execute(
            "bridges", "--project", projectRoot.toString(), "--target", "flutter", "--messages", "--events",
        )
        assertEquals(ExitStatus.USAGE.code, combined.status)
        assertContains(combined.error, "cannot be combined")
    }

    @Test
    fun `bridges drops snapshot symbols when the graph input becomes stale`(@TempDir projectRoot: Path) {
        projectRoot.resolve("Plugin.kt").writeText(
            """
            fun register(messenger: Any) {
              MethodChannel(messenger, "camera").setMethodCallHandler(handler)
            }
            """.trimIndent(),
        )
        val classes = projectRoot.resolve("classes").createDirectories()
        classes.resolve("Main.class").writeText("before")
        val graph = CodeGraph(listOf(
            GraphNode(NodeId("method:app/Plugin#register(Ljava/lang/Object;)V"), "register", NodeKind.METHOD,
                location = SourceLocation("Plugin.kt", 2, 3)),
        ), emptyList())
        val snapshot = projectRoot.resolve("snapshot.json")
        snapshot.writeText(QuerySnapshotCodec.render(QuerySnapshot(
            graph = graph,
            retention = emptyList(),
            limitations = listOf("captured snapshot limitation"),
            provenance = SnapshotProvenance(listOf(
                InputFingerprint("classes", "classes", ContentFingerprint.hash(classes)),
            ), emptyList()),
        )))
        classes.resolve("Main.class").writeText("after")

        val execution = execute("bridges", "--project", projectRoot.toString(), "--graph-file", snapshot.toString())

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "graph-file-freshness-stale")
        assertContains(execution.output, "captured snapshot limitation")
        kotlin.test.assertFalse(execution.output.contains("\"usr\""))
    }

    @Test
    fun `skill installs reviewed guidance without overwriting by default`(@TempDir projectRoot: Path) {
        val bundled = Path.of("../Skills/kartograph/SKILL.md").readText()
        val execution = execute("skill", "--project", projectRoot.toString())
        val installed = projectRoot.resolve(".claude/skills/kartograph/SKILL.md")
        val initialContent = installed.readText()
        installed.writeText("User-maintained guidance")
        val repeated = execute("skill", "--project", projectRoot.toString())
        val preservedContent = installed.readText()
        val forced = execute("skill", "--project", projectRoot.toString(), "--force")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertEquals(bundled, initialContent)
        assertEquals(ExitStatus.USAGE.code, repeated.status)
        assertContains(repeated.error, "pass --force to overwrite")
        assertEquals("User-maintained guidance", preservedContent)
        assertEquals(ExitStatus.SUCCESS.code, forced.status)
        assertEquals(bundled, installed.readText())
    }

    @Test
    fun `invalid graph format is a usage error`() {
        val execution = execute("graph", "--format", "yaml")

        assertEquals(ExitStatus.USAGE.code, execution.status)
        assertContains(execution.error, "invalid graph format")
    }

    @Test
    fun `invalid graph path is a sanitized usage error`() {
        val execution = execute("graph", "--classes", "invalid\u0000path")

        assertEquals(ExitStatus.USAGE.code, execution.status)
        assertContains(execution.error, "invalid path")
        kotlin.test.assertFalse(execution.error.contains("invalid\u0000path"))
    }

    @Test
    fun `missing class root is a tool failure`(@TempDir temporaryDirectory: Path) {
        val missingRoot = temporaryDirectory.resolve("missing")

        val execution = execute("graph", "--classes", missingRoot.toString())

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "class root does not exist")
    }

    @Test
    fun `graph renders real compiled classes as DOT`() {
        val classRoot = Path.of(
            requireNotNull(KartographCli::class.java.protectionDomain.codeSource).location.toURI(),
        )

        val execution = execute("graph", "--classes", classRoot.toString(), "--format", "dot")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "digraph kartograph")
        assertContains(execution.output, "KartographCli")
    }

    @Test
    fun `graph combines repeated class roots instead of replacing the first`(@TempDir emptyRoot: Path) {
        val execution = execute(
            "graph",
            "--classes",
            classRoot.toString(),
            "--classes",
            emptyRoot.toString(),
        )

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KartographCli")
    }

    @Test
    fun `invalid class root is a sanitized tool failure`(@TempDir temporaryDirectory: Path) {
        temporaryDirectory.resolve("Broken.class").writeText("not bytecode")

        val execution = execute("graph", "--classes", temporaryDirectory.toString())

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "invalid class file")
        kotlin.test.assertFalse(execution.error.contains(temporaryDirectory.toString()))
    }

    @Test
    fun `truncated class root is a sanitized tool failure`(@TempDir temporaryDirectory: Path) {
        temporaryDirectory.resolve("Truncated.class").writeBytes(
            byteArrayOf(
                0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
                0x00, 0x00, 0x00, 0x3D, 0x00,
            ),
        )

        val execution = execute("graph", "--classes", temporaryDirectory.toString())

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "invalid class file")
        kotlin.test.assertFalse(execution.error.contains(temporaryDirectory.toString()))
    }

    @Test
    fun `dead reports unreachable classes and strict exits with findings`(@TempDir projectRoot: Path) {
        val arguments = deadArguments(projectRoot, "<manifest />", "--strict", classes = withoutLauncherMain(projectRoot))

        val execution = execute(*arguments)

        assertEquals(ExitStatus.FINDINGS.code, execution.status)
        assertContains(execution.output, "unreachable\tclass:dev/kartograph/cli/KartographCli")
        assertContains(execution.output, "limitation\tREFLECTION_STRINGS")
        assertContains(execution.output, "limitation\tDYNAMIC_REGISTRATION")
        assertContains(execution.output, "limitation\tFRAMEWORK_ANNOTATION_OWNERS\t")
        assertContains(execution.output, "limitation\tSOURCE_RETENTION_ANNOTATIONS\t")
        kotlin.test.assertFalse(execution.output.contains("deletable"))
    }

    @Test
    fun `baseline write is project relative and deterministic while dead suppresses captured findings`(
        @TempDir projectRoot: Path,
    ) {
        val relativeBaseline = "nested/baseline.json"
        val baseline = projectRoot.resolve(relativeBaseline)
        val arguments = deadArguments(projectRoot, "<manifest />")

        val written = execute("baseline", "--write", relativeBaseline, *arguments.drop(1).toTypedArray())
        val first = baseline.readText()
        val rewritten = execute("baseline", "--write", relativeBaseline, *arguments.drop(1).toTypedArray())
        val filtered = execute(*arguments, "--baseline", baseline.toString(), "--strict", "--report-format", "json")

        assertEquals(ExitStatus.SUCCESS.code, written.status)
        assertTrue(Files.isRegularFile(baseline))
        assertEquals(ExitStatus.SUCCESS.code, rewritten.status)
        assertEquals(first, baseline.readText())
        assertEquals(ExitStatus.SUCCESS.code, filtered.status)
        assertContains(filtered.output, "\"diagnostics\": []")
        assertContains(filtered.output, "\"suppressedCount\": ")
    }

    @Test
    fun `malformed baseline is a sanitized tool failure`(@TempDir projectRoot: Path) {
        val baseline = projectRoot.resolve("broken-baseline.json")
        baseline.writeText("{\"version\": 1}")
        val arguments = deadArguments(projectRoot, "<manifest />")

        val execution = execute(*arguments, "--baseline", baseline.toString())

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "baseline fingerprints are missing")
        kotlin.test.assertFalse(execution.error.contains(projectRoot.toString()))
    }

    @Test
    fun `dead since includes an untracked source basename and excludes other findings`(@TempDir projectRoot: Path) {
        val arguments = deadArguments(projectRoot, "<manifest />", classes = withoutLauncherMain(projectRoot))
        git(projectRoot, "init")
        git(projectRoot, "config", "user.email", "test@example.invalid")
        git(projectRoot, "config", "user.name", "Test")
        projectRoot.resolve("seed").writeText("seed")
        git(projectRoot, "add", ".")
        git(projectRoot, "commit", "-m", "base")
        projectRoot.resolve("KartographCli.kt").writeText("untracked")

        val execution = execute(*arguments, "--since", "HEAD", "--report-format", "github-actions")

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "::warning")
        assertContains(execution.output, "KartographCli")
    }

    @Test
    fun `dead combines repeated class roots`(@TempDir projectRoot: Path) {
        val emptyRoot = projectRoot.resolve("empty-classes").createDirectories()
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--classes",
            emptyRoot.toString(),
            "--explain",
            "class:dev/kartograph/cli/KartographCli",
            classes = withoutLauncherMain(projectRoot),
        )

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "unreachable\tclass:dev/kartograph/cli/KartographCli")
    }

    @Test
    fun `dead rejects another option where a value is required`() {
        val execution = execute("dead", "--keep-rules", "--strict")

        assertEquals(ExitStatus.USAGE.code, execution.status)
        assertContains(execution.error, "missing value for --keep-rules")
    }

    @Test
    fun `dead explain prints manifest retention reason and relative evidence`(@TempDir projectRoot: Path) {
        val manifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application>
                <activity android:name="dev.kartograph.cli.KartographCli" />
              </application>
            </manifest>
        """.trimIndent()
        val arguments = deadArguments(
            projectRoot,
            manifest,
            "--explain",
            "class:dev/kartograph/cli/KartographCli",
        )

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "retained\tclass:dev/kartograph/cli/KartographCli")
        assertContains(execution.output, "MANIFEST_COMPONENT")
        assertContains(execution.output, "AndroidManifest.xml:3")
    }

    @Test
    fun `dead accepts repeated keep rule files and explains their evidence`(@TempDir projectRoot: Path) {
        projectRoot.resolve("first.pro").writeText("-dontwarn dev.fixture.**")
        projectRoot.resolve("second.pro").writeText("-keep class dev.kartograph.cli.KartographCli")
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--keep-rules",
            "first.pro",
            "--keep-rules",
            "second.pro",
            "--explain",
            "class:dev/kartograph/cli/KartographCli",
        )

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KEEP_RULE")
        assertContains(execution.output, "second.pro:1")
    }

    @Test
    fun `dead fails safely when a keep rule needs an unavailable external hierarchy`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText(hierarchyKeepRule)
        val isolatedClassRoot = copyClassToRoot(ExternalHierarchyLeaf::class.java, projectRoot.resolve("classes"))
        val arguments = deadArguments(projectRoot, "<manifest />", "--keep-rules", "rules.pro")
        arguments[2] = isolatedClassRoot.toString()

        val execution = execute(*arguments)

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "dependency hierarchy is incomplete")
        kotlin.test.assertFalse(execution.error.contains(projectRoot.toString()))
    }

    @Test
    fun `query preserves the remediation for an unavailable external hierarchy`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText(hierarchyKeepRule)
        val isolatedClassRoot = copyClassToRoot(ExternalHierarchyLeaf::class.java, projectRoot.resolve("classes"))

        val execution = execute(
            "query",
            externalLeafNodeId,
            "--classes",
            isolatedClassRoot.toString(),
            "--project",
            projectRoot.toString(),
            "--keep-rules",
            "rules.pro",
        )

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "dependency hierarchy is incomplete")
        assertContains(execution.error, "--classpath")
        kotlin.test.assertFalse(execution.error.contains(projectRoot.toString()))
    }

    @Test
    fun `dead resolves external hierarchy from repeated classpath directories`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText(hierarchyKeepRule)
        val isolatedClassRoot = copyClassToRoot(ExternalHierarchyLeaf::class.java, projectRoot.resolve("classes"))
        val emptyClasspath = projectRoot.resolve("empty-classpath").createDirectories()
        val dependencyClasspath = copyClassToRoot(
            ExternalHierarchyIntermediate::class.java,
            projectRoot.resolve("dependency-classes"),
        )
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--keep-rules",
            "rules.pro",
            "--classpath",
            emptyClasspath.toString(),
            "--classpath",
            dependencyClasspath.toString(),
            "--explain",
            externalLeafNodeId,
        )
        arguments[2] = isolatedClassRoot.toString()

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KEEP_RULE")
    }

    @Test
    fun `dead resolves external hierarchy from a jar classpath`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText(hierarchyKeepRule)
        val isolatedClassRoot = copyClassToRoot(ExternalHierarchyLeaf::class.java, projectRoot.resolve("classes"))
        val dependencyJar = projectRoot.resolve("dependency.jar")
        writeClassJar(ExternalHierarchyIntermediate::class.java, dependencyJar)
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--keep-rules",
            "rules.pro",
            "--classpath",
            dependencyJar.toString(),
            "--explain",
            externalLeafNodeId,
        )
        arguments[2] = isolatedClassRoot.toString()

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KEEP_RULE")
    }

    @Test
    fun `dead resolves JDK hierarchy referenced only by app classes`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText("-keep class * extends java.io.OutputStream")
        val isolatedClassRoot = copyClassToRoot(AppRuntimeHierarchyLeaf::class.java, projectRoot.resolve("classes"))
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--keep-rules",
            "rules.pro",
            "--explain",
            "class:${AppRuntimeHierarchyLeaf::class.java.name.replace('.', '/')}",
        )
        arguments[2] = isolatedClassRoot.toString()

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KEEP_RULE")
    }

    @Test
    fun `dead reports missing classpath without exposing its path`(@TempDir projectRoot: Path) {
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--classpath",
            projectRoot.resolve("private-segment/missing.jar").toString(),
        )

        val execution = execute(*arguments)

        assertEquals(ExitStatus.FAILURE.code, execution.status)
        assertContains(execution.error, "classpath entry must be a class directory or JAR")
        kotlin.test.assertFalse(execution.error.contains(projectRoot.toString()))
    }

    @Test
    fun `dead keeps members selected by a plain keep block`(@TempDir projectRoot: Path) {
        projectRoot.resolve("rules.pro").writeText(
            "-keep class dev.kartograph.cli.KartographCli { *; }",
        )
        val arguments = deadArguments(
            projectRoot,
            "<manifest />",
            "--keep-rules",
            "rules.pro",
            "--explain",
            "method:dev/kartograph/cli/KartographCli#run" +
                "([Ljava/lang/String;Ljava/io/PrintStream;Ljava/io/PrintStream;)I",
        )

        val execution = execute(*arguments)

        assertEquals(ExitStatus.SUCCESS.code, execution.status)
        assertContains(execution.output, "KEEP_RULE")
    }

    @Test
    fun `exit status values remain distinct`() {
        assertEquals(0, ExitStatus.SUCCESS.code)
        assertEquals(1, ExitStatus.FINDINGS.code)
        assertEquals(2, ExitStatus.FAILURE.code)
        assertEquals(64, ExitStatus.USAGE.code)
    }

    @Test
    fun `dead marks findings reachable only from test classes as test-only`(@TempDir root: Path) {
        val mainClasses = root.resolve("main-classes").createDirectories()
        val mainSource = root.resolve("Main.java")
        mainSource.writeText(
            "public class Main { public static void entry() { new Used(); } }\n" +
                "class Used {}\n" +
                "class OnlyTestUsed {}\n",
        )
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-d", mainClasses.toString(), mainSource.toString(),
        ) == 0)
        val testClasses = root.resolve("test-classes").createDirectories()
        val testSource = root.resolve("MainTest.java")
        testSource.writeText("public class MainTest { public void test() { new OnlyTestUsed(); } }\n")
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-cp", mainClasses.toString(), "-d", testClasses.toString(), testSource.toString(),
        ) == 0)
        root.resolve("rules.pro").writeText("-keep class Main { *; }")

        val arguments = deadArguments(root, "<manifest />", "--keep-rules", "rules.pro", "--report-format", "json")
        arguments[2] = mainClasses.toString()

        val withoutTests = execute(*arguments)
        assertEquals(ExitStatus.SUCCESS.code, withoutTests.status)
        assertContains(withoutTests.output, "\"nodeId\": \"class:OnlyTestUsed\"")
        kotlin.test.assertFalse(withoutTests.output.contains("\"testOnly\": true"))

        val withTests = execute(*arguments, "--test-classes", testClasses.toString())
        assertEquals(ExitStatus.SUCCESS.code, withTests.status)
        assertContains(withTests.output, "\"nodeId\": \"class:OnlyTestUsed\"")
        assertContains(withTests.output, "\"testOnly\": true")
        assertContains(withTests.output, "used only by tests")
        // Used는 Main.entry에서 도달 가능하고 Main은 keep 규칙으로 보존되어 보고되지 않는다.
        kotlin.test.assertFalse(withTests.output.contains("\"nodeId\": \"class:Used\""))
        kotlin.test.assertFalse(withTests.output.contains("\"nodeId\": \"class:Main\""))
    }

    @Test
    fun `test-only marking is selective and does not mark production-only dead code`(@TempDir root: Path) {
        val mainClasses = root.resolve("main-classes").createDirectories()
        val mainSource = root.resolve("Main.java")
        mainSource.writeText(
            "public class Main { public static void entry() { new Used(); } }\n" +
                "class Used {}\n" +
                "class OnlyTestUsed {}\n" +
                "class PureDead {}\n",
        )
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-g", "-d", mainClasses.toString(), mainSource.toString(),
        ) == 0)
        val testClasses = root.resolve("test-classes").createDirectories()
        val testSource = root.resolve("MainTest.java")
        testSource.writeText("public class MainTest { public void test() { new OnlyTestUsed(); } }\n")
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-cp", mainClasses.toString(), "-d", testClasses.toString(), testSource.toString(),
        ) == 0)
        root.resolve("rules.pro").writeText("-keep class Main { *; }")

        val arguments = deadArguments(root, "<manifest />", "--keep-rules", "rules.pro")
        arguments[2] = mainClasses.toString()
        val result = execute(*arguments, "--test-classes", testClasses.toString())

        assertEquals(ExitStatus.SUCCESS.code, result.status)
        // test가 참조하는 미사용 선언만 test-only로 표시된다.
        assertTrue(result.output.lines().first { it.contains("class:OnlyTestUsed") }.contains("\ttest-only"))
        // test가 참조하지 않는 미사용 선언은 표시 없이 보고된다(seed가 test 전용 노드임을 고정).
        kotlin.test.assertFalse(result.output.lines().first { it.contains("class:PureDead") }.contains("test-only"))
        // production에서 도달 가능한 선언은 보고되지 않는다.
        kotlin.test.assertFalse(result.output.contains("class:Used\t"))
    }

    @Test
    fun `dead retains missing input hints when findings are empty or suppressed`(@TempDir root: Path) {
        val classes = root.resolve("classes").createDirectories()
        val source = root.resolve("HintEntry.java")
        source.writeText(
            "package dev.kartograph.cli;\n" +
                "public class HintEntry { public static void entry() { new HintUsed(); } }\n" +
                "class HintUsed {}\n" +
                "class HintDead {}\n",
        )
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-d", classes.toString(), source.toString(),
        ) == 0)
        root.resolve("rules.pro").writeText("-keep class dev.kartograph.cli.HintEntry { *; }\n")
        val componentManifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application><activity android:name=".HintEntry" /></application>
            </manifest>
        """.trimIndent()

        val stub = deadArguments(root, "<manifest />")
        stub[2] = classes.toString()
        val stubResult = execute(*stub)
        assertEquals(ExitStatus.SUCCESS.code, stubResult.status)
        assertContains(stubResult.output, "unreachable\tclass:dev/kartograph/cli/HintDead")
        assertContains(stubResult.output, "input-hint\tmissing-keep-rules\t")
        assertContains(stubResult.output, "input-hint\tmissing-classpath\t")
        assertContains(stubResult.output, "input-hint\tmanifest-without-components\t")

        val configured = deadArguments(root, componentManifest, "--keep-rules", "rules.pro")
        configured[2] = classes.toString()
        val configuredResult = execute(*configured)
        assertEquals(ExitStatus.SUCCESS.code, configuredResult.status)
        assertContains(configuredResult.output, "unreachable\tclass:dev/kartograph/cli/HintDead")
        assertContains(configuredResult.output, "input-hint\tmissing-classpath\t")
        kotlin.test.assertFalse(configuredResult.output.contains("input-hint\tmissing-keep-rules"))
        kotlin.test.assertFalse(configuredResult.output.contains("input-hint\tmanifest-without-components"))

        root.resolve("rules.pro").writeText("-keep class dev.kartograph.cli.** { *; }\n")
        val retained = execute(*configured)
        assertEquals(ExitStatus.SUCCESS.code, retained.status)
        assertContains(retained.output, "input-hint\tmissing-classpath\t")

        // baseline이 모든 finding을 억제하면 보고 finding이 0건이므로 hint도 나오지 않는다.
        val capture = execute("baseline", "--write", "hints-baseline.json", *stub.drop(1).toTypedArray())
        assertEquals(ExitStatus.SUCCESS.code, capture.status)
        assertContains(capture.output, "input-hint\tmissing-classpath\t")
        val suppressed = execute(*stub, "--baseline", "hints-baseline.json")
        assertEquals(ExitStatus.SUCCESS.code, suppressed.status)
        kotlin.test.assertFalse(suppressed.output.contains("unreachable\t"))
        assertContains(suppressed.output, "input-hint\tmissing-classpath\t")
    }

    @Test
    fun `dead promotes confidence from supplied runtime evidence without changing findings`(@TempDir root: Path) {
        val classes = root.resolve("classes").createDirectories()
        val source = root.resolve("RuntimeEntry.java")
        source.writeText(
            "package dev.kartograph.cli;\n" +
                "public class RuntimeEntry { public static void main(String[] args) { new RuntimeUsed(); } }\n" +
                "class RuntimeUsed {}\n" +
                "class RuntimeObserved {}\n" +
                "class RuntimeCovered {}\n" +
                "class RuntimeUnobserved {}\n",
        )
        check(requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
            null, null, null, "-g", "-d", classes.toString(), source.toString(),
        ) == 0)
        root.resolve("rules.pro").writeText("-keep class dev.kartograph.cli.RuntimeEntry { *; }\n")
        root.resolve("runtime-classes.txt").writeText("# loaded during the smoke run\ndev.kartograph.cli.RuntimeObserved\n")
        root.resolve("coverage.xml").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <report name="sample">
              <package name="dev/kartograph/cli">
                <class name="dev/kartograph/cli/RuntimeCovered" sourcefilename="RuntimeEntry.java">
                  <counter type="LINE" missed="0" covered="1"/>
                </class>
              </package>
            </report>
            """.trimIndent() + "\n",
        )
        val arguments = deadArguments(root, "<manifest />", "--keep-rules", "rules.pro", "--report-format", "json")
        arguments[2] = classes.toString()

        val plain = execute(*arguments)
        assertEquals(ExitStatus.SUCCESS.code, plain.status)
        assertContains(plain.output, findingConfidence("class:dev/kartograph/cli/RuntimeObserved", "static"))
        assertContains(plain.output, findingConfidence("class:dev/kartograph/cli/RuntimeCovered", "static"))

        val promoted = execute(*arguments, "--runtime-classes", "runtime-classes.txt", "--coverage", "coverage.xml")
        assertEquals(ExitStatus.SUCCESS.code, promoted.status)
        // confidence 줄만 달라지고 finding·message·state·limitation·suppressedCount는 그대로여야 한다.
        val withoutConfidence = { text: String ->
            text.lines().filterNot { line -> line.trimStart().startsWith("\"confidence\"") }
        }
        assertEquals(withoutConfidence(plain.output), withoutConfidence(promoted.output))
        assertContains(promoted.output, findingConfidence("class:dev/kartograph/cli/RuntimeObserved", "runtime-observed"))
        assertContains(promoted.output, findingConfidence("class:dev/kartograph/cli/RuntimeCovered", "runtime-observed"))
        assertContains(promoted.output, findingConfidence("class:dev/kartograph/cli/RuntimeUnobserved", "static"))
        // runtime 근거는 finding·strict 판정을 바꾸지 않는다.
        assertEquals(ExitStatus.FINDINGS.code,
            execute(*arguments, "--strict", "--runtime-classes", "runtime-classes.txt", "--coverage", "coverage.xml").status)

        val malformed = root.resolve("malformed.xml").apply { writeText("<coverage/>") }
        val failure = execute(*arguments, "--coverage", malformed.fileName.toString())
        assertEquals(ExitStatus.FAILURE.code, failure.status)
        assertContains(failure.error, "not a JaCoCo/Kover XML report")
        assertTrue(!failure.error.contains(root.toString()))
    }

    private fun findingConfidence(nodeId: String, confidence: String): String =
        "\"nodeId\": \"$nodeId\",\n      \"ruleId\": \"dead\",\n      \"state\": \"unreachable\",\n      \"confidence\": \"$confidence\""

    private fun execute(vararg arguments: String): Execution {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        val status = KartographCli.run(
            arguments = arguments,
            output = PrintStream(output),
            error = PrintStream(error),
        )
        return Execution(status, output.toString(), error.toString())
    }

    private fun git(root: Path, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-C", root.toString()) + arguments).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { output }
    }

    private fun deadArguments(projectRoot: Path, manifest: String, vararg extra: String, classes: Path = classRoot): Array<String> {
        projectRoot.resolve("AndroidManifest.xml").writeText(manifest)
        projectRoot.resolve("res").createDirectories()
        return arrayOf(
            "dead",
            "--classes",
            classes.toString(),
            "--project",
            projectRoot.toString(),
            "--manifest",
            "AndroidManifest.xml",
            "--resources",
            "res",
            "--namespace",
            "dev.kartograph.cli",
            *extra,
        )
    }

    private val classRoot: Path
        get() = Path.of(requireNotNull(KartographCli::class.java.protectionDomain.codeSource).location.toURI())

    /** 전체 CLI class root에서는 launcher `main`이 [KartographCli]를 쓴다. 쓰이지 않는 class가 필요한 시험은 그 class만 담은 root를 쓴다. */
    private fun withoutLauncherMain(projectRoot: Path): Path =
        projectRoot.resolve("unused-classes").also { copyClassToRoot(KartographCli::class.java, it) }

    private fun copyClassToRoot(type: Class<*>, root: Path): Path {
        val entryName = type.name.replace('.', '/') + ".class"
        val target = root.resolve(entryName)
        target.parent.createDirectories()
        requireNotNull(type.classLoader.getResourceAsStream(entryName)).use { input ->
            Files.copy(input, target)
        }
        return root
    }

    private fun writeClassJar(type: Class<*>, jar: Path) {
        val entryName = type.name.replace('.', '/') + ".class"
        JarOutputStream(Files.newOutputStream(jar)).use { output ->
            output.putNextEntry(JarEntry(entryName))
            requireNotNull(type.classLoader.getResourceAsStream(entryName)).use { input -> input.copyTo(output) }
            output.closeEntry()
        }
    }

    private fun compileJavaCycle(root: Path): Path {
        val sources = root.resolve("cycle-sources")
        val classes = root.resolve("cycle-classes").createDirectories()
        val first = sources.resolve("first/First.java")
        val second = sources.resolve("second/Second.java")
        first.parent.createDirectories()
        second.parent.createDirectories()
        first.writeText("package first; public class First { public void call() { new second.Second().call(); } }")
        second.writeText("package second; public class Second { public void call() { new first.First().call(); } }")
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        check(compiler.run(null, null, null, "-d", classes.toString(), first.toString(), second.toString()) == 0)
        return classes
    }

    // 유일한 basename 하나와 두 모듈에 중복된 basename 하나를 만들어 경로 해석의 양쪽 결과를 함께 검증한다.
    private fun compileGraphPathSample(root: Path): Path {
        val classes = root.resolve("classes").createDirectories()
        val unique = root.resolve("app/src/main/java/UniqueSample.java")
        val first = root.resolve("moduleA/src/main/java/a/Shared.java")
        val second = root.resolve("moduleB/src/main/java/b/Shared.java")
        listOf(unique, first, second).forEach { source -> source.parent.createDirectories() }
        unique.writeText("public class UniqueSample { public void run() {} }")
        first.writeText("package a; public class Shared { public void run() {} }")
        second.writeText("package b; public class Shared { public void run() {} }")
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        check(
            compiler.run(
                null, null, null, "-d", classes.toString(),
                unique.toString(), first.toString(), second.toString(),
            ) == 0,
        )
        return classes
    }

    private val hierarchyKeepRule: String
        get() = "-keep class * extends ${ExternalHierarchyTarget::class.java.name}"

    private val externalLeafNodeId: String
        get() = "class:${ExternalHierarchyLeaf::class.java.name.replace('.', '/')}"

    private data class Execution(
        val status: Int,
        val output: String,
        val error: String,
    )
}

private open class ExternalHierarchyTarget

private open class ExternalHierarchyIntermediate : ExternalHierarchyTarget()

private class ExternalHierarchyLeaf : ExternalHierarchyIntermediate()

private class AppRuntimeHierarchyLeaf : java.io.ByteArrayOutputStream()
