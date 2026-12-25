package dev.kartograph.cli

import dev.kartograph.core.AndroidResourceEvidence
import dev.kartograph.core.BuildWitness
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.EdgeKind
import dev.kartograph.core.GeneratedDeclaration
import dev.kartograph.core.GenerationConsumptionObservation
import dev.kartograph.core.GenerationDigests
import dev.kartograph.core.GenerationEvidence
import dev.kartograph.core.GenerationOriginContext
import dev.kartograph.core.GenerationProviderBinding
import dev.kartograph.core.GenerationReceipt
import dev.kartograph.core.GenerationSource
import dev.kartograph.core.InputFingerprint
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeId
import dev.kartograph.core.RetentionReason
import dev.kartograph.export.McpJsonCodec
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.ExternalInputBindingsCodec
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.index.ContentFingerprint
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** 모듈별 snapshot을 합친 그래프가 모듈 경계의 간선을 되살리고 신선도를 다시 검증할 수 있는지 확인한다. */
class SnapshotMergeCliTest {
    @Test
    fun `merge reindexes member class roots so cross-module edges and freshness survive`(@TempDir root: Path) {
        val fixture = Fixture(root)
        // 한 구성원은 call-site evidence가 없는 옛 문서여도 merge graph는 새로 캡처한 사실을 사용한다.
        val legacyApp = QuerySnapshotCodec.parse(Files.readString(fixture.appSnapshot)).copy(callSiteLinesCaptured = false)
        Files.writeString(fixture.appSnapshot, QuerySnapshotCodec.render(legacyApp))
        val merged = fixture.merge()
        assertEquals(0, merged.first, merged.second)
        assertContains(merged.second, "warning: merged snapshot includes unverified members")
        val snapshot = QuerySnapshotCodec.parse(merged.stdout)
        val screen = NodeId("method:app/Screen#render()I")
        val api = NodeId("method:core/Api#load()I")
        val call = snapshot.graph.edges.single { it.source == screen && it.target == api && it.kind == EdgeKind.CALL }
        assertTrue(call.callSiteLines.isNotEmpty())
        assertTrue(snapshot.callSiteLinesCaptured)
        assertTrue(snapshot.graph.edges.any { it.target == NodeId("class:core/Api") && it.source.value.startsWith("field:app/Screen#api") })
        assertEquals("aggregate:jvm", snapshot.scope)
        assertEquals(listOf(":app:jvm", ":core:jvm"), snapshot.provenance!!.memberScopes.sorted())
        assertTrue(snapshot.provenance!!.inputs.any { it.path.startsWith("core/") && it.role == "classes" })
        assertTrue(snapshot.limitations.contains(SnapshotAggregation.RETENTION_LIMITATION))
        assertFalse(merged.second.contains(root.toString()))

        // 모듈을 한 번에 캡처한 그래프와 같은 정점·간선을 만든다.
        val direct = run("snapshot", "--project", root.toString(), "--classes", fixture.appClasses.toString(),
            "--classes", fixture.coreClasses.toString())
        val single = QuerySnapshotCodec.parse(direct.stdout)
        assertEquals(single.graph.nodeIds, snapshot.graph.nodeIds)
        assertEquals(single.graph.edges, snapshot.graph.edges)
        // 다시 인덱싱한 콜백 사실도 경로를 옮기면서 잃지 않는다.
        assertTrue(snapshot.graph.callbackArguments.isNotEmpty() && snapshot.callbackFactsCaptured)
        assertEquals(single.graph.callbackArguments, snapshot.graph.callbackArguments)
        assertEquals(single.graph.parameterUses, snapshot.graph.parameterUses)
        assertEquals(single.graph.lambdaEscapes, snapshot.graph.lambdaEscapes)

        // 합친 로컬 연결로 외부 입력을 다시 찾는다. 수동 capture라 witness가 없다는 사실만 남는다.
        val output = root.resolve("merged.json").also { Files.writeString(it, merged.stdout) }
        val verified = run("verify-snapshot", "--graph-file", output.toString(), "--project", root.toString(),
            "--input-bindings", fixture.mergedBindings.toString())
        assertContains(verified.second, "missing-build-witness")
        assertFalse(verified.second.contains("missing-external-input"))
        assertFalse(Files.readString(fixture.mergedBindings).isBlank())

        // routes도 같은 연결을 받아 외부 입력 누락과 witness 누락을 구분한다.
        val routes = run("routes", "--role", "client", "--project", root.toString(), "--graph-file", output.toString())
        assertContains(routes.second, "missing-external-input")
        val bound = run("routes", "--role", "client", "--project", root.toString(), "--graph-file", output.toString(),
            "--input-bindings", fixture.mergedBindings.toString())
        assertEquals(0, bound.first, bound.second)
        assertFalse(bound.second.contains("missing-external-input"))
    }

