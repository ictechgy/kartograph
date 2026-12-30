package dev.kartograph.index

import dev.kartograph.core.BridgeFact
import dev.kartograph.core.BridgeFactsDocument
import dev.kartograph.core.BridgeLocation
import dev.kartograph.core.CodeGraph
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Kotlin/Java 소스에서 persistence 도메인의 relation-use 사실을 수확해
 * bridge-facts v1 문서로 만든다.
 *
 * 지원 표면은 증거가 있는 것으로 한정한다 — import로 게이트된 Room 어노테이션,
 * JDBC 호출 인자, Spring JDBC(JdbcTemplate 계열) 수신자 호출, Exposed Table 객체·DSL 수신자,
 * jOOQ plain-SQL 메서드, SQL 모양 문자열 리터럴, SQLDelight `.sq`/`.sqm` 파일, 그리고
 * JPA 엔티티 매핑·Spring Data 저장소·EntityManager 질의([JpaPersistenceScanner]). 그 밖의
 * 프레임워크(JPA Criteria 문자열 경로·Ktorm·jdbi 등)는 지원한다고 주장하지 않는다.
 *
 * [jpaNaming]은 JPA 명명 전략 조합 id(`spring-boot-3` 등)다 — null이면 빌드·설정 파일에서 감지한다.
 *
 * 동적이거나 미해석인 근거는 버리지 않는다 — dynamic 사실과 limitation으로
 * 남겨 소비자가 불확실성을 판단하게 한다.
 */
public class SchemaFactScanner(private val projectRoot: Path, private val jpaNaming: String? = null) {

    init {
        require(jpaNaming == null || JpaNamingProfile.fromId(jpaNaming) != null) {
            "unknown JPA naming profile; use one of ${JPA_NAMING_PROFILES.joinToString(", ")}"
        }
    }

    /**
     * 프로젝트를 스캔해 persistence 사실 문서를 만든다.
     * 사실이 하나도 없으면 계약대로 `target`은 null이다.
     * generatedAt은 추출 시각이며 최신 source 수정 시각은 sourceModifiedAt에 별도로 보존한다.
     */
    public fun scan(generatedAt: String? = null, graph: CodeGraph? = null): BridgeFactsDocument {
        val root = projectRoot.toRealPath()
        val files = mutableListOf<Path>()
        val exclusions = SourceExclusions()
        ProjectTraversal.walkSources(projectRoot, extensions = SCHEMA_EXTENSIONS, exclusions = exclusions) { files.add(it) }
        files.sort()
        val stats = ScanStats()
        val sources = files.map { SourceFile(root, it, stats) }
        // 선언 패스를 먼저 돌린다 — DAO 파라미터 타입·DSL 수신자가 선언된
        // 테이블 이름을 나중에 참조하기 때문이다.
        val entityTables = mutableListOf<SchemaTable>()
        val exposedObjects = mutableListOf<SchemaTable>()
        sources.forEach { collectDeclarations(it, entityTables, exposedObjects, stats) }
        val entities = SchemaTableNames(entityTables)
        val exposedTables = SchemaTableNames(exposedObjects)
        val jpa = scanJpa(root, sources, jpaFiles(sources), graph)
        val facts = mutableListOf<BridgeFact>()
        sources.forEach { scanFile(it, entities.scope(it.names), exposedTables.scope(it.names), facts, stats, jpa.consumed[it.relative].orEmpty()) }
        // JPA 사실은 owner 규칙에 따라 스스로 symbol을 정했다 — 소스 범위 기반 부착은 나머지 사실에만 적용한다.
        val attacher = graph?.let { SnapshotSymbolAttacher(it, projectRoot) }
        val attached = facts.map { attacher?.attach(it) ?: it }
        val withSymbols = (attached + jpa.facts).distinct().sortedWith(
            compareBy(
                { it.location.path }, { it.location.line }, { it.location.column },
                { it.channel ?: "" }, { it.method.orEmpty() }, { it.symbol?.usr.orEmpty() }, { it.dynamic },
            ),
        )
        return BridgeFactsDocument(
            generatedAt = bridgeTimestamp(generatedAt?.let(Instant::parse) ?: Instant.now()),
            sourceModifiedAt = files.maxOfOrNull { Files.getLastModifiedTime(it).toInstant() }
                ?.let(::bridgeTimestamp),
            platform = "kotlin",
            target = if (withSymbols.isEmpty()) null else "persistence",
            project = projectIdentity(root),
            facts = withSymbols,
            limitations = (limitations(stats) + jpa.limitations + exclusions.limitations()).distinct().sorted(),
        )
    }

    /**
     * JPA 스캔 대상 파일이다 — import 게이트를 통과한 파일과, 그 파일들의 인터페이스를 상속하는 인터페이스를 선언한 파일
     * (같은 패키지라 import가 없는 하위 저장소)이다.
     */
    private fun jpaFiles(sources: List<SourceFile>): List<SourceFile> {
        val gated = sources.indices.filter { sources[it].jpa || sources[it].entityManager }.toSet()
        val interfaces = gated.flatMap { index -> INTERFACE_NAME.findAll(sources[index].masked).map { it.groupValues[1] } }.toSet()
        if (interfaces.isEmpty()) return gated.sorted().map(sources::get)
        val extending = Regex("\\binterface\\s+\\w+[^{;]*?\\b(?:${interfaces.joinToString("|") { Regex.escape(it) }})\\b")
        return sources.indices.filter { it in gated || (!sources[it].isSqlDelight && extending.containsMatchIn(sources[it].masked)) }
            .map(sources::get)
    }

    /**
     * JPA·Spring Data 표면을 스캔한다 — 게이트 파일이 없으면 명명 감지도 하지 않는다.
     * 이미 읽은 원문과 가린 뷰를 넘긴다. 다시 읽고 가리면 JPA 파일이 하나만 있어도 전체 소스 크기만큼 일이 는다.
     */
    private fun scanJpa(root: Path, sources: List<SourceFile>, files: List<SourceFile>, graph: CodeGraph?): JpaPersistenceScanner.Result {
        if (files.isEmpty()) return JpaPersistenceScanner.Result(emptyList(), emptyMap(), emptyList())
        val parsed = files.map { JpaSourceFile(root, it.path, it.source) }
        val legacyJavax = parsed.any { it.imports("javax.persistence") }
        // 명명 감지는 .kt·.java만 본다 — .sq·.sqm은 SQL이고 가린 뷰도 주석을 지우지 않은 것이다.
        val maskedSources = sources.filterNot { it.isSqlDelight }.map { it.path to it.masked }
        val naming = JpaNamingDetector(projectRoot).detect(jpaNaming, legacyJavax, maskedSources)
        return JpaPersistenceScanner(projectRoot, parsed, naming).scan(graph)
    }

