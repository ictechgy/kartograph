package dev.kartograph.index

/**
 * 소스 한 파일 안에서 값의 원천(지역 선언·매개변수·주 생성자 매개변수·속성과 그 대입·`return`)을 찾는 어휘 도구다.
 *
 * Retrofit base 해석([RetrofitInstanceResolver])과 Spring HTTP 클라이언트 해석([SpringClientResolver])이 같은 규칙으로
 * 선언을 따라가도록 한 벌로 둔다. 증명하지 못하면 null·빈 목록을 돌려준다 — 추측으로 다른 선언을 잇지 않는다.
 *
 * @param declarations 파일 밖 선언 색인이다
 */
internal class SourceScopes(val declarations: SourceDeclarations) {
    /** 감싸는 타입(안쪽부터)과 같은 파일 최상위에서 [name] 속성을 찾는다. */
    fun propertyInScope(file: RouteSourceFile, name: String, offset: Int): Pair<RouteSourceFile, SourceProperty>? {
        val chain = file.enclosingTypes(offset)
        for (depth in chain.size downTo 0) {
            val owners = chain.take(depth)
            val found = declarations.properties(file).filter { property ->
                property.name == name && property.containers.size == owners.size && property.containers.indices.all { property.containers[it] === owners[it] }
            }
            if (found.isNotEmpty()) return found.singleOrNull()?.let { file to it }
        }
        return null
    }

    /** 참조 `qualifier.name`이 가리키는 속성이다. 한정자가 없거나 `this`면 [propertyInScope], 그다음 다른 파일의 최상위 속성 순이다. */
    fun property(file: RouteSourceFile, qualifier: String, name: String, offset: Int): Pair<RouteSourceFile, SourceProperty>? =
        if (qualifier.isEmpty() || qualifier == "this") propertyInScope(file, name, offset) ?: declarations.findTopLevelProperty(file, name)
        else declarations.findMemberProperty(file, qualifier, name, offset)

    /** 가변 속성·필드에 대한 같은 파일의 대입(`name = …`, `this.name = …`) 우변 범위다. `null` 대입과 명명 인자는 뺀다. */
    fun assignments(file: RouteSourceFile, property: SourceProperty): List<IntRange> {
        val owner = property.containers.lastOrNull()?.name
        val qualifiers = listOfNotNull("this", owner).joinToString("|") { Regex.escape(it) }
        val pattern = Regex("(?<![\\w.])(?:(?:$qualifiers)\\s*\\.\\s*)?${Regex.escape(property.name)}\\s*=(?![=>])")
        return pattern.findAll(file.masked).mapNotNull { match ->
            val before = file.masked.substring(0, match.range.first).trimEnd()
            if (before.endsWith('(') || before.endsWith(',') || before.endsWith("val") || before.endsWith("var")) return@mapNotNull null
            if (match.range.first <= property.start && property.start <= match.range.last) return@mapNotNull null
            // 한정자 없는 대입은 속성의 소유 타입 몸체 안에서만, 같은 이름의 지역 변수·매개변수가 가리지 않을 때만 이 속성의 대입이다.
            val qualified = match.value.contains('.') && !match.value.trimStart().startsWith("this")
            if (!qualified && !assignsInOwnerScope(file, property, match.range.first)) return@mapNotNull null
            if (!match.value.contains('.') && shadowedLocally(file, property.name, match.range.first)) return@mapNotNull null
            val start = match.range.last + 1
            (start until file.statementEnd(start)).takeUnless { isNullLiteral(file, it) }
        }.toList()
    }

