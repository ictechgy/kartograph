package dev.kartograph.cli

import dev.kartograph.analysis.DefaultRetention
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.KartographVersion
import dev.kartograph.core.NodeAttribute
import dev.kartograph.core.NodeId
import dev.kartograph.export.ExternalInputBindingsCodec
import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import dev.kartograph.export.QuerySnapshotSizeException
import dev.kartograph.index.ClassFileIndexer
import dev.kartograph.index.IndexedClasses
import dev.kartograph.index.ProvenanceVerifier
import dev.kartograph.index.RuntimeLimitationScanner
import dev.kartograph.index.SourceDeclarationLocations
import dev.kartograph.index.SourcePathIndex
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * `kartograph snapshot merge` — 모듈별 snapshot(예: Gradle plugin의 `kartographSnapshot<Variant>`)을 한 snapshot으로 합친다.
 *
 * `routes`·`impact`·`query`는 `--graph-file` 하나만 받는다. 모듈 snapshot 그래프에는 다른 모듈로 가는 참조·상속
 * 간선이 없으므로 문서끼리 합치지 않고, 각 구성원의 검증된 class root·classpath를 함께 다시 인덱싱한다(수동
 * `snapshot --classes`를 여러 번 준 것과 같은 그래프). provenance는 경로만 옮겨 합치므로 합친 snapshot도
 * `verify-snapshot`·`routes --input-bindings`로 신선도를 다시 확인할 수 있다.
 */
internal object SnapshotMergeCommand {
    /** 구성원 하나의 명령행 입력이다. */
    private data class MemberArguments(val directory: String, var graphFile: String? = null, var bindings: String? = null)

    /** 합친 결과와 로컬 연결이다. */
    private data class Merged(val snapshot: QuerySnapshot, val bindings: Map<String, Path>)

    fun run(arguments: List<String>, output: PrintStream, error: PrintStream): Int {
        if (arguments == listOf("--help") || arguments == listOf("-h")) { output.print(HELP); return ExitStatus.SUCCESS.code }
        val options = parse(arguments) ?: return usage(error, "invalid snapshot merge arguments; see `kartograph snapshot merge --help`")
        val (values, memberArguments) = options
        if (values["--project"]?.size != 1) return usage(error, "provide exactly one --project")
        if (memberArguments.size < 2) return usage(error, "provide at least two --module groups to merge")
        if (listOf("--scope", "--input-bindings-output", "--snapshot-max-mib").any { (values[it]?.size ?: 0) > 1 }) return usage(error, "duplicate snapshot merge option")
        val scope = values["--scope"]?.single()
        if (scope != null && (scope.length > 200 || !Regex("[A-Za-z0-9_.:-]+").matches(scope))) return usage(error, "scope must be a portable label")
        val limit = SnapshotFiles.limit(values["--snapshot-max-mib"].orEmpty())
            ?: return usage(error, "--snapshot-max-mib must be one integer from 1 to 1024")
        return try {
            val project = Path.of(values.getValue("--project").single()).toAbsolutePath().normalize()
            if (!Files.isDirectory(project)) return failure(error, "project root does not exist")
            val members = memberArguments.mapIndexed { index, member -> member(project, index, member, limit.maximumBytes) }
            if (members.map { it.directory.toRealPath() }.distinct().size != members.size) {
                return usage(error, "each --module directory may appear only once")
            }
            // 외부 입력 여부는 구성원 provenance로 미리 알 수 있다. 재인덱싱 뒤에 사용 오류로 버리지 않는다.
            if (values["--input-bindings-output"] == null && members.any { member ->
                    member.snapshot.provenance?.let { provenance -> (provenance.inputs + provenance.witnesses.flatMap { it.inputs + it.outputs })
                        .any { it.path.startsWith("external/") } } == true }) {
                return usage(error, "member snapshots have inputs outside their modules; pass --input-bindings-output <file> to keep the merge verifiable")
            }
            val merged = merge(project, members, scope, "--include-paths" in values, error) ?: return ExitStatus.FAILURE.code
            write(merged, values["--input-bindings-output"]?.single(), values.containsKey("--compact"), limit, output, error)
        } catch (_: InvalidPathException) {
            usage(error, "invalid path")
        } catch (invalid: MergeException) {
            failure(error, invalid.message.orEmpty())
        } catch (_: Exception) {
            failure(error, "unable to merge snapshots; supply readable member snapshots, their module directories and input bindings")
        }
    }