    /** 파일 하나의 스캔 컨텍스트다 — 원문·주석 제거 뷰·마스킹 뷰와 게이트를 한 번만 만든다. */
    private class SourceFile(root: Path, val path: Path, stats: ScanStats) {
        val relative: String = root.relativize(path.toAbsolutePath().normalize()).joinToString("/")
        val isSqlDelight: Boolean = path.fileName.toString().let {
            it.endsWith(".sq") || it.endsWith(".sqm")
        }
        val isJava: Boolean = path.fileName.toString().endsWith(".java")
        val source: String = ProjectTraversal.readSourceLines(root, path).joinToString("\n")
        // .sq 파일은 SQL이라 주석 제거를 SQL 렉서가 맡는다.
        val code: String = if (isSqlDelight) source else stripComments(source, templates = !isJava)
        val masked: String = maskStringContents(code, templates = !isJava && !isSqlDelight)
        val room = ROOM_GATE.containsMatchIn(masked)
        val jpa = JPA_GATE.containsMatchIn(masked)
        val entityManager = ENTITY_MANAGER_GATE.containsMatchIn(masked)
        val springJdbc = SPRING_JDBC_GATE.containsMatchIn(masked)
        val jdbc = JDBC_GATE.containsMatchIn(masked)
        val exposed = EXPOSED_GATE.containsMatchIn(masked)
        val jooq = JOOQ_GATE.containsMatchIn(masked)
        val names = SchemaSourceNames(code, masked)
        val typeDecls = mutableListOf<TypeDecl>()
        val entityDecls = mutableListOf<EntityDecl>()
        val exposedDecls = mutableListOf<ExposedDecl>()

        init {
            if (isSqlDelight) stats.sqlDelightFiles++
        }

        // 아래 뷰는 파일에서 한 번만 만든다. 선언마다 파일을 다시 훑으면 선언이 많은 파일 하나에서 시간이 제곱으로 는다.
        val properties: List<MatchResult> by lazy { PROPERTY_DECL.findAll(masked).toList() }
        val javaFields: List<MatchResult> by lazy { if (isJava) JAVA_FIELD.findAll(masked).toList() else emptyList() }
        val columnInfos: List<MatchResult> by lazy { COLUMN_INFO.findAll(masked).toList() }
        val foreignKeys: List<MatchResult> by lazy { FOREIGN_KEY.findAll(masked).toList() }
        val columnFactories: List<MatchResult> by lazy { COLUMN_FACTORY.findAll(masked).toList() }

        /** `depths[i]`는 i번째 글자 앞의 중괄호 깊이다. */
        val depths: IntArray by lazy {
            IntArray(masked.length + 1).also { depths ->
                masked.forEachIndexed { index, c -> depths[index + 1] = depths[index] + if (c == '{') 1 else if (c == '}') -1 else 0 }
            }
        }

        private val lineStarts: IntArray by lazy { (listOf(0) + source.indices.filter { source[it] == '\n' }.map { it + 1 }).toIntArray() }

        /** 원문 오프셋의 교환 계약 위치다([sourceLocation]과 같은 값이다). */
        fun location(offset: Int): BridgeLocation {
            val at = offset.coerceIn(0, source.length)
            val line = lineStarts.binarySearch(at).let { if (it >= 0) it else -it - 2 }
            return BridgeLocation(relative, line + 1, source.substring(lineStarts[line], at).toByteArray(Charsets.UTF_8).size + 1)
        }

        /** 타입 선언마다 그것을 감싸는 선언의 순번이다. 없으면 -1이다. */
        private val parents: IntArray by lazy {
            val open = ArrayDeque<Int>()
            IntArray(typeDecls.size) { index ->
                while (open.isNotEmpty() && declRange(typeDecls[open.last()]).last <= typeDecls[index].start) open.removeLast()
                (open.lastOrNull() ?: -1).also { open.addLast(index) }
            }
        }

        /** [offset]을 담은 가장 안쪽 타입 선언이다. */
        fun ownerAt(offset: Int): TypeDecl? {
            var index = typeDecls.binarySearchBy(offset) { it.start }.let { if (it >= 0) it else -it - 2 }
            while (index >= 0 && offset !in declRange(typeDecls[index])) index = parents[index]
            return typeDecls.getOrNull(index)
        }

        /** 감싸는 타입까지 이은 선언의 이름이다. */
        fun qualifiedName(decl: TypeDecl): String {
            val chain = ArrayDeque(listOf(decl.name))
            var index = parents[typeDecls.indexOfFirst { it === decl }]
            while (index >= 0) { chain.addFirst(typeDecls[index].name); index = parents[index] }
            return (listOf(names.packageName).filter { it.isNotEmpty() } + chain).joinToString(".")
        }

        /** 어노테이션의 괄호 인자를 읽는다 — `(`가 없거나 닫히지 않으면 빈 목록이다. */
        fun annotationArgs(after: Int): AnnotationArgs {
            var index = after
            while (index < code.length && code[index].isWhitespace()) index++
            if (code.getOrNull(index) != '(') return AnnotationArgs(emptyList(), null)
            val end = balancedEnd(code, index)
            if (end <= index) return AnnotationArgs(emptyList(), null)
            return AnnotationArgs(callArguments(code, index, end), index..end)
        }
    }

    /** class·object 선언과 그 몸체·선언부 범위다. */
    private data class TypeDecl(
        val name: String,
        val start: Int,
        val headerEnd: Int,
        val bodyStart: Int,
        val bodyEnd: Int,
    )

    /** Room·JPA 엔티티 선언 하나의 수확 결과다. channel이 null이면 테이블명을 정적으로 못 읽었다는 뜻이다. */
    private data class EntityDecl(
        val offset: Int,
        val typeName: String,
        val channel: String?,
        val dynamicChannel: String?,
        val decl: TypeDecl?,
    )

    /** Exposed Table-family 객체 선언 하나다. [channel]이 null이면 이름 인자 [nameExpression]을 정적으로 못 읽었다는 뜻이다. */
    private data class ExposedDecl(val offset: Int, val nameExpression: String?, val channel: String?, val decl: TypeDecl?)

    private data class AnnotationArgs(val values: List<String>, val range: IntRange?)

    private class ScanStats {
        var unjoinedDynamic = 0
        var unresolvedExposed = 0
        var unresolvedEntities = 0
        var unattributedColumns = 0
        var embeddedMembers = 0
        var skippedSqlLiterals = 0
        var sqlDelightFiles = 0
    }

