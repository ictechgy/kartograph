package dev.kartograph.index

import dev.kartograph.core.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.ArrayDeque

/** 확정된 파일의 package·owner·직접 member header가 유일할 때만 source 선언 줄을 보강한다. */
public object SourceDeclarationLocations {
    /**
     * 기존 compiler 줄은 보존하고, 독립 source 선언 좌표를 함께 보관한다.
     * compiler 줄이 없을 때만 기존 location도 보강하고 origin attribute를 붙인다.
     *
     * 파일은 최대 2 MiB를 한 번만 읽는다. 파일별 후보 index를 만든 뒤 정점은 key 조회만
     * 하므로 선언 수만큼 source 전체를 다시 훑지 않는다.
     */
    @JvmOverloads
    public fun enrich(graph: CodeGraph, projectRoot: Path, paths: Map<NodeId, String>, fillMissingLines: Boolean = true): CodeGraph {
        val root = projectRoot.toRealPath()
        // C1/C2의 source 충돌 검증은 기존 projection 경로에 남기며, 일반 bytecode의 무변경 복사만 생략한다.
        if (paths.isEmpty() && graph.compilerAuthoredCallers.isEmpty() && graph.compilerCallerInventories.isEmpty() &&
            graph.nodes.values.none { it.sourceDeclaration != null }) return graph
        val localClassOwners = graph.enclosures.mapNotNullTo(mutableSetOf()) { enclosure ->
            enclosure.localClass.value.removePrefix("class:")
                .takeIf { it.length < enclosure.localClass.value.length }
        }
        val declarations = mutableMapOf<String, SourceDeclarations>()
        val overloads = mutableMapOf<Triple<String, String, DeclarationKey>, Map<NodeId, DeclarationLocation>>()
        val jvmCandidates = graph.nodes.values.filter { !it.synthesized && JvmModifier.SYNTHETIC !in it.jvmModifiers }.mapNotNull { node ->
            identity(node)?.let { identity -> declarationKey(node, identity)?.let { (identity.owner to it) to node } }
        }.groupBy({ it.first }, { it.second })
        val indexedTypeNames = graph.nodes.values.filter {
            it.kind in TYPE_KINDS && NodeAttribute.EXTERNAL_STUB !in it.attributes
        }.mapTo(mutableSetOf()) { it.id.value.removePrefix("class:").substringAfterLast('/').substringAfterLast('$') }
        val nodes = graph.nodes.values.map { original ->
            val node = if (original.sourceDeclaration == null) original else original.copy(sourceDeclaration = null)
            val location = node.location ?: return@map node
            if (node.synthesized || JvmModifier.SYNTHETIC in node.jvmModifiers ||
                NodeAttribute.EXTENSION_FUNCTION in node.attributes ||
                NodeAttribute.EXTERNAL_STUB in node.attributes ||
                NodeAttribute.FILE_FACADE in node.attributes ||
                NodeAttribute.PROPERTY_ACCESSOR in node.attributes
            ) return@map node
            val identity = identity(node) ?: return@map node
            if (hasLocalClassAncestor(identity.owner, localClassOwners)) return@map node
            if (identity.member != null) {
                val ownerId = JvmNodeId.classId(identity.owner)
                val owner = graph.nodes[ownerId] ?: return@map node
                if (owner.synthesized || NodeAttribute.FILE_FACADE in owner.attributes ||
                    NodeAttribute.EXTERNAL_STUB in owner.attributes
                ) return@map node
                // enum·중첩 생성자의 JVM 인자는 source 인자 외에 암시적 값이 들어갈 수 있다.
                if (node.kind == NodeKind.CONSTRUCTOR && (owner.kind == NodeKind.ENUM || '$' in identity.owner)) return@map node
            }
            val relative = paths[node.id] ?: return@map node
            if (fileName(location.path) != fileName(relative)) return@map node
            if ('/' in location.path.replace('\\', '/') && location.path.replace('\\', '/') != relative) return@map node
            val source = declarations.getOrPut(relative) { read(root, relative, indexedTypeNames) }
            // Kotlin JVM 이름은 annotation alias로 바뀔 수 있으므로 compiler metadata의 원래 이름을 대조한다.
            if (relative.endsWith(".kt") && node.kind == NodeKind.METHOD && node.kotlinSourceName != identity.member) return@map node
            val expectedPackage = identity.owner.substringBeforeLast('/', "").replace('/', '.')
            if (source.packageName != expectedPackage) return@map node
            val key = declarationKey(node, identity) ?: return@map node
            val candidates = jvmCandidates[identity.owner to key].orEmpty()
            val locations = source.declarations[if (relative.endsWith(".kt")) kotlinSourceKey(node, key) else key].orEmpty()
            val declaration = if (candidates.size == 1 && locations.size == 1) locations.single()
            else overloads.getOrPut(Triple(relative, identity.owner, key)) {
                matchedOverloads(candidates, locations, paths)
            }[node.id] ?: return@map node
            node.copy(
                location = if (fillMissingLines && location.line == null) SourceLocation(relative, declaration.line) else location,
                attributes = if (fillMissingLines && location.line == null) node.attributes + NodeAttribute.SOURCE_DECLARATION_LOCATION else node.attributes,
                sourceDeclaration = declaration.evidence,
            )
        }
        val enriched = CodeGraph(
            nodes, graph.edges, graph.externalCalls, graph.serviceProviders, graph.enclosures,
            graph.callbackArguments, graph.parameterUses, graph.lambdaEscapes,
        ).preserveCompilerSourceUsesFrom(graph)
        val located = if (graph.compilerCallPositionsCaptured) {
            enriched.withCompilerCallPositions(graph.locatedCompilerReferences)
        } else enriched
        return located.withCompilerSourceFactsFrom(graph)
    }

