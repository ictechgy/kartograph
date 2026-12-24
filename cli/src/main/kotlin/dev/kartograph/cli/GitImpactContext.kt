package dev.kartograph.cli

import dev.kartograph.export.QuerySnapshot
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Git 변경 선택과 내용 검증을 묶되 revision별 그래프 탐색은 기존 분석기에 남긴다. */
internal object GitImpactContext {
    data class Change(val baseRevision: String, val headRevision: String, val workingTree: Boolean,
        val files: List<String>, val submodules: Boolean) {
        fun document(): Map<String, Any?> = mapOf("origin" to "git", "mode" to if (workingTree) "workingTree" else "commits",
            "baseRevision" to baseRevision, "headRevision" to headRevision, "files" to files,
            "selection" to "wholeFileDeclarations", "renamePolicy" to "oldAndNewPaths",
            "limits" to mapOf("changedPaths" to MAX_CHANGED_PATHS, "gitOutputBytesPerCommand" to MAX_GIT_BYTES,
                "gitSecondsPerCommand" to GIT_SECONDS, "gitConfigurationLookupIncluded" to false),
            "workingTreeIncludes" to if (workingTree) listOf("staged", "unstaged", "untrackedNonIgnored") else emptyList<String>())
    }

    fun inspect(project: Path, baseRef: String, headRef: String?, workingTree: Boolean): Change {
        require(!workingTree || headRef == null) { "working-tree cannot be combined with git-head" }
        // macOS의 /var·/private/var 같은 별칭도 실제 디렉터리 신원으로 대조한다.
        val root = project.toRealPath()
        require(Path.of(git(root, listOf("rev-parse", "--show-toplevel")).trim()).toRealPath() == root) {
            "Git impact project must be the repository root"
        }
        fun commit(ref: String): String {
            require(ref.isNotBlank() && !ref.any(Char::isISOControl))
            return git(root, listOf("rev-parse", "--verify", "--end-of-options", "$ref^{commit}")).trim()
                .also { require(Regex("[0-9a-f]{40}|[0-9a-f]{64}").matches(it)) }
        }
        val base = commit(baseRef)
        val head = commit(headRef ?: "HEAD")
        // rename를 D/A로 유지해 과거 경로를 잃지 않는다. 서브모듈 안의 설정·명령은 실행하지 않는다.
        val diff = listOf("-c", "diff.autoRefreshIndex=false", "diff", "--name-only", "-z", "--no-renames",
            "--no-ext-diff", "--no-textconv", "--ignore-submodules=dirty", base) +
            (if (workingTree) emptyList() else listOf(head)) + "--"
        val untracked = if (workingTree) git(root,
            listOf("ls-files", "--others", "--exclude-standard", "--full-name", "-z", "--")).split('\u0000').filter(String::isNotEmpty)
            else emptyList()
        val selected = (git(root, diff).split('\u0000') + untracked).filter(String::isNotEmpty).distinct().sorted()
        require(selected.size <= MAX_CHANGED_PATHS && selected.all(ImpactCommand::portable)) { "Git changed paths exceed supported portable path bounds" }
        // HEAD에서 삭제한 파일을 비추적으로 복원하면 index 기반 diff는 D/A를 보고한다.
        // 기준 blob과 실제 바이트·모드가 같은 복원만 제외해 base→작업 트리의 빈 변경을 보존한다.
        val restored = if (untracked.isEmpty()) emptySet() else restoredBaseFiles(root, base, untracked.toSet())
        val files = selected.filterNot(restored::contains)
        // index 항목은 변경 수가 아니라 저장소 크기에 비례한다. 전체를 담지 않고 서브모듈 항목이 있는지만 흘려 읽는다.
        var submodules = false
        gitRecords(root, listOf("ls-files", "--stage", "-z", "--")) { if (it.startsWith("160000 ")) submodules = true }
        return Change(base, head, workingTree, files, submodules)
    }

