package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * `routes --role client`가 경로 상수를 언어의 이름 해석 순서로 고르는지 고정한다. 잘못 고른 상수는 틀린 주소를 확정하므로, 값을
 * 증명하지 못하는 모양이 dynamic으로 남는지도 함께 본다.
 */
class RouteConstantResolutionTest {
    @TempDir
    lateinit var project: Path

    private fun write(relative: String, content: String) {
        val path = project.resolve(relative)
        path.parent.createDirectories()
        path.writeText(content.trimIndent() + "\n")
    }

    /** 감싸는 함수의 단순 이름 → 사실이다. */
    private fun scan(includeTests: Boolean = false, roots: List<Path> = emptyList()): Map<String, BridgeFact> =
        RouteCallScanner(project, roots, emptyList(), includeTests).scan(generatedAt = "2026-01-01T00:00:00Z").facts
            .associateBy { it.symbol!!.qualifiedName.substringAfterLast('.') }

    private fun Map<String, BridgeFact>.channels(vararg names: String): List<String?> = names.map { name ->
        getValue(name).also { assertEquals(false, it.dynamic, "$name: ${it.channel}") }.channel
    }

    private fun Map<String, BridgeFact>.assertDynamic(vararg names: String) = names.forEach { name ->
        assertTrue(getValue(name).dynamic, "$name resolved to ${getValue(name).channel}")
    }

    private fun writeUrls() {
        write(
            "src/main/kotlin/app/net/Urls.kt",
            """
            package app.net

            const val VERSION = "v1/"
            object Urls {
                const val USERS = VERSION + "users"
                const val ITEM = "${'$'}{VERSION}items/{id}"
                const val EXTERNAL = lib.Outside.VALUE
                const val PARTIAL = "known/" + lib.Outside.VALUE
                val computed = "not-const"
                object Deep { const val LIST = USERS + "/deep" }
            }
            class Host { companion object { const val PATH = "host/path" } }
            class Named { companion object Paths { const val PATH = "named/path" } }
            const val LOOP_A = LOOP_B + "a"
            const val LOOP_B = LOOP_A + "b"
            """,
        )
        write(
            "src/main/java/app/java/J.java",
            """
            package app.java;
            public final class J {
                public static final String A = "java/a";
                public final static String B = A + "/b";
            }
            """,
        )
    }

