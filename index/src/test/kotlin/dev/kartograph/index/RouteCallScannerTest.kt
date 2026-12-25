package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import dev.kartograph.core.BridgeFactsDocument
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.GraphNode
import dev.kartograph.core.HttpWrapperArgument
import dev.kartograph.core.HttpWrapperDeclaration
import dev.kartograph.core.NodeId
import dev.kartograph.core.NodeKind
import dev.kartograph.core.SourceLocation
import dev.kartograph.index.RouteUrlRules.UrlPart
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/** 합성 Kotlin/Java 표본으로 route-call 수확 규칙을 하나씩 고정한다. 공개 저장소라 실제 앱 코드는 쓰지 않는다. */
class RouteCallScannerTest {
    @TempDir
    lateinit var project: Path

    private fun write(relative: String, content: String) {
        val path = project.resolve(relative)
        path.parent.createDirectories()
        path.writeText(content.trimIndent() + "\n")
    }

    private fun scan(
        wrappers: List<HttpWrapperDeclaration> = emptyList(),
        includeTests: Boolean = false,
        roots: List<Path> = emptyList(),
        service: String? = null,
    ): BridgeFactsDocument = RouteCallScanner(project, roots, wrappers, includeTests, service).scan(generatedAt = "2026-01-01T00:00:00Z")

    private fun BridgeFactsDocument.at(line: Int): BridgeFact = facts.single { it.location.line == line }

    private fun endpointWrapper(anchor: String = "root", service: String? = null) = HttpWrapperDeclaration(
        language = "kotlin", kind = "constructor", owner = "dev.example.net.Endpoint", name = "<init>",
        methodArg = HttpWrapperArgument(0, "verb"), pathArg = HttpWrapperArgument(1, "path"), defaultMethod = null,
        methodEnum = mapOf("GET" to "GET", "POST" to "POST", "DELETE" to "DELETE"), pathAnchor = anchor, service = service,
    )

    private fun sendWrapper(owner: String = "dev.example.net.Client", name: String = "send") = HttpWrapperDeclaration(
        language = "kotlin", kind = "function", owner = owner, name = name,
        methodArg = HttpWrapperArgument(2, "method"), pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "POST",
        methodEnum = emptyMap(), pathAnchor = "root", service = null,
    )

    private val endpointSource = """
        package dev.example.net

        private const val ITEMS = "/api/v1/items"
        val TOP = "/api/v1/top"

        enum class Verb { GET, POST, DELETE, PATCH }

        data class Endpoint(val verb: Verb, val path: String, val auth: Boolean = false) {
            companion object {
                const val TAGS = "/api/v1/tags"

                fun list(q: String?, page: Int): Endpoint {
                    val items = buildList { if (page > 1) add("page=${'$'}page") }
                    val suffix = items.takeIf { it.isNotEmpty() }?.joinToString(prefix = "?", separator = "&").orEmpty()
                    return Endpoint(Verb.GET, "${'$'}ITEMS${'$'}suffix")
                }
                fun search(tag: String?): Endpoint {
                    val suffix = tag?.let { "?tag=${'$'}{it}" }.orEmpty()
                    return Endpoint(Verb.GET, "${'$'}TAGS/search${'$'}suffix")
                }
                fun detail(id: String): Endpoint =
                    Endpoint(Verb.GET, "${'$'}ITEMS/${'$'}{id.trim()}", auth = true)
                fun remove(id: String) = Endpoint(path = "${'$'}ITEMS/${'$'}id", verb = Verb.DELETE)
                fun top() = Endpoint(Verb.GET, TOP)
                fun tags() = Endpoint(Verb.POST, Companion.TAGS + "/new")
                fun partial(name: String) = Endpoint(Verb.GET, "/files/${'$'}name.json")
                fun unmapped() = Endpoint(Verb.PATCH, "/api/v1/patch")
                fun unproven(extra: String): Endpoint {
                    val suffix = extra.lowercase()
                    return Endpoint(Verb.GET, "${'$'}ITEMS${'$'}suffix")
                }
            }
        }
    """

    @Test
    fun `constructor wrapper resolves constants, suffix locals, segments and enum verbs`() {
        write("app/src/main/kotlin/dev/example/net/Endpoint.kt", endpointSource)
        val document = scan(listOf(endpointWrapper()))

        assertEquals("http", document.target)
        assertEquals(listOf("client"), document.roles)
        assertEquals("excluded", document.testSources)
        val list = document.at(15)
        assertEquals("/api/v1/items", list.channel)
        assertEquals("GET", list.method)
        assertEquals(true, list.route?.queryTailStripped)
        assertEquals("root", list.route?.pathAnchor)
        assertEquals("dev.example.net.Endpoint.Companion.list", list.symbol?.qualifiedName)
        assertNull(list.symbol?.usr)
        assertEquals("/api/v1/tags/search", document.at(19).channel)
        assertEquals(true, document.at(19).route?.queryTailStripped)
        // 여러 줄 호출은 호출식이 시작하는 줄이다.
        assertEquals("/api/v1/items/{}", document.at(22).channel)
        assertEquals("DELETE", document.at(23).method)
        assertEquals("/api/v1/items/{}", document.at(23).channel)
        assertEquals("/api/v1/top", document.at(24).channel)
        assertEquals("/api/v1/tags/new", document.at(25).channel)
        assertEquals("POST", document.at(25).method)
        val partial = document.at(26)
        assertTrue(partial.dynamic)
        assertEquals("/files/", partial.channelPrefix)
        assertNull(partial.channel)
        val unmapped = document.at(27)
        assertNull(unmapped.method)
        assertEquals(true, unmapped.route?.methodDynamic)
        val unproven = document.at(30)
        assertTrue(unproven.dynamic)
        assertEquals("/api/v1/items", unproven.channelPrefix)
        assertTrue(document.limitations.isEmpty(), document.limitations.toString())
    }

    @Test
    fun `location column is the utf-8 byte column of the call expression`() {
        write(
            "src/main/kotlin/dev/example/net/Endpoint.kt",
            """
            package dev.example.net
            enum class Verb { GET }
            data class Endpoint(val verb: Verb, val path: String)
            fun list() = /* 한글 주석 */ Endpoint(Verb.GET, "/a")
            """,
        )
        val fact = scan(listOf(endpointWrapper().copy(methodEnum = mapOf("GET" to "GET")))).facts.single()
        assertEquals(4, fact.location.line)
        assertEquals("fun list() = /* 한글 주석 */ ".toByteArray(Charsets.UTF_8).size + 1, fact.location.column)
        assertEquals("dev.example.net.list", fact.symbol?.qualifiedName)
    }

    @Test
    fun `function wrapper binds default, named out of order, positional and literal verbs`() {
        write(
            "src/main/kotlin/dev/example/net/Client.kt",
            """
            package dev.example.net

            import java.net.URL
            import java.net.HttpURLConnection

            class Client(private val base: String) {
                private fun send(path: String, body: String? = null, method: String = "POST"): String {
                    val connection = URL(base + path).openConnection() as HttpURLConnection
                    connection.requestMethod = method
                    return ""
                }
                private fun send(path: String) = send(path, null, "GET")

                fun login() = send(path = "/v1/login", body = "{}")
                fun me() = send(path = "/v1/me", body = null, method = "GET")
                fun logout() = send("/v1/logout", "{}")
                fun patch() = send("/v1/patch", null, "PATCH")
                fun lower() = send("/v1/lower", null, "get")
                fun dynamicVerb(verb: String) = send("/v1/verb", null, verb)
                fun local(): String {
                    val path = "/v1/local"
                    return send(path)
                }
                fun mutable(): String {
                    var path = "/v1/mutable"
                    return this.send(path)
                }
            }
            """,
        )
        val document = scan(listOf(sendWrapper()))

        assertEquals("POST", document.at(14).method)
        assertEquals("/v1/login", document.at(14).channel)
        assertEquals("GET", document.at(15).method)
        assertEquals("POST", document.at(16).method)
        assertEquals("PATCH", document.at(17).method)
        assertEquals(true, document.at(18).route?.methodDynamic)
        assertEquals(true, document.at(19).route?.methodDynamic)
        assertEquals("/v1/verb", document.at(19).channel)
        assertEquals("/v1/local", document.at(22).channel)
        assertTrue(document.at(26).dynamic)
        // 래퍼 자신의 오버로드와 URL 싱크는 선언이 덮으므로 사실도 한계도 내지 않는다.
        assertEquals(setOf(14, 15, 16, 17, 18, 19, 22, 26), document.facts.map { it.location.line }.toSet())
        assertTrue(document.limitations.isEmpty(), document.limitations.toString())
    }

    @Test
    fun `enum name method and imported enum constants are verbs only through their names`() {
        write(
            "src/main/kotlin/dev/example/net/Api.kt",
            """
            package dev.example.net

            import dev.example.net.Verb.DELETE

            enum class Verb { GET, DELETE }

            fun request(method: String, path: String): String = ""
            fun request(verb: Verb, path: String, flag: Boolean): String = ""

            object Calls {
                fun a() = request(Verb.GET.name, "/a")
                fun b() = request(DELETE, "/b")
                fun c() = request(method = Verb.GET, path = "/c")
            }
            """,
        )
        val wrapper = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net", name = "request",
            methodArg = HttpWrapperArgument(0, "method"), pathArg = HttpWrapperArgument(1, "path"), defaultMethod = null,
            methodEnum = mapOf("DELETE" to "DELETE"), pathAnchor = "root", service = "svc",
        )
        val document = scan(listOf(wrapper))