    @Test
    fun `merge refuses stale or unlocatable members and requires a bindings output for external inputs`(@TempDir root: Path) {
        val fixture = Fixture(root)
        val withoutOutput = run("snapshot", "merge", "--project", root.toString(), *fixture.memberArguments())
        assertEquals(64, withoutOutput.first, withoutOutput.second)
        assertContains(withoutOutput.second, "--input-bindings-output")

        val unbound = run("snapshot", "merge", "--project", root.toString(),
            "--module", "core", "--graph-file", fixture.coreSnapshot.toString(),
            "--module", "app", "--graph-file", fixture.appSnapshot.toString(), "--input-bindings-output", fixture.mergedBindings.toString())
        assertEquals(2, unbound.first, unbound.second)
        assertContains(unbound.second, "missing-external-input")

        Files.writeString(fixture.coreClasses.resolve("extra.txt"), "changed")
        val stale = fixture.merge()
        assertEquals(2, stale.first, stale.second)
        assertContains(stale.second, "member :core:jvm is stale")
        assertFalse(stale.second.contains(root.toString()))
    }

    @Test
    fun `merge rejects invalid member groups`(@TempDir root: Path) {
        val fixture = Fixture(root)
        assertEquals(64, run("snapshot", "merge", "--project", root.toString(), "--module", "core",
            "--graph-file", fixture.coreSnapshot.toString()).first)
        assertEquals(64, run("snapshot", "merge", "--project", root.toString(), "--graph-file", fixture.coreSnapshot.toString()).first)
        assertEquals(64, run("snapshot", "merge", "--project", root.toString(), "--module", "core").first)
        val outside = Files.createDirectories(root.parent.resolve("${root.fileName}-outside"))
        val escaped = run("snapshot", "merge", "--project", root.resolve("app").toString(),
            "--module", outside.toString(), "--graph-file", fixture.coreSnapshot.toString(),
            "--module", ".", "--graph-file", fixture.appSnapshot.toString())
        assertEquals(2, escaped.first, escaped.second)
        assertContains(escaped.second, "inside --project")
        val duplicate = run("snapshot", "merge", "--project", root.toString(),
            "--module", "core", "--graph-file", fixture.coreSnapshot.toString(),
            "--module", root.resolve("core").toString(), "--graph-file", fixture.appSnapshot.toString())
        assertEquals(64, duplicate.first, duplicate.second)
        assertContains(duplicate.second, "only once")
        assertEquals(0, run("snapshot", "merge", "--help").first)
    }

    @Test
    fun `merge rejects captured-empty compiler positions independently of provenance`(@TempDir root: Path) {
        for (keepProvenance in listOf(true, false)) {
            val fixture = Fixture(root.resolve(if (keepProvenance) "verified" else "no-provenance"))
            val original = QuerySnapshotCodec.parse(Files.readString(fixture.coreSnapshot))
            val captured = original.copy(
                graph = original.graph.withCompilerCallPositions(emptyList()),
                provenance = original.provenance.takeIf { keepProvenance },
            )
            Files.writeString(fixture.coreSnapshot, QuerySnapshotCodec.render(captured))

            val result = fixture.merge()
            assertEquals(2, result.first, result.second)
            assertContains(result.second, "captured compiler call positions")
        }
    }

    @Test
    fun `merge refuses captured-empty Android resources without silently dropping them`(@TempDir root: Path) {
        for (keepProvenance in listOf(true, false)) {
            val fixture = Fixture(root.resolve(if (keepProvenance) "resource-provenance" else "resource-no-provenance"))
            val original = QuerySnapshotCodec.parse(Files.readString(fixture.coreSnapshot))
            val captured = original.copy(
                androidResourceEvidence = AndroidResourceEvidence(requireNotNull(original.scope), "dev.example",
                    emptyList(), emptyList(), emptyList()),
                provenance = original.provenance.takeIf { keepProvenance },
            )
            Files.writeString(fixture.coreSnapshot, QuerySnapshotCodec.render(captured))
            val result = fixture.merge()
            assertEquals(2, result.first, result.second)
            assertContains(result.second, "captured Android resources")
            assertTrue(result.stdout.isEmpty())
            assertFalse(Files.exists(fixture.mergedBindings))
        }
    }