    @Test
    fun `constants declared in other files are folded from source`() {
        writeUrls()
        write("src/main/kotlin/app/star/Star.kt", "package app.star\nconst val STAR = \"star/top\"")
        write("src/main/kotlin/app/Shared.kt", "package app\nconst val SHARED = \"shared/top\"")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.java.J
            import app.net.Host
            import app.net.Named
            import app.net.Urls
            import app.net.Urls as U
            import app.net.Urls.USERS
            import app.net.VERSION as V
            import app.star.*
            import retrofit2.http.*

            interface Api {
                @GET(Urls.USERS) fun qualified(): Any
                @GET(U.ITEM) fun alias(@Path("id") id: String): Any
                @GET(USERS) fun imported(): Any
                @GET(V + "x") fun importedAlias(): Any
                @GET(Urls.Deep.LIST) fun nested(): Any
                @GET(Host.PATH) fun companion(): Any
                @GET(Host.Companion.PATH) fun explicitCompanion(): Any
                @GET(Named.PATH) fun namedCompanion(): Any
                @GET(Named.Paths.PATH) fun namedCompanionQualified(): Any
                @GET(J.B) fun javaConstant(): Any
                @GET(STAR) fun star(): Any
                @GET(SHARED) fun samePackage(): Any
                @GET("p/" + Urls.USERS) fun concatenated(): Any
                @GET(app.net.Urls.USERS) fun fullyQualified(): Any
                @GET(OWN) fun own(): Any
                @HTTP(method = Verbs.PURGE, path = Urls.USERS) fun verb(): Any
                companion object { const val OWN = "own/path" }
            }
            """,
        )
        write("src/main/kotlin/app/Verbs.kt", "package app\nobject Verbs { const val PURGE = \"DELETE\" }")
        write(
            "src/main/java/app/JavaApi.java",
            """
            package app;
            import static app.java.J.*;
            import static app.java.J.A;
            import app.net.Urls;
            import retrofit2.http.GET;
            interface JavaApi {
                @GET(A) Object staticImport();
                @GET(B) Object staticStar();
                @GET(Urls.USERS) Object kotlinConstant();
            }
            """,
        )
        val facts = scan()
        assertEquals(
            listOf("/v1/users", "/v1/items/{}", "/v1/users", "/v1/x", "/v1/users/deep", "/host/path", "/host/path", "/named/path", "/named/path"),
            facts.channels("qualified", "alias", "imported", "importedAlias", "nested", "companion", "explicitCompanion", "namedCompanion", "namedCompanionQualified"),
        )
        assertEquals(
            listOf("/java/a/b", "/star/top", "/shared/top", "/p/v1/users", "/v1/users", "/own/path", "/v1/users"),
            facts.channels("javaConstant", "star", "samePackage", "concatenated", "fullyQualified", "own", "verb"),
        )
        assertEquals("DELETE", facts.getValue("verb").method)
        assertEquals(listOf("/java/a", "/java/a/b", "/v1/users"), facts.channels("staticImport", "staticStar", "kotlinConstant"))
    }

    @Test
    fun `constants whose value the sources do not prove stay dynamic`() {
        writeUrls()
        write("src/free/kotlin/app/dup/Dup.kt", "package app.dup\nobject Dup { const val PATH = \"free\" }")
        write("src/paid/kotlin/app/dup/Dup.kt", "package app.dup\nobject Dup { const val PATH = \"paid\"; const val PAID = \"paid-only\" }")
        write("src/main/kotlin/app/Hidden.kt", "package app\nprivate const val HIDDEN = \"other-file-private\"")
        write("src/main/java/app/Kind.java", "package app;\nenum Kind { ONE; static final String KIND = \"kind\"; }")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.dup.Dup
            import app.net.LOOP_A
            import app.net.Urls
            import retrofit2.http.*

            interface Api {
                @GET(Urls.EXTERNAL) fun outside(): Any
                @GET(Urls.PARTIAL) fun partial(): Any
                @GET(Urls.computed) fun notConst(): Any
                @GET(Dup.PATH) fun flavors(): Any
                @GET(Dup.PAID) fun oneFlavor(): Any
                @GET(LOOP_A) fun cycle(): Any
                @GET(lib.Missing.PATH) fun missing(): Any
                @GET(HIDDEN) fun privateElsewhere(): Any
                @GET(KIND) fun javaEnumMember(): Any
            }
            """,
        )
        val facts = scan()
        facts.assertDynamic("outside", "partial", "notConst", "flavors", "oneFlavor", "cycle", "missing", "privateElsewhere", "javaEnumMember")
        // 앞부분만 아는 다른 파일 상수도 증명한 접두사는 남긴다.
        assertEquals("/known/", facts.getValue("partial").channelPrefix)
        assertNull(facts.getValue("outside").channelPrefix)
    }

    @Test
    fun `an explicit import wins over an unrelated constant in the same file`() {
        // 수정 전에는 범위 밖의 같은 파일 상수를 먼저 골라 /wrong/local을 확정했다.
        writeUrls()
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.net.Urls.USERS
            import lib.Paths.MISSING
            import retrofit2.http.GET

            object Local {
                const val USERS = "wrong/local"
                const val MISSING = "wrong/missing"
                const val UNRELATED = "wrong/unrelated"
            }
            interface Api {
                @GET(USERS) fun users(): Any
                @GET(MISSING) fun missing(): Any
                @GET(UNRELATED) fun unrelated(): Any
                @GET(Local.USERS) fun local(): Any
            }
            """,
        )
        val facts = scan()
        assertEquals(listOf("/v1/users", "/wrong/local"), facts.channels("users", "local"))
        // 풀지 못한 명시 import는 다른 후보로 넘어가지 않고, 범위 밖 상수는 이름이 같아도 고르지 않는다.
        facts.assertDynamic("missing", "unrelated")
    }

    @Test
    fun `an imported type wins over a nested type of the same name elsewhere in the file`() {
        writeUrls()
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.net.Urls
            import retrofit2.http.GET

            class Legacy {
                object Urls { const val USERS = "legacy/users" }
                interface Inner { @GET(Urls.USERS) fun nestedScope(): Any }
            }
            interface Api { @GET(Urls.USERS) fun imported(): Any }
            """,
        )
        assertEquals(listOf("/v1/users", "/legacy/users"), scan().channels("imported", "nestedScope"))
    }

    @Test
    fun `constant expressions are read where they are declared, not where they are used`() {
        // 수정 전에는 상수 식을 호출 위치에서 풀어 호출자의 지역 ROOT가 섞였다(/wrong/x).
        write(
            "src/main/kotlin/app/Shadow.kt",
            """
            package app

            import java.net.URL

            const val ROOT = "https://h.example/right"
            const val FULL = ROOT + "/x"

            class Caller {
                fun local() {
                    val ROOT = "https://h.example/wrong"
                    URL(FULL).openConnection()
                }
                fun parameter(ROOT: String) {
                    URL(FULL).openConnection()
                }
            }
            """,
        )
        assertEquals(listOf("/right/x", "/right/x"), scan().channels("local", "parameter"))
    }

    @Test
    fun `names that a nearer declaration may bind are not replaced by a farther constant`() {
        write(
            "src/main/kotlin/app/Names.kt",
            "package app\n" + listOf("path", "field", "item", "pair", "late", "inherited", "base")
                .joinToString("\n") { "const val $it = \"https://h.example/wrong/$it\"" },
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            class Caller(private val field: String) {
                val path = compute()
                fun member() { URL(path).openConnection() }
                fun constructor() { URL(field).openConnection() }
                fun lambda(all: List<String>) { all.forEach { item -> URL(item).openConnection() } }
                fun loop(all: List<String>) { for (item in all) URL(item).openConnection() }
                fun destructured(all: Pair<String, String>) { val (pair, _) = all; URL(pair).openConnection() }
                fun deferred() { val late: String; late = compute(); URL(late).openConnection() }
            }
            class Derived : lib.Base() {
                fun inherited() { URL(inherited).openConnection() }
            }
            class Plain {
                fun visible() { URL(base).openConnection() }
            }
            """,
        )
        write(
            "src/main/java/app/JavaCaller.java",
            """
            package app;
            import static app.Links.LINK;
            import java.net.URL;
            class JavaCaller {
                void javaLocal() throws Exception { String LINK = compute(); new URL(LINK).openConnection(); }
                void javaImported() throws Exception { new URL(LINK).openConnection(); }
            }
            """,
        )
        write("src/main/java/app/Links.java", "package app;\nclass Links { static final String LINK = \"https://h.example/link\"; }")
        val facts = scan()
        // 값을 모르는 이름이 URL 전체이면 dynamic이거나(식 자체) 싱크로 빠진다. 어느 쪽도 상수 주소를 확정하지 않아야 한다.
        assertEquals(emptyList(), facts.values.filter { "wrong" in it.channel.orEmpty() && !it.dynamic && it.symbol!!.qualifiedName != "app.Plain.visible" })
        facts.assertDynamic("member", "constructor", "lambda", "loop", "destructured", "deferred", "inherited", "javaLocal")
        assertEquals(listOf("/wrong/base", "/link"), facts.channels("visible", "javaImported"))
    }

    @Test
    fun `inherited constants are used and an unknown supertype blocks package and star candidates`() {
        write("src/main/kotlin/app/star/Star.kt", "package app.star\nconst val STARRED = \"wrong/star\"")
        write(
            "src/main/kotlin/app/Shared.kt",
            """
            package app

            const val PATH = "wrong/package"
            const val SHARED = "shared/top"
            open class Base { companion object { const val PATH = "base/path" } }
            interface Contract { companion object { const val SHARED = "wrong/interface-companion" } }
            """,
        )
        write("src/main/java/app/Paths.java", "package app;\npublic interface Paths {\n    String PATH = \"java/inherited\";\n}")
        write("src/main/kotlin/app/net/Urls.kt", "package app.net\nobject Urls { const val PATH = \"imported/path\" }")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.star.*
            import retrofit2.http.GET

            private const val OWN_FILE = "own/file"

            class FromBase : Base() { interface A { @GET(PATH) fun fromSuperclass(): Any } }
            interface FromJava : Paths { @GET(PATH) fun fromJavaInterface(): Any }
            interface External : lib.Remote {
                @GET(PATH) fun packageBlocked(): Any
                @GET(STARRED) fun starBlocked(): Any
                @GET(OWN_FILE) fun ownFile(): Any
                @GET(Base.PATH) fun qualified(): Any
            }
            interface Child : Contract { @GET(SHARED) fun kotlinInterfaceCompanion(): Any }
            interface Free { @GET(SHARED) fun noSupertype(): Any }
            """,
        )
        write(
            "src/main/kotlin/app/Imported.kt",
            "package app\nimport app.net.Urls.PATH\nimport retrofit2.http.GET\ninterface Imported : lib.Remote { @GET(PATH) fun explicitImport(): Any }",
        )
        val facts = scan()
        assertEquals(
            listOf("/base/path", "/java/inherited", "/own/file", "/base/path", "/shared/top", "/imported/path"),
            facts.channels("fromSuperclass", "fromJavaInterface", "ownFile", "qualified", "noSupertype", "explicitImport"),
        )
        facts.assertDynamic("packageBlocked", "starBlocked", "kotlinInterfaceCompanion")
    }

    @Test
    fun `constants outside the given source roots stay dynamic`() {
        writeUrls()
        write("feature/src/main/kotlin/app/Api.kt", "package app\nimport app.net.Urls\nimport retrofit2.http.GET\ninterface Api { @GET(Urls.USERS) fun users(): Any }")
        assertEquals(listOf("/v1/users"), scan().channels("users"))
        scan(roots = listOf(project.resolve("feature/src/main/kotlin"))).assertDynamic("users")
    }

    @Test
    fun `test sources read production constants and their own but never feed production`() {
        writeUrls()
        write("src/test/kotlin/app/TestUrls.kt", "package app\nconst val TEST_ONLY = \"test/only\"")
        write(
            "src/test/kotlin/app/TestApi.kt",
            """
            package app
            import app.net.Urls
            import retrofit2.http.GET
            private const val HERE = "test/here"
            interface TestApi {
                @GET(Urls.USERS) fun production(): Any
                @GET(HERE) fun sameFile(): Any
                @GET(TEST_ONLY) fun otherTestFile(): Any
            }
            """,
        )
        write("src/main/kotlin/app/Api.kt", "package app\nimport retrofit2.http.GET\ninterface Api { @GET(TEST_ONLY) fun leaked(): Any }")
        val facts = scan(includeTests = true)
        assertEquals(listOf("/v1/users", "/test/here"), facts.channels("production", "sameFile"))
        facts.assertDynamic("otherTestFile", "leaked")
    }

    @Test
    fun `unresolved pieces of another file are not read as this function's parameters`() {
        // 다른 파일 상수 안의 이름 segment가 이 함수의 매개변수 segment와 같아도 경로 구조는 매개변수에서 오지 않는다.
        write("src/main/kotlin/app/net/Parts.kt", "package app.net\nconst val WHOLE = segment\nval segment = listOf(\"a\").first()")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app
            import app.net.WHOLE
            import java.net.URL
            class Caller { fun call(segment: String) { URL(WHOLE).openConnection() } }
            """,
        )
        scan().assertDynamic("call")
    }

    @Test
    fun `constant fan-out across files stays inside the expansion budget`() {
        // 파일마다 다음 파일의 상수를 16번 잇는다 — 16^5번 펼쳐야 해서 예산을 다 쓴다. 깊이와 예산을 파일 사이에도 이어 써야 끝난다.
        (0 until 5).forEach { level ->
            write("src/main/kotlin/app/C$level.kt", "package app\nconst val C$level = \"" + "\$C${level + 1}".repeat(16) + "\"")
        }
        write("src/main/kotlin/app/C5.kt", "package app\nconst val C5 = \"\"")
        write("src/main/kotlin/app/Api.kt", "package app\nimport retrofit2.http.GET\ninterface Api { @GET(\"x\" + C0) fun fan(): Any }")
        val fact = scan().getValue("fan")
        assertTrue(fact.dynamic)
        assertNull(fact.channelPrefix)
    }

    @Test
    fun `retrofit base urls follow the same scope rules`() {
        write("src/main/kotlin/app/net/Hosts.kt", "package app.net\nconst val HOST = \"https://right.example\"\nconst val BASE = HOST + \"/v1/\"")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import app.net.BASE
            import retrofit2.Retrofit
            import retrofit2.http.GET

            object Local { const val BASE = "https://wrong.example/" }
            interface Api { @GET("users") fun users(): Any }
            class Factory {
                fun api(): Api {
                    val HOST = "https://wrong.example"
                    return Retrofit.Builder().baseUrl(BASE).build().create(Api::class.java)
                }
            }
            """,
        )
        val fact = scan().getValue("users")
        assertEquals("/v1/users", fact.channel)
        assertEquals("right.example", fact.route?.authority)
    }
}
