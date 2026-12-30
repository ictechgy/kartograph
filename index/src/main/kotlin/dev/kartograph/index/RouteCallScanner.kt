package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import dev.kartograph.core.BridgeFactsDocument
import dev.kartograph.core.BridgeSymbol
import dev.kartograph.core.CodeGraph
import dev.kartograph.core.HttpWrapperDeclaration
import dev.kartograph.core.RouteCallEvidence
import dev.kartograph.core.RouteLimitationScope
import dev.kartograph.core.TestSourceSets
import dev.kartograph.index.RouteUrlRules.ArgumentValue
import dev.kartograph.index.RouteUrlRules.CallArgument
import dev.kartograph.index.RouteUrlRules.ComposedRoute
import dev.kartograph.index.RouteUrlRules.JoinMode
import dev.kartograph.index.RouteUrlRules.UrlPart
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Kotlin/Java 소스에서 클라이언트 HTTP 호출을 isthmus http 도메인의 `route-call` 사실로 수확한다.
 *
 * 지원 표면은 증거가 있는 것으로 한정한다 — 사용자가 `http-wrappers` v1로 선언한 래퍼 호출,
 * `java.net.URL` + `HttpURLConnection`(또는 `openStream`·`readText`) 요청, Retrofit 동사 어노테이션.
 * Retrofit 사실은 서비스를 만든 `create` 호출의 `baseUrl`을 따라가([RetrofitBaseIndex]) 리터럴이면 authority와 base 경로를
 * 결합한 root 템플릿을, 풀지 못하면 base 앵커와 인스턴스 선언의 `baseRef`를 낸다.
 * Spring `RestTemplate`·`RestClient`·`WebClient` 호출과 `@HttpExchange` 인터페이스는 [SpringClientCalls]가 클라이언트의 base 결합
 * (`baseUrl`·`rootUri`·`@Bean`·`@Value`)을 따라가 같은 모양의 사실로 낸다.
 * 그 밖의 클라이언트(OkHttp·Ktor·Feign 등)는 지원한다고 주장하지 않고 `route-call-coverage:`로 센다.
 * 경로·동사를 증명하지 못한 호출은 버리지 않고 dynamic·`methodDynamic`과 limitation으로 남긴다.
 *
 * @param projectRoot 위치 경로의 기준이 되는 프로젝트 루트
 * @param sourceRoots 스캔할 source 루트들이다. 비어 있으면 프로젝트 전체다
 * @param wrappers `http-wrappers` 선언 전체다. `kotlin` 선언만 해석한다
 * @param includeTests 테스트 소스 세트도 스캔해 `testSource`로 표시할지 여부
 * @param service 문서의 기본 서비스 신원이다
 */
public class RouteCallScanner(
    private val projectRoot: Path,
    private val sourceRoots: List<Path> = emptyList(),
    wrappers: List<HttpWrapperDeclaration> = emptyList(),
    private val includeTests: Boolean = false,
    private val service: String? = null,
) {
    private val declarations = wrappers.filter { it.language == "kotlin" }

    /**
     * 소스를 스캔해 `target: "http"`, `roles: ["client"]` 문서를 만든다. 사실이 0건이어도 target을
     * 유지한다 — 호출 0건 클라이언트를 "스캔 안 함"과 구분하기 위한 계약이다.
     */
    public fun scan(generatedAt: String? = null, graph: CodeGraph? = null): BridgeFactsDocument {
        val root = projectRoot.toRealPath()
        val exclusions = SourceExclusions()
        val files = collectFiles(root, exclusions)
        val stats = RouteScanStats()
        val wrappersByDeclaration = declarations.map { resolveWrapper(it, files) }
        val facts = mutableListOf<BridgeFact>()
        val scanned = files.filter { includeTests || !it.isTest }
        // 상수·타입 색인은 production source만 담는다. 테스트 파일은 자기 상수와 이 색인을 본다.
        val sources = SourceDeclarations(scanned.filter { !it.isTest })
        val retrofitBases = RetrofitBaseIndex(scanned, BuildConfigFields(root), sources)
        // Retrofit 사실은 인스턴스 신원으로 소스 선언을 찾는다 — 정렬해도 같은 인스턴스가 남는다.
        val retrofitDeclarations = java.util.IdentityHashMap<BridgeFact, RetrofitDeclaration>()
        val spring = SpringClientSetup.of(root, scanned, sources)
        val connectionExtensions = UrlConnectionUses.extensions(scanned)
        scanned.forEach { file ->
            RouteFileScan(file, sources, wrappersByDeclaration, stats, facts, includeTests, retrofitDeclarations, retrofitBases, spring?.calls, connectionExtensions).run()
        }
        spring?.exchanges?.unresolvedInterfaces?.let(stats.unresolvedExchangeInterfaces::addAll)
        retrofitBases.unboundRewrites?.let { reason ->
            stats.urlRewriters = retrofitBases.urlRewriters
            stats.unboundRewriteReason = reason
        }
        val rewriteLimitations = rewriteLimitations(stats)
        val retrofitSymbols = graph?.takeIf { retrofitDeclarations.isNotEmpty() }?.let(::RetrofitSymbolIndex)
        val attacher = graph?.let { SnapshotSymbolAttacher(it, projectRoot) }
        val ordered = facts.sortedWith(
            compareBy(
                { it.location.path }, { it.location.line }, { it.location.column }, { it.channel.orEmpty() }, { it.method.orEmpty() },
                { it.route?.authority.orEmpty() }, { it.route?.baseRef.orEmpty() },
            ),
        ).map { fact ->
            val declaration = retrofitDeclarations[fact]
            when {
                attacher == null -> fact
                // 추상 서비스 메서드는 줄 번호가 없어 위치 기반 부착이 닿지 않는다. 선언 신원으로만 찾는다.
                declaration != null -> retrofitSymbols?.attach(fact, declaration) ?: fact
                else -> attacher.attach(fact)
            }
        }
        return BridgeFactsDocument(
            generatedAt = bridgeTimestamp(generatedAt?.let(Instant::parse) ?: Instant.now()),
            sourceModifiedAt = files.maxOfOrNull { Files.getLastModifiedTime(root.resolve(it.relative)).toInstant() }
                ?.let(::bridgeTimestamp),
            platform = "kotlin",
            target = "http",
            project = projectIdentity(root),
            facts = ordered,
            limitations = (limitations(stats, wrappersByDeclaration, files) + rewriteLimitations.map { it.first } + exclusions.limitations()).distinct().sorted(),
            limitationScopes = rewriteLimitations.mapNotNull { it.second },
            roles = listOf("client"),
            testSources = if (includeTests) "included" else "excluded",
            service = service,
        )
    }

    /** 스캔 루트의 source를 모아 프로젝트 기준 상대 경로 순서로 정렬한다. 겹치는 루트는 한 번만 읽는다. */
    private fun collectFiles(root: Path, exclusions: SourceExclusions): List<RouteSourceFile> {
        val paths = sortedMapOf<String, Path>()
        sourceRoots.ifEmpty { listOf(root) }.forEach { sourceRoot ->
            ProjectTraversal.walkSources(sourceRoot, includeTests = true, base = root, exclusions = exclusions) { path ->
                val real = path.toRealPath()
                require(real.startsWith(root)) { "source root is outside the project root" }
                if (!ProjectTraversal.isPruned(root, real)) paths[root.relativize(real).joinToString("/")] = real
            }
        }
        return paths.map { (relative, path) ->
            val isTest = isTestSource(relative)
            if (isTest && !includeTests) return@map RouteSourceFile(relative, relative.endsWith(".java"), true, "")
            RouteSourceFile(
                relative = relative,
                isJava = relative.endsWith(".java"),
                isTest = isTest,
                source = ProjectTraversal.readSourceLines(root, path, includeTests = true).joinToString("\n"),
            )
        }
    }

    /** 래퍼 선언의 owner·name을 실제 소스 선언과 맞춘다. 못 찾으면 명명 관례로 패키지를 추정해 호출만 찾는다. */
    private fun resolveWrapper(declaration: HttpWrapperDeclaration, files: List<RouteSourceFile>): ResolvedWrapper {
        val owner = declaration.owner
        val classMatch = files.firstNotNullOfOrNull { file ->
            file.addressableTypes.firstOrNull { type -> typeFqn(file, type) == owner }?.let { file to it }
        }
        if (classMatch != null) {
            val (file, type) = classMatch
            val resolved = declaration.kind == "constructor" || file.functions.any { function ->
                function.name == declaration.name && file.enclosingTypes(function.start).lastOrNull() == type
            }
            return ResolvedWrapper(declaration, file.packageName, isMember = true, resolved = resolved)
        }
        if (declaration.kind == "function") {
            val topLevel = files.any { file ->
                (owner == file.packageName || owner == "${file.packageName}.${facadeName(file)}") &&
                    file.functions.any { it.name == declaration.name && file.enclosingTypes(it.start).isEmpty() }
            }
            val facade = owner.substringAfterLast('.').endsWith("Kt")
            if (topLevel) return ResolvedWrapper(declaration, if (facade) owner.substringBeforeLast('.') else owner, isMember = false, resolved = true)
        }
        return ResolvedWrapper(declaration, conventionalPackage(declaration), isMember = isConventionalClass(declaration), resolved = false)
    }

    private fun limitations(stats: RouteScanStats, wrappers: List<ResolvedWrapper>, files: List<RouteSourceFile>): List<String> = buildList {
        val unresolved = wrappers.filter { !it.resolved || it.calls == 0 }
        if (unresolved.isNotEmpty()) add(
            "http-wrapper-unresolved: ${unresolved.size} declared kotlin wrapper(s) matched no source declaration or produced no calls " +
                unresolved.map { "${it.declaration.owner}.${it.declaration.name}" }.distinct().sorted().toString(),
        )
        if (stats.undeclaredSinks > 0) add(
            "http-wrapper-undeclared: ${stats.undeclaredSinks} HTTP sink(s) pass enclosing-function parameters into a request path; declare the wrapper in http-wrappers to resolve its callers",
        )
        if (stats.ambiguousJoins > 0) add(
            "ambiguous-base-join: ${stats.ambiguousJoins} call(s) join an unresolved base URL with a relative path; their templates are dynamic",
        )
        if (stats.unresolvedRetrofitServices.isNotEmpty()) add(
            "unresolved-base-url: ${stats.unresolvedRetrofitServices.size} Retrofit service interface(s) have calls whose baseUrl was not " +
                "resolved statically (no production create site, a runtime value, an ambiguous DI binding or a rewriting interceptor); " +
                "those facts carry no authority and relative paths keep pathAnchor base",
        )
        if (stats.unresolvedSpringCalls > 0 || stats.unresolvedExchangeInterfaces.isNotEmpty()) add(
            "unresolved-base-url: ${stats.unresolvedSpringCalls} Spring RestTemplate/RestClient/WebClient call(s) and " +
                "${stats.unresolvedExchangeInterfaces.size} @HttpExchange interface(s) have relative paths whose base URL was not resolved " +
                "statically (a runtime value, a property missing from the default profile, an injected client without a single matching " +
                "@Bean, or no createClient site); those facts carry no authority and keep pathAnchor base",
        )
        if (stats.profileSpringCalls > 0) add(
            "unresolved-base-url: ${stats.profileSpringCalls} Spring HTTP client call(s) take their base URL or path from properties " +
                "that other profiles override; facts use the default profile value",
        )
        if (stats.urlUnmodeled > 0) add(
            "route-call-coverage: ${stats.urlUnmodeled} java.net.URL request(s) build their URL in a shape this scanner does not model " +
                "(a URL or URI constructor with more than one argument, a URI value converted with toURL()) or send it from a field, a scope " +
                "function or a conditional initializer; their requests are not reported",
        )
        if (stats.springUnmodeled > 0) add(
            "route-call-coverage: ${stats.springUnmodeled} Spring RestTemplate/RestClient/WebClient call(s) use a request shape this " +
                "scanner does not model (RequestEntity, a receiver not proven to be a client, a request spec split across statements); " +
                "their requests are not reported",
        )
        stats.unboundRewriteReason?.let { reason ->
            add(
                "url-rewrite-interceptors: ${stats.urlRewriters} OkHttp interceptor request rewrite(s) (newBuilder().url/host/path, a new " +
                    "Request, or an Authenticator/EventListener not proven to keep the URL) may change where requests go and are not bound " +
                    "to the OkHttp clients they affect ($reason); Retrofit baseUrls and absolute annotation hosts were not applied",
            )
        }
        val unmodeled = files.count { file ->
            (includeTests || !file.isTest) && file.imports.any(::importsUnmodeledClient) &&
                wrappers.none { wrapper -> declaresWrapper(file, wrapper) }
        }
        if (unmodeled > 0) add(
            "route-call-coverage: $unmodeled source file(s) use HTTP clients this scanner does not model (OkHttp, Ktor, Volley, java.net.http, Feign); their requests are not reported",
        )
    }

    /**
     * URL을 바꾸는 client를 쓰는 Retrofit 인스턴스마다의 `url-rewrite-interceptors:` 한 줄과 증명한 스코프다.
     *
     * 스코프(isthmus http limitation 스코프, 호출 측)는 숨은 요청의 상한이다 — 모든 재작성이 요청 경로를 보존하고(authority만
     * 바꿈) 그 인스턴스의 모든 사실의 경로를 알 때만 싣는다. base를 알던 상대 경로·앞 `/` 경로·전체 URL 경로는 root 템플릿,
     * base를 모르던 상대 경로는 알 수 없는 앞부분 뒤의 접미사다. method를 보존함을 증명하고 모든 동사가 리터럴이면 `methods`도 싣는다.
     */
    private fun rewriteLimitations(stats: RouteScanStats): List<Pair<String, RouteLimitationScope?>> =
        stats.rewrittenInstances.map { (ref, instance) ->
            val text = "url-rewrite-interceptors: Retrofit instance ${ref.ifEmpty { "(no source declaration)" }} sends requests through an " +
                "OkHttp client with ${instance.rewrites} request rewrite(s) (a URL-rewriting interceptor, an Authenticator/EventListener " +
                "not proven to keep the URL, or a custom Call.Factory); its baseUrl and absolute annotation hosts were not applied to " +
                "${instance.services.size} service interface(s)"
            val scope = if (!instance.pathsProvable || instance.templates.isEmpty() && instance.suffixes.isEmpty()) null
            else RouteLimitationScope(
                limitation = text,
                templates = instance.templates.toList(),
                templateSuffixes = instance.suffixes.toList(),
                methods = if (instance.methodsProvable) instance.methods.toList() else emptyList(),
            ).takeIf { RouteLimitationScopes.problem(it) == null }
            text to scope
        }

    /**
     * import가 모델링하지 않은 클라이언트의 요청 API인지 본다. OkHttp의 본문·미디어 타입·헤더 값 타입만 쓰는 파일(Retrofit
     * 서비스 인터페이스의 `RequestBody`·`ResponseBody`)은 요청을 보내지 않으므로 세지 않는다.
     */
    private fun importsUnmodeledClient(import: RouteImport): Boolean {
        // 값 타입 자신과 그 중첩 타입·동반 객체 확장(`RequestBody.Companion.create`, `MultipartBody.Part`)을 모두 뺀다.
        val okhttpType = import.path.takeIf { it.startsWith("okhttp3.") }?.removePrefix("okhttp3.")?.substringBefore('.')
        return okhttpType !in OKHTTP_VALUE_TYPES && UNMODELED_CLIENTS.any { import.path.startsWith(it) }
    }

    /** 파일이 래퍼 구현 자체(소유 타입 또는 최상위 래퍼 함수)를 선언하는지 본다. */
    private fun declaresWrapper(file: RouteSourceFile, wrapper: ResolvedWrapper): Boolean =
        file.addressableTypes.any { typeFqn(file, it) == wrapper.declaration.owner } ||
            (!wrapper.isMember && file.packageName == wrapper.ownerPackage && file.functions.any { it.name == wrapper.declaration.name })

    private fun isTestSource(relative: String): Boolean = TestSourceSets.isTestSourcePath(relative)

    // 코덱이 owner 모양을 검증하지만 API로 직접 넘긴 선언도 스캔 전체를 죽이지 않게 빈 조각을 견딘다.
    private fun conventionalPackage(declaration: HttpWrapperDeclaration): String {
        val segments = declaration.owner.split('.')
        return if (isConventionalClass(declaration)) segments.takeWhile { it.firstOrNull()?.isLowerCase() == true }.joinToString(".")
        else declaration.owner
    }

    private fun isConventionalClass(declaration: HttpWrapperDeclaration): Boolean {
        val simple = declaration.owner.substringAfterLast('.')
        return declaration.kind == "constructor" || simple.firstOrNull()?.isUpperCase() == true && !simple.endsWith("Kt")
    }

    private companion object {
        /** 이 스캐너가 모델링하지 않는 HTTP 클라이언트 import 접두사다. */
        val UNMODELED_CLIENTS = listOf(
            "okhttp3.", "io.ktor.client", "com.android.volley", "java.net.http.", "feign.", "org.springframework.cloud.openfeign.",
        )

        /** 요청을 만들거나 보내지 않는 OkHttp 값 타입(단순 이름)이다. 이것만 import한 파일은 모델링하지 않은 호출의 근거가 아니다. */
        val OKHTTP_VALUE_TYPES = setOf("RequestBody", "ResponseBody", "MediaType", "MultipartBody", "FormBody", "Headers")
    }
}

