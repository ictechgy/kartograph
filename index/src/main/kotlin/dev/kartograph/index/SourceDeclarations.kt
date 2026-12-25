package dev.kartograph.index

/**
 * 상수 이름을 찾은 결과다. 값을 모르는 까닭을 나눠 둔다. 가려졌거나 모호한 이름을 "없음"으로 읽으면 호출자가 먼 후보를 골라 틀린 주소를
 * 확정하기 때문이다.
 */
internal sealed interface ConstantLookup {
    /** 하나로 정해진 상수와 그 선언 파일이다. */
    data class Found(val file: RouteSourceFile, val constant: RouteConstant) : ConstantLookup

    /** 가장 가까운 선언이 상수가 아닌 속성·필드다. 주 생성자 매개변수면 [property]가 null이다. */
    data class Declared(val file: RouteSourceFile, val property: SourceProperty?) : ConstantLookup

    /** 가장 가까운 선언의 값을 정하지 못한다: 지역 이름에 가려졌거나, 같은 선언이 여럿이거나(build flavor), import한 선언이 색인에 없다. */
    data object Blocked : ConstantLookup

    /** 색인에 없는 상위 타입이나 수신 객체가 더 가까운 선언을 줄 수 있어 먼 후보를 확정하지 못한다. */
    data object Unproven : ConstantLookup

    /** 이 이름의 선언이 없다. */
    data object Absent : ConstantLookup
}

/**
 * route-call 스캐너가 파일 밖 선언(타입·함수·상수·속성·DI provider)을 찾는 프로젝트 전체 어휘 색인이다.
 *
 * 컴파일러 없이 [RouteSourceFile]의 어휘 모델 위에서 이름을 해석한다. 같은 이름 후보가 여럿이면 고르지 않고 null을 돌려준다 —
 * 추측으로 다른 선언을 잇지 않기 위해서다. 경로 식([RoutePathResolver])과 Retrofit·Spring base 해석기가 같은 색인을 쓴다.
 *
 * @param files 스캔한 production source 파일이다
 */
internal class SourceDeclarations(val files: List<RouteSourceFile>) {
    /** [findConstant] 질의 하나다. 같은 이름도 쓴 위치에 따라 다른 선언을 가리킨다. */
    private data class ConstantQuery(val qualifier: String, val name: String, val offset: Int)

    /** 타입 FQN → (파일, 선언)이다. 같은 FQN이 여럿이면 첫 파일만 남긴다(경로 순). */
    private val types: Map<String, Pair<RouteSourceFile, RouteTypeDecl>> = buildMap {
        files.forEach { file -> file.types.forEach { type -> putIfAbsent(typeFqn(file, type), file to type) } }
    }

    /** 수신 객체 식의 타입을 가장 가까운 선언에서 읽는다. */
    val scopes: SourceScopes by lazy { SourceScopes(this) }

    /** 선언한 파일과 타입이다. */
    private data class TypeRef(val file: RouteSourceFile, val type: RouteTypeDecl) {
        val fqn: String get() = typeFqn(file, type)
    }

    /** 상위 타입 항목 하나를 푼 결과다. [candidates]가 비면 색인에 없고, 둘 이상이면 어느 선언인지 모른다. */
    private class Supertype(val candidates: List<TypeRef>, val mayBeClass: Boolean)

    /** Java 타입 → 그 타입이 직접 선언한 getter 이름이다([javaGetters]). */
    private val javaGetterNames = HashMap<TypeRef, Set<String>>()

    /**
     * 타입 FQN → 다른 파일에서 보이는 선언 전부다(build flavor는 같은 FQN을 여러 번 선언한다). [types]와 달리 이름으로 부를 수 있는 타입만
     * 싣는다. `private` 타입은 선언한 파일 밖에서 보이지 않는다.
     */
    private val typeRefs: Map<String, List<TypeRef>> by lazy {
        files.flatMap { file ->
            file.addressableTypes.filter { type -> (file.enclosingTypes(type.start) + type).none(file::isPrivate) }.map { TypeRef(file, it) }
        }.groupBy { it.fqn }
    }

    /** 파일별 타입 FQN → 선언이다. 테스트 소스처럼 [files]에 없는 파일도 자기 선언은 본다. */
    private val ownTypeRefs = java.util.IdentityHashMap<RouteSourceFile, Map<String, List<TypeRef>>>()

    /** 패키지 → Kotlin 파일들이다. Kotlin 최상위 선언은 Java에서 이름만으로 보이지 않는다. */
    private val kotlinPackages: Map<String, List<RouteSourceFile>> by lazy { files.filterNot { it.isJava }.groupBy { it.packageName } }

    /** 타입별 [supertypes] 답이다. 푸는 중인 타입은 빈 목록이라 서로를 가리키는 선언에서 멈춘다. */
    private val supertypeLookups = HashMap<TypeRef, List<Supertype>>()

    /** 함수 FQN(`pkg.Type.name`, 최상위는 `pkg.name`) → 후보들이다. */
    private val functions: Map<String, List<Pair<RouteSourceFile, RouteFunctionDecl>>> by lazy {
        files.flatMap { file ->
            file.functions.map { function -> "${containerFqn(file, function.start)}.${function.name}".removePrefix(".") to (file to function) }
        }.groupBy({ it.first }, { it.second })
    }

    /** 파일별 [findConstant] 답이다. 펼침 예산을 다 쓰는 식은 같은 이름을 수천 번 묻는다. */
    private val constantLookups = java.util.IdentityHashMap<RouteSourceFile, HashMap<ConstantQuery, ConstantLookup>>()

    /** 파일별 속성 선언이다(처음 쓸 때 만든다). */
    private val propertiesByFile = java.util.IdentityHashMap<RouteSourceFile, List<SourceProperty>>()
    private val propertiesByName = java.util.IdentityHashMap<RouteSourceFile, Map<String, List<SourceProperty>>>()

    /** 파일별 필드 이름 → 선언한 타입들이다([fieldOwners]). */
    private val fieldOwnersByFile = java.util.IdentityHashMap<RouteSourceFile, Map<String, List<RouteTypeDecl>>>()

    /** 프로젝트에서 `@Qualifier`로 선언한 어노테이션의 단순 이름이다. */
    val qualifierAnnotations: Set<String> by lazy {
        files.flatMap { file ->
            QUALIFIER_DECLARATION.findAll(file.masked).mapNotNull { match ->
                match.groupValues[1].ifEmpty { match.groupValues[2] }.takeIf { QUALIFIER_MARKER.containsMatchIn(leadingAnnotations(file, match.range.first)) }
            }.toList()
        }.toSet()
    }

    /** [offset]을 감싸는 타입 사슬의 FQN이다. 최상위면 패키지 이름이다. */
    fun containerFqn(file: RouteSourceFile, offset: Int): String =
        (listOf(file.packageName).filter { it.isNotEmpty() } + file.enclosingTypes(offset).map { it.name }).joinToString(".")

    /** [file]의 속성 선언 목록이다. */
    fun properties(file: RouteSourceFile): List<SourceProperty> = propertiesByFile.getOrPut(file) { collectProperties(file) }

    private fun properties(file: RouteSourceFile, name: String): List<SourceProperty> =
        propertiesByName.getOrPut(file) { properties(file).groupBy { it.name } }[name].orEmpty()

    /**
     * [file]에서 쓴 타입 이름 [name](단순·한정)을 FQN으로 푼다. 파일 안 타입, 명시 import, 같은 패키지, `*` import 순이다.
     *
     * @return 색인에 있는 타입의 FQN. 찾지 못하거나 여럿이면 null이다
     */
    fun resolveType(file: RouteSourceFile, name: String): String? {
        val cleaned = name.split('.').filter { it != "INSTANCE" && it != "Companion" }.joinToString(".")
        if (cleaned.isEmpty()) return null
        if ('.' in cleaned) {
            val head = resolveType(file, cleaned.substringBefore('.'))?.let { "$it.${cleaned.substringAfter('.')}" }
            return listOfNotNull(head, cleaned).firstOrNull { it in types }
        }
        file.types.filter { it.name == cleaned }.map { typeFqn(file, it) }.distinct().singleOrNull()?.let { return it }
        file.imports.firstOrNull { (it.alias ?: it.path.substringAfterLast('.')) == cleaned && !it.path.endsWith("*") }
            ?.let { return it.path.takeIf { path -> path in types } }
        val candidates = (listOf(file.packageName) + file.imports.filter { it.path.endsWith(".*") }.map { it.path.removeSuffix(".*") })
            .map { if (it.isEmpty()) cleaned else "$it.$cleaned" }.filter { it in types }.distinct()
        return candidates.singleOrNull()
    }

    /** 타입 FQN의 선언 위치다. */
    fun type(fqn: String): Pair<RouteSourceFile, RouteTypeDecl>? = types[fqn]

    /**
     * 호출 `qualifier.name(...)`이 가리키는 함수를 찾는다. 한정자가 없으면 감싸는 타입의 멤버·같은 파일 최상위, 그다음 같은 패키지·
     * import한 최상위 함수 순이다.
     *
     * @return 하나로 정해진 함수, 아니면 null
     */
    fun findFunction(file: RouteSourceFile, qualifier: String, name: String, offset: Int): Pair<RouteSourceFile, RouteFunctionDecl>? {
        if (qualifier.isNotEmpty() && qualifier != "this") {
            val owner = resolveType(file, qualifier) ?: return null
            return (functions["$owner.$name"].orEmpty() + functions["$owner.Companion.$name"].orEmpty()).singleOrNull()
        }
        val enclosing = file.enclosingTypes(offset)
        val local = file.functions.filter { function ->
            function.name == name && file.enclosingTypes(function.start).let { owners -> owners.size <= enclosing.size && owners.indices.all { owners[it] === enclosing[it] } }
        }
        if (local.isNotEmpty()) return local.singleOrNull()?.let { file to it }
        val imported = file.imports.filter { (it.alias ?: it.path.substringAfterLast('.')) == name }.map { it.path }
        val topLevel = (imported + (if (file.packageName.isEmpty()) name else "${file.packageName}.$name")).distinct()
        return topLevel.flatMap { functions[it].orEmpty() }.filter { (owner, function) -> owner.enclosingTypes(function.start).isEmpty() }.singleOrNull()
    }

    /**
     * [file]의 [offset]에서 쓴 참조 `qualifier.name`이 가리키는 상수를 언어의 이름 해석 순서로 찾는다. 더 가까운 선언이 있는데 그 값을
     * 모르거나 없다고 증명하지 못하면 먼 후보로 넘어가지 않는다 — 잘못 고른 상수는 틀린 주소를 확정하기 때문이다.
     *
     * 한정자가 없으면 지역 이름, 감싸는 타입과 그 동반 객체(안쪽부터, 물려받은 상수 포함), 명시 import, 같은 파일 최상위, 같은 패키지,
     * `*` import 순이다. 한정자가 있으면 첫 이름을 같은 순서로 푼다.
     */
    fun findConstant(file: RouteSourceFile, qualifier: String, name: String, offset: Int): ConstantLookup {
        val lookups = constantLookups.getOrPut(file) { HashMap() }
        val query = ConstantQuery(qualifier, name, offset)
        return lookups[query]
            ?: (if (qualifier.isEmpty()) unqualifiedConstant(file, name, offset) else qualifiedConstant(file, qualifier, name, offset)).also { lookups[query] = it }
    }

    private fun unqualifiedConstant(file: RouteSourceFile, name: String, offset: Int): ConstantLookup {
        if (file.isShadowed(name, offset)) return ConstantLookup.Blocked
        val receiver = receiverMember(file, name, offset)
        if (receiver == ConstantLookup.Blocked) return receiver
        val member = enclosingMember(file, name, offset, receiver == ConstantLookup.Unproven)
        if (member != ConstantLookup.Absent && member != ConstantLookup.Unproven) return member
        // 수신 객체가 이 이름의 속성을 줄 수 있으면 그보다 먼 선언은 답이 아니다. import한 선언과 같은 파일의 최상위 선언도 그렇다.
        if (receiver == ConstantLookup.Unproven) return receiver
        val imported = explicitImports(file, name)
        if (imported.isNotEmpty()) {
            if (member == ConstantLookup.Unproven) return member
            // import한 이름의 선언을 모르면 다른 후보도 답이 아니다.
            return imported.singleOrNull()?.let { path -> memberAt(file, path.substringBeforeLast('.', ""), path.substringAfterLast('.')) }
                ?.takeIf { it != ConstantLookup.Absent } ?: ConstantLookup.Blocked
        }
        // 같은 파일의 최상위 선언은 색인에 없는 상위 타입이 있어도 고른다.
        val samePackage = if (file.isJava) ConstantLookup.Absent else topLevel(file, file.packageName, name)
        if (samePackage != ConstantLookup.Absent && (member == ConstantLookup.Absent || declaredIn(samePackage) === file)) return samePackage
        if (member == ConstantLookup.Unproven) return member
        val starred = starImports(file).map { memberAt(file, it, name) }.filter { it != ConstantLookup.Absent }.distinct()
        return if (starred.size > 1) ConstantLookup.Blocked else starred.singleOrNull() ?: ConstantLookup.Absent
    }

    private fun qualifiedConstant(file: RouteSourceFile, qualifier: String, name: String, offset: Int): ConstantLookup {
        val segments = qualifierSegments(qualifier)
        val head = segments.firstOrNull() ?: return ConstantLookup.Absent
        if (head == "this" || head == "super") return ConstantLookup.Absent
        val receiver = receiverMember(file, head, offset)
        val member = if (file.isShadowed(head, offset) || receiver == ConstantLookup.Blocked) ConstantLookup.Blocked
        else enclosingMember(file, head, offset, receiver == ConstantLookup.Unproven && !head.first().isUpperCase())
        if (member != ConstantLookup.Absent && member != ConstantLookup.Unproven) return ConstantLookup.Blocked
        // import한 타입 별칭보다 먼 최상위 속성은 여기서 가리지 않는다.
        if (explicitImports(file, head).isEmpty() && !file.isJava && topLevel(file, file.packageName, head) != ConstantLookup.Absent) return ConstantLookup.Blocked
        val owners = typesNamed(file, segments, offset) ?: return ConstantLookup.Blocked
        // 소문자로 시작하는 한정자는 물려받은 속성이나 수신 객체의 속성일 수 있다. 대문자로 시작하면 타입 이름으로 본다.
        if (owners.isNotEmpty() && member == ConstantLookup.Unproven && !head.first().isUpperCase() && !isConstantContext(file, offset)) return member
        if (owners.isNotEmpty()) return memberOf(file, owners, name)
        return if (file.isJava) ConstantLookup.Absent else topLevel(file, segments.joinToString("."), name)
    }

    /**
     * 감싸는 타입(안쪽부터)이 선언했거나 물려받은 [name]이다. 같은 파일의 선언은 안쪽 타입의 상위 타입이 색인에 없어도 고른다.
     */
    private fun enclosingMember(file: RouteSourceFile, name: String, offset: Int, receiverUnproven: Boolean = false): ConstantLookup {
        val constantContext = isConstantContext(file, offset)
        val maybeInstance = !file.isJava && !constantContext && !name.first().isUpperCase()
        var unproven = receiverUnproven
        for (type in file.memberScopeTypes(offset)) {
            val declared = declaredMember(file, type, name)
            if (declared != ConstantLookup.Absent) return declared
            when (val inherited = Inheritance(file, name, constantContext).of(TypeRef(file, type))) {
                ConstantLookup.Absent -> Unit
                ConstantLookup.Unproven -> unproven = true
                else -> return if (unproven && declaredIn(inherited) !== file) ConstantLookup.Unproven else inherited
            }
            // 동반 객체가 물려받은 것 중에는 인스턴스 속성만 바깥 타입에서 이름만으로 보인다.
            val companion = file.companions[type.start] ?: continue
            when (Inheritance(file, name, constantContext).of(TypeRef(file, companion))) {
                ConstantLookup.Blocked -> return ConstantLookup.Blocked
                ConstantLookup.Unproven -> if (maybeInstance) unproven = true
                else -> Unit
            }
        }
        return if (unproven) ConstantLookup.Unproven else ConstantLookup.Absent
    }

