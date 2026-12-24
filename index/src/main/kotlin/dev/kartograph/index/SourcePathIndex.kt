package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.NodeId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * 프로젝트 source 파일명을 실제 경로 집합으로 인덱싱한다.
 * class debug 정보가 파일 이름만 남겼을 때 `--since` 매칭과 그래프 경로 해석의 모호성을 줄이는 데 쓴다.
 */
public object SourcePathIndex {
    /**
     * 빌드·의존성 디렉터리는 순회 자체를 건너뛰고 파일명별 source 경로를 모은다.
     *
     * 돌려주는 값은 대조에 쓰는 **절대 정규화 경로**다. 보고서나 교환 문서에 그대로 실으면 로컬 경로가
     * 노출되므로, 노출 표면으로 나가는 값은 [resolve]처럼 project 기준으로 상대화한 뒤에 쓴다.
     * 순회가 실패하면 부분 색인 대신 빈 색인이다. 실패를 구분해야 하면 [byFileNameOrNull]을 쓴다.
     */
    public fun byFileName(projectRoot: Path): Map<String, Set<Path>> = byFileNameOrNull(projectRoot) ?: emptyMap()

    /**
     * [byFileName]과 같지만 순회 실패를 빈 색인과 구분한다.
     *
     * 프로젝트 밖으로 해석되는 `.kt`/`.java` 링크, 끊긴 링크, 읽을 수 없는 디렉터리를 만나면
     * [ProjectTraversal.walkSources]가 순회 전체를 멈춘다. 부분 색인을 확정 근거로 쓰지 않기 위해서다. 그때 null을
     * 돌려 [resolve]가 실제 원인을 한계로 알리게 한다. 예외 문구는 절대경로를 담으므로 싣지 않는다.
     *
     * @return 파일명별 절대 정규화 경로. 순회가 실패하면 null, project root가 디렉터리가 아니면 빈 맵이다
     */
    internal fun byFileNameOrNull(projectRoot: Path): Map<String, Set<Path>>? {
        if (!Files.isDirectory(projectRoot)) return emptyMap()
        val pathsByFileName = mutableMapOf<String, MutableSet<Path>>()
        try {
            ProjectTraversal.walkSources(projectRoot, includeTests = true) { file ->
                pathsByFileName.getOrPut(file.fileName.toString()) { mutableSetOf() }.add(file)
            }
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return pathsByFileName.mapValues { entry -> entry.value.toSet() }
    }

    /**
     * 그래프 정점의 source file 이름을 project 기준 상대경로로 해석한다.
     *
     * 유일하게 일치하는 source가 있을 때만 확정하고, 모호하거나 project 밖에서 컴파일된 class는
     * 추측하지 않는다. 확정하지 못한 수는 계량된 한계로 함께 돌려준다. source 순회가 실패하면 아무 경로도
     * 확정하지 않고, 그 한계의 원인을 생성·외부 source 부재가 아니라 순회 실패로 적는다.
     */
    public fun resolve(graph: CodeGraph, projectRoot: Path): SourcePathResolution {
        // byFileName은 절대 정규화 경로를 모으므로 symlink를 지나는 project root도 같은 기준으로 맞춘다.
        val root = try {
            projectRoot.toRealPath()
        } catch (error: IOException) {
            projectRoot
        } catch (error: SecurityException) {
            projectRoot
        }
        val paths = mutableMapOf<String, MutableSet<Path>>()
        var unreadable = 0
        val failed = try {
            ProjectTraversal.walkSourceDirectories(root, { unreadable++ }) { file ->
                paths.getOrPut(file.fileName.toString()) { mutableSetOf() }.add(file)
            }
            false
        } catch (_: IOException) { true } catch (_: SecurityException) { true }
        val resolved = resolvePaths(graph, root, if (failed) emptyMap() else paths, traversalFailed = failed)
        return if (unreadable == 0) resolved else resolved.copy(limitations = resolved.limitations +
            "unreadable-source-directories: $unreadable directory(s) were not scanned; resolved paths are unique only among observed sources and omitted directories may contain additional matches")
    }

    /** 선택된 compiler 소스만 대조한다. 생성 디렉터리도 명시됐으면 포함하고 외부 경로는 확정하지 않는다. */
    public fun resolve(graph: CodeGraph, projectRoot: Path, sourceFiles: Collection<Path>): SourcePathResolution =
        resolvePaths(graph, projectRoot.toRealPath(), sourceInventoryFiles(sourceFiles).groupBy { it.fileName.toString() }.mapValues { it.value.toSet() })

    /**
     * 정점마다 그 정점을 내놓은 구성원의 소스 안에서만 대조한다. 모듈별 capture를 합칠 때 쓴다.
     *
     * 합친 소스 전체에서 유일한 파일을 고르면, 소스를 남기지 않은 구성원의 정점에 다른 모듈의 같은 package·같은 이름 파일이 붙는다. 그
     * 경로를 읽는 변경 파일 판정과 심볼 연결이 틀린 모듈을 가리킨다. 구성원을 모르는 정점과 소스가 없는 구성원의 정점은 확정하지 않는다.
     * 모듈마다 같은 package·같은 이름의 파일이 있어도 구성원 안에서는 하나이므로 그대로 확정한다.
     *
     * @param memberSources 구성원별 검증된 소스 파일이다
     * @param owners 정점 → 그 정점을 내놓은 구성원의 [memberSources] 순번이다
     */
    public fun resolveByMember(
        graph: CodeGraph,
        projectRoot: Path,
        memberSources: List<Collection<Path>>,
        owners: Map<NodeId, Int>,
    ): SourcePathResolution {
        val byMember = memberSources.map { files -> sourceInventoryFiles(files).groupBy { it.fileName.toString() }.mapValues { it.value.toSet() } }
        return resolvePaths(graph, projectRoot.toRealPath()) { nodeId, fileName -> owners[nodeId]?.let(byMember::getOrNull)?.get(fileName).orEmpty() }
    }

    /**
     * @param traversalFailed 참이면 [pathsByFileName]이 비어 있는 이유가 source 순회 실패다
     */
    private fun resolvePaths(
        graph: CodeGraph,
        root: Path,
        pathsByFileName: Map<String, Set<Path>>,
        traversalFailed: Boolean = false,
    ): SourcePathResolution = resolvePaths(graph, root, traversalFailed) { _, fileName -> pathsByFileName[fileName].orEmpty() }

    /**
     * @param traversalFailed 참이면 후보가 없는 이유가 source 순회 실패다
     * @param sameNamed 정점과 그 class의 source file 이름으로 대조할 파일들이다
     */
    private fun resolvePaths(
        graph: CodeGraph,
        root: Path,
        traversalFailed: Boolean = false,
        sameNamed: (NodeId, String) -> Collection<Path>,
    ): SourcePathResolution {
        val byNodeId = mutableMapOf<NodeId, String>()
        val declaredPackages = mutableMapOf<Path, String?>()
        fun packageOf(path: Path): String? {
            if (!declaredPackages.containsKey(path)) declaredPackages[path] = readDeclaredPackage(root, path)
            return declaredPackages[path]
        }
        var located = 0
        var unresolved = 0
        var ambiguous = 0
        var unavailable = 0
        var synthesized = 0
        var unmatchedPackage = 0
        graph.nodeIds.forEach { nodeId ->
            val node = graph.nodes.getValue(nodeId)
            if (dev.kartograph.core.NodeAttribute.EXTERNAL_STUB in node.attributes) return@forEach
            val sourceFileName = node.location?.path ?: return@forEach
            located++
            // 이름이 여러 파일과 맞거나(모호) project 밖에서 컴파일된 class(무일치)는 확정하지 않는다.
            val sameName = sameNamed(nodeId, sourceFileName).filter { it.startsWith(root) }
            val candidates = sameName.filter { candidate ->
                (packageOf(candidate)?.let { declared ->
                    declared == node.id.value.substringAfter(':').substringBefore('#').substringBeforeLast('/', "").replace('/', '.')
                } ?: matchesPackage(node.id, root.relativize(candidate)))
            }
            val match = candidates.singleOrNull()
            if (match == null) {
                unresolved++
                if (candidates.size > 1) ambiguous++ else {
                    unavailable++
                    if (node.synthesized) synthesized++ else if (sameName.isNotEmpty()) unmatchedPackage++
                }
                return@forEach
            }
            // 교환 문서가 플랫폼과 무관하게 같아지도록 항상 '/'로 잇는다.
            byNodeId[nodeId] = root.relativize(match).joinToString("/")
        }
        return SourcePathResolution(
            byNodeId = byNodeId,
            limitations = buildList {
                if (unresolved > 0) add(
                    "unresolved-source-paths: $unresolved of $located located node(s) did not match exactly one project source file" +
                        if (traversalFailed) " because $TRAVERSAL_FAILURE" else "",
                )
                if (ambiguous > 0) add("ambiguous-source-paths: $ambiguous located node(s) have multiple package-compatible source files")
                if (unavailable > 0) add(
                    "unavailable-source-paths: $unavailable located node(s) have no package-compatible source file" +
                        // 순회가 실패하면 관측한 파일이 없어 원인을 나눌 수 없다. 외부와 생성은 여기서 구분할 수 없으므로 단정하지 않는다.
                        if (traversalFailed) " because $TRAVERSAL_FAILURE" else " ($synthesized marked compiler-generated, " +
                            "$unmatchedPackage with a same-named source file whose package could not be matched, " +
                            "${unavailable - synthesized - unmatchedPackage} with no source file of that name)" +
                            "; generated, external or omitted sources may be absent",
                )
                addAll(missingSourcePaths(graph))
            },
        )
    }

    /** 순회 실패의 원인 설명이다. 예외 문구에는 절대경로가 들어 있으므로 가능한 원인만 일반화해 적는다. */
    private const val TRAVERSAL_FAILURE =
        "project source traversal failed (a .kt/.java link outside the project, a broken link, or an unreadable directory); " +
            "no source paths were resolved"

    /** 패키지 header만 corroborate하며 크기·링크·decode 불확실성은 경로 suffix 기준으로 남긴다. */
    private fun readDeclaredPackage(root: Path, path: Path): String? = try {
        val real = path.toRealPath()
        if (!real.startsWith(root) || Files.isSymbolicLink(path) || Files.size(real) > 2 * 1024 * 1024) null else {
            val bytes = Files.newInputStream(real, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(2 * 1024 * 1024 + 1) }
            if (bytes.size > 2 * 1024 * 1024) null else {
                val source = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                val templates = !path.toString().endsWith(".java")
                val code = stripComments(source, templates).removePrefix("\uFEFF")
                PACKAGE_DECLARATION.find(maskStringContents(code, templates))?.let { declaredPath(code.substring(it.groups[1]!!.range)) }
            }
        }
    } catch (_: IOException) { null } catch (_: SecurityException) { null }

    /** Kotlin은 키워드 이름을 백틱으로 감싼다(`` package app.`when` ``). JVM 이름에는 백틱이 없다. */
    private val PACKAGE_DECLARATION = Regex("(?m)^\\s*package\\s+($DECLARED_PATH)\\s*(?:;|$)")

    /**
     * 위치를 복원하지 못한 정점 수를 계량된 한계로 만든다.
     *
     * 경로 문자열이 아니라 개수만 내므로 project를 몰라도 계산할 수 있다. 경로 해석을 요청하지 않았다고
     * 해서 "알릴 한계가 없다"고 보고하지 않도록, 경로 해석과 분리해 항상 쓸 수 있게 둔다.
     */
    public fun missingSourcePaths(graph: CodeGraph): List<String> {
        val missing = graph.nodeIds.count { nodeId -> graph.nodes.getValue(nodeId).let {
            it.location == null && dev.kartograph.core.NodeAttribute.EXTERNAL_STUB !in it.attributes
        } }
        if (missing == 0) return emptyList()
        return listOf(
            "missing-source-paths: $missing of ${graph.nodeCount} node(s) have no source file in the class debug attributes",
        )
    }

    /**
     * 선언의 JVM package가 후보 source 파일이 놓인 디렉터리의 suffix인지 확인한다.
     *
     * basename만 같은 다른 모듈·project 밖 class가 무관한 파일로 확정되는 것을 막는다.
     * package와 디렉터리가 다른 것은 Kotlin에서 합법이므로, 일치하지 않으면 틀렸다고 단정하지 않고
     * 확정만 포기해 보수적으로 미확정으로 센다. default package는 대조할 것이 없어 통과시킨다.
     */
    private fun matchesPackage(nodeId: NodeId, relativePath: Path): Boolean {
        val owner = nodeId.value.substringAfter(':').substringBefore('#')
        val packageSegments = owner.split('/').dropLast(1)
        if (packageSegments.isEmpty()) return true
        val directorySegments = relativePath.map(Path::toString).dropLast(1)
        if (directorySegments.size < packageSegments.size) return false
        return directorySegments.takeLast(packageSegments.size) == packageSegments
    }

}

/**
 * class debug 정보의 source file 이름을 project 기준 상대경로로 해석한 결과다.
 * 유일하게 확정된 경로만 담고, 확정하지 못한 정점 수는 계량된 한계로 알린다.
 */
public data class SourcePathResolution(
    val byNodeId: Map<NodeId, String> = emptyMap(),
    val limitations: List<String> = emptyList(),
)