/** 소스 선언 사슬로 만든 타입 FQN이다(`pkg.Outer.Inner`). */
internal fun typeFqn(file: RouteSourceFile, type: RouteTypeDecl): String {
    val chain = file.types.filter { it !== type && it.bodyStart >= 0 && type.start in it.bodyStart..it.bodyEnd }
        .sortedBy { it.start }.map { it.name } + type.name
    return (listOf(file.packageName).filter { it.isNotEmpty() } + chain).joinToString(".")
}

/** Kotlin 파일 facade 클래스 이름이다(`Api.kt` → `ApiKt`). `@file:JvmName`은 따로 읽지 않는다. */
private fun facadeName(file: RouteSourceFile): String =
    file.relative.substringAfterLast('/').substringBeforeLast('.').replaceFirstChar { it.uppercase() } + "Kt"

/** 선언과 소스 해석 결과다. [calls]는 스캔 중 찾은 호출 수다. */
internal class ResolvedWrapper(
    val declaration: HttpWrapperDeclaration,
    val ownerPackage: String,
    val isMember: Boolean,
    val resolved: Boolean,
) {
    var calls: Int = 0
    val ownerSimple: String = declaration.owner.substringAfterLast('.')

    /** 동반 객체 멤버면 호출 한정자는 바깥 타입 이름이다(`Outer.jobs()`). */
    val callQualifier: String = if (ownerSimple == "Companion") declaration.owner.substringBeforeLast('.').substringAfterLast('.') else ownerSimple
}

/** 스캔 중 계수한 한계다. */
internal class RouteScanStats {
    var undeclaredSinks = 0
    var ambiguousJoins = 0

    /** base를 풀지 못한 결합으로 사실을 낸 Retrofit 서비스 FQN이다(`unresolved-base-url:`). */
    val unresolvedRetrofitServices: MutableSet<String> = sortedSetOf()

    /** 결합을 증명하지 못한 URL 재작성 수다(프로젝트 전체 `url-rewrite-interceptors:`). */
    var urlRewriters = 0

    /** 재작성과 client의 결합을 증명하지 못해 모든 base를 버린 이유다. null이면 인스턴스별로 판단했다. */
    var unboundRewriteReason: String? = null

    /** baseRef(없으면 빈 문자열) → URL을 바꾸는 client를 쓰는 Retrofit 인스턴스다(인스턴스별 `url-rewrite-interceptors:`). */
    val rewrittenInstances: MutableMap<String, RewrittenRetrofitInstance> = sortedMapOf()

    /** base를 풀지 못한 채 상대 경로로 사실을 낸 Spring 명령형 클라이언트 호출 수다(`unresolved-base-url:`). */
    var unresolvedSpringCalls = 0

    /** base를 풀지 못한 사실을 낸 `@HttpExchange` 인터페이스 FQN이다(`unresolved-base-url:`). */
    val unresolvedExchangeInterfaces: MutableSet<String> = sortedSetOf()

    /** 다른 프로필이 바꾸는 설정 값으로 base·경로를 정한 Spring 클라이언트 호출 수다. */
    var profileSpringCalls = 0

    /** 모양을 모델링하지 못한 Spring 클라이언트 호출 수다(`route-call-coverage:`). */
    var springUnmodeled = 0

    /** URL을 만든 모양을 모델링하지 못한 `java.net.URL` 요청 수다(`route-call-coverage:`). */
    var urlUnmodeled = 0
}

/**
 * URL을 바꾸는 client를 쓰는 Retrofit 인스턴스 하나에서 모은 사실의 요약이다.
 *
 * @property services 이 인스턴스로 만든(상속 메서드 포함) 서비스 인터페이스 FQN이다
 * @property rewrites client에 붙은 재작성 수의 최댓값이다
 * @property pathsProvable 모든 사실의 요청 경로 상한을 증명했다
 * @property methodsProvable 모든 사실의 method를 증명했다
 * @property templates 숨은 요청의 root 템플릿이다
 * @property suffixes 알 수 없는 앞부분 뒤의 접미사다
 * @property methods 숨은 요청의 method다
 */
internal class RewrittenRetrofitInstance {
    val services: MutableSet<String> = sortedSetOf()
    var rewrites = 0
    var pathsProvable = true
    var methodsProvable = true
    val templates: MutableSet<String> = sortedSetOf()
    val suffixes: MutableSet<String> = sortedSetOf()
    val methods: MutableSet<String> = sortedSetOf()
}

/**
 * 파일 하나의 호출 수확이다 — 래퍼 호출, URL 요청, Retrofit 어노테이션 순으로 사실을 낸다.
 */