    /**
     * [offset]에서 이름만으로 보이는 수신 객체(확장 함수의 수신 타입, `with(x)`·`x.run`·`x.apply`의 수신 객체)가 [name] 속성을 주는지다.
     * 수신 객체의 멤버는 import한 선언과 최상위 선언보다 가깝다. 이름의 대소문자로는 가르지 않는다 — `class Site(val API: String)`의
     * `API`도 수신 객체의 속성이다.
     *
     * @return 모든 수신 객체에 그 속성이 없다고 증명했으면 [ConstantLookup.Absent], 어느 수신 객체가 선언했으면
     *   [ConstantLookup.Blocked], 수신 객체의 타입이나 그 상위 타입을 몰라 증명하지 못했으면 [ConstantLookup.Unproven]이다
     */
    private fun receiverMember(file: RouteSourceFile, name: String, offset: Int): ConstantLookup {
        if (file.isJava || isConstantContext(file, offset)) return ConstantLookup.Absent
        var answer: ConstantLookup = ConstantLookup.Absent
        for (receiver in file.implicitReceivers(offset)) {
            val typeName = receiver.typeName ?: receiver.expression?.let { receiverExpressionType(file, it, receiver.start) }
            when (typeName?.let { instanceMember(file, it, name, receiver.start) } ?: ConstantLookup.Unproven) {
                ConstantLookup.Absent -> Unit
                ConstantLookup.Unproven -> answer = ConstantLookup.Unproven
                else -> return ConstantLookup.Blocked
            }
        }
        return answer
    }

    /** 수신 객체 식의 타입 이름이다. 생성자 호출 하나이거나, 가장 가까운 선언에 타입이 적힌 이름 하나일 때만 안다. */
    private fun receiverExpressionType(file: RouteSourceFile, expression: String, offset: Int): String? =
        constructedTypeName(expression) ?: expression.takeIf(SIMPLE_NAME::matches)?.let { (scopes.nearestType(file, it, offset) as? NearestType.Known)?.name }

    /**
     * 타입 [typeName]의 인스턴스가 [name] 속성을 주는지다. 색인에 있는 타입은 직접 선언과 물려받은 선언을 본다. 색인에 없는 타입은
     * 증명하지 못한다. 다만 앱이 쓰는 이름의 속성이 없는 HTTP 라이브러리 타입([LIBRARY_RECEIVERS])과, 대문자로 시작하는 속성이 없는
     * Kotlin 기본 타입([BUILTIN_RECEIVERS])은 없다고 본다.
     */
    private fun instanceMember(file: RouteSourceFile, typeName: String, name: String, offset: Int): ConstantLookup {
        val owners = typesNamed(file, typeName.split('.'), offset) ?: return ConstantLookup.Unproven
        if (owners.isEmpty()) {
            val simple = typeName.substringAfterLast('.')
            val absent = typeName.split('.').any { it in LIBRARY_RECEIVERS } || simple in BUILTIN_RECEIVERS && name.first().isUpperCase()
            return if (absent) ConstantLookup.Absent else ConstantLookup.Unproven
        }
        val answers = owners.map { owner ->
            val inheritance = Inheritance(file, name, constantContext = false)
            // 수신 타입이 Java 클래스면 직접 선언한 `getName()`도 속성 `name`이다. 상위 타입만 보면 다른 파일의 같은 이름 상수를 고른다.
            if (directMember(owner.file, owner.type, name) != ConstantLookup.Absent || inheritance.hasSyntheticProperty(owner.file, owner.type)) return ConstantLookup.Blocked
            inheritance.of(owner)
        }
        return when {
            answers.all { it == ConstantLookup.Absent } -> ConstantLookup.Absent
            answers.all { it == ConstantLookup.Absent || it == ConstantLookup.Unproven } -> ConstantLookup.Unproven
            else -> ConstantLookup.Blocked
        }
    }

    /**
     * [offset]이 Kotlin 어노테이션이나 `const val` 선언의 시작인지 본다. 그 식에는 인스턴스 속성을 쓸 수 없으므로 색인에 없는 인터페이스나
     * 수신 객체가 이름을 주지 못한다.
     */
    private fun isConstantContext(file: RouteSourceFile, offset: Int): Boolean =
        !file.isJava && (file.masked.getOrNull(offset) == '@' || CONST.matchAt(file.masked, offset) != null)

    /** [type]이나 그 동반 객체(먼저 [type])가 직접 선언한 [name]이다. 접근 수식어는 보지 않는다. */
    private fun declaredMember(file: RouteSourceFile, type: RouteTypeDecl, name: String): ConstantLookup {
        val direct = directMember(file, type, name)
        return if (direct != ConstantLookup.Absent) direct else file.companions[type.start]?.let { directMember(file, it, name) } ?: direct
    }

    private fun directMember(file: RouteSourceFile, type: RouteTypeDecl, name: String): ConstantLookup {
        val constants = file.constants[name].orEmpty().filter { it.owners.lastOrNull() === type }
        val properties = properties(file, name).filter { it.containers.lastOrNull() === type }
        return when {
            constants.size > 1 || properties.size > 1 -> ConstantLookup.Blocked
            // 한 타입은 같은 이름의 속성을 하나만 선언하므로 [properties]의 항목은 이 상수 자신이다.
            constants.size == 1 -> ConstantLookup.Found(file, constants.single())
            properties.size == 1 -> ConstantLookup.Declared(file, properties.single())
            primaryConstructorParameter(file, type, name) != null -> ConstantLookup.Declared(file, null)
            primaryConstructorMayDeclare(file, type, name) -> ConstantLookup.Blocked
            // 속성으로 읽지 못한 Java 필드(`String A = "a", B = "b"`)와 함수 안에 쓴 타입의 속성, 익명 타입의 속성이다.
            type in fieldOwners(file)[name].orEmpty() -> ConstantLookup.Blocked
            type.name.isEmpty() && file.declaresProperty(type, name) -> ConstantLookup.Blocked
            else -> ConstantLookup.Absent
        }
    }

    /** 타입 몸체 바로 아래 필드의 이름 → 선언한 타입들이다. Java 필드와 record 구성 요소, Kotlin 함수 안에 쓴 이름 있는 타입의 속성이다. */
    private fun fieldOwners(file: RouteSourceFile): Map<String, List<RouteTypeDecl>> = fieldOwnersByFile.getOrPut(file) {
        val owners = if (file.isJava) file.types else file.types.filter { it.bodyStart >= 0 && file.enclosingFunction(it.start) != null }
        if (owners.isEmpty()) return@getOrPut emptyMap()
        val names = (if (file.isJava) JAVA_DECLARATOR else KOTLIN_DECLARATOR).findAll(file.masked).map { it.groups[1]!! }.toList()
        val depths = file.nestingDepths(names.map { it.range.first } + owners.map { it.bodyStart + 1 })
        val fields = names.mapNotNull { name ->
            file.enclosingTypes(name.range.first).lastOrNull()?.takeIf { (file.isJava || it in owners) && depths[it.bodyStart + 1] == depths[name.range.first] }?.let { name.value to it }
        }
        if (!file.isJava) return@getOrPut fields.groupBy({ it.first }, { it.second })
        val components = file.types.filter { file.masked.startsWith("record", it.start) }.flatMap { type ->
            JAVA_COMPONENT.findAll(file.masked.substring(type.start, type.headerEnd)).map { it.groupValues[1] to type }
        }
        (fields + components).groupBy({ it.first }, { it.second })
    }

    /**
     * [use] 파일의 타입이 물려받은 [name]을 찾는 질의 하나다. 다음은 실제 컴파일러(Kotlin 1.9·2.4, Java 17)의 답과 맞춘 규칙이다.
     *
     * Java는 모든 상위 타입의 상수(Kotlin 동반 객체의 `const val` 포함)를 물려받는다. Kotlin은 상위 클래스의 상수만 물려받는다. 그 Java 상위
     * 클래스가 인터페이스에서 받은 상수도 보이지만, 인터페이스를 직접 구현한 타입에는 그 상수가 보이지 않는다.
     */
    private inner class Inheritance(private val use: RouteSourceFile, private val name: String, private val constantContext: Boolean) {
        private val visited = HashSet<Pair<TypeRef, Boolean>>()

        /**
         * [ref]의 상위 타입들이 주는 [name]이다. [throughJava]는 Java 클래스를 거쳐 왔는지다. 상수가 아니거나 [use]에서 보이는지 모르는
         * 선언은 [ConstantLookup.Blocked]다.
         */
        fun of(ref: TypeRef, throughJava: Boolean = use.isJava): ConstantLookup {
            val answers = supertypes(ref).flatMapTo(LinkedHashSet()) { supertype ->
                val answers = supertype.candidates.map { declaredOrInherited(it, throughJava) }.distinct()
                when {
                    // 인터페이스는 Kotlin 타입에 인스턴스 속성만 준다.
                    supertype.candidates.isEmpty() -> listOf(if (constantContext && !supertype.mayBeClass) ConstantLookup.Absent else ConstantLookup.Unproven)
                    supertype.candidates.size > 1 && answers.any { it is ConstantLookup.Found } -> listOf(ConstantLookup.Blocked)
                    else -> answers
                }
            }
            val found = answers.filterIsInstance<ConstantLookup.Found>()
            return when {
                ConstantLookup.Blocked in answers || found.size > 1 -> ConstantLookup.Blocked
                found.size == 1 -> found.single()
                ConstantLookup.Unproven in answers -> ConstantLookup.Unproven
                else -> ConstantLookup.Absent
            }
        }

        private fun declaredOrInherited(ref: TypeRef, throughJava: Boolean): ConstantLookup {
            if (!visited.add(ref to throughJava)) return ConstantLookup.Absent
            val (file, type) = ref
            val declared = when {
                use.isJava || !file.isInterface(type) -> declaredMember(file, type, name)
                // Kotlin interface는 동반 객체를 뺀 자기 속성만 준다.
                !file.isJava -> directMember(file, type, name)
                throughJava -> declaredMember(file, type, name)
                else -> ConstantLookup.Absent
            }
            return when {
                declared is ConstantLookup.Found -> if (inheritable(declared)) declared else ConstantLookup.Blocked
                declared != ConstantLookup.Absent || hasSyntheticProperty(file, type) -> ConstantLookup.Blocked
                else -> of(ref, throughJava || file.isJava && !file.isInterface(type))
            }
        }

        private fun inheritable(found: ConstantLookup.Found): Boolean {
            val (file, constant) = found
            return !constant.isPrivate && !file.isPrivate(constant.owners.last()) && (!constant.isPackagePrivate || file.packageName == use.packageName)
        }

        /**
         * Kotlin은 Java의 `getName()`을 속성 `name`으로, `isName()`을 속성 `isName`으로도 부른다. [type]이 직접 선언한 getter만
         * 본다([javaGetters]). 약어의 대소문자 규칙(`getURL` → `url`)은 따지지 않고 모두 막는다.
         */
        fun hasSyntheticProperty(file: RouteSourceFile, type: RouteTypeDecl): Boolean = file.isJava && !use.isJava &&
            javaGetters(file, type).any { getter -> getter.equals("get$name", ignoreCase = true) || getter == name && IS_GETTER.matches(getter) }
    }

    /**
     * Java [type]이 직접 선언한, Kotlin에서 속성으로 부를 수 있는 메서드 이름들이다 — 인자가 없고 값을 돌려주는 인스턴스 메서드다. 몸체
     * 바로 아래의 선언만 센다. 메서드 몸체 안의 호출(`return site.getRoot();`)과 중첩 타입의 메서드는 이 타입의 getter가 아니다. 몸체 없는
     * 선언(`String getRoot();`)도 센다. `private`은 다른 파일에서 보이지 않고 `static`은 속성으로 부르지 못한다.
     */
    private fun javaGetters(file: RouteSourceFile, type: RouteTypeDecl): Set<String> = javaGetterNames.getOrPut(TypeRef(file, type)) {
        if (type.bodyStart < 0) return@getOrPut emptySet()
        val names = HashSet<String>()
        val heads = JAVA_GETTER.toPattern().matcher(file.masked).region(type.bodyStart + 1, type.bodyEnd.coerceAtLeast(type.bodyStart + 1))
        var depth = 0
        var cursor = type.bodyStart + 1
        while (heads.find()) {
            while (cursor < heads.start()) when (file.masked[cursor++]) { '{', '(', '[' -> depth++; '}', ')', ']' -> depth-- }
            val hidden = JAVA_GETTER_HIDDEN.containsMatchIn(heads.group(1))
            if (depth == 0 && !hidden && heads.group(2) !in JAVA_NON_TYPES && heads.group(2) != "void") names += heads.group(3)
        }
        names
    }