    /** 사용자가 고칠 수 있는 병합 거부 사유다. 절대 경로를 담지 않는다. */
    private class MergeException(message: String) : Exception(message)

    private fun member(project: Path, index: Int, arguments: MemberArguments, maximumBytes: Int): AggregateMember {
        val directory = Path.of(arguments.directory).let { if (it.isAbsolute) it else project.resolve(it) }.toAbsolutePath().normalize()
        if (!Files.isDirectory(directory) || !directory.toRealPath().startsWith(project.toRealPath())) {
            throw MergeException("member ${index + 1}: --module must be an existing directory inside --project")
        }
        val snapshot = SnapshotFiles.read(requireNotNull(arguments.graphFile), maximumBytes)
        val bindings = arguments.bindings?.let { path ->
            ExternalInputBindingsCodec.parse(SnapshotFiles.readText(path, 1024 * 1024)).mapValues { Path.of(it.value) }
        }.orEmpty()
        val prefix = project.toRealPath().relativize(directory.toRealPath()).joinToString("/")
        return AggregateMember(directory, prefix, "member-${index + 1}", snapshot, bindings)
    }

    private fun merge(project: Path, members: List<AggregateMember>, scope: String?, includePaths: Boolean, error: PrintStream): Merged? {
        requireCompatible(members)
        val unverified = members.map { member -> member to verifyMember(member) }
            .filter { (_, result) -> result.status != "matched" }
            .map { (member, result) -> "aggregate-member-unverified: ${member.snapshot.scope}: ${result.reasons.joinToString(";")}" }
        val provenance = SnapshotAggregation.provenance(members)
        val bindings = SnapshotAggregation.bindings(members)
        val label = scope ?: defaultScope(members)
        val before = ProvenanceVerifier.verify(provenance, project, label, bindings)
        if (before.status == "stale") throw MergeException("member inputs changed while merging; rebuild and recapture the member snapshots")
        val indexed = index(members)
        val memberSources = members.map { member -> member to sources(member) }
        val sources = memberSources.flatMap { it.second }.distinct()
        val paths = if (includePaths) SourcePathIndex.resolve(indexed.graph, project, sources, capturedPaths(memberSources)) else null
        // 일반 capture와 같은 순서다. 확정된 파일에서 선언 좌표를 보강한 뒤 경로를 project 기준으로 옮긴다.
        val graph = paths?.let { resolution ->
            relocate(SourceDeclarationLocations.enrich(indexed.graph, project, resolution.byNodeId, fillMissingLines = false), resolution.byNodeId)
        } ?: indexed.graph
        val unlocated = if (!includePaths) emptyList() else memberSources.filter { it.second.isEmpty() }.map { (member, _) ->
            "aggregate-member-sources-missing: ${member.snapshot.scope}: the member records neither compiler witness sources nor a " +
                "--source-root input, so its source paths were not resolved; recapture it with --source-root"
        }
        val limitations = SnapshotAggregation.limitations(members,
            RuntimeLimitationScanner.scan(indexed, sources) + paths?.limitations.orEmpty()) + unlocated + unverified
        // class와 source를 모두 읽은 뒤 다시 비교해, 결과가 provenance가 증명하는 바이트에서만 나왔음을 확인한다.
        val after = ProvenanceVerifier.verify(provenance, project, label, bindings)
        if (after != before) throw MergeException("member inputs changed while merging; rebuild and recapture the member snapshots")
        val first = members.first().snapshot
        val suppressed = members.flatMap { it.snapshot.suppressed }.filterTo(mutableSetOf()) { it in graph.nodes }
        // 구성원 근거는 모듈 안에서 도달한 class만 보고 계산됐다. 합친 그래프에서 새로 도달한 class의 범위 상수와 private 보고의
        // 외부 진입 member를 다시 넓혀, 같은 class root를 한 번에 캡처한 결과와 도달·보존이 같게 한다.
        val retention = DefaultRetention.expandReached(graph, SnapshotAggregation.retention(members), first.includePrivateMembers)
        val snapshot = QuerySnapshot(graph, retention, limitations, suppressed,
            first.includePrivateMembers, revision = first.revision, scope = label, provenance = provenance,
            // 구성원 문서의 marker가 아니라 이 명령이 방금 만든 graph의 관측 결과를 기준으로 한다.
            callSiteLinesCaptured = true, externalRetentionContexts = SnapshotAggregation.externalRetentionContexts(members))
        if (unverified.isNotEmpty()) error.println("warning: merged snapshot includes unverified members; see its aggregate-member-unverified limitations")
        return Merged(snapshot, bindings)
    }

