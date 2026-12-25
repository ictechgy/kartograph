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
     *
     * 보이지 않는 선언은 지나친다. 같은 함수의 다른 람다가 묶은 이름은 그 람다 밖에서 보이지 않고, `inner`가 아닌 중첩 타입 안에서는 바깥
     * 클래스의 인스턴스 속성이 보이지 않으며([RouteSourceFile.isStaticNested]), `val`·`var`가 없는 주 생성자 매개변수는 그 타입의 초기식과
     * 초기화 블록에서만 보인다([constructorParameterVisible]).
     */
    fun nearestType(file: RouteSourceFile, name: String, offset: Int): NearestType {
        if (file.isJava) javaLocalType(file, name, offset)?.let { return it }
        else {
            val binding = file.localBinding(name, offset)
            if (binding != null) {
                binding.declaration?.let { local ->
                    // `val x: T = …`의 표기가 먼저고, 없으면 초기식이 생성자 호출 하나이거나 리터럴 하나일 때만 그 타입이다.
                    val head = file.masked.substring(local.offset, local.initializerOffset.coerceIn(local.offset, file.masked.length))
                    val annotated = LOCAL_TYPE.find(head)?.groupValues?.get(1)
                    val initializer = file.masked.substring(local.initializerOffset,
                        (local.initializerOffset + local.initializer.length).coerceAtMost(file.masked.length))
                    val name = annotated?.let(::plainTypeName)
                        ?: (constructedTypeName(initializer) ?: kotlinLiteralTypeName(initializer.trim())).takeIf { annotated == null }
                    return typed(name, local.offset, annotated)
                }
                val scope = binding.parameterOf ?: return NearestType.Unknown
                // 이름은 타입 표기 전체에서 읽는다 — 괄호로 묶은 타입(`(MutableList<Int>)`)은 `<` 앞만 봐서는 읽히지 않는다.
                val type = functionParameterType(file, scope, name)
                return typed((type ?: functionParameters(file, scope).firstOrNull { it.name == name }?.rawType)?.let(::plainTypeName), scope.start, type)
            }
            if (file.declaredByLocalType(name, offset)) return NearestType.Unknown
        }
        // Kotlin은 위에서 묶인 범위를 따져 찾았다. 여기서 함수 전체를 다시 보면 다른 람다의 매개변수가 그 밖의 멤버 수신자를 가린다.
        if (if (file.isJava) file.isShadowed(name, offset) else file.isBoundAt(name, offset)) return NearestType.Unknown
        val chain = file.enclosingTypes(offset)
        var instance = true
        for (depth in chain.size downTo 0) {
            val owners = chain.take(depth)
            val visible = owners.lastOrNull()?.let { owner -> (instance || file.isObject(owner)).also { if (file.isStaticNested(owner)) instance = false } } ?: true
            // 타입의 속성은 그 동반 객체의 속성보다 먼저다.
            val found = (if (visible) propertiesOf(file, owners, name) else emptyList()).ifEmpty {
                owners.lastOrNull()?.let { file.companions[it.start] }?.let { propertiesOf(file, owners + it, name) }.orEmpty()
            }
            if (found.isNotEmpty()) {
                val property = found.singleOrNull() ?: return NearestType.Unknown
                return typed(if (property.typeName != null) declaredTypeName(file, property)
                    else property.initializer?.let { constructedTypeName(file.masked.substring(it.first, (it.last + 1).coerceAtMost(file.masked.length))) }
                        ?.takeIf { property.getterBody == null && property.lazyBody == null }, property.start)
            }
            val owner = owners.lastOrNull() ?: continue
            // 속성인 매개변수는 인스턴스 멤버이고, 아닌 매개변수는 초기식과 초기화 블록에서만 보인다. 보이지 않으면 바깥 선언으로 넘어간다.
            val declared = if (primaryConstructorDeclaresProperty(file, owner, name)) visible else constructorParameterVisible(file, owner, offset)
            if (!declared) continue
            // 주 생성자의 타입 표기는 그 타입의 중첩 타입도 본다.
            primaryConstructorParameter(file, owner, name)?.let { return typed(plainTypeName(it.second.rawType), owner.start + 1) }
            if (primaryConstructorMayDeclare(file, owner, name)) return NearestType.Unknown
        }
        return NearestType.Undeclared
    }

    /**
     * Kotlin [type]의 `val`·`var`가 없는 주 생성자 매개변수가 [offset]에서 보이는지 본다. 그 타입의 머리, 속성 초기식, 초기화 블록이고 거기에
     * 쓴 람다·지역 함수·익명 객체·지역 타입 안도 포함한다(`init { fun load() = client.get(…) }`의 지역 함수와 익명 객체의 메서드도
     * 매개변수를 붙잡는다). [type]의 몸체에 직접 선언한 멤버 함수와 속성 접근자, 멤버로 선언한 중첩 타입 안에서는 보이지 않는다 —
     * `class NotAProp(client: Api) { fun f() = client.get(…) }`의 `client`는 바깥 선언이다.
     * 보조 생성자의 몸체는 가리지 않는다.
     */
    fun constructorParameterVisible(file: RouteSourceFile, type: RouteTypeDecl, offset: Int): Boolean {
        if (file.isJava) return false
        val scope = file.memberScopeTypes(offset)
        val inner = scope.takeWhile { it !== type }
        if (inner.size == scope.size || inner.any(file::isNestedMember) || file.inAccessor(offset, type)) return false
        // [type] 안에서 [offset]을 감싸는 가장 바깥 함수가 [type]의 멤버 함수면 그 몸체다. 초기화 블록·초기식에 선언한 지역 함수와 거기에
        // 쓴 익명 객체의 메서드는 초기화 코드의 일부라 매개변수를 붙잡는다.
        val function = file.functions.filter { it.start > type.start && offset in it.start..it.end }.minByOrNull { it.start }
        return function == null || file.isLocalFunction(function) || file.memberScopeTypes(function.start).firstOrNull() !== type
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

    /** [text]는 [name]을 읽은 타입 표기 원문이다(타입 인자 포함). 표기에서 읽지 않았으면 null이고, 이름이 [name]과 다르면 쓰지 않는다. */
    private fun typed(name: String?, offset: Int, text: String? = null): NearestType =
        name?.let { NearestType.Known(it, offset, text?.takeIf { plainTypeName(text) == name } ?: it) } ?: NearestType.Unknown

    /**
     * [offset]을 감싸는 타입(익명 타입 포함)이나 그 동반 객체가 [name] 속성·필드를 직접 선언하는지 본다([enclosingMembers]). 멤버는 import한
     * 선언과 최상위 선언보다 가깝다. 물려받은 속성은 보지 않는다.
     */
    fun declaredByEnclosingType(file: RouteSourceFile, name: String, offset: Int): Boolean = enclosingMembers(file, name, offset).isNotEmpty()

    /**
     * [offset]에서 이름만으로 보이는, 감싸는 타입들과 그 동반 객체가 직접 선언한 [name] 속성·필드들이다(가까운 것부터).
     *
     * 속성은 선언한 타입의 것이다. 중첩 타입의 주 생성자에 쓴 `val`은 바깥 타입의 속성이 아니다. Kotlin은 주 생성자의 `val`·`var`
     * 매개변수도 속성이고, 속성이 아닌 주 생성자 매개변수는 [constructorParameterVisible]인 자리에서만 센다. `inner`가 아닌 중첩 타입
     * 안에서는 바깥 클래스의 인스턴스 속성을 세지 않는다([RouteSourceFile.instanceScopeTypes]) — 바깥 인스턴스가 없어 그 이름은 import한
     * 선언이나 최상위 선언이다. 동반 객체와 `object`의 속성은 거기서도 보인다.
     */
    fun enclosingMembers(file: RouteSourceFile, name: String, offset: Int): List<EnclosingMember> {
        val scope = file.memberScopeTypes(offset)
        if (file.isJava) {
            return declarations.properties(file).filter { property -> property.name == name && scope.any { it === property.containers.lastOrNull() } }
                .map { EnclosingMember(it.typeName, null, it.start) }
        }
        val instance = file.instanceScopeTypes(offset)
        val members = mutableListOf<EnclosingMember>()
        scope.forEach { type ->
            if (type in instance) {
                if (file.declaresProperty(type, name)) members += bodyMember(file, type, name)
                val property = primaryConstructorDeclaresProperty(file, type, name)
                if (property || constructorParameterVisible(file, type, offset) && primaryConstructorMayDeclare(file, type, name)) {
                    members += EnclosingMember(primaryConstructorParameterType(file, type, name), null, type.start + 1)
                }
            }
            file.companions[type.start]?.takeIf { it !in instance && file.declaresProperty(it, name) }?.let { members += bodyMember(file, it, name) }
        }
        return members
    }

    /** [type] 몸체에 선언한 [name] 속성이다. 익명 타입과 지역 타입의 속성은 색인에 없어 타입을 모른다. */
    private fun bodyMember(file: RouteSourceFile, type: RouteTypeDecl, name: String): EnclosingMember {
        val property = declarations.properties(file).singleOrNull { it.name == name && it.containers.lastOrNull() === type }
            ?: return EnclosingMember(null, null, type.start + 1)
        // 직접 쓴 getter나 위임의 타입은 초기식에서 읽지 못한다.
        val initializer = property.initializer?.takeIf { property.getterBody == null && property.lazyBody == null }
        val end = (property.initializer?.first ?: property.getterBody?.first ?: property.lazyBody?.first ?: file.masked.length)
            .coerceIn(property.start, file.masked.length)
        // 선언한 이름 바로 뒤의 `:`만 타입 표기를 연다. 이름과 `:` 사이, `:`와 타입 사이에는 줄바꿈이 올 수 있다(`val call\n    : Type`).
        val annotation = Regex("\\b${Regex.escape(name)}\\b\\s*(:\\s*)?").find(file.masked.substring(property.start, end))
            ?.takeIf { it.groupValues[1].isNotEmpty() }?.let { property.start + it.range.last + 1 }
            ?.let { from -> file.masked.substring(from, declaredTypeEnd(file.masked, from, end)) }?.substringBefore(" by ")?.trim()
        return EnclosingMember(annotation?.takeIf { it.isNotEmpty() },
            initializer?.let { file.masked.substring(it.first, (it.last + 1).coerceAtMost(file.masked.length)) }, property.start)
    }

    /**
     * 속성 선언의 `:` 뒤 첫 타입 토큰 [from]에서 시작한 타입 표기가 끝나는 위치다([until] 앞). 표기는 시작한 줄에서 끝난다 — 다음 줄의
     * getter나 `by` 위임은 타입이 아니다. 꺾쇠나 괄호가 열린 동안에는 줄바꿈을 지나 읽는다(`MutableList<\n    Int\n>`). 괄호 밖의 `=`는 초기식의 시작이다.
     */
    private fun declaredTypeEnd(masked: String, from: Int, until: Int): Int {
        var angles = 0
        var parentheses = 0
        for (index in from until until) when (masked[index]) {
            '<' -> angles++
            // `->`의 `>`는 함수 타입의 화살표다.
            '>' -> if (masked[index - 1] != '-') angles--
            '(' -> parentheses++
            ')' -> parentheses--
            // 괄호 안의 `=`는 타입 어노테이션의 이름 붙인 인자다(`List<@Tag(rank = 1) String>`).
            '=' -> if (parentheses <= 0) return index
            '\n' -> if (angles <= 0 && parentheses <= 0) return index
        }
        return until
    }

    /**
     * [member]의 값을 부르는 [call]이 그 값의 `invoke`로 풀릴 수 있는지 본다(`name(…)`). 함수 타입이거나, [call]을 받는 `invoke`가 있을 수
     * 있는 타입이면 참이다([SourceDeclarations.mayBeInvocable]). 타입 표기가 없으면 초기식에서 타입을 읽는다 — 생성자 호출 하나이거나
     * 리터럴 하나다([kotlinLiteralTypeName]). 리터럴도 타입을 적은 선언과 같은 검사를 받는다: `val call = "test"`는 `String`이고, 거기서
     * 보이는 `operator fun String.invoke`가 있으면 부를 수 있다. 타입을 읽지 못하면 부를 수 있다고 본다 — 가리지 않는다고 읽으면
     * `Function1.invoke`를 래퍼 호출로 낸다.
     */
    fun mayBeInvoked(file: RouteSourceFile, member: EnclosingMember, call: InvokeCall): Boolean {
        member.type?.let { type ->
            return isFunctionType(type) || declarations.mayBeInvocable(file, type, member.offset, call, narrowings(file, call))
        }
        val initializer = member.initializer?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val typeName = kotlinLiteralTypeName(initializer) ?: constructedTypeName(initializer) ?: return true
        return declarations.mayBeInvocable(file, typeName, member.offset, call, narrowings(file, call))
    }

    /**
     * [call]의 자리에서 부르는 값이 좁혀졌을 수 있는 타입들이다([RouteSourceFile.narrowings]). `call === other`는 `other`를 선언한 타입으로
     * 좁힌다([nearestType]). 그 타입을 읽지 못하면 어느 타입인지 모른다.
     */
    fun narrowings(file: RouteSourceFile, call: InvokeCall): List<Narrowing> =
        file.narrowings(call.use, declarations.neverReturning).map { narrowing ->
            val operand = narrowing.operand ?: return@map narrowing
            val known = nearestType(file, operand, narrowing.offset) as? NearestType.Known
            Narrowing(known?.type, known?.offset ?: narrowing.offset)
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
     * @property type 선언에 적힌 타입 표기 원문이다(타입 인자 포함). 표기가 없거나 타입 인자를 읽지 못한 선언이면 [name]이다
     */
    data class Known(val name: String, val offset: Int, val type: String = name) : NearestType

    /** 가장 가까운 선언은 있지만 타입을 읽지 못했다. 같은 이름의 다른 선언으로 넘어가면 안 된다. */
    data object Unknown : NearestType

    /** 이 파일에서 선언을 찾지 못했다(물려받은 이름, 다른 파일의 선언 등). */
    data object Undeclared : NearestType
}

/**
 * 감싸는 타입이 선언한 속성·필드 하나다([SourceScopes.enclosingMembers]).
 *
 * @property type 선언에 적힌 타입 표기 원문이다(함수 타입 포함). 표기가 없거나 읽지 못했으면 null이다
 * @property initializer 타입 표기가 없을 때 값을 정하는 초기식의 가려진 원문이다. 없거나 getter·위임이면 null이다
 * @property offset 타입 이름을 푸는 선언 위치다
 */
internal class EnclosingMember(val type: String?, val initializer: String?, val offset: Int)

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

/** Kotlin [type]의 주 생성자 매개변수 [name]에 적힌 타입 표기 원문이다(기본값 제외, 함수 타입 포함). 읽지 못했으면 null이다. */
internal fun primaryConstructorParameterType(file: RouteSourceFile, type: RouteTypeDecl, name: String): String? {
    val (open, close) = primaryConstructorRange(file, type) ?: return null
    return parameterType(file, open, close, name)
}

/** Kotlin [function]의 매개변수 [name]에 적힌 타입 표기 원문이다(기본값 제외, 타입 인자 포함). 읽지 못했으면 null이다. */
internal fun functionParameterType(file: RouteSourceFile, function: RouteFunctionDecl, name: String): String? {
    val open = parameterListOpen(file, function) ?: return null
    val close = balancedEnd(file, open).takeIf { it > open } ?: return null
    return parameterType(file, open, close, name)
}

/** 매개변수 목록 `(`[open] … `)`[close]에서 [name]에 적힌 타입 표기다. 타입 인자의 쉼표는 매개변수를 가르지 않는다([kotlinArguments]). */
private fun parameterType(file: RouteSourceFile, open: Int, close: Int, name: String): String? {
    val pattern = Regex("\\b${Regex.escape(name)}\\s*:([^=]*)")
    return kotlinArguments(file, open, close).firstOrNull { kotlinSourceParameter(it)?.name == name }
        ?.let { text -> pattern.find(withoutAnnotations(text))?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } }
}

