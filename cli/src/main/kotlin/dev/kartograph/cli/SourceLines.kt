package dev.kartograph.cli

import dev.kartograph.core.SourceLocation
import java.io.IOException
import java.nio.file.Path

/**
 * `--format agent`의 소스 미리보기를 읽는다. 위치는 snapshot이 정하므로 링크를 푼 경로가 project 안의 Kotlin·Java 소스일
 * 때만 읽는다. 그러지 않으면 고친 snapshot이 다른 파일의 내용을 출력에 섞을 수 있다.
 *
 * @param project realpath로 푼 project root다
 */
internal class SourceLines(private val project: Path) {
    private val files = mutableMapOf<String, List<String>>()

    /** 위치의 소스 한 줄이다. 읽을 수 없거나 그 줄이 없으면 null이다. */
    fun read(location: SourceLocation): String? =
        location.line?.let { line -> files.getOrPut(location.path) { lines(location.path) }.getOrNull(line - 1) }

    /** 미리보기는 선택 정보라 옮겼거나 읽을 수 없는 소스는 실패가 아니라 빈 목록이다. */
    private fun lines(path: String): List<String> = try {
        val real = project.resolve(path).toRealPath()
        if (real.startsWith(project) && real.fileName.toString().substringAfterLast('.') in EXTENSIONS)
            SnapshotFiles.readText(real.toString(), MAX_BYTES).lines() else emptyList()
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        // 경로 문법 오류, 일반 파일이 아님, 상한 초과다.
        emptyList()
    }

    private companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
        val EXTENSIONS = setOf("kt", "kts", "java")
    }
}
