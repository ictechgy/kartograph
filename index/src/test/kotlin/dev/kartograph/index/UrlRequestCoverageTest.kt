package dev.kartograph.index

import dev.kartograph.core.BridgeFactsDocument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir

/** 눈에 보이는 `java.net.URL` 요청은 사실이나 `route-call-coverage:` 가운데 하나로 나오고, 다른 변수의 경로·동사를 빌리지 않는다. */
class UrlRequestCoverageTest {
    @TempDir
    lateinit var root: Path

    private fun scan(source: String, name: String): BridgeFactsDocument {
        val project = Files.createTempDirectory(root, "case")
        project.resolve(name).writeText(source)
        return RouteCallScanner(project).scan("2026-01-01T00:00:00Z")
    }

    private fun BridgeFactsDocument.calls() = facts.map { "${if (it.route?.methodDynamic == true) "?" else it.method} ${it.channel}" }.toSet()
    private fun BridgeFactsDocument.uncounted(): Int =
        limitations.singleOrNull { it.startsWith("route-call-coverage:") }?.substringAfter(": ")?.substringBefore(' ')?.toInt() ?: 0

    private fun check(expected: Set<String>, counted: Int, document: BridgeFactsDocument, body: String) {
        assertEquals(expected, document.calls(), body)
        assertEquals(counted, document.uncounted(), body + document.limitations)
    }

    private fun kotlin(expected: Set<String>, counted: Int, body: String) =
        check(expected, counted, scan("import java.net.*\nclass Client(private val c: HttpURLConnection) {\n$body\n}\n", "Client.kt"), body)

    private fun java(expected: Set<String>, counted: Int, body: String) =
        check(expected, counted, scan("import java.net.*;\nclass Client {\n  private HttpURLConnection c;\n$body\n}\n", "Client.java"), body)

    private fun url(path: String) = "URL(\"https://h.example/$path\")"
    private fun open(path: String) = "${url(path)}.openConnection() as HttpURLConnection"

    @Test
    fun `a url assigned after its declaration is still a request`() {
        java(setOf("DELETE /b"), 0, """
            void f() throws Exception {
                URL url = null;
                try { url = new URL("https://h.example/b"); } catch (MalformedURLException e) { return; }
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("DELETE");
            }""")
        java(setOf("GET /p"), 0, "void f(URL url) throws Exception {\n url = new URL(\"https://h.example/p\");\n url.openStream();\n }")
        kotlin(setOf("GET /l"), 0, "fun f() {\n val url: URL\n url = ${url("l")}\n url.readText()\n }")
        // 대조: 요청을 보내지 않는 대입은 사실도 한계도 아니다.
        kotlin(emptySet(), 0, "fun f(): String {\n val url: URL\n url = ${url("l")}\n return url.host\n }")
        kotlin(emptySet(), 0, "fun f() = check(url = ${url("named")})\n fun g(url: URL) = url.host")
    }

    @Test
    fun `every request of one url variable is reported`() {
        kotlin(setOf("GET /two", "PUT /two"), 0,
            "fun f() {\n val url = ${url("two")}\n val before = url.readText()\n (url.openConnection() as HttpURLConnection).apply { requestMethod = \"PUT\" }.responseCode\n }")
        kotlin(setOf("GET /twice", "POST /twice"), 0,
            "fun f() {\n val u = ${url("twice")}\n u.openStream().close()\n val second = u.openConnection() as HttpURLConnection\n second.requestMethod = \"POST\"\n second.connect()\n }")
        // 같은 동사의 요청 여럿은 같은 자리의 사실 하나다.
        assertEquals(1, scan("import java.net.*\nfun f() {\n val u = ${url("same")}\n u.readText()\n u.readText()\n}", "Same.kt").facts.size)
    }

