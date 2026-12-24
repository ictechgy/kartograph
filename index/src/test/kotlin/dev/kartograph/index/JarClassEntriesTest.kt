package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.NodeId
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/** class root와 참조 스캔이 dependency hierarchy와 같은 multi-release entry를 제한 안에서 읽는지 고정한다. */
class JarClassEntriesTest {
    @Test
    fun `class roots select the multi release entries of the target JDK`(@TempDir root: Path) {
        val jar = versionedJar(root.resolve("app.jar"), multiRelease = true)

        listOf(11 to "demo/Base", 17 to "demo/Seventeen", 21 to "demo/TwentyOne").forEach { (feature, parent) ->
            val sdk = sdk(root, feature)
            val graph = ClassFileIndexer(targetJdkHome = sdk).index(listOf(jar))
            assertEquals(setOf(parent), graph.parents("demo/Versioned"), "Java $feature")
            assertEquals(feature >= 21, NodeId("class:demo/Only") in graph.nodes, "Java $feature")
            // 같은 JAR를 dependency로 읽을 때와 같은 버전을 골라야 본문과 상속 관계가 어긋나지 않는다.
            assertEquals(setOf(parent), ClassHierarchyIndexer(targetJdkHome = sdk).index(listOf(jar)).directSupertypesOf("demo/Versioned"))
        }
        val host = if (Runtime.version().feature() >= 21) "demo/TwentyOne" else "demo/Seventeen"
        assertEquals(setOf(host), ClassFileIndexer().index(listOf(jar)).parents("demo/Versioned"))
    }

    @Test
    fun `reference scan follows the selected multi release entry`(@TempDir root: Path) {
        val jar = versionedJar(root.resolve("app.jar"), multiRelease = true)

        assertEquals(setOf("demo/Base"), ExternalReferenceScanner(javaFeature = 11).scan(listOf(jar)))
        assertEquals(setOf("demo/Seventeen"), ExternalReferenceScanner(javaFeature = 17).scan(listOf(jar)))
        assertEquals(setOf("demo/OnlyBase", "demo/TwentyOne"), ExternalReferenceScanner(javaFeature = 21).scan(listOf(jar)))
    }

    @Test
    fun `versioned paths are resources without the manifest declaration`(@TempDir root: Path) {
        val jar = versionedJar(root.resolve("app.jar"), multiRelease = false)
        val directory = Files.createDirectories(root.resolve("classes"))
        ENTRIES.forEach { (name, bytes) -> Files.write(Files.createDirectories(directory.resolve(name).parent).resolve(name.substringAfterLast('/')), bytes) }

        listOf(jar, directory).forEach { input ->
            val graph = ClassFileIndexer().index(listOf(input))
            assertEquals(setOf("demo/Base"), graph.parents("demo/Versioned"))
            assertFalse(NodeId("class:demo/Only") in graph.nodes)
            assertEquals(setOf("demo/Base"), ExternalReferenceScanner(javaFeature = 21).scan(listOf(input)))
        }
    }

    @Test
    fun `unreadable target release is reported for multi release roots`(@TempDir root: Path) {
        val jar = versionedJar(root.resolve("app.jar"), multiRelease = true)
        val sdk = sdk(root, 17).also { it.resolve("release").writeText("JAVA_VERSION=\"unknown\"\n") }

        val error = assertFailsWith<ClassHierarchyIndexingException> { ClassFileIndexer(targetJdkHome = sdk).index(listOf(jar)) }

        assertEquals("target JDK release metadata is invalid", error.message)
    }

    @Test
    fun `class entry that expands beyond the limit is refused`(@TempDir root: Path) {
        val jar = root.resolve("bomb.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("demo/Bomb.class"))
            out.write(type("demo/Bomb", "demo/Base"))
            val zeros = ByteArray(1024 * 1024)
            repeat(33) { out.write(zeros) }
            out.closeEntry()
        }
        assertFalse(Files.size(jar) > 1024 * 1024)

        listOf({ ClassFileIndexer().index(listOf(jar)) }, { ExternalReferenceScanner().scan(listOf(jar)) }).forEach { read ->
            val error = assertFailsWith<ClassIndexingException> { read() }
            assertEquals("class JAR entry exceeds the 32 MiB limit", error.message)
            assertFalse(error.stackTraceToString().contains(root.toString()))
        }
        // 손상된 class는 그대로 손상으로 알린다.
        val broken = root.resolve("broken.jar")
        JarOutputStream(Files.newOutputStream(broken)).use { it.putNextEntry(JarEntry("demo/Broken.class")); it.write(byteArrayOf(1, 2, 3)); it.closeEntry() }
        assertContains(assertFailsWith<ClassIndexingException> { ClassFileIndexer().index(listOf(broken)) }.message.orEmpty(), "invalid class file in class JAR")
    }

    @Test
    fun `only the version directories the JVM looks up are selected`(@TempDir root: Path) {
        // JVM은 `META-INF/versions/` 뒤에 정규 십진 표기를 붙여 찾는다. 숫자로 읽을 수 있어도 표기가 다르면 자원이다.
        val expected = mapOf("9" to "demo/Other", "017" to "demo/Base", "09" to "demo/Base", "+17" to "demo/Base", "１７" to "demo/Base")
        for ((directory, parent) in expected) {
            val versioned = "META-INF/versions/$directory/demo/Versioned.class"
            val jar = versionedJar(root.resolve("app.jar"), multiRelease = true,
                listOf("demo/Versioned.class" to type("demo/Versioned", "demo/Base"), versioned to type("demo/Versioned", "demo/Other")))
            JarFile(jar.toFile(), false, ZipFile.OPEN_READ, Runtime.version()).use { archive ->
                val chosen = if (parent == "demo/Base") "demo/Versioned.class" else versioned
                assertEquals(chosen, archive.getJarEntry("demo/Versioned.class").realName, "JVM selection for $directory")
            }

            assertEquals(setOf(parent), ClassFileIndexer().index(listOf(jar)).parents("demo/Versioned"), directory)
            assertEquals(setOf(parent), ExternalReferenceScanner().scan(listOf(jar)), directory)
            assertEquals(setOf(parent), ClassHierarchyIndexer().index(listOf(jar)).directSupertypesOf("demo/Versioned"), directory)
        }
    }

