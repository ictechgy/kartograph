package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import dev.kartograph.core.BridgeFactsDocument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** `HttpURLConnection`의 기본 동사는 연결의 쓰임을 모두 본 때만 확정한다. */
class UrlConnectionUsesTest {
    @TempDir
    lateinit var root: Path

    private fun scan(source: String, name: String = "Client.kt"): BridgeFactsDocument {
        val project = Files.createTempDirectory(root, "case")
        project.resolve(name).writeText(source)
        return RouteCallScanner(project).scan("2026-01-01T00:00:00Z")
    }

    private fun kotlin(body: String, extra: String = "") = scan(
        "import java.net.*\nclass Client(private val u: String) {\n  private var conn: HttpURLConnection? = null\n$body\n}\n$extra\n",
    )

    private fun java(body: String) = scan(
        "import java.net.*;\nclass Client {\n  private HttpURLConnection conn;\n$body\n}\n", "Client.java",
    )

    private fun BridgeFactsDocument.verb(): String = facts.single().verb()
    private fun BridgeFact.verb(): String = if (route?.methodDynamic == true) "dynamic" else method.orEmpty()

    private val open = "URL(\"https://a.com/x\").openConnection()"

    private fun verbOf(expected: String, body: String, extra: String = "") = assertEquals(expected, kotlin(body, extra).verb(), body)

    @Test
    fun `a connection kept in a field takes the verb assigned to that field`() {
        verbOf("POST", "fun f() {\n conn = $open as HttpURLConnection\n conn.requestMethod = \"POST\"\n }")
        verbOf("POST", "fun f() {\n this.conn = $open as HttpURLConnection\n this.conn.requestMethod = \"POST\"\n }")
        verbOf("DELETE", "fun f() {\n this.conn = $open as HttpURLConnection\n this.conn?.apply { requestMethod = \"DELETE\" }\n }")
        assertEquals("PUT", java(
            "void f() throws Exception {\n URL url = new URL(\"https://a.com/x\");\n conn = (HttpURLConnection) url.openConnection();\n conn.setRequestMethod(\"PUT\");\n }",
        ).verb())
        // 다른 메서드가 동사를 정할 수 있는 필드는 기본값을 확정하지 않는다.
        verbOf("dynamic", "fun f() {\n conn = $open as HttpURLConnection\n }\n fun g() { conn!!.requestMethod = \"PUT\" }")
        verbOf("dynamic", "fun f(other: Client) {\n other.conn = $open as HttpURLConnection\n other.conn.requestMethod = \"POST\"\n }")
    }

    @Test
    fun `a connection that escapes has no default verb`() {
        verbOf("dynamic", "fun f() {\n val raw = $open\n val c = raw as HttpURLConnection\n c.requestMethod = \"POST\"\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n asPost(c)\n c.connect()\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.asPost()\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.doOutput = true\n asPut(c)\n }")
        verbOf("dynamic", "fun f(): URLConnection {\n return $open\n }")
        verbOf("dynamic", "fun f() = $open as HttpURLConnection")
        verbOf("dynamic", "fun f(): URLConnection {\n val c = $open\n return c\n }")
        verbOf("dynamic", "fun f() {\n asPost($open as HttpURLConnection)\n }")
        verbOf("dynamic", "fun f() = $open.apply { connectTimeout = 5 }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.let { asPost(it) }\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.also { x -> x.requestMethod = \"PUT\" }\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.also(::asPost)\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n with(c) { asPost(this) }\n }")
        verbOf("dynamic", "fun f() {\n val c = $open as HttpURLConnection\n c.apply { asPost() }\n }", "fun HttpURLConnection.asPost() { requestMethod = \"POST\" }")
        verbOf("dynamic", "fun f() {\n runCatching { $open.also { it.connect() } }.onSuccess(::asPost)\n }")
        assertEquals("dynamic", java("URLConnection f() throws Exception {\n return new URL(\"https://a.com/x\").openConnection();\n }").verb())
    }

    @Test
    fun `statements sharing a line are read one by one`() {
        verbOf("PATCH", "fun f() { val c = $open as HttpURLConnection; c.requestMethod = \"PATCH\" }")
        verbOf("GET", "fun f() { val c = $open as HttpURLConnection; c.connect() }")
        verbOf("POST", "fun f() {\n val c = URL(\n \"https://a.com/x\"\n ).openConnection() as HttpURLConnection\n c.requestMethod = \"POST\"\n }")
    }

