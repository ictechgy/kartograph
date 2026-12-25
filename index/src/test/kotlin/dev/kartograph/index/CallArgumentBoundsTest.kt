package dev.kartograph.index

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 호출의 닫는 괄호와 인자 경계를 고정한다. 경계가 밀리면 위치로 고르는 경로·method 인자가 다른 인자가 되고, 호출이 일찍 끝나면
 * 뒤 인자가 사라진다.
 */
class CallArgumentBoundsTest {
    private val d = "$"

    private fun arguments(call: String): List<String> {
        val open = call.indexOf('(')
        return callArguments(call, open, balancedEnd(call, open))
    }

    private fun arguments(file: RouteSourceFile): List<String> {
        val open = file.code.indexOf('(')
        return callArguments(file, open, balancedEnd(file, open))
    }

    private fun kotlin(source: String) = RouteSourceFile("Call.kt", isJava = false, isTest = false, source = source)

    private fun java(source: String) = RouteSourceFile("Call.java", isJava = true, isTest = false, source = source)

    @Test
    fun `quotes brackets and commas inside a template do not end the call or split an argument`() {
        val closing = """client.get("/users/$d{id.replace(")", "")}/tail") + other(1)"""
        assertEquals(closing.indexOf(") + other"), balancedEnd(closing, closing.indexOf('(')))
        assertEquals(listOf(""""/users/$d{id.replace(")", "")}/tail""""), arguments(closing))

        val keyed = """client.get("/users/$d{map["a,b"]}", Method.POST)"""
        assertEquals(listOf(""""/users/$d{map["a,b"]}"""", "Method.POST"), arguments(keyed))
        assertEquals(arguments(keyed), arguments(kotlin(keyed)))
        assertEquals(arguments(closing), arguments(kotlin(closing)))

        val nested = """send("$d{a.joinToString(", ") { "$d{it.name}, (" }}", 2)"""
        assertEquals(listOf(""""$d{a.joinToString(", ") { "$d{it.name}, (" }}"""", "2"), arguments(nested))
        assertEquals(arguments(nested), arguments(kotlin(nested)))

        val raw = "send(\"\"\"/raw/$d{path(\"a,b\")}, tail\"\"\", 3)"
        assertEquals(listOf("\"\"\"/raw/$d{path(\"a,b\")}, tail\"\"\"", "3"), arguments(raw))
        assertEquals(arguments(raw), arguments(kotlin(raw)))
    }

    @Test
    fun `commas inside braces and square brackets belong to one argument`() {
        val lambda = """wrapper({ a, b -> a + b }, "/users")"""
        assertEquals(listOf("{ a, b -> a + b }", "\"/users\""), arguments(lambda))
        assertEquals(arguments(lambda), arguments(kotlin(lambda)))

        val array = """client.post(new String[]{"a", "b"}, "/array", values[index(1, 2)])"""
        assertEquals(listOf("""new String[]{"a", "b"}""", "\"/array\"", "values[index(1, 2)]"), arguments(array))
        assertEquals(arguments(array), arguments(java(array)))

        val declaration = """fun f(cb: (Int, Int) -> Unit = { a, b -> }, client: RestClient, tags: List<String> = listOf("x", "y"))"""
        assertEquals(
            listOf("cb: (Int, Int) -> Unit = { a, b -> }", "client: RestClient", """tags: List<String> = listOf("x", "y")"""),
            arguments(declaration),
        )
        assertEquals(arguments(declaration), arguments(kotlin(declaration)))
    }

    @Test
    fun `character literals backtick names and a java dollar brace string keep their bounds`() {
        assertEquals(listOf("')'", "','", "'{'", "\"]\""), arguments("""f(')', ',', '{', "]")"""))
        assertEquals(listOf("`isn't, (ready`", "2"), arguments("f(`isn't, (ready`, 2)"))
        assertEquals(listOf("`isn't, (ready`", "2"), arguments(kotlin("f(`isn't, (ready`, 2)")))

        // Java에서 `"${"`는 그 자체로 끝난 문자열이다. 템플릿으로 읽으면 뒤 인자가 문자열 안으로 들어간다.
        val javaCall = """call("$d{", path, "}")"""
        assertEquals(listOf("\"$d{\"", "path", "\"}\""), arguments(java(javaCall)))
        // 닫히지 않는 템플릿은 글자다.
        assertEquals(listOf("\"$d{\"", "x"), arguments("""call("$d{", x)"""))
    }

    @Test
    fun `an unbalanced or differently closed call has no end`() {
        assertEquals(-1, balancedEnd("f(a, b", 1))
        assertEquals(-1, balancedEnd("f(a]", 1))
        assertEquals(-1, balancedEnd("f(a)", 0))
        assertEquals(2, balancedEnd("f()", 1))
        assertEquals(emptyList(), callArguments("f()", 1, 2))
        assertEquals(-1, balancedEnd("f(a, (b))", 1, endExclusive = 6))
    }
}