private class RouteFileScan(
    private val file: RouteSourceFile,
    sources: SourceDeclarations,
    private val wrappers: List<ResolvedWrapper>,
    private val stats: RouteScanStats,
    private val facts: MutableList<BridgeFact>,
    private val includeTests: Boolean,
    private val retrofitDeclarations: MutableMap<BridgeFact, RetrofitDeclaration>,
    private val retrofitBases: RetrofitBaseIndex,
    private val springCalls: SpringClientCalls?,
    connectionExtensions: Set<String>,
) {
    private val connectionUses = UrlConnectionUses(file, connectionExtensions)
    private val resolver = RoutePathResolver(file, sources)
    private val scopes = sources.scopes

    fun run() {
        wrappers.forEach(::scanWrapper)
        val seesUrl = seesJavaNet("URL")
        val seesUri = seesJavaNet("URI")
        if (seesUrl) URL_CALL.findAll(file.masked).forEach(::scanUrl)
        if (seesUri) URI_CALL.findAll(file.masked).forEach(::scanUri)
        if (seesUrl || seesUri) TO_URL.findAll(file.masked).forEach(::countUnmodeledToUrl)
        if (seesUrl) URL_REFERENCE.findAll(file.masked).forEach { countUnmodeled(it.range.first, it.range.last) }
        stats.urlUnmodeled += unmodeledRequests.size
        val importsRetrofit = file.imports.any { it.path.startsWith("retrofit2.http.") }
        // 짧은 이름(`@GET`)은 Retrofit import가 있을 때만, 완전한 이름(`@retrofit2.http.GET`)은 언제나 Retrofit이다.
        RETROFIT.findAll(file.masked).filter { importsRetrofit || it.groups[1] != null }.forEach(::scanRetrofit)
        springCalls?.scan(file, ::emitSpring) { stats.springUnmodeled++ }
    }

    // ---- Spring RestTemplate·RestClient·WebClient·@HttpExchange ----

    /**
     * Spring 클라이언트 호출 후보를 사실로 낸다. 명령형 호출은 경로 구조 전체가 감싸는 함수의 매개변수에서 오면 싱크로 보고
     * 사실을 내지 않는다(다른 싱크와 같은 규칙). `@HttpExchange` 사실은 인터페이스 메서드 신원을 기억한다.
     */
    private fun emitSpring(call: SpringClientCall) {
        if (call.declaration == null && isParameterSink(call.composed, call.parts, call.start)) return
        if (call.composed.limitation != null) stats.ambiguousJoins++
        if (call.unresolvedBase) stats.unresolvedSpringCalls++
        if (call.profileDependent) stats.profileSpringCalls++
        emit(
            call.start, call.method, call.composed, call.expression, service = null, fallbackAnchor = "base",
            symbolName = call.symbolName ?: file.qualifiedName(call.start), baseRef = call.baseRef,
        )
        call.declaration?.let { retrofitDeclarations[facts.last()] = it }
    }

    // ---- 선언된 래퍼 ----

    private fun scanWrapper(wrapper: ResolvedWrapper) {
        wrapperCalls(wrapper).forEach { (start, open) ->
            val close = balancedEnd(file, open).takeIf { it > open } ?: return@forEach
            val arguments = callArguments(file, open, close).let { values ->
                if (values.lastOrNull()?.isBlank() == true) values.dropLast(1) else values
            }.map(::callArgument)
            val decl = wrapper.declaration
            val bound = arguments.map { CallArgument(it.label, argumentValue(it.text, start)) }
            val method = RouteUrlRules.bindMethod(decl.methodArg, decl.defaultMethod, decl.methodEnum, bound)
            val pathText = RouteUrlRules.findArgumentIndex(decl.pathArg, bound)?.let { arguments[it].text }
            val parts = pathText?.let { resolver.parts(it, start) }
            val composed = parts?.let { RouteUrlRules.compose(it, JoinMode.Declared(decl.pathAnchor)) }
                ?: ComposedRoute(template = null, dynamic = true, pathAnchor = decl.pathAnchor)
            if (isParameterSink(composed, parts.orEmpty(), start)) return@forEach
            if (composed.limitation != null) stats.ambiguousJoins++
            wrapper.calls++
            emit(start, method, composed, pathText, decl.service, fallbackAnchor = decl.pathAnchor)
        }
    }

    /** 래퍼 호출의 (호출식 시작, 인자 `(`) 목록이다. 선언 자신과 상위 타입 호출은 뺀다. */
    private fun wrapperCalls(wrapper: ResolvedWrapper): List<Pair<Int, Int>> {
        val decl = wrapper.declaration
        val name = if (decl.kind == "constructor") wrapper.ownerSimple else decl.name
        // 빈 이름·식별자가 아닌 이름은 호출 regex를 "모든 `(`"로 넓힌다 — 호출을 찾지 않고 미해석으로 남긴다.
        if (!IDENTIFIER.matches(name)) return emptyList()
        val importAliases = if (decl.kind == "constructor") listOfNotNull(file.visibleNameOf(decl.owner))
        else file.imports.filter { !wrapper.isMember && it.path == "${wrapper.ownerPackage}.${decl.name}" }.mapNotNull { it.alias }
        val aliases = (listOf(name) + importAliases).distinct()
        val calls = mutableListOf<Pair<Int, Int>>()
        aliases.forEach { alias ->
            Regex("(?<![\\w.])((?:[A-Za-z_]\\w*\\s*(?:\\?|!!)?\\s*\\.\\s*)*)${Regex.escape(alias)}\\s*(?:<[^()\\n]*>)?\\s*\\(")
                .findAll(file.masked).forEach { match ->
                    if (isDeclarationSite(match.range.first)) return@forEach
                    val qualifier = match.groupValues[1].replace(QUALIFIER_NOISE, "")
                    if (acceptsCall(wrapper, alias, qualifier, match.range.first, match.range.last)) calls += match.range.first to match.range.last
                }
        }
        return calls.distinct()
    }

    /**
     * 이름·한정자와 가시성으로 호출이 선언된 래퍼를 가리키는지 판정한다. 호출 위치에서 더 가까운 선언(지역 이름, 매개변수, 지역 함수,
     * 감싸는 타입의 멤버 함수와 속성, 중첩 타입)이 호출 이름이나 한정자의 첫 이름을 가리면 래퍼 호출이 아니다. 가림은 호출 위치에서 보이는
     * 선언만 센다 — 같은 함수의 다른 블록에서 묶은 이름은 그 블록 밖의 호출을 가리지 않는다. [open]은 인자 목록을 여는 `(`다.
     */
    private fun acceptsCall(wrapper: ResolvedWrapper, alias: String, qualifier: String, offset: Int, open: Int): Boolean {
        val decl = wrapper.declaration
        val owner = decl.owner
        return when {
            decl.kind == "constructor" -> constructorVisible(wrapper, alias, qualifier, offset, open)
            // 별칭 import로 찾은 이름은 그 import가 곧 가시성 근거다.
            !wrapper.isMember -> {
                val rank = if (alias != decl.name) InvokeCall.EXPLICIT else importRank("${wrapper.ownerPackage}.${decl.name}")
                (qualifier.isEmpty() && (alias != decl.name || topLevelVisible(wrapper)) && !calleeShadowed(alias, invokeCall(offset, open, rank))) ||
                    (qualifier == "${wrapper.ownerPackage}." && alias == decl.name && !headShadowed(qualifier, offset))
            }
            qualifier.isEmpty() || qualifier == "this." -> insideOwner(owner, offset) && (qualifier.isNotEmpty() || !file.isBoundAt(alias, offset))
            else -> {
                val receiver = qualifier.removeSuffix(".")
                val ownerType = owner.removeSuffix(".Companion")
                val named = receiver == wrapper.callQualifier && (file.visibleNameOf(ownerType) != null || insideOwner(owner, offset)) || receiver == ownerType
                named && !headShadowed(qualifier, offset, ownerType) || receiverTyped(receiver, wrapper, offset)
            }
        }
    }

    private fun constructorVisible(wrapper: ResolvedWrapper, alias: String, qualifier: String, offset: Int, open: Int): Boolean {
        val owner = wrapper.declaration.owner
        if (qualifier.isNotEmpty()) return "$qualifier${wrapper.ownerSimple}" == owner && alias == wrapper.ownerSimple && !headShadowed(qualifier, offset)
        // 감싸는 타입 안에서 이름만으로 보이는 중첩 타입은 import한 이름보다 가깝다.
        val rank = if (file.visibleNameOf(owner) == alias) importRank(owner) else InvokeCall.EXPLICIT
        if (calleeShadowed(alias, invokeCall(offset, open, rank)) || typeShadowed(alias, owner, offset)) return false
        return file.visibleNameOf(owner) == alias || insideOwner(owner.substringBeforeLast('.'), offset) ||
            insideOwner(owner, offset)
    }

    /**
     * 한정자 없는 호출 [call]의 이름 [name]을 더 가까운 선언이 가리는지 본다 — 지역 이름·매개변수(함수 타입 값의 호출), 앞서 선언한
     * 지역 함수, 감싸는 타입과 그 동반 객체의 멤버 함수와 속성(`class Holder(val call: (String) -> String)`의 `call(…)`은
     * `Function1.invoke`다)이다. 멤버는 import한 함수와 최상위 함수보다 먼저다. Java에서는 필드가 메서드 이름을 가리지 않는다.
     *
     * 값은 그 호출을 받는 `invoke`가 있을 때만 호출을 가린다([SourceScopes.mayBeInvoked]). `class Data(val call: String)`의 `call(…)`은
     * 속성이 아니라 같은 이름의 함수다. 부르지 못하는 가까운 값은 건너뛰고 더 먼 값을 본다 — `Int` 매개변수 `call` 뒤의 `String` 속성
     * `call`이 그 호출을 받을 수도 있다. 멤버는 호출 위치에서 인스턴스가 보이는 타입의 것만 센다
     * ([RouteSourceFile.instanceScopeTypes]) — `inner`가 아닌 중첩 타입 안에서는 바깥 클래스의 속성과 멤버 함수가 보이지 않는다.
     */
    private fun calleeShadowed(name: String, call: InvokeCall): Boolean {
        val offset = call.use
        if (file.isBoundAt(name, offset)) {
            // 타입을 적은 지역 이름·매개변수만 부를 수 없다고 증명한다. 람다 매개변수처럼 타입을 모르면 가린다고 본다.
            val declared = if (file.isJava) null else scopes.nearestType(file, name, offset) as? NearestType.Known
            val invocable = declared == null ||
                scopes.declarations.mayBeInvocable(file, declared.type, declared.offset, call, scopes.narrowings(file, call))
            if (invocable) return true
        }
        if (!file.isJava && scopes.enclosingMembers(file, name, offset).any { scopes.mayBeInvoked(file, it, call) }) return true
        val scopeTypes = (file.instanceScopeTypes(offset) + file.memberScopeTypes(offset).mapNotNull { file.companions[it.start] }).distinct()
        return file.functions.any { function ->
            if (function.name != name) return@any false
            // 식 몸체 함수의 끝은 다음 선언의 시작과 맞닿으므로, 감싸는 함수는 범위를 통째로 품는 것만 센다.
            val outer = file.functions.filter { it !== function && it.start < function.start && function.end <= it.end }.maxByOrNull { it.start }
            val type = file.memberScopeTypes(function.start).firstOrNull()
            when {
                outer != null && (type == null || type.start < outer.start) -> function.start < offset && file.inScope(function.start, offset)
                type != null -> type in scopeTypes
                else -> false
            }
        }
    }

    /**
     * 한정자의 첫 이름(`Api.`의 `Api`, `dev.example.`의 `dev`)을 [offset]에서 더 가까운 선언이 가리는지 본다 — 지역 이름·매개변수, 감싸는
     * 타입의 속성과 주 생성자 속성(`class Holder(val Api: Other)`의 `Api.create(…)`는 `Other.create`다), 그리고 [owner]를 주면 그 타입이
     * 아닌 같은 이름의 중첩·지역 타입이다.
     */
    private fun headShadowed(qualifier: String, offset: Int, owner: String? = null): Boolean {
        val head = IDENTIFIER.find(qualifier)?.value ?: return false
        return file.isBoundAt(head, offset) || scopes.declaredByEnclosingType(file, head, offset) || owner != null && typeShadowed(head, owner, offset)
    }

    /**
     * [offset]에서 이름 [name]이 [owner]가 아닌 더 가까운 타입을 가리키는지 본다 — 감싸는 타입의 중첩 타입이거나, 함수·블록 안에 쓴 지역
     * 타입이다. 지역 타입은 선언 뒤에서, 선언한 블록이 닫히기 전까지만 보인다.
     */
    private fun typeShadowed(name: String, owner: String, offset: Int): Boolean {
        val chain = file.memberScopeTypes(offset)
        return file.types.any { type ->
            if (type.name != name) return@any false
            // 지역 타입은 [typeFqn]이 실제 이름이 아니다. 래퍼와 같은 패키지에서는 그 값이 [owner]와 같아지므로 범위부터 본다.
            if (type !in file.addressableTypes) return@any type.start < offset && file.inScope(type.start, offset)
            if (typeFqn(file, type) == owner) return@any false
            val parent = file.enclosingTypes(type.start).lastOrNull()
            parent != null && parent in chain
        }
    }

    /**
     * [offset]에서 인자 목록 [open]으로 부르는 호출을 값의 `invoke`와 견줄 모양으로 읽는다. [rank]는 그 호출이 가리킬 래퍼가 보이는 자리의
     * 순위다([importRank]). 인자는 이름과 리터럴 타입만 읽는다. 끝 람다나 펼친 인자(`*values`)가 있으면 인자를 모른다고 둔다. 타입 인자의
     * 쉼표(`mapOf<String, Int>(…)`)는 인자를 가르지 않는다([kotlinArguments]).
     */
    private fun invokeCall(offset: Int, open: Int, rank: Int): InvokeCall {
        val close = balancedEnd(file, open).takeIf { it > open } ?: return InvokeCall(offset, rank, null)
        if (file.isJava || file.masked.getOrNull(skipSpaces(file.masked, close + 1)) == '{') return InvokeCall(offset, rank, null)
        val arguments = kotlinArguments(file, open, close).let { values -> if (values.lastOrNull()?.isBlank() == true) values.dropLast(1) else values }
        if (arguments.any { it.startsWith("*") }) return InvokeCall(offset, rank, null)
        return InvokeCall(offset, rank, arguments.map { text ->
            val label = NAMED_ARGUMENT.find(text)
            InvokeArgument(label?.groupValues?.get(1), kotlinLiteralTypeName(if (label == null) text else text.substring(label.range.last + 1).trim()))
        })
    }

    /**
     * 이 파일에서 선언 [fqn]이 단순 이름으로 보이는 자리의 순위다. Kotlin은 명시 import, 같은 패키지, `*` import 순으로 찾는다. 값의 확장
     * `invoke`는 이보다 먼저 보일 때만 그 이름의 함수 호출을 이긴다 — `import dev.example.net.call`로 가져온 래퍼는 import한 확장
     * `invoke`에 가려지지 않고, `import dev.example.net.*`로 가져온 래퍼는 가려진다.
     */
    private fun importRank(fqn: String): Int = when {
        file.imports.any { it.path == fqn } -> InvokeCall.EXPLICIT
        fqn.substringBeforeLast('.', "") == file.packageName -> InvokeCall.PACKAGE
        else -> InvokeCall.STAR
    }

    private fun topLevelVisible(wrapper: ResolvedWrapper): Boolean {
        val decl = wrapper.declaration
        // 별칭으로만 import한 이름은 원래 이름으로 보이지 않는다.
        return file.packageName == wrapper.ownerPackage || file.imports.any {
            (it.path == "${wrapper.ownerPackage}.${decl.name}" && it.alias == null) || it.path == "${wrapper.ownerPackage}.*"
        }
    }

    /** 호출이 [owner] 타입 몸체(중첩·동반 객체 포함) 안에 있는지 본다. 같은 이름의 지역 타입은 [owner]가 아니다. */
    private fun insideOwner(owner: String, offset: Int): Boolean {
        val base = owner.removeSuffix(".Companion")
        return file.enclosingTypes(offset).any { it in file.addressableTypes && (typeFqn(file, it) == base || typeFqn(file, it) == owner) }
    }

    /**
     * 수신자 이름 [receiver]를 [offset]에서 묶은 가장 가까운 선언(지역 선언, 매개변수, 감싸는 타입의 속성·주 생성자 매개변수, 최상위
     * 속성)의 타입이 래퍼의 소유 타입인지 본다. 같은 파일의 다른 함수가 같은 이름을 소유 타입으로 선언한 것은 근거가 아니다. 타입 이름은
     * 선언 위치에서 푼다 — 거기서 같은 이름의 중첩 타입이 더 가까우면(`Nested` 안의 `class Api`) 소유 타입이 아니다.
     */
    private fun receiverTyped(receiver: String, wrapper: ResolvedWrapper, offset: Int): Boolean {
        if (!IDENTIFIER.matches(receiver)) return false
        val owner = wrapper.declaration.owner
        val declared = scopes.nearestType(file, receiver, offset) as? NearestType.Known ?: return false
        return declared.name == owner || declared.name == file.visibleNameOf(owner) && !typeShadowed(declared.name, owner, declared.offset)
    }

    /** `fun name(`·`class Name(`·`@Name(`·상위 타입 목록(`: Name(`)은 호출이 아니다. */
    private fun isDeclarationSite(start: Int): Boolean {
        val before = file.masked.substring((start - 96).coerceAtLeast(0), start)
        return DECLARATION_PREFIX.containsMatchIn(before)
    }

    private data class RawArgument(val label: String?, val text: String)

    private fun callArgument(text: String): RawArgument {
        if (file.isJava) return RawArgument(null, text)
        val match = NAMED_ARGUMENT.find(text) ?: return RawArgument(null, text)
        return RawArgument(match.groupValues[1], text.substring(match.range.last + 1).trim())
    }

    /** 동사 인자 값의 모양을 읽는다 — 리터럴·상수, `Enum.CASE`, `Enum.CASE.name`, import한 enum 상수. */
    private fun argumentValue(text: String, offset: Int): ArgumentValue {
        val trimmed = text.trim()
        resolver.literalValue(trimmed, offset)?.let { return ArgumentValue.Literal(it) }
        ENUM_NAME.matchEntire(trimmed)?.let { return ArgumentValue.Literal(it.groupValues[1]) }
        ENUM_CASE.matchEntire(trimmed)?.let { return ArgumentValue.EnumCase(it.groupValues[1]) }
        if (IDENTIFIER.matches(trimmed) && file.imports.any { it.path.endsWith(".$trimmed") && it.path.split('.').dropLast(1).lastOrNull()?.firstOrNull()?.isUpperCase() == true }) {
            return ArgumentValue.EnumCase(trimmed)
        }
        return ArgumentValue.Opaque
    }

    // ---- java.net.URL ----

    /** [scanUri]가 읽은 `toURL()` 호출의 끝 위치다. [countUnmodeledToUrl]이 다시 세지 않는다. */
    private val modeledToUrls = HashSet<Int>()

    private fun seesJavaNet(type: String): Boolean =
        file.imports.any { it.path == "java.net.$type" || it.path == "java.net.*" } || Regex("\\bjava\\.net\\.$type\\b").containsMatchIn(file.masked)

    private fun scanUrl(match: MatchResult) {
        if (isDeclarationSite(match.range.first)) return
        val open = match.range.last
        val close = balancedEnd(file, open).takeIf { it > open } ?: return
        scanUrlValue(match.range.first, callArguments(file, open, close), close)
    }

    /** `URI(x).toURL()`·`URI.create(x).toURL()`은 `URL(x)`과 같은 URL 값이다. `URL(…)` 생성자의 권장 대체다. */
    private fun scanUri(match: MatchResult) {
        if (isDeclarationSite(match.range.first)) return
        val open = match.range.last
        val close = balancedEnd(file, open).takeIf { it > open } ?: return
        val converted = TO_URL_CALL.matchAt(file.masked, close + 1) ?: return
        modeledToUrls += converted.range.last
        scanUrlValue(match.range.first, callArguments(file, open, close), converted.range.last)
    }

    /** 원천을 따라가지 않는 `uri.toURL()`로 보낸 요청을 센다. `file.toURI().toURL()`은 HTTP 요청이 아니다. */
    private fun countUnmodeledToUrl(match: MatchResult) {
        if (match.range.last in modeledToUrls) return
        if (FILE_URI.containsMatchIn(file.masked.substring((match.range.first - 64).coerceAtLeast(0), match.range.first + 1))) return
        countUnmodeled(match.range.first, match.range.last)
    }

    /** 사실로 풀지 못한 URL 요청의 위치다. 요청 하나를 여러 경로로 보아도 한 번만 센다(`route-call-coverage:`). */
    private val unmodeledRequests = HashSet<Int>()

    /** 경로를 풀지 않는 URL 값 `[start, close]`로 보낸 요청을 모두 센다. */
    private fun countUnmodeled(start: Int, close: Int) {
        urlRequests(start, close).mapTo(unmodeledRequests) { it.actionOffset }
        unmodeledRequests += unfollowedRequests(start, close)
    }

    /** [start]의 URL 값 식([close]에서 끝난다)이 요청으로 이어지면 사실로 낸다. 생성자 인자가 하나가 아니면 경로를 풀지 않고 센다. */
    private fun scanUrlValue(start: Int, arguments: List<String>, close: Int) {
        if (arguments.all { it.isBlank() }) return
        if (arguments.size != 1) return countUnmodeled(start, close)
        val parts = resolver.parts(arguments.single(), start)
        // `file:`·`jar:`처럼 HTTP가 아님을 증명한 scheme은 서버 호출이 아니다. scheme을 모르면 요청으로 본다.
        if (provesOtherScheme(parts)) return
        unmodeledRequests += unfollowedRequests(start, close)
        val composed = RouteUrlRules.compose(parts, JoinMode.Concat(null))
        val requests = urlRequests(start, close)
        // URL을 여는 요청도, 다른 호출로 넘기는 흐름도 없으면 검증·파싱용 URL이다 — 호출이 아니다.
        if (requests.isEmpty() && !urlPassedOn(start, close)) return
        // 매개변수에서 온 경로는 요청을 다른 함수에서 열어도 싱크다 — 요청 확인보다 먼저 센다.
        if (isParameterSink(composed, parts, start) || requests.isEmpty()) return
        if (composed.limitation != null) stats.ambiguousJoins++
        // 사실의 위치는 URL을 만든 곳이므로 같은 동사의 요청 여럿은 사실 하나다.
        requests.map(::requestMethod).distinct().forEach { method ->
            emit(start, method, composed, arguments.single(), service = null, fallbackAnchor = "base")
        }
    }

    /** 앞쪽 리터럴이 `http`·`https`가 아닌 scheme을 증명하는지 본다. scheme이 보간이면 모른다. */
    private fun provesOtherScheme(parts: List<UrlPart>): Boolean {
        val literal = parts.takeWhile { it is UrlPart.Literal }.joinToString("") { (it as UrlPart.Literal).text }.trimStart()
        val scheme = URL_SCHEME.find(literal)?.groupValues?.get(1)?.lowercase() ?: return false
        return scheme != "http" && scheme != "https"
    }

    /**
     * URL 값이 보낸 요청 하나다.
     *
     * @property action [REQUEST_ACTION]의 동작 이름이고 [actionOffset]은 그 위치다
     * @property expression 요청 식(`URL(…)` 또는 URL 변수)의 시작이다
     */
    private class UrlRequest(val action: String, val actionOffset: Int, val expression: Int)

    /** 요청의 동사다. 증명하지 못하면 [METHOD_DYNAMIC]이다. */
    private fun requestMethod(request: UrlRequest): String =
        if (request.action != "openConnection") "GET" else connectionMethod(request.expression, request.actionOffset) ?: METHOD_DYNAMIC

    /**
     * URL 값 `[start, close]`가 보낸 요청들이다. 식에 곧바로 이어진 요청이거나, 값을 담은 지역 변수가 다시 대입되기 전까지 같은 함수에서
     * 보낸 모든 요청이다.
     */
    private fun urlRequests(start: Int, close: Int): List<UrlRequest> {
        REQUEST_CHAIN.find(file.masked.substring(close + 1).take(128))?.let { chained ->
            return listOf(UrlRequest(chained.groupValues[1], close + 1 + chained.groups[1]!!.range.first, start))
        }
        val holder = assignedHolder(start) ?: return emptyList()
        val function = file.enclosingFunction(start) ?: return emptyList()
        if (holder.site == null || holder.site < function.start) return emptyList()
        val end = bindingEnd(holder, close + 1, function.end.coerceAtMost(file.masked.length))
        return namedRequests.within(holder.name, close + 1, end).filter { file.localSite(holder.name, it.start) == holder.site }
            .map { UrlRequest(it.action, it.actionOffset, it.start) }
    }

    /**
     * 요청임은 보이지만 [urlRequests]가 따라가지 않는 요청의 위치들이다 — 범위 함수 블록 안의 요청(`url.run { openStream() }`), 필드에 담은
     * URL의 요청, 조건식으로 고른 URL을 담은 변수의 요청이다. 어느 요청이 어느 값의 것인지 증명하지 않으므로 사실로 내지 않고 센다.
     */
    private fun unfollowedRequests(start: Int, close: Int): Set<Int> {
        val masked = file.masked
        val found = HashSet<Int>()
        scopedRequests(close + 1, found)
        if (WITH_OPEN.containsMatchIn(masked.substring((start - 32).coerceAtLeast(0), start))) withRequests(close + 1, found)
        val direct = assignedHolder(start)
        val holder = direct ?: conditionalHolder(start, close) ?: return found
        val function = file.enclosingFunction(start)
        val followed = direct != null && function != null && holder.site != null && holder.site >= function.start
        val (from, end) = if (holder.site != null && function != null) close + 1 to function.end.coerceAtMost(masked.length) else 0 to masked.length
        // 동반 객체의 속성은 바깥 타입에서도 이름만으로 보인다.
        val owner = file.enclosingTypes(start).dropLastWhile { it.companion }.lastOrNull()
        // 지역 변수는 같은 선언을, 필드는 그것을 선언한 타입 안의 가리지 않은 이름이나 `this.`·타입 이름으로 한정한 이름을 가리켜야 한다.
        fun refers(use: Int): Boolean {
            val qualifier = QUALIFIER_BEFORE.find(masked.substring((use - 64).coerceAtLeast(0), use))?.groupValues?.get(1)
            val site = file.localSite(holder.name, use)
            return when {
                qualifier != null -> (holder.site == null || function == null) && (qualifier == "this" || qualifier.first().isUpperCase())
                site != null -> site == holder.site
                else -> (holder.site == null || function == null) && (owner == null || owner in file.enclosingTypes(use))
            }
        }
        if (!followed) namedRequests.within(holder.name, from, end).filter { refers(it.start) }.mapTo(found) { it.actionOffset }
        namedScopes.within(holder.name, from, end).filter { refers(it.start) }.forEach {
            if (it.action == "with") withRequests(it.actionOffset, found) else scopedRequests(it.actionOffset, found)
        }
        return found
    }

    /**
     * 이름 하나에 대한 동작이다.
     *
     * @property start 이름의 위치다
     * @property action 요청 동작이나 범위 함수의 이름이다. 대입이면 빈 문자열이다
     * @property actionOffset 요청 동작의 위치, 또는 범위 함수를 읽기 시작할 이름 다음 위치다
     */
    private class NamedUse(val start: Int, val action: String, val actionOffset: Int, val viaThis: Boolean = false)

    // 이름마다 파일을 다시 훑으면 URL 상수가 많은 파일에서 시간이 제곱으로 는다. 파일에서 한 번만 모은다.
    private val namedRequests: Map<String, List<NamedUse>> by lazy {
        NAMED_REQUEST.findAll(file.masked).groupBy({ it.groupValues[1] }) { NamedUse(it.range.first, it.groupValues[2], it.groups[2]!!.range.first) }
    }
    private val namedScopes: Map<String, List<NamedUse>> by lazy {
        (NAMED_SCOPE.findAll(file.masked).map { it.groups[1]!! to it.groupValues[2] } + WITH_NAME.findAll(file.masked).map { it.groups[1]!! to "with" })
            .groupBy({ (name) -> name.value }) { (name, scope) -> NamedUse(name.range.first, scope, name.range.last + 1) }
            .mapValues { (_, uses) -> uses.sortedBy { it.start } }
    }

    /** `null`이 아닌 값을 넣는 대입들이다. 새 선언(`val url =`)과 명명 인자는 뺀다. */
    private val namedAssignments: Map<String, List<NamedUse>> by lazy {
        NAMED_ASSIGNMENT.findAll(file.masked).filter { match ->
            val before = previousCode(match.range.first)
            before < 0 || file.masked[before] !in "(," && ('\n' in file.masked.substring(before, match.range.first) ||
                !Character.isJavaIdentifierPart(file.masked[before]) && file.masked[before] !in ">]" ||
                CONTROL_WORD.containsMatchIn(file.masked.substring((before - 5).coerceAtLeast(0), before + 1)))
        }.groupBy({ it.groupValues[2] }) { NamedUse(it.range.first, "", it.range.last + 1, viaThis = it.groups[1] != null) }
    }

    /** `[from, end)`에서 시작하는 [name]의 사용이다. */
    private fun Map<String, List<NamedUse>>.within(name: String, from: Int, end: Int): List<NamedUse> {
        val uses = this[name] ?: return emptyList()
        fun firstAtLeast(offset: Int): Int = uses.binarySearch { if (it.start < offset) -1 else 1 }.let { -it - 1 }
        return uses.subList(firstAtLeast(from), firstAtLeast(end).coerceAtLeast(firstAtLeast(from)))
    }

    /** [from]에 이어진 범위 함수 사슬의 블록들과 그 뒤의 요청을 [found]에 모은다. `apply`·`also`의 값은 URL 자신이다. */
    private fun scopedRequests(from: Int, found: MutableSet<Int>) {
        var position = from
        while (true) {
            val scope = URL_SCOPE.matchAt(file.masked, position) ?: return
            val end = blockRequests(scope.range.last, receiver = scope.groupValues[1] in setOf("run", "apply"), found) ?: return
            if (scope.groupValues[1] !in setOf("apply", "also")) return
            position = end + 1
            REQUEST_CHAIN.find(file.masked.substring(position).take(128))?.let { found += position + it.groups[1]!!.range.first }
        }
    }

    /** `with(url)`의 닫는 괄호 [from]에 이어진 블록의 요청을 [found]에 모은다. */
    private fun withRequests(from: Int, found: MutableSet<Int>) {
        WITH_BLOCK.matchAt(file.masked, from)?.let { blockRequests(it.range.last, receiver = true, found) }
    }

    /** 범위 함수 블록 [brace] 안에서 URL 수신 객체나 람다 매개변수로 보낸 요청을 [found]에 모으고 블록을 닫는 위치를 돌려준다. */
    private fun blockRequests(brace: Int, receiver: Boolean, found: MutableSet<Int>): Int? {
        val end = file.braceEnd(brace).takeIf { it > brace } ?: return null
        if (receiver) RECEIVER_REQUEST.findAll(file.masked.substring(brace, end)).mapTo(found) { brace + it.groups[1]!!.range.first }
        else namedRequests.within(BLOCK_PARAMETER.matchAt(file.masked, brace + 1)?.groupValues?.get(1) ?: "it", brace, end).mapTo(found) { it.actionOffset }
        return end
    }

    /** URL 식이 곧바로 호출 인자이거나, 담은 변수가 같은 함수의 다른 호출 인자로 넘어가는지 본다. */
    private fun urlPassedOn(start: Int, close: Int): Boolean {
        val before = file.masked.substring(0, start).trimEnd()
        val after = file.masked.substring(close + 1).trimStart()
        // `f(URL(x))`처럼 URL 값 자체가 인자일 때만이다 — `require(URL(x).protocol == …)`는 넘기지 않는다.
        if ((before.endsWith('(') || before.endsWith(',')) && (after.startsWith(',') || after.startsWith(')'))) return true
        val name = assignedHolder(start)?.name ?: return false
        val end = file.enclosingFunction(start)?.end ?: return false
        return Regex("[(,]\\s*${Regex.escape(name)}\\s*[,)]").containsMatchIn(file.masked.substring(close, end.coerceAtMost(file.masked.length)))
    }

    /** 값을 담은 이름과 그 이름을 묶은 자리다. [site]가 null이면 지역 변수가 아니다(필드, 또는 선언을 보지 못한 이름). */
    private class Holder(val name: String, val site: Int?)

    /**
     * [offset]의 식을 대입받는 이름이다(`val url =`, `URL url =`, `url =`, `this.url =`). 줄바꿈 뒤로 이어진 대입도 따라간다. 명명 인자
     * (`open(url = URL(…))`)는 대입이 아니다.
     */
    private fun assignedHolder(offset: Int): Holder? {
        val start = statementStart(offset)
        val match = ASSIGNED_NAME.find(file.masked.substring(start, offset)) ?: return null
        val name = match.groups[2]!!
        val before = previousCode(start + match.range.first)
        if (before >= 0 && file.masked[before] in "(,") return null
        return Holder(name.value, if (match.groups[1] != null) null else file.localSite(name.value, offset))
    }

    /** `val url = if (…) URL(…) else URL(…)`처럼 조건식의 갈래로 [start]의 값을 담는 이름이다. 값이 인자나 수신 객체면 담는 것이 아니다. */
    private fun conditionalHolder(start: Int, close: Int): Holder? {
        val statement = statementStart(start)
        val match = CONNECTION_NAME.find(file.masked.substring(statement, start)) ?: return null
        val between = file.masked.substring(statement + match.range.last + 1, start)
        val reference = file.masked.startsWith("::", start)
        if (!reference && between.count { it == '(' } != between.count { it == ')' }) return null
        val next = file.masked.getOrNull(file.masked.indexOfFirstNonWhitespace(close + 1))
        if (next == '.' || next == '?' && file.masked.getOrNull(file.masked.indexOfFirstNonWhitespace(close + 1) + 1) == '.') return null
        val name = match.groupValues[2]
        return Holder(name, if (match.value.trimStart().startsWith("this")) null else file.localSite(name, start))
    }

    /** [offset]에 쓴 [holder]의 이름이 같은 변수인지 본다. `this.`로 한정한 이름은 필드다. */
    private fun refersTo(holder: Holder, offset: Int, viaThis: Boolean): Boolean =
        if (viaThis) holder.site == null else file.localSite(holder.name, offset) == holder.site

    /** [from] 뒤에서 [holder]에 `null`이 아닌 값을 다시 대입하는 자리들이다. */
    private fun reassignments(holder: Holder, from: Int, end: Int): Sequence<Int> =
        namedAssignments.within(holder.name, from, end).asSequence().filter { refersTo(holder, it.start, it.viaThis) }.map { it.start }

    /**
     * [from]에서 담은 값이 반드시 바뀌는 첫 대입의 위치다. 없으면 [end]다. 조건부 대입(`if (x) url = …`)이나 다른 블록의 대입 뒤에는 앞의
     * 값이 남아 있을 수 있으므로 끊지 않는다.
     */
    private fun bindingEnd(holder: Holder, from: Int, end: Int): Int = reassignments(holder, from, end).firstOrNull { replaces(from, it) } ?: end

    /** [from]과 같은 블록에서 조건 없이 이어지는 문장이 [offset]에서 시작하는지 본다. */
    private fun replaces(from: Int, offset: Int): Boolean {
        var depth = 0
        for (index in from until offset) when (file.masked[index]) {
            '{' -> depth++
            '}' -> if (--depth < 0) return false
        }
        if (depth != 0) return false
        val before = previousCode(offset)
        return when {
            before < 0 || file.masked[before] in ";{}" -> true
            '\n' !in file.masked.substring(before, offset) -> false
            file.masked[before] == ')' -> !openingParenthesis(before).let { CONTROL_HEAD.containsMatchIn(file.masked.substring((it - 16).coerceAtLeast(0), it)) }
            else -> !file.masked.substring((before - 5).coerceAtLeast(0), before + 1).let { CONTROL_WORD.containsMatchIn(it) || it.endsWith("->") }
        }
    }

    /** 닫는 괄호 [close]와 짝인 여는 괄호의 위치다. 짝이 없으면 0이다. */
    private fun openingParenthesis(close: Int): Int {
        var depth = 0
        for (index in close downTo 0) when (file.masked[index]) {
            ')' -> depth++
            '(' -> if (--depth == 0) return index
        }
        return 0
    }

    /** [offset] 앞에서 공백이 아닌 마지막 글자의 위치다. 없으면 -1이다. */
    private fun previousCode(offset: Int): Int {
        var index = offset - 1
        while (index >= 0 && file.masked[index].isWhitespace()) index--
        return index
    }

    /**
     * [offset]을 담은 문장이 시작하는 위치다. 앞 줄이 대입 `=`로 끝나면(`val url =` 줄바꿈 뒤 식) 그 줄부터다.
     */
    private fun statementStart(offset: Int): Int {
        var lineStart = file.masked.lastIndexOf('\n', offset - 1) + 1
        while (lineStart > 0) {
            val previous = file.masked.substring(0, lineStart).trimEnd()
            if (!previous.endsWith('=') || previous.length >= 2 && previous[previous.length - 2] in "=!<>") break
            lineStart = file.masked.lastIndexOf('\n', previous.length - 1) + 1
        }
        return lineStart
    }

    /**
     * 연결 객체의 `requestMethod`/`setRequestMethod`와 `doOutput`으로 동사를 정한다. 다른 객체의 대입은
     * 무시하고, 이 연결의 대입이 하나라도 조건부이거나 값이 서로 다르면 증명하지 못한 것(null)이다.
     * 이 연결의 대입이 없으면 라이브러리 기본값(GET, `doOutput`이면 POST)이다. 기본값은 연결의 쓰임을 모두 본 때만 낸다 — 필드·반환값·
     * 인자로 나간 연결은 다른 곳에서 동사가 바뀔 수 있다([UrlConnectionUses]).
     *
     * @param expression 연결을 여는 식(`URL(…)` 또는 URL 변수)의 시작이다
     */
    private fun connectionMethod(expression: Int, actionOffset: Int): String? {
        val statement = expressionStatement(expression)
        val assigned = CONNECTION_NAME.find(file.masked.substring(statement, expression))
        val holder = assigned?.let {
            val name = it.groupValues[2]
            // `this.c`와 지역 변수 `c`는 이름이 같아도 다른 연결이다.
            Holder(name, if (it.value.trimStart().startsWith("this")) null else file.localSite(name, actionOffset))
        }
        val function = file.enclosingFunction(actionOffset)
        val functionEnd = (function?.end ?: file.masked.length).coerceAtMost(file.masked.length)
        val end = holder?.let { bindingEnd(it, file.statementEnd(actionOffset), functionEnd) } ?: functionEnd
        val local = holder?.takeIf { it.site != null && function != null && it.site >= function.start }?.name
        val region = file.masked.substring(0, end)
        fun ours(match: MatchResult) = belongsToConnection(match.range.first, holder)
        fun proven(match: MatchResult) = unconditional(statement, actionOffset, match.range.first, holder)
        val assignments = METHOD_ASSIGNMENT.findAll(region, actionOffset).filter(::ours).toList()
        if (assignments.isEmpty()) {
            if (!connectionUses.complete(statement, actionOffset, local, end)) return null
            val outputs = DO_OUTPUT.findAll(region, actionOffset).filter(::ours).toList()
            // 값을 읽지 못한 `doOutput = body != null`도 대입이다. 빼면 본문을 보내는 요청을 `GET`으로 확정한다.
            val values = outputs.mapTo(mutableSetOf()) { assignedText(it).trim() }
            return when {
                values.all { it == "false" } -> "GET"
                values == setOf("true") && outputs.all(::proven) -> "POST"
                else -> null
            }
        }
        // 조건부로 연결이 바뀐 뒤의 대입만 있으면 이 연결의 동사인지 모른다.
        val replaced = holder?.let { reassignments(it, file.statementEnd(actionOffset), end).firstOrNull() }
        if (replaced != null && assignments.first().range.first > replaced) return null
        val values = assignments.map { resolver.literalValue(assignedText(it).trim(), it.range.last + 1) }
        val verb = values.distinct().singleOrNull()?.takeIf { it in RouteUrlRules.VERBS } ?: return null
        return verb.takeIf { assignments.all(::proven) }
    }

    /** 속성 대입(`requestMethod = …`)의 우변이나 setter 호출(`setRequestMethod(…)`)의 인자 원문이다. */
    private fun assignedText(assignment: MatchResult): String {
        val start = assignment.range.last + 1
        val end = if (assignment.value.endsWith("(")) balancedEnd(file, assignment.range.last) else file.statementEnd(start)
        return file.code.substring(start, end.coerceAtLeast(start))
    }

    /** [expression]을 담은 문장의 시작이다. 한 줄에 여러 문장을 쓴 블록(`fun f() { val c = …; … }`)은 `{`·`;`·`->`에서 끊는다. */
    private fun expressionStatement(expression: Int): Int {
        val lineStart = statementStart(expression)
        var depth = 0
        for (index in expression - 1 downTo lineStart) {
            when (file.masked[index]) {
                ')', ']', '}' -> depth++
                '(', '[' -> if (depth > 0) depth--
                '{' -> if (depth > 0) depth-- else return index + 1
                ';' -> if (depth == 0) return index + 1
                '>' -> if (depth == 0 && index > lineStart && file.masked[index - 1] == '-') return index + 1
            }
        }
        return lineStart
    }

    /** 대입의 수신자가 다른 이름의 객체거나(`other.requestMethod`) 이름만 같은 필드·지역 변수면 이 연결의 대입이 아니다. */
    private fun belongsToConnection(offset: Int, connection: Holder?): Boolean {
        val from = (offset - 128).coerceAtLeast(0)
        val receiver = RECEIVER_BEFORE.find(file.masked.substring(from, offset))?.groups ?: return true
        val name = receiver[2]!!
        if (name.value == "it" || name.value == "this") return true
        return name.value == connection?.name && refersTo(connection, from + name.range.first, viaThis = receiver[1] != null)
    }

    /**
     * 대입이 연결 문장과 같은 블록에 있거나, 연결에 곧바로 이어진 범위 함수 블록 안에 있는지 본다.
     *
     * 범위 함수는 연결 문장에 사슬로 붙은 것(`….openConnection().apply {`)이나 연결 변수에 대한 독립 문장
     * (`c.apply {`·`with(c) {`)만 인정한다. 같은 줄의 조건(`if (x) c.requestMethod = …`)이나 연결을
     * 감싸지 않는 중첩 `if`/`when` 블록은 조건부다.
     */
    private fun unconditional(statement: Int, actionOffset: Int, offset: Int, connection: Holder?): Boolean {
        val opens = ArrayDeque<Int>()
        for (index in statement until offset) {
            when (file.masked[index]) {
                '{' -> opens.addLast(index)
                '}' -> if (opens.removeLastOrNull() == null) return false
            }
        }
        val localStart = maxOf(file.masked.lastIndexOf('\n', offset - 1), file.masked.lastIndexOf(';', offset - 1), opens.lastOrNull() ?: -1) + 1
        val local = file.masked.substring(localStart, offset).replace(QUALIFIER_NOISE, "")
        val ownReceiver = connection != null && (local == "${connection.name}." || local == "this.${connection.name}.")
        return when (opens.size) {
            0 -> ownReceiver
            1 -> (ownReceiver || local in SCOPE_RECEIVERS) && scopedOnConnection(statement, actionOffset, opens.single(), connection)
            else -> false
        }
    }

    /** [brace] 블록이 연결에 대한 범위 함수 블록인지 본다. */
    private fun scopedOnConnection(statement: Int, actionOffset: Int, brace: Int, connection: Holder?): Boolean {
        if (brace > actionOffset && CHAINED_SCOPE.matches(file.masked.substring(actionOffset, brace))) return true
        if (connection == null) return false
        val header = file.masked.substring(statement, brace)
        val segment = header.substring(maxOf(header.lastIndexOf('\n'), header.lastIndexOf(';')) + 1)
        val name = Regex.escape(connection.name)
        val scope = Regex("^\\s*(?:(this\\s*\\.\\s*)?$name\\s*(?:\\?|!!)?\\s*\\.\\s*(?:apply|run|also|use|let)|with\\s*\\(\\s*(this\\s*\\.\\s*)?$name\\s*\\))\\s*$")
            .matchEntire(segment) ?: return false
        return refersTo(connection, brace, viaThis = scope.groups[1] != null || scope.groups[2] != null)
    }

    // ---- Retrofit ----

    private fun scanRetrofit(match: MatchResult) {
        val verbName = match.groupValues[2]
        val afterName = match.range.last + 1
        val openIndex = file.masked.substring(afterName).indexOfFirst { !it.isWhitespace() }.let { if (it < 0) -1 else afterName + it }
        val hasArgs = openIndex >= 0 && file.masked[openIndex] == '('
        val close = if (hasArgs) balancedEnd(file, openIndex) else -1
        // Java 어노테이션도 `name = value` 명명 요소를 쓴다 — 메서드 호출과 달리 Java에서도 이름을 읽는다.
        val arguments = if (hasArgs && close > openIndex) callArguments(file, openIndex, close).map(::annotationArgument) else emptyList()
        val method = retrofitMethod(verbName, arguments, match.range.first)
        val pathText = if (verbName == "HTTP") arguments.firstOrNull { it.label == "path" }?.text ?: arguments.getOrNull(1)?.takeIf { it.label == null }?.text
        else arguments.firstOrNull { it.label == "value" }?.text ?: arguments.firstOrNull { it.label == null }?.text
        val signature = retrofitSignature(if (close > 0) close + 1 else afterName) ?: return
        val types = file.enclosingTypes(match.range.first)
        val qualifiedName = (listOf(file.packageName).filter { it.isNotEmpty() } + types.map { it.name } + signature.name).joinToString(".")
        val service = types.lastOrNull()?.let { typeFqn(file, it) }
        val bindings = service?.let(retrofitBases::bindings).orEmpty()
        val routes = if (signature.usesUrl || pathText == null) listOf(ComposedRoute(template = null, dynamic = true) to null)
        else retrofitVariants(pathText, match.range.first, signature.encodedPathNames, service, bindings)
        recordRewrites(bindings, method, pathText.takeUnless { signature.usesUrl }, match.range.first, signature.encodedPathNames, service)
        routes.forEach { (composed, baseRef) ->
            emit(
                match.range.first, method, composed, pathText.takeUnless { signature.usesUrl }, service = null, fallbackAnchor = "base",
                symbolName = qualifiedName, baseRef = baseRef,
            )
            // 감싸는 타입이 없으면(최상위 함수) Retrofit 서비스 메서드가 아니라 JVM 신원을 찾지 않는다.
            if (types.isNotEmpty()) {
                val owner = (listOf(file.packageName.replace('.', '/')).filter { it.isNotEmpty() } + types.joinToString("$") { it.name }).joinToString("/")
                retrofitDeclarations[facts.last()] = RetrofitDeclaration(owner, signature.name, verbName, signature.parameterCount)
            }
        }
    }

    /**
     * 서비스 [service]를 만든 결합마다 경로를 base와 결합한 (템플릿, baseRef) 목록이다.
     *
     * 전체 URL·network-path 어노테이션과 뿌리부터 모르는 경로는 base와 무관해 하나만 낸다. 결합을 찾지 못하면 base 앵커 하나다.
     * 리터럴 base면 `/x`는 그 host의 root 그대로, 상대 경로는 base 경로 뒤에 RFC 3986으로 붙인 root 템플릿이다. 같은 결과를 내는
     * 결합은 하나로 합치고, 인스턴스가 여럿이면 `baseRef`를 싣지 않는다(authority가 귀속을 맡는다). base를 모르는 결합은
     * 인스턴스(`baseRef`)마다 하나씩 낸다 — 서로 다른 인스턴스는 서로 다른 link로 귀속될 수 있기 때문이다.
     */
    private fun retrofitVariants(
        pathText: String,
        offset: Int,
        encodedNames: Set<String>,
        service: String?,
        bindings: List<RetrofitBinding>,
    ): List<Pair<ComposedRoute, String?>> {
        val relative = retrofitRoute(pathText, offset, encodedNames)
        // 전체 URL·network-path(`//host`)는 base를 쓰지 않는다 — host가 보간이라 authority가 없어도 base host를 붙이지 않는다.
        // URL을 바꾸는 client가 요청을 보낼 수 있으면 어노테이션의 host도 믿지 않는다.
        if (isAbsolute(pathText, offset)) {
            return listOf((if (retrofitBases.absoluteHostUntrusted(service)) relative.copy(authority = null) else relative) to null)
        }
        if (relative.pathAnchor == null) return listOf(relative to null)
        if (bindings.isEmpty()) {
            service?.let(stats.unresolvedRetrofitServices::add)
            return listOf(relative to null)
        }
        val known = bindings.filter { it.base != null }.groupBy { binding ->
            val base = binding.base!!
            if (relative.pathAnchor == "root") relative.copy(authority = base.authority)
            else retrofitRoute(pathText, offset, encodedNames, base.path).copy(authority = base.authority)
        }.map { (composed, group) -> composed to group.map { it.baseRef }.distinct().singleOrNull() }
        val unknown = bindings.filter { it.base == null }.map { it.baseRef }.distinct().map { relative to it }
        if (unknown.isNotEmpty()) service?.let(stats.unresolvedRetrofitServices::add)
        return (known + unknown).sortedWith(compareBy({ it.first.authority.orEmpty() }, { it.second.orEmpty() }, { it.first.template ?: it.first.channelPrefix.orEmpty() }))
    }

    /** 어노테이션 경로가 전체 URL·network-path(`//host`)인지 본다. */
    private fun isAbsolute(pathText: String, offset: Int): Boolean {
        val head = resolver.parts(pathText, offset).takeWhile { it is UrlPart.Literal }.joinToString("") { (it as UrlPart.Literal).text }
        return head.startsWith("//") || ABSOLUTE_URL.containsMatchIn(head)
    }

    /**
     * URL을 바꾸는 client를 쓰는 결합마다 이 메서드의 숨은 요청(경로 상한과 method)을 인스턴스 요약에 더한다. 경로를 보존하는
     * 재작성이면 base를 알던 결합은 base와 결합한 root 템플릿, 모르던 결합은 상대 경로 접미사다. `@Url`·dynamic 경로는 상한을
     * 증명하지 못한다.
     */
    private fun recordRewrites(bindings: List<RetrofitBinding>, method: String, pathText: String?, offset: Int, encodedNames: Set<String>, service: String?) {
        bindings.forEach { binding ->
            val rewrite = binding.rewrite ?: return@forEach
            val instance = stats.rewrittenInstances.getOrPut(binding.baseRef.orEmpty()) { RewrittenRetrofitInstance() }
            service?.let(instance.services::add)
            instance.rewrites = maxOf(instance.rewrites, rewrite.rewrites)
            if (!rewrite.methodPreserved || method == METHOD_DYNAMIC) instance.methodsProvable = false else instance.methods += method
            val element = if (rewrite.pathPreserved && pathText != null) hiddenPath(pathText, offset, encodedNames, rewrite.withheldBase) else null
            when {
                element == null -> instance.pathsProvable = false
                element.second -> instance.templates += element.first
                else -> instance.suffixes += element.first
            }
        }
    }

    /** 경로를 보존하는 재작성 뒤의 요청 경로 (템플릿, root 여부)다. 증명하지 못하면 null이다. */
    private fun hiddenPath(pathText: String, offset: Int, encodedNames: Set<String>, base: RetrofitBaseUrl?): Pair<String, Boolean>? {
        val relative = retrofitRoute(pathText, offset, encodedNames)
        if (relative.dynamic || relative.template == null) return null
        if (isAbsolute(pathText, offset) || relative.pathAnchor == "root") return relative.template to true
        if (base != null) {
            val composed = retrofitRoute(pathText, offset, encodedNames, base.path)
            return composed.template?.takeUnless { composed.dynamic }?.let { it to true }
        }
        return relative.template.takeIf { it != "/" }?.let { it to false }
    }

    /** 어노테이션 인자 하나다. Java·Kotlin 모두 `name = value`면 명명 요소다. */
    private fun annotationArgument(text: String): RawArgument {
        val match = NAMED_ARGUMENT.find(text) ?: return RawArgument(null, text)
        return RawArgument(match.groupValues[1], text.substring(match.range.last + 1).trim())
    }

    private fun retrofitMethod(verbName: String, arguments: List<RawArgument>, offset: Int): String {
        if (verbName != "HTTP") return verbName
        val expression = arguments.firstOrNull { it.label == "method" }?.text ?: arguments.firstOrNull { it.label == null }?.text
        return expression?.let { resolver.literalValue(it, offset) }?.takeIf { it in RouteUrlRules.VERBS } ?: METHOD_DYNAMIC
    }

    /**
     * 어노테이션 뒤 첫 서비스 메서드다.
     *
     * @property usesUrl `@Url` 매개변수가 있어 URL 전체가 실행 시점 값이다
     * @property encodedPathNames `@Path(encoded = true)`인 매개변수 이름이다. 값의 `/`가 인코딩되지 않아 여러 세그먼트가 될 수 있다
     * @property parameterCount 소스 매개변수 수다. 같은 이름·동사의 overload를 snapshot 정점과 가르는 데 쓴다
     */
    private data class RetrofitSignature(val name: String, val usesUrl: Boolean, val encodedPathNames: Set<String>, val parameterCount: Int)

    /** 어노테이션 뒤 첫 함수의 이름과 매개변수 어노테이션이다. 함수가 없으면 null이다. */
    private fun retrofitSignature(from: Int): RetrofitSignature? {
        val window = file.masked.substring(from, (from + 2_000).coerceAtMost(file.masked.length))
        val cleaned = RETROFIT_LEADING_ANNOTATIONS.find(window)?.let { from + it.range.last + 1 } ?: from
        val header = (if (file.isJava) JAVA_SIGNATURE else KOTLIN_SIGNATURE).find(file.masked, cleaned) ?: return null
        if (header.range.first - cleaned > 1_000) return null
        val open = header.range.last
        val close = balancedEnd(file, open).takeIf { it > open } ?: return null
        val usesUrl = callArguments(file, open, close).any { URL_PARAMETER.containsMatchIn(it) }
        return RetrofitSignature(header.groupValues[1], usesUrl, encodedPathNames(open, close), parameterCount(file.masked, open, close))
    }

    /** 매개변수 목록 `(`…`)`에서 `@Path(… encoded = true)`의 이름을 모은다. 이름을 증명하지 못한 인코딩 매개변수는 `*`다. */
    private fun encodedPathNames(open: Int, close: Int): Set<String> = PATH_PARAMETER.findAll(file.masked.substring(open, close)).mapNotNull { match ->
        val annotationOpen = open + match.range.last
        val annotationClose = balancedEnd(file, annotationOpen).takeIf { it > annotationOpen } ?: return@mapNotNull null
        val arguments = callArguments(file, annotationOpen, annotationClose).map(::annotationArgument)
        val encoded = arguments.firstOrNull { it.label == "encoded" }?.text?.trim() == "true" ||
            arguments.getOrNull(1)?.takeIf { it.label == null }?.text?.trim() == "true"
        if (!encoded) return@mapNotNull null
        val name = arguments.firstOrNull { it.label == "value" }?.text ?: arguments.firstOrNull { it.label == null }?.text
        name?.let { resolver.literalValue(it, annotationOpen) } ?: ANY_PATH_NAME
    }.toSet()

    /**
     * Retrofit 상대 경로는 RFC 3986 해석이다 — `/x`는 root, `x`는 base(리터럴 [basePath]가 있으면 그 뒤에 붙인 root), `{name}`은
     * 경로 매개변수이고 점 세그먼트는
     * OkHttp가 지운다. 어노테이션 값은 컴파일 타임 상수이므로 풀지 못한 조각(소스 밖 상수)은 값이 아니라 경로 구조를
     * 모르는 것이다 — query 뒤가 아니면 dynamic이다. `@Path(encoded = true)` 값은 `/`를 담아 세그먼트 경계를 넘을 수
     * 있으므로 그 자리부터 dynamic이다.
     */
    private fun retrofitRoute(pathText: String, offset: Int, encodedNames: Set<String>, basePath: String? = null): ComposedRoute {
        val resolved = resolver.parts(pathText, offset)
        val known = resolved.takeWhile { it is UrlPart.Literal }.joinToString("") { (it as UrlPart.Literal).text }
        // 풀지 못한 조각이 query·fragment 뒤에 있으면 경로는 이미 확정됐다.
        val unknownInPath = resolved.any { it !is UrlPart.Literal } && '?' !in known && '#' !in known
        // 첫 조각부터 모르면 상대·절대 여부도 모른다 — 앵커와 접두사를 싣지 않는다.
        if (unknownInPath && known.isEmpty()) return ComposedRoute(template = null, dynamic = true)
        val relativeAnchor = if (known.startsWith('/') || ABSOLUTE_URL.containsMatchIn(known)) "root" else "base"
        // 리터럴 base가 있으면 상대 경로는 그 경로 뒤에 붙어 host 루트부터 확정된다. `..`는 base 경로를 거슬러 오른다.
        val anchor = if (relativeAnchor == "base" && basePath != null) "root" else relativeAnchor
        val parts = mutableListOf<UrlPart>()
        if (relativeAnchor == "base") parts += UrlPart.Literal(basePath ?: "/")
        var last = 0
        var multiSegment = false
        for (placeholder in RETROFIT_PLACEHOLDER.findAll(known)) {
            parts += UrlPart.Literal(known.substring(last, placeholder.range.first))
            val name = placeholder.value.removeSurrounding("{", "}")
            if (name in encodedNames || ANY_PATH_NAME in encodedNames) { multiSegment = true; break }
            parts += UrlPart.Value(placeholder.value)
            last = placeholder.range.last + 1
        }
        if (!multiSegment) parts += UrlPart.Literal(known.substring(last))
        val composed = RouteUrlRules.compose(parts, JoinMode.Declared(anchor, resolveDotSegments = true))
        if (!unknownInPath && !multiSegment) return composed
        // 모르는 자리 앞까지만 증명됐다 — 그 접두사를 channelPrefix로 싣는다.
        return ComposedRoute(
            template = null, dynamic = true, channelPrefix = composed.template ?: composed.channelPrefix, pathAnchor = anchor,
            authority = composed.authority,
        )
    }

    // ---- 공통 ----

    /**
     * 경로 구조 전체가 감싸는 함수의 매개변수에서 오는지 본다. 그러면 그 함수가 싱크라 사실을 내지 않는다 —
     * 선언된 래퍼가 덮으면 조용히 건너뛰고, 아니면 `http-wrapper-undeclared:`로만 센다.
     */
    private fun isParameterSink(composed: ComposedRoute, parts: List<UrlPart>, offset: Int): Boolean {
        // 리터럴 경로 구조(`/`를 담은 리터럴)가 있으면 매개변수는 세그먼트 값일 뿐이다 — 싱크가 아니라 호출이다.
        if (!composed.dynamic || parts.any { it is UrlPart.Literal && '/' in it.text }) return false
        val function = file.enclosingFunction(offset) ?: return false
        val parameters = function.parameters.associateBy { it.name }
        // 바깥 함수나 상수의 초기식에서 온 이름은 이 함수의 매개변수가 아니다.
        val referenced = parts.filterIsInstance<UrlPart.Value>()
            .mapNotNull { part -> LEADING_IDENTIFIER.find(part.expression)?.value?.let(parameters::get)?.takeIf { file.enclosingFunction(part.offset ?: offset) === function } }
        if (referenced.isEmpty()) return false
        if (!coveredSink(function, referenced, offset)) stats.undeclaredSinks++
        return true
    }

    /** 싱크 함수가 선언된 래퍼 자신이거나, 래퍼 소유 타입 안이거나, 래퍼 타입 매개변수를 받는지 본다. */
    private fun coveredSink(function: RouteFunctionDecl, referenced: List<RouteParameter>, offset: Int): Boolean =
        wrappers.any { wrapper ->
            val decl = wrapper.declaration
            (decl.kind == "function" && function.name == decl.name) ||
                insideOwner(decl.owner, offset) ||
                (decl.kind == "constructor" && referenced.any { it.type == wrapper.ownerSimple })
        }

    private fun emit(
        start: Int,
        method: String?,
        composed: ComposedRoute,
        expression: String?,
        service: String?,
        fallbackAnchor: String,
        symbolName: String? = file.qualifiedName(start),
        baseRef: String? = null,
    ) {
        val methodDynamic = method == null || method == METHOD_DYNAMIC
        facts += BridgeFact(
            kind = "route-call",
            channel = if (composed.dynamic) dynamicChannel(expression) else composed.template,
            method = method.takeUnless { methodDynamic },
            dynamic = composed.dynamic,
            location = sourceLocation(file.relative, file.source, start),
            symbol = symbolName?.let { BridgeSymbol(it) },
            target = "http",
            channelPrefix = composed.channelPrefix.takeIf { composed.dynamic },
            route = RouteCallEvidence(
                pathAnchor = composed.pathAnchor ?: fallbackAnchor,
                methodDynamic = methodDynamic,
                authority = composed.authority,
                service = service,
                baseRef = baseRef,
                queryTailStripped = composed.queryTailStripped && !composed.dynamic,
                maskedSegments = composed.maskedSegments.takeIf { it > 0 && !composed.dynamic },
                testSource = includeTests && file.isTest,
            ),
        )
    }

    /** dynamic 원문은 리터럴이 없는 코드 식만 싣는다 — 문자열 안의 host·token이 새지 않게 한다. */
    private fun dynamicChannel(expression: String?): String? {
        val text = expression?.replace(CONTROL, " ")?.replace(Regex("\\s+"), " ")?.trim() ?: return null
        if (text.isEmpty() || '"' in text || '\'' in text) return null
        return text.take(RouteUrlRules.MAX_TEMPLATE_LENGTH)
    }

    private companion object {
        /** 동사를 증명하지 못했음을 [emit]에 알리는 표식이다. */
        const val METHOD_DYNAMIC = "<dynamic>"

        val QUALIFIER_NOISE = Regex("\\s+|\\?|!!")
        val IDENTIFIER = Regex("[A-Za-z_]\\w*")
        val LEADING_IDENTIFIER = Regex("^[A-Za-z_]\\w*")
        val NAMED_ARGUMENT = Regex("^\\s*([A-Za-z_]\\w*)\\s*=(?!=)")
        val ENUM_CASE = Regex("(?:[A-Za-z_]\\w*\\.)*[A-Z]\\w*\\.([A-Za-z_]\\w*)")
        val ENUM_NAME = Regex("(?:[A-Za-z_]\\w*\\.)*[A-Z]\\w*\\.([A-Za-z_]\\w*)\\.name")
        val DECLARATION_PREFIX = Regex(
            "(?:\\b(?:fun|class|object|interface|typealias|constructor)\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?]+\\.)?|@|(?<!\\?):\\s*|\\bimport\\s+[\\w.]*)$",
        )
        val URL_CALL = Regex("(?<![\\w.])(?:new\\s+)?(?:java\\.net\\.)?URL\\s*\\(")
        val URI_CALL = Regex("(?<![\\w.])(?:new\\s+)?(?:java\\.net\\.)?URI\\s*(?:\\.\\s*create\\s*)?\\(")
        val TO_URL_CALL = Regex("\\s*(?:\\?|!!)?\\s*\\.\\s*toURL\\s*\\(\\s*\\)")
        val TO_URL = Regex("(?:(?<![\\w.])[A-Za-z_]\\w*|\\))\\s*(?:\\?|!!)?\\s*\\.\\s*toURL\\s*\\(\\s*\\)")
        val FILE_URI = Regex("\\btoURI\\s*\\(\\s*\\)$")

        /** URL 값에서 요청을 보내는 동작이다. Kotlin은 `getContent()`를 `content`로도 부른다. */
        const val REQUEST_ACTION = "((?:openConnection|openStream|readText|readBytes|getContent)(?=\\s*\\()|content\\b(?!\\s*\\())"
        val REQUEST_CHAIN = Regex("^\\s*(?:\\?|!!)?\\s*\\.\\s*$REQUEST_ACTION")

        val NAMED_REQUEST = Regex("(?<!\\w)([A-Za-z_]\\w*)\\s*(?:\\?|!!)?\\s*\\.\\s*$REQUEST_ACTION")
        val NAMED_SCOPE = Regex("(?<!\\w)([A-Za-z_]\\w*)\\s*(?:\\?|!!)?\\s*\\.\\s*(run|let|apply|also|use)\\s*\\{")
        val NAMED_ASSIGNMENT = Regex("(?<![\\w.])(this\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*=(?!=)(?!\\s*null\\b)")
        val WITH_NAME = Regex("\\bwith\\s*\\(\\s*(?:this\\s*\\.\\s*)?([A-Za-z_]\\w*)(?=\\s*\\)\\s*\\{)")

        /** 범위 함수 블록 안에서 수신 객체로 보내는 요청이다(`openStream()`, `this.readText()`). */
        val RECEIVER_REQUEST = Regex("(?<![\\w.])(?:this\\s*\\.\\s*)?((?:openConnection|openStream|readText|readBytes|getContent)(?=\\s*\\())")
        val URL_SCOPE = Regex("\\s*(?:\\?|!!)?\\s*\\.\\s*(run|let|apply|also|use)\\s*\\{")
        val WITH_OPEN = Regex("\\bwith\\s*\\(\\s*$")
        val WITH_BLOCK = Regex("\\s*\\)\\s*\\{")
        val BLOCK_PARAMETER = Regex("\\s*([A-Za-z_]\\w*)\\s*(?::[^{}\\n]*?)?->")
        val QUALIFIER_BEFORE = Regex("([A-Za-z_]\\w*)\\s*(?:\\?|!!)?\\s*\\.\\s*$")

        /** 생성자 참조로 만드는 URL이다(`"…".let(::URL)`). */
        val URL_REFERENCE = Regex("::\\s*(?:java\\.net\\.)?URL\\s*\\)")

        /** URL 리터럴의 scheme이다. `host:8080/x`의 `host`는 아니다. */
        val URL_SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):(?!\\d)")

        /** URL 값을 대입받는 이름이다. 첫 묶음이 있으면 `this.`로 한정한 필드다. */
        val ASSIGNED_NAME = Regex("(?<![\\w.])(this\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*(?::\\s*[\\w.?]+\\s*)?=\\s*(?:new\\s+)?$")
        val CONTROL_WORD = Regex("\\b(?:else|do)$")
        val CONTROL_HEAD = Regex("\\b(?:if|while|for|when)\\s*$")
        val METHOD_ASSIGNMENT = Regex("(?:\\brequestMethod\\s*=(?!=)|\\bsetRequestMethod\\s*\\()")
        /** 연결을 담는 이름이다. 첫 그룹이 비면 지역 선언이 아니라 이미 있는 변수나 필드(`conn =`, `this.conn =`)의 대입이다. */
        val CONNECTION_NAME = Regex("^\\s*(?!(?:else|do|return|throw)\\b)(?:((?:val|var)\\s+|(?:final\\s+)?[A-Za-z_][\\w.<>]*\\s+)|this\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*(?::\\s*[\\w.?<>]+\\s*)?=(?!=)")
        val RECEIVER_BEFORE = Regex("(?:(?<![\\w.])(this)\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*(?:\\?|!!)?\\s*\\.\\s*$")
        val CHAINED_SCOPE = Regex("^openConnection\\s*\\(\\s*\\)(?:\\s*as\\??\\s*[\\w.]+)?\\s*\\)?\\s*(?:\\?|!!)?\\s*\\.\\s*(?:apply|run|also|use|let)\\s*$")
        val SCOPE_RECEIVERS = setOf("", "this.", "it.")
        val DO_OUTPUT = Regex("\\bdoOutput\\s*=(?!=)|\\bsetDoOutput\\s*\\(")
        val RETROFIT = Regex("@(retrofit2\\s*\\.\\s*http\\s*\\.\\s*)?(GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|HTTP)\\b")
        val RETROFIT_LEADING_ANNOTATIONS = Regex("^(?:\\s*@[A-Za-z_][\\w.]*(?:\\s*\\([^()]*\\))?)*")
        val KOTLIN_SIGNATURE = Regex("\\bfun\\s+(?:<[^>]*>\\s*)?([A-Za-z_]\\w*)\\s*\\(")
        val JAVA_SIGNATURE = Regex("([A-Za-z_]\\w*)\\s*\\(")
        val URL_PARAMETER = Regex("@(?:retrofit2\\s*\\.\\s*http\\s*\\.\\s*)?Url\\b")
        val RETROFIT_PLACEHOLDER = Regex("\\{[a-zA-Z][a-zA-Z0-9_-]*}")
        val PATH_PARAMETER = Regex("@(?:retrofit2\\s*\\.\\s*http\\s*\\.\\s*)?Path\\s*\\(")
        /** 이름을 증명하지 못한 `@Path(encoded = true)`다 — 모든 자리를 여러 세그먼트일 수 있다고 본다. */
        const val ANY_PATH_NAME = "*"
        val ABSOLUTE_URL = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
        val CONTROL = Regex("\\p{C}")
    }
}