    /** 타입 선언 목록을 채우고 Room 엔티티와 Exposed 객체의 이름→채널 바인딩을 수집한다 — JPA 엔티티는 [JpaPersistenceScanner]가 맡는다. */
    private fun collectDeclarations(
        file: SourceFile,
        entities: MutableList<SchemaTable>,
        exposedTables: MutableList<SchemaTable>,
        stats: ScanStats,
    ) {
        if (file.isSqlDelight) return
        val declMatches = TYPE_DECL.findAll(file.masked).toList()
        declMatches.forEachIndexed { index, match ->
            val bound = declMatches.getOrNull(index + 1)?.range?.first ?: file.masked.length
            file.typeDecls += typeDecl(file, match.groupValues[1], match.range.first, match.range.last + 1, bound)
        }
        if (file.room && !file.jpa) {
            ENTITY_ANNOTATION.findAll(file.masked).forEach { match ->
                val args = file.annotationArgs(match.range.last + 1)
                val tableArg = args.values.firstNamed("tableName")
                    ?: args.values.firstNamed("viewName")
                    ?: args.values.firstOrNull()?.takeUnless { it.isNamedArgument() }
                val (value, dynamic) = tableArg?.let(::literalOrDynamicChannel) ?: (null to false)
                val decl = file.typeDecls.firstOrNull { it.start > match.range.last }
                val channel = when {
                    value != null && !dynamic -> escapeName(value)
                    dynamic -> null
                    decl != null -> escapeName(decl.name) // Room·JPA 기본 테이블명은 타입 이름이다.
                    else -> null
                }
                file.entityDecls += EntityDecl(
                    offset = match.range.first,
                    typeName = decl?.name.orEmpty(),
                    channel = channel,
                    dynamicChannel = if (dynamic) tableArg?.trim() else null,
                    decl = decl,
                )
                if (decl != null) entities += SchemaTable(file.names, file.qualifiedName(decl), channel)
            }
        }
        if (file.exposed) {
            EXPOSED_OBJECT.findAll(file.masked).forEach { match ->
                val objectName = match.groupValues[1]
                val open = match.range.last
                val args = if (file.masked[open] == '(') {
                    val end = balancedEnd(file.code, open)
                    if (end > open) callArguments(file.code, open, end) else emptyList()
                } else emptyList()
                val nameArg = args.firstNamed("name") ?: args.firstOrNull()?.takeUnless { it.isBlank() || it.isNamedArgument() }
                val (value, dynamic) = nameArg?.let(::literalOrDynamicChannel) ?: (null to false)
                val channel = when {
                    dynamic -> null
                    !value.isNullOrEmpty() -> escapeName(value)
                    // Exposed는 이름이 비면 class 이름에서 끝의 `Table`을 뗀다(`Table.tableName`).
                    else -> escapeName(objectName.removeSuffix("Table"))
                }
                val decl = file.typeDecls.firstOrNull { it.name == objectName && it.start <= match.range.first }
                file.exposedDecls += ExposedDecl(match.range.first, nameArg?.trim(), channel, decl)
                // 이름이 동적인 Table도 색인에 남긴다. 빼면 다른 패키지의 동명 객체로 확정한다.
                exposedTables += SchemaTable(file.names,
                    decl?.let(file::qualifiedName) ?: listOf(file.names.packageName, objectName).filter { it.isNotEmpty() }.joinToString("."), channel)
                if (channel == null) stats.unjoinedDynamic++
            }
        }
    }

    /** 선언 머리(`class X(...)`)와 몸체(`{...}`) 범위를 계산한다 — 몸체 괄호는 괄호 깊이 0에서만 본다. */
    private fun typeDecl(file: SourceFile, name: String, start: Int, nameEnd: Int, bound: Int): TypeDecl {
        var depth = 0
        var index = nameEnd
        var bodyStart = -1
        while (index < bound) {
            when (file.masked[index]) {
                '(' -> depth++
                ')' -> depth--
                '{' -> if (depth == 0) { bodyStart = index; break }
                ';' -> break // 몸체 없이 끝난 선언이다.
            }
            index++
        }
        val bodyEnd = if (bodyStart >= 0) braceEnd(file.masked, bodyStart) else -1
        return TypeDecl(name, start, index, bodyStart, bodyEnd)
    }

    /** 사실 방출 패스다 — 선언 맵을 소비해 relation-use 사실을 만든다. */
    private fun scanFile(
        file: SourceFile,
        entities: SchemaTableNames.Scope,
        exposedTables: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        preconsumed: List<IntRange> = emptyList(),
    ) {
        if (file.isSqlDelight) {
            scanSqlDelight(file, facts, stats)
            return
        }
        val consumed = preconsumed.toMutableList()
        // 선언된 엔티티 자체가 관계 사용이다 — 테이블명과 어노테이션 위치를 남긴다.
        file.entityDecls.forEach { entity ->
            facts += BridgeFact(
                kind = "relation-use",
                channel = entity.channel ?: safeDynamicChannel(entity.dynamicChannel),
                dynamic = entity.channel == null,
                location = file.location(entity.offset),
                target = "persistence",
            )
            entity.decl?.let { scanEntityColumns(file, it, entity.channel, entities, facts, stats, consumed) }
        }
        file.exposedDecls.forEach { decl ->
            val location = file.location(decl.offset)
            if (decl.channel == null) {
                facts += dynamicFact(decl.nameExpression, location) // 테이블명이 동적이면 컬럼 귀속도 불확실하다.
                return@forEach
            }
            facts += relationFact(decl.channel, location)
            decl.decl?.let { scanExposedColumns(file, it, decl.channel, exposedTables, facts, stats, consumed) }
        }
        if (file.room && !file.jpa) {
            QUERY_ANNOTATION.findAll(file.masked).forEach { match ->
                val args = file.annotationArgs(match.range.last + 1)
                args.range?.let(consumed::add)
                val location = file.location(match.range.first)
                when (match.groupValues[1]) {
                    "Query" -> {
                        // Room SQL의 이름은 SQLite의 물리 테이블·뷰 이름이다. 같은 철자의 Kotlin 타입이나 import 별칭으로 바꾸지 않는다.
                        val expr = args.values.firstNamed("value")
                            ?: args.values.firstOrNull()?.takeUnless { it.isNamedArgument() }
                        emitSqlExpression(expr, location, facts, stats)
                    }
                    "RawQuery" -> {
                        // 관측 쿼리는 호출 시점에 도착한다 — 항상 동적 사실이다.
                        stats.unjoinedDynamic++
                        facts += dynamicFact(args.values.firstOrNull(), location)
                    }
                    else -> emitEntityOperation(file, match, args, entities, facts, stats)
                }
            }
            file.columnInfos.forEach { match ->
                // 엔티티 몸체 밖의 @ColumnInfo는 어느 테이블의 컬럼인지 귀속할 수 없다.
                val inside = file.entityDecls.any { d ->
                    d.decl?.let { match.range.first in declRange(it) } == true
                }
                if (!inside) stats.unattributedColumns++
            }
        }
        if (file.jdbc) scanSqlCalls(file, JDBC_SQL_CALL, facts, stats, consumed)
        if (file.springJdbc) springJdbcCall(file)?.let { scanSqlCalls(file, it, facts, stats, consumed) }
        if (file.jooq) {
            scanSqlCalls(file, JOOQ_SQL_CALL, facts, stats, consumed)
            JOOQ_RELATION_CALL.findAll(file.masked).forEach { match ->
                val open = match.range.last
                val end = balancedEnd(file.code, open)
                if (end <= open) return@forEach
                consumed += open..end
                // 인자가 아예 없는 호출(`selectCount()`, `selectCount( )`)에는 관계 피연산자가 없다 — 동적 사실도 내지 않는다.
                val args = callArguments(file.code, open, end)
                if (args.all { it.isBlank() }) return@forEach
                val expr = args.firstOrNull()?.takeUnless { it.isNamedArgument() }
                val location = file.location(match.range.first)
                val (value, dynamic) = expr?.let(::literalOrDynamicChannel) ?: (null to true)
                if (value != null && !dynamic) {
                    facts += relationFact(escapeQualified(value), location)
                } else {
                    stats.unjoinedDynamic++
                    facts += dynamicFact(expr, location)
                }
            }
        }
        if (file.exposed) {
            scanExposedUses(file, exposedTables, facts, stats)
            scanSchemaUtils(file, exposedTables, facts, stats)
        }
        scanSqlLiterals(file, facts, stats, consumed)
    }

