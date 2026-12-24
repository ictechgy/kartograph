package dev.kartograph.cli

import dev.kartograph.export.QuerySnapshot
import dev.kartograph.export.QuerySnapshotCodec
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * 저장 snapshot을 읽지 못한 원인이다. 문구는 원인과 고칠 방향만 담은 고정 영어이며 경로·입력 원문·하위 예외 문구를 싣지 않는다.
 */
internal sealed class SnapshotReadException(message: String) : IllegalArgumentException(message) {
    /** 파일이 없거나 일반 파일이 아니다. */
    class Missing : SnapshotReadException("the snapshot file does not exist or is not a regular file")

    /** 파일이 선택한 상한보다 크다. 절대 상한보다 크면 상한을 올리라고 권하지 않는다. */
    class TooLarge(observedBytes: Long, maximumBytes: Int) : SnapshotReadException(
        "the snapshot is ${mebibytes(observedBytes)} MiB, over the ${mebibytes(maximumBytes.toLong())} MiB limit; " +
            (if (mebibytes(observedBytes) <= QuerySnapshotCodec.MAX_MIB) "pass --snapshot-max-mib ${mebibytes(observedBytes)} or higher (up to ${QuerySnapshotCodec.MAX_MIB}), or " else "") +
            "recapture it with `kartograph snapshot --compact` or a narrower input scope",
    )

    /** UTF-8·JSON·문서 형식·버전·무결성 검사 중 하나를 통과하지 못했다. */
    class Malformed : SnapshotReadException("the file is not a valid kartograph query snapshot; recapture it with `kartograph snapshot`")

    /** 내용을 끝까지 읽지 못했다. 상위 디렉터리의 접근 거부처럼 파일이 있는지 확인하지 못한 경우도 여기다. */
    class Unreadable : SnapshotReadException("the snapshot file could not be read completely; check its permissions and that nothing is rewriting it")

    /**
     * 파일은 상한 안이지만 JVM 힙에 올리지 못했다. 읽기는 바이트 배열, 문자열, 파싱한 문서를 함께 들고 있어 파일 크기의 몇 배가 든다.
     * 시작 스크립트는 힙을 정하지 않으므로(JVM 기본값은 보통 물리 메모리의 1/4) 큰 snapshot은 `JAVA_OPTS`로 올려야 한다.
     */
    class InsufficientHeap : SnapshotReadException(
        "the snapshot did not fit in the JVM heap (reading needs several times the file size); raise the heap, for example " +
            "JAVA_OPTS=-Xmx4g, or recapture it with `kartograph snapshot --compact` or a narrower input scope",
    )

    private companion object {
        const val MIB = 1024L * 1024L

        /** 올림한 MiB다. 상한을 1바이트 넘긴 파일이 상한과 같은 크기로 보이지 않게 한다. */
        fun mebibytes(bytes: Long): Long = (bytes + MIB - 1) / MIB
    }
}

/** 도입 파일(baseline·suppress)이 상한보다 크다. 문구에 경로를 싣지 않는다. */
internal class AdoptionFileLimitException(label: String, maximumBytes: Int) :
    IllegalArgumentException("$label file exceeds the ${maximumBytes / (1024 * 1024)} MiB limit")

/** 저장 질의와 영향 점검에 같은 UTF-8·크기 제한을 적용한다. */
internal object SnapshotFiles {
    /** `--snapshot-max-mib` 값이 하나의 1..1024 정수가 아닐 때의 사용 오류 문구다. */
    const val LIMIT_USAGE: String = "--snapshot-max-mib must be one integer from 1 to ${QuerySnapshotCodec.MAX_MIB}"

    /**
     * 만든 snapshot이 상한을 넘었을 때의 고칠 방향이다. 이미 쓴 방법은 권하지 않는다.
     *
     * @param compact 이미 `--compact`로 만들었다
     * @param narrower 입력을 줄이는 방법이다. 다른 방법이 남아 있어 권하지 않으면 null이다
     */
    fun oversizeAdvice(limit: SnapshotFileLimit, compact: Boolean, narrower: String?): String {
        val raise = limit.maximumMiB < QuerySnapshotCodec.MAX_MIB
        val advice = listOfNotNull(
            "use --compact".takeUnless { compact },
            "increase --snapshot-max-mib up to ${QuerySnapshotCodec.MAX_MIB}".takeIf { raise },
            narrower,
        )
        val joined = if (advice.size < 3) advice.joinToString(" or ") else advice.dropLast(1).joinToString(", ") + ", or " + advice.last()
        return joined + if (raise) "; commands that read the snapshot need the same --snapshot-max-mib" else ""
    }

