package dev.kartograph.index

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
        for (first in listOf(stripComments(source, templates = false), stripComments(source, nestedComments = false))) {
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