    /**
     * [file]의 [declared]에서 쓴 타입 표기 [typeText]의 값을 부르는 [call](`value(…)`)이 그 값의 `invoke`로 풀릴 수 있는지 본다. 풀리지
     * 않는다고 증명한 때만 거짓이다 — 타입과 그 상위 타입 어디에도 [call]을 받는 멤버 `invoke`가 없고([memberInvokes]), [call]의 자리에서
     * 래퍼보다 먼저 보이면서 그 타입을 수신 타입으로 받는 확장 `invoke`도 없을 때다([invokeExtensionApplies]).
     *
     * Kotlin 표준 타입([STANDARD_SUPERTYPES])은 멤버 `invoke`가 없고 상위 타입을 알므로 확장 함수만 본다. 수신 타입은 타입 인자까지
     * 견준다([typeArgumentsMayMatch]). 프로젝트 타입의 값에 적은 타입 인자는 그 타입의 멤버 `invoke`가 받는 타입을 정한다
     * ([writtenTypeArguments]): `Holder<Int>`의 `invoke(path: P)`는 문자열을 받지 않는다. 라이브러리 타입, typealias, 색인에 없는 상위
     * 타입을 가진 타입, 이름으로 읽지 못한 표기는 부를 수 있다고 본다. [declared]에서 보이는 타입 매개변수([RouteSourceFile.typeParametersAt])는 같은 이름의 import 별칭이나 타입 선언이
     * 있어도 그 타입이 아니다. 함수 타입을 상한으로 둔 것은 그 상한이 [call]의 인자를 받을 때 부를 수 있고([functionTypeAccepts]),
     * 상한을 읽지 못한 것은 부를 수 있다고 본다. 상한에 쓴 이름은 그 상한을 적은 선언의 머리에서 읽는다.
     *
     * 호출 자리에서 값이 다른 타입으로 좁혀졌을 수 있으면([narrowings]) 그 타입의 `invoke`도 후보다: `if (call !is Child) return` 뒤의
     * `call(…)`은 `Child.invoke`로, `if (call === other)` 안의 것은 `other`의 타입의 `invoke`로 풀린다. 좁혀진 타입도 위와 같이 보고,
     * 어느 타입인지 모르면 부를 수 있다고 본다.
     *
     * @param typeText 타입 인자와 `?`를 포함한 표기다(`MutableList<Int>?`). 이름만 넘겨도 된다
     * @param narrowings [call]의 자리에서 값이 좁혀졌을 수 있는 타입들이다([SourceScopes.narrowings])
     */
    fun mayBeInvocable(
        file: RouteSourceFile,
        typeText: String,
        declared: Int,
        call: InvokeCall,
        narrowings: List<Narrowing> = emptyList(),
    ): Boolean {
        val typeName = plainTypeName(typeText) ?: return true
        fun narrowed() = narrowings.any { it.type == null || mayBeInvocable(file, it.type, it.offset, call) }
        val visible = file.typeParametersAt(declared)
        val frame = visible.indexOfFirst { typeName in it.bounds }
        if (frame >= 0) {
            // 상한은 그것을 적은 선언의 머리에서 읽는다. 더 안쪽 선언의 타입 매개변수와 그 타입의 몸체에 선언한 타입은 거기서 보이지 않는다.
            val outer = visible.subList(frame, visible.size)
            // 타입 매개변수인 값은 함수 타입 상한의 `invoke`로 부른다. 그 상한이 [call]의 인자를 받지 못하면 함수 타입의 값을 받는 확장
            // 함수가 남는다 — 수신 타입이 함수 타입이거나, 그 값의 타입 매개변수 자신이거나, `Any`이거나, 색인에 없는
            // 타입(`Function0<String>`)이다.
            return typeText.trimEnd().endsWith('?') || functionTypeAccepts(file, outer.first().bounds.getValue(typeName), call, outer) ||
                invokeExtensionApplies(file, call, functionInvokeExtensions) { true } ||
                typeParameterInvokeApplies(file, call, typeName, outer.first().offset) ||
                invokeExtensionApplies(file, call, plainInvokeExtensions) { receiver ->
                    receiver !is ResolvedType.Project && (receiver !is ResolvedType.Standard || receiver.name == "Any")
                } || narrowed()
        }
        val arguments = file.typeArgumentsAt(typeArgumentTexts(typeText), declared, bounds = true)
        return when (val type = resolveTypeName(file, typeName, declared, arguments)) {
            is ResolvedType.Standard -> {
                val value = ResolvedType.Standard(type.name, type.arguments.map(::declaredTypeParameters), type.nullable)
                invokeExtensionApplies(file, call, value = value) { receiver ->
                    receiver is ResolvedType.Standard && standardReceives(receiver.name, value.name) && typeArgumentsMayMatch(value, receiver)
                } || narrowed()
            }
            is ResolvedType.Project -> {
                val visited = LinkedHashSet<TypeRef>()
                // [given]은 값에 적은 타입 인자가 그 타입의 타입 매개변수에 정한 타입이다. 상위 타입의 것은 읽지 않는다.
                fun declares(ref: TypeRef, given: Map<String, ResolvedType> = emptyMap()): Boolean {
                    if (!visited.add(ref)) return false
                    return memberInvokes(ref)?.any { accepts(ref.file, it, call, given) } != false ||
                        supertypes(ref).any { supertype -> supertype.candidates.isEmpty() || supertype.candidates.any { declares(it) } }
                }
                // 여기까지 거짓이면 [visited]가 타입과 상위 타입 전부다. 확장 함수는 그 어느 타입으로도 받을 수 있다.
                val member = type.refs.any { declares(it, writtenTypeArguments(it, file, arguments, declared)) }
                // 좁혀진 프로젝트 타입은 같은 [visited]로 본다. 값의 타입에서 이미 받지 못한다고 본 상위 타입은 다시 보지 않는다.
                val subtype = !member && narrowings.any { narrowing ->
                    val name = narrowing.type?.let(::plainTypeName) ?: return@any true
                    val written = file.typeArgumentsAt(typeArgumentTexts(narrowing.type), narrowing.offset, bounds = true)
                    val narrow = if (file.typeParametersAt(narrowing.offset).any { name in it.bounds }) null
                    else resolveTypeName(file, name, narrowing.offset, written) as? ResolvedType.Project
                    narrow?.refs?.any { declares(it, writtenTypeArguments(it, file, written, narrowing.offset)) }
                        ?: mayBeInvocable(file, narrowing.type, narrowing.offset, call)
                }
                member || subtype || invokeExtensionApplies(file, call) { receiver ->
                    when (receiver) {
                        is ResolvedType.Project -> receiver.refs.any { it in visited }
                        is ResolvedType.Standard -> receiver.name == "Any"
                        else -> false
                    }
                }
            }
            else -> true
        }
    }

    /**
     * 값의 타입 인자 [type]에서 타입 매개변수의 자리([ResolvedType.UpperBound])를 그 선언이 정한 타입([ResolvedType.TypeParameter])으로
     * 바꾼다. 값은 타입 매개변수를 선언한 함수나 타입 안에서 부르므로 그 자리의 타입은 고를 수 없다.
     */
    private fun declaredTypeParameters(type: ResolvedType): ResolvedType = when (type) {
        is ResolvedType.Standard -> ResolvedType.Standard(type.name, type.arguments.map(::declaredTypeParameters), type.nullable)
        is ResolvedType.Function -> ResolvedType.Function(type.parameters.map(::declaredTypeParameters), declaredTypeParameters(type.result), type.nullable)
        is ResolvedType.Projection -> ResolvedType.Projection(declaredTypeParameters(type.type), type.contravariant)
        is ResolvedType.UpperBound -> ResolvedType.TypeParameter(declaredTypeParameters(type.bound))
        else -> type
    }

    /** 표준 타입 [receiver]가 표준 타입 [value]의 값을 받는지 본다 — `Any`이거나, 같은 타입이거나, 그 상위 타입이다. 타입 인자는 보지 않는다. */
    private fun standardReceives(receiver: String, value: String): Boolean =
        receiver == "Any" || receiver == value || receiver in STANDARD_SUPERTYPES.getValue(value)

    /**
     * 표준 타입 값 [value]의 타입 인자가 확장 함수의 수신 타입 [receiver]의 타입 인자에 들 수 있는지 본다. 들지 못한다고 증명한 때만
     * 거짓이다 — 양쪽이 같은 수의 타입 인자를 적었고, 같은 자리의 두 인자가 받을 수 없는 사이일 때다: `operator fun List<String>.invoke`는
     * `MutableList<Int>` 값을 받지 않는다.
     *
     * - 둘 다 표준 타입이면 수신 쪽이 값 쪽을 받아야 한다([standardReceives]). 값 쪽만 nullable이면(`String?` → `String`) 받지 못한다.
     * - 타입 매개변수가 불변인 자리([INVARIANT_ARGUMENTS])는 같은 타입만 받는다 — `MutableList<Number>`는 `MutableList<Int>`가 아니다.
     *   같은 타입인지는 그 안쪽 타입 인자까지 본다([exact]): `MutableList<List<Number>>`는 `MutableList<List<Int>>`가 아니다.
     * - 표준 타입은 프로젝트 타입이 아니고, 프로젝트 타입은 상속할 수 없는 표준 타입([FINAL_TYPES])이 아니다. 함수 타입도 프로젝트
     *   타입이 아니다(`Map<String, Ticket>`은 `Map<String, () -> Int>` 값을 받지 않는다). 프로젝트 타입이 함수 타입을 구현했는지는
     *   읽지 않아, 함수 타입 자리는 프로젝트 타입의 값을 받는다고 본다.
     * - 표준 타입 인자의 타입 인자도 같은 방법으로 견준다(`List<List<String>>`은 `MutableList<List<Int>>` 값을 받지 않고,
     *   `List<List<Number>>`는 받는다).
     * - 함수 타입 인자([ResolvedType.Function])는 표준 타입이 아니고(`Map<String, () -> String>`은 `Map<String, String>` 값을 받지
     *   않는다), 함수 타입끼리는 매개변수 수가 같아야 하며 반환 타입은 그대로, 매개변수 타입은 거꾸로 견준다([typeMayReceive]).
     *   수신 타입, `suspend`, 어노테이션이 붙은 함수 타입([ResolvedType.AnyFunction])도 표준 타입이 아니다. 다른 함수 타입과는
     *   nullable만 견준다(`Map<String, List<String>.() -> Int>`는 `Map<String, String>` 값을 받지 않고 `Map<String, (List<String>) -> Int>`
     *   값은 받는다).
     * - 확장 함수 자신의 타입 매개변수가 함수 타입을 상한으로 두면([ResolvedType.UpperBound]) 그 자리는 상한의 하위 타입만 받는다:
     *   `fun <T : () -> String> Map<String, T>.invoke`는 `Map<String, String>` 값을 받지 않고 `Map<String, () -> Nothing>` 값은 받는다.
     *   안쪽에 쓴 타입 매개변수도 같다(`<R : () -> Int> Map<String, List<R>>`는 `Map<String, List<String>>` 값을 받지 않는다).
     * - 함수 타입의 `in`·`out` 프로젝션([ResolvedType.Projection])은 함수 타입이 아니라 그 상위·하위 타입의 자리다:
     *   `MutableList<in () -> Int>`는 `MutableList<Any>` 값을 받고 `MutableList<String>` 값은 받지 않는다. 값의 타입에 쓴 프로젝션은
     *   같은 방향의 프로젝션에만 견주고, 프로젝션이 아닌 자리에는 그 안의 타입으로 견준다. 같은 타입이어야 하는 자리([exact])에서는
     *   프로젝션도 같아야 한다 — `MutableList<MutableList<in () -> Int>>`는 `MutableList<MutableList<Any>>` 값을 받지 않는다.
     * - 타입 매개변수를 선언한 변성 그대로 다시 쓴 프로젝션은 없는 것과 같다. 불변([INVARIANT_ARGUMENTS])이 아닌 자리는 `out`이고
     *   `Comparable`만 `in`이다: `List<out () -> Int>`는 `List<() -> Int>`이고 `MutableList<out () -> Int>`는 `MutableList<() -> Int>`가
     *   아니다. 양쪽에서 그 프로젝션을 벗기고 견준다.
     * - 값의 타입 인자에 쓴 타입 매개변수는 값을 선언한 자리에서 보이는 것이면([RouteSourceFile.typeParametersAt]) 같은 이름의 import
     *   별칭이나 타입 선언보다 먼저다. 함수 타입을 상한으로 둔 것([ResolvedType.TypeParameter])은 그 상한의 상위 타입에만 들고, 같은
     *   타입이어야 하는 자리에서는 다른 타입과 같지 않다. 거꾸로 견주는 자리(함수 타입의 매개변수, `in` 프로젝션)에서는 그 타입 매개변수가
     *   받는 쪽이고, 표준 타입도 프로젝트 타입도 함수 타입도 거기에 들지 못한다: `Map<String, (String) -> String>`은
     *   `Map<String, (T) -> String>` 값을 받지 않는다. 그 밖의 것은 읽지 못한 인자다.
     * - 확장 함수를 감싸는 타입의 타입 매개변수([ENCLOSING_PARAMETER])는 부르는 자리가 그 타입에 준 타입 인자를 알면 그 타입이고
     *   ([enclosingTypeArguments]), 모르면 함수 자신의 타입 매개변수처럼 함수 타입 상한만 견준다.
     * - `*`, 함수 타입이 아닌 변성 표기(`out T`), 함수 상한이 없는 타입 매개변수, 라이브러리 타입처럼 읽지 못한 인자는 받는다고
     *   본다(`List<*>`). 둘 다 프로젝트 타입인 인자도 견주지 않는다.
     *
     * 표의 타입은 상위 타입으로 올라가도 타입 인자의 자리가 같다(`MutableList<E>` → `List<E>` → `Iterable<E>`, `MutableMap<K, V>` →
     * `Map<K, V>`). `Comparable<in T>`는 인자가 거꾸로 들어가므로(`Comparable<Number>` 값은 `Comparable<Int>`다) 견주지 않는다. 같은
     * 타입이어야 하는 자리에서는 변성과 상관없이 견준다(`MutableList<Comparable<Int>>`는 `MutableList<Comparable<Number>>`가 아니다).
     *
     * @param exact 참이면 [value]와 [receiver]가 같은 타입이어야 하는 자리다(불변인 자리의 안쪽). 모든 타입 인자를 불변으로 견준다
     */
    private fun typeArgumentsMayMatch(value: ResolvedType.Standard, receiver: ResolvedType.Standard, exact: Boolean = false): Boolean {
        if (!exact && receiver.name == "Comparable" || value.arguments.size != receiver.arguments.size) return true
        val invariant = INVARIANT_ARGUMENTS[receiver.name].orEmpty()
        // 선언한 변성 그대로 다시 쓴 프로젝션은 벗긴다: `List<out () -> Int>`는 `List<() -> Int>`다.
        fun plain(argument: ResolvedType, index: Int): ResolvedType =
            if (argument is ResolvedType.Projection && index !in invariant && argument.contravariant == (receiver.name == "Comparable")) argument.type
            else argument
        return value.arguments.indices.all { index ->
            typeMayReceive(plain(value.arguments[index], index), plain(receiver.arguments[index], index), exact || index in invariant, exact)
        }
    }

    /**
     * 타입 인자 자리에서 [expected] 타입이 [given] 타입의 값을 받을 수 있는지 본다. 받지 못한다고 증명한 때만 거짓이다
     * ([typeArgumentsMayMatch]의 규칙이다).
     *
     * @param same 참이면 두 타입이 같은 타입이어야 하는 자리다(불변인 자리와 그 안쪽)
     * @param exact 참이면 이 타입 인자를 가진 타입부터 같은 타입이어야 한다(불변인 자리의 안쪽). 그 자리의 프로젝션은 받는 범위가 아니라
     *   프로젝션끼리 같아야 한다 — `MutableList<Any>`는 `MutableList<in () -> Int>`의 값이지만 같은 타입은 아니다
     */
    private fun typeMayReceive(given: ResolvedType, expected: ResolvedType, same: Boolean, exact: Boolean = same): Boolean = when {
        // 거꾸로 견주는 자리(함수 타입의 매개변수)에 온 타입 매개변수는 상한보다 좁을 수 있어 견주지 않는다.
        given is ResolvedType.UpperBound -> true
        // 타입 매개변수의 자리는 불변인 자리여도 상한의 하위 타입을 받는다: `T : () -> Number`의 `MutableList<T>`는 `MutableList<() -> Int>`다.
        expected is ResolvedType.UpperBound -> given is ResolvedType.Projection || typeMayReceive(given, expected.bound, same = false)
        // `out` 프로젝션은 하위 타입을 받고 `in` 프로젝션은 거꾸로 상위 타입을 받는다: `MutableList<in () -> Int>`는 `MutableList<Any>`다.
        // 값도 프로젝션이면 방향이 같을 때만 그 안의 타입끼리 견준다.
        // 같은 타입이어야 하는 자리([exact])에서는 양쪽이 같은 방향의 프로젝션이고 그 안의 타입도 같아야 한다.
        expected is ResolvedType.Projection -> when {
            exact -> if (given is ResolvedType.Projection) given.contravariant == expected.contravariant && typeMayReceive(given.type, expected.type, same = true)
                else given == ResolvedType.Unknown || given == ResolvedType.Other
            else -> {
                val element = if (given is ResolvedType.Projection) given.type.takeIf { given.contravariant == expected.contravariant } else given
                element == null || if (expected.contravariant) typeMayReceive(expected.type, element, same = false) else typeMayReceive(element, expected.type, same = false)
            }
        }
        // 프로젝션한 값은 그 안의 타입으로 견준다. 프로젝션이 아닌 자리가 받는 것은 많아야 그 타입을 받을 때다. 같은 타입이어야 하는
        // 자리에서는 프로젝션이 아닌 타입과 같을 수 없다.
        given is ResolvedType.Projection -> if (exact) expected == ResolvedType.Unknown || expected == ResolvedType.Other else typeMayReceive(given.type, expected, same, exact = false)
        // 거꾸로 견주는 자리(함수 타입의 매개변수, `in` 프로젝션)에서는 값의 타입 매개변수가 받는 쪽이다. 정해진 타입 매개변수에는
        // 프로젝트 타입도 표준 타입도 함수 타입도 들지 못한다 — 그 상한과 같은 `() -> Int`도 `T : () -> Int`는 아니다.
        expected is ResolvedType.TypeParameter -> given !is ResolvedType.Standard && given !is ResolvedType.Project && given !is ResolvedType.FunctionType
        // 값의 타입 매개변수는 그 상한의 상위 타입에만 들고, 같은 타입이어야 하는 자리에서는 다른 타입과 같을 수 없다.
        given is ResolvedType.TypeParameter ->
            if (same) expected !is ResolvedType.Standard && expected !is ResolvedType.Project && expected !is ResolvedType.FunctionType
            else typeMayReceive(given.bound, expected, same = false)
        expected is ResolvedType.Standard -> when (given) {
            is ResolvedType.Standard -> typeArgumentsMayMatch(given, expected, same) &&
                if (same) expected.name == given.name && expected.nullable == given.nullable
                else standardReceives(expected.name, given.name) && (expected.nullable || !given.nullable)
            is ResolvedType.Project -> !same && expected.name !in FINAL_TYPES
            // 함수 타입의 값은 표준 타입 가운데 `Any`일 뿐이다.
            is ResolvedType.FunctionType -> !same && expected.name == "Any" && (expected.nullable || !given.nullable)
            else -> true
        }
        // 프로젝트 타입은 표준 타입의 상위 타입도 함수 타입의 상위 타입도 아니다.
        expected is ResolvedType.Project -> given !is ResolvedType.Standard && given !is ResolvedType.FunctionType
        expected is ResolvedType.FunctionType -> when (given) {
            // 표의 표준 타입은 함수 타입을 구현하지 않는다. `Nothing`은 표에 없어 읽지 못한 타입으로 남는다.
            is ResolvedType.Standard -> false
            // 함수 타입은 반환 타입에 공변이고 매개변수 타입에 반공변이다: `() -> Int`는 `() -> Number`이고 `(Number) -> Unit`은 `(Int) -> Unit`이다.
            // 한쪽이 함수라는 것만 아는 타입이면([ResolvedType.AnyFunction]) nullable만 견준다.
            is ResolvedType.FunctionType -> (if (same) expected.nullable == given.nullable else expected.nullable || !given.nullable) &&
                (given !is ResolvedType.Function || expected !is ResolvedType.Function || given.parameters.size == expected.parameters.size &&
                    typeMayReceive(given.result, expected.result, same) &&
                    given.parameters.indices.all { typeMayReceive(expected.parameters[it], given.parameters[it], same) })
            else -> true
        }
        else -> true
    }