    /**
     * [offset]의 대입이 [property]의 스코프 안인지 본다 — 감싸는 타입 사슬이 속성의 소유 타입 사슬로 시작하고, 그 사이의 더 안쪽
     * 타입이 같은 이름의 속성을 따로 선언하지 않아야 한다(다른 class의 같은 이름 속성에 한 대입을 빌려 오지 않기 위해서다).
     */
    fun assignsInOwnerScope(file: RouteSourceFile, property: SourceProperty, offset: Int): Boolean {
        val chain = file.enclosingTypes(offset)
        val owners = property.containers
        if (chain.size < owners.size || owners.indices.any { chain[it] !== owners[it] }) return false
        val inner = chain.drop(owners.size)
        return declarations.properties(file).none { other ->
            other !== property && other.name == property.name && other.containers.lastOrNull()?.let { owner -> inner.any { it === owner } } == true
        }
    }

    /** [offset]을 감싸는 함수가 [name] 매개변수나 그 앞의 지역 선언(초기식 없는 Java 선언 포함)을 가지는지 본다. */
    fun shadowedLocally(file: RouteSourceFile, name: String, offset: Int): Boolean {
        val function = file.enclosingFunction(offset) ?: return false
        if (parameter(file, name, offset) != null) return true
        val escaped = Regex.escape(name)
        val declaration = Regex("\\b(?:val|var)\\s+$escaped\\b|\\b(?!(?:return|throw|else|new|case)\\b)[A-Za-z_][\\w.]*(?:<[^;=()]*>)?\\s+$escaped\\s*[;=,)]")
        val bodyStart = function.bodyStart.coerceAtLeast(function.start)
        return declaration.findAll(file.masked.substring(0, offset), bodyStart).any { file.inScope(it.range.first, offset) }
    }

    fun isNullLiteral(file: RouteSourceFile, range: IntRange): Boolean = file.masked.substring(range).trim() == "null"

    /**
     * 범위 안에서 그 범위를 가진 함수가 돌려주는 `return 식`의 식 범위다. 레이블 반환(`return@x`)과 `return null`은 뺀다. 중첩 선언
     * (지역 함수, 익명 객체·지역 클래스의 메서드, 익명 함수, Java 람다 블록) 안의 `return`은 그 선언의 반환이라 뺀다
     * ([RouteSourceFile.nestedDeclarationBodies]). provider 안에 쓴 `object : Interceptor`의 `return chain.proceed(…)`를 provider의
     * 값으로 읽으면 풀지 못한 값이 하나 더 생겨 base를 모르는 결합이 된다.
     */
    fun returnRanges(file: RouteSourceFile, body: IntRange): List<IntRange> = ownReturns(file, body).mapNotNull { match ->
        val start = match.range.last + 1
        (start until file.statementEnd(start)).takeUnless { isNullLiteral(file, it) || file.masked.substring(it).isBlank() }
    }.toList()

    /** 범위를 가진 선언 자신의 `return`이 있는지 본다. 중첩 선언의 `return`만 있으면 거짓이다. */
    fun hasReturn(file: RouteSourceFile, body: IntRange): Boolean = ownReturns(file, body).any()

    private fun ownReturns(file: RouteSourceFile, body: IntRange): Sequence<MatchResult> {
        val nested = file.nestedDeclarationBodies(body)
        return RETURN.findAll(file.masked.substring(0, (body.last + 1).coerceAtMost(file.masked.length)), body.first)
            .filter { match -> nested.none { match.range.first in it } }
    }

    /** 블록(람다 본문) 안 마지막 문장의 범위다. */
    fun lastStatement(file: RouteSourceFile, body: IntRange): IntRange? {
        var position = body.first
        var last: IntRange? = null
        while (position <= body.last) {
            val end = file.statementEnd(position).coerceAtMost(body.last + 1)
            if (file.masked.substring(position, end).isNotBlank()) last = position until end
            position = end + 1
        }
        return last
    }