    /** 합칠 수 있는 구성원인지 확인한다. 다른 버전·옵션·scope의 사실을 섞지 않는다. */
    private fun requireCompatible(members: List<AggregateMember>) {
        val snapshots = members.map { it.snapshot }
        if (snapshots.any { it.androidResourceEvidence != null }) {
            throw MergeException("members with captured Android resources are not supported by snapshot merge")
        }
        if (snapshots.any { it.generationEvidence != null }) {
            throw MergeException("members with captured generation evidence are not supported by snapshot merge; query the member snapshots separately")
        }
        if (snapshots.any { it.graph.compilerSourceUseEvidence != null }) {
            throw MergeException("members with captured compiler source uses are not supported by snapshot merge")
        }
        if (snapshots.any { it.graph.compilerCallPositionsCaptured }) {
            throw MergeException("members with captured compiler call positions are not supported by snapshot merge")
        }
        if (snapshots.any { it.provenance == null || it.scope == null }) throw MergeException("member snapshots must carry provenance and a scope; recapture them with a supported capture path")
        if (snapshots.any { it.toolVersion != KartographVersion.current }) throw MergeException("member snapshots must be captured by kartograph ${KartographVersion.current}; recapture them with this version")
        if (snapshots.map { it.scope }.distinct().size != snapshots.size) throw MergeException("member snapshot scopes must be distinct")
        if (snapshots.map { it.includePrivateMembers }.distinct().size != 1 || snapshots.map { it.revision }.distinct().size != 1) {
            throw MergeException("member snapshots must share includePrivateMembers and revision labels")
        }
        if (snapshots.any { it.processorOutputs.isNotEmpty() || it.processorGenerations.isNotEmpty() || it.provenance!!.memberScopes.isNotEmpty() }) {
            throw MergeException("members with processor observations or already merged snapshots are not supported; merge module captures directly")
        }
        if (snapshots.any { snapshot -> snapshot.provenance!!.witnesses.any { it.compilerEvidence.isNotEmpty() } }) {
            throw MergeException("members with compiler-evidence witnesses are not supported by snapshot merge")
        }
    }

    /** 다시 인덱싱할 바이트가 구성원 capture와 같은지 먼저 확인한다. 외부 입력을 찾지 못하면 합치지 않는다. */
    private fun verifyMember(member: AggregateMember): ProvenanceVerifier.Result {
        val result = ProvenanceVerifier.verify(member.snapshot.provenance, member.directory, member.snapshot.scope, member.bindings)
        if (result.status == "stale" || "missing-external-input" in result.reasons) {
            throw MergeException("member ${member.snapshot.scope} is ${result.status} (${result.reasons.joinToString(";")}); " +
                "rebuild and recapture it, and pass its --input-bindings")
        }
        return result
    }

    /** 구성원 순서와 capture 순서를 그대로 지켜 class root를 함께 인덱싱한다. 중복 class는 앞선 root가 이긴다. */
    private fun index(members: List<AggregateMember>): IndexedClasses {
        fun paths(role: String) = members.flatMap { member ->
            requireNotNull(member.snapshot.provenance).inputs.filter { it.role == role }.map { requireNotNull(member.locate(it.path)) }
        }.distinct()
        val roots = paths("classes")
        val generated = paths("generated-classes")
        return ClassFileIndexer().indexWithObservations(roots, paths("classpath") - roots.toSet(), paths("service-resources"),
            generated.filter(roots::contains))
    }