    @Test
    fun `a reassigned variable does not lend its path or verb`() {
        java(setOf("GET /d2"), 0, "void f() throws Exception {\n URL u = new URL(\"https://h.example/d1\");\n u = new URL(\"https://h.example/d2\");\n u.openStream();\n }")
        kotlin(setOf("GET /read", "DELETE /write"), 0,
            "fun f() {\n var conn = ${open("read")}\n conn.responseCode\n conn = ${open("write")}\n conn.requestMethod = \"DELETE\"\n }")
        kotlin(setOf("GET /in"), 0, "fun f(on: Boolean) {\n val url = ${url("out")}\n if (on) {\n val url = ${url("in")}\n url.readText()\n }\n }")
        // 조건부 대입 뒤에는 두 값이 모두 남아 있을 수 있다.
        kotlin(setOf("GET /a", "GET /b"), 0, "fun f(on: Boolean) {\n var url = ${url("a")}\n if (on) url = ${url("b")}\n url.readText()\n }")
        kotlin(setOf("GET /a", "GET /b"), 0, "fun f(on: Boolean) {\n var url = ${url("a")}\n if (on)\n url = ${url("b")}\n url.readText()\n }")
        kotlin(setOf("? /a", "DELETE /b"), 0,
            "fun f(on: Boolean) {\n var conn = ${open("a")}\n if (on) {\n conn = ${open("b")}\n conn.requestMethod = \"DELETE\"\n }\n conn.connect()\n }")
        // 앞 문장이 호출로 끝나도 다음 줄의 대입은 조건부가 아니다.
        kotlin(setOf("GET /b"), 0, "fun f() {\n var url = ${url("a")}\n log(1)\n url = ${url("b")}\n url.readText()\n }")
    }

    @Test
    fun `requests that are not followed are counted once`() {
        kotlin(emptySet(), 1, "val field = ${url("field")}\n fun f() = field.readText()")
        kotlin(emptySet(), 1, "fun f() = BASE.readText()\n companion object { val BASE = ${url("base")} }")
        java(emptySet(), 1, "private URL url;\n void a() throws Exception { this.url = new URL(\"https://h.example/f\"); }\n void b() throws Exception { url.openStream(); }")
        kotlin(emptySet(), 1, "fun f() = ${url("run")}.run { openStream() }")
        kotlin(emptySet(), 1, "fun f() = ${url("also")}.also { it.openStream() }")
        kotlin(emptySet(), 1, "fun f() = ${url("let")}.let { target -> target.openStream() }")
        kotlin(emptySet(), 1, "fun f() = ${url("chain")}.also { println(it) }.openStream()")
        kotlin(emptySet(), 1, "fun f() = with(${url("with")}) { openStream() }")
        kotlin(emptySet(), 1, "fun f() {\n val u = ${url("var")}\n u.run { openStream() }\n }")
        kotlin(emptySet(), 1, "fun f() {\n val u = ${url("var")}\n with(u) { readText() }\n }")
        kotlin(emptySet(), 1, "fun f() = \"https://h.example/ref\".let(::URL).openStream()")
        kotlin(emptySet(), 1, "fun f(on: Boolean) {\n val u = if (on) ${url("x")} else ${url("y")}\n u.readText()\n }")
    }

    @Test
    fun `values that send no request are not counted`() {
        kotlin(emptySet(), 0, "val field = ${url("field")}\n fun f() = field.host\n fun g(field: java.io.File) = field.readText()")
        kotlin(emptySet(), 0, "val field = ${url("field")}\n class Other(val field: java.io.File)\n fun f(other: java.io.File) = other.readText()")
        kotlin(emptySet(), 0, "fun f() = ${url("run")}.run { host }")
        kotlin(emptySet(), 0, "fun f() = ${url("also")}.also { file -> log(file) }.host")
        kotlin(emptySet(), 0, "fun f(file: java.io.File) = with(file) { ${url("w")}.host + readText() }")
        kotlin(emptySet(), 0, "fun f() {\n val host = parse(${url("p")}).host\n host.readText()\n }")
    }