    @Test
    fun `the default verb stays when every use is known`() {
        verbOf("GET", "fun f(): Int {\n val c = $open as HttpURLConnection\n c.connectTimeout = 5\n return c.responseCode\n }")
        verbOf("GET", "fun f(): String {\n val c = $open as? HttpURLConnection ?: return \"\"\n return c.inputStream.reader().readText()\n }")
        verbOf("GET", "fun f() = $open.getInputStream().readBytes()")
        verbOf("GET", "fun f(): String {\n val body = $open.getInputStream().reader().readText()\n return keep(body)\n }")
        verbOf("GET", "fun f() = ($open as HttpURLConnection).inputStream")
        verbOf("GET", "fun f() = ($open as HttpURLConnection).run { responseCode }")
        verbOf("GET", "fun f() {\n val c = $open\n c.also { it.setRequestProperty(\"a\", token()) }\n if (c is HttpURLConnection) (c as HttpURLConnection).disconnect()\n }")
        verbOf("GET", "fun f() {\n val c = $open as HttpURLConnection\n with(c) { connect() }\n c?.disconnect()\n }")
        verbOf("POST", "fun f() {\n val c = $open as HttpURLConnection\n c.doOutput = true\n c.outputStream.write(1)\n }")
        // 동사를 직접 증명한 연결은 넘겨도 확정한다.
        verbOf("PUT", "fun f() {\n val c = $open as HttpURLConnection\n c.requestMethod = \"PUT\"\n send(c)\n }")
        assertEquals("GET", java(
            "int f() throws Exception {\n HttpURLConnection c = null;\n try {\n c = (HttpURLConnection) new URL(\"https://a.com/x\").openConnection();\n" +
                " return c.getResponseCode();\n } finally {\n if (c != null) c.disconnect();\n }\n }",
        ).verb())
        assertEquals("DELETE", java(
            "void f() throws Exception {\n final HttpURLConnection c = (HttpURLConnection) new URL(\"https://a.com/x\").openConnection();\n c.setRequestMethod(\"DELETE\");\n }",
        ).verb())
    }

    @Test
    fun `uri values converted to url are read like the url constructor`() {
        val document = kotlin(
            "fun a() = URI(\"https://a.com/one\").toURL().openStream()\n" +
                "fun b() = java.net.URI.create(\"https://a.com/two\").toURL().openConnection().getInputStream()\n" +
                "fun c() { val url = URI(\"https://a.com/three\").toURL(); url.readText() }\n" +
                "fun d() = URL(\"https://a.com/four\").getContent()\n" +
                "fun e() = URL(\"https://a.com/five\").content\n" +
                "fun g() = URI(\"https://a.com/none\").path\n" +
                "fun h() = URI(\"https://a.com/none\").toURL().host",
        )
        assertEquals(listOf("/one", "/two", "/three", "/four", "/five"), document.facts.map { it.channel })
        assertEquals(setOf("GET"), document.facts.map { it.verb() }.toSet())
        assertTrue(document.limitations.none { it.startsWith("route-call-coverage:") }, document.limitations.toString())
    }

    @Test
    fun `url requests in other shapes are counted`() {
        val document = kotlin(
            "fun a() = URL(URL(\"https://a.com/base/\"), \"rel\").openStream()\n" +
                "fun b() = URL(\"https\", \"a.com\", \"/multi\").openStream()\n" +
                "fun c() { val x = URL(\"https\", \"a.com\", 443, \"/four\").openConnection(); x.connect() }\n" +
                "fun d(uri: URI) = uri.toURL().readText()\n" +
                "fun e() = URI(\"https\", \"a.com\", \"/u\", null).toURL().openStream()\n" +
                // 대조: 요청을 보내지 않는 URL과 파일 URL은 세지 않는다.
                "fun g() = URL(\"https\", \"a.com\", \"/multi\").host\n" +
                "fun h(file: java.io.File) = file.toURI().toURL().openStream()",
        )
        assertEquals(emptyList(), document.facts)
        assertTrue(document.limitations.any { it.startsWith("route-call-coverage: 5 java.net.URL request(s)") }, document.limitations.toString())
    }
}
