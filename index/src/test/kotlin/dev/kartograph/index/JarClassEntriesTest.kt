package dev.kartograph.index

import dev.kartograph.core.CodeGraph
import dev.kartograph.core.NodeId
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.io.TempDir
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

    private fun CodeGraph.parents(name: String): Set<String> = nodes.getValue(NodeId("class:$name")).supertypes.toSet()

    private fun versionedJar(path: Path, multiRelease: Boolean): Path = path.also {
        JarOutputStream(Files.newOutputStream(path)).use { out ->
            val manifest = "Manifest-Version: 1.0\r\n" + (if (multiRelease) "Multi-Release: true\r\n" else "") + "\r\n"
            (listOf("META-INF/MANIFEST.MF" to manifest.toByteArray()) + ENTRIES).forEach { (name, bytes) ->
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

        fun type(name: String, parent: String?): ByteArray = ClassWriter(0).apply {
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, parent, null)
            visitEnd()
        }.toByteArray()
    }
}