    @Test
    fun `a field and a local connection with one name keep their own verbs`() {
        kotlin(setOf("GET /shadow"), 0, "fun f() {\n val c = ${open("shadow")}\n this.c.requestMethod = \"DELETE\"\n c.connect()\n }")
        kotlin(setOf("PUT /shadow"), 0, "fun f() {\n val c = ${open("shadow")}\n this.c.requestMethod = \"DELETE\"\n c.requestMethod = \"PUT\"\n }")
        kotlin(setOf("? /shadow"), 0, "fun f() {\n val c = ${open("shadow")}\n this.c.apply { requestMethod = \"DELETE\" }\n c.connect()\n }")
        java(setOf("PUT /p"), 0,
            "void f(HttpURLConnection c) throws Exception {\n c = (HttpURLConnection) new URL(\"https://h.example/p\").openConnection();\n this.c.setRequestMethod(\"DELETE\");\n c.setRequestMethod(\"PUT\");\n }")
        java(setOf("? /p"), 0,
            "void f(HttpURLConnection c) throws Exception {\n this.c = (HttpURLConnection) new URL(\"https://h.example/p\").openConnection();\n c.setRequestMethod(\"DELETE\");\n }")
        // 대조: 필드에 담은 연결은 `c`와 `this.c`가 같은 연결이다.
        java(setOf("DELETE /f"), 0,
            "void f() throws Exception {\n c = (HttpURLConnection) new URL(\"https://h.example/f\").openConnection();\n this.c.setRequestMethod(\"DELETE\");\n }")
        java(setOf("DELETE /f"), 0,
            "void f() throws Exception {\n this.c = (HttpURLConnection) new URL(\"https://h.example/f\").openConnection();\n c.setRequestMethod(\"DELETE\");\n }")
    }

    @Test
    fun `an output flag that is not a literal leaves the verb unknown`() {
        kotlin(setOf("? /flag"), 0, "fun f(body: ByteArray?) {\n val c = ${open("flag")}\n c.doOutput = body != null\n if (body != null) c.outputStream.write(body)\n }")
        kotlin(setOf("? /flag"), 0, "fun f(upload: Boolean) {\n val c = URI.create(\"https://h.example/flag\").toURL().openConnection() as HttpURLConnection\n c.doOutput = upload\n c.connect()\n }")
        java(setOf("? /flag"), 0, "void f(boolean flag) throws Exception {\n HttpURLConnection x = (HttpURLConnection) new URL(\"https://h.example/flag\").openConnection();\n x.setDoOutput(flag);\n x.connect();\n }")
        kotlin(setOf("GET /flag"), 0, "fun f() {\n val c = ${open("flag")}\n c.doOutput = false\n c.connect()\n }")
        kotlin(setOf("POST /flag"), 0, "fun f() {\n val c = ${open("flag")}\n c.doOutput = true\n c.connect()\n }")
    }

    @Test
    fun `resources outside http are not route calls`() {
        kotlin(emptySet(), 0, "fun a() = URI.create(\"file:///data/local\").toURL().openStream()\n fun b() = URL(\"file:/data/local\").readText()")
        kotlin(emptySet(), 0, "fun a(name: String) = URL(\"jar:file:/x.jar!/\$name\").openStream()\n fun b() = URI(\"FTP://h.example/x\").toURL().openStream()")
        kotlin(setOf("GET /x", "GET /y"), 0, "fun a() = URI.create(\"https://h.example/x\").toURL().openStream()\n fun b() = URL(\"HTTP://h.example/y\").readText()")
        // scheme을 모르면 HTTP가 아니라고 증명하지 못한 것이다.
        kotlin(setOf("GET null"), 0, "fun a(): String {\n val scheme = read()\n return URL(\"\$scheme://h.example/v1/items\").readText()\n }")
    }
}