    /** 타입 이름 하나를 푼 결과다([resolveTypeName]). */
    private sealed interface ResolvedType {
        /** 색인에 있는 프로젝트 타입이다. 둘 이상이면 어느 선언인지 모른다(build flavor). */
        class Project(val refs: List<TypeRef>) : ResolvedType

        /**
         * Kotlin 표준 타입이다. [name]은 [STANDARD_SUPERTYPES]의 단순 이름이다. [arguments]는 표기에 적은 타입 인자를 같은 자리에서 푼
         * 것이고, 함수 타입 인자는 [FunctionType], 그 밖에 이름 하나로 읽지 못한 인자(`*`, `out T`)는 [Unknown]이다. 타입 인자를 적지 않았거나
         * 읽지 않았으면 비어 있다.
         * [nullable]은 타입 인자로 쓴 표기가 `?`로 끝났는지이고(`List<String?>`의 `String?`), 그 밖의 자리에서는 읽지 않는다.
         */
        class Standard(val name: String, val arguments: List<ResolvedType> = emptyList(), val nullable: Boolean = false) : ResolvedType

        /** 타입 인자로 적은 함수 타입이다. [nullable]은 함수 타입 전체가 nullable인지다(`(() -> String)?`). 표준 타입의 값이 아니다. */
        sealed interface FunctionType : ResolvedType {
            val nullable: Boolean
        }

        /**
         * 매개변수와 반환 타입을 읽은 함수 타입이다(`(Int) -> String`, `(() -> String)?`). [parameters]와 [result]는 매개변수 타입과 반환
         * 타입을 푼 것이다([functionTypeTexts]).
         */
        class Function(val parameters: List<ResolvedType>, val result: ResolvedType, override val nullable: Boolean) : FunctionType

        /**
         * 함수 타입이라는 것만 아는 타입이다 — 수신 타입(`List<String>.() -> Int`), `suspend`, 어노테이션이 붙은 함수 타입이다. 매개변수와
         * 반환 타입은 읽지 않아 견주지 않는다.
         */
        class AnyFunction(override val nullable: Boolean) : FunctionType

        /**
         * 확장 함수의 수신 타입에서 함수 타입을 상한으로 둔 타입 매개변수의 자리다(`<T : () -> String> Map<String, T>`의 `T`,
         * [UPPER_BOUND_ARGUMENT]). [bound]는 그 상한을 푼 것이다. 값의 타입 인자에서는 [TypeParameter]로 바꿔 쓴다.
         */
        class UpperBound(val bound: ResolvedType) : ResolvedType

        /**
         * 값의 타입 인자에 쓴, 함수 타입을 상한으로 둔 타입 매개변수다(`fun <T : () -> String> use(call: Map<String, T>)`의 `T`).
         * [UpperBound]와 달리 고를 수 있는 자리가 아니라 정해진 타입 하나다 — [bound]의 상위 타입에만 들고 다른 타입과 같지 않다.
         */
        class TypeParameter(val bound: ResolvedType) : ResolvedType

        /**
         * 함수 타입 [type]의 변성 프로젝션이다 — `out`은 그 하위 타입, `in`([contravariant])은 그 상위 타입의 자리다
         * (`MutableList<in () -> Int>`는 `MutableList<Any>`를 받는다). 함수 타입이 아닌 타입의 프로젝션은 [Unknown]이다.
         */
        class Projection(val type: ResolvedType, val contravariant: Boolean) : ResolvedType

        /**
         * 색인에도 표준 타입 표에도 없는 이름이다 — 라이브러리 타입이거나 감싸는 선언의 타입 매개변수다. 어느 쪽이든 프로젝트 타입이나
         * 표준 타입의 값과 같은 타입이라고 볼 근거가 없다: `class Scope<T> { operator fun T.invoke(…) }`는 `Int` 값을 받지 않는다.
         */
        data object Other : ResolvedType

        /** 무엇을 가리키는지 모른다 — typealias이거나 색인이 읽지 못한 더 가까운 선언이다. */
        data object Unknown : ResolvedType
    }

    /**
     * [file]의 [offset]에서 쓴 타입 이름 [typeName]이 가리키는 타입이다. 프로젝트 타입, 그 파일의 import 별칭을 푼 Kotlin 표준 타입
     * (`import kotlin.String as Text`의 `Text`), typealias 순으로 본다. 표준 타입과 이름이 같은 typealias가 같은 패키지에 있으면 그
     * 별칭이 먼저다([packageTypeAlias]). [arguments]는 그 이름에 붙여 쓴 타입 인자 원문이고 표준 타입일 때만 푼다
     * ([ResolvedType.Standard.arguments]). [bindings]는 [resolveTypeArgument]에 넘긴다.
     */
    private fun resolveTypeName(
        file: RouteSourceFile,
        typeName: String,
        offset: Int,
        arguments: List<String> = emptyList(),
        bindings: Map<String, ResolvedType> = emptyMap(),
    ): ResolvedType {
        val head = typeName.substringBefore('.')
        val refs = typesNamed(file, typeName.split('.'), offset)
        if (!refs.isNullOrEmpty()) return ResolvedType.Project(refs)
        standardTypeName(file, typeName)?.let { name ->
            // 같은 패키지의 `typealias`는 암시적으로 import한 `kotlin.*`의 같은 이름보다 먼저다.
            if ('.' !in typeName && explicitImports(file, typeName).isEmpty()) packageTypeAlias(file, typeName)?.let { return it }
            return ResolvedType.Standard(name, arguments.map { resolveTypeArgument(file, it, offset, bindings) })
        }
        // import한 이름을 색인이 모르면 라이브러리 타입이다. 그 밖에 답을 못 낸 이름은 더 가까운 선언이 있다는 뜻이다.
        return if (head in typeAliasNames || refs == null && explicitImports(file, head).isEmpty()) ResolvedType.Unknown else ResolvedType.Other
    }

    /**
     * 타입 인자 자리에 적은 타입 표기 [argument] 하나를 푼다. 이름 하나도 함수 타입도 아닌 표기는 [ResolvedType.Unknown]이다. 함수 타입인데
     * 매개변수 목록으로 시작하지 않는 표기는 [ResolvedType.AnyFunction]이다. 변성 표기는 함수 타입인지 보기 전에 뗀다 — `in () -> Int`는
     * 함수 타입이 아니라 그 상위 타입의 자리다. 함수 타입이 아닌 타입의 프로젝션(`out Number`)은 전처럼 견주지 않는다.
     *
     * @param bindings 확장 함수를 감싸는 타입의 타입 매개변수([ENCLOSING_PARAMETER])에 부르는 자리가 준 타입이다. 없는 이름은 그
     *   타입 매개변수의 상한만 안다
     */
    private fun resolveTypeArgument(file: RouteSourceFile, argument: String, offset: Int, bindings: Map<String, ResolvedType> = emptyMap()): ResolvedType {
        ENCLOSING_PARAMETER.matchAt(argument, 0)?.let { marker ->
            val rest = argument.substring(marker.range.last + 1)
            val bound = bindings[marker.groupValues[1]] ?: return resolveTypeArgument(file, "*$rest", offset, bindings)
            return if (!rest.trimEnd().endsWith('?')) bound else when (bound) {
                is ResolvedType.Standard -> ResolvedType.Standard(bound.name, bound.arguments, nullable = true)
                is ResolvedType.Function -> ResolvedType.Function(bound.parameters, bound.result, nullable = true)
                is ResolvedType.AnyFunction -> ResolvedType.AnyFunction(nullable = true)
                else -> bound
            }
        }
        if (argument.startsWith(UPPER_BOUND_ARGUMENT)) {
            return ResolvedType.UpperBound(resolveTypeArgument(file, argument.removePrefix(UPPER_BOUND_ARGUMENT), offset, bindings))
        }
        VARIANCE.find(argument)?.let { variance ->
            val projected = argument.substring(variance.range.last + 1)
            return if (!isFunctionType(projected)) ResolvedType.Unknown
            else ResolvedType.Projection(resolveTypeArgument(file, projected, offset, bindings), contravariant = variance.groupValues[1] == "in")
        }
        return when (val resolved = plainTypeName(argument)?.let { resolveTypeName(file, it, offset, typeArgumentTexts(argument), bindings) }) {
            null -> functionTypeTexts(argument)?.let { function ->
                ResolvedType.Function(
                    function.parameters.map { resolveTypeArgument(file, it, offset, bindings) },
                    resolveTypeArgument(file, function.result, offset, bindings),
                    function.nullable,
                )
            } ?: if (isFunctionType(argument)) ResolvedType.AnyFunction(isNullableFunctionType(argument)) else ResolvedType.Unknown
            is ResolvedType.Standard -> ResolvedType.Standard(resolved.name, resolved.arguments, nullable = argument.trimEnd().endsWith('?'))
            else -> resolved
        }
    }

    /** 돌아오지 않는 함수의 이름이다: 표준 라이브러리의 것과 프로젝트에서 반환 타입을 `Nothing`으로 적은 것이다. */
    val neverReturning: Set<String> by lazy {
        files.flatMapTo(hashSetOf("error", "TODO", "exitProcess", "fail")) { it.neverReturningFunctions }
    }

    /** 지금 따라가고 있는 `typealias` 선언들이다([packageTypeAlias]). 자기를 다시 가리키는 선언에서 멈춘다. */
    private val resolvingAliases = HashSet<Pair<RouteSourceFile, Int>>()

    /**
     * [file]의 패키지에 선언한 `typealias` [name]이 가리키는 타입이다. 그런 별칭이 없으면 null이다. `typealias Number = String`이 있는
     * 패키지의 `Number`는 `kotlin.Number`가 아니라 `String`이다. 다른 파일의 `private` 별칭은 보이지 않는다.
     *
     * 가리키는 타입이 표준 타입이나 프로젝트 타입일 때만 그 타입이다. 선언이 여럿이거나, 타입 매개변수가 있거나, nullable이거나,
     * 그 밖의 타입(함수 타입, 라이브러리 타입, 다른 별칭)을 가리키면 무엇인지 모른다([ResolvedType.Unknown]).
     */
    private fun packageTypeAlias(file: RouteSourceFile, name: String): ResolvedType? {
        if (file.isJava) return null
        val declared = (kotlinPackages[file.packageName].orEmpty() + file).distinct().flatMap { owner ->
            owner.typeAliasDeclarations[name].orEmpty()
                .filter { owner === file || !PRIVATE_MODIFIER.containsMatchIn(owner.modifiersBefore(it.start)) }.map { owner to it }
        }
        val (owner, alias) = declared.singleOrNull() ?: return if (declared.isEmpty()) null else ResolvedType.Unknown
        if (alias.generic || alias.target.endsWith('?') || !resolvingAliases.add(owner to alias.start)) return ResolvedType.Unknown
        try {
            return resolveTypeArgument(owner, alias.target, alias.start).takeIf { it is ResolvedType.Standard || it is ResolvedType.Project }
                ?: ResolvedType.Unknown
        } finally {
            resolvingAliases.remove(owner to alias.start)
        }
    }

    /** 프로젝트가 `typealias`로 선언한 이름 전부다. 다른 패키지에서 import해 쓴 별칭도 무엇을 가리키는지 모른다. */
    private val typeAliasNames: Set<String> by lazy { files.flatMapTo(HashSet()) { it.typeAliases } }

    /**
     * [file]에서 쓴 [typeName]이 Kotlin 표준 타입이면 [STANDARD_SUPERTYPES]의 단순 이름이다. 단순 이름은 명시 import(별칭 포함)를 먼저
     * 따른다. 표준 타입을 별칭으로 import한 파일에서는 원래 이름이 그 타입이 아니므로(`import kotlin.String as Text` 뒤의 `String`)
     * 모른다고 둔다. Java의 `Object`는 `Any`다.
     */
    private fun standardTypeName(file: RouteSourceFile, typeName: String): String? {
        val path = if ('.' in typeName) typeName else {
            val imported = explicitImports(file, typeName)
            when {
                imported.size > 1 -> return null
                imported.size == 1 -> imported.single()
                file.imports.any { it.alias != null && it.path.substringAfterLast('.') == typeName && it.path.substringBeforeLast('.', "") in STANDARD_PACKAGES } -> return null
                else -> typeName
            }
        }
        val packageName = path.substringBeforeLast('.', "")
        val simple = path.substringAfterLast('.').let { if (it == "Object" && packageName == "java.lang") "Any" else it }
        return simple.takeIf { it in STANDARD_SUPERTYPES && (packageName.isEmpty() || packageName in STANDARD_PACKAGES) }
    }

