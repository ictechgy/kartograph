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

            const val PATH = "package/path"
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
            class External : lib.Remote() {
                interface Api {
                    @GET(PATH) fun packageBlocked(): Any
                    @GET(STARRED) fun starBlocked(): Any
                    @GET(OWN_FILE) fun ownFile(): Any
                    @GET(Base.PATH) fun qualified(): Any
                }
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
            // Kotlin 타입은 인터페이스(Java 필드, 동반 객체)의 상수를 이름만으로 보지 못하므로 같은 패키지의 선언이 답이다.
            listOf("/base/path", "/package/path", "/own/file", "/base/path", "/shared/top", "/shared/top", "/imported/path"),
            facts.channels("fromSuperclass", "fromJavaInterface", "ownFile", "qualified", "noSupertype", "kotlinInterfaceCompanion", "explicitImport"),
        )
        facts.assertDynamic("packageBlocked", "starBlocked")
    }

    @Test
    fun `a supertype name is resolved where the subtype is declared`() {
        // 수정 전에는 같은 파일의 유일한 단순명 Other.Parent를 골라 /wrong/nested를 확정했다.
        write("src/main/kotlin/app/Real.kt", "package app\nopen class Parent { companion object { const val ROOT = \"right/base\" } }")
        write("src/main/kotlin/lib/Lib.kt", "package lib\nopen class Parent { companion object { const val ROOT = \"imported/base\" } }")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import retrofit2.http.GET

            class Other { open class Parent { companion object { const val ROOT = "wrong/nested" } } }
            class Derived : Parent() {
                interface Api { @GET(ROOT) fun inherited(): Any }
                object Legacy { const val ROOT = "unrelated" }
            }
            class Holder {
                open class Parent { companion object { const val ROOT = "holder/nested" } }
                class Derived : Parent() { interface Api { @GET(ROOT) fun ownerNested(): Any } }
            }
            class ByOuterName : Other.Parent() { interface Api { @GET(ROOT) fun qualifiedSupertype(): Any } }
            """,
        )
        write(
            "src/main/kotlin/app/Imported.kt",
            """
            package app

            import lib.Parent
            import retrofit2.http.GET

            class Unrelated { open class Parent { companion object { const val ROOT = "wrong/nested" } } }
            class FromImport : Parent() { interface Api { @GET(ROOT) fun importedSupertype(): Any } }
            """,
        )
        assertEquals(
            listOf("/right/base", "/holder/nested", "/wrong/nested", "/imported/base"),
            scan().channels("inherited", "ownerNested", "qualifiedSupertype", "importedSupertype"),
        )
    }

    @Test
    fun `a java static import is confirmed only when no supertype can declare the name`() {
        write("src/main/java/app/Defaults.java", "package app;\npublic final class Defaults { public static final String PATH = \"import/path\"; }")
        write("src/main/java/app/OneLine.java", "package app; import java.util.List; interface OneLine { String PATH = \"inherited/one\"; }")
        write("src/main/java/app/Lines.java", "package app;\ninterface Lines {\n    int OTHER = 1;\n    String PATH = \"inherited/lines\";\n}")
        write("src/main/java/app/Packed.java", "package app;\ninterface Packed { String OTHER = \"other\", PATH = \"second\"; }")
        write("src/main/java/app/Empty.java", "package app;\ninterface Empty { int COUNT = 1; Object call(); }")
        write("src/main/java/app/Deep.java", "package app;\ninterface Deep extends lib.Missing { }")
        write("src/main/java/app/other/Closed.java", "package app.other;\npublic class Closed { static final String PATH = \"wrong/closed\"; }")
        write("src/free/java/app/Flavored.java", "package app;\ninterface Flavored { String PATH = \"free\"; }")
        write("src/paid/java/app/Flavored.java", "package app;\ninterface Flavored { }")
        fun api(name: String, header: String, method: String, annotation: String = "PATH") = write(
            "src/main/java/app/$name.java",
            "package app;\nimport static app.Defaults.PATH;\nimport retrofit2.http.GET;\n$header {\n    @GET($annotation) Object $method();\n}",
        )
        api("NoParent", "interface NoParent", "imported")
        api("ExternalApi", "interface ExternalApi extends External", "external")
        // 머리를 줄바꿈으로 나눠도 상위 타입을 읽는다.
        api("WrappedApi", "interface WrappedApi\n    extends External", "wrapped")
        api("OneLineApi", "interface OneLineApi extends OneLine", "oneLine")
        api("LinesApi", "interface LinesApi extends Lines", "lines")
        api("PackedApi", "interface PackedApi extends Packed", "packed")
        api("EmptyApi", "interface EmptyApi extends Empty", "proven")
        api("DeepApi", "interface DeepApi extends Deep", "deep")
        api("ClosedApi", "abstract class ClosedApi extends app.other.Closed", "closed")
        api("FlavoredApi", "interface FlavoredApi extends Flavored", "flavored")
        api("GenericApi", "interface GenericApi<T extends Defaults> extends java.util.function.Supplier<T>", "generic")
        write(
            "src/main/java/app/Kinds.java",
            """
            package app;
            import static app.Defaults.PATH;
            import java.net.URL;
            enum Kinds implements OneLine {
                ONE;
                void enumMember() throws Exception { new URL("https://h.example/" + PATH).openConnection(); }
            }
            """,
        )
        write(
            "src/main/java/app/Shapes.java",
            """
            package app;
            import static app.Defaults.PATH;
            import java.net.URL;
            record Shapes(int count) implements OneLine {
                void recordMember() throws Exception { new URL("https://h.example/" + PATH).openConnection(); }
            }
            record Component(String PATH) {
                void recordComponent() throws Exception { new URL("https://h.example/" + PATH).openConnection(); }
            }
            """,
        )
        write(
            "src/main/java/app/Anonymous.java",
            """
            package app;
            import static app.Defaults.PATH;
            import java.net.URL;
            class Anonymous {
                Object known = new OneLine() {
                    void anonymousKnown() throws Exception { new URL("https://h.example/" + PATH).openConnection(); }
                };
                Object unknown = new External() {
                    void anonymousUnknown() throws Exception { new URL("https://h.example/" + PATH).openConnection(); }
                };
            }
            """,
        )
        val facts = scan()
        facts.assertDynamic("external", "wrapped", "packed", "deep", "closed", "flavored", "generic")
        assertEquals(
            listOf("/import/path", "/inherited/one", "/inherited/lines", "/import/path", "/inherited/one", "/inherited/one", "/inherited/one", "/{}", "/{}"),
            facts.channels("imported", "oneLine", "lines", "proven", "enumMember", "recordMember", "anonymousKnown", "recordComponent", "anonymousUnknown"),
        )
    }

    @Test
    fun `kotlin inherits constants from superclasses but not from interfaces`() {
        // 실제 컴파일러(Kotlin 1.9·2.4)로 확인한 규칙이다.
        write("src/main/kotlin/net/Paths.kt", "package net\nconst val PATH = \"import/path\"\nval prefix = \"import/prefix\"")
        write("src/main/java/app/JavaPaths.java", "package app;\npublic interface JavaPaths { String PATH = \"java/interface\"; }")
        write("src/main/java/app/JavaBase.java", "package app;\npublic class JavaBase { public static final String PATH = \"java/base\"; }")
        write("src/main/java/app/JavaImpl.java", "package app;\npublic class JavaImpl implements JavaPaths { public String getPrefix() { return \"\"; } }")
        write(
            "src/main/kotlin/app/Types.kt",
            """
            package app
            open class Middle : JavaBase()
            open class Hidden { private companion object { const val PATH = "wrong/private" } }
            open class WithProperty { val PATH = "not-const" }
            interface Contract { companion object { const val PATH = "wrong/interface-companion" } }
            """,
        )
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import java.net.URL
            import net.PATH
            import net.prefix
            import retrofit2.http.GET

            interface ByJavaInterface : JavaPaths { @GET(PATH) fun javaInterface(): Any }
            interface ByContract : Contract { @GET(PATH) fun interfaceCompanion(): Any }
            class ByJavaClass : JavaBase() { interface Api { @GET(PATH) fun javaClass(): Any } }
            class ByMiddle : Middle() { interface Api { @GET(PATH) fun throughKotlin(): Any } }
            class ByImplementation : JavaImpl() {
                interface Api { @GET(PATH) fun throughJava(): Any }
                fun synthetic() { URL("https://h.example/" + prefix).openConnection() }
            }
            class ByHidden : Hidden() { interface Api { @GET(PATH) fun privateCompanion(): Any } }
            class ByProperty : WithProperty() { fun property() { URL("https://h.example/" + PATH).openConnection() } }
            class ByUnknown : lib.Unknown() { interface Api { @GET(PATH) fun unknownClass(): Any } }
            class ByRemote : lib.Remote {
                interface Api { @GET(PATH) fun unknownInterface(): Any }
                fun unknownInterfaceBody() { URL("https://h.example/" + PATH).openConnection() }
            }
            class ByCompanion { companion object : lib.Unknown() { const val PATH = "own/companion"; interface Api { @GET(PATH) fun ownCompanion(): Any } } }
            class BySecondary : lib.Unknown { constructor() : super(); interface Api { @GET(PATH) fun secondaryOnly(): Any } }
            """,
        )
        val facts = scan()
        assertEquals(
            listOf("/import/path", "/import/path", "/java/base", "/java/base", "/java/interface", "/import/path", "/own/companion"),
            facts.channels("javaInterface", "interfaceCompanion", "javaClass", "throughKotlin", "throughJava", "unknownInterface", "ownCompanion"),
        )
        // 보이지 않는 선언, 인스턴스 속성, 색인에 없는 상위 클래스는 import를 확정하지 않는다.
        facts.assertDynamic("privateCompanion", "unknownClass", "secondaryOnly")
        assertEquals(listOf("/{}", "/{}", "/{}"), facts.channels("synthetic", "property", "unknownInterfaceBody"))
    }

    @Test
    fun `a qualifier bound by a nearer name is not read as an imported object`() {
        write("src/main/kotlin/net/Urls.kt", "package net\nobject Urls { const val path = \"https://h.example/import\" }")
        write("src/main/kotlin/app/Config.kt", "package app\nclass Config { val path = \"https://h.example/config\"; val routes = this }")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import net.Urls as routes

            fun local(config: Config) { val routes = config; URL(routes.path).openConnection() }
            fun parameter(routes: Config) { URL(routes.path).openConnection() }
            fun lambda(all: List<Config>) { all.forEach { routes -> URL(routes.path).openConnection() } }
            fun captured(routes: Config) { fun send() { URL(routes.path).openConnection() } }
            fun receiver(config: Config) { with(config) { URL(routes.path).openConnection() } }
            fun Config.extension() { URL(routes.path).openConnection() }
            fun imported(config: Config) { URL(routes.path).openConnection() }
            class Member(private val routes: Config) { fun member() { URL(routes.path).openConnection() } }
            """,
        )
        val facts = scan()
        facts.assertDynamic("local", "lambda", "send", "receiver", "extension", "member")
        // 매개변수에서 온 URL은 호출자의 사실로 넘어가 여기서는 사실이 없다.
        assertNull(facts["parameter"])
        assertEquals(listOf("/import"), facts.channels("imported"))
    }

    @Test
    fun `captured and constructor names shadow a package constant`() {
        write("src/main/kotlin/app/Links.kt", "package app\nconst val segment = \"https://h.example/package\"\nconst val base = \"https://h.example/base\"")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun outerParameter(segment: String) { fun sendParameter() { URL(segment).openConnection() } }
            fun outerLocal() { val segment = compute(); fun sendLocal() { URL(segment).openConnection() } }
            fun outerValue() { val segment = "https://h.example/outer"; fun sendValue() { URL(segment).openConnection() } }
            fun outerFree(other: String) { fun sendFree() { URL(segment).openConnection() } }
            class Injected @Inject() constructor(private val base: String) { fun injected() { URL(base).openConnection() } }
            class Typed @Mark<Map<String, Int>>("a)") internal constructor(private val base: String) { fun typed() { URL(base).openConnection() } }
            class NextLine
            @Inject
            constructor(private val base: String) { fun nextLine() { URL(base).openConnection() } }
            class NoBase @Inject() constructor(private val other: String) { fun noBase() { URL(base).openConnection() } }
            class Blocks(config: Config) {
                init { val base = config.base; URL(base).openConnection() }
                constructor(base: String, count: Int) : this(Config(base)) { URL(base).openConnection() }
                val eager: Any = run { val base = compute(); URL(base).openConnection() }
                val computed: Any get() { val base = compute(); return URL(base).openConnection() }
            }
            """,
        )
        write(
            "src/main/java/app/JavaCaller.java",
            """
            package app;
            import static app.JavaLinks.LINK;
            import java.net.URL;
            class JavaCaller {
                JavaCaller(String LINK) throws Exception { new URL(LINK).openConnection(); }
                static { try { String LINK = compute(); new URL(LINK).openConnection(); } catch (Exception e) { } }
            }
            """,
        )
        write("src/main/java/app/JavaLinks.java", "package app;\nclass JavaLinks { static final String LINK = \"https://h.example/link\"; }")
        val document = RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z").facts
        // 함수 밖 실행 코드의 사실은 감싸는 타입으로 귀속되므로 확정된 주소 전체를 본다.
        assertEquals(setOf("/outer", "/package", "/base"), document.filterNot { it.dynamic }.map { it.channel }.toSet())
        assertEquals(11, document.count { it.dynamic }, document.filter { it.dynamic }.map { it.symbol?.qualifiedName }.toString())
        val facts = document.filter { it.symbol != null }.associateBy { it.symbol!!.qualifiedName.substringAfterLast('.') }
        assertEquals(listOf("/outer", "/package", "/base"), facts.channels("sendValue", "sendFree", "noBase"))
        facts.assertDynamic("sendParameter", "sendLocal", "injected", "typed", "nextLine")
    }

    @Test
    fun `a top-level value with a custom getter is not read from its initializer`() {
        // 수정 전에는 backing field의 초기값 /wrong/prop을 확정했다.
        write(
            "src/main/kotlin/app/Values.kt",
            """
            package app

            val expression = "https://h.example/wrong/prop"
                get() = field + "/real"
            val block = "https://h.example/wrong/prop"
                get() { return field + "/real" }
            val sameLine = "https://h.example/wrong/prop"; get() = field + "/real"
            val annotated: String = "https://h.example/wrong/prop"
                @JvmName("read") inline get() = compute()
            val delegated by lazy { "https://h.example/wrong/prop" }
            var mutable = "https://h.example/wrong/prop"
            val plain = "https://h.example/right/plain"
            const val constant = "https://h.example/right/const"
            """,
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            "package app\nimport java.net.URL\n" + listOf("expression", "block", "sameLine", "annotated", "delegated", "mutable", "plain", "constant")
                .joinToString("\n") { "fun ${it}Call() { URL($it).openConnection() }" },
        )
        val facts = scan()
        facts.assertDynamic("expressionCall", "blockCall", "sameLineCall", "annotatedCall", "delegatedCall", "mutableCall")
        assertEquals(listOf("/right/plain", "/right/const"), facts.channels("plainCall", "constantCall"))
    }

    @Test
    fun `invisible types and aliases do not stand in for the visible type`() {
        write("src/main/kotlin/net/Types.kt", "package net\nobject Urls { const val PATH = \"star/urls\" }\nobject Routes { const val PATH = \"wrong/star\" }")
        // 다른 파일의 private 타입은 보이지 않으므로 star import가 답이다.
        write("src/main/kotlin/app/Private.kt", "package app\nprivate object Urls { const val PATH = \"wrong/private\" }")
        // 같은 패키지의 별칭은 star import보다 가깝지만 어느 타입인지 풀지 않는다.
        write("src/main/kotlin/app/Alias.kt", "package app\ntypealias Routes = lib.Routes")
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import net.*
            import retrofit2.http.GET

            interface Api {
                @GET(Urls.PATH) fun star(): Any
                @GET(Routes.PATH) fun alias(): Any
            }
            """,
        )
        val facts = scan()
        assertEquals(listOf("/star/urls"), facts.channels("star"))
        facts.assertDynamic("alias")
    }

    @Test
    fun `backticked packages and imports name the same declarations`() {
        write("src/main/kotlin/app/when/Urls.kt", "package app.`when`\nobject Urls { const val PATH = \"quoted/path\" }")
        write("src/main/kotlin/app/Api.kt", "package app\nimport app.`when`.Urls\nimport retrofit2.http.GET\ninterface Api { @GET(Urls.PATH) fun quoted(): Any }")
        assertEquals(listOf("/quoted/path"), scan().channels("quoted"))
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