    private enum class DeclarationKind { TYPE, JAVA_FIELD, KOTLIN_PROPERTY, KOTLIN_ENUM_ENTRY, KOTLIN_COMPANION_PROPERTY, METHOD, CONSTRUCTOR }

    private data class DeclarationKey(
        val owners: List<String>,
        val kind: DeclarationKind,
        val name: String,
        val arity: Int? = null,
    )

    private data class RawDeclaration(
        val offset: Int,
        val kind: DeclarationKind,
        val name: String,
        val arity: Int? = null,
        val sourceOwner: String? = null,
        val identifierOffset: Int? = offset,
        val parameterDescriptor: String? = null,
        val endOffset: Int = offset,
        /** 주 생성자 프로퍼티의 owner다. 머리는 그 타입의 몸체 밖이라 위치만으로 owner를 알 수 없다. */
        val headerOf: RouteTypeDecl? = null,
    )

    private data class JvmIdentity(
        val owner: String,
        val member: String? = null,
        val arity: Int? = null,
        val parameterDescriptor: String? = null,
    )
    private data class DelimiterDepth(val braces: Int, val parentheses: Int)
    private data class SourceDeclarations(
        val packageName: String?,
        val declarations: Map<DeclarationKey, List<DeclarationLocation>>,
    )

    private data class DeclarationLocation(
        val line: Int,
        val evidence: SourceDeclarationEvidence?,
        val parameterDescriptor: String?,
        val endLine: Int,
    )

    /** 타입 대조와 compiler 줄이 모두 일치하는 완전한 overload 집합만 보강한다. */
    private fun matchedOverloads(
        candidates: List<GraphNode>,
        declarations: List<DeclarationLocation>,
        paths: Map<NodeId, String>,
    ): Map<NodeId, DeclarationLocation> {
        if (candidates.firstOrNull()?.kind != NodeKind.METHOD || candidates.size < 2 || candidates.size != declarations.size) return emptyMap()
        val ordered = declarations.sortedBy { it.line }
        if (ordered.zipWithNext().any { (first, next) -> first.endLine >= next.line }) return emptyMap()
        val byDescriptor = declarations.associateBy { it.parameterDescriptor ?: return emptyMap() }
        if (byDescriptor.size != declarations.size) return emptyMap()
        val matched = mutableMapOf<NodeId, DeclarationLocation>()
        val descriptors = mutableSetOf<String>()
        candidates.forEach { candidate ->
            if (NodeAttribute.SOURCE_DECLARATION_LOCATION in candidate.attributes ||
                NodeAttribute.EXTENSION_FUNCTION in candidate.attributes ||
                NodeAttribute.PROPERTY_ACCESSOR in candidate.attributes ||
                NodeAttribute.EXTERNAL_STUB in candidate.attributes
            ) return emptyMap()
            val identity = identity(candidate) ?: return emptyMap()
            val descriptor = identity.parameterDescriptor ?: return emptyMap()
            if (!descriptors.add(descriptor)) return emptyMap()
            val declaration = byDescriptor[descriptor] ?: return emptyMap()
            val evidence = declaration.evidence ?: return emptyMap()
            if (evidence.path.endsWith(".kt") && candidate.kotlinSourceName != identity.member) return emptyMap()
            val location = candidate.location ?: return emptyMap()
            if (paths[candidate.id] != evidence.path || fileName(location.path) != fileName(evidence.path) ||
                '/' in location.path.replace('\\', '/') && location.path.replace('\\', '/') != evidence.path
            ) return emptyMap()
            val compilerLine = location.line ?: return emptyMap()
            if (compilerLine !in declaration.line..declaration.endLine) return emptyMap()
            matched[candidate.id] = declaration
        }
        return matched
    }

    private val UNKNOWN = SourceDeclarations(null, emptyMap())

