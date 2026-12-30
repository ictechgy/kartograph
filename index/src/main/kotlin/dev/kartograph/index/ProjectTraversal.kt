package dev.kartograph.index

import dev.kartograph.core.TestSourceSets
import java.nio.file.Path
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * 프로젝트 source 탐색이 공유하는 가지치기 규칙이다.
 *
 * 세 source 스캐너([SourcePathIndex], [BridgeFactScanner], [RuntimeLimitationScanner])가 각자 다른
 * 제외 집합을 쓰면 어시스턴트·캐시 디렉터리의 코드가 교환 문서로 수확되므로, 한 벌의 집합만 둔다.
 * 기본은 `docs/DECISION-truth-source.md`의 정본 6종이고, 빌드 산출물·도구 캐시는 project source가
 * 아니어서 탐색 비용만 지배하므로 함께 제외한다(`docs/RESEARCH.md`의 가지치기 실측 참조).
 */
internal object ProjectTraversal {
    /** 경로 보고에서는 읽기 실패한 디렉터리를 분리하고 읽을 수 있는 sibling의 근거를 유지한다. */
    fun walkSourceDirectories(
        projectRoot: Path,
        unreadable: (Path) -> Unit,
        visit: (Path) -> Unit,
    ) {
        val root = projectRoot.toRealPath()
        val pending = java.util.ArrayDeque<Path>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val directory = pending.removeLast()
            // 제외 경로를 열기 전에 가지치기하므로 chmod 000 build 디렉터리도 열지 않는다.
            if (isPruned(root, directory)) continue
            try {
                Files.newDirectoryStream(directory).use { entries ->
                    for (file in entries) {
                        if (isPruned(root, file)) continue
                        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                            pending.add(file)
                        } else if (file.fileName.toString().substringAfterLast('.', "") in setOf("java", "kt")) {
                            val realFile = file.toRealPath()
                            if (!realFile.startsWith(root)) throw IOException("source file is outside the project root")
                            if (!isPruned(root, realFile) && Files.isRegularFile(realFile)) visit(file)
                        }
                    }
                }
            } catch (problem: java.nio.file.AccessDeniedException) {
                unreadable(directory)
            } catch (problem: java.nio.file.DirectoryIteratorException) {
                unreadable(directory)
            } catch (problem: SecurityException) {
                unreadable(directory)
            }
        }
    }

    /**
     * 열거 뒤 바뀐 링크도 읽기 직전에 다시 검사하고 최종 파일 링크를 따라 열지 않는다.
     *
     * @param includeTests 참이면 test source set도 읽는다(`routes --include-tests`). 가지치기 디렉터리는 여전히 거부한다
     */
    fun readSourceLines(projectRoot: Path, source: Path, includeTests: Boolean = false): List<String> {
        val root = projectRoot.toRealPath()
        val realSource = source.toRealPath()
        val pruned = if (includeTests) isPruned(root, realSource) else isPrunedSource(root, realSource)
        if (!realSource.startsWith(root) || pruned) {
            throw IOException("source file is outside the allowed project sources")
        }
        return Files.newInputStream(realSource, LinkOption.NOFOLLOW_LINKS).bufferedReader().use { it.readLines() }
    }

    /**
     * 실제 프로젝트 경계 안의 source만 방문하고 제외 디렉터리는 열거하지 않는다.
     *
     * @param base 가지치기를 판정하는 기준 루트다. [projectRoot]가 프로젝트 안의 source 루트(`src/main/kotlin`)면 프로젝트 루트를
     *   준다. 그러지 않으면 `src` 아래라는 근거를 잃어 `build`·`out` 패키지를 산출물로 오인한다
     * @param exclusions 주면 빌드 산출물로 보고 건너뛴 source와 크기 상한을 넘어 방문하지 않은 source를 여기에 센다. 없으면 상한도 없다
     */
    fun walkSources(
        projectRoot: Path,
        includeTests: Boolean = false,
        extensions: Set<String> = setOf("kt", "java"),
        base: Path = projectRoot,
        exclusions: SourceExclusions? = null,
        visit: (Path) -> Unit,
    ) {
        val root = projectRoot.toRealPath()
        // 프로젝트 밖의 source 루트는 호출자가 거부한다. 밖의 경로 조각으로 가지치기해 그 거부를 가리지 않는다.
        val realBase = base.toRealPath().takeIf(root::startsWith) ?: root
        fun pruned(path: Path): Boolean = if (includeTests) isPruned(realBase, path) else isPrunedSource(realBase, path)
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                // 변형 test 집합(`src/testDebug`)은 파일의 전체 경로로만 판정한다. `src/LoadTest/app/src/main`의 앞부분만 보면 test로 오인한다.
                if (!(if (includeTests) isPruned(realBase, dir) else isPrunedSourceDirectory(realBase, dir))) return FileVisitResult.CONTINUE
                if (exclusions != null && isAmbiguousOutput(dir)) countOutputSources(dir, extensions, exclusions)
                return FileVisitResult.SKIP_SUBTREE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName.toString().substringAfterLast('.', "") !in extensions || pruned(file)) {
                    return FileVisitResult.CONTINUE
                }
                val realFile = file.toRealPath()
                if (!realFile.startsWith(root)) throw IOException("source file is outside the project root")
                if (pruned(realFile) || !Files.isRegularFile(realFile)) return FileVisitResult.CONTINUE
                if (exclusions != null && Files.size(realFile) > MAX_SOURCE_BYTES) exclusions.oversized.add(realFile) else visit(file)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** [directory]의 `build`·`out`이 빌드 도구의 산출물이라는 근거(옆의 빌드 파일, IntelliJ `.idea`)가 없는지 본다. */
    private fun isAmbiguousOutput(directory: Path): Boolean {
        val parent = directory.parent ?: return false
        return directory.fileName.toString() in OUTPUT_DIRECTORY_NAMES && !hasBuildFile(parent) && !Files.exists(parent.resolve(".idea"))
    }

    /** 읽지 않고 건너뛰는 산출물 후보 디렉터리의 source를 센다. 열 수 없는 디렉터리는 산출물로 보고 넘어간다. */
    private fun countOutputSources(directory: Path, extensions: Set<String>, exclusions: SourceExclusions) {
        Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != directory && dir.fileName.toString() in PRUNED_DIRECTORY_NAMES - OUTPUT_DIRECTORY_NAMES) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && file.fileName.toString().substringAfterLast('.', "") in extensions) exclusions.output.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, problem: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, problem: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        })
    }

    /** source 스캐너가 읽는 파일 하나의 크기 상한이다. 큰 생성 파일 하나가 명령 전체를 붙잡지 않게 한다. */
    const val MAX_SOURCE_BYTES: Long = 2L * 1024 * 1024

    /**
     * 빌드 산출물 디렉터리의 관례 이름이면서 패키지 이름으로도 쓰는 이름이다. 경로에서 `src` 아래에 나오면 패키지로 본다
     * (`src/main/kotlin/com/acme/build`). 단 옆에 빌드 파일이 있으면 `src/app/build`처럼 `src` 아래에 둔 모듈의 산출물이다.
     */
    private val OUTPUT_DIRECTORY_NAMES: Set<String> = setOf("build", "out")

    private val BUILD_FILE_NAMES = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "pom.xml",
        "pubspec.yaml", "package.json")

    private fun hasBuildFile(directory: Path): Boolean = BUILD_FILE_NAMES.any { Files.exists(directory.resolve(it)) }

    /** 탐색에서 통째로 건너뛰는 디렉터리 이름이다. `build`·`out`을 빼면 경로 어느 깊이에 나와도 제외한다([isPruned]). */
    val PRUNED_DIRECTORY_NAMES: Set<String> = setOf(
        ".git",
        ".gradle",
        ".omx",
        ".worktrees",
        ".claude",
        "node_modules",
        "build",
        ".idea",
        ".kotlin",
        "out",
    )

    /** `src/` 아래에서 project source로 보지 않는 source set 디렉터리 이름이다. */
    val PRUNED_SOURCE_SETS: Set<String> = setOf("test", "androidTest", "testFixtures")

    /**
     * 가지치기 디렉터리 아래에 있는지 확인한다.
     *
     * @param projectRoot 탐색 기준이 되는 프로젝트 루트
     * @param path 검사할 파일 또는 디렉터리 경로
     * @return 제외 대상이면 true
     */
    fun isPruned(projectRoot: Path, path: Path): Boolean = hasPrunedSegment(projectRoot, relativeSegments(projectRoot, path))

    private fun hasPrunedSegment(projectRoot: Path, segments: List<String>): Boolean {
        val source = segments.indexOf("src")
        return segments.withIndex().any { (index, name) ->
            name in PRUNED_DIRECTORY_NAMES && (name !in OUTPUT_DIRECTORY_NAMES || source < 0 || index < source ||
                hasBuildFile(segments.take(index).fold(projectRoot.toAbsolutePath().normalize(), Path::resolve)))
        }
    }

    /**
     * source 탐색에서 제외할 파일인지 확인한다. 가지치기 디렉터리에 더해 `src/<test 집합>`도 제외한다. test 집합은 `routes`와 같은
     * [TestSourceSets] 규칙(`src/testDebug`·`src/integrationTest` 포함)에 [PRUNED_SOURCE_SETS]를 더한 것이다.
     *
     * test 컴파일물의 class debug 정보도 경로 해석 대상이므로 [SourcePathIndex]는 이 검사가 아닌
     * [isPruned]만 써서 test source를 인덱스에 남긴다. bridges·staleness는 test를 project 사실에서
     * 제외하는 기존 설계를 유지한다.
     *
     * @param projectRoot 탐색 기준이 되는 프로젝트 루트
     * @param path 검사할 source 파일 경로
     * @return 제외 대상이면 true
     */
    fun isPrunedSource(projectRoot: Path, path: Path): Boolean = isPrunedSourceDirectory(projectRoot, path) ||
        TestSourceSets.isTestSourcePath(relativeSegments(projectRoot, path).joinToString("/"))

    /** 열거하지 않을 디렉터리인지 확인한다. 하위 경로가 무엇이든 제외되는 것만 고른다. */
    private fun isPrunedSourceDirectory(projectRoot: Path, path: Path): Boolean {
        val segments = relativeSegments(projectRoot, path)
        if (hasPrunedSegment(projectRoot, segments)) return true
        return segments.windowed(2).any { (first, second) ->
            first == "src" && second in PRUNED_SOURCE_SETS
        }
    }

    /** project 기준 상대경로를 세그먼트 목록으로 만든다. */
    private fun relativeSegments(projectRoot: Path, path: Path): List<String> =
        projectRoot.toAbsolutePath().normalize().relativize(path.toAbsolutePath().normalize())
            .map(Path::toString)
}