    /**
     * [ref] 타입이 직접 선언한 멤버 `invoke`들이다. Kotlin은 몸체 바로 아래의 `operator fun invoke(…)`(또는 그것을 재정의한
     * `override fun invoke(…)`)만 센다. 메서드 몸체의 `fn.invoke()` 호출, 지역 함수, 다른 수신 타입의 멤버 확장 함수는 이 타입의 `invoke`가
     * 아니다.
     *
     * @return Java 타입이 수신자 없이 쓴 `invoke(`를 가지면 null이다 — 이름이 `invoke`인 Java 메서드는 Kotlin에서 연산자로 부를 수 있고
     *   그 매개변수는 읽지 않는다
     */
    private fun memberInvokes(ref: TypeRef): List<RouteFunctionDecl>? {
        val (file, type) = ref
        if (type.bodyStart < 0) return emptyList()
        if (file.isJava) {
            return if (JAVA_INVOKE.containsMatchIn(file.masked.substring(type.bodyStart, type.bodyEnd.coerceAtLeast(type.bodyStart)))) null else emptyList()
        }
        return file.functions.filter { function ->
            function.name == "invoke" && !function.isExtension && !file.isLocalFunction(function) &&
                file.memberScopeTypes(function.start).firstOrNull() === type && OPERATOR.containsMatchIn(file.modifiersBefore(function.start))
        }
    }

    /** 함수 선언의 머리에서 보이는 타입 매개변수와 그 상한이다([RouteSourceFile.typeParameterBounds]). [accepts]가 선언마다 여러 번 묻는다. */
    private val functionTypeParameterBounds = HashMap<Pair<RouteSourceFile, Int>, Map<String, String>>()

    private fun typeParameterBounds(file: RouteSourceFile, function: RouteFunctionDecl): Map<String, String> =
        functionTypeParameterBounds.getOrPut(file to function.start) { file.typeParameterBounds(function) }

    /**
     * 타입이 [ref]인 값에 적은 타입 인자 [arguments]([file]의 [offset]에서 푼다)가 [ref]의 타입 매개변수에 정하는 타입들이다(이름 → 타입):
     * `Holder<Int>`는 `class Holder<P>`의 `P`가 `Int`다. 타입 인자를 적지 않았거나 수가 맞지 않으면 비어 있다. 타입 매개변수, 프로젝션,
     * 읽지 못한 타입 인자는 넣지 않는다.
     */
    private fun writtenTypeArguments(ref: TypeRef, file: RouteSourceFile, arguments: List<String>, offset: Int): Map<String, ResolvedType> {
        val names = ref.file.typeParameterNames(ref.type)
        if (arguments.isEmpty() || names.size != arguments.size) return emptyMap()
        return names.indices.mapNotNull { index ->
            concreteType(resolveTypeArgument(file, arguments[index], offset))?.let { names[index] to it }
        }.toMap()
    }

    /**
     * [owner]의 확장 함수 [function]이 선언한 타입 매개변수 가운데 값의 타입 [value]가 정하는 것들이다(이름 → 타입). 수신 타입이
     * [value]와 같은 표준 타입이고 그 타입 매개변수를 불변인 자리([INVARIANT_ARGUMENTS])에 그대로 적었을 때만이다:
     * `fun <P> MutableList<P>.invoke`는 `MutableList<Int>`에서 `P`가 `Int`다. 공변인 자리(`List<P>`)는 정하지 않는다 — `List<Int>`는
     * `List<Any>`이기도 해서 `P`가 더 넓은 타입으로 추론될 수 있다.
     */
    private fun receiverTypeArguments(owner: RouteSourceFile, function: RouteFunctionDecl, value: ResolvedType.Standard): Map<String, ResolvedType> {
        val invariant = INVARIANT_ARGUMENTS[value.name] ?: return emptyMap()
        val name = function.receiverType ?: return emptyMap()
        val parameters = owner.receiverTypeParameters(function)
        if (parameters.size != value.arguments.size || parameters.all { it == null }) return emptyMap()
        if ((resolveTypeName(owner, name, function.start) as? ResolvedType.Standard)?.name != value.name) return emptyMap()
        return parameters.indices.mapNotNull { index ->
            parameters[index]?.takeIf { index in invariant }?.let { parameter -> concreteType(value.arguments[index])?.let { parameter to it } }
        }.toMap()
    }

    /** [type]이 무엇인지 정해진 타입이면(표준 타입, 프로젝트 타입, 함수 타입) 그 타입이다. 타입 매개변수, 프로젝션, 모르는 타입이면 null이다. */
    private fun concreteType(type: ResolvedType): ResolvedType? =
        type.takeIf { it is ResolvedType.Standard || it is ResolvedType.Project || it is ResolvedType.FunctionType }

    /** `invoke` 매개변수 하나다. [type]은 기본값을 뗀 타입 표기 원문이다. */
    private class InvokeParameter(val name: String, val type: String, val optional: Boolean, val vararg: Boolean)

    /**
     * [file]의 `invoke` 선언 [function]이 [call]의 인자를 받을 수 있는지 본다. 받지 못한다고 증명한 때만 거짓이다 — 인자 수가 매개변수와
     * 맞지 않거나(기본값과 `vararg`를 센다), 이름 붙인 인자의 이름이 매개변수에 없거나, 리터럴 인자의 타입이 매개변수 타입에 들지 않을
     * 때다([literalFits]). 받지 못하는 `invoke`는 후보가 아니어서 컴파일러가 더 먼 함수로 넘어간다: `operator fun String.invoke()`는
     * `call("/path")`를 가리지 않는다. 인자나 매개변수를 읽지 못하면 받는다고 본다.
     *
     * 매개변수 타입이 그 함수나 감싸는 타입의 타입 매개변수면([RouteSourceFile.typeParameterBounds]) 같은 이름의 타입 선언이 아니다:
     * `operator fun <P : Comparable<P>> (() -> String).invoke(path: P)`의 `P`는 `class P`가 아니다. 그 타입 매개변수는 두 경우에만
     * 리터럴을 받지 못한다 — 상한이 함수 타입이거나(`P : () -> Int`), 부르는 값이 정한 타입([given])이 그 리터럴을 받지 못할 때다
     * (`Holder<Int>`의 `invoke(path: P)`). 그 밖의 상한은 견주지 않는다.
     *
     * @param given [function]에서 보이는 타입 매개변수 가운데 부르는 값의 타입이 정한 것들이다(이름 → 타입). 함수가 같은 이름을 다시
     *   선언했으면 그 이름은 읽지 않는다
     */
    private fun accepts(
        file: RouteSourceFile,
        function: RouteFunctionDecl,
        call: InvokeCall,
        given: Map<String, ResolvedType> = emptyMap(),
    ): Boolean {
        val arguments = call.arguments ?: return true
        val open = parameterListOpen(file, function) ?: return true
        val close = balancedEnd(file, open).takeIf { it > open } ?: return true
        val parameters = kotlinArguments(file, open, close).filter { it.isNotBlank() }.map { invokeParameter(it) ?: return true }
        val bound = arrayOfNulls<InvokeArgument>(parameters.size)
        val variadic = parameters.indexOfFirst { it.vararg }
        // 함수 자신이 선언한 타입 매개변수는 [given]을 그 함수 자신의 것으로 줄 때만([receiverTypeArguments]) 그 이름이다.
        val fixed = if (given.isEmpty() || function.isExtension) given else given - file.ownTypeParameters(function).map { it.first }.toSet()
        var named = false
        arguments.forEachIndexed { position, argument ->
            val index = when {
                argument.name != null -> { named = true; parameters.indexOfFirst { it.name == argument.name }.takeIf { it >= 0 } ?: return false }
                // 이름 붙인 인자 뒤의 위치 인자는 자리를 따지지 않는다.
                named -> return true
                variadic in 0..position -> variadic
                position < parameters.size -> position
                else -> return false
            }
            if (bound[index] != null && index != variadic) return false
            bound[index] = argument
            val literal = argument.literalType ?: return@forEachIndexed
            // 매개변수 타입이 그 함수에서 보이는 타입 매개변수면 같은 이름의 타입 선언이나 import가 아니다.
            val parameter = plainTypeName(parameters[index].type)
            val bound = typeParameterBounds(file, function)[parameter]
            if (bound != null) {
                if (isFunctionType(bound) || fixed[parameter]?.let { literalFits(literal, it) } == false) return false
                return@forEachIndexed
            }
            if (!literalFits(file, function.start, literal, parameters[index].type)) return false
        }
        return parameters.indices.all { bound[it] != null || parameters[it].optional || parameters[it].vararg }
    }

    /**
     * 함수 타입 표기 [type]의 값을 부르는 [call]의 인자를 그 `invoke`가 받을 수 있는지 본다. 받지 못한다고 증명한 때만 거짓이다 — 인자
     * 수가 매개변수 수와 다르거나, 리터럴 인자의 타입이 매개변수 타입에 들지 않을 때다([literalFits]): `() -> String`과
     * `(Int) -> String`은 `call("/path")`를 받지 않는다. 매개변수 목록으로 시작하지 않는 표기(함수 타입이 아닌 상한, 수신 타입,
     * `suspend`), nullable인 함수 타입, 읽지 못한 인자, 이름 붙인 인자는 받는다고 본다. 매개변수 타입이 [frames]의 타입 매개변수면
     * 견주지 않는다.
     *
     * @param frames [type]을 상한으로 적은 선언과 그 바깥 선언들의 타입 매개변수다. 매개변수 타입의 이름은 첫 선언의 머리
     *   ([TypeParameterFrame.offset])에서 푼다 — `class Scope<T : (String) -> Int> { class String }`의 `String`은 `kotlin.String`이다
     */
    private fun functionTypeAccepts(file: RouteSourceFile, type: String, call: InvokeCall, frames: List<TypeParameterFrame>): Boolean {
        val function = functionTypeTexts(type)?.takeUnless { it.nullable } ?: return true
        val arguments = call.arguments?.takeUnless { list -> list.any { it.name != null } } ?: return true
        return arguments.size == function.parameters.size && arguments.indices.all { index ->
            val literal = arguments[index].literalType ?: return@all true
            val parameter = function.parameters[index]
            plainTypeName(parameter)?.let { name -> frames.any { name in it.bounds } } == true ||
                literalFits(file, frames.first().offset, literal, parameter)
        }
    }

    private fun invokeParameter(masked: String): InvokeParameter? {
        val text = withoutAnnotations(masked)
        val match = INVOKE_PARAMETER.find(text) ?: return null
        val declared = match.groupValues[2]
        return InvokeParameter(match.groupValues[1], declared.substringBefore('=').trim(), optional = '=' in declared, vararg = VARARG.containsMatchIn(text.substringBefore(':')))
    }

    /**
     * 타입이 [literal]([kotlinLiteralTypeName])인 리터럴을 [offset]에 적은 매개변수 타입 [parameterType]에 넘길 수 있는지 본다. 넘길 수 없다고
     * 증명한 때만 거짓이다 — 함수 타입이거나, 프로젝트 타입이거나, 리터럴의 타입과 그 상위 타입이 아닌 표준 타입일 때다. 정수 리터럴은
     * 기대 타입을 따라 `Long`·`Short`·`Byte`도 된다. 색인에 없는 이름은 타입 매개변수일 수 있어 받는다고 본다.
     */
    private fun literalFits(file: RouteSourceFile, offset: Int, literal: String, parameterType: String): Boolean {
        if ("->" in parameterType) return false
        val name = plainTypeName(parameterType) ?: return true
        return literalFits(literal, resolveTypeName(file, name, offset))
    }

    /** 타입이 [literal]인 리터럴이 [type]의 값일 수 있는지 본다. 함수 타입, 프로젝트 타입, 리터럴의 타입을 받지 않는 표준 타입이면 거짓이다. */
    private fun literalFits(literal: String, type: ResolvedType): Boolean = when (type) {
        is ResolvedType.Project, is ResolvedType.FunctionType -> false
        is ResolvedType.Standard -> {
            val simple = literal.substringAfterLast('.')
            standardReceives(type.name, simple) || simple == "Int" && type.name in INTEGER_TYPES
        }
        else -> true
    }

    /** 프로젝트의 Kotlin 소스가 선언한 확장 함수 `operator fun Receiver.invoke(…)`들이다(선언한 파일과 함께). */
    private val invokeExtensions: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy {
        files.filterNot { it.isJava }.flatMap { file ->
            file.functions.filter { it.name == "invoke" && it.isExtension && OPERATOR.containsMatchIn(file.modifiersBefore(it.start)) }.map { file to it }
        }
    }

    /**
     * 수신 타입이 함수 타입인 확장 함수 `operator fun (() -> String).invoke(…)`들이다([RouteSourceFile.functionReceiverInvokes]). 함수
     * 타입을 상한으로 둔 타입 매개변수의 값에만 견준다.
     */
    private val functionInvokeExtensions: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy {
        files.filterNot { it.isJava }.flatMap { file ->
            file.functionReceiverInvokes.filter { OPERATOR.containsMatchIn(file.modifiersBefore(it.start)) }.map { file to it }
        }
    }

    /**
     * 감싸는 선언의 타입 매개변수(상한이 함수 타입)를 수신 타입으로 쓴 확장 `invoke`들이다([RouteSourceFile.typeParameterInvokes]):
     * `class Scope<T : () -> String> { operator fun T.invoke(…) }`. 타입 매개변수인 값에는 [typeParameterInvokeApplies]로 견준다.
     */
    private val typeParameterInvokeExtensions: List<Pair<RouteSourceFile, TypeParameterInvoke>> by lazy {
        files.filterNot { it.isJava }.flatMap { file ->
            file.typeParameterInvokes.filter { OPERATOR.containsMatchIn(file.modifiersBefore(it.function.start)) }.map { file to it }
        }
    }

    /** [invokeExtensions]에서 [typeParameterInvokeExtensions]를 뺀 것이다. 타입 매개변수인 값에는 뺀 것들을 따로 견준다. */
    private val plainInvokeExtensions: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy {
        val separate = typeParameterInvokeExtensions.mapTo(HashSet()) { (file, invoke) -> file to invoke.function.start }
        invokeExtensions.filterNot { (file, function) -> (file to function.start) in separate }
    }

    /**
     * [file]에서 타입이 타입 매개변수 [parameter]([declared]에서 시작하는 머리에 선언했다)인 값을 부르는 [call]이, 감싸는 선언의 타입
     * 매개변수를 수신 타입으로 쓴 확장 `invoke`([typeParameterInvokeExtensions])로 풀릴 수 있는지 본다. 수신 타입이 같은 선언의 같은 타입
     * 매개변수면 받는다. 다른 선언의 것이면 — 다른 이름(`U`)이든, 안쪽에서 다시 선언한 같은 이름이든 — 그 값은 함수 타입 상한만 가진
     * 다른 타입이라 받지 않는다(`U : T`처럼 상한이 함수 타입이 아닌 값은 여기까지 오지 않는다). 다만 그 확장 함수를 가진 타입의
     * 인스턴스가 다른 타입 인자로도 보일 수 있으면([onlyOwnInstance]가 거짓) 받는다고 본다:
     * `fun <U : () -> String> Scope<U>.use(call: U)` 안에서는 `Scope`의 `T`가 `U`다.
     */
    private fun typeParameterInvokeApplies(file: RouteSourceFile, call: InvokeCall, parameter: String, declared: Int): Boolean =
        typeParameterInvokeExtensions.any { (owner, invoke) ->
            val rank = invokeExtensionRank(file, call.use, owner, invoke.function) ?: return@any false
            if (rank >= call.rank) return@any false
            val same = owner === file && invoke.parameter == parameter && invoke.declared == declared
            (same || !onlyOwnInstance(file, call.use, owner, invoke.function)) && accepts(owner, invoke.function, call)
        }