    /**
     * 구성원의 Java/Kotlin 소스다. 경로 해석과 runtime 신선도 관측의 읽기 경계다.
     *
     * compiler witness가 소스를 기록한 구성원(자동 capture)은 그 파일만 읽는다. witness가 소스를 기록하지 않은 수동 capture는
     * capture가 지문을 남긴 `--source-root` 입력에서 모은다. 어느 쪽이든 구성원 provenance가 해시로 검증하는 바이트이고, 합친
     * provenance의 전후 검증([ProvenanceVerifier])도 같은 입력을 본다. 디렉터리 입력은 project source 탐색과 같은 가지치기로
     * 걷는다(빌드 산출물·도구 디렉터리 제외, 밖을 가리키는 링크가 있으면 그 root는 비운다).
     */
    private fun sources(member: AggregateMember): List<Path> {
        val provenance = requireNotNull(member.snapshot.provenance)
        val witnessed = provenance.witnesses.flatMap { it.inputs }.filter { it.role == "sources" }
        val recorded = witnessed.ifEmpty { provenance.inputs.filter { it.role == "sources" } }
        return recorded.mapNotNull { member.locate(it.path) }.flatMap { input ->
            when {
                // witness는 파일을 하나씩 적는다. 디렉터리를 걷는 것은 witness가 없는 수동 capture의 --source-root뿐이다.
                witnessed.isEmpty() && Files.isDirectory(input) -> SourcePathIndex.byFileName(input).values.flatten()
                else -> listOf(input)
            }
        }.filter { Files.isRegularFile(it) && it.fileName.toString().let { name -> name.endsWith(".kt") || name.endsWith(".java") } }
            .map { it.toRealPath() }.distinct()
    }

    /**
     * 구성원 capture가 `--include-paths`로 이미 확정한 정점별 소스 파일이다. 그 구성원의 검증된 소스([sources]) 안에 실제로
     * 있는 파일만 남긴다. 합친 소스에서 같은 package·같은 이름의 파일이 여러 모듈에 있을 때 [SourcePathIndex.resolve]가 이
     * 파일로 좁힌다. class root처럼 앞선 구성원이 이긴다.
     */
    private fun capturedPaths(memberSources: List<Pair<AggregateMember, List<Path>>>): Map<NodeId, Path> {
        val captured = mutableMapOf<NodeId, Path>()
        memberSources.forEach { (member, files) ->
            if (files.isEmpty()) return@forEach
            val verified = files.toSet()
            // 정점마다 파일 시스템을 다시 묻지 않도록 구성원 문서의 경로 문자열별로 한 번만 실제 경로를 구한다.
            val located = mutableMapOf<String, Path?>()
            member.snapshot.graph.nodes.values.forEach { node ->
                val path = node.location?.path ?: return@forEach
                if (NodeAttribute.EXTERNAL_STUB in node.attributes || node.id in captured) return@forEach
                located.getOrPut(path) {
                    try {
                        member.directory.resolve(path).normalize().takeIf { Files.isRegularFile(it) }?.toRealPath()?.takeIf(verified::contains)
                    } catch (_: InvalidPathException) {
                        // 구성원 문서의 경로 문자열이 이 OS의 경로가 아니다. 확정에 쓰지 않는다.
                        null
                    } catch (_: java.io.IOException) {
                        // 그 사이 파일이 사라졌거나 읽을 수 없다. 전후 provenance 검증이 stale로 알린다.
                        null
                    }
                }?.let { file -> captured[node.id] = file }
            }
        }
        return captured
    }

    private fun relocate(graph: CodeGraph, paths: Map<NodeId, String>): CodeGraph = CodeGraph(graph.nodes.values.map { node ->
        paths[node.id]?.let { path -> node.copy(location = node.location?.copy(path = path)) } ?: node
    }, graph.edges, graph.externalCalls, graph.serviceProviders, graph.enclosures, graph.callbackArguments, graph.parameterUses,
        graph.lambdaEscapes).preserveCompilerSourceUsesFrom(graph)

    /** 구성원 scope가 같은 variant로 끝나면 `aggregate:<variant>`를 기본 label로 쓴다. */
    private fun defaultScope(members: List<AggregateMember>): String {
        val variants = members.map { requireNotNull(it.snapshot.scope).substringAfterLast(':') }.distinct()
        if (variants.size != 1 || variants.single().isEmpty()) throw MergeException("member variants differ; pass --scope <label> explicitly")
        return "aggregate:${variants.single()}"
    }

