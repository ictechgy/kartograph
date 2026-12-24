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

    private fun Map<String, BridgeFact>.hostAndPath(name: String): Pair<String?, String?> = getValue(name).let { it.route?.authority to it.channel }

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
    fun `a property of an implicit receiver is nearer than an imported or same file constant in either letter case`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val API = \"https://wrong.example/static\"\nconst val root = \"https://wrong.example/root\"")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import other.API
            import other.root

            const val LOCAL = "https://wrong.example/local"
            const val local = "https://wrong.example/lower"

            class Site(val API: String, val root: String) { val LOCAL = API + "/x"; val local = root + "/x" }
            open class Base { val API = "https://base.example/inherited" }
            class Child : Base()
            class Plain
            class Holder { val site = Site("a", "b"); fun upperHeld() { with(site) { URL(API).openConnection() } } }

            fun Site.upperExtension() { URL(API).openConnection() }
            fun Site.lowerExtension() { URL(root).openConnection() }
            fun Site.upperSameFileExtension() { URL(LOCAL).openConnection() }
            fun Site.lowerSameFileExtension() { URL(local).openConnection() }
            fun upperWith(site: Site) { with(site) { URL(API).openConnection() } }
            fun lowerWith(site: Site) { with(site) { URL(root).openConnection() } }
            fun upperSameFileWith(site: Site) { with(site) { URL(LOCAL).openConnection() } }
            fun lowerSameFileWith(site: Site) { with(site) { URL(local).openConnection() } }
            fun upperRun(site: Site) { site.run { URL(API).openConnection() } }
            fun lowerRun(site: Site) { site.run { URL(root).openConnection() } }
            fun upperSameFileRun(site: Site) { site.run { URL(LOCAL).openConnection() } }
            fun lowerSameFileRun(site: Site) { site.run { URL(local).openConnection() } }
            fun upperApply() { val site = Site("a", "b"); site.apply { URL(API).openConnection() } }
            fun upperConstructed() { with(Site("a", "b")) { URL(API).openConnection() } }
            fun Child.upperInherited() { URL(API).openConnection() }
            fun upperUnknown(thing: lib.Thing) { with(thing) { URL(API).openConnection() } }
            fun lowerUnknown(thing: lib.Thing) { thing.run { URL(local).openConnection() } }
            fun upperUntyped(things: List<Site>) { things.forEach { thing -> with(thing) { URL(API).openConnection() } } }
            fun upperShadowedType(site: Plain) { val site = make(); with(site) { URL(API).openConnection() } }

            fun upperPlain() { URL(API).openConnection() }
            fun lowerPlain() { URL(root).openConnection() }
            fun upperSameFilePlain() { URL(LOCAL).openConnection() }
            fun lowerSameFilePlain() { URL(local).openConnection() }
            fun Plain.upperAbsentExtension() { URL(API).openConnection() }
            fun lowerAbsentWith(plain: Plain) { with(plain) { URL(root).openConnection() } }
            fun upperAbsentRun(plain: Plain) { plain.run { URL(LOCAL).openConnection() } }
            fun String.upperBuiltin() { URL(API).openConnection() }
            fun upperLibrary(builder: okhttp3.Request.Builder) { with(builder) { URL(API).openConnection() } }
            """,
        )
        val facts = scan()
        // 수신 객체가 그 이름의 속성을 주거나, 주는지 증명하지 못하면 먼 상수로 확정하지 않는다.
        facts.assertDynamic(
            "upperExtension", "lowerExtension", "upperSameFileExtension", "lowerSameFileExtension",
            "upperWith", "lowerWith", "upperSameFileWith", "lowerSameFileWith",
            "upperRun", "lowerRun", "upperSameFileRun", "lowerSameFileRun",
            "upperApply", "upperConstructed", "upperHeld", "upperInherited", "upperUnknown", "lowerUnknown", "upperUntyped", "upperShadowedType",
        )
        // 수신 객체가 없거나, 수신 타입에 그 속성이 없다고 증명한 자리는 그대로 상수를 고른다.
        assertEquals(
            listOf("/static", "/root", "/local", "/lower", "/static", "/root", "/local", "/static", "/static"),
            facts.channels(
                "upperPlain", "lowerPlain", "upperSameFilePlain", "lowerSameFilePlain",
                "upperAbsentExtension", "lowerAbsentWith", "upperAbsentRun", "upperBuiltin", "upperLibrary",
            ),
        )
        assertEquals("wrong.example", facts.getValue("upperPlain").route?.authority)
    }

    @Test
    fun `a java getter declared by the receiver type itself is nearer than an imported constant`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val root = \"https://wrong.example/user\"")
        write("src/main/java/app/Site.java", "package app;\npublic class Site { public String getRoot() { return \"https://right.example/items\"; } }")
        write("src/main/java/app/Bare.java", "package app;\npublic class Bare { public String rootName() { return \"x\"; } }")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import other.root

            fun Site.extension() { URL(root).openConnection() }
            fun withSite(site: Site) { with(site) { URL(root).openConnection() } }
            fun runSite(site: Site) { site.run { URL(root).openConnection() } }
            fun plain() { URL(root).openConnection() }
            fun Bare.bareExtension() { URL(root).openConnection() }
            fun withBare(bare: Bare) { with(bare) { URL(root).openConnection() } }
            """,
        )
        val facts = scan()
        // Kotlin은 Java의 `getRoot()`를 속성 `root`로 읽는다. 컴파일한 세 호출은 모두 `Site.getRoot()`다.
        facts.assertDynamic("extension", "withSite", "runSite")
        // 수신 객체가 없거나 수신 타입에 그 getter가 없으면 import한 상수다.
        assertEquals(listOf("/user", "/user", "/user"), facts.channels("plain", "bareExtension", "withBare"))
        assertEquals("wrong.example", facts.getValue("plain").route?.authority)
    }

    @Test
    fun `a java is-getter declared by the receiver type is a property`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val isUrl = \"https://wrong.example/is-url\"\nconst val issue = \"https://wrong.example/issue\"")
        write(
            "src/main/java/app/JavaSite.java",
            "package app;\npublic class JavaSite {\n    public String isUrl() { return \"https://right.example/\"; }\n    public String issue() { return \"x\"; }\n}",
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import other.isUrl
            import other.issue

            fun JavaSite.alt() { URL(isUrl).openConnection() }
            fun useWith(site: JavaSite) { with(site) { URL(isUrl).openConnection() } }
            fun useRun(site: JavaSite) { site.run { URL(isUrl).openConnection() } }
            fun noReceiver() { URL(isUrl).openConnection() }
            fun JavaSite.lowercase() { URL(issue).openConnection() }
            """,
        )
        val facts = scan()
        // Kotlin은 Java의 `isUrl()`을 속성 `isUrl`로 읽는다. 컴파일한 세 호출은 모두 `JavaSite.isUrl()`이다.
        facts.assertDynamic("alt", "useWith", "useRun")
        // 수신 객체가 없으면 import한 상수다. `is` 다음이 소문자인 `issue()`는 속성이 아니다.
        assertEquals(listOf("/is-url", "/issue"), facts.channels("noReceiver", "lowercase"))
        assertEquals("wrong.example", facts.getValue("noReceiver").route?.authority)
    }

    @Test
    fun `a getter call or a nested type getter in a java receiver body is not its property`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val root = \"https://wrong.example/user\"")
        write("src/main/java/app/Site.java", "package app;\npublic class Site { public String getRoot() { return \"https://right.example/items\"; } }")
        write("src/main/java/app/Forwarder.java", "package app;\npublic class Forwarder {\n    public String from(Site site) { return site.getRoot(); }\n}")
        write(
            "src/main/java/app/Shell.java",
            "package app;\npublic class Shell {\n    public static class Config { public String getRoot() { return \"https://inner.example/\"; } }\n}",
        )
        write(
            "src/main/java/app/Quiet.java",
            "package app;\npublic class Quiet {\n    private String getRoot() { return \"x\"; }\n    public static String getROOT() { return \"y\"; }\n" +
                "    public void getRoot(String value) { }\n}",
        )
        write("src/main/java/app/Contract.java", "package app;\npublic interface Contract {\n    String getRoot();\n}")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import other.root

            fun Forwarder.forwarder() { URL(root).openConnection() }
            fun Shell.shell() { URL(root).openConnection() }
            fun Quiet.quiet() { URL(root).openConnection() }
            fun Shell.Config.config() { URL(root).openConnection() }
            fun Contract.contract() { URL(root).openConnection() }
            """,
        )
        val facts = scan()
        // 메서드 몸체의 `site.getRoot()` 호출, 중첩 타입의 getter, private·static·인자 있는 메서드는 그 타입의 속성 `root`가 아니다.
        assertEquals(listOf("/user", "/user", "/user"), facts.channels("forwarder", "shell", "quiet"))
        assertEquals("wrong.example", facts.getValue("forwarder").route?.authority)
        // getter를 직접 선언한 중첩 타입과 몸체 없이 선언한 인터페이스는 속성을 준다.
        facts.assertDynamic("config", "contract")
    }

    @Test
    fun `a local function in initialization code reads the constructor parameter as its receiver`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val root = \"https://wrong.example/user\"")
        write("src/main/java/app/Site.java", "package app;\npublic class Site { public String getRoot() { return \"https://right.example/items\"; } }")
        write(
            "src/main/kotlin/app/Host.kt",
            """
            package app

            import java.net.URL
            import other.root

            class Bare
            val site = Bare()
            class Routing(site: Site) {
                init {
                    fun load() = with(site) { URL(root).openConnection() }
                    load()
                }
                val route = run {
                    fun loadInline() = site.run { URL(root).openConnection() }
                    loadInline()
                }
                fun plain() = with(site) { URL(root).openConnection() }
            }
            """,
        )
        val facts = scan()
        // 두 지역 함수의 `site`는 생성자가 넘긴 `Site`이고 `root`는 `Site.getRoot()`다.
        facts.assertDynamic("load", "loadInline")
        // 멤버 함수의 `site`는 파일의 `Bare`이고 `root`는 import한 상수다.
        assertEquals(listOf("/user"), facts.channels("plain"))
        assertEquals("wrong.example", facts.getValue("plain").route?.authority)
    }

    @Test
    fun `a java getter with annotated exception types in its throws clause is still a property`() {
        write("src/main/kotlin/other/Consts.kt", "package other\nconst val root = \"https://wrong.example/user\"")
        write(
            "src/main/java/app/AnnotatedThrows.java",
            "package app;\nimport java.io.IOException;\npublic class AnnotatedThrows {\n" +
                "    public String getRoot() throws @Maybe IOException {\n        return \"https://right.example/\";\n    }\n}",
        )
        write(
            "src/main/java/app/ArgumentThrows.java",
            "package app;\npublic class ArgumentThrows {\n" +
                "    public String getRoot() throws IllegalStateException, @Maybe(reason = 1) java.io.IOException { return \"https://right.example/\"; }\n}",
        )
        write("src/main/java/app/AbstractThrows.java", "package app;\npublic interface AbstractThrows {\n    String getRoot() throws @Maybe Exception;\n}")
        write(
            "src/main/java/app/CallThrows.java",
            "package app;\npublic class CallThrows {\n    public String from(Site site) throws @Maybe Exception { return site.getRoot(); }\n}",
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL
            import other.root

            fun AnnotatedThrows.annotatedthrows() { URL(root).openConnection() }
            fun ArgumentThrows.argumentthrows() { URL(root).openConnection() }
            fun AbstractThrows.abstractthrows() { URL(root).openConnection() }
            fun CallThrows.callthrows() { URL(root).openConnection() }
            """,
        )
        val facts = scan()
        // `throws` 절의 타입 어노테이션(인자 포함)은 getter 선언을 숨기지 않는다. 컴파일한 호출은 그 타입의 `getRoot()`다.
        facts.assertDynamic("annotatedthrows", "argumentthrows", "abstractthrows")
        // getter를 선언하지 않고 부르기만 한 타입은 `throws`가 있어도 속성을 주지 않는다.
        assertEquals(listOf("/user"), facts.channels("callthrows"))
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
    fun `a captured local is read where it is declared`() {
        // 수정 전에는 full의 초기식을 안쪽 함수에서 다시 풀어 호출하지 않는 wrong.example을 확정했다.
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun outerParameter(root: String) {
                val full = root + "/x"
                fun parameterCall() { val root = "https://wrong.example"; URL(full).openConnection() }
            }
            fun outerLiteral() {
                val root = "https://right.example"
                val full = root + "/x"
                fun literalCall() { val root = "https://wrong.example"; URL(full).openConnection() }
            }
            fun outerTemplate(root: String) {
                val full = "${'$'}root/x"
                fun templateCall() { val root = "https://wrong.example"; URL(full).openConnection() }
            }
            fun blockCall() {
                val root = "https://right.example"
                val full = root + "/block"
                run { val root = "https://wrong.example"; URL(full).openConnection() }
            }
            fun outerSameName(root: String) {
                val full = root + "/x"
                fun sameNameCall(root: String) { URL(full).openConnection() }
            }
            fun outerQuery(suffix: String) {
                val tail = if (suffix.isEmpty()) "" else "?q=" + suffix
                fun queryCall() { val suffix = "/wrong"; URL("https://right.example/items" + tail).openConnection() }
            }
            fun outerPath() {
                val mark = "/"
                val tail = if (mark.isEmpty()) "" else mark + "x"
                fun pathCall() { val mark = "?"; URL("https://right.example/items" + tail).openConnection() }
            }
            """,
        )
        val facts = scan()
        // 매개변수를 이은 값은 경로 구조만 남는다. 안쪽에서 다시 선언한 이름이 호스트를 정하지 않는다.
        listOf("parameterCall", "templateCall", "sameNameCall").forEach { name -> assertNull(facts.getValue(name).route?.authority, name) }
        assertEquals(listOf("/x", "/block"), facts.channels("literalCall", "blockCall"))
        listOf("literalCall", "blockCall", "queryCall").forEach { name -> assertEquals("right.example", facts.getValue(name).route?.authority, name) }
        assertEquals(listOf("/items"), facts.channels("queryCall"))
        // 안쪽의 `?`로 꼬리를 query라고 증명하면 실제 경로 /items/x를 /items로 확정한다.
        assertTrue(facts.getValue("pathCall").let { it.dynamic || it.channel == "/items/x" }, facts.getValue("pathCall").channel)
    }

    @Test
    fun `a nearer binding or a member type hides a captured local`() {
        write("src/main/kotlin/app/Holder.kt", "package app\nopen class Holder { open val url: String = compute() }")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun lambdaCall(all: List<String>) { val url = "https://h.example/outer"; all.forEach { url -> URL(url).openConnection() } }
            fun loopCall(all: List<String>) { val url = "https://h.example/outer"; for (url in all) { URL(url).openConnection() } }
            fun destructuredCall(all: List<Pair<String, Int>>) { val url = "https://h.example/outer"; run { val (url, count) = all.first(); URL(url).openConnection() } }
            fun afterCall(all: List<String>) { val url = "https://h.example/outer"; all.forEach { url -> println(url) }; run { val url = "https://h.example/inner"; URL(url).openConnection() } }
            fun headerCall() {
                val url = "https://h.example/outer"
                class Local(val url: String) {
                    val eager: Any = URL(url).openConnection()
                }
                URL(url).openConnection()
            }
            fun outerObject() {
                val url = "https://h.example/outer"
                val holder = object : Holder() { fun objectCall() { URL(url).openConnection() } }
            }
            fun initializerCall() {
                val url = "https://h.example/outer"
                val holder = object : Any() {
                    val url: String = "https://h.example/member"
                    init { val url: String = url; URL(url).openConnection() }
                }
            }
            fun memberCall() {
                val holder = object : Any() {
                    val url: String = "https://h.example/member"
                    init { URL(url).openConnection() }
                }
            }
            """,
        )
        val facts = scan()
        // 캡처한 지역 이름은 익명 객체의 멤버보다 먼저다. 둘 다 보이면 멤버의 값을 확정하지 않는다.
        facts.assertDynamic("lambdaCall", "loopCall", "destructuredCall", "objectCall", "initializerCall")
        // 지역 클래스의 생성자 매개변수는 그 클래스 안에서만 바깥 이름을 가린다.
        val header = RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z").facts.filter { it.symbol?.qualifiedName.orEmpty().contains("headerCall") }
        assertEquals(listOf(true, false), header.sortedBy { it.location.line }.map { it.dynamic }, header.toString())
        assertEquals(listOf("/inner", "/member"), facts.channels("afterCall", "memberCall"))
    }

    @Test
    fun `a member of a class declared in a function hides a package constant`() {
        write("src/main/kotlin/app/Links.kt", "package app\nconst val link = \"https://h.example/wrong\"\nconst val free = \"https://h.example/free\"")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun outer(value: String) {
                class Local {
                    fun memberCall() { URL(link).openConnection() }
                    // 다른 메서드의 지역 변수는 멤버가 아니다.
                    fun freeCall() { URL(free).openConnection() }
                    fun other() { val free = value; println(free) }
                    val link: String = value
                }
                class Bodyless(val other: String)
            }
            """,
        )
        val facts = scan()
        facts.assertDynamic("memberCall")
        assertEquals(listOf("/free"), facts.channels("freeCall"))
    }

    @Test
    fun `retrofit and spring urls read a captured local where it is declared`() {
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import org.springframework.web.client.RestTemplate
            import retrofit2.Retrofit
            import retrofit2.http.GET

            interface Api { @GET("users") fun users(): Any }
            fun outerRetrofit() {
                val root = "https://right.example"
                val base = root + "/v1/"
                fun retrofitCall(): Api { val root = "https://wrong.example"; return Retrofit.Builder().baseUrl(base).build().create(Api::class.java) }
            }
            fun outerSpring() {
                val root = "https://right.example"
                val full = root + "/spring"
                fun springCall() { val root = "https://wrong.example"; RestTemplate().getForObject(full, String::class.java) }
            }
            """,
        )
        val facts = scan()
        assertEquals(listOf("/spring"), facts.channels("springCall"))
        listOf("users", "springCall").forEach { name -> assertTrue(facts.getValue(name).route?.authority in listOf(null, "right.example"), name) }
        assertEquals("right.example", facts.getValue("springCall").route?.authority)
    }

    @Test
    fun `retrofit and spring do not look past a nearer binding for an outer local`() {
        // 수정 전에는 URL과 달리 두 클라이언트가 지역 이름을 따로 찾아, 람다 매개변수를 지나쳐 바깥 root의 wrong.example을 확정했다.
        fun calls(api: String) = """RestTemplate().getForObject(full, String::class.java)
                Retrofit.Builder().baseUrl(full + "/").build().create($api::class.java)
                URL(full).openConnection()"""
        write(
            "src/main/kotlin/app/Client.kt",
            """
            package app

            import java.net.URL
            import org.springframework.web.client.RestTemplate
            import retrofit2.Retrofit
            import retrofit2.http.GET

            interface HiddenApi { @GET("users") fun hidden(): Any }
            interface PlainApi { @GET("users") fun plain(): Any }
            interface LoopApi { @GET("users") fun loop(): Any }
            interface OuterApi { @GET("users") fun outer(): Any }
            class Client {
                private val defaultRoot = "https://wrong.example"
                private val root = "https://wrong.example"
                fun hiddenCalls(endpoints: List<String>) {
                    val root = defaultRoot
                    endpoints.filterNot { it == root }.forEach { root ->
                        val full = root + "/v1"
                        fun sendHidden() {
                            ${calls("HiddenApi")}
                        }
                    }
                }
                fun loopCalls(endpoints: List<String>) {
                    val root = defaultRoot
                    for (root in endpoints) {
                        val full = root + "/v1"
                        ${calls("LoopApi")}
                    }
                }
                fun parameterCalls(root: String) {
                    val full = root + "/v1"
                    fun sendCaptured() {
                        ${calls("OuterApi")}
                    }
                }
                fun plainCalls(endpoints: List<String>) {
                    val root = "https://right.example"
                    endpoints.forEach { other ->
                        val full = root + "/v1"
                        fun sendPlain() {
                            ${calls("PlainApi")}
                        }
                    }
                }
            }
            """,
        )
        val facts = RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z").facts
        fun authorities(vararg names: String) = facts.filter { it.symbol!!.qualifiedName.substringAfterLast('.') in names }.map { it.route?.authority to it.channel }
        // 람다·반복 변수와 캡처한 매개변수는 호스트를 모른다. 세 클라이언트가 같은 답을 낸다.
        assertEquals(setOf(null to "/users", null to "/v1"), (authorities("hidden", "sendHidden") + authorities("loop", "loopCalls") + authorities("outer", "sendCaptured")).toSet())
        assertEquals(3, authorities("hidden", "sendHidden").size)
        // 대조: 가림이 없는 리터럴은 호스트를 유지한다.
        assertEquals(listOf("right.example" to "/v1", "right.example" to "/v1", "right.example" to "/v1/users"), authorities("plain", "sendPlain").sortedBy { it.second })
    }

    @Test
    fun `a client bound by a lambda is not replaced by a property of the same name`() {
        write(
            "src/main/kotlin/app/Client.kt",
            """
            package app

            import org.springframework.boot.web.client.RestTemplateBuilder
            import org.springframework.web.client.RestTemplate

            class Client {
                private val rest: RestTemplate = RestTemplateBuilder().rootUri("https://wrong.example").build()
                fun lambda(all: List<RestTemplate>) { all.forEach { rest -> rest.getForObject("/lambda", String::class.java) } }
                fun after(all: List<RestTemplate>) { all.forEach { rest -> println(rest) }; rest.getForObject("/after", String::class.java) }
                fun captured() { val rest = RestTemplate(); fun nested() { rest.getForObject("https://right.example/nested", String::class.java) } }
            }
            """,
        )
        val facts = scan()
        assertNull(facts["lambda"])
        assertEquals("wrong.example", facts.getValue("after").route?.authority)
        assertEquals("right.example" to "/nested", facts.getValue("nested").let { it.route?.authority to it.channel })
    }

    @Test
    fun `an anonymous object member with a custom getter does not give its initializer`() {
        // 수정 전에는 상위 타입 없는 `object {…}`를 익명 객체로 보지 않고, getter도 무시해 초기식의 wrong.example을 확정했다.
        fun handler(notation: String, name: String, getter: (String) -> String = { "get() = $it ?: field" }) = """$notation {
                    val client = Retrofit.Builder().baseUrl("https://wrong.example/anon/").build()
                        ${getter("provided")}
                    val http = RestTemplateBuilder().rootUri("https://wrong.example").build()
                        ${getter("rest")}
                    fun build$name() = client.create(${name}Api::class.java)
                    fun send$name() = http.getForObject("/$name", String::class.java)
                }"""
        val notations = mapOf("Plain" to "object", "Any" to "object : Any()")
        val names = notations.keys.flatMap { listOf("${it}Function", "${it}Property", "${it}Block") } + "Control"
        write(
            "src/main/kotlin/app/Client.kt",
            """
            package app

            import org.springframework.boot.web.client.RestTemplateBuilder
            import org.springframework.web.client.RestTemplate
            import retrofit2.Retrofit
            import retrofit2.http.GET

            ${names.joinToString("\n            ") { "interface ${it}Api { @GET(\"$it\") fun api$it(): Any }" }}
            ${notations.entries.joinToString("\n            ") { (key, notation) ->
                """fun use$key(provided: Retrofit?, rest: RestTemplate?) {
                val handler = ${handler(notation, "${key}Function")}
                val block = ${handler(notation, "${key}Block") { "get() { return $it ?: field }" }}
            }
            class Holder$key(provided: Retrofit?, rest: RestTemplate?) {
                private val handler = ${handler(notation, "${key}Property")}
            }"""
            }}
            fun control() {
                val handler = ${handler("object", "Control") { "" }}
            }
            """,
        )
        val facts = scan()
        val hidden = names - "Control"
        assertEquals(hidden.associateWith { listOf(null to "/$it", null to "/$it") }, hidden.associateWith { listOf(facts.hostAndPath("api$it"), facts.hostAndPath("send$it")) })
        // 대조: getter가 없는 속성은 초기식이 곧 값이다.
        assertEquals("wrong.example" to "/anon/Control", facts.hostAndPath("apiControl"))
        assertEquals("wrong.example" to "/Control", facts.hostAndPath("sendControl"))
    }

    @Test
    fun `an anonymous object keeps captured values and hides names its members declare`() {
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun captures(all: List<String>) {
                val url = "https://h.example/captured"
                all.forEach { other -> println(other) }
                val plain = object { fun plainCapture() { URL(url).openConnection() } }
                val nested = object { fun outerCall() { val inner = object { fun nestedCapture() { URL(url).openConnection() } } } }
            }
            fun members(all: List<String>) {
                all.forEach { url -> println(url) }
                val holder = object {
                    val url = "https://h.example/member"
                    fun memberCall() { URL(url).openConnection() }
                    fun laterCall() { URL(later).openConnection() }
                    val later = "https://h.example/later"
                }
                val changing = object {
                    val getter = "https://h.example/wrong"
                        get() = field + "/real"
                    var stored = "https://h.example/wrong"
                        set(value) { fun setterCall() { URL(value).openConnection() } }
                    val value = "https://h.example/value"
                    fun getterCall() { URL(getter).openConnection() }
                    fun storedCall() { URL(stored).openConnection() }
                    fun valueCall() { URL(value).openConnection() }
                }
            }
            class Owner {
                private val later = "https://h.example/wrong"
                fun shadow() { val holder = object { fun shadowed() { URL(later).openConnection() }; val later = compute() } }
            }
            fun setters() {
                val value = "https://h.example/wrong"
                val field = "https://h.example/wrong"
                val holder = object {
                    var stored = ""
                        set(value) { fun hiddenValue() { URL(value).openConnection() } }
                    val own: String = ""
                        get() { fun hiddenField() { URL(field).openConnection() }; return field }
                    fun openField() { URL(field).openConnection() }
                }
            }
            """,
        )
        val facts = scan()
        assertEquals(
            listOf("/captured", "/captured", "/member", "/value", "/wrong"),
            facts.channels("plainCapture", "nestedCapture", "memberCall", "valueCall", "openField"),
        )
        // 뒤에 선언한 멤버도 바깥 타입의 같은 이름보다 가깝다. setter 매개변수와 `field`는 접근자 안에서만 바깥 지역 이름을 가린다.
        facts.assertDynamic("laterCall", "setterCall", "getterCall", "storedCall", "shadowed", "hiddenValue", "hiddenField")
    }

    @Test
    fun `the implicit lambda parameter hides an outer value named it`() {
        // 수정 전에는 화살표 없는 람다의 `it`을 바깥 `val it`으로 읽어 wrong.example을 확정했다.
        val names = listOf("Init", "Nested", "Property", "Explicit", "ExplicitNested", "Captured", "CapturedNested", "Block")
        write(
            "src/main/kotlin/app/Client.kt",
            """
            package app

            import org.springframework.boot.web.client.RestTemplateBuilder
            import org.springframework.web.client.RestTemplate
            import retrofit2.Retrofit
            import retrofit2.http.GET

            ${names.joinToString("\n            ") { "interface ${it}Api { @GET(\"$it\") fun api$it(): Any }" }}
            class Start(clients: List<Retrofit>) {
                init {
                    val it = Retrofit.Builder().baseUrl("https://wrong.example/init/").build()
                    clients.filterNot { client -> client === it }.forEach { it.create(InitApi::class.java) }
                    clients.filterNot { client -> client === it }.forEach { it -> it.create(ExplicitApi::class.java) }
                    if (clients.isEmpty()) { it.create(BlockApi::class.java) }
                }
            }
            class Lazy(clients: List<Retrofit>) {
                private val it = Retrofit.Builder().baseUrl("https://wrong.example/property/").build()
                private val apis = clients.map { it.create(PropertyApi::class.java) }
            }
            fun retrofit(clients: List<Retrofit>) {
                val it = Retrofit.Builder().baseUrl("https://wrong.example/function/").build()
                val outer = Retrofit.Builder().baseUrl("https://right.example/outer/").build()
                clients.forEach { fun make() = it.create(NestedApi::class.java); make() }
                clients.forEach { it -> fun make() = it.create(ExplicitNestedApi::class.java); make() }
                clients.forEach { outer.create(CapturedApi::class.java) }
                clients.forEach { fun make() = outer.create(CapturedNestedApi::class.java); make() }
            }
            fun spring(clients: List<RestTemplate>) {
                val it = RestTemplateBuilder().rootUri("https://wrong.example").build()
                val outer = RestTemplateBuilder().rootUri("https://right.example").build()
                clients.forEach { fun springNested() = it.getForObject("/items", String::class.java); springNested() }
                clients.forEach { it -> fun springExplicit() = it.getForObject("/items", String::class.java); springExplicit() }
                clients.forEach { fun springCaptured() = outer.getForObject("/items", String::class.java); springCaptured() }
                fun springOutside() = it.getForObject("/items", String::class.java)
            }
            class SpringStart(clients: List<RestTemplate>) {
                init {
                    val it = RestTemplateBuilder().rootUri("https://wrong.example").build()
                    clients.forEach { it.getForObject("/init", String::class.java) }
                }
            }
            """,
        )
        val facts = scan()
        val hidden = listOf("Init", "Nested", "Property", "Explicit", "ExplicitNested")
        assertEquals(hidden.map { null to "/$it" }, hidden.map { facts.hostAndPath("api$it") })
        // Spring 호출은 수신 객체의 타입을 모르면 사실이 아니다. 암시적 `it`과 명시적 `it ->`이 같은 답을 낸다.
        assertEquals(listOf(null, null), listOf(facts["springNested"], facts["springExplicit"]))
        assertTrue(facts.values.none { it.channel == "/init" })
        // 대조: 실제로 캡처한 바깥 변수와 람다가 아닌 블록·함수에서 읽는 바깥 `it`은 호스트를 유지한다.
        assertEquals(
            listOf("right.example" to "/outer/Captured", "right.example" to "/outer/CapturedNested", "wrong.example" to "/init/Block"),
            listOf("apiCaptured", "apiCapturedNested", "apiBlock").map { facts.hostAndPath(it) },
        )
        assertEquals(listOf("right.example" to "/items", "wrong.example" to "/items"), listOf("springCaptured", "springOutside").map { facts.hostAndPath(it) })
    }

    @Test
    fun `only a lambda without an arrow binds the implicit parameter`() {
        fun call(name: String) = "fun $name() { URL(it).openConnection() }"
        write("src/main/kotlin/app/Shared.kt", "package app\nconst val it = \"https://h.example/shared\"")
        write(
            "src/main/kotlin/app/Property.kt",
            "package app\nimport java.net.URL\nclass Property(all: List<String>) { fun sharedLambda(all: List<String>) = all.map { URL(it).openConnection() } }",
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun outer(all: List<String>, flag: Boolean) {
                val it = "https://h.example/outer"
                if (flag) { ${call("inIf")} } else { ${call("inElse")} }
                for (one in all) { ${call("inFor")} }
                while (flag) { ${call("inWhile")} }
                do { ${call("inDo")} } while (flag)
                try { ${call("inTry")} } catch (error: Exception) { ${call("inCatch")} } finally { ${call("inFinally")} }
                when (all.size) { 0 -> { ${call("inBranch")} } }
                all.forEach { one -> ${call("inNamed")} }
                all.forEach { (first, second) -> ${call("inDestructured")} }
                all.forEach { ${call("inLambda")} }
                all.forEach { all.forEach { one -> ${call("inNamedInside")} } }
                all.forEach { if (it.isEmpty()) { ${call("inIfInside")} } }
                all.forEach { val holder = object { ${call("inObjectInside")} } }
                all.forEach label@{ ${call("inLabelled")} }
                all.forEach({ ${call("inArgument")} })
                val made = { action: (Int) -> Int, it: String -> ${call("inFunctionType")} }
                for (@Suppress("unused") it in all) { ${call("inAnnotatedLoop")} }
                ${call("afterLambdas")}
            }
            """,
        )
        val facts = scan()
        val outer = listOf("inIf", "inElse", "inFor", "inWhile", "inDo", "inTry", "inCatch", "inFinally", "inBranch", "inNamed", "inDestructured", "afterLambdas")
        assertEquals(outer.map { "/outer" }, facts.channels(*outer.toTypedArray()))
        facts.assertDynamic("inLambda", "inNamedInside", "inIfInside", "inObjectInside", "inLabelled", "inArgument", "inFunctionType", "inAnnotatedLoop", "sharedLambda")
    }

    @Test
    fun `a call to a function named init is not an initializer block`() {
        // 수정 전에는 `{` 앞의 낱말만 보고 초기화 블록으로 여겨, 람다 매개변수를 놓치고 바깥의 같은 이름으로 wrong.example을 확정했다.
        fun call(name: String, url: String) = "fun $name() { URL($url).openConnection() }"
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun init(block: (String) -> Unit) { block("https://right.example/real") }
            fun setup(block: (String) -> Unit) { block("https://right.example/real") }
            fun finally(block: (String) -> Unit) { block("https://right.example/real") }
            fun send(all: List<String>) {
                val url = "https://h.example/outer"
                val it = "https://h.example/outer"
                init { url -> ${call("explicit", "url")} }
                init { ${call("implicit", "it")} }
                init({ url -> ${call("argument", "url")} })
                setup { url -> ${call("otherName", "url")} }
                finally { url -> ${call("finallyCall", "url")} }
                init { other -> ${call("captured", "url")} }
                all.forEach { other -> init { ${call("inLambda", "it")} } }
                if (all.isEmpty()) { init { url -> ${call("inBlock", "url")} } }
                val holder = object {
                    val sameLine = init { ${call("inProperty", "it")} }
                    val nextLine =
                        init { ${call("inNextLine", "it")} }
                    val passed = println(init { ${call("inParentheses", "it")} })
                    init {
                        ${call("realInitializer", "it")}
                        init { ${call("inInitializer", "it")} }
                        init { url -> ${call("inInitializerExplicit", "url")} }
                    }
                    val last = 1; init { ${call("realAfterSemicolon", "it")} }
                    init
                    { ${call("realNextLineBrace", "it")} }
                }
            }
            """,
        )
        write(
            "src/main/kotlin/app/client/Client.kt",
            """
            package app.client

            import retrofit2.Retrofit
            import retrofit2.http.GET

            ${listOf("Explicit", "Implicit", "Property", "Class", "Object", "Nested").joinToString("\n            ") { "interface ${it}Api { @GET(\"$it\") fun api$it(): Any }" }}
            fun init(block: (Retrofit) -> Any) = block(compute())
            fun send() {
                val client = Retrofit.Builder().baseUrl("https://wrong.example/outer/").build()
                val it = Retrofit.Builder().baseUrl("https://wrong.example/outer/").build()
                init { client -> client.create(ExplicitApi::class.java) }
                init { it.create(ImplicitApi::class.java) }
            }
            class Start {
                private val it = Retrofit.Builder().baseUrl("https://right.example/class/").build()
                private val api = init { it.create(PropertyApi::class.java) }
                init { it.create(ClassApi::class.java) }
                private class Nested {
                    private val client = Retrofit.Builder().baseUrl("https://wrong.example/nested/").build()
                    init { init { client -> client.create(NestedApi::class.java) } }
                }
            }
            object Single {
                private val it = Retrofit.Builder().baseUrl("https://right.example/object/").build()
                init { it.create(ObjectApi::class.java) }
            }
            """,
        )
        val facts = scan()
        facts.assertDynamic(
            "explicit", "implicit", "argument", "otherName", "finallyCall", "inLambda", "inBlock", "inProperty", "inNextLine", "inParentheses",
            "inInitializer", "inInitializerExplicit",
        )
        val hidden = listOf("Explicit", "Implicit", "Property", "Nested")
        assertEquals(hidden.map { null to "/$it" }, hidden.map { facts.hostAndPath("api$it") })
        // 대조: 실제 초기화 블록은 `it`을 묶지 않고, 람다가 묶지 않은 이름은 바깥 값을 유지한다.
        val kept = listOf("captured", "realInitializer", "realAfterSemicolon", "realNextLineBrace")
        assertEquals(kept.map { "/outer" }, facts.channels(*kept.toTypedArray()))
        assertEquals(
            listOf("right.example" to "/class/Class", "right.example" to "/object/Object"),
            listOf("apiClass", "apiObject").map { facts.hostAndPath(it) },
        )
    }

    @Test
    fun `names bound in a loop, catch, when or constructor header end with its body`() {
        fun call(name: String) = "URL($name).openConnection()"
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            fun afterFor(all: List<String>) {
                val url = "https://h.example/done"
                for (url in all) { fun insideFor() { ${call("url")} } }
                ${call("url")}
            }
            fun afterCatch() {
                val url = "https://h.example/done"
                try { println(url) } catch (url: Exception) { fun insideCatch() { ${call("url")} } }
                ${call("url")}
            }
            fun afterWhen() {
                val url = "https://h.example/done"
                when (val url = compute()) { else -> { fun insideWhen() { ${call("url")} } } }
                ${call("url")}
            }
            fun afterFunction() {
                val url = "https://h.example/done"
                val block = fun(url: String): Unit { println(url) }
                ${call("url")}
            }
            fun afterDefault() {
                val url = "https://h.example/done"
                class Local(val url: String = "https://h.example/wrong") { init { ${call("url")} } }
                ${call("url")}
            }
            fun afterPlain() {
                val url = "https://h.example/done"
                class Plain(url: String, val eager: Any = ${call("url")})
                ${call("url")}
            }
            // 중괄호가 없는 몸체의 끝은 읽지 않으므로 감싼 블록 끝까지 가려진 것으로 본다.
            fun withoutBraces(all: List<String>) {
                val url = "https://h.example/done"
                for (url in all) ${call("url")}
            }
            """,
        )
        val facts = scan()
        val outer = listOf("afterFor", "afterCatch", "afterWhen", "afterFunction", "afterDefault", "afterPlain")
        assertEquals(outer.map { "/done" }, facts.channels(*outer.toTypedArray()))
        facts.assertDynamic("insideFor", "insideCatch", "insideWhen", "withoutBraces")
        // 타입 안의 사실은 바깥 함수의 답과 섞이지 않게 줄로 본다: 기본값과 초기화 블록은 생성자 매개변수를 읽는다.
        assertTrue(RouteCallScanner(project).scan(generatedAt = "2026-01-01T00:00:00Z").facts.none { it.channel == "/wrong" })
    }

    @Test
    fun `spaces after an annotation name do not hide a parameter or a getter`() {
        // 수정 전에는 `@Named ("api")`의 괄호를 매개변수 이름 자리로 읽어, 같은 이름의 패키지 상수 /wrong을 확정했다.
        write(
            "src/main/kotlin/app/Config.kt",
            """
            package app

            annotation class Named(val name: String)
            annotation class Mark<T>(val name: String)
            annotation class Inject
            const val base = "https://h.example/wrong"
            """,
        )
        val spellings = listOf("@Named(\"api\")", "@Named (\"api\")", "@Named\n(\"api\")", "@Mark<String>(\"a)\")", "@Mark <String> (\"a)\")", "@[Named (\"api\")]", "@param : Named (\"api\")", "@app . Named (\"api\")")
        val constructors = listOf("@Inject constructor", "@Inject() constructor", "@Inject () constructor", "@Inject\n() internal constructor", "@[Inject ()] constructor")
        write(
            "src/main/kotlin/app/Parameters.kt",
            "package app\nimport java.net.URL\n" +
                spellings.mapIndexed { index, annotation -> "class Member$index(${annotation} private val base: String) { fun member$index() { URL(base).openConnection() } }" }.joinToString("\n") + "\n" +
                spellings.mapIndexed { index, annotation -> "fun direct$index(${annotation.replace("@param : ", "@")} base: String) { URL(base).openConnection() }" }.joinToString("\n") + "\n" +
                constructors.mapIndexed { index, head -> "class Made$index $head(private val base: String) { fun made$index() { URL(base).openConnection() } }" }.joinToString("\n") + "\n" +
                // 대조: 함수 타입 앞의 어노테이션과 이름이 다른 매개변수는 상수를 가리지 않는다.
                "class Free(@Named (\"base\") private val content: @Mark<String>(\"a\") () -> Unit) { fun free() { URL(base).openConnection() } }\n",
        )
        val facts = scan()
        facts.assertDynamic(*(spellings.indices.map { "member$it" } + constructors.indices.map { "made$it" }).toTypedArray())
        // 매개변수에서 온 URL은 호출자의 사실로 넘어가 여기서는 사실이 없다.
        spellings.indices.forEach { index -> assertNull(facts["direct$index"], spellings[index]) }
        assertEquals(listOf("/wrong"), facts.channels("free"))
    }

    @Test
    fun `a getter after an annotation with arguments is found with and without spaces`() {
        val annotations = listOf("@JvmName(\"fixed\")", "@JvmName (\"fixed\")", "@get:JvmName (\"fixed\")", "@Suppress (\"a\", \"b\") @JvmName\n(\"fixed\")", "@[JvmName (\"fixed\")]")
        write(
            "src/main/kotlin/app/Values.kt",
            "package app\n" + annotations.mapIndexed { index, annotation -> "val value$index: String = \"https://h.example/short\"\n    $annotation\n    get() = field + \"/real\"" }.joinToString("\n") +
                // 대조: 다음 선언의 어노테이션은 앞 속성의 getter가 아니다.
                "\nval plain: String = \"https://h.example/plain\"\n@JvmName (\"other\")\nfun get() = 1\n",
        )
        write(
            "src/main/kotlin/app/Caller.kt",
            "package app\nimport java.net.URL\n" + (annotations.indices.map { "value$it" } + "plain").joinToString("\n") { "fun ${it}Call() { URL($it).openConnection() }" },
        )
        val facts = scan()
        facts.assertDynamic(*annotations.indices.map { "value${it}Call" }.toTypedArray())
        assertEquals(listOf("/plain"), facts.channels("plainCall"))
    }

    @Test
    fun `a parameter that cannot be read does not fall through to a constant elsewhere`() {
        // 컴파일되지 않는 머리라도 매개변수 이름이 원문에 있으면 다른 파일의 같은 이름 상수를 확정하지 않는다.
        write("src/main/kotlin/app/Config.kt", "package app\nconst val base = \"https://h.example/wrong\"")
        write(
            "src/main/kotlin/app/Caller.kt",
            """
            package app

            import java.net.URL

            class Broken(@Named ("api") = private val base: String) { fun broken() { URL(base).openConnection() } }
            """,
        )
        scan().assertDynamic("broken")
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
        // 수식어는 앞줄에 쓸 수 있고, 사이에 어노테이션이 올 수 있다. 앞 선언의 private은 이 선언의 것이 아니다.
        write("src/main/kotlin/lib/Lines.kt", "package lib\nobject NextLine { const val PATH = \"star/line\" }\nobject Marked { const val PATH = \"star/marked\" }\nobject Open { const val PATH = \"wrong/open\" }")
        write(
            "src/main/kotlin/app/Lines.kt",
            """
            package app

            private
            object NextLine { const val PATH = "wrong/line" }
            private
            @Suppress ("unused", "private")
            data object Marked { const val PATH = "wrong/marked" }
            private val hidden = 1
            object Open { const val PATH = "package/open" }
            """,
        )
        // 어노테이션 이름의 점과 사용 지점 대상의 `:` 주변에는 공백이 올 수 있다. 앞에서 읽을 때와 뒤에서 읽을 때의 답이 같아야 한다.
        val annotations = listOf("@kotlin.Suppress(\"unused\")", "@kotlin . Suppress(\"unused\")", "@kotlin\n. Suppress (\"unused\")", "@`kotlin` . Suppress(\"unused\")", "@[Suppress (\"unused\") Deprecated(\"x\")]")
        write("src/main/kotlin/lib/Spaced.kt", "package lib\n" + annotations.indices.joinToString("\n") { "object Type$it { const val PATH = \"star/type$it\" }\nconst val VALUE$it = \"star/value$it\"" } +
            "\nobject Neighbour { const val PATH = \"wrong/neighbour\" }")
        write(
            "src/main/kotlin/app/Spaced.kt",
            "package app\n" + annotations.withIndex().joinToString("\n") { (index, annotation) ->
                "private $annotation object Type$index { const val PATH = \"wrong/type$index\" }\nprivate $annotation const val VALUE$index = \"wrong/value$index\""
            // 대조: 앞 선언의 private은 타입 표기와 어노테이션을 지나 넘어오지 않는다.
            } + "\nprivate val before: @Suppress(\"unused\") String\n    get() = \"x\"\nprivate val shown: kotlin . String\n@kotlin . Suppress(\"unused\") object Neighbour { const val PATH = \"package/neighbour\" }\n",
        )
        write(
            "src/main/kotlin/app/SpacedApi.kt",
            "package app\nimport lib.*\nimport retrofit2.http.GET\ninterface SpacedApi {\n" +
                annotations.indices.joinToString("\n") { "    @GET(Type$it.PATH) fun type$it(): Any\n    @GET(VALUE$it) fun value$it(): Any" } + "\n    @GET(Neighbour.PATH) fun neighbour(): Any\n}",
        )
        write(
            "src/main/kotlin/app/Api.kt",
            """
            package app

            import lib.*
            import net.*
            import retrofit2.http.GET

            interface Api {
                @GET(NextLine.PATH) fun nextLine(): Any
                @GET(Marked.PATH) fun marked(): Any
                @GET(Open.PATH) fun open(): Any
                @GET(Urls.PATH) fun star(): Any
                @GET(Routes.PATH) fun alias(): Any
            }
            """,
        )
        val facts = scan()
        assertEquals(listOf("/star/urls", "/star/line", "/star/marked", "/package/open"), facts.channels("star", "nextLine", "marked", "open"))
        annotations.indices.forEach { index -> assertEquals(listOf("/star/type$index", "/star/value$index"), facts.channels("type$index", "value$index"), annotations[index]) }
        assertEquals(listOf("/package/neighbour"), facts.channels("neighbour"))
        facts.assertDynamic("alias")
    }

    @Test
    fun `backticked packages and imports name the same declarations`() {
        write("src/main/kotlin/app/when/Urls.kt", "package app.`when`\nobject Urls { const val PATH = \"quoted/path\" }")
        write("src/main/kotlin/app/Api.kt", "package app\nimport app.`when`.Urls\nimport retrofit2.http.GET\ninterface Api { @GET(Urls.PATH) fun quoted(): Any }")
        assertEquals(listOf("/quoted/path"), scan().channels("quoted"))
    }

    @Test
    fun `spaces inside a backticked name keep it apart from the joined name`() {
        // 수정 전에는 백틱 안의 공백까지 지워 `API PATH`를 APIPATH로 읽고 /wrong을 확정했다.
        write("src/main/kotlin/app/Urls.kt", "package app\nobject Urls {\n    const val `API PATH` = \"right\"\n    const val APIPATH = \"wrong\"\n}")
        write("src/main/kotlin/app/ab/Paths.kt", "package app.ab\nconst val PLACE = \"wrong/place\"")
        write("src/main/kotlin/app/quoted/Paths.kt", "package app.`a b`\nconst val PLACE = \"right/place\"")
        write(
            "src/main/kotlin/other/Api.kt",
            """
            package other

            import app . `Urls` . `APIPATH` as `joined`
            import app.Urls.`API PATH` as endpoint
            import app.`a b`.PLACE
            import retrofit2.http.GET

            interface Api {
                @GET(endpoint) fun spaced(): Any
                @GET(joined) fun joinedName(): Any
                @GET(PLACE) fun place(): Any
            }
            """,
        )
        val facts = scan()
        facts.assertDynamic("spaced")
        assertEquals(listOf("/wrong", "/right/place"), facts.channels("joinedName", "place"))
    }

    @Test
    fun `a where segment in a supertype name does not start a constraint clause`() {
        // 수정 전에는 `app.where.Root()`를 `app.`에서 잘라 인터페이스로 보고, import한 /wrong을 확정했다.
        write("src/main/kotlin/app/where/Root.kt", "package app.where\nopen class Root { companion object { const val ROOT = \"right/base\" } }\nopen class Box<T> { companion object { const val ROOT = \"right/box\" } }")
        write("src/main/kotlin/service/Root.kt", "package service\nconst val ROOT = \"wrong/import\"")
        write(
            "src/main/kotlin/client/Derived.kt",
            """
            package client

            import app.where.Box
            import app.where.Root
            import retrofit2.http.GET
            import service.ROOT

            interface Tag<T>
            class Qualified : app.where.Root() { interface Api { @GET(ROOT) fun qualified(): Any } }
            class Spaced : app . where . Root () { interface Api { @GET(ROOT) fun spaced(): Any } }
            class Constrained<T> : Root(), Tag<T> where T : Any, T : Comparable<T> { interface Api { @GET(ROOT) fun constrained(): Any } }
            class Both<T> : app.where.Box<T>()
                where T : Any { interface Api { @GET(ROOT) fun both(): Any } }
            class OnlyInterface<T> : Tag<T> where T : Root { interface Api { @GET(ROOT) fun onlyInterface(): Any } }
            class NoSupertype<T> where T : Root { interface Api { @GET(ROOT) fun noSupertype(): Any } }
            class Cut : app.where. { interface Api { @GET(ROOT) fun cut(): Any } }
            class Garbled : Tag<String> Root() { interface Api { @GET(ROOT) fun garbled(): Any } }
            """,
        )
        val facts = scan()
        assertEquals(listOf("/right/base", "/right/base", "/right/base", "/right/box"), facts.channels("qualified", "spaced", "constrained", "both"))
        // 양성 대조: 제약절의 타입은 상위 타입이 아니므로 import가 답이다.
        assertEquals(listOf("/wrong/import", "/wrong/import"), facts.channels("onlyInterface", "noSupertype"))
        // 끝까지 읽지 못한 상위 타입은 클래스일 수 있다.
        facts.assertDynamic("cut", "garbled")
    }

    @Test
    fun `comparisons in constructor defaults are not type argument brackets`() {
        write("src/main/kotlin/app/Base.kt", "package app\nopen class Base { companion object { const val ROOT = \"right/base\" } }\ninterface Tag<A, B>")
        write("src/main/kotlin/service/Root.kt", "package service\nconst val ROOT = \"wrong/import\"")
        write(
            "src/main/kotlin/app/Derived.kt",
            """
            package app

            import retrofit2.http.GET
            import service.ROOT

            class Greater(val ok: Boolean = 2 > 1) : Base() { interface Api { @GET(ROOT) fun greater(): Any } }
            class Less(val ok: Boolean = 2 < 3) : Base() { interface Api { @GET(ROOT) fun less(): Any } }
            class Plain(val ok: Boolean = true) : Base() { interface Api { @GET(ROOT) fun plain(): Any } }
            class Argument(count: Int) : Tag<Int, (Int) -> Unit> by tag(count > 1, 2), Base() { interface Api { @GET(ROOT) fun argument(): Any } }
            """,
        )
        assertEquals(List(4) { "/right/base" }, scan().channels("greater", "less", "plain", "argument"))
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
