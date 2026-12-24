package dev.kartograph.index

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 문자열 템플릿 안의 따옴표·중괄호가 바깥 문자열을 끝내지 않는지 고정한다. */
class StringTemplateMaskingTest {
    @Test
    fun `nested string in a template does not end the outer string`() {
        assertMasked("""val a = "§{list.joinToString(", ")}"; val after = 1""", """val a = "#"; val after = 1""")
        assertMasked("""val a = "x §{f("class Fake { }")} y"; class Real""", """val a = "#"; class Real""")
    }

    @Test
    fun `odd quotes inside a template do not flip the rest of the file`() {
        // 안쪽 이스케이프·작은따옴표를 바깥 문자열의 것으로 세면 따옴표 수가 홀수가 되어 뒤 선언이 모두 가려진다.
        assertMasked("""val a = "§{x.replace("\"", "")}"; fun after() {}""", """val a = "#"; fun after() {}""")
        assertMasked("""val a = "§{map["it's"]}"; fun after() {}""", """val a = "#"; fun after() {}""")
        assertMasked("""val a = "§{x.trim('"')}§{y.trim('\'')}§{'\u0022'}"; fun after() {}""", """val a = "#"; fun after() {}""")
    }

    @Test
    fun `braces nested templates and names are balanced inside a template`() {
        assertMasked("""val a = "§{list.map { "<§{it.name.ifEmpty { "}" }}>" }}!"; val after = 1""", """val a = "#"; val after = 1""")
        assertMasked("""val a = "§{`a "b" }`}"; val after = 1""", """val a = "#"; val after = 1""")
        assertMasked("""val a = "§{x /* " } */}"; val after = 1""", """val a = "#"; val after = 1""")
        assertMasked("val a = \"§{f( // \" }\n 1)}\"; val after = 1", "val a = \"#\n    \"; val after = 1")
        assertMasked("""val a = "\§{"; val after = 1""", """val a = "#"; val after = 1""")
    }

    @Test
    fun `raw strings and their templates keep line breaks`() {
        val raw = "\"\"\""
        assertMasked("val a = ${raw}x §{f(\"$\", ${raw}n\"}$raw)}\ny$raw; val after = 1", "val a =    #\n    ; val after = 1")
        assertMasked("val a = \"§{${raw}it's }$raw}\"; val after = 1", "val a = \"#\"; val after = 1")
    }

    @Test
    fun `comment removal shares the template boundary`() {
        val source = """val a = "§{x.replace("\"", "//")}" // don't""".kotlin()
        assertEquals(source.substringBefore(" // don't").padEnd(source.length), stripComments(source))
        val url = "val a = \"§{base(\"http://host\")}/§{\"/*\"}\"\nval after = 1".kotlin()
        assertEquals(url, stripComments(url))
    }

    @Test
    fun `unclosed template falls back to plain string text`() {
        assertMasked("""val a = "§{open"; val b = "§{x}" """, """val a = "#"; val b = "#" """)
        // 닫히지 않는 여는 표시가 많아도 남은 원문을 표시마다 다시 읽지 않는다.
        val hostile = "\"\${\"".repeat(200_000)
        assertEquals(hostile.length, maskStringContents(hostile).length)
        assertEquals(hostile, stripComments(hostile))
        val deep = "\"" + "\${\"".repeat(200_000)
        assertEquals(deep.length, maskStringContents(deep).length)
    }

    @Test
    fun `kotlin block comments nest and java or groovy ones do not`() {
        val source = "/* outer /* inner */ fake() */ real()"
        assertMasked(source, "# real()")
        assertMasked("/* a /* b /* c */ */ x() */ y() /**/ z()", "# y() # z()")
        assertMasked("/** 문서 /* 예 */ fake()\n still */ real()", "#\n# real()")
        assertMasked("""val a = "§{x /* { /* " */ } */}"; val after = 1""", """val a = "#"; val after = 1""")
        // 문자열 안의 여는 표시는 주석이 아니고, 닫히지 않은 주석은 파일 끝까지다.
        assertMasked("""val a = "/*"; real() /* open /* inner */ fake()""", """val a = "#"; real() #""")
        for (first in listOf(stripComments(source, templates = false), stripComments(source, kotlin = false))) {
            assertEquals("fake() */ real()", first.trimStart())
            assertEquals(source.length, first.length)
        }
        // 여는 표시만 많은 입력도 한 번만 읽는다.
        val hostile = "/*".repeat(200_000)
        assertEquals(hostile.length, stripComments(hostile).length)
    }

    @Test
    fun `java strings have no templates`() {
        val source = """String a = "§{" + KEY + "}"; int after;""".kotlin()
        assertEquals("""String a = "  " + KEY + " "; int after;""", maskStringContents(source, templates = false))
        assertEquals(source, stripComments(source, templates = false))
    }