    /**
     * [owner]의 확장 함수 [function]이 [file]의 [use]에서 그것을 선언한 자리의 타입 매개변수 그대로만 보이는지 본다 — 지역 함수이거나,
     * 그것을 가진 타입의 인스턴스가 감싸는 타입 자신(`this`)으로만 있을 때다. 감싸는 타입(과 그 동반 객체)이 그 타입을 상속하거나, 그
     * 타입이나 모르는 타입의 암시적 수신 객체가 있거나([implicitReceiverMayBe]), [use]가 람다나 익명 함수 안일 수 있으면
     * ([RouteSourceFile.outsideLambdas]) 타입 인자가 다른 인스턴스일 수 있다.
     */
    private fun onlyOwnInstance(file: RouteSourceFile, use: Int, owner: RouteSourceFile, function: RouteFunctionDecl): Boolean {
        if (owner.isLocalFunction(function)) return true
        val target = TypeRef(owner, owner.memberScopeTypes(function.start).firstOrNull() ?: return false)
        if (owner !== file) return false
        val lexical = file.memberScopeTypes(use).map { TypeRef(file, it) }
        val companions = lexical.mapNotNull { ref -> file.companions[ref.type.start]?.let { TypeRef(file, it) } }
        return (lexical + companions + lexical.flatMap { superclassCompanions(it) }).none { inherits(it, target) } &&
            !implicitReceiverMayBe(file, use, target) && file.outsideLambdas(target.type.start, use)
    }

    /**
     * [file]에서 값을 부르는 [call]이 [extensions]의 확장 `invoke`로 풀릴 수 있는지 본다. 그 확장 함수는 [call]의 자리에서 래퍼보다 먼저 보이고
     * ([invokeExtensionRank]가 [InvokeCall.rank]보다 작다), 수신 타입이 값의 타입을 받고([receives]), [call]의 인자를 받아야 한다
     * ([accepts]). 수신 타입을 읽지 못했거나(자기 타입 매개변수, 함수 타입) 무엇인지 모르면(typealias) 받는다고 본다. 라이브러리 타입이나
     * 감싸는 타입의 타입 매개변수를 받는 확장 함수는 프로젝트 타입이나 표준 타입의 값에 적용되지 않는다. 수신 타입의 타입 인자에 쓴
     * 감싸는 타입의 타입 매개변수는 [call]의 자리에서 정해지는 타입으로 읽는다([enclosingTypeArguments]).
     *
     * @param value 부르는 값의 타입이 표준 타입일 때 그 타입이다. 확장 함수 자신의 타입 매개변수 가운데 그 타입 인자가 정하는 것을
     *   [accepts]에 넘긴다([receiverTypeArguments])
     */
    private fun invokeExtensionApplies(
        file: RouteSourceFile,
        call: InvokeCall,
        extensions: List<Pair<RouteSourceFile, RouteFunctionDecl>> = invokeExtensions,
        value: ResolvedType.Standard? = null,
        receives: (ResolvedType) -> Boolean,
    ): Boolean =
        extensions.any { (owner, function) ->
            val rank = invokeExtensionRank(file, call.use, owner, function) ?: return@any false
            if (rank >= call.rank) return@any false
            val name = function.receiverType
            val applies = name == null || enclosingTypeArguments(file, call.use, owner, function).any { bindings ->
                val receiver = resolveTypeName(owner, name, function.start, function.receiverArguments, bindings)
                receiver == ResolvedType.Unknown || receives(receiver)
            }
            applies && accepts(owner, function, call, value?.let { receiverTypeArguments(owner, function, it) }.orEmpty())
        }

    /**
     * [owner]의 멤버 확장 함수 [function]을 [file]의 [use]에서 부를 때 그 함수를 감싸는 타입의 타입 매개변수에 들어가는 타입들이다
     * (이름 → 타입). 그 타입의 인스턴스가 암시적 수신 객체가 되는 길([memberExtensionInScope])마다 하나다: `class Scope<R>`의 멤버
     * 확장 함수는 `fun Scope<String>.use(…)`, `class Sub : Scope<String>()`, `with(scope)`(`scope: Scope<String>`) 안에서 `R`이
     * `String`이다. 어느 한 길에서 받으면 그 확장 함수는 후보다.
     *
     * 타입 인자를 직접 적은 자리만 읽는다. 그 타입의 몸체 안, 직접 상위 타입이 아닌 상속(`class Deep : Sub()`), 타입을 모르는 수신
     * 객체, 타입 매개변수나 프로젝션, 읽지 못한 타입 인자는 정하지 않는다 — 빈 맵 하나를 돌려주고, 그 자리는 타입 매개변수의 상한만
     * 견준다. 정하지 못한 길이 하나라도 있으면 나머지 길도 버린다(정한 타입이 받는 값은 상한도 받는다).
     */
    private fun enclosingTypeArguments(file: RouteSourceFile, use: Int, owner: RouteSourceFile, function: RouteFunctionDecl): List<Map<String, ResolvedType>> {
        val unbound = listOf(emptyMap<String, ResolvedType>())
        if (function.receiverArguments.none { ENCLOSING_PARAMETER.containsMatchIn(it) }) return unbound
        val type = owner.memberScopeTypes(function.start).firstOrNull() ?: return unbound
        val names = owner.typeParameterNames(type).ifEmpty { return unbound }
        val target = TypeRef(owner, type)
        fun bind(site: RouteSourceFile, arguments: List<String>, offset: Int): Map<String, ResolvedType> {
            if (arguments.size != names.size) return emptyMap()
            return names.indices.mapNotNull { index ->
                val argument = resolveTypeArgument(site, arguments[index], offset)
                (names[index] to argument).takeIf { argument is ResolvedType.Standard || argument is ResolvedType.Project || argument is ResolvedType.FunctionType }
            }.toMap()
        }
        // [ref]의 인스턴스가 [target]의 인스턴스일 때의 타입 인자다. [ref]가 [target]이면 [written]이 그 타입에 적은 타입 인자를 푼다.
        fun through(ref: TypeRef, written: (() -> Map<String, ResolvedType>)?): List<Map<String, ResolvedType>> =
            if (ref == target) listOf(written?.invoke().orEmpty())
            else supertypeEntries(ref.file, ref.type).flatMap { entry ->
                val candidates = entry.name?.let { typesNamed(ref.file, it.split('.'), ref.type.start) }.orEmpty()
                when {
                    target in candidates -> listOf(bind(ref.file, ref.file.typeArgumentsAt(entry.arguments, ref.type.start + 1), ref.type.start))
                    candidates.any { inherits(it, target) } -> unbound
                    else -> emptyList()
                }
            }
        val lexical = file.memberScopeTypes(use).map { TypeRef(file, it) }
        val scopeTypes = lexical + lexical.mapNotNull { ref -> file.companions[ref.type.start]?.let { TypeRef(file, it) } } + lexical.flatMap { superclassCompanions(it) }
        val found = scopeTypes.flatMap { through(it, null) } + file.implicitReceivers(use).flatMap { receiver ->
            // 수신 객체의 타입 이름은 [memberExtensionInScope]와 같은 방법으로 읽는다([receiverExpressionType]).
            val declared = receiver.expression?.takeIf { constructedTypeName(it) == null && SIMPLE_NAME.matches(it) }
                ?.let { scopes.nearestType(file, it, receiver.start) as? NearestType.Known }
            val typeName = receiver.typeName ?: receiver.expression?.let { receiverExpressionType(file, it, receiver.start) }
            val refs = typeName?.let { typesNamed(file, it.split('.'), receiver.start) } ?: return unbound
            val written: (() -> Map<String, ResolvedType>)? = when {
                receiver.typeName != null -> { { bind(file, receiver.arguments, receiver.start) } }
                declared != null -> { { bind(file, file.typeArgumentsAt(typeArgumentTexts(declared.type), declared.offset), declared.offset) } }
                else -> null
            }
            refs.flatMap { through(it, written) }
        }
        return if (found.isEmpty() || found.any { it.isEmpty() }) unbound else found
    }

    /**
     * [owner]가 선언한 확장 함수 [function]이 [file]의 [use]에서 이름 없이(연산자 호출로) 보이는 자리의 순위다([InvokeCall]의 상수).
     * 보이지 않으면 null이다.
     *
     * 지역 함수는 선언 뒤 그 블록 안에서, 타입 안에 선언한 멤버 확장 함수는 그 타입의 인스턴스가 암시적 수신 객체인 자리에서
     * ([memberExtensionInScope]) 가장 먼저 보인다. `object`와 동반 객체의 멤버는 이름으로 import할 수도 있다(`import pkg.Ops.invoke`).
     * 최상위 확장 함수는 명시 import, 같은 패키지, `*` import 순이고 `private`이면 선언한 파일 안에서만 보인다.
     */
    private fun invokeExtensionRank(file: RouteSourceFile, use: Int, owner: RouteSourceFile, function: RouteFunctionDecl): Int? {
        if (owner.isLocalFunction(function)) return InvokeCall.SCOPE.takeIf { owner === file && function.start < use && file.inScope(function.start, use) }
        val modifiers = owner.modifiersBefore(function.start)
        val private = PRIVATE_MODIFIER.containsMatchIn(modifiers)
        val type = owner.memberScopeTypes(function.start).firstOrNull()
        if (type != null) {
            val target = TypeRef(owner, type)
            if (memberExtensionInScope(file, use, target, private, PROTECTED_MODIFIER.containsMatchIn(modifiers))) return InvokeCall.SCOPE
            val imported = owner.isObject(type) && (!private || owner === file) && file.imports.any { it.alias == null && it.path == "${target.fqn}.invoke" }
            return InvokeCall.EXPLICIT.takeIf { imported }
        }
        if (private) return InvokeCall.PACKAGE.takeIf { owner === file }
        return when {
            file.imports.any { it.alias == null && it.path == qualify(owner.packageName, "invoke") } -> InvokeCall.EXPLICIT
            owner.packageName == file.packageName -> InvokeCall.PACKAGE
            file.imports.any { it.path == "${owner.packageName}.*" } -> InvokeCall.STAR
            else -> null
        }
    }

    /**
     * 타입 [target]이 선언한 멤버 확장 함수가 [file]의 [use]에서 이름만으로 보이는지 본다 — [target]의 인스턴스가 거기서 암시적 수신
     * 객체여야 한다. 일반 멤버 검사와 같은 범위다:
     *
     * - 인스턴스가 보이는 감싸는 타입([RouteSourceFile.instanceScopeTypes])과 그 상위 타입. `inner`가 아닌 중첩 클래스 안에서는 바깥
     *   클래스의 인스턴스가 없다.
     * - 감싸는 타입들의 동반 객체와, 그 상위 클래스의 동반 객체(인터페이스의 동반 객체는 물려받지 않는다).
     * - 확장 함수의 수신 타입과 `with(x)`·`x.run`·`x.apply`의 수신 객체([RouteSourceFile.implicitReceivers])가 [target]이나 그 하위
     *   타입일 때. 수신 객체의 타입을 모르면 보인다고 본다.
     *
     * [private] 멤버는 [target]의 몸체 안에서만, [protected] 멤버는 [target]과 그 하위 타입의 몸체 안에서만 보인다 — 물려받은 타입이나
     * 수신 객체로는 다른 파일의 `private operator fun`을 부르지 못한다. 동반 객체의 `private` 멤버는 그 동반 객체를 가진 클래스의 몸체
     * 어디서나(중첩 클래스 안 포함) 보인다. 상위 클래스 동반 객체의 `private` 멤버는 보이지 않는다.
     */
    private fun memberExtensionInScope(file: RouteSourceFile, use: Int, target: TypeRef, private: Boolean, protected: Boolean): Boolean {
        val lexical = file.memberScopeTypes(use).map { TypeRef(file, it) }
        val companions = lexical.mapNotNull { ref -> file.companions[ref.type.start]?.let { TypeRef(file, it) } }
        if (private && target !in lexical && target !in companions) return false
        val direct = file.instanceScopeTypes(use).map { TypeRef(file, it) } + companions
        if (target in direct) return true
        if (!private && (direct + lexical.flatMap { superclassCompanions(it) }).any { it == target || inherits(it, target) }) return true
        if (protected && lexical.none { it == target || inherits(it, target) }) return false
        return implicitReceiverMayBe(file, use, target)
    }

    /**
     * [file]의 [use]에서 암시적 수신 객체([RouteSourceFile.implicitReceivers]) 가운데 [target]이나 그 하위 타입일 수 있는 것이 있는지 본다.
     * 수신 객체의 타입을 모르면 그럴 수 있다고 본다.
     */
    private fun implicitReceiverMayBe(file: RouteSourceFile, use: Int, target: TypeRef): Boolean =
        file.implicitReceivers(use).any { receiver ->
            val typeName = receiver.typeName ?: receiver.expression?.let { receiverExpressionType(file, it, receiver.start) }
            val refs = typeName?.let { typesNamed(file, it.split('.'), receiver.start) } ?: return@any true
            refs.any { it == target || inherits(it, target) }
        }

    /** [ref]가 [target]의 하위 타입인지 본다([ref] 자신은 아니다). */
    private fun inherits(ref: TypeRef, target: TypeRef, visited: MutableSet<TypeRef> = HashSet()): Boolean =
        supertypes(ref).any { supertype -> supertype.candidates.any { it == target || visited.add(it) && inherits(it, target, visited) } }

    /** [ref]의 상위 클래스들이 가진 동반 객체다. 인터페이스의 동반 객체는 물려받지 않는다. */
    private fun superclassCompanions(ref: TypeRef, visited: MutableSet<TypeRef> = HashSet()): List<TypeRef> =
        supertypes(ref).flatMap { it.candidates }.filter { !it.file.isInterface(it.type) && visited.add(it) }.flatMap { superclass ->
            listOfNotNull(superclass.file.companions[superclass.type.start]?.let { TypeRef(superclass.file, it) }) + superclassCompanions(superclass, visited)
        }

    /** [ref]의 상위 타입들이다. 이름은 선언 위치에서 푼다. */
    private fun supertypes(ref: TypeRef): List<Supertype> {
        supertypeLookups[ref]?.let { return it }
        val (file, type) = ref
        val entries = supertypeEntries(file, type)
        supertypeLookups[ref] = entries.map { Supertype(emptyList(), mayBeClass = true) }
        return entries.map { entry ->
            Supertype(entry.name?.let { typesNamed(file, it.split('.'), type.start) }.orEmpty(), entry.mayBeClass)
        }.also { supertypeLookups[ref] = it }
    }

    /**
     * [file]의 [offset]에서 쓴 타입 이름 [segments]의 선언들이다. 첫 이름은 감싸는 타입(안쪽부터)의 중첩 타입과 물려받은 중첩 타입, 명시
     * import, 같은 패키지, `*` import 순으로 푼다.
     *
     * @return 빈 목록이면 색인에 없고, 둘 이상이면 어느 선언인지 모른다. 가까운 선언이 있는데 색인이 모르면 null이다
     */
    private fun typesNamed(file: RouteSourceFile, segments: List<String>, offset: Int): List<TypeRef>? {
        val heads = headTypes(file, segments.first(), offset) ?: return null
        val rest = segments.drop(1)
        if (rest.isEmpty()) return heads
        if (heads.isEmpty()) return typesAt(file, segments.joinToString("."))
        return heads.flatMap { typesAt(it.file, (listOf(it.fqn) + rest).joinToString(".")) }.distinct()
    }

