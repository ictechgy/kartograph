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
     * [file]의 [declared]에서 쓴 타입 이름 [typeName]의 값을 [use]에서 함수처럼 부를 수 있는지(`value(…)`) 본다. 부를 수 없다고 증명한
     * 때만 거짓이다 — 타입과 그 상위 타입 어디에도 `invoke` 선언이 없고([declaresInvoke]), [use]에서 보이면서 그 타입들을 수신 타입으로
     * 받는 확장 `invoke`도 없을 때다([invokeExtensionApplies]). 색인에 없는 타입은 `invoke`가 없는 Kotlin 기본 타입([VALUE_TYPES])만
     * 그렇게 본다. 라이브러리 타입, typealias, 색인에 없는 상위 타입을 가진 타입은 부를 수 있다고 본다.
     */
    fun mayBeInvocable(file: RouteSourceFile, typeName: String, declared: Int, use: Int): Boolean {
        val owners = typesNamed(file, typeName.split('.'), declared) ?: return true
        if (owners.isEmpty()) {
            return typeName.removePrefix("kotlin.") !in VALUE_TYPES || invokeExtensionApplies(file, use, setOf(typeName.substringAfterLast('.')))
        }
        val visited = LinkedHashSet<TypeRef>()
        fun declares(ref: TypeRef): Boolean {
            if (!visited.add(ref)) return false
            return declaresInvoke(ref) || supertypes(ref).any { supertype -> supertype.candidates.isEmpty() || supertype.candidates.any(::declares) }
        }
        // 여기까지 거짓이면 [visited]가 타입과 상위 타입 전부다. 확장 함수는 그 어느 이름으로도 받을 수 있다.
        return owners.any(::declares) || invokeExtensionApplies(file, use, visited.mapTo(HashSet()) { it.type.name })
    }

    /**
     * [ref] 타입이 멤버 `invoke`를 직접 선언하는지 본다. Kotlin은 몸체 바로 아래의 `operator fun invoke(…)`(또는 그것을 재정의한
     * `override fun invoke(…)`)만 센다. 메서드 몸체의 `fn.invoke()` 호출, 지역 함수, 다른 수신 타입의 멤버 확장 함수는 이 타입의 `invoke`가
     * 아니다. Java는 이름이 `invoke`인 메서드면 Kotlin에서 연산자로 부를 수 있으므로, 수신자 없이 쓴 `invoke(`가 있으면 선언했다고 본다.
     */
    private fun declaresInvoke(ref: TypeRef): Boolean {
        val (file, type) = ref
        if (type.bodyStart < 0) return false
        if (file.isJava) return JAVA_INVOKE.containsMatchIn(file.masked.substring(type.bodyStart, type.bodyEnd.coerceAtLeast(type.bodyStart)))
        return file.functions.any { function ->
            function.name == "invoke" && !function.isExtension && !file.isLocalFunction(function) &&
                file.memberScopeTypes(function.start).firstOrNull() === type && OPERATOR.containsMatchIn(file.modifiersBefore(function.start))
        }
    }

    /** 프로젝트의 Kotlin 소스가 선언한 확장 함수 `operator fun Receiver.invoke(…)`들이다(선언한 파일과 함께). */
    private val invokeExtensions: List<Pair<RouteSourceFile, RouteFunctionDecl>> by lazy {
        files.filterNot { it.isJava }.flatMap { file ->
            file.functions.filter { it.name == "invoke" && it.isExtension && OPERATOR.containsMatchIn(file.modifiersBefore(it.start)) }.map { file to it }
        }
    }

    /**
     * [file]의 [use]에서 보이는 확장 `invoke` 중 [typeNames](값의 타입과 그 상위 타입의 단순 이름) 가운데 하나를 수신 타입으로 받는 것이
     * 있는지 본다. 수신 타입을 읽지 못했거나(타입 매개변수, 함수 타입) 어느 값이든 받는 타입([OPEN_RECEIVERS])이면 받는다고 본다.
     * 다른 파일의 `private` 확장 함수나 import하지 않은 다른 패키지의 확장 함수는 보이지 않고, 수신 타입이 다른 확장 함수는 이 값에 적용되지
     * 않는다.
     */
    private fun invokeExtensionApplies(file: RouteSourceFile, use: Int, typeNames: Set<String>): Boolean = invokeExtensions.any { (owner, function) ->
        val receiver = function.receiverType?.substringAfterLast('.')
        (receiver == null || receiver in typeNames || receiver in OPEN_RECEIVERS) && invokeExtensionVisible(file, use, owner, function)
    }

    /**
     * [owner]가 선언한 확장 함수 [function]이 [file]의 [use]에서 이름 없이(연산자 호출로) 보이는지 본다. 지역 함수는 선언 뒤 그 블록 안에서,
     * 타입 안에 선언한 멤버 확장 함수는 그 타입이나 하위 타입 안(또는 수신 객체가 있는 자리 — 수신 객체의 타입은 따지지 않는다)과 그
     * 이름을 import한 파일에서 보인다.
     * 최상위 확장 함수는 같은 패키지이거나 import했을 때 보이고, `private`이면 선언한 파일 안에서만 보인다.
     */
    private fun invokeExtensionVisible(file: RouteSourceFile, use: Int, owner: RouteSourceFile, function: RouteFunctionDecl): Boolean {
        if (owner.isLocalFunction(function)) return owner === file && function.start < use && file.inScope(function.start, use)
        val type = owner.memberScopeTypes(function.start).firstOrNull()
        if (type != null) {
            val target = TypeRef(owner, type)
            val visited = HashSet<TypeRef>()
            fun reaches(ref: TypeRef): Boolean = ref == target || visited.add(ref) && supertypes(ref).any { it.candidates.any(::reaches) }
            // `object`에 선언한 확장 함수는 그 이름을 import해도 보인다(`import pkg.Ops.invoke`).
            return file.hasImplicitReceiver(use) || file.memberScopeTypes(use).any { reaches(TypeRef(file, it)) } || file.imports.any { import ->
                import.alias == null && (import.path == "${target.fqn}.invoke" || import.path == "${target.fqn}.*")
            }
        }
        if (PRIVATE_MODIFIER.containsMatchIn(owner.modifiersBefore(function.start))) return owner === file
        return owner.packageName == file.packageName || file.imports.any { import ->
            import.alias == null && (import.path == qualify(owner.packageName, "invoke") || import.path == "${owner.packageName}.*")
        }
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
        private val PRIVATE_MODIFIER = Regex("\\bprivate\\b")

        /** 어느 값이든 받을 수 있는 확장 수신 타입이다. 이 타입의 확장 `invoke`는 값의 타입을 따지지 않고 적용된다고 본다. */
        private val OPEN_RECEIVERS = setOf("Any", "Comparable", "CharSequence", "Number", "Iterable", "Collection", "Serializable")

        /** `invoke`가 없는 Kotlin 기본 타입이다. 이 타입의 값은 함수처럼 부를 수 없다. */
        private val VALUE_TYPES = setOf(
            "String", "CharSequence", "Int", "Long", "Short", "Byte", "Boolean", "Char", "Double", "Float", "Number", "Unit", "Any", "UInt", "ULong",
            "List", "MutableList", "Set", "MutableSet", "Map", "MutableMap", "Collection", "Iterable", "Sequence", "Array", "Pair", "Triple",
            "IntArray", "LongArray", "ByteArray", "BooleanArray", "CharArray", "DoubleArray", "FloatArray", "ShortArray",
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

/** 함수 매개변수 목록 `(` 위치다. Java는 이름 바로 뒤, Kotlin은 `fun` 뒤 첫 `(`다. */
internal fun parameterListOpen(file: RouteSourceFile, function: RouteFunctionDecl): Int? {
    val open = if (file.isJava) Regex("\\b${Regex.escape(function.name)}\\s*\\(").find(file.masked, function.start)?.range?.last
    else file.masked.indexOf('(', function.start).takeIf { it >= 0 }
    return open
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