    private fun declarationKey(node: GraphNode, identity: JvmIdentity): DeclarationKey? {
        val owners = identity.owner.substringAfterLast('/').split('$').filter(String::isNotEmpty)
        return when (node.kind) {
            in TYPE_KINDS -> DeclarationKey(owners, DeclarationKind.TYPE, owners.lastOrNull() ?: return null)
            NodeKind.FIELD -> DeclarationKey(owners, DeclarationKind.JAVA_FIELD, identity.member ?: return null)
            NodeKind.PROPERTY -> DeclarationKey(owners, DeclarationKind.KOTLIN_PROPERTY, node.name)
            NodeKind.METHOD -> DeclarationKey(
                owners, DeclarationKind.METHOD, identity.member ?: return null, identity.arity ?: return null,
            )
            NodeKind.CONSTRUCTOR -> DeclarationKey(
                owners, DeclarationKind.CONSTRUCTOR, "<init>", identity.arity ?: return null,
            )
            else -> null
        }
    }

    /**
     * Kotlin class의 JVM field 중 metadata가 property로 바꾸지 않고 남긴 것의 source 선언 key다. enum 상수이거나, companion
     * property라서 field만 바깥 class에 static으로 있는 경우다. compiler가 만든 `Companion`·`INSTANCE`는 같은 이름의
     * companion property가 없어 찾지 못한다.
     */
    private fun kotlinSourceKey(node: GraphNode, key: DeclarationKey): DeclarationKey = when {
        node.kind != NodeKind.FIELD -> key
        NodeAttribute.ENUM_CONSTANT in node.attributes -> key.copy(kind = DeclarationKind.KOTLIN_ENUM_ENTRY)
        JvmModifier.STATIC in node.jvmModifiers -> key.copy(kind = DeclarationKind.KOTLIN_COMPANION_PROPERTY)
        else -> key
    }

    private fun identity(node: GraphNode): JvmIdentity? {
        val value = node.id.value
        if (node.kind in TYPE_KINDS) {
            if (!value.startsWith("class:")) return null
            return JvmIdentity(value.removePrefix("class:"))
        }
        val prefix = when (node.kind) {
            NodeKind.FIELD, NodeKind.PROPERTY -> "field:"
            NodeKind.METHOD, NodeKind.CONSTRUCTOR -> "method:"
            else -> return null
        }
        if (!value.startsWith(prefix)) return null
        val raw = value.removePrefix(prefix)
        val separator = raw.indexOf('#').takeIf { it > 0 } ?: return null
        val owner = raw.substring(0, separator)
        val signature = raw.substring(separator + 1)
        return if (prefix == "field:") {
            JvmIdentity(owner, signature.substringBeforeLast(':', ""))
                .takeIf { it.member?.isNotEmpty() == true }
        } else {
            val open = signature.indexOf('(').takeIf { it > 0 } ?: return null
            val descriptor = signature.substring(open)
            JvmIdentity(owner, signature.substring(0, open), descriptorParameterCount(descriptor) ?: return null,
                descriptor.substringBefore(')') + ")")
        }
    }

    /** enclosure가 local이라고 확정한 class 자신과 `$` 경계의 모든 하위 owner를 거른다. */
    private fun hasLocalClassAncestor(owner: String, localOwners: Set<String>): Boolean {
        var candidate = owner
        while (true) {
            if (candidate in localOwners) return true
            val separator = candidate.lastIndexOf('$')
            if (separator < 0) return false
            candidate = candidate.substring(0, separator)
        }
    }

    /** source path index가 디렉터리를 보강해도 원래 class SourceFile basename은 같아야 한다. */
    private fun fileName(path: String): String = path.replace('\\', '/').substringAfterLast('/')