    /**
     * [offset]에서 쓴 이름 [name]의 가장 가까운 지역 선언이다. 지역 이름이 아니거나 감싸는 함수의 매개변수([parameter])면 null이고, 그때만
     * 호출자가 매개변수·상수·속성으로 넘어간다.
     */
    fun local(file: RouteSourceFile, name: String, offset: Int): LocalName? {
        if (file.isJava) return javaInitializer(file, name, offset)
        // 뒤에 선언한 멤버도 바깥 타입의 같은 이름 속성보다 가깝다.
        val binding = file.localBinding(name, offset) ?: return if (file.declaredByLocalType(name, offset)) LocalName.Hidden else null
        binding.declaration?.let { return LocalName.Declared(it.isVal, it.initializerOffset until it.initializerOffset + it.initializer.length) }
        val own = binding.parameterOf != null && binding.parameterOf === file.enclosingFunction(offset) && parameter(file, name, offset) != null
        return if (own) null else LocalName.Hidden
    }

    /**
     * [offset]에서 쓴 이름 [name]을 묶은 가장 가까운 선언이 적어 둔 타입이다. 지역 선언, 감싸는 함수의 매개변수, 감싸는 타입(안쪽부터)의
     * 속성·주 생성자 매개변수, 같은 파일 최상위 속성 순이다.
     *
     * 파일 어딘가에 같은 이름을 다른 타입으로 선언한 자리가 있어도 여기서 보이는 가장 가까운 선언만 답이다. 그 선언의 타입을 읽지 못하면
     * (람다 매개변수, 구조 분해, 타입 표기 없는 호출 결과 등) 더 먼 선언으로 넘어가지 않고 [NearestType.Unknown]이다.
     */
    fun nearestType(file: RouteSourceFile, name: String, offset: Int): NearestType {
        if (file.isJava) javaLocalType(file, name, offset)?.let { return it }
        else {
            val binding = file.localBinding(name, offset)
            if (binding != null) {
                binding.declaration?.let { local ->
                    // `val x: T = …`의 표기가 먼저고, 없으면 초기식이 생성자 호출 하나일 때만 그 타입이다.
                    val head = file.masked.substring(local.offset, local.initializerOffset.coerceIn(local.offset, file.masked.length))
                    val annotated = LOCAL_TYPE.find(head)?.groupValues?.get(1)
                    val initializer = file.masked.substring(local.initializerOffset,
                        (local.initializerOffset + local.initializer.length).coerceAtMost(file.masked.length))
                    return typed(annotated?.let(::plainTypeName) ?: constructedTypeName(initializer).takeIf { annotated == null }, local.offset)
                }
                val scope = binding.parameterOf ?: return NearestType.Unknown
                return typed(functionParameters(file, scope).firstOrNull { it.name == name }?.rawType?.let(::plainTypeName), scope.start)
            }
            if (file.declaredByLocalType(name, offset)) return NearestType.Unknown
        }
        if (file.isShadowed(name, offset)) return NearestType.Unknown
        val chain = file.enclosingTypes(offset)
        for (depth in chain.size downTo 0) {
            val owners = chain.take(depth)
            // 타입의 속성은 그 동반 객체의 속성보다 먼저다.
            val found = propertiesOf(file, owners, name).ifEmpty {
                owners.lastOrNull()?.let { file.companions[it.start] }?.let { propertiesOf(file, owners + it, name) }.orEmpty()
            }
            if (found.isNotEmpty()) {
                val property = found.singleOrNull() ?: return NearestType.Unknown
                return typed(if (property.typeName != null) declaredTypeName(file, property)
                    else property.initializer?.let { constructedTypeName(file.masked.substring(it.first, (it.last + 1).coerceAtMost(file.masked.length))) }
                        ?.takeIf { property.getterBody == null && property.lazyBody == null }, property.start)
            }
            val owner = owners.lastOrNull() ?: continue
            // 주 생성자의 타입 표기는 그 타입의 중첩 타입도 본다.
            primaryConstructorParameter(file, owner, name)?.let { return typed(plainTypeName(it.second.rawType), owner.start + 1) }
            if (primaryConstructorMayDeclare(file, owner, name)) return NearestType.Unknown
        }
        return NearestType.Undeclared
    }

    /** [owners] 사슬 바로 아래에 선언한 [name] 속성들이다. 빈 사슬이면 파일 최상위다. */
    private fun propertiesOf(file: RouteSourceFile, owners: List<RouteTypeDecl>, name: String): List<SourceProperty> =
        declarations.properties(file).filter { it.name == name && it.containers == owners }