    @Test
    fun `merge refuses captured-empty generation evidence before reindexing`(@TempDir root: Path) {
        assertGenerationRefused(root, withDeclarations = false)
    }

    @Test
    fun `merge refuses generated declarations without borrowing another unsupported channel`(@TempDir root: Path) {
        assertGenerationRefused(root, withDeclarations = true)
    }

    /** 생성만 캡처한 v3/v4 구성원을 다른 미지원 채널에 기대지 않고 실제 CLI로 거부한다. */
    private fun assertGenerationRefused(root: Path, withDeclarations: Boolean) {
        for (compact in listOf(false, true)) {
            val fixture = Fixture(root.resolve(if (compact) "compact" else "plain"))
            val original = QuerySnapshotCodec.parse(Files.readString(fixture.coreSnapshot))
            val captured = fixture.generationSnapshot(original, withDeclarations)
            assertFalse(captured.graph.compilerCallPositionsCaptured)
            assertTrue(captured.graph.compilerSourceUseEvidence == null && captured.androidResourceEvidence == null)
            assertTrue(captured.provenance!!.witnesses.all { it.compilerEvidence.isEmpty() })
            Files.writeString(fixture.coreSnapshot, QuerySnapshotCodec.render(captured, compact))
            val inputBytes = Files.readAllBytes(fixture.coreSnapshot)
            val roundTrip = QuerySnapshotCodec.parse(Files.readString(fixture.coreSnapshot))
            assertEquals(if (withDeclarations) 1 else 0, roundTrip.generationEvidence!!.declarations.size)
            val query = run("query", "class:core/Api", "--graph-file", fixture.coreSnapshot.toString())
            assertEquals(0, query.first, query.second)
            val summary = (McpJsonCodec.parse(query.stdout) as Map<*, *>)["generationSummary"] as Map<*, *>
            assertEquals(if (withDeclarations) 1L else 0L, summary["totalDeclarations"])

            val result = fixture.merge()
            assertEquals(2, result.first, result.second)
            assertContains(result.second, "captured generation evidence")
            assertContains(result.second, "query the member snapshots separately")
            assertTrue(result.stdout.isEmpty())
            assertFalse(Files.exists(fixture.mergedBindings))
            assertTrue(inputBytes.contentEquals(Files.readAllBytes(fixture.coreSnapshot)))
            assertFalse(result.second.contains(fixture.root.toString()))
        }
    }

    @Test
    fun `merge size failure names the maximum the option accepts`(@TempDir root: Path) {
        val fixture = Fixture(root)
        // 구성원은 각각 1 MiB 안에서 읽히고 합친 결과만 넘어야 병합 출력의 제한에 닿는다.
        val methods = (0 until 1_200).joinToString("\n") { index -> "public abstract void value$index();" }
        mapOf("core" to fixture.coreClasses, "app" to fixture.appClasses).forEach { (module, classes) ->
            fixture.compile(classes, null, fixture.write("$module/src/$module/Large.java", "package $module; public abstract class Large {\n$methods\n}"))
        }
        fixture.captureMembers()
        val sizes = listOf(fixture.coreSnapshot, fixture.appSnapshot).map(Files::size)
        assertTrue(sizes.all { it < 1024 * 1024 } && sizes.sum() > 1024 * 1024, sizes.toString())

        val rejected = run("snapshot", "merge", "--project", root.toString(), *fixture.memberArguments(),
            "--input-bindings-output", fixture.mergedBindings.toString(), "--snapshot-max-mib", "1")

        assertEquals(2, rejected.first, rejected.second)
        assertContains(rejected.second, "merged snapshot exceeds 1 MiB; use --compact or increase --snapshot-max-mib up to ${QuerySnapshotCodec.MAX_MIB}")
    }