    @Test
    fun `escaped delimiter does not close a java text block or a groovy string`() {
        val source = """
            String doc = §Q
              escaped \§Q
              description: "a\
              b" \\§Q; int after = 1; // done
            String next = "§{";
            """.trimIndent().replace("§Q", "\"\"\"").kotlin()
        for (templates in listOf(false, true)) {
            val input = if (templates) source.replace("\${", "{") else source
            val code = stripComments(input, templates, kotlin = false)
            assertEquals(input.replace("// done", "       "), code)
            val masked = maskStringContents(code, templates, kotlin = false)
            assertEquals(listOf("String doc =", "", "", " ".repeat(10) + "; int after = 1;"), masked.lines().take(4).map(String::trimEnd))
            assertTrue(masked.lines().last().startsWith("String next = \""), masked)
            assertSameLines(input, masked)
        }
        // Kotlin raw string에는 이스케이프가 없어 `\` 바로 뒤의 구분자도 문자열을 닫는다.
        val raw = "val path = §QC:\\§Q; val after = 1".replace("§Q", "\"\"\"")
        assertEquals("val path = " + " ".repeat(9) + "; val after = 1", maskStringContents(stripComments(raw)))
    }

    @Test
    fun `groovy template text blocks share the escape rule`() {
        val source = "def a = \"§{§Qx \\§Q }§Q}\"; def after = 1".replace("§Q", "\"\"\"").kotlin()
        val masked = maskStringContents(stripComments(source, kotlin = false), kotlin = false)
        assertTrue(Regex("def a = \" +\"; def after = 1").matches(masked), masked)
        // `\§{`는 템플릿을 열지 않는다.
        val escaped = "def a = §Q\\§{ §Q; def after = 1".replace("§Q", "\"\"\"").kotlin()
        assertEquals("def a = " + " ".repeat(10) + "; def after = 1", maskStringContents(stripComments(escaped, kotlin = false), kotlin = false))
    }

    @Test
    fun `line breaks survive every string and comment state`() {
        for (source in listOf(
            "val a = \"editing\\\nstill\"; val after = 1", "val a = \"editing\\\r\nstill\"; val after = 1", "val a = '\\\n'; val after = 1",
            "val a = \"\"\"x\\\ny\"\"\"; val after = 1", "val a = \"\"\"x\r\ny\"\"\"; val after = 1", "/* a\r\nb */ val after = 1", "// a\r\nval after = 1",
        )) eachLanguage(source) { code, masked ->
            assertSameLines(source, code)
            assertSameLines(source, masked)
            assertTrue(masked.endsWith("val after = 1"), masked)
        }
        assertSameLines("val a = \"§{f(\"x\\\ny\")}\"".kotlin(), maskStringContents("val a = \"§{f(\"x\\\ny\")}\"".kotlin()))
    }

    @Test
    fun `line strings end where the line ends`() {
        val source = "val a = \"it's\\\nval b = '\\\n'x' // \"\nval c = \"\"\"raw\nit's\"\"\"; val after = 1"
        for (kotlin in listOf(true, false)) {
            val code = stripComments(source, templates = kotlin, lineStrings = true)
            val masked = maskStringContents(code, templates = kotlin, lineStrings = true)
            assertEquals(listOf("val a = \"     ", "val b = ' ", "' '     ", "val c =       ", "       ; val after = 1"), masked.split('\n'))
        }
    }

    @Test
    fun `views keep length and line breaks of any source`() {
        // 온전하지 않은 편집 중 소스도 줄 단위 스캐너가 같은 줄 번호로 읽는다. 난수 씨앗을 고정해 실패를 재현할 수 있다.
        val random = Random(63)
        val pieces = listOf("\"", "\"\"\"", "'", "\\", "\n", "\r\n", "\r", "\${", "{", "}", "`", "/*", "*/", "//", "$", "a", " ")
        repeat(20_000) {
            val source = List(random.nextInt(1, 14)) { pieces[random.nextInt(pieces.size)] }.joinToString("")
            for (lineStrings in listOf(false, true)) eachLanguage(source, lineStrings) { code, masked ->
                assertSameLines(source, code)
                assertSameLines(source, masked)
            }
        }
    }

    /** Kotlin, Java·SQL, Groovy 순서로 두 뷰를 만든다. */
    private fun eachLanguage(source: String, lineStrings: Boolean = false, check: (code: String, masked: String) -> Unit) {
        for ((templates, kotlin) in listOf(true to true, false to false, true to false)) {
            val code = stripComments(source, templates, kotlin, lineStrings)
            check(code, maskStringContents(code, templates, kotlin, lineStrings))
        }
    }

    private fun assertSameLines(source: String, view: String) {
        assertEquals(source.length, view.length, source)
        assertEquals(source.map { if (it == '\n' || it == '\r') it else ' ' }, view.map { if (it == '\n' || it == '\r') it else ' ' }, source)
    }

    /** `§`는 `$`다. 기대값의 `#`는 그 자리의 가린 구간 전체이며 원문과 길이·줄 위치가 같아야 한다. */
    private fun assertMasked(source: String, expected: String) {
        val input = source.kotlin()
        val masked = maskStringContents(stripComments(input))
        assertEquals(input.length, masked.length)
        assertEquals(input.indices.filter { input[it] == '\n' }, masked.indices.filter { masked[it] == '\n' })
        val pattern = expected.split('#').joinToString("[ ]+") { Regex.escape(it) }
        assertTrue(Regex(pattern).matches(masked), "expected <$expected> but was <$masked>")
    }

    private fun String.kotlin(): String = replace('§', '$')
}
