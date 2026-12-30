package dev.kartograph.index

import dev.kartograph.index.RouteUrlRules.UrlPart

/**
 * route-call 스캐너가 쓰는 Kotlin/Java 소스 한 파일의 어휘 모델이다.
 *
 * 컴파일러를 실행하지 않고 주석 제거 뷰와 문자열 마스킹 뷰(길이·오프셋 보존) 위에서 패키지·import·
 * 타입/함수 범위·상수를 복원한다. 증명하지 못한 구조는 추측으로 채우지 않고 호출자에게 null로 알린다.
 * 지역 선언·감싸는 함수 조회는 결과를 기억하므로 한 객체를 한 스레드에서만 쓴다(스캐너는 파일을 차례로 읽는다).
 *
 * @property relative 프로젝트 기준 상대 경로(`/` 구분)
 * @property isJava `.java` 파일이면 참이다 — 문자열 보간과 명명 인자가 없다
 * @property isTest 테스트 소스 세트 파일이면 참이다
 * @property source 줄 단위로 읽어 `\n`으로 이은 원문
 */
internal class RouteSourceFile(
    val relative: String,
    val isJava: Boolean,
    val isTest: Boolean,
    val source: String,
    private val maximumParameterChars: Int? = null,
) {
    /** 주석만 공백으로 지운 뷰다. 인자 원문은 이 뷰에서 읽는다. */
    val code: String = stripComments(source, templates = !isJava)

    /** 문자열 내용까지 공백으로 가린 뷰다. 구조 regex는 이 뷰에서만 찾는다. */
    val masked: String = maskStringContents(code, templates = !isJava)

    /** 선언된 패키지다. 없으면 빈 문자열이다. */
    val packageName: String = PACKAGE.find(masked)?.let { match ->
        declaredPath(code.substring(match.groups[1]!!.range))
    }.orEmpty()

    /** import 목록이다(별칭 포함). */
    val imports: List<RouteImport> = IMPORT.findAll(masked).map { match ->
        RouteImport(declaredPath(code.substring(match.groups[1]!!.range)), match.groups[2]?.let { declaredPath(code.substring(it.range)) })
    }.toList()

    /** bounded parameter scan이 완성되지 않으면 호출자는 파일 전체의 선언 위치 추측을 중단한다. */
    var parameterScanIncomplete: Boolean = false
        private set

    /**
     * 마지막 [enclosingFunctions]·[localScopes] 질의의 위치와 답이다. 경로 해석기([RoutePathResolver])는 한 호출 지점의 같은 위치를
     * 펼침마다 다시 묻는다. 상수 수집([constants])도 이 함수를 부르므로 그보다 먼저 초기화되게 여기 둔다.
     */
    private var lastEnclosingOffset = -1
    private var lastEnclosingFunctions: List<RouteFunctionDecl> = emptyList()
    private var lastScopeOffset = -1
    private var lastScopes: List<RouteFunctionDecl> = emptyList()

    /** 범위([localScopes]) 시작 위치 → 그 안의 지역 이름 색인(이름 → 위치 오름차순)이다. [localBinding]이 처음 볼 때 만든다. */
    private val localIndexes = HashMap<Int, Map<String, List<LocalSite>>>()

    /** 범위 시작 위치 → 그 범위가 묶는 이름과 그 자리들이다. [bindings]가 처음 볼 때 만든다. */
    private val localBindings = HashMap<Int, Map<String, List<LocalSite>>>()

    /** 타입 몸체의 시작 → 그 몸체 바로 아래에 선언한 Kotlin 속성 이름이다([declaresProperty]). */
    private val propertyNames = HashMap<Int, Set<String>>()

    /** 타입 선언(class·interface·object·companion, Java `enum`·`record`)이다. */
    val types: List<RouteTypeDecl> = collectTypes()

    /**
     * 익명 타입(Kotlin `object : T {…}`·`object {…}`, Java `new T() {…}`)이다. 이름은 비어 있다. [functions]가 지역 함수를 가릴 때 읽으므로
     * 그보다 먼저 둔다.
     */
    private val anonymousTypes: List<RouteTypeDecl> by lazy { collectAnonymousTypes() }

    /** 문장이 오는 자리에 선언한 Kotlin 함수의 시작 위치들이다([isLocalFunction]). [functions]를 모으면서 채우므로 그보다 먼저 둔다. */
    private val localFunctions = HashSet<Int>()

    /**
     * 수신 타입이 함수 타입인 확장 함수 `invoke`들이다(`fun (() -> String).invoke(…)`, `fun <F : () -> String> F.invoke(…)`).
     * [functions]에는 없다. 함수 타입을 상한으로 둔 타입 매개변수의 값만 이 함수들로 부를 수 있다. [functions]를 모으면서 채우므로 그보다
     * 먼저 둔다.
     */
    private val functionInvokes = ArrayList<RouteFunctionDecl>()

    /**
     * 감싸는 타입의 몸체 바로 아래에 선언한 Kotlin 타입의 시작 위치들이다. 함수·초기화 블록·초기식 안에 쓴 지역 타입은 아니다.
     * [functions]가 확장 함수의 수신 타입을 읽을 때 [staticNestedTypes]와 함께 쓰므로([enclosingTypeParameters]) 그보다 먼저 둔다.
     */
    private val nestedMemberTypes: Set<Int> by lazy {
        if (isJava) emptySet() else {
            val depths = nestingDepths(types.map { it.start } + types.map { it.bodyStart + 1 })
            types.filter { type -> enclosingTypes(type.start).lastOrNull()?.let { depths[type.start] == depths[it.bodyStart + 1] } == true }
                .mapTo(HashSet()) { it.start }
        }
    }

    /** [nestedMemberTypes] 가운데 `inner`가 아닌 것이다([isStaticNested]). */
    private val staticNestedTypes: Set<Int> by lazy {
        nestedMemberTypes.filterTo(HashSet()) { start -> !INNER.containsMatchIn(modifiersBefore(start)) }
    }

    /** 함수 선언이다. */
    val functions: List<RouteFunctionDecl> = if (isJava) collectJavaMethods() else collectKotlinFunctions()

    /**
     * Kotlin [function]이 지역 함수인지 본다 — 함수 몸체, 람다, 초기화 블록, 속성 초기식의 블록처럼 문장이 오는 자리에 선언했다. 타입 몸체
     * 바로 아래에 선언한 멤버 함수와 최상위 함수는 아니다. 초기화 블록의 지역 함수는 그 타입의 멤버가 아니라 초기화 코드의 일부다.
     */
    fun isLocalFunction(function: RouteFunctionDecl): Boolean = function.start in localFunctions

    /** 수신 타입이 함수 타입인 확장 함수 `invoke` 선언들이다([functionInvokes]). 수신 타입은 읽지 않는다. [functions]에는 없다. */
    val functionReceiverInvokes: List<RouteFunctionDecl> get() = functionInvokes

    /**
     * 수신 타입이 거기서 보이는 감싸는 선언의 타입 매개변수([typeParametersAt])이고 그 상한이 함수 타입인 확장 함수 `invoke`들이다 —
     * `class Scope<T : () -> String> { operator fun T.invoke(…) }`의 `T`는 같은 이름의 import 별칭이나 타입 선언이 있어도 함수 타입이다.
     * 그 타입 매개변수를 선언한 자리를 함께 둔다. 이름이 같아도 다른 선언의 타입 매개변수는 다른 타입이다:
     * `fun <T : () -> String> use(call: T)`가 다시 선언한 `T`의 값은 이 `invoke`로 부르지 못한다.
     */
    val typeParameterInvokes: List<TypeParameterInvoke> by lazy {
        functions.filter { it.name == "invoke" && it.receiverArguments.isEmpty() }.mapNotNull { function ->
            val receiver = function.receiverType ?: return@mapNotNull null
            val frame = typeParametersAt(function.start).firstOrNull { receiver in it.bounds } ?: return@mapNotNull null
            TypeParameterInvoke(function, receiver, frame.offset).takeIf { isFunctionType(frame.bounds.getValue(receiver)) }
        }
    }

    /**
     * [function]의 머리에서 보이는 타입 매개변수와 그 상한 원문이다(상한을 적지 않았거나 읽지 않으면 빈 문자열) — 함수 자신의 것과 그
     * 자리에서 보이는 것([typeParametersAt])이고, 같은 이름이면 안쪽 선언의 것이다. 그 이름은 같은 이름의 import나 타입 선언보다 먼저다.
     * [functions]에 없는 선언([functionReceiverInvokes])도 읽는다.
     */
    fun typeParameterBounds(function: RouteFunctionDecl): Map<String, String> {
        if (isJava) return emptyMap()
        val bounds = HashMap<String, String>()
        typeParametersAt(function.start).asReversed().forEach { bounds += it.bounds }
        return bounds + ownTypeParameters(function)
    }

    /** [function]이 자기 머리에 선언한 타입 매개변수의 (이름, 상한 원문)들이다(`fun <P : Any> …` → `P`와 `Any`). */
    fun ownTypeParameters(function: RouteFunctionDecl): List<Pair<String, String>> {
        if (isJava || !masked.startsWith("fun", function.start)) return emptyList()
        val open = skipWhitespace(function.start + "fun".length)
        val close = if (masked.getOrNull(open) == '<') angleEnd(masked, open) else -1
        return if (close > open) typeParameters(masked.substring(open, close + 1)) else emptyList()
    }

    /**
     * 확장 함수 [function]의 수신 타입에 적은 타입 인자 자리마다, 그 자리에 그대로 적은 함수 자신의 타입 매개변수 이름이다(아니면 null):
     * `fun <P> MutableMap<P, List<P>>.invoke` → `P`, null. [RouteFunctionDecl.receiverArguments]는 그 이름을 남기지 않는다.
     */
    fun receiverTypeParameters(function: RouteFunctionDecl): List<String?> {
        val own = ownTypeParameters(function).mapTo(HashSet()) { it.first }.ifEmpty { return emptyList() }
        val open = functionParameterListOpen(function.start + "fun".length) ?: return emptyList()
        val header = masked.substring(function.start + "fun".length, open).trim()
        val receiver = header.substring(angleEnd(header, 0) + 1).trimEnd().removeSuffix(function.name).trimEnd().removeSuffix(".")
        return typeArgumentTexts(receiver).map { argument -> argument.trim().takeIf { it in own } }
    }

    /** 이름 → 파일 안 상수 선언들이다. 같은 이름이 여러 컨테이너에 있을 수 있다. */
    val constants: Map<String, List<RouteConstant>> = collectConstants().groupBy { it.name }

    /**
     * 상수로 읽지 않는 Kotlin 최상위 속성이다(직접 쓴 getter, 위임, `var`, 문자열이 아닌 타입 표기). 식은 비워 둔다. 같은 이름의 다른 선언을
     * 대신 고르지 않도록 이름이 있다는 사실만 알린다.
     */
    val computedTopLevel: List<RouteConstant> by lazy {
        if (isJava) return@lazy emptyList()
        val proven = constants.values.flatten().filter { it.owners.isEmpty() }.mapTo(HashSet()) { it.name }
        val matches = TOP_LEVEL_PROPERTY.findAll(masked).filter { it.groupValues[1] !in proven }.toList()
        val depths = nestingDepths(matches.map { it.range.first })
        matches.filter { depths[it.range.first] == 0 }.mapNotNull { match ->
            val modifiers = modifiersBefore(match.range.first)
            // `expect` 선언은 값이 있는 `actual` 선언과 같은 이름이다.
            if (EXPECT.containsMatchIn(modifiers)) null
            else RouteConstant(match.groupValues[1], emptyList(), "", match.range.first, isPrivate = PRIVATE.containsMatchIn(modifiers))
        }
    }

    /** 한정 이름으로 부를 수 있는 타입이다. 함수나 블록 안의 지역 타입은 [typeFqn]이 실제 이름이 아니라서 뺀다. */
    val addressableTypes: List<RouteTypeDecl> by lazy {
        val depths = nestingDepths(types.map { it.start } + types.map { it.bodyStart + 1 })
        types.filter { type ->
            val chain = enclosingTypes(type.start) + type
            chain.indices.all { depths[chain[it].start] == if (it == 0) 0 else depths[chain[it - 1].bodyStart + 1] }
        }
    }

    /**
     * 함수가 아닌 실행 코드의 범위다: 초기화 블록, 보조 생성자, 속성 초기식과 접근자, Java 생성자와 초기화 블록. 여기서 묶은 지역 이름과
     * 매개변수도 바깥 이름을 가린다. 타입 몸체(또는 파일) 바로 아래 선언 하나가 범위 하나이고, 이름을 묶지 못하는 선언은 뺀다.
     */
    private val memberScopes: List<RouteFunctionDecl> by lazy { collectMemberScopes() }

    /** 이름을 묶는 Kotlin 머리들이다. [bindings]가 범위마다 나눠 쓴다. */
    private val headBindings: List<HeadBinding> by lazy { if (isJava) emptyList() else collectHeadBindings() }

    /**
     * [body] 범위 안에 통째로 든 중첩 선언의 몸체 범위들이다 — 지역 함수, 익명 타입·지역 타입(그 메서드와 초기화 블록 포함), Kotlin 익명
     * 함수(`fun(x): T { … }`), Java 람다의 블록 몸체다. 그 안의 `return`은 [body]를 가진 함수의 반환이 아니다.
     *
     * Kotlin 람다는 넣지 않는다. 람다 안의 레이블 없는 `return`은 인라인 람다에서만 쓸 수 있고 바깥 함수에서 나간다. Java `switch`의
     * `case X -> { … }`도 람다가 아니라 넣지 않는다.
     */
    fun nestedDeclarationBodies(body: IntRange): List<IntRange> {
        val end = body.last + 1
        val nested = mutableListOf<IntRange>()
        functions.filter { it.bodyStart >= 0 && it.start >= body.first && it.end <= end }.mapTo(nested) { it.bodyStart..it.end }
        (types + anonymousTypes).filter { it.bodyStart >= body.first && it.bodyEnd <= end }.mapTo(nested) { it.bodyStart..it.bodyEnd }
        if (isJava) {
            JAVA_LAMBDA_BLOCK.findAll(masked, body.first.coerceIn(0, masked.length)).takeWhile { it.range.last <= body.last }.forEach { match ->
                var statement = match.range.first
                while (statement > 0 && masked[statement - 1] !in ";{}") statement--
                if (SWITCH_ARM.containsMatchIn(masked.substring(statement, match.range.first))) return@forEach
                braceEnd(match.range.last).takeIf { it > match.range.last }?.let { nested += match.range.last..it }
            }
        } else {
            ANONYMOUS_FUN.findAll(masked, body.first.coerceIn(0, masked.length)).takeWhile { it.range.last <= body.last }.forEach { match ->
                val close = balancedEnd(this, match.range.last).takeIf { it > 0 } ?: return@forEach
                val (start, finish) = kotlinBody(close + 1)
                if (masked.getOrNull(start) == '{' && finish > start) nested += start..finish
            }
        }
        return nested
    }

    /** 타입 시작 위치 → 그 타입의 동반 객체다. */
    val companions: Map<Int, RouteTypeDecl> by lazy {
        types.filter { it.companion }.mapNotNull { companion -> enclosingTypes(companion.start).lastOrNull()?.let { it.start to companion } }.toMap()
    }

    /** `typealias`로 선언한 이름이다. 어느 타입인지는 풀지 않는다. */
    val typeAliases: Set<String> by lazy { if (isJava) emptySet() else TYPE_ALIAS.findAll(masked).mapTo(HashSet()) { it.groupValues[1] } }

    /** 반환 타입을 `Nothing`으로 적은 함수의 이름이다. 그런 함수를 부른 뒤로는 흐름이 이어지지 않는다. */
    val neverReturningFunctions: Set<String> by lazy {
        if (isJava) emptySet() else functions.filterTo(ArrayList()) { function ->
            val close = functionParameterListOpen(function.start + 3)?.let { balancedEnd(this, it) } ?: return@filterTo false
            close > 0 && NOTHING_RESULT.matchesAt(masked, close + 1)
        }.mapTo(HashSet()) { it.name }
    }

    /** `typealias`로 선언한 이름 → 그 선언들이다(`typealias Number = String`). 가리키는 타입 표기는 원문 그대로다. */
    val typeAliasDeclarations: Map<String, List<TypeAliasDecl>> by lazy {
        if (isJava) emptyMap() else TYPE_ALIAS_DECLARATION.findAll(masked).groupBy({ it.groupValues[1] }) { match ->
            val target = masked.substring(match.range.last + 1, statementEnd(match.range.last + 1)).trim()
            TypeAliasDecl(match.range.first, generic = match.groupValues[2].isNotEmpty(), target)
        }
    }

    /**
     * 수신 객체 람다(`with(x) {…}`, `x.run {…}`, `x.apply {…}`)의 몸체 범위다. HTTP 라이브러리 빌더의 사슬(`Retrofit.Builder().apply {…}`)은
     * 앱이 쓰는 이름의 속성이 없으므로 뺀다.
     */
    private val receiverLambdas: List<ReceiverLambda> by lazy {
        if (isJava) emptyList() else RECEIVER_LAMBDA.findAll(masked).filterNot { LIBRARY_CHAIN.containsMatchIn(chainBefore(it.range.first)) }
            .map { match ->
                // `with(x) {`는 괄호 안이, `x.run {`·`x.apply {`는 앞의 사슬이 수신 객체 식이다.
                val expression = match.groups[1]?.value ?: chainBefore(match.range.first)
                ReceiverLambda(match.range.last..braceEnd(match.range.last), expression.trim(), match.range.first)
            }.toList()
    }

    /** 수신 객체 람다 하나다. [expression]은 수신 객체 식의 가려진 원문이고 [start]는 그 식을 읽는 위치다. */
    private class ReceiverLambda(val body: IntRange, val expression: String, val start: Int)

    /** [offset]을 감싸는 가장 안쪽 함수다. */
    fun enclosingFunction(offset: Int): RouteFunctionDecl? = enclosingFunctions(offset).firstOrNull()

    /** [offset]을 감싸는 함수들이다(안쪽 → 바깥). 지역 함수와 익명 타입의 메서드는 바깥 함수의 이름도 본다. */
    private fun enclosingFunctions(offset: Int): List<RouteFunctionDecl> {
        if (offset != lastEnclosingOffset) {
            lastEnclosingFunctions = functions.filter { offset in it.start..it.end }.sortedByDescending { it.start }
            lastEnclosingOffset = offset
        }
        return lastEnclosingFunctions
    }

    /** [offset]에서 보이는 지역 이름의 범위들이다(안쪽 → 바깥): 감싸는 함수들과 [memberScopes]다. */
    fun localScopes(offset: Int): List<RouteFunctionDecl> {
        if (offset != lastScopeOffset) {
            lastScopes = (enclosingFunctions(offset) + memberScopes.filter { offset in it.start..it.end }).sortedByDescending { it.start }
            lastScopeOffset = offset
        }
        return lastScopes
    }

    /**
     * [offset]에서 멤버가 이름만으로 보이는 타입들이다(안쪽 → 바깥). [enclosingTypes]와 달리 익명 타입을 포함하고, 타입 머리(주 생성자
     * 기본값, 상위 생성자 인자)에서도 그 타입을 센다.
     */
    fun memberScopeTypes(offset: Int): List<RouteTypeDecl> =
        (types + anonymousTypes).filter { offset > it.start && offset <= maxOf(it.bodyEnd, it.headerEnd) }.sortedByDescending { it.start }

    /** [offset]을 감싸는 타입 사슬이다(바깥 → 안쪽). */
    fun enclosingTypes(offset: Int): List<RouteTypeDecl> =
        types.filter { it.bodyStart >= 0 && offset in it.bodyStart..it.bodyEnd }.sortedBy { it.start }

    /** Kotlin [type]이 감싸는 타입의 멤버로 선언한 중첩 타입인지 본다(`inner` 포함). 그 안에서는 바깥 타입의 주 생성자 매개변수가 보이지 않는다. */
    fun isNestedMember(type: RouteTypeDecl): Boolean = type.start in nestedMemberTypes

    /**
     * Kotlin [type]이 바깥 타입의 인스턴스 없이 있는 중첩 타입인지 본다 — 멤버로 선언했고 `inner`가 아니다(`class`, `interface`, `object`,
     * 동반 객체). 그 안에서는 바깥 클래스의 인스턴스 멤버가 이름만으로 보이지 않는다. 함수 안에 쓴 지역 타입과 익명 객체는 바깥
     * 인스턴스를 붙잡으므로 아니다.
     */
    fun isStaticNested(type: RouteTypeDecl): Boolean = type.start in staticNestedTypes

    /** Kotlin [type]이 `object`(동반 객체 포함)인지 본다. 그 멤버는 안에 선언한 중첩 타입에서도 이름만으로 보인다. */
    fun isObject(type: RouteTypeDecl): Boolean = !isJava && (type.companion || masked.startsWith("object", type.start))

    /**
     * [offset]에서 인스턴스 멤버가 이름만으로 보이는 타입들이다(안쪽 → 바깥). [memberScopeTypes]에서, [isStaticNested] 경계 밖의 클래스를
     * 뺀다 — `class Holder(val call: …) { class Nested { fun f() = call(…) } }`의 `call`은 `Holder`의 속성이 아니다. `object`는 경계
     * 밖에서도 남는다. 동반 객체의 멤버는 [companions]로 따로 본다.
     */
    fun instanceScopeTypes(offset: Int): List<RouteTypeDecl> {
        var instance = true
        return memberScopeTypes(offset).filter { type ->
            (instance || isObject(type)).also { if (isStaticNested(type)) instance = false }
        }
    }

    /** Kotlin 속성 접근자(`get() …`, `set(value) …`)의 머리부터 몸체 끝까지의 범위들이다. */
    private val accessors: List<IntRange> by lazy {
        if (isJava) emptyList() else ACCESSOR.findAll(masked).map { match ->
            val body = match.range.last + 1
            match.range.first..((if (masked[body] == '{') braceEnd(body).takeIf { it > body } else statementEnd(body + 1)) ?: masked.length)
        }.toList()
    }

    /** [offset]이 [owner]가 직접 선언한 속성의 접근자 안인지 본다. 접근자에서는 주 생성자 매개변수가 보이지 않는다. */
    fun inAccessor(offset: Int, owner: RouteTypeDecl): Boolean =
        accessors.any { it.first > owner.start && offset in it && memberScopeTypes(it.first).firstOrNull() === owner }

    /** 소스 기준 선언 이름(`pkg.Outer.Inner.function`)이다. 감싸는 선언이 없으면 null이다. */
    fun qualifiedName(offset: Int): String? {
        val function = enclosingFunction(offset)
        val names = enclosingTypes(offset).map { it.name } + listOfNotNull(function?.name)
        if (names.isEmpty()) return null
        return (listOf(packageName).filter { it.isNotEmpty() } + names).joinToString(".")
    }

    /** 파일이 [fqn] 선언을 이름 그대로 볼 수 있으면 그 이름(별칭 포함)을 돌려준다. */
    fun visibleNameOf(fqn: String): String? {
        val simple = fqn.substringAfterLast('.')
        val parent = fqn.substringBeforeLast('.', "")
        imports.firstOrNull { it.path == fqn }?.let { return it.alias ?: simple }
        if (parent == packageName || imports.any { it.path == "$parent.*" }) return simple
        return null
    }

    /**
     * [offset]에서 쓴 식별자 [name]이 감싸는 함수(바깥 함수에서 캡처한 이름 포함)·초기화 블록·생성자의 매개변수나 지역 선언에 가려지는지
     * 본다. 가려지면 상수나 타입으로 치환하지 않는다. 주 생성자 매개변수는 타입 머리(기본값, 상위 생성자 인자)에서만 여기서 보고, 몸체에서는
     * [SourceDeclarations]가 타입의 멤버로 본다.
     */
    fun isShadowed(name: String, offset: Int): Boolean =
        localDeclaration(name, offset) != null || localScopes(offset).any { binds(it, name) } ||
            types.any { offset in it.start..it.headerEnd && primaryConstructorMayDeclare(this, it, name) }

    /**
     * [offset]에서 식별자 [name]이 지역 이름이나 매개변수로 묶여 있는지 본다. [isShadowed]와 달리 묶인 범위를 따진다 — [offset]보다 앞서
     * 묶었고 그 블록이 [offset]까지 열려 있는 이름만 센다([localBinding]). 같은 함수의 다른 람다가 쓴 매개변수 이름이나 뒤에 선언한 지역
     * 이름은 여기서 보이지 않는다. 호출 대상을 고를 때 쓴다: 넓게 잡으면 실제 호출을 지운다.
     */
    fun isBoundAt(name: String, offset: Int): Boolean =
        localBinding(name, offset) != null || types.any { offset in it.start..it.headerEnd && primaryConstructorMayDeclare(this, it, name) }

    /** [scope]가 [name]을 매개변수나 [bindings]로 묶는지 본다. */
    fun binds(scope: RouteFunctionDecl, name: String): Boolean = scope.parameters.any { it.name == name } || name in bindings(scope)

    /**
     * [scope]가 초기식 있는 `val`·`var`가 아닌 모양으로 묶는 이름들과 그 자리다 — [headBindings], 구조 분해, 초기식 없는 선언,
     * 백틱으로 감싼 이름, 읽지 못한 함수 매개변수, Java 지역 변수다. [binds]는 묶인 범위를 따지지 않는다. 값을 모르는 이름을 같은 이름의
     * 상수로 바꾸지 않으려는 판정이라 넓게 잡으면 dynamic이 늘 뿐이다. 범위마다 한 번 모은다.
     */
    private fun bindings(scope: RouteFunctionDecl): Map<String, List<LocalSite>> = localBindings.getOrPut(scope.start) {
        val body = masked.substring(scope.start, (scope.end + 1).coerceIn(scope.start, masked.length))
        val header = body.take((scope.bodyStart - scope.start).coerceAtLeast(0))
        fun sites(pattern: Regex, text: String) = pattern.findAll(text).flatMap { match ->
            match.groups.drop(1).filterNotNull().flatMap { group ->
                IDENTIFIER.findAll(group.value).map { LocalSite.unread(it.value, scope.start + group.range.first + it.range.first, Int.MAX_VALUE) }
            }
        }
        val found = if (isJava) JAVA_BINDINGS.flatMap { sites(it, body) }
        else KOTLIN_BINDINGS.flatMap { sites(it, body) } + sites(KOTLIN_PARAMETER_NAME, header) +
            headBindings.filter { it.start in scope.start..scope.end }.map { LocalSite.unread(it.name, it.start, it.scopeEnd, it.end) }
        found.groupBy { it.name }
    }

    /**
     * 이름을 묶고 그 뒤의 몸체에서만 보이게 하는 머리들이다: 람다의 매개변수(화살표가 없으면 암시적 `it`), `for`·`catch`, 이름이 없거나
     * 백틱으로 감싼 함수, 속성 접근자(setter 매개변수와 `field`), 함수의 컨텍스트 매개변수. 이름은 모두 값을 모른다.
     */
    private fun collectHeadBindings(): List<HeadBinding> {
        val named = functions.mapTo(HashSet()) { it.start }
        // 이름 있는 함수의 매개변수는 [functions]가 읽는다. 여기서는 매개변수 목록(`:` 앞의 마지막 괄호)의 위치만 찾는다.
        val unnamed = KOTLIN_FUN.findAll(masked).filter { it.range.first !in named }.mapNotNull { parameterListOpen(it.range.last + 1) }.toList()
        val bodies = (types + anonymousTypes).mapTo(HashSet()) { it.bodyStart }
        functions.mapTo(bodies) { it.bodyStart }
        unnamed.mapNotNullTo(bodies, ::headBody)
        bodies += initializerBlocks()
        val result = mutableListOf<HeadBinding>()
        fun bind(open: Int, scopeEnd: Int?, start: Int = open) =
            declaredParameters(open).mapTo(result) { HeadBinding(it.name, start, start + 1, scopeEnd ?: Int.MAX_VALUE) }
        kotlinLambdas(masked, bodies).forEach { lambda ->
            val names = lambda.parameters
            if (names == null) result += HeadBinding("it", lambda.open, lambda.open + 1, lambda.close)
            else names.mapTo(result) { HeadBinding(masked.substring(it).removeSurrounding("`"), it.first, it.last + 1, lambda.close) }
        }
        unnamed.forEach { bind(it, headBodyEnd(it)) }
        KOTLIN_HEADS.flatMap { it.findAll(masked) }.forEach { match ->
            val end = headBodyEnd(match.range.first + match.value.indexOf('(')) ?: Int.MAX_VALUE
            val group = match.groups[1]!!
            IDENTIFIER.findAll(group.value).mapTo(result) { (group.range.first + it.range.first).let { start -> HeadBinding(it.value, start, start + it.value.length, end) } }
        }
        ACCESSOR.findAll(masked).forEach { match ->
            val body = match.range.last + 1
            val end = if (masked[body] == '{') braceEnd(body).takeIf { it > body } else statementEnd(body + 1)
            if (match.groupValues[1] == "set") bind(match.range.first + match.value.indexOf('('), end)
            result += HeadBinding("field", match.range.first, match.range.first + 1, end ?: Int.MAX_VALUE)
        }
        CONTEXT_PARAMETERS.findAll(masked).forEach { match ->
            val open = match.range.last
            val close = balancedEnd(this, open).takeIf { it > open } ?: return@forEach
            // 뒤에 수식어만 두고 함수가 이어질 때만 매개변수다. `context(value)`는 함수 호출일 수도 있다.
            val function = functions.filter { it.start > close }.minByOrNull { it.start } ?: return@forEach
            if (masked.substring(close + 1, function.start).none { it in "{}=;" }) bind(open, function.end, function.start)
        }
        return result
    }

    /**
     * Kotlin 초기화 블록을 여는 `{`들이다. `init`은 함수 이름도 되므로 타입 몸체(익명 객체 포함) 바로 아래에서 새 선언으로 시작한 것만 고른다.
     * 함수·람다·제어문·괄호 안이나 속성 초기식(`val x = init {…}`)의 `init {…}`는 호출이다.
     */
    private fun initializerBlocks(): List<Int> {
        val candidates = INITIALIZER.findAll(masked).mapNotNull { match ->
            memberScopeTypes(match.range.first).firstOrNull()?.takeIf { it.bodyStart in 0 until match.range.first }?.let { match.range to it.bodyStart + 1 }
        }.toList()
        val depths = nestingDepths(candidates.flatMap { (range, body) -> listOf(range.first, body) })
        return candidates.filter { (range, body) ->
            val before = (range.first - 1 downTo 0).first { !masked[it].isWhitespace() }
            val newline = masked.lastIndexOf('\n', range.first)
            depths[range.first] == depths[body] && (masked[before] in "{;" || newline > before && !continuesAfter(newline))
        }.map { (range) -> range.last }
    }

    /** `fun` 뒤 [from]에서 시작하는 머리의 매개변수 목록을 여는 `(`다. 수신 타입이 함수 타입이면 괄호가 더 앞에도 온다. */
    private fun parameterListOpen(from: Int): Int? {
        var open: Int? = null
        var index = from
        while (index < masked.length && masked[index] !in "{=:;})") {
            if (masked[index] == '(') { open = index; index = balancedEnd(this, index).takeIf { it > index } ?: return null }
            index++
        }
        return open
    }

    /**
     * [open]에서 여는 머리(`for (…)`, `catch (…)`, `when (…)`, 이름 없는 `fun (…)`)에 이어지는 몸체를 닫는 `}`의 위치다. 머리에서 묶은
     * 이름은 여기까지만 보인다. 중괄호 몸체가 아니면 null이고, 그때는 감싼 블록의 끝까지 보인다고 본다.
     */
    private fun headBodyEnd(open: Int): Int? = headBody(open)?.let { body -> braceEnd(body).takeIf { it > body } }

    /** [open]에서 여는 머리에 이어지는 중괄호 몸체의 `{`다. */
    private fun headBody(open: Int): Int? {
        val close = balancedEnd(this, open).takeIf { it > open } ?: return null
        val next = skipWhitespace(close + 1)
        // 이름 없는 함수는 몸체 앞에 반환 타입이 올 수 있다.
        val body = if (masked.getOrNull(next) == ':') masked.indexOfAny(charArrayOf('{', '=', '\n'), next) else next
        return body.takeIf { masked.getOrNull(it) == '{' }
    }

    /** [offset]이 확장 함수나 [receiverLambdas] 안인지 본다. 거기서는 수신 객체의 속성이 파일 밖 이름보다 가깝다. */
    fun hasImplicitReceiver(offset: Int): Boolean =
        enclosingFunctions(offset).any { it.isExtension } || receiverLambdas.any { offset in it.body }

    /**
     * [offset]에서 이름만으로 속성을 줄 수 있는 수신 객체들이다 — 감싸는 확장 함수의 수신 타입과 [receiverLambdas]의 수신 객체 식이다.
     * 감싸는 타입 자신(`this`)은 [memberScopeTypes]가 따로 준다.
     */
    fun implicitReceivers(offset: Int): List<ImplicitReceiver> =
        enclosingFunctions(offset).filter { it.isExtension }.map { ImplicitReceiver(it.receiverType, null, it.start, it.receiverArguments) } +
            receiverLambdas.filter { offset in it.body }.map { ImplicitReceiver(null, it.expression, it.start) }

    /**
     * [use]에서 부르는 값(그 자리의 이름)이 선언한 타입보다 좁혀졌을 수 있게 하는 검사와 캐스트들이다 — 그 값이나 그 값의 다른
     * 이름(`val copy = call`)을 `===`·`!==`로 견줬거나, `is`·`!is`로 검사했거나(`when (call) { is Child -> … }` 포함), `as`로 캐스트했다.
     * Kotlin은 그 뒤의 `call(…)`을 좁혀진 타입의 `invoke`로 풀 수 있다. 감싸는 가장 바깥 함수(없으면 타입 몸체)의 시작부터 [use]까지
     * 읽는다. [neverReturning]은 돌아오지 않는 함수(`error`, 반환 타입이 `Nothing`인 함수)의 이름이다.
     *
     * 좁히지 않는다고 증명한 자리만 뺀다([narrows]). 그 밖에는 모두 좁혀졌을 수 있다고 본다:
     * - `if (call === other) A else B`처럼 참일 때 좁히는 조건은 `B`를 좁히지 않고, `else`가 없거나 `B`가 끝까지 가면 `if` 문 뒤도
     *   좁히지 않는다. `B`가 `return`하면 그 뒤는 좁혀졌다.
     * - `if (call !is Child) A`처럼 거짓일 때 좁히는 조건은 `A`를 좁히지 않고, `A`가 끝까지 가면 `if` 문 뒤도 좁히지 않는다.
     * - `when`의 가지도 같다. 참일 때 좁히는 가지는 뒤의 가지들을, 거짓일 때 좁히는 가지는 자기 몸체를 좁히지 않는다.
     * - `val same = call === other`는 `if (same)`으로만 쓰면 그 `if`가 위와 같다. `var`에 담은 조건은 좁히지 않는다.
     * - `call is Child || call(…)`, `call !is Child && call(…)`의 뒤쪽은 좁히지 않는다.
     * - 검사한 자리를 감싼 블록이 호출 앞에서 닫혔고 좁히지 않은 흐름과 만나면 좁히지 않는다([reaches]).
     * - `while (call is Child) { … }`는 `break`가 없으면 그 뒤를 좁히지 않고, `(call as? Child)?.let { … }`도 그 문장 뒤를 좁히지 않는다.
     * 조건은 이름과 `===`·`is`를 `&&`로 이었거나 이름과 `!==`·`!is`를 `||`로 이은 것만 그렇게 읽는다. 반대로 이은 조건
     * (`call is Child || flag`)은 어느 쪽도 좁히지 않는다. 부정(`!(…)`)과 `require`의 조건은 그 뒤로 좁혀졌을 수 있다고 본다.
     */
    fun narrowings(use: Int, neverReturning: Set<String>): List<Narrowing> {
        if (isJava) return emptyList()
        val name = IDENTIFIER.matchAt(masked, use)?.value ?: return emptyList()
        val start = enclosingFunctions(use).lastOrNull()?.start ?: memberScopeTypes(use).firstOrNull()?.bodyStart?.coerceAtLeast(0) ?: 0
        if (start >= use || !NARROWING_OPERATOR.containsMatchIn(masked.substring(start, use))) return emptyList()
        // 같은 값의 다른 이름이다. Kotlin은 `val copy = call` 뒤 `copy`의 검사를 `call`에도 적용한다.
        val names = hashSetOf(name)
        val copies = ALIAS_DECLARATION.findAll(masked, start).takeWhile { it.range.first < use }
            .map { it.groupValues[1] to it.groupValues[2] }.toList()
        do {
            val known = names.size
            copies.forEach { (declared, source) -> if (declared in names) names += source else if (source in names) names += declared }
        } while (names.size > known)
        val value = "(?:${names.joinToString("|") { Regex.escape(it) }})"
        val tokens = ArrayList<NarrowingToken>()
        fun collect(pattern: String, token: (MatchResult) -> NarrowingToken) =
            Regex(pattern).findAll(masked, start).takeWhile { it.range.first < use }.mapTo(tokens, token)
        // 견준 상대가 이름 하나면 그 이름을 남긴다. `null`과 견준 것은 하위 타입으로 좁히지 않는다.
        fun identity(match: MatchResult, operator: String, operand: String) =
            NarrowingToken(if (operand == "null") -1 else match.range.first, operator == "===", null, operand.ifEmpty { null })
        collect("\\b$value\\s*(!==|===)\\s*(?:([A-Za-z_]\\w*)\\b(?!\\s*(?:[.(\\[<]|\\?\\.|!!)))?") {
            identity(it, it.groupValues[1], it.groupValues[2])
        }
        collect("(?:(?<![\\w.])([A-Za-z_]\\w*)\\s*)?(!==|===)\\s*(?:this\\s*\\.\\s*)?$value\\b(?!\\s*[.(\\[])") {
            identity(it, it.groupValues[2], it.groupValues[1])
        }
        collect("\\b$value(?:\\s+is|\\s*!is)\\b") { NarrowingToken(it.range.first, '!' !in it.value, typeTextAt(it.range.last + 1)) }
        collect("\\b$value\\s+as\\b\\??") { NarrowingToken(it.range.first, null, typeTextAt(it.range.last + 1), safe = it.value.endsWith('?')) }
        // `when (call) { is Child -> … }`의 `is`는 앞에 값을 적지 않는다.
        val subjects = Regex("\\bwhen\\s*\\(\\s*(?:va[lr]\\s+\\w+\\s*=\\s*)?(?:this\\s*\\.\\s*)?$value\\s*\\)").findAll(masked, start)
            .takeWhile { it.range.first < use }.mapTo(HashSet()) { skipWhitespace(it.range.last + 1) }
        if (subjects.isNotEmpty()) {
            collect("!?\\bis\\b") { match ->
                val before = skipWhitespaceBack(match.range.first - 1)
                val bare = enclosingOpen(match.range.first, start) in subjects &&
                    (masked[before] in "{,;" || '\n' in masked.substring(before + 1, match.range.first))
                NarrowingToken(if (bare) match.range.first else -1, !match.value.startsWith('!'), typeTextAt(match.range.last + 1))
            }
        }
        return tokens.filter { it.offset >= 0 && narrows(it, use, start, neverReturning) }.distinctBy { it.offset }
            .map { Narrowing(it.type, it.offset, it.operand) }
    }

    /**
     * 좁히는 검사 하나다. [positive]는 참일 때 좁히는지(`===`, `is`)이고 캐스트면 null이다. [type]은 읽은 타입 표기이고, [operand]는
     * `===`·`!==`로 견준 상대의 이름이다. [safe]는 `as?`다.
     */
    private class NarrowingToken(val offset: Int, val positive: Boolean?, val type: String?, val operand: String? = null, val safe: Boolean = false)

    /** [from] 뒤에 적은 타입 표기다(`pkg.Child<Int>?`). 이름으로 시작하지 않으면(함수 타입 등) null이다. */
    private fun typeTextAt(from: Int): String? {
        val begin = skipWhitespace(from)
        var end = (QUALIFIED_NAME.matchAt(masked, begin) ?: return null).range.last + 1
        if (masked.getOrNull(end) == '<') end = (angleEnd(masked, end).takeIf { it > end } ?: return null) + 1
        if (masked.getOrNull(end) == '?') end++
        return masked.substring(begin, end)
    }

    /** [token]의 검사가 [use]에서 값을 좁혔을 수 있는지 본다([narrowings]). 좁히지 않는다고 증명한 때만 거짓이다. */
    private fun narrows(token: NarrowingToken, use: Int, start: Int, neverReturning: Set<String>): Boolean {
        val positive = token.positive
            ?: return !(token.safe && discarded(token.offset, use, start)) && reaches(token.offset, use, start, neverReturning)
        if (skippedBy(token.offset, positive, use)) return false
        val condition = if (positive) POSITIVE_CONDITION else NEGATIVE_CONDITION
        // `call is Child || flag`는 참이어도, `call !is Child && flag`는 거짓이어도 값을 좁히지 않는다.
        val neither = if (positive) POSITIVE_ALTERNATIVES else NEGATIVE_CONJUNCTION
        val open = enclosingOpen(token.offset, start)
        if (open >= 0 && masked[open] == '(' && keywordEndsAt(skipWhitespaceBack(open - 1), "if")) {
            val close = balancedEnd(this, open).takeIf { it > open } ?: return true
            if (use > close && neither.matches(masked.substring(open + 1, close))) return false
            if (use <= close || !condition.matches(masked.substring(open + 1, close))) return reaches(token.offset, use, start, neverReturning)
            return branchNarrows(close, positive, use, neverReturning) ?: reaches(open, use, start, neverReturning)
        }
        if (open >= 0 && masked[open] == '(' && keywordEndsAt(skipWhitespaceBack(open - 1), "while")) {
            // `while (call is Child) { … }`의 몸체는 좁혀졌고, `break`가 없으면 그 뒤는 조건이 거짓이다. `do … while`은 읽지 않는다.
            val close = balancedEnd(this, open).takeIf { it > open } ?: return true
            val body = skipWhitespace(close + 1)
            if (use > close && masked.getOrNull(body) == '{' && neither.matches(masked.substring(open + 1, close))) return false
            if (use > close && masked.getOrNull(body) == '{' && condition.matches(masked.substring(open + 1, close))) {
                val end = braceEnd(body).takeIf { it > body } ?: return true
                if (use < end) return positive
                if (positive && !LOOP_JUMP.containsMatchIn(masked.substring(body, end))) return false
            }
            return reaches(token.offset, use, start, neverReturning)
        }
        if (open >= 0 && masked[open] == '{' && opensWhen(open)) {
            val line = masked.lastIndexOfAny(charArrayOf('\n', ';', '{'), token.offset) + 1
            val arrow = masked.indexOf("->", token.offset)
            val branch = arrow in token.offset until use && '\n' !in masked.substring(token.offset, arrow)
            if (branch && neither.matches(masked.substring(line, arrow))) return false
            if (branch && condition.matches(masked.substring(line, arrow))) {
                val bodyStart = skipWhitespace(arrow + 2)
                val bodyEnd = bodyEnd(bodyStart) ?: return true
                if (use < bodyEnd) return positive
                val whenEnd = braceEnd(open).takeIf { it >= bodyEnd } ?: return true
                if (use < whenEnd) return !positive
                // `when` 뒤다. 좁히지 않은 가지가 끝까지 가면 좁혀지지 않는다.
                val unnarrowed = if (positive) !ESCAPING_JUMP.containsMatchIn(masked.substring(bodyStart, bodyEnd)) &&
                    completes(open + 1, line, neverReturning) && completes(bodyEnd, whenEnd, neverReturning)
                else !ESCAPING_JUMP.containsMatchIn(masked.substring(bodyEnd, whenEnd)) && completes(bodyStart, bodyEnd, neverReturning)
                if (unnarrowed) return false
            }
            return reaches(token.offset, use, start, neverReturning)
        }
        // `val same = call === other`는 그 이름을 조건으로 쓴 자리에서 좁힌다.
        val line = masked.lastIndexOf('\n', token.offset) + 1
        val flag = FLAG_DECLARATION.matchEntire(masked.substring(line, statementEnd(line)))
            ?.takeIf { condition.matches(it.groupValues[3]) || neither.matches(it.groupValues[3]) }
            ?: return reaches(token.offset, use, start, neverReturning)
        if (flag.groupValues[1] == "var" || neither.matches(flag.groupValues[3])) return false
        val tests = Regex("\\b${Regex.escape(flag.groupValues[2])}\\b").findAll(masked, statementEnd(line)).takeWhile { it.range.first < use }
        return tests.any { test ->
            val before = skipWhitespaceBack(test.range.first - 1)
            val close = skipWhitespace(test.range.last + 1)
            val tested = masked.getOrNull(before) == '(' && masked.getOrNull(close) == ')' && keywordEndsAt(skipWhitespaceBack(before - 1), "if")
            if (!tested) return@any true
            branchNarrows(close, positive, use, neverReturning) ?: reaches(before, use, start, neverReturning)
        }
    }

    /**
     * [offset]의 `as?`가 결과를 버리는 문장 `(call as? Child)?.let { … }`의 것이고 [use]가 그 문장 뒤인지 본다. 그 뒤로는 캐스트가
     * 성공했는지 모른다. `?:`가 있는 문장은 읽지 않는다(`?: return`).
     */
    private fun discarded(offset: Int, use: Int, start: Int): Boolean {
        val open = enclosingOpen(offset, start).takeIf { it >= 0 && masked[it] == '(' } ?: return false
        val before = skipWhitespaceBack(open - 1)
        val newline = masked.lastIndexOf('\n', open)
        if (before >= 0 && masked[before] !in "{};" && (newline < before || continuesAfter(newline))) return false
        val close = balancedEnd(this, open).takeIf { it > open } ?: return false
        val end = statementEnd(close + 1)
        return masked.startsWith("?.", skipWhitespace(close + 1)) && use >= end && "?:" !in masked.substring(close, end)
    }

    /**
     * 조건이 [positive]이면 참일 때, 아니면 거짓일 때 값을 좁히는 `if`가 그 뒤의 [use]에서 값을 좁혔는지다. [close]는 조건을 닫는
     * 괄호다. `if` 문 뒤로도 좁힌 값이 이어질 수 있으면 null이다 — 좁히지 않은 쪽 가지가 끝까지 가지 않거나(`return`), 좁힌 쪽에
     * `break`·`continue`가 있다. 가지의 끝을 읽지 못하면 좁혔다고 본다.
     */
    private fun branchNarrows(close: Int, positive: Boolean, use: Int, neverReturning: Set<String>): Boolean? {
        val thenStart = skipWhitespace(close + 1)
        val thenEnd = bodyEnd(thenStart) ?: return true
        if (use < thenEnd) return positive
        val afterThen = skipWhitespace(thenEnd)
        val otherwise = keywordStartsAt(afterThen, "else")
        val elseStart = if (otherwise) skipWhitespace(afterThen + 4) else thenEnd
        val elseEnd = if (otherwise) bodyEnd(elseStart) ?: return true else thenEnd
        if (use < elseEnd) return !positive
        val narrowed = if (positive) masked.substring(thenStart, thenEnd) else masked.substring(elseStart, elseEnd)
        if (ESCAPING_JUMP.containsMatchIn(narrowed)) return null
        return if (if (positive) completes(elseStart, elseEnd, neverReturning) else completes(thenStart, thenEnd, neverReturning)) false else null
    }

    /**
     * [from]에서 시작하는 가지 몸체가 끝난 바로 뒤 위치다. 중괄호 몸체면 닫는 중괄호 뒤이고, `if`면 그 마지막 가지의 끝이고, 아니면 그
     * 문장의 끝이나 같은 문장의 `else` 앞이다. 중괄호 없는 몸체에 다른 제어문이 있으면 끝을 읽지 않는다(null).
     */
    private fun bodyEnd(from: Int): Int? {
        if (masked.getOrNull(from) == '{') return braceEnd(from).takeIf { it > from }?.plus(1)
        if (keywordStartsAt(from, "if")) {
            // `else if (…) … else …`는 마지막 가지까지가 한 몸체다.
            val open = skipWhitespace(from + 2).takeIf { masked.getOrNull(it) == '(' } ?: return null
            val thenEnd = bodyEnd(skipWhitespace((balancedEnd(this, open).takeIf { it > open } ?: return null) + 1)) ?: return null
            val after = skipWhitespace(thenEnd)
            return if (keywordStartsAt(after, "else")) bodyEnd(skipWhitespace(after + 4)) else thenEnd
        }
        val text = masked.substring(from, statementEnd(from))
        val body = text.substring(0, ELSE_KEYWORD.find(text)?.range?.first ?: text.length)
        return if (CONTROL_KEYWORD.containsMatchIn(body)) null else from + body.length
    }

    /**
     * [from]..[to]의 문장들이 값을 좁히지 않고 끝까지 가는지 본다 — 뛰는 문장(`return`, `throw`, `break`, `continue`)도, 돌아오지 않는
     * 함수의 이름([neverReturning])도, 값을 좁히는 연산자도 없다. 빈 범위는 끝까지 간다.
     */
    private fun completes(from: Int, to: Int, neverReturning: Set<String>): Boolean {
        val text = masked.substring(from, to)
        return !JUMP_KEYWORD.containsMatchIn(text) && !NARROWING_OPERATOR.containsMatchIn(text) &&
            IDENTIFIER.findAll(text).none { it.value in neverReturning }
    }

    /**
     * [from]의 검사 뒤에 같은 식에서 `||`나 `&&`로 이은 [use]가 그 검사가 좁히지 않은 쪽인지 본다: `call is Child || call(…)`의 뒤쪽은
     * 앞이 거짓일 때만, `call !is Child && call(…)`의 뒤쪽은 앞이 참일 때만 계산한다. 같은 줄, 같은 괄호 안에서만 읽는다.
     */
    private fun skippedBy(from: Int, positive: Boolean, use: Int): Boolean {
        var depth = 0
        var joined = false
        var index = from
        while (index < use) {
            val char = masked[index]
            when (char) {
                '(', '[' -> depth++
                ')', ']' -> if (--depth < 0) return false
                '\n', ';', '{', '}' -> return false
                '-' -> if (masked.getOrNull(index + 1) == '>') return false
                '&', '|' -> if (depth == 0 && masked.getOrNull(index + 1) == char) {
                    // 첫 연산자가 좁히지 않는 쪽이어야 한다. `a !is T && b || call(…)`의 `||` 뒤는 `a`가 `T`일 때도 계산한다.
                    if (if (joined) char == '|' && !positive else (char == '|') != positive) return false
                    joined = true
                    index++
                }
            }
            index++
        }
        return joined
    }

    /**
     * [anchor]에서 좁힌 값이 [use]까지 이어질 수 있는지 본다. 그 사이에 닫힌 블록이 좁히지 않은 흐름과 다시 만나는 것이면([merges])
     * 이어지지 않는다.
     */
    private fun reaches(anchor: Int, use: Int, start: Int, neverReturning: Set<String>): Boolean {
        var open = enclosingOpen(anchor, start)
        while (open >= 0) {
            if (masked[open] == '{') {
                val close = braceEnd(open)
                if (close < open || close >= use) return true
                if (merges(open, close, neverReturning)) return false
            }
            open = enclosingOpen(open, start)
        }
        return true
    }

    /**
     * [open]..[close]의 블록 안에서 좁힌 값이 블록 뒤에서는 좁히지 않은 흐름과 만나는지 본다:
     * - 람다, 지역 함수, 타입의 몸체다. Kotlin은 그 안에서 좁힌 것을 밖으로 내보내지 않는다(`run { require(call is Child) }`).
     * - `for`의 몸체다. 한 번도 돌지 않을 수 있다.
     * - `if`의 가지이고 다른 쪽 가지가 없거나 끝까지 간다([completes]). `try`의 블록이고 바로 뒤의 `catch`가 끝까지 간다.
     * 블록에 `break`·`continue`가 있으면 좁힌 값이 그리로 나갈 수 있어 만난다고 보지 않는다(`for`는 레이블 붙은 것만 밖으로 나간다).
     * `while`·`do`·`finally`·`when`·`init`의 블록은 읽지 않는다.
     */
    private fun merges(open: Int, close: Int, neverReturning: Set<String>): Boolean {
        val block = masked.substring(open, close + 1)
        val contained = !LOOP_JUMP.containsMatchIn(block)
        val before = skipWhitespaceBack(open - 1)
        if (before < 0 || masked.startsWith("->", before - 1)) return false
        if (masked[before] == ')') {
            val head = parenOpen(before).takeIf { it >= 0 } ?: return false
            return when (skipWhitespaceBack(head - 1).let { if (it < 0) "" else wordEndingAt(it) }) {
                "for" -> !LABELED_LOOP_JUMP.containsMatchIn(block)
                "while", "when", "catch" -> false
                "if" -> contained && skipWhitespace(close + 1).let { after ->
                    if (!keywordStartsAt(after, "else")) return@let true
                    val elseStart = skipWhitespace(after + 4)
                    bodyEnd(elseStart)?.let { completes(elseStart, it, neverReturning) } == true
                }
                else -> contained
            }
        }
        return when (wordEndingAt(before)) {
            "finally", "do", "when", "init" -> false
            "try" -> contained && skipWhitespace(close + 1).let { after ->
                if (!masked.startsWith("catch", after)) return@let false
                val handler = masked.indexOf('(', after).takeIf { it >= 0 }?.let { skipWhitespace(balancedEnd(this, it) + 1) } ?: return@let false
                masked.getOrNull(handler) == '{' && braceEnd(handler).let { it > handler && completes(handler + 1, it, neverReturning) }
            }
            "else" -> contained && skipWhitespaceBack(before - 4).let { thenClose ->
                val thenOpen = if (thenClose >= 0 && masked[thenClose] == '}') enclosingOpen(thenClose, 0) else -1
                thenOpen >= 0 && completes(thenOpen + 1, thenClose, neverReturning)
            }
            else -> contained
        }
    }

    /** [close]의 `)`와 짝이 되는 `(`의 위치다. 없으면 -1이다. */
    private fun parenOpen(close: Int): Int {
        var depth = 0
        for (index in close downTo 0) {
            if (masked[index] == ')') depth++ else if (masked[index] == '(' && --depth == 0) return index
        }
        return -1
    }

    /** [from] 앞에서 아직 닫히지 않은 가장 가까운 여는 괄호(`(`, `[`, `{`)의 위치다. [start] 뒤에 없으면 -1이다. */
    private fun enclosingOpen(from: Int, start: Int): Int {
        var depth = 0
        for (index in from - 1 downTo start) when (masked[index]) {
            ')', ']', '}' -> depth++
            '(', '[', '{' -> if (depth == 0) return index else depth--
        }
        return -1
    }

    /** [last]에서 끝나는 낱말이 [keyword]인지 본다. */
    private fun keywordEndsAt(last: Int, keyword: String): Boolean {
        val begin = last - keyword.length + 1
        return begin >= 0 && masked.startsWith(keyword, begin) && masked.getOrNull(begin - 1)?.let(Character::isJavaIdentifierPart) != true
    }

    /** [from]에서 낱말 [keyword]가 시작하는지 본다. */
    private fun keywordStartsAt(from: Int, keyword: String): Boolean =
        masked.startsWith(keyword, from) && masked.getOrNull(from + keyword.length)?.let(Character::isJavaIdentifierPart) != true

    /** [brace]가 `when (…) {`나 `when {`의 몸체를 여는지 본다. */
    private fun opensWhen(brace: Int): Boolean {
        var last = skipWhitespaceBack(brace - 1)
        if (masked.getOrNull(last) == ')') last = skipWhitespaceBack(parenOpen(last) - 1)
        return last >= 0 && keywordEndsAt(last, "when")
    }

    /**
     * [offset]이 람다나 이름 없는 함수 안일 수 없는지 본다 — 그것을 감싸는 중괄호가 모두 타입이나 이름 있는 함수의 몸체이고, [from]
     * 뒤에 적은 이름 없는 함수(`fun Scope<U>.() = …`)가 거기까지 이어질 수 없다. 수신 객체가 있는 람다(`build { … }`,
     * `val block: Scope<U>.() -> Int = { … }`)와 익명 함수는 [implicitReceivers]가 모르는 암시적 수신 객체를 더한다. 어느 중괄호가 그런
     * 람다인지는 가리지 않는다: 제어문과 초기화 블록 안도 람다 안일 수 있다고 본다. 이름 없는 함수의 식 몸체는 그것을 적은 함수(없으면
     * 타입)의 끝까지 이어진다고 본다.
     */
    fun outsideLambdas(from: Int, offset: Int): Boolean {
        val bodies = (types + anonymousTypes).mapTo(HashSet()) { it.bodyStart }
        functions.mapTo(bodies) { it.bodyStart }
        val open = ArrayDeque<Int>()
        for (index in 0 until offset.coerceAtMost(masked.length)) when (masked[index]) {
            '{' -> open.addLast(index)
            '}' -> open.removeLastOrNull()
        }
        val named = functions.mapTo(HashSet()) { it.start }
        val unnamed = KOTLIN_FUN.findAll(masked, from.coerceIn(0, masked.length)).map { it.range.first }.takeWhile { it < offset }
            .filter { it !in named }
        return open.all { it in bodies } && unnamed.none { start ->
            offset <= (enclosingFunctions(start).firstOrNull()?.end ?: memberScopeTypes(start).firstOrNull()?.bodyEnd ?: masked.length)
        }
    }

    /** [start]에 있는 선언 앞에 쓴 수식어들이다. 다음 줄에 쓴 선언의 수식어도 읽고, 사이의 어노테이션은 건너뛴다. */
    fun modifiersBefore(start: Int): String {
        val modifiers = ArrayDeque<String>()
        // Java `@interface`의 `@`는 선언 키워드의 일부다.
        var end = if (masked.getOrNull(start - 1) == '@') start - 1 else start
        while (true) {
            while (end > 0 && masked[end - 1].isWhitespace()) end--
            var from = end
            while (from > 0 && (Character.isJavaIdentifierPart(masked[from - 1]) || masked[from - 1] == '-')) from--
            val word = masked.substring(from, end)
            if (word in DECLARATION_MODIFIERS && masked.getOrNull(from - 1)?.let { it in "@.:=" } != true) { modifiers.addFirst(word); end = from }
            else end = annotationStart(end) ?: break
        }
        return modifiers.joinToString(" ")
    }

    /**
     * [end]에서 끝나는 어노테이션의 `@` 위치다. 어노테이션이 아니면 null이다. 인자·타입 인자 묶음과 이름을 거꾸로 지나 `@`를 찾고, 거기서
     * [annotationEnd]로 다시 읽어 같은 위치에서 끝나는지 확인한다. 이름은 `.`이나 `:`로 이어질 때만 더 읽으므로 앞 선언으로 넘어가지 않는다.
     */
    private fun annotationStart(end: Int): Int? {
        var index = end
        fun skipSpacesBack() { while (index > 0 && masked[index - 1].isWhitespace()) index-- }
        while (index > 0 && masked[index - 1] in ")>]") {
            index = openingBefore(index)
            skipSpacesBack()
        }
        while (index > 0 && masked[index - 1] != '@') {
            val nameEnd = index
            while (index > 0 && (Character.isJavaIdentifierPart(masked[index - 1]) || masked[index - 1] == '`')) index--
            if (masked.getOrNull(index - 1) == '@') break
            // `@field:[A B]`는 묶음 앞에 이름 없이 `:`가 온다.
            if (index == nameEnd && (index == end || masked[index - 1] != ':')) return null
            skipSpacesBack()
            if (masked.getOrNull(index - 1) != '.' && masked.getOrNull(index - 1) != ':') return null
            index--
            skipSpacesBack()
        }
        return (index - 1).takeIf { index in 1 until end && annotationEnd(masked, it, masked.length) == end }
    }

    /** [end] 바로 앞의 닫는 괄호와 짝인 여는 괄호의 위치다. 꺾쇠는 `->`를 세지 않는다. 짝이 없으면 0이다. */
    private fun openingBefore(end: Int): Int {
        val angle = masked[end - 1] == '>'
        var depth = 0
        var index = end
        while (index > 0) {
            index--
            when (masked[index]) {
                ')', ']', '}' -> depth++
                '(', '[', '{' -> depth--
                '>' -> if (angle && masked.getOrNull(index - 1) != '-') depth++
                '<' -> if (angle) depth--
            }
            if (depth == 0) return index
        }
        return 0
    }

    /**
     * [localBinding]이 초기식 있는 `val`·`var`일 때 그 선언이다. 같은 이름을 값을 모르는 모양(매개변수 등)으로 묶은 자리가 더 가까우면 null이다.
     */
    fun localDeclaration(name: String, offset: Int): RouteLocal? = localBinding(name, offset)?.declaration

    /**
     * [offset]에서 보이는 지역 이름 [name]을 묶은 가장 가까운 자리다. [offset]보다 앞서고 그 위치까지 블록이 열려 있는 자리를 안쪽
     * 범위([localScopes])부터 찾는다. 이름 해석은 모두 여기를 거친다 — 따로 찾으면 가까운 람다 매개변수를 지나쳐 바깥 `val`을 고른다.
     * 함수 머리(매개변수 어노테이션·기본값) 안의 위치에서는 몸체의 지역 선언이 보이지 않는다.
     * 지역 클래스나 익명 객체에서는 같은 이름을 멤버와 바깥 함수가 모두 줄 수 있으므로, 바깥 함수의 선언을 찾았거나 찾은 것이 멤버인데 같은
     * 이름의 지역 선언도 보이면 [RouteLocal.isVal]이 거짓이다. 상위 타입 없는 `object {…}`는 물려받는 이름이 없고 지역 이름은 멤버보다
     * 먼저이므로, 그 안에서 캡처한 바깥 `val`은 그대로 둔다.
     *
     * 함수마다 한 번 만든 색인([indexLocals])에서 찾는다. 예전에는 부를 때마다 이름별 정규식을 만들고 파일을 사용 위치까지
     * 복사해 함수 몸체를 다시 훑었다. 그래서 펼침 예산(1만 번)을 다 쓰는 호출 지점 하나가 예산 × 파일 크기만큼 일했다.
     *
     * @return 묶은 자리, 지역 이름이 아니면 null
     */
    fun localBinding(name: String, offset: Int): LocalBinding? {
        val use = offset.coerceAtMost(masked.length)
        localScopes(offset).forEachIndexed { index, scope ->
            val site = lastSite(scope, name, use) { true }
            val isParameter = scope.parameters.any { it.name == name }
            if (site == null && !isParameter) return@forEachIndexed
            if (site == null || !site.initialized) return LocalBinding(null, scope.takeIf { isParameter && (site == null || site.start < it.bodyStart) })
            val local = site.local ?: readLocal(site).also { site.local = it }
            val ambiguous = local.isVal && (index > 0 && memberScopeTypes(offset).any { it.start > scope.start && !isPlainObject(it) } ||
                site.isMember && (index > 0 && hasImplicitReceiver(offset) || declaredByLocalType(name, offset, site.start) ||
                    localScopes(offset).any { outer -> outer.parameters.any { it.name == name } || lastSite(outer, name, use) { !isMember(it) } != null }))
            return LocalBinding(if (ambiguous) local.copy(isVal = false) else local, null)
        }
        return null
    }

    /**
     * [offset]에서 보이는 지역 이름 [name]을 묶은 자리의 위치다([localBinding]과 같은 순서로 찾는다). 값은 읽지 않고, 두 사용 위치의 같은
     * 이름이 같은 변수인지 견줄 때 쓴다. 지역 이름이 아니면(필드 등) null이다.
     */
    fun localSite(name: String, offset: Int): Int? {
        val use = offset.coerceAtMost(masked.length)
        return localScopes(offset).firstNotNullOfOrNull { scope ->
            lastSite(scope, name, use) { true }?.start ?: scope.start.takeIf { scope.parameters.any { it.name == name } }
        }
    }

    /** [scope]의 색인에서 [use] 앞에서 끝나고 그 위치까지 블록이 열려 있는([inScope]와 같은 판정) 마지막 [name] 선언이다. */
    private inline fun lastSite(scope: RouteFunctionDecl, name: String, use: Int, matches: (LocalSite) -> Boolean): LocalSite? =
        localIndexes.getOrPut(scope.start) { indexLocals(scope) }[name]?.lastOrNull { it.end <= use && it.scopeEnd >= use && matches(it) }

    /** 함수 안에 쓴 지역 클래스나 익명 객체의 멤버인지 본다. 색인은 함수 몸체 전체를 훑으므로 멤버도 담는다. */
    private fun isMember(site: LocalSite): Boolean = (types + anonymousTypes).any { it.bodyEnd == site.scopeEnd }

    /** 상위 타입을 쓰지 않은 Kotlin `object {…}`인지 본다. 물려받는 이름이 없다. */
    private fun isPlainObject(type: RouteTypeDecl): Boolean =
        !isJava && type.name.isEmpty() && ':' !in masked.substring(type.start, type.bodyStart)

    /**
     * [offset]을 감싸는 익명 타입이나 함수 안에 쓴 타입 중 [after] 뒤에서 시작한 것이 [name] 속성을 선언하는지 본다. 멤버는 쓰는 위치보다 뒤에
     * 선언해도 보이므로, 앞에서부터 찾는 [localBinding]이 놓친다.
     */
    fun declaredByLocalType(name: String, offset: Int, after: Int = -1): Boolean = memberScopeTypes(offset).any { type ->
        type.start > after && (type.name.isEmpty() || functions.any { type.start in it.start..it.end }) && declaresProperty(type, name)
    }

    /**
     * Kotlin [type]의 몸체 바로 아래에 [name] 속성이 있는지 본다. 그 타입의 메서드 안에 쓴 지역 변수는 멤버가 아니다. 괄호 안도 몸체 바로
     * 아래가 아니다 — 중첩 타입의 주 생성자에 쓴 `data class Item(val call: …)`의 `call`은 `Item`의 속성이다. 타입마다 몸체를 한 번 훑는다.
     */
    fun declaresProperty(type: RouteTypeDecl, name: String): Boolean = !isJava && type.bodyStart >= 0 && name in propertyNames.getOrPut(type.bodyStart) {
        val names = HashSet<String>()
        val heads = PROPERTY_HEAD.matcher(masked).region(type.bodyStart + 1, type.bodyEnd.coerceAtLeast(type.bodyStart + 1))
        var depth = 0
        var cursor = type.bodyStart + 1
        while (heads.find()) {
            while (cursor < heads.start()) when (masked[cursor++]) { '{', '(', '[' -> depth++; '}', ')', ']' -> depth-- }
            if (depth == 0) names += heads.group(1).removeSurrounding("`")
        }
        names
    }

    /** 초기식 있는 [site]를 읽는다. 직접 쓴 getter가 있으면 읽는 값이 초기식이 아니므로 `val`로 보지 않는다. */
    private fun readLocal(site: LocalSite): RouteLocal {
        site.isMember = isMember(site)
        val start = skipWhitespace(site.end)
        val end = statementEnd(site.end).coerceAtLeast(start)
        return RouteLocal(site.isVal && !hasGetter(start, end), code.substring(start, end).trim(), site.start, start)
    }

    /**
     * [start]에서 [end]까지가 초기식인 속성에 직접 쓴 getter가 있는지 본다. 지역 변수 다음 줄의 함수 호출 `get(path)`은 접근자가 아니므로
     * 괄호가 비고 몸체가 이어지는 모양만 센다. 초기식 안의 `object : T { val x get() = … }`는 그 속성의 getter가 아니다.
     */
    private fun hasGetter(start: Int, end: Int): Boolean {
        if (customGetter(end)?.let { SAME_LINE_GETTER.matchAt(masked, it) } != null) return true
        val getters = SAME_LINE_GETTER.toPattern().matcher(masked).region(start, end)
        var depth = 0
        var cursor = start
        while (getters.find()) {
            while (cursor < getters.start()) when (masked[cursor++]) { '(', '[', '{' -> depth++; ')', ']', '}' -> depth-- }
            if (depth == 0) return true
        }
        return false
    }

    /**
     * [function] 몸체의 지역 선언을 한 번 훑어 모은다. 예전에 이름마다 만들던 정규식
     * `\b(val|var)\s+NAME\b\s*(?::[^=\n]+)?=(?!=)`과 같은 선언을 고른다. 머리(`val NAME`)를 먼저 찾고 그 자리에서 꼬리를 맞춰 본다.
     * 같은 이름의 앞 선언 범위 안에서 시작한 머리는 그 정규식의 겹치지 않는 찾기처럼 건너뛴다. [bindings]의 자리와 함수 안에 쓴 타입의
     * 주 생성자 매개변수도 함께 넣어, 더 가까운 이름을 지나쳐 바깥 `val`을 고르지 않게 한다.
     *
     * 함수 밖은 훑지 않는다. 경계는 투명하게 둬서 `\b`·`(?!=)`가 함수 경계 너머 문자를 원문 그대로 본다. 예전 구현은 사용
     * 위치에서 잘라 낸 끝을 입력 끝으로 봤으므로 `x ==`의 둘째 `=`에서 묻는 경우만 다르다. 해석기가 묻는 위치는 식의 시작이라
     * 그런 위치가 없다.
     */
    private fun indexLocals(function: RouteFunctionDecl): Map<String, List<LocalSite>> {
        // 사용 위치는 함수 끝을 넘지 않으므로, 함수 끝 뒤에서 끝나는 선언은 어느 사용 위치보다도 앞서지 않는다.
        val limit = (function.end + 1).coerceAtMost(masked.length)
        val searchStart = function.bodyStart.coerceAtLeast(function.start).coerceAtMost(limit)
        val heads = LOCAL_HEAD.matcher(masked).region(searchStart, limit).useTransparentBounds(true)
        val tail = LOCAL_TAIL.matcher(masked).useTransparentBounds(true)
        val constructors = if (isJava) emptyList() else types.filter { it.start in searchStart until limit }.mapNotNull(::localConstructor)
        val sites = constructors.flatMapTo(mutableListOf()) { it.parameters }
        val lastEnd = HashMap<String, Int>()
        while (heads.find()) {
            val name = heads.group(2)
            if (heads.start() < (lastEnd[name] ?: 0)) continue
            // 주 생성자 괄호 안의 선언은 기본값이 있어도 바깥 함수의 지역 선언이 아니다.
            val constructor = constructors.lastOrNull { heads.start() in it.range }
            if (constructor != null) { sites += LocalSite.unread(name, heads.start(2), constructor.end); continue }
            tail.region(heads.end(), limit)
            if (!tail.lookingAt()) continue
            sites += LocalSite(name, heads.start(), tail.end(), heads.group(1) == "val").apply { scopeEnd = conditionEnd(heads.start()) ?: Int.MAX_VALUE }
            lastEnd[name] = tail.end()
        }
        bindings(function).values.flatten().mapTo(sites) { site ->
            site.apply { constructors.lastOrNull { start in it.range }?.let { scopeEnd = minOf(scopeEnd, it.end) } }
        }
        sites.sortBy { it.start }
        closeScopes(sites, limit)
        return sites.groupBy { it.name }
    }

    /** `when (val x = …)`의 [head]면 그 `when` 몸체의 끝이다. 아니면 null이다. */
    private fun conditionEnd(head: Int): Int? {
        fun previous(from: Int): Int { var index = from; while (index >= 0 && masked[index].isWhitespace()) index--; return index }
        val open = previous(head - 1).takeIf { masked.getOrNull(it) == '(' } ?: return null
        val word = previous(open - 1) - 3
        return if (masked.startsWith("when", word) && masked.getOrNull(word - 1)?.let(Character::isJavaIdentifierPart) != true) headBodyEnd(open) else null
    }

    /** 함수 안에 쓴 [type]의 주 생성자 괄호와 그 매개변수들이다. 매개변수는 그 타입 안에서만 보인다. 주 생성자가 없으면 null이다. */
    private fun localConstructor(type: RouteTypeDecl): LocalConstructor? {
        val open = primaryConstructorOpen(masked, type) ?: return null
        val close = balancedEnd(this, open).takeIf { it > open } ?: return null
        val end = maxOf(type.bodyEnd, type.headerEnd)
        return LocalConstructor(open..close, end, declaredParameters(open).map { LocalSite.unread(it.name, open, end) })
    }

    /** [open]에서 여는 Kotlin 매개변수 목록이다. 읽지 못한 매개변수(타입 없는 setter 매개변수 포함)는 그 안의 이름을 모두 묶은 것으로 본다. */
    private fun declaredParameters(open: Int): List<RouteParameter> =
        callArguments(masked, open, balancedEnd(this, open).coerceAtLeast(open + 1)).flatMap { text ->
            kotlinParameter(text)?.let(::listOf) ?: IDENTIFIER.findAll(withoutAnnotations(text)).map { RouteParameter(it.value, "") }.toList()
        }

    /**
     * 선언마다 그 선언을 감싼 블록을 닫는 `}`의 위치([LocalSite.scopeEnd])를 한 번의 전진 스캔으로 정한다. [inScope]처럼 선언
     * 위치부터 센 깊이가 0 아래로 내려가는 첫 `}`다. 사용 위치마다 선언부터 다시 세면 같은 이름 선언이 많은 함수에서 그 수 ×
     * 함수 크기가 된다. [limit] 전에 닫히지 않은 선언은 [Int.MAX_VALUE]로 두며, 함수 안의 어느 사용 위치에서도 열려 있다. 더 일찍 끝나는
     * 것을 이미 아는 자리(반복 변수 등)는 그대로 둔다.
     */
    private fun closeScopes(sites: List<LocalSite>, limit: Int) {
        if (sites.isEmpty()) return
        // 아직 닫히지 않은 선언 번호와 그 선언의 깊이다. 깊이는 아래에서 위로 줄지 않으므로 닫히는 선언은 늘 맨 위에 있다.
        val pending = IntArray(sites.size)
        val depths = IntArray(sites.size)
        var size = 0
        var depth = 0
        var next = 0
        for (index in sites[0].start until limit) {
            while (next < sites.size && sites[next].start == index) {
                depths[next] = depth
                pending[size++] = next++
            }
            when (masked[index]) {
                '{' -> depth++
                '}' -> {
                    while (size > 0 && depths[pending[size - 1]] == depth) sites[pending[--size]].let { it.scopeEnd = minOf(it.scopeEnd, index) }
                    depth--
                }
            }
        }
    }

    /** 선언 위치의 블록이 사용 위치까지 닫히지 않았는지 본다. */
    fun inScope(declaration: Int, use: Int): Boolean {
        var depth = 0
        for (index in declaration until use.coerceAtMost(masked.length)) {
            when (masked[index]) {
                '{' -> depth++
                '}' -> { depth--; if (depth < 0) return false }
            }
        }
        return true
    }

    /**
     * 초기식·인자 식의 끝을 찾는다. 괄호 깊이 0의 줄바꿈에서 앞 줄이 연산자로 끝나지 않고 다음 줄이
     * 연산자·멤버 접근으로 시작하지 않으면 식이 끝난다.
     */
    fun statementEnd(start: Int): Int {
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

    /**
     * 줄바꿈 뒤에도 식이 이어지는지 본다. 앞뒤 공백은 위치로 건너뛴다 — 줄바꿈마다 파일 앞뒤를 복사하면 상수가 많은 파일에서
     * 비용이 상수 수 × 파일 크기가 된다. 공백 판정은 `trimEnd`·`trimStart`와 같은 [Char.isWhitespace]다.
     */
    private fun continuesAfter(newline: Int): Boolean {
        var before = newline - 1
        while (before >= 0 && masked[before].isWhitespace()) before--
        if (before < 0 || masked[before] in CONTINUATION_END) return true
        return startsContinuation(skipWhitespace(newline + 1))
    }

    /** [after]에서 시작하는 줄이 앞 줄의 식을 잇는 연산자·멤버 접근으로 시작하는지 본다. */
    private fun startsContinuation(after: Int): Boolean =
        masked.startsWith("?.", after) || masked.startsWith("?:", after) || masked.getOrNull(after)?.let { it in CONTINUATION_START } == true

    /**
     * [last]의 문자가 [CONTINUATION_END]에 있어도 피연산자를 기다리는 연산자가 아니라 식의 끝인지 본다 — 후위 `!!`·`++`·`--`, 타입 인자를
     * 닫는 `>`(`value is List<*>`), Kotlin의 nullable 표기 `?`(`x as String?`)다. 이것을 미완성 연산자로 읽으면 다음 줄의 `return`이 앞
     * 식에 붙는다. [expressionContinuesAfter]만 쓴다. [statementEnd]는 예전 판정([continuesAfter]) 그대로다 — 거기서 길게 읽은 초기식은 값을
     * 모르는 식으로 남을 뿐 다른 문장을 지우지 않는다.
     */
    private fun endsOperand(last: Int): Boolean = when (masked[last]) {
        '!' -> masked.getOrNull(last - 1) == '!'
        '+', '-' -> masked.getOrNull(last - 1) == masked[last]
        '>' -> typeArgumentsOpen(last) >= 0
        '?' -> !isJava
        else -> false
    }

    /**
     * [close]의 `>`가 타입 인자 목록을 닫으면 짝이 되는 `<`의 위치다. 아니면 -1이다. 짝이 되는 `<`까지 타입 인자에 쓰는 문자만 있고 그
     * `<` 앞에 이름이 올 때다 — 이름, `.`, `,`, `?`, 한 자리를 혼자 차지한 `*`, `@`(타입 어노테이션), 공백과 줄바꿈(`Map<\n*,\n*\n>`), 함수 타입의 괄호와
     * 화살표(`List<() -> String>`), 그 괄호 안의 매개변수 이름 뒤 `:`(`List<(id: Int) -> String>`)다. 이름과 `<` 사이에는 공백이 올 수
     * 있다(`List <*>`).
     *
     * 괄호는 타입 표기의 것만 받는다([typeParenthesisOpen]) — 함수 타입의 매개변수 목록, 함수 타입을 감싼 괄호, 타입 하나를 묶은
     * 괄호(`Map<String, (Int)>`), 타입 어노테이션의 인자(`List<@Tag(1) String>`)다. 어노테이션의 인자는 식이라 읽지 않고 건너뛴다. 그
     * 밖의 괄호는 함수 호출이다: `a < min(), b >`와 `a < maxOf(a, b), b >`는 비교 둘이다.
     *
     * 비교는 아니다: `a < b && c >`는 `&`에서, `x = left >`는 `<`를 만나기 전에, `if (a < b) x else y >`는 짝 없는 `)`에서, `low < 1,
     * high >`는 수 리터럴에서 걸린다. [close] 자신이 화살표(`->`)의 `>`여도 아니다. 이름만 쉼표로 이은 `f(a < b, c > d)`는 컴파일러도
     * 타입 인자로 읽는다(비교 둘로 컴파일되지 않는다).
     */
    internal fun typeArgumentsOpen(close: Int): Int {
        if (masked.getOrNull(close) != '>' || masked.getOrNull(close - 1) == '-') return -1
        var angles = 0
        var parentheses = 0
        var index = close
        while (index >= 0) {
            val character = masked[index]
            when {
                // 타입 인자 안의 `->`는 함수 타입의 화살표다. 꺾쇠로 세지 않는다.
                character == '>' -> if (masked.getOrNull(index - 1) == '-') index-- else angles++
                character == '<' -> if (--angles == 0) {
                    var name = index - 1
                    while (name >= 0 && masked[name].isWhitespace()) name--
                    return if (parentheses == 0 && name >= 0 && Character.isJavaIdentifierPart(masked[name])) index else -1
                }
                character == ')' -> {
                    val open = typeParenthesisOpen(index)
                    when {
                        open < 0 -> return -1
                        isAnnotationArguments(open) -> index = open
                        else -> parentheses++
                    }
                }
                character == '(' -> if (--parentheses < 0) return -1
                // 함수 타입의 매개변수 이름(`(id: Int) -> String`)이다. `?:`와 `::`는 타입 표기가 아니라 식이다.
                character == ':' -> if (parentheses == 0 || masked.getOrNull(index - 1).let { it == '?' || it == ':' } || masked.getOrNull(index + 1) == ':') return -1
                // 숫자로 시작하는 토큰은 타입 이름이 아니라 수 리터럴이다.
                character.isDigit() -> if (masked.getOrNull(index - 1)?.let(Character::isJavaIdentifierPart) != true) return -1
                // 별표 프로젝션은 타입 인자 한 자리를 혼자 차지한다(`<*>`, `<String, *>`). 그 밖의 `*`는 곱셈이다(`a < (b * scale), b >`).
                character == '*' -> {
                    val before = masked.getOrNull(skipWhitespaceBack(index - 1))
                    val after = masked.getOrNull(skipWhitespace(index + 1))
                    if (before != '<' && before != ',' || after != '>' && after != ',') return -1
                }
                // 이름 둘이 공백만 두고 이어지면 중위 호출이다(`a < scale out b, b >`). 앞 이름이 수식어나 어노테이션일 때만 타입이다.
                Character.isJavaIdentifierPart(character) -> if (followsOperand(index)) return -1
                // 라벨의 `@`는 타입 어노테이션이 아니라 식이다(`a < this@Bounds.limit, b >`).
                character == '@' -> if (!startsAnnotation(index)) return -1
                character.isWhitespace() || character in ".,?" -> Unit
                else -> return -1
            }
            index--
        }
        return -1
    }

    /**
     * [close]의 `)`가 타입 표기의 괄호를 닫으면 짝이 되는 `(`의 위치다. 아니면 -1이다. 타입 표기의 괄호는 넷이다 — 화살표가 뒤따르는
     * 함수 타입의 매개변수 목록(`(Int) -> String`), 함수 타입을 감싼 괄호(`((Int) -> String)?`), 타입 어노테이션의 인자(`@Tag(1)`),
     * 타입이 시작할 자리에서 타입 하나를 묶은 괄호(`Map<String, (Int)>`, `(Int).(String) -> String`의 수신 타입)다. 이름 뒤에 붙은 그
     * 밖의 괄호(`min()`, `maxOf(a, b)`)는 함수 호출이고 타입 표기가 아니다.
     */
    private fun typeParenthesisOpen(close: Int): Int {
        val open = parenthesisOpen(close)
        if (open < 0) return -1
        val type = masked.startsWith("->", skipWhitespace(close + 1)) || "->" in masked.substring(open, close) ||
            isAnnotationArguments(open) || startsType(open)
        return if (type) open else -1
    }

    /** [close]의 `)`와 짝이 되는 `(`의 위치다. 짝이 없으면 -1이다. */
    private fun parenthesisOpen(close: Int): Int {
        var depth = 0
        for (open in close downTo 0) when (masked[open]) {
            ')' -> depth++
            '(' -> if (--depth == 0) return open
        }
        return -1
    }

    /**
     * [open]의 `(`가 타입이 시작할 수 있는 자리에 있는지 본다 — 타입 인자 목록의 `<`와 `,` 뒤, 함수 타입의 `(`·`:`·`->` 뒤, 변성 표기
     * `in`·`out` 뒤, 인자를 쓴 타입 어노테이션 뒤다(`@Tag(1) (Int)`). 그 밖의 이름 뒤는 함수 호출이다. 변성 표기는 타입 인자 한
     * 자리의 맨 앞에만 온다(`List<out (Int)>`) — 다른 식 뒤의 `out`·`in`은 호출이나 연산자다(`scale.out()`, `x in (list)`).
     */
    private fun startsType(open: Int): Boolean {
        val before = skipWhitespaceBack(open - 1)
        if (before < 0) return false
        return when (val character = masked[before]) {
            '<', ',', ':', '(' -> true
            '>' -> masked.getOrNull(before - 1) == '-'
            ')' -> parenthesisOpen(before).let { it >= 0 && isAnnotationArguments(it) }
            else -> {
                if (!Character.isJavaIdentifierPart(character)) return false
                val word = wordEndingAt(before)
                word in VARIANCE_KEYWORDS && masked.getOrNull(skipWhitespaceBack(before - word.length)).let { it == '<' || it == ',' }
            }
        }
    }

    /**
     * [start]에서 시작하는 이름 앞에 공백만 두고 식의 이름이 오는지 본다(`scale out b`의 `out`, `scale shl b`의 `shl`). 타입 인자 안에서
     * 이름 앞에 올 수 있는 이름은 수식어([TYPE_PREFIX_WORDS]: `out Int`, `suspend Site.() -> Unit`)와 타입 어노테이션(`@Tag String`)뿐이다.
     */
    private fun followsOperand(start: Int): Boolean {
        val before = skipWhitespaceBack(start - 1)
        if (before < 0 || before == start - 1 || !Character.isJavaIdentifierPart(masked[before])) return false
        val word = wordEndingAt(before)
        return word !in TYPE_PREFIX_WORDS && !isAnnotationName(before)
    }

    /** [open]의 `(`가 어노테이션의 인자 목록을 여는지 본다 — 앞이 `@`로 시작하는 이름이다(`@Tag(`, `@pkg.Tag (`, `@Tag /* 주석 */ (`). */
    private fun isAnnotationArguments(open: Int): Boolean = isAnnotationName(skipWhitespaceBack(open - 1))

    /**
     * [end]에서 끝나는 이름이 `@`로 시작하는 어노테이션 이름인지 본다. 한정한 이름은 점 양쪽에 공백이나 주석을 둘 수 있다(`@app. Tag`,
     * `@app .Tag`, `@app. /* 주석 */ Tag`). 점 없이 이어진 이름은 다른 낱말이고(`scale out`), 라벨의 `@`는 어노테이션이 아니다
     * ([startsAnnotation]).
     */
    private fun isAnnotationName(end: Int): Boolean {
        var index = end
        while (index >= 0 && Character.isJavaIdentifierPart(masked[index])) {
            index -= wordEndingAt(index).length
            if (masked.getOrNull(index) == '@') return startsAnnotation(index)
            index = skipWhitespaceBack(index)
            if (masked.getOrNull(index) != '.') return false
            index = skipWhitespaceBack(index - 1)
        }
        return false
    }

    /**
     * [at]의 `@`가 어노테이션을 여는지 본다. 이름에 붙여 쓴 `@`는 라벨이다(`this@Bounds.min()`, `return@use`). 그 이름이 앞선 어노테이션의
     * 이름이면 어노테이션을 붙여 쓴 것이다(`@Tag@Label Int`, `@app.Tag@app.Label Int`).
     */
    private fun startsAnnotation(at: Int): Boolean =
        masked.getOrNull(at - 1)?.let(Character::isJavaIdentifierPart) != true || isAnnotationName(at - 1)

    /** [from]에서 거꾸로 공백(주석은 [masked]에서 공백이다)을 건너뛴 첫 위치다. 처음까지 공백이면 -1이다. */
    private fun skipWhitespaceBack(from: Int): Int {
        var index = from
        while (index >= 0 && masked[index].isWhitespace()) index--
        return index
    }

    /** [end]에서 끝나는 이름 하나다. */
    private fun wordEndingAt(end: Int): String {
        var start = end
        while (start > 0 && Character.isJavaIdentifierPart(masked[start - 1])) start--
        return masked.substring(start, end + 1)
    }

    /** [from]부터 공백([Char.isWhitespace])을 건너뛴 첫 위치다. 끝까지 공백이면 [masked]의 길이다. */
    private fun skipWhitespace(from: Int): Int {
        var index = from
        while (index < masked.length && masked[index].isWhitespace()) index++
        return index
    }

    /**
     * 초기식이 [from]에서 끝난 속성에 직접 쓴 getter의 위치다. 기본 getter면 null이다. getter가 있으면 읽는 값은 초기식이 아니라 getter의
     * 결과다. 초기식과 getter 사이에는 `;`, 어노테이션, 수식어가 올 수 있다.
     */
    fun customGetter(from: Int): Int? {
        var index = from
        while (true) {
            while (index < masked.length && (masked[index].isWhitespace() || masked[index] == ';')) index++
            index = if (masked.getOrNull(index) == '@') annotationEnd(masked, index, masked.length)
            else ACCESSOR_MODIFIER.matchAt(masked, index)?.let { it.range.last + 1 } ?: break
        }
        return index.takeIf { GETTER.matchAt(masked, it) != null }
    }

    /** [offsets] 각각을 감싸는 괄호·중괄호의 깊이다. 파일을 한 번만 훑는다. */
    fun nestingDepths(offsets: Collection<Int>): Map<Int, Int> {
        val result = HashMap<Int, Int>()
        var depth = 0
        var cursor = 0
        for (offset in offsets.toSortedSet()) {
            while (cursor < offset.coerceAtMost(masked.length)) {
                when (masked[cursor++]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                }
            }
            result[offset] = depth
        }
        return result
    }

    /** [end] 앞에서 끝나는 멤버 접근 사슬(`Retrofit.Builder().client(x)`)의 원문이다. */
    private fun chainBefore(end: Int): String {
        var start = end
        while (start > 0) {
            var before = start - 1
            while (before >= 0 && masked[before].isWhitespace()) before--
            val character = masked.getOrNull(before) ?: break
            start = when {
                character == ')' || character == '}' || character == ']' -> {
                    var depth = 0
                    while (before >= 0) {
                        if (masked[before] in ")}]") depth++ else if (masked[before] in "({[" && --depth == 0) break
                        before--
                    }
                    before.coerceAtLeast(0)
                }
                character == '.' || Character.isJavaIdentifierPart(character) && (before + 1 == start || masked.getOrNull(start) in CHAIN_LINK) -> before
                else -> break
            }
        }
        return masked.substring(start, end)
    }

    private fun collectMemberScopes(): List<RouteFunctionDecl> {
        val bodies = java.util.BitSet().apply { types.forEach { if (it.bodyStart >= 0) set(it.bodyStart) } }
        val functionStarts = java.util.BitSet().apply { functions.forEach { set(it.start) } }
        val scopes = mutableListOf<RouteFunctionDecl>()
        // 타입 몸체마다 지금 읽는 멤버 하나다. 함수와 타입 선언인 멤버는 이미 모델에 있으므로 건너뛴다.
        val open = ArrayDeque<MemberScan>().apply { addLast(MemberScan(0)) }
        fun finish(end: Int) {
            val member = open.removeLast()
            if (!member.modeled) memberScope(member, end)?.let { scopes += it }
            open.addLast(MemberScan(end + 1))
        }
        for (index in masked.indices) {
            val member = open.last()
            if (member.depth == 0 && functionStarts[index]) member.modeled = true
            when (masked[index]) {
                '(', '[' -> member.depth++
                ')', ']' -> member.depth--
                '{' -> if (bodies[index]) {
                    if (member.depth == 0) member.modeled = true
                    open.addLast(MemberScan(index + 1))
                } else {
                    member.depth++
                    if (member.brace < 0) member.brace = index
                }
                '}' -> {
                    if (member.depth > 0) member.depth-- else if (open.size > 1) { finish(index); open.removeLast() }
                    // Java 멤버는 줄바꿈이 아니라 `;`나 몸체의 끝에서 끝난다.
                    if (isJava && open.last().depth == 0 && masked.getOrNull(skipWhitespace(index + 1))?.let { it in JAVA_MEMBER_CONTINUES } != true) finish(index)
                }
                ';' -> if (member.depth == 0) finish(index)
                '\n' -> if (!isJava && member.depth == 0 && !continuesAfter(index) && masked.getOrNull(skipWhitespace(index + 1)) != '{') finish(index)
            }
        }
        finish(masked.length)
        return scopes
    }

    /**
     * 멤버 하나의 지역 범위다. 이름을 묶는 자리가 없으면 null이다. Kotlin은 보조 생성자·setter·백틱 이름 함수의 매개변수나 첫 중괄호에서
     * 시작한다 — 그 앞에 있는 속성 자신의 이름은 지역 이름이 아니다. Java는 [JAVA_BINDINGS]가 생성자 매개변수도 읽는다.
     */
    private fun memberScope(member: MemberScan, end: Int): RouteFunctionDecl? {
        val lists = if (isJava) emptyList() else PARAMETERIZED_MEMBER.findAll(masked.substring(member.start, end)).map { member.start + it.range.last }.toList()
        val start = listOfNotNull(lists.firstOrNull(), member.brace.takeIf { it >= 0 }).minOrNull()?.let { if (isJava) member.start else it } ?: return null
        val parameters = lists.flatMap(::declaredParameters)
        return RouteFunctionDecl("", start, start, end, parameters)
    }

    private fun collectAnonymousTypes(): List<RouteTypeDecl> {
        fun declaration(start: Int, body: Int): RouteTypeDecl? =
            if (masked.getOrNull(body) == '{') RouteTypeDecl("", start, body, braceEnd(body).let { if (it < 0) masked.length else it }) else null
        if (!isJava) {
            // 이름 없는 동반 객체는 이미 [types]에 있다.
            return ANONYMOUS_OBJECT.findAll(masked).filterNot { COMPANION_BEFORE.containsMatchIn(modifiersBefore(it.range.first)) }
                .mapNotNull { declaration(it.range.first, typeHeader(it.range.last + 1).first) }.toList()
        }
        return JAVA_CONSTRUCTION.findAll(masked).mapNotNull { match ->
            balancedEnd(this, match.range.last).takeIf { it > 0 }?.let { declaration(match.range.first, skipWhitespace(it + 1)) }
        }.toList()
    }

    private fun collectTypes(): List<RouteTypeDecl> {
        val result = mutableListOf<RouteTypeDecl>()
        (if (isJava) JAVA_TYPE_DECL else TYPE_DECL).findAll(masked).forEach { match ->
            val name = match.groupValues[2].ifEmpty { "Companion" }
            val (bodyStart, headerEnd) = typeHeader(match.range.last + 1)
            val companion = match.groupValues[2].isEmpty() || (match.groupValues[1] == "object" && COMPANION_BEFORE.containsMatchIn(modifiersBefore(match.range.first)))
            result += RouteTypeDecl(name, match.range.first, bodyStart, if (bodyStart >= 0) braceEnd(bodyStart) else -1, headerEnd, companion)
        }
        return result
    }

    /**
     * 타입 머리 뒤 몸체 `{` 위치를 찾는다 — 괄호 밖 줄바꿈에서 이어지지 않으면 몸체 없는 선언이다.
     * 꺾쇠는 괄호 밖에서만 센다. 생성자 안의 `->`나 비교 연산을 닫는 꺾쇠로 세면 `(val f: () -> Unit = {})`에서 머리가 일찍 끝난다.
     */
    private fun typeHeader(from: Int): Pair<Int, Int> {
        var parentheses = 0
        var angles = 0
        var index = from
        while (index < masked.length) {
            val outside = parentheses <= 0 && angles <= 0
            when (masked[index]) {
                '(' -> parentheses++
                ')' -> parentheses--
                '<' -> if (parentheses <= 0) angles++
                '>' -> if (parentheses <= 0 && masked[index - 1] != '-') angles--
                '{' -> if (outside) return index to index
                ';', '}', '=' -> if (outside) return -1 to index
                '\n' -> if (outside && !typeHeaderContinues(index)) return -1 to index
            }
            index++
        }
        return -1 to masked.length
    }

    private fun typeHeaderContinues(newline: Int): Boolean {
        // Java 타입 머리는 `{`에서만 끝난다.
        if (isJava) return true
        var before = newline - 1
        while (before >= 0 && masked[before].isWhitespace()) before--
        var after = newline + 1
        while (after < masked.length && masked[after].isWhitespace()) after++
        return masked.getOrNull(before) in setOf(':', ',', '.') || masked.getOrNull(after) in setOf('{', ':', ',', '.', '(', '<') ||
            HEADER_KEYWORD.matchAt(masked, after) != null || DELEGATION_END.containsMatchIn(masked.substring((before - 2).coerceAtLeast(0), before + 1)) ||
            PRIMARY_CONSTRUCTOR.matchAt(masked, after) != null || masked.getOrNull(after) == '@' && constructorAfterAnnotations(after)
    }

    /** sibling annotation을 타입 header로 삼지 않고 bounded annotation chain 뒤 constructor만 확인한다. */
    private fun constructorAfterAnnotations(from: Int): Boolean {
        val limit = maximumParameterChars?.let { (from + it).coerceAtMost(masked.length) } ?: masked.length
        var cursor = from
        while (cursor < limit && masked[cursor] == '@') {
            val end = annotationEnd(masked, cursor, limit)
            if (end == cursor + 1) { parameterScanIncomplete = true; return false }
            cursor = end
            while (cursor < limit && masked[cursor].isWhitespace()) cursor++
        }
        if (cursor >= limit) { parameterScanIncomplete = true; return false }
        return PRIMARY_CONSTRUCTOR.matchAt(masked, cursor) != null
    }

    private fun collectKotlinFunctions(): List<RouteFunctionDecl> {
        val matches = KOTLIN_FUN.findAll(masked).toList()
        val local = statementPositions(matches.map { it.range.first })
        localFunctions += local
        return matches.mapNotNull { match -> kotlinFunction(match, match.range.first in local) }
    }

    /**
     * [offsets] 중 문장이 오는 자리(함수 몸체, 람다, 초기화 블록, 접근자 몸체)에 있는 것들이다 — 가장 안쪽 중괄호가 타입 몸체가 아니다. 거기에
     * 선언한 함수 뒤에는 선언이 아닌 문장이 올 수 있다.
     */
    private fun statementPositions(offsets: List<Int>): Set<Int> {
        if (offsets.isEmpty()) return emptySet()
        val typeBodies = (types + anonymousTypes).mapTo(HashSet()) { it.bodyStart }
        val result = HashSet<Int>()
        val open = ArrayDeque<Int>()
        var next = 0
        for (index in masked.indices) {
            if (next == offsets.size) break
            if (index == offsets[next]) {
                if (open.lastOrNull()?.let { it !in typeBodies } == true) result += index
                next++
            }
            when (masked[index]) {
                '{' -> open.addLast(index)
                '}' -> open.removeLastOrNull()
            }
        }
        return result
    }

    /**
     * `fun` 뒤 [from]에서 시작하는 함수 머리의 매개변수 목록을 여는 `(`의 위치다. 수신 타입의 괄호는 건너뛴다 — 타입 인자 안의
     * 괄호(`fun List<(String)>.invoke(…)`)와, 닫는 괄호 뒤에 `.`이나 `?.`이 오는 묶음 괄호(`fun (String).invoke(…)`)다. 그런 머리가
     * 아니면 첫 `(`다.
     */
    internal fun functionParameterListOpen(from: Int): Int? {
        var angles = 0
        var index = from
        while (index < masked.length && masked[index] !in "{}=;") {
            when (masked[index]) {
                '<' -> angles++
                '>' -> if (masked[index - 1] != '-') angles--
                '(' -> {
                    val close = balancedEnd(this, index)
                    val after = skipWhitespace(close + 1).let { if (masked.getOrNull(it) == '?') skipWhitespace(it + 1) else it }
                    if (close < index || angles <= 0 && masked.getOrNull(after) != '.') return index
                    index = close
                }
            }
            index++
        }
        return masked.indexOf('(', from).takeIf { it >= 0 }
    }

    /** `fun` 하나를 함수 선언으로 읽는다. [local]은 [statementPositions]의 자리다. */
    private fun kotlinFunction(match: MatchResult, local: Boolean): RouteFunctionDecl? {
        val open = functionParameterListOpen(match.range.last + 1) ?: return null
        // `fun interface`처럼 함수 머리가 아닌 `fun`은 이름과 `(` 사이 모양으로 걸러낸다.
        val header = masked.substring(match.range.last + 1, open)
        if (!FUN_HEADER.matches(headerShape(header))) return null
        val name = FUN_NAME_TAIL.find(header.trimEnd())?.value ?: return null
        val close = parameterEnd(open).takeIf { it > open } ?: return null
        val parameters = callArguments(this, open, close).mapNotNull(::kotlinParameter)
        val (bodyStart, end) = kotlinBody(close + 1, local)
        val receiver = header.trimEnd().removeSuffix(name).trimEnd()
        val isExtension = receiver.endsWith('.')
        // 수신 타입이 함수 타입인 확장 함수(`fun (() -> String).invoke(…)`)는 읽지 않는다 — 함수 타입이 아닌 값을 받지 않는다. `invoke`만
        // 따로 둔다([functionReceiverInvokes]).
        if (isExtension && isFunctionReceiver(receiver.removeSuffix(".").trim())) {
            if (name == "invoke") functionInvokes += RouteFunctionDecl(name, match.range.first, bodyStart, end, parameters, isExtension = true)
            return null
        }
        val receiverType = if (isExtension) extensionReceiverType(receiver.removeSuffix("."), match.range.first) else null
        return RouteFunctionDecl(name, match.range.first, bodyStart, end, parameters, isExtension, receiverType?.first, receiverType?.second.orEmpty())
    }

    /**
     * 함수 머리에서 꺾쇠와 괄호 안을 비운 모양이다(` <T : () -> String> Map<String, T>.invoke` → ` <> Map<>.invoke`). 타입 매개변수
     * 목록과 수신 타입의 그 안은 타입 표기라 화살표, 탭, 줄바꿈, 매개변수 이름이 올 수 있어 [FUN_HEADER]로 보지 않는다.
     */
    private fun headerShape(header: String): String {
        val shape = StringBuilder()
        var depth = 0
        for (index in header.indices) {
            val character = header[index]
            if (character == ')' || character == '>' && header.getOrNull(index - 1) != '-') depth--
            if (depth <= 0) shape.append(character)
            if (character == '<' || character == '(') depth++
        }
        return shape.toString()
    }

    /**
     * 확장 함수 머리의 수신 타입 표기 [text]가 함수 타입인지 본다 — 함수 타입 표기이거나(`(() -> String)`), 함수 타입을 상한으로 둔 자기
     * 타입 매개변수다(`<T : () -> String> T`).
     */
    private fun isFunctionReceiver(text: String): Boolean {
        val end = if (text.startsWith("<")) angleEnd(text, 0) + 1 else 0
        val rest = text.substring(end)
        return isFunctionType(rest) || typeParameters(text.substring(0, end)).any { (name, bound) -> name == plainTypeName(rest) && isFunctionType(bound) }
    }

    /** 타입 매개변수 목록 원문(`<T : Bound, reified R>`)에 적은 (이름, 상한 원문)들이다. 상한이 없으면 빈 문자열이다. */
    private fun typeParameters(list: String): List<Pair<String, String>> = typeArgumentTexts("T$list").map { parameter ->
        IDENTIFIER.findAll(parameter.substringBefore(':')).lastOrNull()?.value.orEmpty() to parameter.substringAfter(':', "").trim()
    }

    /**
     * 확장 함수 머리에서 이름 앞에 쓴 수신 타입의 이름과 타입 인자 원문들이다(`<T> pkg.Site<T>?` → `pkg.Site`, `*`). 함수 타입, 자기 타입
     * 매개변수, 읽지 못한 모양이면 null이다 — 수신 객체가 어떤 속성을 주는지 모른다. 타입 인자에 쓴 타입 매개변수는 그 자리가 받는
     * 타입으로 바꾼다([withTypeParameterBounds]). 함수 자신의 것과, [start]에서 보이는 감싸는 타입의 것이다([enclosingTypeParameters]) —
     * `class Scope<R>` 안의 `fun Map<String, R>.invoke`는 `Scope<() -> Int>`에서 `Map<String, () -> Int>`를 받는다. 같은 이름이면 함수
     * 자신의 것이 먼저다. 감싸는 타입의 것은 이름을 남겨([ENCLOSING_PARAMETER]) 부르는 자리가 그 타입에 준 타입 인자로 바꿔 읽게 한다.
     * 상한 안의 이름은 그 상한을 적은 선언에서 읽는다 — `class Scope<T : () -> Int, R : () -> T>`의 `R`은 함수가 `T`를 다시 선언해도
     * `Scope`의 `T`를 돌려준다.
     */
    private fun extensionReceiverType(text: String, start: Int): Pair<String, List<String>>? {
        var rest = text.trim()
        val parameters = HashMap<String, String>()
        if (rest.startsWith("<")) {
            val close = angleEnd(rest, 0).takeIf { it > 0 } ?: return null
            parameters += typeParameters(rest.substring(0, close + 1))
            rest = rest.substring(close + 1).trim()
        }
        val name = plainTypeName(rest)?.takeUnless { it in parameters } ?: return null
        val arguments = typeArgumentTexts(rest)
        if (arguments.isEmpty()) return name to arguments
        val frames = listOf(TypeParameterFrame(parameters, start)) + enclosingTypeParameters(start)
        return name to arguments.map { withTypeParameterBounds(it, frames) }
    }

    /**
     * [offset]에서 보이는 감싸는 타입들의 타입 매개변수다(안쪽 타입 → 바깥 타입). 같은 이름이면 안쪽 타입의 것이다.
     * 바깥 타입의 인스턴스 없이 있는 중첩 타입([isStaticNested]: `inner`가 아닌 중첩 클래스, 인터페이스, `object`, 동반 객체) 안에서는
     * 바깥 타입의 타입 매개변수가 보이지 않는다 — `class Outer<R> { class Nested { … } }`의 `Nested`에서 `R`은 다른 선언이다. 타입
     * 머리(상위 타입 목록)에서도 그 타입의 것이 보인다.
     */
    private fun enclosingTypeParameters(offset: Int): List<TypeParameterFrame> {
        val frames = ArrayList<TypeParameterFrame>()
        for (type in memberScopeTypes(offset)) {
            frames += TypeParameterFrame(declaredTypeParameters(type).toMap(), type.start, named = true)
            if (isStaticNested(type)) break
        }
        return frames
    }

    /** [type]의 머리에 선언한 타입 매개변수의 (이름, 상한 원문)들이다(`class Scope<in R, T : Any>` → `R`, `T`와 `Any`). */
    private fun declaredTypeParameters(type: RouteTypeDecl): List<Pair<String, String>> {
        val open = skipWhitespace((TYPE_DECL.matchAt(masked, type.start) ?: return emptyList()).range.last + 1)
        val close = if (masked.getOrNull(open) == '<') angleEnd(masked, open) else -1
        return if (close < 0) emptyList() else typeParameters(masked.substring(open, close + 1))
    }

    /** [type]의 머리에 선언한 타입 매개변수 이름들이다(선언한 순서). */
    fun typeParameterNames(type: RouteTypeDecl): List<String> = declaredTypeParameters(type).map { it.first }

    /**
     * [offset]에서 보이는 타입 매개변수다(안쪽 선언 → 바깥 선언). 감싸는 함수 자신의 것과 감싸는 타입의 것([enclosingTypeParameters]의
     * 경계)이고, 같은 이름이면 안쪽 선언의 것이다. 타입 매개변수는 같은 이름의 import나 타입 선언보다 먼저다. 제약절(`where`)이 있는
     * 선언의 상한은 읽지 않는다 — 거기에 다른 상한이 더 있을 수 있다([hasWhereClause]).
     *
     * 타입 몸체 바로 아래에 선언한 타입([isNestedMember])을 감싸는 함수는 없다. 식 몸체가 다음 줄의 `inner class`까지 이어진다고 읽은
     * 앞 함수의 타입 매개변수를 그 클래스 안에서 세지 않는다.
     */
    fun typeParametersAt(offset: Int): List<TypeParameterFrame> {
        val frames = ArrayList<TypeParameterFrame>()
        if (isJava) return frames
        fun add(declared: List<Pair<String, String>>, start: Int, headerEnd: Int, function: Boolean) {
            if (declared.isEmpty()) return
            val constrained = hasWhereClause(masked.substring(start, headerEnd), afterParameters = function)
            frames += TypeParameterFrame(declared.associate { (name, bound) -> name to if (constrained) "" else bound }, start)
        }
        val functions = ArrayDeque(enclosingFunctions(offset))
        // [start] 뒤에서 시작한 함수들을 꺼낸다(안쪽 → 바깥). [visible]이 거짓이면 세지 않고 버린다.
        fun takeFunctionsAfter(start: Int, visible: Boolean) {
            while (functions.isNotEmpty() && functions.first().start > start) {
                val function = functions.removeFirst()
                val open = skipWhitespace(function.start + "fun".length)
                val close = if (masked.getOrNull(open) == '<') angleEnd(masked, open) else -1
                val headerEnd = (if (function.bodyStart >= 0) function.bodyStart else function.end).coerceIn(function.start, masked.length)
                if (visible && close >= 0) add(typeParameters(masked.substring(open, close + 1)), function.start, headerEnd, function = true)
            }
        }
        var inside = true
        for (type in memberScopeTypes(offset)) {
            takeFunctionsAfter(type.start, visible = inside)
            val headerEnd = maxOf(type.headerEnd, type.bodyStart).coerceIn(type.start, masked.length)
            add(declaredTypeParameters(type), type.start, headerEnd, function = false)
            if (isStaticNested(type)) return frames
            inside = !isNestedMember(type)
        }
        takeFunctionsAfter(-1, visible = inside)
        return frames
    }

    /**
     * 선언 머리 [header]에 제약절(`where T : Bound`)이 있는지 본다. 괄호와 꺾쇠 밖에서 이름 하나와 `:`가 뒤따르는 `where`만 제약절이다 —
     * 함수나 매개변수의 이름(`fun where(…)`, `where: Int`)은 아니다. 함수의 제약절은 매개변수 목록이 닫힌 뒤에만 온다([afterParameters]).
     */
    private fun hasWhereClause(header: String, afterParameters: Boolean): Boolean {
        // 괄호마다 그 괄호를 열 때의 꺾쇠 깊이다. 괄호 안의 `<`(비교 연산자일 수 있다)는 괄호가 닫히면 잊는다.
        val angles = ArrayList<Int>()
        var angle = 0
        var closed = !afterParameters
        for (index in header.indices) {
            when (header[index]) {
                '(', '[' -> { angles += angle; angle = 0 }
                ')', ']' -> { angle = angles.removeLastOrNull() ?: 0; if (angles.isEmpty()) closed = true }
                '<' -> angle++
                '>' -> if (angle > 0 && header.getOrNull(index - 1) != '-') angle--
                'w' -> if (closed && angles.isEmpty() && angle == 0 && WHERE_CLAUSE.matchAt(header, index) != null) {
                    val before = header.substring(0, index)
                    if (before.lastOrNull()?.let(Character::isJavaIdentifierPart) != true && before.trimEnd().lastOrNull() != '.') return true
                }
            }
        }
        return false
    }

    /**
     * [offset]에서 쓴 타입 인자 원문 [arguments]에서, 거기서 보이는 타입 매개변수([typeParametersAt])를 그 자리가 받는 타입으로 바꾼
     * 표기들이다([withTypeParameterBounds]). [bounds]가 거짓이면 상한을 버리고 무엇인지 모르는 `*`로 바꾼다.
     */
    fun typeArgumentsAt(arguments: List<String>, offset: Int, bounds: Boolean = false): List<String> {
        if (isJava || arguments.isEmpty()) return arguments
        val frames = typeParametersAt(offset).let { visible -> if (bounds) visible else visible.map { TypeParameterFrame(it.bounds.mapValues { "" }, it.offset) } }
        return if (frames.isEmpty()) arguments else arguments.map { withTypeParameterBounds(it, frames) }
    }

    /**
     * 타입 표기 [type]에 쓴 타입 매개변수 [frames](안쪽 선언 → 바깥 선언)의 이름을 그 자리가 받는 타입으로 바꾼 표기다. 타입 매개변수는
     * 같은 이름의 타입 선언보다 먼저다 — `<R, T : () -> R>`의 `R`은 프로젝트의 `class R`이 아니다.
     *
     * - 함수 타입을 상한으로 둔 이름은 그 상한의 하위 타입만 받으므로 상한을 남긴다([UPPER_BOUND_ARGUMENT]): `<R : () -> Int>`의
     *   `List<R>` → `List<* : (() -> Int)>`, `R?` → `* : (() -> Int)?`. 상한 안의 이름도 같은 방법으로 바꾼다(`<R : () -> Int, T : () -> R>`의
     *   `T` → `* : (() -> * : (() -> Int))`).
     * - 상한 안의 이름은 그 상한을 적은 선언과 그 바깥에서 찾는다. 더 안쪽 선언이 같은 이름을 다시 선언해도 바깥 상한의 뜻은 바뀌지
     *   않는다: `class Scope<T : () -> Int, R : () -> T> { fun <T : () -> String> use(…) }`의 `R`은 `() -> Int`를 돌려준다.
     * - 그 밖의 이름과, 자기 상한 안에 다시 나온 이름(`<R : () -> R>`)은 무엇이든 받는 `*`다.
     * - 앞의 이름을 여러 번 쓰는 상한이 이어지면(`B : (A) -> A`, `C : (B) -> B`, …) 펼친 표기가 곱절씩 는다. 상한은 [BOUND_DEPTH]번까지
     *   이어 펼치고 펼친 표기는 [BOUND_LENGTH]자를 넘지 않는다([expandedBound]). 넘칠 때는 상한 안의 이름마다 그 상한을 한 단계
     *   적을 길이를 먼저 잡고(반환 타입에 쓴 이름부터) 남은 길이를 고르게 나눠, 짧은 가지(`-> A`)는 다 펼치고 긴 가지만 안쪽 이름을
     *   `*`로 둔다. 바깥 상한의 모양(함수인지, 매개변수 수, 반환 타입이 함수인지)은 남는다.
     * - 감싸는 타입의 타입 매개변수([TypeParameterFrame.named])는 `*` 뒤에 이름을 붙여 남긴다([ENCLOSING_PARAMETER]): `*R`,
     *   `*R : (() -> Int)`.
     * - 한정한 이름의 일부(`app.R`, `R.() -> Int`)와 함수 타입의 매개변수 이름(`(R: Int) -> String`)은 타입 매개변수로 보지 않는다.
     */
    private fun withTypeParameterBounds(type: String, frames: List<TypeParameterFrame>): String {
        val uses = typeParameterUses(type, frames, from = 0)
        return withTypeParameterMarkers(type, uses) { index ->
            expandedBound(uses[index], frames, BOUND_LENGTH - BOUND_WRAP - uses[index].marker.length, emptySet())
        }
    }

    /**
     * 타입 표기에 쓴 타입 매개변수 하나다.
     *
     * @property frame 그 이름을 선언한 틀의 자리다. 상한 안의 이름은 여기부터 바깥으로 찾는다
     * @property bound 선언에 적은 상한 원문이다. 없으면 빈 문자열이다
     * @property marker 이름 대신 쓰는 표기다(`*`, 감싸는 타입의 것은 `*이름`)
     */
    private class TypeParameterUse(val range: IntRange, val name: String, val frame: Int, val bound: String, val marker: String)

    /** [type]에 쓴 타입 매개변수들이다(쓴 순서). 이름은 [frames]의 [from]번째 틀부터 바깥으로 찾는다. */
    private fun typeParameterUses(type: String, frames: List<TypeParameterFrame>, from: Int): List<TypeParameterUse> =
        IDENTIFIER.findAll(type).mapNotNull { match ->
            val name = match.value
            val frame = (from until frames.size).firstOrNull { name in frames[it].bounds } ?: return@mapNotNull null
            val before = type.substring(0, match.range.first).trimEnd().lastOrNull()
            val after = type.substring(match.range.last + 1).trimStart().firstOrNull()
            if (before == '.' || after == '.' || after == ':') null
            else TypeParameterUse(match.range, name, frame, frames[frame].bounds.getValue(name), if (frames[frame].named) "*$name" else "*")
        }.toList()

    /** [type]의 [uses]를 표기([TypeParameterUse.marker])로 바꾸고, [bound]가 준 상한 표기를 붙인다([UPPER_BOUND_ARGUMENT]). */
    private fun withTypeParameterMarkers(type: String, uses: List<TypeParameterUse>, bound: (index: Int) -> String?): String {
        val text = StringBuilder()
        var end = 0
        uses.forEachIndexed { index, use ->
            text.append(type, end, use.range.first).append(use.marker)
            bound(index)?.let { text.append(" : (").append(it).append(')') }
            end = use.range.last + 1
        }
        return text.append(type, end, type.length).toString()
    }

    /** [use]의 상한을 펼치는지 본다 — 함수 타입이고, 지금 펼치는 중인 이름([expanding])이 아니고, [BOUND_DEPTH]번을 넘지 않았다. */
    private fun expands(use: TypeParameterUse, expanding: Set<Pair<Int, String>>): Boolean =
        isFunctionType(use.bound) && (use.frame to use.name) !in expanding && expanding.size < BOUND_DEPTH

    /** 상한 원문 [bound]의 [uses]를 상한 없이 표기로만 바꿨을 때의 길이다. */
    private fun markedLength(bound: String, uses: List<TypeParameterUse>): Int = bound.length + uses.sumOf { it.marker.length - it.name.length }

    /**
     * [use]의 함수 타입 상한을 [budget]자 안에서 펼친 표기다([withTypeParameterBounds]). 펼치지 않는 이름이거나([expands]) 안쪽 이름을
     * 모두 `*`로 둬도 [budget]을 넘으면 null이다.
     *
     * 상한 안의 이름들은 남은 길이를 나눠 쓴다. 먼저 이름마다 그 상한을 한 단계 적을 길이([shapeLength])를 잡는다 — 반환 타입에 쓴
     * 이름부터다. 그래야 몫보다 조금 긴 상한도 함수라는 것과 매개변수 수를 잃지 않는다. 그다음 남은 길이를, 모양보다 더 펼칠 것이 있는
     * 이름들이 나눠 쓴다([expandedLength]). 더 필요한 길이가 짧은 것부터 채우고, 남은 길이를 남은 이름 수로 나눈 몫보다 긴 것은 그 몫
     * 안에서 같은 방법으로 펼친다. 이미 다 적은 이름(안쪽에 펼칠 상한이 없다)은 몫을 받지 않는다 — 그런 이름이 많다고 다른 이름의
     * 몫이 줄지 않는다. 한 가지가 길다고 다른 가지의 상한까지 버리지 않고, 다 펼쳐도 [budget] 안인 상한은 그대로 다 펼친다.
     */
    private fun expandedBound(use: TypeParameterUse, frames: List<TypeParameterFrame>, budget: Int, expanding: Set<Pair<Int, String>>): String? {
        if (!expands(use, expanding)) return null
        val inner = expanding + (use.frame to use.name)
        val uses = typeParameterUses(use.bound, frames, use.frame)
        var left = budget - markedLength(use.bound, uses)
        if (left < 0) return null
        // 먼저 모양이다. 안쪽 이름마다 그 상한을 한 단계 적을 길이를 잡는다. 반환 타입에 쓴 이름부터, 그 안에서는 짧은 것부터다.
        val shapes = uses.map { shapeLength(it, frames, inner) }
        val result = resultStart(use.bound)
        val shaped = BooleanArray(uses.size)
        for (index in uses.indices.filter { shapes[it] > 0 }.sortedWith(compareBy({ uses[it].range.first < result }, { shapes[it] }))) {
            if (shapes[index] > left) continue
            shaped[index] = true
            left -= shapes[index]
        }
        // 그다음 깊이다. 남은 길이는 모양보다 더 펼칠 것이 있는 이름들만 나눠 쓴다. 덜 필요한 이름부터 채워, 쓰지 않은 몫은 다음 이름이
        // 쓴다. 다 펼쳐도 [budget] 안이면 하나도 버리지 않는다.
        val wanted = uses.indices.map { if (shaped[it]) expandedLength(uses[it], frames, shapes[it] + left, inner) else 0 }
        val bounds = arrayOfNulls<String>(uses.size)
        var waiting = uses.indices.count { wanted[it] > shapes[it] }
        for (index in uses.indices.filter { shaped[it] }.sortedBy { wanted[it] - shapes[it] }) {
            val share = if (wanted[index] > shapes[index]) left / waiting-- else 0
            val bound = expandedBound(uses[index], frames, minOf(wanted[index], shapes[index] + share) - BOUND_WRAP, inner)
            bounds[index] = bound
            left -= if (bound == null) -shapes[index] else bound.length + BOUND_WRAP - shapes[index]
        }
        return withTypeParameterMarkers(use.bound, uses) { bounds[it] }
    }

    /** [use]의 상한을 한 단계만 적을 때 표기에 더해지는 길이다 — 상한 안의 이름은 표기로만 둔다. 펼치지 않는 이름이면([expands]) 0이다. */
    private fun shapeLength(use: TypeParameterUse, frames: List<TypeParameterFrame>, expanding: Set<Pair<Int, String>>): Int =
        if (!expands(use, expanding)) 0 else BOUND_WRAP + markedLength(use.bound, typeParameterUses(use.bound, frames, use.frame))

    /** 함수 타입 표기 [bound]에서 반환 타입이 시작하는 자리다 — 가장 바깥 화살표의 뒤다. 화살표가 없으면 표기의 끝이다. */
    private fun resultStart(bound: String): Int {
        var depth = 0
        var arrowDepth = Int.MAX_VALUE
        var start = bound.length
        for (index in bound.indices) when (bound[index]) {
            '<', '(' -> depth++
            ')' -> depth--
            '>' -> if (bound.getOrNull(index - 1) != '-') depth-- else if (depth < arrowDepth) { arrowDepth = depth; start = index + 1 }
        }
        return start
    }

    /**
     * [use]의 상한을 끝까지 펼쳤을 때 표기에 더해지는 길이다. 펼치지 않는 이름이면([expands]) 0이다. [limit]을 넘으면 거기서 세기를
     * 멈추므로, 넘은 값은 넘었다는 뜻일 뿐이다.
     */
    private fun expandedLength(use: TypeParameterUse, frames: List<TypeParameterFrame>, limit: Int, expanding: Set<Pair<Int, String>>): Int {
        if (!expands(use, expanding)) return 0
        val inner = expanding + (use.frame to use.name)
        val uses = typeParameterUses(use.bound, frames, use.frame)
        var length = BOUND_WRAP + markedLength(use.bound, uses)
        for (nested in uses) {
            if (length > limit) break
            length += expandedLength(nested, frames, limit - length, inner)
        }
        return length
    }

    /** [open]의 `<`와 짝인 `>`의 위치다. `->`의 `>`는 세지 않는다. 짝이 없으면 -1이다. */
    private fun angleEnd(text: String, open: Int): Int {
        var depth = 0
        for (index in open until text.length) when (text[index]) {
            '<' -> depth++
            '>' -> if (text.getOrNull(index - 1) != '-' && --depth == 0) return index
        }
        return -1
    }

    /** 함수 머리 뒤 블록 몸체나 식 몸체의 범위다. 몸체가 없으면 머리 끝까지다. [local]은 문장이 오는 자리에 선언한 함수다. */
    private fun kotlinBody(from: Int, local: Boolean = false): Pair<Int, Int> {
        var index = from
        var depth = 0
        while (index < masked.length) {
            when (masked[index]) {
                '(', '<' -> depth++
                ')', '>' -> depth--
                '{' -> if (depth <= 0) return index to braceEnd(index).let { if (it < 0) masked.length else it }
                '=' -> if (depth <= 0 && masked.getOrNull(index + 1) != '=') return index to expressionBodyEnd(index + 1, local)
                '\n' -> if (depth <= 0 && !typeHeaderContinues(index) && masked.getOrNull(skipWhitespace(index + 1)).let { it != '=' && it != '{' }) {
                    return index to index
                }
                '}', ';' -> if (depth <= 0) return index to index
            }
            index++
        }
        return index to index
    }

    /**
     * 식 몸체는 괄호 깊이 0에서 `;`를 만나거나, 다음 선언이 시작하거나, 감싸는 블록이 닫힐 때 끝난다.
     *
     * 문장이 오는 자리에 선언한 함수([local])는 식이 이어지지 않는 줄바꿈에서도 끝난다. 지역 함수 `fun prefix() = "request"` 다음 줄은 선언이
     * 아닌 `return …`일 수 있고, 그 줄까지 지역 함수의 몸체로 읽으면 바깥 함수의 반환이 사라진다. 타입 몸체와 파일 최상위에서는 다음 선언까지
     * 읽는다 — 거기서는 선언만 이어지므로 여러 줄 식을 일찍 끊지 않는 쪽이 안전하다.
     */
    private fun expressionBodyEnd(from: Int, local: Boolean): Int {
        var depth = 0
        var index = from
        while (index < masked.length) {
            when (masked[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> { if (depth == 0) return index; depth-- }
                ';' -> if (depth == 0) return index
                '\n' -> if (depth == 0) {
                    if (DECLARATION_START.containsMatchIn(masked.substring(index + 1, minOf(masked.length, index + 65)))) return index
                    if (local && !expressionContinuesAfter(index)) return index
                }
            }
            index++
        }
        return masked.length
    }

    /**
     * 줄바꿈 뒤에도 식 몸체가 이어지는지 본다. 앞 줄이 피연산자를 기다리는 연산자로 끝나거나 다음 줄이 연산자·멤버 접근으로 시작하면
     * 이어진다([continuesAfter]와 같은 문자 집합이고 [endsOperand]만 뺀다). 줄을 넘겨 쓸 수 있는 낱말(`else`, `as`, `catch`, `finally`)로
     * 다음 줄이 시작하거나 앞 줄이 `else`로 끝나도 이어진다.
     */
    private fun expressionContinuesAfter(newline: Int): Boolean {
        var before = newline
        while (before > 0 && masked[before - 1].isWhitespace()) before--
        // 앞 줄이 연산자 문자로 끝나도 후위 연산자나 타입 표기의 끝이면 식은 거기서 끝난다. 다음 줄의 `return`은 바깥 함수의 문장이다.
        if (before == 0 || masked[before - 1] in CONTINUATION_END && !endsOperand(before - 1)) return true
        val after = skipWhitespace(newline + 1)
        if (startsContinuation(after) || LINE_CONTINUATION_WORD.matchAt(masked, after) != null) return true
        return masked.startsWith("else", before - 4) && masked.getOrNull(before - 5)?.let(Character::isJavaIdentifierPart) != true
    }

    private fun collectJavaMethods(): List<RouteFunctionDecl> = JAVA_METHOD.findAll(masked).mapNotNull { match ->
        val name = match.groupValues[1]
        if (name in JAVA_KEYWORDS) return@mapNotNull null
        // `record Pair(int left) {`는 반환 타입이 `record`인 메서드가 아니라 타입 머리다.
        if (types.any { it.name == name && it.start in match.range && masked.startsWith("record", it.start) }) return@mapNotNull null
        // 이름이 머리의 어노테이션 인자에도 나올 수 있으므로(`@Foo(value = 1) int value()`) 이름 자리에서 괄호를 찾는다.
        val open = masked.indexOf('(', match.groups[1]!!.range.last)
        val close = parameterEnd(open).takeIf { it > open } ?: return@mapNotNull null
        val bodyStart = masked.indexOf('{', close).takeIf { it >= 0 } ?: return@mapNotNull null
        val parameters = callArguments(this, open, close).mapNotNull(::javaParameter)
        RouteFunctionDecl(name, match.range.first, bodyStart, braceEnd(bodyStart).coerceAtLeast(bodyStart), parameters)
    }.toList()

    private fun kotlinParameter(text: String): RouteParameter? {
        val cleaned = withoutAnnotations(text).replace(PARAMETER_MODIFIERS, " ").trim()
        val match = KOTLIN_PARAMETER.find(cleaned) ?: return null
        return RouteParameter(match.groupValues[1], simpleType(match.groupValues[2]))
    }

    private fun parameterEnd(open: Int): Int {
        val end = balancedEnd(this, open, maximumParameterChars?.let { (open + it).coerceAtMost(code.length) } ?: code.length)
        if (maximumParameterChars != null && end <= open) parameterScanIncomplete = true
        return end
    }

    private fun javaParameter(text: String): RouteParameter? {
        val cleaned = ANNOTATION.replace(text, " ").replace("final ", " ").trim()
        val name = IDENTIFIER_TAIL.find(cleaned)?.value ?: return null
        return RouteParameter(name, simpleType(cleaned.removeSuffix(name).trim()))
    }

    /** 제네릭·nullable·패키지를 뗀 단순 타입 이름이다. */
    private fun simpleType(type: String): String =
        type.substringBefore('<').substringBefore('=').trim().removeSuffix("?").substringAfterLast('.').trim()

    private fun collectConstants(): List<RouteConstant> {
        val matches = if (isJava) {
            // 인터페이스 필드는 수식어 없이도 static final이다. 두 패턴이 같은 선언을 잡으면 이름 위치로 한 번만 센다.
            (JAVA_CONSTANT.findAll(masked) + JAVA_INTERFACE_CONSTANT.findAll(masked).filter(::declaredInInterface))
                .distinctBy { it.groups[2]!!.range.first }
        } else KOTLIN_CONSTANT.findAll(masked)
        val declarations = matches.toList()
        val depths = nestingDepths(declarations.map { it.range.first } + types.map { it.bodyStart + 1 })
        return declarations.mapNotNull { match ->
            val start = match.range.first
            if (enclosingFunction(start) != null) return@mapNotNull null
            val isConst = isJava || match.groupValues[1].isNotBlank()
            val containers = enclosingTypes(start)
            // const가 아닌 val은 최상위 선언만 상수로 본다 — 클래스 속성은 재정의·인스턴스 값일 수 있다.
            if (!isConst && containers.isNotEmpty()) return@mapNotNull null
            // 컨테이너 바로 아래가 아니면 블록이나 익명 타입 안의 선언이다.
            if (depths[start] != (containers.lastOrNull()?.let { depths[it.bodyStart + 1] } ?: 0)) return@mapNotNull null
            val initializerStart = match.range.last + 1
            val initializerEnd = statementEnd(initializerStart)
            if (!isConst && (customGetter(initializerEnd) != null || SAME_LINE_GETTER.containsMatchIn(masked.substring(initializerStart, initializerEnd)))) {
                return@mapNotNull null
            }
            val modifiers = modifiersBefore(start)
            RouteConstant(
                name = match.groupValues[2],
                owners = containers,
                expression = code.substring(initializerStart, initializerEnd).trim(),
                offset = start,
                isPrivate = PRIVATE.containsMatchIn(modifiers),
                isPackagePrivate = isJava && !JAVA_ACCESS.containsMatchIn(modifiers) && !declaredInInterface(match),
            )
        }
    }

    /** 선언을 감싸는 가장 안쪽 타입이 Java 인터페이스(또는 `@interface`)인지 본다. */
    private fun declaredInInterface(match: MatchResult): Boolean = enclosingTypes(match.range.first).lastOrNull()?.let(::isInterface) == true

    /** [type]이 인터페이스인지 본다. Java `@interface`도 인터페이스다. */
    fun isInterface(type: RouteTypeDecl): Boolean = masked.startsWith("interface", type.start)

    /** [type]이 `private` 선언인지 본다. */
    fun isPrivate(type: RouteTypeDecl): Boolean = PRIVATE.containsMatchIn(modifiersBefore(type.start))

    /** [type]이 접근 수식어 없는 Java 선언인지 본다. 인터페이스의 중첩 타입은 수식어가 없어도 공개다. */
    fun isPackagePrivate(type: RouteTypeDecl): Boolean =
        isJava && !JAVA_ACCESS.containsMatchIn(modifiersBefore(type.start)) && enclosingTypes(type.start).lastOrNull()?.let(::isInterface) != true

    /** `{` 위치부터 짝이 맞는 `}`의 위치다 — 마스킹 뷰라 문자열 안 중괄호를 세지 않는다. */
    fun braceEnd(open: Int): Int {
        var depth = 0
        for (index in open until masked.length) {
            when (masked[index]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return index }
            }
        }
        return -1
    }

    /**
     * [localBinding] 색인의 자리 하나다.
     *
     * @property start `val`·`var`의 위치다
     * @property end `=` 다음 위치(초기식 시작)다
     * @property initialized 초기식 있는 `val`·`var`다. 거짓이면 [bindings]의 자리이고 [start]와 [end]가 이름의 처음과 끝이다
     */
    private class LocalSite(val name: String, val start: Int, val end: Int, val isVal: Boolean, val initialized: Boolean = true) {
        /** 이름이 보이는 끝(감싼 블록이나 머리에 이어지는 몸체를 닫는 `}`)이다. 함수 안에서 닫히지 않으면 [Int.MAX_VALUE]다. */
        var scopeEnd: Int = Int.MAX_VALUE

        /** 함수 안에 쓴 타입의 멤버다. [local]과 함께 정한다. */
        var isMember: Boolean = false

        /** 처음 찾았을 때 만든 결과다. 초기식의 끝은 사용 위치와 무관하므로 다시 계산하지 않는다. */
        var local: RouteLocal? = null

        companion object {
            /** 값을 읽지 않는 자리다. [start]는 이름의 위치다. */
            fun unread(name: String, start: Int, scopeEnd: Int, end: Int = start + name.length): LocalSite =
                LocalSite(name, start, end, isVal = false, initialized = false).apply { this.scopeEnd = scopeEnd }
        }
    }

    /**
     * 머리에서 묶은 이름 하나다([collectHeadBindings]).
     *
     * @property start 이름의 위치다. 이름을 쓰지 않거나(`it`, `field`) 매개변수 목록으로 읽으면 머리의 위치다
     * @property end 이 위치부터 이름이 보인다
     * @property scopeEnd 이름이 보이는 끝이다. 몸체의 끝을 모르면 [Int.MAX_VALUE]이고 감싼 블록의 끝까지 보인다고 본다
     */
    private class HeadBinding(val name: String, val start: Int, val end: Int, val scopeEnd: Int)

    /** 함수 안에 쓴 타입의 주 생성자다([localConstructor]). [end]는 그 타입의 끝이다. */
    private class LocalConstructor(val range: IntRange, val end: Int, val parameters: List<LocalSite>)

    /** [collectMemberScopes]가 읽는 멤버 하나다. [modeled]는 이미 함수·타입으로 모델에 있는 멤버다. */
    private class MemberScan(val start: Int) {
        var depth = 0

        /** 첫 중괄호의 위치다. 없으면 음수다. */
        var brace = -1
        var modeled = false
    }

    private companion object {
        // 한 줄에 여러 선언을 쓴 파일(`package a; import b.C; class D …`)도 읽는다.
        val PACKAGE = Regex("(?m)^\\s*package\\s+($DECLARED_PATH)\\s*(?:;|$)")
        val IMPORT = Regex("(?m)(?:^|(?<=;))\\s*import\\s+(?:static\\s+)?($DECLARED_PATH(?:\\s*\\.\\s*\\*)?)(?:\\s+as\\s+($DECLARED_NAME))?\\s*;?")
        val TYPE_DECL = Regex("\\b(?:(class|interface|object)\\s+([A-Za-z_]\\w*)|companion\\s+object(?!\\s+[A-Za-z_]))")
        // `record`는 이름으로도 쓰이므로 뒤에 타입 머리가 이어질 때만 선언으로 본다.
        val JAVA_TYPE_DECL = Regex("\\b(class|interface|enum|record)\\s+([A-Za-z_]\\w*)(?=\\s*(?:[<({]|(?:extends|implements|permits)\\b))")
        val KOTLIN_FUN = Regex("\\bfun\\b")
        /** 함수 머리의 이름 낱말 문자다. Kotlin 이름은 ASCII 밖 글자(`fun 임시()`)도 쓴다. */
        private const val NAME_HEAD = "[\\p{L}_]"
        private const val NAME_PART = "[\\p{L}\\p{N}_]"

        /**
         * `fun`과 매개변수 목록 사이의 머리다: (타입 매개변수) (수신 타입`.`) 이름. 수신 타입의 타입 인자는 별표(`Comparable<*>`)도 되고,
         * 수신 타입이나 그 타입 인자는 괄호로 묶을 수 있다(`(String).invoke`, `List<(String)>.invoke`). 꺾쇠와 괄호 안은 비운
         * 모양([headerShape])으로 본다.
         */
        val FUN_HEADER = Regex("^\\s*(?:<>\\s*)?(?:(?:$NAME_HEAD|\\()(?:$NAME_PART|[.<>?,*()\\s])*\\.\\s*)?$NAME_HEAD$NAME_PART*\\s*$")
        val FUN_NAME_TAIL = Regex("$NAME_HEAD$NAME_PART*$")
        val LINE_CONTINUATION_WORD = Regex("(?:else|as|catch|finally)\\b")
        val IDENTIFIER_TAIL = Regex("[A-Za-z_]\\w*$")
        /** Java 어노테이션 하나다. 이름은 한정할 수 있고(`@dagger.Provides`), 인자는 괄호 한 겹까지 품는다. */
        private const val JAVA_ANNOTATION = "@[A-Za-z_][\\w.]*(?:\\s*\\((?:[^()]|\\([^()]*\\))*\\))?"

        /**
         * Java 메서드 머리다. 어노테이션과 수식어는 어느 순서로든 섞이고(`public @NonNull Response intercept(`), 메서드 자신의 타입
         * 매개변수(`<T> T create(`)와 그 뒤의 타입 어노테이션이 반환 타입 앞에 올 수 있다. 이름은 가린 뷰에서 읽으므로 어노테이션
         * 인자의 문자열은 공백이다.
         */
        val JAVA_METHOD = Regex(
            "(?m)^[ \\t]*(?:(?:$JAVA_ANNOTATION|public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\\s+)*" +
                "(?:<[^;{}()]*>\\s*(?:$JAVA_ANNOTATION\\s+)*)?" +
                "[A-Za-z_][\\w.<>\\[\\],?@ ]*\\s+([A-Za-z_]\\w*)\\s*\\([^;{]*\\)\\s*(?:throws\\s+[\\w.,\\s]+)?\\{",
        )
        val JAVA_KEYWORDS = setOf("if", "for", "while", "switch", "catch", "synchronized", "return", "new", "else", "try", "do")
        val ANNOTATION = Regex("@[A-Za-z_][\\w.]*(?::[A-Za-z_]\\w*)?(?:\\s*\\([^)]*\\))?")
        val PARAMETER_MODIFIERS = Regex("\\b(?:vararg|noinline|crossinline|val|var|private|public|internal|protected|override)\\b")
        val KOTLIN_PARAMETER = Regex("^([A-Za-z_]\\w*)\\s*:\\s*([^=]+)")
        val KOTLIN_CONSTANT = Regex("\\b(const\\s+)?val\\s+([A-Za-z_]\\w*)\\s*(?::\\s*String\\s*)?=(?!=)")
        // Java는 const 수식어가 없다 — 빈 첫 그룹으로 그룹 번호를 Kotlin 패턴과 맞춘다.
        val JAVA_CONSTANT = Regex("\\b()(?:static\\s+final|final\\s+static)\\s+String\\s+([A-Za-z_]\\w*)\\s*=(?!=)")
        // 인터페이스 몸체의 `String NAME = …`(수식어 생략 가능)이다. 줄의 시작이나 앞 선언·몸체의 끝에서 시작한다. 인터페이스 안인지는
        // [declaredInInterface]가 거른다.
        val JAVA_INTERFACE_CONSTANT = Regex("(?m)(?:^|(?<=[;{}]))[ \\t]*()(?:(?:public|static|final)\\s+)*String\\s+([A-Za-z_]\\w*)\\s*=(?!=)")
        val JAVA_ACCESS = Regex("\\b(?:public|protected|private)\\b")

        /** Kotlin 속성의 이름이다. 확장 속성(`val Type.name`)은 뺀다. */
        val TOP_LEVEL_PROPERTY = Regex("\\b(?:val|var)\\s+([A-Za-z_]\\w*)\\b(?!\\s*(?:[.<]|\\?\\.))")
        val ACCESSOR_MODIFIER = Regex("(?:public|internal|protected|private|inline|external|final|override)\\b")
        val EXPECT = Regex("\\bexpect\\b")
        val GETTER = Regex("get\\s*\\(")
        val SAME_LINE_GETTER = Regex("\\bget\\s*\\(\\s*\\)\\s*[={:]")
        val HEADER_KEYWORD = Regex("(?:where|by)\\b")
        val DELEGATION_END = Regex("\\bby$")
        val PRIMARY_CONSTRUCTOR = Regex("(?:(?:public|internal|protected|private)\\s+)?constructor\\b")
        // 백틱으로 감싼 이름의 함수는 [functions]에 없으므로 매개변수를 여기서 읽는다.
        val PARAMETERIZED_MEMBER = Regex("\\b(?:constructor|set|fun\\b[^()={}]*`[^`\\n]+`)\\s*\\(")
        val RECEIVER_LAMBDA = Regex("(?:\\bwith\\s*\\(([^{}]*)\\)|\\.\\s*(?:run|apply))\\s*\\{")
        /** 사슬에서 이름 다음에 올 수 있는 문자다. 다른 문자 앞의 이름은 앞 식의 끝이다. */
        val CHAIN_LINK = setOf('.', '(', '{', '[')
        val LIBRARY_CHAIN = Regex("^\\s*(?:\\w+\\s*\\.\\s*)*(?:Retrofit|OkHttpClient|Request|HttpUrl|WebClient|RestClient|RestTemplate|RestTemplateBuilder)\\b")
        val TYPE_ALIAS = Regex("\\btypealias\\s+([A-Za-z_]\\w*)")
        val TYPE_ALIAS_DECLARATION = Regex("\\btypealias\\s+([A-Za-z_]\\w*)\\s*(<[^=]*>)?\\s*=")
        val QUALIFIED_NAME = Regex("[A-Za-z_]\\w*(?:\\s*\\.\\s*[A-Za-z_]\\w*)*")
        /** 값의 타입을 좁힐 수 있는 연산자다([narrowings]). 없으면 더 읽지 않는다. */
        val NARROWING_OPERATOR = Regex("===|!==|\\bis\\b|\\bas\\b")
        /** 다른 이름 하나로 초기화한 지역 선언이다(`val copy = call`). */
        val ALIAS_DECLARATION = Regex("\\bva[lr]\\s+([A-Za-z_]\\w*)\\s*(?::[^=\\n]*)?=\\s*(?:this\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*(?=[\\n;)}]|$)")
        private const val CONDITION_PATH = "(?:this\\s*\\.\\s*)?[A-Za-z_]\\w*(?:\\s*\\.\\s*[A-Za-z_]\\w*)*"
        private const val CONDITION_TYPE = "[A-Za-z_]\\w*(?:\\s*\\.\\s*[A-Za-z_]\\w*)*(?:<[^()&|!=]*>)?\\??"
        private const val POSITIVE_OPERAND = "(?:$CONDITION_PATH(?:\\s*===\\s*$CONDITION_PATH|\\s+is\\s+$CONDITION_TYPE)?|is\\s+$CONDITION_TYPE)"
        private const val NEGATIVE_OPERAND = "(?:$CONDITION_PATH(?:\\s*!==\\s*$CONDITION_PATH|\\s*!is\\s+$CONDITION_TYPE)?|!is\\s+$CONDITION_TYPE)"
        /** 참일 때 값을 좁히는 조건이다: 이름, `a === b`, `a is T`를 `&&`로 이었다. */
        val POSITIVE_CONDITION = Regex("\\s*$POSITIVE_OPERAND(?:\\s*&&\\s*$POSITIVE_OPERAND)*\\s*")
        /** 그것들을 `||`(`when` 가지의 `,`)로 이은 조건이다. 참이어도 어느 쪽이 참인지 모른다. */
        val POSITIVE_ALTERNATIVES = Regex("\\s*$POSITIVE_OPERAND(?:\\s*(?:\\|\\||,)\\s*$POSITIVE_OPERAND)+\\s*")
        /** 거짓일 때 값을 좁히는 조건이다: 이름, `a !== b`, `a !is T`를 `||`(`when` 가지의 `,`)로 이었다. */
        val NEGATIVE_CONDITION = Regex("\\s*$NEGATIVE_OPERAND(?:\\s*(?:\\|\\||,)\\s*$NEGATIVE_OPERAND)*\\s*")
        /** 그것들을 `&&`로 이은 조건이다. 거짓이어도 어느 쪽이 거짓인지 모른다. */
        val NEGATIVE_CONJUNCTION = Regex("\\s*$NEGATIVE_OPERAND(?:\\s*&&\\s*$NEGATIVE_OPERAND)+\\s*")
        /** 중괄호 없는 몸체가 한 문장보다 길 수 있다는 표시다. 그런 몸체는 끝을 읽지 않는다. */
        val CONTROL_KEYWORD = Regex("\\b(?:if|when|try|for|while|do|else)\\b")
        /** 함수 밖으로 나가지 않고 다른 자리로 뛰는 문장이다. 좁힌 값이 그 자리로 간다. */
        val ESCAPING_JUMP = Regex("\\b(?:break|continue)\\b|\\breturn\\s*@")
        val JUMP_KEYWORD = Regex("\\b(?:return|throw|break|continue)\\b")
        val LOOP_JUMP = Regex("\\b(?:break|continue)\\b")
        val LABELED_LOOP_JUMP = Regex("\\b(?:break|continue)\\s*@")
        val ELSE_KEYWORD = Regex("\\belse\\b")
        /** 조건 하나를 담은 선언이다(`val same = call === other`). */
        val FLAG_DECLARATION = Regex("\\s*(va[lr])\\s+([A-Za-z_]\\w*)\\s*(?::\\s*Boolean\\s*)?=([^\\n]*)")
        /** 반환 타입을 `Nothing`으로 적은 함수 머리의 끝이다. */
        val NOTHING_RESULT = Regex("\\s*:\\s*(?:kotlin\\s*\\.\\s*)?Nothing\\b")
        val PROPERTY_HEAD: java.util.regex.Pattern = Regex("\\b(?:val|var)\\s+($DECLARED_NAME)").toPattern()
        val ANONYMOUS_OBJECT = Regex("\\bobject\\s*(?=[:{])")

        /** 이름 없는 Kotlin 함수(`fun(x: Int): Int`, `fun Int.(x: Int)`)의 매개변수 괄호까지다. */
        val ANONYMOUS_FUN = Regex("\\bfun\\s*(?:[A-Za-z_][\\w.<>?, ]*\\.\\s*)?\\(")
        val JAVA_LAMBDA_BLOCK = Regex("->\\s*\\{")
        val SWITCH_ARM = Regex("^\\s*(?:case|default)\\b")
        val JAVA_CONSTRUCTION = Regex("\\bnew\\s+[A-Za-z_][\\w.]*\\s*(?:<[^;(){}]*>\\s*)?\\(")
        const val JAVA_MEMBER_CONTINUES = ",;)."
        val DECLARATION_START = Regex(
            "^\\s*(?:@|fun\\b|val\\b|var\\b|class\\b|object\\b|interface\\b|init\\b|constructor\\b|companion\\b|" +
                "private\\b|public\\b|internal\\b|protected\\b|override\\b|enum\\b|data\\b|sealed\\b|abstract\\b|open\\b|" +
                "const\\b|lateinit\\b|suspend\\b|inline\\b|operator\\b|typealias\\b)",
        )
        val PRIVATE = Regex("\\bprivate\\b")

        /** 선언 키워드 앞에 올 수 있는 Kotlin·Java 수식어다. `fun interface`·`enum class`의 앞 낱말도 넣는다. */
        val DECLARATION_MODIFIERS = setOf(
            "public", "protected", "private", "internal", "abstract", "final", "open", "sealed", "non-sealed", "static", "strictfp", "default",
            "synchronized", "transient", "volatile", "native", "enum", "annotation", "data", "inner", "value", "inline", "fun", "companion", "expect",
            "actual", "external", "const", "lateinit", "override", "suspend", "tailrec", "operator", "infix",
        )
        val COMPANION_BEFORE = Regex("\\bcompanion\\s*$")
        val INNER = Regex("\\binner\\b")

        /** 제약절의 시작이다(`where T :`). 제약절인지는 자리도 봐야 한다([hasWhereClause]). */
        val WHERE_CLAUSE = Regex("where\\s+[A-Za-z_`][\\w`]*\\s*:")

        /** 타입 매개변수의 상한을 이어 펼치는 깊이와, 펼친 상한 표기의 길이 한도다([withTypeParameterBounds]). */
        const val BOUND_DEPTH = 8
        const val BOUND_LENGTH = 1024

        /** 이름 표기 뒤에 상한을 붙일 때 더 드는 길이다(` : (`와 `)`). */
        const val BOUND_WRAP = 5
        val IDENTIFIER = Regex("[A-Za-z_]\\w*")

        /** Kotlin `for`·`catch` 매개변수다. 앞에 어노테이션이 올 수 있다. 머리 괄호에서 묶고 이어지는 몸체에서 보인다([headBodyEnd]). */
        val KOTLIN_HEADS = listOf(Regex("\\bfor\\s*\\(([^{};]*?)\\s+in\\b"), Regex("\\bcatch\\s*\\(([^{};:]*):"))

        /** 속성 접근자의 머리다. 몸체(`{`나 `=`) 바로 앞에서 끝난다. */
        val ACCESSOR = Regex("(?<![\\w.])(get(?=\\s*\\(\\s*\\))|set)\\s*\\([^(){}]*\\)\\s*(?::[^={}\\n]*)?(?=\\{|=(?!=))")
        val INITIALIZER = Regex("(?<![\\w.])init\\s*\\{")
        val CONTEXT_PARAMETERS = Regex("(?<![\\w.])context\\s*\\((?=[^()]*:)")

        /** Kotlin 구조 분해, 초기식 없는(또는 위임) 지역 선언, 백틱으로 감싼 이름이다. */
        val KOTLIN_BINDINGS = listOf(
            Regex("\\b(?:val|var)\\s*\\(([^()]*)\\)"),
            Regex("\\b(?:val|var)\\s+([A-Za-z_]\\w*)\\b(?!\\s*(?::[^=\\n]+)?=(?!=))"),
            Regex("`([A-Za-z_]\\w*)`"),
        )

        /** 함수 머리에서 타입 표기 앞의 이름이다. 매개변수 원문을 읽지 못해도(모르는 어노테이션 모양) 이름을 놓치지 않는다. */
        val KOTLIN_PARAMETER_NAME = Regex("([A-Za-z_]\\w*)`?\\s*:")

        /** Java 람다 매개변수와 `타입 이름` 꼴의 지역 선언(`for`·`catch`·`instanceof` 패턴 포함)이다. */
        val JAVA_BINDINGS = listOf(
            Regex("\\(([\\w\\s,.<>?\\[\\]]*)\\)\\s*->"),
            Regex("\\b([A-Za-z_]\\w*)\\s*->"),
            Regex("\\b(?!(?:return|throw|else|new|case|assert|yield)\\b)[A-Za-z_][\\w.]*(?:<[^;=()]*>)?(?:\\[\\s*])*\\s+([A-Za-z_]\\w*)\\s*(?=[;=,):&])"),
        )
        const val CONTINUATION_END = "+-*/.(,=?:&|%<>!"
        const val CONTINUATION_START = ".+-*/?:&|%)]"

        /** 타입 인자 앞에 쓰는 변성 표기다. 그 뒤의 괄호는 타입을 묶은 괄호다(`List<out (Int)>`). */
        val VARIANCE_KEYWORDS = setOf("in", "out")
        /** 타입 인자 안에서 타입 이름 앞에 공백을 두고 오는 낱말이다. Java의 와일드카드 경계(`? extends Site`)도 같은 모양이다. */
        val TYPE_PREFIX_WORDS = VARIANCE_KEYWORDS + setOf("suspend", "extends", "super")

        /** 지역 선언의 머리(`val`·`var`와 이름)다. 해석기가 묻는 이름은 참조 모양(ASCII 식별자)이다. */
        val LOCAL_HEAD: java.util.regex.Pattern = Regex("\\b(val|var)\\s+([A-Za-z_]\\w*)\\b").toPattern()

        /** 머리 뒤의 꼬리(타입 표기와 `=`)다. [LOCAL_HEAD]의 끝에서 [java.util.regex.Matcher.lookingAt]으로 맞춘다. */
        val LOCAL_TAIL: java.util.regex.Pattern = Regex("\\s*(?::[^=\\n]+)?=(?!=)").toPattern()
    }
}

/** import 한 줄이다. [path]가 `*`로 끝나면 패키지 전체 import다. */
internal data class RouteImport(val path: String, val alias: String?)

/** 타입 선언의 머리 시작과 몸체 범위다. 몸체가 없으면 [bodyStart]가 -1이다. [companion]은 이름이 있는 동반 객체에서도 참이다. */
internal data class RouteTypeDecl(
    val name: String,
    val start: Int,
    val bodyStart: Int,
    val bodyEnd: Int,
    val headerEnd: Int = bodyStart,
    val companion: Boolean = false,
)

/**
 * 함수 선언의 범위와 매개변수다. [end]는 블록·식 몸체의 끝이다. [isExtension]은 수신 타입이 있는 Kotlin 확장 함수다.
 *
 * @property receiverType 확장 함수의 수신 타입 이름이다(제네릭 인자·`?` 제외). 이름으로 읽지 못한 수신 타입이면 null이다
 * @property receiverArguments 수신 타입에 적은 타입 인자 원문들이다(`List<String>.invoke`의 `String`). 함수 자신의 타입 매개변수는
 *   `*`이고, 함수 타입을 상한으로 둔 것은 [UPPER_BOUND_ARGUMENT]와 그 상한이다. 감싸는 타입의 것은 `*` 뒤에 이름이 붙는다
 *   ([ENCLOSING_PARAMETER])
 */
internal data class RouteFunctionDecl(
    val name: String,
    val start: Int,
    val bodyStart: Int,
    val end: Int,
    val parameters: List<RouteParameter>,
    val isExtension: Boolean = false,
    val receiverType: String? = null,
    val receiverArguments: List<String> = emptyList(),
)

/**
 * 선언 하나(함수나 타입)가 머리에 적은 타입 매개변수들이다.
 *
 * @property bounds 이름 → 상한 원문이다. 상한이 없거나 읽지 않으면 빈 문자열이다
 * @property offset 그 선언의 머리가 시작하는 자리다. 상한에 쓴 타입 이름은 여기서 보이는 것이다 — 타입의 몸체에 선언한 중첩 타입은 그
 *   타입의 머리에서 보이지 않는다
 * @property named 감싸는 타입의 것이라 표기에 이름을 남기는지다([ENCLOSING_PARAMETER])
 */
internal class TypeParameterFrame(val bounds: Map<String, String>, val offset: Int, val named: Boolean = false)

/**
 * 감싸는 선언의 타입 매개변수를 수신 타입으로 쓴 확장 함수 `invoke`다([RouteSourceFile.typeParameterInvokes]).
 *
 * @property parameter 수신 타입으로 쓴 타입 매개변수의 이름이다
 * @property declared 그 타입 매개변수를 선언한 머리가 시작하는 위치다([TypeParameterFrame.offset])
 */
internal class TypeParameterInvoke(val function: RouteFunctionDecl, val parameter: String, val declared: Int)

/**
 * 호출 자리에서 값의 타입을 좁혔을 수 있는 검사나 캐스트 하나다([RouteSourceFile.narrowings]).
 *
 * @property type 좁혀진 타입의 표기다(`is Child`의 `Child`). 어느 타입인지 읽지 못하면 null이다
 * @property offset [type]의 이름을 푸는 위치다. 그 검사를 적은 자리이거나, 견준 상대를 선언한 자리다
 * @property operand `===`·`!==`로 견준 상대의 이름이다(`call === other`의 `other`). 값은 그 상대의 타입으로 좁혀진다. 이름 하나가
 *   아니거나 다른 검사면 null이다
 */
internal class Narrowing(val type: String?, val offset: Int, val operand: String? = null)

/**
 * `typealias` 선언 하나다([RouteSourceFile.typeAliasDeclarations]).
 *
 * @property start 선언이 시작하는 위치다. [target]의 이름은 여기서 푼다
 * @property generic 타입 매개변수가 있는지다(`typealias Names<T> = List<T>`)
 * @property target 가리키는 타입 표기 원문이다
 */
internal class TypeAliasDecl(val start: Int, val generic: Boolean, val target: String)

/**
 * [RouteFunctionDecl.receiverArguments]에서 상한만 아는 타입 앞에 붙는 표시다(`* : (() -> String)`). 상한은 괄호로 묶는다. 소스에 쓸
 * 수 있는 타입 표기가 아니어서 소스의 타입 인자와 겹치지 않는다. 그 자리는 상한과 같은 타입이 아니라 상한의 하위 타입을 받는다.
 */
internal const val UPPER_BOUND_ARGUMENT = "* : "

/**
 * [RouteFunctionDecl.receiverArguments]에서 감싸는 타입의 타입 매개변수 자리에 붙는 표시다(`*R`, `*R?`, `*R : (() -> Int)`). 첫
 * 묶음이 그 이름이다. 부르는 자리가 감싸는 타입에 준 타입 인자를 알면(`Scope<String>`) 그 타입으로 읽고, 모르면 이름을 뗀 표기(`*`,
 * [UPPER_BOUND_ARGUMENT])로 읽는다. 소스에 쓸 수 있는 타입 표기가 아니다.
 */
internal val ENCLOSING_PARAMETER = Regex("\\*([A-Za-z_]\\w*)")

/**
 * Kotlin 문자열 템플릿의 단순 이름 보간(`$name`, `` $`name` ``)이 [start]에서 시작하면 그 끝(다음 문자 위치)이다. 보간이 아니면
 * [start]다.
 *
 * 컴파일러 lexer와 같은 규칙이다 — 이름은 글자나 `_`로 시작하고 글자·숫자·`_`가 잇는다. 글자와 숫자는 ASCII가 아니라 유니코드
 * 범주로 본다(`$식별자`, `$id한글`). 시작 판정과 소비 범위가 다르면 이름 일부가 리터럴 경로로 남거나 읽기가 실패한다.
 */
internal fun kotlinTemplateNameEnd(body: String, start: Int): Int {
    if (body.getOrNull(start) == '`') {
        val close = body.indexOf('`', start + 1)
        return if (close > start + 1 && '\n' !in body.substring(start, close)) close + 1 else start
    }
    var index = start
    while (index < body.length) {
        val point = body.codePointAt(index)
        val part = point == '_'.code || Character.isLetter(point) || index > start && Character.isDigit(point)
        if (!part) break
        index += Character.charCount(point)
    }
    return index
}

/**
 * 이름만으로 속성을 줄 수 있는 수신 객체 하나다([RouteSourceFile.implicitReceivers]).
 *
 * @property typeName 확장 함수 머리에 쓴 수신 타입 이름이다. 람다 수신 객체이거나 읽지 못했으면 null이다
 * @property expression 수신 객체 람다의 수신 객체 식(가려진 원문)이다. 확장 함수면 null이다
 * @property start 타입 이름이나 식의 이름을 푸는 위치다
 * @property arguments 확장 함수 머리의 수신 타입에 적은 타입 인자들이다([RouteFunctionDecl.receiverArguments])
 */
internal class ImplicitReceiver(val typeName: String?, val expression: String?, val start: Int, val arguments: List<String> = emptyList())

/**
 * 타입 표기에서 제네릭 인자와 `?`를 뗀 이름이다(`pkg.Site<T>?` → `pkg.Site`). 점으로 이은 식별자가 아니면(함수 타입 등) null이다.
 * 타입 전체를 묶은 괄호는 벗기고 읽는다(`(Site)?` → `Site`). 제네릭 수신 타입을 쓴 함수 타입(`List<String>.() -> Int`)도 함수
 * 타입이다 — 앞의 `List`는 그 타입의 이름이 아니다.
 */
internal fun plainTypeName(text: String): String? = withoutTypeParentheses(text).takeUnless(::hasOuterArrow)
    ?.run { substringBefore('<').trim().trimEnd('?').trim().takeIf { PLAIN_TYPE_NAME.matches(it) }?.replace(Regex("\\s+"), "") }

/**
 * 타입 표기 전체를 묶은 괄호를 벗긴 표기다(`(Int)` → `Int`, `(List<Int>)?` → `List<Int>?`). 괄호 뒤의 `?`는 남긴다. 표기 일부만 묶은
 * 괄호(`(Int) -> String`)와 함수 타입을 묶은 괄호(`((Int) -> String)?`, 그 `?`는 함수 타입 전체의 것이다)는 그대로 둔다. 함수 타입은
 * 화살표가 묶음의 맨 바깥에 있을 때다 — 타입 인자 안의 화살표는 그 타입 인자의 것이다(`(Map<Int, () -> String>)` → `Map<Int, () -> String>`).
 */
internal fun withoutTypeParentheses(text: String): String {
    var type = text.trim()
    while (type.startsWith('(')) {
        val grouped = type.trimEnd('?').trimEnd()
        var depth = 0
        val close = grouped.indices.firstOrNull { index ->
            when (grouped[index]) { '(' -> depth++; ')' -> depth-- }
            depth == 0
        }
        val inner = grouped.substring(1, close ?: break)
        if (close != grouped.lastIndex || hasOuterArrow(inner)) break
        type = inner.trim() + type.substring(grouped.length).trim()
    }
    return type
}

/**
 * 타입 표기 [text]가 함수 타입인지 본다(`(Int) -> String`, `Site.() -> Unit`, `((Int) -> String)?`). 타입 인자에만 함수 타입이 있는
 * 표기는 아니다(`(Map<Int, () -> String>)`).
 */
internal fun isFunctionType(text: String): Boolean = withoutTypeParentheses(text).let { it.startsWith('(') || hasOuterArrow(it) }

/** 함수 타입 표기 하나의 매개변수 타입 원문들, 반환 타입 원문, 함수 타입 전체가 nullable인지다([functionTypeTexts]). */
internal class FunctionTypeTexts(val parameters: List<String>, val result: String, val nullable: Boolean)

/**
 * 함수 타입 표기 [text]를 매개변수 타입들과 반환 타입으로 가른다(`(id: Int, String) -> List<Int>` → `Int`, `String`과 `List<Int>`).
 * 함수 타입을 묶은 괄호는 벗기고 그 뒤의 `?`는 nullable로 읽는다(`((Int) -> String)?`). 매개변수 목록으로 시작하지 않는 표기 —
 * 함수 타입이 아니거나, 수신 타입(`Site.() -> Unit`), `suspend`, 어노테이션이 붙은 함수 타입 — 는 null이다.
 */
internal fun functionTypeTexts(text: String): FunctionTypeTexts? {
    var type = withoutTypeParentheses(text)
    var nullable = false
    // 여기까지 남은 바깥 괄호는 함수 타입을 묶은 것이다([withoutTypeParentheses]).
    while (type.startsWith('(') && !hasOuterArrow(type)) {
        val grouped = type.trimEnd('?').trimEnd()
        if (!grouped.endsWith(')')) return null
        nullable = nullable || grouped.length < type.length
        type = grouped.substring(1, grouped.length - 1).trim()
    }
    if (!type.startsWith('(')) return null
    var depth = 0
    val close = type.indices.firstOrNull { index ->
        when (type[index]) { '(' -> depth++; ')' -> depth-- }
        depth == 0
    } ?: return null
    // 매개변수 목록 바로 뒤가 화살표가 아니면 묶은 수신 타입이다(`(Int).(String) -> String`).
    val result = type.substring(close + 1).trim().takeIf { it.startsWith("->") }?.removePrefix("->")?.trim() ?: return null
    val parameters = typeArgumentTexts("T<${type.substring(1, close)}>").filter { it.isNotEmpty() }.map { it.replace(FUNCTION_PARAMETER_NAME, "") }
    return FunctionTypeTexts(parameters, result, nullable)
}

/**
 * 함수 타입 표기 [text]가 nullable인지 본다 — 함수 타입을 묶은 괄호 뒤에 `?`가 있을 때다(`(Site.() -> Unit)?`). 화살표 뒤의 `?`는
 * 반환 타입의 것이다(`Site.() -> Int?`).
 */
internal fun isNullableFunctionType(text: String): Boolean = withoutTypeParentheses(text).let { it.trimEnd().endsWith('?') && !hasOuterArrow(it) }

/** 함수 타입의 매개변수에 붙인 이름이다(`(id: Int) -> String`의 `id:`). */
private val FUNCTION_PARAMETER_NAME = Regex("^[A-Za-z_]\\w*\\s*:\\s*")

/** [type]의 꺾쇠와 괄호 밖에 화살표(`->`)가 있는지 본다. 있으면 [type] 자신이 함수 타입이다. */
private fun hasOuterArrow(type: String): Boolean {
    var depth = 0
    for (index in type.indices) when (type[index]) {
        '<', '(' -> depth++
        ')' -> depth--
        '>' -> if (type.getOrNull(index - 1) != '-') depth-- else if (depth == 0) return true
    }
    return false
}

/**
 * 이름 하나로 된 타입 표기 끝에 적은 타입 인자 원문들이다(`Map<String, List<Int>>?` → `String`, `List<Int>`). 타입 인자가 없거나 이름
 * 하나에 붙은 모양이 아니면(`Outer<A>.Inner`, 함수 타입) 빈 목록이다. 표기는 여러 줄에 걸쳐도 되고 끝 쉼표가 있어도 된다. 타입 전체를
 * 묶은 괄호는 표기와 각 인자에서 벗긴다(`MutableList<(List<Int>)?>` → `List<Int>?`).
 */
internal fun typeArgumentTexts(text: String): List<String> {
    val type = withoutTypeParentheses(text).trimEnd('?').trimEnd()
    val open = type.indexOf('<')
    if (open < 0 || !type.endsWith('>') || plainTypeName(type) == null) return emptyList()
    val arguments = mutableListOf<String>()
    var depth = 0
    var start = open + 1
    for (index in open until type.length) when (type[index]) {
        '<', '(' -> depth++
        ')' -> depth--
        // `->`의 `>`는 함수 타입의 화살표다.
        '>' -> if (type[index - 1] != '-' && --depth == 0) {
            if (index != type.lastIndex) return emptyList()
            // 마지막 쉼표 뒤의 빈자리(`MutableList<Int,>`)는 인자가 아니다.
            val last = withoutTypeParentheses(type.substring(start, index))
            return if (last.isEmpty() && arguments.isNotEmpty()) arguments else arguments + last
        }
        ',' -> if (depth == 1) { arguments += withoutTypeParentheses(type.substring(start, index)); start = index + 1 }
    }
    return emptyList()
}

private val PLAIN_TYPE_NAME = Regex("[A-Za-z_]\\w*(?:\\s*\\.\\s*[A-Za-z_]\\w*)*")

/**
 * 생성자 호출 하나로 된 식(`Site("x")`, `pkg.Site<T>(…)`, Java `new Site(…)`)이 만드는 타입 이름이다. 대문자로 시작하는 이름의 호출이
 * 식 전체일 때만 읽는다 — 뒤에 사슬이 이어지면(`Site("x").copy()`) 다른 타입일 수 있다.
 *
 * @param masked 문자열 내용을 가린 식이다. 괄호 짝을 문자열 밖에서 센다
 */
internal fun constructedTypeName(masked: String): String? {
    val text = masked.trim()
    val match = CONSTRUCTION.matchAt(text, 0) ?: return null
    val open = match.range.last
    var depth = 0
    for (index in open until text.length) when (text[index]) {
        '(' -> depth++
        ')' -> if (--depth == 0) return match.groupValues[1].replace(Regex("\\s+"), "").takeIf { index == text.length - 1 }
    }
    return null
}

private val CONSTRUCTION = Regex("(?:new\\s+)?((?:[a-z_]\\w*\\s*\\.\\s*)*[A-Z]\\w*(?:\\s*\\.\\s*[A-Z]\\w*)*)\\s*(?:<[^()]*>)?\\s*\\(")

/** 함수 매개변수 이름과 단순 타입 이름이다. */
internal data class RouteParameter(val name: String, val type: String)

/**
 * 파일 수준 상수다.
 *
 * @property owners 감싸는 타입 사슬이다(바깥 → 안쪽)
 * @property offset 선언 위치다. 값은 사용 위치가 아니라 이 위치의 문맥에서 푼다
 * @property isPrivate 다른 파일에서 보이지 않는다
 * @property isPackagePrivate 접근 수식어가 없는 Java 클래스 필드다. 다른 패키지의 하위 타입은 물려받지 않는다
 */
internal data class RouteConstant(
    val name: String,
    val owners: List<RouteTypeDecl>,
    val expression: String,
    val offset: Int,
    val isPrivate: Boolean = false,
    val isPackagePrivate: Boolean = false,
)

/**
 * 지역 선언이다.
 *
 * @property isVal 거짓(`var`)이면 값을 증명하지 않는다
 * @property initializer 초기식 원문이다
 * @property offset 선언(`val`·`var`) 위치다. 초기식의 이름은 사용 위치가 아니라 여기서 보이는 선언이다
 * @property initializerOffset 초기식 원문이 시작하는 위치다
 */
internal data class RouteLocal(val isVal: Boolean, val initializer: String, val offset: Int, val initializerOffset: Int)

/**
 * 지역 이름을 묶은 가장 가까운 자리다([RouteSourceFile.localBinding]).
 *
 * @property declaration 초기식 있는 `val`·`var`다. 값을 모르는 자리(람다·반복 변수, 매개변수 등)면 null이다
 * @property parameterOf 이름을 매개변수로 묶은 범위다. 매개변수가 아니면 null이다
 */
internal class LocalBinding(val declaration: RouteLocal?, val parameterOf: RouteFunctionDecl?)

/**
 * 경로 식을 [UrlPart] 조각으로 푸는 해석기다.
 *
 * 리터럴·Kotlin 템플릿·`+` 연결·상수·같은 함수의 `val`을 따라간다. query 꼬리임을 증명한
 * 지역 `val`은 [UrlPart.QueryTail]로 표시한다. 따라갈 수 없는 식은 [UrlPart.Value]로 남긴다.
 *
 * @param declarations 상수를 찾을 색인이다. 기본값은 [file]만 보므로 다른 파일의 상수는 값 조각으로 남는다
 */
internal class RoutePathResolver(
    private val file: RouteSourceFile,
    private val declarations: SourceDeclarations = SourceDeclarations(listOf(file)),
) {
    /**
     * [expression]을 [offset] 위치 문맥에서 조각으로 푼다. 펼침이 [ExpansionBudget]을 넘으면 식 전체가 값 조각 하나다 — 서로를
     * 여러 번 잇는 상수가 펼침을 fan-out^깊이 번으로 늘리지 못하게 하고, 앞부분만 펼친 조각을 증명된 접두사로 남기지 않는다.
     *
     * @param expression 인자·초기식 원문
     * @param offset 식이 쓰인 소스 위치(가림·지역 선언 판정용)
     */
    fun parts(expression: String, offset: Int): List<UrlPart> {
        val budget = ExpansionBudget()
        val resolved = parts(expression, offset, 0, budget)
        return if (budget.exhausted) listOf(UrlPart.Value(unwrapParentheses(expression.trim()), offset)) else resolved
    }

    /**
     * 식 하나가 펼침 한 번이다. 식을 나누고 읽는 일은 식 길이만큼 들므로 그 길이를 [budget]의 읽은 문자 수로 센다. 문자열 리터럴
     * 본문은 새로 만든 문자 수로 센다.
     */
    private fun parts(expression: String, offset: Int, depth: Int, budget: ExpansionBudget): List<UrlPart> {
        if (!budget.scan(expression.length)) return listOf(UrlPart.Value(expression, offset))
        val trimmed = unwrapParentheses(expression.trim())
        if (depth > MAX_DEPTH || trimmed.isEmpty() || !budget.step()) return listOf(UrlPart.Value(trimmed, offset))
        val terms = splitConcatenation(trimmed)
        if (terms.size > 1) return terms.flatMap { parts(it, offset, depth + 1, budget) }
        stringLiteralBody(trimmed)?.let { (body, raw) ->
            return if (budget.produce(body.length)) templateParts(body, raw, offset, depth, budget) else listOf(UrlPart.Value(trimmed, offset))
        }
        return reference(trimmed, offset, depth, budget) ?: listOf(UrlPart.Value(trimmed, offset))
    }

    /** 문자열 리터럴 인자 값을 푼다 — 보간이 있거나 리터럴이 아니면 null이다. 펼침이 예산을 넘어도 null이다. */
    fun literalValue(expression: String, offset: Int): String? = literalValue(expression, offset, 0, ExpansionBudget())

    /**
     * 펼침 도중의 증명(query 꼬리 접두사)은 바깥 호출의 [depth]와 [budget]을 이어 쓴다. 서로를 가리키는 상수는 증명이 같은 선언으로
     * 돌아온다. 깊이를 0으로 되돌리면 [MAX_DEPTH]가 그 순환을 끊지 못하고, 펼침 예산은 횟수만 세므로 예산보다 스택이 먼저 고갈된다.
     */
    private fun literalValue(expression: String, offset: Int, depth: Int, budget: ExpansionBudget): String? {
        val resolved = parts(expression, offset, depth, budget)
        if (budget.exhausted) return null
        return resolved.singleOrNull()?.let { it as? UrlPart.Literal }?.text
            ?: if (resolved.isNotEmpty() && resolved.all { it is UrlPart.Literal }) {
                resolved.joinToString("") { (it as UrlPart.Literal).text }
            } else null
    }

    /** 식별자·`Owner.NAME` 참조를 상수·지역 `val`로 따라간다. */
    private fun reference(expression: String, offset: Int, depth: Int, budget: ExpansionBudget): List<UrlPart>? {
        if (!REFERENCE.matches(expression)) return null
        val name = expression.substringAfterLast('.')
        val qualifier = expression.substringBeforeLast('.', "")
        if (qualifier.isEmpty()) {
            file.localDeclaration(name, offset)?.let { local -> return localParts(expression, local, offset, depth, budget) }
            if (file.isShadowed(name, offset)) return null
        }
        val (owner, constant) = declarations.findConstant(file, qualifier, name, offset) as? ConstantLookup.Found ?: return null
        val resolver = if (owner === file) this else RoutePathResolver(owner, declarations)
        // 상수 식의 이름은 선언한 파일의 선언 위치에서 읽는다. 사용 위치에서 읽으면 호출자의 지역 선언이 섞인다.
        val resolved = resolver.parts(constant.expression, constant.offset, depth + 1, budget)
        if (resolved.any { it is UrlPart.QueryTail }) return null
        // 다른 파일에서만 뜻이 있는 이름을 남기면 호출자가 이 파일의 매개변수·선언으로 읽는다. 여기서 쓴 참조로 바꿔 남긴다.
        return if (owner === file) resolved else resolved.map { if (it is UrlPart.Value) UrlPart.Value(expression, offset) else it }
    }

    /**
     * 지역 `val`은 query 꼬리 증명을 먼저 하고, 아니면 초기식을 따라간다. `var`는 값이 바뀔 수 있다. 초기식의 이름은 선언 위치에서 읽는다 —
     * 사용 위치에서 읽으면 그 사이에 같은 이름을 다시 선언한 블록이나 지역 함수의 값이 섞인다.
     */
    private fun localParts(expression: String, local: RouteLocal, offset: Int, depth: Int, budget: ExpansionBudget): List<UrlPart> {
        if (!local.isVal) return listOf(UrlPart.Value(expression, offset))
        // query 꼬리 증명은 초기식을 처음부터 읽는다.
        if (!budget.scan(local.initializer.length)) return listOf(UrlPart.Value(expression, offset))
        if (provesQueryTail(local.initializer, local.offset, depth, budget)) return listOf(UrlPart.QueryTail(expression))
        val resolved = parts(local.initializer, local.offset, depth + 1, budget)
        val opaque = resolved.size == 1 && resolved.single() is UrlPart.Value
        return if (opaque) listOf(UrlPart.Value(expression, offset)) else resolved
    }

    /**
     * 초기식의 비어 있지 않은 값이 모두 `?`로 시작함을 증명한다(`compose.suffix`).
     *
     * 받는 모양: `"?..."` 리터럴, `"?" + ...` 연결, `prefix = "?"`인 `joinToString`, `let { "?..." }`
     * 람다, 두 가지가 모두 증명되는 `if … else …`. `?.` 사슬은 `.orEmpty()`·`?: ""` 대체값이 있어야 한다.
     *
     * @param depth 이 증명을 부른 펼침의 깊이다. 접두사 식은 한 단계 더 깊은 곳에서 풀어 [MAX_DEPTH]가 순환을 끊게 한다
     * @param budget 이 증명을 부른 펼침의 예산이다. 접두사 식을 푸는 일도 같은 예산에서 쓴다
     */
    fun provesQueryTail(initializer: String, offset: Int, depth: Int, budget: ExpansionBudget): Boolean {
        val text = initializer.trim()
        val (core, fallback) = splitEmptyFallback(text)
        if (isEmptyLiteral(core)) return true
        if ("?." in core && !fallback) return false
        return startsWithQuestionMark(core, offset, depth, budget) || provesConditional(core, offset, depth, budget)
    }

    private fun splitEmptyFallback(text: String): Pair<String, Boolean> {
        ORDER_EMPTY_SUFFIXES.forEach { suffix ->
            if (text.endsWith(suffix)) return text.removeSuffix(suffix).trim() to true
        }
        val elvis = Regex("\\?:\\s*\"\"$").find(text)
        return if (elvis != null) text.substring(0, elvis.range.first).trim() to true else text to false
    }

    private fun startsWithQuestionMark(core: String, offset: Int, depth: Int, budget: ExpansionBudget): Boolean {
        val first = splitConcatenation(unwrapParentheses(core)).first()
        stringLiteralBody(first)?.let { (body, _) -> return body.startsWith('?') }
        JOIN_TO_STRING.find(core)?.let { match ->
            val open = match.range.last
            val close = balancedEnd(core, open)
            if (close == core.lastIndex) {
                val prefix = callArguments(core, open, close).firstNamed("prefix") ?: return false
                return literalValue(prefix, offset, depth + 1, budget)?.startsWith('?') == true
            }
        }
        val lambda = LAMBDA_OPEN.findAll(core).lastOrNull { templateExpressionEnd(core, it.range.last) == core.lastIndex }
        if (lambda != null) {
            val inside = core.substring(lambda.range.last + 1, core.length - 1).trim()
            val body = LAMBDA_PARAMETER.find(inside)?.let { inside.substring(it.range.last + 1) } ?: inside
            return body.isNotBlank() && startsWithQuestionMark(body.trim(), offset, depth, budget)
        }
        return false
    }

    /** `if (c) A else B`의 두 가지가 모두 `?` 시작이거나 빈 문자열인지 본다. */
    private fun provesConditional(core: String, offset: Int, depth: Int, budget: ExpansionBudget): Boolean {
        if (!core.startsWith("if")) return false
        val open = core.indexOf('(')
        val close = balancedEnd(core, open).takeIf { open >= 0 && it > open } ?: return false
        val branches = core.substring(close + 1).split(ELSE, limit = 2)
        if (branches.size != 2) return false
        return branches.all { branch ->
            val value = branch.trim().removeSurrounding("{", "}").trim()
            isEmptyLiteral(value) || startsWithQuestionMark(value, offset, depth, budget)
        }
    }

    private fun isEmptyLiteral(text: String): Boolean = text == "\"\"" || text == "\"\"\"\"\"\""

    /** Kotlin 템플릿 본문을 리터럴·보간 조각으로 나눈다. Java 문자열에는 보간이 없다. */
    private fun templateParts(body: String, raw: Boolean, offset: Int, depth: Int, budget: ExpansionBudget): List<UrlPart> {
        if (file.isJava) return listOf(UrlPart.Literal(decodeLiteral(body)))
        val result = mutableListOf<UrlPart>()
        val text = StringBuilder()
        var index = 0
        fun flush() { if (text.isNotEmpty()) { result += UrlPart.Literal(text.toString()); text.clear() } }
        while (index < body.length) {
            val character = body[index]
            when {
                body.isDollarLiteral(index) -> { text.append('$'); index += 6 }
                !raw && character == '\\' -> {
                    val width = if (body.getOrNull(index + 1) == 'u') 6 else 2
                    text.append(decodeLiteral(body.substring(index, (index + width).coerceAtMost(body.length))))
                    index += width
                }
                character == '$' && body.getOrNull(index + 1) == '{' -> {
                    val close = templateExpressionEnd(body, index + 1)
                    flush()
                    result += interpolation(body.substring(index + 2, close), offset, depth, budget)
                    index = close + 1
                }
                character == '$' && kotlinTemplateNameEnd(body, index + 1) > index + 1 -> {
                    // 이름의 시작과 끝을 같은 규칙으로 읽는다. 상수로 풀지 못하는 이름(`$식별자`)도 통째로 값 조각 하나다.
                    val end = kotlinTemplateNameEnd(body, index + 1)
                    flush()
                    result += interpolation(body.substring(index + 1, end).removeSurrounding("`"), offset, depth, budget)
                    index = end
                }
                else -> { text.append(character); index++ }
            }
        }
        flush()
        return result
    }

    /** 보간 식 하나를 따라간다 — 참조가 아니면 값 조각이다. 보간 하나가 펼침 한 번이다. */
    private fun interpolation(expression: String, offset: Int, depth: Int, budget: ExpansionBudget): List<UrlPart> {
        val trimmed = expression.trim()
        if (!budget.step()) return listOf(UrlPart.Value(trimmed, offset))
        return reference(trimmed, offset, depth + 1, budget) ?: listOf(UrlPart.Value(trimmed, offset))
    }

    private companion object {
        const val MAX_DEPTH = 8
        val REFERENCE = Regex("[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)*")
        val JOIN_TO_STRING = Regex("\\bjoinToString\\s*\\(")
        val LAMBDA_OPEN = Regex("\\.\\s*(?:let|run)\\s*\\{")
        val LAMBDA_PARAMETER = Regex("^[A-Za-z_]\\w*\\s*->")
        val ELSE = Regex("\\belse\\b")
        val ORDER_EMPTY_SUFFIXES = listOf(".orEmpty()", "?.orEmpty()")
    }
}

/**
 * 값 해석기(설정 플레이스홀더·어노테이션 상수 식·경로 식)의 최상위 호출 하나가 쓸 수 있는 작업량이다.
 *
 * 해석기는 재귀 깊이만 제한하므로, 단계마다 다음 이름을 여러 번 참조하는 입력에서는 펼침이 fan-out^깊이 번으로 늘어난다.
 * 잎이 빈 문자열이면 메모리는 늘지 않고 CPU만 오래 쓴다. 그래서 펼침 횟수와 펼치며 새로 만든 문자 수(결과와 중간 조각)에
 * 상한을 둔다. 경로 식 해석기는 펼치며 읽은 식 문자 수도 센다. 펼침 한 번은 식 길이만큼 일하므로, 큰 식을 여러 번 따라가는
 * 입력은 횟수 상한 안에서도 횟수 × 식 길이만큼 일할 수 있다. 넘으면 해석기는 그 값을 기존의 풀지 못한 표현으로 돌려주고,
 * 호출자는 이미 있는 dynamic·unresolved 한계로 집계한다. 정상 경로 식은 상한에 한참 못 미친다. 최상위 호출마다 새로 만들고
 * 다른 호출과 나눠 쓰지 않는다.
 */
internal class ExpansionBudget {
    private var steps = 0
    private var chars = 0
    private var scanned = 0

    /** 상한을 넘었다. 한 번 넘으면 같은 최상위 호출의 남은 펼침도 모두 거절한다. */
    var exhausted: Boolean = false
        private set

    /** 펼침(식 하나를 계산하거나 이름 하나를 따라가는 일) 한 번을 쓴다. 상한을 넘었으면 거짓이다. */
    fun step(): Boolean {
        if (!exhausted && ++steps > MAX_STEPS) exhausted = true
        return !exhausted
    }

    /** 펼치며 새로 만든 문자 [count]개를 쓴다. 상한을 넘었으면 거짓이다. */
    fun produce(count: Int): Boolean {
        if (!exhausted) {
            if (count > MAX_CHARS - chars) exhausted = true else chars += count
        }
        return !exhausted
    }

    /** 펼치며 읽을 식 문자 [count]개를 쓴다. 상한을 넘었으면 거짓이다. */
    fun scan(count: Int): Boolean {
        if (!exhausted) {
            if (count > MAX_SCANNED - scanned) exhausted = true else scanned += count
        }
        return !exhausted
    }

    private companion object {
        /** 정상 매핑·호출 경로는 펼침 수십 번이면 끝난다. */
        const val MAX_STEPS = 10_000

        /** 경로 템플릿 상한([RouteUrlRules.MAX_TEMPLATE_LENGTH])을 한참 넘는 크기다. */
        const val MAX_CHARS = 64 * 1024

        /** 정상 경로 식은 한 번 풀 때 수십~수백 자를 읽는다. 큰 식을 여러 번 따라가는 입력만 이 상한에 닿는다. */
        const val MAX_SCANNED = 1024 * 1024
    }
}

/** 문자열 리터럴 전체면 (본문, raw 여부)를 돌려준다. 템플릿 안의 중첩 문자열도 건너뛴다. */
internal fun stringLiteralBody(expression: String): Pair<String, Boolean>? {
    val text = expression.trim()
    if (!text.startsWith('"')) return null
    val end = skipString(text, 0)
    if (end != text.length) return null
    return if (text.startsWith("\"\"\"")) text.substring(3, text.length - 3) to true
    else text.substring(1, text.length - 1) to false
}

/**
 * [start]의 `"`에서 시작하는 문자열 리터럴 끝 다음 위치를 돌려준다. Kotlin `${…}` 안의 중첩
 * 문자열과 괄호를 따라가며, 닫히지 않으면 텍스트 길이를 돌려준다.
 */
internal fun skipString(text: String, start: Int): Int {
    val raw = text.startsWith("\"\"\"", start)
    var index = start + if (raw) 3 else 1
    while (index < text.length) {
        when {
            raw && text.startsWith("\"\"\"", index) -> {
                var end = index + 3
                while (end < text.length && text[end] == '"') end++ // 닫는 따옴표 뒤의 따옴표는 본문에 속한다.
                return end
            }
            !raw && text[index] == '\\' -> index += 2
            !raw && text[index] == '"' -> return index + 1
            text[index] == '$' && text.getOrNull(index + 1) == '{' -> index = templateExpressionEnd(text, index + 1) + 1
            else -> index++
        }
    }
    return text.length
}

/** `${`의 `{` 위치부터 짝이 맞는 `}` 위치다. 중첩 문자열·중괄호를 따라간다. */
internal fun templateExpressionEnd(text: String, open: Int): Int {
    var depth = 0
    var index = open
    while (index < text.length) {
        when (text[index]) {
            '"' -> { index = skipString(text, index); continue }
            '{' -> depth++
            '}' -> { depth--; if (depth == 0) return index }
        }
        index++
    }
    return text.length - 1
}

/** 최상위 `+`로 연결된 항을 나눈다. 문자열·괄호 안의 `+`와 `++`·`+=`는 나누지 않는다. */
internal fun splitConcatenation(expression: String): List<String> {
    val terms = mutableListOf<String>()
    var depth = 0
    var start = 0
    var index = 0
    while (index < expression.length) {
        val character = expression[index]
        when {
            character == '"' -> { index = skipString(expression, index); continue }
            character == '\'' -> { index = skipCharLiteral(expression, index); continue }
            character in "([{" -> depth++
            character in ")]}" -> depth--
            character == '+' && depth == 0 && isBinaryPlus(expression, index) -> {
                terms += expression.substring(start, index).trim()
                start = index + 1
            }
        }
        index++
    }
    terms += expression.substring(start).trim()
    return terms.filter { it.isNotEmpty() }.ifEmpty { listOf(expression.trim()) }
}

private fun skipCharLiteral(text: String, start: Int): Int {
    var index = start + 1
    while (index < text.length && text[index] != '\'') index += if (text[index] == '\\') 2 else 1
    return index + 1
}

private fun isBinaryPlus(text: String, index: Int): Boolean {
    if (text.getOrNull(index + 1) == '+' || text.getOrNull(index + 1) == '=' || text.getOrNull(index - 1) == '+') return false
    val before = text.substring(0, index).trimEnd()
    return before.isNotEmpty() && before.last() !in "(=,+-*/%!<>&|?:"
}

/** 식 전체를 감싼 괄호를 벗긴다. */
internal fun unwrapParentheses(expression: String): String {
    var text = expression
    while (text.startsWith('(') && balancedEnd(text, 0) == text.lastIndex) text = text.substring(1, text.length - 1).trim()
    return text
}