    /** SQLDelight `.sq`/`.sqm` 파일 전체를 SQL로 읽는다 — 라벨(`name:`)은 렉서가 무시한다. */
    private fun scanSqlDelight(file: SourceFile, facts: MutableList<BridgeFact>, stats: ScanStats) {
        val (relations, unresolved) = sqlRelations(file.source)
        relations.forEach { relation ->
            facts += relationFact(
                relation.name,
                file.location(relation.keyword),
            )
        }
        if (unresolved > 0) {
            stats.unjoinedDynamic += unresolved
            facts += dynamicFact("<sql file>", file.location(0))
        }
    }

    /** 엔티티 생성자·몸체 안의 컬럼 근거를 method 필드에 싣는다. */
    private fun scanEntityColumns(
        file: SourceFile,
        decl: TypeDecl,
        channel: String?,
        entities: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        consumed: MutableList<IntRange>,
    ) {
        if (channel == null) return // 테이블명이 동적이면 컬럼 귀속도 불확실하다.
        // @ColumnInfo(name=..)는 다음 프로퍼티 선언에 귀속한다 — 선언 순서대로 소비한다.
        val named = mutableListOf<Pair<Int, String>>()
        file.columnInfos.within(declRange(decl)).forEach { match ->
            val args = file.annotationArgs(match.range.last + 1)
            args.range?.let(consumed::add)
            val expr = args.values.firstNamed("name")
            val (value, dynamic) = expr?.let(::literalOrDynamicChannel) ?: (null to false)
            val location = file.location(match.range.first)
            when {
                dynamic -> {
                    stats.unjoinedDynamic++
                    facts += dynamicFact(expr, location, channel)
                }
                value != null -> named += match.range.last to value
            }
        }
        // 생성자 파라미터의 val/var와 몸체 직속 프로퍼티·필드가 컬럼이다 — 중첩
        // 블록 안의 지역 변수는 깊이로 걸러낸다.
        val members = (file.properties.within(declRange(decl)) + file.javaFields.within(declRange(decl)))
            .filter { memberAt(file, decl, it.range.first) }.associateBy { it.range.first }.toSortedMap()
        members.forEach { (offset, match) ->
            val prefix = if (file.isJava) javaMemberPrefix(file.masked, offset, decl.bodyStart + 1) else kotlinMemberPrefix(file.masked, offset)
            if (!isColumn(file, match, prefix, stats)) {
                // 컬럼이 아닌 멤버의 @ColumnInfo를 다음 멤버가 가져가지 않게 한다.
                named.removeAll { it.first in prefix.start until offset }
                return@forEach
            }
            val explicit = named.lastOrNull { it.first < offset }?.also { named.remove(it) }?.second
            facts += relationFact(
                channel,
                file.location(offset),
                method = explicit ?: match.groupValues[1],
            )
        }
        // 어느 프로퍼티에도 붙지 않은 @ColumnInfo 이름도 선언된 컬럼 근거다.
        named.forEach { (offset, name) ->
            facts += relationFact(channel, file.location(offset), method = name)
        }
        // @ForeignKey의 부모 테이블·컬럼도 관계 사용이다.
        file.foreignKeys.within(declRange(decl)).forEach { match ->
            val args = file.annotationArgs(match.range.last + 1)
            args.range?.let(consumed::add)
            val location = file.location(match.range.first)
            val parent = entityNameArg(args.values.firstNamed("entity"))
            val parentChannel = parent?.let { entities[it] }
            if (parentChannel == null) {
                if (parent != null) {
                    stats.unresolvedEntities++
                    facts += dynamicFact(parent, location)
                }
                return@forEach
            }
            facts += relationFact(parentChannel, location)
            args.values.firstNamed("parentColumns")?.let { list ->
                stringList(list).forEach { column ->
                    facts += relationFact(parentChannel, location, method = column)
                }
            }
            args.values.firstNamed("childColumns")?.let { list ->
                stringList(list).forEach { column ->
                    facts += relationFact(channel, location, method = column)
                }
            }
        }
    }

    /** 선언된 멤버 앞의 어노테이션 단순 이름과 수식어다. [start]는 그 구간의 시작이다. */
    private class MemberPrefix(val start: Int, val annotations: Set<String>, val modifiers: Set<String>)

    /**
     * Room이 컬럼으로 만드는 멤버인지 본다. `@Ignore`·`@Relation`·`static`·backing field가 없는 속성은 컬럼이 아니고, `transient`는
     * `@ColumnInfo`를 달았을 때만 컬럼이다. `@Embedded`는 다른 타입의 컬럼으로 펼쳐지므로 이름을 확정하지 않고 센다.
     */
    private fun isColumn(file: SourceFile, match: MatchResult, prefix: MemberPrefix, stats: ScanStats): Boolean = when {
        "Ignore" in prefix.annotations || "Relation" in prefix.annotations || "static" in prefix.modifiers -> false
        "Embedded" in prefix.annotations -> { stats.embeddedMembers++; false }
        ("transient" in prefix.modifiers || "Transient" in prefix.annotations) && "ColumnInfo" !in prefix.annotations -> false
        else -> file.isJava || !hasNoBackingField(file.masked, match.range.last + 1)
    }

    /** Java 필드의 앞 구간은 앞 문장이 끝난 자리부터다. */
    private fun javaMemberPrefix(masked: String, offset: Int, floor: Int): MemberPrefix {
        val start = SpringSourceSyntax.segmentStart(masked, offset, floor.coerceAtLeast(0))
        val text = masked.substring(start, offset)
        return MemberPrefix(start, ANNOTATION_NAME.findAll(text).map { it.groupValues[1].substringAfterLast('.') }.toSet(),
            WORD.findAll(text).map { it.value }.toSet())
    }

    /** Kotlin 속성은 문장 끝 표지가 없어 `val`·`var`에서 어노테이션과 수식어를 하나씩 거슬러 올라간다. */
    private fun kotlinMemberPrefix(masked: String, offset: Int): MemberPrefix {
        val annotations = mutableSetOf<String>()
        val modifiers = mutableSetOf<String>()
        var start = offset
        while (true) {
            var index = start
            while (index > 0 && masked[index - 1].isWhitespace()) index--
            val bracket = masked.getOrNull(index - 1)
            val tail = if (bracket == ')' || bracket == ']') openingBefore(masked, index - 1) ?: break else index
            var name = tail
            while (name > 0 && (masked[name - 1].isLetterOrDigit() || masked[name - 1] in "_.:")) name--
            val word = masked.substring(name, tail)
            when {
                // `@[Ignore ColumnInfo(…)]`는 대괄호 안의 이름들이 어노테이션이다.
                masked.getOrNull(name - 1) == '@' && bracket == ']' -> annotations += WORD.findAll(masked.substring(tail, index)).map { it.value }
                masked.getOrNull(name - 1) == '@' -> annotations += word.substringAfterLast(':').substringAfterLast('.')
                bracket != ')' && bracket != ']' && word in KOTLIN_MODIFIERS -> { modifiers += word; start = name; continue }
                else -> break
            }
            start = name - 1
        }
        return MemberPrefix(start, annotations, modifiers)
    }

    /** 닫는 괄호 [close]와 짝이 맞는 여는 괄호 위치다. */
    private fun openingBefore(masked: String, close: Int): Int? {
        var depth = 0
        for (index in close downTo 0) when (masked[index]) {
            ')', ']', '}' -> depth++
            '(', '[', '{' -> if (--depth == 0) return index
        }
        return null
    }