        assertEquals("GET", document.at(11).method)
        assertEquals("DELETE", document.at(12).method)
        assertEquals(true, document.at(13).route?.methodDynamic)
        assertEquals("svc", document.at(11).route?.service)
    }

    @Test
    fun `top level wrappers are visible through imports and aliases only`() {
        write(
            "src/main/kotlin/dev/example/net/Http.kt",
            """
            package dev.example.net
            fun call(path: String, method: String = "GET"): String = path
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call as fetch
            class Feature {
                fun load() = fetch("/feature")
                fun qualified() = dev.example.net.call("/qualified", "PUT")
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/other/Other.kt",
            """
            package dev.example.other
            fun call(path: String) = path
            fun use() = call("/not-a-wrapper")
            """,
        )
        val wrapper = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net.HttpKt", name = "call",
            methodArg = HttpWrapperArgument(1, "method"), pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "GET",
            methodEnum = emptyMap(), pathAnchor = "base", service = null,
        )
        val document = scan(listOf(wrapper))

        assertEquals(listOf("/feature", "/qualified"), document.facts.map { it.channel })
        assertEquals(listOf("GET", "PUT"), document.facts.map { it.method })
        assertEquals("base", document.facts.first().route?.pathAnchor)
    }

    @Test
    fun `member wrappers match companion qualifiers and typed receivers`() {
        write(
            "src/main/kotlin/dev/example/net/Api.kt",
            """
            package dev.example.net
            class Api {
                fun get(path: String): String = path
                companion object {
                    fun create(path: String): String = path
                }
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Screen.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            class Screen(private val api: Api, private val other: Other) {
                fun load() = api.get("/typed")
                fun skip() = other.get("/untyped")
                fun made() = Api.create("/companion")
            }
            class Other { fun get(path: String) = path }
            """,
        )
        val get = sendWrapper(owner = "dev.example.net.Api", name = "get").copy(methodArg = null, defaultMethod = "GET")
        val create = get.copy(owner = "dev.example.net.Api.Companion", name = "create", defaultMethod = "POST")
        val document = scan(listOf(get, create))

        assertEquals(listOf("/typed", "/companion"), document.facts.map { it.channel })
        assertEquals(listOf("GET", "POST"), document.facts.map { it.method })
    }

    @Test
    fun `a typed receiver is the nearest declaration at the call and not any same named variable in the file`() {
        write("src/main/kotlin/dev/example/net/Api.kt", "package dev.example.net\nclass Api { fun get(path: String): String = path }")
        write("src/main/kotlin/dev/example/other/Api.kt", "package dev.example.other\nclass Api { fun get(path: String): String = path }")
        write(
            "src/main/kotlin/dev/example/feature/Screen.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            class Socket { fun get(path: String) = path }
            val shared = Api()
            class Screen(private val client: Api) {
                private val built = Api()
                private val foreign: dev.example.other.Api = dev.example.other.Api()
                fun property() = client.get("/constructor")
                fun field() = built.get("/property")
                fun topLevel() = shared.get("/top-level")
                fun parameter(api: Api) = api.get("/parameter")
                fun local() { val made = Api(); made.get("/local") }
                fun annotated() { val made: Api = create(); made.get("/annotated") }
                fun otherParameter(client: Socket) = client.get("/socket-parameter")
                fun otherLocal() { val client = Socket(); client.get("/socket-local") }
                fun lambda(all: List<Socket>) = all.map { client -> client.get("/socket-lambda") }
                fun untyped() { val client = create(); client.get("/untyped") }
                fun qualifiedType() = foreign.get("/other-package")
                fun later(api: Api) { run { val api = Socket(); api.get("/inner-block") }; api.get("/after-block") }
            }
            class Elsewhere(private val built: Socket) { fun other() = built.get("/other-class") }
            """,
        )
        write(
            "src/main/java/dev/example/feature/Legacy.java",
            """
            package dev.example.feature;
            import dev.example.net.Api;
            class Legacy {
                private final Api field = new Api();
                void typed(Api api) { api.get("/java-parameter"); }
                void local() { Api made = new Api(); made.get("/java-local"); }
                void inferred() { var made = new Api(); made.get("/java-var"); }
                void member() { field.get("/java-field"); }
                void other(Socket api) { api.get("/java-socket"); }
                void shadow() { Socket field = new Socket(); field.get("/java-shadow"); }
            }
            """,
        )
        val get = sendWrapper(owner = "dev.example.net.Api", name = "get").copy(methodArg = null, defaultMethod = "GET")
        val document = scan(listOf(get))

        assertEquals(
            listOf(
                "/java-field", "/java-local", "/java-parameter", "/java-var",
                "/after-block", "/annotated", "/constructor", "/local", "/parameter", "/property", "/top-level",
            ),
            document.facts.mapNotNull { it.channel }.sortedWith(compareBy({ !it.startsWith("/java") }, { it })),
        )
    }

    @Test
    fun `a nearer declaration of the call name or its qualifier is not a wrapper call`() {
        write(
            "src/main/kotlin/dev/example/net/Http.kt",
            """
            package dev.example.net
            fun call(path: String, method: String = "GET"): String = path
            class Api { companion object { fun create(path: String): String = path } }
            class Endpoint(val verb: String, val path: String)
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            import dev.example.net.Endpoint
            import dev.example.net.call
            class Other { fun create(path: String) = path }
            fun plain() = call("/plain")
            fun parameter(call: (String) -> String) = call("/parameter")
            fun localValue() { val call = { path: String -> path }; call("/local-value") }
            fun localFunction() { fun call(path: String) = path; call("/local-function") }
            fun beforeLocalFunction() { call("/before-local"); fun call(path: String) = path }
            class Member { fun call(path: String) = path; fun use() = call("/member") }
            class Holder { companion object { fun call(path: String) = path }; fun use() = call("/companion-member") }
            class Bystander { fun use() = call("/bystander") }
            fun companion() = Api.create("/companion")
            fun qualifierParameter(Api: Other) = Api.create("/qualifier-parameter")
            fun qualifierLocal() { val Api = Other(); Api.create("/qualifier-local") }
            fun constructed() = Endpoint("GET", "/constructed")
            fun constructorParameter(Endpoint: (String, String) -> Any) = Endpoint("GET", "/constructor-parameter")
            class Nesting { class Endpoint(val verb: String, val path: String); fun use() = Endpoint("GET", "/nested-type") }
            fun localType() { class Endpoint(val verb: String, val path: String); Endpoint("GET", "/local-type") }
            """,
        )
        val call = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net.HttpKt", name = "call",
            methodArg = HttpWrapperArgument(1, "method"), pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "GET",
            methodEnum = emptyMap(), pathAnchor = "root", service = null,
        )
        val create = sendWrapper(owner = "dev.example.net.Api.Companion", name = "create").copy(methodArg = null)
        val endpoint = endpointWrapper().copy(methodEnum = emptyMap())
        val document = scan(listOf(call, create, endpoint))

        assertEquals(
            listOf("/before-local", "/bystander", "/companion", "/constructed", "/plain"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    private fun shadowingWrappers(): List<HttpWrapperDeclaration> {
        write(
            "src/main/kotlin/dev/example/net/Http.kt",
            """
            package dev.example.net
            fun call(path: String, method: String = "GET"): String = path
            class Api { fun get(path: String): String = path; companion object { fun create(path: String): String = path } }
            class Endpoint(val verb: String, val path: String)
            """,
        )
        val call = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net.HttpKt", name = "call",
            methodArg = HttpWrapperArgument(1, "method"), pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "GET",
            methodEnum = emptyMap(), pathAnchor = "root", service = null,
        )
        val get = sendWrapper(owner = "dev.example.net.Api", name = "get").copy(methodArg = null)
        val create = sendWrapper(owner = "dev.example.net.Api.Companion", name = "create").copy(methodArg = null)
        return listOf(call, get, create, endpointWrapper().copy(methodEnum = emptyMap()))
    }

    @Test
    fun `a property or nested type named like a wrapper is not the wrapper`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            import dev.example.net.call
            class Other { fun create(path: String) = path }
            class Holder(val Api: Other, val call: (String) -> String) {
                fun companion() = Api.create("/shadowed-companion")
                fun function() = call("/shadowed-function")
            }
            class Body {
                val Api = Other()
                val call: (String) -> String = { it }
                fun companion() = Api.create("/shadowed-body-companion")
                fun function() = call("/shadowed-body-function")
            }
            class Nested {
                class Api { fun get(path: String) = path; companion object { fun create(path: String) = path } }
                fun receiver(c: Api) = c.get("/shadowed-receiver")
                fun companion() = Api.create("/shadowed-nested-companion")
            }
            class Constructed(val c: Api) { class Api { fun get(path: String) = path }; fun use() = c.get("/shadowed-constructor-receiver") }
            class Plain(call: (String) -> String) { val first = call("/shadowed-initializer"); fun use() = call("/real-constructor-only") }
            fun realCompanion() = Api.create("/real-companion")
            fun realFunction() = call("/real-function")
            fun realReceiver(c: Api) = c.get("/real-receiver")
            class RealHolder(val c: Api) { fun use() = c.get("/real-property-receiver") }
            """,
        )
        val document = scan(wrappers)

        // 가려진 호출의 실제 대상은 `Other.create`, `Function1.invoke`, `Nested.Api.get`, `Nested.Api.Companion.create`다.
        assertEquals(
            listOf("/real-companion", "/real-constructor-only", "/real-function", "/real-property-receiver", "/real-receiver"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a name bound inside a lambda or block does not hide wrapper calls outside it`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            import dev.example.net.Endpoint
            import dev.example.net.call
            class Other { fun create(path: String) = path }
            fun lambda(xs: List<(String) -> String>) {
                call("/before-lambda")
                xs.forEach { call -> call("/lambda") }
                call("/after-lambda")
            }
            fun block() {
                run {
                    class Endpoint(val verb: String, val path: String)
                    Endpoint("GET", "/shadowed")
                }
                Endpoint("GET", "/after-block")
            }
            fun beforeType() { Endpoint("GET", "/before-type"); class Endpoint(val verb: String, val path: String) }
            fun qualifier(all: List<Other>) {
                Api.create("/before-qualifier")
                all.forEach { Api -> Api.create("/qualifier-lambda") }
                Api.create("/after-qualifier")
            }
            fun later() { call("/before-value"); val call = { path: String -> path }; call("/after-value") }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf("/after-block", "/after-lambda", "/after-qualifier", "/before-lambda", "/before-qualifier", "/before-type", "/before-value"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a property hides a wrapper call only where it is declared, visible and callable`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            import dev.example.net.Endpoint
            import dev.example.net.call
            class Other { fun create(path: String) = path }
            class UseCase { operator fun invoke(path: String) = path }
            class Screen {
                data class Item(val call: (String) -> String, val Api: Other)
                fun load() = call("/real-screen")
                fun other() = Api.create("/real-screen-companion")
            }
            class Holder(val Api: Other, val call: (String) -> String) {
                fun member(path: String) = path
                class StaticNested {
                    fun realCall() = call("/real-in-nested")
                    fun realCompanion() = Api.create("/real-companion-in-nested")
                }
                inner class Inner {
                    fun shadowedCall() = call("/shadowed-in-inner")
                    fun shadowedCompanion() = Api.create("/shadowed-companion-in-inner")
                }
                object Singleton { fun realCall() = call("/real-in-object") }
                fun local() { class Local { fun shadowedCall() = call("/shadowed-in-local") } }
                val anonymous = object : Runnable { override fun run() { call("/shadowed-in-anonymous") } }
            }
            class Members {
                fun call(path: String) = path
                class StaticNested { fun realCall() = call("/real-member-function-in-nested") }
                inner class Inner { fun shadowedCall() = call("/shadowed-member-function-in-inner") }
            }
            class Shared {
                companion object { val call: (String) -> String = { it } }
                class StaticNested { fun shadowedCall() = call("/shadowed-companion-property") }
            }
            object Registry {
                val call: (String) -> String = { it }
                class StaticNested { fun shadowedCall() = call("/shadowed-object-property") }
            }
            class Data(val call: String, val Endpoint: Int) {
                fun use() = call("/real-noncallable")
                fun endpoint() = Endpoint("GET", "/real-constructor")
            }
            class Body {
                val call = "text"
                val Endpoint: List<String> = emptyList()
                fun use() = call("/real-literal")
                fun endpoint() = Endpoint("GET", "/real-list")
            }
            class Plain(val call: Other) { fun use() = call("/real-plain-class") }
            class Invocable(val call: UseCase) { fun use() = call("/shadowed-invoke") }
            class Library(val call: retrofit2.Call) { fun use() = call("/shadowed-unknown-type") }
            fun parameter(call: String) = call("/real-parameter")
            fun functionParameter(call: (String) -> String) = call("/shadowed-parameter")
            """,
        )
        val document = scan(wrappers)

        // 속성은 선언한 타입의 것이고, `inner`가 아닌 중첩 타입에서는 바깥 인스턴스의 속성과 멤버 함수가 보이지 않는다. 부를 수 없는 값은
        // 같은 이름의 함수·생성자 호출을 가리지 않는다. 가려진 호출의 실제 대상은 `Function1.invoke`, `Other.create`, `Members.call`이다.
        assertEquals(
            listOf(
                "/real-companion-in-nested", "/real-constructor", "/real-in-nested", "/real-in-object", "/real-list", "/real-literal",
                "/real-member-function-in-nested", "/real-noncallable", "/real-parameter", "/real-plain-class", "/real-screen",
                "/real-screen-companion",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a receiver name bound in another lambda or as a plain constructor parameter is read where it is visible`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            class Other { fun get(path: String) = path }
            val client = Other()
            class ApiHolder(val client: Api) {
                fun f(xs: List<Other>) {
                    client.get("/before-client")
                    xs.forEach { client -> client.get("/lambda-client") }
                    client.get("/after-client")
                }
            }
            class BodyHolder {
                val client = Api()
                fun f(xs: List<Other>) {
                    client.get("/before-body-client")
                    xs.forEach { client -> client.get("/lambda-body-client") }
                    client.get("/after-body-client")
                }
            }
            class NotAProp(client: Api) {
                val first = client.get("/real-init")
                val lazily = lazy { client.get("/real-init-lambda") }
                val task = object : Runnable { override fun run() { client.get("/real-init-anonymous") } }
                init { client.get("/real-init-block") }
                val computed: String get() = client.get("/shadowed-getter")
                fun f() = client.get("/shadowed-toplevel")
                class Nested { fun g() = client.get("/shadowed-nested") }
            }
            class Outer(val client: Api) {
                class StaticNested { fun g() = client.get("/shadowed-outer-instance") }
                inner class Inner { fun g() = client.get("/real-inner") }
            }
            """,
        )
        val document = scan(wrappers)

        // 람다 안의 `client`와 일반 메서드·getter·중첩 타입의 `client`는 `Other`다(람다 매개변수, 파일의 최상위 속성).
        assertEquals(
            listOf(
                "/after-body-client", "/after-client", "/before-body-client", "/before-client", "/real-init", "/real-init-anonymous",
                "/real-init-block", "/real-init-lambda", "/real-inner",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a local function in initialization code captures a plain constructor parameter`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            class Other { fun get(path: String) = path }
            val client = Api()
            val api = Other()
            class Init(api: Api) {
                init {
                    fun load() = api.get("/in-init")
                    load()
                }
                val route = run {
                    fun loadInline() = api.get("/in-initializer")
                    loadInline()
                }
                fun plain() = api.get("/toplevel-other-in-method")
            }
            class Hidden(client: Other) {
                init {
                    fun load() = client.get("/shadowed-in-init")
                    load()
                }
                val route = run {
                    fun loadInline() = client.get("/shadowed-in-initializer")
                    loadInline()
                }
                val task = object : Runnable {
                    override fun run() {
                        fun nested() = client.get("/shadowed-in-anonymous")
                        nested()
                    }
                }
                fun plain() = client.get("/real-toplevel")
                fun outer() {
                    fun local() = client.get("/real-toplevel-local")
                    local()
                }
            }
            """,
        )
        val document = scan(wrappers)

        // 초기화 블록과 속성 초기식의 지역 함수는 생성자 매개변수를 붙잡는다: `Init`에서는 `Api`, `Hidden`에서는 `Other`다. 멤버 함수와 그
        // 안의 지역 함수에서는 매개변수가 보이지 않아 파일의 `api`(`Other`)와 `client`(`Api`)다.
        assertEquals(
            listOf("/in-init", "/in-initializer", "/real-toplevel", "/real-toplevel-local"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a literal property is callable where an invoke operator for its type is visible`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            open class WithOperator {
                operator fun String.invoke(path: String) = this + path
                val call = "test"
                fun load() = call("/shadowed-member-literal")
            }
            class TypedOperator {
                operator fun String.invoke(path: String) = this + path
                val call: String = "test"
                fun load() = call("/shadowed-member-typed")
            }
            class NumberOperator {
                operator fun Int.invoke(path: String) = path
                val call = 42
                fun load() = call("/shadowed-member-number")
            }
            class OtherOperator {
                operator fun Int.invoke(path: String) = path
                val call = "test"
                fun load() = call("/real-other-receiver")
            }
            class NoOperator {
                val call = "test"
                fun load() = call("/real-literal")
            }
            class Sub : WithOperator() {
                val text = "test"
                fun more() = text("/unrelated-name")
            }
            fun local() {
                operator fun String.invoke(path: String) = this + path
                val call = "test"
                call("/shadowed-local-operator")
            }
            fun before(call: String) {
                call("/real-before-local-operator")
                operator fun String.invoke(path: String) = this + path
            }
            fun localLiteral() {
                val call = "test"
                call("/real-local-literal")
            }
            """,
        )
        val document = scan(wrappers)

        // 리터럴도 타입을 적은 선언처럼 읽는다. 가려진 호출의 실제 대상은 그 클래스나 함수의 `String.invoke`·`Int.invoke`다.
        assertEquals(
            listOf("/real-before-local-operator", "/real-literal", "/real-local-literal", "/real-other-receiver"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    /** 보이지 않거나, 타입이 다르거나, 부르기만 한 `invoke`의 표본이다. [wrapperImports]는 `Feature.kt`가 래퍼를 가져오는 import다. */
    private fun writeInvokeVisibilitySample(wrapperImports: String) {
        write(
            "src/main/kotlin/dev/example/different/Ticket.kt",
            """
            package dev.example.different
            class Ticket
            private operator fun Ticket.invoke() = 1
            private operator fun String.invoke(path: String) = this + path
            operator fun Int.invoke(path: String) = path
            """,
        )
        write(
            "src/main/kotlin/dev/example/shared/Marker.kt",
            """
            package dev.example.shared
            class Marker
            class Token
            operator fun Marker.invoke(path: String) = path
            object Ops { operator fun Token.invoke(path: String) = path }
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            $wrapperImports
            import dev.example.shared.Marker
            import dev.example.shared.Ops.invoke
            import dev.example.shared.Token
            import dev.example.shared.invoke
            class Data(val call: String, val Endpoint: Int) {
                fun use() = call("/real-noncallable")
                fun endpoint() = Endpoint("GET", "/real-constructor")
            }
            fun parameter(call: String) = call("/real-parameter")
            class Callback { fun execute(fn: () -> Unit) { fn.invoke() } }
            class CallbackUse(val call: Callback) { fun use() = call("/real-callback") }
            class Plain { fun invoke(path: String) = path }
            class PlainUse(val call: Plain) { fun use() = call("/real-not-operator") }
            class UseCase { operator fun invoke(path: String) = path }
            open class Base { open operator fun invoke(path: String) = path }
            class Derived : Base() { override fun invoke(path: String) = path }
            class UseCaseUse(val call: UseCase) { fun use() = call("/shadowed-operator") }
            class DerivedUse(val call: Derived) { fun use() = call("/shadowed-override") }
            class MarkerUse(val call: Marker) { fun use() = call("/imported-extension") }
            class TokenUse(val call: Token) { fun use() = call("/imported-object-extension") }
            """,
        )
        write(
            "src/main/kotlin/dev/example/other/Unimported.kt",
            """
            package dev.example.other
            import dev.example.net.call
            import dev.example.shared.Marker
            import dev.example.shared.Token
            class MarkerUse(val call: Marker) { fun use() = call("/real-unimported-extension") }
            class TokenUse(val call: Token) { fun use() = call("/real-unimported-object-extension") }
            """,
        )
    }

    @Test
    fun `an invoke that is not visible, not for the type or only called does not make a value callable`() {
        val wrappers = shadowingWrappers()
        writeInvokeVisibilitySample("import dev.example.net.Endpoint\n            import dev.example.net.call")
        val document = scan(wrappers)

        // 다른 파일의 `private` 확장 함수, import하지 않은 다른 패키지의 확장 함수, 수신 타입이 다른 확장 함수, 메서드 몸체의
        // `fn.invoke()` 호출, `operator`가 없는 `invoke`는 값을 부를 수 있게 하지 않는다. 이름을 적어 import한 래퍼는 import한 확장
        // `invoke`보다 먼저다 — 같은 자리(명시 import)에서는 함수가 값의 `invoke`를 이긴다. 컴파일한 두 호출은 `HttpKt.call`이다.
        assertEquals(
            listOf(
                "/imported-extension", "/imported-object-extension",
                "/real-callback", "/real-constructor", "/real-noncallable", "/real-not-operator", "/real-parameter",
                "/real-unimported-extension", "/real-unimported-object-extension",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an explicitly imported extension invoke takes the call from a star-imported wrapper`() {
        val wrappers = shadowingWrappers()
        writeInvokeVisibilitySample("import dev.example.net.*")
        val document = scan(wrappers)

        // `*` import는 명시 import보다 멀다. 같은 표본에서 래퍼만 `*`로 가져오면 `call(…)`은 `MarkerKt.invoke`와 `Ops.invoke`다.
        assertEquals(
            listOf(
                "/real-callback", "/real-constructor", "/real-noncallable", "/real-not-operator", "/real-parameter",
                "/real-unimported-extension", "/real-unimported-object-extension",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an extension invoke takes the call only from a nearer scope than the wrapper`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/shared/Marker.kt",
            """
            package dev.example.shared
            class Marker
            operator fun Marker.invoke(path: String) = path
            """,
        )
        write(
            "src/main/kotlin/dev/example/explicit/Explicit.kt",
            """
            package dev.example.explicit
            import dev.example.net.call
            operator fun String.invoke(path: String) = this + path
            class Member(val call: String) { fun use() = call("/real-explicit-over-package-extension") }
            fun local() {
                val call = "text"
                call("/real-explicit-over-package-extension-local")
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/star/Star.kt",
            """
            package dev.example.star
            import dev.example.net.*
            operator fun String.invoke(path: String) = this + path
            class Member(val call: String) { fun use() = call("/shadowed-package-extension-over-star") }
            """,
        )
        write(
            "src/main/kotlin/dev/example/both/Both.kt",
            """
            package dev.example.both
            import dev.example.net.*
            import dev.example.shared.*
            class Member(val call: Marker) { fun use() = call("/real-star-tie") }
            """,
        )
        write(
            "src/main/kotlin/dev/example/net/Inside.kt",
            """
            package dev.example.net
            import dev.example.shared.Marker
            import dev.example.shared.invoke
            operator fun Int.invoke(path: String) = path
            class Imported(val call: Marker) { fun use() = call("/shadowed-explicit-extension-over-package") }
            class SamePackage(val call: Int) { fun use() = call("/real-package-tie") }
            """,
        )
        val document = scan(wrappers)

        // Kotlin은 명시 import, 같은 패키지, `*` import 순으로 후보를 찾고 같은 자리에서는 함수가 값의 `invoke`를 이긴다. 확장
        // `invoke`는 래퍼보다 가까운 자리에서 보일 때만 호출을 가져간다(컴파일한 호출 대상과 맞춘 기대값이다).
        assertEquals(
            listOf(
                "/real-explicit-over-package-extension", "/real-explicit-over-package-extension-local", "/real-package-tie", "/real-star-tie",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a member extension invoke is visible only where its owner is an implicit receiver`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class WithCompanion {
                companion object {
                    operator fun String.invoke(path: String) = this + path
                }
                val call: String = "test"
                fun use() = call("/shadowed-companion-typed")
                fun useLocal(): String {
                    val call = "other"
                    return call("/shadowed-companion-local")
                }
                class Nested {
                    fun use(call: String) = call("/shadowed-companion-from-nested")
                }
            }
            class Separate {
                val call = "test"
                fun use() = call("/real-other-class-companion")
            }
            class WithNestedObject {
                object Nested {
                    operator fun String.invoke(path: String) = this + path
                }
                val call: String = "test"
                fun use() = call("/real-nested-object")
            }
            class Outer {
                operator fun String.invoke(path: String) = this + path
                class Nested {
                    val call = "test"
                    fun use() = call("/real-static-nested")
                }
                inner class Inner {
                    val call = "test"
                    fun use() = call("/shadowed-inner")
                }
            }
            open class Base {
                operator fun String.invoke(path: String) = this + path
            }
            class Sub : Base() {
                val call = "test"
                fun use() = call("/shadowed-inherited")
            }
            open class PrivateBase {
                private operator fun String.invoke(path: String) = this + path
                fun own(call: String) = call("/shadowed-private-in-owner")
            }
            class PrivateSub : PrivateBase() {
                val call = "test"
                fun use() = call("/real-private-not-inherited")
            }
            open class CompanionBase {
                companion object {
                    operator fun String.invoke(path: String) = this + path
                }
            }
            class CompanionSub : CompanionBase() {
                val call = "test"
                fun use() = call("/shadowed-superclass-companion")
            }
            interface CompanionContract {
                companion object {
                    operator fun String.invoke(path: String) = this + path
                }
            }
            class CompanionImpl : CompanionContract {
                val call = "test"
                fun use() = call("/real-interface-companion")
            }
            class Plain
            open class PrivateOwner {
                companion object {
                    private operator fun String.invoke(path: String) = this + path
                }
                val call = "test"
                fun use() = call("/shadowed-private-companion")
                fun viaWith() = with(Plain()) { call("/shadowed-private-companion-with") }
                class Nested {
                    fun use(call: String) = call("/shadowed-private-companion-from-nested")
                }
            }
            class PrivateOwnerSub : PrivateOwner() {
                fun use(call: String) = call("/real-private-superclass-companion")
            }
            class PrivateStranger {
                val call = "test"
                fun use() = call("/real-private-companion-of-other-class")
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/other/ExternalOp.kt",
            """
            package dev.example.other
            open class ExternalOp {
                private operator fun String.invoke(path: String) = this + path
                protected operator fun Int.invoke(path: String) = path
                operator fun Long.invoke(path: String) = path
                class Friend {
                    fun use(op: ExternalOp, call: String) = with(op) { call("/shadowed-private-inside-owner") }
                }
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/internal/Internal.kt",
            """
            package dev.example.internal
            import dev.example.net.call
            import dev.example.other.ExternalOp
            class Bare
            class Internal {
                val call = "text"
                fun Bare.fetch() = call("/real-extension-receiver")
                fun viaWith() = with(Bare()) { call("/real-with-receiver") }
                fun plain() = call("/real-plain")
                fun ExternalOp.viaPrivate() = call("/real-private-through-receiver")
                fun viaPrivateWith(op: ExternalOp) = with(op) { call("/real-private-through-with") }
            }
            fun ExternalOp.viaProtected(call: Int) = call("/real-protected-through-receiver")
            fun ExternalOp.viaPublic(call: Long) = call("/shadowed-public-through-receiver")
            fun viaPublicWith(op: ExternalOp, call: Long) = with(op) { call("/shadowed-public-through-with") }
            fun Bare.unrelated(call: Long) = call("/real-unrelated-receiver")
            class Heir : ExternalOp() {
                fun use(call: Int) = call("/shadowed-protected-inherited")
            }
            """,
        )
        val document = scan(wrappers)

        // 멤버 확장 `invoke`는 그 타입의 인스턴스가 암시적 수신 객체일 때만 보인다. 동반 객체(상위 클래스의 것 포함)와 `inner` 클래스의
        // 바깥 인스턴스, 물려받은 멤버, 수신 타입이 그 타입인 확장 함수와 `with`가 그렇다. `inner`가 아닌 중첩 클래스에는 바깥 인스턴스가
        // 없고, 중첩 `object`와 인터페이스의 동반 객체는 수신 객체가 아니며, `private`·`protected` 멤버는 수신 객체로 밖에서 부르지 못한다.
        // 동반 객체의 `private` 멤버는 그 클래스의 몸체(중첩 클래스 포함)에서는 보이고, 하위 클래스와 다른 클래스에서는 보이지 않는다.
        assertEquals(
            listOf(
                "/real-extension-receiver", "/real-interface-companion", "/real-nested-object", "/real-other-class-companion", "/real-plain",
                "/real-private-companion-of-other-class", "/real-private-not-inherited", "/real-private-superclass-companion",
                "/real-private-through-receiver", "/real-private-through-with", "/real-protected-through-receiver", "/real-static-nested",
                "/real-unrelated-receiver", "/real-with-receiver",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an extension invoke applies to the value's type, its supertypes and import aliases`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            import java.io.Serializable
            class WithList(val call: MutableList<String>) {
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/shadowed-mutable-list")
            }
            class WithIterable(val call: Set<String>) {
                operator fun Iterable<String>.invoke(path: String) = path
                fun use() = call("/shadowed-iterable")
            }
            class NumberOperator {
                operator fun Number.invoke(path: String) = path
                val call = "text"
                fun use() = call("/real-number-on-string")
                fun useInt(call: Int) = call("/shadowed-number-on-int")
            }
            class CollectionOperator {
                operator fun Collection<String>.invoke(path: String) = path
                val call = "text"
                fun use() = call("/real-collection-on-string")
                fun useList(call: List<String>) = call("/shadowed-collection-on-list")
            }
            class SerializableOperator {
                operator fun Serializable.invoke(path: String) = path
                val call = "text"
                fun use() = call("/shadowed-serializable")
            }
            class ComparableOperator {
                operator fun Comparable<*>.invoke(path: String) = path
                val call = 1
                fun use() = call("/shadowed-comparable")
            }
            class AnyOperator {
                operator fun Any?.invoke(path: String) = path
                val call = 1
                fun use() = call("/shadowed-any")
            }
            class Scope<T> {
                operator fun T.invoke(path: String) = path
                val call = 1
                fun use() = call("/real-class-type-parameter")
            }
            class GenericOperator {
                operator fun <T> T.invoke(path: String) = path
                val call = 1
                fun use() = call("/shadowed-function-type-parameter")
            }
            class Ticket
            class ProjectOperator {
                operator fun Ticket.invoke(path: String) = path
                val call = "text"
                fun use() = call("/real-project-receiver")
                fun useTicket(call: Ticket) = call("/shadowed-project-receiver")
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/Alias.kt",
            """
            package dev.example.alias
            import dev.example.net.call
            import kotlin.String as Text
            class AliasReceiver {
                operator fun Text.invoke(path: kotlin.String) = path
                val call: kotlin.String = "test"
                fun use() = call("/shadowed-alias-receiver")
            }
            class AliasValue {
                operator fun kotlin.String.invoke(path: kotlin.String) = path
                val call: Text = "test"
                fun use() = call("/shadowed-alias-value")
            }
            class AliasOther {
                operator fun kotlin.Int.invoke(path: kotlin.String) = path
                val call: Text = "test"
                fun use() = call("/real-alias-other-type")
            }
            """,
        )
        val document = scan(wrappers)

        // 수신 타입은 이름이 아니라 타입 관계로 맞춘다: `List`의 확장 함수는 `MutableList` 값을, 별칭 `Text`의 확장 함수는 `String` 값을
        // 받는다. `Any`와 함수 자신의 타입 매개변수만 모든 값을 받고, `Number`와 `Collection`의 확장 함수는 `String` 값을, 클래스의 타입
        // 매개변수 `T`의 확장 함수는 `Int` 값을 받지 않는다.
        assertEquals(
            listOf(
                "/real-alias-other-type", "/real-class-type-parameter", "/real-collection-on-string", "/real-number-on-string",
                "/real-project-receiver",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `arrays are Serializable and Cloneable values`() {
        val wrappers = shadowingWrappers()
        val arrays = listOf("Array<String>", "IntArray", "LongArray", "ByteArray", "ShortArray", "DoubleArray", "FloatArray", "CharArray", "BooleanArray")
        val uses = arrays.flatMap { type ->
            val name = type.substringBefore('<')
            listOf("Serializable", "Cloneable").map { receiver ->
                "class $receiver$name(val call: $type) { operator fun $receiver.invoke(path: String) = path; fun use() = call(\"/shadowed-$receiver-$name\") }"
            }
        }
        write(
            "src/main/kotlin/dev/example/feature/Arrays.kt",
            "package dev.example.feature\nimport dev.example.net.call\nimport java.io.Serializable\n" + uses.joinToString("\n"),
        )
        write(
            "src/main/kotlin/dev/example/feature/Controls.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            import java.io.Serializable
            class Chars(val call: CharSequence) {
                operator fun Serializable.invoke(path: String) = path
                fun use() = call("/real-serializable-on-charsequence")
            }
            class Text(val call: String) {
                operator fun Cloneable.invoke(path: String) = path
                fun use() = call("/real-cloneable-on-string")
            }
            class Numbers(val call: IntArray) {
                operator fun Number.invoke(path: String) = path
                fun use() = call("/real-number-on-int-array")
            }
            """,
        )
        val document = scan(wrappers)

        // JVM에서 배열은 `java.io.Serializable`이자 `Cloneable`이다. 열여덟 호출은 모두 그 확장 `invoke`이고 래퍼가 아니다.
        assertEquals(18, uses.size)
        assertEquals(
            listOf("/real-cloneable-on-string", "/real-number-on-int-array", "/real-serializable-on-charsequence"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an extension invoke does not take a value whose type arguments it cannot receive`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class Ticket
            class Strings {
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun same(call: MutableList<String>) = call("/shadowed-same-element")
                fun other(call: MutableList<Int>) = call("/real-other-element")
                fun local(): Int {
                    val call: List<Long> = listOf(1L)
                    return call("/real-other-element-local").length
                }
            }
            class OtherProperty(val call: MutableList<Int>) {
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-element-constructor-property")
            }
            class OtherBodyProperty {
                operator fun Iterable<String>.invoke(path: String) = path.length
                val call: MutableSet<Int> = mutableSetOf()
                fun use() = call("/real-other-element-body-property")
            }
            class Open(val call: MutableList<Int>) {
                operator fun List<*>.invoke(path: String) = path.length
                operator fun Set<Any>.invoke(path: String) = path.length
                fun star() = call("/shadowed-star-projection")
                fun any(call: Set<Int>) = call("/shadowed-any-element")
            }
            class Wider(val call: MutableList<Int>) {
                operator fun List<Number>.invoke(path: String) = path.length
                fun use() = call("/shadowed-supertype-element")
            }
            class Projected(val call: MutableList<Int>) {
                operator fun MutableList<out Number>.invoke(path: String) = path.length
                fun use() = call("/shadowed-out-projection")
            }
            class Generic(val call: MutableList<Int>) {
                operator fun <T> List<T>.invoke(path: String) = path.length
                fun use() = call("/shadowed-function-type-parameter-element")
            }
            class Tickets {
                operator fun List<Ticket>.invoke(path: String) = path.length
                fun project(call: MutableList<Ticket>) = call("/shadowed-project-element")
                fun standard(call: MutableList<Int>) = call("/real-project-element-on-int")
            }
            class Maps {
                operator fun Map<String, Number>.invoke(path: String) = path.length
                fun same(call: MutableMap<String, Int>) = call("/shadowed-map-arguments")
                fun otherValue(call: MutableMap<String, String>) = call("/real-other-map-value")
                fun otherKey(call: Map<Int, Int>) = call("/real-other-map-key")
            }
            class Contravariant {
                operator fun Comparable<Int>.invoke(path: String) = path.length
                fun use(call: Comparable<Number>) = call("/shadowed-contravariant")
            }
            class Invariant(val call: MutableList<Int>) {
                operator fun MutableList<Number>.invoke(path: String) = path.length
                operator fun Map<Any, Int>.invoke(path: String) = path.length
                fun use() = call("/real-invariant-supertype-element")
                fun key(call: Map<String, Int>) = call("/real-invariant-map-key")
            }
            class Nullable {
                operator fun List<String>.invoke(path: String) = path.length
                operator fun Set<String?>.invoke(path: String) = path.length
                fun value(call: MutableList<String?>) = call("/real-nullable-element")
                fun receiver(call: Set<String>) = call("/shadowed-nullable-receiver-element")
            }
            class ProjectValues {
                operator fun List<String>.invoke(path: String) = path.length
                operator fun Set<Any>.invoke(path: String) = path.length
                fun final(call: MutableList<Ticket>) = call("/real-project-element-on-string")
                fun open(call: Set<Ticket>) = call("/shadowed-project-element-on-any")
            }
            class MultiLine {
                val call: MutableList<
                    Int
                > = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-element-multi-line")
            }
            class TrailingComma {
                val call: MutableList<Int,> = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-element-trailing-comma")
            }
            class MultiLineSame {
                val call: MutableList<
                    String,
                > = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/shadowed-same-element-multi-line")
            }
            abstract class MultiLineAbstract {
                abstract val call: MutableMap<
                    String,
                    Int,
                >
                operator fun Map<String, String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-map-value-multi-line")
            }
            class NestedElements {
                operator fun List<List<String>>.invoke(path: String) = path.length
                fun other(call: MutableList<List<Int>>) = call("/real-other-nested-element")
                fun same(call: MutableList<MutableList<String>>) = call("/shadowed-same-nested-element")
            }
            class ColonNextLine {
                val call
                    : MutableList<Int> = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-element-colon-next-line")
            }
            class TypeNextLine {
                val call:
                    MutableList<Int> = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/real-other-element-type-next-line")
            }
            class SameColonNextLine {
                val call
                    : MutableList<String> = mutableListOf()
                operator fun List<String>.invoke(path: String) = this.size + path.length
                fun use() = call("/shadowed-same-element-colon-next-line")
            }
            class TextColonNextLine {
                val call
                    : CharSequence = "tag"
                operator fun String.invoke(path: String) = this + path
                fun use() = call("/real-charsequence-colon-next-line")
            }
            class TextOneLine {
                val call: CharSequence = "tag"
                operator fun String.invoke(path: String) = this + path
                fun use() = call("/real-charsequence-one-line")
            }
            class NestedInvariant {
                operator fun MutableList<List<Number>>.invoke(path: String) = path.length
                fun narrower(call: MutableList<List<Int>>) = call("/real-invariant-narrower-nested-element")
                fun same(call: MutableList<List<Number>>) = call("/shadowed-invariant-same-nested-element")
                fun other(call: MutableList<List<String>>) = call("/real-invariant-other-nested-element")
            }
            class NestedMapKeys {
                operator fun Map<List<Number>, String>.invoke(path: String) = path.length
                fun narrower(call: Map<List<Int>, String>) = call("/real-invariant-narrower-nested-map-key")
            }
            class NestedCovariant {
                operator fun List<List<Number>>.invoke(path: String) = path.length
                fun use(call: MutableList<List<Int>>) = call("/shadowed-covariant-narrower-nested-element")
            }
            class InvariantProject {
                operator fun MutableList<Any>.invoke(path: String) = path.length
                fun use(call: MutableList<Ticket>) = call("/real-invariant-project-element-on-any")
            }
            class NestedComparable {
                operator fun MutableList<Comparable<Int>>.invoke(path: String) = path.length
                fun different(call: MutableList<Comparable<String>>) = call("/real-invariant-comparable-other")
                fun same(call: MutableList<Comparable<Int>>) = call("/shadowed-invariant-comparable-same")
                fun wider(call: MutableList<Comparable<Number>>) = call("/real-invariant-comparable-wider")
            }
            class ComparableKey {
                operator fun Map<Comparable<Int>, String>.invoke(path: String) = path.length
                fun different(call: Map<Comparable<String>, String>) = call("/real-invariant-comparable-key")
            }
            class CovariantComparable {
                operator fun List<Comparable<Int>>.invoke(path: String) = path.length
                fun wider(call: List<Comparable<Number>>) = call("/shadowed-covariant-comparable-wider")
            }
            class Parentheses {
                operator fun MutableList<List<Number>>.invoke(path: String) = path.length
                fun element(call: MutableList<List<(Int)>>) = call("/real-parenthesized-element")
                fun list(call: MutableList<(List<Int>)>) = call("/real-parenthesized-list")
                fun same(call: MutableList<List<(Number)>>) = call("/shadowed-parenthesized-same-element")
                fun sameList(call: MutableList<(List<Number>)>) = call("/shadowed-parenthesized-same-list")
                fun nullable(call: MutableList<(List<Number>)?>) = call("/real-parenthesized-nullable-list")
            }
            class ParenthesizedElement {
                operator fun List<String>.invoke(path: String) = path.length
                fun other(call: MutableList<(Int)>) = call("/real-parenthesized-other-element")
                fun same(call: (MutableList<(String)>)) = call("/shadowed-parenthesized-same-type")
                fun whole(call: (MutableList<Int>)) = call("/real-parenthesized-whole-type")
            }
            class PlainReceiverPlainValue {
                operator fun String.invoke(path: String) = path.length
                fun use(call: String) = call("/shadowed-plain-receiver-plain-value")
                fun other(call: Int) = call("/real-plain-receiver-plain-value")
            }
            class PlainReceiverGroupedValue {
                operator fun String.invoke(path: String) = path.length
                fun use(call: (String)) = call("/shadowed-plain-receiver-grouped-value")
                fun other(call: (Int)) = call("/real-plain-receiver-grouped-value")
            }
            class GroupedReceiverPlainValue {
                operator fun (String).invoke(path: String) = path.length
                fun use(call: String) = call("/shadowed-grouped-receiver-plain-value")
                fun other(call: Int) = call("/real-grouped-receiver-plain-value")
            }
            class GroupedReceiverGroupedValue {
                operator fun (String).invoke(path: String) = path.length
                fun use(call: (String)) = call("/shadowed-grouped-receiver-grouped-value")
                fun other(call: (Int)) = call("/real-grouped-receiver-grouped-value")
            }
            class GroupedListReceiver {
                operator fun (List<String>).invoke(path: String) = path.length
                fun use(call: (MutableList<String>)) = call("/shadowed-grouped-list-receiver")
                fun other(call: (MutableList<Int>)) = call("/real-grouped-list-receiver")
            }
            class GroupedElementReceiver {
                operator fun List<(String)>.invoke(path: String) = path.length
                fun use(call: (MutableList<String>)) = call("/shadowed-grouped-element-receiver")
                fun other(call: (MutableList<Int>)) = call("/real-grouped-element-receiver")
            }
            class FunctionValues {
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-grouped-map-of-functions")
                fun other(call: (Map<Int, () -> String>)) = call("/real-grouped-map-of-functions")
                fun plain(call: Map<Int, () -> String>) = call("/real-plain-map-of-functions")
                fun nullable(call: (Map<Int, (() -> String)?>)) = call("/real-grouped-map-of-nullable-functions")
                fun sameNullable(call: (Map<String, (() -> String)?>)) = call("/shadowed-grouped-map-of-nullable-functions")
            }
            class FunctionValueElements {
                operator fun List<Map<String, *>>.invoke(path: String) = path.length
                fun use(call: List<(Map<String, () -> String>)>) = call("/shadowed-list-of-grouped-maps")
                fun other(call: List<(Map<Int, () -> String>)>) = call("/real-list-of-grouped-maps")
            }
            class FunctionValueReceiver {
                operator fun Map<String, () -> String>.invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-function-value-receiver")
                fun other(call: (Map<Int, () -> String>)) = call("/real-function-value-receiver")
            }
            class GroupedFunctionValueReceiver {
                operator fun (Map<String, () -> String>).invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-grouped-function-value-receiver")
                fun other(call: (Map<Int, () -> String>)) = call("/real-grouped-function-value-receiver")
            }
            class ParameterFunctionValueReceiver {
                operator fun Map<String, (Int) -> String>.invoke(path: String) = path.length
                fun use(call: (Map<String, (Int) -> String>)) = call("/shadowed-parameter-function-value-receiver")
                fun other(call: (Map<Int, (Int) -> String>)) = call("/real-parameter-function-value-receiver")
            }
            class NullableFunctionValueReceiver {
                operator fun Map<String, (() -> String)?>.invoke(path: String) = path.length
                fun use(call: (Map<String, (() -> String)?>)) = call("/shadowed-nullable-function-value-receiver")
                fun other(call: (Map<Int, (() -> String)?>)) = call("/real-nullable-function-value-receiver")
            }
            class NamedFunctionValueReceiver {
                operator fun Map<String, (id: Int) -> String>.invoke(path: String) = path.length
                fun use(call: (Map<String, (id: Int) -> String>)) = call("/shadowed-named-function-value-receiver")
                fun other(call: (Map<Int, (id: Int) -> String>)) = call("/real-named-function-value-receiver")
            }
            class TabbedReceiver {
                operator fun Map<String,${'\t'}*>.invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-tabbed-receiver")
                fun other(call: (Map<Int, () -> String>)) = call("/real-tabbed-receiver")
            }
            class TabbedFunctionValueReceiver {
                operator fun Map<String,${'\t'}() -> String>.invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-tabbed-function-value-receiver")
                fun other(call: (Map<Int, () -> String>)) = call("/real-tabbed-function-value-receiver")
            }
            class MultiLineFunctionValueReceiver {
                operator fun Map<
                    String,
                    () -> String,
                >.invoke(path: String) = path.length
                fun use(call: (Map<String, () -> String>)) = call("/shadowed-multi-line-function-value-receiver")
                fun other(call: (Map<Int, () -> String>)) = call("/real-multi-line-function-value-receiver")
            }
            class FunctionReceiver {
                operator fun (() -> String).invoke(path: String) = path.length
                fun use(call: () -> String) = call("/shadowed-function-receiver")
                fun other(call: Int) = call("/real-function-receiver-other-value")
            }
            class FunctionValueProperty(val call: (Map<Int, () -> String>)) {
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use() = call("/real-constructor-property-map-of-functions")
            }
            class FunctionValueBodyProperty {
                val call: (Map<Int, () -> String>) = emptyMap()
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use() = call("/real-body-property-map-of-functions")
            }
            class PlainFunctionValueProperty(val call: Map<Int, () -> String>) {
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use() = call("/real-plain-property-map-of-functions")
            }
            class SameFunctionValueProperty(val call: (Map<String, () -> String>)) {
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use() = call("/shadowed-constructor-property-map-of-functions")
            }
            class FunctionProperty(val call: ((String) -> Int)) {
                operator fun Map<String, *>.invoke(path: String) = path.length
                fun use() = call("/shadowed-function-property")
            }
            class FunctionBodyProperty {
                val call: (String) -> Int = { it.length }
                fun use() = call("/shadowed-function-body-property")
            }
            class FunctionValueArguments {
                operator fun Map<String, () -> String>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-function-values-on-text-values")
                fun number(call: Map<String, Int>) = call("/real-function-values-on-number-values")
                fun arity(call: Map<String, (Int) -> String>) = call("/real-function-values-on-other-arity")
                fun result(call: Map<String, () -> Int>) = call("/real-function-values-on-other-result")
                fun key(call: Map<Int, () -> String>) = call("/real-function-values-on-other-key")
                fun same(call: Map<String, () -> String>) = call("/shadowed-function-values-same")
                fun nothingResult(call: Map<String, () -> Nothing>) = call("/shadowed-function-values-nothing-result")
                fun nothing(call: Map<String, Nothing>) = call("/shadowed-function-values-nothing")
            }
            class FunctionElements {
                operator fun List<() -> String>.invoke(path: String) = path.length
                fun text(call: List<String>) = call("/real-function-elements-on-text-elements")
                fun same(call: List<() -> String>) = call("/shadowed-function-elements-same")
            }
            class CovariantFunctionValues {
                operator fun Map<String, (Int) -> Number>.invoke(path: String) = path.length
                fun narrowerResult(call: Map<String, (Int) -> Int>) = call("/shadowed-function-values-narrower-result")
                fun widerParameter(call: Map<String, (Number) -> Number>) = call("/shadowed-function-values-wider-parameter")
                fun named(call: Map<String, (id: Int) -> Number>) = call("/shadowed-function-values-named-parameter")
                fun otherParameter(call: Map<String, (String) -> Number>) = call("/real-function-values-other-parameter")
                fun widerResult(call: Map<String, (Int) -> Any>) = call("/real-function-values-wider-result")
                fun nullable(call: Map<String, ((Int) -> Number)?>) = call("/real-function-values-nullable")
            }
            class InvariantFunctionElements {
                operator fun MutableList<() -> Number>.invoke(path: String) = path.length
                fun narrower(call: MutableList<() -> Int>) = call("/real-invariant-function-narrower-result")
                fun same(call: MutableList<() -> Number>) = call("/shadowed-invariant-function-same")
            }
            class TextValuesReceiver {
                operator fun Map<String, String>.invoke(path: String) = path.length
                fun functions(call: Map<String, () -> String>) = call("/real-text-values-on-function-values")
            }
            class AnyValuesReceiver {
                operator fun Map<String, Any>.invoke(path: String) = path.length
                fun functions(call: Map<String, () -> String>) = call("/shadowed-any-values-on-function-values")
            }
            class BoundedFunctionValues(val call: Map<String, () -> String>) {
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/shadowed-bounded-function-values-constructor-property")
            }
            class BoundedFunctionValuesBody {
                val call: Map<String, () -> String> = emptyMap()
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/shadowed-bounded-function-values-body-property")
            }
            class BoundedFunctionValuesOtherKey(val call: Map<Int, () -> String>) {
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/real-bounded-function-values-other-key")
            }
            class BoundedParameterFunctionValues(val call: (Map<String, (Int) -> String>)) {
                operator fun <T : (Int) -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/shadowed-bounded-parameter-function-values")
            }
            class TwoParameterBound(val call: Map<Int, (Int, Int) -> String>) {
                operator fun <T : (Int, Int) -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/real-two-parameter-bound-other-key")
            }
            class BoundedFunctionReceiver {
                operator fun <T : () -> String> T.invoke(path: String) = path.length
                fun other(call: Int) = call("/real-bounded-function-receiver-other-value")
            }
            class ReceiverFunctionValues {
                operator fun Map<String, (List<String>) -> Int>.invoke(path: String) = path.length
                fun receiver(call: Map<String, List<String>.() -> Int>) = call("/shadowed-function-values-on-receiver-function")
                fun grouped(call: Map<String, (List<String>).() -> Int>) = call("/shadowed-function-values-on-grouped-receiver-function")
                fun plain(call: Map<String, (List<String>) -> Int>) = call("/shadowed-function-values-on-same-function")
                fun other(call: Map<String, (List<Int>) -> Int>) = call("/real-function-values-on-other-parameter-element")
            }
            class ReceiverFunctionReceiver {
                operator fun Map<String, List<String>.() -> Int>.invoke(path: String) = path.length
                fun plain(call: Map<String, (List<String>) -> Int>) = call("/shadowed-receiver-function-on-function-values")
            }
            class MapReceiverFunctionValues {
                operator fun Map<String, (Map<Int, String>) -> Unit>.invoke(path: String) = path.length
                fun use(call: Map<String, Map<Int, String>.() -> Unit>) = call("/shadowed-function-values-on-map-receiver-function")
            }
            class ParameterReceiverFunctionValues {
                operator fun Map<String, (List<String>, Int) -> Int>.invoke(path: String) = path.length
                fun use(call: Map<String, List<String>.(Int) -> Int>) = call("/shadowed-function-values-on-receiver-function-parameter")
            }
            class ResultReceiverFunctionValues {
                operator fun Map<String, () -> (List<String>) -> Int>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> List<String>.() -> Int>) = call("/shadowed-function-values-on-receiver-function-result")
                fun arity(call: Map<String, (Int) -> List<String>.() -> Int>) = call("/real-function-values-on-receiver-function-result-arity")
            }
            class GenericReceiverFunction(val call: Comparable<String>.() -> Int) {
                fun property() = call("/shadowed-generic-receiver-function-property")
                fun parameter(call: Comparable<String>.() -> Int) = call("/shadowed-generic-receiver-function-parameter")
            }
            class BoundedFunctionValuesOnText(val call: Map<String, String>) {
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/real-bounded-function-values-on-text-constructor-property")
            }
            class BoundedFunctionValuesOnTextBody {
                val call: Map<String, String> = emptyMap()
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun use() = call("/real-bounded-function-values-on-text-body-property")
            }
            class BoundedFunctionValuesCompared {
                operator fun <T : () -> String> Map<String, T>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-bounded-function-values-on-text-values")
                fun result(call: Map<String, () -> Int>) = call("/real-bounded-function-values-on-other-result")
                fun nullable(call: Map<String, (() -> String)?>) = call("/real-bounded-function-values-on-nullable-function")
                fun same(call: Map<String, () -> String>) = call("/shadowed-bounded-function-values-same-function")
                fun nothing(call: Map<String, () -> Nothing>) = call("/shadowed-bounded-function-values-nothing-result")
            }
            class TwoParameterBoundCompared {
                operator fun <T : (Int, Int) -> String> Map<String, T>.invoke(path: String) = path.length
                fun arity(call: Map<String, (Int) -> String>) = call("/real-two-parameter-bound-on-other-arity")
                fun same(call: Map<String, (Int, Int) -> String>) = call("/shadowed-two-parameter-bound-same-function")
            }
            class VariantBound {
                operator fun <T : (Int) -> Number> Map<String, T>.invoke(path: String) = path.length
                fun narrower(call: Map<String, (Number) -> Int>) = call("/shadowed-bound-wider-parameter-narrower-result")
                fun other(call: Map<String, (String) -> Number>) = call("/real-bound-other-parameter")
            }
            class InvariantBound {
                operator fun <T : () -> Number> MutableList<T>.invoke(path: String) = path.length
                fun narrower(call: MutableList<() -> Int>) = call("/shadowed-invariant-bound-narrower-result")
                fun other(call: MutableList<() -> String>) = call("/real-invariant-bound-other-result")
            }
            class NullableBoundedArgument {
                operator fun <T : () -> String> Map<String, T?>.invoke(path: String) = path.length
                fun nullable(call: Map<String, (() -> String)?>) = call("/shadowed-nullable-bounded-argument-nullable-function")
                fun text(call: Map<String, String?>) = call("/real-nullable-bounded-argument-on-text")
            }
            class NullableBound {
                operator fun <T : (() -> String)?> Map<String, T>.invoke(path: String) = path.length
                fun nullable(call: Map<String, (() -> String)?>) = call("/shadowed-nullable-bound-nullable-function")
            }
            class BoundResultParameter {
                operator fun <R, T : () -> R> Map<String, T>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> Int>) = call("/shadowed-bound-result-type-parameter")
                fun arity(call: Map<String, (Int) -> Int>) = call("/real-bound-result-type-parameter-other-arity")
                fun text(call: Map<String, String>) = call("/real-bound-result-type-parameter-on-text")
            }
            class BoundParameterParameter {
                operator fun <R, T : (R) -> String> Map<String, T>.invoke(path: String) = path.length
                fun use(call: Map<String, (Int) -> String>) = call("/shadowed-bound-parameter-type-parameter")
                fun result(call: Map<String, (Int) -> Int>) = call("/real-bound-parameter-type-parameter-other-result")
            }
            class BoundElementParameter {
                operator fun <R, T : () -> List<R>> Map<String, T>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> List<Int>>) = call("/shadowed-bound-element-type-parameter")
            }
            class ReceiverElementParameter {
                operator fun <R> Map<String, List<R>>.invoke(path: String) = path.length
                fun use(call: Map<String, List<Int>>) = call("/shadowed-receiver-element-type-parameter")
            }
            class BoundResultProjectType {
                operator fun <T : () -> R> Map<String, T>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> Int>) = call("/real-bound-result-project-type")
                fun same(call: Map<String, () -> R>) = call("/shadowed-bound-result-project-type")
            }
            class BoundResultQualifiedProjectType {
                operator fun <R, T : () -> dev.example.feature.R> Map<R, T>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> Int>) = call("/real-bound-result-qualified-project-type")
                fun same(call: Map<String, () -> dev.example.feature.R>) = call("/shadowed-bound-result-qualified-project-type")
            }
            class ReceiverFunctionOnText {
                operator fun Map<String, List<String>.() -> Int>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-receiver-function-on-text-values")
                fun nothing(call: Map<String, Nothing>) = call("/shadowed-receiver-function-on-nothing-values")
                fun nullable(call: Map<String, (List<String>.() -> Int)?>) = call("/real-receiver-function-on-nullable-receiver-function")
            }
            class TextOnReceiverFunction {
                operator fun Map<String, String>.invoke(path: String) = path.length
                fun use(call: Map<String, List<String>.() -> Int>) = call("/real-text-values-on-receiver-function")
            }
            class AnyOnReceiverFunction {
                operator fun Map<String, Any>.invoke(path: String) = path.length
                fun use(call: Map<String, List<String>.() -> Int>) = call("/shadowed-any-values-on-receiver-function")
            }
            class NullableReceiverFunctionValues {
                operator fun Map<String, (List<String>.() -> Int)?>.invoke(path: String) = path.length
                fun plain(call: Map<String, List<String>.() -> Int>) = call("/shadowed-nullable-receiver-function-on-receiver-function")
                fun text(call: Map<String, String?>) = call("/real-nullable-receiver-function-on-text")
            }
            class ProjectValuesReceiver {
                operator fun Map<String, Ticket>.invoke(path: String) = path.length
                fun receiver(call: Map<String, List<String>.() -> Int>) = call("/real-project-values-on-receiver-function")
                fun plain(call: Map<String, () -> Int>) = call("/real-project-values-on-function")
                fun same(call: Map<String, Ticket>) = call("/shadowed-project-values-on-project-values")
            }
            class SuspendFunctionValues {
                operator fun Map<String, suspend () -> Unit>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-suspend-function-on-text-values")
                fun same(call: Map<String, suspend () -> Unit>) = call("/shadowed-suspend-function-on-suspend-function")
            }
            open class Scope<R> {
                operator fun Map<String, R>.invoke(path: String) = path.length
            }
            fun Scope<() -> Int>.scoped(call: Map<String, () -> Int>) = call("/shadowed-enclosing-type-parameter")
            class ScopeChild : Scope<() -> Int>() {
                fun use(call: Map<String, () -> Int>) = call("/shadowed-enclosing-type-parameter-subclass")
            }
            fun scopedWith(scope: Scope<() -> Int>, call: Map<String, () -> Int>) = with(scope) { call("/shadowed-enclosing-type-parameter-with") }
            class QualifiedScope<R> {
                operator fun Map<String, dev.example.feature.R>.invoke(path: String) = path.length
            }
            fun QualifiedScope<() -> Int>.qualified(call: Map<String, () -> Int>) = call("/real-enclosing-qualified-project-type")
            class ProjectScope {
                operator fun Map<String, R>.invoke(path: String) = path.length
                fun use(call: Map<String, () -> Int>) = call("/real-project-type-not-parameter")
                fun same(call: Map<String, R>) = call("/shadowed-project-type-not-parameter")
            }
            class ContravariantFunctionElements {
                operator fun MutableList<in () -> Int>.invoke(path: String) = path.length
                fun any(call: MutableList<Any>) = call("/shadowed-in-function-on-any-elements")
                fun nullable(call: MutableList<(() -> Int)?>) = call("/shadowed-in-function-on-nullable-function-elements")
                fun same(call: MutableList<() -> Int>) = call("/shadowed-in-function-on-function-elements")
                fun wider(call: MutableList<() -> Number>) = call("/shadowed-in-function-on-wider-result")
                fun text(call: MutableList<String>) = call("/real-in-function-on-text-elements")
                fun other(call: MutableList<() -> String>) = call("/real-in-function-on-other-result")
                fun projected(call: MutableList<in () -> Int>) = call("/shadowed-in-function-on-in-function")
            }
            class AnyElementsReceiver {
                operator fun MutableList<Any>.invoke(path: String) = path.length
                fun projected(call: MutableList<in () -> Int>) = call("/real-any-elements-on-in-function")
            }
            class GroupedContravariantFunctionElements {
                operator fun MutableList<in (() -> Int)>.invoke(path: String) = path.length
                fun any(call: MutableList<Any>) = call("/shadowed-in-grouped-function-on-any-elements")
                fun text(call: MutableList<String>) = call("/real-in-grouped-function-on-text-elements")
            }
            class ContravariantReceiverFunctionElements {
                operator fun MutableList<in List<String>.() -> Int>.invoke(path: String) = path.length
                fun any(call: MutableList<Any>) = call("/shadowed-in-receiver-function-on-any-elements")
                fun text(call: MutableList<String>) = call("/real-in-receiver-function-on-text-elements")
            }
            class ContravariantFunctionValues {
                operator fun MutableMap<String, in () -> Int>.invoke(path: String) = path.length
                fun any(call: MutableMap<String, Any>) = call("/shadowed-in-function-on-any-values")
                fun text(call: MutableMap<String, String>) = call("/real-in-function-on-text-values")
            }
            class ContravariantFunctionArray {
                operator fun Array<in () -> Int>.invoke(path: String) = path.length
                fun any(call: Array<Any>) = call("/shadowed-in-function-on-any-array")
            }
            class ContravariantFunctionSet {
                operator fun MutableSet<in () -> Int>.invoke(path: String) = path.length
                fun any(call: MutableSet<Any>) = call("/shadowed-in-function-on-any-set")
            }
            class CovariantFunctionElements {
                operator fun MutableList<out () -> Number>.invoke(path: String) = path.length
                fun narrower(call: MutableList<() -> Int>) = call("/shadowed-out-function-on-narrower-result")
                fun text(call: MutableList<String>) = call("/real-out-function-on-text-elements")
                fun any(call: MutableList<Any>) = call("/real-out-function-on-any-elements")
            }
            class NestedBound {
                operator fun <R : () -> Int> Map<String, List<R>>.invoke(path: String) = path.length
                fun text(call: Map<String, List<String>>) = call("/real-nested-bound-on-text-elements")
                fun same(call: Map<String, List<() -> Int>>) = call("/shadowed-nested-bound-on-function-elements")
                fun nothing(call: Map<String, List<() -> Nothing>>) = call("/shadowed-nested-bound-on-nothing-result")
            }
            class NestedBoundProperty(val call: Map<String, List<String>>) {
                operator fun <R : () -> Int> Map<String, List<R>>.invoke(path: String) = path.length
                fun use() = call("/real-nested-bound-constructor-property")
            }
            class NestedBoundBody {
                val call: Map<String, List<String>> = emptyMap()
                operator fun <R : () -> Int> Map<String, List<R>>.invoke(path: String) = path.length
                fun use() = call("/real-nested-bound-body-property")
            }
            class BoundInBound {
                operator fun <R : () -> Int, T : () -> R> Map<String, T>.invoke(path: String) = path.length
                fun text(call: Map<String, () -> String>) = call("/real-bound-in-bound-on-text-result")
                fun same(call: Map<String, () -> () -> Int>) = call("/shadowed-bound-in-bound-on-function-result")
            }
            class RecursiveBound {
                operator fun <R : () -> R> Map<String, List<R>>.invoke(path: String) = path.length
                fun text(call: Map<String, List<String>>) = call("/real-recursive-bound-on-text-elements")
            }
            class NestedOuter<R> {
                class Nested {
                    operator fun Map<String, R>.invoke(path: String) = path.length
                    fun use(call: Map<String, () -> Int>) = call("/real-nested-class-outer-type-parameter")
                    fun same(call: Map<String, R>) = call("/shadowed-nested-class-project-type")
                }
            }
            class CompanionOuter<R> {
                companion object {
                    operator fun Map<String, R>.invoke(path: String) = path.length
                    fun use(call: Map<String, () -> Int>) = call("/real-companion-outer-type-parameter")
                }
            }
            class ObjectOuter<R> {
                object Holder {
                    operator fun Map<String, R>.invoke(path: String) = path.length
                    fun use(call: Map<String, () -> Int>) = call("/real-object-outer-type-parameter")
                }
            }
            class InterfaceOuter<R> {
                interface Face {
                    operator fun Map<String, R>.invoke(path: String): Int
                    fun use(call: Map<String, () -> Int>) = call("/real-interface-outer-type-parameter")
                }
            }
            class StandardOuter<Int> {
                class Nested {
                    operator fun Map<String, Int>.invoke(path: String) = path.length
                    fun same(call: Map<String, Int>) = call("/shadowed-nested-class-standard-type")
                    fun text(call: Map<String, String>) = call("/real-nested-class-standard-type")
                }
            }
            class InnerOuter<R> {
                inner class Inner {
                    operator fun Map<String, R>.invoke(path: String) = path.length
                    fun use(call: Map<String, R>) = call("/shadowed-inner-class-outer-type-parameter")
                }
            }
            class InvariantContravariantElements {
                operator fun MutableList<MutableList<in () -> Int>>.invoke(path: String) = path.length
                fun any(call: MutableList<MutableList<Any>>) = call("/real-invariant-in-function-on-any-elements")
                fun same(call: MutableList<MutableList<in () -> Int>>) = call("/shadowed-invariant-in-function-on-in-function")
                fun plain(call: MutableList<MutableList<() -> Int>>) = call("/real-invariant-in-function-on-function-elements")
                fun other(call: MutableList<MutableList<in () -> Number>>) = call("/real-invariant-in-function-on-other-in-function")
                fun out(call: MutableList<MutableList<out () -> Int>>) = call("/real-invariant-in-function-on-out-function")
            }
            class CovariantContravariantElements {
                operator fun List<MutableList<in () -> Int>>.invoke(path: String) = path.length
                fun any(call: List<MutableList<Any>>) = call("/shadowed-covariant-in-function-on-any-elements")
                fun text(call: List<MutableList<String>>) = call("/real-covariant-in-function-on-text-elements")
            }
            class ContravariantKeyElements {
                operator fun Map<MutableList<in () -> Int>, String>.invoke(path: String) = path.length
                fun any(call: Map<MutableList<Any>, String>) = call("/real-invariant-key-in-function-on-any-elements")
                fun same(call: Map<MutableList<in () -> Int>, String>) = call("/shadowed-invariant-key-in-function-on-in-function")
            }
            class InvariantAnyElements {
                operator fun MutableList<MutableList<Any>>.invoke(path: String) = path.length
                fun projected(call: MutableList<MutableList<in () -> Int>>) = call("/real-invariant-any-elements-on-in-function")
            }
            class InvariantCovariantElements {
                operator fun MutableList<MutableList<out () -> Number>>.invoke(path: String) = path.length
                fun narrower(call: MutableList<MutableList<() -> Int>>) = call("/real-invariant-out-function-on-narrower-result")
                fun same(call: MutableList<MutableList<out () -> Number>>) = call("/shadowed-invariant-out-function-on-out-function")
            }
            class BoundedScope<R : () -> Int> {
                operator fun Map<String, R>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-enclosing-bound-on-text-values")
                fun same(call: Map<String, R>) = call("/shadowed-enclosing-bound-on-type-parameter")
                fun nothing(call: Map<String, Nothing>) = call("/shadowed-enclosing-bound-on-nothing")
                fun other(call: Map<String, () -> String>) = call("/real-enclosing-bound-on-other-result")
            }
            class NestedBoundedScope<R : () -> Int> {
                operator fun Map<String, List<R>>.invoke(path: String) = path.length
                fun text(call: Map<String, List<String>>) = call("/real-enclosing-nested-bound-on-text-elements")
                inner class Inner {
                    operator fun Map<Int, R>.invoke(path: String) = path.length
                    fun text(call: Map<Int, String>) = call("/real-enclosing-bound-inner-class")
                }
                class Nested {
                    operator fun Map<Int, R>.invoke(path: String) = path.length
                    fun same(call: Map<Int, R>) = call("/shadowed-enclosing-bound-nested-class-project-type")
                    fun text(call: Map<Int, String>) = call("/real-enclosing-bound-nested-class")
                }
            }
            fun Scope<String>.scopedText(call: Map<String, () -> Int>) = call("/real-enclosing-type-argument-text")
            fun Scope<String>.scopedTextSame(call: Map<String, String>) = call("/shadowed-enclosing-type-argument-text")
            fun Scope<Any>.scopedAny(call: Map<String, () -> Int>) = call("/shadowed-enclosing-type-argument-any")
            fun Scope<R>.scopedProject(call: Map<String, () -> Int>) = call("/real-enclosing-type-argument-project")
            fun <T> Scope<T>.scopedGeneric(call: Map<String, T>) = call("/shadowed-enclosing-type-argument-type-parameter")
            fun <R> Scope<R>.scopedNamed(call: Map<String, R>) = call("/shadowed-enclosing-type-argument-named-type-parameter")
            class ScopeTextChild : Scope<String>() {
                fun use(call: Map<String, () -> Int>) = call("/real-enclosing-type-argument-subclass")
                fun same(call: Map<String, String>) = call("/shadowed-enclosing-type-argument-subclass")
            }
            class ScopeNamedChild<R> : Scope<R>() {
                fun same(call: Map<String, R>) = call("/shadowed-enclosing-type-argument-subclass-type-parameter")
            }
            fun scopedWithText(scope: Scope<String>, call: Map<String, () -> Int>) = with(scope) { call("/real-enclosing-type-argument-with") }
            fun scopedWithAny(scope: Scope<Any>, call: Map<String, () -> Int>) = with(scope) { call("/shadowed-enclosing-type-argument-with-any") }
            fun scopedWithChild(scope: ScopeTextChild, call: Map<String, () -> Int>) = with(scope) { call("/real-enclosing-type-argument-with-subclass") }
            fun scopedTwo(a: Scope<String>, b: Scope<() -> Int>, call: Map<String, () -> Int>) =
                with(a) { with(b) { call("/shadowed-enclosing-type-argument-two-receivers") } }
            class LongBoundChain {
                operator fun <A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C) -> C, E : (D) -> D, F : (E) -> E> Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, String>) = call("/real-long-bound-chain-on-text-values")
                fun arity(call: Map<String, () -> Int>) = call("/real-long-bound-chain-on-other-arity")
            }
            """,
        )
        // 함수 자신이나 감싸는 타입의 타입 매개변수 `R`과 이름이 같은 프로젝트 타입이다.
        write("src/main/kotlin/dev/example/feature/R.kt", "package dev.example.feature\nclass R")
        val document = scan(wrappers)

        // 수신 타입의 이름이 맞아도 타입 인자가 맞지 않으면 그 확장 함수는 후보가 아니다: `List<String>`의 확장 함수는
        // `MutableList<Int>` 값을 받지 않는다. `*`, `Any`, 상위 타입(`Number`), `out` 표기, 함수 자신의 타입 매개변수는 받는다.
        // `Comparable<in T>`는 `Comparable<Number>` 값을 `Comparable<Int>`로 받는다. 불변인 자리(`MutableList<E>`, `Map`의 키)는 같은
        // 타입만 받고, nullable 원소는 nullable이 아닌 원소 자리에 들지 못하며, 프로젝트 타입은 `String`이 아니다. 타입 표기를 여러 줄로
        // 쓰거나 끝 쉼표를 붙여도, 이름과 `:` 사이나 `:` 뒤에서 줄을 바꿔도 같은 타입이다. 타입 인자의 타입 인자도 견주고, 불변인
        // 자리에서는 안쪽 타입 인자까지 같아야 한다(`MutableList<List<Number>>`는 `MutableList<List<Int>>`가 아니다).
        // `Comparable`도 그 자리에서는 같은 타입 인자여야 하고, 타입을 묶은 괄호(`List<(Int)>`, `(List<Int>)?`)는 벗기고 읽는다.
        // 괄호는 값의 타입과 확장 함수의 수신 타입 어느 쪽에 있어도(`(String).invoke`, `List<(String)>.invoke`) 뗀 표기와 답이 같다.
        // 묶은 타입의 타입 인자가 함수 타입이어도 벗긴다(`(Map<Int, () -> String>)`) — 함수 타입을 묶은 괄호(`(() -> String)?`)만 남긴다.
        // 수신 타입의 타입 인자가 함수 타입이어도(`Map<String, () -> String>.invoke`), 그 안에 탭이나 줄바꿈이 있어도 확장 함수로 읽는다.
        // 수신 타입 자체가 함수 타입인 확장 함수는 다른 타입의 값을 받지 않는다. 속성의 타입도 매개변수의 타입과 같게 읽는다.
        // 타입 인자인 함수 타입도 견준다: `Map<String, () -> String>`은 `Map<String, String>`이나 매개변수 수, 반환 타입이 다른 함수의
        // 맵을 받지 않고, 반환 타입이 좁거나 `Nothing`인 함수의 맵은 받는다. 함수 타입을 상한으로 둔 타입 매개변수가 있어도
        // (`fun <T : () -> String> Map<String, T>.invoke`) 확장 함수로 읽는다. 그 자리는 상한의 하위 타입만 받는다 — `String`이나 매개변수
        // 수, 반환 타입이 맞지 않는 함수의 맵은 받지 않고, 반환 타입이 좁은 함수의 맵은 불변인 자리(`MutableList<T>`)에서도 받는다.
        // 제네릭 수신 타입을 쓴 함수 타입(`List<String>.() -> Int`)은 `List`가 아니라 함수 타입이다. 매개변수와 반환 타입은 견주지 않지만
        // 함수 타입이라는 것은 알아서, 어느 쪽에 있든 `String` 값과는 맞지 않고 다른 함수 타입, `Any`, `Nothing`과는 맞는다.
        // 프로젝트 타입의 맵(`Map<String, Ticket>`)도 함수의 맵을 받지 않는다.
        // 상한에 쓴 함수 자신의 타입 매개변수(`<R, T : () -> R>`의 `R`)는 같은 이름의 프로젝트 타입(`class R`)이 아니다. 감싸는 타입의
        // 타입 매개변수(`class Scope<R>`)도 같다 — `Scope<() -> Int>`에서는 함수의 맵을 받는다. 한정한 이름과 타입 매개변수가 아닌 `R`은
        // 프로젝트 타입이다. 안쪽에 쓴 타입 매개변수도 함수 타입 상한을 지킨다(`<R : () -> Int> Map<String, List<R>>`는
        // `Map<String, List<String>>`을 받지 않는다). `in` 프로젝션(`MutableList<in () -> Int>`)은 함수 타입이 아니라 그 상위 타입의
        // 자리라 `Any`나 nullable 함수의 리스트를 받고 `String`의 리스트는 받지 않는다. `out` 프로젝션은 하위 타입을 받는다.
        // 값의 타입에 쓴 프로젝션도 같게 읽는다: `MutableList<in () -> Int>` 값은 `MutableList<Any>`의 확장 함수에 들지 못한다.
        // 바깥 타입의 타입 매개변수는 `inner` 클래스에서만 보인다 — 일반 중첩 클래스, 동반 객체, `object`, 중첩 인터페이스 안의 `R`은
        // 프로젝트 타입이다. 불변인 자리의 안쪽(`MutableList<MutableList<in () -> Int>>`)에서는 프로젝션도 같은 표기여야 해서
        // `MutableList<MutableList<Any>>`를 받지 않고, 공변인 자리의 안쪽(`List<MutableList<in () -> Int>>`)에서는 받는다.
        // 감싸는 타입의 타입 매개변수도 함수 타입 상한을 지키고(`class BoundedScope<R : () -> Int>`), 부르는 자리가 그 타입에 준 타입
        // 인자를 알면 그 타입으로 견준다 — `Scope<String>`의 확장 함수, 하위 클래스, `with(scope)` 안에서는 함수의 맵을 받지 않는다.
        // 그 타입 인자가 타입 매개변수면(`fun <T> Scope<T>.…`, `class Child<R> : Scope<R>()`) 정하지 않는다.
        assertEquals(
            listOf(
                "/real-any-elements-on-in-function", "/real-body-property-map-of-functions", "/real-bound-in-bound-on-text-result",
                "/real-bound-other-parameter", "/real-bound-parameter-type-parameter-other-result", "/real-bound-result-project-type",
                "/real-bound-result-qualified-project-type", "/real-bound-result-type-parameter-on-text",
                "/real-bound-result-type-parameter-other-arity", "/real-bounded-function-receiver-other-value",
                "/real-bounded-function-values-on-nullable-function", "/real-bounded-function-values-on-other-result",
                "/real-bounded-function-values-on-text-body-property", "/real-bounded-function-values-on-text-constructor-property",
                "/real-bounded-function-values-on-text-values", "/real-bounded-function-values-other-key", "/real-charsequence-colon-next-line",
                "/real-charsequence-one-line", "/real-companion-outer-type-parameter", "/real-constructor-property-map-of-functions",
                "/real-covariant-in-function-on-text-elements", "/real-enclosing-bound-inner-class", "/real-enclosing-bound-nested-class",
                "/real-enclosing-bound-on-other-result", "/real-enclosing-bound-on-text-values", "/real-enclosing-nested-bound-on-text-elements",
                "/real-enclosing-qualified-project-type", "/real-enclosing-type-argument-project", "/real-enclosing-type-argument-subclass",
                "/real-enclosing-type-argument-text", "/real-enclosing-type-argument-with", "/real-enclosing-type-argument-with-subclass",
                "/real-function-elements-on-text-elements", "/real-function-receiver-other-value", "/real-function-value-receiver",
                "/real-function-values-nullable", "/real-function-values-on-number-values", "/real-function-values-on-other-arity",
                "/real-function-values-on-other-key", "/real-function-values-on-other-parameter-element", "/real-function-values-on-other-result",
                "/real-function-values-on-receiver-function-result-arity", "/real-function-values-on-text-values",
                "/real-function-values-other-parameter", "/real-function-values-wider-result", "/real-grouped-element-receiver",
                "/real-grouped-function-value-receiver", "/real-grouped-list-receiver", "/real-grouped-map-of-functions",
                "/real-grouped-map-of-nullable-functions", "/real-grouped-receiver-grouped-value", "/real-grouped-receiver-plain-value",
                "/real-in-function-on-other-result", "/real-in-function-on-text-elements", "/real-in-function-on-text-values",
                "/real-in-grouped-function-on-text-elements", "/real-in-receiver-function-on-text-elements", "/real-interface-outer-type-parameter",
                "/real-invariant-any-elements-on-in-function", "/real-invariant-bound-other-result", "/real-invariant-comparable-key",
                "/real-invariant-comparable-other", "/real-invariant-comparable-wider", "/real-invariant-function-narrower-result",
                "/real-invariant-in-function-on-any-elements", "/real-invariant-in-function-on-function-elements",
                "/real-invariant-in-function-on-other-in-function", "/real-invariant-in-function-on-out-function",
                "/real-invariant-key-in-function-on-any-elements", "/real-invariant-map-key", "/real-invariant-narrower-nested-element",
                "/real-invariant-narrower-nested-map-key", "/real-invariant-other-nested-element", "/real-invariant-out-function-on-narrower-result",
                "/real-invariant-project-element-on-any", "/real-invariant-supertype-element", "/real-list-of-grouped-maps",
                "/real-long-bound-chain-on-other-arity", "/real-long-bound-chain-on-text-values", "/real-multi-line-function-value-receiver",
                "/real-named-function-value-receiver", "/real-nested-bound-body-property", "/real-nested-bound-constructor-property",
                "/real-nested-bound-on-text-elements", "/real-nested-class-outer-type-parameter", "/real-nested-class-standard-type",
                "/real-nullable-bounded-argument-on-text", "/real-nullable-element", "/real-nullable-function-value-receiver",
                "/real-nullable-receiver-function-on-text", "/real-object-outer-type-parameter", "/real-other-element",
                "/real-other-element-body-property", "/real-other-element-colon-next-line", "/real-other-element-constructor-property",
                "/real-other-element-local", "/real-other-element-multi-line", "/real-other-element-trailing-comma",
                "/real-other-element-type-next-line", "/real-other-map-key", "/real-other-map-value", "/real-other-map-value-multi-line",
                "/real-other-nested-element", "/real-out-function-on-any-elements", "/real-out-function-on-text-elements",
                "/real-parameter-function-value-receiver", "/real-parenthesized-element", "/real-parenthesized-list",
                "/real-parenthesized-nullable-list", "/real-parenthesized-other-element", "/real-parenthesized-whole-type",
                "/real-plain-map-of-functions", "/real-plain-property-map-of-functions", "/real-plain-receiver-grouped-value",
                "/real-plain-receiver-plain-value", "/real-project-element-on-int", "/real-project-element-on-string",
                "/real-project-type-not-parameter", "/real-project-values-on-function", "/real-project-values-on-receiver-function",
                "/real-receiver-function-on-nullable-receiver-function", "/real-receiver-function-on-text-values",
                "/real-recursive-bound-on-text-elements", "/real-suspend-function-on-text-values", "/real-tabbed-function-value-receiver",
                "/real-tabbed-receiver", "/real-text-values-on-function-values", "/real-text-values-on-receiver-function",
                "/real-two-parameter-bound-on-other-arity", "/real-two-parameter-bound-other-key",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a chain of function type bounds does not multiply the receiver type text`() {
        // 앞의 타입 매개변수를 두 번씩 쓰는 상한(`B : (A) -> A`)을 이어 펼치면 표기가 단계마다 곱절이 된다. 한도를 넘으면 안쪽 이름부터
        // `*`로 두고, 바깥 상한이 함수이고 그 반환 타입도 함수라는 것은 남긴다.
        for (levels in listOf(6, 7, 8, 16)) {
            val source = "package demo\noperator fun <${boundChain(levels)}> Map<String, ${'A' + levels - 1}>.invoke(path: String) = path.length\n"
            val function = RouteSourceFile("src/main/kotlin/demo/Chain.kt", isJava = false, isTest = false, source = source).functions.single()

            assertEquals("Map", function.receiverType)
            assertEquals("String", function.receiverArguments.first())
            val bound = function.receiverArguments.last()
            assertTrue(bound.startsWith("$UPPER_BOUND_ARGUMENT((* : ((* : ("), "$levels levels: ${bound.take(40)}")
            assertTrue(bound.contains(") -> * : (("), "$levels levels: ${bound.takeLast(40)}")
            assertTrue(bound.length <= 1024, "$levels levels: the expanded bound is ${bound.length} characters long")
        }
    }

    @Test
    fun `a function type bound over the length limit keeps the bounds of its short branches`() {
        // `F`의 매개변수 쪽 가지는 `E`를 아홉 번 써 한도를 넘는다. 그 가지의 안쪽 이름만 `*`로 두고 반환 타입 `A`의 상한은 끝까지 펼친다.
        for (maps in listOf(4, 5)) {
            val parameters = "A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C, C, C) -> C, " +
                "E : (${List(maps) { "Map<String, List<D>>" }.joinToString()}) -> D, " +
                "F : (Triple<Triple<E, E, E>, Triple<E, E, E>, Triple<E, E, E>>) -> A"
            val source = "package demo\noperator fun <$parameters> Map<String, F>.invoke(path: String) = path.length\n"
            val function = RouteSourceFile("src/main/kotlin/demo/Budget.kt", isJava = false, isTest = false, source = source).functions.single()

            val bound = function.receiverArguments.last()
            assertTrue(bound.startsWith("$UPPER_BOUND_ARGUMENT((Triple<Triple<"), "$maps maps: ${bound.take(40)}")
            assertTrue(bound.endsWith(">>) -> * : (() -> Int))"), "$maps maps: ${bound.takeLast(40)}")
            assertTrue(bound.contains("* : ((Map<String, List<"), "$maps maps: no parameter branch is expanded")
            assertTrue(bound.length <= 1024, "$maps maps: the expanded bound is ${bound.length} characters long")
        }
    }

    @Test
    fun `a return type bound a little over its share keeps its function shape`() {
        // 반환 타입 `A`의 상한이 `D` 아홉 개와 고르게 나눈 몫보다 조금 길다. 이름마다 상한을 한 단계 적을 길이를 먼저 잡으므로 `A`는 남는다.
        for (count in listOf(10, 11)) {
            val texts = List(count) { "String" }.joinToString()
            val parameters = "A : ($texts) -> Int, D : (A) -> A, F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> A"
            val source = "package demo\noperator fun <$parameters> Map<String, F>.invoke(path: String) = path.length\n"
            val function = RouteSourceFile("src/main/kotlin/demo/Share.kt", isJava = false, isTest = false, source = source).functions.single()

            val bound = function.receiverArguments.last()
            assertTrue(bound.startsWith("$UPPER_BOUND_ARGUMENT((Triple<Triple<* : ((*"), "$count parameters: ${bound.take(40)}")
            assertTrue(bound.endsWith(">>) -> * : (($texts) -> Int))"), "$count parameters: ${bound.takeLast(40)}")
            assertTrue(bound.length <= 1024, "$count parameters: the expanded bound is ${bound.length} characters long")
        }
    }

    @Test
    fun `a function type bound within the length limit is expanded in full`() {
        // `D` 아홉 개는 한 단계만 적어도 다 적은 것이다. 남은 길이는 더 펼칠 것이 있는 반환 타입 `R`이 쓴다 — `R : () -> A`의 `A`까지 남는다.
        for ((count, length) in listOf(9 to 852, 10 to 924, 11 to 996)) {
            val texts = List(count) { "String" }.joinToString()
            val parameters = "A : () -> Int, R : () -> A, D : ($texts) -> Int, F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> R"
            val source = "package demo\noperator fun <$parameters> Map<String, F>.invoke(path: String) = path.length\n"
            val function = RouteSourceFile("src/main/kotlin/demo/Nested.kt", isJava = false, isTest = false, source = source).functions.single()

            val bound = function.receiverArguments.last()
            assertEquals(9, bound.split("$UPPER_BOUND_ARGUMENT(($texts) -> Int)").size - 1, "$count parameters: $bound")
            assertTrue(bound.endsWith(">>) -> * : (() -> * : (() -> Int)))"), "$count parameters: ${bound.takeLast(40)}")
            assertEquals(length, bound.length, "$count parameters")
        }
        // 한도를 넘으면 매개변수 쪽 `D`부터 `*`로 둔다. 반환 타입의 상한은 끝까지 남는다.
        for (count in listOf(12, 13, 14)) {
            val texts = List(count) { "String" }.joinToString()
            val parameters = "A : () -> Int, R : () -> A, D : ($texts) -> Int, F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> R"
            val source = "package demo\noperator fun <$parameters> Map<String, F>.invoke(path: String) = path.length\n"
            val function = RouteSourceFile("src/main/kotlin/demo/Nested.kt", isJava = false, isTest = false, source = source).functions.single()

            val bound = function.receiverArguments.last()
            assertTrue(bound.endsWith(">>) -> * : (() -> * : (() -> Int)))"), "$count parameters: ${bound.takeLast(40)}")
            assertTrue(bound.length <= 1024, "$count parameters: the expanded bound is ${bound.length} characters long")
        }
    }

    /** `A : () -> Int, B : (A) -> A, C : (B) -> B, …`로 [levels]단계까지 이은 타입 매개변수 목록이다. */
    private fun boundChain(levels: Int): String =
        (0 until levels).joinToString { index -> if (index == 0) "A : () -> Int" else "${'A' + index} : (${'A' + index - 1}) -> ${'A' + index - 1}" }

    @Test
    fun `a long chain of function type bounds still tells a function from other values`() {
        val wrappers = shadowingWrappers()
        val names = mapOf(6 to "six", 7 to "seven", 8 to "eight", 16 to "sixteen")
        // 한도 안에서 맞는 값은 `(Any?) -> (Any?) -> … -> () -> Int`다: 단계마다 매개변수 하나를 받고 앞 단계의 함수를 돌려준다.
        fun matching(levels: Int): String = (1 until levels).fold("() -> Int") { result, _ -> "(Any?) -> ($result)" }
        write(
            "src/main/kotlin/dev/example/feature/Chains.kt",
            "package dev.example.feature\nimport dev.example.net.call\n" + names.entries.joinToString("\n") { (levels, name) ->
                """
                class Chain$levels {
                    operator fun <${boundChain(levels)}> Map<String, ${'A' + levels - 1}>.invoke(path: String) = path.length
                    fun text(call: Map<String, String>) = call("/real-$name-bounds-on-text-values")
                    fun arity(call: Map<String, () -> Int>) = call("/real-$name-bounds-on-other-arity")
                    fun result(call: Map<String, (Any) -> String>) = call("/real-$name-bounds-on-text-result")
                    fun second(call: Map<String, (Any?) -> ((Any?, Any?) -> Int)>) = call("/real-$name-bounds-on-other-result-arity")
                    fun matching(call: Map<String, ${matching(levels)}>) = call("/shadowed-$name-bounds")
                }
                class Enclosing$levels<${boundChain(levels)}> {
                    operator fun Map<String, ${'A' + levels - 1}>.invoke(path: String) = path.length
                    fun text(call: Map<String, String>) = call("/real-$name-enclosing-bounds-on-text-values")
                    fun arity(call: Map<String, () -> Int>) = call("/real-$name-enclosing-bounds-on-other-arity")
                    fun same(call: Map<String, ${'A' + levels - 1}>) = call("/shadowed-$name-enclosing-bounds")
                }
                """.trimIndent()
            },
        )
        val document = scan(wrappers)

        // 상한을 몇 단계로 이었든 바깥 상한은 매개변수 하나를 받아 함수를 돌려주는 함수다. `String`의 맵, 매개변수 없는 함수의 맵,
        // `String`을 돌려주는 함수의 맵은 그 확장 함수에 들지 못한다.
        assertEquals(
            names.values.flatMap { name ->
                listOf(
                    "/real-$name-bounds-on-other-arity", "/real-$name-bounds-on-other-result-arity", "/real-$name-bounds-on-text-result",
                    "/real-$name-bounds-on-text-values", "/real-$name-enclosing-bounds-on-other-arity", "/real-$name-enclosing-bounds-on-text-values",
                )
            }.sorted(),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a type parameter in the value's type is not an import alias or a type of the same name`() {
        val wrappers = shadowingWrappers()
        // 함수와 클래스의 타입 매개변수 `T`와 이름이 같은 표준 타입 별칭이 있다. `T`를 선언하지 않은 자리의 `T`만 그 별칭(`Int`)이다.
        write(
            "src/main/kotlin/dev/example/feature/Alias.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            import kotlin.Int as T
            open class Scope<R> { operator fun Map<String, R>.invoke(path: String) = path.length }
            fun <T : () -> String> Scope<() -> String>.bounded(call: Map<String, T>) = call("/shadowed-value-type-parameter")
            fun <T : () -> String> Scope<() -> Any>.wider(call: Map<String, T>) = call("/shadowed-value-type-parameter-on-wider-result")
            fun <T : () -> String> Scope<T>.same(call: Map<String, T>) = call("/shadowed-value-type-parameter-as-type-argument")
            fun <T : () -> String> Scope<Any>.any(call: Map<String, T>) = call("/shadowed-value-type-parameter-on-any")
            fun <T : () -> String> Scope<(() -> String)?>.nullable(call: Map<String, T?>) = call("/shadowed-nullable-value-type-parameter")
            fun <T : () -> String> Scope<List<() -> String>>.nested(call: Map<String, List<T>>) = call("/shadowed-nested-value-type-parameter")
            fun <T : () -> String> Scope<String>.text(call: Map<String, T>) = call("/real-value-type-parameter-on-text")
            fun <T : () -> Any> Scope<() -> String>.narrower(call: Map<String, T>) = call("/real-value-type-parameter-on-narrower-result")
            fun <T : () -> String> Scope<() -> String>.notNull(call: Map<String, T?>) = call("/real-nullable-value-type-parameter")
            fun <T : () -> String> Scope<() -> String>.list(call: Map<String, List<T>>) = call("/real-nested-value-type-parameter")
            fun <T : () -> String> Scope<MutableList<() -> String>>.invariant(call: Map<String, MutableList<T>>) =
                call("/real-value-type-parameter-in-invariant-list")
            fun <T : () -> String> Scope<(String) -> String>.arity(call: Map<String, T>) = call("/real-value-type-parameter-other-arity")
            fun Scope<T>.alias(call: Map<String, T>) = call("/shadowed-alias-not-type-parameter")
            fun Scope<String>.aliasText(call: Map<String, T>) = call("/real-alias-not-type-parameter")
            fun Scope<() -> String>.aliasFunction(call: Map<String, T>) = call("/real-alias-not-type-parameter-on-function")
            class Sub<T : () -> String> : Scope<() -> String>() { fun use(call: Map<String, T>) = call("/shadowed-class-value-type-parameter") }
            class TextSub<T : () -> String> : Scope<String>() { fun use(call: Map<String, T>) = call("/real-class-value-type-parameter-on-text") }
            class AliasSub : Scope<T>() { fun use(call: Map<String, T>) = call("/shadowed-class-alias-not-type-parameter") }
            class AliasTextSub : Scope<String>() { fun use(call: Map<String, T>) = call("/real-class-alias-not-type-parameter") }
            fun <T : () -> String> scoped(scope: Scope<() -> String>, call: Map<String, T>) = with(scope) { call("/shadowed-value-type-parameter-with") }
            fun <T : () -> String> scopedText(scope: Scope<String>, call: Map<String, T>) = with(scope) { call("/real-value-type-parameter-with-text") }
            fun scopedAlias(scope: Scope<T>, call: Map<String, T>) = with(scope) { call("/shadowed-alias-not-type-parameter-with") }
            fun scopedAliasText(scope: Scope<String>, call: Map<String, T>) = with(scope) { call("/real-alias-not-type-parameter-with") }
            """,
        )
        // 감싸는 클래스의 타입 매개변수 `R`과 이름이 같은 별칭이다. 속성의 타입에 쓴 `R`도 그 클래스의 것이다.
        write(
            "src/main/kotlin/dev/example/feature/enclosing/Enclosing.kt",
            """
            package dev.example.feature.enclosing
            import dev.example.net.call
            import kotlin.Boolean as R
            class Calls<R : () -> Int> {
                operator fun Map<String, R>.invoke(path: String) = path.length
                fun use(call: Map<String, R>) = call("/shadowed-enclosing-value-type-parameter")
                fun <R : () -> String> own(call: Map<String, R>) = call("/real-own-type-parameter-before-enclosing")
                inner class Inner { fun use(call: Map<String, R>) = call("/shadowed-enclosing-value-type-parameter-inner") }
                class Nested { fun use(calls: Calls<() -> Int>, call: Map<String, R>) = with(calls) { call("/real-nested-class-alias-not-type-parameter") } }
            }
            class Holder<R : () -> Int>(val call: Map<String, R>) {
                operator fun Map<String, R>.invoke(path: String) = path.length
                fun use() = call("/shadowed-constructor-property-type-parameter")
            }
            class TextHolder<R : () -> Int>(val call: Map<String, R>) {
                operator fun Map<String, String>.invoke(path: String) = path.length
                fun use() = call("/real-constructor-property-type-parameter-on-text")
            }
            class BodyHolder<R : () -> Int> {
                val call: Map<String, R> = emptyMap()
                operator fun Map<String, () -> Any>.invoke(path: String) = path.length
                fun use() = call("/shadowed-body-property-type-parameter")
            }
            class OtherBodyHolder<R : () -> Int> {
                val call: Map<String, R> = emptyMap()
                operator fun Map<String, () -> String>.invoke(path: String) = path.length
                fun use() = call("/real-body-property-type-parameter-on-other-result")
            }
            class AliasHolder(val call: Map<String, R>) {
                operator fun Map<String, R>.invoke(path: String) = path.length
                fun use() = call("/shadowed-constructor-property-alias")
            }
            class AliasTextHolder(val call: Map<String, R>) {
                operator fun Map<String, String>.invoke(path: String) = path.length
                fun use() = call("/real-constructor-property-alias-on-text")
            }
            """,
        )
        // 래퍼를 별표로 import해 같은 패키지의 최상위 확장 `invoke`가 먼저다. `T`는 `String`의 별칭이면서 타입 매개변수 이름이다.
        write(
            "src/main/kotlin/dev/example/feature/star/Star.kt",
            """
            package dev.example.feature.star
            import dev.example.net.*
            import kotlin.String as T
            operator fun Map<Long, T>.invoke(path: T) = path.length
            operator fun List<() -> Number>.invoke(path: T, extra: Int = 0) = path.length
            fun alias(call: Map<Long, T>) = call("/shadowed-alias-values")
            fun <T : () -> Long> bounded(call: Map<Long, T>) = call("/real-bounded-values-on-alias-values")
            fun <T : () -> Long> elements(call: List<T>) = call("/shadowed-bounded-elements")
            fun <T : () -> Long> mutable(call: MutableList<out T>) = call("/shadowed-projected-bounded-elements")
            fun <T : () -> Any> wider(call: List<T>) = call("/real-wider-bounded-elements")
            fun <T : () -> Long> local() { val call: Map<Long, T> = emptyMap(); call("/real-local-bounded-values") }
            fun <T : () -> Long> localElements() { val call: List<T> = emptyList(); call("/shadowed-local-bounded-elements") }
            fun <T : (kotlin.String) -> Long> direct(call: T) = call("/shadowed-bounded-value")
            fun <T> constrained(call: List<T>) where T : () -> Long = call("/shadowed-constrained-elements")
            fun <A : () -> Long, B : (A) -> A> chain(call: List<B>) = call("/real-chained-bound-other-arity")
            fun <A : () -> Long, B : () -> A> chainResult(call: List<B>) = call("/real-chained-bound-other-result")
            fun <A : () -> Long, B : () -> A> chainNested(call: List<() -> B>) = call("/real-chained-bound-in-function")
            class Box<T : () -> Long> {
                fun use(call: Map<Long, T>) = call("/real-class-bounded-values")
                fun <U : T> chained(call: List<U>) = call("/shadowed-type-parameter-bound-elements")
                class Nested { fun use(call: Map<Long, T>) = call("/shadowed-nested-class-alias-values") }
                inner class Inner { fun use(call: Map<Long, T>) = call("/real-inner-class-bounded-values") }
                companion object { fun use(call: Map<Long, T>) = call("/shadowed-companion-alias-values") }
                fun local() { class Local { fun use(call: Map<Long, T>) = call("/real-local-class-bounded-values") } }
                fun anonymous() = object { fun use(call: Map<Long, T>) = call("/real-anonymous-object-bounded-values") }
            }
            fun <T : () -> Long> outer() {
                fun inner(call: Map<Long, T>) = call("/real-local-function-bounded-values")
                class Local { fun use(call: List<T>) = call("/shadowed-local-class-bounded-elements") }
            }
            """,
        )
        // 타입 매개변수 `V`와 이름이 같은 프로젝트 타입이다.
        write(
            "src/main/kotlin/dev/example/feature/named/Named.kt",
            """
            package dev.example.feature.named
            import dev.example.net.call
            class V
            open class Scope<R> { operator fun Map<String, R>.invoke(path: String) = path.length }
            fun <V : () -> String> Scope<() -> String>.bounded(call: Map<String, V>) = call("/shadowed-value-type-parameter-not-project-type")
            fun <V : () -> String> Scope<MutableList<() -> String>>.invariant(call: Map<String, MutableList<V>>) =
                call("/real-value-type-parameter-not-project-type-in-invariant-list")
            fun Scope<V>.project(call: Map<String, V>) = call("/shadowed-project-type-not-type-parameter")
            fun Scope<String>.projectText(call: Map<String, V>) = call("/real-project-type-not-type-parameter-on-text")
            """,
        )
        val document = scan(wrappers)

        // 값을 선언한 자리에서 보이는 타입 매개변수는 같은 이름의 import 별칭이나 프로젝트 타입보다 먼저다. 함수 타입을 상한으로 둔 것은
        // 그 상한의 상위 타입에만 든다 — `T : () -> String`의 `Map<String, T>`는 `Map<String, () -> Any>`의 확장 함수에 들고
        // `Map<String, String>`이나 `Map<String, (String) -> String>`의 것에는 들지 못한다. 타입 매개변수는 다른 타입과 같은 타입이 아니어서
        // 불변인 자리(`MutableList<T>`)에서는 상한과 같은 함수 타입의 리스트도 아니다. 바깥 타입의 타입 매개변수는 `inner` 클래스, 지역
        // 클래스, 익명 객체에서 보이고 일반 중첩 클래스와 동반 객체에서는 보이지 않아, 거기서는 별칭이다.
        assertEquals(
            listOf(
                "/real-alias-not-type-parameter", "/real-alias-not-type-parameter-on-function", "/real-alias-not-type-parameter-with",
                "/real-anonymous-object-bounded-values", "/real-body-property-type-parameter-on-other-result", "/real-bounded-values-on-alias-values",
                "/real-chained-bound-in-function", "/real-chained-bound-other-arity", "/real-chained-bound-other-result",
                "/real-class-alias-not-type-parameter", "/real-class-bounded-values", "/real-class-value-type-parameter-on-text",
                "/real-constructor-property-alias-on-text", "/real-constructor-property-type-parameter-on-text", "/real-inner-class-bounded-values",
                "/real-local-bounded-values", "/real-local-class-bounded-values", "/real-local-function-bounded-values",
                "/real-nested-class-alias-not-type-parameter", "/real-nested-value-type-parameter", "/real-nullable-value-type-parameter",
                "/real-own-type-parameter-before-enclosing", "/real-project-type-not-type-parameter-on-text",
                "/real-value-type-parameter-in-invariant-list", "/real-value-type-parameter-not-project-type-in-invariant-list",
                "/real-value-type-parameter-on-narrower-result", "/real-value-type-parameter-on-text", "/real-value-type-parameter-other-arity",
                "/real-value-type-parameter-with-text", "/real-wider-bounded-elements",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a projection that repeats the declared variance of a type parameter names the same type`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class ProjectedElements {
                operator fun MutableList<List<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<List<() -> Int>>) = call("/shadowed-plain-elements-on-out-elements")
                fun same(call: MutableList<List<out () -> Int>>) = call("/shadowed-out-elements-on-out-elements")
                fun wider(call: MutableList<List<() -> Number>>) = call("/real-wider-elements-on-out-elements")
                fun widerOut(call: MutableList<List<out () -> Number>>) = call("/real-wider-out-elements-on-out-elements")
                fun mutable(call: MutableList<MutableList<() -> Int>>) = call("/real-mutable-elements-on-out-elements")
            }
            class PlainElements {
                operator fun MutableList<List<() -> Int>>.invoke(path: String) = path.length
                fun projected(call: MutableList<List<out () -> Int>>) = call("/shadowed-out-elements-on-plain-elements")
                fun same(call: MutableList<List<() -> Int>>) = call("/shadowed-plain-elements-on-plain-elements")
                fun wider(call: MutableList<List<out () -> Number>>) = call("/real-wider-out-elements-on-plain-elements")
            }
            class ProjectedMutableElements {
                operator fun MutableList<MutableList<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<MutableList<() -> Int>>) = call("/real-plain-mutable-elements-on-out-elements")
                fun same(call: MutableList<MutableList<out () -> Int>>) = call("/shadowed-out-mutable-elements-on-out-elements")
            }
            class PlainMutableElements {
                operator fun MutableList<MutableList<() -> Int>>.invoke(path: String) = path.length
                fun projected(call: MutableList<MutableList<out () -> Int>>) = call("/real-out-mutable-elements-on-plain-elements")
            }
            class ProjectedMapValues {
                operator fun MutableList<Map<String, out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Map<String, () -> Int>>) = call("/shadowed-plain-values-on-out-values")
                fun wider(call: MutableList<Map<String, () -> Number>>) = call("/real-wider-values-on-out-values")
                fun mutable(call: MutableList<MutableMap<String, () -> Int>>) = call("/real-mutable-map-on-out-values")
            }
            class ProjectedMapKeys {
                operator fun MutableList<Map<out () -> Int, String>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Map<() -> Int, String>>) = call("/real-plain-keys-on-out-keys")
                fun same(call: MutableList<Map<out () -> Int, String>>) = call("/shadowed-out-keys-on-out-keys")
            }
            class PlainSets {
                operator fun MutableList<Set<() -> Int>>.invoke(path: String) = path.length
                fun projected(call: MutableList<Set<out () -> Int>>) = call("/shadowed-out-set-on-plain-set")
                fun mutable(call: MutableList<MutableSet<out () -> Int>>) = call("/real-out-mutable-set-on-plain-set")
            }
            class ProjectedSequences {
                operator fun MutableList<Sequence<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Sequence<() -> Int>>) = call("/shadowed-plain-sequence-on-out-sequence")
            }
            class ProjectedCollections {
                operator fun MutableList<Collection<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Collection<() -> Int>>) = call("/shadowed-plain-collection-on-out-collection")
                fun iterable(call: MutableList<Iterable<() -> Int>>) = call("/real-iterable-on-out-collection")
            }
            class PlainIterables {
                operator fun MutableList<Iterable<() -> Int>>.invoke(path: String) = path.length
                fun projected(call: MutableList<Iterable<out () -> Int>>) = call("/shadowed-out-iterable-on-plain-iterable")
            }
            class ProjectedPairs {
                operator fun MutableList<Pair<out () -> Int, () -> Int>>.invoke(path: String) = path.length
                fun other(call: MutableList<Pair<() -> Int, out () -> Int>>) = call("/shadowed-pair-other-out-slot")
            }
            class ProjectedTriples {
                operator fun MutableList<Triple<out () -> Int, String, out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Triple<() -> Int, String, () -> Int>>) = call("/shadowed-plain-triple-on-out-triple")
            }
            class ContravariantComparables {
                operator fun MutableList<Comparable<in () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableList<Comparable<() -> Int>>) = call("/shadowed-plain-comparable-on-in-comparable")
                fun wider(call: MutableList<Comparable<() -> Number>>) = call("/real-wider-comparable-on-in-comparable")
            }
            class PlainComparables {
                operator fun MutableList<Comparable<() -> Int>>.invoke(path: String) = path.length
                fun projected(call: MutableList<Comparable<in () -> Int>>) = call("/shadowed-in-comparable-on-plain-comparable")
            }
            class ProjectedMutableMapValues {
                operator fun MutableMap<String, List<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: MutableMap<String, List<() -> Int>>) = call("/shadowed-plain-elements-in-mutable-map")
            }
            class ProjectedArrayElements {
                operator fun Array<List<out () -> Int>>.invoke(path: String) = path.length
                fun plain(call: Array<List<() -> Int>>) = call("/shadowed-plain-elements-in-array")
                fun wider(call: Array<List<() -> Number>>) = call("/real-wider-elements-in-array")
            }
            class NestedProjectedElements {
                operator fun MutableList<List<List<out () -> Int>>>.invoke(path: String) = path.length
                fun plain(call: MutableList<List<List<() -> Int>>>) = call("/shadowed-plain-nested-elements")
                fun projected(call: MutableList<List<out List<out () -> Int>>>) = call("/shadowed-out-nested-elements")
            }
            class ProjectedParameterElements {
                operator fun MutableList<List<(List<out () -> Int>) -> Unit>>.invoke(path: String) = path.length
                fun plain(call: MutableList<List<(List<() -> Int>) -> Unit>>) = call("/shadowed-plain-elements-in-parameter")
            }
            class TopProjectedElements {
                operator fun List<out () -> Int>.invoke(path: String) = path.length
                fun plain(call: List<() -> Int>) = call("/shadowed-plain-list-on-out-list")
                fun mutable(call: MutableList<() -> Int>) = call("/shadowed-mutable-list-on-out-list")
                fun wider(call: List<() -> Number>) = call("/real-wider-list-on-out-list")
            }
            class TopPlainElements {
                operator fun List<() -> Int>.invoke(path: String) = path.length
                fun projected(call: List<out () -> Int>) = call("/shadowed-out-list-on-plain-list")
                fun mutable(call: MutableList<out () -> Int>) = call("/shadowed-out-mutable-list-on-plain-list")
            }
            """,
        )
        val document = scan(wrappers)

        // `List<out E>`처럼 타입 매개변수를 `out`으로 선언한 자리에 다시 쓴 `out`은 뜻을 바꾸지 않는다 — `List<out () -> Int>`와
        // `List<() -> Int>`는 같은 타입이라 불변인 자리의 안쪽에서도 서로 받는다(`Set`, `Collection`, `Iterable`, `Sequence`, `Pair`,
        // `Triple`, `Map`의 값, `Comparable`의 `in`도 같다). 불변으로 선언한 자리(`MutableList`, `MutableSet`, `Map`의 키)의 프로젝션은
        // 다른 타입이고, 프로젝션을 벗긴 안쪽 타입이 다르면(`() -> Number`) 받지 않는다.
        assertEquals(
            listOf(
                "/real-iterable-on-out-collection", "/real-mutable-elements-on-out-elements", "/real-mutable-map-on-out-values",
                "/real-out-mutable-elements-on-plain-elements", "/real-out-mutable-set-on-plain-set", "/real-plain-keys-on-out-keys",
                "/real-plain-mutable-elements-on-out-elements", "/real-wider-comparable-on-in-comparable", "/real-wider-elements-in-array",
                "/real-wider-elements-on-out-elements", "/real-wider-list-on-out-list", "/real-wider-out-elements-on-out-elements",
                "/real-wider-out-elements-on-plain-elements", "/real-wider-values-on-out-values",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a value whose type is a type parameter is called through its function type bound`() {
        val wrappers = shadowingWrappers()
        // 값의 타입이 타입 매개변수면 그 값은 상한인 함수 타입의 `invoke`로 부른다. 상한이 호출의 인자를 받지 못하면(`() -> String`,
        // `(String, String) -> String`, `(Int) -> String`에 `call("/path")`) 래퍼 호출이다. 같은 이름의 import 별칭(`Boolean`)이나 타입
        // 선언(`class T`)이 있어도 같다.
        write(
            "src/main/kotlin/dev/example/bound/Bound.kt",
            """
            package dev.example.bound
            import dev.example.net.call
            import kotlin.Boolean as T
            fun <T : () -> String> none(call: T) = call("/real-bound-without-parameters")
            fun <T : (String, String) -> String> two(call: T) = call("/real-bound-with-two-parameters")
            fun <T : (String, String) -> String> both(call: T) = call("/shadowed-bound-with-two-parameters", "POST")
            fun <T : (Int) -> String> number(call: T) = call("/real-bound-with-number-parameter")
            fun <T : (List<String>) -> String> list(call: T) = call("/real-bound-with-list-parameter")
            fun <T : (() -> String) -> String> function(call: T) = call("/real-bound-with-function-parameter")
            fun <T : (String) -> String> text(call: T) = call("/shadowed-bound-with-text-parameter")
            fun <T : (Any?) -> String> any(call: T) = call("/shadowed-bound-with-any-parameter")
            fun <T : (CharSequence) -> String> wider(call: T) = call("/shadowed-bound-with-wider-parameter")
            fun <T : () -> String> local(make: () -> T) { val call: T = make(); call("/real-local-bound-without-parameters") }
            fun <T : (String) -> String> localText(make: () -> T) { val call: T = make(); call("/shadowed-local-bound-with-text-parameter") }
            class Holder<T : () -> String>(val call: T) {
                fun use() = call("/real-property-bound-without-parameters")
                inner class Inner { fun use() = call("/real-inner-property-bound-without-parameters") }
            }
            class TextHolder<T : (String) -> String>(val call: T) { fun use() = call("/shadowed-property-bound-with-text-parameter") }
            """,
        )
        write(
            "src/main/kotlin/dev/example/named/Named.kt",
            """
            package dev.example.named
            import dev.example.net.call
            class T
            fun <T : () -> String> none(call: T) = call("/real-bound-before-type-of-the-same-name")
            fun <T : (String) -> String> text(call: T) = call("/shadowed-bound-before-type-of-the-same-name")
            class Holder<T : (Int) -> String>(val call: T) { fun use() = call("/real-property-bound-before-type-of-the-same-name") }
            class TextHolder<T : (String) -> String>(val call: T) { fun use() = call("/shadowed-property-bound-before-type-of-the-same-name") }
            fun plain(call: T) = call("/real-type-of-the-same-name-without-invoke")
            """,
        )
        // 상한이 인자를 받지 못해도 함수 타입의 값을 받는 확장 `invoke`가 보이면 그 함수로 부른다 — 수신 타입이 `Any`, 함수 타입,
        // 함수 타입을 상한으로 둔 타입 매개변수, `Function0<String>`일 때다. 다른 타입의 확장 함수, 인자 수가 다른 확장 함수, 보이지 않는
        // 확장 함수는 아니다.
        write(
            "src/main/kotlin/dev/example/extension/Extension.kt",
            """
            package dev.example.extension
            import dev.example.net.call
            class Ticket
            class OnAny {
                operator fun Any.invoke(path: String) = path.length
                fun <T : () -> String> use(call: T) = call("/shadowed-bound-without-parameters-on-any-extension")
            }
            class OnNullableAny {
                operator fun Any?.invoke(path: String) = path.length
                fun <T> use(call: T) = call("/shadowed-unbounded-type-parameter-on-any-extension")
            }
            class OnFunction {
                operator fun (() -> String).invoke(path: String) = path.length
                fun <T : () -> String> use(call: T) = call("/shadowed-bound-without-parameters-on-function-extension")
                fun texts(call: List<String>) = call("/real-texts-on-function-extension")
            }
            class OnBoundedReceiver {
                operator fun <F : () -> String> F.invoke(path: String) = path.length
                fun <T : () -> String> use(call: T) = call("/shadowed-bound-without-parameters-on-bounded-receiver")
            }
            class OnFunctionInterface {
                operator fun Function0<String>.invoke(path: String) = path.length
                fun <T : () -> String> use(call: T) = call("/shadowed-bound-without-parameters-on-function-interface")
            }
            class OnOtherTypes {
                operator fun String.invoke(path: String) = path.length
                operator fun List<String>.invoke(path: String) = path.length
                operator fun Ticket.invoke(path: String) = path.length
                operator fun (() -> String).invoke(path: String, other: String) = path.length
                fun <T : () -> String> use(call: T) = call("/real-bound-without-parameters-on-other-extensions")
            }
            class Elsewhere { operator fun (() -> String).invoke(path: String) = path.length }
            class OutOfScope { fun <T : () -> String> use(call: T) = call("/real-bound-without-parameters-out-of-extension-scope") }
            fun <T : () -> String> Elsewhere.inScope(call: T) = call("/shadowed-bound-without-parameters-in-extension-scope")
            """,
        )
        write(
            "src/main/kotlin/dev/example/star/Star.kt",
            """
            package dev.example.star
            import dev.example.net.*
            operator fun (() -> String).invoke(path: String) = path.length
            fun <T : () -> String> use(call: T) = call("/shadowed-bound-without-parameters-on-package-extension")
            fun texts(call: List<String>) = call("/real-texts-on-package-function-extension")
            """,
        )
        write(
            "src/main/kotlin/dev/example/explicit/Explicit.kt",
            """
            package dev.example.explicit
            import dev.example.net.call
            operator fun (() -> String).invoke(path: String) = path.length
            fun <T : () -> String> use(call: T) = call("/real-bound-without-parameters-before-package-extension")
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-bound-before-type-of-the-same-name", "/real-bound-with-function-parameter", "/real-bound-with-list-parameter",
                "/real-bound-with-number-parameter", "/real-bound-with-two-parameters", "/real-bound-without-parameters",
                "/real-bound-without-parameters-before-package-extension", "/real-bound-without-parameters-on-other-extensions",
                "/real-bound-without-parameters-out-of-extension-scope", "/real-inner-property-bound-without-parameters",
                "/real-local-bound-without-parameters", "/real-property-bound-before-type-of-the-same-name",
                "/real-property-bound-without-parameters", "/real-texts-on-function-extension", "/real-texts-on-package-function-extension",
                "/real-type-of-the-same-name-without-invoke",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a bound of an outer type parameter is read where it is declared`() {
        val wrappers = shadowingWrappers()
        // `R : () -> T`의 `T`는 `R`을 선언한 클래스의 `T`다. 안쪽 함수나 `inner` 클래스가 `T`를 다시 선언해도 `R`의 상한은 바뀌지 않는다.
        // 확장 함수의 수신 타입에 쓴 `R`도 같다 — 확장 함수 자신의 `T`가 아니라 클래스의 `T`를 돌려준다.
        write(
            "src/main/kotlin/dev/example/scope/Scope.kt",
            """
            package dev.example.scope
            import dev.example.net.call
            class Outer<T : () -> Int, R : () -> T> {
                operator fun Map<String, () -> () -> Int>.invoke(path: String) = path.length
                fun <T : () -> String> shadowing(call: Map<String, R>) = call("/shadowed-outer-bound-under-function-type-parameter")
                fun <U : () -> String> other(call: Map<String, R>) = call("/shadowed-outer-bound-under-other-type-parameter")
                fun plain(call: Map<String, R>) = call("/shadowed-outer-bound")
                fun <T : () -> String> own(call: Map<String, () -> T>) = call("/real-function-type-parameter-on-outer-bound")
                inner class Inner<T : () -> String> { fun use(call: Map<String, R>) = call("/shadowed-outer-bound-under-inner-class-type-parameter") }
            }
            class OuterText<T : () -> Int, R : () -> T> {
                operator fun Map<String, () -> () -> String>.invoke(path: String) = path.length
                fun <T : () -> String> shadowing(call: Map<String, R>) = call("/real-outer-bound-not-function-type-parameter")
                fun <U : () -> String> other(call: Map<String, R>) = call("/real-outer-bound-on-text-result")
                fun <T : () -> String> own(call: Map<String, () -> T>) = call("/shadowed-function-type-parameter-on-its-bound")
                inner class Inner<T : () -> String> { fun use(call: Map<String, R>) = call("/real-outer-bound-not-inner-class-type-parameter") }
            }
            class ReceiverScope<T : () -> Int, R : () -> T> {
                operator fun <T : () -> String> Map<T, R>.invoke(path: String) = path.length
                fun text(call: Map<() -> String, () -> () -> String>) = call("/real-receiver-outer-bound-not-own-type-parameter")
            }
            fun ReceiverScope<() -> Int, () -> () -> Int>.outside(call: Map<() -> String, () -> () -> Int>) =
                call("/shadowed-receiver-outer-bound-from-outside")
            """,
        )
        // 바깥 상한의 `T`가 import 별칭(`Long`)이면 안쪽 함수의 `T`가 그 별칭을 가려도 `R`은 `Long`을 돌려주는 함수다.
        write(
            "src/main/kotlin/dev/example/alias/Alias.kt",
            """
            package dev.example.alias
            import dev.example.net.call
            import kotlin.Long as T
            class AliasBound<R : () -> T> {
                operator fun Map<String, () -> T>.invoke(path: String) = path.length
                fun <T : () -> String> shadowing(call: Map<String, R>) = call("/shadowed-outer-alias-bound-under-function-type-parameter")
                fun plain(call: Map<String, R>) = call("/shadowed-outer-alias-bound")
            }
            class AliasBoundText<R : () -> T> {
                operator fun Map<String, () -> () -> String>.invoke(path: String) = path.length
                fun <T : () -> String> shadowing(call: Map<String, R>) = call("/real-outer-alias-bound-not-function-type-parameter")
                fun <T : () -> () -> String> own(call: Map<String, T>) = call("/shadowed-function-type-parameter-before-alias")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-function-type-parameter-on-outer-bound", "/real-outer-alias-bound-not-function-type-parameter",
                "/real-outer-bound-not-function-type-parameter", "/real-outer-bound-not-inner-class-type-parameter",
                "/real-outer-bound-on-text-result", "/real-receiver-outer-bound-not-own-type-parameter",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a type parameter of the value takes nothing else in a contravariant position`() {
        val wrappers = shadowingWrappers()
        // 함수 타입의 매개변수와 `in` 프로젝션은 거꾸로 견준다. 값의 타입 매개변수 `T`가 받는 쪽이 되면 `String`도, 프로젝트 타입도, 그 상한과
        // 같은 `() -> Int`도 `T`에 들지 못한다. `Nothing`, 같은 타입 매개변수, 확장 함수 자신의 타입 매개변수는 든다.
        write(
            "src/main/kotlin/dev/example/contra/Contra.kt",
            """
            package dev.example.contra
            import dev.example.net.call
            class Ticket
            class TextParameter {
                operator fun Map<String, (String) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, (T) -> String>) = call("/real-type-parameter-parameter-on-text-parameter")
                fun <T : () -> Int> nullable(call: Map<String, (T?) -> String>) = call("/real-nullable-type-parameter-parameter-on-text-parameter")
                fun any(call: Map<String, (Any) -> String>) = call("/shadowed-any-parameter-on-text-parameter")
            }
            class FunctionParameter {
                operator fun Map<String, (() -> Int) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, (T) -> String>) = call("/real-type-parameter-parameter-on-its-bound")
                fun same(call: Map<String, (() -> Int) -> String>) = call("/shadowed-function-parameter-on-function-parameter")
            }
            class ProjectParameter {
                operator fun Map<String, (Ticket) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, (T) -> String>) = call("/real-type-parameter-parameter-on-project-parameter")
            }
            class NothingParameter {
                operator fun Map<String, (Nothing) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, (T) -> String>) = call("/shadowed-type-parameter-parameter-on-nothing-parameter")
            }
            class SameParameter<T : () -> Int> {
                operator fun Map<String, (T) -> String>.invoke(path: String) = path.length
                fun same(call: Map<String, (T) -> String>) = call("/shadowed-type-parameter-parameter-on-the-same-type-parameter")
            }
            class ReceiverParameter {
                operator fun <X : () -> Int> Map<String, (X) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, (T) -> String>) = call("/shadowed-type-parameter-parameter-on-receiver-type-parameter")
            }
            class ResultParameter {
                operator fun Map<String, () -> (String) -> String>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: Map<String, () -> (T) -> String>) =
                    call("/real-type-parameter-parameter-in-result-on-text-parameter")
            }
            class InElements {
                operator fun MutableList<in () -> Int>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: MutableList<T>) = call("/real-type-parameter-elements-on-in-elements")
                fun any(call: MutableList<Any>) = call("/shadowed-any-elements-on-in-elements")
                fun same(call: MutableList<() -> Int>) = call("/shadowed-function-elements-on-in-elements")
            }
            class OutElements {
                operator fun MutableList<out () -> Int>.invoke(path: String) = path.length
                fun <T : () -> Int> bounded(call: MutableList<T>) = call("/shadowed-type-parameter-elements-on-out-elements")
                fun <T : () -> String> text(call: MutableList<T>) = call("/real-text-type-parameter-elements-on-out-elements")
            }
            class InSameElements<T : () -> Int> {
                operator fun MutableList<in T>.invoke(path: String) = path.length
                fun same(call: MutableList<T>) = call("/shadowed-type-parameter-elements-on-in-same-type-parameter")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-nullable-type-parameter-parameter-on-text-parameter", "/real-text-type-parameter-elements-on-out-elements",
                "/real-type-parameter-elements-on-in-elements", "/real-type-parameter-parameter-in-result-on-text-parameter",
                "/real-type-parameter-parameter-on-its-bound", "/real-type-parameter-parameter-on-project-parameter",
                "/real-type-parameter-parameter-on-text-parameter",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a function or parameter named where does not start a constraint clause`() {
        val wrappers = shadowingWrappers()
        // `where`는 매개변수 목록(클래스는 머리) 뒤에서 `이름 :`으로 이어질 때만 제약절이다. 함수 이름, 매개변수 이름, 기본값의 문자열, 타입
        // 이름인 `where`가 있어도 `T : () -> String`은 그대로 읽는다. 실제 제약절이 있는 타입 매개변수는 전처럼 상한을 모르는 것으로 둔다.
        write(
            "src/main/kotlin/dev/example/clause/Clause.kt",
            """
            package dev.example.clause
            import dev.example.net.call
            class where
            class Named {
                operator fun Map<String, () -> Int>.invoke(path: String) = path.length
                fun <T : () -> String> where(call: Map<String, T>) = call("/real-bound-of-function-named-where")
                fun <T : () -> Int> where(call: Map<String, T>, other: Int) = call("/shadowed-number-bound-of-function-named-where")
                fun <T : () -> String> parameter(where: Int, call: Map<String, T>) = call("/real-bound-with-parameter-named-where")
                fun <T : () -> Int> numberParameter(where: Int, call: Map<String, T>) = call("/shadowed-number-bound-with-parameter-named-where")
                fun <T : () -> String> lambda(where: (where: Int) -> Int, call: Map<String, T>) =
                    call("/real-bound-with-function-parameter-named-where")
                fun <T : () -> String> default(where: Map<String, Int> = mapOf("where" to 1), call: Map<String, T>) =
                    call("/real-bound-with-default-of-parameter-named-where")
                fun <T : () -> String> Map<String, where>.receiver(call: Map<String, T>) = call("/real-bound-with-receiver-argument-named-where")
                fun <T> constrained(call: Map<String, T>) where T : () -> Int = call("/shadowed-bound-in-where-clause")
                fun <T : Any> returning(call: Map<String, T>): Int where T : () -> Int = call("/shadowed-bound-in-where-clause-after-return-type")
            }
            class Holder<T : () -> String>(val where: Int, val call: Map<String, T>) {
                operator fun Map<String, () -> Int>.invoke(path: String) = path.length
                fun use() = call("/real-class-bound-with-property-named-where")
            }
            class ConstrainedHolder<T>(val call: Map<String, T>) where T : () -> Int {
                operator fun Map<String, () -> Int>.invoke(path: String) = path.length
                fun use() = call("/shadowed-class-bound-in-where-clause")
            }
            class SupertypeHolder<T : () -> String>(val call: Map<String, T>) : Comparable<where> {
                operator fun Map<String, () -> Int>.invoke(path: String) = path.length
                override fun compareTo(other: where) = 0
                fun use() = call("/real-class-bound-with-supertype-argument-named-where")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-bound-of-function-named-where", "/real-bound-with-default-of-parameter-named-where",
                "/real-bound-with-function-parameter-named-where", "/real-bound-with-parameter-named-where",
                "/real-bound-with-receiver-argument-named-where", "/real-class-bound-with-property-named-where",
                "/real-class-bound-with-supertype-argument-named-where",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a long branch of a function type bound leaves its short branches readable`() {
        val wrappers = shadowingWrappers()
        // `F`의 매개변수 쪽 가지(`E`를 아홉 번 쓴다)는 한도를 넘고 반환 타입 `A`는 짧다. 긴 가지의 안쪽 이름만 `*`로 두므로 `F`가 돌려주는
        // 것이 `() -> Int`라는 것은 남는다. `E`가 `Map`을 네 번 쓰든 다섯 번 쓰든, 짧은 가지가 긴 가지 앞뒤에 있든, 감싸는 클래스의 타입
        // 매개변수든 같다.
        write(
            "src/main/kotlin/dev/example/budget/Budget.kt",
            """
            package dev.example.budget
            import dev.example.net.call
            class FourMaps {
                operator fun <
                    A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C, C, C) -> C,
                    E : (Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>) -> D,
                    F : (Triple<Triple<E, E, E>, Triple<E, E, E>, Triple<E, E, E>>) -> A
                > Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-four-maps-on-text-result")
                fun textFunction(call: Map<String, (Any) -> () -> String>) = call("/real-four-maps-on-text-function-result")
                fun noParameter(call: Map<String, () -> () -> Int>) = call("/real-four-maps-on-other-arity")
                fun matching(call: Map<String, (Any) -> () -> Int>) = call("/shadowed-four-maps")
            }
            class FiveMaps {
                operator fun <
                    A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C, C, C) -> C,
                    E : (Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>) -> D,
                    F : (Triple<Triple<E, E, E>, Triple<E, E, E>, Triple<E, E, E>>) -> A
                > Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-five-maps-on-text-result")
                fun textFunction(call: Map<String, (Any) -> () -> String>) = call("/real-five-maps-on-text-function-result")
                fun noParameter(call: Map<String, () -> () -> Int>) = call("/real-five-maps-on-other-arity")
                fun matching(call: Map<String, (Any) -> () -> Int>) = call("/shadowed-five-maps")
            }
            class FiveMapsBetween {
                operator fun <
                    A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C, C, C) -> C,
                    E : (Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>) -> D,
                    F : (A, Triple<Triple<E, E, E>, Triple<E, E, E>, Triple<E, E, E>>, B) -> A
                > Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any, Any, Any) -> String>) = call("/real-five-maps-between-on-text-result")
                fun matching(call: Map<String, (Any, Any, Any) -> () -> Int>) = call("/shadowed-five-maps-between")
            }
            class FiveMapsEnclosing<
                A : () -> Int, B : (A) -> A, C : (B) -> B, D : (C, C, C) -> C,
                E : (Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>, Map<String, List<D>>) -> D,
                F : (Triple<Triple<E, E, E>, Triple<E, E, E>, Triple<E, E, E>>) -> A
            > {
                operator fun Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-five-enclosing-maps-on-text-result")
                fun same(call: Map<String, F>) = call("/shadowed-five-enclosing-maps")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-five-enclosing-maps-on-text-result", "/real-five-maps-between-on-text-result", "/real-five-maps-on-other-arity",
                "/real-five-maps-on-text-function-result", "/real-five-maps-on-text-result", "/real-four-maps-on-other-arity",
                "/real-four-maps-on-text-function-result", "/real-four-maps-on-text-result",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an extension invoke on a function type parameter of its scope takes that type parameter's values`() {
        val wrappers = shadowingWrappers()
        // 감싸는 클래스의 타입 매개변수 `T : () -> String`을 수신 타입으로 쓴 확장 `invoke`는 함수 타입의 값을 받는다. 같은 이름의 import 별칭
        // (`Boolean`)이 있어도 그 `T`는 별칭이 아니다. 한정해서 적은 `kotlin.Boolean`, `inner`가 아닌 중첩 클래스 안의 `T`는 별칭 그대로다.
        write(
            "src/main/kotlin/dev/example/alias/Alias.kt",
            """
            package dev.example.alias
            import dev.example.net.call
            import kotlin.Boolean as T
            class Bounded<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun use(call: T) = call("/shadowed-enclosing-bound-receiver-before-alias")
                inner class Inner { fun use(call: T) = call("/shadowed-enclosing-bound-receiver-in-inner-class") }
            }
            class NullableReceiver<T : () -> String> {
                operator fun T?.invoke(path: String) = path.length
                fun use(call: T) = call("/shadowed-nullable-enclosing-bound-receiver")
            }
            class Property<T : () -> String>(val call: T) {
                operator fun T.invoke(path: String) = path.length
                fun use() = call("/shadowed-enclosing-bound-receiver-on-property")
            }
            class NumberPath<T : () -> String> {
                operator fun T.invoke(path: Int) = path
                fun use(call: T) = call("/real-enclosing-bound-receiver-with-number-parameter")
            }
            class Qualified<T : () -> String> {
                operator fun kotlin.Boolean.invoke(path: String) = path.length
                fun use(call: T) = call("/real-qualified-receiver-not-type-parameter")
            }
            class Static<T : () -> String> {
                class Nested {
                    operator fun T.invoke(path: String) = path.length
                    fun <F : () -> String> use(call: F) = call("/real-alias-receiver-in-nested-class")
                    fun flag(call: T) = call("/shadowed-alias-receiver-on-alias-value")
                }
            }
            class Unrelated<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun texts(call: List<String>) = call("/real-texts-on-enclosing-bound-receiver")
            }
            class Elsewhere<T : () -> String> { operator fun T.invoke(path: String) = path.length }
            class OutOfScope { fun <F : () -> String> use(call: F) = call("/real-enclosing-bound-receiver-out-of-scope") }
            fun <T : () -> String> local(call: T) {
                operator fun T.invoke(path: String) = path.length
                call("/shadowed-function-bound-receiver-of-local-invoke")
            }
            """,
        )
        // 같은 이름의 타입 선언(`class T`)이 있을 때도 같다. `T`를 선언하지 않은 클래스 안의 `T.invoke`는 그 타입의 확장 함수다.
        write(
            "src/main/kotlin/dev/example/named/Named.kt",
            """
            package dev.example.named
            import dev.example.net.call
            class T
            class Bounded<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun use(call: T) = call("/shadowed-enclosing-bound-receiver-before-type-of-the-same-name")
            }
            class Outside {
                operator fun T.invoke(path: String) = path.length
                fun <T : () -> String> use(call: T) = call("/real-type-receiver-of-the-same-name")
                fun project(call: T) = call("/shadowed-type-receiver-on-its-value")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-alias-receiver-in-nested-class", "/real-enclosing-bound-receiver-out-of-scope",
                "/real-enclosing-bound-receiver-with-number-parameter", "/real-qualified-receiver-not-type-parameter",
                "/real-texts-on-enclosing-bound-receiver", "/real-type-receiver-of-the-same-name",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a bound of a class type parameter is read in the class header`() {
        val wrappers = shadowingWrappers()
        // 클래스 머리의 상한 `(String) -> Int`에 쓴 `String`은 그 클래스의 몸체에 선언한 `class String`이 아니다. 몸체의 중첩 타입은 머리에서
        // 보이지 않는다. 한정해서 적은 `QualifiedNested.String`, 바깥 클래스의 중첩 타입, 함수 머리의 상한은 그 중첩 타입이다.
        write(
            "src/main/kotlin/dev/example/header/Header.kt",
            """
            package dev.example.header
            import dev.example.net.call
            class NestedText<T : (String) -> Int> {
                class String
                fun use(call: T) = call("/shadowed-header-bound-before-nested-type")
                inner class Inner { fun use(call: T) = call("/shadowed-header-bound-in-inner-class") }
                fun <String> shadowing(call: T) = call("/shadowed-header-bound-under-function-type-parameter")
            }
            class QualifiedNested<T : (QualifiedNested.String) -> Int> {
                class String
                fun use(call: T) = call("/real-header-bound-on-qualified-nested-type")
            }
            class Property<T : (String) -> Int>(val call: T) {
                class String
                fun use() = call("/shadowed-header-bound-property-before-nested-type")
            }
            class FunctionBound {
                class String
                fun <T : (String) -> Int> use(call: T) = call("/real-function-bound-on-nested-type")
            }
            class OuterNested {
                class String
                class Inside<T : (String) -> Int> { fun use(call: T) = call("/real-header-bound-on-outer-nested-type") }
            }
            class CompanionNested<T : (String) -> Int> {
                companion object { class String }
                fun use(call: T) = call("/shadowed-header-bound-before-companion-type")
            }
            interface Face<T : (String) -> Int> {
                class String
                fun use(call: T) = call("/shadowed-interface-header-bound-before-nested-type")
            }
            """,
        )
        // 상한에 쓴 import 별칭(`Text`)도 몸체의 `class Text`가 아니다.
        write(
            "src/main/kotlin/dev/example/headeralias/Alias.kt",
            """
            package dev.example.headeralias
            import dev.example.net.call
            import kotlin.String as Text
            class AliasBound<T : (Text) -> Int> {
                class Text
                fun use(call: T) = call("/shadowed-header-alias-bound-before-nested-type")
            }
            class AliasProperty<T : (Text) -> Int>(val call: T) {
                class Text
                fun use() = call("/shadowed-header-alias-bound-property-before-nested-type")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-function-bound-on-nested-type", "/real-header-bound-on-outer-nested-type", "/real-header-bound-on-qualified-nested-type",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a type parameter of an invoke is not a type of the same name`() {
        val wrappers = shadowingWrappers()
        // `invoke`의 매개변수 타입 `P`가 그 함수나 감싸는 클래스의 타입 매개변수면 같은 이름의 `class P`가 아니다. 문자열 리터럴을 받지
        // 못한다고 보지 않는다. `P`를 선언하지 않았거나 `inner`가 아닌 중첩 클래스 밖에서 선언했으면 `class P`다.
        write(
            "src/main/kotlin/dev/example/own/Own.kt",
            """
            package dev.example.own
            import dev.example.net.call
            class P
            class OwnParameter {
                operator fun <P : Comparable<P>> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/shadowed-own-type-parameter-of-function-invoke")
            }
            class ProjectParameter {
                operator fun (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/real-project-parameter-of-function-invoke")
            }
            class OtherParameter {
                operator fun <Q : Comparable<Q>> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/real-project-parameter-beside-own-type-parameter")
            }
            class ListParameter {
                operator fun <P : Comparable<P>> (() -> String).invoke(path: List<P>) = path.size
                fun <T : () -> String> use(call: T) = call("/real-list-of-own-type-parameter")
            }
            class ExtensionParameter {
                operator fun <P> List<String>.invoke(path: P) = path.toString().length
                fun use(call: List<String>) = call("/shadowed-own-type-parameter-of-extension-invoke")
            }
            class ExtensionProject {
                operator fun List<String>.invoke(path: P) = path.toString().length
                fun use(call: List<String>) = call("/real-project-parameter-of-extension-invoke")
            }
            class MemberParameter {
                class Holder { operator fun <P : Comparable<P>> invoke(path: P) = path.toString().length }
                fun use(call: Holder) = call("/shadowed-own-type-parameter-of-member-invoke")
            }
            class MemberProject {
                class Holder { operator fun invoke(path: P) = path.toString().length }
                fun use(call: Holder) = call("/real-project-parameter-of-member-invoke")
            }
            class ClassParameter {
                class Holder<P : Comparable<P>> { operator fun invoke(path: P) = path.toString().length }
                fun use(call: Holder<String>) = call("/shadowed-class-type-parameter-of-member-invoke")
            }
            class NestedBoundary<P : Comparable<P>> {
                class Holder { operator fun invoke(path: P) = path.toString().length }
                fun use(call: Holder) = call("/real-project-parameter-in-nested-class")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-list-of-own-type-parameter", "/real-project-parameter-beside-own-type-parameter", "/real-project-parameter-in-nested-class",
                "/real-project-parameter-of-extension-invoke", "/real-project-parameter-of-function-invoke",
                "/real-project-parameter-of-member-invoke",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a return type bound a little over its share still tells a function from other values`() {
        val wrappers = shadowingWrappers()
        // `F`의 반환 타입 `A`는 `String` 열한 개를 받는 함수다. 그 상한이 `D` 아홉 개와 고르게 나눈 몫보다 조금 길어도 `A`가 함수라는 것과
        // 매개변수 수는 남는다. 열 개일 때와 감싸는 클래스의 타입 매개변수일 때도 같다.
        write(
            "src/main/kotlin/dev/example/share/Share.kt",
            """
            package dev.example.share
            import dev.example.net.call
            class TenParameters {
                operator fun <
                    A : (String, String, String, String, String, String, String, String, String, String) -> Int,
                    D : (A) -> A,
                    F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> A
                > Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-ten-parameter-result-on-text-result")
                fun fewer(call: Map<String, (Any) -> (Any) -> Int>) = call("/real-ten-parameter-result-on-other-arity")
                fun matching(call: Map<String, (Any) -> (Any, Any, Any, Any, Any, Any, Any, Any, Any, Any) -> Int>) =
                    call("/shadowed-ten-parameter-result")
            }
            class ElevenParameters {
                operator fun <
                    A : (String, String, String, String, String, String, String, String, String, String, String) -> Int,
                    D : (A) -> A,
                    F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> A
                > Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-eleven-parameter-result-on-text-result")
                fun fewer(call: Map<String, (Any) -> (Any) -> Int>) = call("/real-eleven-parameter-result-on-other-arity")
                fun matching(call: Map<String, (Any) -> (Any, Any, Any, Any, Any, Any, Any, Any, Any, Any, Any) -> Int>) =
                    call("/shadowed-eleven-parameter-result")
            }
            class ElevenParametersEnclosing<
                A : (String, String, String, String, String, String, String, String, String, String, String) -> Int,
                D : (A) -> A,
                F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> A
            > {
                operator fun Map<String, F>.invoke(path: String) = path.length
                fun text(call: Map<String, (Any) -> String>) = call("/real-eleven-parameter-enclosing-result-on-text-result")
                fun same(call: Map<String, F>) = call("/shadowed-eleven-parameter-enclosing-result")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-eleven-parameter-enclosing-result-on-text-result", "/real-eleven-parameter-result-on-other-arity",
                "/real-eleven-parameter-result-on-text-result", "/real-ten-parameter-result-on-other-arity",
                "/real-ten-parameter-result-on-text-result",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an extension invoke on a type parameter of its scope does not take another type parameter's values`() {
        val wrappers = shadowingWrappers()
        // `T`는 `kotlin.Boolean`의 별칭이기도 하다. 확장 함수의 `T`는 `Scope`가 선언한 타입 매개변수이고, 다른 이름의 타입 매개변수와
        // 안쪽에서 같은 이름으로 다시 선언한 타입 매개변수의 값은 그 타입이 아니다. `U : T`의 값은 그 타입이다.
        write(
            "src/main/kotlin/dev/example/declared/Alias.kt",
            """
            package dev.example.declared
            import dev.example.net.call
            import kotlin.Boolean as T
            class Scope<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun same(call: T) = call("/shadowed-by-invoke-on-the-same-type-parameter")
                fun <U : T> sub(call: U) = call("/shadowed-by-invoke-on-a-bound-of-the-type-parameter")
                fun <U : () -> String> other(call: U) = call("/real-other-type-parameter-is-not-the-receiver")
                fun <T : () -> String> redeclared(call: T) = call("/real-redeclared-type-parameter-is-not-the-receiver")
                inner class Inner { fun use(call: T) = call("/shadowed-by-invoke-on-the-outer-type-parameter") }
                inner class Again<T : () -> String> { fun use(call: T) = call("/real-inner-type-parameter-is-not-the-receiver") }
            }
            class Both<T : () -> String, U : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun first(call: T) = call("/shadowed-by-invoke-on-the-first-type-parameter")
                fun second(call: U) = call("/real-second-type-parameter-is-not-the-receiver")
            }
            """,
        )
        // 같은 이름의 타입 선언이 있을 때와 없을 때가 같다.
        write(
            "src/main/kotlin/dev/example/declared/named/Named.kt",
            """
            package dev.example.declared.named
            import dev.example.net.call
            class T
            class Scope<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun same(call: T) = call("/shadowed-by-invoke-beside-a-class-of-the-same-name")
                fun <U : () -> String> other(call: U) = call("/real-other-type-parameter-beside-a-class-of-the-same-name")
            }
            """,
        )
        // `Scope`의 인스턴스가 다른 타입 인자로 보이는 자리에서는 그 `T`가 `U`일 수 있다: 하위 타입의 몸체, 그 타입의 수신 객체, 람다와
        // 익명 함수(수신 객체가 있을 수 있다) 안이다. 지역 확장 함수는 그것을 선언한 함수의 타입 매개변수 그대로만 받는다.
        write(
            "src/main/kotlin/dev/example/declared/plain/Plain.kt",
            """
            package dev.example.declared.plain
            import dev.example.net.call
            open class Scope<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun same(call: T) = call("/shadowed-by-invoke-on-the-declared-type-parameter")
                fun <U : () -> String> other(call: U) = call("/real-other-type-parameter-of-a-plain-scope")
                fun <U : () -> String> block(call: U): Any {
                    listOf(call).forEach { println(it) }
                    return call("/real-other-type-parameter-after-a-lambda")
                }
                fun <U : () -> String> viaWith(scope: Scope<U>, call: U) = with(scope) { call("/shadowed-by-invoke-through-a-receiver") }
                fun <U : () -> String> Scope<U>.extension(call: U) = call("/shadowed-by-invoke-through-an-extension-receiver")
                fun <U : () -> String> built(call: U) = build<U> { call("/shadowed-by-invoke-through-a-receiver-lambda") }
                fun <U : () -> String> typed(call: U): Scope<U>.() -> Any = { call("/shadowed-by-invoke-through-a-typed-lambda") }
                fun <U : () -> String> passed(call: U) = build<U>(fun Scope<U>.(): Any = call("/shadowed-by-invoke-in-an-anonymous-function"))
            }
            fun <U : () -> String> build(block: Scope<U>.() -> Any) = block
            class Sub<V : () -> String> : Scope<V>() {
                fun inherited(call: V) = call("/shadowed-by-invoke-inherited-with-another-type-argument")
            }
            object Fixed : Scope<() -> String>() {
                fun <U : () -> String> fixed(call: U) = call("/shadowed-by-invoke-inherited-with-a-function-type")
            }
            fun <T : () -> String> local(call: T) {
                operator fun T.invoke(path: String) = path.length
                call("/shadowed-by-local-invoke-on-the-same-type-parameter")
            }
            fun <T : () -> String, U : () -> String> localOther(call: U) {
                operator fun T.invoke(path: String) = path.length
                call("/real-local-invoke-on-another-type-parameter")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-inner-type-parameter-is-not-the-receiver", "/real-local-invoke-on-another-type-parameter",
                "/real-other-type-parameter-after-a-lambda", "/real-other-type-parameter-beside-a-class-of-the-same-name",
                "/real-other-type-parameter-is-not-the-receiver", "/real-other-type-parameter-of-a-plain-scope",
                "/real-redeclared-type-parameter-is-not-the-receiver", "/real-second-type-parameter-is-not-the-receiver",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a function type bound of an invoke's type parameter takes no literal`() {
        val wrappers = shadowingWrappers()
        // `invoke`의 매개변수 타입 `P`가 함수 타입을 상한으로 둔 타입 매개변수면 문자열 리터럴을 받지 못한다. 그 밖의 상한(`Comparable<P>`,
        // `Any`)과 상한 없는 `P`는 전처럼 받는다고 본다. 같은 이름의 `class P`는 어느 쪽에도 상관없다.
        write(
            "src/main/kotlin/dev/example/bound/Bound.kt",
            """
            package dev.example.bound
            import dev.example.net.call
            class P
            class FunctionBound {
                operator fun <P : () -> Int> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/real-function-bound-takes-no-text")
            }
            class TextFunctionBound {
                operator fun <P : (String) -> String> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/real-text-function-bound-takes-no-text")
            }
            class NullableBound {
                operator fun <P : (() -> Int)?> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/real-nullable-function-bound-takes-no-text")
            }
            class ListReceiver {
                operator fun <P : () -> Int> List<String>.invoke(path: P) = path.toString().length
                fun use(call: List<String>) = call("/real-function-bound-of-extension-invoke")
            }
            class Member {
                class Holder { operator fun <P : () -> Int> invoke(path: P) = path.toString().length }
                fun use(call: Holder) = call("/real-function-bound-of-member-invoke")
            }
            class ClassBound {
                class Holder<P : () -> Int> { operator fun invoke(path: P) = path.toString().length }
                fun use(call: Holder<() -> Int>) = call("/real-function-bound-of-class-type-parameter")
            }
            class OwnBound {
                class Holder<P> { operator fun <P : () -> Int> invoke(path: P) = path.toString().length }
                fun use(call: Holder<String>) = call("/real-function-bound-of-redeclared-type-parameter")
            }
            class OwnFree {
                class Holder<P : () -> Int> { operator fun <P> invoke(path: P) = path.toString().length }
                fun use(call: Holder<() -> Int>) = call("/shadowed-free-type-parameter-redeclared-by-invoke")
            }
            class SecondParameter {
                operator fun <P : () -> Int> (() -> String).invoke(path: String, method: P) = path.length
                fun <T : () -> String> use(call: T) = call("/real-function-bound-of-second-parameter", "GET")
            }
            class SecondFree {
                operator fun <P> (() -> String).invoke(path: String, method: P) = path.length
                fun <T : () -> String> use(call: T) = call("/shadowed-free-type-parameter-of-second-parameter", "GET")
            }
            class ComparableBound {
                operator fun <P : Comparable<P>> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/shadowed-comparable-bound-of-function-invoke")
            }
            class AnyBound {
                operator fun <P : Any> List<String>.invoke(path: P) = path.toString().length
                fun use(call: List<String>) = call("/shadowed-any-bound-of-extension-invoke")
            }
            class Free {
                operator fun <P> (() -> String).invoke(path: P) = path.toString().length
                fun <T : () -> String> use(call: T) = call("/shadowed-free-type-parameter-of-function-invoke")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-function-bound-of-class-type-parameter", "/real-function-bound-of-extension-invoke", "/real-function-bound-of-member-invoke",
                "/real-function-bound-of-redeclared-type-parameter", "/real-function-bound-of-second-parameter",
                "/real-function-bound-takes-no-text", "/real-nullable-function-bound-takes-no-text", "/real-text-function-bound-takes-no-text",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a type argument of the value decides what an invoke with that type parameter takes`() {
        val wrappers = shadowingWrappers()
        // 값에 적은 타입 인자가 `invoke(path: P)`의 `P`를 정한다: `Holder<Int>`의 `invoke`는 문자열을 받지 않는다. `P`를 `invoke`가 다시
        // 선언했거나 문자열을 받는 다른 `invoke`가 있으면 전처럼 가린다.
        write(
            "src/main/kotlin/dev/example/given/Member.kt",
            """
            package dev.example.given
            import dev.example.net.call
            class P
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun useInt(call: Holder<Int>) = call("/real-holder-of-int-takes-no-text")
            fun useLong(call: Holder<Long>) = call("/real-holder-of-long-takes-no-text")
            fun useNullable(call: Holder<Int?>) = call("/real-holder-of-nullable-int-takes-no-text")
            fun useFunction(call: Holder<() -> Int>) = call("/real-holder-of-function-takes-no-text")
            fun useProject(call: Holder<P>) = call("/real-holder-of-project-type-takes-no-text")
            fun useText(call: Holder<String>) = call("/shadowed-by-holder-of-text")
            fun useAny(call: Holder<Any>) = call("/shadowed-by-holder-of-any")
            fun useChars(call: Holder<CharSequence>) = call("/shadowed-by-holder-of-char-sequence")
            fun useProjected(call: Holder<in String>) = call("/shadowed-by-holder-of-projected-text")
            class Two<A, P> { operator fun invoke(path: P) = path.toString().length }
            fun useSecondText(call: Two<Int, String>) = call("/shadowed-by-second-type-argument-of-text")
            fun useSecondInt(call: Two<String, Int>) = call("/real-second-type-argument-of-int-takes-no-text")
            class Own<P> { operator fun <P> invoke(path: P) = path.toString().length }
            fun useOwn(call: Own<Int>) = call("/shadowed-by-invoke-that-redeclares-the-type-parameter")
            class Overloaded<P> {
                operator fun invoke(path: P) = path.toString().length
                operator fun invoke(path: String, extra: Int = 0) = path.length + extra
            }
            fun useOverloaded(call: Overloaded<Int>) = call("/shadowed-by-another-overload-of-holder-of-int")
            class Property {
                val call: Holder<Int> = Holder()
                fun use() = call("/real-property-holder-of-int-takes-no-text")
            }
            """,
        )
        // 확장 `invoke`의 `P`는 수신 타입의 불변인 자리에 그대로 적었을 때만 값의 타입 인자로 정해진다. 공변인 자리(`List<P>`,
        // `Map<String, P>`)와 프로젝션(`MutableList<out P>`)의 `P`는 `Any`로 추론될 수 있어 문자열을 받는다.
        write(
            "src/main/kotlin/dev/example/given/receiver/Receiver.kt",
            """
            package dev.example.given.receiver
            import dev.example.net.call
            class P
            class Mutable {
                operator fun <P> MutableList<P>.invoke(path: P) = path.toString().length
                fun ints(call: MutableList<Int>) = call("/real-mutable-list-of-int-takes-no-text")
                fun functions(call: MutableList<() -> Int>) = call("/real-mutable-list-of-function-takes-no-text")
                fun texts(call: MutableList<String>) = call("/shadowed-by-mutable-list-of-text")
                fun anys(call: MutableList<Any>) = call("/shadowed-by-mutable-list-of-any")
            }
            class ReadOnly {
                operator fun <P> List<P>.invoke(path: P) = path.toString().length
                fun ints(call: List<Int>) = call("/shadowed-by-covariant-list-of-int")
            }
            class Projected {
                operator fun <P> MutableList<out P>.invoke(path: P) = path.toString().length
                fun ints(call: MutableList<Int>) = call("/shadowed-by-projected-mutable-list-of-int")
            }
            class Keys {
                operator fun <P> Map<P, Int>.invoke(path: P) = path.toString().length
                fun ints(call: Map<Int, Int>) = call("/real-map-key-of-int-takes-no-text")
                fun texts(call: Map<String, Int>) = call("/shadowed-by-map-key-of-text")
            }
            class Values {
                operator fun <P> Map<String, P>.invoke(path: P) = path.toString().length
                fun ints(call: Map<String, Int>) = call("/shadowed-by-covariant-map-value-of-int")
            }
            class MutableValues {
                operator fun <K, V> MutableMap<K, V>.invoke(path: V) = path.toString().length
                fun ints(call: MutableMap<String, Int>) = call("/real-mutable-map-value-of-int-takes-no-text")
                fun texts(call: MutableMap<Int, String>) = call("/shadowed-by-mutable-map-value-of-text")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-holder-of-function-takes-no-text", "/real-holder-of-int-takes-no-text", "/real-holder-of-long-takes-no-text",
                "/real-holder-of-nullable-int-takes-no-text", "/real-holder-of-project-type-takes-no-text", "/real-map-key-of-int-takes-no-text",
                "/real-mutable-list-of-function-takes-no-text", "/real-mutable-list-of-int-takes-no-text",
                "/real-mutable-map-value-of-int-takes-no-text", "/real-property-holder-of-int-takes-no-text",
                "/real-second-type-argument-of-int-takes-no-text",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a nested return type bound within the length limit still tells its result from other values`() {
        val wrappers = shadowingWrappers()
        val names = mapOf(9 to "nine", 10 to "ten", 11 to "eleven")
        // `F`는 `R : () -> A`, `A : () -> Int`를 돌려준다. `D`를 아홉 번 다 적어도 전체가 한도 안이므로(`String` 9·10·11개에서
        // 852·924·996자) `R` 안의 `A`까지 읽는다: `String`을 돌려주는 함수를 돌려주는 값은 그 확장 함수에 들지 못한다.
        write(
            "src/main/kotlin/dev/example/nested/Nested.kt",
            "package dev.example.nested\nimport dev.example.net.call\n" + names.entries.joinToString("\n") { (count, name) ->
                val texts = List(count) { "String" }.joinToString()
                val bounds = "A : () -> Int, R : () -> A, D : ($texts) -> Int, F : (Triple<Triple<D, D, D>, Triple<D, D, D>, Triple<D, D, D>>) -> R"
                """
                class Keyed$count {
                    operator fun <$bounds> Map<D, F>.invoke(path: String) = path.length
                    fun text(call: Map<($texts) -> Int, (Any) -> () -> String>) = call("/real-$name-text-keys-on-text-result")
                    fun matching(call: Map<($texts) -> Int, (Any) -> () -> () -> Int>) = call("/shadowed-$name-text-keys")
                }
                class Plain$count {
                    operator fun <$bounds> Map<String, F>.invoke(path: String) = path.length
                    fun text(call: Map<String, (Any) -> () -> String>) = call("/real-$name-text-parameters-on-text-result")
                }
                class Enclosing$count<$bounds> {
                    operator fun Map<String, F>.invoke(path: String) = path.length
                    fun text(call: Map<String, (Any) -> () -> String>) = call("/real-$name-text-enclosing-parameters-on-text-result")
                    fun same(call: Map<String, F>) = call("/shadowed-$name-text-enclosing-parameters")
                }
                """.trimIndent()
            },
        )
        val document = scan(wrappers)

        assertEquals(
            names.values.flatMap { name ->
                listOf(
                    "/real-$name-text-enclosing-parameters-on-text-result", "/real-$name-text-keys-on-text-result",
                    "/real-$name-text-parameters-on-text-result",
                )
            }.sorted(),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a value narrowed to another type parameter is called through that type parameter's invoke`() {
        val wrappers = shadowingWrappers()
        // 다른 타입 매개변수 `U`의 값도 `T`의 값과 같은 참조라고 확인한 자리에서는 `T`로 좁혀져 `T.invoke`로 풀린다. 좁혀지지 않은 자리(조건의
        // 반대쪽, `==`로 견준 가지, 다른 타입과 견준 가지)의 호출은 전처럼 래퍼 호출이다.
        write(
            "src/main/kotlin/dev/example/narrow/identity/Aliased.kt",
            """
            package dev.example.narrow.identity
            import dev.example.net.call
            import kotlin.Boolean as T
            class Example<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun <U : () -> String> same(call: U, other: T): Any {
                    if (call === other) return call("/shadowed-in-the-identity-branch")
                    return call("/real-after-the-identity-branch")
                }
                fun <U : () -> String> reversed(call: U, other: T): Any {
                    if (other === call) return call("/shadowed-in-the-reversed-identity-branch")
                    return call("/real-after-the-reversed-identity-branch")
                }
                fun <U : () -> String> early(call: U, other: T): Any {
                    if (call !== other) return call("/real-before-the-early-return")
                    return call("/shadowed-after-the-early-return")
                }
                fun <U : () -> String> thrown(call: U, other: T): Any {
                    if (call !== other) throw IllegalStateException()
                    return call("/shadowed-after-the-early-throw")
                }
                fun <U : () -> String> block(call: U, other: T): Any {
                    if (call !== other) { return true }
                    return call("/shadowed-after-the-early-return-block")
                }
                fun <U : () -> String> equal(call: U, other: T): Any {
                    if (call == other) return call("/real-equality-does-not-narrow")
                    return call("/real-after-equality")
                }
                fun <U : () -> String> cast(call: U): Any {
                    call as T
                    return call("/shadowed-after-the-cast")
                }
                fun <U : () -> String> expression(call: U, other: T): Any =
                    if (call === other) call("/shadowed-in-the-identity-expression") else call("/real-in-the-else-of-the-identity-expression")
            }
            """,
        )
        // 견준 상대의 타입이 `T`가 아니면 `T.invoke`는 후보가 아니다. 확인만 하고 나가지 않으면 그 뒤는 좁혀지지 않는다.
        write(
            "src/main/kotlin/dev/example/narrow/identity/plain/Plain.kt",
            """
            package dev.example.narrow.identity.plain
            import dev.example.net.call
            class T
            class Example<T : () -> String> {
                operator fun T.invoke(path: String) = path.length
                fun <U : () -> String> same(call: U, other: T): Any {
                    if (call === other) return call("/shadowed-identity-beside-a-class-of-the-same-name")
                    return call("/real-after-identity-beside-a-class-of-the-same-name")
                }
                fun <U : () -> String> otherKind(call: U, other: Any): Any {
                    if (call === other) return call("/real-identity-with-a-value-of-another-type")
                    return call("/real-after-identity-with-a-value-of-another-type")
                }
                fun <U : () -> String> passes(call: U, other: T): Any {
                    if (call !== other) println()
                    return call("/real-after-a-check-that-goes-on")
                }
                fun <U : () -> String> fails(call: U, other: T): Any {
                    if (call !== other) error("different")
                    return call("/shadowed-after-a-check-that-fails")
                }
                fun <U : () -> String> copied(call: U, other: T): Any {
                    val copy = call
                    if (copy !== other) return true
                    return call("/shadowed-after-checking-another-name-of-the-value")
                }
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-after-a-check-that-goes-on", "/real-after-equality", "/real-after-identity-beside-a-class-of-the-same-name",
                "/real-after-identity-with-a-value-of-another-type", "/real-after-the-identity-branch", "/real-after-the-reversed-identity-branch",
                "/real-before-the-early-return", "/real-equality-does-not-narrow", "/real-identity-with-a-value-of-another-type",
                "/real-in-the-else-of-the-identity-expression",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a value narrowed to a subtype is called through the subtype's invoke`() {
        val wrappers = shadowingWrappers()
        // `Holder<Int>`의 `invoke`는 문자열을 받지 않지만 `Child`로 좁혀진 자리에서는 `Child.invoke(String)`으로 풀린다. 좁혀지지 않은 자리와,
        // 문자열을 받는 `invoke`가 없는 하위 타입으로 좁혀진 자리의 호출은 전처럼 래퍼 호출이다.
        write(
            "src/main/kotlin/dev/example/narrow/subtype/Subtype.kt",
            """
            package dev.example.narrow.subtype
            import dev.example.net.call
            open class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            class Child : Holder<Int>() { operator fun invoke(path: String) = path.length }
            class Plain : Holder<Int>()
            fun early(call: Holder<Int>): Any {
                if (call !is Child) return call("/real-before-the-early-return")
                return call("/shadowed-after-the-early-return")
            }
            fun branches(call: Holder<Int>): Any {
                if (call is Child) return call("/shadowed-in-the-subtype-branch")
                return call("/real-after-the-subtype-branch")
            }
            fun blocks(call: Holder<Int>): Any {
                if (call is Child) { return call("/shadowed-in-the-subtype-block") } else { return call("/real-in-the-else-block") }
            }
            fun required(call: Holder<Int>): Any {
                require(call is Child)
                return call("/shadowed-after-require")
            }
            fun checked(call: Holder<Int>): Any {
                check(call is Child) { "child" }
                return call("/shadowed-after-check")
            }
            fun cast(call: Holder<Int>): Any {
                call as Child
                return call("/shadowed-after-the-cast")
            }
            fun safeCast(call: Holder<Int>): Any {
                val child = call as? Child ?: return false
                return call("/shadowed-after-the-safe-cast")
            }
            fun subject(call: Holder<Int>): Any = when (call) {
                is Child -> call("/shadowed-in-the-when-branch")
                else -> call("/real-in-the-when-else")
            }
            fun plain(call: Holder<Int>): Any {
                if (call !is Plain) return call("/real-before-narrowing-to-a-subtype-without-invoke")
                return call("/real-narrowed-to-a-subtype-without-invoke")
            }
            fun ordinary(call: Holder<Int>) = call("/real-ordinary-holder")
            fun identity(call: Holder<Int>, other: Child): Any {
                if (call === other) return call("/shadowed-identity-with-the-subtype")
                return call("/real-after-identity-with-the-subtype")
            }
            fun sameType(call: Holder<Int>, other: Holder<Int>): Any {
                if (call === other) return call("/real-identity-with-the-same-type")
                return call("/real-after-identity-with-the-same-type")
            }
            fun equality(call: Holder<Int>, other: Child): Any {
                if (call == other) return call("/real-equality-with-the-subtype")
                return call("/real-after-equality-with-the-subtype")
            }
            fun anyValue(call: Any): Any {
                if (call !is Child) return false
                return call("/shadowed-any-narrowed-to-the-subtype")
            }
            fun unrelated(call: Holder<Int>, other: Holder<Int>): Any {
                if (other !is Child) return false
                return call("/real-another-value-was-narrowed")
            }
            class Member(val call: Holder<Int>) {
                fun narrowed(): Any {
                    if (call !is Child) return false
                    return call("/shadowed-property-after-the-early-return")
                }
                fun ordinary() = call("/real-ordinary-property")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-after-equality-with-the-subtype", "/real-after-identity-with-the-same-type", "/real-after-identity-with-the-subtype",
                "/real-after-the-subtype-branch", "/real-another-value-was-narrowed", "/real-before-narrowing-to-a-subtype-without-invoke",
                "/real-before-the-early-return", "/real-equality-with-the-subtype", "/real-identity-with-the-same-type", "/real-in-the-else-block",
                "/real-in-the-when-else", "/real-narrowed-to-a-subtype-without-invoke", "/real-ordinary-holder", "/real-ordinary-property",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a narrowing that does not reach the call leaves the wrapper call`() {
        val wrappers = shadowingWrappers()
        // 좁힌 자리와 호출 사이에서 좁히지 않은 흐름과 만나면 Kotlin은 그 호출을 좁혀진 타입으로 풀지 않는다 — 다른 가지가 끝까지 가는 `if`,
        // 닫힌 블록(람다, `for`, `else` 없는 `if`), 조건으로 쓰지 않은 `val`, `||`의 뒤쪽이다. 돌아오지 않는 가지를 지나면 좁혀진 채로 남는다.
        write(
            "src/main/kotlin/dev/example/narrow/flow/Flow.kt",
            """
            package dev.example.narrow.flow
            import dev.example.net.call
            open class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            class Child : Holder<Int>() { operator fun invoke(path: String) = path.length }
            fun fail(): Nothing = throw IllegalStateException()
            fun note() {}
            fun both(call: Holder<Int>): Any {
                if (call is Child) call("/shadowed-in-the-then-branch") else call("/real-in-the-else-branch")
                return call("/real-after-both-branches")
            }
            fun elseLeaves(call: Holder<Int>): Any {
                if (call is Child) note() else return false
                return call("/shadowed-after-an-else-that-leaves")
            }
            fun elseIf(call: Holder<Int>, flag: Boolean): Any {
                if (call is Child) { call("/shadowed-in-the-first-branch") } else if (flag) { call("/real-in-the-second-branch") }
                return call("/real-after-the-branches")
            }
            fun goesOn(call: Holder<Int>): Any {
                if (call !is Child) note()
                return call("/real-after-a-check-that-goes-on")
            }
            fun stops(call: Holder<Int>): Any {
                if (call !is Child) fail()
                return call("/shadowed-after-a-check-that-never-returns")
            }
            fun closedIf(call: Holder<Int>, flag: Boolean): Any {
                if (flag) { if (call !is Child) return false }
                return call("/real-after-a-closed-branch")
            }
            fun closedIfElse(call: Holder<Int>, flag: Boolean): Any {
                if (flag) { if (call !is Child) return false } else { return true }
                return call("/shadowed-after-a-branch-whose-else-leaves")
            }
            fun closedElse(call: Holder<Int>, flag: Boolean): Any {
                if (flag) { note() } else { if (call !is Child) return false }
                return call("/real-after-a-closed-else")
            }
            fun eitherCondition(call: Holder<Int>, flag: Boolean): Any {
                if (call is Child || flag) return call("/real-in-the-branch-of-an-or-condition")
                return call("/real-after-the-branch-of-an-or-condition")
            }
            fun eitherLeaves(call: Holder<Int>, flag: Boolean): Any {
                if (call !is Child || flag) return call("/real-in-the-branch-that-leaves")
                return call("/shadowed-after-an-or-condition-that-leaves")
            }
            fun lambda(call: Holder<Int>): Any {
                run { if (call !is Child) return false }
                return call("/real-after-a-lambda")
            }
            fun loop(call: Holder<Int>, items: List<Int>): Any {
                for (item in items) {
                    if (call !is Child) continue
                    call("/shadowed-in-the-loop-after-continue")
                }
                return call("/real-after-the-loop")
            }
            fun whileLoop(call: Holder<Int>): Any {
                while (call is Child) { return call("/shadowed-in-the-while-body") }
                return call("/real-after-the-while-loop")
            }
            fun tried(call: Holder<Int>): Any {
                try { if (call !is Child) return false } catch (e: IllegalStateException) { note() }
                return call("/real-after-a-try-whose-catch-goes-on")
            }
            fun flag(call: Holder<Int>): Any {
                val isChild = call is Child
                if (isChild) return call("/shadowed-in-the-branch-of-a-stored-check")
                return call("/real-after-the-branch-of-a-stored-check")
            }
            fun unusedFlag(call: Holder<Int>): Any {
                val isChild = call is Child
                return call("/real-after-a-stored-check-nobody-reads")
            }
            fun negatedFlag(call: Holder<Int>): Any {
                val isChild = call is Child
                if (!isChild) return false
                return call("/shadowed-after-a-negated-stored-check")
            }
            fun either(call: Holder<Int>): Any = call is Child || call("/real-on-the-right-of-or").isEmpty()
            fun also(call: Holder<Int>): Any = call is Child && call("/shadowed-on-the-right-of-and") > 0
            fun branch(call: Holder<Int>): Any {
                when (call) { is Child -> note(); else -> note() }
                return call("/real-after-a-when-whose-branches-go-on")
            }
            fun branchLeaves(call: Holder<Int>): Any {
                when (call) { is Child -> note(); else -> return false }
                return call("/shadowed-after-a-when-whose-else-leaves")
            }
            fun scoped(call: Holder<Int>): Any {
                (call as? Child)?.let { return call("/shadowed-in-the-scope-of-a-safe-cast") }
                return call("/real-after-the-scope-of-a-safe-cast")
            }
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-after-a-check-that-goes-on", "/real-after-a-closed-branch", "/real-after-a-closed-else", "/real-after-a-lambda",
                "/real-after-a-stored-check-nobody-reads", "/real-after-a-try-whose-catch-goes-on", "/real-after-a-when-whose-branches-go-on",
                "/real-after-both-branches", "/real-after-the-branch-of-a-stored-check", "/real-after-the-branch-of-an-or-condition",
                "/real-after-the-branches", "/real-after-the-loop", "/real-after-the-scope-of-a-safe-cast", "/real-after-the-while-loop",
                "/real-in-the-branch-of-an-or-condition", "/real-in-the-branch-that-leaves", "/real-in-the-else-branch", "/real-in-the-second-branch",
                "/real-on-the-right-of-or",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a type alias of the package comes before the standard type of the same name`() {
        val wrappers = shadowingWrappers()
        // 같은 패키지의 `typealias Number = String`은 암시적으로 import한 `kotlin.Number`보다 먼저다: `Holder<Number>`의 `invoke`는 문자열을
        // 받는다. 별칭이 가리키는 타입을 따라가므로 `typealias Number = kotlin.Int`면 전처럼 받지 않는다.
        write(
            "src/main/kotlin/dev/example/alias/same/Same.kt",
            """
            package dev.example.alias.same
            import dev.example.net.call
            typealias Number = String
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun use(call: Holder<Number>) = call("/shadowed-by-holder-of-the-alias-of-text")
            fun qualified(call: Holder<kotlin.Number>) = call("/real-holder-of-the-qualified-standard-type")
            fun packageQualified(call: Holder<dev.example.alias.same.Number>) = call("/shadowed-by-holder-of-the-qualified-alias")
            class Lists {
                operator fun <P> MutableList<P>.invoke(path: P) = path.toString().length
                fun use(call: MutableList<Number>) = call("/shadowed-by-mutable-list-of-the-alias-of-text")
                fun qualified(call: MutableList<kotlin.Number>) = call("/real-mutable-list-of-the-qualified-standard-type")
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/same/Other.kt",
            """
            package dev.example.alias.same
            import dev.example.net.call
            fun otherFile(call: Holder<Number>) = call("/shadowed-by-the-alias-in-another-file-of-the-package")
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/whole/Whole.kt",
            """
            package dev.example.alias.whole
            import dev.example.net.call
            typealias Number = kotlin.Int
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun use(call: Holder<Number>) = call("/real-holder-of-the-alias-of-int")
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/imported/Imported.kt",
            """
            package dev.example.alias.imported
            import dev.example.net.call
            import kotlin.String as Number
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun use(call: Holder<Number>) = call("/shadowed-by-holder-of-the-import-alias-of-text")
            """,
        )
        // 다른 패키지의 별칭은 import하지 않으면 보이지 않고, 별표 import한 별칭과 다른 파일의 `private` 별칭도 `kotlin.Number`를 가리지 않는다.
        write(
            "src/main/kotlin/dev/example/alias/hidden/Hidden.kt",
            """
            package dev.example.alias.hidden
            import dev.example.net.call
            private typealias Number = String
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun own(call: Holder<Number>) = call("/shadowed-by-the-private-alias-in-its-own-file")
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/hidden/Other.kt",
            """
            package dev.example.alias.hidden
            import dev.example.net.call
            fun otherFile(call: Holder<Number>) = call("/real-private-alias-of-another-file")
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/elsewhere/Elsewhere.kt",
            """
            package dev.example.alias.elsewhere
            import dev.example.net.call
            class Holder<P> { operator fun invoke(path: P) = path.toString().length }
            fun use(call: Holder<Number>) = call("/real-alias-of-another-package-is-not-visible")
            """,
        )
        write(
            "src/main/kotlin/dev/example/alias/starred/Starred.kt",
            """
            package dev.example.alias.starred
            import dev.example.net.call
            import dev.example.alias.same.*
            class Box<P> { operator fun invoke(path: P) = path.toString().length }
            fun use(call: Box<Number>) = call("/real-star-imported-alias-does-not-hide-the-standard-type")
            """,
        )
        val document = scan(wrappers)

        assertEquals(
            listOf(
                "/real-alias-of-another-package-is-not-visible", "/real-holder-of-the-alias-of-int", "/real-holder-of-the-qualified-standard-type",
                "/real-mutable-list-of-the-qualified-standard-type", "/real-private-alias-of-another-file",
                "/real-star-imported-alias-does-not-hide-the-standard-type",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an invoke that cannot take the call's arguments does not shadow the wrapper`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class WrongArity {
                operator fun String.invoke() = this.length
                val call = "text"
                fun use() = call("/real-no-parameter")
            }
            class WrongType {
                operator fun String.invoke(n: Int) = n
                val call = "text"
                fun use() = call("/real-int-parameter")
            }
            class Action { operator fun invoke() = 1 }
            class ActionUse(val call: Action) { fun use() = call("/real-member-arity") }
            class OneParameter {
                operator fun String.invoke(arg: String) = this + arg
                val call = "text"
                fun use() = call("/shadowed-matching")
                fun two() = call("/real-two-arguments", "POST")
                fun named() = call(arg = "/shadowed-named")
                fun otherName() = call(path = "/real-other-name")
            }
            class Defaults {
                operator fun String.invoke(path: String, retries: Int = 1, vararg tags: String) = path + retries + tags.size
                val call = "text"
                fun use() = call("/shadowed-default")
            }
            class Varargs {
                operator fun String.invoke(vararg parts: String) = parts.size
                val call = "text"
                fun use() = call("/shadowed-vararg", "POST")
            }
            class Widening {
                operator fun String.invoke(value: Any) = value
                operator fun Int.invoke(value: CharSequence?) = value
                operator fun Long.invoke(count: Long, path: String) = path + count
                val call = "text"
                fun use() = call("/shadowed-any-parameter")
                fun nullable(call: Int) = call("/shadowed-charsequence-parameter")
                fun integer(call: Long) = call(1, "/shadowed-integer-literal-as-long")
            }
            class ProjectParameter {
                operator fun String.invoke(value: Action) = value
                val call = "text"
                fun use() = call("/real-project-parameter")
            }
            class FunctionParameter {
                operator fun String.invoke(block: () -> Unit) = block()
                val call = "text"
                fun use() = call("/real-function-parameter")
            }
            class GenericParameter {
                operator fun <T> String.invoke(value: T) = value
                val call = "text"
                fun use() = call("/shadowed-generic-parameter")
            }
            """,
        )
        val document = scan(wrappers)

        // 받지 못하는 `invoke`는 후보가 아니어서 컴파일러가 import한 래퍼로 넘어간다: 인자 수가 다르거나(기본값과 `vararg`는 센다),
        // 이름 붙인 인자의 이름이 없거나, 리터럴의 타입이 매개변수 타입에 들지 않는다. 멤버 `invoke`도 같다.
        assertEquals(
            listOf(
                "/real-function-parameter", "/real-int-parameter", "/real-member-arity", "/real-no-parameter", "/real-other-name",
                "/real-project-parameter", "/real-two-arguments",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a comma inside type arguments does not split a call argument or a parameter`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class Action {
                operator fun invoke(path: String, options: Any) = path + options
            }
            class Config(val call: Action) {
                fun typed() = call("/shadowed-type-arguments", mapOf<String, Int>("a" to 1))
                fun inferred() = call("/shadowed-inferred", mapOf("a" to 1))
                fun cast(value: Any) = call("/shadowed-cast", value as Map<String, Int>)
                fun nested() = call("/shadowed-nested-type-arguments", emptyMap<String, Map<String, (Int, Int) -> Int>>())
            }
            class Tags {
                val call = "tag"
                operator fun String.invoke(path: String, options: Any) = path + options
                fun typed() = call("/shadowed-extension-type-arguments", mapOf<String, Int>("a" to 1))
                fun inferred() = call("/shadowed-extension-inferred", mapOf("a" to 1))
            }
            class TypedParameter {
                val call = "tag"
                operator fun String.invoke(path: String, options: Map<String, Int>) = path + options
                fun use() = call("/shadowed-parameter-type-arguments", emptyMap())
            }
            class OneParameter {
                val call = "tag"
                operator fun String.invoke(path: String) = this + path
                fun use() = call("/real-second-argument", listOf<Pair<String, Int>>().joinToString())
            }
            class Comparisons {
                val call = "tag"
                operator fun String.invoke(path: String, low: Boolean, high: Boolean) = path + low + high
                fun use(a: Int, b: Int) = call("/shadowed-comparisons", a < 1, b > 2)
            }
            """,
        )
        val document = scan(wrappers)

        // `mapOf<String, Int>(…)`은 인자 하나다. 타입 인자의 쉼표에서 갈라 인자를 셋으로 세면 매개변수 둘인 `invoke`를 후보에서 빼고
        // 래퍼 호출로 낸다 — 타입 표기만 지운 `mapOf(…)`와 답이 달라진다. 매개변수 타입 `Map<String, Int>`도 같다. 수 리터럴과 견주는
        // `a < 1, b > 2`는 타입 인자가 아니라 인자 둘이다.
        assertEquals(listOf("/real-second-argument"), document.facts.mapNotNull { it.channel }.sorted())
    }

    @Test
    fun `comparisons against a function call stay separate call arguments`() {
        write("src/main/kotlin/dev/example/net/Probe.kt", "package dev.example.net\nfun probe(path: String, low: Boolean = false, high: Boolean = false): String = path")
        val probe = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net.ProbeKt", name = "probe",
            methodArg = null, pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "GET",
            methodEnum = emptyMap(), pathAnchor = "root", service = null,
        )
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.probe
            class Comparisons {
                val probe = "tag"
                operator fun String.invoke(path: String, low: Boolean, high: Boolean) = path + low + high
                fun min() = 1
                fun call(a: Int, b: Int) = probe("/shadowed-call-comparison", a < min(), b > 2)
                fun callWithArguments(a: Int, b: Int) = probe("/shadowed-call-with-arguments-comparison", a < maxOf(a, b), b > 2)
                fun number(a: Int, b: Int) = probe("/shadowed-number-comparison", a < 1, b > 2)
                fun parenthesized(a: Int, b: Int) = probe("/shadowed-parenthesized-comparison", (a < min()), (b > 2))
                fun member(a: Int, b: Int, limits: List<Int>) = probe("/shadowed-member-call-comparison", a < limits.first(), b > limits.last())
                fun product(a: Int, b: Int, scale: Int) = probe("/shadowed-product-comparison", a < (b * scale), b > 2)
                fun productAfter(a: Int, b: Int, scale: Int) = probe("/shadowed-product-after-comparison", a < scale, (a * b) > 2)
                fun bareProduct(a: Int, b: Int, scale: Int) = probe("/shadowed-bare-product-comparison", a < b * scale, b > 2)
                fun groupedProduct(a: Int, b: Int, scale: Int) = probe("/shadowed-grouped-product-comparison", (a < (b * scale)), b > 2)
                fun memberOut(a: Int, b: Int, scale: Int) = probe("/shadowed-member-out-comparison", a < scale.out(), b > 2)
                fun infixOut(a: Int, b: Int, scale: Int) = probe("/shadowed-infix-out-comparison", a < scale out (b), b > 2)
                fun bareInfixOut(a: Int, b: Int, scale: Int) = probe("/shadowed-bare-infix-out-comparison", a < scale out b, b > 2)
                fun bareInfixShl(a: Int, b: Int, scale: Int) = probe("/shadowed-bare-infix-shl-comparison", a < scale shl b, b > 2)
                val limit = 1
                fun label(a: Int, b: Int) = probe("/shadowed-label-comparison", a < this@Comparisons.min(), b > 2)
                fun labelSpaceDot(a: Int, b: Int) = probe("/shadowed-label-space-dot-comparison", a < this@Comparisons .min(), b > 2)
                fun labelDotSpace(a: Int, b: Int) = probe("/shadowed-label-dot-space-comparison", a < this@Comparisons. min(), b > 2)
                fun labelDotComment(a: Int, b: Int) = probe("/shadowed-label-dot-comment-comparison", a < this@Comparisons. /* keep */ min(), b > 2)
                fun labelProperty(a: Int, b: Int) = probe("/shadowed-label-property-comparison", a < this@Comparisons.limit, b > 2)
            }
            class TooFew {
                val probe = "tag"
                operator fun String.invoke(path: String, low: Boolean) = path + low
                fun min() = 1
                fun call(a: Int, b: Int) = probe("/real-call-comparison", a < min(), b > 2)
                fun callWithArguments(a: Int, b: Int) = probe("/real-call-with-arguments-comparison", a < maxOf(a, b), b > 2)
                fun parenthesized(a: Int, b: Int) = probe("/real-parenthesized-comparison", (a < min()), (b > 2))
                fun one(a: Int) = probe("/shadowed-one-comparison", a < min())
                fun product(a: Int, b: Int, scale: Int) = probe("/real-product-comparison", a < (b * scale), b > 2)
                fun productAfter(a: Int, b: Int, scale: Int) = probe("/real-product-after-comparison", a < scale, (a * b) > 2)
                fun bareProduct(a: Int, b: Int, scale: Int) = probe("/real-bare-product-comparison", a < b * scale, b > 2)
                fun groupedProduct(a: Int, b: Int, scale: Int) = probe("/real-grouped-product-comparison", (a < (b * scale)), b > 2)
                fun memberOut(a: Int, b: Int, scale: Int) = probe("/real-member-out-comparison", a < scale.out(), b > 2)
                fun infixOut(a: Int, b: Int, scale: Int) = probe("/real-infix-out-comparison", a < scale out (b), b > 2)
                fun bareInfixOut(a: Int, b: Int, scale: Int) = probe("/real-bare-infix-out-comparison", a < scale out b, b > 2)
                fun bareInfixShl(a: Int, b: Int, scale: Int) = probe("/real-bare-infix-shl-comparison", a < scale shl b, b > 2)
                val limit = 1
                fun label(a: Int, b: Int) = probe("/real-label-comparison", a < this@TooFew.min(), b > 2)
                fun labelSpaceDot(a: Int, b: Int) = probe("/real-label-space-dot-comparison", a < this@TooFew .min(), b > 2)
                fun labelDotSpace(a: Int, b: Int) = probe("/real-label-dot-space-comparison", a < this@TooFew. min(), b > 2)
                fun labelDotComment(a: Int, b: Int) = probe("/real-label-dot-comment-comparison", a < this@TooFew. /* keep */ min(), b > 2)
                fun labelProperty(a: Int, b: Int) = probe("/real-label-property-comparison", a < this@TooFew.limit, b > 2)
            }
            fun Int.out() = this
            infix fun Int.out(other: Int) = this + other
            class FunctionTypes {
                val probe = "tag"
                operator fun String.invoke(path: String, options: Any) = path + options
                fun typed() = probe("/shadowed-function-type-arguments", mapOf<String, (Int, Int) -> Int>())
                fun annotated() = probe("/shadowed-annotated-type-arguments", mapOf<@Rank(1) String, Int>())
            }
            @Target(AnnotationTarget.TYPE)
            annotation class Rank(val rank: Int = 1)
            fun simple() = probe("/real-simple")
            """,
        )
        val document = scan(listOf(probe))

        // `a < min(), b > 2`는 비교 둘이다. 그 사이의 쉼표를 타입 인자의 쉼표로 읽으면 인자 셋을 둘로 세어, 매개변수 셋인 `invoke`를
        // 후보에서 빼거나 매개변수 둘인 `invoke`를 후보로 넣는다. 비교를 괄호로 감싼 표기와 답이 같아야 한다. 함수 타입의 괄호와 타입
        // 어노테이션의 인자는 타입 인자 안에 올 수 있다. 곱셈의 `*`는 별표 프로젝션이 아니고, 식 뒤의 `out`은 변성 표기가 아니라 멤버
        // 호출이나 중위 호출이다. 이름 둘이 공백만 두고 이어지는 괄호 없는 중위 호출(`scale out b`, `scale shl b`)도 타입 인자가 아니다.
        // 이름에 붙여 쓴 `@`는 타입 어노테이션이 아니라 라벨이다 — `this@Comparisons .min()`은 점 주변에 공백이나 주석이 있어도 식이다.
        assertEquals(
            listOf(
                "/real-bare-infix-out-comparison", "/real-bare-infix-shl-comparison", "/real-bare-product-comparison",
                "/real-call-comparison", "/real-call-with-arguments-comparison", "/real-grouped-product-comparison",
                "/real-infix-out-comparison", "/real-label-comparison", "/real-label-dot-comment-comparison",
                "/real-label-dot-space-comparison", "/real-label-property-comparison", "/real-label-space-dot-comparison",
                "/real-member-out-comparison", "/real-parenthesized-comparison", "/real-product-after-comparison",
                "/real-product-comparison", "/real-simple",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a parenthesized type or a spaced annotation inside type arguments is still one call argument`() {
        write("src/main/kotlin/dev/example/net/Probe.kt", "package dev.example.net\nfun probe(path: String, options: Any? = null): String = path")
        val probe = HttpWrapperDeclaration(
            language = "kotlin", kind = "function", owner = "dev.example.net.ProbeKt", name = "probe",
            methodArg = null, pathArg = HttpWrapperArgument(0, "path"), defaultMethod = "GET",
            methodEnum = emptyMap(), pathAnchor = "root", service = null,
        )
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.probe
            @Target(AnnotationTarget.TYPE)
            annotation class Rank(val rank: Int = 1)
            @Target(AnnotationTarget.TYPE)
            annotation class Label(val text: String = "")
            @Target(AnnotationTarget.TYPE)
            annotation class Mark
            class TwoParameters {
                operator fun invoke(path: String, options: Any) = path + options
            }
            class Config(val probe: TwoParameters) {
                fun grouped() = probe("/shadowed-grouped-type", mapOf<String, (Int)>("a" to 1))
                fun cast(value: Any) = probe("/shadowed-grouped-cast", value as Map<(String), Int>)
                fun receiver() = probe("/shadowed-grouped-receiver", emptyMap<String, (Int).(String) -> String>())
                fun projected() = probe("/shadowed-grouped-projection", emptyMap<String, List<out (Int)>>())
                fun annotatedGroup() = probe("/shadowed-annotated-grouped-type", emptyMap<String, @Rank(1) (Int)>())
                fun plain() = probe("/shadowed-plain-type", mapOf<String, Int>("a" to 1))
                fun callback() = probe("/shadowed-nullable-function-type", emptyMap<String, ((Int) -> String)?>())
                fun spaced() = probe("/shadowed-spaced-annotation", emptyMap<String, @Rank (1) Int>())
                fun commented() = probe("/shadowed-commented-annotation", emptyMap<String, @Rank /* keep */ (1) Int>())
                fun text() = probe("/shadowed-spaced-text-annotation", emptyMap<String, @Label ("x") Int>())
                fun star(value: Any) = probe("/shadowed-star-projection", value as Map<String, *>)
                fun stars() = probe("/shadowed-star-projections", emptyList<Map<*, *>>())
                fun variance() = probe("/shadowed-variance-words", emptyList<MutableMap<in String, out Int>>())
                fun modifier() = probe("/shadowed-suspend-word", emptyMap<String, suspend String.() -> Unit>())
                fun annotated() = probe("/shadowed-annotation-word", emptyMap<String, @Label Int>())
                fun qualified() = probe("/shadowed-qualified-annotation", emptyMap<String, @dev.example.feature.Label Int>())
                fun dotThenSpace() = probe("/shadowed-qualified-annotation-dot-space", emptyMap<String, @dev.example.feature. Label Int>())
                fun spaceThenDot() = probe("/shadowed-qualified-annotation-space-dot", emptyMap<String, @dev.example.feature .Label Int>())
                fun dotThenComment() = probe("/shadowed-qualified-annotation-dot-comment", emptyMap<String, @dev.example.feature. /* keep */ Label Int>())
                fun dotThenLine() = probe(
                    "/shadowed-qualified-annotation-dot-line",
                    emptyMap<String, @dev.example.feature.
                        Label Int>(),
                )
                fun dotThenArguments() = probe("/shadowed-qualified-annotation-dot-arguments", emptyMap<String, @dev.example.feature. Rank(1) Int>())
                fun joined() = probe("/shadowed-joined-annotations", emptyMap<String, @Rank@Label Int>())
                fun joinedQualified() = probe("/shadowed-joined-qualified-annotations", emptyMap<String, @dev.example.feature.Rank@dev.example.feature.Label Int>())
                fun joinedArguments() = probe("/shadowed-joined-annotation-arguments", emptyMap<String, @Rank@Label() Int>())
                fun joinedThenDot() = probe("/shadowed-joined-annotation-dot-space", emptyMap<String, @Rank@dev.example.feature. Label Int>())
                fun dotThenJoined() = probe("/shadowed-dot-space-joined-annotation", emptyMap<String, @dev.example.feature. Rank@Label Int>())
                fun joinedThree() = probe("/shadowed-three-joined-annotations", emptyMap<String, @Rank@Label@Mark Int>())
            }
            class ThreeParameters {
                operator fun invoke(path: String, left: Any, right: Any) = path + left + right
            }
            class Wide(val probe: ThreeParameters) {
                fun grouped() = probe("/real-grouped-type", mapOf<String, (Int)>("a" to 1))
                fun cast(value: Any) = probe("/real-grouped-cast", value as Map<(String), Int>)
                fun receiver() = probe("/real-grouped-receiver", emptyMap<String, (Int).(String) -> String>())
                fun projected() = probe("/real-grouped-projection", emptyMap<String, List<out (Int)>>())
                fun annotatedGroup() = probe("/real-annotated-grouped-type", emptyMap<String, @Rank(1) (Int)>())
                fun plain() = probe("/real-plain-type", mapOf<String, Int>("a" to 1))
                fun callback() = probe("/real-nullable-function-type", emptyMap<String, ((Int) -> String)?>())
                fun spaced() = probe("/real-spaced-annotation", emptyMap<String, @Rank (1) Int>())
                fun commented() = probe("/real-commented-annotation", emptyMap<String, @Rank /* keep */ (1) Int>())
                fun text() = probe("/real-spaced-text-annotation", emptyMap<String, @Label ("x") Int>())
                fun star(value: Any) = probe("/real-star-projection", value as Map<String, *>)
                fun stars() = probe("/real-star-projections", emptyList<Map<*, *>>())
                fun variance() = probe("/real-variance-words", emptyList<MutableMap<in String, out Int>>())
                fun modifier() = probe("/real-suspend-word", emptyMap<String, suspend String.() -> Unit>())
                fun annotated() = probe("/real-annotation-word", emptyMap<String, @Label Int>())
                fun qualified() = probe("/real-qualified-annotation", emptyMap<String, @dev.example.feature.Label Int>())
                fun dotThenSpace() = probe("/real-qualified-annotation-dot-space", emptyMap<String, @dev.example.feature. Label Int>())
                fun spaceThenDot() = probe("/real-qualified-annotation-space-dot", emptyMap<String, @dev.example.feature .Label Int>())
                fun dotThenComment() = probe("/real-qualified-annotation-dot-comment", emptyMap<String, @dev.example.feature. /* keep */ Label Int>())
                fun dotThenLine() = probe(
                    "/real-qualified-annotation-dot-line",
                    emptyMap<String, @dev.example.feature.
                        Label Int>(),
                )
                fun dotThenArguments() = probe("/real-qualified-annotation-dot-arguments", emptyMap<String, @dev.example.feature. Rank(1) Int>())
                fun joined() = probe("/real-joined-annotations", emptyMap<String, @Rank@Label Int>())
                fun joinedQualified() = probe("/real-joined-qualified-annotations", emptyMap<String, @dev.example.feature.Rank@dev.example.feature.Label Int>())
                fun joinedArguments() = probe("/real-joined-annotation-arguments", emptyMap<String, @Rank@Label() Int>())
                fun joinedThenDot() = probe("/real-joined-annotation-dot-space", emptyMap<String, @Rank@dev.example.feature. Label Int>())
                fun dotThenJoined() = probe("/real-dot-space-joined-annotation", emptyMap<String, @dev.example.feature. Rank@Label Int>())
                fun joinedThree() = probe("/real-three-joined-annotations", emptyMap<String, @Rank@Label@Mark Int>())
            }
            """,
        )
        val document = scan(listOf(probe))

        // 타입 하나를 묶은 괄호(`(Int)`, `(Int).(String) -> String`)와 이름 뒤에 공백이나 주석을 둔 어노테이션의 인자(`@Rank (1)`)는
        // 타입 인자 안에 올 수 있다. 어느 표기든 호출 인자는 둘이라 매개변수 둘인 `invoke`가 받고, 매개변수 셋인 `invoke`는 받지 못해
        // 래퍼 호출이다 — 괄호를 뗀 표기(`plain`)와 답이 같아야 한다. 한정한 어노테이션 이름은 점 양쪽에 공백, 주석, 줄바꿈을 둘 수
        // 있다(`@dev.example.feature. Label`). 어노테이션을 붙여 써도(`@Rank@Label Int`) 뒤의 `@`는 라벨이 아니라 어노테이션이다.
        assertEquals(
            listOf(
                "/real-annotated-grouped-type", "/real-annotation-word", "/real-commented-annotation", "/real-dot-space-joined-annotation",
                "/real-grouped-cast", "/real-grouped-projection", "/real-grouped-receiver", "/real-grouped-type",
                "/real-joined-annotation-arguments", "/real-joined-annotation-dot-space", "/real-joined-annotations",
                "/real-joined-qualified-annotations", "/real-nullable-function-type", "/real-plain-type",
                "/real-qualified-annotation", "/real-qualified-annotation-dot-arguments", "/real-qualified-annotation-dot-comment",
                "/real-qualified-annotation-dot-line", "/real-qualified-annotation-dot-space", "/real-qualified-annotation-space-dot",
                "/real-spaced-annotation", "/real-spaced-text-annotation", "/real-star-projection", "/real-star-projections",
                "/real-suspend-word", "/real-three-joined-annotations", "/real-variance-words",
            ),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an integer literal beyond the Int range is a Long value`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/feature/Feature.kt",
            """
            package dev.example.feature
            import dev.example.net.call
            class WithImplicitLong {
                operator fun Long.invoke(path: String) = this + path.length
                fun use(): Long {
                    val call = 3_000_000_000
                    return call("/shadowed-implicit-long")
                }
                fun hex(): Long {
                    val call = 0xFFFF_FFFF
                    return call("/shadowed-hex-long")
                }
                fun binary(): Long {
                    val call = 0b1000_0000_0000_0000_0000_0000_0000_0000
                    return call("/shadowed-binary-long")
                }
                fun negative(): Long {
                    val call = -3_000_000_000
                    return call("/shadowed-negative-long")
                }
                fun small(): String {
                    val call = 2_147_483_647
                    return call("/real-int-max")
                }
                fun smallHex(): String {
                    val call = 0x7FFF_FFFF
                    return call("/real-hex-int")
                }
                fun smallBinary(): String {
                    val call = 0b0111
                    return call("/real-binary-int")
                }
            }
            class MemberLong {
                operator fun Long.invoke(path: String) = path
                val call = 3_000_000_000
                fun use() = call("/shadowed-member-implicit-long")
            }
            class MemberInt {
                operator fun Long.invoke(path: String) = path
                val call = 3_000
                fun use() = call("/real-member-int")
            }
            """,
        )
        val document = scan(wrappers)

        // 접미사 없는 정수는 `Int`에 들지 않으면 `Long`이다. 밑줄과 진법을 풀어 크기를 본다. 가려진 호출의 대상은 `Long.invoke`다.
        assertEquals(
            listOf("/real-binary-int", "/real-hex-int", "/real-int-max", "/real-member-int"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `a local type in the wrapper package is not the wrapper type`() {
        val wrappers = shadowingWrappers()
        write(
            "src/main/kotlin/dev/example/net/Local.kt",
            """
            package dev.example.net
            fun samePackage() {
                Endpoint("GET", "/same-before")
                run {
                    class Endpoint(val verb: String, val path: String)
                    Endpoint("GET", "/same-shadowed")
                }
                Endpoint("GET", "/same-after")
            }
            fun sameTyped() {
                class Api { fun get(path: String) = path; fun inside() = get("/same-shadowed-member") }
                val obj: Api = Api()
                obj.get("/same-shadowed-receiver")
            }
            fun realTyped() {
                val obj: Api = Api()
                obj.get("/same-real-receiver")
            }
            """,
        )
        val document = scan(wrappers)

        // 안쪽 대상은 `LocalKt$samePackage$1$Endpoint`, `LocalKt$sameTyped$Api`다. 소스 사슬로 만든 이름만 래퍼와 같다.
        assertEquals(
            listOf("/same-after", "/same-before", "/same-real-receiver"),
            document.facts.mapNotNull { it.channel }.sorted(),
        )
    }

    @Test
    fun `an interpolated name outside ASCII is one dynamic value and does not stop the scan`() {
        val d = "$"
        write(
            "src/main/kotlin/dev/example/feature/Items.kt",
            """
            package dev.example.feature
            import java.net.URL
            const val 기준 = "https://api.example.com/constant"
            fun health() = URL("https://api.example.com/health").openConnection()
            fun item(식별자: String) = URL("https://api.example.com/items/${d}식별자").openConnection()
            fun mixed() { val id한글 = read(); URL("https://api.example.com/mixed/${d}id한글/tail").openConnection() }
            fun braced() { val 식별자 = read(); URL("https://api.example.com/braced/$d{식별자}/tail").openConnection() }
            fun digits() { val 값2 = read(); URL("https://api.example.com/digits/${d}값2/suffix").openConnection() }
            fun quoted() { val `두 단어` = read(); URL("https://api.example.com/quoted/$d`두 단어`/tail").openConnection() }
            fun constant() = URL("${d}기준/tail").openConnection()
            fun price() = URL("https://api.example.com/price/$d/5${d}_").openConnection()
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Other.kt",
            "package dev.example.feature\nimport java.net.URL\nfun other() = URL(\"https://api.example.com/other\").openConnection()",
        )
        val facts = scan().facts.associateBy { it.symbol!!.qualifiedName.substringAfterLast('.') }

        assertEquals(setOf("health", "item", "mixed", "braced", "digits", "quoted", "constant", "price", "other"), facts.keys)
        assertEquals(
            listOf("/health", "/items/{}", "/mixed/{}/tail", "/braced/{}/tail", "/digits/{}/suffix", "/quoted/{}/tail", "/other"),
            listOf("health", "item", "mixed", "braced", "digits", "quoted", "other").map { facts.getValue(it).channel },
        )
        val located = listOf("health", "item", "mixed", "braced", "digits", "quoted", "other").map(facts::getValue)
        assertEquals(listOf<String?>("api.example.com"), located.map { it.route?.authority }.distinct())
        assertTrue(located.none { it.dynamic })
        // 색인이 읽지 못한 이름의 상수는 모르는 base 하나다. 이름 일부를 경로로 남기지 않는다.
        assertEquals("/tail", facts.getValue("constant").channel)
        assertNull(facts.getValue("constant").route?.authority)
    }

    @Test
    fun `wrapper arguments keep their positions past templates lambdas and array initializers`() {
        val d = "$"
        write(
            "src/main/kotlin/dev/example/net/Api.kt",
            """
            package dev.example.net
            class Api {
                fun post(extra: Any?, path: String, method: String = "POST"): String = path
            }
            """,
        )
        write(
            "src/main/kotlin/dev/example/feature/Screen.kt",
            """
            package dev.example.feature
            import dev.example.net.Api
            class Screen(private val api: Api) {
                fun template(map: Map<String, String>) = api.post("x$d{map["a,b"]}", "/template", "PUT")
                fun closing(id: String) = api.post(null, "/closing/$d{id.replace(")", "")}", "DELETE")
                fun lambda() = api.post({ a: Int, b: Int -> a + b }, "/lambda", "PATCH")
                fun defaulted(block: (Int, Int) -> Unit = { a, b -> }, client: Api) = client.post(arrayOf(1, 2), "/default-lambda")
            }
            """,
        )
        write(
            "src/main/java/dev/example/feature/Legacy.java",
            """
            package dev.example.feature;
            import dev.example.net.Api;
            class Legacy {
                void array(Api api) { api.post(new String[]{"a", "b"}, "/array", "PUT"); }
            }
            """,
        )
        val post = sendWrapper(owner = "dev.example.net.Api", name = "post").copy(methodArg = HttpWrapperArgument(2, "method"), pathArg = HttpWrapperArgument(1, "path"))
        val facts = scan(listOf(post)).facts.associateBy { it.symbol!!.qualifiedName.substringAfterLast('.') }

        assertEquals(
            mapOf(
                "template" to ("/template" to "PUT"), "closing" to ("/closing/{}" to "DELETE"), "lambda" to ("/lambda" to "PATCH"),
                "defaulted" to ("/default-lambda" to "POST"), "array" to ("/array" to "PUT"),
            ),
            facts.mapValues { it.value.channel to it.value.method },
        )
    }

    @Test
    fun `stale or unused wrapper declarations are reported instead of reading as no calls`() {
        write("src/main/kotlin/dev/example/net/Endpoint.kt", endpointSource)
        val missing = sendWrapper(owner = "dev.example.net.Missing")
        val wrongName = sendWrapper(owner = "dev.example.net.Endpoint", name = "absent")
        val unused = endpointWrapper().copy(owner = "dev.example.net.Verb")
        val swift = endpointWrapper().copy(language = "swift", owner = "Net.Endpoint", name = "init")
        val document = scan(listOf(missing, wrongName, unused, swift))

        val limitation = document.limitations.single { it.startsWith("http-wrapper-unresolved:") }
        assertTrue(limitation.startsWith("http-wrapper-unresolved: 3 declared kotlin wrapper(s)"), limitation)
        assertTrue("dev.example.net.Missing.send" in limitation)
        assertTrue("dev.example.net.Endpoint.absent" in limitation)
        assertTrue(document.facts.isEmpty())
    }

    @Test
    fun `undeclared sinks are counted without guessing facts`() {
        write(
            "src/main/kotlin/dev/example/net/Raw.kt",
            """
            package dev.example.net
            import java.net.URL
            import java.net.HttpURLConnection
            class Raw(private val base: String) {
                fun call(path: String): String {
                    val connection = URL(base + path).openConnection() as HttpURLConnection
                    return connection.responseMessage
                }
                fun forward(url: String) = open(URL(url))
                fun validate(url: String) = require(URL(url).protocol == "https")
                private fun open(url: URL) = url.openStream()
            }
            """,
        )
        val document = scan()

        assertTrue(document.facts.isEmpty(), document.facts.toString())
        assertTrue(
            document.limitations.contains(
                "http-wrapper-undeclared: 2 HTTP sink(s) pass enclosing-function parameters into a request path; declare the wrapper in http-wrappers to resolve its callers",
            ),
            document.limitations.toString(),
        )
    }

    @Test
    fun `java net url requests carry proven verbs, stripped urls and masked segments`() {
        write(
            "src/main/kotlin/dev/example/net/Direct.kt",
            """
            package dev.example.net
            import java.net.*

            private const val HOST = "https://user:secret@API.Example.com"

            class Direct(private val base: String, private val flag: Boolean) {
                fun health(): String = URL("${'$'}HOST/health?token=abc#top").readText()
                fun post() {
                    val connection = URL("https://api.example.com/v1/items").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
                fun upload() {
                    val url = URL("https://api.example.com/v1/upload")
                    val connection = url.openConnection() as HttpURLConnection
                    connection.doOutput = true
                }
                fun maybe() {
                    val connection = URL("https://api.example.com/v1/maybe").openConnection() as HttpURLConnection
                    if (flag) connection.requestMethod = "PUT"
                }
                fun scoped() {
                    (URL("https://api.example.com/v1/scoped").openConnection() as HttpURLConnection).apply {
                        requestMethod = "DELETE"
                    }
                }
                fun hook() = URL("https://hooks.slack.com/services/T0/B0/abcdefghij1234567890").openStream()
                fun token() = URL("https://api.example.com/v1/items/550e8400e29b41d4a716446655440000").readBytes()
                fun ambiguous() = URL(base + "items").readText()
                fun based() = URL(base + "/v1/based").readText()
                fun parsed() = URL("https://api.example.com/v1/parsed").host
            }
            """,
        )
        val document = scan()

        val health = document.at(7)
        assertEquals("/health", health.channel)
        assertEquals("GET", health.method)
        assertEquals("api.example.com", health.route?.authority)
        assertEquals(true, health.route?.queryTailStripped)
        assertEquals("POST", document.at(9).method)
        assertEquals("/v1/items", document.at(9).channel)
        assertEquals("POST", document.at(13).method)
        assertEquals(true, document.at(18).route?.methodDynamic)
        assertEquals("DELETE", document.at(22).method)
        assertEquals("/{}/{}/{}/{}", document.at(26).channel)
        assertEquals(4, document.at(26).route?.maskedSegments)
        assertEquals("/v1/items/{}", document.at(27).channel)
        assertEquals(1, document.at(27).route?.maskedSegments)
        assertTrue(document.at(28).dynamic)
        assertEquals("base", document.at(29).route?.pathAnchor)
        assertEquals("/v1/based", document.at(29).channel)
        assertTrue(document.facts.none { it.location.line == 30 })
        assertTrue(document.limitations.any { it.startsWith("ambiguous-base-join: 1 call(s)") }, document.limitations.toString())
        assertTrue(document.facts.none { it.channel.orEmpty().contains("secret") || it.channel.orEmpty().contains("token") })
    }

    @Test
    fun `java sources use new URL, setRequestMethod and static final constants`() {
        write(
            "src/main/java/dev/example/Legacy.java",
            """
            package dev.example;

            import java.net.HttpURLConnection;
            import java.net.URL;

            public class Legacy {
                private static final String ITEMS = "https://api.example.com/v1/items";

                public void remove(String id) throws Exception {
                    HttpURLConnection connection = (HttpURLConnection) new URL(ITEMS + "/" + id).openConnection();
                    connection.setRequestMethod("DELETE");
                }

                public void price() throws Exception {
                    URL url = new URL("https://api.example.com/v1/${'$'}price");
                    url.openStream();
                }
            }
            """,
        )
        val document = scan()

        assertEquals("/v1/items/{}", document.at(10).channel)
        assertEquals("DELETE", document.at(10).method)
        assertEquals("dev.example.Legacy.remove", document.at(10).symbol?.qualifiedName)
        // Java 문자열의 `$`는 보간이 아니라 리터럴이다.
        assertEquals("/v1/\$price", document.at(15).channel)
    }

    @Test
    fun `snapshot symbol follows the enclosing function after a double quote character literal`() {
        val path = "src/main/kotlin/dev/example/net/Direct.kt"
        write(
            path,
            """
            package dev.example.net
            import java.net.*

            class Direct {
                fun isQuote(c: Char): Boolean {
                    return c == '"'
                }
                fun post() {
                    val connection = URL("https://api.example.com/v1/items").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
            }
            """,
        )
        val graph = CodeGraph(listOf(
            GraphNode(NodeId("method:dev/example/net/Direct#isQuote(C)Z"), "isQuote", NodeKind.METHOD, location = SourceLocation(path, 6)),
            GraphNode(NodeId("method:dev/example/net/Direct#post()V"), "post", NodeKind.METHOD, location = SourceLocation(path, 9)),
        ), emptyList())

        val fact = RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z", graph = graph).facts.single()

        assertEquals("/v1/items", fact.channel)
        // `'"'`를 문자열 시작으로 읽으면 isQuote 범위가 파일 끝까지 늘어나 호출이 isQuote에 붙는다.
        assertEquals("method:dev/example/net/Direct#post()V", fact.symbol?.usr)
    }

    @Test
    fun `calls after an apostrophe inside a backtick name are still scanned`() {
        // 백틱 이름 속 `'`를 문자 리터럴 시작으로 읽으면 가린 뷰에서 파일 끝까지가 문자열이 되어, 뒤의 호출을 사실로 내지 못했다.
        val path = "src/main/kotlin/dev/example/net/Direct.kt"
        write(
            path,
            """
            package dev.example.net
            import java.net.*

            class Direct {
                fun `isn't ready`(): Boolean = false
                fun post() {
                    val connection = URL("https://api.example.com/v1/items").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
            }
            """,
        )
        val graph = CodeGraph(listOf(
            GraphNode(NodeId("method:dev/example/net/Direct#post()V"), "post", NodeKind.METHOD, location = SourceLocation(path, 7)),
        ), emptyList())

        val fact = RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z", graph = graph).facts.single()

        assertEquals("/v1/items", fact.channel)
        assertEquals("POST", fact.method)
        assertEquals("dev.example.net.Direct.post", fact.symbol?.qualifiedName)
        assertEquals("method:dev/example/net/Direct#post()V", fact.symbol?.usr)
    }

    @Test
    fun `retrofit annotations map paths through rfc 3986 anchors`() {
        write(
            "src/main/kotlin/dev/example/api/Service.kt",
            """
            package dev.example.api

            import retrofit2.http.*

            private const val USERS = "users"

            interface Service {
                @GET("${'$'}USERS/{id}")
                suspend fun user(@Path("id") id: String): Any

                @Headers("Accept: application/json")
                @POST("/v1/items?draft=true")
                fun create(@Body body: Any): Any

                @GET
                fun raw(@Url url: String): Any

                @HTTP(method = "PATCH", path = "/v1/items/{id}", hasBody = true)
                fun patch(@Path("id") id: String): Any

                @HTTP(method = "purge", path = "/v1/cache")
                fun purge(): Any

                @GET("files/{name}.json")
                fun file(@Path("name") name: String): Any
            }
            """,
        )
        val document = scan()

        val user = document.at(8)
        assertEquals("/users/{}", user.channel)
        assertEquals("base", user.route?.pathAnchor)
        assertEquals("GET", user.method)
        assertEquals("dev.example.api.Service.user", user.symbol?.qualifiedName)
        assertEquals("/v1/items", document.at(12).channel)
        assertEquals("root", document.at(12).route?.pathAnchor)
        assertEquals(true, document.at(12).route?.queryTailStripped)
        assertTrue(document.at(15).dynamic)
        assertNull(document.at(15).channel)
        assertEquals("PATCH", document.at(18).method)
        assertEquals("/v1/items/{}", document.at(18).channel)
        assertEquals(true, document.at(21).route?.methodDynamic)
        assertTrue(document.at(24).dynamic)
        assertEquals("/files/", document.at(24).channelPrefix)
    }

    @Test
    fun `retrofit in java interfaces is read from the method signature`() {
        write(
            "src/main/java/dev/example/api/JavaService.java",
            """
            package dev.example.api;
            import retrofit2.Call;
            import retrofit2.http.DELETE;
            import retrofit2.http.Path;
            public interface JavaService {
                @DELETE("/v1/items/{id}")
                Call<Void> remove(@Path("id") String id);
            }
            """,
        )
        val fact = scan().facts.single()
        assertEquals("DELETE", fact.method)
        assertEquals("/v1/items/{}", fact.channel)
        assertEquals("dev.example.api.JavaService.remove", fact.symbol?.qualifiedName)
    }

    @Test
    fun `retrofit java annotations read named elements and interface constants`() {
        write(
            "src/main/java/dev/example/api/LegacyService.java",
            """
            package dev.example.api;
            import okhttp3.RequestBody;
            import okhttp3.ResponseBody;
            import retrofit2.Call;
            import retrofit2.http.*;
            public interface LegacyService {
                String ITEMS = "legacy/items";
                @GET(value = "legacy/items/{id}")
                Call<ResponseBody> item(@Path("id") String id);
                @HTTP(method = "PATCH", path = "legacy/items/{id}", hasBody = true)
                Call<ResponseBody> patch(@Path("id") String id, @Body RequestBody body);
                @GET(ITEMS)
                Call<ResponseBody> items();
            }
            """,
        )
        val document = scan()
        assertEquals("/legacy/items/{}", document.at(8).channel)
        assertEquals("PATCH", document.at(10).method)
        assertEquals("/legacy/items/{}", document.at(10).channel)
        assertEquals("/legacy/items", document.at(12).channel)
        // Retrofit 서비스가 import한 OkHttp 본문 타입은 모델링하지 않은 호출의 근거가 아니다.
        assertTrue(document.limitations.none { it.startsWith("route-call-coverage:") }, document.limitations.toString())
    }

    @Test
    fun `okhttp body helper imports in a retrofit service are not unmodeled clients`() {
        write(
            "src/main/kotlin/dev/example/api/Upload.kt",
            """
            package dev.example.api

            import okhttp3.MultipartBody
            import okhttp3.MultipartBody.Part.Companion.createFormData
            import okhttp3.RequestBody.Companion.asRequestBody
            import okhttp3.RequestBody.Companion.create
            import retrofit2.http.Multipart
            import retrofit2.http.POST
            import retrofit2.http.Part

            interface Upload {
                @Multipart
                @POST("files")
                fun upload(@Part file: MultipartBody.Part): Any
                @POST("raw")
                fun raw(@retrofit2 . http . Url url: String): Any
            }
            """,
        )
        write("src/main/kotlin/dev/example/api/Client.kt", "package dev.example.api\nimport okhttp3.OkHttpClient\nclass Client(val http: OkHttpClient)")
        val document = scan()
        assertTrue(document.limitations.any { it.startsWith("route-call-coverage: 1 source file(s)") }, document.limitations.toString())
        assertEquals("/files", document.at(13).channel)
        // 완전한 이름의 `@Url`도 공백과 무관하게 URL 전체를 실행 시점 값으로 만든다.
        assertTrue(document.at(15).dynamic)
    }

    @Test
    fun `retrofit paths that cannot be proven stay dynamic instead of becoming parameters`() {
        // `lib.Paths`는 프로젝트 소스에 없다. 소스가 선언한 상수는 RouteConstantResolutionTest가 본다.
        write(
            "src/main/kotlin/dev/example/api/Service.kt",
            """
            package dev.example.api

            import retrofit2.http.GET
            import retrofit2.http.Path

            interface Service {
                @GET(lib.Paths.MEMBERS)
                fun members(): Any
                @GET("orgs/" + lib.Paths.MEMBERS)
                fun nested(): Any
                @GET("docs/{path}/raw")
                fun doc(@Path(value = "path", encoded = true) path: String): Any
                @GET("../v2/status")
                fun escape(): Any
                @retrofit2.http.DELETE("./users/{id}")
                fun remove(@Path("id") id: String): Any
                @GET("search?q=" + lib.Paths.MEMBERS)
                fun search(): Any
            }
            """,
        )
        val document = scan()
        assertTrue(document.at(7).dynamic)
        assertNull(document.at(7).channelPrefix)
        assertTrue(document.at(9).dynamic)
        assertEquals("/orgs/", document.at(9).channelPrefix)
        assertTrue(document.at(11).dynamic)
        assertEquals("/docs/", document.at(11).channelPrefix)
        assertTrue(document.at(13).dynamic)
        assertEquals("DELETE", document.at(15).method)
        assertEquals("/users/{}", document.at(15).channel)
        assertEquals("/search", document.at(17).channel)
        assertEquals(true, document.at(17).route?.queryTailStripped)
    }

    @Test
    fun `encoded path names read from constants in a parameter list keep the scan alive`() {
        // 매개변수 어노테이션은 함수 머리 안이다. 그 위치에서 지역 선언을 찾을 때 함수 몸체 시작이 검색 입력(위치 앞까지) 밖이라
        // IndexOutOfBoundsException이 났고, routes --role client가 exit 2로 끝났다. 머리에서는 몸체의 지역 선언이 보이지 않는다.
        write(
            "src/main/kotlin/dev/example/api/Encoded.kt",
            """
            package dev.example.api

            import retrofit2.http.GET
            import retrofit2.http.Path

            const val DOC = "path"

            interface Encoded {
                @GET("docs/{path}/raw")
                fun doc(@Path(value = DOC, encoded = true) path: String): Any
            }
            """,
        )
        val doc = scan().at(9)
        // 상수로 읽은 이름도 리터럴 이름(`retrofit paths that cannot be proven ...`)과 같게 그 자리부터 dynamic이다.
        assertTrue(doc.dynamic)
        assertEquals("/docs/", doc.channelPrefix)
    }

    @Test
    fun `retrofit constant fan-out beyond the per-call budget stays dynamic`() {
        // 리뷰 지적 재현(index-security#0): 단계마다 다음 상수를 64번 잇는 Kotlin 상수다. 펼침이 최상위 호출당 예산(1만 번)을 넘는다.
        // 예전 코드는 이 크기를 1초 안에 끝까지 펼쳤지만, 한 단계만 늘려도 수 초, 두 단계면 끝나지 않았다.
        write("src/main/kotlin/dev/example/api/Fan.kt", "package dev.example.api\n\nimport retrofit2.http.GET\n\n" +
            (0 until 3).joinToString("") { level -> "const val K$level = \"" + "\$K${level + 1}".repeat(64) + "\"\n" } +
            "const val K3 = \"\"\nconst val SMALL = \"\$K3\$K3/small\"\n\ninterface Fan {\n    @GET(\"/fan\$K0\")\n    fun fan(): Any\n\n" +
            "    @GET(SMALL)\n    fun small(): Any\n}")
        val facts = scan().facts.associateBy { it.symbol?.qualifiedName }
        val fan = facts.getValue("dev.example.api.Fan.fan")
        assertTrue(fan.dynamic)
        // 예산을 넘긴 식은 앞부분만 펼친 조각을 남기지 않고 식 전체를 모르는 값으로 둔다.
        assertNull(fan.channelPrefix)
        assertEquals("/small", facts.getValue("dev.example.api.Fan.small").channel)
    }

    @Test
    fun `query tail proofs over self or mutually referencing locals stop at the depth limit`() {
        // 리뷰 지적 재현: query 꼬리 증명은 joinToString의 prefix 식을 깊이 0부터 다시 풀었다. 지역 val은 사용 위치에서 찾으므로
        // 자기 이름을 가린 val이나 서로를 가리키는 val에서 증명이 끝없이 돌았고, 펼침 예산(1만 번)보다 스택이 먼저 고갈됐다.
        write(
            "src/main/kotlin/dev/example/net/Loop.kt",
            """
            package dev.example.net
            import java.net.*

            class Loop(private val b: String) {
                fun shadowed(suffix: String) {
                    val suffix = listOf("a").joinToString(prefix = suffix)
                    val connection = URL("https://api.example.com/v1/items${'$'}suffix").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
                fun mutual() {
                    val a = listOf("x").joinToString(prefix = b)
                    val b = listOf("y").joinToString(prefix = a)
                    val connection = URL("https://api.example.com/v1/pairs${'$'}a").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
                fun proven() {
                    val suffix = listOf("a").joinToString(prefix = "?")
                    val connection = URL("https://api.example.com/v1/proven${'$'}suffix").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                }
            }
            """,
        )
        val document = scan()

        // 증명하지 못한 꼬리는 경로를 지어내지 않고 dynamic으로 남는다.
        val shadowed = document.at(7)
        assertTrue(shadowed.dynamic)
        assertEquals("/v1/items", shadowed.channelPrefix)
        assertEquals("POST", shadowed.method)
        val mutual = document.at(13)
        assertTrue(mutual.dynamic)
        assertEquals("/v1/pairs", mutual.channelPrefix)
        // 대조: prefix가 증명되는 꼬리는 그대로 떼어 낸다.
        assertEquals("/v1/proven", document.at(18).channel)
        assertEquals(true, document.at(18).route?.queryTailStripped)
    }

    @Test
    fun `test source sets are excluded by default and marked when included`() {
        val call = """
            package dev.example.net
            enum class Verb { GET }
            data class Endpoint(val verb: Verb, val path: String)
            fun main() = Endpoint(Verb.GET, "/main")
        """
        write("app/src/main/kotlin/dev/example/net/Endpoint.kt", call)
        for (set in listOf("test", "androidTest", "testDebug", "commonTest")) {
            write(
                "app/src/$set/kotlin/dev/example/net/${set}Probe.kt",
                """
                package dev.example.net
                fun probe$set() = Endpoint(Verb.GET, "/$set")
                """,
            )
        }
        val wrapper = endpointWrapper().copy(methodEnum = mapOf("GET" to "GET"))

        val excluded = scan(listOf(wrapper))
        assertEquals(listOf("/main"), excluded.facts.map { it.channel })
        assertEquals("excluded", excluded.testSources)

        val included = scan(listOf(wrapper), includeTests = true)
        assertEquals("included", included.testSources)
        assertEquals(5, included.facts.size)
        assertEquals(4, included.facts.count { it.route?.testSource == true })
        assertEquals(false, included.facts.single { it.channel == "/main" }.route?.testSource)
    }

    @Test
    fun `comments strings and declarations are not calls`() {
        write(
            "src/main/kotlin/dev/example/net/Endpoint.kt",
            """
            package dev.example.net
            enum class Verb { GET }
            // Endpoint(Verb.GET, "/comment")
            open class Endpoint(val verb: Verb, val path: String)
            class Sub : Endpoint(Verb.GET, "/super")
            val text = "Endpoint(Verb.GET, \"/string\")"
            fun elvis(cached: Endpoint?) = cached ?: Endpoint(Verb.GET, "/elvis")
            """,
        )
        val document = scan(listOf(endpointWrapper().copy(methodEnum = mapOf("GET" to "GET"))))
        assertEquals(listOf("/elvis"), document.facts.map { it.channel })
    }

    @Test
    fun `source roots restrict scanning and unmodeled clients are counted`() {
        write(
            "app/src/main/kotlin/dev/example/Ok.kt",
            """
            package dev.example
            import okhttp3.OkHttpClient
            class Ok(val client: OkHttpClient)
            """,
        )
        write(
            "lib/src/main/kotlin/dev/example/Ktor.kt",
            """
            package dev.example
            import io.ktor.client.HttpClient
            class Ktor(val client: HttpClient)
            """,
        )
        val all = scan()
        assertTrue(all.limitations.any { it.startsWith("route-call-coverage: 2 source file(s)") }, all.limitations.toString())
        val restricted = scan(roots = listOf(project.resolve("app")))
        assertTrue(restricted.limitations.any { it.startsWith("route-call-coverage: 1 source file(s)") })
    }

    @Test
    fun `the wrapper implementation file is not an unmodeled client gap`() {
        write(
            "src/main/kotlin/dev/example/net/Client.kt",
            """
            package dev.example.net
            import okhttp3.OkHttpClient
            class Client(private val http: OkHttpClient) {
                fun send(path: String, body: String? = null, method: String = "POST") = path
                fun ping() = send("/ping", null, "GET")
            }
            """,
        )
        val document = scan(listOf(sendWrapper()))
        assertEquals(listOf("/ping"), document.facts.map { it.channel })
        assertTrue(document.limitations.isEmpty(), document.limitations.toString())
    }

    @Test
    fun `empty scans keep the http target and scans are deterministic`() {
        write("src/main/kotlin/dev/example/Plain.kt", "class Plain")
        val first = scan(service = "mobile")
        assertEquals("http", first.target)
        assertTrue(first.facts.isEmpty())
        assertEquals("mobile", first.service)

        write("src/main/kotlin/dev/example/net/Endpoint.kt", endpointSource)
        val once = scan(listOf(endpointWrapper()))
        val twice = scan(listOf(endpointWrapper()))
        assertEquals(once.facts, twice.facts)
        assertEquals(once.limitations, twice.limitations)
    }

    // ---- 리뷰 지적 회귀 ----

    @Test
    fun `scheme relative urls never leak userinfo into channels or prefixes`() {
        write(
            "src/main/kotlin/dev/example/net/Relative.kt",
            """
            package dev.example.net
            import java.net.URL
            class Relative(private val protocol: String, private val host: String) {
                fun data(): String = URL("${'$'}protocol//user:pass@example.com/data?k=v").readText()
                fun file(name: String): String = URL("${'$'}protocol//user:pass@example.com/files/${'$'}{name}.json").readText()
                fun hostless(): String = URL("${'$'}protocol//user:pass@${'$'}host/v1/items").readText()
            }
            """,
        )
        val document = scan()

        val data = document.at(4)
        assertEquals("/data", data.channel)
        assertEquals("root", data.route?.pathAnchor)
        assertEquals("example.com", data.route?.authority)
        assertEquals(true, data.route?.queryTailStripped)
        val file = document.at(5)
        assertTrue(file.dynamic)
        assertEquals("/files/", file.channelPrefix)
        val hostless = document.at(6)
        assertEquals("/v1/items", hostless.channel)
        assertEquals("base", hostless.route?.pathAnchor)
        assertNull(hostless.route?.authority)
        assertTrue(document.facts.none { fact -> listOfNotNull(fact.channel, fact.channelPrefix).any { "pass" in it || "@" in it } })
    }

    @Test
    fun `request method assignments are unconditional only on the connection's own block or scope function`() {
        write(
            "src/main/kotlin/dev/example/net/Methods.kt",
            """
            package dev.example.net
            import java.net.URL
            import java.net.HttpURLConnection
            class Methods(private val upload: Boolean, private val mode: Int) {
                fun sameBlock() {
                    if (upload) {
                        val c = URL("https://api.example.com/v1/same").openConnection() as HttpURLConnection
                        c.requestMethod = "POST"
                        c.connect()
                    }
                }
                fun nestedIf() {
                    val c = URL("https://api.example.com/v1/nested").openConnection() as HttpURLConnection
                    if (upload) {
                        c.requestMethod = "POST"
                    }
                }
                fun nestedWhen() {
                    val c = URL("https://api.example.com/v1/when").openConnection() as HttpURLConnection
                    when (mode) {
                        1 -> c.requestMethod = "PUT"
                    }
                }
                fun conditionalRun() {
                    val c = URL("https://api.example.com/v1/run").openConnection() as HttpURLConnection
                    if (upload) c.run {
                        requestMethod = "PATCH"
                    }
                }
                fun otherObject(other: HttpURLConnection) {
                    val c = URL("https://api.example.com/v1/other").openConnection() as HttpURLConnection
                    other.requestMethod = "DELETE"
                    c.connect()
                }
            }
            """,
        )
        val document = scan()

        assertEquals("POST", document.at(7).method)
        assertEquals(true, document.at(13).route?.methodDynamic)
        assertEquals(true, document.at(19).route?.methodDynamic)
        assertEquals(true, document.at(25).route?.methodDynamic)
        assertEquals("GET", document.at(31).method)
    }

    @Test
    fun `same line scope functions prove the request method`() {
        write(
            "src/main/kotlin/dev/example/net/Scoped.kt",
            """
            package dev.example.net
            import java.net.URL
            import java.net.HttpURLConnection
            class Scoped {
                fun applied() {
                    val c = URL("https://api.example.com/v1/applied").openConnection().apply { (this as HttpURLConnection).requestMethod = "X" }
                }
                fun chained() {
                    val c = (URL("https://api.example.com/v1/chained").openConnection() as HttpURLConnection).apply { requestMethod = "POST" }
                }
                fun withBlock() {
                    val c = URL("https://api.example.com/v1/with").openConnection() as HttpURLConnection
                    with(c) { requestMethod = "DELETE" }
                }
                fun alsoBlock() {
                    URL("https://api.example.com/v1/also").openConnection().also { (it as HttpURLConnection).connect() }
                }
            }
            """,
        )
        val document = scan()

        assertEquals(true, document.at(6).route?.methodDynamic)
        assertEquals("POST", document.at(9).method)
        assertEquals("DELETE", document.at(12).method)
        assertEquals("GET", document.at(16).method)
    }

    @Test
    fun `a url assigned across a line break still reaches its request`() {
        write(
            "src/main/kotlin/dev/example/net/Wrapped.kt",
            """
            package dev.example.net
            import java.net.URL
            import java.net.HttpURLConnection
            class Wrapped {
                fun read(): String {
                    val url =
                        URL("https://api.example.com/v1/items")
                    return url.readText()
                }
                fun open() {
                    val connection =
                        URL("https://api.example.com/v1/open").openConnection() as HttpURLConnection
                    connection.requestMethod = "PUT"
                }
            }
            """,
        )
        val document = scan()

        assertEquals("/v1/items", document.at(7).channel)
        assertEquals("GET", document.at(7).method)
        assertEquals("PUT", document.at(12).method)
    }

    @Test
    fun `malformed owners never crash the scan`() {
        write("src/main/kotlin/dev/example/Plain.kt", "package dev.example\nfun plain() = 1")
        val broken = listOf("com.", ".", "", "..x").map { owner -> sendWrapper(owner = owner) } +
            listOf("com.", ".").map { owner -> endpointWrapper().copy(owner = owner) }
        val document = scan(broken)
        assertTrue(document.facts.isEmpty())
        assertTrue(document.limitations.any { it.startsWith("http-wrapper-unresolved:") })
    }

    @Test
    fun `kotlin statement ends are found without copying the rest of the file`() {
        // 리뷰 지적 재현(index-security#3): 깊이 0의 줄바꿈마다 파일 앞뒤를 통째로 복사해, 상수 수 × 파일 크기만큼 할당했다.
        // 시간 대신 같은 모양의 파일에서 상수 수만 두 배로 늘린 스레드 할당량을 비교한다. 선형이면 두 배 안팎이고 예전에는 네 배였다.
        val threads = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue(threads != null && threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled,
            "thread allocation accounting is unavailable on this JVM")
        fun allocated(count: Int): Long {
            val source = "package demo\n\nobject Keys {\n" + (0 until count).joinToString("") { "    const val KEY_$it = \"value-$it\"\n" } + "}\n"
            fun model() = RouteSourceFile("src/main/kotlin/demo/Keys.kt", isJava = false, isTest = false, source = source)
            // 첫 실행의 클래스 적재 할당을 빼려고 한 번 먼저 만든다.
            model()
            val before = threads!!.currentThreadAllocatedBytes
            val constants = model().constants
            val bytes = threads.currentThreadAllocatedBytes - before
            assertEquals(count, constants.size)
            assertEquals("\"value-${count - 1}\"", constants.getValue("KEY_${count - 1}").single().expression)
            return bytes
        }
        val small = allocated(STATEMENT_CONSTANTS)
        val large = allocated(STATEMENT_CONSTANTS * 2)
        assertTrue(large < small * 3, "doubling $STATEMENT_CONSTANTS constants grew allocation from $small to $large bytes")
    }

    @Test
    fun `statement ends match the copying implementation on random kotlin text`() {
        // index-security#3 수정의 보존 대조: 위치로 공백을 건너뛰는 판정이 예전처럼 앞뒤를 복사해 trimEnd·trimStart한 판정과 같아야 한다.
        // 공백 술어(Char.isWhitespace)가 같은지 보려고 NBSP·EM SPACE·CR을 섞는다.
        val random = Random(20_261_019)
        val tokens = listOf("a", "x1", "+", "-", "*", "/", ".", "(", ")", "[", "]", "{", "}", ",", "=", "?", ":", "?.", "?:", "&", "|",
            "%", "<", ">", "!", ";", " ", "\t", "\u00A0", "\u2003", "\r", "\n", "\n", "\n  ", "\n\n")
        repeat(200) { sample ->
            val source = buildString { repeat(random.nextInt(1, 80)) { append(tokens[random.nextInt(tokens.size)]) } }
            val file = RouteSourceFile("src/main/kotlin/demo/R.kt", isJava = false, isTest = false, source = source)
            for (start in 0..file.masked.length) {
                assertEquals(copyingStatementEnd(file.masked, start), file.statementEnd(start), "sample $sample start $start")
            }
        }
    }

    /** 수정 전 [RouteSourceFile.statementEnd]를 그대로 옮긴 대조용 구현이다. 연산자 집합도 그때 값이다. */
    private fun copyingStatementEnd(masked: String, start: Int): Int {
        fun continuesAfter(newline: Int): Boolean {
            val before = masked.substring(0, newline).trimEnd()
            if (before.isEmpty() || before.last() in "+-*/.(,=?:&|%<>!") return true
            val after = masked.substring(newline + 1).trimStart()
            return after.startsWith("?.") || after.startsWith("?:") || (after.isNotEmpty() && after.first() in ".+-*/?:&|%)]")
        }
        var depth = 0
        var index = start
        while (index < masked.length) {
            when (masked[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> { if (depth == 0) return index; depth-- }
                ';' -> if (depth == 0) return index
                '\n' -> if (depth == 0 && !continuesAfter(index)) return index
            }
            index++
        }
        return masked.length
    }

    @Test
    fun `budget exhausting path expressions do not repeat work proportional to the file`() {
        // 리뷰 지적 재현: 한정자 없는 이름을 따라갈 때마다 지역 선언을 찾으며 이름별 정규식을 만들고, 파일을 사용 위치까지 복사해
        // 함수 몸체를 다시 훑었다. 그래서 펼침 예산(1만 번)을 다 쓰는 호출 지점 하나가 예산 × 파일 크기만큼 일했다.
        // 시간 대신 해석 한 번의 스레드 할당량을 채움 없는 파일과 비교한다. 채움과 무관해야 하고, 예전에는 수백 배였다.
        val threads = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue(threads != null && threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled,
            "thread allocation accounting is unavailable on this JVM")
        val expression = "\"https://api.example.com/x\$C0\""
        fun source(classPadding: Int, closedLocals: Int): String = buildString {
            append("package dev.example.net\n\nimport java.net.*\n\n")
            // 단계마다 다음 상수를 16번 잇는다 — 16^5번 펼쳐야 해서 예산을 다 쓴다.
            (0 until 5).forEach { level -> append("const val C$level = \"" + "\$C${level + 1}".repeat(16) + "\"\n") }
            append("const val C5 = \"\"\n\nclass Calls {\n")
            repeat(classPadding) { append("    // padding line $it keeps the call far from the start of the file\n") }
            append("    fun call() {\n")
            // 닫힌 블록의 같은 이름 지역 선언은 사용 위치에서 보이지 않지만, 이름별 정규식은 펼침마다 이 선언들을 다시 찾았다.
            repeat(closedLocals) { append("        run { val C${it % 6} = \"local-$it\"; println(C${it % 6}) }\n") }
            append("        URL($expression).openConnection()\n    }\n}\n")
        }
        fun allocated(text: String): Long {
            val file = RouteSourceFile("src/main/kotlin/dev/example/net/Calls.kt", isJava = false, isTest = false, source = text)
            val offset = file.masked.indexOf("URL(")
            val before = threads!!.currentThreadAllocatedBytes
            val parts = RoutePathResolver(file).parts(expression, offset)
            val bytes = threads.currentThreadAllocatedBytes - before
            // 예산을 다 쓴 식은 식 전체가 값 조각 하나다(`retrofit constant fan-out beyond the per-call budget stays dynamic`).
            assertEquals(listOf<UrlPart>(UrlPart.Value(expression)), parts)
            return bytes
        }
        // 첫 실행의 클래스 적재 할당을 빼려고 한 번 먼저 푼다.
        allocated(source(0, 0))
        val plain = allocated(source(0, 0))
        val padded = allocated(source(BUDGET_PADDING_LINES, 0))
        val locals = allocated(source(0, BUDGET_CLOSED_LOCALS))
        assertTrue(padded < plain * 3, "$BUDGET_PADDING_LINES padding lines grew allocation from $plain to $padded bytes")
        assertTrue(locals < plain * 3, "$BUDGET_CLOSED_LOCALS closed local blocks grew allocation from $plain to $locals bytes")
    }

    @Test
    fun `path expressions that read more than the scan budget stay unresolved`() {
        // 리뷰 지적 재현: 펼침 예산은 횟수만 셌다. 펼침 한 번은 식 길이만큼 읽으므로, 큰 식을 여러 번 따라가는 입력은 횟수 상한 안에서도
        // 횟수 × 식 길이만큼 일했다(380KB 식을 5천 번 따라가는 호출 하나가 4.8초). 여기서는 2천 자 식을 천 번 따라간다.
        // 펼침은 2천 번이라 횟수 상한 안이지만 읽는 양은 2백만 자로 읽기 상한(1MiB)을 넘는다.
        val big = "listOf(" + (0 until 280).joinToString(", ") { "arg$it" } + ")"
        write(
            "src/main/kotlin/dev/example/net/Wide.kt",
            "package dev.example.net\n\nimport java.net.*\n\nconst val WIDE = \"" + "\$BIG".repeat(1_000) + "\"\nval BIG = $big\n" +
                "const val NARROW = \"" + "\$SMALL".repeat(1_000) + "\"\nval SMALL = listOf(arg).first()\n\n" +
                "class Wide {\n    fun wide() = URL(\"https://api.example.com/x\$WIDE\").readText()\n" +
                "    fun narrow() = URL(\"https://api.example.com/y\$NARROW\").readText()\n}",
        )
        assertTrue(big.length in 2_000..2_200, big.length.toString())
        val facts = scan().facts.associateBy { it.symbol?.qualifiedName }
        val wide = facts.getValue("dev.example.net.Wide.wide")
        assertTrue(wide.dynamic)
        // 상한을 넘긴 식은 앞부분만 읽은 조각을 남기지 않고 식 전체를 모르는 값으로 둔다.
        assertNull(wide.channelPrefix)
        // 대조: 같은 모양이라도 읽는 양이 상한 안이면 증명된 접두사를 남긴다.
        val narrow = facts.getValue("dev.example.net.Wide.narrow")
        assertTrue(narrow.dynamic)
        assertEquals("/y", narrow.channelPrefix)
    }

    @Test
    fun `local declarations match the per-name regex lookup on random kotlin text`() {
        // 지역 선언 색인의 보존 대조: 범위마다 한 번 만든 색인이 예전처럼 이름마다 정규식으로 사용 위치 앞까지 훑은 결과와 같아야 한다.
        // 한 줄의 같은 이름 선언(예전 정규식의 겹치지 않는 찾기), 닫힌 블록, 중첩 함수, 식 몸체, 함수 머리 안 위치를 섞는다.
        val random = Random(20_261_020)
        val tokens = listOf("fun f(x: String) {", "fun g() = run {", "fun h(y: Int)", " = ", "{", "}", "\n", "; ", " ", "val x = ", "var x = ",
            "val y: Int = ", "var y: Map<K, V> = ", "val z = ", "val x: T; ", "x", "y", "z", "==", "\"s\"", "(", ")", "if (x == y) ", "1", ",")
        val names = listOf("x", "y", "z", "f")
        var found = 0
        var hidden = 0
        repeat(300) { sample ->
            val source = buildString { repeat(random.nextInt(1, 60)) { append(tokens[random.nextInt(tokens.size)]) } }
            val file = RouteSourceFile("src/main/kotlin/demo/L.kt", isJava = false, isTest = false, source = source)
            for (offset in 0..file.masked.length) {
                // 사용 위치가 `==`의 둘째 `=`일 때만 다르다. 예전 정규식은 잘라 낸 끝에서 `(?!=)`가 통과해 `x =`를 선언으로 읽었다.
                // 해석기가 묻는 위치는 식의 시작이고, 식은 `=`로 시작하지 않는다.
                if (file.masked.getOrNull(offset) == '=') continue
                for (name in names) {
                    val expected = regexLocalDeclaration(file, name, offset)
                    assertEquals(expected, file.localDeclaration(name, offset), "sample $sample offset $offset name $name")
                    if (expected != null) found++ else if (file.enclosingFunction(offset) != null && "val $name" in file.masked.substring(0, offset)) hidden++
                }
            }
        }
        // 대조가 비지 않았는지 본다: 선언을 찾은 경우와, 앞에 같은 이름 선언이 있어도 범위·위치 때문에 못 찾는 경우가 모두 많아야 한다.
        assertTrue(found > 5_000 && hidden > 5_000, "found $found, hidden $hidden")
    }

    /** 안쪽 범위부터 [regexLocalDeclaration]으로 찾고, 값을 모르는 모양으로 묶은 자리나 매개변수(머리의 `이름:`)가 더 가까우면 멈춘다. */
    private fun regexLocalDeclaration(file: RouteSourceFile, name: String, offset: Int): RouteLocal? {
        val uninitialized = Regex("\\b(?:val|var)\\s+${Regex.escape(name)}\\b(?!\\s*(?::[^=\\n]+)?=(?!=))")
        val parameter = Regex("\\b${Regex.escape(name)}\\s*:")
        for (scope in file.localScopes(offset)) {
            val nearest = uninitialized.findAll(file.masked.substring(0, scope.end.coerceAtMost(file.masked.length)), scope.start)
                .lastOrNull { it.range.last < offset && file.inScope(it.range.first, offset) }
            regexLocalDeclaration(file, scope, name, offset)?.let { local -> return local.takeIf { nearest == null || nearest.range.first < it.offset } }
            val header = file.masked.substring(0, scope.bodyStart.coerceAtLeast(scope.start))
            val named = parameter.findAll(header, scope.start).any { it.range.first < offset && file.inScope(it.range.first, offset) }
            if (nearest != null || named || scope.parameters.any { it.name == name }) return null
        }
        return null
    }

    /** 색인 전 [RouteSourceFile.localDeclaration]이 함수 하나를 훑던 방법을 그대로 옮긴 대조용 구현이다. */
    private fun regexLocalDeclaration(file: RouteSourceFile, function: RouteFunctionDecl, name: String, offset: Int): RouteLocal? {
        val searchStart = function.bodyStart.coerceAtLeast(function.start)
        val prefix = file.masked.substring(0, offset.coerceAtMost(file.masked.length))
        if (searchStart > prefix.length) return null
        val pattern = Regex("\\b(val|var)\\s+${Regex.escape(name)}\\b\\s*(?::[^=\\n]+)?=(?!=)")
        val match = pattern.findAll(prefix, searchStart).lastOrNull { file.inScope(it.range.first, offset) } ?: return null
        val initializerStart = match.range.last + 1
        val initializer = file.code.substring(initializerStart, file.statementEnd(initializerStart))
        val leading = file.code.substring(initializerStart).takeWhile { it.isWhitespace() }.length
        return RouteLocal(match.groupValues[1] == "val", initializer.trim(), match.range.first, initializerStart + leading)
    }

    private companion object {
        /** 할당량 비교의 작은 쪽 상수 수다. 예전 구현은 이 크기에서도 상수마다 약 80KB를 복사했다. */
        const val STATEMENT_CONSTANTS = 2_000

        /** 예산 소진 호출 앞의 채움 줄 수다(약 140KB). 예전 구현은 펼침마다 이만큼을 두 번 복사했다. */
        const val BUDGET_PADDING_LINES = 2_000

        /** 예산 소진 호출 앞의 닫힌 블록 수다. 예전 구현은 펼침마다 같은 이름 선언 약 100개를 다시 찾았다. */
        const val BUDGET_CLOSED_LOCALS = 600
    }
}