private fun primaryConstructorRange(file: RouteSourceFile, type: RouteTypeDecl): Pair<Int, Int>? {
    if (file.isJava) return null
    val open = primaryConstructorOpen(file.masked, type) ?: return null
    return balancedEnd(file, open).takeIf { it > open }?.let { open to it }
}

/**
 * 문자열 내용을 가린 식이 리터럴 하나일 때 그 Kotlin 타입의 한정 이름이다(`kotlin.String`, `kotlin.Int`). 리터럴이 아니거나 타입을 정하지
 * 못하면 null이다. 한정 이름으로 돌려주므로 파일이 같은 단순 이름을 다르게 묶어도(프로젝트의 `class String`, 별칭 import) 표준 타입이다.
 *
 * 수는 접미사(`1L`, `1f`)와 소수점·지수를 따르고, 접미사 없는 정수는 값의 크기를 본다 — `3_000_000_000`과 `0xFFFFFFFF`는 `Int`에 들지
 * 않아 `Long`이다. 밑줄과 진법(`0x`, `0b`)을 풀어 판정한다. 부호 없는 수(`1u`)와 `Long`에도 들지 않는 수는 읽지 않는다.
 */
internal fun kotlinLiteralTypeName(masked: String): String? = when {
    STRING_LITERAL.matches(masked) -> "kotlin.String"
    CHAR_LITERAL.matches(masked) -> "kotlin.Char"
    masked == "true" || masked == "false" -> "kotlin.Boolean"
    NUMBER_LITERAL.matches(masked) -> numberLiteralTypeName(masked)
    else -> null
}