    /** 속성 선언에 적힌 타입 이름이다. [SourceProperty.typeName]은 한정을 떼므로(`other.Api` → `Api`) 선언 원문에서 다시 읽는다. */
    private fun declaredTypeName(file: RouteSourceFile, property: SourceProperty): String? {
        val end = (property.initializer?.first ?: (property.start + DECLARATION_WINDOW)).coerceIn(property.start, file.masked.length)
        val name = Regex.escape(property.name)
        val pattern = if (file.isJava) Regex("([A-Za-z_][\\w.]*)(?:<[^;=(){}]*>)?(?:\\[\\])*\\s+$name\\b")
        else Regex("\\b$name\\s*:\\s*([A-Za-z_]\\w*(?:\\s*\\.\\s*[A-Za-z_]\\w*)*)")
        return plainTypeName(pattern.find(file.masked.substring(property.start, end))?.groupValues?.get(1) ?: property.typeName ?: return null)
    }

    private fun typed(name: String?, offset: Int): NearestType = name?.let { NearestType.Known(it, offset) } ?: NearestType.Unknown

    /**
     * [offset]을 감싸는 타입(익명 타입 포함)이나 그 동반 객체가 [name] 속성·필드를 직접 선언하는지 본다. Kotlin은 주 생성자의 `val`·`var`
     * 매개변수도 속성이고, 속성이 아닌 주 생성자 매개변수는 그 타입의 초기식과 초기화 블록에서만 보인다. 멤버는 import한 선언과 최상위
     * 선언보다 가깝다. 물려받은 속성은 보지 않는다.
     */
    fun declaredByEnclosingType(file: RouteSourceFile, name: String, offset: Int): Boolean {
        val scope = file.memberScopeTypes(offset)
        if (file.isJava) return declarations.properties(file).any { property -> property.name == name && scope.any { it === property.containers.lastOrNull() } }
        val innermost = scope.firstOrNull()
        return scope.any { type ->
            listOfNotNull(type, file.companions[type.start]).any { file.declaresProperty(it, name) } || primaryConstructorDeclaresProperty(file, type, name) ||
                type === innermost && file.enclosingFunction(offset)?.let { it.start < type.start } != false && primaryConstructorMayDeclare(file, type, name)
        }
    }

    /**
     * Java 함수 안에서 [offset] 앞에 보이는 [name]의 지역 선언(`Type name`, `var name = new Type(…)`)이나 매개변수의 타입이다. 지역
     * 이름이 아니면 null이고, 그때 호출자가 필드로 넘어간다.
     */
    private fun javaLocalType(file: RouteSourceFile, name: String, offset: Int): NearestType? {
        val function = file.enclosingFunction(offset) ?: return null
        val bodyStart = function.bodyStart.coerceAtLeast(function.start)
        val use = offset.coerceAtMost(file.masked.length)
        val declaration = Regex("\\b(?!(?:return|throw|else|new|case|instanceof)\\b)([A-Za-z_][\\w.]*)(?:<[^;=()]*>)?(?:\\s*\\[\\s*])*\\s+${Regex.escape(name)}\\s*([;=,):])")
        declaration.findAll(file.masked.substring(0, use), bodyStart).lastOrNull { file.inScope(it.range.first, offset) }?.let { match ->
            if (match.groupValues[1] != "var") return typed(plainTypeName(match.groupValues[1]), match.range.first)
            if (match.groupValues[2] != "=") return NearestType.Unknown
            val start = match.range.last + 1
            return typed(constructedTypeName(file.masked.substring(start, file.statementEnd(start).coerceIn(start, file.masked.length))), match.range.first)
        }
        functionParameters(file, function).firstOrNull { it.name == name }?.let { return typed(plainTypeName(it.rawType), function.start) }
        return null
    }

