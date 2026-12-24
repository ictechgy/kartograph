package dev.kartograph.index

import dev.kartograph.core.ProcessorCompilerInputs
import dev.kartograph.core.ProcessorOutput
import dev.kartograph.core.ProcessorOutputs
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class ProcessorOutputIndexerTest {
    @Test fun `real javac class bytes attach exact JVM declarations from directories and jars without graph edges`(@TempDir root: Path) {
        val classes = compile(root, "generated", "return 1;")
        val observed = observation(root, classes.resolve("fixture/Generated.class"))
        val jar = root.resolve("classes.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("fixture/Generated.class")); out.write(Files.readAllBytes(classes.resolve("fixture/Generated.class"))); out.closeEntry()
        }
        for (input in listOf(classes, jar)) {
            val indexed = ClassFileIndexer().indexWithObservations(listOf(input))
            val edges = indexed.graph.edges.toList()
            val result = ProcessorOutputIndexer.attribute(root, indexed, listOf(input), listOf(observed)).single()
            assertEquals(JvmNodeId.classId("fixture/Generated"), result.declarations.single().owner)
            assertTrue(result.declarations.single().symbols.any { it.value.contains("answer") })
            assertEquals(edges, indexed.graph.edges.toList())
            assertTrue(ProcessorOutputIndexer.limitations(listOf(result)).any { it.contains("source-to-class") })
            assertFailsWith<IllegalArgumentException> { ProcessorOutputIndexer.attribute(root, indexed, listOf(input), listOf(result)) }
        }
    }

    @Test fun `shadowed class and source-only receipts cannot attribute another class implementation`(@TempDir root: Path) {
        val generated = compile(root, "generated", "return 1;")
        val hand = compile(root, "handwritten", "return 2;")
        val observed = observation(root, generated.resolve("fixture/Generated.class"))
        val roots = listOf(hand, generated); val indexed = ClassFileIndexer().indexWithObservations(roots)
        val result = ProcessorOutputIndexer.attribute(root, indexed, roots, listOf(observed)).single()
        assertTrue(result.declarations.isEmpty())
        assertTrue(ProcessorOutputIndexer.limitations(listOf(result)).any { it.contains("unmapped-classes: 1") })
        val legacy = observed.copy(compilerInputs = null)
        assertEquals(listOf(legacy), ProcessorOutputIndexer.attribute(root, indexed, roots, listOf(legacy)))
        val other = compile(root, "outside", "return 3;", "Other")
        val outside = ClassFileIndexer().indexWithObservations(listOf(other))
        assertTrue(ProcessorOutputIndexer.attribute(root, outside, listOf(other), listOf(observed)).single().declarations.isEmpty())
        assertEquals(emptyList(), ProcessorOutputIndexer.limitations(emptyList()))
    }

    @Test fun `multi release attribution follows the entry the graph indexed`(@TempDir root: Path) {
        val base = compile(root, "base", "return 1;").resolve("fixture/Generated.class")
        val versioned = compile(root, "versioned", "return 2;").resolve("fixture/Generated.class")
        val observations = listOf(observation(root, base), observation(root, versioned))
        val cache = ClassIndexCache(root.resolve("cache"), "engine-a")

        // 선언이 있으면 버전 entry가, 없으면 기본 entry가 그래프의 구현이다. 다른 쪽 출력은 이름이 같아도 귀속하지 않는다.
        for ((multiRelease, attributed) in listOf(true to listOf(false, true), false to listOf(true, false))) {
            val jar = root.resolve("classes-$multiRelease.jar")
            JarOutputStream(Files.newOutputStream(jar)).use { out ->
                val manifest = "Manifest-Version: 1.0\r\n" + (if (multiRelease) "Multi-Release: true\r\n" else "") + "\r\n"
                for ((name, bytes) in listOf("META-INF/MANIFEST.MF" to manifest.toByteArray(), "fixture/Generated.class" to Files.readAllBytes(base),
                    "META-INF/versions/17/fixture/Generated.class" to Files.readAllBytes(versioned))) {
                    out.putNextEntry(JarEntry(name)); out.write(bytes); out.closeEntry()
                }
            }
            for (indexer in listOf(ClassFileIndexer(), ClassFileIndexer(cache), ClassFileIndexer(cache))) {
                val indexed = indexer.indexWithObservations(listOf(jar))
                val results = ProcessorOutputIndexer.attribute(root, indexed, listOf(jar), observations)
                assertEquals(attributed, results.map { it.declarations.isNotEmpty() }, "multi-release=$multiRelease")
                assertEquals(listOf(JvmNodeId.classId("fixture/Generated")), results.flatMap { it.declarations }.map { it.owner })
                assertTrue(ProcessorOutputIndexer.limitations(results).any { it.contains("unmapped-classes: 1") })
            }
        }
    }

    @Test fun `changed truncated and oversized class bytes do not produce guessed JVM origins`(@TempDir root: Path) {
        val classes = compile(root, "generated", "return 1;"); val file = classes.resolve("fixture/Generated.class")
        val observed = observation(root, file); val indexed = ClassFileIndexer().indexWithObservations(listOf(classes))
        Files.writeString(file, "invalid class")
        assertFailsWith<IllegalArgumentException> { ProcessorOutputIndexer.attribute(root, indexed, listOf(classes), listOf(observed)) }
        assertFailsWith<IllegalArgumentException> { ProcessorOutputIndexer.attribute(root, indexed, listOf(classes), listOf(observation(root, file))) }
        java.io.RandomAccessFile(file.toFile(), "rw").use { it.setLength(16L * 1024 * 1024 + 1) }
        assertFailsWith<IllegalArgumentException> { ProcessorOutputIndexer.attribute(root, indexed, listOf(classes), listOf(observed)) }
    }

    private fun compile(root: Path, directory: String, body: String, name: String = "Generated"): Path {
        val source = root.resolve("$directory-src/fixture/$name.java"); Files.createDirectories(source.parent)
        Files.writeString(source, "package fixture; public class $name { public int answer() { $body } }")
        val output = root.resolve(directory); Files.createDirectories(output)
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", output.toString(), source.toString()))
        return output
    }
    private fun observation(root: Path, file: Path) = ProcessorOutputs("fixture:main", "javac", "fixture.Processor", "a".repeat(64), "b".repeat(64),
        listOf(ProcessorOutput(root.relativize(file).invariantSeparatorsPathString, "class", "api", CompilerEvidenceIndexer.sourceHash(file))), "c".repeat(64),
        ProcessorCompilerInputs(":compileJava", emptyList(), "d".repeat(64), "e".repeat(64)))
}