    /** `val label: String get() = …`처럼 타입 뒤에 초기식 없이 getter가 오는 속성인지 본다. [from]은 `:` 다음이다. */
    private fun hasNoBackingField(masked: String, from: Int): Boolean {
        var depth = 0
        var index = masked.indexOfFirstNonWhitespace(from)
        while (index < masked.length) {
            val c = masked[index]
            when {
                c in "(<[" -> depth++
                c == '>' && masked[index - 1] == '-' -> Unit
                c in ")>]" -> if (--depth < 0) return false
                depth > 0 -> Unit
                c in "=;,{}" -> return false
                c.isWhitespace() -> {
                    if (GETTER.matchAt(masked, index) != null) return true
                    val next = masked.indexOfFirstNonWhitespace(index)
                    // 줄이 바뀌었는데 타입이 이어지지 않으면 이 속성의 선언은 끝났다. 초기식은 다음 줄의 `=`로도 온다.
                    if ('\n' in masked.substring(index, next) && masked.getOrNull(next)?.let { it in "=.?<-" } != true) return false
                    index = next
                    continue
                }
            }
            index++
        }
        return false
    }

    /** 위치 순으로 늘어선 결과에서 [range] 안에서 시작하는 것만 고른다. */
    private fun List<MatchResult>.within(range: IntRange): List<MatchResult> {
        fun firstAtLeast(offset: Int): Int = binarySearch { if (it.range.first < offset) -1 else 1 }.let { -it - 1 }
        return subList(firstAtLeast(range.first), firstAtLeast(range.last + 1))
    }

    /** 위치가 선언의 직속 멤버 구간(헤더 괄호 안·몸체 깊이 0)인지 본다 — 중첩 블록의 지역 변수와 중첩 선언의 멤버를 걸러낸다. */
    private fun memberAt(file: SourceFile, decl: TypeDecl, offset: Int): Boolean {
        // 중첩 class·object의 멤버는 바깥 선언의 컬럼이 아니다.
        if (file.ownerAt(offset) !== decl) return false
        return when {
            offset in decl.start..decl.headerEnd -> true
            decl.bodyStart >= 0 && offset in decl.bodyStart..decl.bodyEnd -> file.depths[offset] == file.depths[decl.bodyStart + 1]
            else -> false
        }
    }

    /** Exposed 객체 몸체 안의 컬럼 팩토리 호출을 method 사실로 읽는다. */
    private fun scanExposedColumns(
        file: SourceFile,
        decl: TypeDecl,
        channel: String,
        exposedTables: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        consumed: MutableList<IntRange>,
    ) {
        if (decl.bodyStart < 0) return
        file.columnFactories.within(declRange(decl)).forEach { match ->
            if (!memberAt(file, decl, match.range.first)) return@forEach
            val open = match.range.last
            val end = balancedEnd(file.code, open)
            if (end <= open) return@forEach
            consumed += open..end
            val args = callArguments(file.code, open, end)
            val (value, dynamic) = args.firstOrNull()?.takeUnless { it.isNamedArgument() }
                ?.let(::literalOrDynamicChannel) ?: (null to true)
            val location = file.location(match.range.first)
            if (value != null && !dynamic) {
                facts += relationFact(channel, location, method = value)
            } else {
                // 컬럼명을 못 읽어도 테이블 귀속은 확실하다 — 동적 근거로 남긴다.
                stats.unjoinedDynamic++
                facts += dynamicFact(args.firstOrNull(), location, channel)
            }
            // reference("col", OtherTable)의 테이블 인자는 부모 관계 참조다.
            if (match.groupValues[1] in REFERENCE_FACTORIES) {
                args.drop(1).forEach { arg ->
                    exposedReference(arg.trim().substringAfterLast('='), exposedTables)
                        ?.let { parent ->
                            val target = exposedTables[parent]
                            if (target != null) {
                                facts += relationFact(target, location)
                            } else {
                                stats.unresolvedExposed++
                                facts += dynamicFact(parent, location)
                            }
                        }
                }
            }
        }
    }