    /**
     * `lib`의 `Outer`가 중첩 class의 private 상수를 읽고 `app`의 `Main`이 `Outer`를 부르는 두 모듈을 만든다. 같은 class root를 한 번에
     * 캡처한 snapshot과, 모듈별로 캡처해 합친 snapshot을 돌려준다.
     *
     * javac는 Keys.LIMIT 읽기를 iconst_3으로 바꿔 field 읽기 간선을 남기지 않는다. lib만 캡처하면 진입점이 없어 Outer가 도달하지 않고,
     * 합친 그래프에서 app의 main이 Outer에 닿은 뒤에야 중첩 범위가 열린다.
     */
    private fun captureSplitConstant(project: Path, entry: Boolean, keyName: Boolean = false, vararg options: String): Pair<QuerySnapshot, QuerySnapshot> {
        val libClasses = Files.createDirectories(project.resolve("lib/build/classes"))
        val appClasses = Files.createDirectories(project.resolve("app/build/classes"))
        fun write(relative: String, text: String) = project.resolve(relative).also { Files.createDirectories(it.parent); Files.writeString(it, text) }
        fun compile(output: Path, classpath: Path?, source: Path) {
            val arguments = listOf("-d", output.toString()) + (classpath?.let { listOf("-cp", it.toString()) } ?: emptyList())
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *(arguments + source.toString()).toTypedArray()))
        }
        // [keyName]이면 Keys에 실제 호출로도 닿는다. 그때 Keys는 인라인 상수 근거 없이 도달한다.
        val named = if (keyName) " public static String name() { return Keys.keyName(); }" else ""
        compile(libClasses, null, write("lib/src/lib/Outer.java", "package lib; public class Outer { " +
            "static class Keys { private static final int LIMIT = 3; static String keyName() { return \"limit\"; } } " +
            "public static int limit() { return Keys.LIMIT; }$named }"))
        // 대조군의 Main은 진입점(public static main)이 아니라 어디서도 Outer에 닿지 않는다.
        val method = if (entry) "public static void main(String[] args)" else "static void start()"
        compile(appClasses, libClasses, write("app/src/app/Main.java",
            "package app; public class Main { $method { System.out.println(lib.Outer.limit()${if (keyName) " + lib.Outer.name()" else ""}); } }"))
        fun snapshot(vararg arguments: String): String =
            run("snapshot", *arguments, *options).also { assertEquals(0, it.first, it.second) }.stdout
        val single = snapshot("--project", project.toString(), "--classes", appClasses.toString(), "--classes", libClasses.toString())
        val lib = project.resolve("lib/build/snapshot.json")
        val app = project.resolve("app/build/snapshot.json")
        val bindings = project.resolve("app/build/bindings.json")
        Files.writeString(lib, snapshot("--project", project.resolve("lib").toString(), "--classes", libClasses.toString(), "--scope", ":lib:jvm"))
        Files.writeString(app, snapshot("--project", project.resolve("app").toString(), "--classes", appClasses.toString(),
            "--classpath", libClasses.toString(), "--scope", ":app:jvm"))
        val slot = QuerySnapshotCodec.parse(Files.readString(app)).provenance!!.inputs.single { it.role == "classpath" }.path
        Files.writeString(bindings, ExternalInputBindingsCodec.render(mapOf(slot to libClasses.toString())))
        val merged = run("snapshot", "merge", "--project", project.toString(),
            "--module", "app", "--graph-file", app.toString(), "--input-bindings", bindings.toString(),
            "--module", "lib", "--graph-file", lib.toString(), "--input-bindings-output", project.resolve("out/bindings.json").toString())
        assertEquals(0, merged.first, merged.second)
        return QuerySnapshotCodec.parse(single) to QuerySnapshotCodec.parse(merged.stdout)
    }

    @Test
    fun `merge with private members derives each external member entry once at the place one capture reports`(@TempDir root: Path) {
        val (single, merged) = captureSplitConstant(root.resolve("entry"), entry = true, keyName = true, "--include-private-members")
        assertTrue(single.includePrivateMembers && merged.includePrivateMembers)
        fun entries(snapshot: QuerySnapshot) = snapshot.retention.filter { it.reason == RetentionReason.EXTERNAL_MEMBER_ENTRY }
        assertTrue(entries(single).any { it.nodeId.value.startsWith("method:app/Main#main") }, single.retention.toString())
        // 구성원 근거에 구성원 경로를 붙인 것과 합친 그래프에서 다시 넓힌 것이 같은 정점에 둘 남지 않는다.
        assertEquals(single.retention.size, merged.retention.size, merged.retention.joinToString("\n"))
        assertEquals(merged.retention.size, merged.retention.map { it.nodeId to it.reason }.distinct().size, merged.retention.joinToString("\n"))
        assertEquals(single.retention.map { it.nodeId to it.reason }.toSet(), merged.retention.map { it.nodeId to it.reason }.toSet())
        // 외부 진입 member의 위치는 그 정점의 위치다. 한 번에 캡처한 결과와 같다.
        assertEquals(entries(single).map { it.nodeId to it.location }.toSet(), entries(merged).map { it.nodeId to it.location }.toSet())
        assertEquals(entries(merged).map { merged.graph.nodes.getValue(it.nodeId).location }, entries(merged).map { it.location })

        // 진입점이 없으면 어느 쪽에도 근거가 없다.
        val (idleSingle, idleMerged) = captureSplitConstant(root.resolve("idle"), entry = false, keyName = true, "--include-private-members")
        assertEquals(idleSingle.retention.map { it.nodeId to it.reason }.toSet(), idleMerged.retention.map { it.nodeId to it.reason }.toSet())
        assertEquals(idleSingle.retention.size, idleMerged.retention.size)
    }

    @Test
    fun `merge keeps the owner of an inlined private constant exactly as one capture of the same classes does`(@TempDir root: Path) {
        fun capture(project: Path, entry: Boolean) = captureSplitConstant(project, entry)
        val keys = NodeId("class:lib/Outer\$Keys")
        val limit = NodeId("field:lib/Outer\$Keys#LIMIT:I")
        fun reasons(snapshot: QuerySnapshot) = snapshot.retention.map { it.nodeId to it.reason }.toSet()
        fun state(snapshot: QuerySnapshot, directory: Path): String {
            val file = directory.resolve("query-${snapshot.scope?.replace(':', '_')}.json").also { Files.writeString(it, QuerySnapshotCodec.render(snapshot)) }
            val result = run("query", keys.value, "--graph-file", file.toString())
            assertEquals(0, result.first, result.second)
            return Regex("\"state\"\\s*:\\s*\"([a-z]+)\"").find(result.stdout)!!.groupValues[1]
        }

        val (single, merged) = capture(root.resolve("entry"), entry = true)
        assertTrue(limit in single.graph.nodes, single.graph.nodeIds.toString())
        assertContains(reasons(single), keys to RetentionReason.INLINE_CONSTANT)
        assertEquals(reasons(single), reasons(merged), "merging the two module captures keeps what one capture keeps")
        assertEquals("retained", state(single, root))
        assertEquals("retained", state(merged, root))

        // 진입점이 없으면 어느 쪽도 Outer에 닿지 않는다. 다시 넓히는 일이 무조건 보존이 되지 않는다.
        val (idleSingle, idleMerged) = capture(root.resolve("idle"), entry = false)
        assertFalse(reasons(idleSingle).any { (id, _) -> id == keys || id == limit })
        assertEquals(reasons(idleSingle), reasons(idleMerged))
        assertEquals("unreachable", state(idleSingle, root))
        assertEquals("unreachable", state(idleMerged, root))
    }

    @Test
    fun `merge of manual source-root captures keeps the project paths and route usrs of one capture`(@TempDir root: Path) {
        val libClasses = Files.createDirectories(root.resolve("lib/build/classes"))
        val appClasses = Files.createDirectories(root.resolve("app/build/classes"))
        fun write(relative: String, text: String) = root.resolve(relative).also { Files.createDirectories(it.parent); Files.writeString(it, text) }
        fun compile(output: Path, classpath: Path?, vararg sources: Path) {
            val options = listOf("-d", output.toString()) + (classpath?.let { listOf("-cp", it.toString()) } ?: emptyList())
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *(options + sources.map(Path::toString)).toTypedArray()))
        }
        // 두 모듈에 package와 파일 이름이 같은 소스가 있다. 합친 소스에서는 이름만으로 고를 수 없다.
        compile(libClasses, null,
            write("lib/src/lib/Outer.java", "package lib; public class Outer { public static int limit() { return 3; } }"),
            write("lib/src/shared/Names.java", "package shared; class LibNames { static String name() { return \"lib\"; } }"))
        compile(appClasses, libClasses,
            write("app/src/app/Client.java", "package app; import java.net.URL; public class Client {\n" +
                "    public void load() {\n        try {\n            new URL(\"https://api.example.com/items\").openConnection();\n" +
                "        } catch (Exception error) {\n            throw new IllegalStateException(error);\n        }\n    }\n" +
                "    public static void main(String[] args) {\n        new Client().load();\n" +
                "        System.out.println(lib.Outer.limit());\n    }\n}\n"),
            write("app/src/shared/Names.java", "package shared; class AppNames { static String name() { return \"app\"; } }"))
        fun snapshot(vararg arguments: String): String = run("snapshot", *arguments).also { assertEquals(0, it.first, it.second) }.stdout
        val lib = root.resolve("lib/build/snapshot.json")
        val app = root.resolve("app/build/snapshot.json")
        val bindings = root.resolve("app/build/bindings.json")
        val mergedBindings = root.resolve("out/bindings.json")
        fun captureLib(vararg sourceRoot: String) = Files.writeString(lib, snapshot("--project", root.resolve("lib").toString(),
            "--classes", libClasses.toString(), "--scope", ":lib:jvm", "--include-paths", *sourceRoot))
        captureLib("--source-root", "src")
        Files.writeString(app, snapshot("--project", root.resolve("app").toString(), "--classes", appClasses.toString(),
            "--classpath", libClasses.toString(), "--scope", ":app:jvm", "--source-root", "src", "--include-paths"))
        val slot = QuerySnapshotCodec.parse(Files.readString(app)).provenance!!.inputs.single { it.role == "classpath" }.path
        Files.writeString(bindings, ExternalInputBindingsCodec.render(mapOf(slot to libClasses.toString())))
        fun merge(libFirst: Boolean = false): Outcome {
            val appMember = listOf("--module", "app", "--graph-file", app.toString(), "--input-bindings", bindings.toString())
            val libMember = listOf("--module", "lib", "--graph-file", lib.toString())
            val members = if (libFirst) libMember + appMember else appMember + libMember
            return run("snapshot", "merge", "--project", root.toString(), "--include-paths", *members.toTypedArray(),
                "--input-bindings-output", mergedBindings.toString())
        }
        fun paths(snapshot: QuerySnapshot): Map<NodeId, String> = snapshot.graph.nodes.values
            .filter { NodeAttribute.EXTERNAL_STUB !in it.attributes }.mapNotNull { node -> node.location?.let { node.id to it.path } }.toMap()
        fun usrs(file: Path): List<String?> {
            val routes = run("routes", "--role", "client", "--project", root.toString(), "--graph-file", file.toString(),
                "--input-bindings", mergedBindings.toString())
            assertEquals(0, routes.first, routes.second)
            val document = McpJsonCodec.parse(routes.stdout) as Map<*, *>
            assertTrue((document["limitations"] as List<*>).none { (it as String).startsWith("missing-route-usrs:") }, routes.stdout)
            return (document["facts"] as List<*>).map { fact -> ((fact as Map<*, *>)["symbol"] as Map<*, *>?)?.get("usr") as String? }
        }

        // 단독 capture는 모듈 기준 경로를 확정했다.
        assertEquals("src/lib/Outer.java", paths(QuerySnapshotCodec.parse(Files.readString(lib))).getValue(NodeId("class:lib/Outer")))
        val merged = merge()
        assertEquals(0, merged.first, merged.second)
        // 수동 capture에는 build witness가 없다. 경로를 되찾아도 검증되지 않은 구성원이라는 경고는 그대로다.
        assertContains(merged.second, "warning: merged snapshot includes unverified members")
        val snapshot = QuerySnapshotCodec.parse(merged.stdout)
        assertEquals(2, snapshot.limitations.count { it.startsWith("aggregate-member-unverified:") }, snapshot.limitations.toString())
        assertFalse(snapshot.limitations.any { it.startsWith("aggregate-member-sources-missing:") })
        val single = QuerySnapshotCodec.parse(snapshot("--project", root.toString(), "--classes", appClasses.toString(),
            "--classes", libClasses.toString(), "--include-paths"))
        val singlePaths = paths(single)
        val mergedPaths = paths(snapshot)
        assertEquals("lib/src/lib/Outer.java", mergedPaths.getValue(NodeId("class:lib/Outer")))
        assertEquals("app/src/app/Client.java", mergedPaths.getValue(NodeId("method:app/Client#load()V")))
        // 한 번에 캡처해 확정한 경로는 병합본에서도 같다.
        singlePaths.filterValues { '/' in it }.forEach { (id, path) -> assertEquals(path, mergedPaths[id], id.value) }
        // 같은 package·같은 이름의 파일은 한 번에 캡처하면 모호하다. 병합은 그 class를 캡처한 모듈의 검증된 소스로 좁힌다.
        assertEquals("Names.java", singlePaths.getValue(NodeId("class:shared/LibNames")))
        assertEquals("lib/src/shared/Names.java", mergedPaths.getValue(NodeId("class:shared/LibNames")))
        assertEquals("app/src/shared/Names.java", mergedPaths.getValue(NodeId("class:shared/AppNames")))
        // 선언 좌표 보강도 일반 capture와 같다.
        assertEquals(single.graph.nodes.getValue(NodeId("class:lib/Outer")).sourceDeclaration,
            snapshot.graph.nodes.getValue(NodeId("class:lib/Outer")).sourceDeclaration)

        // 경로가 같으므로 routes가 붙이는 USR도 같다.
        val mergedFile = root.resolve("out/merged.json").also { Files.writeString(it, merged.stdout) }
        val singleFile = root.resolve("out/single.json").also { Files.writeString(it, QuerySnapshotCodec.render(single)) }
        assertEquals(listOf<String?>("method:app/Client#load()V"), usrs(singleFile))
        assertEquals(usrs(singleFile), usrs(mergedFile))
        assertFalse(merged.second.contains(root.toString()))

        // 소스 입력을 남기지 않은 구성원은 읽을 범위가 없다. 다른 디렉터리를 뒤지지 않고 그 사실을 한계로 알린다.
        captureLib()
        val partial = merge()
        assertEquals(0, partial.first, partial.second)
        val partialSnapshot = QuerySnapshotCodec.parse(partial.stdout)
        assertContains(partialSnapshot.limitations.single { it.startsWith("aggregate-member-sources-missing:") }, ":lib:jvm")
        assertEquals("Outer.java", paths(partialSnapshot).getValue(NodeId("class:lib/Outer")))
        assertEquals("app/src/app/Client.java", paths(partialSnapshot).getValue(NodeId("method:app/Client#load()V")))
        // 소스가 없는 lib의 정점에 app의 같은 package·같은 이름 파일을 붙이지 않는다. 구성원 순서를 바꿔도 같다.
        listOf(partialSnapshot, merge(libFirst = true).also { assertEquals(0, it.first, it.second) }.let { QuerySnapshotCodec.parse(it.stdout) }).forEach { result ->
            val libNames = paths(result).filterKeys { "shared/LibNames" in it.value }
            assertTrue(libNames.size >= 2 && NodeId("class:shared/LibNames") in libNames, libNames.toString())
            assertEquals(setOf("Names.java"), libNames.values.toSet(), libNames.toString())
            val appNames = paths(result).filterKeys { "shared/AppNames" in it.value }
            assertEquals(setOf("app/src/shared/Names.java"), appNames.values.toSet(), appNames.toString())
            assertContains(result.limitations.single { it.startsWith("aggregate-member-sources-missing:") }, ":lib:jvm")
        }
    }

    /** `core` 라이브러리와 이를 호출하는 `app` 모듈을 각자 캡처한 두 snapshot이다. */
    private inner class Fixture(val root: Path) {
        val coreClasses: Path = Files.createDirectories(root.resolve("core/build/classes"))
        val appClasses: Path = Files.createDirectories(root.resolve("app/build/classes"))
        val coreSnapshot: Path = root.resolve("core/build/snapshot.json")
        val appSnapshot: Path = root.resolve("app/build/snapshot.json")
        val appBindings: Path = root.resolve("app/build/bindings.json")
        val mergedBindings: Path = root.resolve("out/merged-bindings.json")

        init {
            val api = write("core/src/core/Api.java", "package core; public class Api { public int load() { return 1; } }")
            val screen = write("app/src/app/Screen.java",
                "package app; public class Screen { private final core.Api api = new core.Api(); public int render() { return api.load(); } " +
                    "public void click() { run(() -> api.load()); } static void run(Runnable task) { task.run(); } }")
            compile(coreClasses, null, api)
            compile(appClasses, coreClasses, screen)
            captureMembers()
        }

        fun captureMembers() {
            Files.writeString(coreSnapshot, capture("core", "--classes", coreClasses.toString(), "--scope", ":core:jvm"))
            val app = capture("app", "--classes", appClasses.toString(), "--classpath", coreClasses.toString(), "--scope", ":app:jvm")
            Files.writeString(appSnapshot, app)
            // app의 classpath는 app 모듈 밖이므로 plugin이 만드는 것과 같은 로컬 연결을 둔다.
            val slot = QuerySnapshotCodec.parse(app).provenance!!.inputs.single { it.role == "classpath" }.path
            Files.writeString(appBindings, ExternalInputBindingsCodec.render(mapOf(slot to coreClasses.toString())))
        }

        fun memberArguments(): Array<String> = arrayOf(
            "--module", "core", "--graph-file", coreSnapshot.toString(),
            "--module", root.resolve("app").toString(), "--graph-file", appSnapshot.toString(), "--input-bindings", appBindings.toString(),
        )

        fun merge(): Outcome = run("snapshot", "merge", "--project", root.toString(), *memberArguments(),
            "--input-bindings-output", mergedBindings.toString())

        /** 실제 javac class와 현재 파일 지문에 연결한 단일 모듈 생성 관측이다. 생산자 인증은 주장하지 않는다. */
        fun generationSnapshot(original: QuerySnapshot, withDeclarations: Boolean): QuerySnapshot {
            val module = root.resolve("core")
            val scope = requireNotNull(original.scope)
            val capturedProvenance = requireNotNull(original.provenance)
            val task = ":core:generateSafeArgsJvm"
            val compilerTask = ":core:compileJava"
            val hash = "a".repeat(64)
            fun input(role: String, path: String) = InputFingerprint(role, path, hash)
            val source = "src/core/Api.java"
            val sourceHash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(module.resolve(source)))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val declarations = if (withDeclarations) {
                val classes = capturedProvenance.inputs.single { it.role == "classes" }
                listOf(GeneratedDeclaration(scope, task, hash, compilerTask, source, sourceHash,
                    NodeId("class:core/Api"), listOf(NodeId("class:core/Api")), classes.path, classes.path,
                    "core/Api.class", MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(coreClasses.resolve("core/Api.class")))
                        .joinToString("") { "%02x".format(it.toInt() and 255) }))
            } else emptyList()
            val provenance = if (withDeclarations) {
                // 이 공개 fixture의 compiler 관측 입력도 실제 존재하는 바이트로 만들어 stale 거부와 분리한다.
                val config = write("core/config/compiler-input.txt", "synthetic compiler input identity\n")
                val witness = BuildWitness(scope, "javac", compilerTask,
                    listOf(ContentFingerprint.capture(module, module.resolve(source), "sources", "source")) +
                        listOf("buildConfig", "compiler", "options").map { role ->
                            ContentFingerprint.capture(module, config, role, role)
                        }, capturedProvenance.inputs.filter { it.role == "classes" })
                capturedProvenance.copy(witnesses = listOf(witness))
            } else capturedProvenance
            val receipt = GenerationReceipt(scope, task, GenerationReceipt.POLICY, hash, "src",
                listOf(input("navigation", "res/navigation/main.xml"), input("generatorArtifact", "generator/plugin.jar"),
                    input("generatorActionArtifact", "generator/action.jar"), input("generatorOptions", "config/generator")),
                input("generationMapping", "build/mapping.json"),
                if (withDeclarations) listOf(InputFingerprint("generatedSource", source, sourceHash)) else emptyList(),
                if (withDeclarations) listOf(GenerationSource("res/navigation/main.xml", source, "core.Api", sourceHash)) else emptyList())
            val context = GenerationOriginContext(GenerationDigests.receipt(receipt), scope, task, "jvm", receipt.outputRoot,
                receipt.mapping.path, listOf(GenerationProviderBinding("navigationFiles", listOf("res/navigation/main.xml")),
                    GenerationProviderBinding("outputDir", listOf(receipt.outputRoot)), GenerationProviderBinding("incrementalFolder", listOf("build"))),
                GenerationOriginContext.ACTION_POLICY, receipt.inputs.filter { it.role == "generatorActionArtifact" })
            val observation = GenerationConsumptionObservation(context, context, hash, receipt.attempt, "current-cold-success", "SUCCEEDED",
                GenerationDigests.inventory(receipt), GenerationDigests.declarations(declarations, provenance))
            val owners = declarations.mapTo(mutableSetOf()) { it.owner }
            val graph = CodeGraph(original.graph.nodes.values.map { node ->
                if (node.id in owners) node.copy(synthesized = true, attributes = node.attributes + NodeAttribute.GENERATED_SOURCE_EVIDENCE) else node
            }, original.graph.edges, original.graph.externalCalls)
            return original.copy(graph = graph, provenance = provenance,
                generationEvidence = GenerationEvidence(listOf(receipt), declarations, listOf(observation)))
        }

        private fun capture(module: String, vararg arguments: String): String {
            val result = run("snapshot", "--project", root.resolve(module).toString(), *arguments)
            assertEquals(0, result.first, result.second)
            return result.stdout
        }

        fun write(relative: String, text: String): Path =
            root.resolve(relative).also { Files.createDirectories(it.parent); Files.writeString(it, text) }

        fun compile(output: Path, classpath: Path?, source: Path) {
            val options = listOf("-d", output.toString()) + (classpath?.let { listOf("-cp", it.toString()) } ?: emptyList())
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *(options + source.toString()).toTypedArray()))
        }
    }

    /** 종료 코드와 출력이다. `second`는 오류 문구 검사용 합친 출력, `stdout`은 문서 파싱용이다. */
    private data class Outcome(val first: Int, val second: String, val stdout: String)

    private fun run(vararg args: String): Outcome {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = KartographCli.run(args, PrintStream(out), PrintStream(err))
        return Outcome(status, out.toString(Charsets.UTF_8) + err.toString(Charsets.UTF_8), out.toString(Charsets.UTF_8))
    }
}