    private fun write(merged: Merged, bindingsOutput: String?, compact: Boolean, limit: SnapshotFileLimit, output: PrintStream, error: PrintStream): Int {
        val content = try {
            QuerySnapshotCodec.render(merged.snapshot, compact, limit.maximumBytes)
        } catch (_: QuerySnapshotSizeException) {
            return failure(error, "merged snapshot exceeds ${limit.maximumMiB} MiB; " + SnapshotFiles.oversizeAdvice(limit, compact, "merge fewer modules".takeIf { compact }))
        }
        bindingsOutput?.let { path ->
            val file = Path.of(path).toAbsolutePath()
            Files.createDirectories(requireNotNull(file.parent))
            Files.writeString(file, ExternalInputBindingsCodec.render(merged.bindings.mapValues { it.value.toString() }))
        }
        output.print(content)
        return ExitStatus.SUCCESS.code
    }

    /** `--module`이 새 구성원을 열고 뒤따르는 `--graph-file`·`--input-bindings`가 그 구성원에 속한다. */
    private fun parse(arguments: List<String>): Pair<Map<String, List<String>>, List<MemberArguments>>? {
        val values = mutableMapOf<String, MutableList<String>>()
        val members = mutableListOf<MemberArguments>()
        var index = 0
        while (index < arguments.size) {
            val option = arguments[index]
            if (option in FLAGS) { values.getOrPut(option) { mutableListOf() } += "true"; index++; continue }
            val value = arguments.getOrNull(index + 1)?.takeUnless { it.startsWith("--") } ?: return null
            index += 2
            when (option) {
                "--module" -> members += MemberArguments(value)
                "--graph-file" -> members.lastOrNull()?.takeIf { it.graphFile == null }?.also { it.graphFile = value } ?: return null
                "--input-bindings" -> members.lastOrNull()?.takeIf { it.bindings == null }?.also { it.bindings = value } ?: return null
                in VALUES -> values.getOrPut(option) { mutableListOf() } += value
                else -> return null
            }
        }
        return if (members.all { it.graphFile != null }) values to members else null
    }

    private fun usage(error: PrintStream, message: String): Int { error.println("error: $message"); return ExitStatus.USAGE.code }
    private fun failure(error: PrintStream, message: String): Int { error.println("error: $message"); return ExitStatus.FAILURE.code }

    private val VALUES = setOf("--project", "--scope", "--input-bindings-output", "--snapshot-max-mib")
    private val FLAGS = setOf("--include-paths", "--compact")

    val HELP = """
        Merge per-module snapshots into one snapshot for routes, impact and query.

        Usage:
          kartograph snapshot merge --project <root> \
            --module <module-directory> --graph-file <snapshot.json> [--input-bindings <bindings.json>] \
            --module <module-directory> --graph-file <snapshot.json> [--input-bindings <bindings.json>] ... \
            [--input-bindings-output <file>] [--scope <label>] [--include-paths] [--compact] [--snapshot-max-mib <1..1024>]

        Each --module group names the directory a member snapshot was captured for (inside --project), its snapshot
        and the local input bindings written next to it (the Gradle plugin writes build/kartograph/<variant>-input-bindings.json).
        Members must be fresh: a stale member or one whose external inputs cannot be located is refused. The member class
        roots and classpaths are indexed together, so calls, references and inheritance across modules become graph edges;
        JVM USRs do not depend on the module and stay stable. Provenance is combined with paths rebased onto --project,
        so `verify-snapshot` and `routes --input-bindings` can re-check the merged snapshot against the written bindings.
        --input-bindings-output is required when members have inputs outside --project; the file holds absolute paths
        and must not be published. --scope defaults to aggregate:<variant> when all members share a variant.
        --include-paths resolves node source paths against --project, as `snapshot --include-paths` does. It reads only the
        sources each member verifies: compiler witness sources, or the --source-root inputs of a manual capture.
        Members with captured generation evidence, including captures with zero admitted declarations, are refused.
        Query those original member snapshots separately; generation provenance is not rebased by this command.
        Retention evidence is combined per member; keep rules and manifests are not re-evaluated across modules.
        Evidence that depends on reachability (scoped inline constants, private member entries) is expanded again on the merged graph.
    """.trimIndent() + "\n"
}