    @Test
    fun `dependency headers share the expanded entry limit with and without a cache`(@TempDir root: Path) {
        val limit = 32 * 1024 * 1024
        val accepted = singleEntryJar(root.resolve("limit.jar"), padded("demo/Large", "demo/Base", limit))
        val refused = singleEntryJar(root.resolve("over.jar"), padded("demo/Large", "demo/Base", limit + 1))
        assertFalse(Files.size(refused) > 1024 * 1024)
        val cache = ClassIndexCache(root.resolve("cache"), "engine-a")
        // 캐시 없음, 처음 채우는 캐시, 채운 캐시, 스냅샷 한도를 넘어 파일을 바로 읽는 캐시 경로다.
        val readers = listOf("uncached" to { ClassHierarchyIndexer() }, "cold" to { ClassHierarchyIndexer(cache) },
            "warm" to { ClassHierarchyIndexer(cache) }, "live" to { ClassHierarchyIndexer(cache, maximumSnapshotBytes = 1) })

        for ((label, reader) in readers) {
            assertEquals(setOf("demo/Base"), reader().index(listOf(accepted)).directSupertypesOf("demo/Large"), label)
            val error = assertFailsWith<ClassHierarchyIndexingException>(label) { reader().index(listOf(refused)) }
            assertEquals("classpath class JAR entry exceeds the 32 MiB limit", error.message, label)
            assertFalse(error.stackTraceToString().contains(root.toString()), label)
        }

        // class root로 함께 준 dependency도, class root 자체도 같은 경계를 쓴다.
        val app = singleEntryJar(root.resolve("app.jar"), type("demo/App", "demo/Large"))
        assertEquals("classpath class JAR entry exceeds the 32 MiB limit",
            assertFailsWith<ClassHierarchyIndexingException> { ClassFileIndexer(cache).indexWithObservations(listOf(app), listOf(refused)) }.message)
        assertEquals(setOf("demo/Base"), ClassFileIndexer().index(listOf(accepted)).parents("demo/Large"))
        assertFailsWith<ClassIndexingException> { ClassFileIndexer().index(listOf(refused)) }
    }

    private fun CodeGraph.parents(name: String): Set<String> = nodes.getValue(NodeId("class:$name")).supertypes.toSet()

    private fun singleEntryJar(path: Path, bytes: ByteArray): Path =
        versionedJar(path, multiRelease = false, listOf(ClassReader(bytes).className + ".class" to bytes))

    private fun versionedJar(path: Path, multiRelease: Boolean, entries: List<Pair<String, ByteArray>> = ENTRIES): Path = path.also {
        JarOutputStream(Files.newOutputStream(path)).use { out ->
            val manifest = "Manifest-Version: 1.0\r\n" + (if (multiRelease) "Multi-Release: true\r\n" else "") + "\r\n"
            (listOf("META-INF/MANIFEST.MF" to manifest.toByteArray()) + entries).forEach { (name, bytes) ->
                out.putNextEntry(JarEntry(name)); out.write(bytes); out.closeEntry()
            }
        }
    }

    /** `java.base` header 하나만 가진 합성 SDK다. */
    private fun sdk(root: Path, feature: Int): Path = root.resolve("jdk-$feature").also { home ->
        Files.createDirectories(home.resolve("jmods"))
        home.resolve("release").writeText("JAVA_VERSION=\"$feature\"\n")
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { it.putNextEntry(ZipEntry("classes/java/lang/Object.class")); it.write(type("java/lang/Object", null)); it.closeEntry() }
        Files.write(home.resolve("jmods/java.base.jmod"), byteArrayOf(0x4a, 0x4d, 1, 0) + archive.toByteArray())
    }

    private companion object {
        val ENTRIES = listOf(
            "demo/Versioned.class" to type("demo/Versioned", "demo/Base"),
            "META-INF/versions/17/demo/Versioned.class" to type("demo/Versioned", "demo/Seventeen"),
            "META-INF/versions/21/demo/Versioned.class" to type("demo/Versioned", "demo/TwentyOne"),
            "META-INF/versions/21/demo/Only.class" to type("demo/Only", "demo/OnlyBase"),
            "META-INF/versions/next/demo/Versioned.class" to type("demo/Versioned", "demo/Unknown"),
        )

        fun type(name: String, parent: String?): ByteArray = header(name, parent).toByteArray()

        /** 알 수 없는 class attribute를 채워 정확히 [size] 바이트인 유효한 class를 만든다. */
        fun padded(name: String, parent: String, size: Int): ByteArray {
            val writer = header(name, parent)
            val attributeName = writer.newUTF8("Padding")
            val plain = writer.toByteArray()
            // class 파일은 attribute 개수(u2)로 끝난다. 그 자리에 이름(u2)·길이(u4)·내용으로 된 attribute 하나를 잇는다.
            val content = size - plain.size - 6
            return ByteBuffer.allocate(size).put(plain, 0, plain.size - 2).putShort(1).putShort(attributeName.toShort()).putInt(content).array()
        }

        private fun header(name: String, parent: String?): ClassWriter = ClassWriter(0).apply {
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, parent, null)
            visitEnd()
        }
    }
}