    fun limit(values: List<String>): SnapshotFileLimit? {
        if (values.size > 1) return null
        val maximumMiB = when {
            values.isEmpty() -> QuerySnapshotCodec.DEFAULT_MAX_MIB
            else -> values.single().toIntOrNull() ?: return null
        }
        val maximumBytes = try {
            QuerySnapshotCodec.maximumBytes(maximumMiB)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return SnapshotFileLimit(maximumMiB, maximumBytes)
    }

    /** @throws SnapshotReadException 읽지 못한 원인이다. 경로 문법 오류는 `InvalidPathException`으로 둔다 */
    fun read(path: String, maximumBytes: Int = QuerySnapshotCodec.MAX_BYTES): QuerySnapshot =
        heapBounded { parseSnapshot(readSnapshotBytes(path, maximumBytes), maximumBytes) }

    /**
     * snapshot을 읽고 푸는 [read]가 힙을 다 쓰면 원인과 고칠 방향을 담은 [SnapshotReadException.InsufficientHeap]으로 바꾼다. 그대로 두면
     * 상한 안의 큰 snapshot이 안내 없이 스택 트레이스로 끝난다. 실패한 읽기가 쥐고 있던 배열은 이 시점에 더 참조되지 않는다.
     */
    inline fun <T> heapBounded(read: () -> T): T = try {
        read()
    } catch (_: OutOfMemoryError) {
        throw SnapshotReadException.InsufficientHeap()
    }

    /** 파서가 소비하는 같은 bounded byte 배열의 identity다. live freshness를 검사하지 않는다. */
    data class Loaded(val snapshot: QuerySnapshot, val sha256: String)

    fun readWithIdentity(path: String, maximumBytes: Int = QuerySnapshotCodec.MAX_BYTES): Loaded = heapBounded {
        val bytes = readSnapshotBytes(path, maximumBytes)
        val snapshot = parseSnapshot(bytes, maximumBytes)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        Loaded(snapshot, hash)
    }

    fun readText(value: String, maximum: Int, followLinks: Boolean = true): String = decode(readBytes(value, maximum, followLinks))

    /**
     * 사용자가 고른 도입 파일(baseline·suppress)을 상한까지만 읽는다. process substitution 같은 비정규 파일도 받던 입력이라
     * 크기를 미리 묻지 않고 상한보다 1바이트 더 읽어 초과를 판정한다.
     *
     * @param label 오류 문구에 쓰는 파일 종류다. 경로는 싣지 않는다
     */
    fun readBounded(path: Path, label: String, maximumBytes: Int = QuerySnapshotCodec.MAX_BYTES): String {
        val bytes = Files.newInputStream(path).use { input -> input.readNBytes(maximumBytes + 1) }
        if (bytes.size > maximumBytes) throw AdoptionFileLimitException(label, maximumBytes)
        return decode(bytes)
    }

    private fun readSnapshotBytes(value: String, maximumBytes: Int): ByteArray {
        val path = Path.of(value)
        return try {
            // `isRegularFile`은 접근 거부와 부재를 모두 거짓으로 돌려주므로 속성을 직접 읽어 가른다.
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
            if (!attributes.isRegularFile) throw SnapshotReadException.Missing()
            val observed = attributes.size()
            if (observed > maximumBytes) throw SnapshotReadException.TooLarge(observed, maximumBytes)
            readBytes(value, maximumBytes, true)
        } catch (known: SnapshotReadException) {
            throw known
        } catch (_: NoSuchFileException) {
            throw SnapshotReadException.Missing()
        } catch (_: IOException) {
            throw SnapshotReadException.Unreadable()
        } catch (_: IllegalArgumentException) {
            // 크기를 확인한 뒤 파일이 바뀌었다.
            throw SnapshotReadException.Unreadable()
        }
    }

    private fun parseSnapshot(bytes: ByteArray, maximumBytes: Int): QuerySnapshot = try {
        QuerySnapshotCodec.parse(decode(bytes), maximumBytes)
    } catch (_: Exception) {
        // 하위 문구에는 문서 원문이 섞일 수 있어 싣지 않는다.
        throw SnapshotReadException.Malformed()
    }

    /**
     * 일반 파일을 [maximum]까지만 통째로 읽는다. [followLinks]가 거짓이면 종류와 크기 확인도 링크를 따라가지 않는다 — 확인은 링크의
     * 대상을 보고 열기만 링크를 거부하면, 같은 입력이 확인을 지난 뒤 다른 종류의 실패로 끝난다. 확인한 크기만큼 읽고 끝을 확인하므로
     * 그 사이 파일이 바뀌면 실패한다.
     */
    private fun readBytes(value: String, maximum: Int, followLinks: Boolean): ByteArray {
        require(maximum > 0)
        val path = Path.of(value)
        val links = if (followLinks) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
        // 없는 파일과 일반 파일이 아닌 것(링크 포함)은 예전 `isRegularFile` 확인처럼 같은 실패다.
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, *links)
        } catch (_: IOException) {
            null
        }
        require(attributes != null && attributes.isRegularFile)
        val observedSize = attributes.size()
        require(observedSize in 0..maximum.toLong())
        val bytes = ByteArray(observedSize.toInt())
        Files.newInputStream(path, *links).use { input ->
            require(input.readNBytes(bytes, 0, bytes.size) == bytes.size && input.read() == -1)
        }
        return bytes
    }

    private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
}

internal data class SnapshotFileLimit(val maximumMiB: Int, val maximumBytes: Int)