    /** [local]이 초기식 있는 선언일 때 그 (val 여부, 초기식 범위)다. 가려진 이름도 null이므로 다른 후보로 넘어가는 호출자는 [local]을 쓴다. */
    fun localInitializer(file: RouteSourceFile, name: String, offset: Int): Pair<Boolean, IntRange>? =
        (local(file, name, offset) as? LocalName.Declared)?.let { it.isVal to it.initializer }

    /** 같은 함수에서 [offset] 앞에 선언된 Java 지역 변수(`Retrofit x =`·`var x =`·`String x =`)다. */
    private fun javaInitializer(file: RouteSourceFile, name: String, offset: Int): LocalName.Declared? {
        val function = file.enclosingFunction(offset) ?: return null
        val escaped = Regex.escape(name)
        val pattern = Regex("\\b(final\\s+)?(?:[A-Za-z_][\\w.]*(?:<[^;=()]*>)?)\\s+$escaped\\s*=(?!=)")
        val searchStart = function.bodyStart.coerceAtLeast(function.start)
        val match = pattern.findAll(file.masked.substring(0, offset.coerceAtMost(file.masked.length)), searchStart)
            .lastOrNull { file.inScope(it.range.first, offset) } ?: return null
        val start = match.range.last + 1
        // Java 지역 변수는 다시 대입되지 않았을 때만(사실상 final) 값으로 본다.
        val isVal = !Regex("(?<![\\w.])$escaped\\s*=(?![=>])").containsMatchIn(file.masked.substring(start, offset.coerceAtLeast(start)))
        return LocalName.Declared(isVal, start until file.statementEnd(start))
    }

    /** [offset]을 감싸는 함수의 [name] 매개변수다. */
    fun parameter(file: RouteSourceFile, name: String, offset: Int): Pair<RouteFunctionDecl, SourceParameter>? {
        val function = file.enclosingFunction(offset) ?: return null
        return functionParameters(file, function).firstOrNull { it.name == name }?.let { function to it }
    }

    /** 감싸는 타입들의 Kotlin 주 생성자 매개변수 중 [name]이다. 결과의 첫 값은 생성자 머리 원문(`@Inject` 판정용)이다. */
    fun constructorParameter(file: RouteSourceFile, name: String, offset: Int): Pair<String, SourceParameter>? {
        if (file.isJava) return null
        for (type in file.enclosingTypes(offset).reversed()) {
            primaryConstructorParameter(file, type, name)?.let { return it }
        }
        return null
    }

    /** 함수 매개변수 목록이다(어노테이션 원문 포함). */
    fun functionParameters(file: RouteSourceFile, function: RouteFunctionDecl): List<SourceParameter> {
        val open = parameterListOpen(file, function) ?: return emptyList()
        val close = balancedEnd(file, open).takeIf { it > open } ?: return emptyList()
        return callArguments(file, open, close).mapNotNull { if (file.isJava) javaSourceParameter(it) else kotlinSourceParameter(it) }
    }

    /**
     * [offset]을 감싸는 선언의 생산자 id(`kt:` + 소스 한정 이름)다. 함수 안이면 함수, 속성 초기식 안이면 속성, 아니면 타입이다.
     */
    fun declarationId(file: RouteSourceFile, offset: Int): String? {
        val function = file.enclosingFunction(offset)
        val member = function?.name ?: declarations.properties(file).firstOrNull { offset in it.start..it.end }?.name
        val names = listOf(file.packageName).filter { it.isNotEmpty() } + file.enclosingTypes(offset).map { it.name } + listOfNotNull(member)
        if (names.isEmpty() || member == null && file.enclosingTypes(offset).isEmpty()) return null
        return "kt:" + names.joinToString(".")
    }

    fun functionId(file: RouteSourceFile, function: RouteFunctionDecl): String =
        "kt:" + (listOf(declarations.containerFqn(file, function.start)).filter { it.isNotEmpty() } + function.name).joinToString(".")

