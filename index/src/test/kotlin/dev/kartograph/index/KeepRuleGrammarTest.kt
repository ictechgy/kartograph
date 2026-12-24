package dev.kartograph.index

import dev.kartograph.analysis.KeepRuleRetention
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.KeepRule
import dev.kartograph.core.SnapshotProvenance
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** 실제 규칙 문법이 javac class의 어떤 선언을 보존하는지 scanner부터 매칭까지 이어 확인한다. */
class KeepRuleGrammarTest {
    @Test
    fun `a wildcard on one side keeps the constraint of the other side`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Target {
                public void load() {}
                public void load(int id) {}
                public String load(int id, String name) { return name; }
                public String[] load(long id) { return null; }
            }
        """)

        assertEquals(setOf("()V", "(I)V"), kept(root, graph, "void load(...);"))
        assertEquals(setOf("(I)V"), kept(root, graph, "*** load(int);"))
        assertEquals(setOf("(ILjava/lang/String;)Ljava/lang/String;"), kept(root, graph, "java.lang.String load(...);"))
        assertEquals(setOf("(J)[Ljava/lang/String;"), kept(root, graph, "java.lang.String[] load(...);"))
        assertEquals(setOf("()V"), kept(root, graph, "*** load();"))
        assertEquals(4, kept(root, graph, "*** load(...);").size)
        // 나머지 쪽도 옮길 수 없는 타입 wildcard면 이미 받던 규칙을 거부하지 않고 넓게 보존한다.
        assertEquals(4, kept(root, graph, "java.lang.* load(...);").size)
        assertEquals(4, kept(root, graph, "*** load(***);").size)
    }

    @Test
    fun `member visibility qualifiers exclude members of another visibility`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Target {
                public void load() {}
                protected void load(int id) {}
                private void load(long id) {}
                void load(String id) {}
            }
        """)

        assertEquals(setOf("()V"), kept(root, graph, "public void load(...);"))
        assertEquals(setOf("(J)V"), kept(root, graph, "private *** load(...);"))
        assertEquals(setOf("()V", "(I)V", "(Ljava/lang/String;)V"), kept(root, graph, "!private void load(...);"))
        // 서로 다른 visibility는 ProGuard처럼 하나만 맞으면 된다.
        assertEquals(setOf("()V", "(I)V"), kept(root, graph, "public protected void load(...);"))
    }

    @Test
    fun `external rule files with the same name keep separate locations`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val graph = compile(root, "public class Target {}")
        val files = listOf("first", "second", "third").map { library ->
            root.resolve("$library/proguard.txt").also { it.parent.createDirectories() }
        }
        files[0].writeText("-keep class Target\n")
        files[1].writeText("-keep class Missing\n")
        files[2].writeText("-keep class AlsoMissing\n")

        val rules = KeepRuleScanner(project).scan(files)

        assertEquals(listOf("external/proguard.txt", "external-2/proguard.txt", "external-3/proguard.txt"), rules.map { it.location.path })
        // 첫 파일 1행의 일치가 다른 파일 1행의 미일치를 숨기지 않는다.
        assertEquals(listOf("Missing", "AlsoMissing"),
            KeepRuleRetention.unmatched(rules, KeepRuleRetention.find(graph, rules)).map { it.classNamePattern })
        // 같은 입력을 다시 읽으면 같은 경로를 쓴다.
        val scanner = KeepRuleScanner(project)
        assertEquals(scanner.scan(files), scanner.scan(files))
    }

    @Test
    fun `external rule locations never take the path of a project file`(@TempDir root: Path) {
        val project = root.resolve("project").createDirectories()
        val local = project.resolve("external/proguard.txt").also { it.parent.createDirectories() }
        local.writeText("-keep class Local\n")
        val external = root.resolve("library/proguard.txt").also { it.parent.createDirectories() }
        external.writeText("-keep class Library\n")

        val rules = KeepRuleScanner(project).scan(listOf(external, local))

        assertEquals(mapOf("Library" to "external-2/proguard.txt", "Local" to "external/proguard.txt"),
            rules.associate { it.classNamePattern to it.location.path })
    }

    @Test
    fun `conditional rules keep their target as if the condition held`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Target { void load() {} void other() {} }
            class Condition { }
            class Unrelated { }
        """)
        val layouts = listOf(
            "-if class Condition\n-keep class Target { void load(); }",
            "-if class Condition { *; } -keep class Target { void load(); }",
            "-if class Condition {\n  @Marker <methods>;\n}\n# 조건과 규칙 사이의 주석\n-keep,allowobfuscation class Target\n{\n  void load();\n}",
            "-if\nclass Condition\n-keepclasseswithmembers class Target {\n  void load();\n}",
        )
        for (layout in layouts) {
            val rules = scan(root, layout)
            assertEquals(setOf("class:Target", "method:Target#load()V"), retained(graph, rules), layout)
        }
        assertEquals(listOf(3), scan(root, "\n-if class Condition\n-keep class Target").map { it.location.line })
        // 도달성에 쓰지 않는 규칙과 축소를 허용한 규칙은 조건이 붙어도 root가 아니다.
        assertEquals(emptyList(), scan(root, "-if class Condition\n-keepclassmembers class Target { void load(); }"))
        assertEquals(emptyList(), scan(root, "-if class Condition\n-keep,allowshrinking class Target"))
    }

    @Test
    fun `back references widen instead of dropping the conditional rule`(@TempDir root: Path) {
        val graph = compile(root, """
            public class Model { }
            class ModelAdapter { ModelAdapter(Model m) {} Model read(Model m) { return m; } void write(int v) {} }
            class Other { }
        """)

        assertEquals(setOf("class:ModelAdapter", "method:ModelAdapter#<init>(LModel;)V"),
            retained(graph, scan(root, "-if class *\n-keep class <1>Adapter {\n  <init>(<1>);\n}")))
        assertEquals(setOf("class:ModelAdapter", "method:ModelAdapter#read(LModel;)LModel;"),
            retained(graph, scan(root, "-if class * -keep class <1>Adapter { <1> read(...); }")))
        assertEquals(setOf("class:Model", "class:ModelAdapter", "class:Other"), retained(graph, scan(root, "-if class *\n-keep class <1>")))
        // 조건이 없는 규칙의 역참조는 여전히 문법 오류다.
        assertFailsWith<KeepRuleScanningException> { scan(root, "-if class *\n-keep class <1>\n-keep class <1>Adapter") }
    }

    @Test
    fun `lenient mode reports a broken condition and keeps reading later rules`(@TempDir root: Path) {
        val file = root.resolve("keep.pro")
        file.writeText("-if class Condition {\n  *;\n}\n-dontwarn sample.**\n-keep class Target\n")
        val scanner = KeepRuleScanner(root, lenient = true)

        val rules = scanner.scan(listOf(file))

        assertEquals(listOf("-if must be followed by a -keep rule at keep.pro:1"), scanner.diagnostics)
        assertEquals(listOf("-if class Condition {", "-keep class Target"), rules.map { it.rawSpecification })
        assertEquals(listOf(true, false), rules.map { it.unresolved })
    }

    @Test
    fun `comma separated class names keep every listed class`(@TempDir root: Path) {
        val graph = compile(root, "public class First { int id; } class Second { int id; } class Third { int id; }")
        for (names in listOf("First,Second", "First, Second", "First , Second", "First ,Second")) {
            assertEquals(setOf("class:First", "class:Second", "field:First#id:I", "field:Second#id:I"),
                retained(graph, scan(root, "-keep class $names { int id; }")), names)
        }
        assertEquals(setOf("class:First", "class:Third"), retained(graph, scan(root, "-keep class First, Thi*")))
        // 부정 이름과 다음 줄로 이어지는 목록은 일부만 읽지 않고 실패한다.
        for (names in listOf("First,", "First,,Second", "!First,Second", ",First")) {
            assertFailsWith<KeepRuleScanningException>(names) { scan(root, "-keep class $names") }
        }
    }

    @Test
    fun `class name list continued by a leading comma is never applied in part`(@TempDir root: Path) {
        val graph = compile(root, "public class First { int id; } class Second { int id; } class Third { }")
        val layouts = listOf(
            "-keep class First\n, Second",
            "-keep class First # 첫 이름\n\n  # 쉼표 앞의 주석\n  , Second { int id; }",
            "-keep class First\n, Second {\n  int id;\n}",
            "-keepclasseswithmembers class First\n, Second { int id; }",
            "-keep,allowobfuscation class First,Third\n,Second",
            "-if class Third\n-keep class First\n,Second",
        )
        for (layout in layouts) {
            val rules = layout + "\n-keep class Third\n"
            val line = if (layout.startsWith("-if")) 2 else 1
            // 앞부분만 확정하면 Second가 미도달로 확정 보고된다. strict는 실패하고 lenient는 규칙 전체를 미확정으로 남긴다.
            assertEquals("class name list must be on one line at keep.pro:$line",
                assertFailsWith<KeepRuleScanningException>(layout) { scan(root, rules) }.message)
            val scanner = KeepRuleScanner(root, lenient = true)
            val kept = scanner.scan(listOf(root.resolve("keep.pro").also { it.writeText(rules) }))
            assertEquals(listOf("class name list must be on one line at keep.pro:$line"), scanner.diagnostics, layout)
            assertEquals(listOf(true, false), kept.map { it.unresolved }, layout)
            assertEquals("Third", kept.last().classNamePattern)
            assertTrue(KeepRuleRetention.find(graph, kept).any { it.nodeId.value == "class:Second" }, layout)
        }
        // member 보존 모드도 같은 선언을 나눠 읽지 않는다.
        root.resolve("keep.pro").writeText("-keepclassmembers class First\n, Second { int id; }")
        assertFailsWith<KeepRuleScanningException> { KeepRuleScanner(root, retainClassMembers = true).scan(listOf(root.resolve("keep.pro"))) }
        // root를 만들지 않는 규칙은 어떻게 이어져도 보존 결과가 같다.
        assertEquals(emptyList(), scan(root, "-keep,allowshrinking class First\n-dontwarn sample.**"))
    }

    @Test
    fun `condition without a class does not turn its rule into an unconditional one`(@TempDir root: Path) {
        val layouts = listOf(
            "-if\n-keep class Target",
            "-if -keep class Target",
            "-if # 조건이 빠졌다\n\n-keep class Target {\n  void load();\n}",
            "-if public\n-keep class Target { void load(); }",
            "-if { *; }\n-keep class Target",
        )
        for (layout in layouts) {
            val rules = layout + "\n-keep class Later\n"
            assertContains(assertFailsWith<KeepRuleScanningException>(layout) { scan(root, rules) }.message.orEmpty(), "at keep.pro:1")
            val scanner = KeepRuleScanner(root, lenient = true)
            val kept = scanner.scan(listOf(root.resolve("keep.pro").also { it.writeText(rules) }))
            assertEquals(1, scanner.diagnostics.size, layout)
            assertEquals(listOf(true, false), kept.map { it.unresolved }, layout)
            assertEquals("Later", kept.last().classNamePattern, layout)
        }
        // class를 적은 조건은 여러 줄이어도 계속 받는다.
        for (condition in listOf("-if\npublic class Condition\n", "-if @Marker class *\n", "-if !public @interface Condition { *; } ", "-if enum Condition ")) {
            assertEquals(listOf("Target"), scan(root, "$condition-keep class Target").map { it.classNamePattern }, condition)
        }
    }

    @Test
    fun `members on the opening line are kept with the following lines`(@TempDir root: Path) {
        val graph = compile(root, "public class Target { void load() {} void open() {} void close() {} }")

        assertEquals(setOf("class:Target", "method:Target#load()V", "method:Target#open()V"),
            retained(graph, scan(root, "-keep class Target { void load();\n  void open();\n}")))
        assertEquals(setOf("class:Target", "method:Target#load()V", "method:Target#open()V"),
            retained(graph, scan(root, "-keepclasseswithmembers class Target\n{ void load();\n  void open();\n}")))
        assertFailsWith<KeepRuleScanningException> { scan(root, "-keep class Target { nonsense;\n  void open();\n}") }
    }

    @Test
    fun `rescan inside verified capture applies the fingerprinted rules`(@TempDir root: Path) {
        val file = root.resolve("keep.pro")
        file.writeText("-keep class Before\n")
        val scanner = KeepRuleScanner(root)
        assertEquals(listOf("Before"), scanner.scan(listOf(file)).map { it.classNamePattern })
        val inputs = scanner.inputFiles
        // 입력을 찾은 뒤 첫 지문을 뜨기 전에 규칙이 바뀐 경우다. 전후 지문은 같으므로 지문만으로는 드러나지 않는다.
        file.writeText("-keep class After\n")

        val applied = ContentFingerprint.withVerifiedCapture(
            capture = { SnapshotProvenance(inputs.map { ContentFingerprint.capture(root, it, "keepRules", "keepRules") }, emptyList()) },
        ) { _, _ -> scanner.rescan(listOf(file)) }

        assertEquals(listOf("After"), applied.map { it.classNamePattern })
    }

    @Test
    fun `rescan refuses includes that were not fingerprinted`(@TempDir root: Path) {
        val file = root.resolve("keep.pro")
        file.writeText("-keep class Before\n")
        root.resolve("extra.pro").writeText("-keep class Extra\n")
        val scanner = KeepRuleScanner(root)
        scanner.scan(listOf(file))
        file.writeText("-include extra.pro\n")

        val error = assertFailsWith<KeepRuleScanningException> { scanner.rescan(listOf(file)) }

        assertContains(error.message.orEmpty(), "keep rule includes changed during verified capture")
        assertFalse(error.message.orEmpty().contains(root.toString()))
        assertTrue(scanner.inputFiles.isNotEmpty())
    }

    /** `Target.load` 가운데 [member] 규칙이 보존한 descriptor다. */
    private fun kept(root: Path, graph: CodeGraph, member: String): Set<String> =
        retained(graph, scan(root, "-keep class Target { $member }")).filter { "#load" in it }.mapTo(mutableSetOf()) { it.substringAfter("#load") }

    private fun retained(graph: CodeGraph, rules: List<KeepRule>): Set<String> =
        KeepRuleRetention.find(graph, rules).mapTo(mutableSetOf()) { it.nodeId.value }

    private fun scan(root: Path, text: String): List<KeepRule> {
        val file = root.resolve("keep.pro").also { it.writeText(text) }
        return KeepRuleScanner(root).scan(listOf(file))
    }

    private fun compile(root: Path, source: String): CodeGraph {
        val file = root.resolve(requireNotNull(Regex("public class (\\w+)").find(source)).groupValues[1] + ".java")
        file.writeText(source)
        val classes = Files.createDirectories(root.resolve("classes"))
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(), file.toString()))
        return ClassFileIndexer().index(listOf(classes))
    }
}