private fun numberLiteralTypeName(text: String): String? {
    val negative = text.startsWith('-')
    val body = text.removePrefix("-").replace("_", "")
    val radix = when {
        body.startsWith("0x", ignoreCase = true) -> 16
        body.startsWith("0b", ignoreCase = true) -> 2
        else -> 10
    }
    if (radix == 10) {
        if (body.endsWith('f', ignoreCase = true)) return "kotlin.Float"
        if ('.' in body || 'e' in body.lowercase()) return "kotlin.Double"
    }
    if (body.endsWith('L')) return "kotlin.Long"
    val magnitude = body.drop(if (radix == 10) 0 else 2).toBigIntegerOrNull(radix) ?: return null
    return when {
        // `-2147483648`은 컴파일러 판에 따라 `Int`(K2)이거나 `Long`(K1)이다.
        negative && magnitude == INT_BOUND -> null
        magnitude < INT_BOUND -> "kotlin.Int"
        magnitude < LONG_BOUND -> "kotlin.Long"
        else -> null
    }
}

private val STRING_LITERAL = Regex("\"{1,3}[^\"]*\"{1,3}")
private val CHAR_LITERAL = Regex("'[^']*'")
private val NUMBER_LITERAL = Regex("-?(?:0[xX][0-9a-fA-F_]+L?|0[bB][01_]+L?|\\d[\\d_]*(?:\\.\\d[\\d_]*)?(?:[eE][+-]?\\d+)?[fFL]?)")

/** `Int`와 `Long`이 담는 값의 크기 상한(미포함)이다: 2^31, 2^63. */
private val INT_BOUND = java.math.BigInteger.ONE.shiftLeft(31)
private val LONG_BOUND = java.math.BigInteger.ONE.shiftLeft(63)