    /** Exposed DSL 수신자 호출(`Users.select { .. }`)을 관계 사용으로 읽는다. */
    private fun scanExposedUses(
        file: SourceFile,
        exposedTables: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
    ) {
        EXPOSED_USE.findAll(file.masked).forEach { match ->
            // 한정자를 버리면 `b.Users`가 같은 패키지의 `Users`로 확정된다. 전체 경로로 찾고, 풀리지 않으면 단순 이름으로 다시 찾지 않는다.
            val receiver = qualifiedReceiver(file.masked, match.groups[1]!!.range)
            val location = file.location(match.range.first)
            val channel = exposedTables[receiver]
            if (channel != null) {
                facts += relationFact(channel, location)
            } else {
                // 대문자 시작 수신자의 DSL 동사는 Table 객체일 가능성이 높다 —
                // 선언을 못 찾았으면 동적 사실로 남겨 근거를 버리지 않는다.
                stats.unresolvedExposed++
                facts += dynamicFact(receiver, location)
            }
            // join 계열의 인자 안 수신자도 읽는다 — `Users.innerJoin(Orders)`.
            if (match.groupValues[2] in JOIN_VERBS) {
                val open = file.masked.indexOf('(', match.range.last + 1).takeIf { it >= 0 }
                if (open != null && file.masked.substring(match.range.last + 1, open).isBlank()) {
                    val end = balancedEnd(file.code, open)
                    if (end > open) {
                        // 같은 호출 안에서 같은 수신자는 한 번만 센다 — 조건식의
                        // `Users.id` 같은 참조가 수신자 사실을 중복으로 만들지 않게 한다.
                        val seenReceivers = mutableSetOf(receiver)
                        val arguments = file.code.substring(open + 1, end)
                        EXPOSED_RECEIVER.findAll(arguments).forEach { inner ->
                            val innerName = qualifiedReceiver(arguments, inner.range)
                            if (!seenReceivers.add(innerName)) return@forEach
                            val target = exposedTables[innerName]
                            if (target != null) {
                                facts += relationFact(target, location)
                            } else {
                                // 선언을 못 찾은 대문자 수신자는 다른 모듈의 Table일 수 있다 — 근거를 남긴다.
                                stats.unresolvedExposed++
                                facts += dynamicFact(innerName, location)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * [name]의 타입 이름 앞에 쓴 한정자까지 이은 경로다(`b . Users` → `b.Users`). `this.`는 뗀다. 앞이 이름이 아닌 식이면(`tables().Users`)
     * 어느 선언인지 모르므로 색인에 없는 `?.Users`를 돌려준다.
     */
    private fun qualifiedReceiver(text: String, name: IntRange): String {
        val simple = text.substring(name)
        val from = (name.first - MAX_QUALIFIER).coerceAtLeast(0)
        val before = text.substring(from, name.first)
        if (!before.trimEnd().endsWith('.')) return simple
        val qualifier = QUALIFIER_BEFORE.find(before)?.value?.filterNot(Char::isWhitespace)?.removePrefix("this.") ?: return "?.$simple"
        return qualifier + simple
    }

    /**
     * `reference("city", b.Cities)`의 테이블 인자다. 소문자 조각은 패키지, 첫 대문자 조각부터 타입이다. 이어지는 대문자 조각은 중첩
     * 객체(`Tables.Cities`)로 풀릴 때만 붙인다. 대문자 조각이 없으면 첫 이름이다.
     */
    private fun exposedReference(argument: String, exposedTables: SchemaTableNames.Scope): String? {
        val segments = QUALIFIED_NAME.find(argument)?.value?.split('.')?.map(String::trim) ?: return null
        val type = segments.indexOfFirst { it.first().isUpperCase() }
        if (type < 0) return segments.first()
        val paths = (type until segments.size).takeWhile { segments[it].first().isUpperCase() }.map { segments.take(it + 1).joinToString(".") }
        return paths.lastOrNull { exposedTables[it] != null } ?: paths.first()
    }

    /** `SchemaUtils.create(Users)` 같은 DDL 호출의 테이블 인자를 읽는다. */
    private fun scanSchemaUtils(
        file: SourceFile,
        exposedTables: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
    ) {
        SCHEMA_UTILS.findAll(file.masked).forEach { match ->
            val open = match.range.last
            val end = balancedEnd(file.code, open)
            if (end <= open) return@forEach
            val location = file.location(match.range.first)
            val seenReceivers = mutableSetOf<String>()
            val arguments = file.code.substring(open + 1, end)
            EXPOSED_RECEIVER.findAll(arguments).forEach { inner ->
                val innerName = qualifiedReceiver(arguments, inner.range)
                if (!seenReceivers.add(innerName)) return@forEach
                val target = exposedTables[innerName]
                if (target != null) {
                    facts += relationFact(target, location)
                } else {
                    stats.unresolvedExposed++
                    facts += dynamicFact(innerName, location)
                }
            }
        }
    }

    /**
     * Spring JDBC 수신자(`JdbcTemplate`·`NamedParameterJdbcTemplate`·`JdbcOperations` 계열·`JdbcClient`) 호출 패턴이다.
     * 파일 전체의 `update(`·`query(`를 다 읽지 않도록 그 타입으로 선언된 이름과 `getJdbcTemplate()`만 수신자로 본다.
     */
    private fun springJdbcCall(file: SourceFile): Regex? {
        val receivers = (SPRING_JDBC_KOTLIN_RECEIVER.findAll(file.masked) + SPRING_JDBC_JAVA_RECEIVER.findAll(file.masked))
            .map { Regex.escape(it.groupValues[1]) }.toSet() + SPRING_JDBC_GETTERS
        return Regex("\\b(?:${receivers.joinToString("|")})\\s*(?:!!|\\?)?\\.\\s*($SPRING_JDBC_METHODS)\\s*\\(")
    }

    /** JDBC·jOOQ처럼 첫 인자가 SQL 문인 호출을 스캔한다. */
    private fun scanSqlCalls(
        file: SourceFile,
        pattern: Regex,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        consumed: MutableList<IntRange>,
    ) {
        pattern.findAll(file.masked).forEach { match ->
            val open = match.range.last
            if (consumed.any { open in it }) return@forEach // 다른 게이트가 먼저 읽은 호출
            val end = balancedEnd(file.code, open)
            if (end <= open) return@forEach
            consumed += open..end
            // 인자 없는 호출(`stmt.execute()`, `execute( )`)은 이미 준비된 문을 실행하는 것 — 관계 피연산자가 없다.
            val args = callArguments(file.code, open, end)
            if (args.all { it.isBlank() }) return@forEach
            val expr = args.firstOrNull()?.takeUnless { it.isNamedArgument() }
            emitSqlExpression(expr, file.location(match.range.first), facts, stats)
        }
    }

    /** SQL 문자열 표현식 하나를 관계 사실로 변환한다 — 비리터럴은 동적 사실로 남긴다. */
    private fun emitSqlExpression(
        expression: String?,
        location: BridgeLocation,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
    ) {
        val (value, dynamic) = expression?.let(::literalOrDynamicChannel) ?: (null to true)
        if (value != null && !dynamic) {
            emitSql(value, location, facts, stats)
        } else {
            stats.unjoinedDynamic++
            facts += dynamicFact(expression, location)
        }
    }

    /**
     * 디코딩된 SQL 문자열에서 관계를 읽는다. 이름은 SQL에 적힌 물리 이름 그대로다.
     * [strict]는 게이트 없는 리터럴용이다 — 소문자 키워드는 산문으로 보고 발화하지 않는다.
     */
    private fun emitSql(
        sql: String,
        location: BridgeLocation,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        strict: Boolean = false,
    ) {
        val (relations, unresolved) = sqlRelations(sql, strict)
        relations.forEach { relation -> facts += relationFact(relation.name, location) }
        if (unresolved > 0) {
            stats.unjoinedDynamic += unresolved
            facts += dynamicFact(sql, location)
        }
    }

    /** 게이트 호출이 소비하지 않은 문자열 리터럴 전부를 SQL 모양으로 걸러 스캔한다. */
    private fun scanSqlLiterals(
        file: SourceFile,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
        consumed: List<IntRange>,
    ) {
        eachLiteral(file.code) { start, end, raw ->
            if (consumed.any { start in it }) return@eachLiteral
            val body = if (raw) file.code.substring(start + 3, end - 3) else file.code.substring(start + 1, end - 1)
            val interpolation = interpolationIndex(body, raw)
            val location = file.location(start)
            if (interpolation >= 0) {
                val prefix = if (raw) decodeRawLiteral(body.substring(0, interpolation))
                else decodeLiteral(body.substring(0, interpolation))
                // 보간된 SQL은 관계가 문자열 바깥에 있다 — 접두어가 SQL 모양일 때만 동적 근거로 남긴다.
                // 게이트 없는 리터럴이라 strict 판정이다 — 산문 속 소문자 키워드는 발화하지 않는다.
                if (looksLikeSql(prefix, strict = true)) {
                    stats.unjoinedDynamic++
                    facts += BridgeFact(
                        kind = "relation-use",
                        channel = safeDynamicChannel(file.code.substring(start, end)),
                        dynamic = true,
                        location = location,
                        target = "persistence",
                        channelPrefix = safeText(prefix).takeIf { it.isNotEmpty() },
                    )
                } else if (looksLikeSql(prefix)) {
                    stats.skippedSqlLiterals++
                }
            } else {
                val decoded = if (raw) decodeRawLiteral(body) else decodeLiteral(body)
                if (looksLikeSql(decoded, strict = true)) {
                    emitSql(decoded, location, facts, stats, strict = true)
                } else if (looksLikeSql(decoded)) {
                    // SQL 동사를 가졌지만 대문자 형태가 아닌 리터럴 — 산문일 가능성이
                    // 커 관계를 만들지 않지만, 버린 개수는 limitation으로 남긴다.
                    stats.skippedSqlLiterals++
                }
            }
        }
    }

    /** `@Insert`·`@Update`·`@Delete`·`@Upsert`의 대상 엔티티를 관계 사용으로 읽는다. */
    private fun emitEntityOperation(
        file: SourceFile,
        match: MatchResult,
        args: AnnotationArgs,
        entities: SchemaTableNames.Scope,
        facts: MutableList<BridgeFact>,
        stats: ScanStats,
    ) {
        val location = file.location(match.range.first)
        val typeName = entityNameArg(args.values.firstNamed("entity")) ?: followingParamType(file, match.range.last + 1)
        val channel = typeName?.let { entities[it] }
        if (channel != null) {
            facts += relationFact(channel, location)
        } else {
            stats.unresolvedEntities++
            facts += dynamicFact(typeName ?: args.values.firstOrNull(), location)
        }
    }

    /** 어노테이션 뒤 첫 메서드의 첫 파라미터 타입 이름을 읽는다 — `List<User>`는 `User`다. */
    private fun followingParamType(file: SourceFile, from: Int): String? {
        val match = listOfNotNull(KOTLIN_FUN.find(file.masked, from), JAVA_METHOD.find(file.masked, from))
            .minByOrNull { it.range.first } ?: return null
        val open = file.masked.indexOf('(', match.range.last).takeIf { it >= 0 } ?: return null
        val end = balancedEnd(file.masked, open)
        if (end <= open) return null
        val first = callArguments(file.code, open, end).firstOrNull()?.trim() ?: return null
        // Kotlin은 `name: Type`, Java는 `Type name` 형태다.
        val type = if (first.contains(':')) first.substringAfter(':').trim()
        else first.substringBeforeLast(' ', first).trim()
        return QUALIFIED_NAME.findAll(type).lastOrNull()?.value?.filterNot(Char::isWhitespace)
    }

    /** `entity = X::class`·`X.class` 형태의 인자에서 타입 이름을 읽는다. */
    private fun entityNameArg(expression: String?): String? =
        expression?.trim()?.let { CLASS_LITERAL.matchEntire(it)?.groupValues?.get(1) }

    /** 인자가 `name = 값` 형태인지 본다 — 문자열 안의 `=`는 세지 않아 `"a = b"` 리터럴을 지킨다. */
    private fun String.isNamedArgument(): Boolean =
        NAMED_ARGUMENT.containsMatchIn(trimStart())

    /** `{ "a", "b" }` 또는 `[ "a", "b" ]` 인자 목록의 문자열 요소를 읽는다. */
    private fun stringList(expression: String): List<String> {
        val inner = expression.trim().removeSurrounding("{", "}").removeSurrounding("[", "]")
        return STRING_ITEM.findAll(inner).mapNotNull { match ->
            val (value, dynamic) = literalOrDynamicChannel(match.groupValues[1])
            value.takeUnless { dynamic }
        }.toList()
    }

    /** 문자열 리터럴 하나씩 (시작, 끝+1, raw 여부)로 방문한다 — `'` 문자 리터럴은 건너뛴다. */
    private fun eachLiteral(code: String, visit: (start: Int, end: Int, raw: Boolean) -> Unit) {
        var index = 0
        while (index < code.length) {
            when {
                code.startsWith("\"\"\"", index) -> {
                    val close = code.indexOf("\"\"\"", index + 3)
                    if (close < 0) return
                    visit(index, close + 3, true)
                    index = close + 3
                }
                code[index] == '"' -> {
                    val close = closingQuote(code, index)
                    if (close < 0) return
                    visit(index, close + 1, false)
                    index = close + 1
                }
                code[index] == '\'' -> {
                    // 문자 리터럴 — escape를 감안해 닫는 따옴표까지 건너뛴다.
                    var j = index + 1
                    var escaped = false
                    while (j < code.length) {
                        when {
                            escaped -> escaped = false
                            code[j] == '\\' -> escaped = true
                            code[j] == '\'' -> break
                        }
                        j++
                    }
                    index = j + 1
                }
                else -> index++
            }
        }
    }

    /** `{` 위치부터 짝이 맞는 `}`의 위치를 돌려준다 — 닫히지 않으면 -1. */
    private fun braceEnd(code: String, open: Int): Int {
        if (open < 0 || code.getOrNull(open) != '{') return -1
        var depth = 0
        var quote: Char? = null
        var rawQuote = false
        var escaped = false
        var index = open
        while (index < code.length) {
            if (rawQuote) {
                if (code.startsWith("\"\"\"", index)) { rawQuote = false; index += 3 } else index++
                continue
            }
            if (quote == null && code.startsWith("\"\"\"", index)) { rawQuote = true; index += 3; continue }
            val c = code[index]
            if (quote != null) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == quote -> quote = null
                }
                index++
                continue
            }
            when (c) {
                '"', '\'' -> quote = c
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
            index++
        }
        return -1
    }

    private fun relationFact(channel: String, location: BridgeLocation, method: String? = null): BridgeFact =
        BridgeFact(
            kind = "relation-use",
            channel = channel,
            method = method,
            dynamic = false,
            location = location,
            target = "persistence",
        )

    /** 읽히지 않은 관계 표현식의 동적 사실이다 — channel에는 잘린 원문을 실어 위치 근거를 남긴다. */
    private fun dynamicFact(expression: String?, location: BridgeLocation, channel: String? = null): BridgeFact =
        BridgeFact(
            kind = "relation-use",
            channel = channel ?: safeDynamicChannel(expression),
            dynamic = true,
            location = location,
            target = "persistence",
        )

    private fun limitations(stats: ScanStats): List<String> = buildList {
        if (stats.unjoinedDynamic > 0) add(
            "unjoined-dynamic-relations: ${stats.unjoinedDynamic} SQL argument(s) or relation operand(s) were not statically readable; their relations are uncounted",
        )
        if (stats.unresolvedExposed > 0) add(
            "unresolved-exposed-relations: ${stats.unresolvedExposed} exposed-DSL-shaped receiver(s) matched no declared table name; kept as dynamic",
        )
        if (stats.unresolvedEntities > 0) add(
            "unresolved-room-entities: ${stats.unresolvedEntities} entity type name(s) had no resolvable table binding; kept as dynamic",
        )
        if (stats.unattributedColumns > 0) add(
            "unattributed-column-info: ${stats.unattributedColumns} column attribute(s) had no enclosing entity declaration",
        )
        if (stats.embeddedMembers > 0) add(
            "unexpanded-embedded-columns: ${stats.embeddedMembers} @Embedded member(s) add columns of another type to their entity table; those columns are not reported",
        )
        if (stats.skippedSqlLiterals > 0) add(
            "skipped-sql-literals: ${stats.skippedSqlLiterals} ungated literal(s) contained SQL verbs but not the uppercase form required for heuristic scanning; not counted",
        )
        if (stats.sqlDelightFiles > 0) add(
            "sqldelight-query-files: ${stats.sqlDelightFiles} .sq/.sqm file(s) were scanned as SQLDelight query sources",
        )
    }

    private companion object {
        /** 어노테이션 귀속에 쓰는 선언 전체 범위다 — 몸체 없는 선언은 헤더 끝까지다. */
        private fun declRange(decl: TypeDecl): IntRange = decl.start..maxOf(decl.headerEnd, decl.bodyEnd)

        /** 스캔 대상 확장자다 — `.sq`/`.sqm`은 SQLDelight 쿼리 선언 파일이다. */
        val SCHEMA_EXTENSIONS = setOf("kt", "java", "sq", "sqm")

        val ROOM_GATE = Regex("\\bimport\\s+androidx\\.room")
        val JPA_GATE = Regex("\\bimport\\s+(?:javax|jakarta)\\.persistence\\b|\\bimport\\s+org\\.springframework\\.data\\b")
        val JDBC_GATE = Regex("\\bimport\\s+(?:java|javax)\\.sql\\b")
        val INTERFACE_NAME = Regex("\\binterface\\s+([A-Za-z_][A-Za-z0-9_]*)")
        val ENTITY_MANAGER_GATE = Regex("\\bimport\\s+(?:javax|jakarta)\\.persistence\\b")
        val SPRING_JDBC_GATE = Regex("\\bimport\\s+org\\.springframework\\.jdbc\\b")
        private const val SPRING_JDBC_TYPES = "JdbcTemplate|NamedParameterJdbcTemplate|JdbcOperations|NamedParameterJdbcOperations|JdbcClient"
        val SPRING_JDBC_KOTLIN_RECEIVER = Regex("\\b([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*(?:[A-Za-z_.]*\\.)?(?:$SPRING_JDBC_TYPES)\\b")
        val SPRING_JDBC_JAVA_RECEIVER = Regex("\\b(?:[A-Za-z_.]*\\.)?(?:$SPRING_JDBC_TYPES)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b")
        val SPRING_JDBC_GETTERS = setOf("getJdbcTemplate\\(\\s*\\)", "getNamedParameterJdbcTemplate\\(\\s*\\)")
        const val SPRING_JDBC_METHODS =
            "query|queryForObject|queryForList|queryForMap|queryForRowSet|queryForStream|update|batchUpdate|execute|sql"
        val EXPOSED_GATE = Regex("\\bimport\\s+org\\.jetbrains\\.exposed\\b")
        val JOOQ_GATE = Regex("\\bimport\\s+org\\.jooq\\b")

        // Kotlin use-site 타깃(`@field:Name`)도 같은 어노테이션이다 — `ident:` 접두를 허용한다.
        val USE_SITE = "(?:[A-Za-z_][A-Za-z0-9_]*\\s*:\\s*)?"
        val TYPE_DECL = Regex("\\b(?:class|object)\\s+([A-Za-z_][A-Za-z0-9_]*)")
        val ENTITY_ANNOTATION = Regex("@${USE_SITE}(Entity|DatabaseView)\\b")
        val QUERY_ANNOTATION = Regex("@${USE_SITE}(Query|RawQuery|Insert|Update|Delete|Upsert)\\b")
        val COLUMN_INFO = Regex("@${USE_SITE}ColumnInfo\\b")
        val FOREIGN_KEY = Regex("@${USE_SITE}ForeignKey\\b")
        val PROPERTY_DECL = Regex("\\b(?:val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:")
        val JAVA_FIELD = Regex("\\b[A-Za-z_][A-Za-z0-9_.<>\\[\\],?]*\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:=[^;]*)?;")
        val KOTLIN_FUN = Regex("\\bfun\\s+(?:[A-Za-z_][A-Za-z0-9_]*\\s*\\.\\s*)?[A-Za-z_][A-Za-z0-9_]*\\s*\\(")
        val JAVA_METHOD = Regex("\\b[A-Za-z_][A-Za-z0-9_.<>\\[\\]]*\\s+[A-Za-z_][A-Za-z0-9_]*\\s*\\(")
        val QUALIFIED_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_]*)*")
        val ANNOTATION_NAME = Regex("@([A-Za-z_][A-Za-z0-9_.]*)")
        val WORD = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val KOTLIN_MODIFIERS = setOf("public", "private", "protected", "internal", "open", "final", "abstract", "override", "lateinit", "const")
        val GETTER = Regex("\\s+(?:@[A-Za-z_][A-Za-z0-9_.:]*(?:\\([^()]*\\))?\\s*)*(?:inline\\s+)?get\\s*\\(\\s*\\)")
        val CLASS_LITERAL = Regex("([A-Za-z_][A-Za-z0-9_.]*)\\s*(?:::class|\\.class)")
        // `=` 뒤에 `=`가 이어지면 비교 식(`flag == x`)이라 명명 인자가 아니다.
        val NAMED_ARGUMENT = Regex("^[A-Za-z_][A-Za-z0-9_.]*\\s*=(?!=)")
        val STRING_ITEM = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")

        val EXPOSED_OBJECT = Regex(
            "\\b(?:object|class)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:[^\\n{]*?\\b" +
                "(Table|IdTable|IntIdTable|LongIdTable|UUIDTable|ULongIdTable)\\s*(?:<[^>\\n]*>)?\\s*\\(",
        )
        val EXPOSED_USE = Regex(
            "\\b([A-Z][A-Za-z0-9_]*)\\s*\\.\\s*" +
                "(selectAll|select|slice|insert|insertIgnore|insertAndGetId|insertReturning|update|updateAll|" +
                "updateReturning|upsert|upsertReturning|delete|deleteWhere|deleteAll|deleteReturning|replace|" +
                "batchInsert|batchInsertIgnore|batchReplace|batchUpsert|join|innerJoin|leftJoin|rightJoin|" +
                "fullJoin|crossJoin|naturalJoin|exists|count)\\b",
        )
        val EXPOSED_RECEIVER = Regex("\\b([A-Z][A-Za-z0-9_]*)\\b")
        val QUALIFIER_BEFORE = Regex("(?<![\\w.)\\]?!])(?:[A-Za-z_][A-Za-z0-9_]*\\s*\\.\\s*)+$")

        /** 타입 이름 앞에서 한정자를 찾는 길이다. */
        const val MAX_QUALIFIER = 256
        val JOIN_VERBS = setOf("join", "innerJoin", "leftJoin", "rightJoin", "fullJoin", "crossJoin", "naturalJoin")
        val COLUMN_FACTORY = Regex(
            "\\b(integer|long|short|byte|uinteger|ubyte|ushort|ulong|float|double|bool|boolean|char|" +
                "varchar|text|mediumText|largeText|uuid|binary|decimal|date|time|datetime|timestamp|" +
                "duration|enumeration|enumerationByName|customEnumeration|array|list|json|jsonb|blob|" +
                "reference|optReference|entityId|registerColumn)\\s*(?:<[^>\\n]*>)?\\s*\\(",
        )
        val REFERENCE_FACTORIES = setOf("reference", "optReference")
        val SCHEMA_UTILS = Regex("\\bSchemaUtils\\s*\\.\\s*\\w+\\s*\\(")

        val JDBC_SQL_CALL = Regex(
            "\\b(prepareStatement|prepareCall|executeQuery|executeUpdate|executeLargeUpdate|" +
                "executeBatch|addBatch|nativeSQL|execute)\\s*\\(",
        )
        val JOOQ_SQL_CALL = Regex(
            "\\b(fetch|fetchOne|fetchAny|fetchMany|fetchSingle|fetchOptional|fetchLazy|fetchStream|" +
                "fetchMap|fetchGroups|fetchArray|resultQuery|query|execute|parseQuery)\\s*\\(",
        )
        val JOOQ_RELATION_CALL = Regex(
            "\\b(table|selectFrom|naturalSelectFrom|selectCount|selectOne|selectZero|fetchExists)\\s*\\(",
        )
    }
}

private const val MAX_DYNAMIC_CHANNEL = 160

/** 동적 채널은 계약의 안전 문자열이어야 한다 — 제어 문자를 공백으로 바꾸고 길이를 자른다. */
private fun safeDynamicChannel(expression: String?): String =
    safeText(expression ?: "").ifBlank { "<dynamic>" }

private fun safeText(value: String): String =
    value.replace(Regex("\\p{C}"), " ").trim().take(MAX_DYNAMIC_CHANNEL)

/** `schema --jpa-naming`이 받는 JPA 명명 전략 조합 id다. */
public val JPA_NAMING_PROFILES: List<String> = JpaNamingProfile.NAMED.keys.toList()