    private fun headTypes(file: RouteSourceFile, name: String, offset: Int): List<TypeRef>? {
        if (file.types.any { it.name == name && it !in file.addressableTypes }) return null
        for (type in file.memberScopeTypes(offset)) {
            val ref = TypeRef(file, type)
            nestedTypes(ref, name).ifEmpty { file.companions[type.start]?.let { nestedTypes(TypeRef(file, it), name) }.orEmpty() }
                .ifEmpty { inheritedTypes(ref, name, file, mutableSetOf()) ?: return null }.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val imported = explicitImports(file, name)
        if (imported.isNotEmpty()) return imported.flatMap { typesAt(file, it) }.distinct().ifEmpty { null }
        typesAt(file, qualify(file.packageName, name)).takeIf { it.isNotEmpty() }?.let { return it }
        if (!file.isJava && (kotlinPackages[file.packageName].orEmpty() + file).any { name in it.typeAliases }) return null
        return starImports(file).flatMap { typesAt(file, "$it.$name") }.distinct()
    }

    /** [ref]가 직접 품은 [name] 타입이다. */
    private fun nestedTypes(ref: TypeRef, name: String): List<TypeRef> =
        ref.file.types.filter { it.name == name && it !== ref.type && ref.file.enclosingTypes(it.start).lastOrNull() === ref.type }.map { TypeRef(ref.file, it) }

    /**
     * 상위 타입이 준 중첩 타입 [name]이다. Kotlin은 상위 클래스의 중첩 타입만 물려받는다. [use]에서 보이지 않을 수 있는 선언을 만나면
     * null이다.
     */
    private fun inheritedTypes(ref: TypeRef, name: String, use: RouteSourceFile, visited: MutableSet<TypeRef>): List<TypeRef>? =
        supertypes(ref).flatMap { it.candidates }.filter { (use.isJava || !it.file.isInterface(it.type)) && visited.add(it) }.flatMap { owner ->
            val nested = nestedTypes(owner, name)
            if (nested.any { owner.file.isPrivate(it.type) || owner.file.isPackagePrivate(it.type) && owner.file.packageName != use.packageName }) return null
            nested.ifEmpty { inheritedTypes(owner, name, use, visited) ?: return null }
        }.distinct()

    /** 타입 FQN의 선언들이다. 같은 파일의 선언이 먼저다 — 같은 이름의 다른 선언(build flavor)과 함께 컴파일되지 않는다. */
    private fun typesAt(file: RouteSourceFile, fqn: String): List<TypeRef> =
        ownTypeRefs.getOrPut(file) { file.addressableTypes.map { TypeRef(file, it) }.groupBy { it.fqn } }[fqn] ?: typeRefs[fqn].orEmpty()

    /** [container](타입 FQN이나 패키지)에서 [name]을 찾는다. */
    private fun memberAt(file: RouteSourceFile, container: String, name: String): ConstantLookup =
        typesAt(file, container).takeIf { it.isNotEmpty() }?.let { memberOf(file, it, name) } ?: topLevel(file, container, name)

    /** [owners] 중 하나인 타입의 멤버 [name]이다. 선언이 여럿이면(build flavor) 값을 정하지 못한다. */
    private fun memberOf(file: RouteSourceFile, owners: List<TypeRef>, name: String): ConstantLookup {
        val answers = owners.map { declaredMember(it.file, it.type, name) }
        val answer = answers.singleOrNull() ?: return if (answers.all { it == ConstantLookup.Absent }) ConstantLookup.Absent else ConstantLookup.Blocked
        val hidden = answer is ConstantLookup.Found && answer.file !== file && (answer.constant.isPrivate || answer.file.isPrivate(answer.constant.owners.last()))
        return if (hidden) ConstantLookup.Blocked else answer
    }

    /** [packageName] 패키지의 Kotlin 최상위 선언 [name]이다. [file]의 선언이 먼저이고, 다른 파일의 `private` 선언은 보이지 않는다. */
    private fun topLevel(file: RouteSourceFile, packageName: String, name: String): ConstantLookup {
        fun declaredBy(owner: RouteSourceFile): List<ConstantLookup.Found> {
            val constants = owner.constants[name].orEmpty().filter { it.owners.isEmpty() }.map { ConstantLookup.Found(owner, it) }
            return constants + owner.computedTopLevel.filter { it.name == name }.map { ConstantLookup.Found(owner, it) }
        }
        val own = if (!file.isJava && file.packageName == packageName) declaredBy(file) else emptyList()
        val candidates = own.ifEmpty { kotlinPackages[packageName].orEmpty().filter { it !== file }.flatMap(::declaredBy).filterNot { it.constant.isPrivate } }
        val (owner, constant) = candidates.singleOrNull() ?: return if (candidates.isEmpty()) ConstantLookup.Absent else ConstantLookup.Blocked
        if (constant !in owner.computedTopLevel) return ConstantLookup.Found(owner, constant)
        return properties(owner, name).singleOrNull { it.containers.isEmpty() }?.let { ConstantLookup.Declared(owner, it) } ?: ConstantLookup.Blocked
    }

    private fun declaredIn(lookup: ConstantLookup): RouteSourceFile? = when (lookup) {
        is ConstantLookup.Found -> lookup.file
        is ConstantLookup.Declared -> lookup.file
        else -> null
    }

    /** 한정자의 이름들이다. Java의 `INSTANCE`는 Kotlin object 자신이다. */
    private fun qualifierSegments(qualifier: String): List<String> = qualifier.split('.').map(String::trim).filter { it != "INSTANCE" }

    /** [name]으로 보이는 명시 import의 경로들이다. */
    private fun explicitImports(file: RouteSourceFile, name: String): List<String> =
        file.imports.filter { !it.path.endsWith("*") && (it.alias ?: it.path.substringAfterLast('.')) == name }.map { it.path }.distinct()

    /** `*` import가 여는 패키지·타입 경로들이다. */
    private fun starImports(file: RouteSourceFile): List<String> =
        file.imports.filter { it.path.endsWith(".*") }.map { it.path.removeSuffix(".*") }.distinct()

    private fun qualify(packageName: String, name: String): String = if (packageName.isEmpty()) name else "$packageName.$name"

    /** [name]으로 보이는 최상위 속성을 찾는다. 명시 import가 같은 패키지의 선언보다 먼저다. */
    fun findTopLevelProperty(file: RouteSourceFile, name: String): Pair<RouteSourceFile, SourceProperty>? {
        if (file.isJava) return null
        val packages = explicitImports(file, name).map { it.substringBeforeLast('.', "") }.ifEmpty { listOf(file.packageName) }
        return packages.flatMap { kotlinPackages[it].orEmpty() }.flatMap { owner ->
            properties(owner, name).filter { it.containers.isEmpty() }.map { owner to it }
        }.singleOrNull()
    }

    /** [offset]에서 쓴 타입 [qualifier](또는 그 동반 객체)의 멤버 속성을 찾는다. */
    fun findMemberProperty(file: RouteSourceFile, qualifier: String, name: String, offset: Int): Pair<RouteSourceFile, SourceProperty>? {
        val segments = qualifierSegments(qualifier).ifEmpty { return null }
        if (file.isShadowed(segments.first(), offset)) return null
        val (owner, type) = typesNamed(file, segments, offset)?.singleOrNull() ?: return null
        val owners = listOfNotNull(type, owner.companions[type.start])
        return properties(owner, name).filter { property -> owners.any { it === property.containers.lastOrNull() } }.singleOrNull()?.let { owner to it }
    }

    /** `@Provides`(Dagger·Hilt)이고 `Retrofit`을 돌려주는 함수들이다. */
    val retrofitProviders: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy { providers(RETROFIT_TYPE) }

    /** `@Provides`(Dagger·Hilt)이고 `OkHttpClient`를 돌려주는 함수들이다. 인터셉터 결합에서 client를 찾는 데 쓴다. */
    val okHttpClientProviders: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy { providers(OKHTTP_CLIENT_TYPE) }

    /** [type]을 돌려주는 `@Provides` 함수들이다. */
    private fun providers(type: ProvidedType): List<Pair<RouteSourceFile, RouteFunctionDecl>> = files.flatMap { file ->
        file.functions.filter { function -> PROVIDES.containsMatchIn(functionAnnotations(file, function)) && returns(file, function, type) }
            .map { file to it }
    }

    /** 함수가 [type]을 돌려준다고 선언했거나(Kotlin `: T`, Java `T name(`) 반환 타입을 생략한 식 몸체가 그 타입의 빌더인지 본다. */
    private fun returns(file: RouteSourceFile, function: RouteFunctionDecl, type: ProvidedType): Boolean {
        val open = parameterListOpen(file, function) ?: return false
        if (file.isJava) return type.javaReturn.containsMatchIn(file.masked.substring(function.start, open))
        val close = balancedEnd(file, open).takeIf { it > open } ?: return false
        val header = file.masked.substring(close + 1, function.bodyStart.coerceAtLeast(close + 1))
        if (type.kotlinReturn.matches(header)) return true
        return file.masked.getOrNull(function.bodyStart) == '=' && header.isBlank() &&
            type.builder.containsMatchIn(file.masked.substring(function.bodyStart, function.end.coerceAtMost(file.masked.length)))
    }

    /** 선언 앞 어노테이션에서 DI 한정자(`@Named("x")`, 프로젝트 `@Qualifier` 어노테이션)를 모은다. */
    fun qualifiers(annotations: String): Set<String> = ANNOTATION.findAll(annotations).mapNotNull { match ->
        val simple = match.groupValues[1].substringAfterLast('.')
        val arguments = match.groupValues[2].trim().removeSurrounding("(", ")").trim()
        when {
            simple == "Named" -> "Named:" + (scriptString(arguments.substringAfter('=', arguments).trim()) ?: arguments)
            simple in qualifierAnnotations -> simple + arguments.replace(WHITESPACE, "").let { if (it.isEmpty()) "" else "($it)" }
            else -> null
        }
    }.toSet()

    /** Kotlin 속성·Java 필드를 모은다. 함수·람다 안의 지역 선언과 생성자 매개변수는 뺀다. */
    private fun collectProperties(file: RouteSourceFile): List<SourceProperty> =
        if (file.isJava) collectJavaFields(file) else collectKotlinProperties(file)

    private fun collectKotlinProperties(file: RouteSourceFile): List<SourceProperty> =
        atContainerLevel(file, KOTLIN_PROPERTY.findAll(file.masked).toList()) { it.range.first }.map { match ->
            val start = match.range.first
            val name = match.groupValues[3]
            var index = skipSpaces(file.masked, match.range.last + 1)
            var typeName: String? = null
            if (file.masked.getOrNull(index) == ':') {
                val typeEnd = kotlinTypeEnd(file.masked, index + 1)
                typeName = file.masked.substring(index + 1, typeEnd).trim().substringBefore('<').removeSuffix("?").substringAfterLast('.').trim()
                index = skipSpaces(file.masked, typeEnd)
            }
            val base = SourceProperty(name, start, file.enclosingTypes(start), mutable = match.groupValues[2] == "var", typeName = typeName,
                annotations = leadingAnnotations(file, start))
            val initialized = file.masked.startsWith("=", index) && !file.masked.startsWith("==", index)
            val initializerEnd = if (initialized) file.statementEnd(index + 1) else index
            val getter = file.customGetter(initializerEnd)
            when {
                // 직접 쓴 getter가 있으면 읽는 값은 초기식이 아니다.
                getter != null -> base.copy(getterBody = getterBody(file, getter))
                initialized -> base.copy(initializer = (index + 1) until initializerEnd)
                file.masked.startsWith("by", index) -> base.copy(lazyBody = lazyBody(file, index + 2))
                else -> base
            }
        }

    private fun collectJavaFields(file: RouteSourceFile): List<SourceProperty> =
        atContainerLevel(file, JAVA_FIELD.findAll(file.masked).filter { it.groupValues[3] !in JAVA_NON_TYPES }.toList()) { it.groups[4]!!.range.first }.map { match ->
            val start = match.groups[4]!!.range.first
            val modifiers = match.groupValues[2]
            val initializerStart = match.range.last + 1
            SourceProperty(
                name = match.groupValues[4], start = start, containers = file.enclosingTypes(start),
                mutable = !Regex("\\bfinal\\b").containsMatchIn(modifiers),
                typeName = match.groupValues[3].substringBefore('<').substringAfterLast('.'),
                annotations = leadingAnnotations(file, match.range.first) + " " + file.code.substring(match.groups[1]!!.range),
                initializer = if (match.groupValues[5] == ";") null else initializerStart until file.statementEnd(initializerStart),
            )
        }

    /** 감싸는 타입 몸체(또는 파일) 바로 아래에 있는 선언만 남긴다 — 함수·람다·생성자 괄호 안의 선언은 뺀다. */
    private fun atContainerLevel(file: RouteSourceFile, matches: List<MatchResult>, start: (MatchResult) -> Int): List<MatchResult> {
        val depths = file.nestingDepths(matches.map(start) + file.types.map { it.bodyStart + 1 })
        return matches.filter { match ->
            val offset = start(match)
            file.enclosingFunction(offset) == null && depths[offset] == (file.enclosingTypes(offset).lastOrNull()?.let { depths[it.bodyStart + 1] } ?: 0)
        }
    }

    /** `by lazy { … }`의 람다 본문 범위다. lazy가 아니면(다른 위임) null이다. */
    private fun lazyBody(file: RouteSourceFile, from: Int): IntRange? {
        val rest = file.masked.substring(from, (from + 200).coerceAtMost(file.masked.length))
        val match = LAZY_OPEN.find(rest) ?: return null
        val open = from + match.range.last
        val close = file.braceEnd(open).takeIf { it > open } ?: return null
        return (open + 1) until close
    }

    /** 다음 줄의 `get() = 식` 몸체 범위다. 블록 getter는 `get() { … }` 안쪽 범위다. */
    private fun getterBody(file: RouteSourceFile, from: Int): IntRange? {
        val match = GETTER.find(file.masked.substring(from, (from + 200).coerceAtMost(file.masked.length))) ?: return null
        val after = from + match.range.last + 1
        return if (match.value.trimEnd().endsWith("=")) after until file.statementEnd(after)
        else file.braceEnd(after - 1).takeIf { it > after }?.let { after until it }
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val SIMPLE_NAME = Regex("[A-Za-z_]\\w*")

        /** 앱이 쓰는 이름의 속성을 내놓지 않는 HTTP 라이브러리 수신 타입이다([RouteSourceFile]의 라이브러리 체인과 같은 목록). */
        private val LIBRARY_RECEIVERS = setOf(
            "Retrofit", "OkHttpClient", "Request", "HttpUrl", "WebClient", "RestClient", "RestTemplate", "RestTemplateBuilder",
        )

        /** 대문자로 시작하는 멤버 속성이 없는 Kotlin 기본 타입이다. */
        private val BUILTIN_RECEIVERS = setOf(
            "String", "StringBuilder", "CharSequence", "Int", "Long", "Short", "Byte", "Boolean", "Char", "Double", "Float", "Unit", "Any",
            "List", "MutableList", "Set", "MutableSet", "Map", "MutableMap", "Collection", "Iterable", "Sequence", "Array", "Pair",
        )
        private val QUALIFIER_DECLARATION = Regex("\\bannotation\\s+class\\s+([A-Za-z_]\\w*)|@interface\\s+([A-Za-z_]\\w*)")
        private val QUALIFIER_MARKER = Regex("@(?:javax\\.inject\\.|jakarta\\.inject\\.)?Qualifier\\b")
        private val PROVIDES = Regex("@(?:dagger\\.)?Provides\\b")
        private val RETROFIT_TYPE = ProvidedType(
            kotlinReturn = Regex("^\\s*:\\s*(?:retrofit2\\s*\\.\\s*)?Retrofit\\s*$"),
            javaReturn = Regex("(?:^|[\\s>])(?:retrofit2\\.)?Retrofit\\s+[A-Za-z_]\\w*\\s*$"),
            builder = Regex("\\bRetrofit\\s*\\.\\s*Builder\\s*\\("),
        )
        private val OKHTTP_CLIENT_TYPE = ProvidedType(
            kotlinReturn = Regex("^\\s*:\\s*(?:okhttp3\\s*\\.\\s*)?OkHttpClient\\s*$"),
            javaReturn = Regex("(?:^|[\\s>])(?:okhttp3\\.)?OkHttpClient\\s+[A-Za-z_]\\w*\\s*$"),
            builder = Regex("\\bOkHttpClient\\s*\\.\\s*Builder\\s*\\("),
        )
        private val ANNOTATION = Regex(
            "@(?:(?:param|field|get|set|setparam|property|receiver|delegate)\\s*:\\s*)?([A-Za-z_][\\w.]*)(\\s*\\((?:[^()]|\\([^()]*\\))*\\))?",
        )
        private val CONST = Regex("const\\b")

        /** 확장 속성(`val Type.name`)의 수신 타입은 이름으로 읽지 않는다. */
        private val KOTLIN_PROPERTY = Regex("\\b(lateinit\\s+)?(val|var)\\s+([A-Za-z_]\\w*)\\b(?!\\s*(?:[.<]|\\?\\.))")
        private val JAVA_FIELD = Regex(
            "(?m)(?:^|(?<=[;{}]))[ \\t]*((?:@[A-Za-z_][\\w.]*(?:\\s*\\([^()]*\\))?\\s+)*)((?:(?:public|protected|private|static|final|volatile|transient)\\s+)*)" +
                "([A-Za-z_][\\w.]*(?:<[^;=(){}]*>)?(?:\\[\\])*)\\s+([A-Za-z_]\\w*)\\s*(=(?!=)|;)",
        )

        /**
         * Java의 인자 없는 메서드 선언 머리다: (수식어와 어노테이션)(반환 타입) (이름)`()` 뒤에 몸체, `;`, `throws` 절이 온다. `throws`
         * 뒤는 읽지 않는다 — 예외 타입에는 어노테이션(`throws @Maybe IOException`)과 타입 인자가 올 수 있고, 거기서 선언을 놓치면 수신 객체의
         * getter 대신 바깥 상수를 확정한다. 호출식 `site.getRoot()`는 이름 앞에 타입이 없어 맞지 않는다.
         */
        private val JAVA_GETTER = Regex(
            "(?<![\\w.])((?:(?:public|protected|private|static|final|abstract|default|synchronized|native|strictfp)\\s+|@[A-Za-z_][\\w.]*(?:\\s*\\([^()]*\\))?\\s+)*)" +
                "([A-Za-z_][\\w.]*(?:<[^;{}()=]*>)?(?:\\s*\\[\\s*])*)\\s+([A-Za-z_]\\w*)\\s*\\(\\s*\\)(?=\\s*(?:[{;]|throws\\b))",
        )
        private val JAVA_GETTER_HIDDEN = Regex("\\b(?:private|static)\\b")

        /** Kotlin이 속성 `isName`으로 부르는 Java getter 이름이다. `is` 다음 글자가 소문자면(`issue`) 아니다. */
        private val IS_GETTER = Regex("is[^a-z].*")
        /** Java 타입 몸체에서 수신자 없이 쓴 `invoke(`다. `fn.invoke()` 같은 다른 객체의 호출은 아니다. */
        private val JAVA_INVOKE = Regex("(?<![.\\w])invoke\\s*\\(")

        /** `invoke`를 연산자로 만드는 수식어다. 연산자를 재정의한 함수는 `operator` 없이도 연산자다. */
        private val OPERATOR = Regex("\\b(?:operator|override)\\b")

        /** 타입 인자 맨 앞의 변성 표기다(`in () -> Int`, `out (Int)`). */
        private val VARIANCE = Regex("^\\s*(in|out)(?:\\s+|(?=\\())")
        private val PRIVATE_MODIFIER = Regex("\\bprivate\\b")

        private val PROTECTED_MODIFIER = Regex("\\bprotected\\b")
        private val VARARG = Regex("\\bvararg\\b")

        /** 수식어를 뗀 `invoke` 매개변수의 이름과, 타입 표기부터 끝까지다. */
        private val INVOKE_PARAMETER = Regex("\\b([A-Za-z_]\\w*)\\s*:\\s*(.+)$", RegexOption.DOT_MATCHES_ALL)

        /** 접미사 없는 정수 리터럴이 기대 타입을 따라 될 수 있는 타입이다. */
        private val INTEGER_TYPES = setOf("Int", "Long", "Short", "Byte")

        /** 표준 타입을 선언한 패키지다. 한정 이름과 명시 import의 경로를 이 패키지들에서만 표준 타입으로 읽는다. */
        private val STANDARD_PACKAGES = setOf("kotlin", "kotlin.collections", "kotlin.sequences", "kotlin.io", "java.lang", "java.util", "java.io")

        private val ARRAY_TYPES = setOf("Array", "IntArray", "LongArray", "ByteArray", "BooleanArray", "CharArray", "DoubleArray", "FloatArray", "ShortArray")

        /**
         * Kotlin 표준 타입의 단순 이름 → 그 타입의 상위 타입 전부다(`Any` 제외). 여기 있는 타입은 멤버 `invoke`가 없어, 그 값은 확장
         * `invoke`가 있을 때만 함수처럼 부를 수 있다. 확장 함수의 수신 타입이 값의 타입이나 이 상위 타입일 때만 그 값에 적용된다 —
         * `operator fun List<String>.invoke`는 `MutableList` 값을 받고 `operator fun Number.invoke`는 `String` 값을 받지 않는다. JVM에서
         * `String`·수·`Pair` 등은 `java.io.Serializable`이기도 하고, 배열(`Array`, `IntArray` 등)은 `Serializable`이자 `Cloneable`이다.
         * 타입 인자는 [typeArgumentsMayMatch]가 따로 견준다.
         */
        private val STANDARD_SUPERTYPES: Map<String, Set<String>> = run {
            val number = setOf("Number", "Comparable", "Serializable")
            val collection = setOf("Collection", "Iterable")
            val mutableCollection = collection + setOf("MutableCollection", "MutableIterable")
            val direct = mapOf(
                "String" to setOf("CharSequence", "Comparable", "Serializable"),
                "Char" to setOf("Comparable", "Serializable"), "Boolean" to setOf("Comparable", "Serializable"),
                "Int" to number, "Long" to number, "Short" to number, "Byte" to number, "Double" to number, "Float" to number,
                "UInt" to setOf("Comparable"), "ULong" to setOf("Comparable"), "Number" to setOf("Serializable"),
                "List" to collection, "Set" to collection, "Collection" to setOf("Iterable"),
                "MutableList" to mutableCollection + "List", "MutableSet" to mutableCollection + "Set",
                "MutableCollection" to collection + "MutableIterable", "MutableIterable" to setOf("Iterable"), "MutableMap" to setOf("Map"),
                "Pair" to setOf("Serializable"), "Triple" to setOf("Serializable"),
            )
            val leaves = setOf("Any", "Unit", "CharSequence", "Comparable", "Serializable", "Cloneable", "Iterable", "Sequence", "Map")
            direct + ARRAY_TYPES.associateWith { setOf("Serializable", "Cloneable") } + leaves.associateWith { emptySet() }
        }

        /** 타입 매개변수가 불변인 표준 타입과 그 자리다. 그 자리의 타입 인자는 같은 타입만 받는다(`Map<K, out V>`는 키만 불변이다). */
        private val INVARIANT_ARGUMENTS = mapOf(
            "MutableList" to setOf(0), "MutableSet" to setOf(0), "MutableCollection" to setOf(0), "Array" to setOf(0),
            "Map" to setOf(0), "MutableMap" to setOf(0, 1),
        )

        /** 상속할 수 없는 표준 타입이다. 프로젝트 타입의 값은 이 타입일 수 없다. */
        private val FINAL_TYPES = ARRAY_TYPES + setOf(
            "String", "Char", "Boolean", "Int", "Long", "Short", "Byte", "Double", "Float", "UInt", "ULong", "Unit", "Pair", "Triple",
        )

        private val KOTLIN_DECLARATOR = Regex("\\b(?:val|var)\\s+([A-Za-z_]\\w*)")
        /** 타입 몸체의 필드 이름이다. 한 선언의 둘째 이름(`String A = "a", B = "b"`)도 읽는다. */
        private val JAVA_DECLARATOR = Regex("(?:[\\w>\\]]\\s+|,\\s*)([A-Za-z_]\\w*)\\s*(?=[=;,\\[])")
        private val JAVA_COMPONENT = Regex("[\\w>\\].]\\s+([A-Za-z_]\\w*)\\s*(?=[,)])")
        private val JAVA_NON_TYPES = setOf("return", "new", "throw", "else", "case", "package", "import", "goto")
        private val LAZY_OPEN = Regex("^\\s*lazy\\s*(?:\\([^()]*\\))?\\s*\\{")
        private val GETTER = Regex("^\\s*get\\s*\\(\\s*\\)\\s*(?::\\s*[\\w.<>?]+\\s*)?(=|\\{)")
    }
}

/**
 * 값을 함수처럼 부르는 호출 하나다(`value(…)`). 그 호출이 값의 `invoke`로 풀리는지, 같은 이름의 함수(래퍼)로 풀리는지 견주는 데 쓴다
 * ([SourceDeclarations.mayBeInvocable]).
 *
 * @property use 호출 위치다
 * @property rank 같은 이름의 함수가 [use]에서 보이는 자리의 순위다. Kotlin은 가까운 자리부터 후보를 찾고 같은 자리에서는 함수가 값의
 *   `invoke`를 이기므로, 확장 `invoke`는 이보다 작은 순위에서 보일 때만 이 호출을 가져간다. 값의 멤버 `invoke`는 값이 보이는 자리의
 *   후보라 순위와 상관없이 이긴다
 * @property arguments 호출 인자다. 읽지 못했으면(끝 람다, 펼친 인자, Java) null이고 어느 `invoke`든 받는다고 본다
 */
internal class InvokeCall(val use: Int, val rank: Int, val arguments: List<InvokeArgument>?) {
    companion object {
        /** 지역 선언, 그리고 암시적 수신 객체(감싸는 타입, 동반 객체, 확장 함수와 `with`의 수신 객체)의 멤버가 보이는 자리다. */
        const val SCOPE = 0

        /** 이름을 적은 import다. */
        const val EXPLICIT = 1

        /** 같은 패키지다. */
        const val PACKAGE = 2

        /** `*` import다. */
        const val STAR = 3
    }
}

/**
 * 호출 인자 하나다.
 *
 * @property name 이름 붙인 인자의 이름이다. 위치 인자면 null이다
 * @property literalType 인자가 리터럴 하나일 때 그 타입이다([kotlinLiteralTypeName]). 아니면 null이다
 */
internal class InvokeArgument(val name: String?, val literalType: String?)

/**
 * DI provider가 돌려주는 타입의 어휘 표지다.
 *
 * @property kotlinReturn Kotlin 반환 타입 표기(`: T`)다
 * @property javaReturn Java 메서드 머리의 반환 타입(`T name`)이다
 * @property builder 반환 타입을 생략한 식 몸체가 이 타입을 만든다고 볼 빌더 호출이다
 */
internal class ProvidedType(val kotlinReturn: Regex, val javaReturn: Regex, val builder: Regex)

/**
 * Kotlin 속성 또는 Java 필드 선언이다.
 *
 * @property start 선언 키워드(`val`·`var`) 또는 필드 이름 위치다
 * @property containers 감싸는 타입 사슬(바깥 → 안쪽)이다
 * @property mutable `var`·`lateinit var`·final 아닌 Java 필드면 참이다 — 다른 대입도 값의 원천이다
 * @property typeName 선언한 단순 타입 이름이다. 생략하면 null이다
 * @property annotations 선언 앞 어노테이션 원문이다(DI `@Inject`·한정자 판정용)
 * @property initializer `=` 뒤 초기식 범위다
 * @property lazyBody `by lazy { … }` 본문 범위다
 * @property getterBody `get() = …` 식 또는 블록 getter 본문 범위다
 */
internal data class SourceProperty(
    val name: String,
    val start: Int,
    val containers: List<RouteTypeDecl>,
    val mutable: Boolean,
    val typeName: String?,
    val annotations: String,
    val initializer: IntRange? = null,
    val lazyBody: IntRange? = null,
    val getterBody: IntRange? = null,
) {
    /** 선언을 감싸는 타입 사슬의 FQN이다(최상위면 패키지). */
    fun ownerFqn(file: RouteSourceFile): String =
        (listOf(file.packageName).filter { it.isNotEmpty() } + containers.map { it.name }).joinToString(".")

    /** 선언 범위의 끝이다 — 초기식·lazy·getter 중 있는 것의 끝, 없으면 선언 위치다. */
    val end: Int get() = listOfNotNull(initializer?.last, lazyBody?.last, getterBody?.last).maxOrNull()?.plus(1) ?: start
}

/**
 * 선언 [start] 앞의 어노테이션 원문이다 — 같은 줄의 앞부분과, 그 위로 이어지는 `@`로 시작하는 줄들이다. 문자열 인자
 * (`@Named("api")`)를 읽어야 하므로 주석만 지운 뷰에서 자른다.
 */
internal fun leadingAnnotations(file: RouteSourceFile, start: Int): String {
    var lineStart = file.code.lastIndexOf('\n', (start - 1).coerceAtLeast(0)) + 1
    if (start == 0) lineStart = 0
    val parts = mutableListOf(file.code.substring(lineStart, start))
    while (lineStart > 0) {
        val previousStart = file.code.lastIndexOf('\n', lineStart - 2) + 1
        val line = file.code.substring(previousStart, lineStart - 1).trim()
        if (line.isNotEmpty() && !line.startsWith("@")) break
        parts += line
        lineStart = previousStart
    }
    return parts.reversed().joinToString(" ")
}

/**
 * 함수 선언의 어노테이션 원문이다. Kotlin은 `fun` 앞, Java 메서드 정규식은 같은 줄의 어노테이션까지 선언 시작에 포함하므로
 * 선언 시작부터 매개변수 목록 앞까지도 더한다.
 */
internal fun functionAnnotations(file: RouteSourceFile, function: RouteFunctionDecl): String =
    leadingAnnotations(file, function.start) + " " + file.code.substring(function.start, parameterListOpen(file, function) ?: function.start)

/**
 * 함수 매개변수 목록 `(` 위치다. Java는 이름 바로 뒤다. Kotlin은 `fun` 뒤에서 수신 타입의 괄호를 건너뛴 첫 `(`이고
 * ([RouteSourceFile.functionParameterListOpen]), `fun`으로 시작하지 않는 멤버 범위는 첫 `(`다.
 */
internal fun parameterListOpen(file: RouteSourceFile, function: RouteFunctionDecl): Int? = when {
    file.isJava -> Regex("\\b${Regex.escape(function.name)}\\s*\\(").find(file.masked, function.start)?.range?.last
    file.masked.startsWith("fun", function.start) -> file.functionParameterListOpen(function.start + 3)
    else -> file.masked.indexOf('(', function.start).takeIf { it >= 0 }
}

/** 공백·줄바꿈을 건너뛴 위치다. */
internal fun skipSpaces(text: String, from: Int): Int {
    var index = from
    while (index < text.length && text[index].isWhitespace()) index++
    return index
}

/** Kotlin 타입 표기의 끝이다 — 괄호 깊이 0에서 `=`·`by`·줄바꿈·`;`·`{`를 만나면 끝난다. */
private fun kotlinTypeEnd(text: String, from: Int): Int {
    var depth = 0
    var index = from
    while (index < text.length) {
        val character = text[index]
        when {
            character == '<' || character == '(' -> depth++
            character == '>' && text.getOrNull(index - 1) != '-' || character == ')' -> depth--
            depth <= 0 && (character == '=' || character == '\n' || character == ';' || character == '{') -> return index
            depth <= 0 && text.startsWith("by", index) && text.getOrNull(index - 1)?.isWhitespace() == true &&
                text.getOrNull(index + 2)?.isWhitespace() == true -> return index
        }
        index++
    }
    return index
}