/**
 * source 스캐너가 읽지 않고 건너뛴 source의 집계다. 겹치는 루트를 여러 번 훑어도 파일마다 한 번만 센다.
 *
 * `module/build`처럼 빌드 도구의 산출물임이 분명한 디렉터리는 project source가 아니므로 세지 않는다.
 */
internal class SourceExclusions {
    /** `src` 밖의 `build`·`out`에 있어 산출물로 보고 읽지 않은 source다. */
    val output: MutableSet<Path> = mutableSetOf()

    /** [ProjectTraversal.MAX_SOURCE_BYTES]를 넘어 읽지 않은 source다. */
    val oversized: MutableSet<Path> = mutableSetOf()

    /** production source로 볼 수 있는 파일을 하나라도 읽지 않았는지 본다. 읽지 않은 구성이 없다고 가정하는 판단은 이때 하지 않는다. */
    fun skippedProduction(root: Path): Boolean =
        (output + oversized).any { !TestSourceSets.isTestSourcePath(root.relativize(it).joinToString("/")) }

    /** 교환 문서에 싣는 한계다. 경로는 싣지 않고 개수만 센다. */
    fun limitations(): List<String> = buildList {
        if (output.isNotEmpty()) add(
            "excluded-output-sources: ${output.size} source file(s) under a directory named build or out outside a src tree were " +
                "treated as build output and not scanned",
        )
        if (oversized.isNotEmpty()) add(
            "oversized-source-files: ${oversized.size} source file(s) larger than ${ProjectTraversal.MAX_SOURCE_BYTES / (1024 * 1024)} MiB were not scanned",
        )
    }
}