    private fun restoredBaseFiles(root: Path, base: String, untracked: Set<String>): Set<String> {
        // base 트리도 저장소 크기에 비례하므로 비추적 경로와 이름이 같은 항목만 남긴다.
        val candidates = mutableListOf<String>()
        gitRecords(root, listOf("ls-tree", "-rz", "--full-tree", base)) { if (it.substringAfter('\t', "") in untracked) candidates += it }
        return candidates.mapNotNull { entry ->
            val split = entry.indexOf('\t')
            val name = entry.substring(split + 1)
            val metadata = entry.substring(0, split).split(' ')
            if (metadata.size != 3 || metadata[1] != "blob" || metadata[0] !in setOf("100644", "100755")) return@mapNotNull null
            val file = root.resolve(name)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || generateSequence(file.parent) { it.parent }
                    .takeWhile { it != root }.any(Files::isSymbolicLink)) return@mapNotNull null
            val executable = if (file.fileSystem.supportedFileAttributeViews().contains("posix"))
                OWNER_EXECUTE in Files.getPosixFilePermissions(file, NOFOLLOW_LINKS) else {
                // Windows에서 복원된 실행 비트의 동일성을 증명하지 못하면 후보를 남긴다.
                if (metadata[0] == "100755") return@mapNotNull null
                false
            }
            if (executable != (metadata[0] == "100755")) return@mapNotNull null
            val hash = git(root, listOf("hash-object", "--no-filters", "--", name)).trim()
            name.takeIf { hash == metadata[2] }
        }.toSet()
    }

    fun validate(change: Change, current: QuerySnapshot, base: QuerySnapshot?) {
        require(base != null && current.scope != null && base.scope != null) { "Git impact requires scoped base/current snapshots" }
        SavedSnapshotOperations.compatible(current, base)
        require(base.revision == change.baseRevision && (current.revision == change.headRevision || change.workingTree && current.revision == null)) {
            "Snapshot revision labels do not match the selected Git commits; rebuild and recapture both inputs"
        }
    }

    fun freshness(current: QuerySnapshot, base: QuerySnapshot, project: Path, baseProject: Path?,
        external: Map<String, Path>, baseExternal: Map<String, Path>, workingTree: Boolean = false,
        expectedScope: String? = null): Map<String, Any?> {
        fun check(snapshot: QuerySnapshot, checkout: Path?, bindings: Map<String, Path>, role: String, committed: Boolean): Map<String, Any?> {
            if (checkout == null) return mapOf("status" to "unverified", "reasons" to listOf("$role-checkout-not-configured"))
            val result = SavedSnapshotOperations.freshness(snapshot, checkout, expectedScope ?: snapshot.scope, bindings)
            // 캡처 당시 dirty 내용을 같은 commit 라벨로 붙여도 committed 비교의 fresh 증거로 승격하지 않는다.
            val revisionReason = if (!committed) null else try {
                val relative = inspect(checkout, requireNotNull(snapshot.revision), null, true)
                if (relative.files.isEmpty()) null else "checkout-differs-from-selected-commit"
            } catch (_: Exception) { "checkout-revision-unverified" }
            val status = when {
                result.status == "stale" || revisionReason == "checkout-differs-from-selected-commit" -> "stale"
                revisionReason != null -> "unverified"
                else -> result.status
            }
            return mapOf("status" to status, "reasons" to (result.reasons + listOfNotNull(revisionReason)).distinct().sorted())
        }
        return mapOf("current" to check(current, project, external, "current", !workingTree),
            "base" to check(base, baseProject, baseExternal, "base", true))
    }

    fun document(graphImpact: Any?, change: Change, identities: Map<String, Any?>,
        freshness: Map<String, Any?>): Map<String, Any?> = mapOf(
        "format" to "kartograph-change-impact", "version" to 1, "assessment" to "reviewRequired",
        "change" to change.document(), "snapshots" to identities, "freshness" to freshness, "graphImpact" to graphImpact,
        "limitations" to listOfNotNull(
            "file-selection: all captured declarations in changed paths are candidates; unchanged declarations in those files may be included",
            "capture: build each revision with the same tool and scope; Git labels alone do not prove source or compiler freshness",
            "restored-files: byte-identical untracked restorations are omitted only when their Git file mode can be verified; unknown modes remain candidates",
            "observation: Git selection and input hashing are sequential, not an atomic filesystem snapshot; keep builds and edits quiescent",
            "static-candidates: results do not predict test failures, authorize test skipping or prove an empty change safe",
            if (change.submodules) "submodules: uncommitted changes inside submodules were not inspected" else null))

    /** 출력과 실행 시간을 제한하고 원시 Git 오류·로컬 경로는 밖으로 내보내지 않는다. */
    private fun git(project: Path, arguments: List<String>): String = run(project, arguments) { input ->
        input.readNBytes(MAX_GIT_BYTES + 1).also { require(it.size <= MAX_GIT_BYTES) { "Git impact selection exceeds 4 MiB" } }.decode()
    }

    /**
     * NUL로 끝나는 레코드를 하나씩 [accept]에 넘긴다. 저장소 전체 항목 수에 비례하는 목록에 쓴다 — 전체 크기는 제한하지 않고
     * 레코드 하나의 크기와 실행 시간만 제한하므로 큰 저장소도 읽는다.
     */
    private fun gitRecords(project: Path, arguments: List<String>, accept: (String) -> Unit) = run(project, arguments) { input ->
        val record = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            var start = 0
            for (index in 0 until count) {
                if (buffer[index] != 0.toByte()) continue
                record.write(buffer, start, index - start)
                accept(record.toByteArray().decode())
                record.reset()
                start = index + 1
            }
            record.write(buffer, start, count - start)
            require(record.size() <= MAX_GIT_BYTES) { "Git impact selection exceeds 4 MiB" }
        }
    }

    /**
     * git의 표준 출력을 [read]로 읽고 종료를 확인한다. [read]가 크기 제한으로 멈추면 git은 막힌 파이프에 쓰다 실패한다. 그 종료
     * 코드보다 원인인 크기 제한을 먼저 알리도록 읽기 결과를 종료 코드보다 앞에서 확인한다.
     */
    private fun <T> run(project: Path, arguments: List<String>, read: (InputStream) -> T): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GIT_SECONDS)
        val process = GitCommand.start(project, arguments)
        val output = CompletableFuture.supplyAsync { process.inputStream.use(read) }
        try {
            val result = try {
                output.get(GIT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw IllegalArgumentException("Git impact selection timed out")
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
            require(process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) { "Git impact selection timed out" }
            require(process.exitValue() == 0) { "Git impact input unavailable; verify local history (no objects are fetched)" }
            return result
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.cancel(true)
        }
    }

    private fun ByteArray.decode(): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(this)).toString()

    private const val MAX_GIT_BYTES = 4 * 1024 * 1024
    private const val MAX_CHANGED_PATHS = 20_000
    private const val GIT_SECONDS = 30L
}