    /** source 파일 하나는 한 번만 bounded하게 읽고 유일성 대조용 header index만 보관한다. */
    private fun read(root: Path, relative: String, indexedTypeNames: Set<String>): SourceDeclarations = try {
        val path = root.resolve(relative).normalize()
        if (!SourceDeclarationEvidence.isPortablePath(relative) || !path.startsWith(root) || Files.isSymbolicLink(path) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().startsWith(root)
        ) UNKNOWN else {
            val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) UNKNOWN else {
                val text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
                // BOM을 공백으로 바꿔 parser의 package 해석과 raw UTF-16 offset을 함께 보존한다.
                val parsed = if (text.startsWith('\uFEFF')) " " + text.substring(1) else text
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                val model = RouteSourceFile(relative, relative.endsWith(".java"), false, parsed,
                    maximumParameterChars = MAX_HEADER_CHARS)
                if (model.parameterScanIncomplete) UNKNOWN else declarations(model, hash, indexedTypeNames)
            }
        }
    } catch (_: IOException) {
        UNKNOWN
    } catch (_: SecurityException) {
        UNKNOWN
    } catch (_: IllegalArgumentException) {
        UNKNOWN
    }

    private fun declarations(file: RouteSourceFile, sourceSha256: String, indexedTypeNames: Set<String>): SourceDeclarations {
        val headerRanges = typeHeaderRanges(file)
        val parameterTypes = parameterTypes(file, indexedTypeNames)
        val unsupportedOwners = file.types.filter { type ->
            val header = file.masked.substring(type.start, type.headerEnd)
            '<' in header || ':' in header || JAVA_INHERITANCE.containsMatchIn(header)
        }.map { it.start..it.bodyEnd }
        val methods = file.functions.mapNotNull { functionDeclaration(file, it, parameterTypes, unsupportedOwners) }
        val methodOffsets = methods.mapTo(mutableSetOf()) { it.offset }
        val raw = buildList {
            file.types.forEach { type ->
                val header = file.masked.substring(type.start, (type.start + MAX_HEADER_CHARS).coerceAtMost(file.masked.length))
                val name = TYPE_IDENTIFIER.matchAt(header, 0)?.groups?.get(1)
                add(RawDeclaration(type.start, DeclarationKind.TYPE, type.name,
                    identifierOffset = name?.takeIf { it.value == type.name }?.range?.first?.plus(type.start)))
            }
            addAll(methods)
            if (file.isJava) {
                JAVA_FIELD.findAll(file.masked).forEach { match ->
                    add(RawDeclaration(match.groups[1]!!.range.first, DeclarationKind.JAVA_FIELD, match.groupValues[1]))
                    // 초기화 식 없는 다중 선언만 추가한다. 식 안의 쉼표·지역 변수는 추측하지 않는다.
                    val tailStart = match.range.last + 1
                    val tailEnd = file.masked.indexOf(';', tailStart).takeIf { it >= 0 } ?: tailStart
                    val tail = file.masked.substring(tailStart, tailEnd)
                    if (JAVA_FIELD_TAIL.matches(tail)) {
                        JAVA_FIELD_NAME.findAll(tail).forEach { extra ->
                            add(RawDeclaration(match.range.last + 1 + extra.groups[1]!!.range.first,
                                DeclarationKind.JAVA_FIELD, extra.groupValues[1]))
                        }
                    }
                }
                JAVA_CONSTRUCTOR.findAll(file.masked).mapNotNullTo(this) { constructorDeclaration(file, it, true)
                    ?.takeUnless { declaration -> declaration.offset in methodOffsets } }
            } else {
                KOTLIN_PROPERTY.findAll(file.masked).forEach { match ->
                    add(RawDeclaration(
                        match.groups[1]!!.range.first,
                        DeclarationKind.KOTLIN_PROPERTY,
                        match.groupValues[1],
                    ))
                }
                KOTLIN_CONSTRUCTOR.findAll(file.masked).mapNotNullTo(this) {
                    constructorDeclaration(file, it, false)?.takeUnless { declaration ->
                        inTypeHeader(headerRanges, declaration.offset)
                    }
                }
                file.types.forEach { type ->
                    addAll(enumEntries(file, type))
                    addAll(primaryConstructorProperties(file, type))
                }
            }
        }
        val offsets = buildSet {
            raw.forEach { add(it.offset) }
            file.types.filter { it.bodyStart >= 0 }.forEach { add(it.bodyStart + 1) }
        }
        val owners = ownerScopes(file.types, offsets)
            ?: return SourceDeclarations(file.packageName, emptyMap())
        val functionDepths = functionDepths(file.functions, offsets)
            ?: return SourceDeclarations(file.packageName, emptyMap())
        val delimiterDepths = delimiterDepths(file.masked, offsets)
            ?: return SourceDeclarations(file.packageName, emptyMap())
        val lineStarts = lineStarts(file.source)
        val result = mutableMapOf<DeclarationKey, MutableList<DeclarationLocation>>()
        raw.forEach { declaration ->
            val scopes = owners[declaration.offset] ?: return@forEach
            var companionKey: DeclarationKey? = null
            val key = if (declaration.headerOf != null) {
                if (functionDepths[declaration.offset] != 0) return@forEach
                DeclarationKey(scopes.map { it.name } + declaration.headerOf.name, declaration.kind, declaration.name)
            } else if (declaration.kind == DeclarationKind.TYPE) {
                DeclarationKey(scopes.map { it.name } + declaration.name, declaration.kind, declaration.name)
            } else {
                val owner = scopes.lastOrNull() ?: return@forEach
                if (functionDepths[declaration.offset] != 0 ||
                    delimiterDepths[declaration.offset] != delimiterDepths[owner.bodyStart + 1] ||
                    declaration.sourceOwner?.let { it != owner.name } == true
                ) return@forEach
                if (declaration.kind == DeclarationKind.KOTLIN_PROPERTY && owner.companion) {
                    companionKey = DeclarationKey(scopes.dropLast(1).map { it.name }, DeclarationKind.KOTLIN_COMPANION_PROPERTY, declaration.name)
                }
                DeclarationKey(scopes.map { it.name }, declaration.kind, declaration.name, declaration.arity)
            }
            val evidence = declaration.identifierOffset?.let { offset ->
                val line = lineAt(lineStarts, offset)
                SourceDeclarationEvidence(file.relative, sourceSha256, offset, line, offset - lineStarts[line - 1] + 1)
            }
            val location = DeclarationLocation(
                lineAt(lineStarts, declaration.offset), evidence, declaration.parameterDescriptor,
                lineAt(lineStarts, declaration.endOffset),
            )
            listOfNotNull(key, companionKey).forEach { result.getOrPut(it) { mutableListOf() } += location }
        }
        return SourceDeclarations(file.packageName, result.mapValues { it.value.toList() })
    }

    /**
     * Kotlin enum [type]의 상수 이름이다. 몸체의 첫 `;` 앞에서 어노테이션·인자·상수 몸체 밖에 있는 이름만 읽는다.
     */
    private fun enumEntries(file: RouteSourceFile, type: RouteTypeDecl): List<RawDeclaration> {
        if (type.bodyStart < 0 || !ENUM_MODIFIER.containsMatchIn(file.modifiersBefore(type.start))) return emptyList()
        val text = file.masked
        val entries = mutableListOf<RawDeclaration>()
        var expectsName = true
        var index = type.bodyStart + 1
        while (index < type.bodyEnd) {
            when (val character = text[index]) {
                ';' -> return entries
                ',' -> expectsName = true
                '(', '[', '{', '<' -> index = skipBalanced(text, index, type.bodyEnd) - 1
                '@' -> index = annotationNameEnd(text, index, type.bodyEnd) - 1
                else -> if (expectsName && (character == '`' || Character.isJavaIdentifierStart(character))) {
                    val quoted = character == '`'
                    val start = if (quoted) index + 1 else index
                    var end = start
                    while (end < type.bodyEnd && if (quoted) text[end] != '`' else Character.isJavaIdentifierPart(text[end])) end++
                    entries += RawDeclaration(start, DeclarationKind.KOTLIN_ENUM_ENTRY, text.substring(start, end))
                    expectsName = false
                    index = if (quoted) end else end - 1
                }
            }
            index++
        }
        return entries
    }

    /** Kotlin [type]의 주 생성자 괄호 바로 안에 있는 `val`·`var`다. 기본값 람다의 지역 변수는 더 깊어 읽지 않는다. */
    private fun primaryConstructorProperties(file: RouteSourceFile, type: RouteTypeDecl): List<RawDeclaration> {
        val text = file.masked
        val open = primaryConstructorOpen(text, type) ?: return emptyList()
        val properties = mutableListOf<RawDeclaration>()
        var index = open + 1
        while (index < type.headerEnd && text[index] != ')') {
            when (text[index]) {
                '(', '[', '{' -> index = skipBalanced(text, index, type.headerEnd)
                'v' -> {
                    val match = KOTLIN_PROPERTY.matchAt(text, index)
                    if (match != null) {
                        properties += RawDeclaration(match.groups[1]!!.range.first, DeclarationKind.KOTLIN_PROPERTY, match.groupValues[1], headerOf = type)
                    }
                    index = match?.range?.last?.plus(1) ?: (index + 1)
                }
                else -> index++
            }
        }
        return if (index < type.headerEnd) properties else emptyList()
    }

    /** 타입 이름 뒤 타입 매개변수·어노테이션·수식어를 지나 만나는 주 생성자의 `(` 위치다. 주 생성자가 없으면 null이다. */
    private fun primaryConstructorOpen(text: String, type: RouteTypeDecl): Int? {
        var index = (TYPE_IDENTIFIER.matchAt(text, type.start) ?: return null).range.last + 1
        while (index < type.headerEnd) {
            val character = text[index]
            index = when {
                character == '(' -> return index
                character.isWhitespace() -> index + 1
                character == '<' -> skipBalanced(text, index, type.headerEnd)
                character == '@' -> {
                    val end = annotationNameEnd(text, index, type.headerEnd)
                    if (end < type.headerEnd && text[end] in "(<[") skipBalanced(text, end, type.headerEnd) else end
                }
                else -> CONSTRUCTOR_MODIFIER.matchAt(text, index)?.range?.last?.plus(1) ?: return null
            }
        }
        return null
    }

    /** [at]의 `@` 뒤 어노테이션 이름(사용 지점 대상과 한정자 포함)이 끝나는 위치다. */
    private fun annotationNameEnd(text: String, at: Int, limit: Int): Int {
        var end = at + 1
        while (end < limit && (Character.isJavaIdentifierPart(text[end]) || text[end] == '.' || text[end] == ':')) end++
        return end
    }

    /** [open]의 여는 괄호와 짝인 괄호 다음 위치다. `<`는 함수 타입의 `->`를 닫는 괄호로 세지 않는다. 짝이 없으면 [limit]이다. */
    private fun skipBalanced(text: String, open: Int, limit: Int): Int {
        val angle = text[open] == '<'
        var depth = 0
        var index = open
        while (index < limit) {
            when (text[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                '<' -> if (angle) depth++
                '>' -> if (angle && text[index - 1] != '-') depth--
            }
            index++
            if (depth == 0) return index
        }
        return limit
    }

    private fun functionDeclaration(
        file: RouteSourceFile,
        function: RouteFunctionDecl,
        parameterTypes: Map<String, String>,
        unsupportedOwners: List<IntRange>,
    ): RawDeclaration? {
        val headerEnd = (if (function.bodyStart > function.start) function.bodyStart + 1 else function.end)
            .coerceIn(function.start + 1, file.masked.length)
        if (headerEnd - function.start > MAX_HEADER_CHARS) return null
        val header = file.masked.substring(function.start, headerEnd)
        val nameOffset = functionNameOffset(header, function.name) ?: return null
        if (file.isJava && !hasJavaReturnType(header.substring(0, nameOffset))) return null
        val offset = function.start + nameOffset
        val open = file.masked.indexOf('(', offset + function.name.length)
        val close = balancedEnd(file.code, open, (function.start + MAX_HEADER_CHARS).coerceAtMost(file.code.length))
            .takeIf { it > open && it - function.start <= MAX_HEADER_CHARS }
            ?: return null
        val arguments = callArguments(file.code, open, close)
        if (arguments.size != function.parameters.size) return null
        return RawDeclaration(offset, DeclarationKind.METHOD, function.name, arguments.size,
            parameterDescriptor = parameterDescriptor(file, function, header.substring(0, nameOffset), arguments, parameterTypes, unsupportedOwners),
            endOffset = function.end.coerceAtMost(file.source.length))
    }

    /** 기본 타입의 단순 header만 읽는다. 별칭·제네릭·상속·lowering은 해석하지 않는다. */
    private fun parameterDescriptor(
        file: RouteSourceFile,
        function: RouteFunctionDecl,
        prefix: String,
        arguments: List<String>,
        parameterTypes: Map<String, String>,
        unsupportedOwners: List<IntRange>,
    ): String? {
        if ('<' in prefix || !file.isJava && prefix.trim() != "fun" ||
            unsupportedOwners.any { function.start in it }
        ) return null
        val descriptors = arguments.map { argument ->
            val type = (if (file.isJava) JAVA_PLAIN_PARAMETER else KOTLIN_PLAIN_PARAMETER)
                .matchEntire(argument.trim())?.groupValues?.get(1) ?: return null
            parameterTypes[type] ?: return null
        }
        return descriptors.joinToString("", "(", ")")
    }

    /** 파일별 가림 후보는 한 번만 검사하며 프로젝트 전체 이름 해석을 주장하지 않는다. */
    private fun parameterTypes(file: RouteSourceFile, indexedTypeNames: Set<String>): Map<String, String> {
        if (UNSUPPORTED_OVERLOAD_CONTEXT.containsMatchIn(file.masked)) return emptyMap()
        val names = file.types.mapTo(mutableSetOf()) { it.name }
        return (if (file.isJava) JAVA_PARAMETER_TYPES else KOTLIN_PARAMETER_TYPES).filter { (type, descriptor) ->
            // Java primitive는 가려질 수 없다. 나머지는 import·지역/관측 타입의 가림을 거른다.
            if (file.isJava && descriptor.length == 1) true else {
                val name = type.substringBefore('.')
                name !in indexedTypeNames && name !in names && file.imports.none { imported ->
                    imported.path.endsWith(".*") || (imported.alias ?: imported.path.substringAfterLast('.')) == name
                }
            }
        }
    }

    /** 하나의 header에서 이름 뒤 괄호가 정확히 한 번 있는지 검사하며 선언마다 regex를 만들지 않는다. */
    private fun functionNameOffset(header: String, name: String): Int? {
        var cursor = 0
        var found: Int? = null
        while (cursor < header.length) {
            val offset = header.indexOf(name, cursor).takeIf { it >= 0 } ?: break
            cursor = offset + name.length
            if (offset > 0 && Character.isJavaIdentifierPart(header[offset - 1]) ||
                header.getOrNull(cursor)?.let(Character::isJavaIdentifierPart) == true) continue
            var after = cursor
            while (after < header.length && header[after].isWhitespace()) after++
            if (header.getOrNull(after) != '(') continue
            if (found != null) return null
            found = offset
        }
        return found
    }

    /** Java parser의 modifier backtracking으로 실제 constructor가 method로 분류되는 경우를 거른다. */
    private fun hasJavaReturnType(prefix: String): Boolean {
        var cleaned = JAVA_HEADER_MODIFIERS.replace(JAVA_HEADER_ANNOTATIONS.replace(prefix, " "), " ").trim()
        if (cleaned.startsWith('<')) {
            var depth = 0
            val end = cleaned.indexOfFirst { character ->
                if (character == '<') depth++ else if (character == '>') depth--
                character == '>' && depth == 0
            }
            if (end < 0) return false
            cleaned = cleaned.substring(end + 1).trim()
        }
        return cleaned.isNotEmpty()
    }

    private fun constructorDeclaration(file: RouteSourceFile, match: MatchResult, java: Boolean): RawDeclaration? {
        val offset = if (java) match.groups[1]!!.range.first else match.range.first
        val name = if (java) match.groupValues[1] else "constructor"
        val open = file.masked.indexOf('(', offset + name.length)
        val close = balancedEnd(file.code, open, (offset + MAX_HEADER_CHARS).coerceAtMost(file.code.length))
            .takeIf { it > open && it - offset <= MAX_HEADER_CHARS } ?: return null
        val tail = file.masked.substring(close + 1, (close + 1 + MAX_HEADER_CHARS).coerceAtMost(file.masked.length))
        val isDeclaration = if (java) JAVA_CONSTRUCTOR_TAIL.containsMatchIn(tail)
        else KOTLIN_CONSTRUCTOR_TAIL.containsMatchIn(tail)
        if (!isDeclaration) return null
        return RawDeclaration(
            offset,
            DeclarationKind.CONSTRUCTOR,
            "<init>",
            callArguments(file.code, open, close).size,
            name.takeIf { java },
        )
    }

    /** 모든 query offset의 owner stack을 type open/close event 한 번으로 만든다. */
    private fun ownerScopes(
        types: List<RouteTypeDecl>,
        offsets: Set<Int>,
    ): Map<Int, List<RouteTypeDecl>>? {
        val actions = buildList {
            types.filter { it.bodyStart >= 0 && it.bodyEnd > it.bodyStart }.forEach { type ->
                add(ScopeAction(type.bodyStart + 1, 0, type))
                add(ScopeAction(type.bodyEnd, 1, type))
            }
            offsets.forEach { add(ScopeAction(it, 2)) }
        }.sortedWith(compareBy(ScopeAction::position, ScopeAction::order))
        val active = ArrayDeque<RouteTypeDecl>()
        val result = mutableMapOf<Int, List<RouteTypeDecl>>()
        actions.forEach { action ->
            when (action.order) {
                0 -> {
                    val parent = active.peekLast()
                    if (parent != null && action.type!!.bodyEnd >= parent.bodyEnd) return null
                    active.addLast(action.type)
                }
                1 -> {
                    if (active.peekLast() != action.type) return null
                    active.removeLast()
                }
                else -> result[action.position] = active.toList()
            }
        }
        return result
    }

    private data class ScopeAction(
        val position: Int,
        val order: Int,
        val type: RouteTypeDecl? = null,
    )

    /** 중첩 타입의 primary constructor header를 바깥 owner의 secondary constructor로 읽지 않는다. */
    private fun typeHeaderRanges(file: RouteSourceFile): List<IntRange> {
        val ranges = file.types.map { type ->
            val end = type.headerEnd
            type.start until end
        }.sortedBy { it.first }
        val merged = mutableListOf<IntRange>()
        ranges.forEach { range ->
            val previous = merged.lastOrNull()
            if (previous != null && range.first <= previous.last) {
                merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
            } else merged += range
        }
        return merged
    }

    private fun inTypeHeader(ranges: List<IntRange>, offset: Int): Boolean {
        var low = 0
        var high = ranges.size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val range = ranges[middle]
            when {
                offset < range.first -> high = middle - 1
                offset > range.last -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    /** local 함수·함수 body 안 후보를 거르기 위한 depth를 한 번의 event sweep으로 만든다. */
    private fun functionDepths(functions: List<RouteFunctionDecl>, offsets: Set<Int>): Map<Int, Int>? {
        val actions = buildList {
            functions.filter { it.bodyStart >= 0 && it.end > it.bodyStart }.forEach { function ->
                add(DepthAction(function.bodyStart + 1, 0, 1))
                add(DepthAction(function.end, 1, -1))
            }
            offsets.forEach { add(DepthAction(it, 2, 0)) }
        }.sortedWith(compareBy(DepthAction::position, DepthAction::order))
        var depth = 0
        val result = mutableMapOf<Int, Int>()
        actions.forEach { action ->
            if (action.order == 2) result[action.position] = depth else {
                depth += action.delta
                if (depth < 0) return null
            }
        }
        return result
    }

    private data class DepthAction(val position: Int, val order: Int, val delta: Int)

    /** query offset의 brace·parenthesis depth를 source 한 번 순회해 기록한다. */
    private fun delimiterDepths(masked: String, offsets: Set<Int>): Map<Int, DelimiterDepth>? {
        var braces = 0
        var parentheses = 0
        var cursor = 0
        val result = mutableMapOf<Int, DelimiterDepth>()
        offsets.sorted().forEach { offset ->
            while (cursor < offset.coerceAtMost(masked.length)) {
                when (masked[cursor]) {
                    '{' -> braces++
                    '}' -> braces--
                    '(' -> parentheses++
                    ')' -> parentheses--
                }
                if (braces < 0 || parentheses < 0) return null
                cursor++
            }
            result[offset] = DelimiterDepth(braces, parentheses)
        }
        return result
    }

    private fun lineStarts(source: String): IntArray {
        val starts = ArrayList<Int>()
        starts += 0
        source.forEachIndexed { offset, character ->
            if (character == '\n' || character == '\r' && source.getOrNull(offset + 1) != '\n') starts += offset + 1
        }
        return starts.toIntArray()
    }

    private fun lineAt(starts: IntArray, offset: Int): Int {
        val found = starts.binarySearch(offset)
        return if (found >= 0) found + 1 else -found - 1
    }

    private fun descriptorParameterCount(descriptor: String): Int? {
        if (!descriptor.startsWith('(')) return null
        var count = 0
        var index = 1
        while (index < descriptor.length && descriptor[index] != ')') {
            while (descriptor.getOrNull(index) == '[') index++
            when (val element = descriptor.getOrNull(index) ?: return null) {
                in PRIMITIVE_DESCRIPTORS -> index++
                'L' -> {
                    index = descriptor.indexOf(';', index).takeIf { it >= 0 }?.plus(1) ?: return null
                }
                else -> return null
            }
            count++
        }
        return count.takeIf { descriptor.getOrNull(index) == ')' }
    }

    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_HEADER_CHARS = 4 * 1024
    private const val PRIMITIVE_DESCRIPTORS = "BCDFIJSZ"
    private val TYPE_KINDS = setOf(
        NodeKind.CLASS,
        NodeKind.INTERFACE,
        NodeKind.OBJECT,
        NodeKind.ENUM,
        NodeKind.ANNOTATION_CLASS,
    )
    private val JAVA_PARAMETER_TYPES = mapOf(
        "boolean" to "Z", "byte" to "B", "char" to "C", "short" to "S", "int" to "I",
        "long" to "J", "float" to "F", "double" to "D", "String" to "Ljava/lang/String;",
        "java.lang.String" to "Ljava/lang/String;",
    )
    private val KOTLIN_PARAMETER_TYPES = mapOf(
        "Boolean" to "Z", "Byte" to "B", "Char" to "C", "Short" to "S", "Int" to "I",
        "Long" to "J", "Float" to "F", "Double" to "D", "String" to "Ljava/lang/String;",
    ).let { types -> types + types.mapKeys { "kotlin.${it.key}" } }
    private val JAVA_PLAIN_PARAMETER = Regex("(?:final\\s+)?([A-Za-z_][\\w.]*)\\s+[A-Za-z_]\\w*")
    private val KOTLIN_PLAIN_PARAMETER = Regex("[A-Za-z_]\\w*\\s*:\\s*([A-Za-z_][\\w.]*)")
    private val UNSUPPORTED_OVERLOAD_CONTEXT = Regex("\\b(?:typealias|suspend|context)\\b")
    private val JAVA_INHERITANCE = Regex("\\b(?:extends|implements)\\b")
    private val TYPE_IDENTIFIER = Regex("(?:class|interface|object)\\s+([A-Za-z_]\\w*)")
    private val ENUM_MODIFIER = Regex("\\benum\\b")
    private val CONSTRUCTOR_MODIFIER = Regex("(?:public|internal|protected|private|constructor)\\b")
    private val JAVA_HEADER_MODIFIERS = Regex("\\b(?:public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\\b")
    private val JAVA_HEADER_ANNOTATIONS = Regex("@[A-Za-z_][\\w.]*(?:\\s*\\([^)]*\\))?")
    private val KOTLIN_PROPERTY = Regex("\\b(?:val|var)[ \\t]+([A-Za-z_]\\w*)\\b")
    private val KOTLIN_CONSTRUCTOR = Regex("\\bconstructor\\s*\\(")
    private val KOTLIN_CONSTRUCTOR_TAIL = Regex("^\\s*(?::|\\{)")
    private val JAVA_CONSTRUCTOR = Regex(
        "(?m)^[ \\t]*(?:(?:public|protected|private)[ \\t]+)?([A-Za-z_$][\\w$]*)[ \\t]*\\(",
    )
    private val JAVA_CONSTRUCTOR_TAIL = Regex("^\\s*(?:throws\\s+[\\w.$,\\s]+)?\\{")
    private val JAVA_FIELD = Regex(
        "(?m)(?:^|(?<=[;{}]))[ \\t]*(?:@[A-Za-z_$][\\w.$]*(?:[ \\t]*\\([^()\\n]*\\))?[ \\t]+)*" +
            "(?:(?:public|protected|private|static|final|transient|volatile)[ \\t]+)*" +
            "(?:[A-Za-z_$][\\w$]*(?:[ \\t]*\\.[ \\t]*[A-Za-z_$][\\w$]*)*" +
            "(?:[ \\t]*<[^;={}()\\n]*>)?(?:[ \\t]*\\[[ \\t]*\\])*)[ \\t]+" +
            "([A-Za-z_$][\\w$]*)[ \\t]*(?:\\[[ \\t]*\\])?[ \\t]*(?==|;|,)",
    )
    private val JAVA_FIELD_TAIL = Regex("(?:,[ \\t]*[A-Za-z_$][\\w$]*[ \\t]*(?:\\[[ \\t]*\\])?[ \\t]*)+")
    private val JAVA_FIELD_NAME = Regex(",[ \\t]*([A-Za-z_$][\\w$]*)")
}