    private companion object {
        val RETURN = Regex("\\breturn\\b(?!@)")

        /** 지역 선언 머리(`val x: T =`)의 타입 표기다. */
        val LOCAL_TYPE = Regex(":\\s*([^=]+?)\\s*=?\\s*$")

        /** 초기식 없는 속성 선언에서 타입 표기를 찾는 문자 수다. */
        const val DECLARATION_WINDOW = 400
    }
}

/** 이름 하나의 가장 가까운 선언이 적은 타입이다([SourceScopes.nearestType]). */
internal sealed interface NearestType {
    /**
     * 선언에 적힌 타입 이름이다(제네릭 인자·`?` 제외, 한정은 보존).
     *
     * @property offset 그 이름을 쓴 선언의 위치다. 타입 이름은 사용 위치가 아니라 여기서 푼다
     */
    data class Known(val name: String, val offset: Int) : NearestType

    /** 가장 가까운 선언은 있지만 타입을 읽지 못했다. 같은 이름의 다른 선언으로 넘어가면 안 된다. */
    data object Unknown : NearestType

    /** 이 파일에서 선언을 찾지 못했다(물려받은 이름, 다른 파일의 선언 등). */
    data object Undeclared : NearestType
}

/** 지역 이름 하나를 찾은 결과다([SourceScopes.local]). */
internal sealed interface LocalName {
    /** 초기식 있는 지역 선언이다. [isVal]이 거짓이면 값을 증명하지 않는다. */
    class Declared(val isVal: Boolean, val initializer: IntRange) : LocalName

    /**
     * 더 가까운 람다 매개변수(암시적 `it` 포함)·반복 변수·멤버나 캡처한 매개변수가 이름을 묶었고 값은 모른다. 같은 이름의 다른 선언으로
     * 넘어가면 안 된다.
     */
    data object Hidden : LocalName
}

/** Kotlin [type]의 주 생성자 매개변수 [name]이다. 결과의 첫 값은 생성자 머리 원문이다. */
internal fun primaryConstructorParameter(file: RouteSourceFile, type: RouteTypeDecl, name: String): Pair<String, SourceParameter>? {
    val (open, close) = primaryConstructorRange(file, type) ?: return null
    val parameter = callArguments(file, open, close).mapNotNull(::kotlinSourceParameter).firstOrNull { it.name == name } ?: return null
    return file.code.substring(type.start, open) to parameter
}

/**
 * Kotlin [type]의 주 생성자가 [name]을 선언했을 수 있는지 본다. 읽지 못한 매개변수(모르는 어노테이션 모양 등)는 그 원문에 이름이 있으면
 * 선언했다고 본다 — 없다고 읽으면 호출자가 다른 파일의 같은 이름 상수로 넘어간다.
 */
internal fun primaryConstructorMayDeclare(file: RouteSourceFile, type: RouteTypeDecl, name: String): Boolean {
    val (open, close) = primaryConstructorRange(file, type) ?: return false
    return callArguments(file.masked, open, close).any { text ->
        kotlinSourceParameter(text)?.let { it.name == name } ?: Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(text)
    }
}

/** Kotlin [type]의 주 생성자가 [name]을 `val`·`var` 속성으로 선언하는지 본다. 읽지 못한 매개변수는 원문에 이름이 있으면 선언했다고 본다. */
internal fun primaryConstructorDeclaresProperty(file: RouteSourceFile, type: RouteTypeDecl, name: String): Boolean {
    val (open, close) = primaryConstructorRange(file, type) ?: return false
    return callArguments(file.masked, open, close).any { text ->
        PROPERTY_PARAMETER.containsMatchIn(text) && (kotlinSourceParameter(text)?.let { it.name == name } ?: Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(text))
    }
}

private val PROPERTY_PARAMETER = Regex("\\b(?:val|var)\\s")

private fun primaryConstructorRange(file: RouteSourceFile, type: RouteTypeDecl): Pair<Int, Int>? {
    if (file.isJava) return null
    val open = primaryConstructorOpen(file.masked, type) ?: return null
    return balancedEnd(file, open).takeIf { it > open }?.let { open to it }
}
