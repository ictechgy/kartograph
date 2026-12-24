package dev.kartograph.index

import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile

private const val MULTI_RELEASE_PREFIX = "META-INF/versions/"
private const val MAX_CLASS_ENTRY_MIB = 32

/** manifest가 `Multi-Release: true`를 선언한 JAR인지다. */
internal val JarFile.declaresMultiRelease: Boolean
    get() = manifest?.mainAttributes?.getValue("Multi-Release")?.equals("true", ignoreCase = true) == true

/**
 * [javaFeature] 런타임이 이 JAR에서 읽을 class entry를 이름마다 하나씩, 이름순으로 고른다.
 *
 * multi-release JAR는 [javaFeature]를 넘지 않는 가장 높은 버전의 entry를 쓴다. 그 선언이 없는 JAR의 `META-INF/versions/`는 class가
 * 아니라 자원이다. class root·참조 스캔·dependency 상속 header가 이 선택을 공유해야 그래프의 본문과 hierarchy가 같은 버전을 본다.
 *
 * @param javaFeature 분석 대상 Java 버전이다. 답에 영향을 주는 multi-release JAR에서만 묻는다
 */
internal fun JarFile.classEntries(javaFeature: () -> Int): List<JarEntry> {
    val feature = if (declaresMultiRelease) javaFeature() else null
    return entries().asSequence()
        .mapNotNull { entry -> classCandidate(entry, feature) }
        .groupBy(ClassCandidate::logicalName)
        .toSortedMap()
        .values
        .map { candidates -> candidates.maxBy(ClassCandidate::version).entry }
}

private data class ClassCandidate(val logicalName: String, val version: Int, val entry: JarEntry)

private fun classCandidate(entry: JarEntry, javaFeature: Int?): ClassCandidate? {
    val name = entry.name
    if (entry.isDirectory || !name.endsWith(".class")) return null
    if (!name.startsWith(MULTI_RELEASE_PREFIX)) return ClassCandidate(name, 0, entry)
    if (javaFeature == null) return null
    val versionAndName = name.removePrefix(MULTI_RELEASE_PREFIX)
    val version = versionNumber(versionAndName.substringBefore('/'))?.takeIf { it in 9..javaFeature } ?: return null
    val logicalName = versionAndName.substringAfter('/', missingDelimiterValue = "")
    return logicalName.takeIf(String::isNotEmpty)?.let { ClassCandidate(it, version, entry) }
}

/** JVM은 `META-INF/versions/17/`처럼 정규 십진 표기로만 entry를 찾는다. `017`·`+17`은 숫자로 읽혀도 버전 디렉터리가 아니다. */
private fun versionNumber(directory: String): Int? = directory.toIntOrNull()?.takeIf { it.toString() == directory }

/** 디렉터리 [root] 아래 [file]이 JVM이 class로 읽지 않는 버전 디렉터리 안에 있는지다. multi-release 선택은 JAR에만 있다. */
internal fun isVersionedDirectoryClass(root: Path, file: Path): Boolean = root.relativize(file).startsWith(MULTI_RELEASE_PREFIX)

/**
 * [entry]의 class 바이트를 제한 안에서 읽는다. 선언한 크기는 믿지 않고 실제로 풀린 바이트를 세어, 작은 JAR가 큰 class로
 * 부풀어 메모리를 소진하지 못하게 한다.
 *
 * @throws ClassIndexingException 풀린 class가 제한을 넘을 때
 */
internal fun JarFile.readClassEntry(entry: JarEntry): ByteArray {
    val maximum = MAX_CLASS_ENTRY_MIB * 1024 * 1024
    val bytes = getInputStream(entry).use { it.readNBytes(maximum + 1) }
    if (bytes.size > maximum) throw ClassIndexingException("class JAR entry exceeds the $MAX_CLASS_ENTRY_MIB MiB limit")
    return bytes
}
